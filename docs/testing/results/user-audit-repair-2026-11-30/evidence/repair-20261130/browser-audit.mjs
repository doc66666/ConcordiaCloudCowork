import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {createRequire} from 'node:module';
import {fileURLToPath} from 'node:url';
const req=createRequire(new URL('../../package.json',import.meta.url));
const {chromium}=req('D:/Beyond-the-Scroll/.local/node_modules/playwright-core');
const out=path.dirname(fileURLToPath(import.meta.url));
const base='http://127.0.0.1:5173';
const phase=process.argv[2]||'flows';
const stateFile=path.join(out,'fixtures.json');
let state=JSON.parse(await fs.readFile(stateFile,'utf8').catch(()=>'{}'));
state.tag??='audit'+Date.now().toString(36); state.password='Audit-Nov30-2026!';
state.owner??={name:'审计甲',email:`${state.tag}.a@example.com`};
state.editor??={name:'审计乙',email:`${state.tag}.b@example.com`};
state.viewer??={name:'审计丙',email:`${state.tag}.c@example.com`};
state.outsider??={name:'审计外部',email:`${state.tag}.d@example.com`};
const persist=()=>fs.writeFile(stateFile,JSON.stringify(state,null,2));
await persist();
const browser=await chromium.launch({headless:true,executablePath:'C:/Users/51487/AppData/Local/ms-playwright/chromium-1217/chrome-win64/chrome.exe'});
const results=[],errors=[],pages={}; let current='setup';
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function until(fn,ms=16000){let last;const end=Date.now()+ms;while(Date.now()<end){try{const x=await fn();if(x)return x;}catch(e){last=e;}await sleep(180);}throw last??new Error('Condition did not become true');}
async function snap(p,name){if(!p)return;await p.screenshot({path:path.join(out,`${phase}-${name}.png`),fullPage:true});await fs.writeFile(path.join(out,`${phase}-${name}.txt`),(await p.locator('body').innerText()).slice(0,24000));}
async function check(name,p,fn){if(process.env.AUDIT_SKIP?.split(',').includes(name.split(' ')[0]))return;current=name;const start=Date.now();console.log('RUN '+name);try{let detail=await fn();results.push({name,status:'PASS',ms:Date.now()-start,detail});console.log('PASS '+name);}catch(e){results.push({name,status:'FAIL',ms:Date.now()-start,error:String(e.stack||e).slice(0,5500)});console.log('FAIL '+name+' '+e.message);await snap(p,`${String(results.length).padStart(2,'0')}-FAIL`).catch(()=>{});}await fs.writeFile(path.join(out,`${phase}-results.json`),JSON.stringify({phase,results,errors},null,2));}
async function newPage(who){const c=await browser.newContext({viewport:{width:1440,height:1000},locale:'zh-CN'});const p=await c.newPage();p.setDefaultTimeout(12000);p.on('pageerror',e=>errors.push({case:current,kind:'pageerror',message:e.message}));p.on('response',r=>{if(r.status()>=400&&r.url().includes('/api/'))errors.push({case:current,kind:'http',status:r.status(),url:r.url().replace(base,'').replace(/([?&](?:leaseToken|ticket|token)=)[^&]+/g,'$1[redacted]')});});pages[who]=p;await p.goto(base);return p;}
async function login(p,u){await p.getByLabel('邮箱',{exact:true}).fill(u.email);await p.getByLabel('密码',{exact:true}).fill(state.password);await p.getByRole('button',{name:'登录并进入空间',exact:true}).click();await p.getByRole('button',{name:'退出登录',exact:true}).waitFor();}
async function register(p,u){await p.getByRole('button',{name:'没有账号？注册',exact:true}).click();await p.getByLabel('显示名称',{exact:true}).fill(u.name);await p.getByLabel('邮箱',{exact:true}).fill(u.email);await p.getByLabel('密码',{exact:true}).fill(state.password);await p.getByRole('button',{name:'注册账号',exact:true}).click();await p.getByText('注册成功，请登录。邮箱已为你保留。',{exact:true}).waitFor();}
async function api(p,url,method='GET',body){return p.evaluate(async({url,method,body})=>{const {api}=await import('/src/api.ts');try{return {ok:true,data:await api.request(url,{method,...(body===undefined?{}:{body:JSON.stringify(body)})})};}catch(e){return {ok:false,status:e.status,code:e.code,message:e.message};}},{url,method,body});}
async function good(p,url,method='GET',body){const r=await api(p,url,method,body);assert.equal(r.ok,true,JSON.stringify(r));return r.data;}
async function space(p){await p.locator('.space-nav button').filter({hasText:state.spaceName}).click();await p.getByRole('button',{name:'刷新目录',exact:true}).waitFor();}
async function files(p){await p.getByRole('button',{name:'空间文件',exact:true}).click();await p.getByRole('button',{name:'刷新目录',exact:true}).waitFor();}
async function nodes(p){return good(p,`/workspaces/${state.workspace.id}/nodes?limit=100`);}
function rows(d){return Array.isArray(d)?d:(d.items??d.nodes??d.records??[]);}
async function open(p,name){await p.locator(`button.file-name[title="${name}"]`).click();await p.locator('[role=tab][aria-selected=true]').filter({hasText:name}).waitFor();}
async function createNode(p,type,name){await p.getByRole('button',{name:type==='FOLDER'?'新建文件夹':'新建文档',exact:true}).click();const d=p.getByRole('dialog');await d.getByLabel('名称',{exact:true}).fill(name);await d.getByRole('button',{name:'保存',exact:true}).click();await d.waitFor({state:'hidden'});await p.locator(`button.file-name[title="${name}"]`).waitFor();}
async function invite(p,u,role='EDITOR'){await p.getByRole('button',{name:'邀请成员',exact:true}).click();const d=p.getByRole('dialog');await d.getByLabel('成员邮箱').fill(u.email);await d.getByLabel('加入后的角色').selectOption(role);await d.getByRole('button',{name:'发送邀请',exact:true}).click();await d.getByText('邀请已创建',{exact:true}).waitFor();await d.getByRole('button',{name:'完成',exact:true}).click();}
async function chat(p){await p.getByRole('button',{name:'聊天与邀请',exact:true}).click();await p.getByLabel('发起私聊').waitFor();}
async function privateChat(p,u){await p.getByLabel('发起私聊').fill(u.email);await p.getByRole('button',{name:'开始聊天',exact:true}).click();await p.getByRole('textbox',{name:'消息正文'}).waitFor();}
async function upload(p,name,buffer,mimeType='application/octet-stream'){const response=p.waitForResponse(r=>r.url().includes(`/workspaces/${state.workspace.id}/files`)&&r.request().method()==='POST');await p.getByLabel('上传文件',{exact:true}).setInputFiles({name,mimeType,buffer:Buffer.from(buffer)});const r=await response;assert.equal(r.status(),201,await r.text());await p.locator(`button.file-name[title="${name}"]`).waitFor();return (await r.json()).data;}
async function codeEdit(p,content){await p.bringToFront();const e=p.locator('.file-editor:visible .cm-content');await e.click();await until(async()=>await e.getAttribute('contenteditable')==='true');await e.press('ControlOrMeta+A');await p.keyboard.insertText(content);}
async function content(p,id){return p.evaluate(async({wid,id})=>{const {api}=await import('/src/api.ts');const b=await api.request(`/workspaces/${wid}/files/${id}/content`,{},true);return Array.from(new Uint8Array(await b.arrayBuffer()));},{wid:state.workspace.id,id});}
try {const mod=await import(`./phase-${phase}.mjs`);await mod.default({assert,fs,path,req,out,base,state,persist,browser,results,errors,sleep,until,snap,check,newPage,login,register,api,good,space,files,nodes,rows,open,createNode,invite,chat,privateChat,upload,codeEdit,content});
}catch(e){console.error('FATAL',e);results.push({name:'phase setup',status:'BLOCKED',error:String(e.stack)});}
finally{await persist();await fs.writeFile(path.join(out,`${phase}-results.json`),JSON.stringify({phase,results,errors},null,2));await browser.close();console.log(JSON.stringify({phase,passed:results.filter(r=>r.status==='PASS').length,failed:results.filter(r=>r.status==='FAIL').length,blocked:results.filter(r=>r.status==='BLOCKED').length}));}
