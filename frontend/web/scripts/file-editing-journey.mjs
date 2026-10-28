// Bounded functional tests, not a load test. Windows + WSL local development stack.
// Build core first. PLAYWRIGHT_MODULE must point to an installed playwright module.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID, randomBytes } from 'node:crypto';
import { mkdir, writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
const require = createRequire(import.meta.url);
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const Excel = require('exceljs');
const { Document, Paragraph, TextRun, Packer } = require('docx');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const id = randomUUID().replaceAll('-', '').slice(0, 12), db = `ccw_edit_${id}`;
const output = path.join(root, 'frontend/web/test-results', db);
const secret = randomBytes(24).toString('hex'), password = 'Edit-test-' + secret.slice(0, 12);
const redis = `${db}-redis`, storage = `${db}-s3`, volume = `${db}-data`;
const children = [], containers = [], report = { id, cases: [], scope: 'Real Core HTTP + PostgreSQL + S3 + isolated Redis + real browser editor; no load test' };
let browser, keeper, dbCreated = false, volumeCreated = false;
await mkdir(output, { recursive: true });
// Vite resolves bare React imports in this generated module (native browser import cannot).
await writeFile(path.join(output, 'editor-host.tsx'), `
import React from 'react';
import { createRoot } from 'react-dom/client';
import Editor from '../../src/file-editing/FileEditor';
import FileBrowser from '../../src/FileBrowser';
import { api } from '../../src/api';
export async function mount({node, workspaceId, email, password, canEdit}) {
  if(window.editEmail!==email){await api.login(email,password);window.editEmail=email;} window.editRoot?.unmount();
  let host=document.getElementById('edit-test');
  if(!host){document.getElementById('root').style.display='none';host=document.createElement('div');host.id='edit-test';host.style.cssText='position:fixed;inset:0;background:white;font:14px sans-serif';document.body.append(host);}
  window.savedFile=null;window.dirtyFile=false;window.editRoot=createRoot(host);
  window.editRoot.render(<Editor key={node.id} node={node} workspaceId={workspaceId} canEdit={canEdit} onDirty={v=>window.dirtyFile=v} onSaved={n=>window.savedFile=n}/>);
}
export async function mountBrowser({workspace,email,password}) {
  await api.login(email,password);window.editRoot?.unmount();
  const host=document.getElementById('edit-test');window.editRoot=createRoot(host);
  window.editRoot.render(<FileBrowser workspace={workspace}/>);
}`);
function cmd(bin, args, input) {
  return new Promise((resolve, reject) => {
    const p = spawn(bin, args, { cwd: root, windowsHide: true, stdio: ['pipe', 'pipe', 'pipe'] });
    let out = '', err = ''; const timer = setTimeout(() => { p.kill(); reject(new Error('Command timeout')); }, 90000);
    p.stdout.on('data', c => out += c); p.stderr.on('data', c => err += c);
    p.on('error', reject); p.on('close', code => { clearTimeout(timer); code === 0 ? resolve(out.trim()) : reject(new Error(err.slice(-1500))); }); p.stdin.end(input);
  });
}
const wsl = (args, input) => cmd('wsl.exe', ['-d', process.env.JOURNEY_WSL_DISTRO || 'FedoraLinux-43', '-u', 'root', '--', ...args], input);
const sql = (name, query) => wsl(['docker', 'exec', '-i', process.env.JOURNEY_PG_CONTAINER || 'concordia-cloud-cowork-local-postgres-1', 'psql', '-X', '-v', 'ON_ERROR_STOP=1', '-U', 'core_app', '-d', name, '-Atq'], query);
function start(label, bin, args, env, cwd = root) {
  const p = spawn(bin, args, { cwd, windowsHide: true, env: { ...process.env, ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
  p.label = label; p.log = ''; p.on('error', e => p.failure = e);
  for (const stream of [p.stdout, p.stderr]) stream.on('data', c => p.log = (p.log + c).slice(-200000)); children.push(p); return p;
}
async function until(read, timeout = 90000) { const end = Date.now() + timeout; while (Date.now() < end) { if (await read()) return; await delay(300); } throw new Error('Timed out'); }
async function ready(url) { await until(async () => { try { return (await fetch(url, { signal: AbortSignal.timeout(1500) })).ok; } catch { return false; } }); }
async function api(route, user, { method = 'GET', body, expected = 200, binary = false } = {}) {
  const form = body instanceof FormData;
  const res = await fetch('http://127.0.0.1:18086/api/v1' + route, { method, headers: { ...(user ? { Authorization: `Bearer ${user.accessToken}` } : {}), ...(body && !form ? { 'Content-Type': 'application/json' } : {}) }, body: body ? form ? body : JSON.stringify(body) : undefined, signal: AbortSignal.timeout(20000) });
  assert.equal(res.status, expected, `${route}: ${res.status === expected ? '' : await res.text()}`);
  return binary ? Buffer.from(await res.arrayBuffer()) : (await res.json()).data;
}
function form(name, bytes) { const f = new FormData(); f.append('file', new Blob([bytes]), name); return f; }
async function replaceFile(base, node, user, bytes, expected = 200) {
  const leasePath = `${base}/${node.id}/edit-lease`;
  const lease = await api(leasePath, user, { method: 'POST', body: { clientId: randomUUID(), mode: 'HUMAN' } });
  try {
    return await api(`${base}/${node.id}/content?rowVersion=${node.rowVersion}&leaseToken=${encodeURIComponent(lease.token)}`, user,
      { method: 'PUT', body: form(node.name, bytes), expected });
  } finally {
    await api(`${leasePath}?token=${encodeURIComponent(lease.token)}`, user, { method: 'DELETE' });
  }
}
async function test(name, run) { await run(); report.cases.push(name); console.log('PASS ' + name); }
try {
  for (const port of [18086, 15173, 16384, 19002]) await new Promise((resolve, reject) => { const s = createServer(); s.on('error', reject); s.listen(port, '127.0.0.1', () => s.close(resolve)); });
  keeper = spawn('wsl.exe', ['-d', process.env.JOURNEY_WSL_DISTRO || 'FedoraLinux-43', '-u', 'root', '--', 'cat'], { windowsHide: true, stdio: ['pipe', 'ignore', 'ignore'] });
  await wsl(['systemctl', 'start', 'docker']);
  await wsl(['docker', 'start', process.env.JOURNEY_PG_CONTAINER || 'concordia-cloud-cowork-local-postgres-1']);
  await until(async () => { try { return await sql('postgres', 'SELECT 1;') === '1'; } catch { return false; } });
  await sql('postgres', `CREATE DATABASE ${db};`); dbCreated = true;
  await wsl(['docker', 'run', '-d', '--name', redis, '--memory', '96m', '-p', '127.0.0.1:16384:6379', 'redis:8.10.1-alpine', 'redis-server', '--save', '', '--appendonly', 'no', '--requirepass', secret]); containers.push(redis);
  await wsl(['docker', 'volume', 'create', volume]); volumeCreated = true;
  await wsl(['docker', 'run', '-d', '--name', storage, '--memory', '512m', '--cpus', '1', '-p', '127.0.0.1:19002:9000', '-v', `${volume}:/data`, '-e', `RUSTFS_ACCESS_KEY=${id}`, '-e', `RUSTFS_SECRET_KEY=${secret}`, '-e', 'RUSTFS_CONSOLE_ENABLE=false', '-e', 'RUSTFS_OBS_LOGGER_LEVEL=warn', 'rustfs/rustfs:1.0.3', '/data']); containers.push(storage);
  await ready('http://127.0.0.1:19002/health');
  start('core', process.env.JOURNEY_JAVA || 'D:/Corretto/jdk21.0.12_9/bin/java.exe', ['-Xms96m', '-Xmx320m', '-XX:ActiveProcessorCount=2', '-jar', 'backend/services/core-service/target/core-service-0.1.0-SNAPSHOT.jar'], {
    SPRING_PROFILES_ACTIVE: 'local', SERVER_ADDRESS: '127.0.0.1', SERVER_PORT: '18086', NACOS_DISCOVERY_ENABLED: 'false',
    SPRING_DATASOURCE_URL: `jdbc:postgresql://127.0.0.1:15432/${db}`, SPRING_FLYWAY_LOCATIONS: 'classpath:db/migration',
    REDIS_HOST: '127.0.0.1', REDIS_PORT: '16384', REDIS_PASSWORD: secret, FILE_STORAGE_ENABLED: 'true',
    FILE_STORAGE_ENDPOINT: 'http://127.0.0.1:19002', FILE_STORAGE_BUCKET: 'edit-tests', FILE_STORAGE_ACCESS_KEY: id, FILE_STORAGE_SECRET_KEY: secret, FILE_STORAGE_CREATE_BUCKET: 'true', FILE_CLEANUP_INTERVAL_MS: '1000',
  });
  await ready('http://127.0.0.1:18086/actuator/health');
  start('vite', process.execPath, ['node_modules/vite/bin/vite.js', '--host', '127.0.0.1', '--port', '15173'], { API_TARGET: 'http://127.0.0.1:18086' }, path.join(root, 'frontend/web'));
  await ready('http://127.0.0.1:15173');
  async function account(name) { const email = `${name}-${id}@example.test`; await api('/auth/register', null, { method: 'POST', body: { email, password, displayName: name } }); return { ...await api('/auth/login', null, { method: 'POST', body: { email, password } }), email }; }
  const owner = await account('Owner'), viewer = await account('Viewer');
  const space = await api('/workspaces', owner, { method: 'POST', expected: 201, body: { name: `文件编辑验收-${id}` } });
  const base = `/workspaces/${space.id}/files`;
  const invitation = await api(`/workspaces/${space.id}/invitations`, owner, { method: 'POST', expected: 201, body: { email: viewer.email, role: 'VIEWER', expiresInHours: 24 } });
  await api(`/invitations/${invitation.id}/accept`, viewer, { method: 'POST' });
  const book = new Excel.Workbook(); book.addWorksheet('数据').addRows([['名称', '数量'], ['原值', 3]]); book.addWorksheet('保留').getCell('A1').value = '第二张表';
  const fixtures = { 'note.txt': Buffer.from('初始文本\r\n'), 'readme.md': Buffer.from('# 初始标题\n'), 'data.csv': Buffer.from('编号,内容\r\n001,原值\r\n'),
    'sheet.xlsx': await book.xlsx.writeBuffer(), 'document.docx': await Packer.toBuffer(new Document({ sections: [{ children: [new Paragraph({ children: [new TextRun({ text: '初始正文', bold: true })] })] }] })) };
  const nodes = {};
  for (const [name, bytes] of Object.entries(fixtures)) nodes[name] = await api(base, owner, { method: 'POST', body: form(name, bytes), expected: 201 });
  await test('real API permissions, version conflict, old object retirement and zero-byte save', async () => {
    const n = nodes['note.txt'];
    // A syntactically valid token must not bypass the ordinary viewer permission check.
    await api(`${base}/${n.id}/content?rowVersion=${n.rowVersion}&leaseToken=${randomUUID()}`, viewer, { method: 'PUT', body: form(n.name, 'forbidden'), expected: 403 });
    const oldKey = await sql(db, `SELECT object_key FROM core.file_object WHERE node_id=${n.id};`);
    const newer = await replaceFile(base, n, owner, '');
    assert.equal(newer.rowVersion, n.rowVersion + 1);
    assert.equal((await api(`${base}/${n.id}/content`, viewer, { binary: true })).length, 0);
    await api(`${base}/${n.id}/content?rowVersion=${n.rowVersion}`, owner, { expected: 409 });
    await replaceFile(base, n, owner, 'stale', 409);
    assert.equal(await sql(db, `SELECT count(*) FROM core.file_cleanup WHERE object_key='${oldKey}' AND NOT claimed;`), '1');
    nodes[n.name] = newer;
  });
  browser = await chromium.launch({ channel: 'msedge', headless: true });
  const page = await browser.newPage({ viewport: { width: 1440, height: 1000 } });
  const errors = []; page.on('pageerror', e => errors.push(e.message));
  await page.goto('http://127.0.0.1:15173');
  await page.locator('.login-form').waitFor();
  await page.evaluate(async ({ email, password }) => { const { api } = await import('/src/api.ts'); await api.login(email, password); }, { email: owner.email, password });
  // Render the production FileEditor + real API client, with a minimal host replacing unrelated navigation.
  async function mount(node, user = owner, canEdit = true) {
    await page.evaluate(async ({ modulePath, ...props }) => { const host = await import(modulePath); await host.mount(props); },
      { modulePath: `/test-results/${db}/editor-host.tsx`, node, workspaceId: space.id, email: user.email, password, canEdit });
    await page.getByRole('button', { name: '下载当前内容', exact: true }).waitFor();
  }
  async function save() { await page.getByRole('button', { name: /^(保存|另存编辑副本)$/ }).click(); await page.waitForFunction(() => window.savedFile !== null && window.dirtyFile === false); return page.evaluate(() => window.savedFile); }
  async function fillEditor(target, text) {
    // Opening a tab does not acquire a HUMAN lease; focus first and await permission.
    await target.click();
    await until(async () => target.evaluate(element => element instanceof HTMLInputElement || element instanceof HTMLTextAreaElement
      ? !element.readOnly && !element.disabled : element.isContentEditable));
    await target.fill(text);
  }
  for (const name of ['note.txt', 'readme.md', 'data.csv', 'sheet.xlsx', 'document.docx']) await test(`browser edit, save, download and reopen: ${name}`, async () => {
    const node = nodes[name]; await mount(node);
    const expected = `已编辑-${name}`;
    if (name.endsWith('txt') || name.endsWith('md')) {
      await fillEditor(page.locator('#edit-test .cm-content'), name.endsWith('md') ? '# ' + expected : expected);
      if (name.endsWith('md')) assert.equal(await page.locator('#edit-test .markdown-preview h1').innerText(), expected);
    } else if (name.endsWith('csv')) await fillEditor(page.getByLabel('Sheet1 B2', { exact: true }), expected);
    else if (name.endsWith('xlsx')) await fillEditor(page.getByLabel('数据 A2', { exact: true }), expected);
    else { await fillEditor(page.getByLabel('文档正文', { exact: true }), expected); await page.getByRole('button', { name: '标题', exact: true }).click(); }
    const saved = await save();
    const bytes = await api(`${base}/${saved.id}/content?rowVersion=${saved.rowVersion}`, owner, { binary: true });
    if (name.endsWith('docx')) {
      const mammoth = require('mammoth'); const parsed = await mammoth.convertToHtml({ buffer: bytes }); assert.match(parsed.value, /<h1>(<strong>)?已编辑-document.docx(<\/strong>)?<\/h1>/);
    } else if (name.endsWith('xlsx')) { const reopened = new Excel.Workbook(); await reopened.xlsx.load(bytes); assert.equal(reopened.worksheets[0].getCell('A2').value, expected); assert.equal(reopened.worksheets[1].getCell('A1').value, '第二张表'); }
    else assert.ok(bytes.toString('utf8').includes(expected));
    if (/docx|xlsx/.test(name)) {
      assert.notEqual(saved.id, node.id); assert.deepEqual(await api(`${base}/${node.id}/content`, owner, { binary: true }), Buffer.from(fixtures[name]));
      // The next save in this editor must replace the copy, not create endless copies.
      if (name.endsWith('docx')) await fillEditor(page.getByLabel('文档正文', { exact: true }), expected + '再次保存');
      else await fillEditor(page.getByLabel('数据 A2', { exact: true }), expected + '再次保存');
      await page.evaluate(() => window.savedFile = null); const second = await save(); assert.equal(second.id, saved.id); assert.equal(second.rowVersion, saved.rowVersion + 1);
    }
    await mount(saved);
    await delay(150); assert.equal(await page.evaluate(() => window.dirtyFile), false, 'loading must not mark content dirty');
    if (name.endsWith('docx')) assert.ok((await page.getByLabel('文档正文', { exact: true }).innerText()).includes(expected));
    else if (name.endsWith('xlsx')) assert.ok((await page.getByLabel('数据 A2', { exact: true }).inputValue()).includes(expected));
    else if (name.endsWith('csv')) assert.equal(await page.getByLabel('Sheet1 B2', { exact: true }).inputValue(), expected);
    else assert.ok((await page.locator('#edit-test .cm-content').innerText()).includes(expected));
    await page.screenshot({ path: path.join(output, name + '.png') });
    nodes[name] = saved;
  });
  await test('production file tree tabs: Office copy switches tab and next save updates same copy', async () => {
    const workspace = await api(`/workspaces/${space.id}`, owner);
    await page.evaluate(async ({ modulePath, ...props }) => { await (await import(modulePath)).mountBrowser(props); }, { modulePath: `/test-results/${db}/editor-host.tsx`, workspace, email: owner.email, password });
    await page.locator('#edit-test .file-name[title="document.docx"]').click();
    await fillEditor(page.getByLabel('文档正文', { exact: true }), '文件树内真实编辑');
    await page.getByRole('button', { name: '另存编辑副本', exact: true }).click();
    const active = page.locator('#edit-test [role="tab"][aria-selected="true"]');
    await until(async () => (await active.innerText()).includes('编辑副本'));
    const firstTab = await active.getAttribute('id');
    await fillEditor(page.getByLabel('文档正文', { exact: true }), '文件树内第二次保存');
    await page.getByRole('button', { name: '保存', exact: true }).click();
    await page.getByText('已保存到空间', { exact: true }).waitFor();
    assert.equal(await active.getAttribute('id'), firstTab);
    assert.equal(await page.getByRole('button', { name: '另存编辑副本', exact: true }).count(), 0);
    await page.screenshot({ path: path.join(output, 'workbench.png') });
  });
  await test('browser conflict retains unsaved draft; viewer cannot edit', async () => {
    const node = nodes['note.txt']; await mount(node);
    await fillEditor(page.locator('#edit-test .cm-content'), '我的未保存内容');
    await replaceFile(base, node, owner, '另一位编辑者');
    await page.getByRole('button', { name: '保存', exact: true }).click();
    await page.getByText(/未覆盖服务器内容/).waitFor();
    assert.equal(await page.locator('#edit-test .cm-content').innerText(), '我的未保存内容');
    assert.equal(await page.evaluate(() => window.dirtyFile), true);
    await mount(node, viewer, false); assert.equal(await page.locator('#edit-test .cm-content').getAttribute('contenteditable'), 'false');
    assert.equal(await page.getByRole('button', { name: '保存', exact: true }).count(), 0);
  });
  assert.deepEqual(errors, []); report.passed = true;
} catch (e) { report.passed = false; report.error = String(e.stack); process.exitCode = 1; console.error(e); }
finally {
  await browser?.close();
  for (const child of children.reverse()) { if (child.exitCode === null) { child.kill(); await Promise.race([new Promise(r => child.once('exit', r)), delay(10000)]); } await writeFile(path.join(output, child.label + '.log'), child.log.replaceAll(secret, '[redacted]')); }
  for (const container of containers.reverse()) await wsl(['docker', 'rm', '-f', container]).catch(e => report.cleanupError = String(e));
  if (volumeCreated) await wsl(['docker', 'volume', 'rm', volume]).catch(e => report.cleanupError = String(e));
  if (dbCreated) await sql('postgres', `DROP DATABASE ${db} WITH (FORCE);`).catch(e => report.cleanupError = String(e));
  keeper?.stdin.end(); keeper?.kill();
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2)); console.log('Report: ' + output);
}
