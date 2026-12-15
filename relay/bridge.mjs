import {createPrivateKey,randomUUID} from 'node:crypto';
import {readFileSync} from 'node:fs';
import {homedir} from 'node:os';
import {join} from 'node:path';
import {pathToFileURL} from 'node:url';
import {setTimeout as sleep} from 'node:timers/promises';
import {headers,bytes,parse,validate} from './protocol.mjs';

const local='http://127.0.0.1:8710';
async function* events(response){
  if(!response.ok||!response.headers.get('content-type')?.startsWith('text/event-stream'))throw Error('No stream');
  let text='';
  for await(const chunk of response.body.pipeThrough(new TextDecoderStream())){
    text+=chunk;
    if(text.length>262144)throw Error('Stream overflow');
    for(let pos;(pos=text.indexOf('\n'))!==-1;){
      const line=text.slice(0,pos);text=text.slice(pos+1);
      if(line.startsWith('data:'))yield parse(line.slice(5));
    }
  }
}
export async function connect(url,key,signal){
  const dest=new URL(url);
  if(dest.protocol!=='https:'&&!(dest.protocol==='http:'&&dest.hostname==='127.0.0.1'))throw Error('HTTPS required');
  const base=dest.href.replace(/\/$/,'');
  const session=randomUUID(),cancel=new AbortController();
  const stop=AbortSignal.any([cancel.signal,signal]);
  const timeout=()=>AbortSignal.any([stop,AbortSignal.timeout(6000)]);
  const challengeResponse=await fetch(base+'/link/challenge',{redirect:'error',signal:timeout()});
  if(!challengeResponse.ok)throw Error('No relay');
  const {challenge}=parse(await bytes(challengeResponse.body,256));
  if(!/^[a-f0-9-]{36}$/.test(challenge))throw Error('Bad challenge');
  async function post(path,payload,signal=timeout()){
    const body=Buffer.from(JSON.stringify({...payload,session}));
    const r=await fetch(base+path,{method:'POST',body,headers:headers(key,challenge,path,body),redirect:'error',signal});
    if(path==='/link/session')return r;
    await r.body?.cancel();
    if(!r.ok&&r.status!==410)throw Error('Link failure');
  }
  async function forward({method,path,id,body,deadline}){
    let code=503,data={error:'Local service unavailable. Check history before retrying.'};
    try{
      validate(method,path,body);
      if(Date.now()>deadline||!Number.isFinite(deadline))return;
      const result=await fetch(local+path,{method,headers:{'content-type':'application/json'},body:JSON.stringify(body),signal:timeout(),redirect:'error'});
      if(!result.headers.get('content-type')?.startsWith('application/json'))throw Error('Invalid response');
      data=parse(await bytes(result.body,1048576));
      code=result.status;
    }catch{}
    await post('/link/reply',{id,code,data});
  }
  async function watch(signal){
    while(!signal.aborted){
      try{
        const stream=await fetch(local+'/api/events',{signal,redirect:'error'});
        for await(const event of events(stream))await post('/link/reply',{event});
      }catch{}
      if(!signal.aborted)await sleep(1500);
    }
  }
  let watcher,busy=0,clock;
  function kick(){clearTimeout(clock);clock=setTimeout(()=>cancel.abort(),45000)}
  try{
    kick();
    for await(const msg of events(await post('/link/session',{},stop))){
      kick();
      if(msg.idle)return true;
      if(msg.watch===true&&!watcher){
        watcher=new AbortController();
        void watch(AbortSignal.any([watcher.signal,stop]));
      }
      if(msg.watch===false){watcher?.abort();watcher=null}
      if(typeof msg.id==='string'&&busy<12){
        busy++;
        void forward(msg).catch(()=>cancel.abort()).finally(()=>busy--);
      }
    }
    return false;
  }finally{clearTimeout(clock);cancel.abort()}
}
if(process.argv[1]&&pathToFileURL(process.argv[1]).href===import.meta.url){
  const key=createPrivateKey(readFileSync(process.env.HFT_BRIDGE_KEY||join(homedir(),'.hft-exchange','bridge.pem')));
  if(key.asymmetricKeyType!=='ed25519'||!process.env.HFT_RELAY_URL)throw Error('Configure HFT_RELAY_URL and bridge key');
  const abort=new AbortController();
  process.once('SIGINT',()=>abort.abort());
  for(let n=0;n<6&&!abort.signal.aborted;n++){
    try{if(await connect(process.env.HFT_RELAY_URL,key,abort.signal))break}
    catch{if(!abort.signal.aborted)console.error('Bridge disconnected. Check relay configuration and connectivity.')}
    if(!abort.signal.aborted)await sleep(1000*2**n,undefined,{signal:abort.signal}).catch(()=>{});
  }
}
