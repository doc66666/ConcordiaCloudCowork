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
const output = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../test-results/agent-files-browser');
await mkdir(output, { recursive: true });
const report = { base, sourceCommit: process.env.TEST_SOURCE_COMMIT || 'unrecorded', loadTest: false,
  scope: 'Real browser, LangGraph, business APIs, Nacos, storage, Yjs. Deterministic model SSE, no paid provider.', cases: [], screenshots: [], pageErrors: [], requests: [], modelErrors: [] };
const tag = 'files-' + Date.now().toString(36), password = 'Fixture!' + crypto.randomUUID();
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
        function: { name: step.tool, arguments: JSON.stringify(typeof step.args === 'function' ? step.args() : step.args || {}) } }] } : { role: 'assistant', content: step.answer || '验收完成。' };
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
  await p.screenshot({ path: path.join(output, name), fullPage: true, animations: 'disabled' }); report.screenshots.push(name);
}
async function check(name, p, fn) {
  console.log('RUN ' + name); const start = Date.now();
  try { const detail = await fn(); report.cases.push({ name, status: 'PASS', ms: Date.now() - start, detail }); console.log('PASS ' + name); }
  catch (e) { report.cases.push({ name, status: 'FAIL', error: String(e.stack) }); await screenshot(p, 'failure.png').catch(() => {}); throw e; }
}
try {
  a = await createPage('A'); b = await createPage('B');
  w = await good(a, '/workspaces', 'POST', { name: 'Agent文件验收-' + tag });
  realtime = await good(a, `/workspaces/${w.id}/nodes`, 'POST', { name: 'test.cpp', parentId: null, type: 'DOCUMENT' });
  const invitation = await good(a, `/workspaces/${w.id}/invitations`, 'POST', { email: sessions.get(b).email, role: 'EDITOR', expiresInHours: 1 });
  await good(b, `/invitations/${invitation.id}/accept`, 'POST'); await choose(a); await choose(b);
  await check('Open tab does not hold lease; content focus acquires and blur releases', a, async () => {
    await a.locator('button.file-name').filter({ hasText: 'test.cpp' }).click();
    await until(async () => (await a.locator('.document-editor').innerText()).includes('已保存到云端'));
    assert.equal(report.requests.filter(r => r.user === 'A' && r.path.endsWith('/edit-lease') && r.method === 'POST').length, 0);
    const editor = a.locator('.document-editor:visible .cm-content'); await editor.click();
    await until(async () => await editor.getAttribute('contenteditable') === 'true');
    await a.keyboard.insertText('What can i say?\nJust a test!');
    await until(async () => (await good(a, `/workspaces/${w.id}/read/documents/${realtime.id}`)).text.includes('Just a test!'));
    await a.getByRole('button', { name: '空间助手', exact: true }).click();
    await until(() => report.requests.some(r => r.user === 'A' && r.path.endsWith('/edit-lease') && r.method === 'DELETE'));
    await a.getByRole('button', { name: '关闭空间助手' }).click();
    await b.locator('button.file-name').filter({ hasText: 'test.cpp' }).click();
    await until(async () => (await b.locator('.document-editor:visible .cm-content').innerText()).includes('Just a test!'));
  });
  await panel(a);
  const code = '#include <iostream>\nint main() { std::cout << "Hello, World!" << std::endl; return 0; }\n';
  await check('Agent creates actual cpp and binary bytes locally then uploads', a, async () => {
    await task(a, '请创建 Hello World 示例 hello.cpp，使用四个空格缩进，别更改其他文件。', [
      { tool: 'create_document', args: { name: 'hello.cpp', parentId: null, content: code } },
      { check: r => { assert.equal(r.saved, true); file = r; }, answer: '已生成 **hello.cpp** 并上传。\n\n```cpp\n'+code+'\n```' },
    ]);
    const res = await a.request.get(base + `/api/v1/workspaces/${w.id}/files/${file.id}/content`, { headers: { Authorization: 'Bearer '+sessions.get(a).accessToken } });
    assert.equal(await res.text(), code);
    await task(a, '生成并上传一个二进制示例文件 bytes.custom。', [
      { tool: 'create_file', args: { name: 'bytes.custom', parentId: null, format: 'base64', content: 'AP8BAgM=' } },
      { check: r => { assert.equal(r.saved, true); foreign = r; }, answer: '已上传真实二进制字节。' },
    ]);
    const binary = await a.request.get(base + `/api/v1/workspaces/${w.id}/files/${foreign.id}/content`, { headers: { Authorization:'Bearer '+sessions.get(a).accessToken } });
    assert.deepEqual([...await binary.body()], [0,255,1,2,3]);
    await screenshot(a, '01-chat-code.png');
  });
  await check('Active human blocks Agent; Agent lock blocks humans; Yjs saves reach second browser', a, async () => {
    const lease = await good(b, `/workspaces/${w.id}/documents/${realtime.id}/edit-lease`, 'POST', { mode: 'HUMAN', clientId: crypto.randomUUID() });
    await task(a, '尝试编辑 test.cpp，有人编辑时停下。', [
      { tool:'open_file_for_edit',args:{nodeId:realtime.id} },
      { check:r=>assert.equal(r.error,'FILE_EDIT_BUSY'),answer:'对方正在编辑，未修改文件。' },
    ]);
    await good(b, `/workspaces/${w.id}/documents/${realtime.id}/edit-lease?token=${lease.token}`, 'DELETE');
    await task(a, '将已有 test.cpp 改成 Hello World 示例并保存。', [
      { tool:'open_file_for_edit',args:{nodeId:realtime.id} },
      { check:async r=>{
          assert.equal(r.type,'DOCUMENT'); assert.match(r.text,/Just a test!/);
          const denied=await api(b,`/workspaces/${w.id}/documents/${realtime.id}/edit-lease`,'POST',{mode:'HUMAN',clientId:crypto.randomUUID()});
          assert.equal(denied.status,409);assert.equal(denied.json.code,'FILE_EDIT_BUSY');
        },tool:'write_file',args:{content:code} },
      { check:r=>assert.equal(r.saved,false),tool:'save_file',args:{} },
      { check:r=>assert.equal(r.saved,true),answer:'已保存 **test.cpp**，保持实时文档类型并同步给协作者。' },
    ]);
    await until(async()=> (await b.locator('.document-editor:visible .cm-content').innerText()).includes('Hello, World!'));
    assert.equal((await good(a, `/workspaces/${w.id}/read/documents/${realtime.id}`)).text,code);
    assert.equal((await good(a, `/workspaces/${w.id}/read/nodes`,'POST',[realtime.id]))[0].type,'DOCUMENT');
    await screenshot(a,'02-agent-yjs-save.png');await screenshot(b,'03-second-collaborator.png');
  });
  await check('Agent edits cpp attachment, creates real DOCX, moves renames and deletes exact node', a, async () => {
    await task(a, '给 hello.cpp 加一行注释，保存。', [
      {tool:'open_file_for_edit',args:{nodeId:file.id}},
      {check:r=>assert.equal(r.text,code),tool:'write_file',args:{content:'// Generated in the browser\n'+code}},
      {tool:'save_file',args:{}},{check:r=>{assert.equal(r.saved,true);file={...file,...r};},answer:'注释已保存。'},
    ]);
    await task(a,'生成 Word 测试文档，然后创建 examples 目录，把 hello.cpp 移入并改名为 main.cpp。',[
      {tool:'create_file',args:{name:'说明.docx',format:'docx',content:'Hello World 示例\n本地生成有效 Word 文件。'}},
      {check:r=>{assert.equal(r.saved,true);docx=r;},tool:'create_folder',args:{name:'examples',parentId:null}},
      {check:r=>{folder=r;},tool:'move_node',args:()=>({nodeId:file.id,rowVersion:file.rowVersion,targetParentId:folder.id})},
      {check:r=>{file=r;},tool:'rename_node',args:()=>({nodeId:file.id,rowVersion:file.rowVersion,name:'main.cpp'})},
      {check:r=>{file=r;assert.equal(r.name,'main.cpp');},answer:'Word 已生成，代码已移入 examples/main.cpp。'},
    ]);
    const word=await a.request.get(base+`/api/v1/workspaces/${w.id}/files/${docx.id}/content`,{headers:{Authorization:'Bearer '+sessions.get(a).accessToken}});
    const {unzipSync}=await import('fflate');assert.ok(unzipSync(await word.body())['word/document.xml']);
    await task(a,'永久删除刚才的 bytes.custom 测试文件，其他文件保留。',[
      {tool:'delete_node',args:{nodeId:foreign.id,rowVersion:foreign.rowVersion}},
      {check:r=>assert.equal(r.deleted,true),answer:'已删除 bytes.custom。'},
    ]);
    assert.deepEqual(await good(a,`/workspaces/${w.id}/read/nodes`,'POST',[foreign.id]),[]);
  });
  await check('Floating window moves resizes; settings occupy separate view',a,async()=>{
    const frame=a.locator('#agent-panel');const before=await frame.boundingBox();
    const heading=await a.locator('.agent-heading').boundingBox();
    await a.mouse.move(heading.x+100,heading.y+25);await a.mouse.down();await a.mouse.move(heading.x-150,heading.y+65,{steps:5});await a.mouse.up();
    const after=await frame.boundingBox();assert.ok(after.x<before.x-100);
    const handle=await a.locator('.agent-resize-handle').boundingBox();
    await a.mouse.move(handle.x+14,handle.y+14);await a.mouse.down();await a.mouse.move(handle.x-80,handle.y-70,{steps:5});await a.mouse.up();
    assert.ok((await frame.boundingBox()).width<after.width-40);
    await screenshot(a,'04-floating-chat.png');
    await a.getByRole('button',{name:'设置',exact:true}).click();
    assert.equal(await a.locator('.agent-scroll').isVisible(),false);assert.equal(await a.locator('.agent-composer').isVisible(),false);
    await until(async()=>await a.locator('.agent-preferences').evaluate(e=>e.scrollTop)===0);
    await screenshot(a,'05-separate-settings.png');await a.getByRole('button',{name:'返回对话'}).click();
  });
  await check('Preferences survive new session and remount; select original memory without reading whole source',a,async()=>{
    const source=await a.getByLabel('当前 Agent 会话').inputValue();
    await a.getByRole('button',{name:'新建会话',exact:true}).click();await until(async()=>await a.getByLabel('当前 Agent 会话').inputValue()!==source);
    await a.getByRole('button',{name:'设置',exact:true}).click();assert.equal(await a.getByLabel('Agent API Key').inputValue(),'fixture-not-a-secret');
    await a.getByRole('button',{name:'会话与记忆',exact:true}).click();
    await a.getByRole('checkbox',{name:/请创建 Hello World 示例/}).check();
    await until(async()=>!(await a.getByLabel('当前 Agent 会话').isDisabled()));
    await screenshot(a,'06-session-memory.png');await a.getByRole('button',{name:'对话',exact:true}).click();
    let selectedTurnId;
    await task(a,'提取刚才会话中的代码风格约定，加入当前上下文，不要全量引用。',[
      {tool:'read_session_history',args:{sessionId:source,cursor:null,limit:1}},
      {check:r=>{assert.ok(r.nextCursor);assert.equal(r.records.length,1);assert.match(r.records[0].question,/四个空格缩进/);selectedTurnId=r.records[0].turnId;},
        tool:'select_session_context',args:()=>({sessionId:source,turnIds:[selectedTurnId],reason:'保留用户的代码风格约束'})},
      {check:(r,body)=>{assert.equal(r.status,'added');assert.ok(JSON.stringify(body.messages).includes('四个空格缩进'));assert.ok(JSON.stringify(body.messages).includes(source));},
        answer:'已选择并保留原会话中的一条原文：使用四个空格缩进。无需读完整个会话。'},
    ]);
    await a.getByRole('button',{name:'关闭空间助手'}).click();await a.getByRole('button',{name:'空间助手',exact:true}).click();
    await a.getByRole('button',{name:'设置',exact:true}).click();assert.equal(await a.getByLabel('Agent API Key').inputValue(),'fixture-not-a-secret');
    await a.getByRole('button',{name:'返回对话'}).click();
    await task(a,'继续，告诉我本会话保留的约束。',[
      {check:(_r,body)=>{const raw=JSON.stringify(body.messages);assert.match(raw,/四个空格缩进/);assert.match(raw,/historical_read_receipt/);},answer:'保留约束：使用四个空格缩进。'},
    ]);
    await screenshot(a,'07-memory-reference.png');
  });
  await check('Mobile bounds and memory/settings remain readable',a,async()=>{
    await a.setViewportSize({width:390,height:844});await a.getByRole('button',{name:'恢复助手窗口位置'}).click();
    const box=await a.locator('#agent-panel').boundingBox();assert.ok(box.x>=0 && box.x+box.width<=391);
    await screenshot(a,'08-mobile-chat.png');
    await a.getByRole('button',{name:'设置',exact:true}).click();await screenshot(a,'09-mobile-settings.png');
  });
  assert.deepEqual(report.modelErrors,[]);assert.deepEqual(report.pageErrors,[]);
} catch (e) { console.error(String(e.stack)); process.exitCode = 1; }
finally {
  for (const space of [w, other].filter(Boolean)) {
    try { await good(a, `/workspaces/${space.id}`, 'DELETE'); } catch (e) { report.cleanupError = String(e.message); process.exitCode = 1; }
  }
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2));
  await browser.close(); console.log(JSON.stringify({ passed: report.cases.filter(c => c.status === 'PASS').length, failed: report.cases.filter(c => c.status === 'FAIL').length, output }));
}
