# Final spread 32/200/600 stability review

Run: `load-spread-hot32-200-600-4g`; scope `it-b74048ec-330f-40`; tested source `ad86d89611d6654b620d08e08f5290c3fb3f1d84`. Read-only review of completed artifacts; no new test was started.

## Report-ready conclusion

**This single ten-minute spread run cleanly passed correctness, driver-validity, per-minute latency, resource, immutable-tool and cleanup checks.** The 32 real Node/Yjs clients were split 16+16 across two collaboration JVMs. All 120,000 measured updates were received inside the measured window; PostgreSQL independently verified all 121,000 updates including warmup, and all 32 client documents matched. No sustained archive backlog was observed. After sending stopped, drain completed in 0.914 s; final direct read-only PG metadata confirmed snapshot_seq=archived_seq=121000, without forced compaction.

This is evidence for the tested ten-minute single-host workload, not an indefinite memory plateau, maximum capacity, or full production-authentication/MQ/browser workload.

## Archive and snapshot trends

All lag entries are the maximum across nodes per scrape, not a sum of duplicated watermarks. Minutes start after the five-second warmup. Snapshot gauges are periodically refreshed and are not contemporaneous direct metadata reads.

| Measured seconds | Archive p95 / max / last | Snapshot min / max / last |
|---|---:|---:|
| 0–60 | 191 / 201 / 96 | 0 / 1131 / 852 |
| 60–120 | 190 / 201 / 49 | 841 / 2121 / 1673 |
| 120–180 | 194 / 202 / 95 | 1510 / 1673 / 1510 |
| 180–240 | 184 / 204 / 128 | 1295 / 1971 / 1971 |
| 240–300 | 190 / 202 / 127 | 1687 / 1971 / 1687 |
| 300–360 | 196 / 202 / 102 | 1044 / 1687 / 1044 |
| 360–420 | 192 / 200 / 145 | 1044 / 2092 / 1917 |
| 420–480 | 194 / 201 / 129 | 1288 / 1917 / 1288 |
| 480–540 | 193 / 197 / 142 | 1288 / 2114 / 1488 |
| 540–600 | 193 / 202 / 128 | 1045 / 1488 / 1045 |

- Archive minute peaks stay between 197 and 204 updates, approximately one second of arrivals, with no accumulating trend. Final scrape at measured +602.747 s records archive lag=0, delivery lag=0 and pending-write bytes=0 on **both** nodes. During traffic there was a transient delivery-lag peak of 34 and pending-write peak of 900 bytes; therefore do not describe every instant as queue-free.
- Snapshot save-call counters reach 44 and 15 on the two nodes. Combined observed call intervals are 9.973–11.981 s, median 10.009 s. This demonstrates ongoing processing, while the counter itself counts calls rather than guaranteed successful commits. Sample-success is always 1; maximum store-sample age is 29.948 s.
- Final periodic snapshot gauges still show 1045 and 160 updates, but are 19.50 and 13.71 seconds old. They must not override the later direct metadata observation, and must not be added together.
- snapshot-convergence.json records a first read-only observation at 16:53:30.348062241Z with document 10, snapshotSeq=121000, archivedSeq=121000, deleted=false and recoveryId="0". Observation started at 16:53:30.331709129Z, after loadReportFinishedAt=16:53:30.118Z. The first query saw complete convergence after 0.0164 s of **observation**; that is not a measurement of time from stopping writes to snapshot catch-up. The bounded observer finished PASSED in 0.0211 s, before the final durableSnapshot helper.

## Resource growth and limits

RSS values below are MiB at matched supervisor timestamps, not generator-minute boundaries. They include native allocations and shared mappings; summed PostgreSQL RSS may count shared pages repeatedly.

| Supervisor seconds | Whole tree | Two application JVMs | Original driver | Codec Node |
|---|---:|---:|---:|---:|
| 60.132 | 1852.2 | 648.9 | 198.7 | 137.7 |
| 120.243 | 1996.7 | 679.5 | 258.0 | 171.5 |
| 299.591 | 2451.3 | 724.5 | 576.9 | 220.1 |
| 600.165 | 3113.0 | 799.4 | 964.1 | 305.0 |

- Whole-tree peak 3426.7 MiB (3.346 GiB) is below the explicit 4096 MiB stop. Minimum host MemAvailable 5.610 GiB (>3); minimum disk free 23.753 GiB (>10). Data+temporary peak 267.9 MiB (<1024).
- Driver measured-end RSS is 991.4 MiB; sampled driver peak is 1270.6 MiB. Driver observations/Y.Doc histories are retained by the original tool, consistent with its dominant growth contribution, but not a proof that every byte is expected. Applications and codec also grow. No memory plateau or unlimited-duration stability claim is supported.
- Whole-tree peak occurs at supervisor +640.245 s. The original generator lacks an exact measured-start wall timestamp, so do not precisely assign this peak to sending versus post-measurement aggregation. Per-minute resource and traffic origins differ.

## Latency, validity and cleanup

- Remote apply p95/p99 13.923/26.704 ms; cross-JVM apply p95/p99 14.032/26.942 ms. Remote sample count 3,720,000; cross-JVM subset 1,920,000. Durable PROGRESS-notification p95 972.285 ms, not pure SQL commit latency.
- All ten minute windows satisfy remote p95≤100 ms, p99≤250 ms and durable p95≤2000 ms. Worst minute remote p95=16.167 ms; worst minute p99=83.125 ms; maximum minute durable p95=977.785 ms. The latter-minute tail rise remains within the unchanged thresholds, not evidence of uniform instantaneous latency.
- Driver ELU=0.3091, CPU=0.3728 cores, scheduling p95=0.685 ms; no metrics scrape errors, protocol errors, missing sends, unacknowledged updates or unexpected closes. Original timer scheduling can record small negative delays; do not reinterpret those as negative transport latency.
- Final drain=0.913593 s (<60). Outer PASS/exit 0/cleanup_verified=true; lifecycle PASS, tool_integrity_verified=true, all owned leaders reaped, owned ports released, cleanup_errors empty. raw-load/cleanup.json and both validity/SLO gates also pass.

## Necessary limitations

1. Only one 600-second run at this exact spread configuration; no repetition-derived confidence interval or old-version speedup percentage.
2. Same-host loopback, controlled ticket/Core permissions, actual Redis/PG/codec and collaboration processes. No browser rendering, real MQ/discovery, cross-host network or storage-HA claim.
3. Sampling is not cgroup enforcement and can miss subsecond resource peaks. Continuing RSS growth precludes claiming indefinite steady state.
4. This clean spread result does not convert the earlier affinity wrapper-exit-127 run, canceled supplement, invalid driver rounds or routed-config failure into clean passes.

Sources: minute-analysis.json; raw-load/report.json, 0-hot32-200-metrics.json, snapshot-convergence.json, durable-checks.json and cleanup.json; monitor/command.json, result.json and resources.jsonl; lifecycle-result.json. Historical PID roles are identified from ready files, generator.log and recorded parent trees only; no live PID action was taken.
