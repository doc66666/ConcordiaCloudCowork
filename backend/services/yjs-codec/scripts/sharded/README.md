> 验证后状态（2026-10-20 UTC）：下文是验证前设计记录。此版本已通过13个离线与3个进程生命周期测试，真实100/100/20及250/25/20两分片场景通过；500/25/20四分片因调度门槛无效。详见 docs/testing/results/cloud-2026-10-20/README.md。主动运行中worker-crash方案未执行。

# Bounded multi-process load-generator candidate

Status: candidate outside the repository, not deployed or load-tested. The source and test files were written while the original driver baseline was active; no tests, syntax checks, services or workloads were run by the author at that time. Review and run the commands below only when the parent permits it. Existing application and test assertions were not edited.

## What is preserved

The Yjs payload construction, protocol framing/CRC, every receiver's real Y.Doc, binary identity/payload/contiguous sequence validation, every APPLIED after application, APPENDED receipt checks, own-connection first covering PROGRESS, independent full-history materialized-text equality, presence messages and per-turn socket corking follow `cluster-load.mjs` observed at commit `8c85ea18e438a8fcdb26c3dbb9dedc68f6b2731a`.

The one global slot schedule is not divided into independent per-worker rates. Slot k belongs to client k % clients, and is due at sharedStart + k * 1000 / globalRate. Unique UUIDs and writer IDs are global. Worker ownership is clientIndex % workers. Every worker reconstructs the complete deterministic payload manifest, while owning only its clients' Y.Docs and sockets.

All JOINs are globally serialized before timing. Resolver index+port and router's connection-order arrays must agree. Actual backend identity, not worker identity, determines cross-node samples. Requested routing cannot fall back to direct.

There is no per-update IPC. Each receiver stores apply-finished monotonic timestamps by global slot; sender timestamps are merged afterward. Every receive must have an actual preceding send, and observed delivery server sequences must match sender receipts. Linux same-host hrtime clocks are verified against seven coordinator/worker IPC brackets per worker before and after timing; raw evidence is retained. Unsupported platform/endianness fails closed.

All workers share future start, warmup boundary, fixed measurement end and absolute drain deadline (measurementEnd + 60 seconds). Worker phase lateness >50 ms invalidates the result. The measured accepted-within-window count now uses the exact fixed common end, not a delayed loop-completion timestamp. This definition is recorded in the report and should be noted in comparisons.

Every worker, including receiver-only workers, reports measured CPU/ELU/loop delay/RSS. Any worker ELU >0.85, worker or merged schedule p95 >50 ms, non-finite/missing metrics, phase skew, missing worker/route/client/sequence/text/durable evidence or metrics-scrape error invalidates the whole case. CPU/RSS totals and maximum worker saturation are labeled separately. No average worker p95 becomes a global percentile.

Raw Float64 series are merged with bounded chunk sorting and a k-way nearest-rank merge, AFTER all worker processes exit. There is NO external-sort subprocess. Sorting remains in the capped coordinator, therefore in the same supervised tree. Raw observations remain on disk; temporary sorted chunks are removed after use.

## Process and resource boundaries

- One coordinator, exactly 2 or 4 forked Node processes. No detached process and no worker_threads. Each child receives UV_THREADPOOL_SIZE=1 and --v8-pool-size=1.
- Coordinator must have explicit --max-old-space-size=128/192/256; proposed Java integration always uses 256.
- Workers default to 256 MiB old-space. Only explicit 256 or 384 MiB are accepted. Never automatically retry with a larger heap or extra worker.
- 2×256 + coordinator256 = 768 MiB old-space caps. 4×384 + coordinator256 = 1,792 MiB old-space caps. These are NOT RSS bounds. Native memory, typed arrays, retained CRDT state, sockets, JVMs, Redis, PostgreSQL and codec still count under the outer approved total-tree cap (currently 4 GiB), free-memory and disk guards. Fit is unproven.
- Hard candidate limits: at most 20,000,000 receiver/update observations and a conservative generated-payload estimate <=128 MiB, plus original scalar maxima (500 clients, 900 s, 2,000 aggregate updates/s). Unlike the original >128-client special guard, this candidate supports longer 250/500-client runs only within those bounds; that is permission to represent a plan, NOT permission to execute it or evidence of capacity.
- A sparse fatal-error message aborts all shards immediately. Diagnostic evidence is collected best-effort without declaring partial counts complete. Parent IPC loss makes workers close sockets and exit. The coordinator waits for every child exit before publishing success; a spawn error, crash, missing artifact or incomplete cleanup is invalid.
- The outer supervisor must own coordinator and descendants from startup. Do not detach, move processes outside it, increase limits or omit sort/verification phases from resource observation.

