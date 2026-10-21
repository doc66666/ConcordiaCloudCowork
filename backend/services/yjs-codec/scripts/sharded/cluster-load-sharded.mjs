// Candidate coordinator. Run only in a fresh, explicitly authorized, supervised test fixture.
import { fork } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import fs from 'node:fs';
import { readFile,writeFile,mkdir,rename } from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import { fileURLToPath } from 'node:url';
import { performance } from 'node:perf_hooks';
import { setTimeout as sleep } from 'node:timers/promises';
import { now,validatePlan,manifestFor,validatePlacement,parseMetrics,waitUntil } from './shared.mjs';
import { mergeCase } from './merge.mjs';
const here=path.dirname(fileURLToPath(import.meta.url));
const config=JSON.parse(await readFile(process.argv[2],'utf8'));
if(process.platform!=='linux'||os.endianness()!=='LE')throw new Error('Candidate currently requires same-host Linux little endian');
const heapArgument=process.execArgv.find(a=>/^--max-old-space-size=/.test(a));
if(!heapArgument||!/^--max-old-space-size=(128|192|256)$/.test(heapArgument))throw new Error('Controller requires explicit bounded old-space: 128, 192 or 256 MiB');
if(!/^it-[a-z0-9-]{1,29}$/.test(config.scope)||!Array.isArray(config.nodes)||config.nodes.length<1||config.nodes.length>4||
   !Array.isArray(config.cases)||config.cases.length<1||config.cases.length>16)throw new Error('Only isolated bounded test configurations are allowed');
for(const n of config.nodes)if(![n.port,n.managementPort].every(p=>Number.isInteger(p)&&p>=1&&p<=65535))throw new Error('Invalid loopback node ports');
if(!['direct','affinity','spread'].includes(config.routing??'direct'))throw new Error('Unknown routing mode');
if(['affinity','spread'].includes(config.routing)&&(!config.router||config.router.routing!==config.routing||
   !Number.isInteger(config.router.port)||config.router.port<1||config.router.port>65535))throw new Error('Requested routing requires verified router; no direct fallback');
config.sharding={workers:config.sharding?.workers??2,workerHeapMiB:config.sharding?.workerHeapMiB??256};
if(![2,4,8,16].includes(config.sharding.workers)||![128,256,384].includes(config.sharding.workerHeapMiB))throw new Error('Only 2, 4, 8 or 16 workers with 128, 256 or 384 MiB explicit heaps');
const plans=config.cases.map(validatePlan);if(plans.some(p=>p.clients<config.sharding.workers))throw new Error('Each worker must own at least one client');
const output=path.resolve(config.output);await mkdir(output,{recursive:true});
const report={startedAt:new Date().toISOString(),scope:config.scope,node:process.version,routing:config.routing??'direct',wakeup:config.wakeup??false,
  router:config.router,nodes:config.nodes,sharding:config.sharding,cases:[],limitations:[
    'Test-tool candidate; application unchanged. Same-host real collaboration processes, controlled ticket/mock Core, no UI/production gateway/MQ claim.',
    'Each receiver owns and validates a real Y.Doc; all APPLIED frames retained, with baseline per-turn socket corking.',
    'Global fixed arrival slots and unique writer identities; no per-update IPC. Same-host hrtime clock brackets checked before and after.',
    'Receiver send-time attribution is checked strictly after merge; raw receiver and sender observations retained.',
    'Exact raw-sample external-sort quantiles; never average worker percentiles. Any missing worker, route or invalid worker invalidates whole case.',
    'Per-process old-space caps do not bound native RSS. All workers/controller MUST remain in the external total-tree supervisor budget.',
    'PROGRESS durable notification latency is not direct PostgreSQL commit latency. Java fixture must independently validate PG rows/snapshot/text.',
    'Driver-invalid cases are OVERLOADED_OR_INVALID even when client checks pass; they are not capacity evidence.'
  ]};
