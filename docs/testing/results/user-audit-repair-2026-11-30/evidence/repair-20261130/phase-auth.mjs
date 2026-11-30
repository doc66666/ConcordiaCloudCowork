export default async function(h) {
  const {assert,state,base,check,newPage,login,good,api,snap,until,sleep}=h;
  const a=await newPage('identity'); const cdp=await a.context().newCDPSession(a);await cdp.send('Network.enable');cdp.on('Network.webSocketFrameError',e=>console.log('WS_FRAME_ERROR '+e.errorMessage)); await login(a,state.owner);
  async function bearer(p) {const r=p.waitForRequest(r=>r.url().endsWith('/auth/me'));await good(p,'/auth/me');return (await r).headers().authorization;}
  async function raw(p,url,{token,sid,method='POST',body}={}) {return p.evaluate(async({url,token,sid,method,body})=>{const r=await fetch('/api/v1'+url,{method,headers:{...(token?{Authorization:token}:{}),...(sid?{'X-Session-ID':sid}:{}),...(body?{'Content-Type':'application/json'}:{})},body:body?JSON.stringify(body):undefined});return{status:r.status,body:await r.json()};},{url,token,sid,method,body});}
  const sidOf=t=>JSON.parse(Buffer.from(t.split('.')[1],'base64url')).sid;
  async function socket(p,port,key) {
    const cid=crypto.randomUUID(),t=await good(p,`/documents/${state.document.id}/ws-tickets`,'POST',{deviceId:crypto.randomUUID(),clientInstanceId:cid});
    const url=new URL(t.webSocketUrl);url.port=String(port);await startSocket(p,url.href,cid,key);
    await until(async()=>await p.evaluate(k=>window.__repairPeers[k].frames.some(f=>f.type==='SYNC_READY'),key));
  }
  async function startSocket(p,url,cid,key) {
    await p.evaluate(({url,cid,key,documentId})=>{window.__repairPeers??={};const state={frames:[],closed:null},ws=new WebSocket(url);state.ws=ws;window.__repairPeers[key]=state;
      ws.onopen=()=>ws.send(JSON.stringify({v:'0.1',type:'JOIN',requestId:crypto.randomUUID(),data:{documentId:String(documentId),clientInstanceId:cid,lastSeenServerSeq:'0',schemaVersion:1,recoveryAware:true}}));
      ws.onmessage=e=>{if(typeof e.data==='string'){const m=JSON.parse(e.data);state.frames.push({type:m.type,code:m.data?.code});if(m.type==='SNAPSHOT_END')ws.send(JSON.stringify({v:'0.1',type:'APPLIED',requestId:crypto.randomUUID(),data:{serverSeq:m.data.serverSeq}}));}};ws.onclose=e=>state.closed={code:e.code,at:Date.now()};
      state.timer=setInterval(()=>{if(ws.readyState===1)ws.send(JSON.stringify({v:'0.1',type:'PING',requestId:crypto.randomUUID(),data:{}}));else clearInterval(state.timer);},5000);
    },{url,cid,key,documentId:state.document.id});
  }
  const b=await newPage('independent');await login(b,state.owner);
  await check('A-family 轮换保持sid，退出撤销旧JWT及双节点连接，独立登录保留',a,async()=>{
    const old=await bearer(a),sid=sidOf(old);const refreshed=await a.evaluate(async()=>(await import('/src/api.ts')).api.refresh().then(s=>({sid:s.sessionId})));
    assert.equal(refreshed.sid,sid);const rotated=await bearer(a);assert.notEqual(old,rotated);
    await socket(a,8082,'one');await socket(a,8084,'two');await socket(b,8084,'independent');
    const cid=crypto.randomUUID(),unused=await good(a,`/documents/${state.document.id}/ws-tickets`,'POST',{deviceId:crypto.randomUUID(),clientInstanceId:cid});
    const start=Date.now();await a.getByRole('button',{name:'退出登录',exact:true}).click();
    await until(async()=>await a.evaluate(()=>Boolean(window.__repairPeers.one.closed&&window.__repairPeers.two.closed)),10000);
    const peers=await a.evaluate(()=>Object.fromEntries(['one','two'].map(k=>[k,{frames:window.__repairPeers[k].frames,closed:window.__repairPeers[k].closed}])));
    await h.fs.writeFile(h.path.join(h.out,'auth-peer-debug.json'),JSON.stringify({peers,start},null,2));
    for(const p of Object.values(peers)){assert.equal(p.closed.code,4403);assert.ok(p.closed.at-start<10000);}
    assert.equal((await raw(a,'/auth/me',{token:old,method:'GET'})).status,401);assert.equal((await raw(a,'/auth/me',{token:rotated,method:'GET'})).status,401);
    await startSocket(a,unused.webSocketUrl,cid,'old-ticket');await until(async()=>await a.evaluate(()=>window.__repairPeers['old-ticket'].closed));
    assert.equal(await a.evaluate(()=>window.__repairPeers['old-ticket'].frames.some(f=>f.type==='JOIN_ACCEPTED')),false);
    assert.equal(String(await good(b,'/auth/me')),String(state.owner.id));assert.equal(await b.evaluate(()=>window.__repairPeers.independent.closed),null);
    await snap(a,'logged-out-family');return {sidStable:true,closeLatencyMs:Object.values(peers).map(p=>p.closed.at-start),oldTokensRejected:true,unusedTicketRejected:true,independentLoginAlive:true};
  });
  await login(a,state.owner);
  await check('A-stale 旧页退出或刷新不能撤销另一个账号的新Cookie',a,async()=>{
    const old=await bearer(a),sid=sidOf(old);const other=await a.context().newPage();await other.goto(base);await other.getByRole('button',{name:'退出登录',exact:true}).waitFor();
    await other.evaluate(async({email,password})=>(await import('/src/api.ts')).api.login(email,password),{email:state.editor.email,password:state.password});
    await a.getByRole('button',{name:'登录并进入空间',exact:true}).waitFor();
    assert.equal((await raw(a,'/auth/logout',{token:old,sid})).status,409);
    assert.equal((await raw(a,'/auth/refresh',{sid})).status,409);
    const current=await other.evaluate(async()=>(await import('/src/api.ts')).api.refresh().then(s=>({id:s.id})));
    assert.equal(String(current.id),String(state.editor.id));assert.equal((await api(a,`/workspaces/${state.workspace.id}/nodes`,'POST',{type:'FOLDER',name:'不得借新账号重放',parentId:null})).ok,false);
    await snap(a,'stale-tab-blocked');await other.close();
  });
  await check('A-refresh 短暂刷新失败不会误退出，恢复后同一sid可继续',b,async()=>{
    const before=sidOf(await bearer(b));const route=r=>r.fulfill({status:503,contentType:'application/json',body:JSON.stringify({code:'AUTH_STATE_UNAVAILABLE',message:'fault injection'})});
    await b.route('**/auth/refresh',route);const result=await b.evaluate(async()=>{try{await (await import('/src/api.ts')).api.refresh();return false;}catch{return true;}});assert.equal(result,true);
    assert.equal(await b.getByRole('button',{name:'退出登录',exact:true}).count(),1);await b.unroute('**/auth/refresh',route);
    assert.equal(await b.evaluate(async()=>(await import('/src/api.ts')).api.refresh().then(s=>s.sessionId)),before);
  });
  await check('A-race 少量刷新与退出交错后不存在有效的旧家族JWT',b,async()=>{
    for(let i=0;i<3;i++) {
      const session=await raw(b,'/auth/login',{body:{email:state.owner.email,password:state.password}});assert.equal(session.status,200);
      const {accessToken,sessionId}=session.body.data;
      const pair=await Promise.all([raw(b,'/auth/refresh',{sid:sessionId}),raw(b,'/auth/logout',{sid:sessionId,token:'Bearer '+accessToken})]);
      assert.equal(pair[1].status,200);assert.equal((await raw(b,'/auth/me',{token:'Bearer '+accessToken,method:'GET'})).status,401);
      if(pair[0].status===200)assert.equal((await raw(b,'/auth/me',{token:'Bearer '+pair[0].body.data.accessToken,method:'GET'})).status,401);
    }
  });
}
