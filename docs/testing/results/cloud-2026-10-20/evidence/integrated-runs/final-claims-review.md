# Final claims review

Review time: 2026-10-20 16:45 UTC. Read-only inspection of completed artifacts and the working report; no workload, source edit, signal or process inspection. The final spread 32/200/600 run was still active at review time. This review does not pre-approve its outcome.

## Corrections required before delivery

1. **Opening short-run summary is stale.** “500连接未执行” is now false. A 500/25/20 affinity run with four shards executed and was invalid. A 250/25/20 affinity run with two shards passed. Keep these as distinct client/rate/duration tuples; do not combine them into 250 clients at 200 updates/s or a long-term 250-client capacity claim.
2. **500-shard failure is scheduling validity, not ELU.** Maximum worker ELU was 0.84435, below 0.85. Worker 1/3 scheduling p95 was 66.10/61.76 ms; merged p95 was 60.51 ms, exceeding 50 ms. Remote apply p95 was 103.54 ms, also beyond the 100 ms SLO. Report `OVERLOADED_OR_INVALID`, 500 eventual receipts but 499 inside the window, and no capacity pass. `raw-load/durable-checks.json` is `[]`: client validation passed, but independent final PostgreSQL validation was not executed after the invalid status. Do not claim full PG consistency for this run.
3. **Canceled snapshot supplement needs an explicit row/exception.** `load-spread-hot16-50-120-snapshot` was canceled with tool exit 130; no final supervisor/lifecycle result exists. Its graceful supervisor cleanup is unverified. Version-matched runtime/PID-namespace teardown evidence and the same-operation probe support no residual owned processes, not a successful supervisor cleanup record. Never use fresh-exec `ps` absence as proof. Cite `cancelled-supplement-runtime-teardown.md` and keep this exception out of any “every run cleanup_verified=true” claim.
4. **Narrow routing-audit coverage.** Current wording “全历史审计仅该轮异常” exceeds `routing-audit.json`: its declared scope is 20 explicitly completed short runs, with 19 valid placements and one invalid, excluding the then-active 120-second run and later runs. Say “当时20轮已完成短测审计中仅这一轮异常”; later runs have their own placement/gate evidence.
5. **Narrow the bottleneck conclusion.** “首个限制在发压器有效性，而非整机内存停止线” should explicitly refer to the high-tier short-load experiments. A different long attempt did hit the authorized 2 GiB tree-RSS stop. These are different limiting conditions, neither a demonstrated backend throughput ceiling.
6. **Update optimization item 1 from future-only wording.** The bounded sharded test driver has now been implemented and sanity-tested, with a valid 250/25/20 result and invalid 500/25/20 result. This is a test-tool capability change, not a measured percentage improvement in application throughput. No same-environment old-implementation comparison supports a performance-gain percentage.
7. **Do not label all original requirements complete.** Real MQ deletion/revocation, real discovery, browser rendering/IndexedDB, cross-host network and storage HA remain outside coverage. Two conditional JUnit skips remain skips. The final clean spread run, even if successful, does not retroactively repair the affinity wrapper failure or finish those untested requirements.

## Claims independently confirmed

- **291 distinct successful checks is correct.** Deduplicating successful Java XML testcase `(classname, name)` across the selected final-success directories yields **286**, plus codec TAP **5**. There are exactly two excluded conditional skips in the content group. A naive directory sum produces 352 Java testcase entries because core-extra retains the prior 16 and loopback retains the prior 50; the report correctly does not sum them. Loads and tool self-checks must remain separate from this count.
- **Original routing failure is not an affinity pass.** The old 100/100/60 report has no placement and a silent direct fallback; the saved audit identifies the actual 50+50 distribution. The repaired rerun records all 100 on node 0. Keep the original consistency observations, but withdraw routing/capacity comparisons under the false affinity label.
- **2 GiB protective stop is accurately distinguished.** `load-spread-hot16-50-600/monitor/result.json`: `ABORTED`, `TREE_RSS_LIMIT`, 595.567 supervisor seconds, 2050.078 MiB peak, cleanup verified. This is not a completed 600-second measurement or a backend failure. User-authorized 4 GiB later runs retain the 3/10 GiB available-memory/disk reserves.
- **100/100/600 original-driver baseline is a clean valid pass.** Outer/lifecycle/validity/SLO and cleanup evidence agree. All 60,000 measured receipts arrived within the window; PG verifies 60,500 including warmup; 100 clients and all expected deliveries verified. Remote p95/p99 28.27/58.26 ms; durable p95 984.38 ms; driver ELU 0.675; drain 0.867 s; all ten minute SLO checks pass. Peak tree RSS 3.039 GiB, minimum available 5.893 GiB. No direct final snapshot_seq convergence observation was recorded. RSS growth prevents an indefinite-memory-plateau claim; see its baseline-analysis.md.
- **32/200/600 affinity wrapper exception is correctly retained.** Report, PG checks, snapshot metadata and SLO passed; direct observation shows snapshot_seq=archived_seq=121000. Lifecycle reason explicitly records phase exit 127; outer command is `COMMAND_FAILED` with wrapper return 99. Do not confuse those two exit layers or promote the round to clean PASS. Owned leaders/ports and outer tree cleanup are verified.
- **250/25/20 two-shard pass is supported.** Outer PASS, validity and SLO pass; all 500 measured receipts inside window; PG verifies 625 including warmup; all 250 clients verified. Maximum worker ELU 0.55966, merged scheduling p95 10.58 ms, remote p95/p99 42.11/84.72 ms, durable p95 1009.36 ms. This is one short run, not a capacity ceiling or sustained 250-user high-frequency result.
- The original 100/200/60 affinity short pass accepted 11,996 of 12,000 inside the measured window, with all 12,000 eventually acknowledged. If the final table reports counts, label these two fields separately; do not borrow the 100/100/600 “all inside window” wording.
- `git diff aa93985..ad86d896 -- */src/main/*` is empty. The “no business implementation modification” statement is consistent with the reviewed revision. Earlier runs used their recorded historical revisions, not automatically the final ad86d896 revision.

## Final spread run and delivery gate

Do not fill in the active run from partial metrics. After it ends, require the actual supervisor result, lifecycle result, tool_integrity_verified, full-tree cleanup, validity/SLO, per-minute backlog/freshness review, PG durable checks and optional snapshot observation. Preserve any failed status instead of inferring a pass from Maven alone. If the final run fails, deliver the completed results plus the exact remaining limitation; do not extend testing beyond the parent's stopping instruction.

The final report should distinguish tested source SHA `ad86d89611d6654b620d08e08f5290c3fb3f1d84` from any later evidence-only archive commit, verify the deliverable/bundle exists before claiming attachment, and exclude credentials, private JWT keys, mutable database directories and tool caches from the deliverable.

## Evidence inspected

- FINAL-REPORT-WORKING.md; load-source-versions.json; routing-audit.json.
- Completed raw-load reports, gates, durable-checks, snapshots and supervisor/lifecycle results for the named runs.
- Selected final-success Surefire XML directories under historical evidence/conservative-runs and integrated-runs; codec-unit/command.log TAP summary.
- cancelled-supplement-runtime-teardown.md and affinity wrapper-failure-analysis.md.

No modification was made to the working report or any running source/dependency.
