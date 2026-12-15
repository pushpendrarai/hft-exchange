import java.util.*;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

// All prices and quantities are integer ticks/units. No broker or cash accounts.
record Command(String id, String action, String targetId, String symbol, String side, String type, long price, long qty) {}
record Trade(String makerId, String takerId, long price, long qty) {}
record Level(long price, long qty) {}
record Resting(String id, String symbol, String side, long price, long qty) {}
record Result(String status, String reason, long remaining, List<Trade> trades,
              List<Level> bids, List<Level> asks, List<Resting> changes) {}
record Step(String stage, String index, long durationNs, long elapsedNs, long timestamp) {}
class Event {
    Command command;
    long startedNs;
    long sequence;
    int shard = -1;
    Result result;
    List<Step> steps = new ArrayList<>();
    Event(){}
    Event(Command c){command=c; startedNs=System.nanoTime();}
    static final Gson JSON = new GsonBuilder().disableHtmlEscaping().create();
    static Result reject(String reason) {
        return new Result("REJECTED",reason,0,List.of(),List.of(),List.of(),List.of());
    }
}
