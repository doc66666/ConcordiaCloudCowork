export default async function(h){
 const {assert,state,check,newPage,login,good,api,open,until,snap,chat,space}=h;
 const a=await newPage('archive-owner'),b=await newPage('archive-editor');
 await b.addInitScript(()=>{const W=window.WebSocket;window.WebSocket=class extends W{constructor(url,...args){const u=new URL(url);if(u.pathname==='/realtime')u.port='8084';super(u.href,...args);}};});await b.reload();
 await login(a,state.owner);await login(b,state.editor);
 const ws=await good(a,'/workspaces','POST',{name:'归档修复验证-'+Date.now()});
 const invitation=await good(a,`/workspaces/${ws.id}/invitations`,'POST',{email:state.editor.email,role:'EDITOR',expiresInHours:24});await good(b,`/invitations/${invitation.id}/accept`,'POST');
 const doc=await good(a,`/workspaces/${ws.id}/nodes`,'POST',{name:'双节点归档文档',type:'DOCUMENT',parentId:null});
 let archivedAt=0;const closes=[];
 for(const [key,p]of [['a',a],['b',b]]){p.on('websocket',s=>{if(s.url().includes('/realtime'))s.on('close',()=>closes.push({peer:key,ms:Date.now()-archivedAt}));});await p.reload();await p.locator('.space-nav button').filter({hasText:ws.name}).click();await open(p,doc.name);await until(async()=>await p.locator('.document-editor:visible .cm-content').getAttribute('contenteditable')==='true');}
 const c=await b.context().newPage();await c.goto('http://127.0.0.1:5173');await c.locator('.space-nav button').filter({hasText:ws.name}).click();await chat(c);await c.getByRole('button',{name:'进入空间群聊',exact:true}).click();await c.getByRole('heading',{name:'空间群聊',exact:true}).waitFor();
 await check('W-sync 双人跨节点协作、光标和聊天正常',a,async()=>{
   await a.bringToFront();await a.locator('.document-editor:visible .cm-content').click();await a.keyboard.insertText('甲的正文，归档之后也可导出。');
   await until(async()=>(await b.locator('.document-editor:visible .cm-content').innerText()).includes('甲的正文'));
   await b.bringToFront();await b.locator('.document-editor:visible .cm-content').click();await b.keyboard.insertText('乙的补充。');
   await until(async()=>(await a.locator('.document-editor:visible .cm-content').innerText()).includes('乙的补充'));
   await c.getByLabel('消息正文').fill('归档前群聊正常');await c.getByRole('button',{name:'发送',exact:true}).click();await c.getByText('归档前群聊正常',{exact:true}).waitFor();await snap(a,'two-node-edit');await snap(b,'two-node-peer');
 });
 await check('W-archive 归档经MQ迅速关闭两个节点的连接并保留正文',a,async()=>{
   archivedAt=Date.now();await good(a,`/workspaces/${ws.id}`,'DELETE');await until(()=>closes.length>=2,10000);
   assert.ok(closes.every(c=>c.ms<10000));for(const p of[a,b]){assert.equal(await p.locator('.document-editor:visible .cm-content').getAttribute('contenteditable'),'false');assert.match(await p.locator('.document-editor:visible .cm-content').innerText(),/甲的正文/);}
   assert.ok([403,404].includes((await api(b,`/documents/${doc.id}/ws-tickets`,'POST',{deviceId:crypto.randomUUID(),clientInstanceId:crypto.randomUUID()})).status));
   await snap(a,'archive-revoked-owner');await snap(b,'archive-revoked-member');return {workspaceId:ws.id,documentId:doc.id,closes};
 });
 await check('W-chat 归档停止群聊且不影响其他空间',c,async()=>{
   await c.getByText('已停止同步。请重新确认空间权限后再打开。',{exact:true}).waitFor({timeout:18000});assert.equal(await c.getByRole('button',{name:'发送',exact:true}).isDisabled(),true);
   await a.reload();await space(a);assert.equal((await api(a,`/workspaces/${state.workspace.id}/nodes`)).ok,true);await snap(c,'archived-chat-stopped');
 });
}
