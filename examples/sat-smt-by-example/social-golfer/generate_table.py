"""Generate Social Golfer Problem (SSBE Ch. 11) table models and schedules for all 53 remaining cases."""
from __future__ import annotations

import ast
import importlib.util
import json
import tarfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent


def _load_sgp_gen():
    spec = importlib.util.spec_from_file_location("_social_golfer_generate", ROOT / "generate.py")
    mod = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(mod)
    return mod


sgp_gen = _load_sgp_gen()

# 9 cases marked '?' (>24h timeout in Kissat) with no published schedule in results.tar
# and not an affine plane AG(2, q). (6-6-4 and 6-6-7 are UNSAT by Tarry's 1901 theorem.)
UNSOLVED_OPEN_CASES = (
    "6-4-7", "6-6-4", "6-6-7", "7-3-10", "7-4-9", "8-3-11", "8-4-9", "8-4-10", "9-4-11",
)

# 4 cases marked '?' (>24h timeout in Kissat) that admit exact algebraic affine-plane AG(2, q) schedules.
ALGEBRAIC_AG2_CASES = (
    ("7-7-7", 7, 7),
    ("7-7-8", 7, 8),
    ("8-8-9", 8, 9),
    ("9-9-10", 9, 10),
)

# Table cases where free synthesis (without witness) succeeds within 60s in Clafer Choco.
FREE_SYNTH_CASES = {
    "3-2-5", "3-3-4", "4-2-7", "4-3-4", "4-4-4", "4-4-5",
    "5-2-9", "6-2-11", "5-3-7", "5-5-6", "6-6-3", "8-2-15", "6-4-5", "9-9-3",
}


def _gf_ops(q: int):
    if q == 7:
        return (lambda a, b: (a + b) % 7), (lambda a, b: (a * b) % 7)
    if q == 8:
        def add8(a, b):
            return a ^ b

        def mul8(a, b):
            r = 0
            for _ in range(3):
                if b & 1:
                    r ^= a
                hi = a & 4
                a = (a << 1) & 7
                if hi:
                    a ^= 3
                b >>= 1
            return r

        return add8, mul8
    if q == 9:
        def add9(u, v):
            a1, b1 = divmod(u, 3)
            a2, b2 = divmod(v, 3)
            return 3 * ((a1 + a2) % 3) + ((b1 + b2) % 3)

        def mul9(u, v):
            a1, b1 = divmod(u, 3)
            a2, b2 = divmod(v, 3)
            return 3 * ((a1 * a2 - b1 * b2) % 3) + ((a1 * b2 + b1 * a2) % 3)

        return add9, mul9
    raise ValueError(q)


def build_ag2_schedule(q: int, weeks: int) -> list[list[list[int]]]:
    add, mul = _gf_ops(q)
    sched: list[list[list[int]]] = []
    # Week 1: vertical lines x = c
    sched.append([[c * q + y + 1 for y in range(q)] for c in range(q)])
    # Weeks 2..q+1: slope m lines y = m*x + b
    for m in range(q):
        wk = [sorted(x * q + add(mul(m, x), b) + 1 for x in range(q)) for b in range(q)]
        wk.sort()
        sched.append(wk)
    sched.sort(key=lambda wk: wk[0][1])
    return sched[:weeks]


def check_symmetry_holds(schedule: list[list[list[int]]]) -> bool:
    # Matches social-golfer/generate.py symmetry predicates:
    # 1. players sorted within each group
    # 2. groups sorted by first player within each week
    # 3. weeks ordered by second player of group 1 (group containing player 1)
    for wk in schedule:
        for grp in wk:
            if grp != sorted(grp):
                return False
        firsts = [grp[0] for grp in wk]
        if firsts != sorted(firsts):
            return False
    w_keys = [wk[0][1] for wk in schedule]
    return w_keys == sorted(w_keys)


