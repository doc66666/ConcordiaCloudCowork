// Two real accounts, production frontend YjsDocument, real Core/Chat/Collab/Codec.
// Run from yjs-codec: node --import tsx scripts/user-journey.mjs
// Deliberately NOT a throughput benchmark. No controlled tickets or mocked Core.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createServer } from 'node:net';
import { createHash, createHmac, generateKeyPairSync, randomBytes, randomUUID } from 'node:crypto';
import { createReadStream } from 'node:fs';
import { mkdir, writeFile, unlink } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import WebSocket from 'ws';
import { YjsDocument } from '../../../../frontend/web/src/realtime/YjsDocument.ts';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../../..');
const id = randomUUID().replaceAll('-', '').slice(0, 12);
const output = path.join(root, 'backend/services/yjs-codec/target', `user-journey-${id}`);
const distro = process.env.JOURNEY_WSL_DISTRO ?? 'FedoraLinux-43';
const java = process.env.JOURNEY_JAVA ?? 'D:/Corretto/jdk21.0.12_9/bin/java.exe';
const pg = process.env.JOURNEY_PG_CONTAINER ?? 'concordia-cloud-cowork-local-postgres-1';
const broker = process.env.JOURNEY_MQ_CONTAINER ?? 'concordia-cloud-cowork-local-mq-broker-1';
const db = Object.fromEntries(['core', 'chat', 'collab'].map(k => [k, `ccw_journey_${id}_${k}`]));
const topic = `ccw-journey-${id}`, group = `ccw-journey-${id}-consumer`, scope = `it-journey-${id}`;
const secret = randomBytes(24).toString('hex'), password = randomBytes(18).toString('base64url');
const redis = `ccw-journey-redis-${id}`, storage = `ccw-journey-s3-${id}`, volume = `ccw-journey-data-${id}`;
const coreJar = 'backend/services/core-service/target/core-service-0.1.0-SNAPSHOT.jar';
const collabJar = 'backend/services/collaboration-service/target/collaboration-service-0.1.0-SNAPSHOT.jar';
const chatExe = 'backend/services/chat-service/target/debug/chat-service.exe';
const pub = path.join(output, 'public.pem'), priv = path.join(output, 'private.pem');
const processes = [], containers = [], databases = [], peers = [];
let keepAlive, collab, chat, volumeCreated = false, topicCreated = false, groupCreated = false, requests = 0;
const report = { runId: id, startedAt: new Date().toISOString(), cases: [],
  scope: 'Two-account functional journey; real HTTP, WS, Yjs, PG, Redis, RocketMQ, S3 and Vite proxy',
  limitations: ['One collaboration instance, not a cluster or load test',
    'Production YjsDocument in Node; in-memory Outbox substitutes browser IndexedDB, no DOM/browser rendering',
    'Nacos disabled; explicit local Feign target. Three isolated databases share one local PostgreSQL server',
    'Shared local RocketMQ broker, isolated disposable topic and consumer group'] };
await mkdir(output, { recursive: true });
async function command(bin, args, input, timeout = 90000) {
  return new Promise((resolve, reject) => {
    const p = spawn(bin, args, { cwd: root, windowsHide: true, stdio: ['pipe','pipe','pipe'] });
    let out = '', err = '';
    const timer = setTimeout(() => { p.kill(); reject(new Error(`${path.basename(bin)} timeout`)); }, timeout);
    p.stdout.on('data', c => out += c); p.stderr.on('data', c => err += c);
    p.on('error', e => { clearTimeout(timer); reject(e); });
    p.on('close', code => { clearTimeout(timer); code === 0 ? resolve(out.trim()) : reject(new Error(`${path.basename(bin)} exit ${code}: ${err.slice(-1000)}`)); });
    p.stdin.end(input);
  });
}
const wsl = (args, input) => command('wsl.exe', ['-d', distro, '-u', 'root', '--', ...args], input);
const sql = (database, query) => wsl(['docker','exec','-i',pg,'psql','-X','-v','ON_ERROR_STOP=1','-U','core_app','-d',database,'-Atq'], query);
const mq = args => wsl(['docker','exec', '-e', 'JAVA_OPT_EXT=-Xms32m -Xmx96m -XX:ActiveProcessorCount=1', broker,
  'sh','mqadmin',...args]);
