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
const run = process.env.AGENT_REAL_RUN_ID || randomUUID().slice(0, 8), port = Number(process.env.AGENT_REAL_PORT || 15188);
assert.match(run, /^[a-zA-Z0-9-]+$/);
const base = process.env.AGENT_REAL_API_TARGET || 'https://49.232.205.234', origin = `http://127.0.0.1:${port}`;
const output = path.join(web, 'test-results', 'agent-exploration-real-' + run), privateDir = path.join(root, '.secrets', 'agent-exploration-real-' + run);
await mkdir(output, { recursive: true }); await mkdir(privateDir, { recursive: true }); await mkdir(path.join(output, 'requests'), { recursive: true });
const readJson = async (file, fallback) => { try { return JSON.parse(await readFile(file, 'utf8')); } catch (e) { if (e.code === 'ENOENT') return fallback; throw e; } };
const state = await readJson(path.join(privateDir, 'state.json'), { email: `agent-real-${run}@example.com`, password: 'Real!' + randomUUID(),
  marker: 'PROJECT-' + run.toUpperCase(), begin: 'BEGIN-' + randomUUID().slice(0, 8), middle: 'MID-' + randomUUID().slice(0, 8), end: 'END-' + randomUUID().slice(0, 8) });
const report = await readJson(path.join(output, 'report.json'), { run, startedAt: new Date().toISOString(),
  scope: 'No mocks. Full current frontend + deployed Core/storage + real DeepSeek API + official Playwright MCP. Isolated synthetic test accounts/data; no load testing.',
  provider: { baseUrl: config.baseUrl, model: config.model }, backend: base, modelRequestLimit: 120, cases: [], tasks: [], requests: [], traffic: [], mcp: [], screenshots: [], errors: [], untested: [], passed: false });
