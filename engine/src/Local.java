import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Loopback HTTP and file heartbeats shared by the two edge processes. */
final class Local {
    static final String[] STAGES = {"gateway","risk","sequencer","matching","oms","telemetry"};
    static HttpServer serve(int port, HttpHandler handler) throws IOException {
        System.setProperty("jdk.httpserver.maxConnections","64");
        System.setProperty("sun.net.httpserver.maxReqTime","10");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1",port),32);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", x -> {
            try (x) {
                String host=x.getRequestHeaders().getFirst("Host");
                if (!("127.0.0.1:"+port).equals(host) || x.getRequestHeaders().containsKey("Origin")) {
                    json(x,403,Map.of("error","Local backend only"));
                    return;
                }
                handler.handle(x);
            }
        });
        server.start();
        return server;
    }
    static void json(HttpExchange x,int code,Object value) throws IOException {
        byte[] data=Event.JSON.toJson(value).getBytes(StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        x.getResponseHeaders().set("Cache-Control","no-store");
        x.sendResponseHeaders(code,data.length);
        x.getResponseBody().write(data);
    }
    static void beat(Path dir,String role,long count,boolean recovering) throws IOException {
        Path tmp=dir.resolve(role+".json.tmp");
        Files.writeString(tmp,Event.JSON.toJson(Map.of("stage",role,"pid",ProcessHandle.current().pid(),
                "at",System.currentTimeMillis(),"processed",count,"recovering",recovering,"rings",List.of())));
        try { Files.move(tmp,dir.resolve(role+".json"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
        catch(AccessDeniedException transientRead) { /* snapshot still open on Windows */ }
    }
    record Health(boolean online,List<JsonObject> services) {}
    static Health check(Path dir) {
        var services=new ArrayList<JsonObject>();
        boolean all=true;
        for(String stage:STAGES) {
            var s=new JsonObject();
            boolean online=false;
            try {
                s=JsonParser.parseString(Files.readString(dir.resolve(stage+".json"))).getAsJsonObject();
                long age=System.currentTimeMillis()-s.get("at").getAsLong();
                online=age>=-1000 && age<4000 && !s.get("recovering").getAsBoolean()
                    && ProcessHandle.of(s.get("pid").getAsLong()).map(ProcessHandle::isAlive).orElse(false);
            } catch (IOException | RuntimeException unavailable) {
                s.addProperty("pid",0); s.addProperty("processed",0); s.addProperty("at",0); s.add("rings",new JsonArray());
            }
            s.addProperty("stage",stage); s.addProperty("online",online);
            services.add(s); all&=online;
        }
        return new Health(all,services);
    }
}
