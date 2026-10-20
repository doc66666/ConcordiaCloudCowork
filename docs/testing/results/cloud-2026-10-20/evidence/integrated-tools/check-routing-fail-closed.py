import pathlib,json,shutil,subprocess,sys,time
b=pathlib.Path(sys.argv[1]);r=b/'repo';out=b/'integrated-runs/routing-gate-fixtures';out.mkdir();scripts=r/'backend/services/yjs-codec/scripts';node=b/'tools/node22/bin/node'
src=b/'integrated-runs/load-spread-hot100-100-60/raw-load'
for name,mutator,expected in [('valid',None,0),('missing-router',lambda d:d.update(router=None),1),('missing-placement',lambda d:d['cases'][0].pop('placement'),1),('wrong-placement',lambda d:d['cases'][0]['placement'].update({'10':[0]*100}),1)]:
 case=out/name;case.mkdir();marker=case/'marker';marker.touch();dest=case/'it-fixture';dest.mkdir()
 for f in ['report.json','durable-checks.json','cleanup.json']:shutil.copyfile(src/f,dest/f)
 if mutator:
  p=dest/'report.json';d=json.loads(p.read_text());mutator(d);p.write_text(json.dumps(d))
 result=subprocess.run([str(node),str(scripts/'check-cloud-result.mjs'),str(case),str(marker)],capture_output=True,text=True)
 (case/'stdout.txt').write_text(result.stdout);(case/'stderr.txt').write_text(result.stderr)
 assert (result.returncode==0)==(expected==0),(name,result.returncode,result.stderr)
 print(name,'PASS',result.returncode)
config=out/'invalid-config.json';config.write_text(json.dumps({'routing':'affinity','router':None}));result=subprocess.run([str(node),str(scripts/'cluster-load.mjs'),str(config)],capture_output=True,text=True)
(out/'driver-rejection.txt').write_text(result.stderr);assert result.returncode!=0 and 'refusing direct fallback' in result.stderr
print('driver refuses missing router PASS')