let children=[],aborting=false,normalExit=false,activeFatal,rejectFatal;
async function atomicJSON(file,value){const tmp=`${file}.${process.pid}.${randomUUID()}.tmp`;await writeFile(tmp,JSON.stringify(value,null,2));await rename(tmp,file);}
function child(directory,worker){
  const log=fs.openSync(path.join(directory,`worker-${worker}.log`),'wx');
  const profileArgs=process.env.INTEGRATED_WORKER_PROFILE==='true' && worker===0 ? ['--cpu-prof',`--cpu-prof-dir=${directory}`,'--cpu-prof-name=worker-0.cpuprofile','--trace-gc'] : [];
  const proc=fork(path.join(here,'worker.mjs'),[],{execArgv:[`--max-old-space-size=${config.sharding.workerHeapMiB}`,'--v8-pool-size=1',...profileArgs],
    env:{...process.env,UV_THREADPOOL_SIZE:'1'},stdio:['ignore',log,log,'ipc'],serialization:'json'});fs.closeSync(log);
  let next=0,resolveClosed;const pending=new Map(),state={worker,pid:proc.pid,proc,exitCode:null,signal:null,exited:false};
  state.closed=new Promise(resolve=>{resolveClosed=resolve;proc.once('exit',(code,signal)=>{
    state.exitCode=code;state.signal=signal;state.exited=true;for(const p of pending.values()){clearTimeout(p.timer);p.reject(new Error(`Worker ${worker} exited ${code}/${signal}`));}pending.clear();resolve();
  });});
  proc.on('error',e=>{if(!proc.pid){state.exited=true;state.exitCode=-1;resolveClosed();}for(const p of pending.values()){clearTimeout(p.timer);p.reject(e);}pending.clear();});
  proc.on('message',m=>{if(m.type==='fatal'){rejectFatal?.(new Error(`Worker ${worker} fatal ${m.code}: ${m.detail}`));return;}const p=pending.get(m.id);if(!p)return;pending.delete(m.id);clearTimeout(p.timer);m.error?p.reject(new Error(`Worker ${worker}: ${m.error}`)):p.resolve(m.value);});
  state.rpc=(op,data,timeout=15000)=>{const operation=new Promise((resolve,reject)=>{
    if(state.exited||!proc.connected)return reject(new Error(`Worker ${worker} unavailable for ${op}`));
    const id=++next,timer=setTimeout(()=>{pending.delete(id);reject(new Error(`Worker ${worker} ${op} timeout`));},timeout);
    pending.set(id,{resolve,reject,timer});proc.send({id,op,data},error=>{if(error){pending.delete(id);clearTimeout(timer);reject(error);}});
  });return ['shutdown','diagnostic'].includes(op)||!activeFatal?operation:Promise.race([operation,activeFatal]);};return state;
}
async function stopChildren(){
  await Promise.all(children.filter(c=>!c.exited).map(c=>c.rpc('shutdown',null,3000).catch(()=>{})));
  await Promise.all(children.filter(c=>!c.exited).map(c=>Promise.race([c.closed,sleep(3000)])));
  for(const c of children)if(!c.exited)c.proc.kill('SIGKILL');
  await Promise.all(children.filter(c=>!c.exited).map(c=>Promise.race([c.closed,sleep(3000)])));
  return children.every(c=>c.exited);
}
function interrupt(reason){
  if(normalExit||aborting)return;aborting=true;report.interrupted=reason;process.exitCode=1;
  const current=report.cases.at(-1);if(current){current.status='FAILED';current.error=`Interrupted: ${reason}`;}
  // One owner (main catch/finally) collects diagnostics, stops children and publishes the report.
  // Rejecting every pending non-cleanup RPC interrupts the measured schedule immediately.
  rejectFatal?.(new Error(`Coordinator interrupted: ${reason}`));
}
for(const signal of ['SIGTERM','SIGINT'])process.on(signal,()=>{void interrupt(signal);});
process.stdin.resume();process.stdin.on('end',()=>{void interrupt('owner stdin closed');});
async function clockCheck(stage){
  const evidence=[];
  for(const c of children){const brackets=[];
    for(let i=0;i<7;i++){
      const before=process.hrtime.bigint(),answer=await c.rpc('clock'),after=process.hrtime.bigint(),observed=BigInt(answer.clockNs);
      if(answer.pid!==c.pid||observed<before||observed>after)throw new Error('Worker clock not in common monotonic IPC bracket');
      brackets.push({beforeNs:String(before),workerNs:String(observed),afterNs:String(after),roundTripMs:Number(after-before)/1e6});
    }evidence.push({stage,worker:c.worker,pid:c.pid,brackets});
  }return evidence;
}
async function routerState(){if(!config.router)return null;
  const response=await fetch(`http://127.0.0.1:${config.router.port}/`,{signal:AbortSignal.timeout(3000)});
  if(!response.ok)throw new Error(`Router HTTP ${response.status}`);const state=await response.json();
  if(state.routing!==config.routing)throw new Error('Actual router mode mismatch');return state;
}
for(const [index,plan]of plans.entries()){
  if(aborting)break;
  const result={...plan,status:'RUNNING',startedAt:new Date().toISOString()};report.cases.push(result);
  const directory=path.join(output,`${index}-${plan.name}-sharded`);await mkdir(directory); // Do not overwrite prior evidence.
  const manifest=manifestFor(plan,index,Array.from({length:plan.clients},()=>randomUUID()));
  const metrics=[];let finalReports=[],sampling, samplingBusy=false,sampleErrors=0,caseStart=0,drainedAt=0;
  const scrape=async()=>{if(samplingBusy)return;samplingBusy=true;try{
    const nodes=await Promise.all(config.nodes.map(async n=>{const response=await fetch(`http://127.0.0.1:${n.managementPort}/actuator/prometheus`,{signal:AbortSignal.timeout(3000)});
      if(!response.ok)throw new Error(`Metrics HTTP ${response.status}`);return parseMetrics(await response.text());}));
    metrics.push({elapsedMs:caseStart?now()-caseStart:-1,nodes});
  }catch{sampleErrors++;}finally{samplingBusy=false;}};
  try{
    if(aborting)throw new Error('Coordinator interrupted before initialization');
    activeFatal=new Promise((_,reject)=>{rejectFatal=reject;});activeFatal.catch(()=>{});
    children=[];for(let w=0;w<config.sharding.workers;w++)children.push(child(directory,w));
    const initialized=await Promise.all(children.map(c=>c.rpc('init',{config,plan,manifest,worker:c.worker,index,directory:path.join(directory,`worker-${c.worker}`)},90000)));
    for(const c of children){const init=initialized[c.worker];if(init.pid!==c.pid||init.worker!==c.worker||init.totalSlots!==(plan.seconds+plan.warmupSeconds)*plan.rate||
      JSON.stringify(init.clients)!==JSON.stringify(manifest.filter(p=>p.index%config.sharding.workers===c.worker).map(p=>p.index)))throw new Error('Worker initialization inventory mismatch');}
    const resolved=new Array(plan.clients).fill(null);
    // This serialized global JOIN order makes router ordinals auditable and unambiguous.
    for(const p of manifest){const joined=await children[p.index%config.sharding.workers].rpc('join',p.index,20000);
      if(joined.clientIndex!==p.index)throw new Error('JOIN identity mismatch');resolved[p.index]=joined.resolvedIndex;}
    result.placement=validatePlacement(config,plan,manifest,await routerState(),resolved);
    await Promise.all(children.map(c=>c.rpc('placement',manifest)));
    await atomicJSON(path.join(directory,'manifest.json'),{index,plan,manifest,globalJoinOrder:manifest.map(p=>p.index),sharding:config.sharding});
    result.clockEvidence=await clockCheck('before');await scrape();
    caseStart=now()+1500;result.commonClock={startMs:caseStart,measurementStartMs:caseStart+plan.warmupSeconds*1000,
      measurementEndMs:caseStart+(plan.warmupSeconds+plan.seconds)*1000};
    await atomicJSON(path.join(directory,'common-clock.json'),result.commonClock);
    sampling=setInterval(()=>{void scrape();},1000);
    const controllerCpu=process.cpuUsage(),controllerElu=performance.eventLoopUtilization(),controllerStart=now();
    const runs=await Promise.all(children.map(c=>c.rpc('run',caseStart,(plan.seconds+plan.warmupSeconds)*1000+10000)));
    if(runs.some(r=>r.stop||Object.keys(r.errors).length||!r.generator))throw new Error(`Worker sending/validation failed: ${JSON.stringify(runs)}`);
    const cpu=process.cpuUsage(controllerCpu);result.controller={cpuCores:(cpu.user+cpu.system)/((now()-controllerStart)*1000),
      eventLoopUtilization:performance.eventLoopUtilization(controllerElu).utilization,rssMiB:process.memoryUsage().rss/1048576,
      window:'arm + warmup + measurement; diagnostic only, not same worker measured window'};
    const drainDeadline=result.commonClock.measurementEndMs+60000;
    await Promise.all(children.map(c=>c.rpc('drain',drainDeadline,Math.max(1,drainDeadline-now()+1000))));drainedAt=now();if(drainedAt>drainDeadline)throw new Error('Global absolute drain deadline exceeded');
    clearInterval(sampling);await waitUntil(()=>!samplingBusy,4000,'metric sampler');await scrape();
    result.clockEvidence.push(...await clockCheck('after'));
    const reports=await Promise.all(children.map(c=>c.rpc('finalize',null,90000)));finalReports=reports;
    const stopped=await stopChildren();if(!stopped||children.some(c=>c.exitCode!==0||c.signal!==null))throw new Error('Not all workers exited successfully');
    result.workerLifecycle=children.map(c=>({worker:c.worker,pid:c.pid,exitCode:c.exitCode,signal:c.signal,exited:c.exited}));
    // External sort/merge runs after workers have exited, never during measured traffic.
    if(aborting)throw new Error('Coordinator interrupted before merge');
    Object.assign(result,mergeCase({config,plan,index,manifest,workerReports:reports,caseStart,directory}));
    result.drainSeconds=(drainedAt-result.commonClock.measurementEndMs)/1000;
    result.elapsedUntilSendingStoppedSeconds=Math.max(...reports.map(w=>w.generator.measurementEndAt))-caseStart;
    result.elapsedUntilSendingStoppedSeconds/=1000;
    result.metricSampleErrors=sampleErrors;
    if(sampleErrors){result.status='OVERLOADED_OR_INVALID';result.driverValidity.passed=false;result.driverValidity.reasons.push('Metric sample errors');}
    result.router=await routerState();
    validatePlacement(config,plan,manifest,result.router,resolved);
    result.workerCleanup={completed:true};
  }catch(e){
    result.status='FAILED';result.error=String(e.stack??e);clearInterval(sampling);
    const diagnostic=await Promise.all(children.map(async c=>{if(finalReports[c.worker])return finalReports[c.worker];try{return await c.rpc('diagnostic',null,5000);}catch(error){return{worker:c.worker,unavailable:String(error.message)};}}));
    result.diagnosticWorkers=diagnostic.map(w=>({worker:w.worker,counts:w.counts,files:w.files,unavailable:w.unavailable,errors:w.errors}));
    result.countsComplete=diagnostic.length===config.sharding.workers&&diagnostic.every(w=>w.counts);
    result.offeredUpdates=plan.seconds*plan.rate;
    for(const key of ['sentUpdates','receipts','notSent','unacknowledged','totalSentIncludingWarmup','totalAcceptedIncludingWarmup']){
      const observed=diagnostic.reduce((n,w)=>n+(w.counts?.[key]??0),0);result[key]=result.countsComplete?observed:null;
      if(!result.countsComplete)result[`observed_${key}`]=observed;
    }
    result.workerCleanup={completed:await stopChildren()};process.exitCode=1;
  }finally{
    if(aborting){result.status='FAILED';result.error=`Interrupted: ${report.interrupted}`;}
    result.workerLifecycle=children.map(c=>({worker:c.worker,pid:c.pid,exitCode:c.exitCode,signal:c.signal,exited:c.exited}));
    clearInterval(sampling);await waitUntil(()=>!samplingBusy,4000,'metric sampler').catch(()=>{});
    result.metricSampleErrors=sampleErrors;result.finishedAt=new Date().toISOString();
    await writeFile(path.join(output,`${index}-${plan.name}-metrics.json`),JSON.stringify(metrics));
    await atomicJSON(path.join(output,'report.json'),report);
  }
  console.log(JSON.stringify({case:plan.name,status:result.status,sharding:config.sharding,accepted:result.receipts,driverValidity:result.driverValidity}));
  if(result.status!=='PASSED')break;await sleep(2000);
}
report.finishedAt=new Date().toISOString();report.workerCleanup={completed:children.every(c=>c.exited)};
await atomicJSON(path.join(output,'report.json'),report);
normalExit=true;process.stdin.destroy();
