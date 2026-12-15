const el=id=>document.getElementById(id);
const show=(id,s)=>el(id).innerHTML=s;
const esc=s=>String(s).replace(/[&<>"']/g,c=>'&#'+c.charCodeAt(0)+';');
const stamp=d=>new Date(d).toLocaleString('en-IN',{hour:'2-digit',minute:'2-digit',second:'2-digit',timeZone:'Asia/Kolkata'})+' IST';
const labels={active:'In progress',done:'Complete',blocked:'Blocked',failed:'Failed',queued:'Queued',idle:'Idle'};
const badge=(key,s)=>'<span class="badge '+(Object.hasOwn(labels,key)?key:'queued')+'">'+esc(s||labels[key])+'</span>';
function group(data,key){
  show(key,data[key].map(([name,status,detail,label],i)=>{
    const n=key==='phases'?'<a class="num" href="https://github.com/pushpendrarai/hft-exchange/issues/'+(i+1)+'">#'+(i+1)+'</a>':key==='agents'?'<span class="num">'+('0'+(i+1)).slice(-2)+'</span>':'';
    return '<div class="row">'+n+'<div><b>'+esc(name)+'</b><small>'+esc(detail)+'</small></div>'+badge(status,label||(key==='agents'&&status==='active'?'Active':''))+'</div>';
  }).join('')||'<div class="note">Awaiting results</div>');
}
function render(d,live){
  if(d.systems)group(d,'systems');
  else show('systems','<div class="note">Live service checks unavailable</div>');
  const age=Date.now()-Date.parse(d.updated);
  const stale=age>600000;
  if(stale)d.agents=d.agents.map(a=>a[1]==='active'?[a[0],'idle',a[2],'Stale']:a);
  let count=k=>d[k].filter(a=>a[1]==='done').length;
  const active=d.agents.filter(a=>a[1]==='active').length;
  const ready=count('phases');
  const stats=[['Phases complete',ready+' / 7'],['Active agents',active],['Tests passed',count('tests')+' / '+d.tests.length],['Blockers',d.blockers.length]];
  show('stats',stats.map(([name,value],i)=>'<div class="metric"><div><span>'+name.toUpperCase()+'</span><b>'+value+'</b></div>'+(!i?'<svg viewBox="0 0 42 42"><circle cx="21" cy="21" r="17" fill="none" stroke="#e9f0ef" stroke-width="4"/><circle cx="21" cy="21" r="17" fill="none" stroke="#168266" stroke-width="4" pathLength="7" stroke-dasharray="'+ready+' 7"/></svg>':'')+'</div>').join(''));
  for(const key of ['phases','agents','deployments','builds','tests'])group(d,key);
  for(const key of ['blockers','log'])show(key,[...d[key]].reverse().map(t=>'<div class="note">'+esc(t)+'</div>').join('')||'<div class="note">None reported</div>');
  el('assigned').textContent=active+' active · '+d.agents.length+' assignments';
  const h=d.runtime;
  show('runtime','<div class="note">'+(d.relay?'Windows bridge '+(d.relay.connected?'connected':'offline'):h?.online?'● '+h.services.filter(x=>x.online).length+' JVMs online':'○ Engine '+(live?'offline':'status unavailable'))+'</div>');
  el('signal').textContent=live?'Live monitor':'Saved report';
  el('signal').className=live?'done':'blocked';
  el('time').textContent='Checked '+stamp(Date.now());
  el('asof').textContent='Orchestration report updated '+new Date(d.updated).toLocaleDateString('en-GB')+' at '+stamp(d.updated)+'. '+(stale?'Agent activity has expired. ':'')+'Runtime checked every 5 seconds. Agent assignments and verification results update at checkpoints.';
}
async function refresh(){
  try{
    const url=window.HFT_BASE?window.HFT_BASE.replace(/\/$/,'')+'/project.json':'../project.json';
    const r=await fetch(url,{cache:'no-store',signal:AbortSignal.timeout(4000)});
    if(!r.ok)throw Error();
    const d=await r.json();render(d,!!d.checked);
  }catch{
    try{const r=await fetch('./report.json',{cache:'no-store'});render(await r.json(),false)}
    catch{show('systems','<div class="note">Connection lost · current health unknown</div>');el('signal').textContent='Connection lost';el('signal').className='failed'}
  }finally{setTimeout(refresh,5000)}
}
refresh();
