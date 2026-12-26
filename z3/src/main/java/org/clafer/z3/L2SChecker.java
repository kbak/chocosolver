package org.clafer.z3;

import com.microsoft.z3.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import org.clafer.frontend.*;
import org.clafer.ig.*;
import org.clafer.z3.SlotAllocator.Kind;
import org.clafer.z3.SlotAllocator.Slot;
import org.clafer.z3.TemporalTester.FramePair;

/**
 * Full-LTL liveness-to-safety (Biere {@code l2s}, FMICS 2002) verifier over Clafer's
 * fair Pnueli–Zaks temporal testers ({@link TemporalTester#fairnessSignals()}).
 *
 * <p>Implements the soundness boundary formalized in {@code clafer-semantics}
 * ({@code finite_buchi_l2s_sound} vs. {@code l2s_unsound_on_infinite_state}):
 * <ul>
 *   <li><b>Finite-state models</b> (object/boolean slots, or discrete {@code integer}/
 *       {@code decimal} slots proved bounded by explicit endpoints or 1-inductive box bounds —
 *       excluding {@code real}, {@code double}, {@code string}, and unbounded integers): proves
 *       full LTL assertions ({@code F}, {@code U}, {@code G F}, {@code F G}, {@code -->>}) and
 *       fairness-dependent safety properties by proving {@code ~BadLasso} via {@code l2s}
 *       k-induction with {@code SimplePath} and Z3 Spacer CHC, or certifies a fair infinite lasso
 *       counterexample whenever {@code BadLasso} is reachable.</li>
 *   <li><b>Infinite-state models:</b> {@code l2s} is not used to claim {@code PROVED}
 *       (except emptiness via {@code NoInitPath}); bounded {@code l2s} search is used only to
 *       find and certify fair lasso counterexamples.</li>
 * </ul>
 */
final class L2SChecker {
    enum Outcome { PROVED, VACUOUS_NO_RUN, CERTIFIED_FAIL, INCONCLUSIVE }

    record Result(Outcome outcome, int depth, Solution.Trace certifiedTrace, String detail) {}

    enum ModelFeasibility { HAS_RUN, NO_RUN, UNKNOWN }

    record FeasibilityResult(ModelFeasibility status, int depth, Solution.Trace witness, String detail) {
        static FeasibilityResult hasRun(int depth, Solution.Trace witness, String detail) {
            return new FeasibilityResult(ModelFeasibility.HAS_RUN, depth, witness, detail);
        }

        static FeasibilityResult noRun(int depth, String detail) {
            return new FeasibilityResult(ModelFeasibility.NO_RUN, depth, null, detail);
        }

        static FeasibilityResult unknown(int depth, String detail) {
            return new FeasibilityResult(ModelFeasibility.UNKNOWN, depth, null, detail);
        }
    }

    static final int PRE_SPACER_STEP_CAP = 2;

    private final ToIr.Result source;
    private final Ir.Model core;
    private final GuardedLowering lowering;
    private final Z3Options options;
    private final BigInteger low;
    private final BigInteger high;
    private final Sugarer.Naming naming;
    private Boolean cachedFiniteState;
    private FeasibilityResult cachedModelFeasibility;
    private int checkedModelBaseDepth = -1;
    private boolean checkedModelEmptinessProof;
    private SpacerChcChecker.Outcome cachedModelSpacerOutcome;
    private int checkedModelStepDepth;
    private int baseCalls;
    private int stepCalls;
    private int spacerCalls;

    L2SChecker(ToIr.Result source, Ir.Model core, GuardedLowering lowering,
            Z3Options options, BigInteger low, BigInteger high, Sugarer.Naming naming) {
        this.source = source;
        this.core = core;
        this.lowering = lowering;
        this.options = options;
        this.low = low;
        this.high = high;
        this.naming = naming;
    }

    /**
     * Soundly determines whether the model's observable state space {@code O} is provably finite
     * (cached per model).
     *
     * <p>Rejects {@code REAL}, {@code DOUBLE}, and {@code STRING} unconditionally as non-finite
     * for {@code l2s}. Accepts {@code INTEGER} immediately when both explicit endpoints
     * {@code low} and {@code high} are set; otherwise verifies by exact 1-induction
     * ({@code Base(0)} + {@code Step(1)}) that every live {@code INTEGER}/{@code DECIMAL} slot
     * stays within the concrete literal range {@code [minBound .. maxBound]} on every reachable
     * state.
     */
    boolean isProvablyFiniteState() {
        if (cachedFiniteState != null) return cachedFiniteState;
        cachedFiniteState = checkProvablyFiniteState();
        return cachedFiniteState;
    }

    private boolean checkProvablyFiniteState() {
        try (Context ctx = new Context()) {
            long digits = source.scopes().orElseThrow().decimalDigits();
            NumericEncoding numeric = new NumericEncoding(ctx, digits);
            TemporalTester probe = new TemporalTester(ctx, source, core, lowering, numeric, options, 0, true, low, high);
            SlotAllocator f0 = probe.frames.getFirst();

            List<Integer> unboundedIntSlots = new ArrayList<>();
            List<Integer> decimalSlots = new ArrayList<>();
            for (int i = 0; i < f0.slots.size(); i++) {
                Slot s = f0.slots.get(i);
                if (s.reference() == null) continue;
                switch (s.kind()) {
                    case OBJECT, BOOLEAN -> { /* finite candidate pool */ }
                    case INTEGER -> {
                        if (low == null || high == null) unboundedIntSlots.add(i);
                    }
                    case DECIMAL -> decimalSlots.add(i);
                    case REAL, DOUBLE, STRING -> { return false; }
                }
            }
            if (unboundedIntSlots.isEmpty() && decimalSlots.isEmpty()) return true;

            // Collect concrete literal bounds ONLY from model declarations and constraints
            // (never from assertions or objectives, so unrelated assertions cannot affect
            // whether the base model is provably finite-state).
            TreeSet<BigInteger> intLits = new TreeSet<>();
            TreeSet<BigInteger> decLits = new TreeSet<>();
            intLits.add(BigInteger.ZERO);
            decLits.add(BigInteger.ZERO);
            int scale = Math.toIntExact(digits);
            for (Ir.Element element : core.elements()) collectNumericLiterals(element, scale, intLits, decLits);

            BigInteger intLo = low != null ? low : intLits.first();
            BigInteger intHi = high != null ? high : intLits.last();
            BigInteger decLo = decLits.first();
            BigInteger decHi = decLits.last();

            // Fast path: verify the simultaneous global box bound holds at Base(0) AND is 1-inductive at Step(1).
            if (verifyGlobalBox(ctx, probe, numeric, unboundedIntSlots, intLo, intHi, decimalSlots, decLo, decHi)) {
                return true;
            }

            // Fallback: per-slot 1-inductive Houdini bound tightening over model literals, so one variable's
            // larger model constant (e.g. `limit := 10`) does not break another bounded counter (`0..3`).
            return verifyPerSlotBounds(ctx, probe, numeric, unboundedIntSlots, intLits, decimalSlots, decLits);
        } catch (UnsupportedModel | Z3Backend.Inconclusive | Z3Exception e) {
            return false;
        }
    }

