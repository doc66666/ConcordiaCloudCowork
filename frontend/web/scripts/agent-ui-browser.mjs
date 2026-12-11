// Real Chromium + application UI/LangGraph/IndexedDB. Only business API responses
// and model content are fixtures; streaming uses a real, deliberately paused SSE server.
// No provider credentials, paid calls, business writes or load generation.
import assert from 'node:assert/strict';
import http from 'node:http';
import { spawn } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const port = Number(process.env.AGENT_UI_PORT || 15182), origin = `http://127.0.0.1:${port}`;
const output = path.join(root, 'test-results/agent-ui-browser');
await mkdir(output, { recursive: true });
const report = { scope: 'Real browser/app + native IndexedDB/LangGraph, fixture business APIs and local HTTP SSE model. No real provider/backend or load test.', cases: [], screenshots: [], modelRequests: 0, pageErrors: [], unexpectedRequests: [] };
const workspace = { id: 21, name: '产品设计空间', description: '一起把想法变成文档', currentUserRole: 'OWNER', rowVersion: 1 };
let server, browser, page, paused;
const sse = value => `data: ${JSON.stringify({ id: 'ui-stream-' + report.modelRequests, object: 'chat.completion.chunk', model: 'ui-fixture', created: 0,
  choices: [{ index: 0, delta: typeof value === 'string' ? { role: 'assistant', content: value } : { role: 'assistant', tool_calls: [{ index: 0, id: 'call-' + crypto.randomUUID(),
    type: 'function', function: { name: value.name, arguments: JSON.stringify(value.args) } }] }, finish_reason: null }] })}\n\n`;
