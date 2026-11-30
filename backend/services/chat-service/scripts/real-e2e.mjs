// Bounded Windows + WSL functional acceptance. No browser, no load generation.
// Creates ONLY fresh ccw_chat_e2e_<random> databases and a disposable Redis container.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createServer } from 'node:net';
import { createHash, generateKeyPairSync, randomUUID, randomBytes, sign } from 'node:crypto';
import { createReadStream } from 'node:fs';
import { mkdir, readFile, writeFile, unlink } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../../..');
const runId = randomUUID().replaceAll('-', '').slice(0, 12);
const output = path.join(root, 'backend/services/chat-service/target', `real-e2e-${runId}`);
const distro = process.env.CHAT_TEST_WSL_DISTRO ?? 'FedoraLinux-43';
const pg = process.env.CHAT_TEST_PG_CONTAINER ?? 'concordia-cloud-cowork-local-postgres-1';
const dbCore = `ccw_chat_e2e_${runId}_core`, dbChat = `ccw_chat_e2e_${runId}_chat`;
const redisName = `ccw-chat-e2e-${runId}`;
const java = process.env.CHAT_TEST_JAVA ?? 'D:/Corretto/jdk21.0.12_9/bin/java.exe';
const coreUrl = 'http://127.0.0.1:8080', chatUrl = 'http://127.0.0.1:8092';
const token = randomBytes(32).toString('hex'), redisPassword = randomBytes(20).toString('hex');
const password = randomBytes(18).toString('base64url');
const results = [], processes = new Set(), createdDatabases = [];
let core, chat, keepAlive, redisCreated = false;
let requests = 0;
const report = { runId, startedAt: new Date().toISOString(), scope:'real-core-rust-postgres-redis; no browser or load test', cases:results };
const privatePath = path.join(output,'jwt-private.pem'), publicPath = path.join(output,'jwt-public.pem');
const coreArtifact = 'backend/services/core-service/target/core-service-0.1.0-SNAPSHOT.jar';
const chatArtifact = 'backend/services/chat-service/target/debug/chat-service.exe';

