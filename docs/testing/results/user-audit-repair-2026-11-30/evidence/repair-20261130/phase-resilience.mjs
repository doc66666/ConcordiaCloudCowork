import {spawn} from 'node:child_process';
export default async function(h){const {assert,fs,path,out,state,check,newPage,login,good,api,until,snap,sleep}=h;
 const info=JSON.parse(await fs.readFile(path.join(out,'environment-ready.json'),'utf8'));
 function wsl(args,input){return new Promise((resolve,reject)=>{const p=spawn('wsl.exe',['-d','FedoraLinux-43','-u','root','--',...args],{windowsHide:true,stdio:['pipe','pipe','pipe']});let s='';p.stdout.on('data',c=>s+=c);p.stderr.resume();p.on('error',reject);p.on('close',code=>code?reject(new Error('Test fixture command failed')):resolve(s.trim()));p.stdin.end(input);});}
 const sql=q=>wsl(['docker','exec','-i','concordia-cloud-cowork-local-postgres-1','psql','-X','-Atq','-v','ON_ERROR_STOP=1','-U','core_app','-d',info.db.core],q);
 const a=await newPage('resilience');await login(a,state.owner);
 async function bearer(){const r=a.waitForRequest(r=>r.url().endsWith('/auth/me'));await good(a,'/auth/me');return (await r).headers().authorization;}
 await check('R-cache Redis短暂不可用返回503，恢复后保留登录身份',a,async()=>{
   const before=await bearer();await wsl(['docker','pause',info.redis]);
   try{const r=await api(a,'/auth/me');assert.equal(r.ok,false);assert.equal(r.status,503);assert.equal(r.code,'AUTH_STATE_UNAVAILABLE');assert.equal(await a.getByRole('button',{name:'退出登录'}).count(),1);}
   finally{await wsl(['docker','unpause',info.redis]);}
   assert.equal(String(await good(a,'/auth/me')),String(state.owner.id));await snap(a,'redis-failure-recovered');
 });
 await check('R-mq MQ不可达时退出仍撤销HTTP，周期复核关连接，恢复后Outbox补发',a,async()=>{
   const token=await bearer(),sid=JSON.parse(Buffer.from(token.split('.')[1],'base64url')).sid;
   // Logout blacklists the current jti. Retain an earlier JWT from this family
   // so the cold-cache check actually reaches LoginSessionService, not that fast path.
   await a.evaluate(async()=>(await import('/src/api.ts')).api.refresh().then(()=>undefined));
   const cid=crypto.randomUUID(),ticket=await good(a,`/documents/${state.document.id}/ws-tickets`,'POST',{deviceId:crypto.randomUUID(),clientInstanceId:cid});
   await a.evaluate(({url,cid,id})=>{const p={closed:null,frames:[]},w=new WebSocket(url);window.__fallback=p;
    w.onopen=()=>w.send(JSON.stringify({v:'0.1',type:'JOIN',requestId:crypto.randomUUID(),data:{documentId:String(id),clientInstanceId:cid,lastSeenServerSeq:'0',schemaVersion:1,recoveryAware:true}}));
    w.onmessage=e=>{if(typeof e.data==='string'){const m=JSON.parse(e.data);p.frames.push({type:m.type,code:m.data?.code});if(m.type==='SNAPSHOT_END')w.send(JSON.stringify({v:'0.1',type:'APPLIED',requestId:crypto.randomUUID(),data:{serverSeq:m.data.serverSeq}}));}};
    w.onclose=e=>p.closed={code:e.code,at:Date.now()};const timer=setInterval(()=>{if(w.readyState===1)w.send(JSON.stringify({v:'0.1',type:'PING',requestId:crypto.randomUUID(),data:{}}));else clearInterval(timer);},5000);
   },{url:ticket.webSocketUrl,cid,id:state.document.id});await until(async()=>await a.evaluate(()=>window.__fallback.frames.some(m=>m.type==='SYNC_READY')));
   await wsl(['docker','pause','concordia-cloud-cowork-local-mq-broker-1']);let elapsed;
   try {const start=Date.now();await a.getByRole('button',{name:'退出登录'}).click();await a.getByRole('button',{name:'登录并进入空间',exact:true}).waitFor();
     assert.equal(await a.evaluate(async token=>(await fetch('/api/v1/auth/me',{headers:{Authorization:token}})).status,token),401);
     const queued=await sql(`SELECT status FROM core.permission_event_outbox WHERE session_id='${sid}';`);assert.ok(['PENDING','PROCESSING'].includes(queued));
     await until(async()=>await a.evaluate(()=>window.__fallback.closed),40000);elapsed=await a.evaluate(()=>window.__fallback.closed.at)-start;assert.ok(elapsed<35000);
   } finally {await wsl(['docker','unpause','concordia-cloud-cowork-local-mq-broker-1']);}
   await until(async()=>(await sql(`SELECT status FROM core.permission_event_outbox WHERE session_id='${sid}';`))==='PUBLISHED',30000);
   // Replay the durable event to exercise idempotent cache and cluster invalidation.
   await sql(`UPDATE core.permission_event_outbox SET status='PENDING',published_at=NULL,next_attempt_at=now() WHERE session_id='${sid}';`);
   await until(async()=>(await sql(`SELECT status FROM core.permission_event_outbox WHERE session_id='${sid}';`))==='PUBLISHED',15000);
   assert.equal(await a.evaluate(async token=>(await fetch('/api/v1/auth/me',{headers:{Authorization:token}})).status,token),401);
   const inspected=JSON.parse(await wsl(['docker','inspect',info.redis]));const args=inspected[0].Config.Cmd;const secret=args[args.indexOf('--requirepass')+1];
   await wsl(['docker','exec','-e','REDISCLI_AUTH='+secret,info.redis,'redis-cli','DEL','concordia:identity:session:'+sid]);
   assert.equal(await a.evaluate(async token=>(await fetch('/api/v1/auth/me',{headers:{Authorization:token}})).status,token),401);
   assert.equal(await wsl(['docker','exec','-e','REDISCLI_AUTH='+secret,info.redis,'redis-cli','GET','concordia:identity:session:'+sid]),'REVOKED');
   await snap(a,'mq-fallback-logout');return {fallbackCloseMs:elapsed,publishedAfterRecovery:true,duplicateDeliveryHarmless:true,coldCacheDatabaseRevocation:true};
 });
}
