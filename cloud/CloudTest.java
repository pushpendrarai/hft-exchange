import java.net.*;
import java.io.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import com.google.gson.*;

public class CloudTest {
    static String base;
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static HttpURLConnection connect(String path)throws Exception{
        var c=(HttpURLConnection)URI.create(base+path).toURL().openConnection();
        c.setReadTimeout(5000);c.setConnectTimeout(5000);return c;
    }
    static void order(String id,String side,long qty,int code)throws Exception{
        var c=connect("orders");c.setDoOutput(true);
        c.setRequestProperty("Content-Type","application/json");
        try(var out=c.getOutputStream()){
            out.write(Event.JSON.toJson(new Command(id,"NEW","","ABC",side,"LIMIT",100,qty)).getBytes(UTF_8));
        }
        check(c.getResponseCode()==code);c.disconnect();
    }
    public static void main(String[] args)throws Exception{
        var server=new CloudLab().start(0);
        base="http://127.0.0.1:"+server.getAddress().getPort()+"/demo/";
        try(var events=new BufferedReader(new InputStreamReader(connect("events").getInputStream(),UTF_8))){
            order("maker","SELL",3,202);
            for(int stage=1;stage<=6;stage++){
                String line;
                do{line=events.readLine();}while(!line.startsWith("data: "));
                var e=Event.JSON.fromJson(line.substring(6),Event.class);
                check(e.steps.size()==stage && e.steps.getLast().index().isEmpty());
            }
            order("maker","SELL",3,409);
            order("take","BUY",2,202);
            order("invalid","BUY",0,202);
            try(var in=connect("state?symbol=ABC").getInputStream()){
                var state=JsonParser.parseString(new String(in.readAllBytes(),UTF_8)).getAsJsonObject();
                check(state.get("demo").getAsBoolean());
                check(state.getAsJsonArray("asks").get(0).getAsJsonObject().get("qty").getAsInt()==1);
                check(state.getAsJsonArray("trades").size()==1);
                check(state.getAsJsonArray("history").get(0).getAsJsonObject().getAsJsonObject("result")
                    .get("status").getAsString().equals("REJECTED"));
            }
            System.out.println("CloudLab smoke passed: SSE, duplicate, partial fill, rejection, depth");
        }finally{server.stop(0);}
    }
}