const rule = '上传失败必须保留本地草稿，未经确认不得自动重试。';
const model = http.createServer(async (request, response) => {
  response.setHeader('access-control-allow-origin', origin);
  response.setHeader('access-control-allow-headers', '*');
  response.setHeader('access-control-allow-methods', 'POST,OPTIONS');
  if (request.method === 'OPTIONS') { response.writeHead(204); response.end(); return; }
  try {
    let raw = ''; for await (const chunk of request) raw += chunk;
    const body = JSON.parse(raw); report.modelRequests++;
    const prompt = body.messages.filter(m => m.role === 'user').at(-1).content;
    if (prompt === '模拟暂时不可用') { response.writeHead(503); response.end('{}'); return; }
    response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
    if (prompt === '检查逐段输出' || prompt === '检查停止') {
      response.write(sse(prompt === '检查停止' ? '这部分内容已经收到，停止后仍应保留。' : '## 正在整理实施步骤\n\n' + Array.from({ length: 9 }, (_, i) => `${i + 1}. 核对文档与现有接口，保留已确认的业务约定。`).join('\n') + '\n\n第一段已经到达。'));
      paused = { response, closed: false };
      const current = paused; response.on('close', () => { current.closed = true; });
      return;
    }
    let result = '## 已记录保存约定\n\n后续任务可以引用这次讨论，继续沿用原文。';
    if (prompt.includes('参考引用')) {
      const data = JSON.parse(body.messages[1].content.replace('【会话参考资料】\n', '').replace('\n【参考资料结束】', ''));
      const tools = body.messages.filter(m => m.role === 'tool');
      if (!tools.length) result = { name: 'read_session_history', args: { sessionId: data.allowedSessions[0].sessionId, cursor: null, limit: 5 } };
      else if (tools.length === 1) {
        const source = JSON.parse(tools[0].content);
        result = { name: 'select_session_context', args: { sessionId: source.sessionId, readId: source.readId, turnIds: [source.records[0].turnId], reason: '沿用已确认的失败处理约定' } };
      } else {
        assert.equal(data.references[0].overview.question, rule);
        result = '## 文档保存清单\n\n已参考 **保存约定**，建议按以下顺序实现：\n\n1. 获取文件锁并下载当前版本。\n2. 在客户端修改，确认后上传。\n3. 保存成功后释放锁并刷新目录。\n\n> ' + rule + '\n\n```ts\nawait saveFile(draft, { expectedVersion: 3 });\n```\n\n本次仅整理实施清单，未修改业务文件。';
      }
    }
    response.end(sse(result) + 'data: [DONE]\n\n');
  } catch (error) { report.unexpectedRequests.push(String(error)); response.destroy(); }
});
async function until(test, label = 'condition', timeout = 20000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) { if (await test()) return; await delay(50); }
  throw new Error('Timeout: ' + label);
}
async function check(name, action) { await action(); report.cases.push(name); console.log('PASS ' + name); }
async function ready() { await until(() => page.getByLabel('当前 Agent 会话').isEnabled(), 'session ready'); }
async function openApp() {
  await page.goto(origin);
  await page.locator('.space-nav button').filter({ hasText: workspace.name }).click();
  await page.getByRole('button', { name: '空间助手', exact: true }).click(); await ready();
}
async function configure() {
  await page.locator('.agent-settings > summary').click();
  await page.getByLabel('Agent API 地址').fill(`http://127.0.0.1:${model.address().port}/v1`);
  await page.getByLabel('Agent 模型名称').fill('ui-fixture');
  await page.getByLabel('Agent API Key').fill('fixture-only-no-secret');
  await page.locator('.agent-settings > summary').click();
}
async function task(text) { await ready(); await page.getByLabel('希望助手做什么？').fill(text); await page.getByRole('button', { name: '发送', exact: true }).click(); }
async function done() { await page.locator('.agent-status').filter({ hasText: '本次执行完成' }).waitFor(); await ready(); }
async function snapshot(name) {
  await page.screenshot({ path: path.join(output, name), mask: [page.locator('input[aria-label="Agent API Key"]:visible')], maskColor: '#dce5d7' });
  report.screenshots.push(name);
}
async function layout() {
  return page.evaluate(() => {
    const rect = selector => { const r = document.querySelector(selector).getBoundingClientRect(); return { top: r.top, bottom: r.bottom, width: r.width }; };
    return { panel: rect('.agent-panel'), composer: rect('.agent-composer'), input: rect('#agent-question'), scroll: rect('.agent-scroll'),
      horizontalOverflow: document.querySelector('.agent-panel').scrollWidth > document.querySelector('.agent-panel').clientWidth,
      viewport: innerHeight };
  });
}
try {
  // Fail instead of accidentally testing a different process already using the port.
  const net = await import('node:net');
  await new Promise((resolve, reject) => { const socket = net.createServer(); socket.once('error', reject); socket.listen(port, '127.0.0.1', () => socket.close(resolve)); });
  await new Promise((resolve, reject) => { model.once('error', reject); model.listen(0, '127.0.0.1', resolve); });
  server = spawn(process.execPath, ['node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', String(port), '--strictPort'], { cwd: root, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  server.stdout.resume(); server.stderr.resume();
  await until(async () => { try { return (await fetch(origin)).ok; } catch { return false; } }, 'Vite');
  browser = await chromium.launch({ headless: true, ...(process.env.AGENT_CHROMIUM ? { executablePath: process.env.AGENT_CHROMIUM } : {}) });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1050 } });
  await context.route('**/api/v1/**', async route => {
    const url = new URL(route.request().url()); let data;
    if (url.pathname.endsWith('/auth/refresh')) data = { id: 11, email: 'alice@example.test', displayName: '阿青', accessToken: 'fixture-user-token', expiresIn: 3600 };
    else if (url.pathname === '/api/v1/workspaces') data = [workspace];
    else if (url.pathname === '/api/v1/workspaces/21') data = workspace;
    else if (url.pathname === '/api/v1/workspaces/21/nodes') data = [];
    else { report.unexpectedRequests.push(url.pathname); await route.abort(); return; }
    await route.fulfill({ json: { code: 'OK', message: '', data } });
  });
  page = await context.newPage(); page.on('pageerror', error => report.pageErrors.push(error.message));
  await openApp();
  await check('empty view and collapsed configuration keep the composer visible', async () => {
    assert.equal(await page.locator('.agent-settings').getAttribute('open'), null);
    await page.getByText('从一个想法开始', { exact: true }).waitFor();
    const view = await layout(); assert.ok(view.input.bottom < view.viewport && view.scroll.bottom <= view.composer.top);
    await snapshot('01-empty-desktop.png'); await configure();
  });
  let sourceId, targetId;
  await check('source and target conversations show Markdown with attributed original reference', async () => {
    await task(rule); await done(); sourceId = await page.getByLabel('当前 Agent 会话').inputValue();
    await page.getByRole('button', { name: '新建会话' }).click();
    await until(async () => await page.getByLabel('当前 Agent 会话').inputValue() !== sourceId); await ready();
    targetId = await page.getByLabel('当前 Agent 会话').inputValue();
    await page.getByText('引用其他会话', { exact: true }).click();
    await page.getByRole('checkbox', { name: /上传失败必须保留本地草稿/ }).check(); await ready();
    await page.locator('.agent-history-details > summary').first().click();
    await task('参考引用的保存约定，整理一份文档保存实施清单。'); await done();
    assert.equal(await page.locator('.agent-scroll .agent-turn').count(), 1, 'saved turn must replace stream, not duplicate it');
    assert.equal(await page.locator('.agent-markdown h2').innerText(), '文档保存清单');
    assert.equal(await page.locator('.agent-markdown ol li').count(), 3);
    assert.ok((await page.locator('.agent-markdown pre code').innerText()).includes('saveFile'));
    assert.equal(await page.locator('.agent-tools').getAttribute('open'), null);
    assert.equal(await page.getByLabel('希望助手做什么？').inputValue(), '');
    await page.setViewportSize({ width: 1440, height: 1120 });
    await snapshot('02-conversation-desktop.png');
    await page.locator('#agent-panel').screenshot({ path: path.join(output, '02-conversation-panel.png') });
    report.screenshots.push('02-conversation-panel.png');
    await page.getByText(/会话资料 ·/).click();
    await page.getByText(rule + ' · 保留原文', { exact: true }).click();
    assert.ok((await page.getByText(/来源会话：/).innerText()).includes(sourceId));
    await snapshot('03-original-reference.png');
    await page.getByText(/会话资料 ·/).click();
  });
  await check('real paused SSE renders before completion; scrolling old messages does not jump', async () => {
    const before = await layout(); await task('检查逐段输出');
    await page.locator('.agent-live-turn').getByText('第一段已经到达。', { exact: true }).waitFor();
    assert.equal(await page.getByRole('button', { name: '停止', exact: true }).isVisible(), true);
    assert.ok(paused && !paused.closed);
    assert.equal((await layout()).composer.top, before.composer.top);
    await snapshot('04-streaming.png');
    await page.locator('.agent-scroll').evaluate(node => { node.scrollTop = 0; node.dispatchEvent(new Event('scroll')); });
    await page.getByRole('button', { name: /回到最新消息/ }).waitFor();
    paused.response.write(sse('\n\n第二段继续输出，等待最后确认。'));
    await page.locator('.agent-live-turn').getByText('第二段继续输出，等待最后确认。', { exact: true }).waitFor({ state: 'attached' });
    assert.equal(await page.locator('.agent-scroll').evaluate(node => node.scrollTop), 0);
    await page.getByRole('button', { name: /回到最新消息/ }).click();
    paused.response.end(sse('\n\n**所有步骤已整理。**') + 'data: [DONE]\n\n'); await done();
    assert.equal(await page.locator('.agent-scroll .agent-turn').count(), 2);
    assert.equal(await page.locator('.agent-scroll .agent-live-turn').count(), 0);
  });
  await check('stop aborts the HTTP stream and preserves partial history without duplicate text', async () => {
    await task('检查停止');
    await page.locator('.agent-live-turn').getByText('这部分内容已经收到，停止后仍应保留。', { exact: true }).waitFor();
    const request = paused; await page.getByRole('button', { name: '停止', exact: true }).click();
    await page.locator('.agent-status').filter({ hasText: '已停止' }).waitFor(); await ready();
    await until(() => request.closed, 'HTTP connection cancelled');
    assert.equal(await page.locator('.agent-scroll').getByText('这部分内容已经收到，停止后仍应保留。', { exact: true }).count(), 1);
    await snapshot('05-stopped.png');
  });
  await check('refresh and session switching restore normal chat bubbles and references', async () => {
    await openApp();
    assert.equal(await page.getByLabel('Agent API Key').inputValue(), '');
    await page.getByLabel('当前 Agent 会话').selectOption(sourceId); await ready();
    assert.equal(await page.locator('.agent-scroll .agent-turn').count(), 1);
    await page.getByLabel('当前 Agent 会话').selectOption(targetId); await ready();
    assert.equal(await page.locator('.agent-scroll .agent-turn').count(), 3);
    assert.equal(await page.locator('.agent-message-label small').last().innerText(), '已停止');
    await page.getByText(/会话资料 ·/).click();
    await page.getByText(rule + ' · 保留原文', { exact: true }).waitFor();
    await page.getByText(/会话资料 ·/).click(); await configure();
  });
  await check('model failure keeps history and restores the question for correction', async () => {
    await task('模拟暂时不可用'); await page.locator('.agent-status').filter({ hasText: '执行未完成' }).waitFor(); await ready();
    assert.equal(await page.getByLabel('希望助手做什么？').inputValue(), '模拟暂时不可用');
    assert.equal(await page.locator('.agent-scroll [role="alert"]').isVisible(), true);
    assert.equal(await page.locator('.agent-scroll .agent-turn').count(), 4);
  });
  await check('narrow screen keeps input accessible and messages inside the panel', async () => {
    await page.getByLabel('当前 Agent 会话').selectOption(sourceId); await ready();
    await page.getByLabel('希望助手做什么？').fill('帮我继续整理文档');
    await page.setViewportSize({ width: 390, height: 844 });
    await page.getByLabel('希望助手做什么？').fill('帮我继续整理文档');
    const view = await layout(); assert.ok(view.scroll.bottom <= view.composer.top && view.scroll.bottom > view.scroll.top);
    assert.ok(view.input.bottom < view.panel.bottom && view.panel.bottom <= view.viewport);
    assert.equal(view.horizontalOverflow, false);
    await snapshot('06-mobile.png');
    // Verify actual keyboard submission on the narrow layout, not just its geometry.
    await page.getByLabel('希望助手做什么？').press('Control+Enter'); await done();
    await page.setViewportSize({ width: 1024, height: 600 });
    const small = await layout(); assert.ok(small.scroll.bottom > small.scroll.top + 60 && small.input.bottom < 600);
  });
  assert.deepEqual(report.pageErrors, []); assert.deepEqual(report.unexpectedRequests, []); report.status = 'passed';
} catch (error) {
  report.status = 'failed'; report.error = String(error);
  if (page) await snapshot('failure.png').catch(() => {});
  throw error;
} finally {
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2));
  await browser?.close(); paused?.response.destroy(); model.closeAllConnections(); await new Promise(resolve => model.close(resolve)); server?.kill();
}
