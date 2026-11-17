// Bounded functional journey: PostgreSQL + Core + S3 + browser + optional real model. Never a load test.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { randomUUID, randomBytes } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { createServer } from 'node:net';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
const require=createRequire(import.meta.url), { chromium }=require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const config=JSON.parse(await readFile(process.env.AGENT_TEST_CONFIG || path.join(root,'.secrets/agent-test.json'),'utf8'));
const id=randomUUID().replaceAll('-','').slice(0,12), db=`ccw_agentfile_${id}`, output=path.join(root,'frontend/web/test-results',db);
const secret=randomBytes(24).toString('hex'), password='Test-'+secret.slice(0,16), redis=db+'-redis', storage=db+'-s3', volume=db+'-data';
const children=[], containers=[], report={id,cases:[],scope:'Bounded functional journey; real Core/PG/S3/browser/model, file editing and six business tools; no load test'};
let browser, page, keeper, dbCreated=false, volumeCreated=false;
await mkdir(output,{recursive:true});
function cmd(bin,args,input) { return new Promise((resolve,reject)=>{
  const p=spawn(bin,args,{cwd:root,windowsHide:true,stdio:['pipe','pipe','pipe']}); let out='';
  const timer=setTimeout(()=>{p.kill();reject(new Error('Command timeout'));},90000);
  p.stdout.on('data',c=>out+=c);p.stderr.resume();p.on('error',()=>{clearTimeout(timer);reject(new Error('Command failed to start'));});
  p.on('close',code=>{clearTimeout(timer);code===0?resolve(out.trim()):reject(new Error('Command failed: '+code));});p.stdin.end(input);
}); }
const distro=process.env.AGENT_WSL_DISTRO || 'FedoraLinux-43';
const wsl=(args,input)=>cmd('wsl.exe',['-d',distro,'-u','root','--',...args],input);
const sql=(name,query)=>wsl(['docker','exec','-i',process.env.AGENT_PG_CONTAINER || 'concordia-cloud-cowork-local-postgres-1','psql','-X','-v','ON_ERROR_STOP=1','-U','core_app','-d',name,'-Atq'],query);
function start(label,bin,args,env,cwd=root) {
  const p=spawn(bin,args,{cwd,windowsHide:true,env:{...process.env,...env},stdio:['ignore','pipe','pipe']});p.label=label;p.log='';p.on('error',()=>{});
  for(const s of [p.stdout,p.stderr])s.on('data',c=>p.log=(p.log+c).slice(-200000));children.push(p);return p;
}
async function until(read,timeout=90000){const end=Date.now()+timeout;while(Date.now()<end){if(await read())return;await delay(100);}throw new Error('Test condition timeout');}
async function ready(url){await until(async()=>{try{return(await fetch(url,{signal:AbortSignal.timeout(1500)})).ok;}catch{return false;}});}
async function api(route,user,{method='GET',body,expected=200,code,binary=false}={}){
  const form=body instanceof FormData;
  const response=await fetch('http://127.0.0.1:18088/api/v1'+route,{method,
    headers:{...(user?{Authorization:`Bearer ${user.accessToken}`} : {}),...(body&&!form?{'Content-Type':'application/json'}:{})},
    body:body?(form?body:JSON.stringify(body)):undefined,signal:AbortSignal.timeout(20000)});
  if(response.status!==expected)report.unexpectedResponse={method,path:route.split('?')[0],expected,actual:response.status};
  assert.equal(response.status,expected,`Unexpected status ${response.status} on ${method} ${route.split('?')[0]}`);
  if(binary)return Buffer.from(await response.arrayBuffer());const envelope=await response.json();if(code)assert.equal(envelope.code,code);return envelope.data;
}
const form=(name,bytes)=>{const result=new FormData();result.append('file',new Blob([bytes]),name);return result;};
async function test(name,run){console.log('RUN '+name);await run();report.cases.push(name);console.log('PASS '+name);}
try{
  for(const port of [18088,15175,16386,19003])await new Promise((resolve,reject)=>{const s=createServer();s.on('error',reject);s.listen(port,'127.0.0.1',()=>s.close(resolve));});
  keeper=spawn('wsl.exe',['-d',distro,'-u','root','--','cat'],{windowsHide:true,stdio:['pipe','ignore','ignore']});
  await wsl(['systemctl','start','docker']);await wsl(['docker','start',process.env.AGENT_PG_CONTAINER || 'concordia-cloud-cowork-local-postgres-1']);
  await until(async()=>{try{return await sql('postgres','SELECT 1;')==='1';}catch{return false;}});
  await sql('postgres',`CREATE DATABASE ${db};`);dbCreated=true;
  await wsl(['docker','run','-d','--name',redis,'--memory','96m','-p','127.0.0.1:16386:6379','redis:8.10.1-alpine','redis-server','--save','','--appendonly','no','--requirepass',secret]);containers.push(redis);
  await wsl(['docker','volume','create',volume]);volumeCreated=true;
  await wsl(['docker','run','-d','--name',storage,'--memory','512m','--cpus','1','-p','127.0.0.1:19003:9000','-v',volume+':/data','-e','RUSTFS_ACCESS_KEY='+id,'-e','RUSTFS_SECRET_KEY='+secret,'-e','RUSTFS_CONSOLE_ENABLE=false','-e','RUSTFS_OBS_LOGGER_LEVEL=warn','rustfs/rustfs:1.0.3','/data']);containers.push(storage);
  await ready('http://127.0.0.1:19003/health');
  start('core',process.env.AGENT_JAVA || 'D:/Corretto/jdk21.0.12_9/bin/java.exe',['-Xms96m','-Xmx320m','-XX:ActiveProcessorCount=2','-jar','backend/services/core-service/target/core-service-0.1.0-SNAPSHOT.jar'],{
    SPRING_PROFILES_ACTIVE:'local',SERVER_ADDRESS:'127.0.0.1',SERVER_PORT:'18088',NACOS_DISCOVERY_ENABLED:'false',
    SPRING_DATASOURCE_URL:`jdbc:postgresql://127.0.0.1:15432/${db}`,SPRING_FLYWAY_LOCATIONS:'classpath:db/migration',
    REDIS_HOST:'127.0.0.1',REDIS_PORT:'16386',REDIS_PASSWORD:secret,FILE_STORAGE_ENABLED:'true',
    FILE_STORAGE_ENDPOINT:'http://127.0.0.1:19003',FILE_STORAGE_BUCKET:'agent-files',FILE_STORAGE_ACCESS_KEY:id,FILE_STORAGE_SECRET_KEY:secret,FILE_STORAGE_CREATE_BUCKET:'true',
    FILE_EDIT_LEASE_SECONDS:'4',CHAT_DELIVERY_ENABLED:'false',
  });await ready('http://127.0.0.1:18088/actuator/health');
  start('vite',process.execPath,['node_modules/vite/bin/vite.js','--host','127.0.0.1','--port','15175'],{API_TARGET:'http://127.0.0.1:18088'},path.join(root,'frontend/web'));
  await ready('http://127.0.0.1:15175');
  async function account(name){const email=`${name}-${id}@example.test`;await api('/auth/register',null,{method:'POST',body:{email,password,displayName:name}});return {...await api('/auth/login',null,{method:'POST',body:{email,password}}),email};}
  const owner=await account('Owner'),other=await account('Editor'),viewer=await account('Viewer');
  const space=await api('/workspaces',owner,{method:'POST',body:{name:`Agent文件-${id}`},expected:201});
  for(const [user,role] of [[other,'EDITOR'],[viewer,'VIEWER']]){const invite=await api(`/workspaces/${space.id}/invitations`,owner,{method:'POST',body:{email:user.email,role,expiresInHours:24},expected:201});await api(`/invitations/${invite.id}/accept`,user,{method:'POST'});}
  const base=`/workspaces/${space.id}/files`, nodes=`/workspaces/${space.id}/nodes`;
  const parent=await api(nodes,owner,{method:'POST',body:{name:'文件目录',type:'FOLDER',parentId:null},expected:201});
  const upload=form('note.md','阶段草稿\r\n');upload.append('parentId',String(parent.id));
  let note=await api(base,owner,{method:'POST',body:upload,expected:201});
  const second=await api(base,owner,{method:'POST',body:form('other.txt','second'),expected:201});
  const doc=await api(nodes,owner,{method:'POST',body:{name:'realtime',type:'DOCUMENT',parentId:null},expected:201});
  const grant=(node,user=owner,mode='AGENT',options={})=>api(`${base}/${node.id}/edit-lease`,user,{method:'POST',body:{clientId:randomUUID(),mode},...options});
  const release=(node,lease,user=owner)=>api(`${base}/${node.id}/edit-lease?token=${lease.token}`,user,{method:'DELETE'});
  const put=(node,lease,user=owner,text='changed',options={})=>api(`${base}/${node.id}/content?rowVersion=${node.rowVersion}&leaseToken=${lease.token}`,user,{method:'PUT',body:form(node.name,text),...options});
  await test('real API: authorization, mandatory capability, wrong user/file, active editor versus agent',async()=>{
    await api(`${base}/${note.id}/content?rowVersion=0`,owner,{method:'PUT',body:form(note.name,'missing'),expected:400});
    await grant(note,viewer,'AGENT',{expected:403});await grant(doc,owner,'AGENT',{expected:404});
    const human=await grant(note,other,'HUMAN');
    await grant(note,owner,'AGENT',{expected:409,code:'FILE_EDIT_BUSY'});
    await put(note,human,owner,'wrong-user',{expected:409,code:'FILE_EDIT_LEASE_LOST'});
    await put(second,human,other,'wrong-file',{expected:409,code:'FILE_EDIT_LEASE_LOST'});
    await release(note,human,owner);await grant(note,owner,'AGENT',{expected:409}); // foreign release cannot unlock
    await release(note,human,other);
  });
  await test('real PG arbitration: two agent contenders, same-client retry, subtree mutation protection',async()=>{
    const clientId=randomUUID();
    const responses=await Promise.all([clientId,randomUUID()].map(async client=>{
      const res=await fetch(`http://127.0.0.1:18088/api/v1${base}/${note.id}/edit-lease`,{method:'POST',headers:{Authorization:`Bearer ${owner.accessToken}`,'Content-Type':'application/json'},body:JSON.stringify({clientId:client,mode:'AGENT'})});return {status:res.status,data:(await res.json()).data,client};
    }));
    assert.deepEqual(responses.map(r=>r.status).sort(),[200,409]);const winner=responses.find(r=>r.status===200);
    const retry=await api(`${base}/${note.id}/edit-lease`,owner,{method:'POST',body:{clientId:winner.client,mode:'AGENT'}});assert.equal(retry.token,winner.data.token);
    await grant(note,other,'HUMAN',{expected:409,code:'FILE_EDIT_BUSY'});
    await api(`${nodes}/${note.id}/name`,other,{method:'PATCH',body:{name:'blocked.md',rowVersion:0},expected:409,code:'FILE_EDIT_BUSY'});
    await api(`${nodes}/${parent.id}/parent`,other,{method:'PATCH',body:{targetParentId:await api(nodes,owner,{method:'POST',body:{name:'target',type:'FOLDER',parentId:null},expected:201}).then(n=>n.id),rowVersion:0},expected:409,code:'FILE_EDIT_BUSY'});
    await api(`${nodes}/${parent.id}?rowVersion=0`,other,{method:'DELETE',expected:409,code:'FILE_EDIT_BUSY'});
    await release(note,winner.data);
  });
  await test('expiry fences old writers; renew cannot resurrect; rowVersion protects inactive human drafts',async()=>{
    const stale=await grant(note);await delay(4300);const fresh=await grant(note,other);
    await api(`${base}/${note.id}/edit-lease`,owner,{method:'PUT',body:{token:stale.token},expected:409,code:'FILE_EDIT_LEASE_LOST'});
    await put(note,stale,owner,'stale',{expected:409,code:'FILE_EDIT_LEASE_LOST'});
    await release(note,stale);await grant(note,owner,'HUMAN',{expected:409});
    const old=note;note=await put(note,fresh,other,'阶段草稿\r\n');await release(note,fresh,other);
    const human=await grant(note,owner,'HUMAN');await put(old,human,owner,'old version',{expected:409,code:'DOCUMENT_VERSION_CONFLICT'});await release(note,human);
  });
  await test('lease expires after precheck while publication waits for PG: final commit still refuses it',async()=>{
    const before=await api(`${base}/${note.id}/content`,owner,{binary:true}), held=await grant(note);
    const marker=`agent_gate_${id}`;
    const blocker=sql(db,`SET application_name='${marker}'; BEGIN; SELECT id FROM core.document_node WHERE id=${note.id} FOR UPDATE; SELECT pg_sleep(6); COMMIT;`);
    await until(async()=>await sql(db,`SELECT count(*) FROM pg_stat_activity WHERE application_name='${marker}' AND wait_event='PgSleep';`)==='1');
    await Promise.all([blocker,put(note,held,owner,'must-not-publish',{expected:409,code:'FILE_EDIT_LEASE_LOST'})]);
    assert.deepEqual(await api(`${base}/${note.id}/content`,owner,{binary:true}),before);
    assert.equal((await api(`${base}/${note.id}`,owner)).rowVersion,note.rowVersion);
    const next=await grant(note,other);await release(note,next,other);
  });
  browser=await chromium.launch({channel:'msedge',headless:true});page=await browser.newPage({viewport:{width:1440,height:1050}});
  const pageErrors=[];page.on('pageerror',e=>pageErrors.push(e.name));
  report.failedRequests=[];
  page.on('requestfailed',r=>report.failedRequests.push({method:r.method(),path:new URL(r.url()).pathname,error:r.failure()?.errorText}));
  await page.goto('http://127.0.0.1:15175');await page.locator('.login-form').waitFor();
  await page.evaluate(async({email,password})=>{const{api}=await import('/src/api.ts');await api.login(email,password);},{email:owner.email,password});
  await page.locator('.space-nav button').filter({hasText:space.name}).click();
  await page.locator('.file-name[title="文件目录"]').click();await page.locator('.file-name[title="note.md"]').click();
  const editor=page.locator('.file-editor .cm-content');
  await page.getByRole('button',{name:'下载当前内容',exact:true}).waitFor();
  await test('browser tab alone holds no lease; caret focus blocks agent and renews until blur',async()=>{
    const first=await grant(note,other);await release(note,first,other);
    await editor.click();await until(async()=>await editor.getAttribute('contenteditable')==='true');
    await grant(note,other,'AGENT',{expected:409});await delay(4700);await grant(note,other,'AGENT',{expected:409});
    await page.locator('.workbench-heading h1').click();
    await until(async()=>await sql(db,`SELECT count(*) FROM core.file_edit_lease WHERE node_id=${note.id} AND expires_at>clock_timestamp();`)==='0');
    const locked=await grant(note,other);await editor.click();await page.getByText(/Agent 正在独占编辑此文件/).waitFor();
    assert.equal(await editor.getAttribute('contenteditable'),'false');await release(note,locked,other);
    await editor.click();await until(async()=>await editor.getAttribute('contenteditable')==='true');
    await editor.fill('阶段草稿\n人工已保存');await page.getByRole('button',{name:'保存',exact:true}).click();await page.getByText('已保存到空间',{exact:true}).waitFor();
    note=await api(`${base}/${note.id}`,owner);assert.ok((await api(`${base}/${note.id}/content`,owner,{binary:true})).toString().includes('人工已保存'));
  });
  await test('real model: lock → download → local replacement → existing upload → refreshed editor',async()=>{
    await page.getByRole('button',{name:'空间助手',exact:true}).click();
    // New Vite optimized dependencies can reload once on first developer access. The test assumes npm build/installed dependencies are ready.
    await page.locator('.agent-settings > summary').click();
    await page.getByLabel('Agent API 地址').fill(config.baseUrl);await page.getByLabel('Agent 模型名称').fill(config.model);await page.getByLabel('Agent API Key').fill(config.apiKey);
    await page.locator('.agent-settings > summary').click();
    await page.getByLabel('希望助手做什么？').fill(`请修改当前空间的普通文件，nodeId=${note.id}，文件名note.md。按顺序调用open_file_for_edit读取，再调用replace_file_text把唯一出现的“阶段草稿”改成“正式版本”，保留其他内容，最后调用save_file保存。不要改其他文件。`);
    await page.getByRole('button',{name:'发送',exact:true}).click();
    await until(async()=>['本次执行完成','执行未完成'].includes(await page.locator('.agent-status').innerText()),140000);
    assert.equal(await page.locator('.agent-status').innerText(),'本次执行完成');await page.getByText('已确认保存到空间',{exact:true}).waitFor();
    const bytes=await api(`${base}/${note.id}/content`,other,{binary:true});assert.equal(bytes.toString(),'正式版本\r\n人工已保存');
    await until(async()=>JSON.stringify(await editor.locator('.cm-line').allTextContents())===JSON.stringify(['正式版本','人工已保存']));
    assert.equal(await sql(db,`SELECT count(*) FROM core.file_edit_lease WHERE node_id=${note.id} AND expires_at>clock_timestamp();`),'0');
    await page.screenshot({path:path.join(output,'agent-file-saved.png')});note=await api(`${base}/${note.id}`,owner);
  });
  await test('deterministic browser tools: cancel after local change keeps draft, releases lock and never uploads',async()=>{
    const before=await api(`${base}/${note.id}/content`,owner,{binary:true});
    const result=await page.evaluate(async({space,note,user})=>{
      const{api}=await import('/src/api.ts');const{fileTools}=await import('/src/agent/fileTools.ts');
      const abort=new AbortController(),events=[];
      const tools=fileTools({context:{user,workspace:{id:space.id,name:space.name}},signal:abort.signal,emit:e=>events.push(e),client:api,
        execute:async(_name,action)=>JSON.stringify(await action()),onLeaseLost:()=>abort.abort()});
      try{await tools.tools[0].invoke({nodeId:note.id});await tools.tools[1].invoke({oldText:'正式版本',newText:'取消后不上传'});abort.abort();
        let refused=false;try{await tools.tools[2].invoke({});}catch{refused=true;}return {refused,draft:events.findLast(e=>e.type==='draft')};
      }finally{await tools.dispose();}
    },{space,note,user:{id:owner.id,email:owner.email,displayName:owner.displayName}});
    assert.ok(result.refused&&result.draft.text.includes('取消后不上传'));assert.deepEqual(await api(`${base}/${note.id}/content`,owner,{binary:true}),before);
    const free=await grant(note,other);await release(note,free,other);
  });
  await test('browser expiry/renewal failure preserves local draft and refuses publication',async()=>{
    const before=await api(`${base}/${note.id}/content`,owner,{binary:true});
    const pending=page.evaluate(async({space,note,user})=>{
      const{api}=await import('/src/api.ts');const{fileTools}=await import('/src/agent/fileTools.ts');const abort=new AbortController(),events=[];
      const tools=fileTools({context:{user,workspace:{id:space.id,name:space.name}},signal:abort.signal,emit:e=>events.push(e),client:api,execute:async(_name,action)=>JSON.stringify(await action()),onLeaseLost:()=>abort.abort()});
      try{await tools.tools[0].invoke({nodeId:note.id});await tools.tools[1].invoke({oldText:'正式版本',newText:'失锁草稿'});window.agentLeaseReady=true;
        await new Promise(resolve=>abort.signal.addEventListener('abort',resolve,{once:true}));let refused=false;try{await tools.tools[2].invoke({});}catch{refused=true;}return{refused,state:events.findLast(e=>e.type==='draft')?.state};
      }finally{await tools.dispose();}
    },{space,note,user:{id:owner.id,email:owner.email,displayName:owner.displayName}});
    await page.waitForFunction(()=>window.agentLeaseReady===true);
    await sql(db,`UPDATE core.file_edit_lease SET expires_at=clock_timestamp()-interval '1 second' WHERE node_id=${note.id};`);
    assert.deepEqual(await pending,{refused:true,state:'lease-lost'});assert.deepEqual(await api(`${base}/${note.id}/content`,owner,{binary:true}),before);
  });
  await test('six business tools: new space, folder, text upload, rename, move and accepted invitation',async()=>{
    const result=await page.evaluate(async({space,user,email})=>{
      const{api}=await import('/src/api.ts');const{businessTools}=await import('/src/agent/businessTools.ts');
      const events=[],context={user,workspace:{id:space.id,name:space.name}};
      const tools=businessTools(context,new AbortController().signal,e=>events.push(e),api,async(_n,action)=>JSON.stringify(await action()));
      const call=async(name,args)=>JSON.parse(await tools.find(t=>t.name===name).invoke(args));
      const created=await call('create_workspace',{name:'工具创建空间',description:'真实业务工具功能验收'});
      const folder=await call('create_folder',{name:'资料',parentId:null});
      const file=await call('create_document',{name:'初稿.md',parentId:folder.id,content:'# 真实文档\n完整保存。\n'});
      const renamed=await call('rename_node',{nodeId:file.id,rowVersion:file.rowVersion,name:'完成.md'});
      const moved=await call('move_node',{nodeId:file.id,rowVersion:renamed.rowVersion,targetParentId:null});
      const invite=await call('invite_member',{email,role:'EDITOR'});
      // Exact repeated calls must reuse their result rather than create another invitation.
      const repeated=await call('invite_member',{email,role:'EDITOR'});
      return {created,folder,file,renamed,moved,invite,repeated,eventCount:events.filter(e=>e.type==='business-changed').length};
    },{space,user:{id:owner.id,email:owner.email,displayName:owner.displayName},email:other.email});
    assert.equal(result.eventCount,6);assert.deepEqual(result.invite,result.repeated);
    assert.ok(result.moved.moved);assert.equal(result.moved.name,'完成.md');assert.equal(result.moved.parentId,null);
    assert.equal(result.moved.rowVersion,result.file.rowVersion+2);
    const b=`/workspaces/${result.created.id}`;
    assert.ok((await api('/workspaces?limit=50&offset=0',owner)).some(w=>w.id===result.created.id));
    assert.equal((await api(`${b}/files/${result.file.id}/content`,owner,{binary:true})).toString(),'# 真实文档\n完整保存。\n');
    await api(`${b}/nodes?limit=20&afterId=0`,other,{expected:404,code:'WORKSPACE_NOT_FOUND'});
    await api(`/invitations/${result.invite.invitationId}/accept`,other,{method:'POST'});
    assert.ok((await api(`${b}/nodes?limit=20&afterId=0`,other)).some(n=>n.id===result.file.id));
    assert.equal(await sql(db,`SELECT count(*) FROM core.workspace_invitation WHERE workspace_id=${result.created.id};`),'1');
    report.businessWorkspaceId=result.created.id;
  });
  await test('business tools honor real role, version and file-lock restrictions',async()=>{
    const held=await grant(note);
    try {
      const results=await page.evaluate(async({space,note,token,user,viewerToken,viewerUser})=>{
        const{businessTools}=await import('/src/agent/businessTools.ts');const{ApiError}=await import('/src/api.ts');
        async function run(identity,bearer,calls){
          const client={currentUserId:()=>String(identity.id),request:async(path,options)=>{
            const response=await fetch('/api/v1'+path,{...options,headers:{Authorization:'Bearer '+bearer,'Content-Type':'application/json'}});
            const data=await response.json();if(!response.ok)throw new ApiError(data.code,response.status,'business failure');return data.data;
          }};
          const tools=businessTools({user:identity,workspace:space},new AbortController().signal,()=>{},client,async(_n,action)=>JSON.stringify(await action()));
          const result=[];for(const[name,args]of calls){try{await tools.find(t=>t.name===name).invoke(args);result.push('unexpected-success');}catch(e){result.push(e.code);}}return result;
        }
        return {editor:await run(user,token,[['rename_node',{nodeId:note.id,rowVersion:note.rowVersion,name:'locked.md'}],['move_node',{nodeId:note.id,rowVersion:note.rowVersion,targetParentId:null}]]),
          viewer:await run(viewerUser,viewerToken,[['create_folder',{name:'forbidden',parentId:null}],['invite_member',{email:'not-in-space@example.test',role:'EDITOR'}]])};
      },{space,note,token:owner.accessToken,user:{id:owner.id,email:owner.email,displayName:owner.displayName},viewerToken:viewer.accessToken,viewerUser:{id:viewer.id,email:viewer.email,displayName:viewer.displayName}});
      assert.deepEqual(results.editor,['FILE_EDIT_BUSY','FILE_EDIT_BUSY']);assert.deepEqual(results.viewer,['WORKSPACE_FORBIDDEN','WORKSPACE_FORBIDDEN']);
    } finally {await release(note,held);}
    const stale=await page.evaluate(async({space,note,user})=>{
      const{businessTools}=await import('/src/agent/businessTools.ts');const{api}=await import('/src/api.ts');
      const tools=businessTools({user,workspace:space},new AbortController().signal,()=>{},api,async(_n,action)=>JSON.stringify(await action()));
      try{await tools.find(t=>t.name==='rename_node').invoke({nodeId:note.id,rowVersion:note.rowVersion-1,name:'stale.md'});return 'unexpected-success';}catch(e){return e.code;}
    },{space,note,user:{id:owner.id,email:owner.email,displayName:owner.displayName}});
    assert.equal(stale,'DOCUMENT_VERSION_CONFLICT');
  });
  await test('real model creates folder and document, renames and moves it; UI and bytes agree',async()=>{
    await page.getByLabel('希望助手做什么？').fill('在当前空间根目录新建一个名为“助手产物”的文件夹。在其中创建“初稿.txt”，正文必须恰好是“业务工具验证成功”。然后将这个文件重命名为“验收.txt”，最后移动到空间根目录。按顺序做这四步，只使用工具返回的ID和版本，不需要创建新空间。');
    await page.getByRole('button',{name:'发送',exact:true}).click();
    await until(async()=>['本次执行完成','执行未完成'].includes(await page.locator('.agent-status').innerText()),140000);
    assert.equal(await page.locator('.agent-status').innerText(),'本次执行完成');
    const rootNodes=await api(`${nodes}?limit=100&afterId=0`,owner),created=rootNodes.find(n=>n.name==='验收.txt');
    assert.ok(created);assert.equal(created.parentId,null);assert.equal(created.rowVersion,2);
    assert.ok(rootNodes.some(n=>n.name==='助手产物'&&n.type==='FOLDER'));
    assert.equal((await api(`${base}/${created.id}/content`,owner,{binary:true})).toString(),'业务工具验证成功');
    await page.locator('.file-name[title="验收.txt"]').waitFor();
    await page.screenshot({path:path.join(output,'agent-business-tools.png')});
  });
  const Excel=require('exceljs'),docx=require('docx'),mammoth=require('mammoth');
  const book=new Excel.Workbook(),sheet=book.addWorksheet('数据');
  sheet.getCell('A1').value='商品';sheet.getCell('B1').value='数量';sheet.getCell('A2').value='钢笔';sheet.getCell('B2').value=5;
  sheet.getCell('C2').value={formula:'B2*2',result:10};book.addWorksheet('保留').getCell('A1').value='其他表原样保留';
  const officeFixtures={
    'agent-edit.docx':await docx.Packer.toBuffer(new docx.Document({sections:[{children:[new docx.Paragraph('原始标题'),new docx.Paragraph('原始正文'),new docx.Paragraph('保留标记Z9')]}]})),
    'agent-edit.xlsx':await book.xlsx.writeBuffer(),
  };
  for(const [name,bytes]of Object.entries(officeFixtures))await api(base,owner,{method:'POST',body:form(name,bytes),expected:201});
  const textFixtures={'agent-rewrite.md':'原始草稿\n重复重复\n','agent-rewrite.txt':'待改正文\n','agent-rewrite.csv':'编号,内容\n001,草稿\n'};
  for(const[name,bytes]of Object.entries(textFixtures))await api(base,owner,{method:'POST',body:form(name,bytes),expected:201});
  const requests=[
    ['agent-rewrite.md','把当前空间根目录的agent-rewrite.md完整改写成下面内容并保存：\n# 客户端改写\n这是重新撰写的完整文档。\n保留标记A7', '# 客户端改写\n这是重新撰写的完整文档。\n保留标记A7'],
    ['agent-edit.docx','修改当前空间根目录的agent-edit.docx并保存原文件：标题改为“客户端文档标题”，正文改成“这段文字由助手在客户端修改后上传。”，保留原有“保留标记Z9”。使用基础文档格式即可。',null],
    ['agent-edit.xlsx','修改当前空间根目录的agent-edit.xlsx并保存原文件：数据工作表B2的数量改为数值12。保留其他单元格、公式和其他工作表。不需要重新计算公式。',null],
  ];
  for(const[name,prompt,expected]of requests)await test(`real model natural task: lock, download, local write_file and upload existing ${name}`,async()=>{
    const before=(await api(`${nodes}?limit=100&afterId=0`,owner)).find(n=>n.name===name);
    const outcome=await page.evaluate(async({config,prompt,space,user})=>{
      const{runAgent}=await import('/src/agent/runtime.ts');const{api}=await import('/src/api.ts');const events=[];
      const result=await runAgent({config,prompt,context:{user,workspace:space},signal:new AbortController().signal,onEvent:e=>events.push(e),client:api});
      const saved=events.findLast(e=>e.type==='draft'&&e.state==='saved');
      return{status:result.status,tools:events.filter(e=>e.type==='tool'&&e.phase==='end').map(e=>e.name),savedId:saved?.fileId,
        original:saved?.original?Array.from(new Uint8Array(await saved.original.arrayBuffer())):null,
        localFile:saved?.blob?Array.from(new Uint8Array(await saved.blob.arrayBuffer())):null};
    },{config,prompt,space,user:{id:owner.id,email:owner.email,displayName:owner.displayName}});
    assert.equal(outcome.status,'completed');assert.equal(outcome.savedId,before.id);
    assert.ok(outcome.tools.includes('open_file_for_edit'));assert.ok(outcome.tools.includes('write_file'));assert.ok(outcome.tools.includes('save_file'));
    const metadata=await api(`${base}/${before.id}`,owner),bytes=await api(`${base}/${before.id}/content`,other,{binary:true});
    assert.equal(metadata.id,before.id);assert.equal(metadata.rowVersion,before.rowVersion+1);
    assert.equal(await sql(db,`SELECT count(*) FROM core.file_edit_lease WHERE node_id=${before.id} AND expires_at>clock_timestamp();`),'0');
    if(expected)assert.equal(bytes.toString().trim(),expected);
    else {
      assert.deepEqual(Buffer.from(outcome.original),Buffer.from(officeFixtures[name]));
      assert.deepEqual(Buffer.from(outcome.localFile),bytes);
      if(name.endsWith('.docx')){const parsed=await mammoth.extractRawText({buffer:bytes});for(const text of ['客户端文档标题','这段文字由助手在客户端修改后上传。','保留标记Z9'])assert.ok(parsed.value.includes(text));}
      else{const loaded=new Excel.Workbook();await loaded.xlsx.load(bytes);assert.equal(loaded.getWorksheet('数据').getCell('B2').value,12);assert.equal(loaded.getWorksheet('数据').getCell('C2').formula,'B2*2');assert.equal(loaded.getWorksheet('保留').getCell('A1').value,'其他表原样保留');}
    }
  });
  await test('TXT and CSV full client rewrites use the same lock and original-file upload path',async()=>{
    for(const[name,content]of [['agent-rewrite.txt','全新正文\n第二行'],['agent-rewrite.csv','编号,内容\n001,正式\n002,"包含,逗号"\n']]){
      const target=(await api(`${nodes}?limit=100&afterId=0`,owner)).find(n=>n.name===name);
      await page.evaluate(async({space,user,target,content})=>{
        const{fileTools}=await import('/src/agent/fileTools.ts');const{api}=await import('/src/api.ts');
        const controller=new AbortController(),session=fileTools({context:{user,workspace:space},signal:controller.signal,emit:()=>{},client:api,execute:async(_n,action)=>JSON.stringify(await action()),onLeaseLost:()=>controller.abort()});
        const invoke=async(name,args)=>JSON.parse(await session.tools.find(t=>t.name===name).invoke(args));
        try{await invoke('open_file_for_edit',{nodeId:target.id});await invoke('write_file',{content});const result=await invoke('save_file',{});if(!result.saved)throw new Error('Not saved');}finally{await session.dispose();}
      },{space,user:{id:owner.id,email:owner.email,displayName:owner.displayName},target,content});
      assert.equal((await api(`${base}/${target.id}/content`,other,{binary:true})).toString(),content);
    }
  });
  await test('delete succeeds after release and cleans lease rows',async()=>{
    await api(`${nodes}/${parent.id}?rowVersion=0`,owner,{method:'DELETE'});
    assert.equal(await sql(db,`SELECT count(*) FROM core.file_edit_lease WHERE node_id=${note.id};`),'0');
    await api(`${base}/${note.id}`,owner,{expected:404});
  });
  assert.deepEqual(pageErrors,[]);report.passed=true;
}catch(error){
  report.passed=false;report.failureType=error?.name;report.failureLocation=String(error?.stack||'').split('\n').filter(l=>l.includes('agent-file-journey.mjs:')).map(l=>l.trim()).join(' | ');
  // Never log provider/key-bearing raw errors. Capture only own app status and masked screenshot.
  if(page){report.uiStatus=await page.locator('.agent-status').textContent().catch(()=>null);await page.screenshot({path:path.join(output,'failure.png')}).catch(()=>{});}
  console.error('Functional journey failed at '+report.failureLocation);process.exitCode=1;
}finally{
  await browser?.close();for(const child of children.reverse()){if(child.exitCode===null){child.kill();await Promise.race([new Promise(r=>child.once('exit',r)),delay(10000)]);}await writeFile(path.join(output,child.label+'.log'),child.log.replaceAll(config.apiKey,'[redacted]').replaceAll(secret,'[redacted]'));}
  for(const c of containers.reverse())await wsl(['docker','rm','-f',c]).catch(()=>report.containerCleanupFailed=true);
  if(volumeCreated)await wsl(['docker','volume','rm',volume]).catch(()=>report.volumeCleanupFailed=true);
  if(dbCreated)await sql('postgres',`DROP DATABASE ${db} WITH (FORCE);`).catch(()=>report.databaseCleanupFailed=true);
  keeper?.stdin.end();keeper?.kill();await writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2));console.log('Report: '+output);
}