## Integration proposal

See `java-integration.patch`, an unapplied minimal patch to DocumentClusterLoadTest. Its default candidate location is `../yjs-codec/scripts/sharded/cluster-load-sharded.mjs`; all modules may be copied into that `sharded/` directory. Dependency resolution supports both this repository subdirectory and the current outside-repository candidate location. Original driver remains the default. Explicit flags:

```
-Dload.driver=sharded
-Dload.shards=2
-Dload.worker-heap-mib=256
-Dload.sharded-script=/workspace/scratch/3c22ec760083/concordia-cloud-concurrency-20261020T140113Z/tools/sharded-candidate/cluster-load-sharded.mjs
```

Use 4 and/or 384 only for an explicitly selected plan under the same supervisor. No application changes. The Java fixture's fresh database/Redis scope, actual backend/codec lifecycle, PG row-count/snapshot/text checks and cleanup remain authoritative. A client-side PROGRESS assertion is not a direct PG commit measurement or a substitute for those PG checks. Existing check-cloud-result still rejects driver-invalid cases because their status is not PASSED. Check the new workerCleanup/lifecycle evidence as well.

Do not point the candidate at an active or completed fixture to "try it". It opens sockets and writes updates when invoked with a live config. Only a fresh fixture created by the owning lifecycle may invoke it.

## No-service verification commands (NOT RUN by author)

After the parent permits lightweight validation, with existing Node 22 and dependencies, no installation:

```
CANDIDATE=/workspace/scratch/3c22ec760083/concordia-cloud-concurrency-20261020T140113Z/tools/sharded-candidate
NODE=/workspace/scratch/3c22ec760083/concordia-cloud-concurrency-20261020T140113Z/tools/node22/bin/node
mkdir -p "$CANDIDATE/validation"
for f in "$CANDIDATE"/*.mjs; do "$NODE" --check "$f" || exit; done
"$NODE" --max-old-space-size=192 --test "$CANDIDATE/candidate.test.mjs" > "$CANDIDATE/validation/offline-unit.log" 2>&1
"$NODE" --max-old-space-size=128 --test "$CANDIDATE/lifecycle.test.mjs" > "$CANDIDATE/validation/process-lifecycle.log" 2>&1
```

`candidate.test.mjs`: 13 offline fixtures, no child processes/listeners/services. Covers exact percentile ties/empty/multiple chunks, deterministic full Yjs history, frame corruption, routing fail-closed, exact merged counts, max-worker gate, missing per-worker metric, missing receiver, sequence mismatch, receive-before-send and wrong durable-watermark attribution, plus multiple documents with uneven four-worker slot counts.

`lifecycle.test.mjs`: 3 tests, only 2 bounded Node children at once; no listeners/services/load. Covers clock brackets, orderly child shutdown, nonzero exit when owning IPC disappears, and initialized fatal-error/incomplete raw-diagnostic preservation without any sockets. Run it under the same resource supervisor as any other process validation.

Still required before long use: parent-reviewed fault injection for worker crash during a tiny active case, coordinator SIGTERM/SIGKILL/IPC loss, one delayed worker and one malformed frame; verify no orphan sockets/processes and no false PASSED. These require a fresh bounded real fixture and are not claimed by the no-service tests.

