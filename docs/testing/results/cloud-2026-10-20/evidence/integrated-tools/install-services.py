import pathlib,subprocess,hashlib,json,os
p=pathlib.Path(__file__).parent;dl=p/'service-downloads'; dl.mkdir(exist_ok=True)
def run(cmd,**kw):
 print('RUN',cmd,flush=True);subprocess.run(cmd,check=True,**kw)
def get(url,name):
 q=dl/name
 if not q.exists():run(['curl','-fL','--retry','1','--max-time','240',url,'-o',str(q)])
 return q
verified=[]
for name,url,checksum in [('redis-8.10.1.tar.gz','https://download.redis.io/releases/redis-8.10.1.tar.gz','60166c95ab7aedaa9dfe516de685be0a4dd87be95ded59ba429df14c13f1b663'),('postgresql-18.6.tar.bz2','https://ftp.postgresql.org/pub/source/v18.6/postgresql-18.6.tar.bz2',None)]:
 a=get(url,name)
 if checksum is None:checksum=get(url+'.sha256',name+'.sha256').read_text().split()[0]
 digest=hashlib.sha256(a.read_bytes()).hexdigest();assert digest==checksum,(name,digest,checksum)
 verified.append(dict(name=name,url=url,sha256=digest))
 dest=p/'service-src'/name.split('.tar')[0];dest.mkdir(parents=True,exist_ok=False)
 run(['tar','--no-same-owner','-xf',str(a),'--strip-components=1','-C',str(dest)])
(p/'verified-service-downloads.json').write_text(json.dumps(verified,indent=2))
# Builds are strictly serial and stay beneath the same outer RSS/disk monitor.
s=p/'service-src/redis-8.10.1'
run(['make','-j1','MALLOC=libc','BUILD_TLS=no','OPTIMIZATION=-O2','REDIS_CFLAGS=','REDIS_LDFLAGS='],cwd=s)
run(['make','PREFIX='+str(p/'redis'),'install'],cwd=s)
s=p/'service-src/postgresql-18.6'
run(['./configure','--prefix='+str(p/'postgres'),'--without-readline','--without-icu','--without-zlib','--without-lz4','--without-zstd','--without-ssl'],cwd=s)
run(['make','-j1'],cwd=s)
run(['make','install'],cwd=s)
