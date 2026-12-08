// Small real deployment acceptance. Only model responses are deterministic fixtures.
// Credentials stay in memory. Creates two random users, archives only its own spaces.
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { mkdir, writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const base = process.env.AGENT_READ_BASE_URL;
if (!base) throw new Error('AGENT_READ_BASE_URL must name the intended deployment');
const output = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../test-results/agent-read-browser');
await mkdir(output, { recursive: true });
const report = { base, sourceCommit: process.env.TEST_SOURCE_COMMIT || 'unrecorded', loadTest: false,
  scope: 'Real browser, LangGraph, business APIs, Nacos, storage, Yjs. Deterministic model SSE, no paid provider.', cases: [], screenshots: [], pageErrors: [], requests: [], modelErrors: [] };
const tag = 'read-' + Date.now().toString(36), password = 'Fixture!' + crypto.randomUUID();
const browser = await chromium.launch({ headless: true, ...(process.env.AGENT_CHROMIUM ? { executablePath: process.env.AGENT_CHROMIUM } : {}) });
const sessions = new WeakMap(), plans = new WeakMap();
let a, b, w, other, file, realtime, folder, foreign, csv, docx, xlsx;
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
async function until(fn, timeout = 20000) {
  const end = Date.now() + timeout; let last;
  while (Date.now() < end) { try { if (await fn()) return; } catch (e) { last = e; } await delay(200); }
  throw last || new Error('Condition timed out');
}
async function api(p, endpoint, method = 'GET', body) {
  return p.evaluate(async ({ endpoint, method, body, token }) => {
    const response = await fetch('/api/v1' + endpoint, { method, headers: { Authorization: 'Bearer ' + token,
      ...(body === undefined ? {} : { 'Content-Type': 'application/json' }) }, body: body === undefined ? undefined : JSON.stringify(body) });
    return { status: response.status, json: await response.json() };
  }, { endpoint, method, body, token: sessions.get(p)?.accessToken });
}
async function good(p, endpoint, method = 'GET', body) {
  const r = await api(p, endpoint, method, body); assert.ok(r.status < 300, `${method} ${endpoint}: ${r.status} ${r.json.code}`); return r.json.data;
}
async function upload(p, name, content, parentId = null, replace = null) {
  const bytes = Buffer.isBuffer(content) ? [...content] : [...Buffer.from(content)];
  const result = await p.evaluate(async ({ token, workspace, name, bytes, parentId, replace }) => {
    const body = new FormData(); body.set('file', new Blob([new Uint8Array(bytes)]), name);
    if (parentId !== null) body.set('parentId', String(parentId));
    const suffix = replace ? `/${replace.id}/content?rowVersion=${replace.rowVersion}&leaseToken=${replace.token}` : '';
    const r = await fetch(`/api/v1/workspaces/${workspace}/files${suffix}`, {
      method: replace ? 'PUT' : 'POST', headers: { Authorization: 'Bearer ' + token }, body });
    return { status: r.status, json: await r.json() };
  }, { token: sessions.get(p).accessToken, workspace: w.id, name, bytes, parentId, replace });
  assert.ok(result.status < 300, `Upload: ${result.status} ${result.json.code}`); return result.json.data;
}
async function createPage(label) {
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, locale: 'zh-CN' });
  const p = await context.newPage(); p.setDefaultTimeout(20000);
  p.on('pageerror', e => report.pageErrors.push({ label, message: e.message }));
  p.on('response', async r => {
    if (/\/auth\/(login|refresh)$/.test(r.url()) && r.ok()) {
      const body = await r.json().catch(() => null); if (body?.data?.accessToken) sessions.set(p, body.data);
    }
    const u = new URL(r.url());
    if (/\/read\/|\/content|\/edit-lease/.test(u.pathname)) report.requests.push({ user: label,
      path: u.pathname, method: r.request().method(), status: r.status() });
  });
  await p.route('**/__agent_read_fixture/v1/chat/completions', async route => {
    try {
      const plan = plans.get(p); assert.ok(plan && plan.index < plan.steps.length, 'Unexpected model call');
      const body = route.request().postDataJSON(); const step = plan.steps[plan.index++];
      const last = body.messages.filter(m => m.role === 'tool').at(-1);
      if (step.check) await step.check(last ? JSON.parse(last.content) : null, body);
      const delta = step.tool ? { role: 'assistant', tool_calls: [{ index: 0, id: crypto.randomUUID(), type: 'function',
        function: { name: step.tool, arguments: JSON.stringify(step.args || {}) } }] } : { role: 'assistant', content: step.answer || '验收完成。' };
      const chunk = { id: crypto.randomUUID(), object: 'chat.completion.chunk', created: 0, model: 'acceptance', choices: [{ index: 0, delta,
        finish_reason: step.tool ? 'tool_calls' : 'stop' }] };
      await route.fulfill({ contentType: 'text/event-stream', body: `data: ${JSON.stringify(chunk)}\n\ndata: [DONE]\n\n` });
    } catch (e) {
      report.modelErrors.push(String(e.stack)); await route.fulfill({ status: 400, json: { error: { message: 'Acceptance assertion failed' } } });
    }
  });
  await p.goto(base);
  const email = `${tag}.${label}@example.com`;
  const registered = await p.evaluate(async ({ email, password, label }) => {
    const r = await fetch('/api/v1/auth/register', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ email, password, displayName: '读取验收' + label }) }); return r.status;
  }, { email, password, label });
  assert.ok(registered < 300, 'Register failed: ' + registered);
  await p.getByLabel('邮箱', { exact: true }).fill(email); await p.getByLabel('密码', { exact: true }).fill(password);
  await p.getByRole('button', { name: '登录并进入空间', exact: true }).click();
  await p.getByRole('button', { name: '退出登录', exact: true }).waitFor(); await until(() => sessions.has(p));
  return p;
}
async function choose(p) {
  await p.reload(); await p.locator('.space-nav button').filter({ hasText: w.name }).click();
  await p.getByRole('button', { name: '刷新目录', exact: true }).waitFor();
}
async function panel(p) {
  await p.getByRole('button', { name: '空间助手', exact: true }).click();
  await until(async () => await p.getByLabel('当前 Agent 会话').isEnabled());
  await p.getByRole('button', { name: '设置', exact: true }).click();
  await p.getByLabel('Agent API 地址').fill(base + '/__agent_read_fixture/v1');
  await p.getByLabel('Agent 模型名称').fill('acceptance'); await p.getByLabel('Agent API Key').fill('fixture-not-a-secret');
  await p.getByRole('button', { name: '返回对话', exact: true }).click();
}
async function task(p, prompt, steps) {
  const errorsBefore = report.modelErrors.length; plans.set(p, { index: 0, steps });
  await p.getByLabel('希望助手做什么？').fill(prompt); await p.locator('.agent-composer').getByRole('button', { name: '发送', exact: true }).click();
  await until(async () => /本次执行完成|执行未完成/.test(await p.locator('.agent-status').innerText()), 90000);
  assert.equal(report.modelErrors.length, errorsBefore, report.modelErrors.at(-1));
  assert.equal(plans.get(p).index, steps.length); assert.match(await p.locator('.agent-status').innerText(), /本次执行完成/);
}
async function screenshot(p, name) {
  await p.screenshot({ path: path.join(output, name), fullPage: true }); report.screenshots.push(name);
}
async function check(name, p, fn) {
  console.log('RUN ' + name); const start = Date.now();
  try { const detail = await fn(); report.cases.push({ name, status: 'PASS', ms: Date.now() - start, detail }); console.log('PASS ' + name); }
  catch (e) { report.cases.push({ name, status: 'FAIL', error: String(e.stack) }); await screenshot(p, 'failure.png').catch(() => {}); throw e; }
}
try {
  a = await createPage('A'); b = await createPage('B');
  await check('No workspace blocks Agent conversation', a, async () => {
    await panel(a); await a.getByLabel('希望助手做什么？').fill('读取所有空间');
    assert.equal(await a.locator('.agent-composer').getByRole('button', { name: '发送', exact: true }).isDisabled(), true);
    await screenshot(a, '01-select-workspace.png'); await a.getByRole('button', { name: '关闭空间助手' }).click();
  });
  await check('Create isolated fixtures and shared membership', a, async () => {
    w = await good(a, '/workspaces', 'POST', { name: '读取工具验收-' + tag, description: 'Temporary acceptance fixtures' });
    other = await good(a, '/workspaces', 'POST', { name: '范围隔离-' + tag });
    folder = await good(a, `/workspaces/${w.id}/nodes`, 'POST', { name: '资料', parentId: null, type: 'FOLDER' });
    file = await upload(a, '项目.md', '# 原始正文\n只读不需要加锁。', folder.id);
    csv = await upload(a, '数据.csv', 'name,value\nalpha,42');
    const { Document, Packer, Paragraph } = await import('docx');
    docx = await upload(a, '介绍.docx', await Packer.toBuffer(new Document({ sections: [{ children: [new Paragraph('DOCX读取标记')] }] })));
    const ExcelJS = (await import('exceljs')).default; const book = new ExcelJS.Workbook(); book.addWorksheet('数据').getCell('A1').value = 'XLSX读取标记';
    xlsx = await upload(a, '表格.xlsx', Buffer.from(await book.xlsx.writeBuffer()));
    realtime = await good(a, `/workspaces/${w.id}/nodes`, 'POST', { name: '实时正文.md', parentId: null, type: 'DOCUMENT' });
    foreign = await good(a, `/workspaces/${other.id}/nodes`, 'POST', { name: '其他空间.md', parentId: null, type: 'DOCUMENT' });
    const invitation = await good(a, `/workspaces/${w.id}/invitations`, 'POST', { email: sessions.get(b).email, role: 'EDITOR', expiresInHours: 1 });
    await good(b, `/invitations/${invitation.id}/accept`, 'POST');
    await choose(a); await choose(b);
  });
  await check('Yjs text includes accepted changes and exact-watermark cache invalidates', a, async () => {
    const empty = await good(a, `/workspaces/${w.id}/read/documents/${realtime.id}`); assert.equal(empty.text, '');
    await a.locator('button.file-name').filter({ hasText: realtime.name }).click();
    const editor = a.locator('.document-editor:visible .cm-content'); await editor.click(); await until(async () => await editor.getAttribute('contenteditable') === 'true');
    await editor.click(); await a.keyboard.insertText('实时正文：甲乙协作。');
    await until(async () => (await good(a, `/workspaces/${w.id}/read/documents/${realtime.id}`)).text === '实时正文：甲乙协作。');
    const start = Date.now(); const cold = await good(a, `/workspaces/${w.id}/read/documents/${realtime.id}`); const coldMs = Date.now() - start;
    const warmStart = Date.now(); const warm = await good(a, `/workspaces/${w.id}/read/documents/${realtime.id}`); const warmMs = Date.now() - warmStart;
    assert.equal(warm.cached, true); assert.equal(warm.revision, cold.revision); assert.notEqual(cold.revision, empty.revision);
    await screenshot(a, '02-realtime-source.png'); return { requestMs: [coldMs, warmMs], note: 'Functional requests over WAN, not a benchmark', serverSeq: warm.serverSeq };
  });
  await check('Real Agent reads tree, multiple formats, cache continuation and denies foreign ID', a, async () => {
    await panel(a); let revision;
    const start = report.requests.length;
    await task(a, '读取资料并汇总，勿修改文件。', [
      { tool: 'list_tree' },
      { check: result => { assert.ok(result.items.some(n => n.nodeId === file.id)); assert.ok(result.items.some(n => n.nodeId === folder.id)); }, tool: 'read_documents',
        args: { documents: [file, csv, realtime, docx, xlsx, foreign].map(n => ({ nodeId: n.id, length: 2000 })) } },
      { check: result => { const docs = result.documents; assert.match(docs[0].text, /原始正文/); revision = docs[0].revision;
        assert.match(docs[1].text, /alpha,42/); assert.equal(docs[2].text, '实时正文：甲乙协作。'); assert.match(docs[3].text, /DOCX读取标记/);
        assert.match(docs[4].text, /XLSX读取标记/); assert.equal(docs[5].error, 'DOCUMENT_NOT_FOUND'); },
        tool: 'read_documents', args: { documents: [{ nodeId: file.id }] } },
      { check: result => { assert.equal(result.documents[0].cached, true); assert.equal(result.documents[0].revision, revision); },
        answer: '## 已读取当前空间\n- 项目说明：只读不需要加锁。\n- 实时文档：甲乙协作。\n- CSV、DOCX、XLSX 均可读取。\n其他空间文件未返回。' },
    ]);
    const reads = report.requests.slice(start).filter(r => r.user === 'A');
    assert.equal(reads.some(r => r.path.endsWith('/edit-lease')), false);
    assert.equal(reads.filter(r => r.path.endsWith(`/files/${file.id}/content`)).length, 1);
    await screenshot(a, '03-agent-read-summary.png');
    assert.deepEqual((await good(a, `/workspaces/${w.id}/read/tree?parentId=${folder.id}`)).items.map(n => n.id), [file.id]);
  });
  await check('Read followed by edit locks and re-reads newly saved bytes before upload', a, async () => {
    await task(a, '修改项目说明，先读取再拿锁核对最新正文。', [
      { tool: 'read_documents', args: { documents: [{ nodeId: file.id }] } },
      { check: async result => {
        assert.match(result.documents[0].text, /原始正文/);
        const lease = await good(b, `/workspaces/${w.id}/files/${file.id}/edit-lease`, 'POST', { clientId: crypto.randomUUID(), mode: 'AGENT' });
        file = await upload(b, file.name, '# 乙的新版本\n读取之后才保存。', null, { ...file, token: lease.token });
        await good(b, `/workspaces/${w.id}/files/${file.id}/edit-lease?token=${lease.token}`, 'DELETE');
      }, tool: 'open_file_for_edit', args: { nodeId: file.id } },
      { check: result => { assert.match(result.text, /乙的新版本/); assert.equal(result.rowVersion, file.rowVersion); },
        tool: 'write_file', args: { content: '# 乙的新版本\n读取之后才保存。\nAgent 在最新版本上补充。' } },
      { tool: 'save_file' },
      { check: result => assert.equal(result.saved, true), answer: '已在获取文件锁后重读乙的新版本，并保存补充；没有用旧只读缓存覆盖。' },
    ]);
    const response = await a.request.get(`${base}/api/v1/workspaces/${w.id}/files/${file.id}/content`, { headers: { Authorization: 'Bearer ' + sessions.get(a).accessToken } });
    assert.match(await response.text(), /Agent 在最新版本上补充/); await screenshot(a, '04-lock-reread-save.png');
  });
  await check('Human editor focus allows reading but blocks Agent editing', b, async () => {
    await b.getByRole('button', { name: '刷新目录', exact: true }).click();
    await b.locator('button.file-name').filter({ hasText: folder.name }).click();
    await b.locator('button.file-name').filter({ hasText: file.name }).click();
    const editor = b.locator('.file-editor:visible .cm-content'); await editor.waitFor(); await editor.click();
    await until(async () => await editor.getAttribute('contenteditable') === 'true');
    await task(a, '有人编辑时先读取，再尝试获取编辑许可。', [
      { tool: 'read_documents', args: { documents: [{ nodeId: file.id }] } },
      { check: result => assert.match(result.documents[0].text, /Agent 在最新版本/), tool: 'open_file_for_edit', args: { nodeId: file.id } },
      { check: result => assert.equal(result.error, 'FILE_EDIT_BUSY'), answer: '正文可读，但另一位成员正在编辑，未获取编辑锁，未写入。' },
    ]); await screenshot(a, '05-human-edit-lock.png');
  });
  await check('Cached read is rejected immediately after member revocation', b, async () => {
    await panel(b);
    await task(b, '读取后再检查是否还拥有访问权限。', [
      { tool: 'read_documents', args: { documents: [{ nodeId: file.id }] } },
      { check: async result => { assert.match(result.documents[0].text, /Agent 在最新版本/); await good(a, `/workspaces/${w.id}/members/${sessions.get(b).id}`, 'DELETE'); },
        tool: 'read_documents', args: { documents: [{ nodeId: file.id }] } },
      { check: result => assert.equal(result.error, 'WORKSPACE_NOT_FOUND'), answer: '成员权限已撤销，本次再次读取被拒绝，未从缓存返回正文。' },
    ]); await screenshot(b, '06-revoked-cache.png');
    assert.equal((await api(b, `/workspaces/${w.id}/read/documents/${realtime.id}`)).status, 404);
    assert.equal((await a.request.get(base + '/internal/v1/documents/' + realtime.id + '/text')).status(), 404);
    assert.equal((await a.request.get(base + `/api/v1/workspaces/${w.id}/read/tree`)).status(), 401);
  });
  await check('Oversized read rejected without transferring file and version mismatch is explicit', a, async () => {
    const url = `/workspaces/${w.id}/files/${file.id}/content`;
    assert.equal((await api(a, url + '?maxBytes=1')).status, 413);
    assert.equal((await api(a, url + '?rowVersion=0')).status, 409);
    assert.equal((await api(a, `/workspaces/${w.id}/read/nodes`, 'POST', Array(9).fill(file.id))).status, 400);
    assert.deepEqual(await good(a, `/workspaces/${w.id}/read/nodes`, 'POST', [foreign.id]), []);
  });
  assert.deepEqual(report.modelErrors, []); assert.deepEqual(report.pageErrors, []);
} catch (e) { console.error(String(e.stack)); process.exitCode = 1; }
finally {
  for (const space of [w, other].filter(Boolean)) {
    try { await good(a, `/workspaces/${space.id}`, 'DELETE'); } catch (e) { report.cleanupError = String(e.message); process.exitCode = 1; }
  }
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2));
  await browser.close(); console.log(JSON.stringify({ passed: report.cases.filter(c => c.status === 'PASS').length, failed: report.cases.filter(c => c.status === 'FAIL').length, output }));
}
