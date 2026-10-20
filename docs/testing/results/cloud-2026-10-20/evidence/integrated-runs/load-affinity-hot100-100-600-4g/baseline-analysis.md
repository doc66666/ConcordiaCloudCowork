# 100 clients × 100 updates/s × 600 s baseline analysis

Run: `load-affinity-hot100-100-600-4g`; scope `it-8a603c40-cf70-4a`. Read-only analysis of completed evidence; no services or loads started.

## Conclusion

**Valid PASS for this ten-minute affinity workload.** All 60,000 measured updates were sent and acknowledged inside the measured window; 60,500 including warmup were validated against PostgreSQL durable state/text. All 100 client documents and 6,050,000 deliveries were verified. No error, unexpected close, unacknowledged update or metrics-sample error occurred. All ten per-minute remote p95/p99 and durable p95 checks passed.

This is not proof of indefinite memory stability, cross-node fanout capacity, or final derived-snapshot convergence. All 100 clients were actually routed to node 0; node 1 remained a real running peer/background worker. Controlled ticket/mock Core, no production UI/gateway/MQ claim.

## Per-minute backlog and snapshot activity

Minutes below begin at measured traffic start, after five seconds of warmup. Lag columns use the maximum node value at each scrape, never the sum of duplicated store gauges. Archive lag is updates; snapshot lag is archived updates not yet represented by the sampled snapshot. Snapshot-save counts are distinct process call-counter increments, not duplicated watermarks.

| Measured seconds | Archive p95 / max / last | Snapshot min / max / last | Observed saveSnapshot calls |
|---|---:|---:|---:|
| 0–60 | 88 / 97 / 37 | 0 / 764 / 755 | 6 |
| 60–120 | 92 / 99 / 33 | 626 / 755 / 626 | 6 |
| 120–180 | 95 / 101 / 78 | 527 / 626 / 529 | 6 |
| 180–240 | 94 / 99 / 40 | 521 / 535 / 521 | 6 |
| 240–300 | 94 / 98 / 1 | 313 / 937 / 937 | 5 |
| 300–360 | 101 / 103 / 79 | 835 / 940 / 835 | 6 |
| 360–420 | 96 / 102 / 32 | 730 / 838 / 730 | 6 |
| 420–480 | 96 / 100 / 46 | 632 / 948 / 948 | 6 |
| 480–540 | 94 / 108 / 66 | 824 / 948 / 824 | 6 |
| 540–600 | 93 / 100 / 21 | 615 / 824 / 615 | 6 |

- Archive lag stays in an approximately one-second band (minute maxima 97–108), rather than accumulating. Final sampled archive/delivery lag and pending-write bytes are all zero. During traffic the maximum sampled delivery lag is 7; maximum pending-write bytes 473.
- Combined snapshot call counters reach 60 (27 on node 0, 33 on node 1), including one warmup call. Observed calls recur every 10.00–11.06 seconds (median 10.03), transferring between nodes without a combined cadence gap. Persistently bounded snapshot lag, while 60,500 updates accumulate, supports ongoing snapshot advancement rather than a stuck snapshot.
- Caveat: the timer records saveSnapshot calls regardless of boolean outcome; it is not itself a committed-snapshot counter. Store gauges refresh about every 30 seconds, despite one-second scraping. Sample-success remained 1 and maximum observed age was 29.98 s. The final two snapshot lags are 615 and 205, with ages 20.12 and 14.06 s, so they are neither simultaneous metadata values nor proof of final catch-up.
- No snapshot-convergence.json exists for this baseline. durable-checks.json verifies snapshot-plus-tail materialization through sequence 60,500, not that stored snapshot_seq itself reached 60,500. The separately authorized direct metadata observation is still needed for that stronger claim.

## Resource growth

The following are sampled RSS peaks in MiB, grouped by **supervisor elapsed minute**, not load minute. Startup and final validation are included. Component peaks can occur at different samples and must not be summed to recreate a simultaneous total. RSS sums include shared mappings, particularly PostgreSQL; they are the guard accounting metric, not unique physical memory.

