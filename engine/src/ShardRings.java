import com.lmax.disruptor.BlockingWaitStrategy;
import com.lmax.disruptor.EventTranslatorOneArg;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.dsl.Disruptor;
import com.lmax.disruptor.dsl.ProducerType;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadFactory;

/** A single writer owns each shard's entire book. The sequencer and matcher
 * share the same routing function, including for orders replayed from disk. */
final class ShardRings implements AutoCloseable {
    static final int SHARDS = 4;
    static final int CAPACITY = 256;
    static final int MAX_PENDING = SHARDS * CAPACITY;
    private final Shard[] shards = new Shard[SHARDS];

    static int route(Command command) {
        String symbol = command.symbol();
        return symbol == null ? 0 : Math.floorMod(symbol.hashCode(), SHARDS);
    }

    ShardRings() {
        Arrays.setAll(shards, Shard::new);
    }

    /** Completion is separate from a reusable ring slot. The journal writer
     * owns the ordered queue of jobs, so faster shards cannot reorder commits. */
    static final class Job {
        final Event event;
        final Event committed; // non-null only for the already durable prefix
        long startedNs;
        Throwable failure;
        volatile boolean complete;

        Job(Event event, Event committed) {
            this.event = event;
            this.committed = committed;
        }
    }

    record Metrics(int shard, long used, int capacity, long highWater, long processed) {}

    List<Metrics> metrics() {
        return Arrays.stream(shards).map(Shard::sample).toList();
    }

    boolean offer(Job job) {
        Shard shard = shards[job.event.shard];
        return shard.ring.tryPublishEvent(shard, job);
    }

    private static final class Slot { Job job; }

    private static final class Shard implements EventTranslatorOneArg<Slot, Job> {
        final int id;
        final OrderBook book = new OrderBook();
        final Disruptor<Slot> disruptor;
        final RingBuffer<Slot> ring;
        long highWater;
        volatile long processed;

        Shard(int id) {
            this.id = id;
            ThreadFactory threads = Thread.ofPlatform().daemon().name("match-" + id).factory();
            disruptor = new Disruptor<>(Slot::new, CAPACITY, threads,
                    ProducerType.SINGLE, new BlockingWaitStrategy());
            disruptor.handleEventsWith(this::consume);
            ring = disruptor.start();
        }

        @Override public void translateTo(Slot slot, long sequence, Job job) {
            // Sample after reservation and before publication to count short bursts.
            highWater = Math.max(highWater, sequence - ring.getMinimumGatingSequence());
            slot.job = job;
        }

        void consume(Slot slot, long sequence, boolean endOfBatch) {
            Job job = slot.job;
            try {
                job.startedNs = System.nanoTime();
                if (job.event.result == null) job.event.result = book.apply(job.event.command);
                processed++;
            } catch (Throwable error) {
                job.failure = error;
            } finally {
                slot.job = null;
                job.complete = true;
            }
        }

        Metrics sample() {
            return new Metrics(id, CAPACITY - ring.remainingCapacity(), CAPACITY, highWater, processed);
        }
    }

    @Override public void close() {
        for (Shard shard : shards) shard.disruptor.halt();
    }
}