    private boolean verifyGlobalBox(Context ctx, TemporalTester probe, NumericEncoding numeric,
            List<Integer> unboundedIntSlots, BigInteger intLo, BigInteger intHi,
            List<Integer> decimalSlots, BigInteger decLo, BigInteger decHi) {
        Solver initSolver = TemporalTester.newSolver(ctx, options);
        probe.assertModel(initSolver);
        BoolExpr box0 = boxBound(ctx, probe.frames.getFirst(), unboundedIntSlots, intLo, intHi, decimalSlots, decLo, decHi);
        initSolver.add(probe.not1(box0));
        if (TemporalTester.checkSat(initSolver, options)) return false;

        TemporalTester step = new TemporalTester(ctx, source, core, lowering, numeric, options, 1, false, low, high);
        Solver stepSolver = TemporalTester.newSolver(ctx, options);
        step.assertModel(stepSolver);
        BoolExpr stepBox0 = boxBound(ctx, step.frames.get(0), unboundedIntSlots, intLo, intHi, decimalSlots, decLo, decHi);
        BoolExpr stepBox1 = boxBound(ctx, step.frames.get(1), unboundedIntSlots, intLo, intHi, decimalSlots, decLo, decHi);
        stepSolver.add(stepBox0);
        stepSolver.add(step.not1(stepBox1));
        return !TemporalTester.checkSat(stepSolver, options);
    }

    private record SlotBoundCandidate(int slotIdx, boolean isLower, BigInteger value) {
        BoolExpr instantiate(Context ctx, SlotAllocator frame) {
            Slot s = frame.slots.get(slotIdx);
            IntExpr ref = (IntExpr) s.reference();
            IntExpr bound = ctx.mkInt(value.toString());
            return ctx.mkImplies(s.alive(), isLower ? ctx.mkGe(ref, bound) : ctx.mkLe(ref, bound));
        }
    }

    private boolean verifyPerSlotBounds(Context ctx, TemporalTester probe, NumericEncoding numeric,
            List<Integer> unboundedIntSlots, TreeSet<BigInteger> intLits,
            List<Integer> decimalSlots, TreeSet<BigInteger> decLits) {
        final int maxSlots = 16;
        final int maxLits = 16;
        if (unboundedIntSlots.size() + decimalSlots.size() > maxSlots) return false;
        List<BigInteger> intValues = boundedDistinct(intLits, maxLits);
        List<BigInteger> decValues = boundedDistinct(decLits, maxLits);

        List<SlotBoundCandidate> candidates = new ArrayList<>();
        for (int idx : unboundedIntSlots) {
            if (low == null) for (BigInteger v : intValues) candidates.add(new SlotBoundCandidate(idx, true, v));
            if (high == null) for (BigInteger v : intValues) candidates.add(new SlotBoundCandidate(idx, false, v));
        }
        for (int idx : decimalSlots) {
            for (BigInteger v : decValues) {
                candidates.add(new SlotBoundCandidate(idx, true, v));
                candidates.add(new SlotBoundCandidate(idx, false, v));
            }
        }
        if (candidates.isEmpty()) return false;

        // Prune at Base(0).
        List<SlotBoundCandidate> active = new ArrayList<>(candidates);
        Solver initSolver = TemporalTester.newSolver(ctx, options,
                TemporalTester.MAX_HOUDINI_TIMEOUT_MS, TemporalTester.MAX_HOUDINI_TIMEOUT_MS);
        probe.assertModel(initSolver);
        SlotAllocator f0 = probe.frames.getFirst();
        List<BoolExpr> exprs = new ArrayList<>(active.size());
        for (SlotBoundCandidate c : active) exprs.add(c.instantiate(ctx, f0));
        while (!active.isEmpty()) {
            EncodingBudget.check();
            List<BoolExpr> negs = new ArrayList<>(active.size());
            for (BoolExpr e : exprs) negs.add(probe.not1(e));
            initSolver.push();
            try {
                initSolver.add(probe.any(negs));
                if (!TemporalTester.checkSat(initSolver, options,
                        TemporalTester.MAX_HOUDINI_TIMEOUT_MS, TemporalTester.MAX_HOUDINI_TIMEOUT_MS)) break;
                Model model = initSolver.getModel();
                List<SlotBoundCandidate> nextActive = new ArrayList<>(active.size());
                List<BoolExpr> nextExprs = new ArrayList<>(exprs.size());
                int removed = 0;
                for (int i = 0; i < active.size(); i++) {
                    if (model.eval(exprs.get(i), true).isTrue()) {
                        nextActive.add(active.get(i));
                        nextExprs.add(exprs.get(i));
                    } else {
                        removed++;
                    }
                }
                if (removed == 0) return false;
                active = nextActive;
                exprs = nextExprs;
            } finally {
                initSolver.pop();
            }
        }
        if (!allSlotsBounded(active, unboundedIntSlots, decimalSlots)) return false;

        // Houdini Step(1) fixpoint.
        TemporalTester step = new TemporalTester(ctx, source, core, lowering, numeric, options, 1, false, low, high);
        Solver stepSolver = TemporalTester.newSolver(ctx, options,
                TemporalTester.MAX_HOUDINI_TIMEOUT_MS, TemporalTester.MAX_HOUDINI_TIMEOUT_MS);
        step.assertModel(stepSolver);
        SlotAllocator s0 = step.frames.get(0), s1 = step.frames.get(1);
        List<BoolExpr> exprs0 = new ArrayList<>(active.size());
        List<BoolExpr> exprs1 = new ArrayList<>(active.size());
        for (SlotBoundCandidate c : active) {
            exprs0.add(c.instantiate(ctx, s0));
            exprs1.add(c.instantiate(ctx, s1));
        }
        while (!active.isEmpty()) {
            EncodingBudget.check();
            List<BoolExpr> negs1 = new ArrayList<>(active.size());
            for (BoolExpr e : exprs1) negs1.add(step.not1(e));
            stepSolver.push();
            try {
                for (BoolExpr e : exprs0) stepSolver.add(e);
                stepSolver.add(step.any(negs1));
                if (!TemporalTester.checkSat(stepSolver, options,
                        TemporalTester.MAX_HOUDINI_TIMEOUT_MS, TemporalTester.MAX_HOUDINI_TIMEOUT_MS)) break;
                Model model = stepSolver.getModel();
                List<SlotBoundCandidate> nextActive = new ArrayList<>(active.size());
                List<BoolExpr> next0 = new ArrayList<>(exprs0.size());
                List<BoolExpr> next1 = new ArrayList<>(exprs1.size());
                int removed = 0;
                for (int i = 0; i < active.size(); i++) {
                    if (model.eval(exprs1.get(i), true).isTrue()) {
                        nextActive.add(active.get(i));
                        next0.add(exprs0.get(i));
                        next1.add(exprs1.get(i));
                    } else {
                        removed++;
                    }
                }
                if (removed == 0) return false;
                active = nextActive;
                exprs0 = next0;
                exprs1 = next1;
                if (!allSlotsBounded(active, unboundedIntSlots, decimalSlots)) return false;
            } finally {
                stepSolver.pop();
            }
        }
        return allSlotsBounded(active, unboundedIntSlots, decimalSlots);
    }

    private boolean allSlotsBounded(List<SlotBoundCandidate> active,
            List<Integer> unboundedIntSlots, List<Integer> decimalSlots) {
        Set<Integer> hasLower = new HashSet<>();
        Set<Integer> hasUpper = new HashSet<>();
        for (SlotBoundCandidate c : active) {
            if (c.isLower()) hasLower.add(c.slotIdx());
            else hasUpper.add(c.slotIdx());
        }
        for (int idx : unboundedIntSlots) {
            if (low == null && !hasLower.contains(idx)) return false;
            if (high == null && !hasUpper.contains(idx)) return false;
        }
        for (int idx : decimalSlots) {
            if (!hasLower.contains(idx) || !hasUpper.contains(idx)) return false;
        }
        return true;
    }

