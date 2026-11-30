export default async function(h) {
  const {assert,state,req,check,newPage,login,good,api,space,open,upload,codeEdit,until,snap,nodes,rows,content,sleep}=h;
  const runTag=state.tag+'-'+Date.now(); const a=await newPage('files'); await login(a,state.owner); await space(a);
  a.on('dialog',d=>d.accept());
  const Excel=req('exceljs'),docx=req('docx');
  const wb=new Excel.Workbook();wb.addWorksheet('预算').addRows([['项目','金额'],['原件',10]]);
  const fixtures=[['txt',Buffer.from('original')],['md',Buffer.from('# original')],['csv',Buffer.from('项目,金额\n原件,10')],
    ['xlsx',Buffer.from(await wb.xlsx.writeBuffer())],['docx',await docx.Packer.toBuffer(new docx.Document({sections:[{children:[new docx.Paragraph('original')]}]}))]];
  const editor=()=>a.locator('.file-editor:visible');
  async function edit(ext,value) {
    if(ext==='txt'||ext==='md') return codeEdit(a,value);
    const cell=ext==='docx'?editor().getByLabel('文档正文'):editor().locator('tbody input').first();
    await cell.click(); await until(async()=>ext==='docx'?await cell.getAttribute('contenteditable')==='true':await cell.getAttribute('readonly')===null);
    await cell.fill(value);
  }
  async function value(ext) {return ext==='docx'?editor().getByLabel('文档正文').innerText():ext==='txt'||ext==='md'?editor().locator('.cm-content').innerText():editor().locator('tbody input').first().inputValue();}
  for(const [ext,bytes]of fixtures) await check(`F-${ext} 刷新后显式恢复本地草稿并下载`,a,async()=>{
    const name=`恢复验证-${runTag}.${ext}`,n=await upload(a,name,bytes); state.files[name]=n;
    await open(a,name);await edit(ext,`未保存-${ext}-恢复成功`);await editor().getByText('本地草稿已保留',{exact:true}).waitFor();
    await a.reload();await space(a);await open(a,name);await editor().getByRole('button',{name:'恢复本地草稿'}).click();
    await until(async()=>(await value(ext)).includes(`未保存-${ext}`));
    const download=a.waitForEvent('download');await editor().getByRole('button',{name:'下载当前内容'}).click();assert.ok((await download).suggestedFilename().endsWith(ext));
    await snap(a,`draft-${ext}`);
    // Preserve drafts, release any HUMAN lease before subsequent navigation.
    await a.reload();await space(a);
    return {fileId:n.id,format:ext};
  });
  for(const ext of ['xlsx','docx']) await check(`O-${ext} 入库后丢回执不能再创建副本，核对可恢复`,a,async()=>{
    const name=`恢复验证-${runTag}.${ext}`,original=state.files[name];await open(a,name);await editor().getByRole('button',{name:'恢复本地草稿'}).click();
    let commits=0;const pattern=`**/workspaces/${state.workspace.id}/files`;
    const route=async r=>{if(r.request().method()==='POST'){const res=await r.fetch();assert.equal(res.status(),201);commits++;await r.abort();}else await r.continue();};
    await a.route(pattern,route);await editor().getByRole('button',{name:'另存编辑副本',exact:true}).click();
    await editor().getByRole('button',{name:'核对保存结果'}).waitFor();
    assert.equal(await editor().getByRole('button',{name:'另存编辑副本',exact:true}).isDisabled(),true);
    await snap(a,`uncertain-${ext}`);await a.unroute(pattern,route);
    // Reload must also retain the uncertainty guard and deterministic target.
    await a.reload();await space(a);await open(a,name);await editor().getByRole('button',{name:'恢复本地草稿'}).click();
    assert.equal(await editor().getByRole('button',{name:'另存编辑副本',exact:true}).isDisabled(),true);
    await editor().getByRole('button',{name:'核对保存结果'}).click();
    await until(async()=>(await a.locator('[role=tab][aria-selected=true]').innerText()).includes('-编辑副本-'));
    const copies=rows(await nodes(a)).filter(n=>n.name.startsWith(name.slice(0,-ext.length-1)+'-编辑副本-') && n.name.endsWith('.'+ext));
    assert.equal(copies.length,1);assert.equal(commits,1);assert.deepEqual(Buffer.from(await content(a,original.id)),fixtures.find(f=>f[0]===ext)[1]);
    await snap(a,`verified-${ext}`);return {copies:copies.length,commits};
  });
  await check('O-before 请求未到达服务器时核对后可使用同一目标重试',a,async()=>{
    const n=await upload(a,`未送达-${runTag}.xlsx`,fixtures[3][1]);await open(a,n.name);await edit('xlsx','没有送达也应能重试');
    const pattern=`**/workspaces/${state.workspace.id}/files`,route=r=>r.request().method()==='POST'?r.abort():r.continue();
    await a.route(pattern,route);await editor().getByRole('button',{name:'另存编辑副本'}).click();await editor().getByRole('button',{name:'核对保存结果'}).waitFor();await a.unroute(pattern,route);
    await editor().getByRole('button',{name:'核对保存结果'}).click();await until(async()=>!await editor().getByRole('button',{name:'另存编辑副本'}).isDisabled());
    await editor().getByRole('button',{name:'另存编辑副本'}).click();await until(async()=>(await a.locator('[role=tab][aria-selected=true]').innerText()).includes('-编辑副本-'));
    assert.equal(rows(await nodes(a)).filter(f=>f.name.startsWith(`未送达-${runTag}-编辑副本-`)).length,1);
  });
  await check('D-owner 草稿按账号隔离，退出重登录后原账号可取回',a,async()=>{
    await a.getByRole('button',{name:'退出登录',exact:true}).click();await login(a,state.editor);
    assert.equal(await a.locator('.local-drafts').count(),0);await a.getByRole('button',{name:'退出登录',exact:true}).click();await login(a,state.owner);
    await a.locator('.local-drafts summary').waitFor();await snap(a,'drafts-after-login');
  });
  await check('D-permission 被移出空间后本地草稿可导出但上传权限不恢复',a,async()=>{
    const b=await newPage('removed');await login(b,state.editor);await space(b);await open(b,'边界.txt');await codeEdit(b,'撤权后必须保留');
    await b.locator('.file-editor:visible').getByText('本地草稿已保留',{exact:true}).waitFor();await good(a,`/workspaces/${state.workspace.id}/members/${state.editor.id}`,'DELETE');
    await b.getByRole('button',{name:'成员与权限',exact:true}).click();await until(async()=>await b.locator('.file-editor').count()===0);
    await b.locator('.local-drafts summary').click();const d=b.waitForEvent('download');await b.getByRole('button',{name:'下载草稿',exact:true}).click();assert.ok((await d).suggestedFilename().endsWith('.txt'));
    assert.equal((await api(b,`/workspaces/${state.workspace.id}/nodes`)).status,404);await snap(b,'draft-after-permission-loss');
    const inv=await good(a,`/workspaces/${state.workspace.id}/invitations`,'POST',{email:state.editor.email,role:'EDITOR',expiresInHours:24});await good(b,`/invitations/${inv.id}/accept`,'POST');
  });
}
