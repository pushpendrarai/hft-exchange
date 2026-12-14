import com.sun.net.httpserver.HttpExchange;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

/** Read the five stage journals independently. A slow browser never holds a CQ tailer. */
public final class Telemetry {
    private static final int HISTORY=64;
    private final Path dir;
    private final ArrayDeque<Event> history=new ArrayDeque<>();
    private final Map<String,LinkedHashMap<String,Resting>> active=new HashMap<>();
    private final Map<String,List<Level>> bids=new HashMap<>(), asks=new HashMap<>();
    private final Map<String,ArrayDeque<Trade>> trades=new HashMap<>();
    private final Set<ArrayBlockingQueue<String>> clients=new CopyOnWriteArraySet<>();
    private final Semaphore seats=new Semaphore(12);
    private volatile Local.Health health;
    private Telemetry(Path dir){this.dir=dir;health=Local.check(dir);}

    private synchronized void record(Event e) {
        String symbol=e.command.symbol();
        if(!"REJECTED".equals(e.result.status())) {
            for(Resting delta:e.result.changes()) {
                var orders=active.computeIfAbsent(symbol,k->new LinkedHashMap<>());
                if(delta.qty()==0)orders.remove(delta.id()); else orders.put(delta.id(),delta);
                if(orders.isEmpty())active.remove(symbol);
            }
            if(e.result.bids().isEmpty())bids.remove(symbol);else bids.put(symbol,e.result.bids());
            if(e.result.asks().isEmpty())asks.remove(symbol);else asks.put(symbol,e.result.asks());
            for(Trade t:e.result.trades()){
                var recent=trades.computeIfAbsent(symbol,k->new ArrayDeque<>());
                recent.addFirst(t);if(recent.size()>32)recent.removeLast();
            }
        }
        history.addFirst(e);if(history.size()>HISTORY)history.removeLast();
    }
    private synchronized Map<String,Object> snapshot(String symbol) {
        var h=health;
        var orders=active.get(symbol);
        return Map.of("online",h.online(),"services",h.services(),"symbol",symbol,"history",List.copyOf(history),
            "open",orders==null?List.of():List.copyOf(orders.values()),
            "bids",bids.getOrDefault(symbol,List.of()),"asks",asks.getOrDefault(symbol,List.of()),
            "trades",trades.containsKey(symbol)?List.copyOf(trades.get(symbol)):List.of());
    }
    private void broadcast(Event e){
        if(clients.isEmpty())return;
        String line="data: "+Event.JSON.toJson(e)+"\n\n";
        for(var client:clients)if(!client.offer(line)){
            clients.remove(client);client.clear();client.offer("");
        }
    }
    private void serve(HttpExchange x)throws IOException {
        String path=x.getRequestURI().getRawPath();
        if(!x.getRequestMethod().equals("GET")){Local.json(x,405,Map.of("error","GET only"));return;}
        if(path.equals("/api/health")){Local.json(x,200,health);return;}
        if(path.equals("/api/state")){
            String q=x.getRequestURI().getRawQuery();
            String symbol=q==null?"RELIANCE":q.startsWith("symbol=")?q.substring(7):"";
            if(!Risk.validSymbol(symbol)){Local.json(x,400,Map.of("error","Invalid symbol"));return;}
            var data=new LinkedHashMap<>(snapshot(symbol));
            List<?> events=(List<?>)data.get("history");
            // The bridge accepts at most 1 MiB. Preserve the full book and
            // most recent complete traces even after unusually large sweeps.
            while(events.size()>1 && Event.JSON.toJson(data).getBytes(StandardCharsets.UTF_8).length>960_000) {
                events=events.subList(0,events.size()/2);
                data.put("history",events);
                data.put("historyTruncated",true);
            }
            Local.json(x,200,data);return;
        }
        if(!path.equals("/api/events")){Local.json(x,404,Map.of("error","Unknown route"));return;}
        if(!seats.tryAcquire()){Local.json(x,429,Map.of("error","Stream limit reached"));return;}
        var inbox=new ArrayBlockingQueue<String>(256);
        try {
            clients.add(inbox);
            x.getResponseHeaders().set("Content-Type","text/event-stream; charset=utf-8");
            x.getResponseHeaders().set("Cache-Control","no-cache, no-transform");
            x.sendResponseHeaders(200,0);
            OutputStream out=x.getResponseBody();
            out.write(": ready\n\n".getBytes(StandardCharsets.UTF_8));out.flush();
            while(true){
                String msg=inbox.poll(4,TimeUnit.SECONDS);
                if(msg==null)msg=": pulse\n\n";
                if(msg.isEmpty())break;
                out.write(msg.getBytes(StandardCharsets.UTF_8)); out.flush();
            }
        }catch(InterruptedException stop){Thread.currentThread().interrupt();}
        catch(IOException departed){ /* browser disconnected */ }
        finally{clients.remove(inbox);seats.release();}
    }
    public static void main(String[] args)throws Exception {
        Path dir=Path.of(args[0]);
        try(var channel=FileChannel.open(dir.resolve("telemetry.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            var lock=channel.tryLock()){
            if(lock==null)throw new IllegalStateException("Telemetry already running");
            new Telemetry(dir).run(Integer.parseInt(args[1]));
        }
    }
    private void run(int port)throws Exception {
        var stop=dir.resolve("stop");
        Local.beat(dir,"telemetry",0,true);
        var streams=new Journal[5];
        var readers=new Journal.Reader[5];
        var counts=new long[5];
        try(Journal out=new Journal(dir,"telemetry");Journal.Reader replay=out.reader()){
            for(int i=0;i<5;i++){
                streams[i]=new Journal(dir,Local.STAGES[i]);
                readers[i]=streams[i].reader();
            }
            Event prior=replay.poll();
            var server=Local.serve(port,this::serve);
            try{
                long check=0,beat=0;
                while(!Thread.currentThread().isInterrupted()){
                    long now=System.currentTimeMillis();
                    if(now>=check){
                        if(Files.exists(stop))break;
                        if(now>=beat){Local.beat(dir,"telemetry",counts[4],prior!=null);beat=now+800;}
                        health=Local.check(dir);check=now+200;
                    }
                    boolean advanced=false;
                    for(int i=0;i<5;i++){
                        // Keep each order's observed stages causal across independent tailers.
                        if(i>0&&counts[i]>=counts[i-1])continue;
                        Event e=readers[i].poll();
                        if(e==null)continue;
                        long start=System.nanoTime();
                        counts[i]++;advanced=true;
                        if(prior==null)broadcast(e);
                        if(i<4)continue;
                        if(e.sequence!=counts[4])throw new IllegalStateException("OMS sequence gap");
                        if(prior!=null){
                            if(!prior.command.equals(e.command)||prior.sequence!=e.sequence||!prior.result.equals(e.result)
                                ||!prior.steps.subList(0,5).equals(e.steps))
                                throw new IllegalStateException("Telemetry replay mismatch");
                            record(prior);prior=replay.poll();
                        }else{
                            out.append(e,start);
                            record(e);broadcast(e);
                        }
                    }
                    if(!advanced)LockSupport.parkNanos(300_000L);
                }
            }finally{server.stop(0);}
        }finally{for(Journal j:streams)if(j!=null)j.close();}
    }
}
