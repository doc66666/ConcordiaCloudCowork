// OPTIONAL test-driver optimization. Never combines, drops or rewrites Yjs payloads.
// Scheduling is next-turn only: no timer and no waiting to fill a batch.
export function createReceiveBatcher({
  reservedSeq, applyBatch, commit, onFailure, clock,
  defer=setImmediate, cancel=clearImmediate,
  maxBatch=8, maxPeerBytes=65536, turnBudgetMs=2,
}) {
  if (!(reservedSeq instanceof Uint32Array) || ![applyBatch,commit,onFailure,clock,defer,cancel].every(f=>typeof f==='function') ||
      !Number.isInteger(maxBatch) || maxBatch<1 || maxBatch>8 || !Number.isInteger(maxPeerBytes) || maxPeerBytes<65 ||
      !Number.isFinite(turnBudgetMs) || turnBudgetMs<=0) throw new Error('Invalid bounded receiver configuration');
  const states=new Map(),ready=new Set();
  let handle=null,closed=false,failure=null,inFlight=false,pending=0,pendingBytes=0;
  const stats={batches:0,payloads:0,totalMs:0,batchSizes:Array(9).fill(0),maxPeerPending:0,maxPeerQueuedBytes:0,
    maxPending:0,maxPendingBytes:0,queueWaitTotalMs:0,queueWaitMaxMs:0,discardedOnClose:0};
  function close() {
    if (handle!==null) { cancel(handle);handle=null; }
    closed=true;stats.discardedOnClose+=pending;pending=0;pendingBytes=0;ready.clear();
    for (const state of states.values()) { state.items=[];state.offsets.clear();state.bytes=0; }
  }
  function fail(error) {
    if (!failure) { failure=error instanceof Error?error:new Error(String(error));close();onFailure(failure); }
    return failure;
  }
  function assertOpen() { if (failure) throw failure;if (closed) throw new Error('Receiver batcher is closed'); }
  function schedule() {
    if (closed || handle!==null || !ready.size) return;
    handle=defer(()=>{
      handle=null;if (closed) return;const started=clock();
      try {
        for (const peer of ready) { flushPeer(peer);if (clock()-started>=turnBudgetMs) break; }
        schedule();
      } catch (error) { fail(error); }
    });
  }
  function enqueue(peer,item) {
    assertOpen();
    try {
      let state=states.get(peer);
      if (!state) { state={lastEnqueuedSeq:peer.lastSeq,items:[],offsets:new Set(),bytes:0};states.set(peer,state); }
      const {slot,offset,sequence,payload}=item,bytes=64+(payload?.byteLength??0);
      if (!Number.isSafeInteger(slot) || slot<0 || slot>=reservedSeq.length ||
          !Number.isSafeInteger(offset) || offset<0 || offset>=peer.receives.length ||
          !Number.isSafeInteger(sequence) || sequence!==state.lastEnqueuedSeq+1 || sequence>peer.receives.length ||
          peer.receives[offset] || state.offsets.has(offset) || (reservedSeq[slot] && reservedSeq[slot]!==sequence))
        throw new Error('Duplicate/non-contiguous/inconsistent queued server sequence');
      if (!(payload instanceof Uint8Array) || !payload.byteLength || bytes>maxPeerBytes)
        throw new Error('Receiver frame exceeds bounded queue bytes');
      // Full queue is flushed synchronously, never grown or silently dropped.
      if (state.items.length===maxBatch || state.bytes+bytes>maxPeerBytes) flushPeer(peer);
      assertOpen();
      const admitted={...item,bytes,enqueuedAt:clock()};
      reservedSeq[slot]=sequence;state.lastEnqueuedSeq=sequence;state.offsets.add(offset);state.items.push(admitted);
      state.bytes+=bytes;pending++;pendingBytes+=bytes;ready.add(peer);
      stats.maxPeerPending=Math.max(stats.maxPeerPending,state.items.length);stats.maxPeerQueuedBytes=Math.max(stats.maxPeerQueuedBytes,state.bytes);
      stats.maxPending=Math.max(stats.maxPending,pending);stats.maxPendingBytes=Math.max(stats.maxPendingBytes,pendingBytes);
      if (state.items.length===maxBatch) flushPeer(peer);
      schedule();
    } catch (error) { throw fail(error); }
  }
  function flushPeer(peer) {
    assertOpen();if (inFlight) throw fail(new Error('Reentrant receiver flush'));
    const state=states.get(peer);if (!state?.items.length) return;
    const batch=state.items;state.items=[];ready.delete(peer);inFlight=true;
    try {
      const started=clock();
      // applyBatch must synchronously return only after outer transaction cleanup.
      const returned=applyBatch(peer,batch);
      if (returned && typeof returned.then==='function') throw new Error('Async receiver transactions are forbidden');
      assertOpen();
      const completedAt=clock();
      if (!Number.isFinite(started) || !Number.isFinite(completedAt) || completedAt<started)
        throw new Error('Invalid receiver transaction timing');
      stats.batches++;stats.payloads+=batch.length;stats.totalMs+=completedAt-started;stats.batchSizes[batch.length]++;
      for (const item of batch) {
        const waiting=started-item.enqueuedAt;
        if (!Number.isFinite(waiting) || waiting<0) throw new Error('Invalid receiver queue timing');
        stats.queueWaitTotalMs+=waiting;stats.queueWaitMaxMs=Math.max(stats.queueWaitMaxMs,waiting);
        // Every original payload gets its own committed accounting and APPLIED.
        // All completions are conservatively AFTER outer transaction cleanup.
        commit(peer,item,completedAt);assertOpen();
        state.offsets.delete(item.offset);state.bytes-=item.bytes;pending--;pendingBytes-=item.bytes;
      }
    } catch (error) { throw fail(error); }
    finally { inFlight=false; }
    if (!ready.size && handle!==null) { cancel(handle);handle=null; }
  }
  function flushAll() {
    assertOpen();if (handle!==null) { cancel(handle);handle=null; }
    for (const peer of ready) flushPeer(peer);
    assertIdle();
  }
  function assertIdle() {
    if (failure) throw failure;
    if (pending || pendingBytes || ready.size || inFlight) throw new Error('Receiver queue/in-flight work remains');
  }
  function snapshot() {
    return {...stats,batchSizes:[...stats.batchSizes],maxBatch,maxPeerBytes,turnBudgetMs,pending,pendingBytes,inFlight,closed,
      failed:!!failure,mode:'next-turn-already-arrived',meanPayloadMs:stats.payloads?stats.totalMs/stats.payloads:null,
      meanQueueWaitMs:stats.payloads?stats.queueWaitTotalMs/stats.payloads:null};
  }
  return {enqueue,flushPeer,flushAll,assertIdle,close,snapshot};
}
