// Always emit one JSON verdict, even on missing/malformed reports or nonzero Maven exit.
// Usage: node check-cloud-result.mjs REPORT_ROOT MARKER --execution-exit-code N [--expected plan.json]
import { readdir, readFile, stat } from 'node:fs/promises';
import path from 'node:path';
import { evaluateAcceptance } from './cloud-acceptance.mjs';

const input = { inputErrors: {} };
async function json(file, name) {
  try {
    if ((await stat(file)).size > 32 * 1024 * 1024) throw new Error('Evidence exceeds 32 MiB read budget');
    return JSON.parse(await readFile(file, 'utf8'));
  } catch (e) { input.inputErrors[name] = name + ': ' + e.message; return undefined; }
}
try {
  const [directory, marker, ...args] = process.argv.slice(2);
  if (!directory || !marker || args.length % 2) throw new Error('Require REPORT_ROOT MARKER --execution-exit-code N [--expected plan.json]');
  const options = new Map();
  for (let i = 0; i < args.length; i += 2) {
    if (!['--execution-exit-code', '--expected'].includes(args[i]) || options.has(args[i])) throw new Error('Unknown/duplicate argument');
    options.set(args[i], args[i + 1]);
  }
  if (options.has('--execution-exit-code')) {
    const value = options.get('--execution-exit-code');
    if (!/^\d{1,3}$/.test(value) || Number(value) > 255) throw new Error('Invalid exit code');
    input.executionExitCode = Number(value);
  }
  if (options.has('--expected')) input.expected = await json(options.get('--expected'), 'expected');
  if (input.expected !== undefined && (!input.expected || typeof input.expected !== 'object' || Array.isArray(input.expected)))
    throw new Error('Expected scenario must be an object');
  const since = (await stat(marker)).mtimeMs, candidates = [];
  // Use the freshly created RUN directory, not report mtime: a new run without a
  // report must not fall back to an older passing report touched by other tooling.
  for (const entry of await readdir(directory, { withFileTypes: true })) {
    if (!entry.isDirectory() || !entry.name.startsWith('it-')) continue;
    const run = path.join(directory, entry.name);
    if ((await stat(run)).mtimeMs >= since) candidates.push(run);
  }
  if (candidates.length !== 1) throw new Error('Expected exactly one fresh run directory, found ' + candidates.length);
  input.source = path.resolve(candidates[0], 'report.json');
  input.report = await json(input.source, 'report');
  input.durable = await json(path.join(candidates[0], 'durable-checks.json'), 'durable');
  input.cleanup = await json(path.join(candidates[0], 'cleanup.json'), 'cleanup');
} catch (e) { input.inputErrors.report = e.message; input.report = undefined; }
let result;
try { result = evaluateAcceptance(input); }
catch (e) {
  result = { schemaVersion: 1, status: 'FAIL', passed: false, report: input.source ?? null,
    executionExitCode: input.executionExitCode ?? null,
    checks: { evidence: { status: 'UNKNOWN', reasons: ['Malformed evidence: ' + e.message] } },
    failedChecks: ['evidence'] };
}
console.log(JSON.stringify(result, null, 2));
process.exitCode = result.passed ? 0 : 1;
