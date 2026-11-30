export default async function(h){const {state,persist,newPage,register,login,good,space,createNode,upload,check}=h;
const a=await newPage('owner'),b=await newPage('editor'),c=await newPage('viewer');
await register(a,state.owner);await register(b,state.editor);await register(c,state.viewer);await login(a,state.owner);await login(b,state.editor);await login(c,state.viewer);
for(const [p,u] of [[a,state.owner],[b,state.editor],[c,state.viewer]])u.id=await p.evaluate(async()=>(await import('/src/api.ts')).api.currentUserId());
state.spaceName='补漏验收-'+state.tag;state.workspace=await good(a,'/workspaces','POST',{name:state.spaceName});state.privateWorkspace=await good(a,'/workspaces','POST',{name:'仅甲可见-'+state.tag});
for(const [p,u,role] of [[b,state.editor,'EDITOR'],[c,state.viewer,'VIEWER']]){const inv=await good(a,`/workspaces/${state.workspace.id}/invitations`,'POST',{email:u.email,role,expiresInHours:24});await good(p,`/invitations/${inv.id}/accept`,'POST');}
await a.reload();await space(a);state.files={};state.files['边界.txt']=await upload(a,'边界.txt',Buffer.from('服务器原始内容'));state.files['待删除.txt']=await upload(a,'待删除.txt',Buffer.from('删除前的内容'));await createNode(a,'DOCUMENT','会话边界.md');state.document=(await good(a,`/workspaces/${state.workspace.id}/nodes`)).find(n=>n.name==='会话边界.md');
state.privateNode=await good(a,`/workspaces/${state.privateWorkspace.id}/nodes`,'POST',{name:'私人文档',type:'DOCUMENT',parentId:null});await persist();console.log('SEEDED three isolated accounts, two workspaces, files and Yjs document');}
