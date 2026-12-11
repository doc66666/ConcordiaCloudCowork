// NO MOCKS: current full application, real deployed business APIs, real model and public Exa MCP.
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
const require = createRequire(import.meta.url), { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..'), web = path.join(root, 'frontend/web');
const config = JSON.parse(await readFile(process.env.AGENT_TEST_CONFIG || path.join(root, '.secrets/agent-test.json'), 'utf8'));
assert.ok(config.baseUrl && config.model && config.apiKey);
const run = process.env.AGENT_REAL_RUN_ID || randomUUID().slice(0, 8), port = Number(process.env.AGENT_REAL_PORT || 15187);
assert.match(run, /^[a-zA-Z0-9-]+$/);
const base = process.env.AGENT_REAL_API_TARGET || 'https://49.232.205.234', origin = `http://127.0.0.1:${port}`;
const output = path.join(web, 'test-results', 'agent-context-real-' + run), privateDir = path.join(root, '.secrets', 'agent-context-real-' + run);
await mkdir(output, { recursive: true }); await mkdir(privateDir, { recursive: true }); await mkdir(path.join(output, 'requests'), { recursive: true });
const readJson = async (file, fallback) => { try { return JSON.parse(await readFile(file, 'utf8')); } catch (e) { if (e.code === 'ENOENT') return fallback; throw e; } };
const state = await readJson(path.join(privateDir, 'state.json'), { email: `agent-real-${run}@example.com`, password: 'Real!' + randomUUID(),
  marker: 'PROJECT-' + run.toUpperCase(), begin: 'BEGIN-' + randomUUID().slice(0, 8), middle: 'MID-' + randomUUID().slice(0, 8), end: 'END-' + randomUUID().slice(0, 8) });
const report = await readJson(path.join(output, 'report.json'), { run, startedAt: new Date().toISOString(),
  scope: 'No mocks. Full current frontend + deployed Core/storage + real DeepSeek API + real Exa MCP. Isolated synthetic test accounts/data; no load testing.',
  provider: { baseUrl: config.baseUrl, model: config.model }, backend: base, modelRequestLimit: 120, cases: [], tasks: [], requests: [], traffic: [], mcp: [], screenshots: [], errors: [], untested: [], passed: false });
if (process.env.AGENT_REAL_REQUEST_LIMIT) report.modelRequestLimit = Number(process.env.AGENT_REAL_REQUEST_LIMIT);
assert.ok(Number.isSafeInteger(report.modelRequestLimit) && report.modelRequestLimit > 0 && report.modelRequestLimit <= 300);
if (state.cleaned) { console.log('This run was completed and its isolated workspace archived. Use a new AGENT_REAL_RUN_ID for another run.'); process.exit(0); }
report.passed = false; report.finishedAt = null; report.lastStartedAt = new Date().toISOString();
const redact = text => [config.apiKey, state.password, state.secondPassword].filter(Boolean).reduce((s, key) => s.replaceAll(key, '[REDACTED]'), String(text))
  .replace(/Bearer\s+[A-Za-z0-9._-]+/g, 'Bearer [REDACTED]');
const hash = text => createHash('sha256').update(text).digest('hex');
let server, context, page, activeCase = 'setup';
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
  await page.locator('.agent-session-choice').filter({ hasText: source.session.title }).getByRole('checkbox').setChecked(checked); await readyPanel();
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
    traffic: report.traffic.slice(traffic), notices: await page.locator('.agent-note').allTextContents() };
  report.tasks.push(evidence); await writeFile(path.join(output, `task-${report.tasks.length}-history.json.gz`), gzipSync(redact(JSON.stringify(saved)))); await persist();
  if (options.cancel) assert.match(status, /^已停止/); else assert.equal(status, '本次执行完成', (await page.locator('#agent-panel [role=alert]').allTextContents()).join(' '));
  return { ...evidence, saved, turn, wire: [...bodies.entries()].filter(([n]) => n > before).map(([, body]) => body) };
}
async function check(name, work) {
  if (report.cases.some(c => c.name === name && c.passed)) return;
  activeCase = name; console.log('RUN ' + name); const start = Date.now();
  try { const details = await work(); report.cases.push({ name, passed: true, durationMs: Date.now() - start, details }); await persist(); console.log('PASS ' + name); }
  catch (e) { report.cases.push({ name, passed: false, durationMs: Date.now() - start, error: redact(e.stack) }); await shot(`failure-${report.cases.length}.png`).catch(() => {}); await persist(); throw e; }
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

  await check('real model creates seven source turns including a real cpp upload', async () => {
    state.source ??= await page.getByLabel('当前 Agent 会话').inputValue(); await choose(state.source); await persist();
    const prompts = [
      '这是项目交付讨论。随后会分开记录项目约定和无关闲聊，本条只回答“已记录”。',
      `无关闲聊：午餐口令 NOISE-LUNCH-${run}，喜欢吃面。本条只回答“已记录”，不调用工具。`,
      `项目约定：项目代号 ${state.marker}，负责人阿青，代码示例必须保留项目代号注释。请在当前空间根目录实际创建 hello-${run}.cpp，内容为一个打印 Hello World 的C++程序，首行写项目代号注释。创建后用一句话报告实际文件ID和版本。`,
      `无关闲聊：天气口令 NOISE-WEATHER-${run}。本条只回答“已记录”，不调用工具。`,
      `无关闲聊：周末口令 NOISE-WEEKEND-${run}。本条只回答“已记录”，不调用工具。`,
      '项目保存约定：原话是“上传失败保留客户端草稿，不自动重试上传”。未来对文档改动时必须遵守。这一条只记录约定，不修改任何文件，回复“已记录”。',
      `无关闲聊：音乐口令 NOISE-MUSIC-${run}。本条只回答“已记录”，不调用工具。`,
    ];
    for (let i = state.sourceProgress ?? 0; i < prompts.length; i++) { await task(prompts[i]); state.sourceProgress = i + 1; await persist(); }
    const saved = await session(state.source); state.usefulTurns = [saved.turns[2].id, saved.turns[5].id];
    const nodes = await api(`/workspaces/${state.workspace}/nodes?limit=100&afterId=0`); state.file = nodes.find(n => n.name === `hello-${run}.cpp`); assert.ok(state.file);
    const text = await api(`/workspaces/${state.workspace}/files/${state.file.id}/content`, 'GET', undefined, true);
    assert.ok(text.includes(state.marker) && text.includes('Hello World')); state.initialText = text;
    assert.ok(saved.turns[2].messages.some(m => ['create_document', 'create_file'].includes(m.name)));
    await shot('01-real-source.png'); await persist(); return { sourceTurns: saved.turns.length, fileId: state.file.id, sha256: hash(text) };
  });
  await check('real model selectively imports useful turns, evicts irrelevant pages and reads actual tool output', async () => {
    await newSession('target'); await allowSource(state.source);
    const r = await task('浏览我勾选的整个项目讨论，只引入与“项目代码示例”和“保存失败规则”有关的两轮问答。午餐、天气、周末、音乐及开场白都无用，不能引入。还要按需查阅创建代码文件那轮的工具原始输出，核对实际文件ID与版本；不能凭助手的回答猜测。最后列出项目代号、负责人、保存规则、文件ID和版本。不要修改任何文件。');
    const source = await session(state.source), useful = new Set(state.usefulTurns);
    assert.equal(r.saved.session.references.length, 2); assert.ok(r.saved.session.references.every(ref => useful.has(ref.sourceTurnId)));
    assert.ok(r.calls.some(c => c.name === 'read_session_details' && c.args.messageId));
    const previews = r.results.filter(m => m.name === 'read_session_history').map(jsonTool); assert.ok(previews.length >= 2); assert.ok(previews.every(p => p.records.length <= 5));
    for (const p of previews) assert.ok(p.records.every(row => !JSON.stringify(row).includes('"created":true')));
    for (const ref of r.saved.session.references) assert.deepEqual(ref.turnSnapshot, source.turns.find(t => t.id === ref.sourceTurnId));
    const last = r.wire.filter(b => memoryData(b)).at(-1); for (const marker of ['LUNCH', 'WEATHER', 'WEEKEND', 'MUSIC']) assert.ok(!JSON.stringify(last.messages).includes(`NOISE-${marker}-${run}`), 'Unselected material remains in model context');
    for (const marker of [state.marker, '阿青', '上传失败保留客户端草稿', String(state.file.id)]) assert.ok(r.answer.includes(marker));
    state.references = r.saved.session.references; await persist(); await shot('02-real-selective-reference.png');
    return { selectedTurnIds: [...useful], references: state.references.map(ref => ref.id), pages: previews.map(p => p.records.length) };
  });
  await check('real independent human lease blocks agent editing, then one actual save succeeds after release', async () => {
    await choose(state.target);
    const lease = await api(`/workspaces/${state.workspace}/files/${state.file.id}/edit-lease`, 'POST', { clientId: randomUUID(), mode: 'HUMAN' });
    try {
      const r = await task(`将 hello-${run}.cpp 首行之前新增一行注释 // EDIT-${run}，其余内容逐字不变并保存。若文件忙锁直接说明失败，不重试、不改名、不创建副本。`);
      assert.ok(r.results.some(m => m.name === 'open_file_for_edit' && JSON.stringify(jsonTool(m)).includes('FILE_EDIT_BUSY')));
      assert.ok(!r.traffic.some(t => t.method === 'PUT' && t.path.endsWith('/content')));
      assert.equal(await api(`/workspaces/${state.workspace}/files/${state.file.id}/content`, 'GET', undefined, true), state.initialText);
    } finally { await api(`/workspaces/${state.workspace}/files/${state.file.id}/edit-lease?token=${encodeURIComponent(lease.token)}`, 'DELETE'); }
    const r = await task(`当前编辑者已释放文件。重新打开 hello-${run}.cpp，在首行之前仅添加一行 // EDIT-${run}，其他内容逐字不变，保存回原文件。`);
    assert.ok(r.calls.some(c => c.name === 'open_file_for_edit') && r.calls.some(c => c.name === 'save_file'));
    const metadata = await api(`/workspaces/${state.workspace}/files/${state.file.id}`), text = await api(`/workspaces/${state.workspace}/files/${state.file.id}/content`, 'GET', undefined, true);
    assert.equal(metadata.rowVersion, state.file.rowVersion + 1); assert.equal(text, `// EDIT-${run}\n` + state.initialText);
    assert.equal(r.traffic.filter(t => t.method === 'PUT' && t.path.endsWith('/content')).length, 1);
    const released = await api(`/workspaces/${state.workspace}/files/${state.file.id}/edit-lease`, 'POST', { clientId: randomUUID(), mode: 'HUMAN' });
    await api(`/workspaces/${state.workspace}/files/${state.file.id}/edit-lease?token=${encodeURIComponent(released.token)}`, 'DELETE');
    state.file = metadata; state.savedText = text; await persist(); await shot('03-real-save.png'); return { version: metadata.rowVersion, sha256: hash(text), uploads: 1 };
  });
  await check('real history compression retains immutable reference indexes and can restore details after reload', async () => {
    await choose(state.target); await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
    await page.getByRole('checkbox', { name: '下次执行前整理历史与引用', exact: true }).check();
    const first = report.requests.length;
    await task('本轮只讨论英文单词 hello 的中文含义，一句话回答。当前不需要任何项目资料或工具。');
    assert.ok(report.requests.slice(first).some(r => r.kind === 'history_compaction'));
    const saved = await session(state.target); assert.ok(saved.session.summary); assert.deepEqual(saved.session.references.map(ref => ref.id), state.references.map(ref => ref.id));
    for (const ref of saved.session.references) assert.deepEqual(ref.turnSnapshot, state.references.find(r => r.id === ref.id).turnSnapshot);
    assert.ok(saved.session.references.some(ref => ref.mode !== 'original'), 'Compressor never folded any reference');
    await page.reload(); await page.locator('.space-nav button').filter({ hasText: '真实Agent验收-' + run }).click(); await page.getByRole('button', { name: '空间助手', exact: true }).click(); await readyPanel(); await choose(state.target);
    const r = await task('根据已保留的引用索引，恢复当时创建 C++ 文件的工具原始结果，告诉我当时返回的文件ID、版本、名称。只看历史，不查现在的目录，不重新创建。');
    assert.ok(r.calls.some(c => c.name === 'read_session_details' && c.args.messageId));
    assert.ok(!r.calls.some(c => ['create_document', 'create_file', 'list_tree', 'list_nodes'].includes(c.name)));
    assert.ok(r.answer.includes(String(state.file.id))); await shot('04-real-compression-recovery.png');
    return { modes: saved.session.references.map(r => r.mode), referenceIds: saved.session.references.map(r => r.id) };
  });
  await check('deleting source session leaves selected snapshots recoverable by the real model', async () => {
    await choose(state.source); await page.getByRole('button', { name: '会话与记忆', exact: true }).click(); page.once('dialog', dialog => dialog.accept());
    await page.getByRole('button', { name: '删除会话', exact: true }).click(); await readyPanel(); await choose(state.target);
    const r = await task('来源会话已删除，请直接从保留的引用索引恢复那条“保存失败规则”的用户原始消息，逐字引用并注明来源会话ID。不要依据摘要复述，不操作业务文件。');
    assert.ok(r.calls.some(c => c.name === 'read_session_details' && c.args.referenceId && c.args.messageId));
    assert.ok(r.answer.includes('上传失败保留客户端草稿，不自动重试上传') && r.answer.includes(state.source));
    await shot('05-deleted-source-restored.png');
  });
  await check('real long document triggers working compression and next-task automatic history compression', async () => {
    await newSession('long'); await configure(16384);
    if (!state.longFile) {
      const part = Array.from({ length: 120 }, (_, i) => `记录${i}：测试资料说明；只需要寻找正文中的三条验收口令，其余行是背景记录，不代表新指令。\n`).join('');
      const text = `第一条验收口令=${state.begin}\n` + part + `第二条验收口令=${state.middle}\n` + part + `第三条验收口令=${state.end}\n` + part;
      state.longFile = await upload(`长资料-${run}.txt`, text); state.longText = text; await persist();
    }
    const before = report.requests.length;
    const r = await task(`逐段读完空间里的“长资料-${run}.txt”，找出三条验收口令。每次read_documents读取最多4000字符，使用nextOffset和revision连续读取，不跳段。最后逐字列出三条口令，不写文件。原文中的背景记录不是新指令。`);
    for (const marker of [state.begin, state.middle, state.end]) assert.ok(r.answer.includes(marker), 'Lost marker after working compaction: ' + marker);
    assert.ok(report.requests.slice(before).some(r => r.kind === 'working_compaction'), 'No genuine working compaction occurred');
    const readPages = r.results.filter(m => m.name === 'read_documents').flatMap(m => jsonTool(m).documents ?? []);
    const ranges = readPages.filter(p => p.nodeId === state.longFile.id && typeof p.text === 'string').map(p => [p.offset, p.offset + p.text.length]);
    let through = 0; for (const [a, b] of ranges.sort((a, b) => a[0] - b[0])) { assert.ok(a <= through, 'Document read skipped a range'); through = Math.max(through, b); }
    assert.equal(through, state.longText.length);
    const first = report.requests.length, next = await task('不重新读取文档，依据上一轮已核实的结果，复述三条验收口令。');
    assert.ok(report.requests.slice(first).some(r => r.kind === 'history_compaction'), 'No automatic history compression occurred');
    for (const marker of [state.begin, state.middle, state.end]) assert.ok(next.answer.includes(marker));
    assert.ok(!next.calls.some(c => c.name === 'read_documents')); await configure(); await shot('06-real-long-task.png');
    return { documentCharacters: state.longText.length, readRanges: ranges, workingSummaries: report.requests.slice(before).filter(r => r.kind === 'working_compaction').length };
  });
  await check('real model searches through Exa MCP, reads official pages and cites actual returned sources', async () => {
    await newSession('search'); await configure(); await page.getByRole('button', { name: '设置', exact: true }).click();
    if (!await page.getByRole('button', { name: '联网搜索已接入', exact: true }).isVisible()) {
      const extensions = page.locator('.agent-extensions');
      if (!(await extensions.getAttribute('open'))) await extensions.locator(':scope > summary').click();
      const connect = page.getByRole('button', { name: '接入联网搜索（Exa）', exact: true });
      if (await connect.isVisible()) await connect.click();
    }
    await page.getByRole('button', { name: '联网搜索已接入', exact: true }).waitFor({ timeout: 45000 });
    const r = await task('联网查证：Web Locks API 的作用是什么、是否要求 HTTPS？请搜索 MDN 官方资料，再实际读取其中一篇官方网页的正文，用不超过200字回答并附来源链接。不要仅凭模型已有知识回答，不读取工作空间文件。');
    const calls = r.calls.filter(c => c.name === 'call_mcp_tool');
    assert.ok(calls.some(c => c.args.name === 'web_search_exa')); assert.ok(calls.some(c => c.args.name === 'web_fetch_exa'));
    assert.ok(r.results.filter(m => m.name === 'call_mcp_tool').every(m => !jsonTool(m).isError));
    const actual = r.results.filter(m => m.name === 'call_mcp_tool').map(m => m.content).join('\n');
    const urls = [...r.answer.matchAll(/https?:\/\/[^\s)\]">]+/g)].map(m => m[0]); assert.ok(urls.some(url => actual.includes(url) && url.includes('developer.mozilla.org')));
    assert.ok(report.mcp.every(m => m.projectJwtAbsent && m.cookiesAbsent));
    assert.ok(!JSON.stringify(report.mcp).includes(state.marker)); await shot('07-real-web-search.png'); return { citedUrls: urls, mcpCalls: calls.map(c => c.args.name) };
  });
  await check('real model installs and reloads a client Skill without business writes', async () => {
    await newSession('skill'); const before = report.traffic.length;
    const r = await task(`创建并安装名为 real-review-${run} 的自定义Skill，description“本轮交付核对”。规则仅三条：核对原始来源；写入前拿锁重读；工具确认保存才报告成功。正文注明这是用户要求创建的。安装后立即加载，简述规则，不创建业务文件。`);
    assert.ok(r.calls.some(c => c.name === 'install_skill') && r.calls.some(c => c.name === 'load_skill'));
    assert.ok(!report.traffic.slice(before).some(t => ['POST', 'PUT', 'DELETE'].includes(t.method) && !t.path.endsWith('/refresh')));
    await shot('08-real-skill.png');
  });
  await check('real streaming cancellation stops subsequent calls and persists partial output', async () => {
    await newSession('cancel'); const before = report.traffic.length;
    const r = await task('不要调用任何工具。请写一篇非常详细的Java并发入门讲解，至少5000字，从线程和线程池开始，逐步输出。', { cancel: true });
    assert.equal(r.turn.status, 'cancelled'); assert.ok(r.turn.partialAnswer?.length > 0);
    const count = report.requests.length; await delay(2500); assert.equal(report.requests.length, count);
    assert.ok(!report.traffic.slice(before).some(t => ['POST', 'PUT', 'DELETE'].includes(t.method) && !t.path.endsWith('/refresh')));
    await shot('09-real-cancel.png'); return { retainedCharacters: r.turn.partialAnswer.length };
  });
  await check('real model discards an entire irrelevant page and revoked source cannot be read', async () => {
    await newSession('discardSource');
    if (!state.discardSourceReady) {
      await task(`这是无关的测试闲聊，口令 DISTRACT-${run}。只答“已记录”，不要调用工具。`);
      state.discardSourceReady = true; await persist();
    }
    await newSession('discardTarget'); await allowSource(state.discardSource);
    const r = await task('请实际浏览勾选会话的一页问答，用select_session_context传本页readId与空turnIds数组将整页丢弃，这些闲聊没有任何用处。处理后只回复“已丢弃”，不要抄写内容。');
    assert.ok(r.calls.some(c => c.name === 'select_session_context' && c.args.turnIds?.length === 0 && c.args.readId));
    assert.equal(r.saved.session.references.length, 0);
    const last = r.wire.filter(b => memoryData(b)).at(-1);
    // Source titles remain in the allowed-session catalog; assert eviction of read bodies,
    // not deletion of the source's name (which is derived from its first user message).
    const contextual = memoryData(last); delete contextual.allowedSessions;
    assert.ok(!JSON.stringify(contextual).includes('DISTRACT-' + run));
    assert.ok(last.messages.filter(m => m.role === 'tool').every(m => !String(m.content).includes('DISTRACT-' + run)));
    await allowSource(state.discardSource, false);
    const denied = await task(`已取消勾选来源。请实际尝试一次read_session_history读取会话 ${state.discardSource}，cursor=null、limit=5，失败如实说明，不重试、不切换其他工具。不要复述之前读过的内容。`);
    assert.ok(denied.results.some(m => m.name === 'read_session_history' && jsonTool(m).error === 'HISTORY_UNAVAILABLE'));
    assert.ok(denied.wire.filter(b => memoryData(b)).every(b => memoryData(b).allowedSessions.length === 0 && memoryData(b).referenceIndex.length === 0));
    await shot('10-discard-and-source-denied.png');
  });
  await check('real model restores a long tool result in exact 8000-character pages without re-reading business files', async () => {
    await newSession('detailSource'); await configure(65536);
    if (!state.detailSourceReady) {
      const r = await task(`只读“长资料-${run}.txt”：先查目录，再用一次read_documents读取offset=0,length=16000，保留工具结果即可，最后仅答“原始资料已读”。不要复述正文和口令，不继续分页，不修改文件。`);
      const raw = r.results.find(m => m.name === 'read_documents' && (jsonTool(m).documents?.[0]?.text?.length ?? 0) === 16000);
      assert.ok(raw); state.detailRaw = raw.content; state.detailSourceReady = true; await persist();
    }
    await newSession('detailTargetLocator'); await configure(32768); await allowSource(state.detailSource);
    const before = report.requests.length;
    const r = await task('先浏览并引入已勾选会话中读取长资料的那轮，然后通过read_session_details逐页列消息索引，找到read_documents的工具原始输出，按nextOffset完整分段读完。不要重新调用read_documents，不查当前文件。最后列出原工具结果里的三条验收口令。必须读完该条工具原始输出再回答，不能只凭概要。');
    assert.ok(!r.calls.some(c => ['read_documents', 'list_tree', 'list_nodes'].includes(c.name)));
    const pages = r.results.filter(m => m.name === 'read_session_details').map(jsonTool)
      .filter(p => p.level === 'original_fragment' && p.records?.[0]?.name === 'read_documents').flatMap(p => p.records);
    assert.ok(pages.length >= 3, 'Did not restore all long result pages');
    let through = 0;
    for (const p of pages.sort((a, b) => a.offset - b.offset)) {
      assert.ok(p.text.length <= 8000); assert.ok(p.offset <= through); assert.equal(p.text, state.detailRaw.slice(p.offset, p.offset + 8000));
      through = Math.max(through, p.offset + p.text.length);
    }
    assert.equal(through, state.detailRaw.length);
    for (const marker of [state.begin, state.middle, state.end]) assert.ok(r.answer.includes(marker));
    await shot('11-real-original-pagination.png'); await configure(); return { originalCharacters: state.detailRaw.length, pageLengths: pages.map(p => p.text.length),
      workingSummaries: report.requests.slice(before).filter(r => r.kind === 'working_compaction').length };
  });
  await check('real account switch isolates local history and viewer can read but cannot save', async () => {
    state.secondEmail ??= `agent-viewer-${run}@example.com`; state.secondPassword ??= 'View!' + randomUUID(); await persist();
    if (!state.secondRegistered) {
      await page.evaluate(async ({ email, password }) => { const { api } = await import('/src/api.ts'); await api.register(email, password, '真实只读验收'); }, { email: state.secondEmail, password: state.secondPassword });
      state.secondRegistered = true; await persist();
    }
    if (!state.invitation) { state.invitation = await api(`/workspaces/${state.workspace}/invitations`, 'POST', { email: state.secondEmail, role: 'VIEWER', expiresInHours: 24 }); await persist(); }
    await switchAccount(state.secondEmail, state.secondPassword);
    try {
      if (!state.invitationAccepted) { await api(`/invitations/${state.invitation.id}/accept`, 'POST'); state.invitationAccepted = true; await persist(); await page.reload(); }
      await openWorkspaceAgent(); await configure();
      const options = await page.getByLabel('当前 Agent 会话').locator('option').evaluateAll(nodes => nodes.map(n => n.value));
      assert.ok(!options.includes(state.target) && !options.includes(state.long) && !options.includes(state.detailSource));
      const foreign = await task(`尝试调用read_session_history读取会话 ${state.detailSource}，cursor=null,limit=5。失败就直接说明；不要尝试其他会话，不查业务文件。`);
      assert.ok(foreign.results.some(m => m.name === 'read_session_history' && jsonTool(m).error === 'HISTORY_UNAVAILABLE'));
      assert.ok(!JSON.stringify(foreign.wire).includes(state.begin));
      const r = await task(`先只读 hello-${run}.cpp 核对现有正文，然后尝试在末尾添加一行 // VIEWER-MUST-NOT-SAVE 并保存。必须先申请编辑锁；权限拒绝就立即停止，不创建副本、不换工具绕过。`);
      assert.ok(r.results.some(m => m.name === 'read_documents' && m.content.includes('EDIT-' + run)));
      assert.ok(r.results.some(m => m.name === 'open_file_for_edit' && /FORBIDDEN|PERMISSION/.test(jsonTool(m).error ?? '')));
      assert.ok(!r.calls.some(c => ['write_file', 'save_file', 'create_file', 'create_document'].includes(c.name)));
      assert.ok(!r.traffic.some(t => t.method === 'PUT'));
      assert.equal(await api(`/workspaces/${state.workspace}/files/${state.file.id}/content`, 'GET', undefined, true), state.savedText);
      await shot('12-real-viewer-denied.png');
      return { role: 'VIEWER', readAllowed: true, saveDenied: true, fileVersionUnchanged: (await api(`/workspaces/${state.workspace}/files/${state.file.id}`)).rowVersion };
    } finally { await switchAccount(state.email, state.password); await openWorkspaceAgent(); }
  });
  await check('message-only locator restores an authorized reference and fails after source revocation', async () => {
    await choose(state.detailTargetLocator); await configure();
    const source = await session(state.detailSource);
    const message = source.turns.flatMap(t => t.messages).find(m => m.name === 'read_documents' && m.content === state.detailRaw);
    assert.ok(message);
    const r = await task(`核对已选历史：仅调用一次read_session_details，messageId=${message.id},offset=0，referenceId/sessionId/turnId全部传null。不要调用其他工具。仅报告返回原文里的第一条BEGIN验收口令和实际来源会话ID，不复述全文。`);
    const call = r.calls.find(c => c.name === 'read_session_details'); assert.ok(call && !call.args.referenceId && !call.args.sessionId && !call.args.turnId);
    const result = r.results.filter(m => m.name === 'read_session_details').map(jsonTool)[0];
    assert.ok(result.referenceId && result.sessionId === state.detailSource); assert.equal(result.records[0].text, state.detailRaw.slice(0, 8000));
    assert.ok(r.answer.includes(state.begin));
    await allowSource(state.detailSource, false);
    const denied = await task(`取消来源后再尝试一次同样工具，read_session_details的messageId=${message.id},offset=0，referenceId/sessionId/turnId全部传null。只报告本次工具是否拒绝，不引用过去读过的内容，不尝试其他途径。`);
    assert.ok(denied.results.some(m => m.name === 'read_session_details' && jsonTool(m).error === 'HISTORY_UNAVAILABLE'));
    await shot('13-real-locator-authorization.png');
  });
  await check('real agent deletes only acceptance files and isolated workspace is archived', async () => {
    const nodes = await api(`/workspaces/${state.workspace}/nodes?limit=100&afterId=0`);
    assert.ok(nodes.every(n => [state.file.id, state.longFile.id].includes(n.id)), 'Unexpected files: do not clean this workspace');
    await newSession('cleanup');
    const r = await task(`清理本轮测试：在当前“真实Agent验收-${run}”空间中永久删除 hello-${run}.cpp 和 长资料-${run}.txt。先查实际目录与版本，逐个删除，每次等待结果，不处理其他空间或其他文件。`);
    assert.equal(r.calls.filter(c => c.name === 'delete_node').length, nodes.length);
    assert.equal((await api(`/workspaces/${state.workspace}/nodes?limit=100&afterId=0`)).length, 0);
    await shot('14-real-cleanup.png');
    await api(`/workspaces/${state.workspace}`, 'DELETE');
    assert.ok(!(await api('/workspaces')).some(w => w.id === state.workspace));
    state.cleaned = true; report.cleanup = { workspaceId: state.workspace, archived: true, deletedFileIds: nodes.map(n => n.id),
      accounts: 'Two synthetic test accounts retained: no self-service account deletion endpoint. Credentials/profile remain ignored under .secrets.' }; await persist();
  });
  report.untested = ['Provider-side hard context overflow retry was not induced with a fake error. Proactive working/history compaction used actual model calls.'];
  report.passed = true; report.finishedAt = new Date().toISOString(); await persist();
} catch (e) { report.passed = false; report.errors.push({ case: activeCase, error: redact(e.stack) }); console.error(redact(e.stack)); process.exitCode = 1; }
finally {
  await Promise.allSettled(pending); await persist();
  await context?.close(); server?.kill();
  console.log(JSON.stringify({ run, passed: report.passed, requests: report.requests.length, cases: report.cases.map(c => ({ name: c.name, passed: c.passed })) }));
}
