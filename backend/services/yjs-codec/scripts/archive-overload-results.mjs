// Offline extraction only: no service requests, no application data deletion.
import {readFile,writeFile,mkdir,readdir,stat} from 'node:fs/promises';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';

const [target,planFile,destination]=process.argv.slice(2);
const read=async file=>JSON.parse(await readFile(file,'utf8'));
const plans=await read(planFile),out=path.resolve(destination);await mkdir(out,{recursive:true});
const sha=bytes=>createHash('sha256').update(bytes).digest('hex');
const distribution=values=>{const a=values.sort((x,y)=>x-y);return {count:a.length,max:a.at(-1)??null,p95:a[Math.ceil(a.length*.95)-1]??null};};
const runs=[];
for(const plan of plans.runs) {
  if(!/^it-[a-z0-9-]{1,29}$/.test(plan.scope)) throw new Error('Invalid scope');
  const dir=path.resolve(target,'cluster-load',plan.scope),cleanup=await read(path.join(dir,'cleanup.json'));
  if(!cleanup.completed) throw new Error('Incomplete cleanup: '+plan.scope);
  if(plan.invalidDriver) {runs.push({...plan,cleanup});continue;}
  execFileSync(process.execPath,[fileURLToPath(new URL('./summarize-load.mjs',import.meta.url)),dir],{stdio:'ignore'});
  const summary=await read(path.join(dir,'summary.json')),report=await read(path.join(dir,'report.json'));
  const timeline=[];
  for(const name of await readdir(dir)) {
    if(!name.endsWith('-timeline.json')) continue;
    const bytes=await readFile(path.join(dir,name)),trace=JSON.parse(bytes);
    const firstCodec=Math.min(...trace.events.filter(e=>e.phase==='codec_validate').map(e=>e.startMs));
    const initial=trace.events.filter(e=>e.startMs>=firstCodec&&e.startMs<firstCodec+1000);
    timeline.push({file:name,sha256:sha(bytes),recorded:trace.recorded,total:trace.total,truncated:trace.total>trace.recorded,
      window:'First second beginning at the first codec validation (not JOIN initialization)',
      firstFourCodecMs:initial.filter(e=>e.phase==='codec_validate').sort((a,b)=>a.startMs-b.startMs).slice(0,4).map(e=>e.durationMs),
      maxObservedQueued:Math.max(0,...initial.filter(e=>e.phase==='WRITE_submit').map(e=>e.queued)),
      writeWaitMs:distribution(initial.filter(e=>e.phase==='WRITE_wait').map(e=>e.durationMs)),
      redisAppendMs:distribution(initial.filter(e=>e.phase==='redis_append').map(e=>e.durationMs))});
  }
  const cases=[];
  for(const [i,c] of summary.cases.entries()) {
    const bytes=await readFile(path.join(dir,`${i}-${c.name}-metrics.json`)),samples=JSON.parse(bytes);
    const values=(sample,prefix)=>sample.nodes.flatMap(n=>Object.entries(n).filter(([k])=>k===prefix||k.startsWith(prefix+'{')).map(([,v])=>v));
    const last=samples.at(-1);
    const metricTrend=(c.minuteWindows??[]).map(w=>{
      const window=samples.filter(s=>s.elapsedMs>=(w.fromSecond+report.cases[i].warmupSeconds)*1000 && s.elapsedMs<=(w.toSecond+report.cases[i].warmupSeconds)*1000);
      const first=window[0],end=window.at(-1),duration=first&&end?(end.elapsedMs-first.elapsedMs)/1000:0;
      const sum=(sample,prefix,operation)=>sample.nodes.flatMap(n=>Object.entries(n).filter(([k])=>k.startsWith(prefix+'{')&&(!operation||k.includes(`operation="${operation}"`))).map(([,v])=>v)).reduce((a,b)=>a+b,0);
      const mean=(prefix,operation)=>{const count=first&&end?sum(end,prefix+'_count',operation)-sum(first,prefix+'_count',operation):0;
        return count?1000*(sum(end,prefix+'_sum',operation)-sum(first,prefix+'_sum',operation))/count:null;};
      return {fromSecond:w.fromSecond,toSecond:w.toSecond,sampleCount:window.length,
        codecMergeMeanMs:mean('ccw_load_codec_seconds','merge'),sqlSaveMeanMs:mean('ccw_load_store_seconds','save'),
        codecValidateMeanMs:mean('ccw_load_codec_seconds','validate'),
        archiveFailures:first&&end?end.nodes.flatMap(n=>Object.entries(n).filter(([k])=>k.startsWith('ccw_document_operation_seconds_count{')&&k.includes('operation="archive"')&&k.includes('outcome="failure"')).map(([,v])=>v)).reduce((a,b)=>a+b,0)
          -first.nodes.flatMap(n=>Object.entries(n).filter(([k])=>k.startsWith('ccw_document_operation_seconds_count{')&&k.includes('operation="archive"')&&k.includes('outcome="failure"')).map(([,v])=>v)).reduce((a,b)=>a+b,0):null,
        archiveLagAtEnd:end?Math.max(...values(end,'ccw_document_archive_lag')):null,
        archivedUpdatesPerSecond:duration?(sum(end,'ccw_document_archived_updates_total')-sum(first,'ccw_document_archived_updates_total'))/duration:null};
    });
    let placementEvidence;
    if(c.placement) {
      const expected=Array(summary.nodes).fill(0);
      for(const indices of Object.values(c.placement)) for(const node of indices) expected[node]++;
      const observed=samples[0].nodes.map(n=>Object.entries(n).filter(([k])=>k.startsWith('ccw_document_local_connections{')).reduce((sum,[,v])=>sum+v,0));
      if(JSON.stringify(expected)!==JSON.stringify(observed)) throw new Error('Unexpected node placement: '+plan.scope);
      placementEvidence={expectedConnections:expected,observedConnections:observed};
    }
    cases.push({...c,errorExamples:report.cases[i].errorExamples,
      placementEvidence,
      metricTrend,
      metricsSha256:sha(bytes),wholeRunMaxArchiveLag:Math.max(0,...samples.flatMap(s=>values(s,'ccw_document_archive_lag'))),
      wholeRunMaxQueueWaitMs:1000*Math.max(0,...samples.flatMap(s=>values(s,'ccw_document_write_queue_wait_seconds_max'))),
      finalWorkerRejected:last?values(last,'ccw_document_worker_rejected_total').reduce((a,b)=>a+b,0):null,
      finalAdmissionRejected:last?values(last,'ccw_document_write_admission_rejected_total').reduce((a,b)=>a+b,0):null,
      finalArchiveFailures:last?last.nodes.flatMap(n=>Object.entries(n).filter(([k])=>k.startsWith('ccw_document_operation_seconds_count{')&&k.includes('operation="archive"')&&k.includes('outcome="failure"')).map(([,v])=>v)).reduce((a,b)=>a+b,0):null,
      durableConfirmedSamples:report.cases[i].durableNotificationLatencyMs.samples,
      durableLatencyCoversAllAcceptedMeasuredUpdates:c.accepted>0&&c.accepted===report.cases[i].durableNotificationLatencyMs.samples,
      missingDurableConfirmations:c.accepted-report.cases[i].durableNotificationLatencyMs.samples});
  }
  runs.push({...plan,...summary,cases,timeline,rawReportSha256:sha(await readFile(path.join(dir,'report.json'))),
    durableChecks:await read(path.join(dir,'durable-checks.json')),cleanup});
}
const suites=[];
for(const name of await readdir(path.join(target,'surefire-reports'))) {
  if(!name.startsWith('TEST-')||!name.endsWith('.xml')) continue;
  const file=path.join(target,'surefire-reports',name),bytes=await readFile(file),tag=bytes.toString().match(/<testsuite\s[^>]*>/)?.[0];
  if(!tag) throw new Error('Invalid Surefire suite');
  const attr=key=>tag.match(new RegExp(`\\b${key}="([^"]*)"`))?.[1];
  suites.push({name:attr('name'),modifiedAt:(await stat(file)).mtime.toISOString(),sha256:sha(bytes),
    ...Object.fromEntries(['tests','failures','errors','skipped'].map(k=>[k,Number(attr(k))]))});
}
const totals=Object.fromEntries(['tests','failures','errors','skipped'].map(k=>[k,suites.reduce((sum,s)=>sum+s[k],0)]));
totals.passed=totals.tests-totals.failures-totals.errors-totals.skipped;
const regressionStart=Date.parse(plans.regressionConfiguration?.startedAfterUtc);
if(!Number.isFinite(regressionStart)) throw new Error('Record the final regression start time in plan.json');
if(suites.some(s=>Date.parse(s.modifiedAt)<regressionStart)) throw new Error('Stale Surefire report; do not mix old and new regression results');
if(totals.failures||totals.errors) throw new Error('Final regression failed; preserve and investigate the reports');
const failovers=[];
for(const entry of await readdir(path.join(target,'affinity-failure'),{withFileTypes:true})) {
  if(!entry.isDirectory()) continue;
  try {
    const file=path.join(target,'affinity-failure',entry.name,'report.json'),bytes=await readFile(file),report=JSON.parse(bytes);
    if(Date.parse(report.startedAt)>=regressionStart) failovers.push({...report,sha256:sha(bytes)});
  } catch(error) { if(error.code!=='ENOENT') throw error; }
}
if(failovers.length!==1||failovers[0].status!=='PASSED'||!failovers[0].cleanupCompleted)
  throw new Error('Expected exactly one successful, cleaned final failover test');
