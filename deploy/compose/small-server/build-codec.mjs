import fs from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {createRequire} from 'node:module';
const root=fileURLToPath(new URL('../../../',import.meta.url));
const require=createRequire(path.join(root,'backend/services/yjs-codec/package.json'));
const {build}=require('esbuild'); // Installed with the codec's existing tsx dependency.
if(!process.argv[2])throw new Error('Usage: node deploy/compose/small-server/build-codec.mjs <output-directory>');
const output=path.resolve(process.argv[2]);await fs.mkdir(output,{recursive:true});
for(const entry of ['server.ts','worker.mjs'])await build({
  entryPoints:[path.join(root,'backend/services/yjs-codec/src',entry)],
  bundle:true,platform:'node',target:'node22',format:'esm',legalComments:'eof',
  outfile:path.join(output,entry.replace('.ts','.mjs')),
});
