import com.sun.net.httpserver.*;
import com.google.gson.stream.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Hosted, shared, ephemeral sandbox. Never connected to the PC's journals. */
public final class CloudLab {
    private final Set<String> ids = new HashSet<>();
    private final OrderBook[] books = {new OrderBook(),new OrderBook(),new OrderBook(),new OrderBook()};
    private final Map<String,Resting> orders = new LinkedHashMap<>();
    private final Map<String,Result> depth = new HashMap<>();
    private final ArrayDeque<Event> history = new ArrayDeque<>();
    private final Map<String,ArrayDeque<Trade>> trades = new HashMap<>();
    private final Set<ArrayBlockingQueue<String>> streams = new CopyOnWriteArraySet<>();
    private final Semaphore slots = new Semaphore(10);
    private static final List<String> STAGES = List.of("gateway","risk","sequencer","matching","oms","telemetry");
    private static final Set<String> FIELDS = Set.of("id","symbol","type","side","action","targetId","qty","price");

    public static void main(String[] args) throws IOException {
        new CloudLab().start(8081);
    }

    HttpServer start(int port) throws IOException {
        System.setProperty("jdk.httpserver.maxConnections","48");
        System.setProperty("sun.net.httpserver.maxReqTime","10");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1",port),32);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/demo/",this::handle);
        server.start();
        return server;
    }

    private void handle(HttpExchange x) throws IOException {
        try(x) {
            String path = x.getRequestMethod()+" "+x.getRequestURI().getRawPath();
            switch(path) {
                case "GET /demo/state" -> {
                    String q=x.getRequestURI().getRawQuery();
                    String sym=q==null?"RELIANCE":q.startsWith("symbol=")?q.substring(7):"";
                    if(!Risk.validSymbol(sym))reply(x,400,Map.of("error","Invalid symbol"));
                    else reply(x,200,state(sym));
                }
                case "GET /demo/events" -> stream(x);
                case "POST /demo/orders" -> {
                    byte[] bytes=x.getRequestBody().readNBytes(2049);
                    if(bytes.length>2048){reply(x,413,Map.of("error","Order too large"));return;}
                    long start=System.nanoTime();
                    Command c;
                    try{c=parse(new String(bytes,UTF_8));}
                    catch(RuntimeException|IOException bad){reply(x,400,Map.of("error","Invalid command"));return;}
                    int status=accept(c,start);
                    reply(x,status,status==202?Map.of("id",c.id()):Map.of("error",
                        status==409?"Duplicate ID":"Shared sandbox full. Wait for service restart."));
                }
                default -> reply(x,404,Map.of("error","Unknown route"));
            }
        }
    }

    private static Command parse(String text) throws IOException {
        var obj=new com.google.gson.JsonObject();
        try(var r=new JsonReader(new StringReader(text))){
            r.beginObject();
            while(r.hasNext()){
                String k=r.nextName();
                if(!FIELDS.contains(k)||obj.has(k))throw new IOException();
                if(k.equals("qty")||k.equals("price")){
                    if(r.peek()!=JsonToken.NUMBER)throw new IOException();
                    long value=Long.parseLong(r.nextString());
                    if(value < -9007199254740991L || value > 9007199254740991L)throw new IOException();
                    obj.addProperty(k,value);
                }else{
                    if(r.peek()!=JsonToken.STRING)throw new IOException();
                    String s=r.nextString();
                    if(!s.matches("[A-Za-z0-9_-]{0,64}"))throw new IOException();
                    obj.addProperty(k,s);
                }
            }
            r.endObject();
            if(r.peek()!=JsonToken.END_DOCUMENT)throw new IOException();
        }
        Command c=Event.JSON.fromJson(obj,Command.class);
        if(!Risk.validId(c.id())||!Risk.validSymbol(c.symbol())||c.action()==null||
            (!"CANCEL".equals(c.action())&&(!obj.has("qty")||!obj.has("price"))))throw new IOException();
        return c;
    }

    private synchronized int accept(Command c,long start){
        if(ids.contains(c.id()))return 409;
        if(ids.size()>=3500)return 507;
        ids.add(c.id());
        Event e=new Event(c);
        e.startedNs=start;
        step(e,0,start);
        long t=System.nanoTime();
        String reason=Risk.validate(c);
        if(reason!=null)e.result=Event.reject(reason);
        step(e,1,t);
        t=System.nanoTime();
        e.sequence=ids.size();
        e.shard=Math.floorMod(c.symbol().hashCode(),4);
        step(e,2,t);
        t=System.nanoTime();
        if(e.result==null)e.result=books[e.shard].apply(c);
        step(e,3,t);
        t=System.nanoTime();
        for(Resting row:e.result.changes()){
            if(row.qty()==0)orders.remove(row.id());else orders.put(row.id(),row);
        }
        step(e,4,t);
        t=System.nanoTime();
        if(!"REJECTED".equals(e.result.status()))depth.put(c.symbol(),e.result);
        for(Trade trade:e.result.trades()){
            var tape=trades.computeIfAbsent(c.symbol(),k->new ArrayDeque<>());
            tape.addFirst(trade);
            if(tape.size()>32)tape.removeLast();
        }
        history.addFirst(e);
        if(history.size()>12)history.removeLast();
        step(e,5,t);
        return 202;
    }

    private void step(Event e,int i,long started){
        long now=System.nanoTime();
        e.steps.add(new Step(STAGES.get(i),"",now-started,now-e.startedNs,System.currentTimeMillis()));
        if(streams.isEmpty())return;
        String msg="data: "+Event.JSON.toJson(e)+"\n\n";
        for(var q:streams)if(!q.offer(msg)){streams.remove(q);q.clear();q.offer("");}
    }

    private synchronized Object state(String symbol) {
        var d=depth.get(symbol);
        var services=STAGES.stream().map(s->Map.of("stage",s,"online",true,"at",System.currentTimeMillis(),
            "pid",ProcessHandle.current().pid(),"processed",ids.size(),"rings",List.of())).toList();
        return Map.of("demo",true,"mode","demo","online",true,"services",services,"symbol",symbol,
            "open",orders.values().stream().filter(o->o.symbol().equals(symbol)).toList(),
            "history",List.copyOf(history),"bids",d==null?List.of():d.bids(),"asks",d==null?List.of():d.asks(),
            "trades",List.copyOf(trades.getOrDefault(symbol,new ArrayDeque<>())));
    }

    private static void reply(HttpExchange x,int status,Object value)throws IOException{
        byte[] bytes=Event.JSON.toJson(value).getBytes(UTF_8);
        x.getResponseHeaders().set("Content-Type","application/json");
        x.sendResponseHeaders(status,bytes.length);
        x.getResponseBody().write(bytes);
    }

    private void stream(HttpExchange x)throws IOException{
        if(!slots.tryAcquire()){reply(x,429,Map.of("error","Too many streams"));return;}
        var q=new ArrayBlockingQueue<String>(96);
        try{
            streams.add(q);
            x.getResponseHeaders().set("Content-Type","text/event-stream");
            x.sendResponseHeaders(200,0);
            var out=x.getResponseBody();
            out.write(": ready\n\n".getBytes(UTF_8));out.flush();
            for(;;){
                String msg=q.poll(4,TimeUnit.SECONDS);
                if(msg==null)msg=": heartbeat\n\n";
                if(msg.isEmpty())break;
                out.write(msg.getBytes(UTF_8));out.flush();
            }
        }catch(InterruptedException stop){Thread.currentThread().interrupt();}
        finally{streams.remove(q);slots.release();}
    }
}
