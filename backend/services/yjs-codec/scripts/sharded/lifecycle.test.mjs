// No services or network listeners. Run separately, only when parent authorizes process self-checks.
import test from 'node:test';
import assert from 'node:assert/strict';
import { fork } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import fs from 'node:fs';
import os from 'node:os';
function worker(){
  const p=fork(path.join(path.dirname(fileURLToPath(import.meta.url)),'worker.mjs'),[],{
    execArgv:['--max-old-space-size=128','--v8-pool-size=1'],env:{...process.env,UV_THREADPOOL_SIZE:'1'},stdio:['ignore','ignore','pipe','ipc']});
  let next=0,stderr='',resolveClosed,finished=false;const fatalEvents=[];const pending=new Map();
  const closed=new Promise(resolve=>{resolveClosed=resolve;});
  const rejectPending=error=>{for(const f of pending.values()){clearTimeout(f.timer);f.reject(error);}pending.clear();};
  const finish=(code,signal)=>{if(finished)return;finished=true;clearTimeout(watchdog);rejectPending(new Error(`Worker exited ${code}/${signal}: ${stderr}`));resolveClosed({code,signal});};
  const watchdog=setTimeout(()=>p.kill('SIGKILL'),8000);
  p.stderr.on('data',chunk=>{stderr=(stderr+chunk).slice(-8192);});
  p.on('error',error=>{rejectPending(error);if(!p.pid)finish(-1,null);});
  p.once('exit',finish);
  p.on('message',m=>{if(m.type==='fatal')fatalEvents.push(m);const f=pending.get(m.id);if(f){pending.delete(m.id);clearTimeout(f.timer);m.error?f.reject(new Error(m.error)):f.resolve(m.value);}});
  return{p,closed,fatalEvents,rpc:(op,data)=>new Promise((resolve,reject)=>{
    if(finished||!p.connected)return reject(new Error(`Worker unavailable: ${stderr}`));
    const id=++next,timer=setTimeout(()=>{pending.delete(id);reject(new Error(`Worker ${op} RPC timeout: ${stderr}`));},2000);
    pending.set(id,{resolve,reject,timer});p.send({id,op,data},error=>{if(error){pending.delete(id);clearTimeout(timer);reject(error);}});
  })};
}
async function cleanup(workers){for(const w of workers)if(w.p.exitCode===null&&w.p.signalCode===null)w.p.kill('SIGKILL');await Promise.all(workers.map(w=>w.closed));}
test('two workers share monotonic brackets and exit cleanly after owned shutdown',{timeout:10000},async t=>{
  const workers=[];t.after(()=>cleanup(workers));
  try{
    for(let i=0;i<2;i++)workers.push(worker());
    for(const w of workers)for(let i=0;i<3;i++){const before=process.hrtime.bigint(),r=await w.rpc('clock'),after=process.hrtime.bigint();assert(BigInt(r.clockNs)>=before&&BigInt(r.clockNs)<=after);assert.equal(r.pid,w.p.pid);}
    await Promise.all(workers.map(w=>w.rpc('shutdown')));for(const w of workers)assert.deepEqual(await w.closed,{code:0,signal:null});
  }finally{await cleanup(workers);}
});
test('lost coordinator IPC exits worker nonzero, no orphan',{timeout:10000},async t=>{
  const workers=[];t.after(()=>cleanup(workers));
  try{const w=worker();workers.push(w);await w.rpc('clock');w.p.disconnect();assert.deepEqual(await w.closed,{code:1,signal:null});}
  finally{await cleanup(workers);}
});

test('initialized failure emits fatal and preserves incomplete raw diagnostics without services',{timeout:10000},async t=>{
  const workers=[],directory=fs.mkdtempSync(path.join(os.tmpdir(),'sharded-diagnostic-'));
  const release=async()=>{await cleanup(workers);fs.rmSync(directory,{recursive:true,force:true});};t.after(release);
  try{
    const w=worker();workers.push(w);const plan={name:'diagnostic',clients:4,documents:2,rate:5,seconds:5,warmupSeconds:0,chars:16};
    const manifest=Array.from({length:4},(_,index)=>({index,client:`00000000-0000-0000-0000-${String(index+1).padStart(12,'0')}`,document:10+index%2,nodeIndex:null}));
    await w.rpc('init',{config:{sharding:{workers:2}},plan,manifest,worker:0,index:0,directory});
    await assert.rejects(w.rpc('deliberately-invalid-command'),/Unknown worker command/);assert.equal(w.fatalEvents.length,1);
    const evidence=await w.rpc('diagnostic');assert.equal(evidence.evidenceComplete,false);assert.equal(evidence.verifiedClientDocuments,0);
    assert.equal(evidence.counts.offeredUpdates,13);assert.equal(evidence.counts.sentUpdates,0);assert.equal(evidence.counts.notSent,13);
    assert.equal(evidence.receivers.length,2);assert.equal(fs.statSync(evidence.files.sentAt).size,25*8);assert.equal(evidence.errors.WORKER_COMMAND,1);
    await w.rpc('shutdown');assert.deepEqual(await w.closed,{code:0,signal:null});
  }finally{await release();}
});
