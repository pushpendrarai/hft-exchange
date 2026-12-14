import java.nio.file.Path;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.RollCycles;
import net.openhft.chronicle.wire.DocumentContext;

/** One journal per output stage. An appender and each reader are thread-confined. */
final class Journal implements AutoCloseable {
    private final ChronicleQueue queue;
    private final String role;
    private ExcerptAppender appender;

    Journal(Path dataDir, String role) {
        this.role = role;
        this.queue = ChronicleQueue.singleBuilder(dataDir.resolve(role))
                .rollCycle(RollCycles.FAST_DAILY)
                .blockSize(4L << 20)
                .doubleBuffer(false)
                .build();
    }

    /** Duration ends at acquisition of the CQ output slot. Serialization and
     * transport show up in the next hop's elapsed time, not as CPU service time. */
    long append(Event event, long stageStartNs) {
        if (appender == null) appender = queue.createAppender();
        long index;
        try (DocumentContext dc = appender.writingDocument()) {
            try {
                index = dc.index();
                long now = System.nanoTime();
                long duration = Math.max(0, now - stageStartNs);
                // Windows monotonic time is machine-wide but resets on reboot.
                long minimum = event.steps.isEmpty() ? 0 : event.steps.getLast().elapsedNs();
                long elapsed = Math.max(minimum + duration, now - event.startedNs);
                event.steps.add(new Step(role, Long.toString(index), duration, elapsed,
                        System.currentTimeMillis()));
                dc.wire().write("event").text(Event.JSON.toJson(event));
            } catch (Throwable failure) {
                dc.rollbackOnClose();
                throw failure;
            }
        }
        if (appender.lastIndexAppended() != index) throw new IllegalStateException("CQ index mismatch");
        return index;
    }

    Reader reader() {
        return new Reader(queue.createTailer().toStart(), role);
    }

    @Override public void close() {
        queue.close();
    }

    static final class Reader implements AutoCloseable {
        private final ExcerptTailer tailer;
        private final String role;
        private Reader(ExcerptTailer tailer, String role) {
            this.tailer = tailer;
            this.role = role;
        }

        Event poll() {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) return null;
                Event event = Event.JSON.fromJson(dc.wire().read("event").text(), Event.class);
                Step last = event.steps.getLast();
                if (!role.equals(last.stage()) || dc.index() != Long.parseLong(last.index()))
                    throw new IllegalStateException("Unexpected journal identity in " + role + " at " + dc.index());
                return event;
            }
        }

        @Override public void close() {
            tailer.close();
        }
    }
}
