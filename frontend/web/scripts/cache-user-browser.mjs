// Functional regression only: UI registration, invitation cards, chat, roles and logout.
// Creates isolated accounts/workspace. No production credentials or existing user data.
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { mkdir, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const require=createRequire(import.meta.url);
const {chromium}=require(process.env.PLAYWRIGHT_MODULE||'playwright');
const base=process.env.AGENT_READ_BASE_URL;if(!base)throw new Error('Set AGENT_READ_BASE_URL');
const output=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'../test-results/cache-user-browser');await mkdir(output,{recursive:true});
const report={base,sourceCommit:process.env.TEST_SOURCE_COMMIT,loadTest:false,cases:[],screenshots:[],pageErrors:[]};
const browser=await chromium.launch({headless:true,...(process.env.AGENT_CHROMIUM?{executablePath:process.env.AGENT_CHROMIUM}:{})});
const tag='cache-'+Date.now().toString(36),password='Fixture!'+crypto.randomUUID();const sessions=new WeakMap();let a,b,space;
async function until(fn,timeout=30000){const end=Date.now()+timeout;while(Date.now()<end){if(await fn())return;await new Promise(r=>setTimeout(r,200));}throw new Error('Condition timed out');}
async function api(p,url,method='GET',body,token=sessions.get(p)?.accessToken){return p.evaluate(async({url,method,body,token})=>{const r=await fetch('/api/v1'+url,{method,headers:{Authorization:'Bearer '+token,...(body===undefined?{}:{'Content-Type':'application/json'})},body:body===undefined?undefined:JSON.stringify(body)});return{status:r.status,json:await r.json()};},{url,method,body,token});}
async function good(p,url,method='GET',body){const r=await api(p,url,method,body);assert.ok(r.status<300,`${method} ${url}: ${r.status} ${r.json.code}`);return r.json.data;}
async function shot(p,name){await p.screenshot({path:path.join(output,name),fullPage:true,animations:'disabled'});report.screenshots.push(name);}
async function check(name,fn){console.log('RUN '+name);try{await fn();report.cases.push({name,status:'PASS'});console.log('PASS '+name);}catch(e){report.cases.push({name,status:'FAIL',error:String(e.stack)});throw e;}}
async function register(label){const context=await browser.newContext({viewport:{width:1440,height:1000},locale:'zh-CN'});const p=await context.newPage();p.setDefaultTimeout(30000);
 p.on('pageerror',e=>report.pageErrors.push({label,message:e.message}));p.on('response',async r=>{if(/\/auth\/(login|refresh)$/.test(r.url())&&r.ok()){const x=await r.json().catch(()=>null);if(x?.data?.accessToken)sessions.set(p,x.data);}});
 await p.goto(base);await p.getByRole('button',{name:'没有账号？注册',exact:true}).click();await p.getByLabel('显示名称',{exact:true}).fill('缓存验收'+label);
 await p.getByLabel('邮箱',{exact:true}).fill(`${tag}.${label}@example.com`);await p.getByLabel('密码',{exact:true}).fill(password);await p.getByRole('button',{name:'注册账号',exact:true}).click();
 await p.getByRole('button',{name:'登录并进入空间',exact:true}).waitFor();await p.getByLabel('密码',{exact:true}).fill(password);await p.getByRole('button',{name:'登录并进入空间',exact:true}).click();
 await p.getByRole('button',{name:'退出登录',exact:true}).waitFor();await until(()=>sessions.has(p));return p;}
