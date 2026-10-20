// Test-only fixed-arrival workload. Each receiver really applies Yjs before APPLIED.
import * as Y from 'yjs';
import WebSocket from 'ws';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile, mkdir } from 'node:fs/promises';
import { performance, monitorEventLoopDelay } from 'node:perf_hooks';
import { setTimeout as sleep } from 'node:timers/promises';
import path from 'node:path';

const config = JSON.parse(await readFile(process.argv[2], 'utf8'));
if (['affinity','spread'].includes(config.routing) &&
    (!config.router || config.router.routing !== config.routing ||
     !Number.isInteger(config.router.port) || config.router.port < 1 || config.router.port > 65535))
  throw new Error('Requested routing requires verified router readiness; refusing direct fallback');
if (!/^it-[a-z0-9-]{1,29}$/.test(config.scope) || !config.nodes?.length || config.nodes.length > 4)
  throw new Error('Only isolated test nodes are allowed');
const output = path.resolve(config.output);
await mkdir(output, { recursive: true });
const report = { startedAt: new Date().toISOString(), scope: config.scope, node: process.version,
  routing:config.routing??'direct',wakeup:config.wakeup??false,router:config.router,
  nodes: config.nodes, cases: [], limitations: [
    `Separate application JVMs and Node load generator on one ${process.platform} host; shared container storage/codec`,
    'Controlled ticket/Core permissions; test-only loopback router, no production gateway/auth/RPC/MQ load',
    'Receiver timing includes Yjs apply, but no DOM/rendering or IndexedDB',
    'Fixed arrival slots; late slots and aborted workload are reported, never hidden as lower offered rate',
    'Synthetic independent writers; mixed mode also deletes own tail every fourth edit, not rich-text or large-file workloads'
  ] };
