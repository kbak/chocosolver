# Release 0.6.1 integration check

The pending Java fixes for [the release checklist](https://github.com/gsdlab/chocosolver/issues/85) have been checked together: PRs #83, #84, and #86–#95, including the stacked Z3 search changes. The combined implementation passes local verification and packaged CLI checks. [Cross-platform CI](https://github.com/kbak/chocosolver/actions/runs/49444551972) covers the same combined implementation.

The source changes merge cleanly. The benchmark documentation needs one manual resolution: retain both the corrected reference-uniqueness explanation from #84 and the scopes follow-up from #93.

Static differential checks validate decoded Z3 instances with Choco. Temporal checks compare satisfiability and assertions with Alloy and independently validate decoded traces and counterexamples. The bounded Choco corpus comparison matches the current release's outcomes and returned instances, including its existing scope/cycle diagnostics. The older 0.6.0 release also has matching bounded counts and outcomes; its instance text can differ because of subsequent string corrections and enumeration order.

All published case studies reproduce their expected complete optimal-instance counts. All seven AADL instances were also checked against Choco with the restored set-reference uniqueness constraints; each has optimal latency 10. WSAP retains the documented distinction between [86 distinct allocations and Choco's 226 labeled instances](wsap-conformance.md).

Times below are whole-process seconds, including startup, frontend work, compilation, enumeration and shutdown, with printing disabled. Trials use sequential fresh Java 21 processes on the same WSL host, a 4 GiB heap and 32 MiB stack, with no concurrent builds or tests. Each initial comparison has three repetitions. The [published case studies](https://github.com/gsdlab/ClaferCaseStudies/tree/034a07892a29803a94289f1b51491fd467a340c0) retain their original integer bounds and companion scopes, using only the existing primitive-reference syntax migration. Z3 uses the default optimization timeout of ten seconds **per solver check**, which is why a complete AADL run can take longer.

The Choco integration baseline has the current release's solver and frontend. The Z3 integration baseline is standalone [#95](https://github.com/gsdlab/chocosolver/pull/95). The older released Choco results provide historical context separately.

| Choco workload | Released 0.6.0 (s) | Current release (s) | Combined (s) |
| --- | ---: | ---: | ---: |
| driver † | 4.22 | 5.02 | 4.98 |
| presentation † | 8.93 | 8.63 | 8.58 |
| tsap | 0.61 | 0.61 | 0.61 |
| ssap | 0.56 | 0.56 | 0.56 |
| isap | 0.87 | 0.87 | 0.87 |
| wsap | 1.02 | 0.97 | 1.02 |
| aadl | 3.02 | 2.27 | 2.27 |
| two-window | 2.62 | 2.52 | 2.57 |

| Z3 workload | Standalone #95 (s) | Combined (s) | Optimal instances |
| --- | ---: | ---: | ---: |
| driver | 1.57 | 1.57 | 6 |
| presentation | 0.97 | 0.97 | 3 |
| tsap | 0.61 | 0.61 | 1 |
| ssap | 0.56 | 0.56 | 2 |
| isap | 1.22 | 1.22 | 192 |
| wsap | 1.62 | 1.77 | 86 |
| aadl | 27.62 | 28.63 | 7 |
| two-window | 4.87 | 4.92 | 5 |

The additional static and temporal controls agree on satisfiability, requested counts, objective vectors and exhaustion. They cover Linux, reference permutations, strings, linear arithmetic, complete Pareto fronts, multiple objectives, temporal bounds, past operators, and both explicit temporal-objective policies.

| Control | Before integration (s) | Combined (s) |
| --- | ---: | ---: |
| Choco doorLocks, first instance | 3.82 | 3.82 |
| Choco doorLocks, 300 instances | 7.18 | 7.18 |
| Choco powerWindow, first instance | 2.97 | 3.02 |
| Choco driverPowerWindow, first instance | 1.72 | 1.77 |
| Z3 scopes, 200 instances | 2.72 | 2.70 |
| Z3 Linux, first instance | 2.87 | 2.85 |
| Z3 front-200, complete Pareto front | 0.88 | 0.91 |
| Z3 cycle-32, bound 31 (UNSAT) | 4.13 | 4.16 |
| Z3 cycle-32, bound 32 (first trace) | 4.58 | 4.46 |

† Driver and presentation use the additional five matched repetitions for the current-release/combined columns, with randomized build order, identical input paths and search-progress collection. These supersede the apparent differences in the initial three-run sample. Both builds show cold-process timing variation; the driver variation occurs mostly before enumeration starts. Removing individual fixes did not consistently remove it. The matched comparisons reproduce all six and three optima respectively, with comparable search times. Released 0.6.0 remains historical context from the initial three-run protocol.

The [individual case-study measurements](release-integration-cases.csv) and [control measurements](release-integration-controls.csv) retain the repetitions and outcomes. These are checks on the selected workloads, not a guarantee that every model has unchanged runtime.

The prepared Java fixture cleanup also passes full local verification and packaged CLI checks against the current [compiler #134](https://github.com/gsdlab/clafer/pull/134), including its regenerated string and captured-let fixtures. After that compiler change is accepted, update the compiler fixture pin and remove the legacy string adapter together. The existing pin still needs that adapter. Recheck compatibility if the compiler changes during review.

The remaining AADL opportunity is its initial native Optimize attempt: it can consume the default check budget before the exact solver fallback finds and certifies an optimum. Any follow-up should preserve independent dominance certification and check the effect on other objective workloads; reducing this cost is separate from the successful default-timeout completion in #95.