async function free(port) {
  await new Promise((resolve, reject) => {
    const s = createServer(); s.on('error', () => reject(new Error(`Port ${port} occupied; existing process not stopped`)));
    s.listen(port, '127.0.0.1', () => s.close(resolve));
  });
}
async function until(label, read, predicate = Boolean, timeout = 30000) {
  const end = Date.now() + timeout;
  do { const value = await read(); if (predicate(value)) return value; await delay(200); } while (Date.now() < end);
  throw new Error(`${label} timed out (${timeout}ms)`);
}
async function healthy(url) { try { return (await fetch(url, { signal: AbortSignal.timeout(1500) })).ok; } catch { return false; } }
function start(label, bin, args, env = {}, cwd = root) {
  const p = spawn(bin, args, { cwd, env: { ...process.env, ...env }, windowsHide: true, stdio: ['ignore','pipe','pipe'] });
  p.label = label; p.log = ''; p.on('error', e => p.spawnError = e);
  for (const s of [p.stdout,p.stderr]) s.on('data', c => p.log = (p.log + c).slice(-400000));
  processes.push(p); return p;
}
async function stop(p) {
  if (!p || p.exitCode !== null || p.signalCode !== null || p.spawnError) return;
  const exited = new Promise(r => p.once('exit', r)); p.kill(); await Promise.race([exited,delay(10000)]);
  assert.ok(p.exitCode !== null || p.signalCode !== null, `${p.label} stopped`);
}
async function ready(p, url) {
  await until(`${p.label} startup`, () => {
    if (p.spawnError || p.exitCode !== null || p.signalCode !== null) throw new Error(`${p.label} exited; inspect service log`);
    return healthy(url);
  }, Boolean, 120000);
}
async function startChat() {
  chat = start('chat',path.join(root,chatExe),[],{CHAT_BIND:'127.0.0.1:8092',CORE_BASE_URL:'http://127.0.0.1:8080',CHAT_INTERNAL_TOKEN:secret,
    DATABASE_URL:`postgres://core_app:${process.env.POSTGRES_PASSWORD ?? '123456'}@127.0.0.1:15432/${db.chat}`,RUST_LOG:'chat_service=info'});
  await ready(chat,'http://127.0.0.1:8092/health');
}
function startCollab() {
  collab = start('collab', java, ['-Xms128m','-Xmx320m','-XX:MaxDirectMemorySize=96m','-XX:ActiveProcessorCount=2',
    '-jar',path.join(root, collabJar), '--spring.cloud.openfeign.client.config.core-service.url=http://127.0.0.1:8080'], {
    SPRING_PROFILES_ACTIVE:'local,realtime-dev,content,mq-dev', NACOS_DISCOVERY_ENABLED:'false',
    REDIS_HOST:'127.0.0.1', REDIS_PORT:'16382', REDIS_PASSWORD:secret, INTERNAL_SERVICE_TOKEN:secret,
    COLLAB_HTTP_PORT:'8081', REALTIME_PORT:'8082', REALTIME_ALLOWED_ORIGINS:'http://127.0.0.1:5173',
    COLLAB_INSTANCE_ID:`journey-${id}`, APP_ROCKETMQ_TOPIC:topic, APP_ROCKETMQ_CONSUMER_GROUP:group,
    ROCKETMQ_ENDPOINTS:'127.0.0.1:18081',
    // Long interval isolates the MQ invalidation assertion from periodic permission checks.
    PERMISSION_CHECK_INTERVAL_SECONDS:'3600', DOCUMENT_LOG_SCOPE:scope,
    DOCUMENT_LOG_REDIS_HOST:'127.0.0.1', DOCUMENT_LOG_REDIS_PORT:'16382', DOCUMENT_LOG_REDIS_PASSWORD:secret,
    DOCUMENT_ARCHIVE_JDBC_URL:`jdbc:postgresql://127.0.0.1:15432/${db.collab}?socketTimeout=15`,
    DOCUMENT_ARCHIVE_USER:'core_app', DOCUMENT_ARCHIVE_PASSWORD:process.env.POSTGRES_PASSWORD ?? '123456',
    YJS_CODEC_URL:'http://127.0.0.1:18091', YJS_CODEC_TOKEN:secret,
    DOCUMENT_SNAPSHOT_INTERVAL_MS:'1000', DOCUMENT_LOG_SYNC_WORKER_COUNT:'2', DOCUMENT_LOG_WRITE_WORKER_COUNT:'2',
  });
  return ready(collab, 'http://127.0.0.1:8081/actuator/health');
}
async function api(route, { user, method = 'GET', body, expected = 200, binary = false, cookie } = {}) {
  requests++; const form = body instanceof FormData;
  const response = await fetch('http://127.0.0.1:5173/api/v1' + route, { method,
    headers: { ...(body && !form ? {'Content-Type':'application/json'} : {}),
      ...(user ? { Authorization: `Bearer ${user.accessToken}` } : {}), ...(cookie ? { Cookie:cookie } : {}) },
    body: body ? (form ? body : JSON.stringify(body)) : undefined, signal: AbortSignal.timeout(15000) });
  assert.equal(response.status, expected, `${method} ${route}: ${response.status} ${response.status === expected ? '' : (await response.text()).slice(0,300)}`);
  if (binary && response.ok) return Buffer.from(await response.arrayBuffer());
  const result = await response.json(); if (expected < 300) assert.equal(result.code, 'OK');
  return { data: result.data, cookie: response.headers.getSetCookie().map(c => c.split(';')[0]).join('; ') };
}
const data = async (route, opts) => (await api(route, opts)).data;
const createNode = (u, w, name, type, parentId = null) => data(`/workspaces/${w}/nodes`, { user:u,method:'POST',body:{name,type,parentId},expected:201 });
const messages = (u, c) => data(`/chat/conversations/${c}/messages`, {user:u});
const postMessage = (u, c, text) => data(`/chat/conversations/${c}/messages`, {user:u,method:'POST',body:{text,clientMessageId:randomUUID()}});
// Read-only, independently signed HEAD: a cleared cleanup queue alone is not proof of object removal.
async function objectStatus(key) {
  const hash = value => createHash('sha256').update(value).digest('hex');
  const hmac = (key,value) => createHmac('sha256',key).update(value).digest();
  const url = new URL(`http://127.0.0.1:19001/journey-${id}/${key}`);
  const date = new Date().toISOString().replace(/[:-]|\.\d{3}/g,''), day = date.slice(0,8);
  const signingScope = `${day}/us-east-1/s3/aws4_request`, empty = hash('');
  const signed = 'host;x-amz-content-sha256;x-amz-date';
  const canonical = `HEAD\n${url.pathname}\n\nhost:${url.host}\nx-amz-content-sha256:${empty}\nx-amz-date:${date}\n\n${signed}\n${empty}`;
  const signingKey = hmac(hmac(hmac(hmac('AWS4'+secret,day),'us-east-1'),'s3'),'aws4_request');
  const signature = hmac(signingKey,`AWS4-HMAC-SHA256\n${date}\n${signingScope}\n${hash(canonical)}`).toString('hex');
  return (await fetch(url,{method:'HEAD',signal:AbortSignal.timeout(5000),headers:{
    'x-amz-date':date,'x-amz-content-sha256':empty,
    Authorization:`AWS4-HMAC-SHA256 Credential=journey-${id}/${signingScope}, SignedHeaders=${signed}, Signature=${signature}`,
  }})).status;
}
async function account(label) {
  const email = `${label}-${id}@example.test`;
  await api('/auth/register', {method:'POST',body:{email,password,displayName:label}});
  const r = await api('/auth/login', {method:'POST',body:{email,password}});
  return {...r.data,email,cookie:r.cookie};
}
// Production editor, but no pretend IndexedDB/browser coverage: explicit in-memory adapter.
class MemoryOutbox {
  rows = new Map(); checkpoint = undefined;
  async load() { return [...this.rows.values()]; }
  async put(row) { this.rows.set(row.id, structuredClone(row)); }
  async remove(ids) { ids.forEach(id => this.rows.delete(id)); }
  async saveCheckpoint(row) { this.checkpoint = structuredClone(row); }
  async loadCheckpoint() { return this.checkpoint; }
}
async function newPeer(user, documentId) {
  const p = {user,documentId:String(documentId),store:new MemoryOutbox(),text:'',pending:0,ready:false,participants:[],errors:[],closed:false};
  p.editor = new YjsDocument(p.documentId, String(user.id), p.store);
  p.editor.onChange = (text,pending,ready) => Object.assign(p,{text,pending,ready});
  p.editor.onPresence = (participants,available) => Object.assign(p,{participants,presenceAvailable:available});
  p.editor.onFailure = e => p.errors.push(e.message);
  peers.push(p); await p.editor.initialize(); await connect(p); return p;
}
async function connect(p) {
  // Match the UI's bounded retry budget, only for the explicit transient recovery signal.
  const delays = [1500,4000,10000];
  for (let attempt = 0; ; attempt++) {
    try { return await connectOnce(p); }
    catch (error) {
      if (attempt >= delays.length || !p.errors.length || p.errors.some(e=>e!=='RECOVERY_IN_PROGRESS')) throw error;
      report.recoveryReconnects = (report.recoveryReconnects ?? 0) + 1;
      await disconnect(p); await delay(delays[attempt]);
    }
  }
}
async function connectOnce(p) {
  p.closed = false; p.errors = []; p.controls = []; p.lastArchived = 0;
  const ticket = await data(`/documents/${p.documentId}/ws-tickets`, {user:p.user,method:'POST',expected:201,
    body:{deviceId:randomUUID(),clientInstanceId:p.editor.clientId}});
  const ws = new WebSocket(ticket.webSocketUrl, {origin:'http://127.0.0.1:5173'}); p.ws = ws;
  ws.binaryType = 'arraybuffer'; let incoming = Promise.resolve();
  ws.on('error', e => p.errors.push(e.message));
  ws.on('close', (code) => { if (p.ws === ws) { p.closed = true; p.closeCode = code; p.editor.disconnect(); } });
  ws.on('open', () => {
    p.editor.attach(message => { if (ws.readyState === WebSocket.OPEN) ws.send(message); });
    ws.send(JSON.stringify({v:'0.1',type:'JOIN',requestId:randomUUID(),data:{documentId:p.documentId,
      clientInstanceId:p.editor.clientId,lastSeenServerSeq:'0',schemaVersion:1,recoveryAware:true}}));
  });
  ws.on('message', (value,binary) => {
    incoming = incoming.then(async () => {
      if (binary) { p.editor.receiveBinary(value); return; }
      const m = JSON.parse(value.toString());
      if (m.type === 'ERROR') { p.errors.push(m.data.code); return; }
      if (m.type === 'PROGRESS') p.lastArchived = Number(m.data.archivedSeq);
      if (m.type === 'JOIN_ACCEPTED') { p.accessMode = m.data.accessMode; p.editor.setWriteAllowed(m.data.accessMode !== 'VIEW'); }
      if (!['PROGRESS','PRESENCE_SNAPSHOT','PONG'].includes(m.type)) p.controls.push(m.type);
      await p.editor.receiveControl(m.type,m.data);
    }).catch(e => p.errors.push(e.message));
  });
  await until('real ticket JOIN and snapshot sync', () => {
    assert.deepEqual(p.errors, []); assert.ok(!p.closed, 'connection did not close during JOIN'); return p.ready;
  }, Boolean, 10000);
}
async function disconnect(p) {
  const ws = p.ws;
  if (!ws || ws.readyState === WebSocket.CLOSED) return;
  let timer;
  const closed = new Promise(r => ws.once('close',r)); ws.close();
  try { await Promise.race([closed,new Promise(r => { timer=setTimeout(()=>{ws.terminate();r();},3000); })]); }
  finally { clearTimeout(timer); }
  p.editor.disconnect();
}
async function settle(a,b,parts) {
  await until('both users see identical saved content', () => {
    assert.deepEqual(a.errors, []); assert.deepEqual(b.errors, []);
    return a.text === b.text && parts.every(s => a.text.includes(s)) && a.pending === 0 && b.pending === 0;
  });
}
async function test(name, action) {
  const began = Date.now(); console.log(`RUN ${name}`);
  try { await action(); report.cases.push({name,status:'passed',elapsedMs:Date.now()-began}); console.log(`PASS ${name}`); }
  catch(e) { report.cases.push({name,status:'failed',error:e.message}); throw e; }
}