async function choose(p){await p.reload();await p.locator('.space-nav button').filter({hasText:space.name}).click();await p.getByRole('button',{name:'刷新目录',exact:true}).waitFor();}
async function chat(p){await p.getByRole('button',{name:'聊天与邀请',exact:true}).click();await p.getByLabel('发起私聊',{exact:true}).waitFor();}
async function send(p,text){await p.getByPlaceholder('输入文本消息（最多 4000 字）').fill(text);await p.getByRole('button',{name:'发送',exact:true}).click();}
async function role(value){await a.getByRole('button',{name:'成员与权限',exact:true}).click();await a.getByRole('button',{name:`修改用户 ${sessions.get(b).id} 的角色`,exact:true}).click();await a.getByRole('dialog',{name:'修改成员角色',exact:true}).getByRole('combobox').selectOption(value);await a.getByRole('button',{name:'保存角色',exact:true}).click();await until(async()=>!(await a.getByRole('dialog').count()));}
try{
 await check('UI registration/login and new workspace are immediately usable',async()=>{
  a=await register('A');b=await register('B');await a.getByRole('button',{name:'新建空间',exact:true}).click();await a.getByLabel('空间名称',{exact:true}).fill('缓存用户验收-'+tag);
  await a.getByRole('button',{name:'创建空间',exact:true}).click();await a.getByRole('button',{name:'刷新目录',exact:true}).waitFor();
  const spaces=await good(a,'/workspaces');space=(Array.isArray(spaces)?spaces:spaces.items).find(x=>x.name==='缓存用户验收-'+tag);assert.ok(space);
  for(let i=0;i<2;i++)assert.ok((await api(b,`/workspaces/${space.id}`)).status>=400);
 });
 await check('UI invitation card acceptance replaces previously absent membership',async()=>{
  await a.getByRole('button',{name:'邀请成员',exact:true}).click();await a.getByLabel('成员邮箱',{exact:true}).fill(sessions.get(b).email);await a.getByRole('button',{name:'发送邀请',exact:true}).click();await a.getByRole('button',{name:'完成',exact:true}).click();
  await chat(b);await b.getByRole('button',{name:new RegExp('缓存验收A')}).click();await b.getByRole('button',{name:'接受邀请',exact:true}).click();
  await until(async()=>{const r=await api(b,`/workspaces/${space.id}`);return r.status===200&&r.json.data.currentUserRole==='EDITOR';});await shot(b,'01-invitation-accepted.png');
 });
 await check('Private and workspace chat work after cached membership changes',async()=>{
  await send(b,'私聊检查-'+tag);await chat(a);await a.getByRole('button',{name:new RegExp('缓存验收B')}).click();await a.getByText('私聊检查-'+tag,{exact:true}).waitFor();
  await send(a,'回复检查-'+tag);await b.getByText('回复检查-'+tag,{exact:true}).waitFor();
  await choose(b);await chat(b);await b.getByRole('button',{name:'进入空间群聊',exact:true}).click();await send(b,'群聊检查-'+tag);
  await a.getByRole('button',{name:'进入空间群聊',exact:true}).click();await a.getByText('群聊检查-'+tag,{exact:true}).waitFor();await shot(a,'02-workspace-chat.png');
 });
 await check('Role changes immediately affect cached reads and authoritative writes',async()=>{
  await good(b,`/workspaces/${space.id}`);await role('VIEWER');assert.equal((await good(b,`/workspaces/${space.id}`)).currentUserRole,'VIEWER');
  const denied=await api(b,`/workspaces/${space.id}/nodes`,'POST',{parentId:null,name:'denied.txt',type:'DOCUMENT'});assert.equal(denied.status,403);
  await shot(a,'03-viewer-permissions.png');await role('EDITOR');const node=await good(b,`/workspaces/${space.id}/nodes`,'POST',{parentId:null,name:'allowed.txt',type:'DOCUMENT'});assert.ok(node.id);
 });
 await check('Member removal denies previously cached access while private chat survives',async()=>{
  await good(b,`/workspaces/${space.id}`);await a.getByRole('button',{name:`移除用户 ${sessions.get(b).id}`,exact:true}).click();await a.getByRole('button',{name:'确认移除',exact:true}).click();await until(async()=>!(await a.getByRole('dialog').count()));
  assert.ok((await api(b,`/workspaces/${space.id}`)).status>=400);assert.ok((await api(b,`/chat/workspaces/${space.id}`,'POST')).status>=400);
  await b.reload();await chat(b);await b.getByRole('button',{name:new RegExp('缓存验收A')}).click();await send(b,'移出后私聊-'+tag);
  await chat(a);await a.getByRole('button',{name:new RegExp('缓存验收B')}).click();await a.getByText('移出后私聊-'+tag,{exact:true}).waitFor();await shot(a,'04-revoked-still-private-chat.png');
 });
 await check('Logout revokes previous JWT and workspace archive removes visibility',async()=>{
  const old=sessions.get(b).accessToken;await b.getByRole('button',{name:'退出登录',exact:true}).click();await b.getByRole('button',{name:'登录并进入空间',exact:true}).waitFor();assert.equal((await api(b,'/workspaces','GET',undefined,old)).status,401);
  await good(a,`/workspaces/${space.id}`);await good(a,`/workspaces/${space.id}`,'DELETE');assert.ok((await api(a,`/workspaces/${space.id}`)).status>=400);space=null;await a.reload();await a.getByRole('button',{name:'退出登录',exact:true}).waitFor();await shot(a,'05-archived-space.png');
 });
 assert.deepEqual(report.pageErrors,[]);
}catch(e){report.error=String(e.stack);if(a)await shot(a,'failure.png').catch(()=>{});process.exitCode=1;}
finally{
 if(a&&space)try{await good(a,`/workspaces/${space.id}`,'DELETE');}catch(e){report.cleanupError=String(e.message);process.exitCode=1;}
 await writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2));await browser.close();console.log(JSON.stringify({passed:report.cases.filter(x=>x.status==='PASS').length,failed:report.cases.filter(x=>x.status==='FAIL').length,output}));
}