await mkdir(output, {recursive:true});
function check(condition, message) { assert.ok(condition, message); }
async function command(bin, args, input, options = {}) {
  return await new Promise((resolve,reject) => {
    const p = spawn(bin,args,{cwd:root,windowsHide:true,stdio:['pipe','pipe','pipe'],...options});
    let out='', err='';
    const deadline = setTimeout(() => { p.kill(); reject(new Error(`Command timed out: ${path.basename(bin)}`)); }, 60000);
    p.stdout.on('data', data => { out += data; }); p.stderr.on('data',data => { err += data; });
    p.on('error', error => { clearTimeout(deadline); reject(error); });
    p.on('close', code => { clearTimeout(deadline); code === 0 ? resolve(out.trim()) : reject(new Error(`${path.basename(bin)} exit ${code}: ${err.slice(-1200)}`)); });
    p.stdin.end(input);
  });
}
const wsl = (args,input) => command('wsl.exe',['-d',distro,'-u','root','--',...args],input);
const sql = (database, query) => wsl(['docker','exec','-i',pg,'psql','-X','-v','ON_ERROR_STOP=1','-U','core_app','-d',database,'-Atq'],query);
async function sha256(file) {
  const hash=createHash('sha256');
  for await (const chunk of createReadStream(file)) hash.update(chunk);
  return hash.digest('hex');
}
function start(label, bin, args, env) {
  const p = spawn(bin,args,{cwd:root,env:{...process.env,...env},windowsHide:true,stdio:['ignore','pipe','pipe']});
  p.label=label; p.log=''; p.spawnError=null;
  p.on('error',e=>{ p.spawnError=e; });
  for (const stream of [p.stdout,p.stderr]) stream.on('data',chunk => { p.log=(p.log+chunk).slice(-150000); });
  processes.add(p); return p;
}
async function stop(p) {
  if (!p || p.exitCode !== null || p.signalCode !== null || p.spawnError) return;
  const exit = new Promise(resolve => p.once('exit',resolve));
  p.kill(); await Promise.race([exit,delay(10000)]);
  if (p.exitCode === null && p.signalCode === null) throw new Error(`${p.label} did not stop`);
}
async function ready(p,url) {
  for (let i=0;i<90;i++) {
    if (p.spawnError || p.exitCode !== null || p.signalCode !== null) throw new Error(`${p.label} failed to start; inspect local log`);
    try { const r=await fetch(url,{signal:AbortSignal.timeout(1000)}); if(r.ok) return; } catch {}
    await delay(1000);
  }
  throw new Error(`${p.label} health timeout; inspect local log`);
}
async function free(port) {
  await new Promise((resolve,reject) => {
    const socket=createServer(); socket.once('error',()=>reject(new Error(`Port ${port} is occupied; no existing process was stopped`)));
    socket.listen(port,'127.0.0.1',()=>socket.close(resolve));
  });
}
async function http(base, route, {user,method='GET',body,expected=200,headers={}}={}) {
  requests++;
  const r = await fetch(base+route,{method,headers:{...(body ? {'Content-Type':'application/json'}:{}),...(user ? {Authorization:`Bearer ${user.accessToken}`} : {}),...headers},body:body ? JSON.stringify(body):undefined,signal:AbortSignal.timeout(10000)});
  let json; try { json=await r.json(); } catch { throw new Error(`${method} ${route} returned non-JSON (${r.status})`); }
  assert.equal(r.status,expected,`${method} ${route}: HTTP ${r.status}, business code ${json.code}`);
  if (expected < 300) assert.equal(json.code,'OK',`${method} ${route} envelope`);
  return {data:json.data,code:json.code,headers:r.headers};
}
const coreApi=(route,opts)=>http(coreUrl,'/api/v1'+route,opts);
const chatApi=(route,opts)=>http(chatUrl,'/api/v1/chat'+route,opts);
async function test(name, action) {
  const start=Date.now(); console.log(`RUN ${name}`);
  try { await action(); results.push({name,status:'passed',elapsedMs:Date.now()-start}); console.log(`PASS ${name}`); }
  catch (e) { results.push({name,status:'failed',error:e.message}); throw e; }
}
async function until(label, read, predicate, timeout=20000) {
  const end=Date.now()+timeout;
  do { const v=await read(); if (predicate(v)) return v; await delay(500); } while(Date.now()<end);
  throw new Error(`${label} not satisfied within ${timeout}ms`);
}
async function startChat() {
  chat=start('chat',path.join(root,chatArtifact),[],{
    CHAT_BIND:'127.0.0.1:8092', CORE_BASE_URL:coreUrl, CHAT_INTERNAL_TOKEN:token,
    DATABASE_URL:`postgres://core_app:${process.env.POSTGRES_PASSWORD ?? '123456'}@127.0.0.1:15432/${dbChat}`,
    RUST_LOG:'chat_service=info',
  });
  await ready(chat,chatUrl+'/health');
}
async function createAccount(label) {
  const email=`${label}-${runId}@example.test`;
  await coreApi('/auth/register',{method:'POST',body:{email,password,displayName:label}});
  const login=await coreApi('/auth/login',{method:'POST',body:{email,password}});
  return {...login.data,email,cookie:login.headers.getSetCookie().map(c=>c.split(';')[0]).join('; ')};
}
const invite=(owner,space,email)=>coreApi(`/workspaces/${space.id}/invitations`,{user:owner,method:'POST',expected:201,body:{email,role:'EDITOR',expiresInHours:24}}).then(r=>r.data);
const createSpace=(user,name)=>coreApi('/workspaces',{user,method:'POST',expected:201,body:{name:`e2e-${runId}-${name}`}}).then(r=>r.data);
const postText=(user,id,text,clientMessageId=randomUUID(),expected=200)=>chatApi(`/conversations/${id}/messages`,{user,method:'POST',body:{text,clientMessageId},expected}).then(r=>r.data);
const history=(user,id,query='')=>chatApi(`/conversations/${id}/messages${query}`,{user}).then(r=>r.data);
async function waitCard(user,id,invitationId) {
  return await until('invitation card',()=>history(user,id), rows=>rows.some(m=>m.body.data?.invitationId===invitationId));
}
const cardCount=(invitationId)=>sql(dbChat,`SELECT count(*) FROM chat_message WHERE body->'data'->>'invitationId'='${invitationId}';`);