    private static List<BigInteger> boundedDistinct(TreeSet<BigInteger> sorted, int limit) {
        if (sorted.size() <= limit) return new ArrayList<>(sorted);
        List<BigInteger> all = new ArrayList<>(sorted);
        List<BigInteger> out = new ArrayList<>(limit);
        int half = limit / 2;
        out.addAll(all.subList(0, half));
        out.addAll(all.subList(all.size() - (limit - half), all.size()));
        return out;
    }

    private static BoolExpr boxBound(Context ctx, SlotAllocator frame,
            List<Integer> intSlots, BigInteger intLo, BigInteger intHi,
            List<Integer> decSlots, BigInteger decLo, BigInteger decHi) {
        List<BoolExpr> bounds = new ArrayList<>();
        IntExpr iLo = ctx.mkInt(intLo.toString());
        IntExpr iHi = ctx.mkInt(intHi.toString());
        for (int idx : intSlots) {
            Slot s = frame.slots.get(idx);
            IntExpr ref = (IntExpr) s.reference();
            bounds.add(ctx.mkImplies(s.alive(), ctx.mkAnd(ctx.mkGe(ref, iLo), ctx.mkLe(ref, iHi))));
        }
        IntExpr dLo = ctx.mkInt(decLo.toString());
        IntExpr dHi = ctx.mkInt(decHi.toString());
        for (int idx : decSlots) {
            Slot s = frame.slots.get(idx);
            IntExpr ref = (IntExpr) s.reference();
            bounds.add(ctx.mkImplies(s.alive(), ctx.mkAnd(ctx.mkGe(ref, dLo), ctx.mkLe(ref, dHi))));
        }
        return bounds.isEmpty() ? ctx.mkTrue() : ctx.mkAnd(bounds.toArray(BoolExpr[]::new));
    }

    private static void collectNumericLiterals(Ir.Node node, int decimalDigits,
            Set<BigInteger> intLits, Set<BigInteger> decLits) {
        if (node instanceof Ir.IntLit lit) {
            BigInteger v = BigInteger.valueOf(lit.value());
            intLits.add(v);
            decLits.add(BigDecimal.valueOf(lit.value()).movePointRight(decimalDigits).toBigIntegerExact());
            return;
        }
        if (node instanceof Ir.DecimalLit lit) {
            decLits.add(new BigDecimal(lit.text()).movePointRight(decimalDigits).toBigIntegerExact());
            return;
        }
        if (node instanceof Ir.Unary u && u.op() == Ir.UnaryOp.MINUS) {
            if (u.arg() instanceof Ir.IntLit lit) {
                BigInteger v = BigInteger.valueOf(lit.value()).negate();
                intLits.add(v);
                decLits.add(BigDecimal.valueOf(lit.value()).movePointRight(decimalDigits).toBigIntegerExact().negate());
                return;
            }
            if (u.arg() instanceof Ir.DecimalLit lit) {
                decLits.add(new BigDecimal(lit.text()).movePointRight(decimalDigits).toBigIntegerExact().negate());
                return;
            }
        }
        for (Ir.Node child : Core.children(node)) collectNumericLiterals(child, decimalDigits, intLits, decLits);
    }

    int baseCalls() { return baseCalls; }
    int stepCalls() { return stepCalls; }
    int spacerCalls() { return spacerCalls; }
    int checkedModelBaseDepth() { return checkedModelBaseDepth; }
    boolean knownHasRun() {
        return cachedModelFeasibility != null && cachedModelFeasibility.status() == ModelFeasibility.HAS_RUN;
    }

    /**
     * Records a certified {@link ModelFeasibility#HAS_RUN} witness established outside
     * {@link L2SChecker} (e.g., pure-safety lasso search or counterexample certification)
     * so subsequent {@code l2s} checks can skip redundant {@code NoInitPath} queries.
     */
    void recordKnownHasRun(FeasibilityResult hasRun) {
        if (hasRun != null && hasRun.status() == ModelFeasibility.HAS_RUN
                && (cachedModelFeasibility == null || cachedModelFeasibility.status() == ModelFeasibility.UNKNOWN)) {
            cachedModelFeasibility = hasRun;
        }
    }

    /**
     * Runs only the bounded {@code Base(0..maxDepth)} feasibility check ({@code NoInitPath} and
     * fair-lasso witness search), without invoking {@code Step(k)} or Spacer CHC. Progress is
     * cached incrementally across calls so increasing {@code maxDepth} resumes from
     * {@code checkedModelBaseDepth + 1}.
     */
    FeasibilityResult checkModelFeasibilityBounded(int maxDepth) {
        if (maxDepth < 1) throw new IllegalArgumentException("maxDepth must be at least 1");
        if (cachedModelFeasibility != null && cachedModelFeasibility.status() != ModelFeasibility.UNKNOWN) {
            return cachedModelFeasibility;
        }
        if (checkedModelBaseDepth >= maxDepth) {
            return cachedModelFeasibility != null ? cachedModelFeasibility
                    : FeasibilityResult.unknown(maxDepth, "no fair lasso found within depth " + maxDepth);
        }

        try {
            if (checkedModelBaseDepth < 0) {
                EncodingBudget.check();
                try (Context ctx = new Context()) {
                    L2SProduct p0 = buildProduct(ctx, null, false, 0, true);
                    Solver s0 = TemporalTester.newSolver(ctx, options);
                    p0.assertInto(s0);
                    if (!TemporalTester.checkSat(s0, options)) {
                        cachedModelFeasibility = FeasibilityResult.noRun(0,
                                "model has no infinite trace (NoInitPath at horizon 0)");
                        return cachedModelFeasibility;
                    }
                }
                checkedModelBaseDepth = 0;
            }

            for (int k = checkedModelBaseDepth + 1; k <= maxDepth; k++) {
                EncodingBudget.check();
                try (Context ctx = new Context()) {
                    L2SProduct base = buildProduct(ctx, null, false, k, true);
                    baseCalls++;
                    Solver solver = TemporalTester.newSolver(ctx, options);
                    base.assertInto(solver);
                    if (!TemporalTester.checkSat(solver, options)) {
                        cachedModelFeasibility = FeasibilityResult.noRun(k,
                                "model has no infinite trace (NoInitPath at horizon " + k + ")");
                        return cachedModelFeasibility;
                    }
                    if (!base.badLasso[k].isFalse()) {
                        solver.add(base.badLasso[k]);
                        if (TemporalTester.checkSat(solver, options)) {
                            Model model = solver.getModel();
                            Solution.Trace certified = base.decodeFairLasso(model, k, naming);
                            cachedModelFeasibility = FeasibilityResult.hasRun(k - 1, certified,
                                    "certified fair infinite lasso (l2s, cycle closed at step "
                                            + k + ", loop=" + certified.loopState() + ")");
                            return cachedModelFeasibility;
                        }
                    }
                }
                checkedModelBaseDepth = k;
            }

            if (cachedModelFeasibility == null || cachedModelFeasibility.status() == ModelFeasibility.UNKNOWN) {
                cachedModelFeasibility = FeasibilityResult.unknown(maxDepth,
                        "no fair lasso found within depth " + maxDepth);
            }
            return cachedModelFeasibility;
        } catch (UnsupportedModel u) {
            return FeasibilityResult.unknown(Math.max(0, checkedModelBaseDepth),
                    "unsupported construct for l2s verification: " + u.getMessage());
        } catch (Z3Backend.Inconclusive inc) {
            if (EncodingBudget.isExpired()) throw inc;
            return FeasibilityResult.unknown(Math.max(0, checkedModelBaseDepth), inc.getMessage());
        }
    }

