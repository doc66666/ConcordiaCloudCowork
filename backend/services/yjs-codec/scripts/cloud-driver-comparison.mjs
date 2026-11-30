// Declarative, bounded plan. This command never starts a workload.
import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
export const rounds = Object.freeze([
  ['smoke-a', 'original', 'hot16-50', 16, 50, 20],
  ['smoke-b', 'sharded', 'hot16-50', 16, 50, 20],
  ['a1', 'original', 'hot100-100', 100, 100, 60],
  ['b1', 'sharded', 'hot100-100', 100, 100, 60],
  ['b2', 'sharded', 'hot100-100', 100, 100, 60],
  ['a2', 'original', 'hot100-100', 100, 100, 60],
].map(([id, driver, name, clients, rate, seconds]) => Object.freeze({
  id, driver, name, clients, rate, seconds, documents: 1, warmupSeconds: 5,
  mixed: false, chars: 32, routing: 'affinity', nodes: 2, wakeup: true,
  shards: driver === 'sharded' ? 2 : 0, workerHeapMiB: driver === 'sharded' ? 256 : 0,
  processors: 2, conservativeJvm: true, snapshotConvergenceSeconds: 0,
  profile: false, driverHeapMiB: 256,
})));

// Strict source-identity dimensions shared between arms. Driver receiver batching
// differs by design; any improvement is tool-side, not a Java business improvement.
export function summarize(directory) {
  const rows = rounds.map(plan => {
    const file = path.join(directory, plan.id, 'acceptance.json');
    try {
      const acceptance = JSON.parse(fs.readFileSync(file, 'utf8'));
      const metadata = JSON.parse(fs.readFileSync(path.join(directory, plan.id, 'round.json'), 'utf8'));
      const protection = JSON.parse(fs.readFileSync(path.join(directory, plan.id, 'protection.json'), 'utf8'));
      const reasons = [];
      if (JSON.stringify(metadata.plan) !== JSON.stringify(plan)) reasons.push('Round plan mismatch');
      if (!/^[0-9a-f]{40}$/.test(metadata.sourceSha ?? '') || metadata.sourceDirty !== false) reasons.push('Missing/dirty source identity');
      if (acceptance.passed !== true) reasons.push('Load acceptance failed');
      if (JSON.stringify(acceptance.expected) !== JSON.stringify(plan)) reasons.push('Acceptance did not verify this round plan');
      // An adapter must retain raw references, not infer cleanup from Maven success.
      for (const key of ['cleanupVerified', 'sourceIntegrityVerified', 'resourceLimitsRespected'])
        if (protection[key] !== true) reasons.push('Outer protection failed/unknown: ' + key);
      if (!Array.isArray(protection.evidence) || protection.evidence.length < 3 ||
          !protection.evidence.every(p => {
            if (typeof p !== 'string' || !p || path.isAbsolute(p)) return false;
            const root = path.resolve(directory, plan.id), file = path.resolve(root, p);
            if (!file.startsWith(root + path.sep)) return false;
            try { const info = fs.statSync(file); return info.isFile() && info.size > 0; }
            catch { return false; }
          }))
        reasons.push('Missing raw supervisor evidence references');
      return { id: plan.id, driver: plan.driver, status: reasons.length ? 'FAIL' : 'PASS', reasons,
        sourceSha: metadata.sourceSha, failedChecks: acceptance.failedChecks,
        observed: acceptance.observed, protection, acceptance: file };
    } catch (e) { return { id: plan.id, driver: plan.driver, status: 'UNKNOWN', reasons: [e.message] }; }
  });
  const shas = new Set(rows.filter(r => r.sourceSha).map(r => r.sourceSha));
  const complete = rows.every(r => r.status !== 'UNKNOWN');
  return { schemaVersion: 1, scope: 'fixed-driver-comparison', rows,
    sameSource: shas.size === 1 && rows.every(r => r.sourceSha),
    complete, passed: complete && shas.size === 1 && rows.every(r => r.status === 'PASS'),
    interpretation: 'Report every A/B round separately. A failed arm remains failed even if the other arm passes. This compares test drivers, not backend versions.',
    limitations: ['Same-host synthetic clients; no browser UX or cross-host capacity validation.',
      'Short runs cannot establish a memory plateau, snapshot convergence, or sustainable production capacity.'] };
}
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const [command, argument] = process.argv.slice(2);
    if (command === 'plan') {
      const value = argument ? rounds.find(r => r.id === argument) : rounds;
      if (!value) throw new Error('Unknown round; only smoke-a, smoke-b, a1, b1, b2, a2 are allowed');
      console.log(JSON.stringify(value, null, 2));
    } else if (command === 'summarize' && argument) {
      const value = summarize(argument); console.log(JSON.stringify(value, null, 2));
      process.exitCode = value.passed ? 0 : 1;
    } else throw new Error('Usage: cloud-driver-comparison.mjs plan [ROUND] | summarize ROUND_ROOT');
  } catch (e) {
    console.log(JSON.stringify({ schemaVersion: 1, status: 'FAIL', passed: false, error: e.message }));
    process.exitCode = 1;
  }
}
