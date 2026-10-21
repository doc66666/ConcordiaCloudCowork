// Deterministic, no sockets/services/processes. Run only under the outer supervisor.
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath,pathToFileURL } from 'node:url';
import { createReceiveBatcher } from './receive-batcher.mjs';
const here=path.dirname(fileURLToPath(import.meta.url));
const codec=process.env.SHARDED_CODEC_ROOT??path.resolve(here,'../../repo/backend/services/yjs-codec');
const {Y,generateSamples,manifestFor,frame,sampleForPacket}=await import(pathToFileURL(path.join(codec,'scripts/sharded/shared.mjs')));
function harness(options={}) {
  let time=100,next=1;const tasks=new Map(),events=[],failures=[],reservedSeq=new Uint32Array(64);
  const peers=Array.from({length:2},(_,index)=>({index,doc:{updates:[]},lastSeq:0,receives:new Float64Array(32),received:0,applied:0}));
  let batcher;
  batcher=createReceiveBatcher({reservedSeq,clock:()=>time,defer:f=>{const id=next++;tasks.set(id,f);return id;},cancel:id=>tasks.delete(id),
    applyBatch:(peer,batch)=>{events.push(['begin',peer.index]);time++;
      for(const [i,item]of batch.entries()) {events.push(['apply',peer.index,item.sequence]);peer.doc.updates.push(item.slot);time++;
        assert.equal(peer.receives[item.offset],0,'no completion before outer cleanup');
        if(options.applyErrorAt===i)throw new Error('apply failed');}
      if(options.reentrant)batcher.flushPeer(peer);
      if(options.closeFromApply)batcher.close();
      if(options.async)return Promise.resolve();
      time+=5;events.push(['cleanup',peer.index]);if(options.cleanupError)throw new Error('cleanup failed');},
    commit:(peer,item,at)=>{events.push(['ack',peer.index,item.sequence,at]);peer.receives[item.offset]=at;peer.lastSeq=item.sequence;peer.received++;peer.applied++;if(options.closeFromCommit)batcher.close();},
    onFailure:error=>failures.push(error.message),...options.config});
  const runOne=()=>{const [id,fn]=tasks.entries().next().value??[];assert.ok(fn,'one pending callback');tasks.delete(id);fn();};
  const enqueue=(peer,slot,sequence=slot+1,bytes=16)=>batcher.enqueue(peer,{slot,offset:slot,sequence,payload:new Uint8Array(bytes)});
  return {batcher,peers,tasks,events,failures,reservedSeq,runOne,enqueue};
}
test('all payloads and ordered ACKs complete only after outer cleanup',()=>{
  const h=harness(),p=h.peers[0];h.enqueue(p,0);h.enqueue(p,1);
  assert.equal(h.events.length,0);assert.equal(p.lastSeq,0);assert.deepEqual([...h.reservedSeq.slice(0,2)],[1,2]);
  assert.throws(()=>h.batcher.assertIdle(),/remains/);h.runOne();h.batcher.assertIdle();
  assert.deepEqual(h.events.map(e=>e[0]),['begin','apply','apply','cleanup','ack','ack']);
  assert.deepEqual(h.events.filter(e=>e[0]==='ack').map(e=>e.slice(2)),[[1,108],[2,108]]);
  assert.deepEqual([...p.receives.slice(0,2)],[108,108]);assert.equal(p.lastSeq,2);assert.equal(p.applied,2);
  assert.equal(h.batcher.snapshot().totalMs,8);assert.equal(h.batcher.snapshot().payloads,2);assert.equal(h.batcher.snapshot().batchSizes[2],1);
});
test('max eight frames flush immediately without waiting for a ninth or a timer',()=>{
  const h=harness(),p=h.peers[0];for(let i=0;i<7;i++)h.enqueue(p,i);assert.equal(p.received,0);
  h.enqueue(p,7);assert.equal(p.received,8);assert.equal(h.tasks.size,0);h.enqueue(p,8);assert.equal(p.received,8);h.runOne();
  assert.equal(p.received,9);assert.equal(h.batcher.snapshot().maxPeerPending,8);assert.equal(h.batcher.snapshot().batchSizes[8],1);assert.equal(h.batcher.snapshot().batchSizes[1],1);
});
test('byte cap flushes existing frames and never expands the bounded peer queue',()=>{
  const h=harness({config:{maxPeerBytes:200}}),p=h.peers[0];h.enqueue(p,0);h.enqueue(p,1);h.enqueue(p,2);
  assert.equal(p.received,2);assert.equal(h.batcher.snapshot().maxPeerQueuedBytes,160);h.batcher.flushAll();assert.equal(p.received,3);
  assert.throws(()=>h.enqueue(p,3,4,137),/bounded queue bytes/);assert.equal(h.failures.length,1);assert.equal(h.batcher.snapshot().closed,true);
});
test('pending duplicate identity is rejected before any false completion',()=>{
  const h=harness(),p=h.peers[0];h.enqueue(p,0);assert.throws(()=>h.enqueue(p,0,2),/queued server sequence/);
  assert.equal(p.received,0);assert.equal(h.batcher.snapshot().discardedOnClose,1);assert.equal(h.tasks.size,0);
});
test('gaps and committed duplicates invalidate rather than being normalized',()=>{
  const a=harness();assert.throws(()=>a.enqueue(a.peers[0],0,2),/queued server sequence/);
  const b=harness();b.enqueue(b.peers[0],0);b.runOne();assert.throws(()=>b.enqueue(b.peers[0],0,1),/queued server sequence/);assert.equal(b.peers[0].received,1);
});
test('worker-wide sequence reservation catches conflicting not-yet-applied receivers',()=>{
  const h=harness();h.enqueue(h.peers[0],0,1);h.enqueue(h.peers[1],1,1);
  assert.throws(()=>h.enqueue(h.peers[1],0,2),/queued server sequence/);assert.equal(h.events.length,0);assert.equal(h.batcher.snapshot().discardedOnClose,2);
});
test('server FIFO is retained even when global slot order differs',()=>{
  const h=harness(),p=h.peers[0];h.enqueue(p,2,1);h.enqueue(p,0,2);h.enqueue(p,1,3);h.batcher.flushAll();
  assert.deepEqual(p.doc.updates,[2,0,1]);assert.deepEqual(h.events.filter(e=>e[0]==='ack').map(e=>e[2]),[1,2,3]);
});
test('next-turn scheduling yields between bounded peer transactions',()=>{
  const h=harness();h.enqueue(h.peers[0],0);h.enqueue(h.peers[1],0);assert.equal(h.tasks.size,1);
  h.runOne();assert.equal(h.peers[0].received,1);assert.equal(h.peers[1].received,0);assert.equal(h.tasks.size,1);
  h.runOne();assert.equal(h.peers[1].received,1);h.batcher.assertIdle();
});
test('forced peer/all flushes cancel callbacks and preserve local-work ordering',()=>{
  const h=harness();h.enqueue(h.peers[0],0);h.enqueue(h.peers[1],0);h.batcher.flushPeer(h.peers[0]);h.events.push(['local-write']);
  assert.equal(h.peers[0].received,1);assert.equal(h.peers[1].received,0);h.batcher.flushAll();assert.equal(h.tasks.size,0);h.batcher.assertIdle();
  assert.ok(h.events.findIndex(e=>e[0]==='ack')<h.events.findIndex(e=>e[0]==='local-write'));
});
test('failure on second apply never commits or retries the partially mutated document',()=>{
  const h=harness({applyErrorAt:1}),p=h.peers[0];h.enqueue(p,0);h.enqueue(p,1);h.runOne();
  assert.equal(h.failures.length,1);assert.deepEqual(p.doc.updates,[0,1]);assert.equal(p.received,0);assert.equal(p.lastSeq,0);
  assert.equal(h.batcher.snapshot().payloads,0);assert.equal(h.batcher.snapshot().discardedOnClose,2);assert.throws(()=>h.batcher.flushAll(),/apply failed/);
});
test('outer cleanup failure is terminal and cannot be timed as a successful apply',()=>{
  const h=harness({cleanupError:true}),p=h.peers[0];h.enqueue(p,0);h.enqueue(p,1);h.runOne();
  assert.equal(p.applied,0);assert.equal(h.batcher.snapshot().totalMs,0);assert.equal(h.batcher.snapshot().payloads,0);assert.throws(()=>h.batcher.assertIdle(),/cleanup failed/);
});
test('close cancels callbacks; even a retained stale callback cannot mutate or ACK',()=>{
  const h=harness();h.enqueue(h.peers[0],0);const callback=[...h.tasks.values()][0];h.batcher.close();callback();h.batcher.close();
  assert.equal(h.events.length,0);assert.equal(h.tasks.size,0);assert.equal(h.batcher.snapshot().discardedOnClose,1);assert.throws(()=>h.enqueue(h.peers[0],1),/closed/);
});
test('asynchronous and reentrant transactions fail closed',()=>{
  for(const options of [{async:true},{reentrant:true}]){const h=harness(options);h.enqueue(h.peers[0],0);h.runOne();assert.equal(h.failures.length,1);assert.equal(h.peers[0].received,0);}
});
test('closing from transaction or commit prevents later commits and negative queue accounting',()=>{
  for(const options of [{closeFromApply:true},{closeFromCommit:true}]){const h=harness(options),p=h.peers[0];h.enqueue(p,0);h.enqueue(p,1);h.runOne();
    assert.equal(h.failures.length,1);assert.equal(p.received,options.closeFromCommit?1:0);assert.equal(h.batcher.snapshot().pending,0);assert.equal(h.batcher.snapshot().pendingBytes,0);assert.equal(h.batcher.snapshot().failed,true);}
});
test('real Yjs mixed multi-writer histories, sender preapply/echo and relative positions match eager',()=>{
  const plan={clients:4,documents:1,rate:4,seconds:5,warmupSeconds:1,chars:16,mixed:true};
  const ids=Array.from({length:4},(_,i)=>`00000000-0000-0000-0000-${String(i+1).padStart(12,'0')}`),manifest=manifestFor(plan,0,ids),samples=generateSamples(plan,manifest);
  const eager=new Y.Doc(),peer={doc:new Y.Doc(),lastSeq:0,receives:new Float64Array(samples.length),received:0,applied:0},acks=[],transactions=[];
  let clock=100;const callbacks=new Map();let id=0;
  peer.doc.on('afterTransaction',transaction=>transactions.push({local:transaction.local,origin:transaction.origin}));
  const b=createReceiveBatcher({reservedSeq:new Uint32Array(samples.length),clock:()=>clock++,defer:f=>{callbacks.set(++id,f);return id;},cancel:i=>callbacks.delete(i),
    applyBatch:(p,batch)=>Y.transact(p.doc,()=>{for(const item of batch)Y.applyUpdate(p.doc,item.payload);},null,false),
    commit:(p,item,at)=>{assert.equal(transactions.at(-1).local,false);assert.equal(transactions.at(-1).origin,null);p.receives[item.offset]=at;p.lastSeq=item.sequence;p.received++;p.applied++;acks.push(item.sequence);},
    onFailure:e=>{throw e;}});
  try{
    for(const sample of samples){
      if(sample.clientIndex===0){b.flushPeer(peer);Y.applyUpdate(peer.doc,sample.payload);Y.applyUpdate(eager,sample.payload);}
      Y.applyUpdate(eager,sample.payload);
      b.enqueue(peer,{slot:sample.slot,offset:sample.slot,sequence:sample.slot+1,payload:sample.payload});
      if(sample.slot%5===4){b.flushPeer(peer);assert.equal(peer.doc.getText('content').toString(),eager.getText('content').toString());
        const pos=Y.createRelativePositionFromTypeIndex(peer.doc.getText('content'),3);
        assert.equal(Y.createAbsolutePositionFromRelativePosition(pos,peer.doc).index,Y.createAbsolutePositionFromRelativePosition(pos,eager).index);}
    }
    b.flushAll();assert.equal(peer.doc.getText('content').toString(),eager.getText('content').toString());
    assert.deepEqual(Y.encodeStateVector(peer.doc),Y.encodeStateVector(eager));assert.deepEqual(Y.encodeStateAsUpdate(peer.doc),Y.encodeStateAsUpdate(eager));
    assert.deepEqual(acks,Array.from({length:samples.length},(_,i)=>i+1));assert.equal(peer.received,samples.length);assert.equal(b.snapshot().payloads,samples.length);
    assert.ok(b.snapshot().batches<samples.length);b.close();assert.equal(callbacks.size,0);
  }finally{b.close();peer.doc.destroy();eager.destroy();}
});
test('existing exact payload/CRC validation still rejects corruption before admission',()=>{
  const plan={clients:2,documents:1,rate:2,seconds:5,warmupSeconds:0,chars:16},ids=['00000000-0000-0000-0000-000000000001','00000000-0000-0000-0000-000000000002'];
  const manifest=manifestFor(plan,0,ids),samples=generateSamples(plan,manifest),byClient=new Map(manifest.map(p=>[p.client,p]));
  const packet=frame(manifest[0],samples[0]);packet[4]=2;packet.writeBigUInt64BE(1n,24);assert.equal(sampleForPacket(packet,manifest[0],byClient,samples,plan).slot,0);
  packet[packet.length-1]^=1;assert.throws(()=>sampleForPacket(packet,manifest[0],byClient,samples,plan),/corrupt/);
});
test('candidate worker wiring keeps latency, frame validation and fail-closed boundaries explicit',()=>{
  const s=fs.readFileSync(path.join(here,'worker.mjs'),'utf8');
  const send=s.slice(s.indexOf('for(const s of samples){',s.indexOf('async function run')));
  assert.ok(send.indexOf('receiverBatcher.flushPeer(peer)')<send.indexOf("error('GENERATOR_LATE'"));
  assert.ok(send.indexOf('receiverBatcher.flushPeer(peer)')<send.indexOf('sentAt[s.slot]=now()'));
  const receive=s.slice(s.indexOf('if(binary){'),s.indexOf('const message=JSON.parse'));
  assert.ok(receive.indexOf('sampleForPacket(')<receive.indexOf('receiverBatcher.enqueue'));
  assert.match(s,/heartbeat=setInterval\(\(\)=>\{if\(stop\|\|closing\)return;for\(const p of peers\)\{receiverBatcher.flushPeer\(p\)/);
  assert.match(s,/async function drain[\s\S]*receiverBatcher.flushAll\(\)[\s\S]*Absolute drain deadline exceeded/);
  const finalize=s.slice(s.indexOf('async function finalize'));
  assert.ok(finalize.indexOf('receiverBatcher.close()')<finalize.indexOf('await writeFile'));
  assert.match(s,/if\(!control\(peer,'APPLIED',[^\n]*throw new Error\('Receiver socket closed before APPLIED enqueue'\);peer.applied\+\+/);
  assert.match(s,/function terminate\(\)\{closing=true;stop=true;receiverBatcher\?\.close\(\)/);
});