    /**
     * Checks whether the base model itself has a fair infinite trace (cached per model).
     * Runs bounded {@code Base(0..maxDepth)} fair-lasso search first; only when no fair lasso
     * or {@code NoInitPath} is found up to {@code maxDepth} does a provably finite-state model
     * escalate to capped {@code l2s} {@code Step(1..2)} and Spacer CHC emptiness proving (at most
     * once per model).
     *
     * <p>Distinguishes three outcomes:
     * <ul>
     *   <li>{@link ModelFeasibility#HAS_RUN}: a certified fair infinite lasso of the model was found
     *       (sound on both finite-state and infinite-state models),</li>
     *   <li>{@link ModelFeasibility#NO_RUN}: no fair infinite trace exists, proved either by
     *       {@code NoInitPath} or by finite-state {@code l2s},</li>
     *   <li>{@link ModelFeasibility#UNKNOWN}: neither a fair lasso nor emptiness could be established
     *       within {@code maxDepth} and the solver/encoding time budgets (for example, an infinite-state
     *       model without a fair lasso, or a finite-state model whose emptiness check timed out).</li>
     * </ul>
     */
    FeasibilityResult checkModelFeasibility(int maxDepth) {
        if (maxDepth < 1) throw new IllegalArgumentException("maxDepth must be at least 1");
        if (cachedModelFeasibility != null && cachedModelFeasibility.status() != ModelFeasibility.UNKNOWN) {
            return cachedModelFeasibility;
        }

        FeasibilityResult bounded = checkModelFeasibilityBounded(maxDepth);
        if (bounded.status() != ModelFeasibility.UNKNOWN) {
            return bounded;
        }
        if (checkedModelEmptinessProof) {
            // If a prior Spacer call on a smaller maxDepth returned UNSUPPORTED (never on timeout
            // or refutation) and a larger maxDepth just extended Base, resume fallback Step(k)
            // over the newly verified Base horizon without re-invoking Spacer.
            int maxValidStep = Math.min(maxDepth, checkedModelBaseDepth);
            if (cachedModelSpacerOutcome == SpacerChcChecker.Outcome.UNSUPPORTED
                    && checkedModelStepDepth < maxValidStep) {
                try {
                    Result fallback = tryStepRange(null, false, checkedModelStepDepth + 1, maxValidStep);
                    checkedModelStepDepth = maxValidStep;
                    if (fallback != null && fallback.outcome() == Outcome.PROVED) {
                        cachedModelFeasibility = FeasibilityResult.noRun(fallback.depth(),
                                "model has no fair infinite trace (proved by finite-state l2s)");
                        return cachedModelFeasibility;
                    }
                } catch (UnsupportedModel u) {
                    return FeasibilityResult.unknown(maxDepth,
                            "unsupported construct for l2s verification: " + u.getMessage());
                } catch (Z3Backend.Inconclusive inc) {
                    if (EncodingBudget.isExpired()) throw inc;
                    return FeasibilityResult.unknown(maxDepth, inc.getMessage());
                }
            }
            return cachedModelFeasibility != null ? cachedModelFeasibility : bounded;
        }

        if (!isProvablyFiniteState()) {
            checkedModelEmptinessProof = true;
            cachedModelFeasibility = FeasibilityResult.unknown(maxDepth,
                    "no fair lasso found within depth " + maxDepth
                            + "; l2s emptiness proof requires a provably finite-state model");
            return cachedModelFeasibility;
        }

        SpacerChcChecker.Outcome[] spacerOutcomeOut = new SpacerChcChecker.Outcome[1];
        int[] maxStepCheckedOut = new int[1];
        Result proof = proveAfterBase(null, false, maxDepth, checkedModelBaseDepth,
                spacerOutcomeOut, maxStepCheckedOut);
        checkedModelEmptinessProof = true;
        cachedModelSpacerOutcome = spacerOutcomeOut[0];
        checkedModelStepDepth = Math.max(checkedModelStepDepth, maxStepCheckedOut[0]);
        cachedModelFeasibility = switch (proof.outcome()) {
            case PROVED -> FeasibilityResult.noRun(proof.depth(),
                    "model has no fair infinite trace (proved by finite-state l2s)");
            case VACUOUS_NO_RUN -> FeasibilityResult.noRun(proof.depth(), proof.detail());
            case CERTIFIED_FAIL -> FeasibilityResult.hasRun(proof.depth(), proof.certifiedTrace(), proof.detail());
            case INCONCLUSIVE -> FeasibilityResult.unknown(proof.depth(), proof.detail());
        };
        return cachedModelFeasibility;
    }

    /**
     * Finite-state only: uses Z3 Spacer CHC on the model-only {@code l2s} product to prove
     * that no infinite run exists even beyond bounded {@code NoInitPath} depth (cached per model).
     */
    boolean tryProveNoModelRunBySpacer() {
        if (cachedModelFeasibility != null) {
            if (cachedModelFeasibility.status() == ModelFeasibility.NO_RUN) return true;
            if (cachedModelFeasibility.status() == ModelFeasibility.HAS_RUN) return false;
        }
        if (checkedModelEmptinessProof) return false;
        if (!isProvablyFiniteState()) {
            checkedModelEmptinessProof = true;
            return false;
        }
        SpacerChcChecker.Outcome outcome = tryProveBySpacerStatus(null, false);
        checkedModelEmptinessProof = true;
        cachedModelSpacerOutcome = outcome;
        boolean proved = outcome == SpacerChcChecker.Outcome.PROVED;
        if (proved) {
            cachedModelFeasibility = FeasibilityResult.noRun(Math.max(0, checkedModelBaseDepth),
                    "model has no infinite trace (proved by finite-state l2s)");
        }
        return proved;
    }

    /**
     * Checks {@code assertion}'s {@code defined} (if {@code checkDefined}) or {@code truth}
     * property under exact Büchi fairness via Biere {@code l2s}. Runs bounded
     * {@code Base(0..maxDepth)} fair-lasso search before finite-state {@code Step(1..2)} and
     * Spacer CHC escalation, and deduplicates trivially always-violated assertions (such as
     * {@code assert [ 1 = 0 ]}) directly against cached model emptiness.
     */
    Result check(Ir.Assertion assertion, boolean checkDefined, int maxDepth) {
        if (maxDepth < 1) throw new IllegalArgumentException("maxDepth must be at least 1");
        if (cachedModelFeasibility != null && cachedModelFeasibility.status() == ModelFeasibility.NO_RUN) {
            return new Result(Outcome.VACUOUS_NO_RUN, cachedModelFeasibility.depth(), null,
                    cachedModelFeasibility.detail());
        }
        if (assertion == null) {
            FeasibilityResult feas = checkModelFeasibility(maxDepth);
            return switch (feas.status()) {
                case HAS_RUN -> new Result(Outcome.CERTIFIED_FAIL, feas.depth(), feas.witness(), feas.detail());
                case NO_RUN -> new Result(Outcome.VACUOUS_NO_RUN, feas.depth(), null, feas.detail());
                case UNKNOWN -> new Result(Outcome.INCONCLUSIVE, feas.depth(), null, feas.detail());
            };
        }
        try {
            if (isTriviallyEmptinessEquivalent(assertion, checkDefined)) {
                FeasibilityResult feas = checkModelFeasibility(maxDepth);
                String label = checkDefined
                        ? "certified fair infinite lasso witness where assertion is undefined at step 0"
                        : "certified fair infinite lasso counterexample";
                return switch (feas.status()) {
                    case NO_RUN -> new Result(Outcome.VACUOUS_NO_RUN, feas.depth(), null, feas.detail());
                    case HAS_RUN -> new Result(Outcome.CERTIFIED_FAIL, 0, feas.witness(),
                            label + " (" + feas.detail() + ")");
                    case UNKNOWN -> new Result(Outcome.INCONCLUSIVE, feas.depth(), null, feas.detail());
                };
            }
        } catch (UnsupportedModel u) {
            return new Result(Outcome.INCONCLUSIVE, 0, null,
                    "unsupported construct for l2s verification: " + u.getMessage());
        } catch (Z3Backend.Inconclusive inc) {
            if (EncodingBudget.isExpired()) throw inc;
            return new Result(Outcome.INCONCLUSIVE, 0, null, inc.getMessage());
        }
        return checkInternal(assertion, checkDefined, maxDepth);
    }

