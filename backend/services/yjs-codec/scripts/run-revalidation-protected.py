#!/usr/bin/env python3
"""This round only: mutually watched sampled supervisors; no hard-isolation claim."""
import os,pathlib,sys
base=pathlib.Path(os.environ["CONCORDIA_TEST_ROOT"]).resolve()
out=pathlib.Path(sys.argv[1]).resolve();out.relative_to(base)
seconds=int(sys.argv[2]);command=sys.argv[3:]
if command[:1]==['--']:command=command[1:]
if not command or not 1<=seconds<=1700:raise SystemExit('Require explicit command and timeout 1..1700s')
if out.exists():raise SystemExit('Fresh output root required')
out.mkdir(parents=True)
guard=base/'repo/backend/services/yjs-codec/scripts/run-integrated-check.py'
common=[sys.executable,str(guard),'--cwd',str(base/'repo'),'--rss-limit-mib','4096','--available-floor-mib','3072']
inner=common+['--output',str(out/'inner'),'--timeout',str(seconds),'--peer-heartbeat',str(out/'outer/resources.jsonl'),'--',*command]
outer=common+['--output',str(out/'outer'),'--timeout',str(seconds+15),'--peer-heartbeat',str(out/'inner/resources.jsonl'),'--',*inner]
os.execv(sys.executable,outer)