const table = Uint32Array.from({ length: 256 }, (_, i) => {
  let c = i; for (let j = 0; j < 8; j++) c = (c >>> 1) ^ (c & 1 ? 0x82f63b78 : 0); return c >>> 0;
});
function crc(bytes) { let c = 0xffffffff; for (const b of bytes) c = table[(c ^ b) & 255] ^ (c >>> 8); return (c ^ 0xffffffff) >>> 0; }
function distribution(values) {
  const a = values.filter(Number.isFinite).sort((a, b) => a - b);
  const p = n => a.length ? a[Math.ceil(a.length * n) - 1] : null;
  return { samples: a.length, p50: p(.5), p95: p(.95), p99: p(.99), max: p(1) };
}
async function waitUntil(predicate, ms, label) {
  const end = performance.now() + ms;
  while (!predicate()) { if (performance.now() > end) throw new Error(`Timed out: ${label}`); await sleep(20); }
}
function control(peer, type, data) {
  if (peer.ws.readyState !== WebSocket.OPEN) return;
  // Test-driver optimization, not a protocol change: preserve every APPLIED frame, but batch
  // TCP writes from one receive-loop turn. Profiling found native writev dominating this single
  // process simulating many independent browsers. ws exposes its net.Socket as _socket here.
  if(!peer.corked) {
    const socket=peer.ws._socket;socket.cork();peer.corked=true;
    setImmediate(()=>{peer.corked=false;socket.uncork();});
  }
  peer.ws.send(JSON.stringify({ v: '0.1', type, requestId: randomUUID(), data }));
}
function frame(peer, sample) {
  const packet = Buffer.alloc(64 + sample.payload.length);
  packet.writeUInt16BE(0x4358); packet[3] = 1; packet[4] = 1; packet.writeUInt16BE(64, 6);
  packet.writeBigUInt64BE(BigInt(peer.document), 8);
  Buffer.from(peer.client.replaceAll('-', ''), 'hex').copy(packet, 32);
  packet.writeBigUInt64BE(BigInt(sample.clientSeq), 48);
  packet.writeUInt32BE(sample.payload.length, 56); packet.writeUInt32BE(crc(sample.payload), 60);
  Buffer.from(sample.payload).copy(packet, 64); return packet;
}
function parseMetrics(text) {
  const selected = {};
  for (const line of text.split('\n')) {
    if (!/^(ccw_|process_cpu_usage|system_cpu_usage|jvm_memory_used_bytes|jvm_gc_pause_seconds_(count|sum))/.test(line)) continue;
    const at = line.lastIndexOf(' '); const value = Number(line.slice(at + 1));
    if (Number.isFinite(value)) selected[line.slice(0, at)] = value;
  }
  return selected;
}
async function runCase(plan, index) {
  const { clients, documents, rate } = plan;
  const seconds = plan.seconds ?? 20, warmupSeconds = plan.warmupSeconds ?? 5, chars = plan.chars ?? 32;
  if (![clients, documents, rate, seconds, warmupSeconds, chars].every(Number.isInteger) || clients < 2 || clients > 500 ||
      documents < 1 || documents > 32 || clients % documents || rate < 1 || rate > 2000 || seconds < 5 || seconds > 900 ||
      warmupSeconds < 0 || warmupSeconds > 20 || chars < 16 || chars > 1024) throw new Error('Unsafe load configuration');
  // Every simulated receiver owns a real Y.Doc. Do not turn 500 connections into an accidental
  // all-day heap test of the single Node driver. Larger runs require a separate driver design.
  if (clients > 128 && (seconds > 30 || rate > 25))
    throw new Error('250/500 connection cases are limited to 30 seconds and 25 total updates/second');
  const result = { ...plan, seconds, warmupSeconds, chars, status: 'RUNNING', startedAt: new Date().toISOString() };
  report.cases.push(result);
  const peers = [], samples = [], byKey = new Map(), errors = {}, examples = [], metrics = [];
  const totalSlots = (seconds + warmupSeconds) * rate;
  let stop = false, closing = false, heartbeat, sampling, samplingBusy = false, sampleErrors = 0, drainEnded = 0;
  let caseStart = 0, unexpectedCloses = 0, measuredEnded = 0;
  let applyMs=0,applyCount=0,caseCpuStart;
  const loop = monitorEventLoopDelay({ resolution: 10 });
  const error = (code, detail) => { errors[code] = (errors[code] ?? 0) + 1; if (examples.length < 10) examples.push(String(detail)); stop = true; };
  const scrape = async () => {
    if (samplingBusy) return; samplingBusy = true;
    try {
      const values = await Promise.all(config.nodes.map(async n => {
        const response = await fetch(`http://127.0.0.1:${n.managementPort}/actuator/prometheus`, { signal: AbortSignal.timeout(3000) });
        if (!response.ok) throw new Error(`Metrics HTTP ${response.status}`);
        return parseMetrics(await response.text());
      }));
      metrics.push({ elapsedMs: caseStart ? performance.now() - caseStart : -1, nodes: values });
    } catch { sampleErrors++; } finally { samplingBusy = false; }
  };
  try {
    // Generate deterministic independent CRDT writers before timing. Each phase uses fresh document IDs.
    for (let i = 0; i < clients; i++) {
      const document = 10 + index * 32 + (i % documents);
      // Spread each document's participants across nodes, not all on the same node.
      const nodeIndex = Math.floor(i / documents) % config.nodes.length;
      const peer = { client: randomUUID(), document, nodeIndex, doc: new Y.Doc(), samples: [], lastSeq: 0,
        chunks: [], progress: [], ready: false, received: 0, applied: 0, closed: false };
      peers.push(peer);
      const writer = new Y.Doc(); writer.clientID = i + 1;
      const count = Math.ceil((totalSlots - i) / clients);
      for (let s = 1; s <= count; s++) {
        let payload; const observe = update => { payload = update; };
        writer.once('update', observe);
        writer.transact(()=>{
          const text=writer.getText('content');
          if(plan.mixed && s%4===0 && text.length>=8) text.delete(text.length-8,8);
          text.insert(text.length, `${i}:${s}:`.padEnd(chars, String.fromCharCode(97 + i % 26)));
        });
        const slot = (s - 1) * clients + i;
        const sample = { client: peer.client, document, nodeIndex, clientSeq: s, payload, slot,
          measured: slot >= warmupSeconds * rate, receiverCount: 0 };
        peer.samples.push(sample); samples.push(sample); byKey.set(`${peer.client}:${s}`, sample);
      }
      writer.destroy();
    }
    samples.sort((a, b) => a.slot - b.slot);
    // Stagger JOIN so this test measures established editing, not a connection storm.
    for (const peer of peers) {
      const node = config.nodes[peer.nodeIndex];
      let port=config.router?.port??node.port;
      if(config.router?.tunnel===false) {
        const response=await fetch(`http://127.0.0.1:${config.router.port}/route?document=${peer.document}`);
        if(!response.ok) throw new Error('No healthy route');
        const destination=await response.json();port=destination.port;
      }
      peer.ws = new WebSocket(`ws://127.0.0.1:${port}/realtime?ticket=${peer.document}.${peer.client}`,
        { origin: 'http://localhost:5173', perMessageDeflate: false });
      peer.ws.on('error', e => { if (!closing) error('SOCKET_ERROR', e.message); });
      peer.ws.on('close', (code, reason) => { peer.closed = true; if (!closing) { unexpectedCloses++; error(`CLOSE_${code}`, reason); } });
      peer.ws.on('message', (data, binary) => {
        if (closing) return;
        try {
          if (binary) {
            const packet = Buffer.from(data), sequence = Number(packet.readBigUInt64BE(24));
            const uuid = packet.subarray(32, 48).toString('hex').replace(/(.{8})(.{4})(.{4})(.{4})(.{12})/, '$1-$2-$3-$4-$5');
            const sample = byKey.get(`${uuid}:${Number(packet.readBigUInt64BE(48))}`);
            if (packet.readUInt16BE(0) !== 0x4358 || packet[4] !== 2 || Number(packet.readBigUInt64BE(8)) !== peer.document ||
                sequence !== peer.lastSeq + 1 || !sample || !sample.sentAt ||
                packet.readUInt32BE(56) !== packet.length - 64 || packet.readUInt32BE(60) !== crc(packet.subarray(64)) ||
                !Buffer.from(sample.payload).equals(packet.subarray(64))) throw new Error('Invalid, missing, duplicate or wrong-document delivery');
            const applying=performance.now();Y.applyUpdate(peer.doc, packet.subarray(64));
            applyMs+=performance.now()-applying;applyCount++;
            const now = performance.now();
            // Per-peer contiguous sequence validation above already rejects duplicate delivery.
            peer.lastSeq = sequence; peer.received++; sample.receiverCount++;
            if(sample.measured && peer.client!==sample.client) (sample.remoteLatency??=[]).push(now-sample.sentAt);
            if (sample.measured && peer.nodeIndex !== sample.nodeIndex) {
              (sample.crossLatency ??= []).push(now - sample.sentAt);
              (sample.crossFromSchedule ??= []).push(now - (caseStart + sample.slot * 1000 / rate));
            }
            control(peer, 'APPLIED', { serverSeq: String(sequence) }); peer.applied++;
            return;
          }
          const message = JSON.parse(data.toString()), d = message.data ?? {}, now = performance.now();
          if (message.type === 'HELLO') control(peer, 'JOIN', { documentId: String(peer.document),
            clientInstanceId: peer.client, lastSeenServerSeq: '0', schemaVersion: 1, recoveryAware: true });
          if (message.type === 'SNAPSHOT_CHUNK') peer.chunks.push(Buffer.from(d.payload, 'base64'));
          if (message.type === 'SNAPSHOT_END') {
            Y.applyUpdate(peer.doc, Buffer.concat(peer.chunks)); peer.chunks = []; peer.lastSeq = Number(d.serverSeq);
            if (peer.lastSeq !== 0) throw new Error('Load phase must use a fresh document');
            control(peer, 'APPLIED', { serverSeq: d.serverSeq });
          }
          if (message.type === 'SYNC_READY') peer.ready = true;
          if (message.type === 'ERROR') error(d.code ?? 'SERVER_ERROR', JSON.stringify(d));
          if (message.type === 'UPDATE_RECEIVED') {
            const sample = byKey.get(`${peer.client}:${Number(d.clientSeq)}`);
            if (!sample?.sentAt || sample.receiptAt || d.status !== 'APPENDED') throw new Error('Unexpected receipt');
            sample.receiptAt = now; sample.serverSeq = Number(d.serverSeq);
          }
          if (message.type === 'PROGRESS') {
            const seq=Number(d.archivedSeq),previous=peer.progress.at(-1)?.seq??-1;
            if(seq<previous) throw new Error('Durable watermark regressed');
            if(seq>previous) peer.progress.push({seq,at:now});
          }
        } catch (e) { error('CLIENT_VALIDATION', e.message); }
      });
      await waitUntil(() => peer.ready || stop, 15000, 'JOIN/SYNC_READY');
      if (stop) throw new Error('Connection setup failed');
    }
    if(config.router) {
      const routes=await (await fetch(`http://127.0.0.1:${config.router.port}/`)).json();
      const perDocument=new Map();
      for(const peer of peers) {
        const ordinal=perDocument.get(peer.document)??0;
        peer.nodeIndex=routes.routes[peer.document][ordinal];perDocument.set(peer.document,ordinal+1);
        for(const sample of peer.samples) sample.nodeIndex=peer.nodeIndex;
      }
      result.placement=Object.fromEntries([...perDocument.keys()].map(id=>[id,routes.routes[id]]));
      for(const indices of Object.values(result.placement)) {
        if(config.routing==='affinity' && new Set(indices).size!==1 || config.routing==='spread' && new Set(indices).size!==config.nodes.length)
          throw new Error('Routing did not produce the intended placement');
      }
    }
    heartbeat = setInterval(() => {
      for (const p of peers) {
        control(p, 'PING', {});
        const position = Buffer.from(Y.encodeRelativePosition(Y.createRelativePositionFromTypeIndex(p.doc.getText('content'), 0))).toString('base64');
        control(p, 'PRESENCE_UPDATE', { anchor: position, head: position });
      }
    }, 3000);
    await scrape();
    sampling = setInterval(() => { void scrape(); }, 1000);
    caseStart = performance.now();caseCpuStart=process.cpuUsage(); let cpuStart, eluStart, measureStart;
    loop.enable();
    for (const sample of samples) {
      if (stop) break;
      const due = caseStart + sample.slot * 1000 / rate;
      const remaining = due - performance.now(); if (remaining > 0) await sleep(remaining);
      if (sample.measured && measureStart === undefined) {
        measureStart = performance.now(); cpuStart = process.cpuUsage(); eluStart = performance.eventLoopUtilization(); loop.reset();
      }
      const peer = peers[sample.slot % clients];
      if (peer.ws.readyState !== WebSocket.OPEN || peer.ws.bufferedAmount > 262144) { error('GENERATOR_BACKPRESSURE', 'Client socket is not writable'); break; }
      sample.scheduleDelayMs = performance.now() - due;
      if (sample.scheduleDelayMs > 1000) { error('GENERATOR_LATE', 'Arrival schedule fell more than one second behind'); break; }
      sample.sentAt = performance.now();
      Y.applyUpdate(peer.doc, sample.payload);
      peer.ws.send(frame(peer, sample));
    }
    if (!stop) await sleep(Math.max(0, caseStart + (seconds + warmupSeconds) * 1000 - performance.now()));
    measuredEnded = performance.now();
    if (measureStart !== undefined) {
      const cpu = process.cpuUsage(cpuStart), duration = measuredEnded - measureStart;
      result.generator = { cpuCores: (cpu.user + cpu.system) / (duration * 1000),
        eventLoopUtilization: performance.eventLoopUtilization(eluStart).utilization,
        eventLoopDelayP95Ms: loop.percentile(95) / 1e6, rssMiB: process.memoryUsage().rss / 1048576 };
    }
    loop.disable();
    if (!stop) {
      try {
        const expectedCounts=new Map();
        for(const s of samples) expectedCounts.set(s.document,(expectedCounts.get(s.document)??0)+1);
        await waitUntil(() => stop || samples.every(s => s.receiptAt && s.receiverCount === clients / documents) &&
          peers.every(p => (p.progress.at(-1)?.seq??0) >= expectedCounts.get(p.document)), 60000, 'delivery and archive drain');
      } catch (e) { error('DRAIN_TIMEOUT', e.message); }
    }
    drainEnded = performance.now();
    // Check actual client Yjs text against independently merged generated history, not just sequence counters.
    if (!stop) {
      const expected = new Map();
      for (const sample of samples) { if (!expected.has(sample.document)) expected.set(sample.document, new Y.Doc()); Y.applyUpdate(expected.get(sample.document), sample.payload); }
      result.documentChecks = [];
      for (const [id, doc] of expected) {
        const text = doc.getText('content').toString();
        for (const peer of peers.filter(p => p.document === id)) if (peer.doc.getText('content').toString() !== text) throw new Error('Yjs materialized text mismatch');
        result.documentChecks.push({ id, updates: samples.filter(s => s.document === id).length, text }); doc.destroy();
      }
      result.verifiedClientDocuments = peers.length;
    }
    result.status = stop ? 'OVERLOADED_OR_INVALID' : 'PASSED';
  } catch (e) {
    result.status = 'FAILED'; error('HARNESS_OR_SETUP', e.stack ?? e.message);
  } finally {
    clearInterval(heartbeat); clearInterval(sampling); loop.disable();
    await waitUntil(() => !samplingBusy, 4000, 'metric sampler').catch(() => {});
    await scrape();
    // Freeze observations only after the final scrape; a rejection's CLOSE can arrive later than ERROR.
    closing = true;
    if (stop && result.status === 'PASSED') result.status = 'OVERLOADED_OR_INVALID';
    const measured = samples.filter(s => s.measured), sent = measured.filter(s => s.sentAt), accepted = sent.filter(s => s.receiptAt);
    result.totalSentIncludingWarmup = samples.filter(s => s.sentAt).length;
    result.totalAcceptedIncludingWarmup = samples.filter(s => s.receiptAt).length;
    result.elapsedUntilSendingStoppedSeconds = measuredEnded && caseStart ? (measuredEnded - caseStart) / 1000 : null;
    result.offeredUpdates = seconds * rate; result.sentUpdates = sent.length; result.receipts = accepted.length;
    result.notSent = result.offeredUpdates - sent.length; result.unacknowledged = sent.length - accepted.length;
    result.actualMeasuredWindowSeconds = measuredEnded && caseStart ? Math.max(0, (measuredEnded - caseStart) / 1000 - warmupSeconds) : 0;
    result.acceptedWithinWindow = accepted.filter(s => s.receiptAt <= measuredEnded).length;
    result.drainSeconds = drainEnded && measuredEnded ? (drainEnded - measuredEnded) / 1000 : null;
    result.unexpectedCloses = unexpectedCloses; result.errors = errors; result.errorExamples = examples;
    result.receiptLatencyMs = distribution(accepted.map(s => s.receiptAt - s.sentAt));
    result.crossNodeApplyLatencyMs = distribution(sent.flatMap(s => s.crossLatency ?? []));
    result.remoteApplyLatencyMs = distribution(sent.flatMap(s=>s.remoteLatency??[]));
    result.crossNodeFromScheduleMs = distribution(sent.flatMap(s => s.crossFromSchedule ?? []));
    result.scheduleDelayMs = distribution(sent.map(s => s.scheduleDelayMs));
    if(config.trace) result.initialArrivals=samples.filter(s=>s.sentAt).slice(0,500).map(s=>({
      slot:s.slot,sentMs:s.sentAt-caseStart,scheduledMs:s.slot*1000/rate,
      receiptMs:s.receiptAt?s.receiptAt-caseStart:null}));
    const durable = [];
    for (const peer of peers) for (const s of peer.samples.filter(s => s.measured && s.receiptAt)) {
      let lo=0,hi=peer.progress.length;
      while(lo<hi) {const mid=(lo+hi)>>>1;if(peer.progress[mid].seq<s.serverSeq) lo=mid+1;else hi=mid;}
      const watermark = peer.progress[lo]; if (watermark) {s.durableDelayMs=watermark.at-s.sentAt;durable.push(s.durableDelayMs);}
    }
    result.durableNotificationLatencyMs = distribution(durable);
    result.minuteWindows=[];
    for(let start=0;start<seconds;start+=60) {
      const end=Math.min(start+60,seconds),window=sent.filter(s=>s.slot/rate-warmupSeconds>=start && s.slot/rate-warmupSeconds<end);
      result.minuteWindows.push({fromSecond:start,toSecond:end,sent:window.length,accepted:window.filter(s=>s.receiptAt).length,
        receiptMs:distribution(window.filter(s=>s.receiptAt).map(s=>s.receiptAt-s.sentAt)),
        remoteApplyMs:distribution(window.flatMap(s=>s.remoteLatency??[])),
        durableMs:distribution(window.map(s=>s.durableDelayMs)),scheduleDelayMs:distribution(window.map(s=>s.scheduleDelayMs))});
    }
    result.verifiedDeliveries = peers.reduce((n, p) => n + p.received, 0);
    result.metricSampleErrors = sampleErrors;
    result.clientApply={calls:applyCount,totalMs:applyMs,meanMs:applyCount?applyMs/applyCount:null};
    if(caseCpuStart) {
      const cpu=process.cpuUsage(caseCpuStart);
      result.generatorWholeCaseCpuCores=(cpu.user+cpu.system)/((performance.now()-caseStart)*1000);
    }
    if(config.router) result.router=await (await fetch(`http://127.0.0.1:${config.router.port}/`)).json();
    await writeFile(path.join(output, `${index}-${plan.name}-metrics.json`), JSON.stringify(metrics));
    peers.forEach(p => { p.ws?.terminate(); p.doc.destroy(); });
    result.finishedAt = new Date().toISOString();
    await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2));
    console.log(JSON.stringify({ case: plan.name, status: result.status, rate, clients, documents,
      receiptP95: result.receiptLatencyMs.p95, crossApplyP95: result.crossNodeApplyLatencyMs.p95,
      durableP95: result.durableNotificationLatencyMs.p95, accepted: result.receipts, errors }));
  }
}
for (const [i, plan] of config.cases.entries()) { await runCase(plan, i); await sleep(2000); }
report.finishedAt = new Date().toISOString();
await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2));
