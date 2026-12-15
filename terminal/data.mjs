export const stages=['gateway','risk','sequencer','matching','oms','telemetry'];
export const descriptions=[
 'Validates the command envelope and assigns admission order.',
 'Checks the instrument, size and integer price limits.',
 'Assigns a sequence number and routes the symbol to a matching shard.',
 'Matches crossing orders in price and time order at the maker price.',
 'Tracks outstanding quantities, fills and cancellations.',
 'Publishes execution history, depth and live order traces.'
];
export function formatNs(n) {
 if(!Number.isFinite(n))return '—';
 if(n<1000)return n+' ns';
 if(n<1e6)return (n/1000).toFixed(2)+' µs';
 return (n/1e6).toFixed(2)+' ms';
}
export function route(base,mode) {return base.replace(/\/$/,'')+(mode==='pc'?'/api':'/demo')}
export function order(symbol,side,type,price,qty,action,targetId) {
 return {id:crypto.randomUUID(),action,targetId,symbol,side,type,price:type==='MARKET'?1:price,qty};
}
export function classify(event,visible,index) {
 if(!event || index>=visible)return index===visible && event?'pending':'';
 const rejected=event.result?.status==='REJECTED';
 if(rejected && index>=Math.max(1,event.shard<0?1:3))return 'bad';
 return 'good';
}
