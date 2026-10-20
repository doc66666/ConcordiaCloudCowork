// Read-only diagnostic: same client, codec and body; only HTTP header/body write timing differs.
import http from 'node:http';
import { writeFile } from 'node:fs/promises';
import { setImmediate as nextTurn } from 'node:timers/promises';
const url = process.argv[2] ?? 'http://127.0.0.1:18090';
const endpoint = new URL('/validate', url);
if (!['localhost', '127.0.0.1'].includes(endpoint.hostname)) throw new Error('Local diagnostic only');
const results = [];
for (const splitHeaders of [false, true]) {
  const agent = new http.Agent({ keepAlive: true });
  const times = [];
  try {
    for (let i = 0; i < 60; i++) {
      const started = performance.now(), body = JSON.stringify({ update: 'AAA=' });
      await new Promise((resolve, reject) => {
        const req = http.request(endpoint, { agent, method: 'POST', timeout: 5000, headers: {
          'content-type': 'application/json', 'content-length': Buffer.byteLength(body),
          'X-Codec-Token': process.env.CODEC_TOKEN ?? 'local-codec-development-token'
        } }, res => { res.resume(); res.on('end', () => res.statusCode === 200 ? resolve() : reject(new Error(`HTTP ${res.statusCode}`))); });
        req.on('timeout', () => req.destroy(new Error('Timeout'))); req.on('error', reject);
        if (splitHeaders) { req.flushHeaders(); void nextTurn().then(() => req.end(body)); }
        else req.end(body);
      });
      if (i >= 10) times.push(performance.now() - started);
    }
  } finally { agent.destroy(); }
  times.sort((a, b) => a - b);
  results.push({ url, splitHeaders, samples: times.length,
    meanMs: times.reduce((a, b) => a + b) / times.length, p95Ms: times[Math.ceil(times.length * .95) - 1] });
}
const json = JSON.stringify({ at: new Date().toISOString(), node: process.version, results }, null, 2);
if (process.argv[3]) await writeFile(process.argv[3], json);
console.log(json);
