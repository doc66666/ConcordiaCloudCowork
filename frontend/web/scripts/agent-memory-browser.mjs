// Functional browser check only: real React/LangGraph/IndexedDB/Web Locks, deterministic
// OpenAI-compatible SSE fixture. No model key, business server, database or load generator.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const port = Number(process.env.AGENT_MEMORY_PORT || 15179);
const origin = `http://127.0.0.1:${port}`;
const output = path.join(root, 'test-results/agent-memory-browser');
await mkdir(output, { recursive: true });
await writeFile(path.join(output, 'index.html'), '<html><head><meta charset="utf-8"></head><body><div id="root"></div><script type="module" src="./harness.tsx"></script></body></html>');
await writeFile(path.join(output, 'harness.tsx'), `
import React from 'react';
import { createRoot } from 'react-dom/client';
import AgentPanel from '../../src/agent/AgentPanel';
import { api } from '../../src/api';
import '../../src/styles.css';
api.currentUserId = () => '11';
createRoot(document.getElementById('root')!).render(<AgentPanel
  session={{id:11,email:'alice@example.test',displayName:'Alice',accessToken:'fixture-user-token',expiresIn:3600}}
  workspace={{id:21,name:'设计空间',description:null,currentUserRole:'OWNER',rowVersion:1}}
  close={() => {}} />);
`);
let server, browser;
const report = { scope: 'Native browser functionality with a deterministic model fixture; no real model or business backend, no load test.', cases: [], requests: 0 };
const pageErrors = [];
const sse = value => {
  const delta = typeof value === 'string' ? { role: 'assistant', content: value } : { role: 'assistant', tool_calls: [{ index: 0,
    id: 'call-' + crypto.randomUUID(), type: 'function', function: { name: value.name, arguments: JSON.stringify(value.args) } }] };
  return `data: ${JSON.stringify({ id: crypto.randomUUID(), object: 'chat.completion.chunk', model: 'fixture', created: 0,
    choices: [{ index: 0, delta, finish_reason: null }] })}\n\ndata: [DONE]\n\n`;
};
async function check(name, action) { await action(); report.cases.push(name); console.log('PASS ' + name); }
async function finished(page) {
  await page.getByRole('status').filter({ hasText: '本次执行完成' }).waitFor();
  await page.waitForFunction(() => !document.querySelector('select[aria-label="当前 Agent 会话"]')?.disabled);
}
async function configure(page) {
  await page.locator('.agent-settings > summary').click();
  await page.getByLabel('Agent API 地址').fill('https://agent-memory.test/v1');
  await page.getByLabel('Agent 模型名称').fill('fixture');
  await page.getByLabel('Agent API Key').fill('fixture-key-not-for-storage');
  await page.locator('.agent-settings > summary').click();
}
async function task(page, text) {
  await page.getByLabel('希望助手做什么？').fill(text);
  await page.getByRole('button', { name: '发送' }).click();
}
try {
  // Do not attach to an unrelated server on this port.
  const net = await import('node:net');
  await new Promise((resolve, reject) => { const s = net.createServer(); s.on('error', reject); s.listen(port, '127.0.0.1', () => s.close(resolve)); });
  server = spawn(process.execPath, ['node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', String(port), '--strictPort'],
    { cwd: root, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  server.stdout.resume(); server.stderr.resume();
  for (let n = 0; n < 100; n++) {
    try { if ((await fetch(origin, { signal: AbortSignal.timeout(500) })).ok) break; } catch { /* starting */ }
    if (n === 99) throw new Error('Vite startup timed out');
    await delay(200);
  }
  browser = await chromium.launch({ headless: true, ...(process.env.AGENT_CHROMIUM ? { executablePath: process.env.AGENT_CHROMIUM } : {}) });
  const context = await browser.newContext({ viewport: { width: 1120, height: 1050 } });
  await context.route('https://agent-memory.test/**', async route => {
    if (route.request().method() === 'OPTIONS') {
      await route.fulfill({ status: 204, headers: { 'access-control-allow-origin': origin, 'access-control-allow-headers': '*', 'access-control-allow-methods': 'POST,OPTIONS' } }); return;
    }
    report.requests++;
    const body = route.request().postDataJSON();
    let result;
    if (body.messages[0].content.startsWith('你是会话上下文整理器')) {
      const input = JSON.parse(body.messages[1].content);
      result = JSON.stringify({ summary: '先前任务已完成；这次只处理新的问题。', references: input.references.map(ref => ({ id: ref.referenceId, action: 'drop', summary: '' })) });
    } else {
      const data = JSON.parse(body.messages[1].content.replace('【会话参考资料】\n', '').replace('\n【参考资料结束】', ''));
      const question = body.messages.filter(m => m.role === 'user').at(-1).content;
      const tools = body.messages.filter(m => m.role === 'tool');
      if (question.includes('参考已引用会话')) {
        if (!tools.length) result = { name: 'read_session_history', args: { sessionId: data.allowedSessions[0].sessionId, cursor: null, limit: 5 } };
        else if (tools.length === 1) {
          const original = JSON.parse(tools[0].content);
          result = { name: 'select_session_context', args: { sessionId: original.sessionId, readId: original.readId, turnIds: [original.records[0].turnId], reason: '保存失败时保护草稿' } };
        } else {
          assert.equal(data.references[0].overview.question, '规则：保存失败必须保留草稿。');
          assert.ok(!tools[0].content.includes('保存失败必须保留草稿'));
          result = '已引用保存规则原文，后续会保留失败草稿。';
        }
      } else if (question.includes('整理后继续')) {
        assert.equal(data.references.length, 0); result = '已整理历史，继续当前任务。';
      } else result = '已记录保存约定。';
    }
    await route.fulfill({ status: 200, contentType: 'text/event-stream', headers: { 'access-control-allow-origin': origin }, body: sse(result) });
  });
  const page = await context.newPage(); page.on('pageerror', e => pageErrors.push(e.message));
  const url = origin + '/test-results/agent-memory-browser/index.html';
  await page.goto(url); await configure(page);
  let sourceId, targetId;
  await check('create source session and persist its original conversation', async () => {
    await task(page, '规则：保存失败必须保留草稿。'); await finished(page);
    sourceId = await page.getByLabel('当前 Agent 会话').inputValue();
  });
  await check('new session reads and selects the source through real graph tools', async () => {
    await page.getByRole('button', { name: '新建会话' }).click();
    await page.waitForFunction(id => document.querySelector('select[aria-label="当前 Agent 会话"]')?.value !== id, sourceId);
    targetId = await page.getByLabel('当前 Agent 会话').inputValue();
    await page.getByText('引用其他会话', { exact: true }).click();
    await page.getByRole('checkbox', { name: /规则：保存失败必须保留草稿/ }).check();
    await task(page, '参考已引用会话，保留失败处理约定。'); await finished(page);
    await page.getByText(/会话资料 · 1 轮记录 · 1 条引用/).click();
    await page.getByText('规则：保存失败必须保留草稿。 · 保留原文', { exact: true }).click();
    assert.ok(await page.getByText('规则：保存失败必须保留草稿。', { exact: true }).count());
    await page.locator('#agent-panel').screenshot({ path: path.join(output, 'session-reference.png') });
  });
  await check('reload restores session and reference, but not API key', async () => {
    await page.reload();
    await page.waitForFunction(id => document.querySelector('select[aria-label="当前 Agent 会话"]')?.value === id, targetId);
    assert.equal(await page.getByLabel('Agent API Key').inputValue(), '');
    const stored = await page.evaluate(async id => {
      const { agentHistory } = await import('/src/agent/history.ts');
      return { session: await agentHistory.get(11, id), turns: await agentHistory.turns(11, id) };
    }, targetId);
    assert.equal(stored.session.references[0].message.content, '规则：保存失败必须保留草稿。');
    assert.equal(stored.session.references[0].sourceSessionId, sourceId);
    assert.ok(!JSON.stringify(stored).includes('fixture-key-not-for-storage'));
    assert.ok(!JSON.stringify(stored).includes('fixture-user-token'));
    await configure(page);
  });
  await check('model compaction removes reference from context while retaining the exact original snapshot', async () => {
    await page.getByText(/会话资料 ·/).click();
    await page.getByRole('checkbox', { name: '下次执行前整理历史与引用' }).check();
    await task(page, '整理后继续新的任务。'); await finished(page);
    const reference = await page.evaluate(async id => {
      const { agentHistory } = await import('/src/agent/history.ts'); return (await agentHistory.get(11, id)).references[0];
    }, targetId);
    assert.equal(reference.mode, 'dropped'); assert.equal(reference.message.content, '规则：保存失败必须保留草稿。');
    assert.ok(!(await page.locator('[aria-label="Agent 输出"]').innerText()).includes('references'));
  });
  await check('native Web Locks block concurrent runs of the same session in another tab', async () => {
    await page.evaluate(id => {
      window.memoryLockHeld = false;
      window.memoryLockTask = navigator.locks.request(`concordia:agent:11:${id}`, () => new Promise(resolve => { window.releaseMemoryLock = resolve; window.memoryLockHeld = true; }));
    }, targetId);
    await page.waitForFunction(() => window.memoryLockHeld);
    const second = await context.newPage(); second.on('pageerror', e => pageErrors.push(e.message));
    await second.goto(url); await configure(second);
    const before = report.requests;
    await task(second, '不应重复执行');
    await second.getByText('这个会话正在另一个页面执行，请等待结束或使用新会话。', { exact: true }).waitFor();
    assert.equal(report.requests, before);
    await page.evaluate(async () => { window.releaseMemoryLock(); await window.memoryLockTask; });
    await second.close();
  });
  assert.deepEqual(pageErrors, []);
  report.status = 'passed';
} catch (error) {
  report.status = 'failed'; report.error = String(error); throw error;
} finally {
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2));
  await browser?.close(); server?.kill();
}
