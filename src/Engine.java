import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
final class Engine {
 record Order(long id,String symbol,boolean buy,long price,long qty,String type){}
 static final class Rest { final Order o; long left; Rest(Order o){this.o=o;left=o.qty();} }
 static final class Book {
 final TreeMap<Long,LinkedHashMap<Long,Rest>> bids=new TreeMap<>(Comparator.reverseOrder()), asks=new TreeMap<>();
 final HashMap<Long,Rest> index=new HashMap<>();
 }
 final AtomicLong ids=new AtomicLong();
 final ThreadPoolExecutor[] shards=new ThreadPoolExecutor[4];
 final List<Map<String,Book>> books=new ArrayList<>();
 Engine(){for(int i=0;i<4;i++){books.add(new HashMap<>());shards[i]=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(256));}}
 int shard(String s){return Math.floorMod(s.hashCode(),4);}
 static String quote(String s){return "\""+s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n")+"\"";}
 static void stage(List<String> t,String name,long start){t.add("{\"stage\":"+quote(name)+",\"ns\":"+(System.nanoTime()-start)+"}");}
 String submit(String symbol,boolean buy,long price,long qty,String type)throws Exception{
 long start=System.nanoTime(); List<String> trace=new ArrayList<>();stage(trace,"Gateway",start);
 if(!symbol.matches("[A-Z0-9]{1,16}")||qty<1||qty>100000||price<1||price>100000000||!Set.of("LIMIT","MARKET","IOC","FOK").contains(type))throw new IllegalArgumentException("Risk validation failed");
 stage(trace,"Risk validated",start);int s=shard(symbol);
 return shards[s].submit(()->{long id=ids.incrementAndGet();stage(trace,"Shard "+s+" sequenced",start);Book b=books.get(s).computeIfAbsent(symbol,k->new Book());Order o=new Order(id,symbol,buy,price,qty,type);Rest incoming=new Rest(o);var opposite=buy?b.asks:b.bids;var own=buy?b.bids:b.asks;List<String> trades=new ArrayList<>();
 if(type.equals("FOK")){long available=0;for(var e:opposite.entrySet()){if(buy?e.getKey()>price:e.getKey()<price)break;for(Rest x:e.getValue().values())available+=x.left;if(available>=qty)break;}if(available<qty)return result(id,"CANCELLED",qty,trades,trace,start);}
 while(incoming.left>0&&!opposite.isEmpty()){var level=opposite.firstEntry();long p=level.getKey();if(!type.equals("MARKET")&&(buy?p>price:p<price))break;Rest x=level.getValue().values().iterator().next();long q=Math.min(x.left,incoming.left);x.left-=q;incoming.left-=q;trades.add("{\"maker\":"+x.o.id()+",\"price\":"+p+",\"qty\":"+q+"}");if(x.left==0){level.getValue().remove(x.o.id());b.index.remove(x.o.id());if(level.getValue().isEmpty())opposite.pollFirstEntry();}}
 if(incoming.left>0&&type.equals("LIMIT")){own.computeIfAbsent(price,k->new LinkedHashMap<>()).put(id,incoming);b.index.put(id,incoming);}
 return result(id,incoming.left==0?"FILLED":type.equals("LIMIT")?(incoming.left==qty?"OPEN":"PARTIAL"):"CANCELLED",incoming.left,trades,trace,start);
 }).get(5,TimeUnit.SECONDS);}
 String result(long id,String status,long remaining,List<String> trades,List<String> trace,long start){stage(trace,"Matching complete",start);stage(trace,"Execution report",start);return "{\"id\":"+id+",\"status\":"+quote(status)+",\"remaining\":"+remaining+",\"trades\":["+String.join(",",trades)+"],\"trace\":["+String.join(",",trace)+"]}";}
 String snapshot(String symbol)throws Exception{int s=shard(symbol);return shards[s].submit(()->{Book b=books.get(s).get(symbol);return b==null?"{\"bids\":[],\"asks\":[]}":"{\"bids\":"+levels(b.bids)+",\"asks\":"+levels(b.asks)+"}";}).get(5,TimeUnit.SECONDS);}
 String levels(TreeMap<Long,LinkedHashMap<Long,Rest>> m){List<String> rows=new ArrayList<>();for(var e:m.entrySet()){long q=0;for(Rest x:e.getValue().values())q+=x.left;rows.add("["+e.getKey()+","+q+"]");if(rows.size()==20)break;}return "["+String.join(",",rows)+"]";}
}