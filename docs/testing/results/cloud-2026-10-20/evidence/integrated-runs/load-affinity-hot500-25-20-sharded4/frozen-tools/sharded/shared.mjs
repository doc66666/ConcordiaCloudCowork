// Test-tool candidate only. Protocol/Yjs construction follows cluster-load.mjs at 8c85ea18.
import { existsSync } from 'node:fs';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { setTimeout as sleep } from 'node:timers/promises';
const moduleDirectory=path.dirname(fileURLToPath(import.meta.url));
const codecCandidates=[path.resolve(moduleDirectory,'../..'),path.resolve(moduleDirectory,'..'),path.resolve(moduleDirectory,'../../repo/backend/services/yjs-codec')];
export const codecRoot = process.env.SHARDED_CODEC_ROOT ?? codecCandidates.find(root=>existsSync(path.join(root,'package.json'))&&existsSync(path.join(root,'node_modules/yjs/package.json')));
if(!codecRoot)throw new Error('Cannot locate existing yjs-codec dependencies; set SHARDED_CODEC_ROOT explicitly, do not install during a workload');
const require = createRequire(path.join(codecRoot, 'package.json'));
export const Y = require('yjs');
export const WebSocket = require('ws');
export const now = () => Number(process.hrtime.bigint()) / 1e6;
export const sleepUntil = async due => { while (now() < due) await sleep(Math.max(0, due - now())); };
export async function waitUntil(predicate, ms, label) {
  const end = now() + ms;
  while (!predicate()) { if (now() > end) throw new Error(`Timed out: ${label}`); await sleep(20); }
}
export function distribution(values) {
  const a = [...values].filter(Number.isFinite).sort((x,y)=>x-y);
  const p = n => a.length ? a[Math.ceil(a.length*n)-1] : null;
  return {samples:a.length,p50:p(.5),p95:p(.95),p99:p(.99),max:p(1)};
}
export function validatePlan(plan) {
  const p = {...plan,seconds:plan.seconds??20,warmupSeconds:plan.warmupSeconds??5,chars:plan.chars??32};
  const {clients,documents,rate,seconds,warmupSeconds,chars} = p;
  if (!/^[a-zA-Z0-9_-]{1,80}$/.test(p.name??'') ||
      ![clients,documents,rate,seconds,warmupSeconds,chars].every(Number.isInteger) ||
      clients<2 || clients>500 || documents<1 || documents>32 || clients%documents ||
      rate<1 || rate>2000 || seconds<5 || seconds>900 || warmupSeconds<0 || warmupSeconds>20 || chars<16 || chars>1024)
    throw new Error('Unsafe load configuration');
  const totalSlots=(seconds+warmupSeconds)*rate;
  // Explicit new driver envelope, not a claim that its RSS fits the outer supervisor budget.
  if(totalSlots<documents)throw new Error('Every configured document must have generated updates');
  if (totalSlots*clients/documents > 20_000_000 || totalSlots*(chars+128)>128*1048576)
    throw new Error('Candidate bounded raw-receiver/payload envelope exceeded');
  return p;
}
export function manifestFor(plan,index,clients) {
  return clients.map((client,i)=>({client,index:i,document:10+index*32+i%plan.documents,nodeIndex:null}));
}
export function generateSamples(plan,manifest) {
  const total=(plan.seconds+plan.warmupSeconds)*plan.rate, samples=new Array(total);
  for (const peer of manifest) {
    const writer=new Y.Doc(); writer.clientID=peer.index+1;
    const count=Math.max(0,Math.ceil((total-peer.index)/plan.clients));
    for(let clientSeq=1;clientSeq<=count;clientSeq++) {
      let payload; writer.once('update', update=>{payload=update;});
      writer.transact(()=>{
        const text=writer.getText('content');
        if(plan.mixed && clientSeq%4===0 && text.length>=8) text.delete(text.length-8,8);
        text.insert(text.length,`${peer.index}:${clientSeq}:`.padEnd(plan.chars,String.fromCharCode(97+peer.index%26)));
      });
      const slot=(clientSeq-1)*plan.clients+peer.index;
      samples[slot]={slot,client:peer.client,clientIndex:peer.index,document:peer.document,clientSeq,
        payload,measured:slot>=plan.warmupSeconds*plan.rate};
    }
    writer.destroy();
  }
  return samples;
}
export const table=Uint32Array.from({length:256},(_,i)=>{let c=i;for(let j=0;j<8;j++)c=(c>>>1)^(c&1?0x82f63b78:0);return c>>>0;});
export function crc(bytes){let c=0xffffffff;for(const b of bytes)c=table[(c^b)&255]^(c>>>8);return(c^0xffffffff)>>>0;}
export function frame(peer,sample){
  const p=Buffer.alloc(64+sample.payload.length);p.writeUInt16BE(0x4358);p[3]=1;p[4]=1;p.writeUInt16BE(64,6);
  p.writeBigUInt64BE(BigInt(peer.document),8);Buffer.from(peer.client.replaceAll('-',''),'hex').copy(p,32);
  p.writeBigUInt64BE(BigInt(sample.clientSeq),48);p.writeUInt32BE(sample.payload.length,56);p.writeUInt32BE(crc(sample.payload),60);
  Buffer.from(sample.payload).copy(p,64);return p;
}
export function sampleForPacket(packet,peer,byClient,samples,plan){
  if(packet.length<64 || packet.readUInt16BE(0)!==0x4358 || packet[4]!==2 || packet.readUInt16BE(6)!==64 ||
     Number(packet.readBigUInt64BE(8))!==peer.document) throw new Error('Invalid binary header/document');
  const uuid=packet.subarray(32,48).toString('hex').replace(/(.{8})(.{4})(.{4})(.{4})(.{12})/,'$1-$2-$3-$4-$5');
  const sender=byClient.get(uuid), clientSeq=Number(packet.readBigUInt64BE(48));
  if(!sender || !Number.isSafeInteger(clientSeq) || clientSeq<1) throw new Error('Unknown sender/client sequence');
  const s=samples[(clientSeq-1)*plan.clients+sender.index];
  if(!s || s.document!==peer.document || packet.readUInt32BE(56)!==packet.length-64 ||
     packet.readUInt32BE(60)!==crc(packet.subarray(64)) || !Buffer.from(s.payload).equals(packet.subarray(64)))
    throw new Error('Missing, corrupt or wrong-document delivery');
  return s;
}
export function parseMetrics(text){
  const selected={};for(const line of text.split('\n')){
    if(!/^(ccw_|process_cpu_usage|system_cpu_usage|jvm_memory_used_bytes|jvm_gc_pause_seconds_(count|sum))/.test(line))continue;
    const at=line.lastIndexOf(' '),value=Number(line.slice(at+1));if(Number.isFinite(value))selected[line.slice(0,at)]=value;
  }return selected;
}
export function expectedCount(plan,document,index){
  const d=document-(10+index*32),total=(plan.seconds+plan.warmupSeconds)*plan.rate;
  return Math.max(0,Math.ceil((total-d)/plan.documents));
}
export function validatePlacement(config,plan,manifest,routes,resolved){
  const perDoc=new Map(),placement={};
  for(const peer of manifest){
    const ordinal=perDoc.get(peer.document)??0;perDoc.set(peer.document,ordinal+1);
    const index=config.router?routes?.routes?.[peer.document]?.[ordinal]:Math.floor(peer.index/plan.documents)%config.nodes.length;
    if(!Number.isInteger(index)||index<0||index>=config.nodes.length)throw new Error('Missing/invalid actual placement');
    if(resolved[peer.index]!==null && resolved[peer.index]!==undefined && resolved[peer.index]!==index)
      throw new Error('Resolver identity does not match serialized route ordinal');
    peer.nodeIndex=index;(placement[peer.document]??=[]).push(index);
  }
  for(const [doc,indices] of Object.entries(placement)){
    if(config.router && routes.routes[doc].length!==indices.length)throw new Error('Unexpected extra router participant');
    if(config.routing==='affinity'&&new Set(indices).size!==1 || config.routing==='spread'&&new Set(indices).size!==config.nodes.length)
      throw new Error('Routing did not produce intended placement');
  }return placement;
}
