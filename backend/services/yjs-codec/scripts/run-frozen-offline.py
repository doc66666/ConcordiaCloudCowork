#!/usr/bin/env python3
"""Hash-freeze code relevant to one offline phase; outer dual supervisor owns all descendants."""
import pathlib,sys,hashlib,json,subprocess,time
base=pathlib.Path(sys.argv[1]).resolve();output=pathlib.Path(sys.argv[2]).resolve();phase=sys.argv[3]
repo=base/'repo';scripts=repo/'backend/services/yjs-codec/scripts'
output.mkdir(parents=True,exist_ok=False)
files=[base/'tools/run-protected.py',base/'tools/phase.sh',scripts/'run-frozen-offline.py',scripts/'run-integrated-check.py']
if phase=='codec-deps':
 files += [repo/'backend/services/yjs-codec'/n for n in ('package.json','package-lock.json')]
else:
 files += [p for p in (repo/'backend/services').rglob('*') if p.is_file() and
           not any(x in p.parts for x in ('node_modules','target','__pycache__')) and
           (p.suffix in ('.java','.ts','.mjs','.py','.sh','.json','.xml','.properties','.sql','.yml','.yaml'))]
 files += [repo/'pom.xml']
files=sorted(set(files));digest=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()
manifest={str(p):digest(p) for p in files}
(output/'source-hashes.json').write_text(json.dumps(manifest,indent=2)+'\n')
(output/'source-sha.txt').write_text(subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo,text=True))
phasecopy=output/'phase.sh';phasecopy.write_bytes((base/'tools/phase.sh').read_bytes());phasecopy.chmod(0o444)
proc=subprocess.Popen(['/bin/bash',str(phasecopy),phase],cwd=repo)
while proc.poll() is None:
 for p in files:
  if digest(p)!=manifest[str(p)]:raise RuntimeError('Frozen source changed: '+str(p))
 time.sleep(.5)
for p in files:
 if digest(p)!=manifest[str(p)]:raise RuntimeError('Frozen source changed: '+str(p))
(output/'freeze-result.json').write_text(json.dumps({'verified':True,'exitCode':proc.returncode})+'\n')
sys.exit(proc.returncode)
