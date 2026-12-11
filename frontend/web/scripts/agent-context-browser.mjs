// Browser functional acceptance: actual React/LangGraph/IndexedDB, deterministic model SSE.
// Optional LIVE_WEB_SEARCH=1 calls the public Exa MCP with public-only queries; no model key or business writes.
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
const port = Number(process.env.AGENT_CONTEXT_PORT || 15186), origin = `http://127.0.0.1:${port}`;
const output = path.join(root, 'test-results/agent-context-browser');
const report = { scope: 'Real browser/UI/LangGraph/IndexedDB; deterministic model and identity fixtures. No backend or load test.',
  liveSearch: process.env.LIVE_WEB_SEARCH === '1', cases: [], errors: [], screenshots: [], requests: 0, compactions: 0 };
await mkdir(output, { recursive: true });
await writeFile(path.join(output, 'index.html'), '<html lang="zh"><meta charset="utf-8"><div id="root"></div><script type="module" src="./harness.tsx"></script></html>');
await writeFile(path.join(output, 'harness.tsx'), `
import React from 'react'; import {createRoot} from 'react-dom/client';
import AgentPanel from '../../src/agent/AgentPanel'; import {api} from '../../src/api'; import '../../src/styles.css';
api.currentUserId=()=> '11';
createRoot(document.getElementById('root')!).render(<AgentPanel session={{id:11,email:'alice@example.test',displayName:'Alice',accessToken:'fixture',expiresIn:3600}}
 workspace={{id:21,name:'记忆与联网验收',description:null,currentUserRole:'OWNER',rowVersion:0}} close={()=>{}}/>);
`);
let server, browser, stage = 0, mode = 'record', sourceId, selectedId, toolId;
let providerOverflows = 0;
const sse = value => `data: ${JSON.stringify({ id: crypto.randomUUID(), object: 'chat.completion.chunk', model: 'fixture', created: 0,
  choices: [{ index: 0, delta: typeof value === 'string' ? { role: 'assistant', content: value } : { role: 'assistant', tool_calls: [{ index: 0,
    id: 'call-' + crypto.randomUUID(), type: 'function', function: { name: value.name, arguments: JSON.stringify(value.args) } }] }, finish_reason: null }] })}\n\ndata: [DONE]\n\n`;
const call = (name, args) => ({ name, args });
const parseData = body => JSON.parse(body.messages.find(m => typeof m.content === 'string' && m.content.startsWith('【会话参考资料】')).content
  .replace('【会话参考资料】\n', '').replace('\n【参考资料结束】', ''));