## Minimal real validation sequence, after review

1. Keep the current original-driver 100/100/600 baseline untouched. Parent also plans the historical 32/200/600 failure tier with the current original driver; this candidate does not replace it.
2. Fresh known 100 clients / 100 total updates/s / 20 s case, 2 shards ×256 MiB, each requested route separately. Preserve warmup, every-client checks, PG durable verification, actual-placement audit and total-tree cleanup. If the 2-shard heap/driver gate fails, retain the failed evidence, do not silently retry.
3. If valid, compare a separately labeled 4-shard run at the same 100/100 short plan only when selected by parent. Count checks: with 5 s warmup, 2,500 sends/PG updates, 250,000 deliveries, 198,000 measured remote samples; spread cross count comes from actual placement (for 50/50 nodes, 100,000 measured cross samples).
4. Only after those checks, 250 then 500 clients at 25 TOTAL updates/s, 20 s, one route at a time. For 5 s warmup: 625 total updates/PG rows; 156,250 or 312,500 total deliveries; 124,500 or 249,500 measured remote samples. All 250/500 client texts and durable watermarks must validate, and all worker gates must pass.
5. Do not infer capacity uplift or a backend ceiling from these driver changes. Long 32/200 and genuine Core flows remain separate evidence; all these load plans still use controlled/mock Core identity.

## Outstanding limits

No actual service run or offline test has yet established runtime correctness of this candidate. Most code is reused protocol/payload logic but orchestration and merge are new; therefore candidate success must first be compared against known small true-fixture results. No tuning of application queues, archiving cadence, durability semantics or assertions is included.


## One bounded active-worker crash check (suggestion only; not executed)

Use a separate fresh 100-client / 100-total-updates-per-second / 5-second measured + 5-second warmup fixture (or 20 seconds if launch timing warrants), 2 shards ×256 MiB, one chosen route. No application changes or generator fault hook are needed. Keep a small observer/wrapper inside the same outer supervised command tree.

1. Select the coordinator by the exact candidate script path AND exact fresh config pathname containing this fixture's scope. Record PID and Linux /proc start-time ticks. Enumerate only its direct children whose argv names this candidate's worker.mjs, and bind the selected worker's PID/start ticks/PPID. Never select a process solely by a generic Node name or by an old PID.
2. Wait with a finite deadline for this case's `common-clock.json`. The file is created before timing and records shared Linux monotonic milliseconds. Schedule the one injection at `measurementStartMs + 2000`, requiring the fresh coordinator and selected worker to still match PID/start-ticks/ancestry and the time to remain before `measurementEndMs - 1000`. If those checks fail, abort the injection rather than killing another process.
3. Send exactly one SIGKILL to that owned worker. Save an injection JSON containing scope/config path, coordinator and worker PID/start ticks, intended and actual monotonic time, signal and result. No other service/process may be targeted. This is an intentional worker-loss test, not backend overload.
4. Let the existing controller and outer lifecycle finish their bounded cleanup. Expected outcome: nonzero coordinator/Maven status, case status FAILED (never PASSED), killed worker recorded with SIGKILL, available surviving-worker diagnostics retained, missing worker counts explicitly incomplete rather than zero-filled, all workerLifecycle entries exited, workerCleanup.completed=true, Java fixture cleanup complete and outer supervisor verifies no owned process/port remains.
5. Count this fault fixture as successful only after the expected invalidation AND complete cleanup are verified. Do not treat the expected Maven/outer command failure as a failed capacity tier or as an excuse to skip cleanup. Do not retry the killed-worker test automatically. Original evidence is retained.

Coordinator SIGKILL/host-loss coverage remains a disclosed limitation, not a prerequisite to expanding this tool project indefinitely. The parent intends this one active-worker crash fixture before formal 250/500-client short runs.
