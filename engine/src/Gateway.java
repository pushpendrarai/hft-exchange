import com.google.gson.*;
import com.google.gson.stream.*;
import com.sun.net.httpserver.HttpExchange;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** HTTP producers hand off to one bounded, journal-owning admission thread. */
public final class Gateway {
    private record Request(Command cmd,long started,CompletableFuture<Integer> code) {}
    private final BlockingQueue<Request> pending=new ArrayBlockingQueue<>(256);
    private static final Set<String> FIELDS=Set.of("id","action","targetId","symbol","side","type","price","qty");
    // Parse a flat schema, rejecting duplicate keys, nesting, coercion and trailing data.
    static Command parse(String body) throws IOException {
        try(var reader=new JsonReader(new StringReader(body))) {
            var obj=new JsonObject();
            reader.beginObject();
            while(reader.hasNext()) {
                String name=reader.nextName();
                if(!FIELDS.contains(name)||obj.has(name))throw new IOException();
                if(name.equals("price")||name.equals("qty")){
                    if(reader.peek()!=JsonToken.NUMBER)throw new IOException();
                    long n=Long.parseLong(reader.nextString());
                    if(n < -9007199254740991L || n > 9007199254740991L)throw new IOException();
                    obj.addProperty(name,n);
                }else{
                    if(reader.peek()!=JsonToken.STRING)throw new IOException();
                    String text=reader.nextString();
                    if(text.length()>64)throw new IOException();
                    obj.addProperty(name,text);
                }
            }
            reader.endObject();
            if(reader.peek()!=JsonToken.END_DOCUMENT)throw new IOException();
            Command c=Event.JSON.fromJson(obj,Command.class);
            if(!Risk.validId(c.id())||!Risk.validSymbol(c.symbol())||c.action()==null
                    ||!"CANCEL".equals(c.action()) && (!obj.has("qty")||!obj.has("price")))throw new IOException();
            return c;
        }
    }
    private void orders(HttpExchange x) throws IOException {
        if(!x.getRequestMethod().equals("POST")||!x.getRequestURI().toString().equals("/api/orders")){
            Local.json(x,404,Map.of("error","No such route")); return;
        }
        String type=x.getRequestHeaders().getFirst("Content-Type");
        if(type==null||!type.split(";",2)[0].trim().equalsIgnoreCase("application/json")){
            Local.json(x,415,Map.of("error","JSON required"));return;
        }
        byte[] bytes=x.getRequestBody().readNBytes(2049);
        if(bytes.length>2048){Local.json(x,413,Map.of("error","Order too large"));return;}
        long started=System.nanoTime();
        Command cmd;
        try {cmd=parse(new String(bytes,StandardCharsets.UTF_8));}
        catch(IOException|RuntimeException bad){Local.json(x,400,Map.of("error","Invalid order envelope"));return;}
        var r=new Request(cmd,started,new CompletableFuture<>());
        if(!pending.offer(r)){Local.json(x,429,Map.of("error","Gateway busy"));return;}
        int code;
        try {code=r.code.get(5,TimeUnit.SECONDS);}
        catch(Exception e){Local.json(x,504,Map.of("error","Unknown outcome. Check history using this ID.", "id",cmd.id()));return;}
        if(code==202)Local.json(x,202,Map.of("id",cmd.id()));
        else Local.json(x,code,Map.of("error",switch(code){
            case 409 -> "Command ID already recorded";
            case 507 -> "Journal limit reached. Archive the session first.";
            default -> "Engine unavailable";
        }));
    }
    public static void main(String[] args)throws Exception {
        new Gateway().run(Path.of(args[0]),Integer.parseInt(args[1]));
    }
    private void run(Path dir,int port)throws Exception {
        try(var channel=FileChannel.open(dir.resolve("gateway.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            var lock=channel.tryLock();var queue=new Journal(dir,"gateway")){
            if(lock==null)throw new IllegalStateException("Another gateway owns the journal");
            Local.beat(dir,"gateway",0,true);
            var ids=new HashSet<String>();
            try(var tail=queue.reader()){
                for(Event e;(e=tail.poll())!=null;)
                    if(!ids.add(e.command.id()))throw new IllegalStateException("Duplicate durable ID");
            }
            var stop=dir.resolve("stop");
            var server=Local.serve(port,this::orders);
            try {
                long beat=0, check=0;
                boolean online=false,space=false;
                while(!Files.exists(stop)) {
                    long now=System.currentTimeMillis();
                    if(now>=beat){
                        Local.beat(dir,"gateway",ids.size(),false);
                        space=Files.getFileStore(dir).getUsableSpace()>(1L<<30);
                        beat=now+800;
                    }
                    Request r=pending.poll(100,TimeUnit.MILLISECONDS);
                    if(r==null)continue;
                    now=System.currentTimeMillis();
                    if(now>=check){online=Local.check(dir).online();check=now+50;}
                    if(!online||Files.exists(stop))r.code.complete(503);
                    else if(ids.contains(r.cmd.id()))r.code.complete(409);
                    else if(ids.size()>=50000||!space)r.code.complete(507);
                    else{
                        Event e=new Event(r.cmd);e.startedNs=r.started;
                        queue.append(e,r.started);
                        ids.add(r.cmd.id());r.code.complete(202);
                    }
                }
            } finally {server.stop(0);}
        }
    }
}
