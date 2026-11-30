// Low-cost real customer journey: full application UI, real Core auth/workspace,
// real configured model, real IndexedDB/history tools. No fixture responses or load test.
// AGENT_TEST_CONFIG points to ignored {baseUrl,model,apiKey}; never archive that file.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID, randomBytes } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const webRoot = path.join(root, 'frontend/web');
const config = JSON.parse(await readFile(process.env.AGENT_TEST_CONFIG || path.join(root, '.secrets/agent-test.json'), 'utf8'));
assert.ok(config.apiKey && config.baseUrl && config.model, 'Missing private model test configuration');
const runId = randomUUID().replaceAll('-', '').slice(0, 12), db = `ccw_memory_${runId}`, redis = `${db}-redis`;
const output = path.join(webRoot, 'test-results', db);
const secret = randomBytes(24).toString('hex'), password = `Memory-test-${secret.slice(0, 16)}`;
const email = `memory-${runId}@example.test`, marker = `BEACON-${runId.slice(0, 6).toUpperCase()}`;
const modelHost = new URL(config.baseUrl).host, modelLimit = 14;
const apiPort = 18089, webPort = 15180, redisPort = 16387, origin = `http://127.0.0.1:${webPort}`;
const children = [], requests = [], responseTasks = [], pageErrors = [], assertions = [];
const report = { runId, startedAt: new Date().toISOString(), scope: 'Full browser UI → real Core/PostgreSQL/Redis + real model → native IndexedDB and cross-session tools. Synthetic user/data only, no load test.',
  provider: { baseUrl: config.baseUrl, model: config.model }, modelRequestLimit: modelLimit, cases: [], requests, assertions,
  failures: [], screenshots: [], cleanup: {}, passed: false };
const sensitive = [config.apiKey, secret, password];
const redact = text => sensitive.reduce((value, item) => value.replaceAll(item, '[redacted]'), String(text)).replace(/Bearer\s+[A-Za-z0-9._-]+/g, 'Bearer [redacted]');
let browser, page, keeper, dbCreated = false, redisCreated = false, currentCase = 'infrastructure';
await mkdir(output, { recursive: true });