try {
  report.source = {commit:await command('git',['rev-parse','HEAD']),workingTree:await command('git',['status','--porcelain'])};
  report.artifacts = [];
  for (const file of [coreJar,collabJar,chatExe,'backend/services/yjs-codec/scripts/user-journey.mjs',
    'frontend/web/src/realtime/YjsDocument.ts','frontend/web/src/realtime/binary.ts','frontend/web/src/realtime/presence.ts']) {
    const hash = createHash('sha256'); for await (const bytes of createReadStream(path.join(root,file))) hash.update(bytes);
    report.artifacts.push({file,sha256:hash.digest('hex')});
  }
  for (const port of [5173,8080,8081,8082,8092,16382,18091,19001]) await free(port);
  keepAlive = spawn('wsl.exe',['-d',distro,'-u','root','--','cat'],{windowsHide:true,stdio:['pipe','ignore','ignore']});
  await wsl(['systemctl','start','docker']);
  await until('PostgreSQL ready', async () => { try { return await sql('postgres','SELECT 1;') === '1'; } catch { return false; } });
  for (const database of Object.values(db)) {
    assert.match(database,/^ccw_journey_[a-f0-9]{12}_(core|chat|collab)$/);
    await sql('postgres',`CREATE DATABASE ${database};`); databases.push(database);
  }
  await until('RocketMQ ready', async () => { try { await mq(['clusterList','-n','mq-namesrv:9876']); return true; } catch { return false; } },Boolean,90000);
  await mq(['updateTopic','-n','mq-namesrv:9876','-b','127.0.0.1:10911','-t',topic,'-r','1','-w','1']); topicCreated = true;
  await mq(['updateSubGroup','-n','mq-namesrv:9876','-b','127.0.0.1:10911','-g',group]); groupCreated = true;
  await wsl(['docker','run','-d','--name',redis,'--memory','128m','--cpus','0.5','-p','127.0.0.1:16382:6379','redis:8.10.1-alpine',
    'redis-server','--save','','--appendonly','no','--maxmemory','64mb','--maxmemory-policy','noeviction','--requirepass',secret]); containers.push(redis);
  await wsl(['docker','volume','create',volume]); volumeCreated = true;
  await wsl(['docker','run','-d','--name',storage,'--memory','512m','--cpus','1','-p','127.0.0.1:19001:9000','-v',`${volume}:/data`,
    '-e',`RUSTFS_ACCESS_KEY=journey-${id}`,'-e',`RUSTFS_SECRET_KEY=${secret}`,'-e','RUSTFS_CONSOLE_ENABLE=false',
    '-e','RUSTFS_OBS_LOGGER_LEVEL=warn','rustfs/rustfs:1.0.3','/data']); containers.push(storage);
  await until('S3 ready', () => healthy('http://127.0.0.1:19001/health'),Boolean,60000);
  const keys = generateKeyPairSync('rsa',{modulusLength:2048,privateKeyEncoding:{type:'pkcs8',format:'pem'},publicKeyEncoding:{type:'spki',format:'pem'}});
  await writeFile(priv,keys.privateKey); await writeFile(pub,keys.publicKey);
  const core = start('core',java,['-Xms128m','-Xmx320m','-XX:MaxDirectMemorySize=96m','-XX:ActiveProcessorCount=2','-jar',path.join(root,coreJar)],{
    SPRING_PROFILES_ACTIVE:'local,mq-dev', SERVER_ADDRESS:'127.0.0.1', SERVER_PORT:'8080', NACOS_DISCOVERY_ENABLED:'false',
    APP_REALTIME_ROUTING_MODE:'fixed', INTERNAL_SERVICE_TOKEN:secret, ROCKETMQ_TOPIC:topic, OUTBOX_DISPATCH_INITIAL_DELAY_MS:'1000',
    SPRING_DATASOURCE_URL:`jdbc:postgresql://127.0.0.1:15432/${db.core}`, SPRING_DATASOURCE_USERNAME:'core_app',
    SPRING_DATASOURCE_PASSWORD:process.env.POSTGRES_PASSWORD ?? '123456',SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE:'4',
    SPRING_FLYWAY_LOCATIONS:'classpath:db/migration',REDIS_HOST:'127.0.0.1',REDIS_PORT:'16382',REDIS_PASSWORD:secret,
    JWT_PUBLIC_KEY_LOCATION:`file:${pub.replaceAll('\\','/')}`,JWT_PRIVATE_KEY_LOCATION:`file:${priv.replaceAll('\\','/')}`,
    CHAT_INTERNAL_TOKEN:secret,CHAT_DELIVERY_ENABLED:'true',CHAT_BASE_URL:'http://127.0.0.1:8092',
    FILE_STORAGE_ENABLED:'true',FILE_STORAGE_ENDPOINT:'http://127.0.0.1:19001',FILE_STORAGE_BUCKET:`journey-${id}`,
    FILE_STORAGE_ACCESS_KEY:`journey-${id}`,FILE_STORAGE_SECRET_KEY:secret,FILE_STORAGE_CREATE_BUCKET:'true',FILE_CLEANUP_INTERVAL_MS:'1000',
  });
  await ready(core,'http://127.0.0.1:8080/actuator/health');
  await startChat();
  const codec = start('codec',process.execPath,['--max-old-space-size=192','--import','tsx','src/server.ts'],{CODEC_TOKEN:secret,HOST:'127.0.0.1',PORT:'18091'},path.join(root,'backend/services/yjs-codec'));
  await ready(codec,'http://127.0.0.1:18091/health'); await startCollab();
  const web = start('web',process.execPath,['node_modules/vite/bin/vite.js','--host','127.0.0.1'],{},path.join(root,'frontend/web'));
  await ready(web,'http://127.0.0.1:5173');
  console.log('READY Core + Chat + Collab + Codec + Vite + PG/Redis/MQ/S3');
  let a,b,w,folder,doc,file,fileKey,direct,groupChat,pa,pb;
  const payload = Buffer.from('两人协作的附件\n\0binary\xff','utf8');
  await test('register, login, refresh and workspace creation through Vite',async () => {
    a = await account('Alice'); b = await account('Bob');
    const refreshed = await api('/auth/refresh',{method:'POST',cookie:a.cookie});
    a = {...a,...refreshed.data,cookie:refreshed.cookie};
    assert.equal(await data('/auth/me',{user:a}),String(a.id));
    w = await data('/workspaces',{user:a,method:'POST',body:{name:`两人验收-${id}`},expected:201});
    folder = await createNode(a,w.id,'资料','FOLDER'); doc = await createNode(a,w.id,'共同计划','DOCUMENT',folder.id);
    await api(`/workspaces/${w.id}`,{user:b,expected:404});
  });
  await test('invitation is delivered as a private card, accepted and opens workspace chat',async () => {
    direct = await data('/chat/direct',{user:a,method:'POST',body:{email:b.email}});
    await postMessage(a,direct.id,'请一起完善计划');
    const invitation = await data(`/workspaces/${w.id}/invitations`,{user:a,method:'POST',expected:201,body:{email:b.email,role:'EDITOR',expiresInHours:24}});
    const rows = await until('invitation card',()=>messages(b,direct.id),rows=>rows.some(m=>m.body.data?.invitationId===invitation.id));
    assert.ok(rows.some(m=>m.body.text==='请一起完善计划'));
    await api(`/invitations/${invitation.id}/accept`,{user:b,method:'POST'});
    assert.ok((await data('/workspaces',{user:b})).some(s=>s.id===w.id));
    const members = await data(`/workspaces/${w.id}/members?limit=50&offset=0`,{user:a});
    assert.equal(members.length,2);
    assert.equal(members.find(m=>String(m.userId)===String(b.id)).role,'EDITOR');
    await api(`/workspaces/${w.id}/members/${a.id}`,{user:a,method:'PATCH',body:{role:'VIEWER'},expected:403});
    await api(`/workspaces/${w.id}/members/${a.id}`,{user:b,method:'DELETE',expected:403});
    groupChat = await data(`/chat/workspaces/${w.id}`,{user:b,method:'POST'});
    await postMessage(b,groupChat.id,'已加入，开始编辑');
    assert.ok((await messages(a,groupChat.id)).some(m=>m.body.text==='已加入，开始编辑'));
  });
  await test('two real tickets, concurrent edits converge and PostgreSQL confirms saved',async () => {
    pa = await newPeer(a,doc.id); pb = await newPeer(b,doc.id);
    pa.editor.replaceText('甲的目标\n'); pb.editor.replaceText('乙的建议\n');
    await settle(pa,pb,['甲的目标','乙的建议']);
    assert.ok(pa.lastArchived >= 2 && pb.lastArchived >= 2);
    report.collaboration = {initialText:pa.text,archivedSeq:pa.lastArchived};
  });
  await test('remote selection follows insertion rather than a stale character offset',async () => {
    const initial = pa.text; pb.editor.setSelection(1,3);
    await until('Bob selection visible to Alice',()=>pa.participants.find(p=>p.userId===String(b.id)),p=>p?.start===1&&p.end===3);
    pa.editor.replaceText('前缀'+initial); await settle(pa,pb,['前缀']);
    await until('relative selection shifted',()=>pa.participants.find(p=>p.userId===String(b.id)),p=>p?.start===3&&p.end===5);
  });
  await test('offline draft and online edit merge on reconnect without losing either',async () => {
    await disconnect(pb); pb.editor.replaceText(pb.text+'离线补充\n');
    pa.editor.replaceText(pa.text+'在线补充\n');
    await until('offline update saved locally',()=>pb.store.rows.size,n=>n>0);
    await connect(pb); await settle(pa,pb,['离线补充','在线补充','甲的目标','乙的建议']);
  });
  await test('both users upload/download exact bytes; rename and move preserve content',async () => {
    const form = new FormData(); form.append('file',new Blob([payload]),'附件.txt'); form.append('parentId',String(folder.id));
    file = await data(`/workspaces/${w.id}/files`,{user:b,method:'POST',body:form,expected:201});
    fileKey = await sql(db.core,`SELECT object_key FROM core.file_object WHERE node_id=${file.id};`);
    assert.equal(await objectStatus(fileKey),200);
    assert.deepEqual(await api(`/workspaces/${w.id}/files/${file.id}/content`,{user:a,binary:true}),payload);
    file = await data(`/workspaces/${w.id}/nodes/${file.id}/name`,{user:a,method:'PATCH',body:{name:'确认版.txt',rowVersion:file.rowVersion}});
    file = await data(`/workspaces/${w.id}/nodes/${file.id}/parent`,{user:b,method:'PATCH',body:{targetParentId:null,rowVersion:file.rowVersion}});
    assert.equal(file.parentId,null);
    assert.deepEqual(await api(`/workspaces/${w.id}/files/${file.id}/content`,{user:b,binary:true}),payload);
  });
  await test('fresh clients after restart and loss of disposable Redis document log recover from PostgreSQL',async () => {
    const expected = pa.text; await disconnect(pa); await disconnect(pb);
    await until('snapshot catches durable watermark',()=>sql(db.collab,`SELECT snapshot_seq=archived_seq AND archived_seq>=5 FROM collaboration.document_state WHERE document_id=${doc.id} AND scope='${scope}';`),v=>v==='t');
    await stop(collab);
    // Fault injection ONLY into this test-owned Redis and this exact document's known keys.
    // No wildcard, FLUSHDB or access to the existing development Redis.
    assert.equal(redis,`ccw-journey-redis-${id}`); assert.match(String(doc.id),/^[1-9][0-9]*$/);
    const keys = ['updates','head','dedup','archived','generation','presence:members','presence:expires']
      .map(suffix=>`ccw:collab-log:v1:${scope}:{doc:${doc.id}}:${suffix}`);
    const removed = await wsl(['docker','exec','-e',`REDISCLI_AUTH=${secret}`,redis,'redis-cli','DEL',...keys]);
    assert.ok(Number(removed)>0); report.redisDocumentKeysRemoved = Number(removed);
    await startCollab();
    pa = await newPeer(a,doc.id); pb = await newPeer(b,doc.id);
    assert.equal(pa.text,expected); assert.equal(pb.text,expected);
    report.collaboration.recoveredText = expected;
  });
  await test('real cold-log recovery emits one durable DEGRADED group card visible to both members',async () => {
    const recoveryId = await sql(db.collab,`SELECT recovery_id FROM collaboration.document_recovery WHERE scope='${scope}' AND document_id=${doc.id} AND status='DEGRADED';`);
    assert.match(recoveryId,/^[a-f0-9-]{36}$/);
    const rows=await until('recovery group card',()=>messages(a,groupChat.id),rows=>rows.some(m=>m.body.data?.recoveryId===recoveryId));
    const cards=rows.filter(m=>m.body.data?.recoveryId===recoveryId);
    assert.equal(cards.length,1); assert.equal(cards[0].senderId,'0'); assert.equal(cards[0].body.data.status,'DEGRADED');
    assert.ok((await messages(b,groupChat.id)).some(m=>m.body.data?.recoveryId===recoveryId));
    assert.equal(await sql(db.core,`SELECT status FROM core.chat_delivery WHERE event_id='${recoveryId}';`),'DELIVERED');
    await until('durable handoff marked',()=>sql(db.collab,`SELECT NOT notification_pending AND notification_handed_off_at IS NOT NULL FROM collaboration.document_recovery WHERE recovery_id='${recoveryId}';`),v=>v==='t');
  });
  let failedRecoveryId,failedDoc;
  await test('Chat outage retains FAILED notification and retries successfully after Chat restart',async () => {
    failedDoc=await createNode(a,w.id,'恢复通知故障注入样本','DOCUMENT'); failedRecoveryId=randomUUID();
    await stop(chat);
    // Inject a terminal result ONLY into this invocation's isolated database; not a recovery-algorithm test.
    await sql(db.collab,`INSERT INTO collaboration.document_state(scope,document_id) VALUES('${scope}',${failedDoc.id});
      INSERT INTO collaboration.document_recovery(scope,document_id,base_recovery_id,recovery_id,status,reason,completed_at,notification_pending)
      VALUES('${scope}',${failedDoc.id},'0','${failedRecoveryId}','FAILED','functional-test terminal result injection',now(),true);`);
    await until('Chat delivery failed and retained',()=>sql(db.core,`SELECT status='PENDING' AND attempts>=1 AND last_error IS NOT NULL FROM core.chat_delivery WHERE event_id='${failedRecoveryId}';`),v=>v==='t');
    await until('Core already durably owns notification',()=>sql(db.collab,`SELECT NOT notification_pending FROM collaboration.document_recovery WHERE recovery_id='${failedRecoveryId}';`),v=>v==='t');
    await startChat();
    const rows=await until('Chat retry saved card',()=>messages(a,groupChat.id),rows=>rows.some(m=>m.body.data?.recoveryId===failedRecoveryId),45000);
    assert.equal(rows.filter(m=>m.body.data?.recoveryId===failedRecoveryId).length,1);
    assert.equal(rows.find(m=>m.body.data?.recoveryId===failedRecoveryId).body.data.status,'FAILED');
    report.recoveryNotification={failedRecoveryId,documentId:failedDoc.id};
  });
  await test('expired claims and lost acknowledgements replay without duplicate cards; forged events rejected',async () => {
    await until('original delivered',()=>sql(db.core,`SELECT status FROM core.chat_delivery WHERE event_id='${failedRecoveryId}';`),v=>v==='DELIVERED');
    const before=Number(await sql(db.core,`SELECT attempts FROM core.chat_delivery WHERE event_id='${failedRecoveryId}';`));
    // Simulate both senders dying after the next service committed, before their local acknowledgement.
    await sql(db.core,`UPDATE core.chat_delivery SET status='PROCESSING',claim_token='${randomUUID()}',locked_until=now()-interval '1 second' WHERE event_id='${failedRecoveryId}';`);
    await sql(db.collab,`UPDATE collaboration.document_recovery SET notification_pending=true,notification_claim='${randomUUID()}',notification_locked_until=now()-interval '1 second' WHERE recovery_id='${failedRecoveryId}';`);
    await until('expired Core lease retried',()=>sql(db.core,`SELECT status='DELIVERED' AND attempts>${before} FROM core.chat_delivery WHERE event_id='${failedRecoveryId}';`),v=>v==='t');
    await until('expired Collab lease retried',()=>sql(db.collab,`SELECT NOT notification_pending AND notification_attempts>=2 FROM collaboration.document_recovery WHERE recovery_id='${failedRecoveryId}';`),v=>v==='t');
    assert.equal((await messages(a,groupChat.id)).filter(m=>m.body.data?.recoveryId===failedRecoveryId).length,1);
    assert.equal(await sql(db.chat,`SELECT count(*) FROM chat_event_inbox WHERE event_id='${failedRecoveryId}';`),'1');
    const body=JSON.parse(await sql(db.core,`SELECT payload FROM core.chat_delivery WHERE event_id='${failedRecoveryId}';`));
    const post=async (url,body,headers={})=>fetch(url,{method:'POST',headers:{'Content-Type':'application/json',...headers},body:JSON.stringify(body),signal:AbortSignal.timeout(5000)});
    assert.equal((await post('http://127.0.0.1:8092/internal/v1/events',body)).status,403);
    assert.equal((await post('http://127.0.0.1:8092/internal/v1/events',{...body,status:'DEGRADED'},{'X-Internal-Chat-Token':secret})).status,409);
    const handoff=`http://127.0.0.1:8080/internal/v1/documents/${failedDoc.id}/recovery-notification`;
    assert.equal((await post(handoff,{recoveryId:failedRecoveryId,status:'FAILED'})).status,403);
    assert.equal((await post(handoff,{recoveryId:randomUUID(),status:'PENDING'},{'X-Internal-Service-Token':secret})).status,400);
    assert.equal((await post(handoff,{recoveryId:failedRecoveryId,status:'FAILED'},{'X-Internal-Service-Token':secret})).status,200);
    const seq=await sql(db.chat,`SELECT last_seq FROM chat_conversation WHERE workspace_id=${w.id};`);
    await delay(1200);
    assert.equal(await sql(db.chat,`SELECT last_seq FROM chat_conversation WHERE workspace_id=${w.id};`),seq);
  });
  await test('role downgrade through Outbox/MQ closes old editor and reconnects read-only',async () => {
    const before = Date.now();
    await api(`/workspaces/${w.id}/members/${b.id}`,{user:a,method:'PATCH',body:{role:'VIEWER'}});
    await until('MQ closes Bob old connection',()=>pb.closed,Boolean,15000);
    report.mqRoleInvalidationMs = Date.now()-before;
    assert.equal(pb.closeCode,4403); await connect(pb); assert.equal(pb.accessMode,'VIEW');
    assert.equal((await data(`/workspaces/${w.id}/members?limit=50&offset=0`,{user:b})).find(m=>String(m.userId)===String(b.id)).role,'VIEWER');
    assert.throws(()=>pb.editor.replaceText('forbidden'));
    const form = new FormData(); form.append('file',new Blob(['forbidden']),'denied.txt');
    await api(`/workspaces/${w.id}/files`,{user:b,method:'POST',body:form,expected:403});
    assert.deepEqual(await api(`/workspaces/${w.id}/files/${file.id}/content`,{user:b,binary:true}),payload);
    pa.editor.replaceText(pa.text+'只读成员仍可看更新\n'); await settle(pa,pb,['只读成员仍可看更新']);
  });
  await test('member removal revokes live channel, new tickets, files and group chat only',async () => {
    await api(`/workspaces/${w.id}/members/${b.id}`,{user:a,method:'DELETE'});
    await until('MQ removes Bob',()=>pb.closed,Boolean,15000); assert.equal(pb.closeCode,4403);
    assert.ok(!(await data(`/workspaces/${w.id}/members?limit=50&offset=0`,{user:a})).some(m=>String(m.userId)===String(b.id)));
    await api(`/documents/${doc.id}/ws-tickets`,{user:b,method:'POST',body:{deviceId:randomUUID(),clientInstanceId:randomUUID()},expected:404});
    await api(`/workspaces/${w.id}/files/${file.id}/content`,{user:b,expected:404});
    await api(`/chat/conversations/${groupChat.id}/messages`,{user:b,expected:403});
    assert.ok((await messages(b,direct.id)).length>0); assert.ok(!pa.closed);
  });
  await test('delete live document closes owner and cleans durable content; delete attachment cleans object',async () => {
    await api(`/workspaces/${w.id}/nodes/${doc.id}?rowVersion=${doc.rowVersion}`,{user:a,method:'DELETE'});
    await until('deleted document connection closed',()=>pa.closed);
    await until('durable content cleaned',()=>sql(db.collab,`SELECT deleted AND cleanup_completed FROM collaboration.document_state WHERE document_id=${doc.id} AND scope='${scope}';`),v=>v==='t');
    assert.equal(await sql(db.collab,`SELECT count(*) FROM collaboration.document_update WHERE document_id=${doc.id};`),'0');
    await api(`/workspaces/${w.id}/nodes/${file.id}?rowVersion=${file.rowVersion}`,{user:a,method:'DELETE'});
    await until('attachment cleanup finished',()=>sql(db.core,'SELECT (SELECT count(*) FROM core.file_cleanup)+(SELECT count(*) FROM core.file_object);'),v=>v==='0');
    assert.equal(await objectStatus(fileKey),404);
    await api(`/workspaces/${w.id}/files/${file.id}/content`,{user:a,expected:404});
  });
  await test('logout invalidates bearer and refresh session',async () => {
    await api('/auth/logout',{user:b,method:'POST',cookie:b.cookie});
    await api('/chat/conversations',{user:b,expected:401});
    await api('/auth/refresh',{method:'POST',cookie:b.cookie,expected:401});
  });
  report.status = 'passed';
} catch (e) { report.status = 'failed'; report.error = e.message; console.error(e.message); process.exitCode = 1; }
finally {
  const cleanup = []; const attempt = async action => { try { await action(); } catch(e) { cleanup.push(e.message); } };
  for (const p of peers) { await attempt(()=>disconnect(p)); p.editor.destroy(); }
  for (const p of [...processes].reverse()) await attempt(()=>stop(p));
  for (const [index,p] of processes.entries()) await writeFile(path.join(output,`${index}-${p.label}.log`),p.log.replaceAll(secret,'[REDACTED]').replaceAll(password,'[REDACTED]'));
  for (const name of containers) {
    assert.ok([redis,storage].includes(name)); await attempt(()=>wsl(['docker','rm','-f',name]));
  }
  if (volumeCreated) { assert.equal(volume,`ccw-journey-data-${id}`); await attempt(()=>wsl(['docker','volume','rm',volume])); }
  if (groupCreated) await attempt(()=>mq(['deleteSubGroup','-n','mq-namesrv:9876','-b','127.0.0.1:10911','-g',group]));
  if (topicCreated) await attempt(()=>mq(['deleteTopic','-n','mq-namesrv:9876','-c','ConcordiaLocal','-t',topic]));
  for (const database of databases) {
    assert.match(database,/^ccw_journey_[a-f0-9]{12}_(core|chat|collab)$/);
    await attempt(()=>sql('postgres',`DROP DATABASE ${database} WITH (FORCE);`));
  }
  for (const file of [priv,pub]) await attempt(async()=>{try {await unlink(file);} catch(e) {if(e.code!=='ENOENT')throw e;} });
  keepAlive?.stdin.end(); report.finishedAt = new Date().toISOString(); report.httpRequests = requests; report.cleanupErrors = cleanup;
  if (cleanup.length) {report.status='failed';process.exitCode=1;}
  await writeFile(path.join(output,'summary.json'),JSON.stringify(report,null,2));
  console.log(JSON.stringify({status:report.status,passed:report.cases.filter(c=>c.status==='passed').length,total:report.cases.length,cleanupErrors:cleanup.length,output}));
}
