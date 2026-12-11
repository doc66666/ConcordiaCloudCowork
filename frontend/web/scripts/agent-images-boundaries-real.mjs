// Additional real-browser / real-provider cases. Invoked by agent-images-real.mjs.
// No fabricated tool responses or histories. Fixtures are ordinary files uploaded through Core.
import assert from 'node:assert/strict';

export async function runBoundaries(h) {
  const { check, task, newSession, choose, allowSource, session, configure, visionEnabled, api, uploadBytes, stored,
    removeSession, readyPanel, openWorkspaceAgent, shot, persist, page, state, pictures, nativeHashes, imageParts, jsonTool, hash } = h;
  state.boundaryFiles ??= {};
  const upload = async (key, bytes, type) => {
    if (!state.boundaryFiles[key]) { state.boundaryFiles[key] = await uploadBytes(key, bytes, type); await persist(); }
    return state.boundaryFiles[key];
  };
  const imageMetadata = r => r.turn.messages.flatMap(m => m.images ?? []);
  async function compact() {
    await page.getByRole('button', { name: '会话与记忆', exact: true }).click();
    await page.getByRole('checkbox', { name: '下次执行前整理历史与引用', exact: true }).check();
    return task('本轮只回复“整理完毕”。整理历史时图片引用全部采用drop折叠正文，保留索引，不调用工具。');
  }
  await check('boundary native PNG JPEG WebP GIF formats and MIME sniffing', async () => {
    await newSession('boundarySessionFormats'); await configure(32768); await visionEnabled(true);
    const converted = await page.evaluate(async bytes => {
      const bitmap = await createImageBitmap(new Blob([new Uint8Array(bytes)], { type: 'image/png' }));
      const canvas = document.createElement('canvas'); canvas.width = bitmap.width; canvas.height = bitmap.height;
      canvas.getContext('2d').drawImage(bitmap, 0, 0); bitmap.close();
      const output = {};
      for (const type of ['image/jpeg', 'image/webp']) output[type] = [...new Uint8Array(await (await new Promise(resolve => canvas.toBlob(resolve, type, 0.92))).arrayBuffer())];
      return output;
    }, [...pictures.get('a')]);
    // Valid uncompressed GIF89a: clear LZW dictionary for each pixel (4-bit codes).
    // Four colored quadrants, no textual labels or expected answers sent to the model.
    const gif = (reverse = false) => {
      const width = 256, height = 192, palette = [19,148,71, 230,183,0, 218,39,39, 33,102,222, 255,255,255, 0,0,0, 0,0,0, 0,0,0];
      const codes = Buffer.alloc(width * height + 1);
      for (let y=0; y<height; y++) for (let x=0; x<width; x++) { const i = (y >= height/2 ? 2 : 0) + (x >= width/2 ? 1 : 0); codes[y*width+x] = 8 | ((reverse ? 3-i : i) << 4); }
      codes[codes.length-1] = 9;
      const chunks = [Buffer.from('GIF89a'), Buffer.from([0,1,192,0,0xf2,0,0]), Buffer.from(palette), Buffer.from([0x2c,0,0,0,0,0,1,192,0,0,3])];
      for (let i=0;i<codes.length;i+=255) { const chunk=codes.subarray(i,i+255); chunks.push(Buffer.from([chunk.length]),chunk); }
      return Buffer.concat([...chunks,Buffer.from([0,0x3b])]);
    };
    const fixtures = [
      ['native.png', pictures.get('a'), 'image/png'],
      ['native.jpg', Buffer.from(converted['image/jpeg']), 'image/jpeg'],
      ['native.webp', Buffer.from(converted['image/webp']), 'image/webp'],
      ['native.gif', gif(), 'image/gif'],
      ['mislabeled.png', pictures.get('b'), 'application/octet-stream'],
      ['reverse.gif', gif(true), 'image/gif'],
    ];
    state.boundaryImages ??= {};
    for (const [name, bytes, mime] of fixtures) {
      const file = await upload(name, bytes, mime); if (state.boundaryImages[name]) continue;
      const prompt = name.endsWith('.gif') ? '最终仅用JSON回答四个象限的主要颜色，字段TL,TR,BL,BR，值用green/yellow/red/blue。'
        : '最终仅用JSON回答红圆数量，字段redCircles。';
      const r = await task(`直接用read_image查看节点${file.id}（${name}），不用其他文件或MCP，不用OCR。${prompt}`);
      assert.deepEqual(nativeHashes(r.wire), [hash(bytes)]);
      const metadata = imageMetadata(r); assert.equal(metadata.length,1); assert.equal(metadata[0].sha256,hash(bytes));
      assert.equal(metadata[0].mimeType, name === 'mislabeled.png' ? 'image/png' : mime);
      const answer = JSON.parse([...r.answer.matchAll(/\{[^{}]*\}/g)].at(-1)[0]);
      assert.deepEqual(answer, name.endsWith('.gif') ? name === 'reverse.gif' ? {TL:'blue',TR:'red',BL:'yellow',BR:'green'} : {TL:'green',TR:'yellow',BL:'red',BR:'blue'}
        : {redCircles:name === 'mislabeled.png' ? 2 : 3});
      state.boundaryImages[name] = metadata[0]; await persist();
    }
    assert.equal(new Set(Object.values(state.boundaryImages).map(i=>i.id)).size,6);
    await shot('09-native-formats.png'); return {formats:fixtures.map(([name,,mime])=>({name,declaredMime:mime})),nativeHashesVerified:true};
  });
  await check('boundary image catalog paginates five plus one without pixels', async () => {
    await choose(state.boundarySessionFormats);
    const r = await task('只调用read_history_image两次：第一次imageId=null,referenceId=null,offset=0，第二次同样参数但offset=5。不要读取任何像素，最后报告两页数量。');
    const data=r.results.filter(m=>m.name==='read_history_image').map(jsonTool);
    assert.equal(data.length,2); assert.equal(data[0].images.length,5); assert.equal(data[0].nextOffset,5);
    assert.equal(data[1].images.length,1); assert.equal(data[1].nextOffset,null); assert.equal(imageParts(r.wire).length,0);
    return {pageSizes:data.map(d=>d.images.length),pixels:0};
  });
  await check('boundary invalid images give actionable errors and next read still works', async () => {
    await newSession('boundarySessionInvalid'); await visionEnabled(true);
    const bad = await upload('broken.png', pictures.get('a').subarray(0,30),'image/png');
    const svg = await upload('fake.png', Buffer.from('<svg xmlns="http://www.w3.org/2000/svg" width="20" height="20"><rect width="20" height="20"/></svg>'),'image/png');
    const before=(await stored()).map(r=>r.id).sort();
    const r=await task(`依次用read_image读取节点${bad.id}和${svg.id}。这两个是验证文件，失败时不重试，报告实际错误码和原因。然后用read_image读取节点${state.boundaryFiles['native.jpg'].id}，描述红圆数量，确认仍可继续工作。`);
    const results=r.results.filter(m=>m.name==='read_image').map(jsonTool);
    assert.equal(results.length,3); assert.equal(results[0].error,'INVALID_IMAGE_DATA'); assert.equal(results[1].error,'UNSUPPORTED_IMAGE_FORMAT');
    assert.equal(results[2].images[0].sha256,state.boundaryImages['native.jpg'].sha256);
    assert.deepEqual(nativeHashes(r.wire),[state.boundaryImages['native.jpg'].sha256]);
    assert.deepEqual((await stored()).map(r=>r.id).sort(),before);
    await shot('10-invalid-image-recovery.png'); return {errors:results.slice(0,2),subsequentReadSucceeded:true};
  });
  await check('boundary catalog explicit counts are accurately reported by model', async () => {
    await choose(state.boundarySessionFormats);
    const r = await task('请用read_history_image查询offset=0和offset=5两页目录，不加载像素。根据实际返回，最终严格用JSON报告{"firstPage":第一页项数,"secondPage":第二页项数,"total":总数}。');
    const data=r.results.filter(m=>m.name==='read_history_image').map(jsonTool);
    assert.deepEqual(data.map(d=>d.returnedCount),[5,1]);
    assert.deepEqual(JSON.parse([...r.answer.matchAll(/\{[^{}]*\}/g)].at(-1)[0]),{firstPage:5,secondPage:1,total:6});
    assert.equal(imageParts(r.wire).length,0);
  });
  await check('boundary version conflict is explicit and causes no stale image download', async () => {
    await choose(state.boundarySessionInvalid);
    const r=await task(`只调用read_image读取节点${state.boundaryFiles['native.png'].id}，expectedRevision="file:999999"，失败后不要重试，不猜图。`);
    assert.ok(r.results.some(m=>jsonTool(m).error==='READ_VERSION_CHANGED'));
    assert.equal(imageParts(r.wire).length,0); assert.ok(!r.traffic.some(t=>t.path.includes('/content')));
  });
  await check('boundary transitive image reference survives compression deletion revoke and re-enable', async () => {
    await newSession('boundarySessionMiddle'); await allowSource(state.boundarySessionFormats);
    if (!state.boundaryMiddleRef) {
      const selected=await task('浏览勾选的会话，只选其中查看native.png的第一轮问答作为引用，不要加载其他图片。');
      state.boundaryMiddleRef=selected.saved.session.references.find(r=>r.sourceSessionId===state.boundarySessionFormats); assert.ok(state.boundaryMiddleRef); await persist();
    }
    if (!state.boundaryMiddleRestore) {
      const restored=await task(`只用read_history_image查看imageId="${state.boundaryImages['native.png'].id}"，referenceId="${state.boundaryMiddleRef.id}"。最终只答已查看，不描述画面。`);
      assert.deepEqual(nativeHashes(restored.wire),[state.boundaryImages['native.png'].sha256]);
      state.boundaryMiddleRestore=restored.turnId; await persist();
    }
    await newSession('boundarySessionEnd'); await allowSource(state.boundarySessionMiddle);
    if (!state.boundaryEndRef) {
      const r=await task(`浏览勾选会话，只引入其中turnId="${state.boundaryMiddleRestore}"的那轮查看原图的问答；不读图片像素。`);
      state.boundaryEndRef=r.saved.session.references.find(ref=>ref.sourceTurnId===state.boundaryMiddleRestore); assert.ok(state.boundaryEndRef); await persist();
    }
    const compacted=await compact(); assert.ok(compacted.wire.some(b=>b.messages[0].content.startsWith('你是会话上下文整理器')));
    if (!state.boundarySourcesDeleted) {
      await removeSession(state.boundarySessionFormats); await removeSession(state.boundarySessionMiddle); state.boundarySourcesDeleted=true; await persist();
    }
    await page.reload(); await openWorkspaceAgent(); await choose(state.boundarySessionEnd); await visionEnabled(true);
    const id=state.boundaryImages['native.png'].id;
    let r=await task(`只用read_history_image恢复imageId="${id}"、referenceId="${state.boundaryEndRef.id}"，不要从空间下载。看图后用JSON回答{"redCircles":红圆数,"star":"TL/TR/BL/BR"}。`);
    assert.deepEqual(nativeHashes(r.wire),[state.boundaryImages['native.png'].sha256]);
    assert.ok(!r.traffic.some(t=>t.path.includes('/content')));
    assert.deepEqual(JSON.parse([...r.answer.matchAll(/\{[^{}]*\}/g)].at(-1)[0]),{redCircles:3,star:'TR'});
    await allowSource(state.boundarySessionMiddle,false);
    r=await task(`只尝试read_history_image读取imageId="${id}"，不寻找替代来源，不复述旧答案。`);
    assert.ok(r.results.some(m=>jsonTool(m).error==='HISTORY_UNAVAILABLE')); assert.equal(imageParts(r.wire).length,0);
    await allowSource(state.boundarySessionMiddle,true);
    r=await task(`只用read_history_image读取imageId="${id}"和referenceId="${state.boundaryEndRef.id}"，确认重新授权已删除来源后可恢复，只答红圆数量。`);
    assert.deepEqual(nativeHashes(r.wire),[state.boundaryImages['native.png'].sha256]);
    await shot('11-transitive-reenabled.png'); return {originalSource:state.boundarySessionFormats,selectedSource:state.boundarySessionMiddle,referenceId:state.boundaryEndRef.id,deletedSourcesRestored:true,revokeBlocksPixels:true};
  });
  await check('boundary cancelled task keeps journaled original and restores after refresh', async () => {
    await newSession('boundarySessionCancelled'); await visionEnabled(true);
    const r=await task(`先只用read_image读取节点${state.boundaryFiles['reverse.gif'].id}。工具返回后，再详细写一篇3000字图形色彩说明，不用其他工具。`,{cancel:true});
    assert.equal(r.turn.status,'cancelled');
    const meta=imageMetadata(r); assert.ok(meta.length); assert.equal(meta[0].sha256,state.boundaryImages['reverse.gif'].sha256);
    await page.reload(); await openWorkspaceAgent(); await choose(state.boundarySessionCancelled);
    const restored=await task(`只用read_history_image读取imageId="${meta[0].id}"，不用空间或MCP。最终JSON回答{"TL":"green/yellow/red/blue","BR":"green/yellow/red/blue"}。`);
    assert.deepEqual(nativeHashes(restored.wire),[meta[0].sha256]);
    assert.deepEqual(JSON.parse([...restored.answer.matchAll(/\{[^{}]*\}/g)].at(-1)[0]),{TL:'blue',BR:'green'});
    await shot('12-cancelled-original-restored.png'); return {cancelledTurn:r.turnId,restoredOriginalSha256:meta[0].sha256};
  });
  await check('boundary safety rejects oversized headers before decoding and preserves storage quota', async () => {
    // Supplemental storage/parser checks use the real browser APIs and production
    // modules. No model output is fabricated and no large decoded bitmap is allocated.
    const native = await page.evaluate(async bytes => {
      const {inspectImage}=await import('/src/agent/images.ts');
      const {AgentHistoryStore}=await import('/src/agent/history.ts'); const {api}=await import('/src/api.ts');
      const results=[];
      const png=new Uint8Array(bytes).slice(0,33); new DataView(png.buffer).setUint32(16,5000);new DataView(png.buffer).setUint32(20,5000);
      const gif=new Uint8Array([...new TextEncoder().encode('GIF89a'),136,19,136,19,0,0,0]);
      const jpeg=new Uint8Array([255,216,255,192,0,8,8,19,136,19,136,1]);
      const webp=new Uint8Array(26), wv=new DataView(webp.buffer); webp.set(new TextEncoder().encode('RIFF'),0);wv.setUint32(4,18,true);
      webp.set(new TextEncoder().encode('WEBPVP8L'),8);wv.setUint32(16,5,true);webp[20]=0x2f;wv.setUint32(21,4999 | (4999<<14),true);
      for (const [name,data] of [['png',png],['gif',gif],['jpeg',jpeg],['webp',webp],['empty',new Uint8Array()],['bytes',new Uint8Array(5*1024*1024+1)]]) {
        try {await inspectImage(new Blob([data]));results.push({name,code:'accepted'});}catch(e){results.push({name,code:e.code,message:e.message});}
      }
      const dbName='agent-image-quota-'+crypto.randomUUID(),owner=Number(api.currentUserId()),store=new AgentHistoryStore(dbName);
      const s=await store.create(owner,null,'独立原生存储边界测试'),turnId=crypto.randomUUID();
      const canvas=document.createElement('canvas');canvas.width=1;canvas.height=1;const ctx=canvas.getContext('2d');
      let firstBlob,firstId;const ids=[];
      try {
        for(let i=0;i<256;i++) {
          ctx.fillStyle=`rgb(${i},23,45)`;ctx.fillRect(0,0,1,1);
          const blob=await new Promise(resolve=>canvas.toBlob(resolve,'image/png'));
          const image=await store.saveImage(owner,s.id,turnId,blob,'pixel.png');ids.push(image.id);
          if(i===0){firstBlob=blob;firstId=image.id;}
        }
        const duplicate=await store.saveImage(owner,s.id,turnId,firstBlob,'same.png');
        ctx.fillStyle='rgb(1,24,45)';ctx.fillRect(0,0,1,1);const extra=await new Promise(resolve=>canvas.toBlob(resolve,'image/png'));
        let quota;try {await store.saveImage(owner,s.id,turnId,extra,'extra.png');quota='accepted';}catch(e){quota=e.code;}
        const rows=await new Promise((resolve,reject)=>{const q=indexedDB.open(dbName);q.onerror=reject;q.onsuccess=()=>{const db=q.result,r=db.transaction('images').objectStore('images').getAll();r.onerror=reject;r.onsuccess=()=>{resolve(r.result.map(i=>({id:i.id,sha256:i.sha256,bytes:i.bytes})));db.close();};};});
        await store.remove(owner,s.id);const next=await store.create(owner,null);const recovered=await store.saveImage(owner,next.id,turnId,extra,'after-cleanup.png');
        return {headers:results,storedCount:rows.length,distinctIds:new Set(ids).size,storedBytes:rows.reduce((s,r)=>s+r.bytes,0),
          duplicateReused:duplicate.id===firstId,quota,originalsPreserved:ids.every(id=>rows.some(r=>r.id===id)),acceptsAfterCleanup:Boolean(recovered.id)};
      } finally {await new Promise((resolve,reject)=>{const q=indexedDB.deleteDatabase(dbName);q.onsuccess=resolve;q.onerror=reject;});}
    },[...pictures.get('a')]);
    assert.deepEqual(native.headers.map(r=>r.code),['IMAGE_DIMENSIONS_TOO_LARGE','IMAGE_DIMENSIONS_TOO_LARGE','IMAGE_DIMENSIONS_TOO_LARGE','IMAGE_DIMENSIONS_TOO_LARGE','INVALID_IMAGE_DATA','IMAGE_TOO_LARGE']);
    assert.equal(native.storedCount,256);assert.equal(native.distinctIds,256);assert.equal(native.duplicateReused,true);
    assert.equal(native.quota,'IMAGE_HISTORY_FULL');assert.equal(native.originalsPreserved,true);assert.equal(native.acceptsAfterCleanup,true);
    // Verify the same boundary through a real user task, real file API and real model.
    const oversized=Buffer.from(pictures.get('a'));oversized.writeUInt32BE(5000,16);oversized.writeUInt32BE(5000,20);
    const node=await upload('oversized-header.png',oversized,'image/png');await newSession('boundarySessionSafety');await visionEnabled(true);
    const r=await task(`只用read_image读取节点${node.id}，如失败报告实际错误码和原因，不要重试或猜图。`);
    assert.ok(r.results.some(m=>jsonTool(m).error==='IMAGE_DIMENSIONS_TOO_LARGE'));assert.equal(imageParts(r.wire).length,0);
    await shot('13-image-limits.png');return {...native,nativeStorageCheck:true,realModelRejectedOversize:true};
  });
}
