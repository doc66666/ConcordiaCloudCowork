// Synthetic files only: no servers, network, database, Docker, WSL, or pressure load.
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';
import { evaluateAcceptance } from './cloud-acceptance.mjs';
import { rounds, summarize } from './cloud-driver-comparison.mjs';
const script = fileURLToPath(new URL('./check-cloud-result.mjs', import.meta.url));
function fixture() {
  const run = { name: 'fixture', status: 'PASSED', clients: 2, documents: 1, rate: 10,
    seconds: 5, warmupSeconds: 1, chars: 32, mixed: false,
    verifiedClientDocuments: 2, placement: { 10: [0, 0] }, documentChecks: [{ id: 10, updates: 60 }],
    errors: {}, unacknowledged: 0, notSent: 0, unexpectedCloses: 0,
    offeredUpdates: 50, sentUpdates: 50, receipts: 50,
    totalSentIncludingWarmup: 60, totalAcceptedIncludingWarmup: 60, verifiedDeliveries: 120,
    generator: { eventLoopUtilization: .2 }, scheduleDelayMs: { samples: 50, p95: 1 }, metricSampleErrors: 0,
    remoteApplyLatencyMs: { samples: 50, p95: 20, p99: 40 },
    durableNotificationLatencyMs: { samples: 50, p95: 1000 } };
  return { report: { routing: 'affinity', wakeup: true, router: { routing: 'affinity' }, nodes: [{}, {}], cases: [run] },
    durable: [{ case: 'fixture', document: 10, updates: 60, verified: true }],
    cleanup: { completed: true }, executionExitCode: 0 };
}
const evaluate = change => { const f = fixture(); change?.(f, f.report.cases[0]); return evaluateAcceptance(f); };
function sharded(f, r) {
  f.report.sharding = { workers: 2, workerHeapMiB: 256 }; f.report.workerCleanup = { completed: true };
  r.workerCleanup = { completed: true }; r.driverValidity = { passed: true };
  r.workers = [0, 1].map(worker => ({ worker, eventLoopUtilization: .2,
    scheduleDelayMs: { samples: 25, p95: 2 }, measurementStartLateMs: 1, measurementEndLateMs: 1 }));
  r.workerLifecycle = [0, 1].map(worker => ({ worker, exited: true, exitCode: 0, signal: null }));
}
test('complete original and sharded evidence pass', () => {
  assert.equal(evaluate().passed, true); assert.equal(evaluate(sharded).passed, true);
});
test('historical failure shape reports BOTH driver and SLO failures, preserving PG success', () => {
  const verdict = evaluate((f, r) => {
    r.scheduleDelayMs.p95 = 56.683; r.remoteApplyLatencyMs.p95 = 153.577; r.remoteApplyLatencyMs.p99 = 346.468;
  });
  assert.deepEqual(verdict.failedChecks, ['driver', 'slo']);
  assert.equal(verdict.checks.persistence.status, 'PASS');
  assert.equal(verdict.observed.rawStatus, 'PASSED'); assert.equal(verdict.passed, false);
});
test('nonzero original exit cannot be upgraded by successful observations', () => {
  const verdict = evaluate(f => f.executionExitCode = 17);
  assert.equal(verdict.executionExitCode, 17); assert.deepEqual(verdict.failedChecks, ['execution']);
});
test('missing execution evidence is UNKNOWN, not success', () => {
  assert.equal(evaluate(f => delete f.executionExitCode).checks.execution.status, 'UNKNOWN');
});
test('invalid raw load remains failed despite matching clients and PG', () => {
  assert.equal(evaluate((f, r) => r.status = 'OVERLOADED_OR_INVALID').checks.load.status, 'FAIL');
});
test('all unavailable reports fail without exceptions', () => {
  for (const report of [undefined, null, {}, { cases: [] }, { cases: [null] }])
    assert.equal(evaluateAcceptance({ report }).passed, false);
});
test('missing/nonfinite/negative ELU cannot pass', () => {
  for (const value of [undefined, null, NaN, Infinity, -.1, .86])
    assert.equal(evaluate((f, r) => r.generator.eventLoopUtilization = value).checks.driver.status, 'FAIL');
});
test('missing scheduling, wrong sample counts and metric sampling errors fail', () => {
  for (const modify of [r => delete r.scheduleDelayMs.p95, r => r.scheduleDelayMs.samples--,
    r => delete r.metricSampleErrors, r => r.metricSampleErrors++])
    assert.equal(evaluate((f, r) => modify(r)).checks.driver.status, 'FAIL');
});
test('every worker must pass; merged averages cannot hide a slow worker', () => {
  for (const modify of [r => r.workers[1].eventLoopUtilization = .86,
    r => r.workers[1].scheduleDelayMs.p95 = 51, r => r.workers[1].measurementEndLateMs = 51,
    r => r.workers[1].worker = 0, r => r.workers.pop(), r => r.driverValidity.passed = false])
    assert.equal(evaluate((f, r) => { sharded(f, r); modify(r); }).checks.driver.status, 'FAIL');
});
test('worker cleanup checks identity, exit code and signal', () => {
  for (const modify of [r => delete r.workerCleanup, r => r.workerLifecycle[1].worker = 0,
    r => r.workerLifecycle[0].exitCode = 1, r => r.workerLifecycle[0].signal = 'SIGKILL'])
    assert.equal(evaluate((f, r) => { sharded(f, r); modify(r); }).checks.cleanup.status, 'FAIL');
});
test('routing rejects wrong affinity and missing document/client placement', () => {
  for (const placement of [{ 10: [0, 1] }, { 11: [0, 0] }, { 10: [0] }, {}, { 10: null }])
    assert.equal(evaluate((f, r) => r.placement = placement).checks.routing.status, 'FAIL');
});
test('full-text PG evidence must match IDs and counts, never only length', () => {
  for (const modify of [d => d[0].document = 11, d => d[0].updates = 59,
    d => d[0].verified = false, d => d.push(d[0]), d => d.length = 0])
    assert.equal(evaluate(f => modify(f.durable)).checks.persistence.status, 'FAIL');
});
test('PG diagnostic OBSERVED is not a full-text validation', () => {
  assert.equal(evaluate(f => f.durable = { status: 'OBSERVED' }).checks.persistence.status, 'UNKNOWN');
});
test('missing counters, errors or incomplete deliveries cannot silently pass', () => {
  for (const key of ['notSent', 'unacknowledged', 'unexpectedCloses', 'errors', 'sentUpdates', 'verifiedDeliveries'])
    assert.equal(evaluate((f, r) => delete r[key]).checks.correctness.status, 'FAIL');
});
test('missing apply or durable observations fail even if a percentile looks good', () => {
  for (const modify of [r => r.remoteApplyLatencyMs.samples--,
    r => delete r.remoteApplyLatencyMs.p99, r => r.durableNotificationLatencyMs.samples--,
    r => r.durableNotificationLatencyMs.p95 = 2001])
    assert.equal(evaluate((f, r) => modify(r)).checks.slo.status, 'FAIL');
});
test('predeclared scenario is checked independently', () => {
  assert.equal(evaluate(f => f.expected = rounds[0]).checks.scenario.status, 'FAIL');
});
function cli(change = () => {}, args = ['--execution-exit-code', '0']) {
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'ccw-gate-'));
  try {
    const root = path.join(directory, 'reports'), run = path.join(root, 'it-fixture'), marker = path.join(directory, 'marker');
    fs.mkdirSync(run, { recursive: true }); fs.writeFileSync(marker, ''); fs.utimesSync(marker, new Date(0), new Date(0));
    const f = fixture();
    for (const [name, value] of Object.entries({ 'report.json': f.report, 'durable-checks.json': f.durable, 'cleanup.json': f.cleanup }))
      fs.writeFileSync(path.join(run, name), JSON.stringify(value));
    change({ directory, root, run, marker });
    const child = spawnSync(process.execPath, ['--max-old-space-size=96', script, root, marker, ...args],
      { encoding: 'utf8', timeout: 5000 });
    assert.equal(child.signal, null); assert.equal(child.error, undefined);
    return { ...child, verdict: JSON.parse(child.stdout) };
  } finally { fs.rmSync(directory, { recursive: true, force: true }); }
}
test('CLI passes complete report and emits JSON', () => assert.equal(cli().status, 0));
test('CLI emits JSON for missing, empty and malformed report; no empty redirect', () => {
  for (const edit of [({ run }) => fs.unlinkSync(path.join(run, 'report.json')),
    ({ run }) => fs.writeFileSync(path.join(run, 'report.json'), ''),
    ({ run }) => fs.writeFileSync(path.join(run, 'report.json'), '{')]) {
    const r = cli(edit); assert.equal(r.status, 1); assert.equal(r.verdict.passed, false);
    assert.equal(r.verdict.checks.load.status, 'UNKNOWN');
  }
});
test('CLI retains original exit 17 even with valid PG evidence', () => {
  const r = cli(() => {}, ['--execution-exit-code', '17']);
  assert.equal(r.status, 1); assert.equal(r.verdict.executionExitCode, 17);
});
test('CLI rejects missing or duplicate argument with JSON', () => {
  for (const args of [[], ['--execution-exit-code', 'bogus'], ['--execution-exit-code', '0', '--execution-exit-code', '0']])
    assert.equal(cli(() => {}, args).verdict.passed, false);
});
test('CLI does not choose among multiple fresh runs or fallback to an old PASS', () => {
  assert.equal(cli(({ root }) => fs.mkdirSync(path.join(root, 'it-new-without-report'))).verdict.passed, false);
  const r = cli(({ run, marker }) => {
    fs.utimesSync(run, new Date(0), new Date(0)); fs.utimesSync(marker, new Date(), new Date());
  });
  assert.equal(r.verdict.passed, false);
});
test('CLI malformed nested values produce a failed verdict, not an uncaught exception', () => {
  const r = cli(({ run }) => {
    const f = fixture(); f.report.cases[0].documentChecks = [null];
    fs.writeFileSync(path.join(run, 'report.json'), JSON.stringify(f.report));
  });
  assert.equal(r.status, 1); assert.equal(r.verdict.passed, false);
});
test('comparison plan is fixed smoke + ABBA, with identical workloads across arms', () => {
  assert.deepEqual(rounds.map(r => r.id), ['smoke-a', 'smoke-b', 'a1', 'b1', 'b2', 'a2']);
  for (const p of rounds.slice(2)) assert.deepEqual([p.clients, p.rate, p.seconds, p.mixed], [100, 100, 60, false]);
  assert.equal(rounds.filter(r => r.driver === 'sharded').every(r => r.shards === 2), true);
});
test('summary missing rounds and outer cleanup is never success', () => {
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'ccw-summary-'));
  try {
    const r = summarize(directory); assert.equal(r.passed, false);
    assert.equal(r.complete, false); assert.equal(r.rows.length, 6);
  } finally { fs.rmSync(directory, { recursive: true, force: true }); }
});
test('summary requires both arms, one source and real outer evidence files', () => {
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'ccw-summary-'));
  try {
    for (const plan of rounds) {
      const root = path.join(directory, plan.id); fs.mkdirSync(root);
      const write = (name, value) => fs.writeFileSync(path.join(root, name), JSON.stringify(value));
      write('round.json', { plan, sourceSha: 'a'.repeat(40), sourceDirty: false });
      write('acceptance.json', { passed: true, expected: plan, failedChecks: [], observed: {} });
      write('protection.json', { cleanupVerified: true, sourceIntegrityVerified: true,
        resourceLimitsRespected: true, evidence: ['outer.json', 'inner.json', 'lifecycle.json'] });
      for (const name of ['outer.json', 'inner.json', 'lifecycle.json']) write(name, { fixture: true });
    }
    assert.equal(summarize(directory).passed, true);
    const meta = path.join(directory, 'b1', 'round.json');
    const value = JSON.parse(fs.readFileSync(meta, 'utf8'));
    value.sourceSha = 'b'.repeat(40); fs.writeFileSync(meta, JSON.stringify(value));
    assert.equal(summarize(directory).sameSource, false); assert.equal(summarize(directory).passed, false);
    fs.unlinkSync(path.join(directory, 'a1', 'outer.json'));
    assert.equal(summarize(directory).rows.find(r => r.id === 'a1').status, 'FAIL');
  } finally { fs.rmSync(directory, { recursive: true, force: true }); }
});