async function check(name, work) { await work(); report.cases.push(name); console.log('PASS ' + name); }
async function screenshot(page, name) { await page.locator('#agent-panel').screenshot({ path: path.join(output, name) }); report.screenshots.push(name); }
async function task(page, text) {
  await page.getByRole('button', { name: '对话', exact: true }).click();
  await page.getByLabel('希望助手做什么？').fill(text); await page.getByRole('button', { name: '发送', exact: true }).click();
  const finish = page.getByRole('status').filter({ hasText: '本次执行完成' }), deadline = Date.now() + 90000;
  while (!(await finish.isVisible())) {
    if (report.errors.length) throw new Error(report.errors.join('\n'));
    if (Date.now() > deadline) throw new Error('Agent did not finish: ' + (await page.locator('#agent-panel').innerText()).slice(-1400));
    await delay(150);
  }
  await page.waitForFunction(() => !document.querySelector('select[aria-label="当前 Agent 会话"]')?.disabled);
}
try {
  const net = await import('node:net');
  await new Promise((resolve, reject) => { const s = net.createServer(); s.on('error', reject); s.listen(port, '127.0.0.1', () => s.close(resolve)); });
  server = spawn(process.execPath, ['node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', String(port), '--strictPort'],
    { cwd: root, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  server.stdout.resume(); server.stderr.resume();
  for (let i = 0; i < 80; i++) {
    try { if ((await fetch(origin)).ok) break; } catch { /* startup */ }
    if (i === 79) throw new Error('Vite startup timed out'); await delay(250);
  }
  browser = await chromium.launch({ headless: true, ...(process.env.AGENT_CHROMIUM ? { executablePath: process.env.AGENT_CHROMIUM } : {}) });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1020 } });
  await context.route('https://context-model.test/**', async route => {
    if (route.request().method() === 'OPTIONS') return route.fulfill({ status: 204, headers: { 'access-control-allow-origin': origin, 'access-control-allow-headers': '*', 'access-control-allow-methods': 'POST,OPTIONS' } });
    report.requests++;
    const body = route.request().postDataJSON(); let response;
    try {
      if (body.messages[0].content.startsWith('你是会话上下文整理器')) {
        report.compactions++; const input = JSON.parse(body.messages[1].content);
        response = JSON.stringify({ summary: 'COMPACTOR_PRIVATE：已完成前面的读取；只保留索引。', references: input.references.map(r => ({ id: r.referenceId, action: 'drop', summary: '' })) });
      } else if (body.messages[0].content.startsWith('你是任务工作记忆整理器')) {
        report.compactions++; response = JSON.stringify({ summary: 'COMPACTOR_PRIVATE：已读取current_user，用户ID11；不用重做。' });
      } else {
        const data = parseData(body), tools = body.messages.filter(m => m.role === 'tool');
        const last = tools.at(-1) ? JSON.parse(tools.at(-1).content) : null;
        if (mode === 'record') {
          const question = body.messages.filter(m => m.role === 'user').at(-1).content;
          response = question.includes('关键约定') && !tools.length ? call('current_user', {}) : '已记录本轮约定。';
        } else if (mode === 'browse') {
          switch (stage++) {
            case 0: response = call('read_session_history', { sessionId: sourceId, cursor: null, limit: 5 }); break;
            case 1:
              assert.equal(last.records.length, 5); assert.equal(last.nextCursor, '5:0');
              assert.ok(!JSON.stringify(last).includes('displayName'));
              response = call('select_session_context', { sessionId: sourceId, readId: last.readId, turnIds: [last.records[2].turnId], reason: '保留关键约定' }); break;
            case 2:
              selectedId = data.referenceIndex[0].referenceId;
              // The source title can still mention the first turn; provenance is intentionally retained.
              assert.ok(!JSON.stringify(body.messages).includes('无关闲聊-4'));
              response = call('read_session_history', { sessionId: sourceId, cursor: '5:0', limit: 5 }); break;
            case 3:
              assert.equal(last.records.length, 2);
              response = call('select_session_context', { sessionId: sourceId, readId: last.readId, turnIds: [], reason: '这两条与任务无关' }); break;
            case 4:
              assert.ok(!JSON.stringify(body.messages).includes('无关闲聊-6'));
              response = call('read_session_details', { referenceId: selectedId }); break;
            case 5:
              toolId = last.records.find(m => m.role === 'tool').messageId;
              response = call('read_session_details', { referenceId: selectedId, messageId: toolId }); break;
            default:
              assert.equal(JSON.parse(last.records[0].text).userId, 11);
              response = '已筛选关键约定，其他 6 轮没有引入；已按需核对原始工具返回。';
          }
        } else if (mode === 'overflow') {
          if (stage++ === 0) response = call('current_user', {});
          else if (!providerOverflows++) return route.fulfill({ status: 400, contentType: 'application/json', headers: { 'access-control-allow-origin': origin },
            body: JSON.stringify({ error: { code: 'context_length_exceeded', message: 'maximum context length exceeded' } }) });
          else { assert.ok(JSON.stringify(body.messages).includes('用户ID11')); response = '上下文已整理，继续完成任务，没有重复执行工具。'; }
        } else if (mode === 'restore') {
          assert.equal(data.referenceIndex[0].referenceId, selectedId);
          if (stage++ === 0) response = call('read_session_details', { referenceId: selectedId, messageId: toolId });
          else { assert.equal(JSON.parse(last.records[0].text).userId, 11); response = '压缩后仍可根据来源索引恢复原始工具结果。'; }
        } else if (mode === 'search') {
          switch (stage++) {
            case 0: response = call('list_mcp_tools', { serverId: 'concordia-web-search', query: 'web_search_exa', offset: 0, limit: 5 }); break;
            case 1:
              assert.ok(last.data.includes('web_search_exa'));
              response = call('call_mcp_tool', { serverId: 'concordia-web-search', name: 'web_search_exa', argumentsJson: JSON.stringify({ query: 'MDN Web Locks API documentation', numResults: 2, objective: 'Find the official MDN documentation URL and its description.' }) }); break;
            case 2:
              assert.equal(last.isError, false); assert.ok(last.data.includes('https://'));
              report.searchReturnedSources = true;
              response = call('list_mcp_tools', { serverId: 'concordia-web-search', query: 'web_fetch_exa', offset: 0, limit: 5 }); break;
            case 3:
              response = call('call_mcp_tool', { serverId: 'concordia-web-search', name: 'web_fetch_exa', argumentsJson: JSON.stringify({ urls: ['https://developer.mozilla.org/en-US/docs/Web/API/Web_Locks_API'], maxCharacters: 1500 }) }); break;
            default:
              assert.equal(last.isError, false); report.pageRead = true;
              response = '已通过真实联网工具搜索并读取 [MDN Web Locks 文档](https://developer.mozilla.org/en-US/docs/Web/API/Web_Locks_API)。';
          }
        }
      }
      await route.fulfill({ status: 200, contentType: 'text/event-stream', headers: { 'access-control-allow-origin': origin }, body: sse(response) });
    } catch (e) {
      report.errors.push(String(e)); console.error('Fixture assertion:', e); await route.fulfill({ status: 500, body: 'fixture assertion failed' });
    }
  });
  const page = await context.newPage(); page.on('pageerror', e => report.errors.push(e.message));
  await page.goto(origin + '/test-results/agent-context-browser/index.html');
  await page.getByRole('button', { name: '设置', exact: true }).click();
  await page.getByLabel('Agent API 地址').fill('https://context-model.test/v1');
  await page.getByLabel('Agent 模型名称').fill('fixture'); await page.getByLabel('Agent API Key').fill('fixture-only');
  await page.getByRole('button', { name: '返回对话', exact: true }).click();
  await check('create seven source turns through the UI, including an actual tool exchange', async () => {
    for (let i = 0; i < 7; i++) await task(page, i === 2 ? '关键约定：先核实身份，保存失败保留草稿。' : `无关闲聊-${i}`);
    sourceId = await page.getByLabel('当前 Agent 会话').inputValue();
  });
  await page.getByRole('button', { name: '新建会话', exact: true }).click();
  await page.waitForFunction(id => document.querySelector('select[aria-label="当前 Agent 会话"]')?.value !== id, sourceId);
  const targetId = await page.getByLabel('当前 Agent 会话').inputValue();
  await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
  await page.getByRole('checkbox', { name: /无关闲聊-0/ }).check();
  await check('five-turn disclosure, selective retention, empty selection, exact tool output on demand', async () => {
    mode = 'browse'; stage = 0; await task(page, '提取其他会话中有用的约定，忽略无关闲聊；核对关键约定中的工具原始结果。');
    assert.equal(stage, 7); await screenshot(page, '01-selective-memory.png');
  });
  await check('provider context overflow is compacted mid-task and streaming does not leak summary JSON', async () => {
    mode = 'overflow'; stage = 0; await task(page, '核实当前身份后继续，验证压缩续跑。');
    assert.ok(report.compactions >= 1); assert.ok(!(await page.locator('.agent-answer').innerText()).includes('COMPACTOR_PRIVATE'));
    await screenshot(page, '02-compaction-continued.png');
  });
  await check('reload retains index-only references and retrieves the original tool result', async () => {
    await page.reload(); await page.waitForFunction(id => document.querySelector('select[aria-label="当前 Agent 会话"]')?.value === id, targetId);
    mode = 'restore'; stage = 0; await task(page, '根据引用索引恢复之前的原始工具结果。');
    await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
    await screenshot(page, '03-reference-index.png');
  });
  if (report.liveSearch) await check('actual external MCP discovery, public web search and webpage retrieval from the browser', async () => {
    await page.getByRole('button', { name: '设置', exact: true }).click();
    await page.getByText('扩展能力', { exact: false }).first().click();
    await page.getByRole('button', { name: '接入联网搜索（Exa）', exact: true }).click();
    await page.getByRole('button', { name: '联网搜索已接入', exact: true }).waitFor({ timeout: 45000 });
    mode = 'search'; stage = 0; await task(page, '联网搜索 MDN Web Locks 的官方文档，读取正文并给出来源链接。');
    assert.ok(report.searchReturnedSources && report.pageRead); await screenshot(page, '04-live-search.png');
  });
  assert.deepEqual(report.errors, []); report.passed = true;
} catch (e) { report.passed = false; report.errors.push(String(e)); process.exitCode = 1; console.error(e); }
finally {
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2));
  await browser?.close(); server?.kill();
}
