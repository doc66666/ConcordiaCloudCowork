# Optional bounded receiver batching candidate

Status: candidate only, not applied to the repository, not executed. Activate only after the unchanged 500-client/50-update/s baseline actually fails its driver gates and that run has fully exited/cleaned up. No application, protocol, payload, client identity, routing, rate, deadline, merge-percentile or supervisor-limit change is proposed.

## Files and exact scope

- `receive-batcher.mjs`: one new test-tool helper, next-turn scheduling and bounded per-receiver FIFO.
- `worker.patch`: minimal patch against `backend/services/yjs-codec/scripts/sharded/worker.mjs`.
- `worker.mjs`: complete patched worker for review, not a directly runnable standalone program here (its unchanged sibling `shared.mjs` remains in the repository).
- `receive-batcher.test.mjs`: 17 deterministic offline test cases; no services, sockets, child workload or load generation.
- `source.json`: original/candidate worker SHA-256 and status. Compare original hash before applying; never overwrite a changed or running source.

## Semantics and limits

Each receiver queues at most 8 original frames and 64 KiB, counting each 64-byte frame header. A full batch is synchronously flushed; byte pressure flushes existing items before accepting the new validated frame. One oversized frame fails closed. A single worker-level `setImmediate` flushes already-received FIFO work; there is no timer, artificial hold or minimum batch size. The normal callback checks a 2 ms work budget after each bounded receiver transaction, not a hard interruption of Yjs. Forced sender/heartbeat/drain/finalization flushes are synchronous and may exceed that budget.

The existing header/document/sender/client-sequence/CRC/exact-payload checks execute before admission. The helper separately reserves each peer's enqueued sequence and pending slot, and a worker-wide global slot-to-server-sequence mapping. Applied sequence, receive timestamps and counters advance only after the full outer `Y.transact(doc, ..., null, false)` returns. Every original payload still passes through `Y.applyUpdate` in order; no `mergeUpdates`, dropped/sampled frame or identity change occurs. Every original sequence gets its own ordered APPLIED enqueue. A non-OPEN socket or send exception invalidates the worker; it cannot increment APPLIED on a silent no-op.

All members of one batch receive the same conservative completion timestamp, after outer transaction setup, all payload applications, cleanup and observers. This includes queue delay in end-to-end apply latency. Flush before a local sender preapply occurs before readiness, backpressure and lateness checks and `sentAt`, so its scheduling cost is not hidden. Each peer is also flushed before heartbeat relative-position reads. Receipt and PROGRESS timestamps stay at their original text-frame handling points. Successful drain and final text validation require no queued/in-flight work, retaining the common absolute drain deadline.

An apply/cleanup exception is terminal: Yjs does not roll back and the helper never retries. Fatal/diagnostic/shutdown closure cancels callbacks and discards pending work only on the already-invalid/terminating path. A retained stale callback cannot apply or ACK after closure. Open-state checks after transaction/commit/capacity-flush callbacks prevent post-close accounting or negative queue counters.

## Measurement labeling

`worker-report.json` adds `receiveBatching` with batch-size histogram, transaction count, queue count/byte high-water marks, queue waiting mean/max and discarded/pending counters. `clientApply.calls` remains original payload count; `totalMs` includes the complete outer transaction once, and `meanMs` is its amortized per-payload cost. Do not describe this as a per-call eager apply time. The unchanged merged report retains exact raw latency percentiles/counts and existing worst-worker gates, but does not copy these new worker metadata fields. Label the run explicitly as `bounded-receive-batching-8` in comparison artifacts and retain every raw worker report. No percentile is averaged or approximated.

Benefits are unproven. At 50/s a receiver averages one arrival per 20 ms; most next-turn batches may contain one payload. Require the histogram to demonstrate actual coalescing. Do not introduce wait time to manufacture larger batches. Normal event-loop and forced flush CPU remains subject to existing ELU, scheduling, elapsed-window, process-tree RSS and free-memory gates.

## Parent-supervised validation only

The following are suggested commands for the outer supervisor, not commands executed during preparation:

```sh
BASE=/workspace/scratch/3c22ec760083/concordia-cloud-concurrency-20261020T140113Z
CANDIDATE="$BASE/tools/phase3-batching-candidate"
NODE="$BASE/tools/node22/bin/node"
export SHARDED_CODEC_ROOT="$BASE/repo/backend/services/yjs-codec"
"$NODE" --check "$CANDIDATE/receive-batcher.mjs"
"$NODE" --check "$CANDIDATE/worker.mjs"
"$NODE" --check "$CANDIDATE/receive-batcher.test.mjs"
"$NODE" --max-old-space-size=128 --test "$CANDIDATE/receive-batcher.test.mjs"
```

Fixtures cover post-cleanup completion/ACK order; 8-frame and byte bounds; pending/committed duplicates, gaps and cross-receiver conflicts; server order differing from slot order; fair next-turn yielding; forced flush ordering; apply and cleanup failures; stale callbacks; async/reentrant rejection; close-from-transaction/commit; real pinned Yjs mixed multi-writer text/state-vector/full-update/relative-position equality including sender preapply and echo; existing CRC rejection; and explicit worker integration boundaries.

Remaining before any activation: all 17 fixtures and syntax checks must pass under the same supervisor; the existing 13 candidate + 3 lifecycle checks should remain green; compare source hash and statically review this patch. Then, and only between stopped runs, add the helper alongside the worker and apply the patch. Freeze both files with the next run's existing source manifest/guard. Do not apply or change any source while an active run references it.

A real validation still needs every receiver's final text, every payload and APPLIED count, independent PG durability, exact merged percentiles, worst-worker ELU/schedule gates, actual routing and complete cleanup. A tiny fixture cannot establish performance. Retest the same 500/50 scenario before raising the rate, retain the failed unmodified baseline, and change no payload/topology/safety threshold to obtain a pass.

## Alternative process-count note

16 workers × 128 MiB + controller 256 MiB has the same 2.25 GiB potential old-space total as 8 × 256 + 256. It is not equal RSS: eight extra Node runtimes/native heaps/thread stacks and full global sample-history copies add memory; smaller per-worker heaps may increase GC. Total Yjs work is not reduced. Consider this only if completed evidence shows worker-local ELU saturation with actual aggregate CPU and RSS headroom, and keep every worker gate and the 4 GiB tree supervisor. 16 × 192 + 256 instead permits 3.25 GiB old-space alone and is not recommended for this fixture budget.