def extract_table_schedules(tar_path: Path, pending_cases: list[str]) -> dict[str, dict]:
    out: dict[str, dict] = {}
    with tarfile.open(tar_path) as tf:
        names = set(tf.getnames())
        for case in pending_cases:
            found = None
            for pref in ("with symm", "without symm"):
                nm = f"{pref}/{case}.solution"
                if nm in names:
                    txt = tf.extractfile(nm).read().decode("utf-8", "replace")
                    if "* week 1" in txt:
                        wks = [ast.literal_eval(l.strip()) for l in txt.splitlines() if l.strip().startswith("[[")]
                        found = (wks, pref)
                        break
            if found is not None:
                wks, pref = found
                # Canonicalize internal group/week ordering without changing player identities
                # while recording whether the verbatim schedule already satisfies generate.py symmetry.
                sym = check_symmetry_holds(wks)
                G, P, W = map(int, case.split("-"))
                out[case] = {
                    "groups": G,
                    "players": P,
                    "weeks": W,
                    "source": f"results.tar:{pref}/{case}.solution",
                    "symmetry": sym,
                    "free_synth": case in FREE_SYNTH_CASES,
                    "schedule": wks,
                }
    for case, q, weeks in ALGEBRAIC_AG2_CASES:
        if case in pending_cases:
            wks = build_ag2_schedule(q, weeks)
            out[case] = {
                "groups": q,
                "players": q,
                "weeks": weeks,
                "source": f"algebraic:AG(2,{q})",
                "symmetry": check_symmetry_holds(wks),
                "free_synth": False,
                "schedule": wks,
            }
    for case in UNSOLVED_OPEN_CASES:
        if case in pending_cases:
            G, P, W = map(int, case.split("-"))
            out[case] = {
                "groups": G,
                "players": P,
                "weeks": W,
                "source": "open-24h-kissat" if case not in ("6-6-4", "6-6-7") else "unsat-tarry-36-officers",
                "symmetry": True,
                "free_synth": True,
                "schedule": None,
            }
    return out


def generate_table_files(schedules_path: Path | None = None, out_dir: Path | None = None) -> dict[str, str]:
    sp = schedules_path or (ROOT / "table_schedules.json")
    data = json.loads(sp.read_text())
    files: dict[str, str] = {}
    for case, info in sorted(data.items()):
        G, P, W = info["groups"], info["players"], info["weeks"]
        sym = info["symmetry"]
        base_name = f"{case}.cfr"
        files[base_name] = sgp_gen.model(G, P, W, symmetry=sym)
        if info.get("schedule") is not None:
            files[f"{case}-witness.cfr"] = sgp_gen.witness_model(base_name, info["schedule"])
    if out_dir is not None:
        out_dir.mkdir(parents=True, exist_ok=True)
        for name, text in files.items():
            (out_dir / name).write_text(text)
    return files


if __name__ == "__main__":
    # Build table_schedules.json from local results.tar + traceability.json if needed, then emit table/*.cfr
    study = ROOT.parent
    tr = json.loads((study / "traceability.json").read_text())
    cases = [
        e["id"].removeprefix("chapter.11.case.")
        for e in tr["entries"]
        if e["id"].startswith("chapter.11.case.") and e["id"] not in (
            "chapter.11.case.2-2-3", "chapter.11.case.5-4-5", "chapter.11.case.7-3-9"
        )
    ]
    tar_p = study.parents[1] / "target/sat-smt-study/native/SGP/results.tar"
    if tar_p.exists() and not (ROOT / "table_schedules.json").exists():
        scheds = extract_table_schedules(tar_p, cases)
        (ROOT / "table_schedules.json").write_text(json.dumps(scheds, indent=2) + "\n")
        print(f"Wrote table_schedules.json ({len(scheds)} cases)")
    emitted = generate_table_files(ROOT / "table_schedules.json", ROOT / "table")
    print(f"Generated {len(emitted)} files in social-golfer/table/")
