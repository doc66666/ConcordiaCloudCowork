import json,re
from pathlib import Path
b=Path(__file__).resolve().parent.parent
out={}
for name,scope in [('load-affinity-hot16-50-20','it-0a872022-316a-44'),('load-affinity-hot100-100-60','it-54a7f18b-7ad7-41')]:
 p=b/'runs'/name/'evidence'/scope;c=json.loads((p/'report.json').read_text())['cases'][0];m=json.loads(next(p.glob('*metrics.json')).read_text());st={};cpu={};lag={}
 for row in m:
  for node in row['nodes']:
   for k,v in node.items():
    if k.startswith(('process_cpu_usage','system_cpu_usage')):cpu.setdefault(k,[]).append(v)
    if k.startswith('ccw_') and ('lag' in k or 'pending' in k or 'rejected' in k):lag.setdefault(k,[]).append(v)
 for a,z in zip(m[0]['nodes'],m[-1]['nodes']):
  for k,v in z.items():
   if not k.startswith('ccw_document_stage_seconds_') or 'outcome="success"' not in k:continue
   stage=re.search(r'stage="([^"]+)"',k).group(1);r=st.setdefault(stage,{'count':0,'totalSeconds':0,'buckets':{}});d=v-a.get(k,0)
   if '_count{' in k:r['count']+=d
   if '_sum{' in k:r['totalSeconds']+=d
   if '_bucket{' in k:
    le=re.search(r'le="([^"]+)"',k).group(1);r['buckets'][le]=r['buckets'].get(le,0)+d
 for r in st.values():
  r['meanMs']=1000*r['totalSeconds']/r['count'] if r['count'] else None
  for q in [.95,.99]:r[f'p{round(q*100)}BucketUpperMs']=next((float(k)*1000 for k,v in sorted(r['buckets'].items(),key=lambda x:float(x[0])) if v>=r['count']*q),None)
  r['buckets'].pop('+Inf',None)
 c={k:v for k,v in c.items() if k not in ('documentChecks','placement','router')};c['achievedAcceptedPerSecond']=c['acceptedWithinWindow']/c['actualMeasuredWindowSeconds']
 out[name]={'load':c,'stages':st,'stageAllPositive':len(st)==10 and all(v['count']>0 for v in st.values()),'cpu':{k:{'mean':sum(v)/len(v),'max':max(v)} for k,v in cpu.items()},'backlogAndRejects':{k:{'firstNodeValues':[n.get(k) for n in m[0]['nodes']],'lastNodeValues':[n.get(k) for n in m[-1]['nodes']],'maxNodeSample':max(v)} for k,v in lag.items()},'diagnostic':json.loads((p/'persistence-diagnostics.json').read_text()),'durableChecks':json.loads((p/'durable-checks.json').read_text())}
(b/'runs/load-analysis.json').write_text(json.dumps(out,indent=2,allow_nan=False)+'\n')
for k,v in out.items():
 print(k,'rate',v['load']['achievedAcceptedPerSecond']);print('stage means',{s:round(x['meanMs'],3) for s,x in v['stages'].items()});print('cpu',v['cpu']);print('backlogs',{k:x for k,x in v['backlogAndRejects'].items() if x['maxNodeSample']})