| Supervisor seconds | Whole tree | Two collaboration JVMs | Original driver | Codec + esbuild | PostgreSQL tree |
|---|---:|---:|---:|---:|---:|
| 0–60 | 1860.2 | 655.6 | 197.3 | 152.1 | 243.2 |
| 60–120 | 1945.4 | 659.1 | 251.6 | 155.3 | 255.2 |
| 120–180 | 2042.3 | 669.1 | 310.6 | 171.7 | 262.3 |
| 180–240 | 2129.6 | 677.4 | 377.0 | 178.5 | 269.3 |
| 240–300 | 2273.5 | 700.8 | 478.1 | 196.8 | 276.5 |
| 300–360 | 2387.9 | 731.2 | 522.8 | 204.4 | 297.0 |
| 360–420 | 2499.7 | 742.1 | 595.0 | 243.2 | 316.0 |
| 420–480 | 2590.3 | 748.1 | 667.0 | 225.1 | 333.0 |
| 480–540 | 2771.6 | 779.4 | 744.8 | 270.5 | 341.6 |
| 540–600 | 2886.0 | 809.8 | 835.3 | 261.0 | 351.9 |
| 600–650 | 3111.8 | 810.6 | 1069.5 | 273.9 | 377.9 |

- At supervisor 60.147 s versus 600.297 s, the tree grew 1856.7→2885.8 MiB: collaboration JVMs 649.6→810.2, driver 197.3→835.3, codec+esbuild 140.6→252.9, PostgreSQL sum 243.2→351.9. Maven + Surefire + router stayed about 599→601 MiB. The driver is the dominant growth component, consistent with its retained per-update/per-receiver latency observations and Y.Doc histories, but that attribution does not prove every byte is expected.
- Whole-tree peak is 3111.8 MiB (3.039 GiB) at supervisor 632.359 s; driver peak 1069.5 MiB. The driver measured-window report records 868.5 MiB. There is no exact measured-start wall timestamp, so the resource peak cannot be precisely assigned to sending versus post-measurement sorting from these artifacts alone.
- Application RSS also rises; do not call it flat or declare absence of leaks. Node 0 old-gen sampled first/last/max is 54.5/48.0/74.9 MiB; node 1 is 50.0/83.4/122.4 MiB. This does not show monotonic live-heap accumulation comparable to driver retention, but ten minutes is insufficient to establish a long-run memory plateau.
- Explicit RSS stop budget: 4096 MiB. Minimum host MemAvailable 5.893 GiB (>3), minimum disk free 24.662 GiB (>10). Data+temporary peak 173.9 MiB (<1024). Largest monitored log 1.071 MiB (<32), including historical target logs. All stop lines and both cleanup verifications passed.

## Final drain and latency evidence

- Sending window: 599.99998 measured seconds. Drain after sending: **0.86717 s**, below 60 s. Final metric scrape at measured +603.906 s shows archive/delivery lag zero. PostgreSQL durable-checks.json verifies document 10 and 60,500 updates; cleanup.json completed=true, outer cleanup_verified=true, and lifecycle owned leaders reaped/ports released=true with no cleanup errors.
- Overall remote apply p95/p99: 28.27/58.26 ms; durable notification p95: 984.38 ms. The worst minute is 420–480 s: remote p95/p99 50.58/176.91 ms, still below 100/250 ms. All minute durable p95 values are 974.01–993.28 ms (<2000). There is a transient tail increase, not persistent worsening; individual remote maximum is 616.39 ms, which the percentile gate does not prohibit.
- Driver ELU 0.675, CPU 0.722 cores, scheduling p95 9.69 ms meet validity limits. Minute accepted counts are eventual counts attributed to originating slots, not completion-time buckets; the separate acceptedWithinWindow=60,000 proves whole-window acceptance here.

## Remaining limits, not failed assertions

1. Final stored snapshot_seq convergence remains unproven for this baseline; keep the bounded direct-metadata supplement separate from its timing results.
2. Continued RSS growth, largely driver-side, prevents extrapolating this pass to arbitrarily longer runs. A sharded driver must independently preserve correctness and validity checks before replacing this baseline.
3. Affinity isolates same-node hot-document fanout. Cross-node spread, multi-document behavior, and production authentication/MQ need their own evidence.

## Sources

- minute-analysis.json; raw-load/report.json and 0-hot100-100-metrics.json.
- raw-load/durable-checks.json, cleanup.json, node-0-ready.json, node-1-ready.json, router-ready.json and generator.log (historical role/PID mapping only; no live PID actions).
- monitor/command.json, result.json and resources.jsonl; lifecycle-events.jsonl, lifecycle-resources.jsonl and lifecycle-result.json.
- ProcessCollaborationNode.java saveSnapshot instrumentation records calls; no direct successful snapshot-sequence series is present.
