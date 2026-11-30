import {readFile,writeFile,readdir,stat} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import path from 'node:path';
const root=path.resolve(process.argv[2]),out=path.resolve(process.argv[3]);
const read=async file=>JSON.parse(await readFile(file,'utf8'));
const calibrationScopes=[
  'it-e8548e71-6c15-49','it-b875bc93-a74d-43','it-ddff25fa-a861-45','it-384a6f4a-2605-41',
  'it-de47caed-0a66-49','it-742a5d3d-5b2b-43','it-0b876746-e27b-42','it-03676de7-81ed-4b',
  'it-19d2e935-4160-49','it-9c93ac6a-ee30-4c','it-8e580c82-56eb-46','it-ebf2c481-26d9-49','it-29704feb-e157-4c'];
const calibration=[];
for(const scope of calibrationScopes) {
  const dir=path.join(root,'cluster-load',scope),r=await read(path.join(dir,'report.json'));
  calibration.push({scope,routing:r.routing,wakeup:r.wakeup,router:r.router,startedAt:r.startedAt,finishedAt:r.finishedAt,
    classification:'Calibration, NOT included in the frozen matrix; tool versions/loads differ',
    cases:r.cases.map(c=>({name:c.name,status:c.status,rate:c.rate,clients:c.clients,seconds:c.seconds,mixed:c.mixed,
      sent:c.sentUpdates,receipts:c.receipts,errors:c.errors,errorExamples:c.errorExamples,
      receipt:c.receiptLatencyMs,remoteApply:c.remoteApplyLatencyMs,generator:c.generator,clientApply:c.clientApply,
      scheduleDelay:c.scheduleDelayMs,verifiedClientDocuments:c.verifiedClientDocuments})),cleanup:await read(path.join(dir,'cleanup.json'))});
}
await writeFile(path.join(out,'calibration.json'),JSON.stringify(calibration,null,2));
const soak=[];
for(const scope of ['it-b6a272cf-3dc7-48','it-91fc570c-cf67-4e']) {
  const dir=path.join(root,'cluster-load',scope);
  const report=await read(path.join(dir,'report.json'));
  const summary=await read(path.join(dir,'summary.json'));
  const raw=await read(path.join(dir,`0-${report.cases[0].name}-metrics.json`));
  soak.push({...summary,plannedSeconds:120,warmupSeconds:5,
    note:'Aborted during warmup on overload; no completed 120-second steady-state result, no steady-state p95',
    rejectionSamples:raw.map(s=>({elapsedMs:s.elapsedMs,nodes:s.nodes.map(n=>Object.fromEntries(Object.entries(n)
      .filter(([k])=>k.includes('worker_rejected_total')||k.includes('worker_queued'))))})),
    cleanup:await read(path.join(dir,'cleanup.json'))});
}
await writeFile(path.join(out,'extended-attempts.json'),JSON.stringify(soak,null,2));
const failures=(await readdir(path.join(root,'affinity-failure'))).filter(f=>f.startsWith('it-'));
const failureReports=await Promise.all(failures.map(f=>read(path.join(root,'affinity-failure',f,'report.json'))));
const verified=failureReports.filter(r=>r.status==='PASSED'&&r.archivedBeforeCrash===0).sort((a,b)=>a.finishedAt.localeCompare(b.finishedAt)).at(-1);
if(!verified) throw new Error('Missing unarchived-update failover evidence');
await writeFile(path.join(out,'failover-unarchived.json'),JSON.stringify(verified,null,2));
const suites=[];
for(const name of await readdir(path.join(root,'surefire-reports'))) {
  if(!name.startsWith('TEST-')||!name.endsWith('.xml')) continue;
  const file=path.join(root,'surefire-reports',name);
  const xml=await readFile(file,'utf8'),tag=xml.match(/<testsuite\s[^>]*>/)?.[0];
  const attr=key=>tag?.match(new RegExp(`\\b${key}="([^"]*)"`))?.[1];
  if(!tag) throw new Error(`Invalid Surefire suite: ${name}`);
  suites.push({name:attr('name'),file:name,modifiedAt:(await stat(file)).mtime.toISOString(),
    sha256:createHash('sha256').update(xml).digest('hex'),tests:Number(attr('tests')),failures:Number(attr('failures')),
    errors:Number(attr('errors')),skipped:Number(attr('skipped'))});
}
const totals=Object.fromEntries(['tests','failures','errors','skipped'].map(k=>[k,suites.reduce((s,t)=>s+t[k],0)]));
await writeFile(path.join(out,'regression.json'),JSON.stringify({totals,suites},null,2));
const artifacts={};
for(const name of ['comparison.json','calibration.json','extended-attempts.json','failover-unarchived.json','regression.json']) {
  const bytes=await readFile(path.join(out,name));
  artifacts[name]={bytes:bytes.length,sha256:createHash('sha256').update(bytes).digest('hex')};
}
await writeFile(path.join(out,'manifest.json'),JSON.stringify({
  createdAt:new Date().toISOString(),branch:'backend/experiment-document-affinity',
  optimizedBaselineRevision:'10c646d',matrixSourceRevision:'16c093a',reliabilitySourceRevision:'fa9c852',
  environment:{host:'Windows, Intel Core i7-14650HX, 16 GiB RAM',dependencies:'Shared Docker containers in WSL FedoraLinux-43',
    applicationNodes:2,heapPerNodeMiB:384,activeProcessorCountPerNode:4,writeWorkersPerNode:4,syncWorkersPerNode:4,
    workerQueueCapacity:16,pollIntervalMs:100,archiveBatchSize:32,redisAppendfsync:'always',
    notifications:'Opt-in; additional two hint workers and one subscription thread per node',
    java:'Amazon Corretto 21.0.12_9',node:'24.12.0'},
  evidence:{matrix:'3 repeats x 4 groups x 3 workloads; 5s warmup + 20s measurement, fixed arrivals, mixed edits',
    extended:'Both planned 120s affinity+wakeup runs aborted during warmup; NOT sustained-capacity passes',
    failover:'Application JVM killed with Redis head=2 and PG archived=0; shared dependencies remain healthy',
    regression:'Content, Redis, separate-process and affinity checks enabled; load tests run separately; MQ/E2E gates not enabled'},
  limitations:['One shared host; no dedicated load machine or CPU isolation',
    'Performance resolver/direct connection; fault test TCP tunnel; not a production gateway',
    'Controlled identity/Core permission fixtures, no browser DOM or IndexedDB',
    'Static soft affinity, not strict ownership, dynamic slot migration or storage sharding',
    'Per-run p95 range/median, not a pooled p95 or statistical confidence interval',
    'Partial failed load runs do not certify every in-flight update; successful cases verify all receivers and PG',
    'Raw logs/metrics/profiles remain in ignored local target; these normalized artifacts are committed'],artifacts
},null,2));
console.log(JSON.stringify({calibrationRuns:calibration.length,extendedAttempts:soak.length,failover:verified.scope,regression:totals}));
