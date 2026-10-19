// Summarize saved samples; never read or mutate live services.
import { readFile, writeFile } from 'node:fs/promises';
import path from 'node:path';
const directory = path.resolve(process.argv[2]);
const report = JSON.parse(await readFile(path.join(directory, 'report.json'), 'utf8'));
const sum = (snapshot, name, labels = []) => snapshot.nodes.reduce((n, node) => n +
  Object.entries(node).filter(([k]) => (k.startsWith(`${name}{`) || k === name) && labels.every(l => k.includes(l)))
    .reduce((total, [, v]) => total + v, 0), 0);
const maxValue = (snapshots, name, labels = []) => Math.max(0, ...snapshots.flatMap(s => s.nodes.flatMap(node =>
  Object.entries(node).filter(([k]) => (k.startsWith(`${name}{`) || k === name) && labels.every(l => k.includes(l))).map(([, v]) => v))));
const summary = { scope: report.scope, startedAt: report.startedAt, finishedAt: report.finishedAt,
  routing:report.routing??'direct',wakeup:report.wakeup??false,
  nodes: report.nodes.length, nodeConfiguration: report.nodes.map(n => n.configuration ?? null), limitations: report.limitations, cases: [] };
for (const [i, result] of report.cases.entries()) {
  const all = JSON.parse(await readFile(path.join(directory, `${i}-${result.name}-metrics.json`), 'utf8'));
  const steady = all.filter(s => s.elapsedMs >= result.warmupSeconds * 1000 && s.elapsedMs <= (result.warmupSeconds + result.seconds) * 1000);
  const samples = steady.length >= 2 ? steady : all;
  const first = samples[0], last = samples.at(-1);
  const delta = (name, labels = []) => first && last ? sum(last, name, labels) - sum(first, name, labels) : 0;
  const meanMs = (prefix, labels = []) => {
    const count = delta(`${prefix}_count`, labels);
    return count ? 1000 * delta(`${prefix}_sum`, labels) / count : null;
  };
  summary.cases.push({ name: result.name, status: result.status, clients: result.clients,
    documents: Array.isArray(result.documents) ? result.documents.length : result.documents,
    targetUpdatesPerSecond: result.rate, measuredSeconds: result.actualMeasuredWindowSeconds,
    sent: result.sentUpdates, accepted: result.receipts, notSent: result.notSent, unacknowledged: result.unacknowledged,
    totalSentIncludingWarmup: result.totalSentIncludingWarmup, totalAcceptedIncludingWarmup: result.totalAcceptedIncludingWarmup,
    elapsedUntilSendingStoppedSeconds: result.elapsedUntilSendingStoppedSeconds,
    acceptedWithinWindow: result.acceptedWithinWindow, errors: result.errors, unexpectedCloses: result.unexpectedCloses,
    receiptMs: result.receiptLatencyMs, crossNodeYjsApplyMs: result.crossNodeApplyLatencyMs,
    remoteApplyMs:result.remoteApplyLatencyMs, placement:result.placement,router:result.router,mixed:result.mixed,
    minuteWindows:result.minuteWindows,
    durableNotificationMs: result.durableNotificationLatencyMs, scheduleDelayMs: result.scheduleDelayMs,
    drainSeconds: result.drainSeconds, generator: result.generator, metricSampleErrors: result.metricSampleErrors,
    clientApply:result.clientApply,generatorWholeCaseCpuCores:result.generatorWholeCaseCpuCores,
    metricWindow: steady.length >= 2 ? 'steady' : 'all-including-warmup-and-drain',
    serverSamples: samples.length, measuredMetricIntervalSeconds: first && last ? (last.elapsedMs - first.elapsedMs) / 1000 : null,
    appendMeanMs: meanMs('ccw_document_operation_seconds', ['operation="append"', 'outcome="success"']),
    codecValidateRpcMeanMs: meanMs('ccw_load_codec_seconds', ['operation="validate"']),
    codecMergeRpcMeanMs: meanMs('ccw_load_codec_seconds', ['operation="merge"']),
    storeSaveMeanMs: meanMs('ccw_load_store_seconds', ['operation="save"']),
    storeSnapshotMeanMs: meanMs('ccw_load_store_seconds', ['operation="snapshot"']),
    storeDeferMeanMs: meanMs('ccw_load_store_seconds', ['operation="defer"']),
    archiveRoundMeanMs: meanMs('ccw_document_operation_seconds', ['operation="archive"', 'outcome="success"']),
    workerQueuedMax: maxValue(samples, 'ccw_document_worker_queued', ['worker="sync"']),
    workerActiveMax: maxValue(samples, 'ccw_document_worker_active', ['worker="sync"']),
    writeWorkerQueuedMax: maxValue(samples, 'ccw_document_worker_queued', ['worker="write"']),
    writeWorkerActiveMax: maxValue(samples, 'ccw_document_worker_active', ['worker="write"']),
    workerRejections: delta('ccw_document_worker_rejected_total'),
    writeAdmissionRejections:delta('ccw_document_write_admission_rejected_total'),
    writeQueueWaitMeanMs:meanMs('ccw_document_write_queue_wait_seconds'),
    writeQueueWaitMaxMs:1000*maxValue(samples,'ccw_document_write_queue_wait_seconds_max'),
    pendingWriteBytesMax:maxValue(samples,'ccw_document_write_pending_bytes'),
    maxNodeDeliveryLag: maxValue(samples, 'ccw_document_delivery_lag'),
    maxNodeArchiveLag: maxValue(samples, 'ccw_document_archive_lag'),
    nodeArchiveLagAtWindowStart: first ? maxValue([first], 'ccw_document_archive_lag') : null,
    nodeArchiveLagAtWindowEnd: last ? maxValue([last], 'ccw_document_archive_lag') : null,
    maxNodeWatermarkAgeSeconds: maxValue(samples, 'ccw_document_watermark_age_seconds'),
    applicationCpuUsageMax: maxValue(samples, 'process_cpu_usage'),
    applicationCpuUsageSumMean: samples.length ? samples.reduce((n,s)=>n+sum(s,'process_cpu_usage'),0)/samples.length:null,
    syncRounds:delta('ccw_document_operation_seconds_count',['operation="sync"']),
    gcPauseSeconds: delta('jvm_gc_pause_seconds_sum'),
    verifiedClientDocuments: result.verifiedClientDocuments ?? 0, verifiedDeliveries: result.verifiedDeliveries });
}
await writeFile(path.join(directory, 'summary.json'), JSON.stringify(summary, null, 2));
console.log(JSON.stringify(summary, null, 2));