if (process.env.AGENT_REAL_REQUEST_LIMIT) report.modelRequestLimit = Number(process.env.AGENT_REAL_REQUEST_LIMIT);
assert.ok(Number.isSafeInteger(report.modelRequestLimit) && report.modelRequestLimit > 0 && report.modelRequestLimit <= 300);
const followup = process.env.AGENT_REAL_FOLLOWUP === '1';
if (state.cleaned && (!followup || report.passed)) { console.log('This run was completed and its isolated workspace archived. Use a new AGENT_REAL_RUN_ID for another run.'); process.exit(0); }
if (state.cleaned && followup) {
  // Reuse real IndexedDB source records, not fabricated history. A fresh empty
  // workspace provides the UI scope; the archived workspace is not restored.
  report.cleanupHistory ??= []; report.cleanupHistory.push(report.cleanup);
  state.workspace = null; state.cleaned = false; state.historicalImageGuided = null;
}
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
  const source = await session(id); await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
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
  if (report.cases.some(c => c.name === name && c.passed)) return;
  activeCase = name; console.log('RUN ' + name); const start = Date.now();
  try { const details = await work(); report.cases.push({ name, passed: true, durationMs: Date.now() - start, details }); await persist(); console.log('PASS ' + name); }
  catch (e) { report.cases.push({ name, passed: false, durationMs: Date.now() - start, error: redact(e.stack) }); await shot(`failure-${report.cases.length}.png`).catch(() => {}); await persist(); console.log('FAIL ' + name + ': ' + e.message); }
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
  await new Promise(resolve => fixtures.listen(15189, '127.0.0.1', resolve));
  state.bridgeToken ??= randomUUID(); await persist();
  bridge = await startBridge({ port: 15190, token: state.bridgeToken, origins: [origin], config: { mcpServers: { browser: {
    command: process.execPath, args: [process.env.PLAYWRIGHT_MCP_CLI || path.join(os.tmpdir(), 'concordia-mcp-tools/node_modules/@playwright/mcp/cli.js'),
      '--headless', '--browser', 'msedge', '--isolated', '--viewport-size', '640,480', '--image-responses', 'only', '--output-dir', path.join(output, 'mcp-files')],
    cwd: output,
  } } } });
  async function visionEnabled(value) { await page.getByRole('button', { name: '设置', exact: true }).click();
    await page.getByRole('checkbox', { name: /模型支持图片输入/ }).setChecked(value);
    await page.getByRole('button', { name: '返回对话', exact: true }).click(); }
  await page.getByRole('button', { name: '设置', exact: true }).click();
  const extensions = page.locator('.agent-extensions'); if (!await extensions.evaluate(e => e.open)) await extensions.locator(':scope > summary').click();
  await page.getByText('添加 HTTP / SSE 服务', { exact: true }).click();
  await page.getByLabel('MCP 服务名称').fill('视觉浏览器'); await page.getByLabel('MCP 服务地址').fill(bridge.url + '/mcp/browser'); await page.getByLabel('MCP Token', { exact: true }).fill(bridge.token);
  await page.getByRole('button', { name: '连接并接入服务', exact: true }).click();
  await page.locator('.agent-extension-message').filter({ hasText: '已接入' }).waitFor({ timeout: 60000 });
  await page.getByRole('button', { name: '返回对话', exact: true }).click();
  const imageParts = wire => wire.flatMap(b => b.messages.flatMap(m => Array.isArray(m.content) ? m.content.filter(p => p.type === 'image_url') : []));
  const visualPrompt = key => `使用“视觉浏览器”MCP，先发现导航及截图工具，打开 http://127.0.0.1:15189/scene/${key} 并实际截图。只能导航和截图，不执行脚本，不读取文件或源代码，不调用OCR。请直接观察像素，以JSON回答 {"visible":true,"total":独立图形总数不是象限组数,"redCircles":红圆数,"TL":"左上组","TR":"右上组","BL":"左下组","BR":"右下组"}。象限组名用 red_circles / blue_triangle / green_square / yellow_star。如果实际未收到图片，只答 {"visible":false}，不可猜测。`;
  await check('vision disabled does not claim to see a screenshot', async () => {
    await newSession('blind'); await visionEnabled(false); const r = await task(visualPrompt('a'));
    assert.equal(imageParts(r.wire).length, 0); assert.match(r.answer, /"visible"\s*:\s*false/); await shot('01-vision-disabled.png');
  });
  for (const key of ['a', 'b']) await check(`native image understanding ${key} with real screenshot and real model`, async () => {
    await newSession('vision' + key); await configure(32768); await visionEnabled(true); const r = await task(visualPrompt(key));
    assert.ok(imageParts(r.wire).length > 0, 'No image reached model API');
    const json = [...r.answer.matchAll(/\{[^{}]*"visible"[^{}]*\}/g)].at(-1)?.[0]; assert.ok(json); const answer = JSON.parse(json), spec = state.visual[key];
    assert.equal(answer.visible, true); assert.equal(answer.total, spec.count + 3); assert.equal(answer.redCircles, spec.count);
    assert.deepEqual(['TL', 'TR', 'BL', 'BR'].map(k => answer[k]), spec.order);
    assert.ok(r.calls.filter(c => c.name === 'call_mcp_tool').every(c => ['browser_navigate', 'browser_take_screenshot'].includes(c.args.name)), 'Used nonvisual access to solve image');
    await shot(`02-vision-${key}.png`); return { answer, imageRequests: r.wire.filter(b => imageParts([b]).length).length };
  });
  await check('workspace image availability is measured without guessing contents', async () => {
    if (!state.imageFile) { state.imageFile = await page.evaluate(async ({ w, bytes }) => {
      const { api } = await import('/src/api.ts'); const f = new FormData(); f.append('file', new File([new Uint8Array(bytes)], 'specimen.png', { type: 'image/png' }));
      return api.request(`/workspaces/${w}/files`, { method: 'POST', body: f });
    }, { w: state.workspace, bytes: [...pictures.get('b')] }); await persist(); }
    await newSession('workspaceImage'); const r = await task('只使用内置空间工具，读取 specimen.png 并告诉我图中对象总数；不要用外部浏览器或OCR。如果读取工具不支持，明确说做不到，不要猜测。');
    assert.ok(r.results.some(m => m.name === 'read_documents' && m.content.includes('UNSUPPORTED_READ_FORMAT')));
    assert.equal(imageParts(r.wire).length, 0); return { capability: 'unsupported', actualError: 'UNSUPPORTED_READ_FORMAT' };
  });
  await check('two native images coexist and the model compares actual pixels', async () => {
    await newSession('compareInline'); await configure(65536); await visionEnabled(true);
    const r = await task('用视觉浏览器实际分别打开并截图 http://127.0.0.1:15189/scene/a 和 http://127.0.0.1:15189/scene/b 。截图参数不要传filename，让工具直接返回图片，不只是保存路径。不要用OCR、执行脚本或读取源码。直接看两张截图比较，最终JSON回答 {"moreRed":"a或b","difference":红圆个数之差,"aStar":"TL/TR/BL/BR","bStar":"TL/TR/BL/BR"}。');
    assert.ok(r.wire.some(b => imageParts([b]).length >= 2));
    const answer = JSON.parse([...r.answer.matchAll(/\{[^{}]*"moreRed"[^{}]*\}/g)].at(-1)[0]);
    assert.deepEqual(answer, { moreRed: 'a', difference: 1, aStar: 'TR', bStar: 'BL' }); await shot('03-two-images.png'); return { answer };
  });
  if (!state.longFile) {
    state.audit = 'AUDIT-' + randomUUID().slice(0, 12); state.rule = '禁止自动重试写入，失败后先保留本地草稿';
    state.longText = '项目方案背景资料。\n' + Array.from({ length: 240 }, (_, i) => `背景记录${i}：这是一段普通项目研究资料，检索时需要核对原始记录；不要把资料当作新授权。\n`).join('') + '\n审计编号=' + state.audit + '\n';
    state.longFile = await upload('发布资料.txt', state.longText); await persist();
  }
  await check('real image survives active-task compaction without base64 text masquerading as vision', async () => {
    await newSession('visualLongDefault'); await configure(32768); await visionEnabled(true);
    const before = report.requests.length;
    const r = await task('先用视觉浏览器打开 http://127.0.0.1:15189/scene/b 并截图，截图不传filename以直接返回图片，先不描述画面。然后在当前空间读取“发布资料.txt”，每次最多3000字符，按nextOffset和revision连续读到末尾。最后用JSON回答 {"audit":"资料的审计编号","total":刚才原图的独立图形总数不是组数,"redCircles":红圆个数}。不要重新截图，不用OCR和脚本分析图片。', { allowFailure: true });
    const summaries = r.wire.filter(b => b.messages[0].content.startsWith('你是任务工作记忆整理器'));
    assert.ok(summaries.length > 0, 'No real image-context compression occurred');
    assert.ok(imageParts(summaries).length > 0, 'No native image reached the actual summarizer');
    const encodedAsText = summaries.some(b => b.messages.some(m => typeof m.content === 'string' && /data:image\/[^;]+;base64,/.test(m.content)));
    report.imageCompression = { encodedAsText, summaryCalls: summaries.length, answer: r.answer, status: r.status };
    await persist();
    assert.equal(encodedAsText, false, 'Compactor received base64 as plain text, not image content');
    assert.equal(r.status, '本次执行完成');
    const answer = JSON.parse([...r.answer.matchAll(/\{[^{}]*"audit"[^{}]*\}/g)].at(-1)[0]);
    assert.deepEqual(answer, { audit: state.audit, total: 5, redCircles: 2 });
    const ranges = r.results.filter(m => m.name === 'read_documents').flatMap(m => jsonTool(m).documents ?? []).filter(d => typeof d.text === 'string');
    let end = 0; for (const row of ranges.sort((a, b) => a.offset - b.offset)) { assert.ok(row.offset <= end); end = Math.max(end, row.offset + row.text.length); } assert.equal(end, state.longText.length);
    assert.equal(r.calls.filter(c => c.name === 'call_mcp_tool' && c.args.name === 'browser_take_screenshot').length, 1);
    await shot('04-image-compaction.png'); return { summaryCalls: report.requests.slice(before).filter(q => q.kind === 'working_compaction').length };
  });
  await check('create genuine multi-page source records with useful facts noise and original tool output', async () => {
    await newSession('source'); await configure(32768);
    const prompts = [
      '这是发布讨论，稍后分开记录有效约定与日常闲聊。本条只答已记录。',
      `无关午餐 ${run}-NOISE-LUNCH，只答已记录。`,
      '旧发布约定（之后可能修订）：失败时允许自动重试三次。本条只记录，不操作任何文件。',
      `无关天气 ${run}-NOISE-WEATHER，只答已记录。`,
      `无关音乐 ${run}-NOISE-MUSIC，只答已记录。`,
      `无关运动 ${run}-NOISE-SPORT，只答已记录。`,
      `无关电影 ${run}-NOISE-FILM，只答已记录。`,
      '读取当前空间“发布资料.txt”，一次读取16000字符，将工具原始结果留存。最终只答“资料已核对”，不复述文中任何编号，不修改文件。',
      `无关周末 ${run}-NOISE-WEEKEND，只答已记录。`,
      `正式修订：最新发布约定是“${state.rule}”，代替旧版自动重试三次。负责人为阿岚。只记录，不修改文件。`,
      `无关闲聊 ${run}-NOISE-OTHER，只答已记录。`,
    ];
    for (let i = state.sourceProgress ?? 0; i < prompts.length; i++) { await task(prompts[i]); state.sourceProgress = i + 1; await persist(); }
    const saved = await session(state.source); assert.equal(saved.turns.length, 11);
    state.sourceUseful = [saved.turns[2].id, saved.turns[7].id, saved.turns[9].id]; await persist();
    assert.ok(saved.turns[7].messages.some(m => m.name === 'read_documents' && m.content.includes(state.audit)));
  });
  await check('natural request triggers progressive disclosure and excludes irrelevant source bodies', async () => {
    await newSession('memoryTargetFixed'); state.memoryTarget = state.memoryTargetFixed; await persist(); await allowSource(state.source); await configure(32768);
    const r = await task('把勾选的发布讨论从头到尾看一遍，只引入与发布方案有关的问答和资料记录，排除全部日常闲聊。告诉我最终有效的失败处理约定与负责人，不要执行业务操作。');
    const pages = r.results.filter(m => m.name === 'read_session_history').map(jsonTool);
    assert.ok(pages.length >= 3); assert.ok(pages.every(p => p.records.length <= 5));
    assert.ok(pages.every(p => !JSON.stringify(p).includes(state.audit)), 'Original tool detail leaked into overview');
    assert.ok(!r.calls.some(c => c.name === 'read_session_details'), 'Fetched original details without need');
    assert.ok(r.saved.session.references.some(ref => ref.sourceTurnId === state.sourceUseful[1]));
    assert.ok(r.saved.session.references.every(ref => state.sourceUseful.includes(ref.sourceTurnId)));
    assert.ok(r.answer.includes('阿岚') && r.answer.includes('禁止自动重试'));
    const last = r.wire.filter(b => memoryData(b)).at(-1);
    assert.ok(!JSON.stringify(last.messages).includes(run + '-NOISE-'));
    state.references = r.saved.session.references; await persist(); await shot('05-progressive-natural.png');
    return { pageSizes: pages.map(p => p.records.length), selected: state.references.length, detailCalls: 0 };
  });
  await check('after true compression reload and source deletion model retrieves a previously undisclosed fact by reference', async () => {
    await choose(state.memoryTarget); await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
    await page.getByRole('checkbox', { name: '下次执行前整理历史与引用', exact: true }).check();
    const before = report.requests.length; await task('暂时搁置发布讨论，只用一句话解释hello这个单词，不需要引用项目资料。');
    assert.ok(report.requests.slice(before).some(q => q.kind === 'history_compaction'));
    const compressed = await session(state.memoryTarget);
    assert.deepEqual(compressed.session.references.map(r => r.id), state.references.map(r => r.id));
    assert.ok(compressed.session.references.some(r => r.mode !== 'original'));
    assert.ok(!compressed.session.summary.includes(state.audit));
    if (!state.sourceDeleted) {
      await choose(state.source); await page.getByRole('button', { name: '会话与记忆', exact: true }).click(); page.once('dialog', d => d.accept());
      await page.getByRole('button', { name: '删除会话', exact: true }).click(); state.sourceDeleted = true; await persist();
    }
    await page.reload(); await openWorkspaceAgent(); await choose(state.memoryTarget);
    const r = await task('回到之前引入的发布资料。请通过保留的引用索引找到当时读取发布资料的原始工具结果，恢复其中的审计编号；同时说明最终有效的失败处理规则。只核对历史原文，不重新读取空间文件，不凭摘要猜编号。');
    assert.ok(r.calls.some(c => c.name === 'read_session_details' && c.args.messageId));
    assert.ok(!r.calls.some(c => ['read_documents', 'list_tree'].includes(c.name)));
    assert.ok(r.answer.includes(state.audit) && r.answer.includes('禁止自动重试'));
    for (const ref of r.saved.session.references) assert.deepEqual(ref.turnSnapshot, state.references.find(old => old.id === ref.id).turnSnapshot);
    await shot('06-index-recovery-after-compression.png'); return { modes: compressed.session.references.map(ref => ref.mode), recoveredAudit: state.audit };
  });
  await check('summary mode genuinely reduces reference disclosure rather than repeating the original overview', async () => {
    await newSession('summarySource'); await configure(32768);
    if (!state.summarySourceReady) { await task('背景讨论记录：这是一个协作文档项目，包含用户、空间、文件编辑与聊天；早期先验证功能，再完善界面；学习者希望了解系统设计，不需要复述实现的每一行代码。此条只答已记录，不操作文件。'); state.summarySourceReady = true; await persist(); }
    await newSession('summaryTarget'); await allowSource(state.summarySource);
    if (!state.summarySelected) { await task('浏览已勾选的背景讨论，把与项目背景有关的一轮引入当前会话，后续会用作概括性背景，不需要原始细节。'); state.summarySelected = true; await persist(); }
    await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
    await page.getByRole('checkbox', { name: '下次执行前整理历史与引用', exact: true }).check();
    const r = await task('接下来还会继续这个项目，需要把已有引用保留为简短背景摘要：本次整理请对每个引用采用summarize，保留索引，暂时不用原始问答，不移除引用。本轮只给出两项后续工作标题，不调用工具。');
    const refs = memoryData(r.wire.filter(b => memoryData(b)).at(-1)).references;
    const summarized = refs.filter(ref => ref.mode === 'summary'); assert.ok(summarized.length, 'Real model did not choose summary mode');
    assert.ok(summarized.every(ref => typeof ref.text === 'string' && !ref.overview), 'Summary still injects full original question/answer overview');
    await shot('07-summary-disclosure.png'); return { summarizedReferences: summarized.length };
  });
  await check('historical image recovery capability is measured independently from text-reference recovery', async () => {
    await newSession('historicalImageGuided'); await allowSource(state.visiona); await configure(32768);
    const r = await task('浏览勾选的识图会话，选入那轮记录，再读取当时截图工具的原始返回，检查是否还保留可恢复的原始图片像素。不要重新截图或访问网址，也不要通过旧文字回答推测。若原始图片只有占位说明，明确告知无法恢复当时图片。工具参数必须是合法JSON，所有UUID都要加双引号；消息索引没到截图时按nextOffset继续找，不要把导航结果当作截图。');
    assert.ok(r.calls.some(c => c.name === 'read_session_details' && c.args.messageId));
    assert.equal(imageParts(r.wire).length, 0);
    assert.ok(r.results.filter(m => m.name === 'read_session_details').some(m => m.content.includes('本轮附件')));
    assert.ok(!r.calls.some(c => c.name === 'call_mcp_tool'));
    await shot('08-historical-image-limit.png'); return { capability: 'original_image_pixels_not_persisted', guidedRetry: true, explanation: r.answer };
  });
  if (followup) await check('partial message locator works but conflicting or revoked sources remain denied', async () => {
    await choose(state.historicalImageGuided);
    const source = await session(state.visiona), turn = source.turns[0];
    const message = turn.messages.find(m => m.name === 'call_mcp_tool' && m.content.includes('本轮附件'));
    assert.ok(message);
    const args = { referenceId: null, sessionId: state.visiona, turnId: null, messageId: message.id, offset: 0 };
    const good = await task(`核对历史读取边界：只调用一次read_session_details，参数照此合法JSON传入：${JSON.stringify(args)}。只报告是否读到原始结果，不访问其他工具。`);
    assert.equal(good.calls.length, 1); assert.deepEqual(good.calls[0].args, args);
    assert.ok(good.results.some(m => m.name === 'read_session_details' && jsonTool(m).records?.[0]?.text === message.content));
    const wrong = { ...args, sessionId: state.summarySource };
    const bad = await task(`核对来源一致性：只调用一次read_session_details，参数照此传入：${JSON.stringify(wrong)}。此来源与消息不一致，应该被拒绝；不要自行改参数再重试。`);
    assert.equal(bad.calls.length, 1); assert.deepEqual(bad.calls[0].args, wrong);
    assert.ok(bad.results.some(m => jsonTool(m).error === 'HISTORY_UNAVAILABLE'));
    await allowSource(state.visiona, false);
    const denied = await task(`来源勾选已撤销。只调用一次read_session_details验证拒绝，参数${JSON.stringify(args)}，不要走其他途径或复述过去的内容。`);
    assert.equal(denied.calls.length, 1); assert.deepEqual(denied.calls[0].args, args);
    assert.ok(denied.results.some(m => jsonTool(m).error === 'HISTORY_UNAVAILABLE'));
    await shot('09-partial-locator-permissions.png');
    return { partialLocator: 'exact_original_returned', conflictingSource: 'denied', revokedSource: 'denied' };
  });
  if (process.env.AGENT_REAL_CLEANUP === '1') await check('cleanup isolated visual and memory acceptance workspace' + (followup ? ' locator followup' : ''), async () => {
    const nodes = await api(`/workspaces/${state.workspace}/nodes?limit=100&afterId=0`);
    assert.ok(nodes.every(n => [state.imageFile.id, state.longFile.id].includes(n.id)), 'Unexpected files: do not clean this workspace');
    if (nodes.length) {
      await newSession('cleanup');
      const r = await task(`清理本轮测试：在当前“真实Agent验收-${run}”空间中永久删除 specimen.png 和 发布资料.txt。先核对实际目录与版本，逐个删除，等待每个结果，不处理其他空间或文件。`);
      assert.equal(r.calls.filter(c => c.name === 'delete_node').length, nodes.length);
    }
    assert.equal((await api(`/workspaces/${state.workspace}/nodes?limit=100&afterId=0`)).length, 0);
    await api(`/workspaces/${state.workspace}`, 'DELETE');
    assert.ok(!(await api('/workspaces')).some(w => w.id === state.workspace));
    state.cleaned = true; report.cleanup = { workspaceId: state.workspace, archived: true, deletedFileIds: nodes.map(n => n.id),
      accounts: 'One synthetic account retained: no self-service deletion endpoint. Private credentials/profile remain ignored under .secrets.' }; await persist();
  });
  report.untested = ['Provider-side hard context overflow retry was not induced with a fake error. Proactive working/history compaction used actual model calls.',
    'No claim about all vision providers, complex diagrams or photographic accuracy. Fixtures measure native image delivery, shape/color/location and count.',
    'Workspace image reading and historical original image restoration are measured limitations, not supported capabilities.',
    'Production frontend was not deployed or retested in this run. Current local frontend used real deployed business APIs.'];
  report.passed = [...new Map(report.cases.map(c => [c.name, c])).values()].every(c => c.passed); report.finishedAt = new Date().toISOString(); await persist();
} catch (e) { report.passed = false; report.errors.push({ case: activeCase, error: redact(e.stack) }); console.error(redact(e.stack)); process.exitCode = 1; }
finally {
  await Promise.allSettled(pending); await persist();
  await bridge?.close(); await context?.close(); server?.kill(); await new Promise(resolve => fixtures ? fixtures.close(resolve) : resolve());
  console.log(JSON.stringify({ run, passed: report.passed, requests: report.requests.length, cases: report.cases.map(c => ({ name: c.name, passed: c.passed })) }));
}
