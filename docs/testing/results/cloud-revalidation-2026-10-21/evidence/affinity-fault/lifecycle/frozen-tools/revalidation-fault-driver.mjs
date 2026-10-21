// Negative fixture only: never classified as a load/capacity run.
import fs from 'node:fs';
import path from 'node:path';
const config=JSON.parse(fs.readFileSync(process.argv[2],'utf8'));
const mode=process.env.REVALIDATION_DRIVER_FAILURE;
if(mode==='early-exit'){console.error('EXPECTED_REVALIDATION_GENERATOR_EXIT_17');process.exit(17);}
if(mode!=='invalid-report')throw new Error('Explicit negative fixture mode required');
const report={scope:config.scope,fixture:'synthetic-invalid-report-no-updates',cases:config.cases.map(c=>({...c,status:'OVERLOADED_OR_INVALID',countsComplete:false,errors:{EXPECTED_REVALIDATION_INVALID:1}}))};
fs.writeFileSync(path.join(config.output,'report.json'),JSON.stringify(report,null,2));
console.error('EXPECTED_REVALIDATION_INVALID_REPORT');
