import http from 'node:http';
import {readFile,stat} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import {join,extname} from 'node:path';
const root = fileURLToPath(new URL('../', import.meta.url));
const port = Number(process.argv[2] || 8710), dir=process.argv[3];
const types={'.html':'text/html; charset=utf-8','.css':'text/css','.js':'text/javascript','.woff2':'font/woff2','.svg':'image/svg+xml','.png':'image/png','.json':'application/json','.ico':'image/x-icon'};
const loop='127.0.0.1';
const server=http.createServer(async(req,res)=>{
  function json(code,data){res.writeHead(code,{'Content-Type':'application/json'});res.end(JSON.stringify(data))}
  try{
    res.setHeader('Cache-Control','no-store');
    res.setHeader('X-Content-Type-Options','nosniff');
    res.setHeader('X-Frame-Options','DENY');
    const host=req.headers.host;
    if(![loop+':'+port,'localhost:'+port].includes(host) ||
       (req.headers.origin && req.headers.origin!=='http://'+host))return json(403,{error:'Local requests only'});
    const url=new URL(req.url,'http://'+host);
    if(url.origin!=='http://'+host)return json(400,{error:'Invalid host'});
    const path=url.pathname;
    const post=path==='/api/orders';
    if(req.method!==(post?'POST':'GET'))return json(405,{error:'Method not allowed'});
    if(post&&(!/^application\/json(?:;|$)/i.test(req.headers['content-type']||'')||
      !req.headers['content-length']||Number(req.headers['content-length'])>2048))return json(400,{error:'Expected JSON up to 2 KiB'});
    if(['/api/orders','/api/state','/api/health','/api/events'].includes(path)){
      const peer=http.request({host:loop,port:port+(post?10:20),path:path+url.search,method:req.method,
        headers:post?{'Content-Type':'application/json','Content-Length':req.headers['content-length']}:{}},up=>{
          res.writeHead(up.statusCode,{'Content-Type':up.headers['content-type']||'application/json'});
          up.on('error',()=>res.destroy()).pipe(res);
        });
      res.on('close',()=>peer.destroy());
      peer.setTimeout(16000,()=>peer.destroy());
      peer.on('error',()=>{if(!res.headersSent)json(503,{error:'Exchange unavailable',online:false});else res.destroy()});
      req.pipe(peer); return;
    }
    if(path==='/project.json'){
      const data=JSON.parse(await readFile(join(root,'project.json'),'utf8')
        .catch(()=>readFile(join(root,'monitor','report.json'),'utf8')));
      try{
        const health=await fetch('http://127.0.0.1:'+(port+20)+'/api/health',{signal:AbortSignal.timeout(950)});
        const h=await health.json();
        data.runtime={online:h.online,services:h.services?.map(x=>({stage:x.stage,online:x.online,processed:x.processed}))};
      }catch{data.runtime={online:false}}
      data.checked=new Date().toISOString();
      return json(200,data);
    }
    if(path==='/monitor'){res.writeHead(302,{Location:'/monitor/'});return res.end()}
    const monitor=path.startsWith('/monitor/');
    const name=(monitor?path.slice(9):path.slice(1))||'index.html';
    if(!/^[a-zA-Z0-9_-][\w./-]*$/.test(name)||name.includes('..')||!Object.hasOwn(types,extname(name)))return json(404,{error:'Unknown file'});
    const base=monitor?join(root,'monitor'):join(root,'terminal','dist');
    const file=await readFile(join(base,name)).catch(()=>null);
    if(file){res.writeHead(200,{'Content-Type':types[extname(name)]});res.end(file)}
    else if(path==='/'){res.writeHead(302,{Location:'/monitor/'});res.end()}
    else json(404,{error:'Unknown file'});
  }catch{if(!res.headersSent)json(500,{error:'Local service unavailable'});else res.destroy()}
});
server.maxConnections=64;
server.listen(port,loop,()=>console.log('Desk on http://127.0.0.1:'+port+'/monitor/'));
if(dir)setInterval(async()=>{if(await stat(join(dir,'stop')).catch(()=>null))process.exit(0)},1000);