try {
  report.source={commit:await command('git',['rev-parse','HEAD']),workingTree:await command('git',['status','--porcelain'])};
  report.artifacts=[];
  for(const file of [coreArtifact,chatArtifact]) report.artifacts.push({file,sha256:await sha256(path.join(root,file))});
  report.environment={platform:process.platform,arch:process.arch,node:process.version,wslDistro:distro,
    coreHeapMiB:320,coreDirectMemoryMiB:96,redisContainerMiB:96,corePort:8080,chatPort:8092,redisPort:16381,
    nacosEnabled:false,rocketMqEnabled:false};
  report.skipped=process.env.APIFOX_CLI_ENTRY ? [] : ['Apifox cases: APIFOX_CLI_ENTRY not set'];
  await free(8080); await free(8092); await free(16381);
  // Keeping stdin open prevents WSL idling out halfway through a Windows-side test.
  keepAlive=spawn('wsl.exe',['-d',distro,'-u','root','--','cat'],{windowsHide:true,stdio:['pipe','ignore','ignore']});
  for (const name of [dbCore,dbChat]) {
    assert.match(name,/^ccw_chat_e2e_[a-f0-9]{12}_(core|chat)$/);
    await sql('postgres',`CREATE DATABASE ${name};`); createdDatabases.push(name);
  }
  await wsl(['docker','run','-d','--name',redisName,'--memory','96m','--cpus','0.5','-p','127.0.0.1:16381:6379',
    'redis:8.10.1-alpine','redis-server','--save','','--appendonly','no','--maxmemory','32mb','--maxmemory-policy','noeviction','--requirepass',redisPassword]);
  redisCreated=true;
  const keys=generateKeyPairSync('rsa',{modulusLength:2048,publicKeyEncoding:{type:'spki',format:'pem'},privateKeyEncoding:{type:'pkcs8',format:'pem'}});
  await writeFile(privatePath,keys.privateKey,{mode:0o600}); await writeFile(publicPath,keys.publicKey);
  core=start('core',java,['-Xms128m','-Xmx320m','-XX:MaxDirectMemorySize=96m','-XX:ActiveProcessorCount=2','-jar',
    path.join(root,coreArtifact)],{
    SPRING_PROFILES_ACTIVE:'local', SERVER_ADDRESS:'127.0.0.1', SERVER_PORT:'8080', NACOS_DISCOVERY_ENABLED:'false',
    SPRING_CLOUD_NACOS_DISCOVERY_ENABLED:'false', APP_ROCKETMQ_ENABLED:'false', APP_REALTIME_ROUTING_MODE:'fixed',
    SPRING_DATASOURCE_URL:`jdbc:postgresql://127.0.0.1:15432/${dbCore}`,
    SPRING_DATASOURCE_USERNAME:'core_app',SPRING_DATASOURCE_PASSWORD:process.env.POSTGRES_PASSWORD ?? '123456',
    SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE:'4', SPRING_FLYWAY_LOCATIONS:'classpath:db/migration',
    SPRING_DATA_REDIS_HOST:'127.0.0.1',SPRING_DATA_REDIS_PORT:'16381',SPRING_DATA_REDIS_PASSWORD:redisPassword,
    SPRING_DATA_REDIS_DATABASE:'0',JWT_PUBLIC_KEY_LOCATION:`file:${publicPath.replaceAll('\\','/')}`,
    JWT_PRIVATE_KEY_LOCATION:`file:${privatePath.replaceAll('\\','/')}`, CHAT_INTERNAL_TOKEN:token,
    CHAT_DELIVERY_ENABLED:'true', CHAT_BASE_URL:chatUrl, JWT_ISSUER:'https://auth.concordia.local',
  });
  await ready(core,coreUrl+'/actuator/health'); await startChat();
  console.log('READY real Core + Rust + PostgreSQL + isolated Redis');
  let a,b,c,direct,space,group,invitation;
  await test('real registration/login and JWT issuer',async()=>{
    [a,b,c]=[await createAccount('alice'),await createAccount('bob'),await createAccount('charlie')];
    const claims=JSON.parse(Buffer.from(a.accessToken.split('.')[1],'base64url'));
    assert.equal(claims.iss,'https://auth.concordia.local'); assert.equal(String(a.id),claims.sub);
    assert.equal((await coreApi('/auth/me',{user:a})).data,String(a.id));
  });
  await test('unique direct chat, durable text, retry dedupe, private authorization',async()=>{
    direct=(await chatApi('/direct',{user:a,method:'POST',body:{email:b.email}})).data;
    assert.equal((await chatApi('/direct',{user:b,method:'POST',body:{email:a.email}})).data.id,direct.id);
    const id=randomUUID(); const first=await postText(a,direct.id,'hello from Alice',id);
    const repeated=await postText(a,direct.id,'hello from Alice',id); assert.equal(first.seq,repeated.seq);
    await postText(a,direct.id,'changed body',id,409);
    const rows=await history(b,direct.id); assert.equal(rows.length,1); assert.equal(rows[0].body.text,'hello from Alice');
    await chatApi(`/conversations/${direct.id}/messages`,{user:c,expected:403});
    await postText(c,direct.id,'forbidden',randomUUID(),403);
    await chatApi(`/conversations/${direct.id}/messages`,{expected:401});
    assert.equal(await sql(dbChat,'SELECT count(*) FROM chat_message;'),'1');
  });
  await test('forged/expired tokens and internal service boundary',async()=>{
    const forged={...a,accessToken:a.accessToken.slice(0,-8)+'AAAAAAAA'};
    await chatApi('/conversations',{user:forged,expected:401});
    const payload={...JSON.parse(Buffer.from(a.accessToken.split('.')[1],'base64url')),exp:Math.floor(Date.now()/1000)-180,iat:Math.floor(Date.now()/1000)-300};
    const unsigned=Buffer.from(JSON.stringify({alg:'RS256',typ:'JWT'})).toString('base64url')+'.'+Buffer.from(JSON.stringify(payload)).toString('base64url');
    const expired=unsigned+'.'+sign('RSA-SHA256',Buffer.from(unsigned),keys.privateKey).toString('base64url');
    await chatApi('/conversations',{user:{accessToken:expired},expected:401});
    await http(coreUrl,'/internal/v1/chat/context',{user:a,expected:403});
    await http(coreUrl,'/internal/v1/chat/context',{headers:{'X-Internal-Chat-Token':token},expected:401});
  });
  await test('invitation outbox -> card -> accept -> group access',async()=>{
    space=await createSpace(a,'accepted');
    await chatApi(`/workspaces/${space.id}`,{user:b,method:'POST',expected:403});
    invitation=await invite(a,space,b.email);
    await waitCard(b,direct.id,invitation.id);
    await until('outbox delivered',()=>sql(dbCore,`SELECT status FROM core.chat_delivery WHERE payload::jsonb->>'invitationId'='${invitation.id}';`),s=>s==='DELIVERED');
    assert.equal(await cardCount(invitation.id),'1');
    await coreApi(`/invitations/${invitation.id}/accept`,{user:c,method:'POST',expected:404});
    await coreApi(`/invitations/${invitation.id}/accept`,{user:b,method:'POST'});
    await coreApi(`/invitations/${invitation.id}/accept`,{user:b,method:'POST'});
    group=(await chatApi(`/workspaces/${space.id}`,{user:b,method:'POST'})).data;
    assert.equal((await chatApi(`/workspaces/${space.id}`,{user:a,method:'POST'})).data.id,group.id);
    await postText(b,group.id,'joined the workspace'); assert.equal((await history(a,group.id)).length,1);
    assert.equal(await sql(dbCore,`SELECT count(*) FROM core.workspace_member WHERE workspace_id=${space.id} AND user_id=${b.id} AND status='ACTIVE';`),'1');
  });
  await test('duplicate event delivery does not duplicate cards',async()=>{
    const payload=JSON.parse(await sql(dbCore,`SELECT payload FROM core.chat_delivery WHERE payload::jsonb->>'invitationId'='${invitation.id}';`));
    await http(chatUrl,'/internal/v1/events',{method:'POST',body:payload,expected:403});
    for(let i=0;i<2;i++) await http(chatUrl,'/internal/v1/events',{method:'POST',body:payload,headers:{'X-Internal-Chat-Token':token}});
    await http(chatUrl,'/internal/v1/events',{method:'POST',body:{...payload,workspaceName:'tampered'},headers:{'X-Internal-Chat-Token':token},expected:409});
    assert.equal(await cardCount(invitation.id),'1');
  });
  await test('decline, expiry, revocation and business rejection',async()=>{
    const declinedSpace=await createSpace(a,'declined'); const declined=await invite(a,declinedSpace,b.email);
    await coreApi(`/invitations/${declined.id}/decline`,{user:b,method:'POST'});
    await coreApi(`/invitations/${declined.id}/decline`,{user:b,method:'POST'});
    await coreApi(`/invitations/${declined.id}/accept`,{user:b,method:'POST',expected:409});
    assert.equal((await coreApi(`/invitations/${declined.id}`,{user:b})).data.status,'DECLINED');
    await chatApi(`/workspaces/${declinedSpace.id}`,{user:b,method:'POST',expected:403});
    const expiredSpace=await createSpace(a,'expired'); const expired=await invite(a,expiredSpace,b.email);
    // Time fixture only in this fresh test DB: preserve expiry > creation constraint.
    await sql(dbCore,`UPDATE core.workspace_invitation SET created_at=now()-interval '2 hours', expires_at=now()-interval '1 hour' WHERE id='${expired.id}';`);
    assert.equal((await coreApi(`/invitations/${expired.id}`,{user:b})).data.status,'EXPIRED');
    await coreApi(`/invitations/${expired.id}/accept`,{user:b,method:'POST',expected:409});
    await coreApi(`/invitations/${expired.id}/decline`,{user:b,method:'POST',expected:409});
    const revokedSpace=await createSpace(a,'revoked'); const revoked=await invite(a,revokedSpace,b.email);
    await coreApi(`/workspaces/${revokedSpace.id}/invitations/${revoked.id}`,{user:a,method:'DELETE'});
    await coreApi(`/invitations/${revoked.id}/accept`,{user:b,method:'POST',expected:409});
    await coreApi(`/workspaces/${space.id}/invitations`,{user:a,method:'POST',expected:404,body:{email:`missing-${runId}@example.test`,role:'EDITOR',expiresInHours:24}});
  });
  await test('membership removal blocks subsequent group reads and writes',async()=>{
    await coreApi(`/workspaces/${space.id}/members/${b.id}`,{user:a,method:'DELETE'});
    await chatApi(`/conversations/${group.id}/messages`,{user:b,expected:403});
    await postText(b,group.id,'must not be saved',randomUUID(),403);
    await chatApi(`/workspaces/${space.id}`,{user:b,method:'POST',expected:403});
    assert.equal((await history(a,group.id)).length,1);
    check((await history(b,direct.id)).length>0,'removal must not revoke unrelated private history');
  });
  await test('Chat outage persists pending delivery, restart recovers once and preserves history',async()=>{
    await stop(chat);
    const offlineSpace=await createSpace(a,'offline'); const offline=await invite(a,offlineSpace,b.email);
    await until('offline delivery attempted',()=>sql(dbCore,`SELECT attempts FROM core.chat_delivery WHERE payload::jsonb->>'invitationId'='${offline.id}';`),n=>Number(n)>=1);
    assert.equal(await cardCount(offline.id),'0');
    const before=Number(await sql(dbChat,'SELECT count(*) FROM chat_message;'));
    await startChat();
    await waitCard(b,direct.id,offline.id);
    await until('recovered delivery acknowledged',()=>sql(dbCore,`SELECT status FROM core.chat_delivery WHERE payload::jsonb->>'invitationId'='${offline.id}';`),s=>s==='DELIVERED');
    assert.equal(await cardCount(offline.id),'1');
    check(Number(await sql(dbChat,'SELECT count(*) FROM chat_message;'))>=before+1,'messages survived restart');
    check((await history(b,direct.id)).some(m=>m.body.text==='hello from Alice'),'original text survived restart');
  });
  await test('logout blacklists the real bearer for Chat and invalidates refresh cookie',async()=>{
    await coreApi('/auth/logout',{user:b,method:'POST',headers:{Cookie:b.cookie}});
    await chatApi('/conversations',{user:b,expected:401});
    await postText(b,direct.id,'after logout',randomUUID(),401);
    await coreApi('/auth/refresh',{method:'POST',headers:{Cookie:b.cookie},expected:401});
  });
  if (process.env.APIFOX_CLI_ENTRY) {
    await test('existing Apifox authentication/health regression (4 cases)',async()=>{
      report.apifox=[];
      for (const id of [416771236,416771258,416771272,416771294]) {
        await command(process.execPath,[process.env.APIFOX_CLI_ENTRY,'test-case','run',String(id),'--project','8870982','--environment','49274588',
          '--reporters','json','--out-dir',output,'--out-file',`apifox-${id}`,'--timeout-request','5000','--iteration-count','1','--color','off']);
        const raw=JSON.parse(await readFile(path.join(output,`apifox-${id}.json`),'utf8'));
        const result=raw.result;
        check(result && !result.error,'Apifox report must have a successful result');
        assert.equal(result.failures.length,0,`Apifox ${id}: failures`);
        assert.equal(result.stats.steps.passed,1,`Apifox ${id}: passed step`);
        check(result.stats.assertions.total>0,`Apifox ${id}: assertions must execute`);
        for(const [kind,stat] of Object.entries(result.stats)) {
          assert.equal(stat.failed ?? 0,0,`Apifox ${id}: ${kind} failed`);
          assert.equal(stat.pending ?? 0,0,`Apifox ${id}: ${kind} pending`);
        }
        report.apifox.push({caseId:id,exitCode:0,stats:result.stats,failures:result.failures,error:result.error});
      }
    });
  }
  await test('Core outage fails closed instead of bypassing authorization',async()=>{
    await stop(core);
    await chatApi('/conversations',{user:a,expected:503});
    await postText(a,direct.id,'without authorization',randomUUID(),503);
  });
  report.status='passed';
} catch (e) {
  report.status='failed'; report.error=e.message;
  console.error(`FAIL ${e.message}`); process.exitCode=1;
} finally {
  report.cleanupErrors=[];
  for (const p of processes) {
    try { await stop(p); await writeFile(path.join(output,`${p.label}-${p.pid}.log`),p.log); }
    catch(e) { report.cleanupErrors.push(e.message); }
  }
  if(redisCreated) {
    try { assert.equal(redisName,`ccw-chat-e2e-${runId}`); await wsl(['docker','rm','-f',redisName]); }
    catch(e) { report.cleanupErrors.push(e.message); }
  }
  for (const name of createdDatabases) {
    try {
      assert.ok([`ccw_chat_e2e_${runId}_core`,`ccw_chat_e2e_${runId}_chat`].includes(name));
      await sql('postgres',`DROP DATABASE ${name} WITH (FORCE);`);
    } catch(e) { report.cleanupErrors.push(e.message); }
  }
  // Positive read-only proof, not merely trusting successful cleanup commands.
  report.cleanupVerification={};
  if(createdDatabases.length) {
    try {
      const remaining=await sql('postgres',`SELECT datname FROM pg_database WHERE datname IN ('${dbCore}','${dbChat}');`);
      assert.equal(remaining,'','owned test databases must be absent');
      report.cleanupVerification.databasesAbsent=true;
    } catch(e) { report.cleanupErrors.push(e.message); }
  }
  if(redisCreated) {
    try {
      assert.equal(await wsl(['docker','ps','-a','--filter',`name=^/${redisName}$`,'--format','{{.Names}}']),'');
      report.cleanupVerification.redisContainerAbsent=true;
    } catch(e) { report.cleanupErrors.push(e.message); }
  }
  report.cleanupVerification.ownedServicesStopped=[...processes].every(p=>p.exitCode!==null || p.signalCode!==null || p.spawnError);
  for (const file of [privatePath,publicPath]) { try { await unlink(file); } catch(e) { if(e.code!=='ENOENT') report.cleanupErrors.push('temporary key cleanup failed'); } }
  keepAlive?.stdin.end();
  if(report.cleanupErrors.length) { report.status='failed'; process.exitCode=1; }
  report.finishedAt=new Date().toISOString(); report.httpRequests=requests;
  await writeFile(path.join(output,'summary.json'),JSON.stringify(report,null,2)+'\n');
  console.log(`RESULT ${report.status}; ${results.filter(r=>r.status==='passed').length}/${results.length} scenarios; ${requests} application HTTP requests`);
  console.log(`REPORT ${path.relative(root,path.join(output,'summary.json'))}`);
}
