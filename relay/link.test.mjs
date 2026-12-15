import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {generateKeyPairSync,randomUUID} from 'node:crypto';
import {once} from 'node:events';
import {setTimeout as sleep} from 'node:timers/promises';
import {connect} from './bridge.mjs';
import {headers} from './protocol.mjs';

test('outbound authenticated relay, failure, replay, state, orders and live traces',async t=>{
  const {publicKey,privateKey}=generateKeyPairSync('ed25519');
  process.env.HFT_PUBLIC_KEY=publicKey.export({type:'spki',format:'der'}).toString('base64');
  const {handle,connected}=await import('./link.mjs');
  const relay=createServer(handle);
  const local=createServer((req,res)=>{
    if(req.url==='/api/events'){
      res.writeHead(200,{'content-type':'text/event-stream'});
      res.write('data: {"step":1}\n\n');
    }else{
      res.writeHead(req.method==='POST'?202:200,{'content-type':'application/json'});
      res.end(JSON.stringify({path:req.url}));
    }
  });
  const abort=new AbortController();
  t.after(()=>{abort.abort();for(const s of [local,relay]){s.closeAllConnections();s.close()}});
  for(const [s,p] of [[relay,0],[local,8710]]){s.listen(p,'127.0.0.1');await once(s,'listening')}
  const base='http://127.0.0.1:'+relay.address().port;
  const get=(p,o)=>fetch(base+p,{signal:AbortSignal.timeout(5000),...o});
  assert.equal((await get('/api/state')).status,503);
  assert.equal((await get('/link/session',{method:'POST'})).status,401);
  const {challenge}=await (await get('/link/challenge')).json();
  const raw=Buffer.from(JSON.stringify({session:randomUUID()}));
  const opts={method:'POST',body:raw,headers:headers(privateKey,challenge,'/link/reply',raw)};
  assert.equal((await get('/link/reply',opts)).status,409);
  assert.equal((await get('/link/reply',opts)).status,401);
  const task=connect(base,privateKey,abort.signal).catch(()=>{});
  for(let n=0;!connected()&&n<50;n++)await sleep(20);
  assert.ok(connected());
  assert.equal((await get('/api/state?redirect=bad')).status,404);
  assert.equal((await (await get('/api/state?symbol=TCS')).json()).path,'/api/state?symbol=TCS');
  const order={action:'NEW',id:'sample',symbol:'TCS',side:'BUY',price:12,qty:10,type:'LIMIT'};
  assert.equal((await get('/api/orders',{method:'POST',body:JSON.stringify(order),headers:{'content-type':'application/json'}})).status,202);
  const stream=await get('/api/events');
  for await(const part of stream.body.pipeThrough(new TextDecoderStream()))if(part.includes('"step":1'))break;
  abort.abort();await task;await sleep(50);
  assert.equal(connected(),false);
});
