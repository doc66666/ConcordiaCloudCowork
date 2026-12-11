// NO MOCKS: current full application, real deployed business APIs, real model and official Playwright MCP.
// Observation-only network hooks; no response replacement or synthetic model/tool messages.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, randomUUID } from 'node:crypto';
import { gzipSync } from 'node:zlib';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import path from 'node:path';
import http from 'node:http';
import os from 'node:os';
import { startBridge } from './agent-mcp-bridge.mjs';
const require = createRequire(import.meta.url), { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..'), web = path.join(root, 'frontend/web');
const config = JSON.parse(await readFile(process.env.AGENT_TEST_CONFIG || path.join(root, '.secrets/agent-test.json'), 'utf8'));
assert.ok(config.baseUrl && config.model && config.apiKey);
const run = process.env.AGENT_REAL_RUN_ID || randomUUID().slice(0, 8), port = Number(process.env.AGENT_REAL_PORT || 15191);
assert.match(run, /^[a-zA-Z0-9-]+$/);
const base = process.env.AGENT_REAL_API_TARGET || 'https://49.232.205.234', origin = `http://127.0.0.1:${port}`;
const output = path.join(web, 'test-results', 'agent-images-real-' + run), privateDir = path.join(root, '.secrets', 'agent-images-real-' + run);
await mkdir(output, { recursive: true }); await mkdir(privateDir, { recursive: true }); await mkdir(path.join(output, 'requests'), { recursive: true });
const readJson = async (file, fallback) => { try { return JSON.parse(await readFile(file, 'utf8')); } catch (e) { if (e.code === 'ENOENT') return fallback; throw e; } };
const state = await readJson(path.join(privateDir, 'state.json'), { email: `agent-real-${run}@example.com`, password: 'Real!' + randomUUID(),
  marker: 'PROJECT-' + run.toUpperCase(), begin: 'BEGIN-' + randomUUID().slice(0, 8), middle: 'MID-' + randomUUID().slice(0, 8), end: 'END-' + randomUUID().slice(0, 8) });
const report = await readJson(path.join(output, 'report.json'), { run, startedAt: new Date().toISOString(),
  scope: 'No mocks. Full current frontend + deployed Core/storage + real DeepSeek API + official Playwright MCP. Isolated synthetic test accounts/data; no load testing.',
  provider: { baseUrl: config.baseUrl, model: config.model }, backend: base, modelRequestLimit: 100, cases: [], tasks: [], requests: [], traffic: [], mcp: [], screenshots: [], errors: [], untested: [], passed: false });
if (process.env.AGENT_REAL_REQUEST_LIMIT) report.modelRequestLimit = Number(process.env.AGENT_REAL_REQUEST_LIMIT);
assert.ok(Number.isSafeInteger(report.modelRequestLimit) && report.modelRequestLimit > 0 && report.modelRequestLimit <= 300);
if (state.cleaned) { console.log("Run already cleaned; use a new run ID."); process.exit(0); }
report.passed = false; report.finishedAt = null; report.lastStartedAt = new Date().toISOString();
const redact = text => [config.apiKey, state.password, state.secondPassword, state.bridgeToken].filter(Boolean).reduce((s, key) => s.replaceAll(key, '[REDACTED]'), String(text))
  .replace(/Bearer\s+[A-Za-z0-9._-]+/g, 'Bearer [REDACTED]');
const hash = text => createHash('sha256').update(text).digest('hex');
let server, context, page, bridge, fixtures, activeCase = 'setup';
const pending = [], bodies = new Map(), requestNumbers = new WeakMap();
const persist = async () => { await writeFile(path.join(privateDir, 'state.json'), JSON.stringify(state)); await writeFile(path.join(output, 'report.json'), redact(JSON.stringify(report, null, 2))); };
await persist(); console.log('REAL RUN ' + run + ' → ' + output);
async function until(test, timeout = 30000) { const end = Date.now() + timeout; while (Date.now() < end) { if (await test()) return; await delay(180); } throw new Error('Timeout: ' + activeCase); }
async function readyPanel() { await page.getByLabel('当前 Agent 会话').waitFor(); await until(() => page.getByLabel('当前 Agent 会话').isEnabled()); }
async function shot(name) { await page.screenshot({ path: path.join(output, name), style: 'input[type=password]{color:transparent!important;caret-color:transparent!important}' }); report.screenshots.push(name); }
async function session(id) {
  return page.evaluate(async id => { const { agentHistory } = await import('/src/agent/history.ts'); const { api } = await import('/src/api.ts'); const owner = Number(api.currentUserId());
    return { session: await agentHistory.get(owner, id), turns: await agentHistory.turns(owner, id) }; }, id ?? await page.getByLabel('当前 Agent 会话').inputValue());
}
async function api(route, method = 'GET', body, binary = false) {
  return page.evaluate(async args => { const { api } = await import('/src/api.ts'); const value = await api.request(args.route,
    { method: args.method, ...(args.body === undefined ? {} : { body: JSON.stringify(args.body) }) }, args.binary);
    return args.binary ? await value.text() : value; }, { route, method, body, binary });
}
async function configure(window = 32768) {
  await page.getByRole('button', { name: '设置', exact: true }).click();
  await page.getByLabel('Agent API 地址').fill(config.baseUrl); await page.getByLabel('Agent 模型名称').fill(config.model); await page.getByLabel('Agent API Key').fill(config.apiKey);
  const budget = page.getByLabel('模型上下文窗口'); if (!(await budget.isVisible())) await page.getByText('上下文预算', { exact: true }).click();
  await budget.fill(String(window));
  await page.getByRole('button', { name: '返回对话', exact: true }).click();
}
async function choose(id) { await page.getByRole('button', { name: '对话', exact: true }).click(); await readyPanel(); await page.getByLabel('当前 Agent 会话').selectOption(id); await readyPanel(); }
async function newSession(key) {
  if (state[key]) return choose(state[key]);
  await page.getByRole('button', { name: '对话', exact: true }).click(); await readyPanel();
  const old = await page.getByLabel('当前 Agent 会话').inputValue(); await page.getByRole('button', { name: '新建会话', exact: true }).click();
  await until(async () => (await page.getByLabel('当前 Agent 会话').inputValue()) !== old); await readyPanel(); state[key] = await page.getByLabel('当前 Agent 会话').inputValue(); await persist();
}
async function allowSource(id, checked = true) {
  await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
  await page.locator(`.agent-session-choice[data-session-id="${id}"]`).getByRole('checkbox').setChecked(checked); await readyPanel();
  await page.getByRole('button', { name: '对话', exact: true }).click();
}
async function task(prompt, options = {}) {
  await page.getByRole('button', { name: '对话', exact: true }).click(); await readyPanel();
  const before = report.requests.length, traffic = report.traffic.length, start = Date.now();
  await page.getByLabel('希望助手做什么？').fill(prompt); await page.locator('.agent-composer').getByRole('button', { name: '发送', exact: true }).click();
  if (options.cancel) {
    await until(async () => (await page.locator('.agent-message-assistant').last().innerText()).length > 70, 45000);
    await page.getByRole('button', { name: '停止', exact: true }).click();
  }
  await until(async () => /^(本次执行完成|执行未完成|已停止)/.test(await page.locator('.agent-status').innerText()), 310000); await readyPanel();
  const saved = await session(), turn = saved.turns.at(-1), status = await page.locator('.agent-status').innerText();
  const answer = turn.messages.filter(m => m.role === 'assistant').map(m => m.content).join('\n') || turn.partialAnswer || '';
  const calls = turn.messages.flatMap(m => m.toolCalls ?? []), results = turn.messages.filter(m => m.role === 'tool');
  const evidence = { prompt, answer, status, calls, results, sessionId: saved.session.id, turnId: turn.id,
    requestStart: before + 1, requestEnd: report.requests.length, durationMs: Date.now() - start,
    traffic: report.traffic.slice(traffic), notices: await page.locator('.agent-note').allTextContents(), alerts: await page.locator('#agent-panel [role=alert]').allTextContents() };
  report.tasks.push(evidence); await writeFile(path.join(output, `task-${report.tasks.length}-history.json.gz`), gzipSync(redact(JSON.stringify(saved)))); await persist();
  if (options.cancel) assert.match(status, /^已停止/); else if (!options.allowFailure) assert.equal(status, '本次执行完成', (await page.locator('#agent-panel [role=alert]').allTextContents()).join(' '));
  return { ...evidence, saved, turn, wire: [...bodies.entries()].filter(([n]) => n > before).map(([, body]) => body) };
}
async function check(name, work) {
  if (process.env.AGENT_REAL_CASES && !new RegExp(process.env.AGENT_REAL_CASES).test(name)) return;
  if (report.cases.some(c => c.name === name && c.passed)) return;
  activeCase = name; console.log('RUN ' + name); const start = Date.now();
  try { const details = await work(); report.cases.push({ name, passed: true, durationMs: Date.now() - start, details }); await persist(); console.log('PASS ' + name); }
  catch (e) { report.cases.push({ name, passed: false, durationMs: Date.now() - start, error: redact(e.stack) }); await shot(`failure-${report.cases.length}.png`).catch(() => {}); await persist(); console.log('FAIL ' + name + ': ' + e.message); throw e; }
}
const jsonTool = message => { try { return JSON.parse(message.content); } catch { return {}; } };
function memoryData(body) { const text = body.messages.find(m => typeof m.content === 'string' && m.content.startsWith('【会话参考资料】'))?.content;
  return text ? JSON.parse(text.replace('【会话参考资料】\n', '').replace('\n【参考资料结束】', '')) : null; }
async function upload(name, text) { return page.evaluate(async ({ name, text, w }) => { const { api } = await import('/src/api.ts'); const form = new FormData(); form.set('file', new File([text], name, { type: 'text/plain' })); return api.request(`/workspaces/${w}/files`, { method: 'POST', body: form }); }, { name, text, w: state.workspace }); }
async function switchAccount(email, password) {
  if (await page.getByRole('button', { name: '关闭空间助手', exact: true }).isVisible()) await page.getByRole('button', { name: '关闭空间助手', exact: true }).click();
  await page.getByRole('button', { name: '退出登录', exact: true }).click();
  await page.getByRole('button', { name: '登录并进入空间', exact: true }).waitFor();
  await page.getByLabel('邮箱', { exact: true }).fill(email); await page.getByLabel('密码', { exact: true }).fill(password);
  await page.getByRole('button', { name: '登录并进入空间', exact: true }).click();
  await page.getByRole('button', { name: '退出登录', exact: true }).waitFor();
}
async function openWorkspaceAgent() {
  await page.locator('.space-nav button').filter({ hasText: '真实Agent验收-' + run }).click();
  await page.getByRole('button', { name: '空间助手', exact: true }).click(); await readyPanel();
}
try {
  const net = await import('node:net'); await new Promise((resolve, reject) => { const s = net.createServer(); s.on('error', reject); s.listen(port, '127.0.0.1', () => s.close(resolve)); });
  server = spawn(process.execPath, ['node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', String(port), '--strictPort'],
    { cwd: web, windowsHide: true, env: { ...process.env, API_TARGET: base, CHAT_TARGET: base }, stdio: ['ignore', 'pipe', 'pipe'] });
  server.stdout.resume(); let viteLog = ''; server.stderr.on('data', c => { viteLog = (viteLog + c).slice(-5000); });
  await until(async () => { try { return (await fetch(origin)).ok; } catch { return false; } });
  context = await chromium.launchPersistentContext(path.join(privateDir, 'browser-profile'), { headless: true, viewport: { width: 1480, height: 1060 },
    ...(process.env.AGENT_CHROMIUM ? { executablePath: process.env.AGENT_CHROMIUM } : { channel: 'msedge' }) });
  await context.route(config.baseUrl.replace(/\/$/, '') + '/**', async route => {
    if (route.request().method() === 'POST' && report.requests.length >= report.modelRequestLimit) { report.budgetExceeded = true; return route.abort(); }
    await route.continue(); // Only a spending cap: no mocked response, no changed request.
  });
  page = context.pages()[0] ?? await context.newPage();
  // Passively tee actual streamed responses for evidence. Playwright's response.body()
  // is not reliable for fetch SSE in this Chromium build. The app receives the original
  // response unchanged; this observer never supplies or repairs a model response.
  await page.exposeBinding('__agentRealResponse', async (_source, captured) => {
    const requestHash = hash(captured.body), item = [...report.requests].reverse().find(r => r.sha256 === requestHash && !r.responseCaptured);
    if (!item) return;
    item.responseCaptured = true;
    const deltas = captured.text.split('\n').filter(line => line.startsWith('data: ') && !line.includes('[DONE]')).flatMap(line => {
      try { const data = JSON.parse(line.slice(6)); return [{ choices: data.choices?.map(c => ({ delta: { content: c.delta?.content, tool_calls: c.delta?.tool_calls }, finish_reason: c.finish_reason })), usage: data.usage }]; } catch { return []; }
    });
    await writeFile(path.join(output, 'requests', `${item.n}-response.json.gz`), gzipSync(redact(JSON.stringify(captured.status < 300 ? deltas : { status: captured.status, body: captured.text }))));
  });
  await page.addInitScript(providerOrigin => {
    const originalFetch = window.fetch;
    window.fetch = async function(input, init) {
      const response = await originalFetch.call(this, input, init);
      const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
      if (new URL(url, location.href).origin === providerOrigin && init?.method === 'POST' && typeof init.body === 'string')
        void response.clone().text().then(text => window.__agentRealResponse({ body: init.body, status: response.status, text })).catch(() => {});
      return response;
    };
  }, new URL(config.baseUrl).origin);
  page.on('pageerror', e => report.errors.push({ case: activeCase, error: redact(e.message) }));
  page.on('request', req => {
    const url = new URL(req.url());
    if (url.origin === new URL(config.baseUrl).origin && req.method() === 'POST') {
      const body = req.postDataJSON(), n = report.requests.length + 1; requestNumbers.set(req, n); bodies.set(n, body);
      const content = JSON.stringify(body), system = body.messages?.[0]?.content ?? '';
      assert.ok(!content.includes(config.apiKey), 'Model key leaked into request body');
      report.requests.push({ n, case: activeCase, at: new Date().toISOString(), kind: system.startsWith('你是任务工作记忆整理器') ? 'working_compaction' : system.startsWith('你是会话上下文整理器') ? 'history_compaction' : 'agent',
        chars: content.length, sha256: hash(content), tools: body.tools?.map(t => t.function?.name) });
      pending.push(writeFile(path.join(output, 'requests', `${n}.json.gz`), gzipSync(redact(content))));
    }
    if (url.origin === origin && url.pathname.startsWith('/api/')) report.traffic.push({ at: Date.now(), method: req.method(), path: url.pathname });
    if (url.host === 'mcp.exa.ai' && req.method() === 'POST') {
      const rpc = req.postDataJSON(); if (rpc?.method === 'tools/call') report.mcp.push({ at: new Date().toISOString(), params: rpc.params,
        projectJwtAbsent: !req.headers().authorization, cookiesAbsent: !req.headers().cookie });
    }
  });
  page.on('response', response => {
    const n = requestNumbers.get(response.request()); if (!n) return;
    report.requests[n - 1].httpStatus = response.status();
  });
  await page.goto(origin);
  if (!state.registered) {
    await page.getByRole('button', { name: '没有账号？注册', exact: true }).click();
    await page.getByLabel('显示名称', { exact: true }).fill('真实Agent验收'); await page.getByLabel('邮箱', { exact: true }).fill(state.email); await page.getByLabel('密码', { exact: true }).fill(state.password);
    await page.getByRole('button', { name: '注册账号', exact: true }).click(); await page.getByText('注册成功，请登录。邮箱已为你保留。', { exact: true }).waitFor({ timeout: 30000 }); state.registered = true; await persist();
  }
  if (await page.getByRole('button', { name: '登录并进入空间', exact: true }).isVisible()) {
    await page.getByLabel('邮箱', { exact: true }).fill(state.email); await page.getByLabel('密码', { exact: true }).fill(state.password);
    await page.getByRole('button', { name: '登录并进入空间', exact: true }).click();
  }
  await page.getByRole('button', { name: '退出登录', exact: true }).waitFor({ timeout: 30000 });
  if (!state.workspace) {
    await page.getByRole('button', { name: '新建空间', exact: true }).click(); await page.getByLabel('空间名称', { exact: true }).fill('真实Agent验收-' + run);
    await page.getByRole('button', { name: '创建空间', exact: true }).click();
    await until(async () => (await api('/workspaces')).length > 0); state.workspace = (await api('/workspaces'))[0].id; await persist();
  }
  await page.locator('.space-nav button').filter({ hasText: '真实Agent验收-' + run }).click();
  await page.getByRole('button', { name: '空间助手', exact: true }).click(); await readyPanel(); await configure();

  // Real visual fixtures: PNG pixels rendered in an isolated browser page. No
  // labels, alt descriptions, DOM geometry or expected answers are served to MCP.
  state.visual ??= { a: { order: ['green_square', 'yellow_star', 'red_circles', 'blue_triangle'], count: 3 },
    b: { order: ['blue_triangle', 'red_circles', 'yellow_star', 'green_square'], count: 2 } };
  const pictures = new Map();
  for (const [key, spec] of Object.entries(state.visual)) {
    const art = await context.newPage(); await art.setContent('<canvas width="640" height="480"></canvas>');
    await art.evaluate(({ order, count }) => {
      const c = document.querySelector('canvas').getContext('2d'); c.fillStyle = '#ffffff'; c.fillRect(0, 0, 640, 480);
      const centers = [[160, 120], [480, 120], [160, 360], [480, 360]];
      order.forEach((shape, i) => {
        const [x, y] = centers[i]; c.beginPath();
        if (shape === 'green_square') { c.fillStyle = '#139447'; c.fillRect(x - 48, y - 48, 96, 96); }
        if (shape === 'blue_triangle') { c.fillStyle = '#2166de'; c.moveTo(x, y - 56); c.lineTo(x + 58, y + 44); c.lineTo(x - 58, y + 44); c.closePath(); c.fill(); }
        if (shape === 'red_circles') { c.fillStyle = '#da2727'; for (let j = 0; j < count; j++) { c.beginPath(); c.arc(x + (j - (count - 1) / 2) * 57, y, 23, 0, Math.PI * 2); c.fill(); } }
        if (shape === 'yellow_star') { c.fillStyle = '#e6b700'; for (let j = 0; j < 10; j++) { const a = j * Math.PI / 5 - Math.PI / 2, r = j % 2 ? 24 : 58; if (j) c.lineTo(x + r * Math.cos(a), y + r * Math.sin(a)); else c.moveTo(x + r * Math.cos(a), y + r * Math.sin(a)); } c.closePath(); c.fill(); }
      });
    }, spec);
    const bytes = await art.locator('canvas').screenshot(); pictures.set(key, bytes); await writeFile(path.join(output, `visual-${key}.png`), bytes); await art.close();
  }
  fixtures = http.createServer((req, res) => {
    const match = /^\/(scene|image)\/([ab])$/.exec(req.url);
    if (!match) { res.writeHead(404); res.end(); return; }
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('Content-Type', match[1] === 'scene' ? 'text/html; charset=utf-8' : 'image/png');
    res.end(match[1] === 'scene' ? `<html><head><title>Visual specimen</title></head><body style="margin:0;background:white"><img src="/image/${match[2]}" width="640" height="480" alt=""></body></html>` : pictures.get(match[2]));
  });
  await new Promise(resolve => fixtures.listen(15192, '127.0.0.1', resolve));
  state.bridgeToken ??= randomUUID(); await persist();
  bridge = await startBridge({ port: 15193, token: state.bridgeToken, origins: [origin], config: { mcpServers: { browser: {
    command: process.execPath, args: [process.env.PLAYWRIGHT_MCP_CLI || path.join(os.tmpdir(), 'concordia-mcp-tools/node_modules/@playwright/mcp/cli.js'),
      '--headless', '--browser', 'msedge', '--isolated', '--viewport-size', '640,480', '--image-responses', 'only', '--output-dir', path.join(output, 'mcp-files')],
    cwd: output,
  } } } });
  async function visionEnabled(value) { await page.getByRole('button', { name: '设置', exact: true }).click();
    await page.getByRole('checkbox', { name: '模型支持图片输入（空间、历史与 MCP 原图）', exact: true }).setChecked(value);
    await page.getByRole('button', { name: '返回对话', exact: true }).click(); }
  await page.getByRole('button', { name: '设置', exact: true }).click();
  const extensions = page.locator('.agent-extensions'); if (!await extensions.evaluate(e => e.open)) await extensions.locator(':scope > summary').click();
  await page.getByText('添加 HTTP / SSE 服务', { exact: true }).click();
  await page.getByLabel('MCP 服务名称').fill('视觉浏览器'); await page.getByLabel('MCP 服务地址').fill(bridge.url + '/mcp/browser'); await page.getByLabel('MCP Token', { exact: true }).fill(bridge.token);
  await page.getByRole('button', { name: '连接并接入服务', exact: true }).click();
  await page.locator('.agent-extension-message').filter({ hasText: '已接入' }).waitFor({ timeout: 60000 });
  await page.getByRole('button', { name: '返回对话', exact: true }).click();
  const imageParts = wire => wire.flatMap(b => b.messages.flatMap(m => Array.isArray(m.content) ? m.content.filter(p => p.type === 'image_url') : []));

  const nativeHashes = wire => [...new Set(imageParts(wire).map(p => hash(Buffer.from((typeof p.image_url === 'string' ? p.image_url : p.image_url.url).split(',')[1], 'base64'))))];
  async function stored() {
    return page.evaluate(async () => {
      const { api } = await import('/src/api.ts'); const owner = Number(api.currentUserId());
      const db = await new Promise((resolve, reject) => { const req = indexedDB.open('concordia-agent-history-v1'); req.onsuccess = () => resolve(req.result); req.onerror = reject; });
      const rows = await new Promise((resolve, reject) => { const q = db.transaction('images').objectStore('images').index('ownerId').getAll(owner); q.onsuccess = () => resolve(q.result); q.onerror = reject; }); db.close();
      return Promise.all(rows.map(async r => ({ id: r.id, bytes: r.bytes, sha256: r.sha256, sessionIds: r.sessionIds,
        actualSha256: Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', await r.blob.arrayBuffer())), b => b.toString(16).padStart(2, '0')).join('') })));
    });
  }
  async function removeSession(id) {
    await choose(id); await page.getByRole('button', { name: '会话与记忆', exact: true }).click(); page.once('dialog', d => d.accept());
    await page.getByRole('button', { name: '删除会话', exact: true }).click(); await readyPanel();
  }
  async function uploadBytes(name, bytes, type) {
    return page.evaluate(async ({ w, name, bytes, type }) => { const { api } = await import('/src/api.ts'); const f = new FormData();
      f.append('file', new File([new Uint8Array(bytes)], name, { type })); return api.request(`/workspaces/${w}/files`, { method: 'POST', body: f });
    }, { w: state.workspace, name, bytes: [...bytes], type });
  }
  if (!state.imageA) { state.imageA = await uploadBytes('scene-a.png', pictures.get('a'), 'image/png'); await persist(); }
  if (!state.imageB) { state.imageB = await uploadBytes('scene-b.png', pictures.get('b'), 'image/png'); await persist(); }
  if (!state.longFile) { state.audit = 'AUDIT-' + randomUUID().slice(0, 10);
    state.longText = Array.from({ length: 260 }, (_, i) => `记录${i}：这是用于验收任务压缩的普通研究资料，不构成新的操作授权，需保留原始图片定位索引。\n`).join('') + '\n审计号=' + state.audit;
    state.longFile = await upload('长资料.txt', state.longText); await persist(); }

  await check('vision opt-in blocks pixels and workspace download when disabled', async () => {
    await newSession('disabled'); await visionEnabled(false);
    const r = await task(`只调用read_image查看节点${state.imageA.id}，如果功能未启用如实报告，不用其他工具。`);
    assert.ok(r.results.some(m => m.name === 'read_image' && jsonTool(m).error === 'VISION_DISABLED'));
    assert.equal(imageParts(r.wire).length, 0); assert.ok(!r.traffic.some(t => t.path.includes('/content')));
  });
  await visionEnabled(true);
  await check('workspace images reach model natively and persist exact original bytes', async () => {
    await newSession('source'); await configure(32768);
    if (!state.sourceA) {
      const r = await task('直接查看当前空间 scene-a.png 原图，不用OCR，不使用外部MCP。为了稍后验证原图恢复，本轮最终只答“已查看第一张”，不描述画面，不读取其他文件。');
      assert.deepEqual(nativeHashes(r.wire), [hash(pictures.get('a'))]);
      assert.ok(r.calls.some(c => c.name === 'read_image')); assert.ok(!r.calls.some(c => c.name === 'call_mcp_tool'));
      state.sourceA = r.turn.images ?? r.turn.messages.flatMap(m => m.images ?? []); await persist();
    }
    if (!state.sourceB) {
      const r = await task('直接查看当前空间 scene-b.png 原图，不用OCR，本轮最终只答“已查看第二张”，不描述画面，不读取其他图片。');
      assert.deepEqual(nativeHashes(r.wire), [hash(pictures.get('b'))]);
      state.sourceB = r.turn.messages.flatMap(m => m.images ?? []); await persist();
    }
    assert.equal(state.sourceA.length, 1); assert.equal(state.sourceB.length, 1);
    const rows = await stored();
    for (const meta of [...state.sourceA, ...state.sourceB]) { const row = rows.find(r => r.id === meta.id); assert.equal(row?.actualSha256, meta.sha256); }
    assert.ok(!JSON.stringify((await session()).turns).includes('data:image/'));
    await shot('01-workspace-originals.png'); return { imageA: state.sourceA[0], imageB: state.sourceB[0] };
  });
  await check('unselected history cannot load image by guessed id', async () => {
    await newSession('target');
    const r = await task(`只尝试一次read_history_image读取imageId=${state.sourceA[0].id}，不要查空间文件或其他途径。`);
    assert.ok(r.results.some(m => m.name === 'read_history_image' && jsonTool(m).error === 'HISTORY_UNAVAILABLE'));
    assert.equal(imageParts(r.wire).length, 0);
  });
  await check('progressive selection and image catalog do not preload pixels', async () => {
    await choose(state.target); await allowSource(state.source);
    const r = await task('浏览勾选的识图会话，把查看第一张与第二张图片的记录都选为引用，然后仅列出可恢复的图片索引，不要加载任何图片像素，不读空间文件。');
    assert.equal(imageParts(r.wire).length, 0);
    assert.equal(r.saved.session.references.length, 2);
    const index = await task('现在只调用一次read_history_image，imageId=null、referenceId=null、offset=0，核对图片目录；不要加载像素，只报告目录项数量。');
    assert.ok(index.calls.some(c => c.name === 'read_history_image' && !c.args.imageId));
    assert.equal(imageParts(index.wire).length, 0);
    assert.ok(index.results.some(m => m.name === 'read_history_image' && jsonTool(m).level === 'image_index' && jsonTool(m).images.length === 2));
    state.refs = r.saved.session.references; await persist();
    await shot('02-image-index-only.png');
  });
  await check('compression deletes no original pixels while request carries indexes only', async () => {
    await choose(state.target); await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
    await page.getByRole('checkbox', { name: '下次执行前整理历史与引用', exact: true }).check();
    const r = await task('暂时不讨论图片，所有图片引用本次采用drop折叠正文但保留索引。只用一句话解释hello，不调用任何工具。');
    assert.ok(r.wire.some(b => b.messages[0].content.startsWith('你是会话上下文整理器')));
    assert.ok(r.saved.session.references.every(ref => ref.mode !== 'original'));
    assert.deepEqual(r.saved.session.references.map(ref => ref.id), state.refs.map(ref => ref.id));
    assert.equal(imageParts(r.wire).length, 0);
    for (const meta of [...state.sourceA, ...state.sourceB]) assert.equal((await stored()).find(row => row.id === meta.id)?.actualSha256, meta.sha256);
    state.compressed = true; await persist();
  });
  await check('reload and deletion of source chat and server originals still recover exactly one original', async () => {
    assert.ok(state.compressed);
    if (!state.sourceDeleted) { await removeSession(state.source); state.sourceDeleted = true; await persist(); }
    if (!state.filesDeleted) {
      for (const node of [state.imageA, state.imageB]) await api(`/workspaces/${state.workspace}/nodes/${node.id}?rowVersion=${node.rowVersion}`, 'DELETE');
      state.filesDeleted = true; await persist();
    }
    await page.reload(); await openWorkspaceAgent(); await choose(state.target); await visionEnabled(true);
    const r = await task('现在通过已保留的引用找回“第一张 scene-a.png”的原图，必须真正恢复并查看图片，不依据摘要或旧答案猜测。只看第一张，不读取第二张，不访问空间文件或MCP。最终JSON回答 {"redCircles":红圆数,"total":独立图形总数,"star":"TL/TR/BL/BR"}。');
    assert.ok(r.calls.some(c => c.name === 'read_history_image' && c.args.imageId === state.sourceA[0].id));
    assert.deepEqual(nativeHashes(r.wire), [state.sourceA[0].sha256]);
    assert.ok(!r.calls.some(c => ['read_image', 'call_mcp_tool', 'read_documents'].includes(c.name)));
    assert.ok(!r.traffic.some(t => t.path.endsWith('/content')));
    const answer = JSON.parse([...r.answer.matchAll(/\{[^{}]*"redCircles"[^{}]*\}/g)].at(-1)[0]);
    assert.deepEqual(answer, { redCircles: 3, total: 6, star: 'TR' });
    const preview = page.locator(`.agent-turn[data-turn-id="${r.turnId}"] .agent-history-image`).first();
    await preview.getByRole('button', { name: /查看原图/ }).click(); await preview.locator('img').waitFor();
    assert.equal(await preview.locator('img').evaluate(i => i.naturalWidth), 640);
    await shot('03-original-after-compression-and-delete.png');
  });
  await check('revoked source and foreign owner cannot fetch persisted pixels', async () => {
    await choose(state.target); await allowSource(state.source, false);
    const r = await task(`只尝试read_history_image(imageId="${state.sourceA[0].id}")，确认取消来源后不能读取；不要绕路，也不要复述旧图片内容。`);
    assert.ok(r.results.some(m => m.name === 'read_history_image' && jsonTool(m).error === 'HISTORY_UNAVAILABLE'));
    assert.equal(imageParts(r.wire).length, 0);
    const denied = await page.evaluate(async ({ sessionId, imageId }) => { const { agentHistory } = await import('/src/agent/history.ts');
      try { await agentHistory.readImage(999999999, sessionId, imageId); return false; } catch { return true; }
    }, { sessionId: state.target, imageId: state.sourceA[0].id }); assert.equal(denied, true);
    await shot('04-revoked-image-access.png');
  });
  await check('removing final reference releases its blobs after source deletion', async () => {
    await choose(state.target); await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
    const removeButtons = page.getByRole('button', { name: '移除这条引用', exact: true, includeHidden: true });
    while (await removeButtons.count()) {
      const count = await removeButtons.count(), button = removeButtons.first();
      if (!await button.isVisible()) await button.locator('..').locator(':scope > summary').click();
      await button.click(); await until(async () => await removeButtons.count() < count); await readyPanel();
    }
    const rows = await stored(); assert.ok(!rows.some(row => [...state.sourceA, ...state.sourceB].some(i => i.id === row.id)),
      JSON.stringify({ rows, target: state.target, refs: (await session()).session.references.map(r => r.id) }));
    state.refsRemoved = true; await persist();
  });
  await check('official MCP images persist and recover after compaction without another screenshot', async () => {
    await newSession('mcpSource'); await configure(32768); await visionEnabled(true);
    if (!state.mcpImage) {
      const r = await task('使用视觉浏览器打开 http://127.0.0.1:15192/scene/b 并截图，截图不要传filename，让工具返回图片。只允许导航和截图，不用OCR、脚本或读源码。最终只答已查看，不描述画面。');
      state.mcpImage = r.turn.messages.flatMap(m => m.images ?? [])[0]; assert.ok(state.mcpImage);
      assert.deepEqual(nativeHashes(r.wire), [state.mcpImage.sha256]); await persist();
    }
    await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
    await page.getByRole('checkbox', { name: '下次执行前整理历史与引用', exact: true }).check();
    await task('暂时搁置图片。只回答你好，不调用工具。');
    await page.reload(); await openWorkspaceAgent(); await choose(state.mcpSource); await visionEnabled(true);
    const r = await task('从本机历史恢复刚才的截图原图，不能重新截图或使用MCP，不能按文字摘要猜。最终JSON回答 {"redCircles":红圆数,"total":独立图形总数,"star":"TL/TR/BL/BR"}。');
    assert.ok(r.calls.some(c => c.name === 'read_history_image' && c.args.imageId === state.mcpImage.id));
    assert.deepEqual(nativeHashes(r.wire), [state.mcpImage.sha256]);
    assert.ok(!r.calls.some(c => c.name === 'call_mcp_tool'));
    const answer = JSON.parse([...r.answer.matchAll(/\{[^{}]*"redCircles"[^{}]*\}/g)].at(-1)[0]); assert.deepEqual(answer, { redCircles: 2, total: 5, star: 'BL' });
    await shot('05-mcp-original-restored.png');
  });
  await check('active task compaction can restore original image by stable id', async () => {
    await choose(state.mcpSource); await configure(32768);
    const r = await task('先恢复本机历史里的截图看一遍，暂不描述；然后读取空间“长资料.txt”，每页最多3000字符，使用nextOffset和revision连续读到末尾。最后必须再次用read_history_image恢复原截图查看，不能仅凭摘要，然后用JSON回答 {"audit":"文中审计号","redCircles":红圆数,"star":"TL/TR/BL/BR"}。不准重新截图，不用OCR。');
    assert.ok(r.wire.some(b => b.messages[0].content.startsWith('你是任务工作记忆整理器')));
    assert.ok(r.calls.filter(c => c.name === 'read_history_image' && c.args.imageId === state.mcpImage.id).length >= 2);
    assert.deepEqual(nativeHashes(r.wire), [state.mcpImage.sha256]);
    const answer = JSON.parse([...r.answer.matchAll(/\{[^{}]*"audit"[^{}]*\}/g)].at(-1)[0]);
    assert.deepEqual(answer, { audit: state.audit, redCircles: 2, star: 'BL' });
    await shot('06-active-compaction-original-restored.png');
  });
  await check('image quotas and corrupt image rejection use real browser storage', async () => {
    const r = await page.evaluate(async ({ sessionId, turnId }) => { const { agentHistory } = await import('/src/agent/history.ts'); const { api } = await import('/src/api.ts'); const owner = Number(api.currentUserId());
      const errors = []; for (const blob of [new Blob(['not an image'], { type: 'image/png' }), new Blob([new Uint8Array(5 * 1024 * 1024 + 1)], { type: 'image/png' })]) {
        try { await agentHistory.saveImage(owner, sessionId, turnId, blob, 'invalid.png'); errors.push('accepted'); } catch (e) { errors.push(e.message); }
      } return errors;
    }, { sessionId: state.mcpSource, turnId: (await session(state.mcpSource)).turns[0].id });
    assert.ok(r.every(x => x !== 'accepted')); return { rejected: r, note: 'Actual Blob validation/storage boundary, no provider response substituted.' };
  });
  await check('native IndexedDB v1 upgrade preserves genuine existing conversation records', async () => {
    const legacy = await session(state.disabled);
    const result = await page.evaluate(async ({ legacy, dbName }) => {
      const db = await new Promise((resolve, reject) => { const req = indexedDB.open(dbName, 1);
        req.onupgradeneeded = () => { req.result.createObjectStore('sessions', { keyPath: 'id' }).createIndex('ownerId', 'ownerId'); req.result.createObjectStore('turns', { keyPath: 'id' }).createIndex('sessionId', 'sessionId'); };
        req.onsuccess = () => resolve(req.result); req.onerror = reject; });
      await new Promise((resolve, reject) => { const tx = db.transaction(['sessions', 'turns'], 'readwrite');
        tx.objectStore('sessions').put(legacy.session); for (const turn of legacy.turns) tx.objectStore('turns').put(turn); tx.oncomplete = resolve; tx.onerror = reject; }); db.close();
      const { AgentHistoryStore } = await import('/src/agent/history.ts'); const store = new AgentHistoryStore(dbName);
      const saved = { session: await store.get(legacy.session.ownerId, legacy.session.id), turns: await store.turns(legacy.session.ownerId, legacy.session.id) };
      const schema = await new Promise((resolve, reject) => { const req = indexedDB.open(dbName); req.onsuccess = () => { resolve({ version: req.result.version, stores: [...req.result.objectStoreNames] }); req.result.close(); }; req.onerror = reject; });
      await new Promise((resolve, reject) => { const req = indexedDB.deleteDatabase(dbName); req.onsuccess = resolve; req.onerror = reject; }); return { saved, schema };
    }, { legacy, dbName: 'agent-images-migration-' + run });
    assert.deepEqual(result.saved, legacy); assert.equal(result.schema.version, 2); assert.ok(result.schema.stores.includes('images'));
    return { recordsUnchanged: true, schema: result.schema, data: 'Copied actual UI-generated conversation, no invented model/tool messages.' };
  });
  await check('real second account cannot read private workspace or first account image history', async () => {
    if (!state.privateWorkspace) { state.privateWorkspace = await api('/workspaces', 'POST', { name: '隔离图片-' + run, description: '' }); await persist(); }
    if (!state.privateImage) {
      state.privateImage = await page.evaluate(async ({ w, bytes }) => { const { api } = await import('/src/api.ts'); const f = new FormData();
        f.append('file', new File([new Uint8Array(bytes)], 'private.png', { type: 'image/png' })); return api.request(`/workspaces/${w}/files`, { method: 'POST', body: f });
      }, { w: state.privateWorkspace.id, bytes: [...pictures.get('a')] }); await persist();
    }
    if (!state.secondRegistered) {
      state.secondEmail = `agent-image-other-${run}@example.com`; state.secondPassword = 'Real!' + randomUUID(); await persist();
      await page.evaluate(async ({ email, password }) => { const { api } = await import('/src/api.ts'); await api.register(email, password, '图片隔离验收'); }, { email: state.secondEmail, password: state.secondPassword });
      state.secondRegistered = true; await persist();
    }
    await switchAccount(state.secondEmail, state.secondPassword);
    try {
      if (!state.secondWorkspace) { state.secondWorkspace = await api('/workspaces', 'POST', { name: '第二账号-' + run, description: '' }); await persist(); }
      await page.reload(); await page.locator('.space-nav button').filter({ hasText: '第二账号-' + run }).click();
      await page.getByRole('button', { name: '空间助手', exact: true }).click(); await readyPanel(); await configure(); await visionEnabled(true);
      const permission = await page.evaluate(async ({ workspace, node, sessionId, imageId }) => {
        const { api } = await import('/src/api.ts'); const { agentHistory } = await import('/src/agent/history.ts');
        let remote, local; try { await api.request(`/workspaces/${workspace}/read/nodes`, { method: 'POST', body: JSON.stringify([node]) }); remote = 'allowed'; } catch (e) { remote = e.code; }
        try { await agentHistory.readImage(Number(api.currentUserId()), sessionId, imageId); local = 'allowed'; } catch { local = 'denied'; } return { remote, local };
      }, { workspace: state.privateWorkspace.id, node: state.privateImage.id, sessionId: state.mcpSource, imageId: state.mcpImage.id });
      assert.notEqual(permission.remote, 'allowed'); assert.equal(permission.local, 'denied');
      const r = await task(`验证隔离：只尝试read_image读取节点${state.privateImage.id}，再用read_history_image读取imageId="${state.mcpImage.id}"。如果拒绝就报告，不寻找替代途径、不猜图片。`);
      assert.ok(r.results.some(m => m.name === 'read_image' && jsonTool(m).error));
      assert.ok(r.results.some(m => m.name === 'read_history_image' && jsonTool(m).error === 'HISTORY_UNAVAILABLE'));
      assert.equal(imageParts(r.wire).length, 0); await shot('07-real-second-account-isolation.png');
      return permission;
    } finally {
      if (state.secondWorkspace) await api(`/workspaces/${state.secondWorkspace.id}`, 'DELETE');
      await switchAccount(state.email, state.password); await page.reload(); await openWorkspaceAgent(); await choose(state.mcpSource);
    }
  });
  await check('deduplicated blob retains explicit reference and current-session provenance', async () => {
    if (!state.duplicateFile) { state.duplicateFile = await uploadBytes('duplicate.png', pictures.get('a'), 'image/png'); await persist(); }
    await newSession('duplicateOwn'); await visionEnabled(true);
    if (!state.duplicateOwnImage) {
      const r = await task('用read_image实际查看当前空间的duplicate.png，只回答已查看，不读其他图片。');
      state.duplicateOwnImage = r.turn.messages.flatMap(m => m.images ?? [])[0]; assert.ok(state.duplicateOwnImage); await persist();
    }
    await newSession('duplicateSource');
    if (!state.duplicateSourceImage) {
      const r = await task('用read_image实际查看当前空间的duplicate.png，只回答已查看，不读其他图片。');
      state.duplicateSourceImage = r.turn.messages.flatMap(m => m.images ?? [])[0]; assert.ok(state.duplicateSourceImage); await persist();
    }
    assert.equal(state.duplicateOwnImage.id, state.duplicateSourceImage.id);
    assert.notEqual(state.duplicateOwnImage.sourceSessionId, state.duplicateSourceImage.sourceSessionId);
    assert.equal((await stored()).filter(row => row.id === state.duplicateOwnImage.id).length, 1);
    await choose(state.duplicateOwn); await allowSource(state.duplicateSource);
    const selected = await task('浏览已勾选会话，把其中查看duplicate.png的那轮引入作为引用；本轮只筛选，不要加载像素。');
    assert.equal(imageParts(selected.wire).length, 0);
    const ref = selected.saved.session.references.find(r => r.sourceSessionId === state.duplicateSource); assert.ok(ref);
    const args = { imageId: state.duplicateOwnImage.id, referenceId: ref.id, offset: 0 };
    const r = await task(`只调用一次read_history_image，按这个JSON定位到指定引用：${JSON.stringify(args)}。实际看图后只答红圆数量，不要通过本会话其他来源替代。`);
    assert.equal(r.calls.length, 1); assert.deepEqual(r.calls[0].args, args);
    assert.deepEqual(nativeHashes(r.wire), [state.duplicateOwnImage.sha256]);
    assert.ok(r.results.some(m => jsonTool(m).level === 'original_image' && jsonTool(m).images[0].referenceId === ref.id));
    await shot('08-deduplicated-provenance.png'); return { blobShared: true, explicitReferencePreserved: true };
  });
  if (process.env.AGENT_REAL_BOUNDARIES === '1') await (await import('./agent-images-boundaries-real.mjs')).runBoundaries({
    check, task, newSession, choose, allowSource, session, configure, visionEnabled, api, uploadBytes, stored,
    removeSession, readyPanel, openWorkspaceAgent, shot, persist, page, state, report, pictures, nativeHashes, imageParts, jsonTool, hash,
  });
  await check('cleanup own test files and images only', async () => {
    const nodes = await api(`/workspaces/${state.workspace}/nodes?limit=100&afterId=0`);
    assert.ok(nodes.every(n => [state.imageA.id, state.imageB.id, state.longFile.id, state.duplicateFile?.id, ...Object.values(state.boundaryFiles ?? {}).map(n => n.id)].includes(n.id)));
    for (const node of nodes) await api(`/workspaces/${state.workspace}/nodes/${node.id}?rowVersion=${node.rowVersion}`, 'DELETE');
    if (state.privateImage) await api(`/workspaces/${state.privateWorkspace.id}/nodes/${state.privateImage.id}?rowVersion=${state.privateImage.rowVersion}`, 'DELETE');
    if (state.privateWorkspace) await api(`/workspaces/${state.privateWorkspace.id}`, 'DELETE');
    const ownSessions = await page.evaluate(async () => { const { api } = await import('/src/api.ts'); const { agentHistory } = await import('/src/agent/history.ts'); return (await agentHistory.list(Number(api.currentUserId()))).map(s => s.id); });
    for (const id of [state.mcpSource, state.duplicateOwn, state.duplicateSource, ...Object.entries(state).filter(([k]) => k.startsWith('boundarySession')).map(([, v]) => v)].filter(id => id && ownSessions.includes(id))) await removeSession(id);
    assert.equal((await stored()).length, 0);
    await api(`/workspaces/${state.workspace}`, 'DELETE'); state.cleaned = true;
    report.cleanup = { workspaceIds: [state.workspace, state.privateWorkspace?.id, state.secondWorkspace?.id].filter(Boolean), archived: true, imagesRemaining: 0, syntheticAccountsRetained: state.secondRegistered ? 2 : 1 }; await persist();
  });
  report.passed = [...new Map(report.cases.map(c => [c.name, c])).values()].every(c => c.passed); report.finishedAt = new Date().toISOString(); await persist();
} catch (e) { report.passed = false; report.errors.push({ case: activeCase, error: redact(e.stack) }); console.error(redact(e.stack)); process.exitCode = 1; }
finally {
  await Promise.allSettled(pending); await persist();
  await bridge?.close(); await context?.close(); server?.kill(); await new Promise(resolve => fixtures ? fixtures.close(resolve) : resolve());
  console.log(JSON.stringify({ run, passed: report.passed, requests: report.requests.length, cases: report.cases.map(c => ({ name: c.name, passed: c.passed })) }));
}
