import http from 'node:http';
import {readFile} from 'node:fs/promises';
import {spawn} from 'node:child_process';
import {handle,connected} from './link.mjs';
const port=Number(process.env.PORT||8080);
const origins=new Set(['https://hft-exchange-lab.web.app','https://hft-exchange-lab.firebaseapp.com',process.env.RENDER_EXTERNAL_URL,'http://127.0.0.1:'+port,'http://localhost:'+port].filter(Boolean));
const child=spawn('java',['-Xms16m','-Xmx160m','-XX:ActiveProcessorCount=2','-cp','out:gson.jar','CloudLab'],{stdio:'inherit'});
child.once('exit',()=>process.exit(1));
process.on('SIGTERM',()=>{child.kill();process.exit(0)});
const demo='http://127.0.0.1:8081';
let ready=false;
for(let n=0;n<60;n++){
 if(await fetch(demo+'/demo/state').then(r=>r.ok).catch(()=>false)){ready=true;break}
 await new Promise(resolve=>setTimeout(resolve,250))
}
if(!ready){child.kill();throw Error('Demo unavailable')}
const types={html:'text/html; charset=utf-8',css:'text/css',js:'text/javascript',json:'application/json'};
let orders=0,reads=0;
setInterval(()=>{orders=reads=0},1000).unref();
const server=http.createServer({requestTimeout:15000},async(req,res)=>{
 const json=(code,o)=>{res.writeHead(code,{'Content-Type':'application/json'});res.end(JSON.stringify(o))};
 try{
  res.setHeader('Cache-Control','no-store');
  res.setHeader('X-Content-Type-Options','nosniff');
  res.setHeader('X-Frame-Options','DENY');
  const path=req.url, origin=req.headers.origin;
  if(path.startsWith('/link/'))return await handle(req,res);
  if(origin){
   if(!origins.has(origin))return json(403,{error:'Invalid origin'});
   res.setHeader('Access-Control-Allow-Origin',origin);res.setHeader('Vary','Origin');
  }else if(req.method!=='GET')return json(403,{error:'Origin required'});
  if(req.method==='OPTIONS'){res.writeHead(204,{'Access-Control-Allow-Headers':'Content-Type','Access-Control-Allow-Methods':'GET, POST'});return res.end()}
  if(req.method==='POST'){
   if(++orders>8)return json(429,{error:'Order limit'});
   if(!/^application\/json(;|$)/i.test(req.headers['content-type']||''))return json(415,{error:'JSON required'});
  }else if(req.method!=='GET'||++reads>80)return json(429,{error:'Request limit'});
  if(path.startsWith('/api/'))return await handle(req,res);
  if(path==='/health')return json(200,{online:true,connected:connected()});
  if(path==='/project.json'){
   const report=JSON.parse(await readFile('monitor/report.json','utf8'));
   report.checked=new Date().toISOString();
   report.relay={online:true,connected:connected()};
   report.deployments[1]=['Render · free','done','Paper terminal and relay online'];
   if(connected())report.deployments[0]=['Windows PC','active','Bridge connected · inspect terminal for process health'];
   return json(200,report);
  }
  if(req.method==='POST'?path==='/demo/orders':/^\/demo\/(state(\?symbol=[A-Z0-9]{1,16})?|events)$/.test(path)){
   const peer=http.request(demo+path,{method:req.method,headers:{'Content-Type':'application/json'}},up=>{
    res.writeHead(up.statusCode,{'Content-Type':up.headers['content-type']||'application/json','X-Accel-Buffering':'no'});
    up.on('error',()=>res.destroy()).pipe(res);
   });
   peer.on('error',()=>res.headersSent?res.destroy():json(503,{error:'Demo unavailable'}));
   res.on('close',()=>peer.destroy());
   req.pipe(peer);return;
  }
  if(path==='/monitor'){res.writeHead(302,{Location:'/monitor/'});return res.end()}
  const name=path.split('?')[0].replace(/\/$/,'/index.html');
  if(!/^\/(monitor\/)?[a-zA-Z0-9_-]+\.(html|js|css|json)$/.test(name))return json(404,{error:'Missing asset'});
  const buf=await readFile((name.startsWith('/monitor/')?'.':'terminal/dist')+name);
  res.writeHead(200,{'Content-Type':types[name.split('.').pop()]});res.end(buf)
 }catch(e){if(res.headersSent)res.destroy();else json(e.status||400,{error:'Request unavailable'})}
});
server.maxConnections=128;
server.listen(port,'0.0.0.0',()=>console.log('Paper exchange listening',port));
