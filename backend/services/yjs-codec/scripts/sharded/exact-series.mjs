// Exact nearest-rank percentiles with bounded memory. Only used AFTER timed workers stop.
import fs from 'node:fs';
import path from 'node:path';
export class ExactSeries {
  constructor(directory,name,{chunkValues=262144,bufferValues=4096}={}) {
    this.file=path.join(directory,`${name}.f64`);this.fd=fs.openSync(this.file,'wx');
    this.buffer=new Float64Array(bufferValues);this.used=0;this.count=0;this.chunkValues=chunkValues;this.closed=false;
  }
  add(value){if(!Number.isFinite(value)||value<0)throw new Error('Invalid raw latency');this.buffer[this.used++]=value;this.count++;if(this.used===this.buffer.length)this.flush();}
  flush(){if(this.used){const bytes=Buffer.from(this.buffer.buffer,0,this.used*8);let offset=0;while(offset<bytes.length){const written=fs.writeSync(this.fd,bytes,offset,bytes.length-offset);if(!written)throw new Error('Raw observation write stalled');offset+=written;}this.used=0;}}
  close(){if(!this.closed){this.flush();fs.closeSync(this.fd);this.closed=true;}}
  finish(){
    this.close();if(!this.count)return{samples:0,p50:null,p95:null,p99:null,max:null};
    const input=fs.openSync(this.file,'r'),runs=[];let max=-Infinity;
    try {
      for(let offset=0;offset<this.count;offset+=this.chunkValues){
        const a=new Float64Array(Math.min(this.chunkValues,this.count-offset));
        readExact(input,Buffer.from(a.buffer),offset*8);a.sort();max=Math.max(max,a[a.length-1]);
        const file=`${this.file}.sort-${runs.length}`;fs.writeFileSync(file,Buffer.from(a.buffer),{flag:'wx'});runs.push(file);
      }
    } finally {fs.closeSync(input);}
    const readers=[],heap=[];
    const push=x=>{let i=heap.length;heap.push(x);while(i){const p=(i-1)>>1;if(heap[p].value<=x.value)break;heap[i]=heap[p];i=p;}heap[i]=x;};
    const pop=()=>{const top=heap[0],x=heap.pop();if(heap.length){let i=0;while(2*i+1<heap.length){let c=2*i+1;if(c+1<heap.length&&heap[c+1].value<heap[c].value)c++;if(x.value<=heap[c].value)break;heap[i]=heap[c];i=c;}heap[i]=x;}return top;};
    const targets=[.5,.95,.99].map(p=>Math.ceil(this.count*p)),values=[];let seen=0,target=0;
    try {
      for(const file of runs){const r=new Reader(file);readers.push(r);const value=r.next();if(value!==null)push({value,reader:r});}
      while(heap.length && target<targets.length){const item=pop();seen++;while(target<targets.length&&seen===targets[target])values[target++]=item.value;
        const value=item.reader.next();if(value!==null)push({value,reader:item.reader});}
      return{samples:this.count,p50:values[0],p95:values[1],p99:values[2],max};
    } finally {for(const r of readers)r.close();for(const file of runs)fs.unlinkSync(file);}
  }
}
function readExact(fd,buffer,position){let n=0;while(n<buffer.length){const got=fs.readSync(fd,buffer,n,buffer.length-n,position+n);if(!got)throw new Error('Truncated raw observations');n+=got;}}
class Reader{
  constructor(file){this.fd=fs.openSync(file,'r');this.length=fs.fstatSync(this.fd).size;if(this.length%8)throw new Error('Truncated sorted observations');this.offset=0;this.a=new Float64Array(8192);this.i=0;this.n=0;}
  next(){if(this.i===this.n){if(this.offset===this.length)return null;const bytes=Math.min(this.a.byteLength,this.length-this.offset);readExact(this.fd,Buffer.from(this.a.buffer,0,bytes),this.offset);this.offset+=bytes;this.i=0;this.n=bytes/8;}return this.a[this.i++];}
  close(){fs.closeSync(this.fd);}
}
export function readArray(file,Type,length){const buffer=fs.readFileSync(file);if(buffer.length!==length*Type.BYTES_PER_ELEMENT)throw new Error(`Raw length mismatch: ${file}`);const result=new Type(length);Buffer.from(result.buffer).set(buffer);return result;}
