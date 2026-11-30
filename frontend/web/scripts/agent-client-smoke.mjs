// Bounded real-browser integration test. No load test; only synthetic metadata goes to the model.
// AGENT_TEST_CONFIG is an ignored JSON file: {baseUrl, model, apiKey}.
// Windows + WSL local PostgreSQL; prebuild Core. Override paths using AGENT_* / PLAYWRIGHT_MODULE.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID, randomBytes } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const config = JSON.parse(await readFile(process.env.AGENT_TEST_CONFIG || path.join(root, '.secrets/agent-test.json'), 'utf8'));
assert.ok(config.apiKey && config.baseUrl && config.model, 'Missing private test configuration');
const id = randomUUID().replaceAll('-', '').slice(0, 12), db = `ccw_agent_${id}`, redis = `${db}-redis`;
const output = path.join(root, 'frontend/web/test-results', db), secret = randomBytes(24).toString('hex');
const password = 'Agent-test-' + secret.slice(0, 12), children = [];
const report = { id, scope: 'Real browser → DeepSeek → readonly tools → real Core/PostgreSQL/Redis. Two bounded model tasks; no load test.', cases: [] };
let browser, keeper, dbCreated = false, redisCreated = false;
await mkdir(output, { recursive: true });
function cmd(bin, args, input) {
  return new Promise((resolve, reject) => {
    const p = spawn(bin, args, { cwd: root, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    let out = ''; const timer = setTimeout(() => { p.kill(); reject(new Error('Infrastructure command timed out')); }, 90000);
    p.stdout.on('data', c => out += c); p.stderr.resume();
    p.on('error', () => { clearTimeout(timer); reject(new Error('Infrastructure command could not start')); });
    p.on('close', code => { clearTimeout(timer); code === 0 ? resolve(out.trim()) : reject(new Error('Infrastructure command failed: ' + code)); }); p.stdin.end(input);
  });
}
const distro = process.env.AGENT_WSL_DISTRO || 'FedoraLinux-43';
const wsl = (args, input) => cmd('wsl.exe', ['-d', distro, '-u', 'root', '--', ...args], input);
const pg = process.env.AGENT_PG_CONTAINER || 'concordia-cloud-cowork-local-postgres-1';
const sql = (name, query) => wsl(['docker', 'exec', '-i', pg, 'psql', '-X', '-v', 'ON_ERROR_STOP=1', '-U', 'core_app', '-d', name, '-Atq'], query);
function start(label, bin, args, env, cwd = root) {
  const p = spawn(bin, args, { cwd, windowsHide: true, env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
  p.label = label; p.log = ''; p.on('error', () => p.failure = true);
  for (const s of [p.stdout, p.stderr]) s.on('data', c => p.log = (p.log + c).slice(-150000)); children.push(p); return p;
}
async function until(read, timeout = 90000) { const end = Date.now() + timeout; while (Date.now() < end) { if (await read()) return; await delay(200); } throw new Error('Timed out waiting for test condition'); }
async function ready(url) { await until(async () => { try { return (await fetch(url, { signal: AbortSignal.timeout(1500) })).ok; } catch { return false; } }); }
async function business(route, user, { method = 'GET', body, expected = 200 } = {}) {
  const response = await fetch('http://127.0.0.1:18087/api/v1' + route, { method,
    headers: { ...(user ? { Authorization: `Bearer ${user.accessToken}` } : {}), ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined, signal: AbortSignal.timeout(20000) });
  assert.equal(response.status, expected, 'Unexpected business status: ' + route);
  return (await response.json()).data;
}
async function test(name, action) { console.log('RUN ' + name); await action(); report.cases.push(name); console.log('PASS ' + name); }
try {
  for (const port of [18087, 15174, 16385]) await new Promise((resolve, reject) => { const s = createServer(); s.on('error', reject); s.listen(port, '127.0.0.1', () => s.close(resolve)); });
  keeper = spawn('wsl.exe', ['-d', distro, '-u', 'root', '--', 'cat'], { windowsHide: true, stdio: ['pipe', 'ignore', 'ignore'] });
  await wsl(['systemctl', 'start', 'docker']); await wsl(['docker', 'start', pg]);
  await until(async () => { try { return await sql('postgres', 'SELECT 1;') === '1'; } catch { return false; } });
  await sql('postgres', `CREATE DATABASE ${db};`); dbCreated = true;
  await wsl(['docker', 'run', '-d', '--name', redis, '--memory', '96m', '-p', '127.0.0.1:16385:6379', 'redis:8.10.1-alpine', 'redis-server', '--save', '', '--appendonly', 'no', '--requirepass', secret]); redisCreated = true;
  start('core', process.env.AGENT_JAVA || 'D:/Corretto/jdk21.0.12_9/bin/java.exe', ['-Xms96m', '-Xmx320m', '-XX:ActiveProcessorCount=2', '-jar', 'backend/services/core-service/target/core-service-0.1.0-SNAPSHOT.jar'], {
    SPRING_PROFILES_ACTIVE: 'local', SERVER_ADDRESS: '127.0.0.1', SERVER_PORT: '18087', NACOS_DISCOVERY_ENABLED: 'false',
    SPRING_DATASOURCE_URL: `jdbc:postgresql://127.0.0.1:15432/${db}`, SPRING_FLYWAY_LOCATIONS: 'classpath:db/migration',
    REDIS_HOST: '127.0.0.1', REDIS_PORT: '16385', REDIS_PASSWORD: secret,
    FILE_STORAGE_ENABLED: 'false', CHAT_DELIVERY_ENABLED: 'false',
  });
  await ready('http://127.0.0.1:18087/actuator/health');
  start('vite', process.execPath, ['node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', '15174'], { API_TARGET: 'http://127.0.0.1:18087' }, path.join(root, 'frontend/web'));
  await ready('http://127.0.0.1:15174');
  const email = `agent-${id}@example.test`;
  await business('/auth/register', null, { method: 'POST', body: { email, password, displayName: 'Agent验收用户' } });
  const user = await business('/auth/login', null, { method: 'POST', body: { email, password } });
  const space = await business('/workspaces', user, { method: 'POST', body: { name: `Agent验收-${id}` }, expected: 201 });
  for (const name of ['测试文档目录', '演示资料']) await business(`/workspaces/${space.id}/nodes`, user, { method: 'POST', body: { name, type: 'FOLDER', parentId: null }, expected: 201 });
  browser = await chromium.launch({ channel: 'msedge', headless: true });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const providerHost = new URL(config.baseUrl).host;
  let modelRequests = 0, credentialMixup = false, writes = 0, pageErrors = 0;
  page.on('pageerror', () => pageErrors++);
  page.on('request', req => {
    if (new URL(req.url()).host === providerHost && req.method() === 'POST') {
      modelRequests++;
      const body = req.postData() || '';
      credentialMixup ||= body.includes(config.apiKey) || body.includes(user.accessToken) || /eyJ[a-zA-Z0-9_-]{20,}\./.test(body);
      credentialMixup ||= req.headers()['authorization'] !== `Bearer ${config.apiKey}`;
    }
    if (req.url().includes('/api/v1/workspaces/') && !['GET', 'OPTIONS'].includes(req.method())) writes++;
  });
  await page.goto('http://127.0.0.1:15174');
  await page.locator('.login-form').waitFor();
  await page.evaluate(async ({ email, password }) => { const { api } = await import('/src/api.ts'); await api.login(email, password); }, { email, password });
  await page.locator('.space-nav button').filter({ hasText: space.name }).click();
  await page.getByRole('button', { name: '空间助手', exact: true }).click();
  await page.locator('.agent-settings > summary').click();
  await page.getByLabel('Agent API 地址').fill(config.baseUrl);
  await page.getByLabel('Agent 模型名称').fill(config.model);
  await page.getByLabel('Agent API Key').fill(config.apiKey);
  await page.locator('.agent-settings > summary').click();
  await page.evaluate(() => {
    window.agentTextChanges = 0;
    new MutationObserver(() => { if (document.querySelector('.agent-live-turn .agent-markdown')?.textContent) window.agentTextChanges++; }).observe(document.querySelector('.agent-answer'), { childList: true, subtree: true, characterData: true });
  });
  await test('real provider tool loop, current identity, real directory API, streaming output', async () => {
    await page.getByLabel('希望助手做什么？').fill('先调用 current_user 确认我的身份，然后调用 list_nodes（parentId=null, afterId=0），列出根目录所有名称。必须调用这两个工具，再用中文简洁说明结果。');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await until(async () => ['本次执行完成', '执行未完成'].includes(await page.locator('.agent-status').innerText()), 140000);
    assert.equal(await page.locator('.agent-status').innerText(), '本次执行完成');
    await until(async () => await page.locator('.agent-live-turn').count() === 0);
    const tools = await page.locator('.agent-tools').last().textContent();
    assert.ok(tools.includes('current_user') && tools.includes('查看空间文件'));
    const answer = await page.locator('.agent-markdown').last().innerText();
    assert.ok(answer.includes('测试文档目录') && answer.includes('演示资料'));
    assert.ok(!answer.includes('"rowVersion":') && !answer.includes('"displayName":'), 'Tool protocol JSON must not leak into rendered answer');
    report.streamMutations = await page.evaluate(() => window.agentTextChanges);
    assert.ok(report.streamMutations > 1, 'Expected incremental rendered text');
    await page.screenshot({ path: path.join(output, 'agent-readonly.png') });
  });
  await test('cancel a real model stream, stop further text, keep partial answer', async () => {
    const before = modelRequests;
    await page.getByLabel('希望助手做什么？').fill('不用工具，请写一篇1200字的虚构旅行日记，直接开始正文。');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await until(async () => modelRequests > before && await page.locator('.agent-live-turn .agent-markdown').count() > 0, 60000);
    const started = Date.now();
    await page.getByRole('button', { name: '停止', exact: true }).click();
    await until(async () => (await page.locator('.agent-status').innerText()).startsWith('已停止'), 10000);
    report.cancelUiMs = Date.now() - started;
    const text = await page.locator('.agent-markdown').last().innerText(), requests = modelRequests;
    assert.ok(text.length > 0); await delay(1200);
    assert.equal(await page.locator('.agent-markdown').last().innerText(), text); assert.equal(modelRequests, requests);
    assert.equal(await page.getByRole('button', { name: '发送', exact: true }).isEnabled(), false); // Empty composer after sending.
  });
  await test('credentials stay out of model bodies/browser storage, readonly business traffic, key cleared on close', async () => {
    assert.equal(credentialMixup, false); assert.equal(writes, 0);
    assert.equal(await page.evaluate(key => JSON.stringify({ ...localStorage, ...sessionStorage }).includes(key), config.apiKey), false);
    await page.getByRole('button', { name: '关闭空间助手', exact: true }).click();
    await page.getByRole('button', { name: '空间助手', exact: true }).click();
    assert.equal(await page.getByLabel('Agent API Key').inputValue(), '');
  });
  report.modelRequests = modelRequests; report.pageErrors = pageErrors;
  assert.equal(pageErrors, 0); report.passed = true;
} catch (error) {
  report.passed = false;
  // Assertions may retain request data. Store only a bounded location, never raw model/SDK messages.
  report.failureType = error?.name || 'Error';
  report.failureLocation = String(error?.stack || '').split('\n').find(line => line.includes('agent-client-smoke.mjs:'))?.trim();
  process.exitCode = 1; console.error('Agent smoke failed at ' + (report.failureLocation || 'infrastructure setup'));
} finally {
  await browser?.close();
  for (const child of children.reverse()) {
    if (child.exitCode === null) { child.kill(); await Promise.race([new Promise(r => child.once('exit', r)), delay(10000)]); }
    await writeFile(path.join(output, child.label + '.log'), child.log.replaceAll(config.apiKey, '[redacted]').replaceAll(secret, '[redacted]'));
  }
  if (redisCreated) await wsl(['docker', 'rm', '-f', redis]).catch(() => report.redisCleanupFailed = true);
  if (dbCreated) await sql('postgres', `DROP DATABASE ${db} WITH (FORCE);`).catch(() => report.databaseCleanupFailed = true);
  keeper?.stdin.end(); keeper?.kill();
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2));
  console.log('Report: ' + output);
}
