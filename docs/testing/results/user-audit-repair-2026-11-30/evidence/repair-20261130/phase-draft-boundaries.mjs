export default async function(h){const {assert,fs,path,out,state,req,check,newPage,login,good,api,space,open,upload,codeEdit,until,snap}=h;
 const a=await newPage('boundary-owner'),b=await newPage('boundary-editor');await login(a,state.owner);await login(b,state.editor);await space(a);await space(b);
 const Excel=req('exceljs'),docx=req('docx'),book=new Excel.Workbook();book.addWorksheet('Sheet1').addRow(['original']);
 const examples=[['txt',Buffer.from('original')],['md',Buffer.from('# original')],['csv',Buffer.from('original,2')],['xlsx',Buffer.from(await book.xlsx.writeBuffer())],['docx',await docx.Packer.toBuffer(new docx.Document({sections:[{children:[new docx.Paragraph('original')]}]}))]];
 const created=[];for(const [ext,buffer]of examples){const file=await upload(a,'边界恢复-'+Date.now()+'.'+ext,buffer);created.push({ext,...file});}
 await b.reload();await space(b);
 for(const f of created){await open(b,f.name);const e=b.locator('.file-editor:visible');if(['txt','md'].includes(f.ext))await codeEdit(b,`边界草稿-${f.ext}`);else{const input=f.ext==='docx'?e.getByLabel('文档正文'):e.locator('tbody input').first();await input.click();await until(async()=>f.ext==='docx'?await input.getAttribute('contenteditable')==='true':await input.getAttribute('readonly')===null);await input.fill(`边界草稿-${f.ext}`);}await e.getByText('本地草稿已保留',{exact:true}).waitFor();}
 async function checkExports(){const details=b.locator('.local-drafts');if(!await details.evaluate(e=>e.open))await details.locator('summary').click();
   for(const f of created){const d=b.waitForEvent('download');await details.locator(':scope > div').filter({hasText:f.name}).getByRole('button',{name:'下载草稿'}).click();const bytes=await fs.readFile(await (await d).path());
    let text;if(f.ext==='xlsx'){const wb=new Excel.Workbook();await wb.xlsx.load(bytes);text=wb.worksheets[0].getCell('A1').text;}else if(f.ext==='docx')text=(await req('mammoth').extractRawText({buffer:bytes})).value;else text=bytes.toString('utf8');assert.match(text,new RegExp('边界草稿-'+f.ext));
   }
 }
 await check('D-five-auth 五格式草稿强制登录失效后均可由原账号导出',b,async()=>{
   await good(b,'/auth/logout','POST');assert.equal((await api(b,'/auth/me')).ok,false);await b.getByRole('button',{name:'登录并进入空间',exact:true}).waitFor();await login(b,state.editor);await checkExports();await snap(b,'five-formats-after-session-expiry');
 });
 await check('D-five-membership 五格式草稿被移出空间后仍可导出',b,async()=>{
   await space(b);await open(b,created[0].name);await b.locator('.file-editor:visible').getByRole('button',{name:'恢复本地草稿'}).click();
   await good(a,`/workspaces/${state.workspace.id}/members/${state.editor.id}`,'DELETE');await b.getByRole('button',{name:'成员与权限',exact:true}).click();await until(async()=>await b.locator('.file-editor').count()===0);await checkExports();await snap(b,'five-formats-after-membership-loss');
   const inv=await good(a,`/workspaces/${state.workspace.id}/invitations`,'POST',{email:state.editor.email,role:'EDITOR',expiresInHours:24});await good(b,`/invitations/${inv.id}/accept`,'POST');
 });
 await check('D-storage 本地存储失败明确告知并保留内存下载',a,async()=>{
   await open(a,created[0].name);await a.evaluate(()=>{window.__oldIdbOpen=indexedDB.open;indexedDB.open=function(){throw new DOMException('测试存储不可用','QuotaExceededError');};});
   try{await codeEdit(a,'存储失败仍需导出');await a.locator('.file-editor:visible').getByText(/本地草稿未能落盘/).waitFor();
    assert.equal(await a.locator('.file-editor:visible').getByText('本地草稿已保留',{exact:true}).count(),0);
    const d=a.waitForEvent('download');await a.locator('.file-editor:visible').getByRole('button',{name:'下载当前内容'}).click();assert.match((await fs.readFile(await(await d).path())).toString('utf8'),/存储失败仍需导出/);await snap(a,'storage-failure-visible');
   }finally{await a.evaluate(()=>indexedDB.open=window.__oldIdbOpen);}
 });
}
