#!/usr/bin/env python3
"""Copy only explicitly selected completed test evidence, never dependency data/auth/tool caches."""
import pathlib,shutil,sys,json
b=pathlib.Path(sys.argv[1]).resolve(); src=b/'integrated-runs'; dst=b/'repo/docs/testing/results/cloud-2026-10-20/evidence/integrated-runs'
# Never run while any unfinished newly-created phase exists; callers decide known canceled cases.
allowed_top={'lifecycle-result.json','lifecycle-events.jsonl','lifecycle-resources.jsonl','load-validity.json','load-slo.json','minute-analysis.json','peak-components.json','baseline-analysis.md','wrapper-failure-analysis.md','phase-script-at-launch.sh','phase-script-edited-midrun.sh'}
count=0; size=0
for run in sorted(src.iterdir()):
 if not run.is_dir():continue
 completed=(run/'monitor/result.json').is_file() or (run/'result.json').is_file()
 canceled=run.name=='load-spread-hot16-50-120-snapshot'
 if not completed and not canceled and not run.name.startswith(('cancel-namespace-probe','cooperative-cancel-fixture','routing-gate-fixtures')):continue
 for f in sorted(run.rglob('*')):
  if not f.is_file() or f.is_symlink():continue
  rel=f.relative_to(run); parts=rel.parts
  if any(x in {'data','tmp','pgsocket','node_modules','.gh-auth'} for x in parts):continue
  include=(len(parts)==2 and parts[0]=='checks' and parts[1]=='result.json') or (len(parts)==1 and f.name in allowed_top) or parts[0] in {'monitor','logs','raw-load','surefire','surefire-reports','frozen-tools','process-cluster','affinity-failure'} or parts[0].startswith('it-') or run.name.startswith(('cancel-namespace-probe','cooperative-cancel-fixture','routing-gate-fixtures'))
  if not include:continue
  if f.suffix not in {'.json','.jsonl','.log','.txt','.xml','.md','.marker','.f64','.u32','.bin','.sh','.mjs','.args'} and f.name not in {'heartbeat','cancel.request'}:continue
  target=dst/run.name/rel;target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(f,target);count+=1;size+=f.stat().st_size
for name in ['load-source-versions.json','routing-audit.json','completed-load-index.json','cancelled-supplement-runtime-teardown.md','FINAL-RUN-MATRIX.json','FINAL-RUN-MATRIX.md','sharded-driver-analysis.md','final-claims-review.md']:
 p=src/name
 if p.is_file():dst.mkdir(parents=True,exist_ok=True);shutil.copy2(p,dst/name)
print(json.dumps({'copied_files':count,'copied_bytes':size,'destination':str(dst)}))
