import pathlib,json,sys
b=pathlib.Path(sys.argv[1]);runs=b/'integrated-runs';versions=json.loads((runs/'load-source-versions.json').read_text());rows=[]
for r in sorted(runs.glob('load-*')):
 if not r.is_dir():continue
 p=r/'monitor/result.json'
 if not p.exists():
  if r.name=='load-spread-hot16-50-120-snapshot':rows.append({'run':r.name,'classification':'INTERRUPTED_RUNTIME_TEARDOWN','cleanup_verified':None,'note':'Supervisor attestation absent; supported runtime namespace teardown evidence retained','source':versions.get(r.name)})
  continue
 m=json.loads(p.read_text());raw=r/'raw-load/report.json';c=json.loads(raw.read_text())['cases'][0] if raw.exists() else {};status=m['status']
 if m.get('reason')=='TREE_RSS_LIMIT':status='PROTECTIVE_ABORT'
 elif r.name=='load-affinity-hot100-100-60':status='INVALID_ROUTING'
 elif r.name=='load-affinity-hot32-200-600-4g':status='MEASURED_PASS_WRAPPER_FAILED_127'
 elif c.get('status')=='OVERLOADED_OR_INVALID' or (c.get('generator') or {}).get('eventLoopUtilization',0)>.85 or (c.get('scheduleDelayMs') or {}).get('p95',0)>50:status='INVALID_DRIVER'
 elif m['status']!='PASS' and c.get('status')=='PASSED':status='FAILED_POST_MEASUREMENT_GATE'
 row={'run':r.name,'classification':status,'outer_status_unchanged':m['status'],'source':versions.get(r.name),'case':c.get('name'),'clients':c.get('clients'),'documents':c.get('documents'),'aggregate_rate':c.get('rate'),'seconds':c.get('seconds'),'driver':('sharded' if 'sharded' in r.name else 'original'),'accepted_within_window':c.get('acceptedWithinWindow'),'actual_window_seconds':c.get('actualMeasuredWindowSeconds'),'eventual_receipts':c.get('receipts'),'offered':c.get('offeredUpdates'),'total_including_warmup':c.get('totalSentIncludingWarmup'),'remote_apply_ms':c.get('remoteApplyLatencyMs'),'durable_notification_ms':c.get('durableNotificationLatencyMs'),'driver_metrics':c.get('generator'),'driver_validity':c.get('driverValidity'),'schedule_delay_ms':c.get('scheduleDelayMs'),'drain_seconds':c.get('drainSeconds'),'verified_client_documents':c.get('verifiedClientDocuments'),'peak_tree_rss_bytes':m['peak_tree_rss_bytes'],'min_available_bytes':m['minimum_mem_available_bytes'],'cleanup_verified':m['cleanup_verified']}
 if row['actual_window_seconds']:row['accepted_updates_per_second']=row['accepted_within_window']/row['actual_window_seconds']
 durable=r/'raw-load/durable-checks.json';row['independent_pg_checks']=json.loads(durable.read_text()) if durable.exists() else None
 rows.append(row)
(runs/'FINAL-RUN-MATRIX.json').write_text(json.dumps(rows,ensure_ascii=False,indent=2)+'\n')
head=['# 全部负载轮次（原始状态不改写）','','所有速率为全体合计。原驱动与分片驱动分开；不把短测或无效发压视为长期容量。完整SHA、原始字段和PG检查见同名JSON。','','| Run | 分类 | 连接/总更新s/时长s | apply p95/p99 ms | 耐久通知p95 ms | 树RSS峰MiB | 清理 |','|---|---|---:|---:|---:|---:|---|']
def n(v):return '—' if v is None else f'{v:.2f}'
for r in rows:
 a=r.get('remote_apply_ms') or {};d=r.get('durable_notification_ms') or {};head.append(f"| {r['run']} | {r['classification']} | {r.get('clients','—')}/{r.get('aggregate_rate','—')}/{r.get('seconds','—')} | {n(a.get('p95'))}/{n(a.get('p99'))} | {n(d.get('p95'))} | {n(r.get('peak_tree_rss_bytes',0)/2**20) if 'peak_tree_rss_bytes' in r else '—'} | {r.get('cleanup_verified')} |")
(runs/'FINAL-RUN-MATRIX.md').write_text('\n'.join(head)+'\n');print(len(rows))
