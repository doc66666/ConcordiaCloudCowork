import json,hashlib,subprocess,pathlib,re
p=pathlib.Path(__file__).parent; dl=p/'downloads'
j=json.loads((dl/'jdk-release.json').read_text())[0]['binary']['package']
n=next(x for x in json.loads((dl/'node-index.json').read_text()) if x['version'].startswith('v22.'))['version']
m=sorted(re.findall(r'href="(3\.9\.[0-9]+)/', (dl/'maven-index.html').read_text()),key=lambda s:list(map(int,s.split('.'))))[-1]
entries=[('jdk21',j['link'],j['name'],'sha256',j['checksum_link']),('node22',f'https://nodejs.org/dist/{n}/node-{n}-linux-x64.tar.xz',f'node-{n}-linux-x64.tar.xz','sha256',f'https://nodejs.org/dist/{n}/SHASUMS256.txt'),('maven',f'https://downloads.apache.org/maven/maven-3/{m}/binaries/apache-maven-{m}-bin.tar.gz',f'apache-maven-{m}-bin.tar.gz','sha512',f'https://downloads.apache.org/maven/maven-3/{m}/binaries/apache-maven-{m}-bin.tar.gz.sha512')]
verified=[]
for target,url,name,algorithm,checksum_url in entries:
 archive=dl/name; checksum=dl/(name+'.checksum')
 for source,destination in [(url,archive),(checksum_url,checksum)]:
  subprocess.run(['curl','-fL','--retry','1','--connect-timeout','20','--max-time','240',source,'-o',str(destination)],check=True)
 text=checksum.read_text(); expected=(next(line.split()[0] for line in text.splitlines() if name in line) if target=='node22' else text.split()[0]).lower()
 digest=hashlib.new(algorithm)
 with archive.open('rb') as f:
  for b in iter(lambda:f.read(1024*1024),b''):digest.update(b)
 actual=digest.hexdigest(); assert actual==expected,(name,actual,expected)
 if target=='jdk21':assert actual==j['checksum']
 dest=p/target; dest.mkdir(exist_ok=False)
 subprocess.run(['tar','--no-same-owner','-xf',str(archive),'--strip-components=1','-C',str(dest)],check=True)
 verified.append(dict(name=name,url=url,checksum_url=checksum_url,algorithm=algorithm,checksum=actual))
 print('VERIFIED',name,actual,flush=True)
 (p/'verified-downloads.json').write_text(json.dumps(verified,indent=2)+'\n')
