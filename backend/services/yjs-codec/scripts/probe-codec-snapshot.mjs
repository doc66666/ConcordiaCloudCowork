// Read-only/stateless RPC probe. Does not create a document in Redis or PostgreSQL.
import * as Y from 'yjs';
import {writeFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
const doc=new Y.Doc();
doc.clientID=7;
try {
  const text='x'.repeat(4*1024*1024);doc.getText('content').insert(0,text);
  const payload=Y.encodeStateAsUpdate(doc);
  const response=await fetch('http://127.0.0.1:18090/merge',{
    method:'POST',headers:{'content-type':'application/json','x-codec-token':process.env.CODEC_TOKEN??'local-codec-development-token'},
    body:JSON.stringify({snapshot:Buffer.from(payload).toString('base64'),updates:[]}),signal:AbortSignal.timeout(10000)});
  const result=await response.json();let matches=false;
  if(response.ok && result.snapshot) {
    const received=new Y.Doc();try {Y.applyUpdate(received,Buffer.from(result.snapshot,'base64'));matches=received.getText('content').toString()===text;}
    finally {received.destroy();}
  }
  const evidence={at:new Date().toISOString(),payloadBytes:payload.length,payloadSha256:createHash('sha256').update(payload).digest('hex'),httpStatus:response.status,
    roundtripTextMatches:matches,error:result.error??null};
  await writeFile(process.argv[2],JSON.stringify(evidence,null,2));console.log(JSON.stringify(evidence));
} finally {doc.destroy();}
