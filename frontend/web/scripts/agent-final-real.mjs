// Bounded release acceptance: real model + full browser UI + Core/PG/Redis/S3.
// The local read-only MCP service is real; no model or business responses are mocked.
// Private provider config stays in ignored AGENT_TEST_CONFIG / .secrets/agent-test.json.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID, randomBytes, createHash } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import { createServer } from 'node:net';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { startDemo } from './agent-mcp-demo.mjs';

const require = createRequire(import.meta.url), { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..'), web = path.join(root, 'frontend/web');
const config = JSON.parse(await readFile(process.env.AGENT_TEST_CONFIG || path.join(root, '.secrets/agent-test.json'), 'utf8'));
assert.ok(config.apiKey && config.baseUrl && config.model, 'Missing private model configuration');
const id = randomUUID().replaceAll('-', '').slice(0, 12), db = `ccw_final_${id}`, redis = `${db}-redis`, s3 = `${db}-s3`, volume = `${db}-data`;
const output = path.join(web, 'test-results', db), secret = randomBytes(24).toString('hex'), password = `Final-${secret.slice(0, 16)}`;
const email = `final-${id}@example.test`, marker = `RELEASE-${id.slice(0, 6).toUpperCase()}`, mcpMarker = `TEMPLATE-${randomBytes(4).toString('hex')}`;
const ports = { api: 18090, web: 15184, redis: 16388, s3: 19004 }, origin = `http://127.0.0.1:${ports.web}`;
const modelLimit = 32, providerHost = new URL(config.baseUrl).host;
const children = [], containers = [], secrets = [config.apiKey, secret, password], requests = [], traffic = [], pageErrors = [];
const report = { id, startedAt: new Date().toISOString(), scope: 'Real browser/real model/real Core, PostgreSQL, Redis, S3; local standard MCP service. Synthetic isolated data; no load test.',
  provider: { baseUrl: config.baseUrl, model: config.model }, modelRequestLimit: modelLimit, cases: [], tasks: [], requests, traffic, mcpCalls: [], screenshots: [], cleanup: {}, passed: false };
const redact = value => secrets.reduce((text, token) => text.replaceAll(token, '[redacted]'), String(value)).replace(/Bearer\s+[A-Za-z0-9._-]+/g, 'Bearer [redacted]');
let browser, page, keeper, mcp, owner, workspace, dbCreated = false, volumeCreated = false, currentCase = 'infrastructure';
await mkdir(output, { recursive: true });
console.log('Report directory: ' + output);

function cmd(bin, args, input) {
  return new Promise((resolve, reject) => {
    const p = spawn(bin, args, { cwd: root, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] }); let out = '';
    const timer = setTimeout(() => { p.kill(); reject(new Error('Infrastructure timeout')); }, 60000);
    p.stdout.on('data', c => out += c); p.stderr.resume();
    p.on('error', () => { clearTimeout(timer); reject(new Error('Infrastructure command could not start')); });
    p.on('close', code => { clearTimeout(timer); code === 0 ? resolve(out.trim()) : reject(new Error('Infrastructure command failed: ' + code)); }); p.stdin.end(input);
  });
}
const wsl = (args, input) => cmd('wsl.exe', ['-d', process.env.AGENT_WSL_DISTRO || 'FedoraLinux-43', '-u', 'root', '--', ...args], input);
const pg = process.env.AGENT_PG_CONTAINER || 'concordia-cloud-cowork-local-postgres-1';
const sql = (database, query) => wsl(['docker', 'exec', '-i', pg, 'psql', '-X', '-v', 'ON_ERROR_STOP=1', '-U', 'core_app', '-d', database, '-Atq'], query);
function start(label, bin, args, env, cwd = root) {
  const p = spawn(bin, args, { cwd, windowsHide: true, env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] }); p.label = label; p.log = '';
  p.on('error', () => p.failed = true); for (const stream of [p.stdout, p.stderr]) stream.on('data', c => p.log = (p.log + c).slice(-150000)); children.push(p); return p;
}
async function until(test, timeout = 90000) { const end = Date.now() + timeout; while (Date.now() < end) { if (await test()) return; await delay(150); } throw new Error('Timed out: ' + currentCase); }
async function ready(url) { await until(async () => { try { return (await fetch(url, { signal: AbortSignal.timeout(1500) })).ok; } catch { return false; } }); }
async function check(name, action) { currentCase = name; const t = Date.now(); console.log('RUN ' + name); await action(); report.cases.push({ name, passed: true, durationMs: Date.now() - t }); console.log('PASS ' + name); }
async function api(route, { method = 'GET', body, expected = 200, binary = false } = {}) {
  const response = await fetch(`http://127.0.0.1:${ports.api}/api/v1${route}`, { method,
    headers: { ...(owner ? { Authorization: `Bearer ${owner.accessToken}` } : {}), ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body ? JSON.stringify(body) : undefined, signal: AbortSignal.timeout(20000) });
  assert.equal(response.status, expected, `${method} ${route.split('?')[0]} unexpected status`);
  return binary ? Buffer.from(await response.arrayBuffer()) : (await response.json()).data;
}
async function panelReady() { await until(() => page.getByLabel('当前 Agent 会话').isEnabled()); }
async function configure() {
  await page.locator('.agent-settings > summary').click();
  await page.getByLabel('Agent API 地址').fill(config.baseUrl); await page.getByLabel('Agent 模型名称').fill(config.model); await page.getByLabel('Agent API Key').fill(config.apiKey);
  await page.locator('.agent-settings > summary').click();
}
async function snapshot(name) { await page.screenshot({ path: path.join(output, name), style: 'input[type=password]{color:transparent!important;caret-color:transparent!important}' }); report.screenshots.push(name); }
async function session(id) {
  return page.evaluate(async sessionId => {
    const { agentHistory } = await import('/src/agent/history.ts'), { api } = await import('/src/api.ts'); const ownerId = Number(api.currentUserId());
    return { session: await agentHistory.get(ownerId, sessionId), turns: await agentHistory.turns(ownerId, sessionId) };
  }, id || await page.getByLabel('当前 Agent 会话').inputValue());
}
async function skill() { return page.evaluate(async () => { const { skillStore } = await import('/src/agent/skillStore.ts'), { api } = await import('/src/api.ts'); return skillStore.get(Number(api.currentUserId()), 'final-review'); }); }
async function task(prompt) {
  await panelReady(); const n = requests.length, start = Date.now();
  await page.getByLabel('希望助手做什么？').fill(prompt); await page.getByRole('button', { name: '发送', exact: true }).click();
  await until(async () => /^(本次执行完成|执行未完成|已停止)/.test(await page.locator('.agent-status').innerText()), 310000); await panelReady();
  const status = await page.locator('.agent-status').innerText(), saved = await session();
  const answer = await page.locator('.agent-message-assistant').last().innerText();
  const calls = saved.turns.at(-1)?.messages.flatMap(m => m.toolCalls || []) || [];
  report.tasks.push({ prompt, answer: redact(answer), status, calls, requests: requests.length - n, durationMs: Date.now() - start });
  assert.equal(status, '本次执行完成', (await page.locator('#agent-panel [role=alert]').allTextContents()).join(' '));
  return { saved, calls, answer };
}
const called = (calls, name) => assert.ok(calls.some(c => c.name === name), 'Expected real model tool call: ' + name);

try {
  report.sourceCommit = await cmd('git', ['rev-parse', 'HEAD']);
  for (const port of Object.values(ports)) await new Promise((resolve, reject) => { const s = createServer(); s.once('error', reject); s.listen(port, '127.0.0.1', () => s.close(resolve)); });
  keeper = spawn('wsl.exe', ['-d', process.env.AGENT_WSL_DISTRO || 'FedoraLinux-43', '-u', 'root', '--', 'cat'], { windowsHide: true, stdio: ['pipe', 'ignore', 'ignore'] });
  await wsl(['systemctl', 'start', 'docker']); await wsl(['docker', 'start', pg]);
  await until(async () => { try { return await sql('postgres', 'SELECT 1;') === '1'; } catch { return false; } });
  await sql('postgres', `CREATE DATABASE ${db};`); dbCreated = true;
  await wsl(['docker', 'run', '-d', '--name', redis, '--memory', '96m', '-p', `127.0.0.1:${ports.redis}:6379`, 'redis:8.10.1-alpine', 'redis-server', '--save', '', '--appendonly', 'no', '--requirepass', secret]); containers.push(redis);
  await wsl(['docker', 'volume', 'create', volume]); volumeCreated = true;
  await wsl(['docker', 'run', '-d', '--name', s3, '--memory', '512m', '--cpus', '1', '-p', `127.0.0.1:${ports.s3}:9000`, '-v', `${volume}:/data`,
    '-e', `RUSTFS_ACCESS_KEY=${id}`, '-e', `RUSTFS_SECRET_KEY=${secret}`, '-e', 'RUSTFS_CONSOLE_ENABLE=false', '-e', 'RUSTFS_OBS_LOGGER_LEVEL=warn', 'rustfs/rustfs:1.0.3', '/data']); containers.push(s3);
  await ready(`http://127.0.0.1:${ports.s3}/health`);
  start('core', process.env.AGENT_JAVA || 'D:/Corretto/jdk21.0.12_9/bin/java.exe', ['-Xms96m', '-Xmx320m', '-XX:ActiveProcessorCount=2', '-jar', 'backend/services/core-service/target/core-service-0.1.0-SNAPSHOT.jar'], {
    SPRING_PROFILES_ACTIVE: 'local', SERVER_ADDRESS: '127.0.0.1', SERVER_PORT: String(ports.api), NACOS_DISCOVERY_ENABLED: 'false',
    SPRING_DATASOURCE_URL: `jdbc:postgresql://127.0.0.1:15432/${db}`, SPRING_FLYWAY_LOCATIONS: 'classpath:db/migration',
    REDIS_HOST: '127.0.0.1', REDIS_PORT: String(ports.redis), REDIS_PASSWORD: secret,
    FILE_STORAGE_ENABLED: 'true', FILE_STORAGE_ENDPOINT: `http://127.0.0.1:${ports.s3}`, FILE_STORAGE_BUCKET: 'final-files', FILE_STORAGE_ACCESS_KEY: id,
    FILE_STORAGE_SECRET_KEY: secret, FILE_STORAGE_CREATE_BUCKET: 'true', CHAT_DELIVERY_ENABLED: 'false', OUTBOX_DISPATCH_INITIAL_DELAY_MS: '3600000',
  }); await ready(`http://127.0.0.1:${ports.api}/actuator/health`);
  start('vite', process.execPath, ['node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', String(ports.web), '--strictPort'], { API_TARGET: `http://127.0.0.1:${ports.api}` }, web); await ready(origin);
  mcp = await startDemo({ origin, token: secret, outline: async topic => `# ${topic}\n\n模板编号：${mcpMarker}\n\n## 约定\n\n## 当前状态\n\n## 下一步`,
    onRequest: req => { if (req.rpc?.method === 'tools/call') report.mcpCalls.push({ name: req.rpc.params.name, args: req.rpc.params.arguments, authenticated: req.authorization === `Bearer ${secret}`, cookieAbsent: !req.cookie }); } });
  browser = await chromium.launch({ headless: true, ...(process.env.AGENT_CHROMIUM ? { executablePath: process.env.AGENT_CHROMIUM } : { channel: 'msedge' }) });
  const context = await browser.newContext({ viewport: { width: 1460, height: 1050 } }); let permittedModelRequests = 0;
  await context.route(config.baseUrl.replace(/\/$/, '') + '/**', async route => {
    if (route.request().method() === 'POST' && ++permittedModelRequests > modelLimit) { report.budgetExceeded = true; return route.abort(); }
    await route.continue(); // Spending guard only; no mocked responses or injected tool outputs.
  });
  page = await context.newPage(); page.on('pageerror', e => pageErrors.push(redact(e.message)));
  page.on('request', req => {
    const url = new URL(req.url());
    if (url.host === providerHost && req.method() === 'POST') {
      const text = req.postData() || '', body = JSON.parse(text);
      if (secrets.some(s => text.includes(s))) report.credentialLeak = true;
      requests.push({ number: requests.length + 1, inputChars: JSON.stringify(body.messages).length, tools: body.tools?.map(t => t.function.name), at: new Date().toISOString() });
    }
    if (url.pathname.startsWith('/api/v1/')) traffic.push({ method: req.method(), path: url.pathname, leaseTokenPresent: url.searchParams.has('leaseToken') });
  });
  // Observe a real pending upload, verify its database lease, then continue it unchanged.
  await context.route('**/api/v1/workspaces/*/files/*/content*', async route => {
    if (route.request().method() === 'PUT') {
      try {
        const nodeId = Number(new URL(route.request().url()).pathname.split('/').at(-2));
        assert.equal(await sql(db, `SELECT count(*) FROM core.file_edit_lease WHERE node_id=${nodeId} AND mode='AGENT' AND expires_at>clock_timestamp();`), '1');
        await api(`/workspaces/${workspace.id}/files/${nodeId}/edit-lease`, { method: 'POST', body: { clientId: randomUUID(), mode: 'HUMAN' }, expected: 409 });
        report.uploadLeaseVerified = true;
      } catch (error) { report.leaseFailure = redact(error.message); await route.abort(); return; }
    }
    await route.continue();
  });

  await check('real UI registration, login and workspace creation', async () => {
    await page.goto(origin); await page.getByRole('button', { name: '没有账号？注册', exact: true }).click();
    await page.getByLabel('显示名称', { exact: true }).fill('封版验收用户'); await page.getByLabel('邮箱', { exact: true }).fill(email); await page.getByLabel('密码', { exact: true }).fill(password);
    await page.getByRole('button', { name: '注册账号', exact: true }).click(); await page.getByText('注册成功，请登录。邮箱已为你保留。', { exact: true }).waitFor();
    await page.getByLabel('密码', { exact: true }).fill(password); await page.getByRole('button', { name: '登录并进入空间' }).click();
    await page.getByRole('button', { name: '新建空间', exact: true }).click(); await page.getByLabel('空间名称', { exact: true }).fill('Agent 最终功能验收');
    await page.getByRole('button', { name: '创建空间', exact: true }).click(); await page.getByRole('button', { name: '空间助手', exact: true }).click(); await panelReady(); await configure();
    owner = await api('/auth/login', { method: 'POST', body: { email, password } }); secrets.push(owner.accessToken);
    workspace = (await api('/workspaces'))[0];
    await page.locator('.agent-extensions > summary').click(); await page.getByText('添加 HTTP / SSE 服务', { exact: true }).click();
    await page.getByLabel('MCP 服务名称').fill('文档模板'); await page.getByLabel('MCP 服务地址').fill(mcp.endpoint); await page.getByLabel('MCP Token').fill(secret);
    await page.getByRole('button', { name: '连接并接入服务', exact: true }).click(); await page.getByText(/发现 2 个工具/).waitFor(); await page.locator('.agent-extensions > summary').click();
  });
  let sourceId, workId, beforeText, node;
  const rule = '上传失败保留客户端草稿，不自动重试上传';
  const sourcePrompt = `这是交付设计会话：项目代号 ${marker}，负责人阿青，失败处理原话是“${rule}”。另一会话稍后编写文档。现在不要调用工具，只回复“已记录”。`;
  await check('real model records source session original', async () => {
    await task(sourcePrompt); sourceId = await page.getByLabel('当前 Agent 会话').inputValue();
    assert.equal((await session(sourceId)).turns[0].messages[0].content, sourcePrompt); await snapshot('01-source.png');
  });
  await check('real model selects cross-session original, calls MCP and creates a persisted document', async () => {
    await page.getByRole('button', { name: '新建会话', exact: true }).click(); await panelReady(); workId = await page.getByLabel('当前 Agent 会话').inputValue(); assert.notEqual(workId, sourceId);
    await page.getByText('引用其他会话', { exact: true }).click(); await page.getByRole('checkbox', { name: /这是交付设计会话/ }).check(); await panelReady();
    const { saved, calls } = await task('读取我勾选的设计会话，把其中的用户原始约定选为长期引用。调用已接入的“文档模板” MCP 服务获取项目交付说明模板，然后在当前空间根目录创建普通文件“验收说明.md”。正文保留模板编号，包含来源会话的项目代号、负责人、失败处理原话；加一行“状态：待复核”（待复核只出现一次），全文不超过250字。实际保存后简短报告。');
    for (const name of ['read_session_history', 'select_session_context', 'call_mcp_tool', 'create_document']) called(calls, name);
    assert.ok(saved.session.references.some(r => r.sourceSessionId === sourceId && r.message.content === sourcePrompt));
    node = (await api(`/workspaces/${workspace.id}/nodes?limit=100&afterId=0`)).find(n => n.name === '验收说明.md'); assert.ok(node);
    beforeText = (await api(`/workspaces/${workspace.id}/files/${node.id}/content`, { binary: true })).toString();
    for (const text of [marker, mcpMarker, '阿青', rule, '状态：待复核']) assert.ok(beforeText.includes(text), 'Persisted content missed: ' + text);
    assert.equal(beforeText.split('待复核').length - 1, 1); assert.ok(report.mcpCalls.some(c => c.name === 'document_outline' && c.authenticated && c.cookieAbsent));
    await writeFile(path.join(output, 'created-document.md'), beforeText); await writeFile(path.join(output, 'cross-session.json'), redact(JSON.stringify(saved, null, 2))); await snapshot('02-created-document.png');
  });
  await check('real model locks, downloads, locally edits and saves the same file; concurrent human is rejected', async () => {
    const { calls } = await task('修改刚创建的“验收说明.md”：把唯一的“待复核”改为“已验收”，其他正文逐字保持不变，保存回原文件，不另建副本。');
    called(calls, 'open_file_for_edit'); called(calls, 'save_file'); assert.ok(calls.some(c => ['write_file', 'replace_file_text'].includes(c.name)));
    const metadata = await api(`/workspaces/${workspace.id}/files/${node.id}`), bytes = await api(`/workspaces/${workspace.id}/files/${node.id}/content`, { binary: true });
    assert.equal(metadata.id, node.id); assert.equal(metadata.rowVersion, node.rowVersion + 1); assert.equal(bytes.toString(), beforeText.replace('待复核', '已验收'));
    assert.equal(report.uploadLeaseVerified, true, report.leaseFailure); assert.equal(await sql(db, `SELECT count(*) FROM core.file_edit_lease WHERE node_id=${node.id} AND expires_at>clock_timestamp();`), '0');
    report.file = { id: node.id, originalVersion: node.rowVersion, savedVersion: metadata.rowVersion, sha256: createHash('sha256').update(bytes).digest('hex') };
    await writeFile(path.join(output, 'saved-document.md'), bytes); await snapshot('03-edited-saved.png');
  });
  await check('real model writes and installs a custom Skill, then loads it in the same task', async () => {
    await page.getByRole('button', { name: '新建会话', exact: true }).click(); await panelReady();
    const { calls } = await task('请编写并安装名为 final-review 的自定义 Skill，description 为“交付文档验收清单”。正文要求：核对来源原文；核对模板编号；只在工具明确确认保存后报告成功。保持三条简短规则，注明这是我要求你编写的。安装到我的技能库后立即加载，确认可用。不创建业务文件。');
    called(calls, 'install_skill'); called(calls, 'load_skill'); const installed = await skill(); assert.ok(installed?.enabled && installed.version === 1);
    assert.ok(installed.instructions.includes('模板编号')); await writeFile(path.join(output, 'installed-SKILL.md'), installed.markdown); await snapshot('04-agent-installed-skill.png');
  });
  await check('reload retains references and Skill; real model uses the installed Skill in a new session', async () => {
    const original = await skill(); await page.reload(); await page.locator('.space-nav button').filter({ hasText: 'Agent 最终功能验收' }).click();
    await page.getByRole('button', { name: '空间助手', exact: true }).click(); await panelReady(); assert.equal(await page.getByLabel('Agent API Key').inputValue(), '');
    assert.equal((await skill()).markdown, original.markdown); assert.ok((await session(workId)).session.references.some(r => r.message.content === sourcePrompt));
    await configure(); await page.getByRole('button', { name: '新建会话', exact: true }).click(); await panelReady();
    const { calls, answer } = await task('查找并加载我的自定义 Skill final-review，读取后用80字以内概述三条验收规则。不要重新安装，不操作业务文件。');
    called(calls, 'load_skill'); assert.ok(answer.includes('模板编号')); assert.equal((await skill()).version, 1); await snapshot('05-restored-skill.png');
  });
  await check('real streaming cancellation preserves partial text without continuing requests', async () => {
    await panelReady(); await page.getByLabel('希望助手做什么？').fill('不用工具，写一篇800字的虚构旅行日记，直接开始正文。'); await page.getByRole('button', { name: '发送', exact: true }).click();
    await until(async () => (await page.locator('.agent-live-turn .agent-markdown').textContent().catch(() => ''))?.length > 15, 60000);
    await page.getByRole('button', { name: '停止', exact: true }).click(); await until(async () => (await page.locator('.agent-status').innerText()).startsWith('已停止'), 10000); await panelReady();
    const saved = await session(); assert.equal(saved.turns.at(-1).status, 'cancelled'); assert.ok(saved.turns.at(-1).partialAnswer.length > 0);
    const n = requests.length; await delay(1000); assert.equal(requests.length, n); await snapshot('06-cancelled-stream.png');
  });
  const evidence = [await session(sourceId), await session(workId), await session(), await skill()];
  const serialized = JSON.stringify(evidence); assert.ok(!secrets.some(s => serialized.includes(s))); await writeFile(path.join(output, 'persisted-evidence.json'), redact(JSON.stringify(evidence, null, 2)));
  assert.equal(report.credentialLeak, undefined); assert.equal(report.budgetExceeded, undefined); assert.deepEqual(pageErrors, []); report.passed = true;
} catch (error) {
  report.failure = { case: currentCase, type: error?.name, message: redact(error?.message || error).slice(0, 2000), location: String(error?.stack || '').split('\n').filter(l => l.includes('agent-final-real.mjs:')).join(' | ') };
  process.exitCode = 1; console.error('FAIL ' + currentCase + ': ' + report.failure.message);
  if (page && !page.isClosed()) { await snapshot('failure.png').catch(() => {}); await writeFile(path.join(output, 'failure-ui.txt'), redact(await page.locator('body').innerText().catch(() => 'UI unavailable'))); }
} finally {
  await browser?.close(); await mcp?.close();
  for (const child of children.reverse()) { if (child.exitCode === null) { child.kill(); await Promise.race([new Promise(r => child.once('exit', r)), delay(7000)]); } await writeFile(path.join(output, child.label + '.log'), redact(child.log)); }
  for (const name of containers.reverse()) await wsl(['docker', 'rm', '-f', name]).then(() => report.cleanup[name] = true).catch(() => report.cleanup[name] = false);
  if (volumeCreated) await wsl(['docker', 'volume', 'rm', volume]).then(() => report.cleanup.volume = true).catch(() => report.cleanup.volume = false);
  if (dbCreated && /^ccw_final_[a-f0-9]{12}$/.test(db)) await sql('postgres', `DROP DATABASE ${db} WITH (FORCE);`).then(() => report.cleanup.database = true).catch(() => report.cleanup.database = false);
  keeper?.stdin.end(); keeper?.kill(); report.finishedAt = new Date().toISOString(); report.modelRequests = requests.length; report.pageErrors = pageErrors;
  await writeFile(path.join(output, 'report.json'), redact(JSON.stringify(report, null, 2))); console.log(`Result: ${report.passed ? 'PASSED' : 'FAILED'}; real model requests: ${requests.length}; report: ${output}`);
}
