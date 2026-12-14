import com.sun.net.httpserver.*;
import java.net.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
public class Main {
 public static void main(String[] args)throws Exception{
 Engine e=new Engine();HttpServer server=HttpServer.create(new InetSocketAddress(Integer.parseInt(System.getenv().getOrDefault("PORT","8080"))),32);
 server.setExecutor(new ThreadPoolExecutor(4,8,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(64),new ThreadPoolExecutor.CallerRunsPolicy()));
 server.createContext("/",x->{try{String path=x.getRequestURI().getPath();String body;String mime="application/json";int status=200;
 if(path.equals("/")){body=Files.readString(Path.of("web/index.html"));mime="text/html";}
 else if(path.equals("/health"))body="{\"status\":\"ok\"}";
 else if(path.equals("/book"))body=e.snapshot(x.getRequestURI().getQuery()==null?"DEMO":x.getRequestURI().getQuery());
 else if(path.equals("/order")&&x.getRequestMethod().equals("POST")){String[] p=new String(x.getRequestBody().readNBytes(512),StandardCharsets.UTF_8).split(",");if(p.length!=5||!java.util.Set.of("BUY","SELL").contains(p[1]))throw new IllegalArgumentException();body=e.submit(p[0],p[1].equals("BUY"),Long.parseLong(p[2]),Long.parseLong(p[3]),p[4]);}
 else{status=404;body="{}";}send(x,status,mime,body);
 }catch(Exception ex){send(x,ex instanceof RejectedExecutionException?429:400,"application/json","{\"error\":\"Request rejected or timed out\"}");}finally{x.close();}});server.start();}
 static void send(HttpExchange x,int status,String mime,String body)throws java.io.IOException{byte[] b=body.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type",mime+"; charset=utf-8");x.sendResponseHeaders(status,b.length);x.getResponseBody().write(b);}
}