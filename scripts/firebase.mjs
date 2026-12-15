import {mkdir,copyFile,readFile,writeFile} from 'node:fs/promises';
const origin=new URL(process.argv[2]);
if(origin.protocol!=='https:'||!origin.hostname.endsWith('.onrender.com'))throw Error('Expected the Render HTTPS origin');
await mkdir('dist/monitor',{recursive:true});
for(const [src,dest,files] of [['terminal/dist/','dist/',['index.html','desk.css','desk.js']],['monitor/','dist/monitor/',['index.html','ui.css','monitor.js','report.json']]]){
 for(const file of files){
  if(file==='index.html'){
   const html=await readFile(src+file,'utf8');
   await writeFile(dest+file,html.replace('</head>','<script>window.HFT_BASE='+JSON.stringify(origin.origin)+'</script></head>'));
  }else await copyFile(src+file,dest+file);
 }
}
