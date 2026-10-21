// TEST ONLY: loopback WebSocket proxy; static membership and TCP liveness, not a production gateway.
import http from 'node:http';
import net from 'node:net';
import { readFile, writeFile, rename } from 'node:fs/promises';
import { performance, monitorEventLoopDelay } from 'node:perf_hooks';

const config=JSON.parse(await readFile(process.argv[2],'utf8'));
if(!/^it-[a-z0-9-]{1,29}$/.test(config.scope) || !['spread','affinity'].includes(config.routing) ||
   config.nodes.length<2 || config.nodes.length>4) throw new Error('Isolated test configuration required');
function documentSlot(id) {
  let hash=2166136261;
  for(const c of String(id)) hash=Math.imul(hash ^ c.charCodeAt(0),16777619) >>> 0;
  return hash % 4096;
}
const ordinals={};
const alive=config.nodes.map(()=>true), routed=config.nodes.map(()=>0), active=config.nodes.map(()=>0);
const routes={}, sockets=new Set(), loop=monitorEventLoopDelay({resolution:10}); loop.enable();
const started=performance.now(), cpuStart=process.cpuUsage();
function select(document) {
  const preferred=config.routing==='affinity'?documentSlot(document)%config.nodes.length:(ordinals[document]??0)%config.nodes.length;
  ordinals[document]=(ordinals[document]??0)+1;
  return Array.from({length:config.nodes.length},(_,i)=>(preferred+i)%config.nodes.length).find(i=>alive[i]);
}
const transport=config.tunnel===false?'resolver-direct-v1':'tcp-tunnel-v1';
const state=()=>({routing:config.routing,transport,slots:4096,alive,routed,active,routes,
  cpuCores:(process.cpuUsage(cpuStart).user+process.cpuUsage(cpuStart).system)/((performance.now()-started)*1000),
  eventLoopDelayP95Ms:loop.percentile(95)/1e6,rssMiB:process.memoryUsage().rss/1048576});
const server=http.createServer((req,res)=>{
  const url=new URL(req.url,'http://localhost');res.setHeader('Content-Type','application/json');
  if(url.pathname==='/route' && config.tunnel===false) {
    const document=url.searchParams.get('document');
    if(!/^\d+$/.test(document??'') || Number(document)<10 || Number(document)>4096) {res.writeHead(400);res.end('{}');return;}
    const index=select(document);
    if(index===undefined) {res.writeHead(503);res.end('{}');return;}
    routed[index]++;(routes[document]??=[]).push(index);
    res.end(JSON.stringify({index,port:config.nodes[index].port}));return;
  }
  res.end(JSON.stringify(state()));
});
server.on('upgrade',(req,socket,head)=>{
  const url=new URL(req.url,'http://localhost');
  const ticket=url.searchParams.get('ticket')??'';
  // Synthetic tickets encode doc ID; real auth remains at backend. Never deploy this test format.
  const document=ticket.split('.')[0];
  if(url.pathname!='/realtime' || !/^\d+$/.test(document) || Number(document)<10 || Number(document)>4096) {
    socket.end('HTTP/1.1 400 Bad Request\r\n\r\n');return;
  }
  const index=select(document);
  if(index===undefined) {socket.end('HTTP/1.1 503 Service Unavailable\r\n\r\n');return;}
  // After choosing a backend, tunnel bytes rather than decoding/re-encoding every WebSocket frame.
  // Node streams propagate backpressure. Both control groups use exactly this same proxy path.
  socket.pause();socket.setNoDelay(true);
  const upstream=net.createConnection({host:'127.0.0.1',port:config.nodes[index].port});
  upstream.setNoDelay(true);sockets.add(socket);sockets.add(upstream);
  let connected=false;
  const timeout=setTimeout(()=>{socket.destroy();upstream.destroy();},2000);
  const abort=()=>{clearTimeout(timeout);socket.destroy();upstream.destroy();};
  upstream.on('error',abort);socket.on('error',abort);
  upstream.on('connect',()=>{
    clearTimeout(timeout);if(socket.destroyed) {upstream.destroy();return;}
    connected=true;active[index]++;routed[index]++;(routes[document]??=[]).push(index);
    const headers=[];for(let i=0;i<req.rawHeaders.length;i+=2) headers.push(`${req.rawHeaders[i]}: ${req.rawHeaders[i+1]}`);
    upstream.write(`${req.method} ${req.url} HTTP/${req.httpVersion}\r\n${headers.join('\r\n')}\r\n\r\n`);
    if(head.length) upstream.write(head);
    socket.pipe(upstream);upstream.pipe(socket);socket.resume();
  });
  upstream.on('close',()=>socket.destroy());
  socket.on('close',()=>{if(connected) active[index]--;sockets.delete(socket);sockets.delete(upstream);abort();});
});
const health=setInterval(()=>config.nodes.forEach((n,index)=>{
  const probe=net.createConnection({host:'127.0.0.1',port:n.port});
  probe.setTimeout(200);probe.once('connect',()=>{alive[index]=true;probe.destroy();});
  probe.once('error',()=>{alive[index]=false;});probe.once('timeout',()=>{alive[index]=false;probe.destroy();});
}),250);
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
const temporaryReady=`${config.ready}.${process.pid}.tmp`;
await writeFile(temporaryReady,JSON.stringify({port:server.address().port,pid:process.pid,routing:config.routing,transport,tunnel:config.tunnel!==false}));
await rename(temporaryReady,config.ready);
process.stdin.resume();
process.stdin.on('end',()=>{clearInterval(health);loop.disable();for(const socket of sockets) socket.destroy();server.close();});
