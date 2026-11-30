export default async function(h){const {assert,fs,path,out,state,check,newPage,login,good,api,space,open,upload,until,snap}=h;
 const config=JSON.parse(await fs.readFile('D:/ConcordiaCloudCowork/.secrets/agent-test.json','utf8'));
 const a=await newPage('agent');await login(a,state.owner);await space(a);const file=await upload(a,'Agent恢复-'+Date.now()+'.txt',Buffer.from('原始内容'));await open(a,file.name);
 await a.getByRole('button',{name:'空间助手',exact:true}).click();await until(()=>a.getByLabel('当前 Agent 会话').isEnabled());
 await a.locator('.agent-settings').evaluate(e=>e.open=true);await a.getByLabel('Agent API 地址').fill(config.baseUrl);await a.getByLabel('Agent 模型名称').fill(config.model);await a.getByLabel('Agent API Key').fill(config.apiKey);await a.locator('.agent-settings').evaluate(e=>e.open=false);
 let calls=0;await a.route(config.baseUrl.replace(/\/$/,'')+'/**',r=>r.request().method()==='POST'&&++calls>6?r.abort():r.continue());
 await check('G-draft 真实模型编辑后强制退出，原账号可下载Agent草稿',a,async()=>{
   let arrived=false,release;const pattern=`**/workspaces/${state.workspace.id}/files/${file.id}/content?**`;
   const route=async r=>{if(r.request().method()==='PUT'){arrived=true;await new Promise(resolve=>release=resolve);await r.abort().catch(()=>{});}else await r.continue();};
   await a.route(pattern,route);await a.getByLabel('希望助手做什么？').fill(`只编辑当前文件 ${file.name} (nodeId=${file.id})。先open_file_for_edit，再write_file把全文写成“Agent未保存草稿需恢复”，再save_file。不要操作其他文件。`);await a.locator('#agent-panel').getByRole('button',{name:'发送',exact:true}).click();
   try {await until(()=>arrived,60000);
     const request=a.waitForRequest(r=>r.url().endsWith('/auth/me'));await good(a,'/auth/me');const token=(await request).headers().authorization;
     const status=await a.evaluate(async token=>(await fetch('/api/v1/auth/logout',{method:'POST',headers:{Authorization:token}})).status,token);assert.equal(status,200);
     release();await api(a,'/auth/me');await a.getByRole('button',{name:'登录并进入空间',exact:true}).waitFor();await login(a,state.owner);
     await a.locator('.local-drafts summary').click();const row=a.locator('.local-drafts > div').filter({hasText:file.name});await row.waitFor();
     const d=a.waitForEvent('download');await row.getByRole('button',{name:'下载草稿'}).click();const download=await d;const data=await fs.readFile(await download.path());assert.match(data.toString('utf8'),/Agent未保存草稿需恢复/);
     const current=await a.evaluate(async({id,wid})=>{const {api}=await import('/src/api.ts');return (await api.download(`/workspaces/${wid}/files/${id}/content`)).text();},{id:file.id,wid:state.workspace.id});assert.equal(current,'原始内容');
     await snap(a,'agent-draft-after-forced-logout');return {modelCalls:calls,draftRecovered:true,originalUnchanged:true};
   }finally{release?.();await a.unroute(pattern,route);}
 });
}
