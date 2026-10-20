import pathlib,json,shutil,sys
b=pathlib.Path(sys.argv[1]); module=b/'repo/backend/services/collaboration-service'
rows=[]
for r in sorted((b/'integrated-runs').glob('load-*')):
 g=r/'load-validity.json'; result=r/'monitor/result.json'
 if not result.exists(): continue
 row={'run':r.name,**json.loads(result.read_text())}
 if g.exists() and g.stat().st_size:
  gate=json.loads(g.read_text()); src=module/gate['report']; dst=r/'raw-load'
  shutil.copytree(src.parent,dst,dirs_exist_ok=True)
  report=json.loads(src.read_text());row['case']=report['cases'][0]
  if (r/'load-slo.json').exists():row['slo']=json.loads((r/'load-slo.json').read_text())
 if 'case' not in row and (r/'raw-load/report.json').exists():
  row['case']=json.loads((r/'raw-load/report.json').read_text())['cases'][0]
  row['validity_gate_passed']=False
 rows.append(row)
(b/'integrated-runs/completed-load-index.json').write_text(json.dumps(rows,indent=2)+'\n')
print(f'Archived {len(rows)} completed loads')