const codecProbes={before:await read(path.join(target,'codec-snapshot-before.json')),after:await read(path.join(target,'codec-snapshot-after.json'))};
if(codecProbes.before.payloadSha256!==codecProbes.after.payloadSha256 || !codecProbes.after.roundtripTextMatches)
  throw new Error('Codec probe payload/roundtrip verification failed');
const encoded=JSON.stringify({...plans,createdAt:new Date().toISOString(),runs,codecProbes,regression:{totals,suites,failover:failovers[0],
  javaLogSha256:sha(await readFile(path.join(target,'overload-final-regression.log'))),
  codecLogSha256:sha(await readFile(path.join(target,'overload-codec-regression.log')))}},null,2);
await writeFile(path.join(out,'results.json'),encoded);
await writeFile(path.join(out,'results.sha256'),sha(encoded)+'\n');
console.log(JSON.stringify({runs:runs.map(r=>({scope:r.scope,category:r.category,cases:r.cases?.map(c=>({name:c.name,status:c.status,seconds:c.measuredSeconds,accepted:c.accepted,remoteP95:c.remoteApplyMs.p95,completeSaveP95:c.durableLatencyCoversAllAcceptedMeasuredUpdates?c.durableNotificationMs.p95:null,missingDurable:c.missingDurableConfirmations}))})),regression:totals},null,2));