function cmd(bin, args, input) {
  return new Promise((resolve, reject) => {
    const child = spawn(bin, args, { cwd: root, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    let out = ''; const timer = setTimeout(() => { child.kill(); reject(new Error('Infrastructure command timed out')); }, 60000);
    child.stdout.on('data', c => out += c); child.stderr.resume();
    child.on('error', () => { clearTimeout(timer); reject(new Error('Infrastructure command could not start')); });
    child.on('close', code => { clearTimeout(timer); code === 0 ? resolve(out.trim()) : reject(new Error('Infrastructure command failed: ' + code)); });
    child.stdin.end(input);
  });
}
const wsl = (args, input) => cmd('wsl.exe', ['-d', process.env.AGENT_WSL_DISTRO || 'FedoraLinux-43', '-u', 'root', '--', ...args], input);
const pg = process.env.AGENT_PG_CONTAINER || 'concordia-cloud-cowork-local-postgres-1';
const sql = (database, query) => wsl(['docker', 'exec', '-i', pg, 'psql', '-X', '-v', 'ON_ERROR_STOP=1', '-U', 'core_app', '-d', database, '-Atq'], query);
function start(label, bin, args, env, cwd = root) {
  const child = spawn(bin, args, { cwd, windowsHide: true, env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
  child.label = label; child.log = ''; child.on('error', () => child.failure = true);
  for (const stream of [child.stdout, child.stderr]) stream.on('data', chunk => child.log = (child.log + chunk).slice(-150000));
  children.push(child); return child;
}
async function until(test, timeout = 60000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) { if (await test()) return; await delay(200); }
  throw new Error('Timed out during ' + currentCase);
}
async function ready(url) { await until(async () => { try { return (await fetch(url, { signal: AbortSignal.timeout(1500) })).ok; } catch { return false; } }); }
async function check(name, action) {
  currentCase = name; const started = Date.now(); console.log('RUN ' + name);
  await action(); report.cases.push({ name, passed: true, durationMs: Date.now() - started }); console.log('PASS ' + name);
}
async function snapshot(name) {
  // Playwright also masks hidden locators. Only mask a visible credential field,
  // otherwise its stale box can cover unrelated controls in a closed <details>.
  await page.screenshot({ path: path.join(output, name), fullPage: false,
    mask: [page.locator('input[aria-label="Agent API Key"]:visible')], maskColor: '#dce5d7' });
  report.screenshots.push(name);
}
async function panelReady() {
  await until(async () => page.getByLabel('当前 Agent 会话').isEnabled());
}
async function configure() {
  const settings = page.locator('.agent-settings');
  if (!(await settings.getAttribute('open'))) { if (!(await page.getByLabel('Agent API Key').isVisible())) await settings.locator(':scope > summary').click(); }
  await page.getByLabel('Agent API 地址').fill(config.baseUrl);
  await page.getByLabel('Agent 模型名称').fill(config.model);
  await page.getByLabel('Agent API Key').fill(config.apiKey);
  if (await page.getByLabel('Agent API Key').isVisible()) await settings.locator(':scope > summary').click();
}
async function task(text) {
  await panelReady();
  await page.getByLabel('希望助手做什么？').fill(text);
  const start = Date.now(), before = requests.length;
  await page.getByRole('button', { name: '发送', exact: true }).click();
  await until(async () => ['本次执行完成', '执行未完成', '已停止，保留已收到的内容'].includes(await page.locator('.agent-status').innerText()), 135000);
  const status = await page.locator('.agent-status').innerText();
  if (status !== '本次执行完成') {
    const alert = await page.locator('#agent-panel [role="alert"]').allTextContents();
    throw new Error('Agent task did not complete: ' + status + ' ' + alert.join(' '));
  }
  await panelReady();
  const answer = await page.locator('.agent-message-assistant').last().innerText();
  report.cases.push({ name: 'model task', prompt: text, answer: redact(answer), requests: requests.length - before, durationMs: Date.now() - start });
  return answer;
}
async function currentSession() { return page.getByLabel('当前 Agent 会话').inputValue(); }
async function persisted(id) {
  // Read-only evidence collection. Setup and all agent actions use the normal UI.
  return page.evaluate(async sessionId => {
    const { agentHistory } = await import('/src/agent/history.ts');
    const { api } = await import('/src/api.ts');
    const owner = Number(api.currentUserId());
    return { session: await agentHistory.get(owner, sessionId), turns: await agentHistory.turns(owner, sessionId) };
  }, id);
}

try {
  report.sourceCommit = await cmd('git', ['rev-parse', 'HEAD']);
  const net = await import('node:net');
  for (const port of [apiPort, webPort, redisPort]) await new Promise((resolve, reject) => {
    const server = net.createServer(); server.on('error', reject); server.listen(port, '127.0.0.1', () => server.close(resolve));
  });
  keeper = spawn('wsl.exe', ['-d', process.env.AGENT_WSL_DISTRO || 'FedoraLinux-43', '-u', 'root', '--', 'cat'], { windowsHide: true, stdio: ['pipe', 'ignore', 'ignore'] });
  await wsl(['systemctl', 'start', 'docker']); await wsl(['docker', 'start', pg]);
  await sql('postgres', `CREATE DATABASE ${db};`); dbCreated = true;
  await wsl(['docker', 'run', '-d', '--name', redis, '--memory', '96m', '-p', `127.0.0.1:${redisPort}:6379`, 'redis:8.10.1-alpine',
    'redis-server', '--save', '', '--appendonly', 'no', '--requirepass', secret]); redisCreated = true;
  start('core', process.env.AGENT_JAVA || 'D:/Corretto/jdk21.0.12_9/bin/java.exe', ['-Xms96m', '-Xmx320m', '-XX:ActiveProcessorCount=2', '-jar',
    'backend/services/core-service/target/core-service-0.1.0-SNAPSHOT.jar'], {
    SPRING_PROFILES_ACTIVE: 'local', SERVER_ADDRESS: '127.0.0.1', SERVER_PORT: String(apiPort), NACOS_DISCOVERY_ENABLED: 'false',
    SPRING_DATASOURCE_URL: `jdbc:postgresql://127.0.0.1:15432/${db}`, SPRING_FLYWAY_LOCATIONS: 'classpath:db/migration',
    REDIS_HOST: '127.0.0.1', REDIS_PORT: String(redisPort), REDIS_PASSWORD: secret,
    FILE_STORAGE_ENABLED: 'false', CHAT_DELIVERY_ENABLED: 'false', OUTBOX_DISPATCH_INITIAL_DELAY_MS: '3600000',
  });
  await ready(`http://127.0.0.1:${apiPort}/actuator/health`);
  start('vite', process.execPath, ['node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', String(webPort), '--strictPort'],
    { API_TARGET: `http://127.0.0.1:${apiPort}` }, webRoot);
  await ready(origin);
  browser = await chromium.launch({ headless: true, ...(process.env.AGENT_CHROMIUM ? { executablePath: process.env.AGENT_CHROMIUM } : { channel: 'msedge' }) });
  const browserContext = await browser.newContext({ viewport: { width: 1460, height: 1050 } });
  // Only a spending guard: real requests are continued unchanged, never fulfilled by fixtures.
  await browserContext.route(config.baseUrl.replace(/\/$/, '') + '/**', async route => {
    if (route.request().method() === 'POST' && requests.length > modelLimit) { report.budgetExceeded = true; await route.abort(); }
    else await route.continue();
  });
  page = await browserContext.newPage();
  const requestMap = new Map();
  page.on('pageerror', error => pageErrors.push(redact(error.message)));
  page.on('request', req => {
    if (new URL(req.url()).host !== modelHost || req.method() !== 'POST') return;
    const body = JSON.parse(req.postData() || '{}');
    const item = { number: requests.length + 1, startedAt: new Date().toISOString(), inputChars: JSON.stringify(body.messages).length,
      kind: body.messages?.[0]?.content?.startsWith('你是会话上下文整理器') ? 'compaction' : 'agent',
      tools: (body.tools || []).map(t => t.function.name), status: null };
    requests.push(item); requestMap.set(req, item);
    assert.ok(!req.postData().includes(config.apiKey), 'Provider key leaked into model body');
    assert.ok(!/eyJ[A-Za-z0-9_-]{20,}\./.test(req.postData()), 'JWT leaked into model body');
  });
  page.on('response', res => {
    const item = requestMap.get(res.request()); if (!item) return;
    item.status = res.status();
    responseTasks.push((async () => {
      const content = await res.text();
      item.responseChars = content.length;
      for (const line of content.split('\n').filter(line => line.startsWith('data: ') && line !== 'data: [DONE]')) {
        try { const chunk = JSON.parse(line.slice(6)); if (chunk.usage) item.usage = chunk.usage; } catch { /* not a usage frame */ }
      }
    })().catch(() => { item.responseBodyUnavailable = true; }));
  });

  await check('real UI registration, login and workspace creation', async () => {
    await page.goto(origin);
    await page.getByRole('button', { name: '没有账号？注册', exact: true }).click();
    await page.getByLabel('显示名称', { exact: true }).fill('记忆验收用户');
    await page.getByLabel('邮箱', { exact: true }).fill(email);
    await page.getByLabel('密码', { exact: true }).fill(password);
    await page.getByRole('button', { name: '注册账号', exact: true }).click();
    await page.getByText('注册成功，请登录。邮箱已为你保留。', { exact: true }).waitFor();
    await page.getByLabel('密码', { exact: true }).fill(password);
    await page.getByRole('button', { name: '登录并进入空间' }).click();
    await page.getByRole('button', { name: '新建空间', exact: true }).click();
    await page.getByLabel('空间名称', { exact: true }).fill('跨会话记忆真实验收');
    await page.getByRole('button', { name: '创建空间', exact: true }).click();
    await page.locator('.space-nav button').filter({ hasText: '跨会话记忆真实验收' }).waitFor();
    await page.getByRole('button', { name: '空间助手', exact: true }).click();
    await panelReady(); await configure();
  });

  let sourceId, targetId, ruleMessage;
  const sourcePrompt = `交付设计讨论：项目代号是 ${marker}。我们约定“上传失败必须保留客户端草稿，未经用户确认不得自动重试上传”；验收负责人叫阿青，单个文件上限为7 MiB。请记住这些约定，后续会交给另一个会话写交付清单。现在不要操作文件或调用工具，只回复“已记录设计约定”。`;
  await check('source session stores a relevant user original and a separate irrelevant discussion', async () => {
    await task(sourcePrompt); sourceId = await currentSession();
    await task('顺便记录一条与交付项目完全无关的临时午餐讨论：周五午餐想吃披萨，备注口令是 PIZZA-NOISE-482。这不是项目需求。现在不执行工具，只回复“已记录午餐讨论”。');
    const source = await persisted(sourceId);
    assert.equal(source.turns.length, 2); ruleMessage = source.turns[0].messages[0];
    assert.equal(ruleMessage.content, sourcePrompt);
    await writeFile(path.join(output, 'source-history.json'), redact(JSON.stringify(source, null, 2)));
    await snapshot('01-source-session.png');
  });
  await check('second session autonomously reads and selects relevant original history with provenance', async () => {
    await page.getByRole('button', { name: '新建会话', exact: true }).click();
    await until(async () => (await currentSession()) !== sourceId); await panelReady(); targetId = await currentSession();
    await page.locator('.agent-sessions').getByText('引用其他会话', { exact: true }).click();
    await page.getByRole('checkbox', { name: /交付设计讨论/ }).check();
    const answer = await task('请查阅我勾选的设计讨论会话，把与交付有关的用户原始约定选入本会话的长期引用，然后写一份简短交付清单。必须包含项目代号、负责人、文件上限和失败处理原话。忽略午餐闲聊，不要把那条消息选作引用。不要创建或修改任何业务文件，回复不超过180字。');
    const target = await persisted(targetId);
    const calls = target.turns.flatMap(t => t.messages.flatMap(m => m.toolCalls || []));
    assert.ok(calls.some(c => c.name === 'read_session_history'), 'Model did not read source history');
    assert.ok(calls.some(c => c.name === 'select_session_context'), 'Model did not select durable context');
    assert.ok(target.session.references.some(ref => ref.sourceSessionId === sourceId && ref.message.id === ruleMessage.id && ref.message.content === sourcePrompt), 'Missing exact original user reference');
    assert.ok(target.session.references.every(ref => !ref.message.content.includes('PIZZA-NOISE-482')), 'Unrelated lunch was selected');
    assert.ok(answer.includes(marker) && answer.includes('阿青') && /7\s*MiB/i.test(answer), 'Answer missed facts only available in the other session');
    assert.ok(answer.includes('未经用户确认不得自动重试上传'), 'Answer missed the original failure rule');
    assert.ok(!answer.includes('PIZZA-NOISE-482'), 'Noise leaked into delivery checklist');
    assertions.push('Source user message ID and full original are byte-for-byte preserved; noise message not selected.');
    await writeFile(path.join(output, 'selected-history.json'), redact(JSON.stringify(target, null, 2)));
    await page.locator('.agent-sessions').getByText(/会话资料 ·/).click();
    await page.locator('.agent-history-details details').filter({ has: page.getByText(/引用原因：/) }).first().locator('summary').click();
    await snapshot('02-source-reference.png');
    await page.locator('.agent-answer').scrollIntoViewIfNeeded(); await snapshot('03-cross-session-answer.png');
  });
  await check('refresh and login restoration retain references and allow a real follow-up without re-reading the source', async () => {
    await page.reload();
    await page.locator('.space-nav button').filter({ hasText: '跨会话记忆真实验收' }).click();
    await page.getByRole('button', { name: '空间助手', exact: true }).click();
    await panelReady();
    assert.equal(await page.getByLabel('Agent API Key').inputValue(), '');
    await page.getByLabel('当前 Agent 会话').selectOption(targetId); await panelReady(); await configure();
    const before = (await persisted(targetId)).turns.length;
    const answer = await task('沿用本会话已经保留的原文引用即可，不必重新读取来源，不要调用工具。请再次写出项目代号、负责人，以及那句禁止自动重试的原始规则。不要补充其他内容，100字以内。');
    const target = await persisted(targetId);
    assert.equal(target.turns.length, before + 1);
    assert.ok(!target.turns.at(-1).messages.some(m => m.toolCalls?.length), 'Follow-up unexpectedly re-read source');
    assert.ok(answer.includes(marker) && answer.includes('阿青') && answer.includes('未经用户确认不得自动重试上传'));
    assert.ok(target.session.references.some(ref => ref.message.id === ruleMessage.id && ref.message.content === sourcePrompt));
    await snapshot('04-restored-follow-up.png');
  });
  await check('real model compaction retains useful attributed memory and continues the task', async () => {
    await page.locator('.agent-sessions').getByText(/会话资料 ·/).click();
    await page.getByRole('checkbox', { name: '下次执行前整理历史与引用' }).check();
    const before = requests.length;
    const answer = await task('继续处理同一个交付项目：我仍然需要失败处理约定的逐字原文作为验收依据。请保留必要引用，简短说明项目代号、负责人、文件上限，并逐字引用失败处理规则。不要引用午餐话题，不要调用业务工具，180字以内。');
    const target = await persisted(targetId);
    assert.ok(requests.slice(before).some(r => r.kind === 'compaction'), 'Compression did not call the real model');
    assert.ok(target.session.summary && target.session.summarizedThrough, 'Compression did not persist a valid summary');
    const reference = target.session.references.find(ref => ref.message.id === ruleMessage.id);
    assert.ok(reference && reference.mode !== 'dropped', 'Essential original was dropped');
    assert.equal(reference.message.content, sourcePrompt);
    assert.ok(answer.includes(marker) && answer.includes('未经用户确认不得自动重试上传'));
    report.compactionReferenceMode = reference.mode;
    await writeFile(path.join(output, 'after-compaction.json'), redact(JSON.stringify(target, null, 2)));
    await page.locator('.agent-answer').scrollIntoViewIfNeeded(); await snapshot('05-after-compaction-answer.png');
    await page.locator('.agent-sessions').scrollIntoViewIfNeeded();
    const details = page.locator('.agent-sessions > details').filter({ has: page.getByText(/会话资料 ·/) });
    if (!(await details.evaluate(el => el.open))) await details.locator('summary').first().click();
    await snapshot('06-retention-status.png');
  });
  await check('stored data excludes provider key and access token; no browser errors', async () => {
    const saved = JSON.stringify([await persisted(sourceId), await persisted(targetId)]);
    assert.ok(!saved.includes(config.apiKey) && !/eyJ[A-Za-z0-9_-]{20,}\./.test(saved));
    assert.equal(report.budgetExceeded, undefined); assert.ok(requests.length <= modelLimit);
    assert.deepEqual(pageErrors, []);
  });
  report.passed = true;
} catch (error) {
  report.failures.push({ case: currentCase, type: error?.name || 'Error', message: redact(String(error?.message || error)).slice(0, 1600) });
  process.exitCode = 1; console.error('FAIL ' + currentCase + ': ' + redact(String(error?.message || error)).slice(0, 400));
  if (page && !page.isClosed()) {
    await snapshot('failure.png').catch(() => {});
    await writeFile(path.join(output, 'failure-ui.txt'), redact(await page.locator('body').innerText().catch(() => 'UI unavailable'))).catch(() => {});
  }
} finally {
  await Promise.allSettled(responseTasks);
  await browser?.close();
  for (const child of children.reverse()) {
    if (child.exitCode === null) { child.kill(); await Promise.race([new Promise(resolve => child.once('exit', resolve)), delay(7000)]); }
    await writeFile(path.join(output, child.label + '.log'), redact(child.log));
  }
  // Only delete resources uniquely created by this test run, never shared data.
  if (redisCreated) await wsl(['docker', 'rm', '-f', redis]).then(() => report.cleanup.redis = true).catch(() => report.cleanup.redis = false);
  if (dbCreated && /^ccw_memory_[a-f0-9]{12}$/.test(db)) await sql('postgres', `DROP DATABASE ${db} WITH (FORCE);`).then(() => report.cleanup.database = true).catch(() => report.cleanup.database = false);
  keeper?.stdin.end(); keeper?.kill();
  report.finishedAt = new Date().toISOString(); report.pageErrors = pageErrors;
  report.requestCount = requests.length;
  report.usage = requests.every(r => r.usage) ? { promptTokens: requests.reduce((n, r) => n + (r.usage.prompt_tokens || 0), 0),
    completionTokens: requests.reduce((n, r) => n + (r.usage.completion_tokens || 0), 0), totalTokens: requests.reduce((n, r) => n + (r.usage.total_tokens || 0), 0) } : null;
  await writeFile(path.join(output, 'report.json'), redact(JSON.stringify(report, null, 2)));
  console.log('Report: ' + output); console.log('Real model requests: ' + requests.length);
}
