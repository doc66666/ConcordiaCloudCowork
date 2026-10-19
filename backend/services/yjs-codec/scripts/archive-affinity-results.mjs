// Derived benchmark artifacts only. Never touches running services or application data.
import { readFile,writeFile,mkdir } from 'node:fs/promises';
import path from 'node:path';
import { createHash } from 'node:crypto';
const [listFile,destination,revision]=process.argv.slice(2);
const runs=JSON.parse((await readFile(listFile,'utf8')).replace(/^\uFEFF/,''));
const output=path.resolve(destination);await mkdir(output,{recursive:true});
const documents=[],groups=new Map();let verifiedUpdates=0,verifiedReceivers=0;
const range=values=>{
  const a=values.filter(Number.isFinite).sort((x,y)=>x-y);
  return {samples:a.length,min:a[0]??null,median:a.length?a[Math.floor(a.length/2)]:null,max:a.at(-1)??null};
};
for(const run of Array.isArray(runs)?runs:[runs]) {
  const summary=JSON.parse(await readFile(path.join(run.directory,'summary.json'),'utf8'));
  const checks=JSON.parse(await readFile(path.join(run.directory,'durable-checks.json'),'utf8'));
  const cleanup=JSON.parse(await readFile(path.join(run.directory,'cleanup.json'),'utf8'));
  if(!cleanup.completed) throw new Error('Incomplete cleanup');
  const placementEvidence=[];
  for(const [index,c] of summary.cases.entries()) {
    if(c.status!=='PASSED') continue;
    const filename=`${index}-${c.name}-metrics.json`,raw=await readFile(path.join(run.directory,filename),'utf8');
    const first=JSON.parse(raw)[0];
    const observed=(name)=>first.nodes.map(n=>Object.entries(n).filter(([k])=>k.startsWith(name+'{')||k===name).reduce((s,[,v])=>s+v,0));
    const connections=Array(summary.nodes).fill(0),rooms=Array(summary.nodes).fill(0);
    for(const indices of Object.values(c.placement)) {
      for(const node of indices) connections[node]++;
      for(const node of new Set(indices)) rooms[node]++;
    }
    const actualConnections=observed('ccw_document_local_connections'),actualRooms=observed('ccw_document_local_rooms');
    if(JSON.stringify(connections)!==JSON.stringify(actualConnections)||JSON.stringify(rooms)!==JSON.stringify(actualRooms))
      throw new Error(`Unexpected server-side placement: ${summary.scope}/${c.name}`);
    placementEvidence.push({case:c.name,connections,rooms,observedConnections:actualConnections,observedRooms:actualRooms,
      metricsFile:filename,metricsSha256:createHash('sha256').update(raw).digest('hex')});
  }
  const record={repeat:run.repeat,...summary,durableChecks:checks,placementEvidence,cleanup};
  documents.push(record);
  for(const c of summary.cases) {
    const key=`${c.name}/${summary.routing}/${summary.wakeup}`;
    const group=groups.get(key)??{workload:c.name,routing:summary.routing,wakeup:summary.wakeup,runs:[]};
    group.runs.push({scope:summary.scope,repeat:run.repeat,...c});groups.set(key,group);
    if(c.status==='PASSED') {verifiedUpdates+=c.totalAcceptedIncludingWarmup;verifiedReceivers+=c.verifiedClientDocuments;}
  }
}
const comparison=[...groups.values()].map(g=>{
  const passed=g.runs.filter(r=>r.status==='PASSED');
  return {workload:g.workload,routing:g.routing,wakeup:g.wakeup,attempts:g.runs.length,passed:passed.length,
    remoteApplyP95MsAcrossSuccessfulRuns:range(passed.map(r=>r.remoteApplyMs?.p95)),
    receiptP95MsAcrossSuccessfulRuns:range(passed.map(r=>r.receiptMs.p95)),
    durableP95MsAcrossSuccessfulRuns:range(passed.map(r=>r.durableNotificationMs.p95)),
    syncRoundsAcrossSuccessfulRuns:range(passed.map(r=>r.syncRounds)),
    outcomes:g.runs.map(r=>({scope:r.scope,repeat:r.repeat,status:r.status,errors:r.errors}))};
});
const payload={revision,createdAt:new Date().toISOString(),verifiedUpdates,verifiedReceivers,
  notes:['Ranges/medians of per-run p95s, NOT a pooled p95 or statistical confidence interval',
    'Failed runs retained and counted; their partial latencies do not establish steady-state performance',
    'Same-host experiment, controlled identity, no UI rendering/IndexedDB or production gateway',
    'Routing placement experiment is not a strict-owner implementation; shared Redis and PG retained'],comparison,runs:documents};
const encoded=JSON.stringify(payload,null,2);
await writeFile(path.join(output,'comparison.json'),encoded);
await writeFile(path.join(output,'comparison.sha256'),createHash('sha256').update(encoded).digest('hex')+'\n');
console.log(JSON.stringify({verifiedUpdates,verifiedReceivers,comparison},null,2));
