// Offline fixture tests: no sockets, services, workloads or child processes.
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { ExactSeries } from './exact-series.mjs';
import { mergeCase } from './merge.mjs';
import { Y,validatePlan,manifestFor,generateSamples,frame,sampleForPacket,validatePlacement } from './shared.mjs';
const temporary=fn=>{const dir=fs.mkdtempSync(path.join(os.tmpdir(),'sharded-unit-'));try{return fn(dir);}finally{fs.rmSync(dir,{recursive:true,force:true});}};
const ids=Array.from({length:4},(_,i)=>`00000000-0000-0000-0000-${String(i+1).padStart(12,'0')}`);
const plan={name:'fixture',clients:4,documents:1,rate:4,seconds:5,warmupSeconds:1,chars:16};
function fixture(directory,options={}){
  const p={...plan,...options},workers=options.workers??2,clients=Array.from({length:p.clients},(_,i)=>`00000000-0000-0000-0000-${String(i+1).padStart(12,'0')}`);
  const config={sharding:{workers},nodes:[{port:1},{port:2}],routing:'spread'},manifest=manifestFor(p,0,clients);manifest.forEach((peer,i)=>peer.nodeIndex=Math.floor(i/p.documents)%2);
  const total=(p.seconds+p.warmupSeconds)*p.rate,caseStart=1000,workerReports=[],step=1000/p.rate;
  const countFor=d=>Math.ceil((total-d)/p.documents);
  for(let worker=0;worker<workers;worker++){
    const dir=path.join(directory,`w${worker}`);fs.mkdirSync(dir);const files={},receivers=[],local=manifest.filter(peer=>peer.index%workers===worker),docs=new Set(local.map(peer=>peer.document));
    const raw={sentAt:new Float64Array(total),receiptAt:new Float64Array(total),receiptSeq:new Uint32Array(total),observedSeq:new Uint32Array(total),durableAt:new Float64Array(total)};
    let measuredSends=0;
    for(let slot=0;slot<total;slot++){
      const sent=caseStart+slot*step+10,seq=Math.floor(slot/p.documents)+1;
      if(docs.has(10+slot%p.documents))raw.observedSeq[slot]=seq;
      if((slot%p.clients)%workers===worker){raw.sentAt[slot]=sent;raw.receiptAt[slot]=sent+20;raw.receiptSeq[slot]=seq;raw.durableAt[slot]=sent+100;if(slot>=p.warmupSeconds*p.rate)measuredSends++;}
    }
    for(const [key,array]of Object.entries(raw)){files[key]=path.join(dir,key);fs.writeFileSync(files[key],Buffer.from(array.buffer));}
    for(const peer of local){
      const d=peer.document-10,count=countFor(d),array=Float64Array.from({length:count},(_,k)=>caseStart+(k*p.documents+d)*step+15),file=path.join(dir,`peer${peer.index}`);fs.writeFileSync(file,Buffer.from(array.buffer));
      receivers.push({...peer,file,received:count,applied:count,lastSeq:count,verifiedText:true,
        progress:Array.from({length:count},(_,k)=>({seq:k+1,at:caseStart+(k*p.documents+d)*step+110}))});
    }
    workerReports.push({worker,pid:100+worker,files,receivers,documentChecks:Array.from({length:p.documents},(_,d)=>({id:10+d,updates:countFor(d),text:`fixture-${d}`})),errors:{},errorExamples:[],unexpectedCloses:0,
      clientApply:{calls:receivers.reduce((n,r)=>n+r.received,0),totalMs:1},verifiedClientDocuments:local.length,generatorWholeCaseCpuCores:.1,scheduleDelayMs:{samples:measuredSends,p50:10,p95:10,p99:10,max:10},
      generator:{worker,pid:100+worker,cpuCores:.1,eventLoopUtilization:.2,eventLoopDelayP95Ms:1,rssMiB:40,
        measurementStartAt:caseStart+p.warmupSeconds*1000,measurementEndAt:caseStart+(p.warmupSeconds+p.seconds)*1000,measurementStartLateMs:0,measurementEndLateMs:0}});
  }
  return{config,plan:p,index:0,manifest,workerReports,caseStart,directory};
}
test('external nearest-rank sort is exact across many bounded chunks and ties',()=>temporary(dir=>{
  const values=[...Array.from({length:101},(_,i)=>100-i),1,1,99],series=new ExactSeries(dir,'values',{chunkValues:7,bufferValues:3});
  values.forEach(v=>series.add(v));const sorted=values.toSorted((a,b)=>a-b);
  assert.deepEqual(series.finish(),{samples:104,p50:sorted[Math.ceil(104*.5)-1],p95:sorted[Math.ceil(104*.95)-1],p99:sorted[Math.ceil(104*.99)-1],max:100});
  assert.equal(fs.readdirSync(dir).filter(n=>n.includes('.sort-')).length,0);
}));
test('empty exact series and invalid latency fail closed',()=>temporary(dir=>{
  const s=new ExactSeries(dir,'empty');assert.throws(()=>s.add(NaN));assert.throws(()=>s.add(-1));assert.deepEqual(s.finish(),{samples:0,p50:null,p95:null,p99:null,max:null});
}));
test('global deterministic payloads and real Yjs materialization are shard independent',()=>{
  const p=validatePlan({...plan,documents:2,mixed:true}),m=manifestFor(p,0,ids),a=generateSamples(p,m),b=generateSamples(p,m);
  assert.equal(a.length,24);for(let slot=0;slot<a.length;slot++){assert.equal(a[slot].clientIndex,slot%4);assert.equal(a[slot].document,10+slot%2);assert.deepEqual(a[slot].payload,b[slot].payload);}
  for(const document of [10,11]){const expected=new Y.Doc(),receiver=new Y.Doc(),history=a.filter(s=>s.document===document);
    history.forEach(s=>Y.applyUpdate(expected,s.payload));history.toReversed().forEach(s=>Y.applyUpdate(receiver,s.payload));
    assert.equal(receiver.getText('content').toString(),expected.getText('content').toString());expected.destroy();receiver.destroy();}
});
test('frame identity, CRC and payload validation retained',()=>{
  const m=manifestFor(plan,0,ids),samples=generateSamples(plan,m),byClient=new Map(m.map(p=>[p.client,p])),packet=frame(m[0],samples[0]);packet[4]=2;packet.writeBigUInt64BE(1n,24);
  assert.equal(sampleForPacket(packet,m[0],byClient,samples,plan).slot,0);
  const bad=Buffer.from(packet);bad[bad.length-1]^=1;assert.throws(()=>sampleForPacket(bad,m[0],byClient,samples,plan));
  assert.throws(()=>sampleForPacket(packet,{document:11},byClient,samples,plan));
});
test('serialized actual placement rejects fallback/mismatched resolver',()=>{
  const m=manifestFor(plan,0,ids),c={nodes:[{},{}],routing:'spread',router:{port:9}},routes={routes:{10:[0,1,0,1]}};
  assert.deepEqual(validatePlacement(c,plan,m,routes,[0,1,0,1]),{10:[0,1,0,1]});
  assert.throws(()=>validatePlacement(c,plan,m,routes,[1,1,0,1]));assert.throws(()=>validatePlacement(c,plan,m,{routes:{10:[0,0,0,0]}},[]));
});
test('global merge retains exact measured/warmup/remote/cross/own durable counts',()=>temporary(dir=>{
  const r=mergeCase(fixture(dir));assert.equal(r.status,'PASSED');assert.equal(r.offeredUpdates,20);assert.equal(r.sentUpdates,20);assert.equal(r.totalSentIncludingWarmup,24);
  assert.equal(r.verifiedDeliveries,96);assert.equal(r.verifiedClientDocuments,4);assert.equal(r.remoteApplyLatencyMs.samples,60);assert.equal(r.crossNodeApplyLatencyMs.samples,40);
  assert.equal(r.remoteApplyLatencyMs.p95,5);assert.equal(r.durableNotificationLatencyMs.p95,100);assert.equal(r.scheduleDelayMs.p95,10);assert.equal(r.minuteWindows[0].remoteApplyMs.samples,60);
}));
test('slowest worker ELU invalidates whole case, never averaged away',()=>temporary(dir=>{
  const f=fixture(dir);f.workerReports[0].generator.eventLoopUtilization=.9;const r=mergeCase(f);assert.equal(r.status,'OVERLOADED_OR_INVALID');assert.equal(r.generator.eventLoopUtilization,.9);
}));
test('missing worker schedule percentile invalidates despite valid merged percentile',()=>temporary(dir=>{
  const f=fixture(dir);delete f.workerReports[0].scheduleDelayMs.p95;const r=mergeCase(f);assert.equal(r.status,'OVERLOADED_OR_INVALID');assert.equal(r.scheduleDelayMs.p95,10);
}));
test('missing receiver rejects rather than normalizing counts',()=>temporary(dir=>{
  const f=fixture(dir);f.workerReports[0].receivers.pop();assert.throws(()=>mergeCase(f),/receiver/);
}));
test('receipt/delivery server sequence mismatch rejects',()=>temporary(dir=>{
  const f=fixture(dir),file=f.workerReports[0].files.observedSeq,buffer=fs.readFileSync(file);buffer.writeUInt32LE(9,0);fs.writeFileSync(file,buffer);assert.throws(()=>mergeCase(f),/sequence mismatch/);
}));
test('receive before actual sender timestamp rejects',()=>temporary(dir=>{
  const f=fixture(dir),file=f.workerReports[0].receivers[0].file,buffer=fs.readFileSync(file);buffer.writeDoubleLE(999,0);fs.writeFileSync(file,buffer);assert.throws(()=>mergeCase(f),/before send/);
}));
test('durable must be first covering watermark on own connection',()=>temporary(dir=>{
  const f=fixture(dir),file=f.workerReports[0].files.durableAt,buffer=fs.readFileSync(file);buffer.writeDoubleLE(1111,0);fs.writeFileSync(file,buffer);assert.throws(()=>mergeCase(f),/first covering/);
}));

