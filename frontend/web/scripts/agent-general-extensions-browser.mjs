import assert from 'node:assert/strict';
import http from 'node:http';
import net from 'node:net';
import { spawn } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { zipSync, strToU8 } from 'fflate';
import { startMcpFixture, skillText } from './mcp-fixture-service.mjs';
import { startBridge } from './agent-mcp-bridge.mjs';
const require = createRequire(import.meta.url), { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..'), port = Number(process.env.AGENT_EXTENSIONS_PORT || 15183);
const origin = `http://127.0.0.1:${port}`, output = path.join(root, 'test-results/agent-general-extensions-browser');
await mkdir(output, { recursive: true });
const report = { scope: 'Real Chromium, LangGraph/IndexedDB, SDK HTTP/SSE/stdio/OAuth fixture services; deterministic local model and Core API fixtures, no paid inference or load.', cases: [], screenshots: [], errors: [], modelRequests: 0, mcpCalls: [] };
const workspace = { id: 21, name: '通用扩展验证', description: '', currentUserRole: 'OWNER', rowVersion: 1 };
let browser, page, vite, fixture, bridge, model;
const messageText = value => typeof value === 'string' ? value : value.filter(p => p.type === 'text').map(p => p.text).join('');
const read = value => JSON.parse(messageText(value));
const payload = value => JSON.parse(read(value).data);
const tool = (name, args) => ({ name, args });
function sse(result) {
  const delta = typeof result === 'string' ? { role: 'assistant', content: result } : { role: 'assistant', tool_calls: [{ index: 0, id: crypto.randomUUID(), type: 'function', function: { name: result.name, arguments: JSON.stringify(result.args) } }] };
  return `data: ${JSON.stringify({ id: crypto.randomUUID(), object: 'chat.completion.chunk', model: 'fixture', choices: [{ index: 0, delta, finish_reason: null }] })}\n\ndata: [DONE]\n\n`;
}
async function until(test, label, timeout = 20000) {
  const end = Date.now() + timeout; while (Date.now() < end) { if (await test()) return; await delay(50); } throw new Error('Timeout: ' + label);
}
async function ready() { await until(() => page.getByLabel('当前 Agent 会话').isEnabled(), 'session ready'); }
async function check(name, action) { await action(); report.cases.push(name); console.log('PASS ' + name); }
async function snapshot(name) { await page.screenshot({ path: path.join(output, name), style: 'input[type=password] {color:transparent !important;caret-color:transparent !important}' }); report.screenshots.push(name); }
async function openExtensions() { if (!(await page.locator('.agent-extensions').getAttribute('open'))) await page.locator('.agent-extensions > summary').click(); }
async function configureModel() {
  await page.locator('.agent-settings > summary').click(); await page.getByLabel('Agent API 地址').fill(`http://127.0.0.1:${model.address().port}/v1`);
  await page.getByLabel('Agent 模型名称').fill('general-fixture'); await page.getByLabel('Agent API Key').fill('fixture-model-key');
  await page.getByRole('checkbox', { name: /模型支持图片输入/ }).check(); await page.locator('.agent-settings > summary').click();
}
async function task(text) {
  await ready(); await page.getByRole('button', { name: '新建会话', exact: true }).click(); await ready();
  await page.getByLabel('希望助手做什么？').fill(text); await page.getByRole('button', { name: '发送', exact: true }).click();
}
async function done(status = '本次执行完成') { await page.locator('.agent-status').filter({ hasText: status }).waitFor(); await ready(); }
try {
  await new Promise((resolve, reject) => { const server = net.createServer(); server.once('error', reject); server.listen(port, '127.0.0.1', () => server.close(resolve)); });
  fixture = await startMcpFixture({ origin, calls: report.mcpCalls });
  bridge = await startBridge({ config: { mcpServers: { stdio: { command: process.execPath, args: [path.join(root, 'scripts/mcp-fixture-service.mjs'), '--stdio'] } } }, port: 0, token: 'fixture-bridge-token', origins: [origin] });
  model = http.createServer(async (req, res) => {
    res.setHeader('Access-Control-Allow-Origin', origin); res.setHeader('Access-Control-Allow-Headers', '*');
    if (req.method === 'OPTIONS') { res.writeHead(204); res.end(); return; }
    try {
      let raw = ''; for await (const chunk of req) raw += chunk;
      for (const secret of ['fixture-bridge-token', 'fixture-header', 'fixture-oauth-token', 'fixture-core-jwt']) assert.ok(!raw.includes(secret));
      const body = JSON.parse(raw), prompt = body.messages.filter(m => m.role === 'user').at(-1).content;
      const outputs = body.messages.filter(m => m.role === 'tool').map(m => m.content), n = outputs.length;
      report.modelRequests++;
      const servers = n && read(outputs[0]).servers;
      const id = name => { const found = servers.find(s => s.name === name); assert.ok(found, name + ' configured'); return found.id; };
      const list = (serverId, query) => tool('list_mcp_tools', { serverId, query, offset: 0, limit: 20 });
      const call = (serverId, name, args = {}) => tool('call_mcp_tool', { serverId, name, argumentsJson: JSON.stringify(args) });
      let answer;
      if (prompt === '验证刷新后的自定义技能') {
        if (!n) answer = tool('list_skills', {});
        else if (n === 1) { assert.ok(read(outputs[0]).skills.some(s => s.name === 'session-checklist')); answer = tool('load_skill', { name: 'session-checklist' }); }
        else { assert.ok(read(outputs[1]).instructions.includes('核对用户目标')); answer = '已从本机恢复自定义 Skill，原文与来源均保留。'; }
      } else if (!n) answer = list(null, '');
      else if (prompt === '测试多个服务的同名工具') {
        const names = ['http', 'sse', 'stdio', 'oauth'], index = Math.floor((n - 1) / 2);
        if (index < names.length) answer = (n - 1) % 2 === 0 ? list(id(names[index]), 'notes.lookup.v2') : call(id(names[index]), 'notes.lookup.v2', { selector: { kind: 'id', id: 7 } });
        else {
          for (let i = 0; i < names.length; i++) assert.equal(JSON.parse(payload(outputs[2 + 2 * i]).content[0].text).server, names[i]);
          answer = '## 四个服务均已返回\n\n- HTTP：7\n- 旧版 SSE：7\n- 本机 stdio：7\n- OAuth：7\n\n同名工具由服务 ID 区分。';
        }
      } else if (prompt === '从 MCP 获取技能并安装，然后立即使用') {
        if (n === 1) answer = list(id('http'), 'skill.download');
        else if (n === 2) answer = call(id('http'), 'skill.download');
        else if (n === 3) { const data = JSON.parse(payload(outputs[2]).content[0].text); answer = tool('install_skill', { ...data, url: null, expectedVersion: null }); }
        else if (n === 4) { assert.equal(read(outputs[3]).installed, true); answer = tool('load_skill', { name: 'session-checklist' }); }
        else if (n === 5) { assert.ok(read(outputs[4]).instructions.includes('核对用户目标')); answer = tool('read_skill_file', { name: 'session-checklist', path: 'references/check.md', offset: 0 }); }
        else { assert.ok(read(outputs[5]).content.includes('不编造')); answer = '已安装并立即使用 **session-checklist**，参考文件也已保留。'; }
      } else if (prompt === '读取大结果和图片') {
        if (n === 1) answer = list(id('http'), 'long.result');
        else if (n === 2) answer = call(id('http'), 'long.result');
        else if (n === 3) { const data = read(outputs[2]); assert.ok(data.nextOffset); answer = tool('read_mcp_result', { resultId: data.resultId, offset: data.nextOffset }); }
        else if (n === 4) { assert.equal(JSON.parse(read(outputs[2]).data + read(outputs[3]).data).content[0].text.length, 24000); answer = list(id('http'), 'image.result'); }
        else if (n === 5) answer = call(id('http'), 'image.result');
        else { assert.ok(outputs[5].some(block => block.type === 'image_url')); assert.equal(payload(outputs[5]).content[0].data, '[本轮附件]'); answer = '已读取完整长文，并收到模型可用的图片输入。'; }
      } else if (prompt === '读取资源和提示词') {
        const operations = [['list_resources', {}], ['read_resource', { uri: 'fixture://note' }], ['list_prompts', {}], ['get_prompt', { name: 'review' }]];
        if (n <= operations.length) answer = tool('mcp_resource', { serverId: id('http'), operation: operations[n - 1][0], argumentsJson: JSON.stringify(operations[n - 1][1]) });
        else { assert.equal(payload(outputs[2]).contents[0].text, '资源原文'); answer = '已读取资源原文和提示词。'; }
      } else if (prompt === '测试取消 MCP 调用') {
        answer = n === 1 ? list(id('http'), 'wait.result') : call(id('http'), 'wait.result');
      } else throw new Error('Unexpected prompt ' + prompt);
      res.writeHead(200, { 'Content-Type': 'text/event-stream' }); res.end(sse(answer));
    } catch (error) { report.errors.push(String(error)); res.destroy(); }
  });
  await new Promise(resolve => model.listen(0, '127.0.0.1', resolve));
  vite = spawn(process.execPath, ['node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', String(port), '--strictPort'], { cwd: root, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] }); vite.stdout.resume(); vite.stderr.resume();
  await until(async () => { try { return (await fetch(origin)).ok; } catch { return false; } }, 'vite');
  browser = await chromium.launch({ headless: true, ...(process.env.AGENT_CHROMIUM ? { executablePath: process.env.AGENT_CHROMIUM } : {}) });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1050 } });
  await context.route('**/api/v1/**', async route => {
    const pathname = new URL(route.request().url()).pathname;
    const data = pathname.endsWith('/auth/refresh') ? { id: 11, displayName: '阿青', email: 'alice@example.test', accessToken: 'fixture-core-jwt', expiresIn: 3600 }
      : pathname === '/api/v1/workspaces' ? [workspace] : pathname === '/api/v1/workspaces/21' ? workspace : [];
    await route.fulfill({ json: { code: 'OK', message: '', data } });
  });
  page = await context.newPage(); page.on('pageerror', error => report.errors.push(error.message));
  async function openApp() { await page.goto(origin); await page.locator('.space-nav button').filter({ hasText: workspace.name }).click();
    await page.getByRole('button', { name: '空间助手', exact: true }).click(); await ready(); }
  await openApp(); await configureModel();
  await check('HTTP discovery accepts 121 tools and custom authentication headers', async () => {
    await openExtensions(); await page.getByText('添加 HTTP / SSE 服务', { exact: true }).click();
    await page.getByLabel('MCP 服务名称').fill('http'); await page.getByLabel('MCP 服务地址').fill(fixture.base + '/mcp');
    await page.getByLabel('MCP 自定义请求头').fill(JSON.stringify({ 'X-Custom-Key': 'fixture-header' }));
    await page.getByRole('button', { name: '连接并接入服务' }).click(); await page.getByText(/发现 121 个工具/).waitFor();
  });
  await check('legacy SSE discovery and independent service configuration work', async () => {
    await page.getByLabel('MCP 服务名称').fill('sse'); await page.getByLabel('MCP 服务地址').fill(fixture.base + '/sse');
    await page.getByLabel('MCP 自定义请求头').fill('{}'); await page.getByLabel('MCP 传输协议').selectOption('sse');
    await page.getByRole('button', { name: '连接并接入服务' }).click(); await page.getByText(/已接入 sse/).waitFor();
  });
  await check('OAuth authorization popup verifies PKCE and completes MCP discovery', async () => {
    await page.getByLabel('MCP 服务名称').fill('oauth'); await page.getByLabel('MCP 服务地址').fill(fixture.base + '/oauth/mcp');
    await page.getByLabel('MCP 传输协议').selectOption('http'); await page.getByLabel('MCP 认证方式').selectOption('oauth');
    const popupPromise = page.waitForEvent('popup'); await page.getByRole('button', { name: '授权并接入服务' }).click();
    const popup = await popupPromise; await popup.getByText('同意测试授权').click();
    await page.getByText(/已接入 oauth/).waitFor(); assert.ok(popup.isClosed());
  });
  await check('local bridge starts configured stdio service and exposes it to the browser', async () => {
    assert.equal((await fetch(bridge.url + '/servers')).status, 401);
    assert.equal((await fetch(bridge.url + '/servers', { headers: { Authorization: 'Bearer fixture-bridge-token', Origin: 'http://attacker.test' } })).status, 403);
    await page.getByText('本机 stdio / 无 CORS 服务', { exact: true }).click();
    await page.getByLabel('MCP 桥接地址').fill(bridge.url); await page.getByLabel('MCP 桥接 Token').fill('fixture-bridge-token');
    await page.getByRole('button', { name: '导入桥接服务' }).click(); await page.getByText(/已导入 1 个桥接服务/).waitFor();
    await snapshot('01-multiple-services.png'); await page.locator('.agent-extensions > summary').click();
    await task('测试多个服务的同名工具'); await done(); await snapshot('02-four-transports.png');
  });
  await check('Agent downloads a Skill through MCP, installs it and reads its instructions/reference in one task', async () => {
    await task('从 MCP 获取技能并安装，然后立即使用'); await done();
    await openExtensions(); await page.locator('.agent-skill-manager > summary').click();
    await page.locator('.agent-skill-row').filter({ hasText: 'session-checklist' }).waitFor(); await snapshot('03-installed-skill.png');
    await page.locator('.agent-extensions > summary').click();
  });
  await check('large tool results are paged without re-execution and images reach a vision-enabled model', async () => {
    await task('读取大结果和图片'); await done(); await page.locator('.agent-attachment img').waitFor(); await snapshot('04-image-result.png');
  });
  await check('MCP resources and prompts remain available', async () => { await task('读取资源和提示词'); await done(); });
  await check('cancel terminates an in-flight MCP call without replaying it', async () => {
    await task('测试取消 MCP 调用'); await until(() => report.mcpCalls.some(c => c.name === 'wait.result'), 'wait call');
    await page.getByRole('button', { name: '停止', exact: true }).click(); await done('已停止');
    await page.getByText(/外部 MCP 操作结果不确定/).waitFor();
    assert.equal(report.mcpCalls.filter(c => c.name === 'wait.result').length, 1);
  });
  await check('UI can create and edit a custom Skill without changing source code', async () => {
    await openExtensions(); await page.getByText('新增或编辑 Skill', { exact: true }).click();
    const custom = skillText.replaceAll('session-checklist', 'manual-skill');
    await page.getByLabel('自定义 Skill 原文').fill(custom); await page.getByRole('button', { name: '保存 Skill', exact: true }).click();
    await page.getByText('已安装 manual-skill v1。', { exact: true }).waitFor();
    await page.getByLabel('自定义 Skill 原文').fill(custom + '\n更新后的核对规则。'); await page.getByRole('button', { name: '保存 Skill', exact: true }).click();
    await page.getByText('已安装 manual-skill v2。', { exact: true }).waitFor();
  });
  await check('URL and ZIP imports preserve Skill reference files, and installed Skills can be disabled or removed', async () => {
    await page.getByLabel('Skill URL').fill(fixture.base + '/url-skill.md'); await page.getByRole('button', { name: '从 URL 安装', exact: true }).click();
    await page.getByText('已从 URL 安装 url-skill。', { exact: true }).waitFor();
    const bytes = zipSync({ 'sample/SKILL.md': strToU8(skillText.replaceAll('session-checklist', 'zip-skill')),
      'sample/references/notes.md': strToU8('ZIP 中的参考原文'), 'sample/assets/payload.bin': new Uint8Array([255, 0, 128]) });
    await page.getByLabel('导入 Skill 文件').setInputFiles({ name: 'sample.zip', mimeType: 'application/zip', buffer: Buffer.from(bytes) });
    await page.getByText('已导入 zip-skill。', { exact: true }).waitFor();
    const row = page.locator('.agent-skill-row').filter({ hasText: 'url-skill' });
    await row.getByRole('button', { name: '停用', exact: true }).click(); await row.getByText(/v2 · 已停用/).waitFor();
    await row.getByRole('button', { name: '启用', exact: true }).click(); await row.getByText(/v3 · 已启用/).waitFor();
    await row.getByRole('button', { name: '删除', exact: true }).click(); await row.waitFor({ state: 'detached' });
  });
  await check('reload retains Skill originals/files but clears MCP/model credentials; another session can load it', async () => {
    await page.reload(); await page.getByRole('button', { name: '空间助手', exact: true }).click(); await ready();
    await openExtensions(); await page.locator('.agent-skill-manager > summary').click();
    await page.locator('.agent-skill-row').filter({ hasText: 'session-checklist' }).waitFor();
    assert.ok((await page.locator('.agent-extensions > summary').innerText()).includes('0 个 MCP 服务'));
    const stored = await page.evaluate(async () => {
      const db = await new Promise(resolve => { const r = indexedDB.open('concordia-agent-skills-v1'); r.onsuccess = () => resolve(r.result); });
      const rows = await new Promise(resolve => { const r = db.transaction('skills').objectStore('skills').getAll(); r.onsuccess = () => resolve(r.result); }); db.close(); return rows;
    });
    assert.equal(stored.find(s => s.name === 'session-checklist').markdown, skillText);
    assert.equal(stored.find(s => s.name === 'session-checklist').files[0].path, 'references/check.md');
    assert.equal(stored.find(s => s.name === 'session-checklist').source, 'mcp:fixture/skill.download');
    assert.equal(stored.find(s => s.name === 'zip-skill').files.find(f => f.path === 'references/notes.md').content, 'ZIP 中的参考原文');
    assert.equal(stored.find(s => s.name === 'zip-skill').files.find(f => f.path === 'assets/payload.bin').encoding, 'base64');
    await page.locator('.agent-extensions > summary').click(); await configureModel(); await task('验证刷新后的自定义技能'); await done();
    await snapshot('05-restored-skill.png');
  });
  assert.deepEqual(report.errors, []); report.status = 'passed';
} catch (error) { report.status = 'failed'; report.failure = String(error); process.exitCode = 1; if (page) await snapshot('failure.png').catch(() => {}); }
finally {
  await browser?.close(); vite?.kill(); await bridge?.close(); await fixture?.close();
  if (model) { model.closeAllConnections(); await new Promise(resolve => model.close(resolve)); }
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2)); console.log(JSON.stringify(report, null, 2));
}
