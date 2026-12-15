import {randomUUID,createPublicKey,verify} from 'node:crypto';
import {MAX,bytes,fail,parse,signedData,validate} from './protocol.mjs';

let publicKey;
if(process.env.HFT_PUBLIC_KEY){
  const key=createPublicKey({key:Buffer.from(process.env.HFT_PUBLIC_KEY,'base64'),format:'der',type:'spki'});
  if(key.asymmetricKeyType==='ed25519')publicKey=key;
}
const challenge=randomUUID(),seen=new Map(),pending=new Map(),clients=new Set();
let active,lastUse=0,uploads=0;
export function connected(){return !!active}
function reply(res,status,data){
  if(res.destroyed||res.writableEnded)return;
  res.writeHead(status,{'content-type':'application/json','cache-control':'no-store'});
  res.end(JSON.stringify(data));
}
function open(res){
  res.writeHead(200,{'content-type':'text/event-stream','cache-control':'no-store, no-transform','x-accel-buffering':'no'});
  res.write(': connected\n\n');
}
function send(res,obj){
  if(res.destroyed||res.writableLength>524288){res.destroy();return false}
  res.write('data: '+JSON.stringify(obj)+'\n\n');return true;
}
function drop(conn){
  if(conn!==active)return;
  active=null;
  clearInterval(conn.timer);
  for(const client of clients)client.end();
  clients.clear();
  for(const job of pending.values()){
    clearTimeout(job.timer);
    reply(job.res,503,{error:'Bridge disconnected. Check order history.'});
  }
  pending.clear();conn.res.end();
}
function authenticate(req,body){
  const {'x-nonce':nonce,'x-time':time,'x-signature':sig}=req.headers;
  const now=Date.now();
  if(!/^[a-f0-9-]{36}$/.test(nonce)||!/^\d{13}$/.test(time)||Math.abs(now-Number(time))>30000||
     !/^[\w-]{86}$/.test(sig)||seen.has(nonce)||
     !verify(null,signedData(challenge,req.url,nonce,time,body),publicKey,Buffer.from(sig,'base64url')))fail(401);
  for(const [n,expires] of seen){if(expires>=now)break;seen.delete(n)}
  if(seen.size>=8192)fail(429);
  seen.set(nonce,now+61000);
}
async function fromPC(req,res){
  if(req.method==='GET'&&req.url==='/link/challenge')return reply(res,200,{challenge});
  if(req.method!=='POST'||!['/link/session','/link/reply'].includes(req.url))fail(404);
  if(!req.headers['x-signature'])fail(401);
  if(uploads>=10)fail(429);
  uploads++;
  try{
    const body=await bytes(req,req.url==='/link/session'?128:MAX);
    authenticate(req,body);
    const message=parse(body);
    if(!message?.session||typeof message.session!=='string'||message.session.length!==36)fail(400);
    if(req.url==='/link/session'){
      if(active)fail(409);
      const conn=active={res,session:message.session};
      lastUse=Date.now();
      open(res);
      res.once('close',()=>drop(conn));
      conn.timer=setInterval(()=>{
        if(!clients.size&&Date.now()-lastUse>600000){send(res,{idle:true});drop(conn)}
        else send(res,{ping:true});
      },12000).unref();
      return;
    }
    if(active?.session!==message.session)fail(409);
    if(message.event){
      if(body.length>65536)fail(413);
      for(const client of clients)send(client,message.event);
    }else{
      const job=pending.get(message.id);
      if(!job)fail(410);
      const {code,data}=message;
      if(!Number.isInteger(code)||code<200||code>=600||(code>=300&&code<400)||!data||typeof data!=='object')fail(400);
      clearTimeout(job.timer);pending.delete(message.id);
      reply(job.res,code,data);
    }
    reply(res,200,{ok:true});
  }finally{uploads--}
}
async function route(req,res){
  if(!publicKey)fail(503);
  if(req.url.startsWith('/link/'))return fromPC(req,res);
  if(!active)fail(503);
  if(req.method==='GET'&&req.url==='/api/events'){
    if(clients.size>=16)fail(429);
    open(res); clients.add(res);
    if(clients.size===1)send(active.res,{watch:true});
    const timer=setInterval(()=>{if(res.writableLength<524288)res.write(': pulse\n\n');else res.destroy()},9000).unref();
    res.once('close',()=>{
      clearInterval(timer);
      if(clients.delete(res)&&!clients.size&&active){lastUse=Date.now();send(active.res,{watch:false})}
    });
    return;
  }
  let body;
  if(req.method==='POST'){
    if(!/^application\/json(?:;|$)/i.test(req.headers['content-type']))fail(415);
    body=parse(await bytes(req,2048));
  }
  validate(req.method,req.url,body);
  if(!active)fail(503);
  if(pending.size>=12)fail(429);
  const id=randomUUID();lastUse=Date.now();
  const timer=setTimeout(()=>{pending.delete(id);reply(res,504,{error:'Timeout. Check history before retrying.'})},8000);
  pending.set(id,{timer,res});
  res.on('close',()=>{pending.delete(id);clearTimeout(timer)});
  if(!send(active.res,{method:req.method,path:req.url,id,body,deadline:lastUse+8000}))fail(503);
}
export async function handle(req,res){
  try{await route(req,res)}
  catch(err){
    if(res.headersSent)res.destroy();
    else reply(res,err.status||502,{error:err.status===503?'Windows exchange offline':'Unavailable'});
  }
}
