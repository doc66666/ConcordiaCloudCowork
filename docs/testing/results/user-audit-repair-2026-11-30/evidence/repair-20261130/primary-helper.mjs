import {spawn} from 'node:child_process';
import fs from 'node:fs/promises';
import path from 'node:path';
import {createServer} from 'node:net';
const out=path.dirname(new URL(import.meta.url).pathname.replace(/^\/([A-Z]:)/,'$1'));
const root='D:/ConcordiaCloudCowork',info=JSON.parse(await fs.readFile(path.join(out,'environment-ready.json'),'utf8'));
const group='ccw-audit-primary-'+info.id,topic='ccw-journey-'+info.id,broker='concordia-cloud-cowork-local-mq-broker-1';
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
function command(bin,args,input){return new Promise((resolve,reject)=>{const c=spawn(bin,args,{windowsHide:true,stdio:['pipe','pipe','pipe']});let data='';c.stdout.on('data',d=>data+=d);c.stderr.resume();c.on('error',reject);c.on('close',code=>code?reject(new Error('Command failed '+code)):resolve(data));c.stdin.end(input);});}
const wsl=(args,input)=>command('wsl.exe',['-d','FedoraLinux-43','-u','root','--',...args],input);
const mq=args=>wsl(['docker','exec','-e','JAVA_OPT_EXT=-Xms32m -Xmx96m -XX:ActiveProcessorCount=1',broker,'sh','mqadmin',...args]);
const inspected=JSON.parse(await wsl(['docker','inspect',info.redis]));const cmd=inspected[0].Config.Cmd;const secret=cmd[cmd.indexOf('--requirepass')+1];if(!secret||secret.startsWith('--'))throw new Error('Test Redis secret missing');
let child,log='',created=false;
try{
for(const port of [8081,8082])await new Promise((resolve,reject)=>{const s=createServer();s.on('error',reject);s.listen(port,'127.0.0.1',()=>s.close(resolve));});
await mq(['updateSubGroup','-b','127.0.0.1:10911','-g',group]);created=true;
child=spawn('D:/Corretto/jdk21.0.12_9/bin/java.exe',['-Xms96m','-Xmx256m','-XX:MaxDirectMemorySize=64m','-XX:ActiveProcessorCount=2','-jar',path.join(root,'backend/services/collaboration-service/target/collaboration-service-0.1.0-SNAPSHOT.jar'),'--spring.cloud.openfeign.client.config.core-service.url=http://127.0.0.1:8080'],{cwd:root,windowsHide:true,stdio:['ignore','pipe','pipe'],env:{...process.env,SPRING_PROFILES_ACTIVE:'local,realtime-dev,content,mq-dev',NACOS_DISCOVERY_ENABLED:'false',REDIS_HOST:'127.0.0.1',REDIS_PORT:'16382',REDIS_PASSWORD:secret,INTERNAL_SERVICE_TOKEN:secret,COLLAB_HTTP_PORT:'8081',REALTIME_PORT:'8082',REALTIME_ALLOWED_ORIGINS:'http://127.0.0.1:5173',COLLAB_INSTANCE_ID:'audit-primary-'+info.id,APP_ROCKETMQ_TOPIC:topic,APP_ROCKETMQ_CONSUMER_GROUP:group,ROCKETMQ_ENDPOINTS:'127.0.0.1:18081',PERMISSION_CHECK_INTERVAL_SECONDS:'30',DOCUMENT_LOG_SCOPE:info.scope,DOCUMENT_LOG_REDIS_HOST:'127.0.0.1',DOCUMENT_LOG_REDIS_PORT:'16382',DOCUMENT_LOG_REDIS_PASSWORD:secret,DOCUMENT_ARCHIVE_JDBC_URL:`jdbc:postgresql://127.0.0.1:15432/${info.db.collab}?socketTimeout=15`,DOCUMENT_ARCHIVE_USER:'core_app',DOCUMENT_ARCHIVE_PASSWORD:'123456',YJS_CODEC_URL:'http://127.0.0.1:18091',YJS_CODEC_TOKEN:secret,DOCUMENT_SNAPSHOT_INTERVAL_MS:'1000',DOCUMENT_LOG_SYNC_WORKER_COUNT:'2',DOCUMENT_LOG_WRITE_WORKER_COUNT:'2'}});
for(const stream of [child.stdout,child.stderr])stream.on('data',d=>log=(log+d).slice(-300000));
const end=Date.now()+100000;let healthy=false;while(Date.now()<end){if(child.exitCode!==null)throw new Error('Second node exited');try{healthy=(await fetch('http://127.0.0.1:8081/actuator/health',{signal:AbortSignal.timeout(1000)})).ok;}catch{}if(healthy)break;await sleep(300);}if(!healthy)throw new Error('Second node health timeout');
await fs.writeFile(path.join(out,'primary-ready.json'),JSON.stringify({pid:child.pid,http:8081,ws:8082,group,scope:info.scope}));console.log('PRIMARY_COLLAB_READY 8081/8082');
const deadline=Date.now()+45*60*1000;while(Date.now()<deadline){try{await fs.access(path.join(out,'primary-release.flag'));break;}catch{}await sleep(250);}
}finally{if(child?.exitCode===null){child.kill();await Promise.race([new Promise(r=>child.once('exit',r)),sleep(7000)]);}await fs.writeFile(path.join(out,'primary-collab.log'),log.replaceAll(secret,'[redacted]'));if(created)await mq(['deleteSubGroup','-b','127.0.0.1:10911','-g',group]).catch(()=>{});}
