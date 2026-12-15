import 'zone.js';
import '@angular/compiler';
import {Component,enableProdMode,inject,ChangeDetectorRef} from '@angular/core';
import {bootstrapApplication} from '@angular/platform-browser';
import {CommonModule} from '@angular/common';
import {FormsModule} from '@angular/forms';
import {stages,descriptions,formatNs,classify,route,order} from './data.mjs';
import template from './desk.html';

enableProdMode();
const local=['localhost','127.0.0.1'].includes(location.hostname)&&location.port!=='8080';
const base=window.HFT_BASE || location.origin+(location.pathname.startsWith('/v2/')?'/v2':'');
class Terminal {
 cd=inject(ChangeDetectorRef);
 local=local;mode=local?'pc':'demo';symbol='RELIANCE';search=this.symbol;
 stages=stages;descriptions=descriptions;ns=formatNs;classify=classify;
 side='BUY';type='LIMIT';price=100;qty=10;target='';tab='History';
 data={};selected=null;node=0;visible=0;busy=false;message='';error='';
 lastId='';epoch=0;connected=false;playing=false;feed=false;
 ngOnInit(){this.reset();this.timer=setInterval(()=>this.refresh(),3000)}
 ngOnDestroy(){this.source?.close();clearInterval(this.timer);clearInterval(this.playback)}
 get api(){return route(base,this.mode)}
 get ready(){return this.connected&&this.data.online&&!this.busy}
 get rings(){return this.data.services?.find(s=>s.stage==='matching')?.rings||[]}
 service(i){return this.data.services?.find(s=>s.stage===this.stages[i])}
 step(i){return i<this.visible?this.selected?.steps?.[i]:null}
 get status(){return this.visible===6?this.selected?.result?.status:'PROCESSING'}
 get rows(){return this.data.history||[]}
 get depth(){return Math.max(1,...[...(this.data.asks||[]),...(this.data.bids||[])].map(v=>v.qty))}
 reset(){
   const epoch=++this.epoch;
   this.source?.close();clearInterval(this.playback);this.playing=false;
   this.data={};this.selected=null;this.visible=0;this.message=this.error=this.lastId=this.target='';
   this.connected=this.busy=this.feed=false;this.loading=false;
   this.refresh();
   this.source=new EventSource(this.api+'/events');
   this.source.onopen=()=>{if(this.epoch===epoch)this.feed=true};
   this.source.onerror=()=>{if(this.epoch===epoch)this.feed=false};
   this.source.onmessage=m=>{
     if(this.epoch!==epoch)return;
     const e=JSON.parse(m.data);
     if(e.command.symbol!==this.symbol)return;
     if(e.command.id===this.lastId){
       if(e.steps.length===6){this.lastId='';this.trace(e,true)}
       else if(!this.playing)this.trace(e,false);
     }
     if(e.steps.length===6)this.refresh();
   };
 }
 async refresh(){
   if(this.loading)return;
   const epoch=this.epoch;
   this.loading=true;
   try {
     const r=await fetch(this.api+'/state?symbol='+this.symbol,{cache:'no-store',signal:AbortSignal.timeout(10000)});
     if(!r.ok)throw Error();
     const state=await r.json();
     if(epoch!==this.epoch)return;
     this.data=state;this.connected=true;
     const found=this.rows.find(e=>e.command.id===this.lastId);
     if(found){this.lastId='';this.trace(found,true)}
     else if(!this.selected&&!this.lastId)this.trace(this.rows.find(e=>e.command.symbol===this.symbol),false);
   }catch{if(epoch===this.epoch)this.connected=false}
   finally{if(epoch===this.epoch){this.loading=false;this.cd.markForCheck()}}
 }
 switchMode(mode){if(mode!==this.mode&&!this.busy){this.mode=mode;this.reset()}}
 changeSymbol(){
   const s=this.search.trim().toUpperCase();
   if(!/^[A-Z0-9]{1,16}$/.test(s)){this.error='Use 1–16 letters or digits.';return}
   if(!this.busy){this.symbol=this.search=s;this.reset()}
 }
 edit(row){
   this.target=row.id;this.side=row.side;this.price=row.price;this.qty=row.qty;this.type='LIMIT';
   this.message=this.error='';document.getElementById('ticket').scrollIntoView({block:'nearest'});
 }
 async send(cancel){
   if(!this.ready)return;
   const c=cancel?order(cancel.symbol,cancel.side,'LIMIT',cancel.price,cancel.qty,'CANCEL',cancel.id)
    :order(this.symbol,this.side,this.type,this.price,this.qty,this.target?'MODIFY':'NEW',this.target);
   if(!Number.isSafeInteger(c.price)||!Number.isSafeInteger(c.qty)||c.qty<1||c.price<1){
     this.error='Enter positive whole ticks and units.';return;
   }
   const epoch=this.epoch;
   this.busy=true;this.error=this.message='';this.lastId=c.id;
   clearInterval(this.playback);this.playing=false;this.selected={command:c,steps:[]};this.visible=0;
   try{
     const r=await fetch(this.api+'/orders',{method:'POST',headers:{'Content-Type':'application/json'},
       body:JSON.stringify(c),signal:AbortSignal.timeout(12000)});
     if(epoch!==this.epoch)return;
     if(!r.ok){this.error=(await r.json()).error||'Order unavailable';this.selected=null;this.visible=0;this.lastId='';return}
     this.message='Submitted · '+c.id.slice(0,8);this.target='';this.refresh();
   }catch{this.error='Unknown outcome. Check history for '+c.id+' before retrying.'}
   finally{if(epoch===this.epoch){this.busy=false;this.cd.markForCheck()}}
 }
 trace(e,play){
   if(!e)return;
   clearInterval(this.playback);this.playing=play;this.selected=e;this.visible=play?0:e.steps.length;
   this.node=play?0:Math.max(0,this.visible-1);
   if(play)this.playback=setInterval(()=>{
     this.visible++;this.node=Math.min(this.visible,5);
     if(this.visible>=e.steps.length){clearInterval(this.playback);this.playing=false}
   },240);
 }
 time(t){return new Date(t).toLocaleTimeString('en-GB',{hour12:false})}
}
Component({selector:'hft-desk',standalone:true,imports:[CommonModule,FormsModule],template})(Terminal);
bootstrapApplication(Terminal).catch(()=>{document.querySelector('hft-desk').textContent='Unable to load the terminal. Refresh to reconnect.'});
