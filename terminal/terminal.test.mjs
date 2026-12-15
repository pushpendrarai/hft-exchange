import {test} from 'node:test';
import assert from 'node:assert/strict';
import {route,order,formatNs,classify} from './data.mjs';
test('PC and demo never share an order path',()=>{
 assert.equal(route('https://example.test/v2/','pc'),'https://example.test/v2/api');
 assert.equal(route('https://example.test/v2','demo'),'https://example.test/v2/demo');
});
test('command payload',()=>{
 const cmd=order('DEMO','BUY','MARKET',null,4,'NEW','');
 assert.equal(cmd.price,1);
 assert.match(cmd.id,/^[0-9a-f-]{36}$/);
 assert.equal(order('DEMO','SELL','LIMIT',3,2,'MODIFY','x').targetId,'x');
});
test('latency scale and rejection',()=>{
 assert.equal(formatNs(0),'0 ns');assert.equal(formatNs(1420),'1.42 µs');
 assert.equal(formatNs(1e6),'1.00 ms');assert.equal(formatNs(undefined),'—');
 assert.equal(classify({result:{status:'REJECTED'}},6,5),'bad');
 assert.equal(classify({},4,4),'pending');
});