    /**
     * Sound syntactic check for assertions whose {@code L2SProduct} is reachability-equivalent to
     * model emptiness ({@code assertion == null}, {@code viol := True}): compiling the assertion
     * adds no temporal latches, fairness signals, or model clauses, and {@code viol[0]} simplifies
     * unconditionally to {@code true} (e.g., {@code assert [ 1 = 0 ]}, {@code assert [ !true ]},
     * or {@code assert [ 1 / 0 = 1 ]} in definedness mode).
     */
    private boolean isTriviallyEmptinessEquivalent(Ir.Assertion assertion, boolean checkDefined) {
        EncodingBudget.check();
        try (Context ctx = new Context()) {
            NumericEncoding numeric = new NumericEncoding(ctx, source.scopes().orElseThrow().decimalDigits());
            TemporalTester tester = new TemporalTester(ctx, source, core, lowering, numeric, options, 0, true, low, high);
            int modelLatches = tester.allLatches().size();
            int modelFair = tester.fairnessSignals().size();
            int modelInit = tester.initClauses().size();
            int modelState = tester.stateClauses().size();
            int modelStep = tester.stepClauses().size();
            boolean hadPrev = tester.usesCapturedPrevious();

            SlotAllocator first = tester.frames.getFirst();
            TemporalEncoding.Attached attached = TemporalEncoding.attached(assertion);
            List<Slot> contexts = attached.type() == null
                    ? List.of(first.root)
                    : first.extent(first.declarations.get(attached.type()));
            List<BoolExpr> viol0Parts = new ArrayList<>(contexts.size());
            for (Slot self : contexts) {
                FramePair fp = tester.compileFormula(attached.body(), self.id(), Map.of(), true, false);
                BoolExpr prop0 = checkDefined ? fp.defined()[0] : fp.truth()[0];
                BoolExpr present0 = tester.slotAlive(self.id(), 0);
                viol0Parts.add(tester.and2(present0, tester.not1(prop0)));
            }
            if (tester.allLatches().size() != modelLatches
                    || tester.fairnessSignals().size() != modelFair
                    || tester.initClauses().size() != modelInit
                    || tester.stateClauses().size() != modelState
                    || tester.stepClauses().size() != modelStep
                    || tester.usesCapturedPrevious() != hadPrev) {
                return false;
            }
            BoolExpr viol0 = tester.any(viol0Parts);
            return viol0.isTrue() || viol0.simplify().isTrue();
        }
    }

    private Result checkInternal(Ir.Assertion assertion, boolean checkDefined, int maxDepth) {
        if (maxDepth < 1) throw new IllegalArgumentException("maxDepth must be at least 1");

        try {
            // 1. Bounded Base(0..maxDepth): check NoInitPath (unless HAS_RUN is already certified)
            //    and search for a fair violating lasso across the full depth BEFORE Step / Spacer.
            boolean hasRun = knownHasRun();
            if (!hasRun) {
                EncodingBudget.check();
                try (Context ctx = new Context()) {
                    L2SProduct p0 = buildProduct(ctx, assertion, checkDefined, 0, true);
                    Solver s0 = TemporalTester.newSolver(ctx, options);
                    p0.assertInto(s0);
                    if (!TemporalTester.checkSat(s0, options)) {
                        cachedModelFeasibility = FeasibilityResult.noRun(0,
                                "model has no infinite trace (NoInitPath at horizon 0)");
                        return new Result(Outcome.VACUOUS_NO_RUN, 0, null,
                                "model has no infinite trace (NoInitPath at horizon 0)");
                    }
                }
            }

            int passedBaseDepth = 0;
            for (int k = 1; k <= maxDepth; k++) {
                EncodingBudget.check();
                try (Context ctx = new Context()) {
                    L2SProduct base = buildProduct(ctx, assertion, checkDefined, k, true);
                    baseCalls++;
                    Solver solver = TemporalTester.newSolver(ctx, options);
                    base.assertInto(solver);
                    if (!hasRun && !TemporalTester.checkSat(solver, options)) {
                        cachedModelFeasibility = FeasibilityResult.noRun(k,
                                "model has no infinite trace (NoInitPath at horizon " + k + ")");
                        return new Result(Outcome.VACUOUS_NO_RUN, k, null,
                                "model has no infinite trace (NoInitPath at horizon " + k + ")");
                    }
                    if (!base.badLasso[k].isFalse()) {
                        solver.add(base.badLasso[k]);
                        if (TemporalTester.checkSat(solver, options)) {
                            Model model = solver.getModel();
                            Solution.Trace certified = base.decodeFairLasso(model, k, naming);
                            String detail = "certified fair infinite lasso counterexample (l2s, cycle closed at step "
                                    + k + ", loop=" + certified.loopState() + ")";
                            recordKnownHasRun(FeasibilityResult.hasRun(k - 1, certified, detail));
                            return new Result(Outcome.CERTIFIED_FAIL, k - 1, certified, detail);
                        }
                    }
                }
                passedBaseDepth = k;
            }

            // 2. Finite-state only: capped l2s Step(1..PRE_SPACER_STEP_CAP) followed by Spacer CHC.
            if (!isProvablyFiniteState()) {
                return new Result(Outcome.INCONCLUSIVE, maxDepth, null,
                        "no fair lasso counterexample found within depth " + maxDepth
                                + "; l2s liveness proof requires a provably finite-state model");
            }
            return proveAfterBase(assertion, checkDefined, maxDepth, passedBaseDepth, null, null);
        } catch (UnsupportedModel u) {
            return new Result(Outcome.INCONCLUSIVE, 0, null,
                    "unsupported construct for l2s verification: " + u.getMessage());
        } catch (Z3Backend.Inconclusive inc) {
            if (EncodingBudget.isExpired()) throw inc;
            return new Result(Outcome.INCONCLUSIVE, 0, null, inc.getMessage());
        }
    }

