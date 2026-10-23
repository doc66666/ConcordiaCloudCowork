// Bounded real Core + PostgreSQL + Redis + RustFS acceptance. No browser/load test.
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createServer} from 'node:net';
import {createHash,createHmac,generateKeyPairSync,randomBytes,randomUUID} from 'node:crypto';
import {mkdir,writeFile,unlink} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import path from 'node:path';
import {setTimeout as delay} from 'node:timers/promises';

const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'../../../..');
const id=randomUUID().replaceAll('-','').slice(0,12), database=`ccw_file_e2e_${id}`;
const output=path.join(root,'backend/services/core-service/target',`file-e2e-${id}`);
const distro=process.env.FILE_TEST_WSL_DISTRO??'FedoraLinux-43';
const pg=process.env.FILE_TEST_PG_CONTAINER??'concordia-cloud-cowork-local-postgres-1';
const java=process.env.FILE_TEST_JAVA??'D:/Corretto/jdk21.0.12_9/bin/java.exe';
const redisName=`ccw-file-redis-${id}`,storageName=`ccw-file-s3-${id}`,bucket=`ccw-files-${id}`;
const volumeName=`ccw-file-data-${id}`;
const accessKey=`test-${id}`,secret=randomBytes(24).toString('hex'),password=randomBytes(18).toString('hex');
const report={runId:id,startedAt:new Date().toISOString(),scope:'functional only; real Core/PG/Redis/RustFS; no browser',cases:[]};
const containers=[],processes=[]; let core,keepAlive,dbCreated=false,volumeCreated=false,requests=0;
const pub=path.join(output,'public.pem'),priv=path.join(output,'private.pem');
await mkdir(output,{recursive:true});
async function command(bin,args,input,timeout=90000) {
  return await new Promise((resolve,reject)=>{
    const p=spawn(bin,args,{cwd:root,windowsHide:true,stdio:['pipe','pipe','pipe']}); let out='',err='';
    const timer=setTimeout(()=>{p.kill();reject(new Error(`${path.basename(bin)} command timeout`));},timeout);
    p.stdout.on('data',c=>out+=c);p.stderr.on('data',c=>err+=c);
    p.on('error',e=>{clearTimeout(timer);reject(e);});
    p.on('close',code=>{clearTimeout(timer);code===0?resolve(out.trim()):reject(new Error(`${path.basename(bin)} exit ${code}: ${err.slice(-1000)}`));});
    p.stdin.end(input);
  });
}
const wsl=(args,input)=>command('wsl.exe',['-d',distro,'-u','root','--',...args],input);
const sql=query=>wsl(['docker','exec','-i',pg,'psql','-X','-v','ON_ERROR_STOP=1','-U','core_app','-d',database,'-Atq'],query);
const adminSql=query=>wsl(['docker','exec','-i',pg,'psql','-X','-v','ON_ERROR_STOP=1','-U','core_app','-d','postgres','-Atq'],query);
async function free(port) {
  await new Promise((resolve,reject)=>{const server=createServer();server.on('error',()=>reject(new Error(`Port ${port} is occupied; no process killed`)));server.listen(port,'127.0.0.1',()=>server.close(resolve));});
}
async function until(label,read,predicate,ms=30000) {
  const end=Date.now()+ms; do {const value=await read();if(predicate(value))return value;await delay(500);}while(Date.now()<end);
  throw new Error(`${label} timed out`);
}
async function health(url) {try{return (await fetch(url,{signal:AbortSignal.timeout(1500)})).ok;}catch{return false;}}
async function stop(p) {
  if(!p || p.exitCode!==null || p.signalCode!==null)return;
  const exited=new Promise(r=>p.once('exit',r));p.kill();await Promise.race([exited,delay(10000)]);
  assert.ok(p.exitCode!==null || p.signalCode!==null,'owned Core process stopped');
}
async function startCore() {
  const env={...process.env,SPRING_PROFILES_ACTIVE:'local',SERVER_PORT:'8080',SERVER_ADDRESS:'127.0.0.1',
    NACOS_DISCOVERY_ENABLED:'false',APP_ROCKETMQ_ENABLED:'false',APP_REALTIME_ROUTING_MODE:'fixed',CHAT_DELIVERY_ENABLED:'false',
    SPRING_DATASOURCE_URL:`jdbc:postgresql://127.0.0.1:15432/${database}`,SPRING_DATASOURCE_USERNAME:'core_app',
    SPRING_DATASOURCE_PASSWORD:process.env.POSTGRES_PASSWORD??'123456',SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE:'4',
    SPRING_FLYWAY_LOCATIONS:'classpath:db/migration',SPRING_DATA_REDIS_HOST:'127.0.0.1',SPRING_DATA_REDIS_PORT:'16382',
    SPRING_DATA_REDIS_PASSWORD:secret,SPRING_DATA_REDIS_DATABASE:'0',JWT_PUBLIC_KEY_LOCATION:`file:${pub.replaceAll('\\','/')}`,
    JWT_PRIVATE_KEY_LOCATION:`file:${priv.replaceAll('\\','/')}`,FILE_STORAGE_ENABLED:'true',FILE_STORAGE_ENDPOINT:'http://127.0.0.1:19001',
    FILE_STORAGE_BUCKET:bucket,FILE_STORAGE_ACCESS_KEY:accessKey,FILE_STORAGE_SECRET_KEY:secret,FILE_STORAGE_CREATE_BUCKET:'true',FILE_CLEANUP_INTERVAL_MS:'1000'};
  core=spawn(java,['-Xms128m','-Xmx320m','-XX:MaxDirectMemorySize=96m','-XX:ActiveProcessorCount=2','-jar',
    path.join(root,'backend/services/core-service/target/core-service-0.1.0-SNAPSHOT.jar')],{cwd:root,env,windowsHide:true,stdio:['ignore','pipe','pipe']});
  core.log='';core.spawnError=null;core.on('error',e=>core.spawnError=e);
  for(const stream of [core.stdout,core.stderr])stream.on('data',c=>core.log=(core.log+c).slice(-200000));processes.push(core);
  await until('Core startup',async()=>{if(core.spawnError || core.exitCode!==null || core.signalCode!==null)throw new Error('Core exited; inspect log');return health('http://127.0.0.1:8080/actuator/health');},Boolean,90000);
}
async function api(route,{user,method='GET',body,expected=200,binary=false}={}) {
  requests++;const multipart=body instanceof FormData;
  const response=await fetch('http://127.0.0.1:8080/api/v1'+route,{method,headers:{...(user?{Authorization:`Bearer ${user.accessToken}`}:{ }),...(body&&!multipart?{'Content-Type':'application/json'}:{})},
    body:body?(multipart?body:JSON.stringify(body)):undefined,signal:AbortSignal.timeout(60000)});
  if(response.status!==expected) { const value=await response.text(); throw new Error(`${method} ${route}: expected ${expected}, got ${response.status}: ${value.slice(0,400)}`); }
  if(binary&&response.ok)return {bytes:Buffer.from(await response.arrayBuffer()),headers:response.headers};
  const envelope=await response.json();if(expected<300)assert.equal(envelope.code,'OK');return envelope.data;
}
async function account(label) {const email=`${label}-${id}@example.test`;await api('/auth/register',{method:'POST',body:{email,password,displayName:label}});return {...await api('/auth/login',{method:'POST',body:{email,password}}),email};}
const node=(u,w,name,type='FOLDER',parentId=null)=>api(`/workspaces/${w}/nodes`,{user:u,method:'POST',body:{name,type,parentId},expected:201});
const remove=(u,w,n,expected=200,version=n.rowVersion)=>api(`/workspaces/${w}/nodes/${n.id}?rowVersion=${version}`,{user:u,method:'DELETE',expected});
const download=(u,w,n,expected=200)=>api(`/workspaces/${w}/files/${n.id}/content`,{user:u,expected,binary:true});
async function upload(u,w,name,bytes,parentId=null,expected=201) {
  const form=new FormData();form.append('file',new Blob([bytes],{type:'text/html'}),name);if(parentId!==null)form.append('parentId',String(parentId));
  return api(`/workspaces/${w}/files`,{user:u,method:'POST',body:form,expected});
}
const hash=value=>createHash('sha256').update(value).digest('hex');
const hmac=(key,value)=>createHmac('sha256',key).update(value).digest();
// Independent SigV4 HEAD verifies real private object existence/removal; no SDK mock.
async function objectStatus(key,authenticated=true) {
  const url=new URL(`http://127.0.0.1:19001/${bucket}/${key}`);const date=new Date().toISOString().replace(/[:-]|\.\d{3}/g,'');
  const day=date.slice(0,8),scope=`${day}/us-east-1/s3/aws4_request`,empty=hash('');
  const headers={'x-amz-date':date,'x-amz-content-sha256':empty};
  const signed='host;x-amz-content-sha256;x-amz-date';
  const canonical=`HEAD\n${url.pathname}\n\nhost:${url.host}\nx-amz-content-sha256:${empty}\nx-amz-date:${date}\n\n${signed}\n${empty}`;
  const signingKey=hmac(hmac(hmac(hmac('AWS4'+secret,day),'us-east-1'),'s3'),'aws4_request');
  const signature=hmac(signingKey,`AWS4-HMAC-SHA256\n${date}\n${scope}\n${hash(canonical)}`).toString('hex');
  if(authenticated)headers.Authorization=`AWS4-HMAC-SHA256 Credential=${accessKey}/${scope}, SignedHeaders=${signed}, Signature=${signature}`;
  return (await fetch(url,{method:'HEAD',headers:authenticated?headers:{},signal:AbortSignal.timeout(5000)})).status;
}
async function test(name,action) {const start=Date.now();console.log(`RUN ${name}`);try{await action();report.cases.push({name,status:'passed',elapsedMs:Date.now()-start});console.log(`PASS ${name}`);}catch(e){report.cases.push({name,status:'failed',error:e.message});throw e;}}

