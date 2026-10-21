import fs from 'node:fs';
import path from 'node:path';
import { ExactSeries,readArray } from './exact-series.mjs';
// Strict post-measurement merge. No worker percentile is ever used as a global percentile.
export function mergeCase({config,plan,index,manifest,workerReports,caseStart,directory}) {
  const {clients,documents,rate,seconds,warmupSeconds}=plan,total=(seconds+warmupSeconds)*rate,warm=warmupSeconds*rate;
  const end=caseStart+(warmupSeconds+seconds)*1000,seriesDirectory=path.join(directory,'exact-series');fs.mkdirSync(seriesDirectory);
  const make=name=>new ExactSeries(seriesDirectory,name),all={receipt:make('receipt'),remote:make('remote'),cross:make('cross'),crossSchedule:make('cross-schedule'),schedule:make('schedule'),durable:make('durable')};
  const minutes=Array.from({length:Math.ceil(seconds/60)},(_,i)=>({fromSecond:i*60,toSecond:Math.min(seconds,(i+1)*60),sent:0,accepted:0,
    receipt:make(`minute-${i}-receipt`),remote:make(`minute-${i}-remote`),durable:make(`minute-${i}-durable`),schedule:make(`minute-${i}-schedule`)}));
  try {
  const send=new Float64Array(total),receipt=new Float64Array(total),receiptSeq=new Uint32Array(total),durable=new Float64Array(total);
  if(workerReports.length!==config.sharding.workers || new Set(workerReports.map(w=>w.worker)).size!==config.sharding.workers)throw new Error('Missing/duplicate worker report');
  const errors={},examples=[],receivers=[];let unexpectedCloses=0,applyCalls=0,applyMs=0;
  for(const w of workerReports){
    if(w.generator?.worker!==w.worker||w.generator?.pid!==w.pid)throw new Error('Worker metric identity mismatch');
    if(!Number.isInteger(w.worker)||w.worker<0||w.worker>=config.sharding.workers)throw new Error('Invalid worker identity');
    for(const [k,v]of Object.entries(w.errors)){errors[k]=(errors[k]??0)+v;}examples.push(...w.errorExamples);unexpectedCloses+=w.unexpectedCloses;
    applyCalls+=w.clientApply.calls;applyMs+=w.clientApply.totalMs;receivers.push(...w.receivers);
    for(const [name,target,Type]of [['sentAt',send,Float64Array],['receiptAt',receipt,Float64Array],['receiptSeq',receiptSeq,Uint32Array],['durableAt',durable,Float64Array]]){
      const data=readArray(w.files[name],Type,total);
      for(let slot=0;slot<total;slot++){
        const owner=(slot%clients)%config.sharding.workers;
        if(owner!==w.worker&&data[slot]!==0)throw new Error('Worker wrote another sender slot');
        if(owner===w.worker)target[slot]=data[slot];
      }
    }
  }
  if(receivers.length!==clients || new Set(receivers.map(p=>p.index)).size!==clients)throw new Error('Missing/duplicate receiver report');
  const checks=workerReports[0].documentChecks;
  if(checks.length!==documents||new Set(checks.map(d=>d.id)).size!==documents)throw new Error('Missing global document checks');
  for(const w of workerReports)if(JSON.stringify(w.documentChecks)!==JSON.stringify(checks)||w.verifiedClientDocuments!==w.receivers.length)
    throw new Error('Workers disagree on full global-history text or failed any receiver text');
  let sent=0,accepted=0,sentAll=0,acceptedAll=0,within=0,deliveries=0,expectedCross=0;
  const receiverByIndex=new Map(receivers.map(p=>[p.index,p])),nodeCounts=new Map();
  for(const peer of manifest){const key=`${peer.document}:${peer.nodeIndex}`;nodeCounts.set(key,(nodeCounts.get(key)??0)+1);}
  for(let slot=warm;slot<total;slot++){const sender=manifest[slot%clients];expectedCross+=clients/documents-nodeCounts.get(`${sender.document}:${sender.nodeIndex}`);}
  for(const p of receivers){let seq=-1,at=-Infinity;for(const point of p.progress){
    if(!Number.isSafeInteger(point.seq)||point.seq<=seq||!Number.isFinite(point.at)||point.at<at)throw new Error('Invalid raw PROGRESS chronology');seq=point.seq;at=point.at;}}
  for(let slot=0;slot<total;slot++){
    const s=send[slot],r=receipt[slot],d=durable[slot],seq=receiptSeq[slot];
    if(!Number.isFinite(s)||!Number.isFinite(r)||!Number.isFinite(d)||s<=0||r<s||d<s||seq<1)throw new Error(`Missing/invalid send, receipt, durable evidence at slot ${slot}`);
    const progress=receiverByIndex.get(slot%clients)?.progress;if(!progress)throw new Error('Missing sender progress');
    let lo=0,hi=progress.length;while(lo<hi){const mid=(lo+hi)>>>1;if(progress[mid].seq<seq)lo=mid+1;else hi=mid;}
    if(progress[lo]?.at!==d)throw new Error('Durable timestamp is not first covering PROGRESS on sender connection');
    const due=caseStart+slot*1000/rate;if(s+0.01<due)throw new Error('Sender sent before global slot');
    sentAll++;acceptedAll++;
    if(slot<warm)continue;sent++;accepted++;if(r<=end)within++;
    const minute=minutes[Math.floor((slot/rate-warmupSeconds)/60)],delay=Math.max(0,s-due);
    all.receipt.add(r-s);all.schedule.add(delay);all.durable.add(d-s);minute.sent++;minute.accepted++;
    minute.receipt.add(r-s);minute.schedule.add(delay);minute.durable.add(d-s);
  }
  for(const w of workerReports){
    const observed=readArray(w.files.observedSeq,Uint32Array,total),docs=new Set(w.receivers.map(p=>p.document));
    for(let slot=0;slot<total;slot++){
      const document=manifest[slot%clients].document;
      if(docs.has(document)?observed[slot]!==receiptSeq[slot]:observed[slot]!==0)throw new Error('Receipt/delivery server-sequence mismatch');
    }
  }
  for(const peer of receivers){
    const identity=manifest[peer.index];if(!identity||identity.client!==peer.client||identity.document!==peer.document||identity.nodeIndex!==peer.nodeIndex)
      throw new Error('Receiver identity/placement mismatch');
    const d=peer.document-(10+index*32),count=Math.max(0,Math.ceil((total-d)/documents));
    if(peer.received!==count||peer.applied!==count||peer.lastSeq!==count||!peer.verifiedText||!peer.progress.length||peer.progress.at(-1).seq!==count)
      throw new Error('Incomplete receiver delivery/APPLIED/text/durable validation');
    const seen=readArray(peer.file,Float64Array,count);
    for(let k=0;k<count;k++){
      const slot=k*documents+d,at=seen[k],sender=manifest[slot%clients];
      if(!Number.isFinite(at)||at<send[slot])throw new Error('Missing delivery, delivery before send, or incomparable clocks');deliveries++;
      if(slot<warm)continue;
      if(peer.index!==sender.index){all.remote.add(at-send[slot]);minutes[Math.floor((slot/rate-warmupSeconds)/60)].remote.add(at-send[slot]);}
      if(peer.nodeIndex!==sender.nodeIndex){all.cross.add(at-send[slot]);all.crossSchedule.add(at-(caseStart+slot*1000/rate));}
    }
  }
  if(deliveries!==total*clients/documents||all.remote.count!==seconds*rate*(clients/documents-1)||all.cross.count!==expectedCross)
    throw new Error('Global exact sample-count invariant failed');
  const distributions=Object.fromEntries(Object.entries(all).map(([k,s])=>[k,s.finish()]));
  const minuteWindows=minutes.map(m=>({fromSecond:m.fromSecond,toSecond:m.toSecond,sent:m.sent,accepted:m.accepted,
    receiptMs:m.receipt.finish(),remoteApplyMs:m.remote.finish(),durableMs:m.durable.finish(),scheduleDelayMs:m.schedule.finish()}));
  const workers=workerReports.map(w=>({...w.generator,scheduleDelayMs:w.scheduleDelayMs,verifiedClientDocuments:w.verifiedClientDocuments}));
  const reasons=[];
  for(const w of workers){
    if(!w || ![w.eventLoopUtilization,w.cpuCores,w.eventLoopDelayP95Ms,w.rssMiB,w.measurementStartLateMs,w.measurementEndLateMs,w.measurementStartAt,w.measurementEndAt].every(Number.isFinite))reasons.push('Missing/non-finite worker metrics');
    if(w.eventLoopUtilization<0||w.eventLoopUtilization>1||w.cpuCores<0||w.rssMiB<=0||w.eventLoopDelayP95Ms<0||w.measurementStartAt>=w.measurementEndAt)
      reasons.push(`worker ${w.worker} invalid metric range`);
    let expectedSends=0;for(let slot=warm;slot<total;slot++)if((slot%clients)%config.sharding.workers===w.worker)expectedSends++;
    if(!w.scheduleDelayMs||w.scheduleDelayMs.samples!==expectedSends||
       (expectedSends>0&&(!Number.isFinite(w.scheduleDelayMs.p95)||w.scheduleDelayMs.p95<0)))reasons.push(`worker ${w.worker} missing schedule observations`);
    if(w.eventLoopUtilization>.85)reasons.push(`worker ${w.worker} ELU > 0.85`);
    if(w.scheduleDelayMs?.samples&&w.scheduleDelayMs.p95>50)reasons.push(`worker ${w.worker} schedule p95 > 50 ms`);
    if(w.measurementStartLateMs>50||w.measurementEndLateMs>50)reasons.push(`worker ${w.worker} measurement boundary > 50 ms late`);
  }
  if(distributions.schedule.p95>50)reasons.push('Merged schedule p95 > 50 ms');
  const result={...plan,status:Object.keys(errors).length||unexpectedCloses?'OVERLOADED_OR_INVALID':reasons.length?'OVERLOADED_OR_INVALID':'PASSED',
    clientValidationStatus:Object.keys(errors).length||unexpectedCloses?'FAILED':'PASSED',driverValidity:{passed:!reasons.length,reasons},
    totalSentIncludingWarmup:sentAll,totalAcceptedIncludingWarmup:acceptedAll,offeredUpdates:seconds*rate,sentUpdates:sent,receipts:accepted,
    notSent:seconds*rate-sent,unacknowledged:sent-accepted,acceptedWithinWindow:within,
    actualMeasuredWindowSeconds:Math.max(...workers.map(w=>w.measurementEndAt)) /1000-(caseStart/1000+warmupSeconds),
    fixedMeasuredWindowSeconds:seconds,acceptedWithinWindowDefinition:'Receipt timestamp <= shared fixed measurement end, not late worker completion',
    unexpectedCloses,errors,errorExamples:examples.slice(0,10),verifiedDeliveries:deliveries,verifiedClientDocuments:clients,documentChecks:checks,
    receiptLatencyMs:distributions.receipt,remoteApplyLatencyMs:distributions.remote,crossNodeApplyLatencyMs:distributions.cross,
    crossNodeFromScheduleMs:distributions.crossSchedule,scheduleDelayMs:distributions.schedule,durableNotificationLatencyMs:distributions.durable,
    minuteWindows,workers,generator:{eventLoopUtilization:Math.max(...workers.map(w=>w.eventLoopUtilization)),
      cpuCores:workers.reduce((n,w)=>n+w.cpuCores,0),rssMiB:workers.reduce((n,w)=>n+w.rssMiB,0),
      eventLoopDelayP95Ms:Math.max(...workers.map(w=>w.eventLoopDelayP95Ms)),aggregation:'maximum worker ELU/loop p95; summed CPU/RSS; not total-tree peak'},
    generatorWholeCaseCpuCores:workerReports.reduce((n,w)=>n+w.generatorWholeCaseCpuCores,0),
    clientApply:{calls:applyCalls,totalMs:applyMs,meanMs:applyCalls?applyMs/applyCalls:null},
    rawEvidence:{directory,byteOrder:'native little-endian (Linux only)',clock:'same-host process.hrtime.bigint in ms; coordinator IPC brackets verified before/after',
      sampleIndex:'global slot; receiver offset k maps to slot k*documents + documentOrdinal',exactSeriesDirectory:seriesDirectory}};
  if(config.trace)result.initialArrivals=Array.from({length:Math.min(500,total)},(_,slot)=>({slot,sentMs:send[slot]-caseStart,scheduledMs:slot*1000/rate,receiptMs:receipt[slot]-caseStart}));
  return result;
  } finally {for(const s of Object.values(all))s.close();for(const m of minutes)for(const key of ['receipt','remote','durable','schedule'])m[key].close();}
}
