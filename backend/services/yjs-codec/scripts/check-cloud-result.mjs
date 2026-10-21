// Historical harnesses could measure overload and exit 0. Current Maven also rejects invalid cases,
// but this independent correctness/driver gate remains mandatory. Never select an older passing run.
import { readdir, readFile, stat } from 'node:fs/promises';
import path from 'node:path';
const [directory, marker] = process.argv.slice(2);
const since = (await stat(marker)).mtimeMs;
const candidates = [];
for (const entry of await readdir(directory, { withFileTypes: true })) {
  if (!entry.isDirectory() || !entry.name.startsWith('it-')) continue;
  const file = path.join(directory, entry.name, 'report.json');
  try { if ((await stat(file)).mtimeMs >= since) candidates.push(file); }
  catch (e) { if (e.code !== 'ENOENT') throw e; }
}
if (candidates.length !== 1) throw new Error(`Expected one fresh report, found ${candidates.length}`);
const report = JSON.parse(await readFile(candidates[0], 'utf8'));
const durable = JSON.parse(await readFile(path.join(path.dirname(candidates[0]), 'durable-checks.json'), 'utf8'));
const cleanup = JSON.parse(await readFile(path.join(path.dirname(candidates[0]), 'cleanup.json'), 'utf8'));
if (!cleanup.completed || report.cases.length !== 1) throw new Error('Incomplete cleanup or unexpected case count');
for (const result of report.cases) {
  if (['affinity','spread'].includes(report.routing)) {
    const placements=Object.values(result.placement ?? {});
    if (!report.router || report.router.routing !== report.routing || !placements.length ||
        placements.length !== result.documentChecks?.length ||
        placements.reduce((sum,indices)=>sum+indices.length,0) !== result.clients ||
        placements.some(indices=>indices.some(index=>!Number.isInteger(index) || index<0 || index>=report.nodes.length) ||
          (report.routing==='affinity' ? new Set(indices).size!==1 : new Set(indices).size!==report.nodes.length)))
      throw new Error('Routing evidence missing/mismatched; cannot count requested scenario as passed');
  }
  const expectedDocuments = result.documentChecks?.length ?? 0;
  const checks = durable.filter(d => d.case === result.name && d.verified);
  if (result.status !== 'PASSED' || !expectedDocuments || checks.length !== expectedDocuments ||
      result.verifiedClientDocuments !== result.clients || result.unacknowledged || result.notSent ||
      result.unexpectedCloses || Object.keys(result.errors ?? {}).length)
    throw new Error(`Capacity/correctness gate failed: ${result.name}; preserve ${candidates[0]}`);
  if (!Number.isFinite(result.generator?.eventLoopUtilization) || result.generator.eventLoopUtilization < 0 ||
      result.generator.eventLoopUtilization > 0.85 || !Number.isFinite(result.scheduleDelayMs?.p95) ||
      result.scheduleDelayMs.p95 < 0 || result.scheduleDelayMs.p95 > 50 || result.metricSampleErrors !== 0)
    throw new Error('Driver/metrics limited: do not call this a backend capacity result');
  if (report.sharding && (report.workerCleanup?.completed !== true || result.workerCleanup?.completed !== true ||
      result.driverValidity?.passed !== true || result.workerLifecycle?.length !== report.sharding.workers ||
      new Set(result.workerLifecycle?.map(w=>w.worker)).size !== report.sharding.workers ||
      result.workerLifecycle.some(w=>w.exited !== true || w.exitCode !== 0 || w.signal !== null)))
    throw new Error('Incomplete sharded driver validity/worker cleanup evidence');
}
console.log(JSON.stringify({ report: candidates[0], passed: true }));