test('multiple documents and uneven four-shard measured slots preserve exact attribution',()=>temporary(dir=>{
  const r=mergeCase(fixture(dir,{clients:8,documents:2,workers:4,rate:5}));assert.equal(r.status,'PASSED');
  assert.equal(r.sentUpdates,25);assert.equal(r.totalSentIncludingWarmup,30);assert.equal(r.verifiedDeliveries,120);
  assert.equal(r.remoteApplyLatencyMs.samples,75);assert.equal(r.crossNodeApplyLatencyMs.samples,50);
  assert.deepEqual(r.workers.map(w=>w.scheduleDelayMs.samples),[6,7,6,6]);assert.equal(r.documentChecks.length,2);
}));

test('sixteen shards preserve uneven global slots',()=>temporary(dir=>{
  const f=fixture(dir,{clients:18,documents:3,workers:16,rate:7}),r=mergeCase(f);
  assert.equal(r.status,'PASSED');assert.equal(r.sentUpdates,35);assert.equal(r.totalSentIncludingWarmup,42);
  assert.equal(r.verifiedDeliveries,252);assert.equal(r.verifiedClientDocuments,18);
  assert.equal(r.remoteApplyLatencyMs.samples,175);assert.equal(r.crossNodeApplyLatencyMs.samples,105);
  assert.equal(r.workers.reduce((n,w)=>n+w.scheduleDelayMs.samples,0),35);

}));

test('sixteenth worker overload invalidates global result',()=>temporary(dir=>{
  const f=fixture(dir,{clients:18,documents:3,workers:16,rate:7});
  f.workerReports[15].generator.eventLoopUtilization=.86;
  assert.equal(mergeCase(f).status,'OVERLOADED_OR_INVALID');
}));
