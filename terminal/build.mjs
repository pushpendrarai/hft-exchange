import { build } from 'esbuild';
import { mkdir, copyFile, readFile } from 'node:fs/promises';
import { parseTemplate } from '@angular/compiler';
const template=parseTemplate(await readFile('desk.html','utf8'),'desk.html');
if(template.errors?.length) throw Error(template.errors.map(e=>e.toString()).join('\n'));
await mkdir('dist',{recursive:true});
await build({entryPoints:['main.js'], bundle:true, minify:true, target:'es2022',
  loader:{'.html':'text'}, outfile:'dist/desk.js'});
for (const file of ['index.html','desk.css']) await copyFile(file,'dist/'+file);