    /**
     * Finite-state proof phase invoked only after bounded {@code Base} found no fair lasso:
     * runs capped {@code l2s} {@code Step(k)} for {@code k = 1 .. min(maxDepth, passedBaseDepth, PRE_SPACER_STEP_CAP)}
     * (preserving {@code BaseHolds k} soundness) and then escalates directly to Z3 Spacer CHC.
     * Only when Spacer reports {@link SpacerChcChecker.Outcome#UNSUPPORTED} (e.g., symbolic
     * nonlinear division outside Spacer's fragment, never on timeout or refutation) does it fall
     * back to deeper {@code Step(k)} up to {@code min(maxDepth, passedBaseDepth)}.
     */
    private Result proveAfterBase(Ir.Assertion assertion, boolean checkDefined, int maxDepth,
            int passedBaseDepth, SpacerChcChecker.Outcome[] spacerOutcomeOut, int[] maxStepCheckedOut) {
        try {
            int maxValidStep = Math.min(maxDepth, passedBaseDepth);
            int stepLimit = Math.min(maxValidStep, PRE_SPACER_STEP_CAP);
            try {
                Result provedStep = tryStepRange(assertion, checkDefined, 1, stepLimit);
                if (maxStepCheckedOut != null && stepLimit > 0) maxStepCheckedOut[0] = stepLimit;
                if (provedStep != null) return provedStep;
            } catch (Z3Backend.Inconclusive inc) {
                // If pre-Spacer Step(k) hits a per-check timeout/rlimit (not EncodingBudget),
                // still escalate to Spacer CHC which is independent of Step(k).
                if (EncodingBudget.isExpired()) throw inc;
            }

            SpacerChcChecker.Outcome spacerOutcome = tryProveBySpacerStatus(assertion, checkDefined);
            if (spacerOutcomeOut != null) spacerOutcomeOut[0] = spacerOutcome;
            if (spacerOutcome == SpacerChcChecker.Outcome.PROVED) {
                return new Result(Outcome.PROVED, maxDepth, null,
                        "proved by finite-state l2s Z3 Spacer CHC (IC3/PDR)");
            }
            if (spacerOutcome == SpacerChcChecker.Outcome.UNSUPPORTED && stepLimit < maxValidStep) {
                Result fallbackStep = tryStepRange(assertion, checkDefined, stepLimit + 1, maxValidStep);
                if (maxStepCheckedOut != null) maxStepCheckedOut[0] = maxValidStep;
                if (fallbackStep != null) return fallbackStep;
            }
            return new Result(Outcome.INCONCLUSIVE, maxDepth, null,
                    "finite-state l2s reached depth " + maxDepth + " without proof or fair lasso");
        } catch (UnsupportedModel u) {
            return new Result(Outcome.INCONCLUSIVE, 0, null,
                    "unsupported construct for l2s verification: " + u.getMessage());
        } catch (Z3Backend.Inconclusive inc) {
            if (EncodingBudget.isExpired()) throw inc;
            return new Result(Outcome.INCONCLUSIVE, 0, null, inc.getMessage());
        }
    }

    private Result tryStepRange(Ir.Assertion assertion, boolean checkDefined, int fromK, int toK) {
        for (int k = fromK; k <= toK; k++) {
            EncodingBudget.check();
            try (Context ctx = new Context()) {
                L2SProduct step = buildProduct(ctx, assertion, checkDefined, k, false);
                stepCalls++;
                Solver solver = TemporalTester.newSolver(ctx, options);
                step.assertInto(solver);
                solver.add(step.simplePath(k));
                for (int t = 0; t < k; t++) solver.add(step.tester.not1(step.badLasso[t]));
                solver.add(step.badLasso[k]);
                if (!TemporalTester.checkSat(solver, options)) {
                    return new Result(Outcome.PROVED, k, null,
                            "proved by finite-state l2s k-induction (k=" + k + ")");
                }
            }
        }
        return null;
    }

    /**
     * Finite-state only: encodes {@link L2SProduct} at {@code horizon = 1, anchoredAtInit = false}
     * via the shared {@link SpacerChcChecker#solveReachabilityStatus} engine.
     */
    private SpacerChcChecker.Outcome tryProveBySpacerStatus(Ir.Assertion assertion, boolean checkDefined) {
        EncodingBudget.check();
        spacerCalls++;
        try (Context ctx = new Context()) {
            L2SProduct prod = buildProduct(ctx, assertion, checkDefined, 1, false);
            List<Expr<?>> l2sVars0 = new ArrayList<>();
            List<Expr<?>> l2sVars1 = new ArrayList<>();
            prod.appendL2SStateVars(l2sVars0, l2sVars1);
            List<BoolExpr> l2sTrans = new ArrayList<>(prod.l2sStateClauses.size() + prod.l2sStepClauses.size());
            l2sTrans.addAll(prod.l2sStateClauses);
            l2sTrans.addAll(prod.l2sStepClauses);
            return SpacerChcChecker.solveReachabilityStatus(
                    prod.tester, l2sVars0, l2sVars1, prod.l2sInitClauses, l2sTrans,
                    prod.badLasso[0], null, "l2s_", options);
        } catch (Z3Exception | UnsupportedModel e) {
            EncodingBudget.check();
            return SpacerChcChecker.Outcome.UNSUPPORTED;
        }
    }

    private L2SProduct buildProduct(Context ctx, Ir.Assertion assertion, boolean checkDefined,
            int horizon, boolean anchoredAtInit) {
        NumericEncoding numeric = new NumericEncoding(ctx, source.scopes().orElseThrow().decimalDigits());
        TemporalTester tester = new TemporalTester(ctx, source, core, lowering, numeric, options, horizon, anchoredAtInit, low, high);
        return new L2SProduct(tester, assertion, checkDefined);
    }

    // ------------------------------------------------------------------
    // Biere l2s product transition system over a TemporalTester window
    // ------------------------------------------------------------------

    private static final class L2SProduct {
        final TemporalTester tester;
        final Context ctx;
        final int horizon;
        final BoolExpr[] saved;
        final BoolExpr[] seenViol;
        final BoolExpr[][] seenFair;
        final List<Integer> dynamicSlotIndices = new ArrayList<>();
        final BoolExpr[][] saveAlive;
        final Expr<?>[][] saveRef;
        final BoolExpr[][] saveLatch;
        final boolean hasCapturedPrev;
        final BoolExpr[] saveHasPrev;
        final BoolExpr[][] savePrevAlive;
        final Expr<?>[][] savePrevRef;

        final List<BoolExpr> l2sInitClauses = new ArrayList<>();
        final List<BoolExpr> l2sStateClauses = new ArrayList<>();
        final List<BoolExpr> l2sStepClauses = new ArrayList<>();
        final BoolExpr[] badLasso;

