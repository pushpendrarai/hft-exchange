import {randomUUID,sign} from 'node:crypto';

export const MAX = 1024 * 1024 + 4096;
export function fail(status){ throw Object.assign(new Error('Invalid request'),{status}); }
export async function bytes(stream, limit){
  const parts=[];
  let size=0;
  for await (const chunk of stream){
    size+=chunk.length;
    if(size>limit)fail(413);
    parts.push(chunk);
  }
  return Buffer.concat(parts);
}
export function parse(data){
  try{return JSON.parse(data)}catch{fail(400)}
}
const id=x=>typeof x==='string' && /^[a-zA-Z0-9_-]{1,64}$/.test(x);
const fields=['id','action','targetId','symbol','side','type','price','qty'];
export function validate(method,path,body){
  if(typeof path!=='string')fail(400);
  if(method==='GET' && /^\/api\/state(?:\?symbol=[A-Z0-9]{1,16})?$/.test(path) && body===undefined)return;
  if(method!=='POST'||path!=='/api/orders')fail(404);
  if(!body||!id(body.id)||Object.keys(body).some(k=>!fields.includes(k))||
    typeof body.symbol!=='string'||!/^[A-Z0-9]{1,16}$/.test(body.symbol)||
    !['NEW','MODIFY','CANCEL'].includes(body.action)||
    (body.action==='NEW'?(body.targetId??'')!=='':!id(body.targetId))||
    (body.action!=='CANCEL' && (!['BUY','SELL'].includes(body.side)||
       !['LIMIT','MARKET','FOK','IOC'].includes(body.type)||
       !Number.isSafeInteger(body.price)||!Number.isSafeInteger(body.qty)))||
    Buffer.byteLength(JSON.stringify(body))>2048)fail(400);
}
export function signedData(challenge,path,nonce,time,body){
  return Buffer.concat([Buffer.from(['Exchange-v1',challenge,path,nonce,time,''].join('\n')),body]);
}
export function headers(key,challenge,path,body){
  const nonce=randomUUID(),time=String(Date.now());
  return {'content-type':'application/json','x-nonce':nonce,'x-time':time,
    'x-signature':sign(null,signedData(challenge,path,nonce,time,body),key).toString('base64url')};
}
