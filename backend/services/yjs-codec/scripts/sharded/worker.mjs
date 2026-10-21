import { randomUUID } from 'node:crypto';
import { mkdir, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { performance, monitorEventLoopDelay } from 'node:perf_hooks';
import { Y,WebSocket,now,sleepUntil,waitUntil,distribution,generateSamples,crc,frame,sampleForPacket,expectedCount } from './shared.mjs';
import { createReceiveBatcher } from './receive-batcher.mjs';
let receiverBatcher;
let config,plan,manifest,samples,worker,index,directory,peers=[],byClient,owned=new Map();
let sentAt,receiptAt,receiptSeq,observedSeq,durableAt,errors={},examples=[],stop=false,closing=false,heartbeat;
let normalShutdown=false;
let applyMs=0,applyCount=0,unexpectedCloses=0,generator,caseStart,measuredEnded,caseCpuStart,wholeCpu;
const loop=monitorEventLoopDelay({resolution:10});
function error(code,detail){
  const first=!stop;errors[code]=(errors[code]??0)+1;if(examples.length<10)examples.push(String(detail));stop=true;receiverBatcher?.close();
  if(first&&process.connected)process.send({type:'fatal',worker,pid:process.pid,code,detail:String(detail)});
}
function control(peer,type,data){
  if(peer.ws.readyState!==WebSocket.OPEN)return false;
  if(!peer.corked){const socket=peer.ws._socket;socket.cork();peer.corked=true;setImmediate(()=>{peer.corked=false;socket.uncork();});}
  peer.ws.send(JSON.stringify({v:'0.1',type,requestId:randomUUID(),data}));return true;
}
function terminate(){closing=true;stop=true;receiverBatcher?.close();clearInterval(heartbeat);loop.disable();for(const p of peers){p.ws?.terminate();p.doc.destroy();}}
process.on('disconnect',()=>{terminate();process.exit(normalShutdown?0:1);});
for(const signal of ['SIGTERM','SIGINT'])process.on(signal,()=>{terminate();process.exit(1);});
process.on('uncaughtException',e=>{error('WORKER_UNCAUGHT',e.stack);terminate();process.exitCode=1;process.disconnect?.();});
async function init(message){
  ({config,plan,manifest,worker,index,directory}=message);await mkdir(directory,{recursive:true});
  byClient=new Map(manifest.map(p=>[p.client,p]));samples=generateSamples(plan,manifest);
  const total=samples.length;sentAt=new Float64Array(total);receiptAt=new Float64Array(total);
  receiptSeq=new Uint32Array(total);observedSeq=new Uint32Array(total);durableAt=new Float64Array(total);
  receiverBatcher=createReceiveBatcher({reservedSeq:new Uint32Array(total),clock:now,
    applyBatch:(peer,batch)=>Y.transact(peer.doc,()=>{for(const item of batch)Y.applyUpdate(peer.doc,item.payload);},null,false),
    commit:(peer,item,at)=>{
      peer.receives[item.offset]=at;observedSeq[item.slot]=item.sequence;peer.lastSeq=item.sequence;peer.received++;
      if(!control(peer,'APPLIED',{serverSeq:String(item.sequence)}))throw new Error('Receiver socket closed before APPLIED enqueue');peer.applied++;
    },onFailure:e=>error('RECEIVE_BATCH_FAILURE',e.stack??e.message)});
  for(const p of manifest.filter(p=>p.index%config.sharding.workers===worker)){
    const peer={...p,doc:new Y.Doc(),lastSeq:0,chunks:[],progress:[],ready:false,received:0,applied:0,closed:false,
      receives:new Float64Array(expectedCount(plan,p.document,index))};peers.push(peer);owned.set(p.index,peer);
  }
  return{pid:process.pid,worker,clients:peers.map(p=>p.index),totalSlots:total};
}
async function join(clientIndex){
  const peer=owned.get(clientIndex);if(!peer||peer.ws)throw new Error('JOIN ownership or duplicate error');
  const fallback=Math.floor(peer.index/plan.documents)%config.nodes.length;
  let port=config.router?.port??config.nodes[fallback].port,resolvedIndex=null;
  if(config.router?.tunnel===false){
    const response=await fetch(`http://127.0.0.1:${config.router.port}/route?document=${peer.document}`,{signal:AbortSignal.timeout(3000)});
    if(!response.ok)throw new Error('No healthy route');const destination=await response.json();
    if(!Number.isInteger(destination.index)||config.nodes[destination.index]?.port!==destination.port)throw new Error('Invalid resolved node identity');
    port=destination.port;resolvedIndex=destination.index;
  }
  peer.ws=new WebSocket(`ws://127.0.0.1:${port}/realtime?ticket=${peer.document}.${peer.client}`,
    {origin:'http://localhost:5173',perMessageDeflate:false});
  peer.ws.on('error',e=>{if(!closing)error('SOCKET_ERROR',e.message);});
  peer.ws.on('close',(code,reason)=>{peer.closed=true;if(!closing){unexpectedCloses++;error(`CLOSE_${code}`,reason);}});
  peer.ws.on('message',(data,binary)=>{
    if(closing||stop)return;
    try{
      if(binary){
        const packet=Buffer.from(data),s=sampleForPacket(packet,peer,byClient,samples,plan);
        const sequence=Number(packet.readBigUInt64BE(24)),offset=Math.floor(s.slot/plan.documents);
        // CRC, exact payload identity and document checks remain above, before admission.
        receiverBatcher.enqueue(peer,{slot:s.slot,offset,sequence,payload:packet.subarray(64)});return;
      }
      const message=JSON.parse(data.toString()),d=message.data??{},at=now();
      if(message.type==='HELLO')control(peer,'JOIN',{documentId:String(peer.document),clientInstanceId:peer.client,
        lastSeenServerSeq:'0',schemaVersion:1,recoveryAware:true});
      if(message.type==='SNAPSHOT_CHUNK')peer.chunks.push(Buffer.from(d.payload,'base64'));
      if(message.type==='SNAPSHOT_END'){
        Y.applyUpdate(peer.doc,Buffer.concat(peer.chunks));peer.chunks=[];peer.lastSeq=Number(d.serverSeq);
        if(peer.lastSeq!==0)throw new Error('Load phase must use fresh documents');control(peer,'APPLIED',{serverSeq:d.serverSeq});
      }
      if(message.type==='SYNC_READY')peer.ready=true;
      if(message.type==='ERROR')error(d.code??'SERVER_ERROR',JSON.stringify(d));
      if(message.type==='UPDATE_RECEIVED'){
        const clientSeq=Number(d.clientSeq),slot=(clientSeq-1)*plan.clients+peer.index,s=samples[slot],seq=Number(d.serverSeq);
        if(!Number.isSafeInteger(clientSeq)||!s||!sentAt[slot]||receiptAt[slot]||d.status!=='APPENDED'||
           !Number.isSafeInteger(seq)||seq<1||seq>expectedCount(plan,peer.document,index))throw new Error('Unexpected receipt');
        receiptAt[slot]=at;receiptSeq[slot]=seq;
      }
      if(message.type==='PROGRESS'){
        const seq=Number(d.archivedSeq),previous=peer.progress.at(-1)?.seq??-1;
        if(!Number.isSafeInteger(seq)||seq<0||seq<previous||seq>expectedCount(plan,peer.document,index))throw new Error('Invalid/regressed durable watermark');
        if(seq>previous)peer.progress.push({seq,at});
      }
    }catch(e){error('CLIENT_VALIDATION',e.stack??e.message);}
  });
  await waitUntil(()=>peer.ready||stop,15000,'JOIN/SYNC_READY');if(stop)throw new Error('Connection setup failed');
  return{clientIndex,resolvedIndex};
}
async function run(start){
  caseStart=start;const measureAt=start+plan.warmupSeconds*1000,endAt=measureAt+plan.seconds*1000;
  if(now()>start-100)throw new Error('Worker did not receive synchronized start at least 100 ms early');
  let measureStart,cpuStart,eluStart;
  const begin=()=>{if(measureStart!==undefined)return;measureStart=now();cpuStart=process.cpuUsage();eluStart=performance.eventLoopUtilization();loop.reset();};
  const timer=setTimeout(begin,Math.max(0,measureAt-now()));loop.enable();
  await sleepUntil(start);caseCpuStart=process.cpuUsage();
  heartbeat=setInterval(()=>{if(stop||closing)return;for(const p of peers){receiverBatcher.flushPeer(p);if(stop)return;control(p,'PING',{});
    const position=Buffer.from(Y.encodeRelativePosition(Y.createRelativePositionFromTypeIndex(p.doc.getText('content'),0))).toString('base64');
    control(p,'PRESENCE_UPDATE',{anchor:position,head:position});}},3000);
  try{
    for(const s of samples){
      if(s.clientIndex%config.sharding.workers!==worker)continue;if(stop)break;
      const due=start+s.slot*1000/plan.rate;await sleepUntil(due);if(stop)break;
      if(s.measured&&measureStart===undefined)begin();const peer=owned.get(s.clientIndex);
      receiverBatcher.flushPeer(peer);if(stop)break; // Charge flush delay to schedule/lateness, before sentAt.
      if(peer.ws.readyState!==WebSocket.OPEN||peer.ws.bufferedAmount>262144){error('GENERATOR_BACKPRESSURE','Socket not writable');break;}
      if(now()-due>1000){error('GENERATOR_LATE','Global arrival schedule more than one second late');break;}
      sentAt[s.slot]=now();Y.applyUpdate(peer.doc,s.payload);peer.ws.send(frame(peer,s));
    }
    if(!stop)await sleepUntil(endAt);measuredEnded=now();
    if(measureStart!==undefined){const cpu=process.cpuUsage(cpuStart),duration=measuredEnded-measureStart;
      generator={worker,pid:process.pid,cpuCores:(cpu.user+cpu.system)/(duration*1000),
        eventLoopUtilization:performance.eventLoopUtilization(eluStart).utilization,eventLoopDelayP95Ms:loop.percentile(95)/1e6,
        rssMiB:process.memoryUsage().rss/1048576,measurementStartAt:measureStart,measurementEndAt:measuredEnded,
        measurementStartLateMs:Math.max(0,measureStart-measureAt),measurementEndLateMs:Math.max(0,measuredEnded-endAt)};
    }
    return{worker,stop,errors,generator};
  }finally{clearTimeout(timer);loop.disable();}
}
async function drain(deadline){
  await waitUntil(()=>{if(stop)return true;receiverBatcher.flushAll();return samples.every(s=>s.clientIndex%config.sharding.workers!==worker||receiptAt[s.slot])&&
    peers.every(p=>p.received===p.receives.length&&p.applied===p.receives.length&&p.lastSeq===p.receives.length&&
      (p.progress.at(-1)?.seq??0)>=p.receives.length);},Math.max(0,deadline-now()),'global delivery/archive drain');
  if(!stop)receiverBatcher.assertIdle();
  if(stop)throw new Error('Worker invalid before drain');const drainedAt=now();if(drainedAt>deadline)throw new Error('Absolute drain deadline exceeded');return{worker,drainedAt};
}
async function finalize(validateText=true){
  // Coordinator calls this only after ALL drains and final metric scrape. Freeze late CLOSE/ERROR now.
  if(validateText){if(stop)throw new Error('Cannot successfully finalize a stopped worker');receiverBatcher.flushAll();receiverBatcher.assertIdle();}
  receiverBatcher.close(); // Diagnostics never apply or ACK queued work during asynchronous evidence writes.
  const receiveBatching=receiverBatcher.snapshot();applyMs=receiveBatching.totalMs;applyCount=receiveBatching.payloads;
  closing=true;stop=true;clearInterval(heartbeat);loop.disable();
  const expected=new Map();if(validateText) for(const s of samples){if(!expected.has(s.document))expected.set(s.document,new Y.Doc());Y.applyUpdate(expected.get(s.document),s.payload);}
  const documentChecks=[];
  for(const [id,doc]of expected){const text=doc.getText('content').toString();
    for(const peer of peers.filter(p=>p.document===id))if(peer.doc.getText('content').toString()!==text)error('TEXT_MISMATCH',`client ${peer.index}`);
    documentChecks.push({id,updates:expectedCount(plan,id,index),text});doc.destroy();}
  for(const s of samples){if(s.clientIndex%config.sharding.workers!==worker||!receiptAt[s.slot])continue;
    const progress=owned.get(s.clientIndex).progress;let lo=0,hi=progress.length;
    while(lo<hi){const mid=(lo+hi)>>>1;if(progress[mid].seq<receiptSeq[s.slot])lo=mid+1;else hi=mid;}
    if(progress[lo])durableAt[s.slot]=progress[lo].at;
  }
  const files={};for(const [name,array]of Object.entries({sentAt,receiptAt,receiptSeq,observedSeq,durableAt})){
    files[name]=path.join(directory,`${name}.${array instanceof Uint32Array?'u32':'f64'}`);
    await writeFile(files[name],Buffer.from(array.buffer));}
  const receiverReports=[];
  for(const p of peers){const file=path.join(directory,`receiver-${p.index}.f64`);await writeFile(file,Buffer.from(p.receives.buffer));
    receiverReports.push({index:p.index,client:p.client,document:p.document,nodeIndex:p.nodeIndex,file,
      received:p.received,applied:p.applied,lastSeq:p.lastSeq,progress:p.progress,verifiedText:validateText&&!errors.TEXT_MISMATCH});}
  const delays=samples.filter(s=>s.measured&&sentAt[s.slot]).map(s=>sentAt[s.slot]-(caseStart+s.slot*1000/plan.rate));
  if(caseCpuStart){const cpu=process.cpuUsage(caseCpuStart);wholeCpu=(cpu.user+cpu.system)/((now()-caseStart)*1000);}
  const warm=plan.warmupSeconds*plan.rate;
  const ownedSamples=samples.filter(s=>s.clientIndex%config.sharding.workers===worker),measured=ownedSamples.filter(s=>s.measured);
  const counts={totalSentIncludingWarmup:ownedSamples.filter(s=>sentAt[s.slot]).length,totalAcceptedIncludingWarmup:ownedSamples.filter(s=>receiptAt[s.slot]).length,
    offeredUpdates:measured.length,sentUpdates:measured.filter(s=>sentAt[s.slot]).length,receipts:measured.filter(s=>receiptAt[s.slot]).length};
  counts.notSent=counts.offeredUpdates-counts.sentUpdates;counts.unacknowledged=counts.sentUpdates-counts.receipts;
  const result={worker,pid:process.pid,files,receivers:receiverReports,documentChecks,errors,errorExamples:examples,counts,evidenceComplete:validateText,
    unexpectedCloses,generator,scheduleDelayMs:distribution(delays),verifiedClientDocuments:!validateText||errors.TEXT_MISMATCH?0:peers.length,
    clientApply:{calls:applyCount,totalMs:applyMs,meanMs:applyCount?applyMs/applyCount:null,semantics:'outer-transaction elapsed, amortized per original payload'},receiveBatching,generatorWholeCaseCpuCores:wholeCpu};
  await writeFile(path.join(directory,'worker-report.json'),JSON.stringify(result,null,2));terminate();return result;
}
process.on('message',async message=>{
  const {id,op}=message;
  try{let value;
    if(op==='clock')value={clockNs:String(process.hrtime.bigint()),pid:process.pid};
    else if(op==='init')value=await init(message.data);
    else if(op==='join')value=await join(message.data);
    else if(op==='placement'){for(const p of message.data){manifest[p.index].nodeIndex=p.nodeIndex;if(owned.has(p.index))owned.get(p.index).nodeIndex=p.nodeIndex;}value={worker};}
    else if(op==='run')value=await run(message.data);
    else if(op==='drain')value=await drain(message.data);
    else if(op==='finalize')value=await finalize();
    else if(op==='diagnostic')value=await finalize(false);
    else if(op==='shutdown'){normalShutdown=true;terminate();value={worker,stopped:true};}
    else throw new Error('Unknown worker command');
    if(process.connected)process.send({id,value},()=>{if(op==='shutdown'){process.disconnect();process.exit(0);}});
  }catch(e){error('WORKER_COMMAND',e.stack??e.message);if(process.connected)process.send({id,error:e.stack??String(e)});}
});