        L2SProduct(TemporalTester tester, Ir.Assertion assertion, boolean checkDefined) {
            this.tester = tester;
            this.ctx = tester.ctx;
            this.horizon = tester.horizon;

            SlotAllocator first = tester.frames.getFirst();
            BoolExpr[] viol = new BoolExpr[horizon + 1];
            if (assertion == null) {
                // Model-only fairness feasibility check: any fair lasso witnesses non-vacuity.
                for (int t = 0; t <= horizon; t++) viol[t] = ctx.mkTrue();
            } else {
                // Compile the assertion on the same TemporalTester so all its temporal testers
                // and Büchi fairness obligations join tester.allLatches() and tester.fairnessSignals().
                TemporalEncoding.Attached attached = TemporalEncoding.attached(assertion);
                List<Slot> contexts = attached.type() == null
                        ? List.of(first.root)
                        : first.extent(first.declarations.get(attached.type()));

                List<List<BoolExpr>> violByFrame = new ArrayList<>(horizon + 1);
                for (int t = 0; t <= horizon; t++) violByFrame.add(new ArrayList<>());
                for (Slot self : contexts) {
                    FramePair fp = tester.compileFormula(attached.body(), self.id(), Map.of(), true, false);
                    BoolExpr[] prop = checkDefined ? fp.defined() : fp.truth();
                    for (int t = 0; t <= horizon; t++) {
                        BoolExpr present = tester.slotAlive(self.id(), t);
                        violByFrame.get(t).add(tester.and2(present, tester.not1(prop[t])));
                    }
                }
                for (int t = 0; t <= horizon; t++) viol[t] = tester.any(violByFrame.get(t));
            }

            this.hasCapturedPrev = tester.usesCapturedPrevious();
            if (hasCapturedPrev && !tester.anchoredAtInit) tester.ensurePrevFrame0();

            // Identify non-static slots (static slots are already constant across all frames).
            for (int i = 0; i < first.slots.size(); i++) {
                Slot s = first.slots.get(i);
                if (!first.staticIds.contains(s.id())) dynamicSlotIndices.add(i);
            }

            List<BoolExpr[]> baseLatches = tester.allLatches();
            List<BoolExpr[]> fairSignals = tester.fairnessSignals();
            int numDyn = dynamicSlotIndices.size();
            int numLatches = baseLatches.size();
            int numFair = fairSignals.size();

            saved = freshBools("l2sSaved");
            seenViol = freshBools("l2sViol");
            seenFair = new BoolExpr[numFair][];
            for (int r = 0; r < numFair; r++) seenFair[r] = freshBools("l2sFair!" + r);

            saveAlive = new BoolExpr[numDyn][];
            saveRef = new Expr<?>[numDyn][];
            for (int d = 0; d < numDyn; d++) {
                Slot s = first.slots.get(dynamicSlotIndices.get(d));
                saveAlive[d] = freshBools("l2sSaveAl!" + s.id());
                saveRef[d] = s.reference() == null ? null : freshRefs("l2sSaveRef!" + s.id(), s.reference().getSort());
            }

            saveLatch = new BoolExpr[numLatches][];
            for (int j = 0; j < numLatches; j++) saveLatch[j] = freshBools("l2sSaveL!" + j);

            if (hasCapturedPrev) {
                saveHasPrev = freshBools("l2sSaveHP");
                savePrevAlive = new BoolExpr[numDyn][];
                savePrevRef = new Expr<?>[numDyn][];
                for (int d = 0; d < numDyn; d++) {
                    Slot s = first.slots.get(dynamicSlotIndices.get(d));
                    savePrevAlive[d] = freshBools("l2sSavePAl!" + s.id());
                    savePrevRef[d] = s.reference() == null ? null : freshRefs("l2sSavePRef!" + s.id(), s.reference().getSort());
                }
            } else {
                saveHasPrev = null;
                savePrevAlive = null;
                savePrevRef = null;
            }

            // Init clauses (t = 0): loop has not been saved yet, no violation/fairness seen yet.
            l2sInitClauses.add(tester.not1(saved[0]));
            l2sInitClauses.add(tester.not1(seenViol[0]));
            for (int r = 0; r < numFair; r++) l2sInitClauses.add(tester.not1(seenFair[r][0]));

            // State clauses (t = 0 .. horizon): canonicalize unobservable shadow state.
            for (int t = 0; t <= horizon; t++) {
                BoolExpr notSaved = tester.not1(saved[t]);
                for (int r = 0; r < numFair; r++)
                    l2sStateClauses.add(ctx.mkImplies(notSaved, tester.not1(seenFair[r][t])));
                for (int d = 0; d < numDyn; d++) {
                    Slot s = first.slots.get(dynamicSlotIndices.get(d));
                    l2sStateClauses.add(ctx.mkImplies(notSaved, tester.not1(saveAlive[d][t])));
                    if (saveRef[d] != null) {
                        Expr<?> def = defaultValue(ctx, s.kind());
                        l2sStateClauses.add(ctx.mkImplies(tester.not1(saveAlive[d][t]), ctx.mkEq(saveRef[d][t], def)));
                    }
                }
                for (int j = 0; j < numLatches; j++)
                    l2sStateClauses.add(ctx.mkImplies(notSaved, tester.not1(saveLatch[j][t])));
                if (hasCapturedPrev) {
                    l2sStateClauses.add(ctx.mkImplies(notSaved, tester.not1(saveHasPrev[t])));
                    BoolExpr noPrevSaved = tester.not1(saveHasPrev[t]);
                    for (int d = 0; d < numDyn; d++) {
                        Slot s = first.slots.get(dynamicSlotIndices.get(d));
                        l2sStateClauses.add(ctx.mkImplies(noPrevSaved, tester.not1(savePrevAlive[d][t])));
                        if (savePrevRef[d] != null) {
                            Expr<?> def = defaultValue(ctx, s.kind());
                            l2sStateClauses.add(ctx.mkImplies(tester.not1(savePrevAlive[d][t]), ctx.mkEq(savePrevRef[d][t], def)));
                        }
                    }
                }
            }

            // Step clauses (t = 0 .. horizon - 1): save at loop entry, hold savedState, accumulate viol & fair.
            for (int t = 0; t < horizon; t++) {
                l2sStepClauses.add(ctx.mkImplies(saved[t], saved[t + 1]));
                l2sStepClauses.add(ctx.mkIff(seenViol[t + 1], tester.or2(seenViol[t], viol[t])));

                BoolExpr saveNow = tester.and2(tester.not1(saved[t]), saved[t + 1]);
                BoolExpr keepSaved = saved[t];

                // Snapshot s_t on saveNow; hold savedState constant on keepSaved.
                SlotAllocator ft = tester.frames.get(t);
                for (int d = 0; d < numDyn; d++) {
                    Slot st = ft.slots.get(dynamicSlotIndices.get(d));
                    l2sStepClauses.add(ctx.mkImplies(saveNow, ctx.mkIff(saveAlive[d][t + 1], st.alive())));
                    l2sStepClauses.add(ctx.mkImplies(keepSaved, ctx.mkIff(saveAlive[d][t + 1], saveAlive[d][t])));
                    if (saveRef[d] != null) {
                        l2sStepClauses.add(ctx.mkImplies(tester.and2(saveNow, st.alive()),
                                ctx.mkEq(saveRef[d][t + 1], st.reference())));
                        l2sStepClauses.add(ctx.mkImplies(keepSaved, ctx.mkEq(saveRef[d][t + 1], saveRef[d][t])));
                    }
                }
                for (int j = 0; j < numLatches; j++) {
                    l2sStepClauses.add(ctx.mkImplies(saveNow, ctx.mkIff(saveLatch[j][t + 1], baseLatches.get(j)[t])));
                    l2sStepClauses.add(ctx.mkImplies(keepSaved, ctx.mkIff(saveLatch[j][t + 1], saveLatch[j][t])));
                }
                if (hasCapturedPrev) {
                    BoolExpr hpT = hasPrevExpr(t);
                    l2sStepClauses.add(ctx.mkImplies(saveNow, ctx.mkIff(saveHasPrev[t + 1], hpT)));
                    l2sStepClauses.add(ctx.mkImplies(keepSaved, ctx.mkIff(saveHasPrev[t + 1], saveHasPrev[t])));
                    SlotAllocator prevFrameT = prevFrameOrNull(t);
                    for (int d = 0; d < numDyn; d++) {
                        if (prevFrameT != null) {
                            Slot pt = prevFrameT.slots.get(dynamicSlotIndices.get(d));
                            l2sStepClauses.add(ctx.mkImplies(tester.and2(saveNow, hpT),
                                    ctx.mkIff(savePrevAlive[d][t + 1], pt.alive())));
                            if (savePrevRef[d] != null) {
                                l2sStepClauses.add(ctx.mkImplies(tester.and2(saveNow, tester.and2(hpT, pt.alive())),
                                        ctx.mkEq(savePrevRef[d][t + 1], pt.reference())));
                            }
                        }
                        l2sStepClauses.add(ctx.mkImplies(keepSaved, ctx.mkIff(savePrevAlive[d][t + 1], savePrevAlive[d][t])));
                        if (savePrevRef[d] != null) {
                            l2sStepClauses.add(ctx.mkImplies(keepSaved, ctx.mkEq(savePrevRef[d][t + 1], savePrevRef[d][t])));
                        }
                    }
                }

                // Accumulate every Büchi fairness obligation strictly inside the saved cycle [loop .. L].
                for (int r = 0; r < numFair; r++) {
                    BoolExpr frt = fairSignals.get(r)[t];
                    l2sStepClauses.add(ctx.mkImplies(saveNow, ctx.mkIff(seenFair[r][t + 1], frt)));
                    l2sStepClauses.add(ctx.mkImplies(keepSaved,
                            ctx.mkIff(seenFair[r][t + 1], tester.or2(seenFair[r][t], frt))));
                }
            }

            // Safety bad predicate BadLasso[t]: loop closed back to savedState /\ seenViol /\ all seenFair.
            badLasso = new BoolExpr[horizon + 1];
            for (int t = 0; t <= horizon; t++) {
                List<BoolExpr> parts = new ArrayList<>();
                parts.add(saved[t]);
                parts.add(seenViol[t]);
                for (int r = 0; r < numFair; r++) parts.add(seenFair[r][t]);

                SlotAllocator ft = tester.frames.get(t);
                for (int d = 0; d < numDyn; d++) {
                    Slot st = ft.slots.get(dynamicSlotIndices.get(d));
                    parts.add(ctx.mkIff(st.alive(), saveAlive[d][t]));
                    if (saveRef[d] != null) {
                        parts.add(ctx.mkImplies(st.alive(), ctx.mkEq(st.reference(), saveRef[d][t])));
                    }
                }
                for (int j = 0; j < numLatches; j++) {
                    parts.add(ctx.mkIff(baseLatches.get(j)[t], saveLatch[j][t]));
                }
                if (hasCapturedPrev) {
                    BoolExpr hpT = hasPrevExpr(t);
                    parts.add(ctx.mkIff(hpT, saveHasPrev[t]));
                    SlotAllocator prevFrameT = prevFrameOrNull(t);
                    if (prevFrameT != null) {
                        for (int d = 0; d < numDyn; d++) {
                            Slot pt = prevFrameT.slots.get(dynamicSlotIndices.get(d));
                            parts.add(ctx.mkImplies(hpT, ctx.mkIff(pt.alive(), savePrevAlive[d][t])));
                            if (savePrevRef[d] != null) {
                                parts.add(ctx.mkImplies(tester.and2(hpT, pt.alive()),
                                        ctx.mkEq(pt.reference(), savePrevRef[d][t])));
                            }
                        }
                    }
                }
                badLasso[t] = tester.all(parts);
            }
        }

