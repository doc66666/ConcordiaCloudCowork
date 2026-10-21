// Offline synthetic reports only; each bounded child reads files and exits, never connects to services.
import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';
const script=fileURLToPath(new URL('./check-cloud-result.mjs',import.meta.url));
function gate(change=()=>{}) {
  const directory=fs.mkdtempSync(path.join(os.tmpdir(),'ccw-gate-'));
  try {
    const reports=path.join(directory,'reports'),run=path.join(reports,'it-fixture'),marker=path.join(directory,'marker');
    fs.mkdirSync(run,{recursive:true});fs.writeFileSync(marker,'');fs.utimesSync(marker,new Date(0),new Date(0));
    const report={routing:'affinity',router:{routing:'affinity'},nodes:[{},{}],cases:[{name:'fixture',status:'PASSED',
      clients:2,verifiedClientDocuments:2,placement:{10:[0,0]},documentChecks:[{id:10}],errors:{},
      unacknowledged:0,notSent:0,unexpectedCloses:0,generator:{eventLoopUtilization:.2},scheduleDelayMs:{p95:1},metricSampleErrors:0}]};
    const durable=[{case:'fixture',document:10,verified:true}],cleanup={completed:true};change(report,durable,cleanup);
    for(const [name,value] of Object.entries({'report.json':report,'durable-checks.json':durable,'cleanup.json':cleanup}))
      fs.writeFileSync(path.join(run,name),JSON.stringify(value));
    return spawnSync(process.execPath,['--max-old-space-size=64',script,reports,marker],{encoding:'utf8',timeout:5000});
  } finally {fs.rmSync(directory,{recursive:true,force:true});}
}
test('valid original report still passes',()=>assert.equal(gate().status,0));
test('invalid capacity status never passes despite final client equality',()=>assert.notEqual(gate(r=>r.cases[0].status='OVERLOADED_OR_INVALID').status,0));
test('missing ELU cannot silently pass a numerical comparison',()=>assert.notEqual(gate(r=>delete r.cases[0].generator.eventLoopUtilization).status,0));
test('missing scheduling or metric evidence is rejected',()=>{
  assert.notEqual(gate(r=>delete r.cases[0].scheduleDelayMs.p95).status,0);
  assert.notEqual(gate(r=>delete r.cases[0].metricSampleErrors).status,0);
});
test('requested affinity cannot silently become spread',()=>assert.notEqual(gate(r=>r.cases[0].placement[10]=[0,1]).status,0));
test('missing PG validation or cleanup is not success',()=>{
  assert.notEqual(gate((r,d)=>d.length=0).status,0);
  assert.notEqual(gate((r,d,c)=>c.completed=false).status,0);
});
function sharded(r) {
  r.sharding={workers:2};r.workerCleanup={completed:true};
  Object.assign(r.cases[0],{workerCleanup:{completed:true},driverValidity:{passed:true},
    workerLifecycle:[0,1].map(worker=>({worker,exited:true,exitCode:0,signal:null}))});
}
test('complete sharded lifecycle passes',()=>assert.equal(gate(sharded).status,0));
test('missing or duplicate shard lifecycle cannot pass',()=>{
  assert.notEqual(gate(r=>{sharded(r);delete r.cases[0].workerCleanup;}).status,0);
  assert.notEqual(gate(r=>{sharded(r);r.cases[0].workerLifecycle[1].worker=0;}).status,0);
});
