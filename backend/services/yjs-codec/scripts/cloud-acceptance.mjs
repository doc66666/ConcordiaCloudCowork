// Offline acceptance only. Never connects to applications or mutates original evidence.
export const LIMITS = Object.freeze({ elu: 0.85, scheduleP95Ms: 50,
  applyP95Ms: 100, applyP99Ms: 250, durableP95Ms: 2000 });
const finite = n => Number.isFinite(n) && n >= 0;
const integer = n => Number.isSafeInteger(n) && n >= 0;
const object = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const passed = () => ({ status: 'PASS', reasons: [] });
const unknown = reason => ({ status: 'UNKNOWN', reasons: [reason] });
function requireThat(check, condition, reason) {
  if (!condition) { check.status = 'FAIL'; check.reasons.push(reason); }
}

export function evaluateAcceptance({ report, durable, cleanup, executionExitCode,
  expected, source = null, inputErrors = {} }) {
  const checks = Object.fromEntries(['execution', 'load', 'scenario', 'routing',
    'correctness', 'driver', 'slo', 'persistence', 'cleanup'].map(k => [k, passed()]));
  const result = { schemaVersion: 1, scope: 'load-and-application-cleanup',
    report: source, status: 'FAIL', passed: false, limits: LIMITS, checks,
    executionExitCode: executionExitCode ?? null, observed: {},
    limitations: ['Outer resource protection, source integrity and dependency cleanup must also pass.',
      'PG watermarks/count diagnostics cannot replace independent PG full-text validation.',
      'Socket write completion is not client apply latency. No production-capacity claim on driver failure.'] };
  if (!integer(executionExitCode) || executionExitCode > 255) checks.execution = unknown('Missing/invalid original command exit code');
  else requireThat(checks.execution, executionExitCode === 0, 'Original command exited ' + executionExitCode);

  if (!object(cleanup)) checks.cleanup = unknown(inputErrors.cleanup ?? 'Missing application cleanup evidence');
  else requireThat(checks.cleanup, cleanup.completed === true, 'Application/driver cleanup incomplete');
  if (!Array.isArray(durable)) checks.persistence = unknown(inputErrors.durable ?? 'Missing independent PG full-text evidence');

  const run = Array.isArray(report?.cases) && report.cases.length === 1 ? report.cases[0] : null;
  if (!object(run)) {
    for (const key of ['load', 'scenario', 'routing', 'correctness', 'driver', 'slo', 'persistence'])
      checks[key] = unknown(inputErrors.report ?? 'Require exactly one readable load case');
    return finish(result);
  }
  const docs = Array.isArray(run.documentChecks) ? run.documentChecks : [];
  const ids = docs.map(d => d.id);
  const validDocs = docs.length > 0 && new Set(ids).size === ids.length &&
    ids.every(id => integer(id) && id > 0) && docs.every(d => integer(d.updates) && d.updates > 0);
  const expectedSent = run.rate * run.seconds;
  const expectedAll = run.rate * (run.seconds + run.warmupSeconds);
  result.observed = {
    name: run.name, rawStatus: run.status, clients: run.clients, rate: run.rate, seconds: run.seconds,
    warmupSeconds: run.warmupSeconds, driver: report.sharding ? 'sharded' : 'original',
    shards: report.sharding?.workers ?? 0, routing: report.routing,
    offered: run.offeredUpdates, sent: run.sentUpdates, receipts: run.receipts,
    acceptedIncludingWarmup: run.totalAcceptedIncludingWarmup, verifiedClients: run.verifiedClientDocuments,
    receiptLatencyMs: run.receiptLatencyMs, remoteApplyLatencyMs: run.remoteApplyLatencyMs,
    durableNotificationLatencyMs: run.durableNotificationLatencyMs, scheduleDelayMs: run.scheduleDelayMs,
    generator: run.generator, workers: run.workers, clientApply: run.clientApply,
    driverReasons: run.driverValidity?.reasons ?? [],
  };
  requireThat(checks.load, run.status === 'PASSED', 'Original load case is not PASSED: ' + run.status);
  if (inputErrors.expected) checks.scenario = unknown(inputErrors.expected);
  else if (expected) {
    for (const key of ['name', 'clients', 'documents', 'rate', 'seconds', 'warmupSeconds', 'mixed', 'chars'])
      requireThat(checks.scenario, run[key] === expected[key], 'Scenario mismatch: ' + key);
    requireThat(checks.scenario, report.routing === expected.routing &&
      report.nodes?.length === expected.nodes && report.wakeup === expected.wakeup, 'Routing/node/wakeup configuration mismatch');
    requireThat(checks.scenario, result.observed.driver === expected.driver, 'Driver mismatch');
    if (expected.driver === 'sharded') requireThat(checks.scenario,
      report.sharding?.workers === expected.shards && report.sharding?.workerHeapMiB === expected.workerHeapMiB,
      'Shard count or worker heap mismatch');
    result.expected = expected;
  } else checks.scenario = { status: 'NOT_REQUESTED', reasons: ['No predeclared scenario supplied; not an A/B-plan verification'] };

  const placements = Object.entries(run.placement ?? {});
  requireThat(checks.routing, ['affinity', 'spread', 'direct'].includes(report.routing), 'Unknown routing mode');
  if (['affinity', 'spread'].includes(report.routing)) {
    requireThat(checks.routing, report.router?.routing === report.routing && validDocs &&
      placements.length === docs.length && placements.every(([id]) => ids.includes(Number(id))),
      'Router/document placement inventory mismatch');
    requireThat(checks.routing, placements.every(([, indices]) => Array.isArray(indices)) &&
      placements.reduce((n, [, indices]) => n + (Array.isArray(indices) ? indices.length : 0), 0) === run.clients,
      'Missing/extra connected clients in placement');
    requireThat(checks.routing, placements.every(([, indices]) => Array.isArray(indices) && indices.length > 0 &&
      indices.every(i => integer(i) && i < report.nodes?.length) &&
      (report.routing === 'affinity' ? new Set(indices).size === 1 : new Set(indices).size === report.nodes?.length)),
      'Actual placement does not satisfy requested routing');
  }

  requireThat(checks.correctness, integer(run.clients) && run.clients >= 2 &&
    run.verifiedClientDocuments === run.clients && validDocs && docs.length === run.documents, 'Incomplete client full-text/document verification');
  requireThat(checks.correctness, [run.rate, run.seconds, run.warmupSeconds].every(integer) &&
    expectedSent > 0 && run.offeredUpdates === expectedSent && run.sentUpdates === expectedSent &&
    run.receipts === expectedSent && run.totalSentIncludingWarmup === expectedAll &&
    run.totalAcceptedIncludingWarmup === expectedAll &&
    docs.reduce((n, d) => n + d.updates, 0) === expectedAll, 'Missing/inconsistent offered, sent, receipt or document counts');
  requireThat(checks.correctness, run.notSent === 0 && run.unacknowledged === 0 && run.unexpectedCloses === 0 &&
    object(run.errors) && Object.keys(run.errors).length === 0, 'Missing/nonzero errors, lost sends, unacknowledged updates or unexpected closes');
  requireThat(checks.correctness, integer(run.documents) && run.documents > 0 && run.clients % run.documents === 0 &&
    run.verifiedDeliveries === expectedAll * run.clients / run.documents, 'Incomplete per-client delivery verification');

  requireThat(checks.driver, finite(run.generator?.eventLoopUtilization) &&
    run.generator.eventLoopUtilization <= LIMITS.elu, 'Missing/invalid driver ELU or ELU > 0.85');
  requireThat(checks.driver, run.scheduleDelayMs?.samples === expectedSent &&
    finite(run.scheduleDelayMs?.p95) && run.scheduleDelayMs.p95 <= LIMITS.scheduleP95Ms, 'Missing scheduling samples or schedule P95 > 50 ms');
  requireThat(checks.driver, run.metricSampleErrors === 0, 'Missing/nonzero metric sample errors');
  if (report.sharding) {
    const workers = run.workers, count = report.sharding.workers, lifecycle = run.workerLifecycle;
    requireThat(checks.driver, integer(count) && count >= 2 && run.driverValidity?.passed === true,
      'Sharded driver validity failed/missing');
    requireThat(checks.driver, Array.isArray(workers) && workers.length === count &&
      new Set(workers.map(w => w.worker)).size === count &&
      workers.every(w => integer(w.worker) && w.worker < count &&
        finite(w.eventLoopUtilization) && w.eventLoopUtilization <= LIMITS.elu &&
        finite(w.scheduleDelayMs?.p95) && w.scheduleDelayMs.p95 <= LIMITS.scheduleP95Ms &&
        integer(w.scheduleDelayMs?.samples) && w.scheduleDelayMs.samples > 0 &&
        finite(w.measurementStartLateMs) && w.measurementStartLateMs <= 50 &&
        finite(w.measurementEndLateMs) && w.measurementEndLateMs <= 50) &&
      workers.reduce((n, w) => n + w.scheduleDelayMs.samples, 0) === expectedSent,
      'Incomplete/invalid worker metrics; every worker must pass independently');
    requireThat(checks.cleanup, report.workerCleanup?.completed === true && run.workerCleanup?.completed === true &&
      Array.isArray(lifecycle) && lifecycle.length === count && new Set(lifecycle.map(w => w.worker)).size === count &&
      lifecycle.every(w => integer(w.worker) && w.worker < count && w.exited === true && w.exitCode === 0 && w.signal === null),
      'Incomplete or failed sharded worker cleanup');
  }

  const remote = run.remoteApplyLatencyMs, durableLatency = run.durableNotificationLatencyMs;
  requireThat(checks.slo, remote?.samples === expectedSent * (run.clients / run.documents - 1) &&
    finite(remote?.p95) && finite(remote?.p99) && remote.p95 <= remote.p99 &&
    remote.p95 <= LIMITS.applyP95Ms && remote.p99 <= LIMITS.applyP99Ms,
    'Missing apply samples or remote apply P95 > 100 ms / P99 > 250 ms');
  requireThat(checks.slo, durableLatency?.samples === expectedSent && finite(durableLatency?.p95) &&
    durableLatency.p95 <= LIMITS.durableP95Ms, 'Missing durable samples or durable notification P95 > 2000 ms');
  if (Array.isArray(durable)) {
    requireThat(checks.persistence, validDocs && durable.length === docs.length &&
      docs.every(doc => durable.filter(d => d.case === run.name && d.document === doc.id &&
        d.updates === doc.updates && d.verified === true).length === 1), 'PG full-text checks must match each unique document and update count');
  }
  return finish(result);
}
function finish(result) {
  result.failedChecks = Object.entries(result.checks).filter(([, c]) => ['FAIL', 'UNKNOWN'].includes(c.status)).map(([k]) => k);
  result.passed = result.failedChecks.length === 0;
  result.status = result.passed ? 'PASS' : 'FAIL';
  return result;
}