        void assertInto(Solver solver) {
            tester.assertModel(solver);
            if (tester.anchoredAtInit) for (BoolExpr c : l2sInitClauses) solver.add(c);
            for (BoolExpr c : l2sStateClauses) solver.add(c);
            for (BoolExpr c : l2sStepClauses) solver.add(c);
        }

        BoolExpr simplePath(int lastIndex) {
            List<BoolExpr> neqs = new ArrayList<>();
            for (int i = 0; i < lastIndex; i++) {
                for (int j = i + 1; j <= lastIndex; j++) {
                    neqs.add(tester.not1(sameL2SState(i, j)));
                }
            }
            return tester.all(neqs);
        }

        private BoolExpr sameL2SState(int i, int j) {
            List<BoolExpr> eqs = new ArrayList<>();
            eqs.add(tester.sameObservableState(i, j, List.of()));
            eqs.add(ctx.mkIff(saved[i], saved[j]));
            eqs.add(ctx.mkIff(seenViol[i], seenViol[j]));
            for (BoolExpr[] sf : seenFair) eqs.add(ctx.mkIff(sf[i], sf[j]));
            for (int d = 0; d < saveAlive.length; d++) {
                eqs.add(ctx.mkIff(saveAlive[d][i], saveAlive[d][j]));
                if (saveRef[d] != null) eqs.add(ctx.mkEq(saveRef[d][i], saveRef[d][j]));
            }
            for (BoolExpr[] sl : saveLatch) eqs.add(ctx.mkIff(sl[i], sl[j]));
            if (hasCapturedPrev) {
                eqs.add(ctx.mkIff(saveHasPrev[i], saveHasPrev[j]));
                for (int d = 0; d < savePrevAlive.length; d++) {
                    eqs.add(ctx.mkIff(savePrevAlive[d][i], savePrevAlive[d][j]));
                    if (savePrevRef[d] != null) eqs.add(ctx.mkEq(savePrevRef[d][i], savePrevRef[d][j]));
                }
            }
            return tester.all(eqs);
        }

        void appendL2SStateVars(List<Expr<?>> vars0, List<Expr<?>> vars1) {
            vars0.add(saved[0]); vars1.add(saved[1]);
            vars0.add(seenViol[0]); vars1.add(seenViol[1]);
            for (BoolExpr[] sf : seenFair) { vars0.add(sf[0]); vars1.add(sf[1]); }
            for (int d = 0; d < saveAlive.length; d++) {
                vars0.add(saveAlive[d][0]); vars1.add(saveAlive[d][1]);
                if (saveRef[d] != null) { vars0.add(saveRef[d][0]); vars1.add(saveRef[d][1]); }
            }
            for (BoolExpr[] sl : saveLatch) { vars0.add(sl[0]); vars1.add(sl[1]); }
            if (hasCapturedPrev) {
                vars0.add(saveHasPrev[0]); vars1.add(saveHasPrev[1]);
                for (int d = 0; d < savePrevAlive.length; d++) {
                    vars0.add(savePrevAlive[d][0]); vars1.add(savePrevAlive[d][1]);
                    if (savePrevRef[d] != null) { vars0.add(savePrevRef[d][0]); vars1.add(savePrevRef[d][1]); }
                }
            }
        }

        Solution.Trace decodeFairLasso(Model model, int hitStep, Sugarer.Naming naming) {
            int loop = 0;
            for (int t = 0; t < hitStep; t++) {
                if (model.eval(saved[t], true).isFalse() && model.eval(saved[t + 1], true).isTrue()) {
                    loop = t;
                    break;
                }
            }
            List<ClaferModel> rawStates = tester.decodePrefix(model, hitStep - 1);
            return new Solution.Trace(Sugarer.sugarStates(naming, rawStates), loop);
        }

        private BoolExpr hasPrevExpr(int t) {
            if (t > 0) return ctx.mkTrue();
            return tester.anchoredAtInit ? ctx.mkFalse() : tester.ensureHasPrev0();
        }

        private SlotAllocator prevFrameOrNull(int t) {
            if (t > 0) return tester.frames.get(t - 1);
            return tester.anchoredAtInit ? null : tester.ensurePrevFrame0();
        }

        private BoolExpr[] freshBools(String prefix) {
            BoolExpr[] arr = new BoolExpr[horizon + 1];
            for (int t = 0; t <= horizon; t++) arr[t] = ctx.mkBoolConst(prefix + "@" + t);
            return arr;
        }

        private Expr<?>[] freshRefs(String prefix, Sort sort) {
            Expr<?>[] arr = new Expr<?>[horizon + 1];
            for (int t = 0; t <= horizon; t++) arr[t] = ctx.mkConst(prefix + "@" + t, sort);
            return arr;
        }

        private static Expr<?> defaultValue(Context ctx, Kind kind) {
            return switch (kind) {
                case INTEGER, DECIMAL, OBJECT -> ctx.mkInt(0);
                case REAL -> ctx.mkReal(0);
                case DOUBLE -> ctx.mkFP(0.0, ctx.mkFPSort64());
                case STRING -> ctx.mkString("");
                case BOOLEAN -> ctx.mkFalse();
            };
        }
    }
}
