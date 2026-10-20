import fs from 'node:fs';
const gate=JSON.parse(fs.readFileSync(process.argv[2],'utf8'));
const report=JSON.parse(fs.readFileSync(gate.report,'utf8'));
const r=report.cases[0];
const summary={name:r.name,clients:r.clients,rate:r.rate,seconds:r.seconds,status:r.status,
 remoteApplyLatencyMs:r.remoteApplyLatencyMs,durableNotificationLatencyMs:r.durableNotificationLatencyMs,
 generator:r.generator,scheduleDelayMs:r.scheduleDelayMs,
 source:gate.report};
summary.sloPassed=Number.isFinite(r.remoteApplyLatencyMs?.p95) && r.remoteApplyLatencyMs.p95<=100 &&
 Number.isFinite(r.remoteApplyLatencyMs?.p99) && r.remoteApplyLatencyMs.p99<=250 &&
 Number.isFinite(r.durableNotificationLatencyMs?.p95) && r.durableNotificationLatencyMs.p95<=2000;
console.log(JSON.stringify(summary,null,2));
if(!summary.sloPassed) process.exitCode=3;