try {
  report.source={commit:await command('git',['rev-parse','HEAD']),workingTree:await command('git',['status','--porcelain'])};
  for(const port of [8080,16382,19001])await free(port);
  keepAlive=spawn('wsl.exe',['-d',distro,'-u','root','--','cat'],{windowsHide:true,stdio:['pipe','ignore','ignore']});
  assert.match(database,/^ccw_file_e2e_[a-f0-9]{12}$/);await adminSql(`CREATE DATABASE ${database};`);dbCreated=true;
  await wsl(['docker','run','-d','--name',redisName,'--memory','96m','--cpus','0.5','-p','127.0.0.1:16382:6379','redis:8.10.1-alpine','redis-server','--save','','--appendonly','no','--requirepass',secret]);containers.push(redisName);
  await wsl(['docker','volume','create',volumeName]);volumeCreated=true;
  await wsl(['docker','run','-d','--name',storageName,'--memory','512m','--cpus','1','-p','127.0.0.1:19001:9000','-v',`${volumeName}:/data`,
    '-e',`RUSTFS_ACCESS_KEY=${accessKey}`,'-e',`RUSTFS_SECRET_KEY=${secret}`,'-e','RUSTFS_CONSOLE_ENABLE=false','-e','RUSTFS_OBS_LOGGER_LEVEL=warn','rustfs/rustfs:1.0.3','/data']);containers.push(storageName);
  await until('RustFS health',()=>health('http://127.0.0.1:19001/health'),Boolean,60000);
  const keys=generateKeyPairSync('rsa',{modulusLength:2048,privateKeyEncoding:{type:'pkcs8',format:'pem'},publicKeyEncoding:{type:'spki',format:'pem'}});
  await writeFile(priv,keys.privateKey);await writeFile(pub,keys.publicKey);await startCore();
  const a=await account('owner'),b=await account('member'),c=await account('stranger');
  const space=await api('/workspaces',{user:a,method:'POST',body:{name:`file-e2e-${id}`},expected:201});const w=space.id;
  const folder=await node(a,w,'普通文件目录');let file,fileKey,moved;
  const contents=Buffer.from('Hello 文件\n<script>alert(1)</script>\0\xff','utf8');
  await test('multipart upload, tree FILE metadata, exact download and private bucket',async()=>{
    file=await upload(a,w,'说明.html',contents,folder.id);assert.equal(file.type,'FILE');assert.equal(file.parentId,folder.id);
    const list=await api(`/workspaces/${w}/nodes?parentId=${folder.id}`,{user:a});assert.ok(list.some(n=>n.id===file.id&&n.type==='FILE'));
    fileKey=await sql(`SELECT object_key FROM core.file_object WHERE node_id=${file.id};`);assert.match(fileKey,/^files\/[1-9]\d*\/[a-f0-9-]{36}$/);
    const data=await download(a,w,file);assert.equal(hash(data.bytes),hash(contents));assert.match(data.headers.get('content-disposition'),/^attachment;/);
    assert.equal(data.headers.get('content-type'),'application/octet-stream');assert.equal(data.headers.get('x-content-type-options'),'nosniff');assert.equal(data.headers.get('cache-control'),'no-store');
    assert.equal(await objectStatus(fileKey),200);assert.equal(await objectStatus(fileKey,false),403);
  });
  await test('anonymous and cross-workspace/nonmember access denied',async()=>{
    await download(null,w,file,401);await download(c,w,file,404);await upload(c,w,'denied',contents,null,404);await remove(c,w,file,404);
    const other=await api('/workspaces',{user:a,method:'POST',body:{name:`other-${id}`},expected:201});await download(a,other.id,file,404);
    await upload(a,other.id,'bad-parent',contents,folder.id,404);
  });
  await test('invalid filename/type/parent and oversized upload never publish nodes',async()=>{
    const before=await sql('SELECT count(*) FROM core.file_object;');
    await upload(a,w,'../evil.txt',contents,null,400);await upload(a,w,'too-large.bin',Buffer.alloc(10*1024*1024+1),null,413);
    await upload(a,w,'bad-parent',contents,file.id,409);
    await api(`/workspaces/${w}/nodes`,{user:a,method:'POST',body:{name:'empty-file',type:'FILE'},expected:400});
    await api(`/workspaces/${w}/files`,{user:a,method:'POST',body:new FormData(),expected:400});
    await api(`/documents/${file.id}/ws-tickets`,{user:a,method:'POST',body:{deviceId:randomUUID(),clientInstanceId:randomUUID()},expected:400});
    assert.equal(await sql('SELECT count(*) FROM core.file_object;'),before);
  });
  await test('zero bytes and exact 10 MiB boundary; bounded binary integrity',async()=>{
    const empty=await upload(a,w,'empty.bin',Buffer.alloc(0));assert.equal((await download(a,w,empty)).bytes.length,0);
    const bytes=Buffer.alloc(10*1024*1024,0xa5);const large=await upload(a,w,'boundary.bin',bytes);assert.equal(hash((await download(a,w,large)).bytes),hash(bytes));
    await remove(a,w,empty);await remove(a,w,large);
  });
  await test('duplicate name rolls back metadata and orphan upload is reclaimable',async()=>{
    const before=await sql('SELECT count(*) FROM core.file_object;');await upload(a,w,'说明.html',Buffer.from('not the original'),folder.id,409);
    assert.equal(await sql('SELECT count(*) FROM core.file_object;'),before);assert.equal(hash((await download(a,w,file)).bytes),hash(contents));
    const orphan=await sql('SELECT object_key FROM core.file_cleanup WHERE NOT claimed ORDER BY available_at DESC LIMIT 1;');assert.ok(orphan);
    assert.equal(await objectStatus(orphan),200);
    // Only this disposable DB: fast-forward the one-hour abandoned-upload deadline.
    await sql(`UPDATE core.file_cleanup SET available_at=now() WHERE object_key='${orphan}';`);
    await until('orphan object removal',()=>objectStatus(orphan),code=>code===404);
  });
  await test('editor upload, viewer download, viewer mutations and removed member denied',async()=>{
    const invitation=await api(`/workspaces/${w}/invitations`,{user:a,method:'POST',body:{email:b.email,role:'EDITOR',expiresInHours:24},expected:201});
    await api(`/invitations/${invitation.id}/accept`,{user:b,method:'POST'});
    const memberFile=await upload(b,w,'member.txt',contents);await download(b,w,file);
    await api(`/workspaces/${w}/members/${b.id}`,{user:a,method:'PATCH',body:{role:'VIEWER'}});
    await download(b,w,file);await upload(b,w,'viewer-write',contents,null,403);await remove(b,w,memberFile,403);
    await api(`/workspaces/${w}/members/${b.id}`,{user:a,method:'DELETE'});await download(b,w,file,404);await upload(b,w,'removed',contents,null,404);
    await remove(a,w,memberFile);
  });
  await test('rename/move keep object identity; stale delete preserves content',async()=>{
    const renamed=await api(`/workspaces/${w}/nodes/${file.id}/name`,{user:a,method:'PATCH',body:{name:'renamed.bin',rowVersion:file.rowVersion}});
    moved=await api(`/workspaces/${w}/nodes/${file.id}/parent`,{user:a,method:'PATCH',body:{targetParentId:null,rowVersion:renamed.rowVersion}});
    assert.equal(await sql(`SELECT object_key FROM core.file_object WHERE node_id=${file.id};`),fileKey);
    assert.match((await download(a,w,file)).headers.get('content-disposition'),/renamed.bin/);
    await remove(a,w,file,409);assert.equal(await objectStatus(fileKey),200);
  });
  await test('Core restart preserves metadata and bytes',async()=>{
    await stop(core);await startCore();assert.equal(hash((await download(a,w,file)).bytes),hash(contents));
  });
  await test('failed database deletion rolls back cleanup enqueue with the file tree',async()=>{
    // A disposable-table FK injects a real transaction failure, not a mocked exception.
    await sql(`CREATE TABLE public.file_e2e_delete_guard(node_id bigint REFERENCES core.document_node(id)); INSERT INTO public.file_e2e_delete_guard VALUES(${file.id});`);
    try {
      await remove(a,w,moved,500);
      assert.equal(await sql(`SELECT count(*) FROM core.file_cleanup WHERE object_key='${fileKey}';`),'0');
      assert.equal(await sql(`SELECT count(*) FROM core.file_object WHERE node_id=${file.id};`),'1');
      assert.equal(hash((await download(a,w,file)).bytes),hash(contents));
    } finally { await sql('DROP TABLE public.file_e2e_delete_guard;'); }
  });
  await test('deleting a folder removes nested file metadata and objects, but not moved file',async()=>{
    const sub=await node(a,w,'sub','FOLDER',folder.id);const nested=await upload(a,w,'nested.bin',contents,sub.id);
    const key=await sql(`SELECT object_key FROM core.file_object WHERE node_id=${nested.id};`);
    await remove(a,w,folder);await download(a,w,nested,404);
    assert.equal(await sql(`SELECT count(*) FROM core.file_object WHERE node_id=${nested.id};`),'0');
    await until('nested object removal',()=>objectStatus(key),code=>code===404);assert.equal(await objectStatus(fileKey),200);
  });
  await test('storage outage returns 503 on read/upload; delete durable task retries after recovery',async()=>{
    await wsl(['docker','stop','-t','2',storageName]);
    await download(a,w,file,503);await upload(a,w,'outage-upload',contents,null,503);
    await remove(a,w,moved);await download(a,w,file,404);
    await until('cleanup failure recorded',()=>sql(`SELECT last_error FROM core.file_cleanup WHERE object_key='${fileKey}';`),error=>error==='FileStorageException',45000);
    await wsl(['docker','start',storageName]);await until('storage restart',()=>health('http://127.0.0.1:19001/health'),Boolean);
    assert.equal(await objectStatus(fileKey),200,'storage restart must preserve the not-yet-cleaned object');
    // Fast-forward the two-minute retry only in this test database.
    await sql(`UPDATE core.file_cleanup SET available_at=now() WHERE object_key='${fileKey}';`);
    await until('delete retry completed',()=>sql(`SELECT count(*) FROM core.file_cleanup WHERE object_key='${fileKey}';`),n=>n==='0');
    assert.equal(await objectStatus(fileKey),404);
  });
  report.status='passed';
} catch(e) {report.status='failed';report.error=e.message;process.exitCode=1;console.error(e.message);}
finally {
  report.cleanupErrors=[];
  for(const p of processes){try{await stop(p);await writeFile(path.join(output,`core-${p.pid}.log`),p.log);}catch(e){report.cleanupErrors.push(e.message);}}
  for(const name of containers){try{assert.ok([redisName,storageName].includes(name));if(name===storageName)await writeFile(path.join(output,'rustfs.log'),await wsl(['docker','logs',name]));await wsl(['docker','rm','-f',name]);}catch(e){report.cleanupErrors.push(e.message);}}
  if(volumeCreated){try{assert.equal(volumeName,`ccw-file-data-${id}`);await wsl(['docker','volume','rm',volumeName]);}catch(e){report.cleanupErrors.push(e.message);}}
  if(dbCreated){try{assert.equal(database,`ccw_file_e2e_${id}`);await adminSql(`DROP DATABASE ${database} WITH (FORCE);`);assert.equal(await adminSql(`SELECT datname FROM pg_database WHERE datname='${database}';`),'');}catch(e){report.cleanupErrors.push(e.message);}}
  for(const file of [pub,priv]){try{await unlink(file);}catch(e){if(e.code!=='ENOENT')report.cleanupErrors.push('key cleanup failed');}}
  keepAlive?.stdin.end();report.finishedAt=new Date().toISOString();report.httpRequests=requests;
  if(report.cleanupErrors.length){report.status='failed';process.exitCode=1;}
  await writeFile(path.join(output,'summary.json'),JSON.stringify(report,null,2)+'\n');
  console.log(`RESULT ${report.status}: ${report.cases.filter(c=>c.status==='passed').length}/${report.cases.length}; ${requests} HTTP requests`);
  console.log(`REPORT ${path.relative(root,path.join(output,'summary.json'))}`);
}
