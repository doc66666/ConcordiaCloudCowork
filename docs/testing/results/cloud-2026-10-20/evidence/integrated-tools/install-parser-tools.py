import pathlib,subprocess,hashlib,lzma,json
p=pathlib.Path(__file__).parent;d=p/'service-downloads';root='https://deb.debian.org/debian/'
def get(url,name):
 q=d/name;subprocess.run(['curl','-fL','--retry','1','--max-time','180',url,'-o',str(q)],check=True);return q
rel=get(root+'dists/trixie/InRelease','debian-InRelease')
(p/'gpg-verify').mkdir(mode=0o700,exist_ok=True)
subprocess.run(['gpg','--batch','--homedir',str(p/'gpg-verify'),'--no-default-keyring','--keyring','/usr/share/keyrings/debian-archive-keyring.gpg','--verify',str(rel)],check=True)
index=get(root+'dists/trixie/main/binary-amd64/Packages.xz','debian-Packages.xz')
section=rel.read_text().split('SHA256:\n',1)[1].split('\nSHA',1)[0]
expected=next(l.split()[0] for l in section.splitlines() if l.strip().endswith('main/binary-amd64/Packages.xz'))
assert hashlib.sha256(index.read_bytes()).hexdigest()==expected
entries=[]
for block in lzma.open(index,'rt').read().split('\n\n'):
 fields=dict(line.split(': ',1) for line in block.splitlines() if ': ' in line and not line.startswith(' '))
 if fields.get('Package') not in ['m4','bison','flex']:continue
 a=get(root+fields['Filename'],pathlib.Path(fields['Filename']).name);assert hashlib.sha256(a.read_bytes()).hexdigest()==fields['SHA256']
 subprocess.run(['dpkg-deb','-x',str(a),str(p/'parser-tools')],check=True)
 entries.append({k:fields[k] for k in ['Package','Version','Filename','SHA256']})
assert len(entries)==3
(p/'verified-parser-tools.json').write_text(json.dumps(entries,indent=2))
