import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.locks.LockSupport;

/** One isolated JVM per role. The output journal itself is the checkpoint:
 * a committed record always identifies its input, even if the JVM exits
 * between committing a record and advancing the source tailer. */
public final class Worker {
    private static final Map<String, String> INPUT = Map.of(
            "risk", "gateway", "sequencer", "risk", "matching", "sequencer", "oms", "matching");
    private final Path dir;
    private final String role;
    private final Map<String, Resting> active = new HashMap<>();
    private long received;
    private long processed;

    private Worker(Path dir, String role) {
        this.dir = dir;
        this.role = role;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !INPUT.containsKey(args[0]))
            throw new IllegalArgumentException("Worker <risk|sequencer|matching|oms> <dataDir>");
        Path dir = Files.createDirectories(Path.of(args[1]));
        String role = args[0];
        // A second writer could duplicate the output suffix or mutate two separate books.
        try (var channel = FileChannel.open(dir.resolve(role + ".lock"),
                     StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var writer = channel.tryLock()) {
            if (writer == null) throw new IllegalStateException(role + " already running");
            new Worker(dir, role).run();
        }
    }

    private void run() throws IOException {
        Path stop = dir.resolve("stop");
        try (Journal source = new Journal(dir, INPUT.get(role));
             Journal.Reader in = source.reader();
             Journal output = new Journal(dir, role);
             Journal.Reader replay = output.reader();
             ShardRings rings = role.equals("matching") ? new ShardRings() : null) {
            var fifo = new ArrayDeque<ShardRings.Job>(ShardRings.MAX_PENDING);
            ShardRings.Job blocked = null;
            // Keep exactly one committed event ahead. Never tail our own new output.
            Event prior = replay.poll();
            long recovered = 0;
            long nextCheck = System.nanoTime(), nextBeat = nextCheck, spinUntil = nextCheck;
            while (!Thread.currentThread().isInterrupted()) {
                long now = System.nanoTime();
                if (now - nextCheck >= 0) {
                    if (Files.exists(stop)) break;
                    nextCheck = now + 100_000_000L;
                    if (now - nextBeat >= 0) {
                        heartbeat(rings, prior != null || recovered > processed);
                        nextBeat = now + 1_000_000_000L;
                    }
                }
                boolean progress = false;
                while (!fifo.isEmpty() && fifo.getFirst().complete) {
                    ShardRings.Job done = fifo.removeFirst();
                    if (done.failure != null) throw new IllegalStateException("Matching failed", done.failure);
                    commit(output, done.event, done.committed, done.startedNs);
                    progress = true;
                }
                if (blocked == null && fifo.size() < ShardRings.MAX_PENDING) {
                    Event event = in.poll();
                    if (event != null) {
                        long start = System.nanoTime();
                        received++;
                        Event previous = prior;
                        if (previous != null) {
                            recovered++;
                            prior = replay.poll();
                        }
                        if (rings == null) {
                            process(event);
                            commit(output, event, previous, start);
                        } else {
                            if (event.sequence != received || event.shard != ShardRings.route(event.command))
                                throw new IllegalStateException("Out of order or misrouted event " + received);
                            blocked = new ShardRings.Job(event, previous);
                        }
                        progress = true;
                    } else if (prior != null) {
                        throw new IllegalStateException(role + " has durable output without its input");
                    }
                }
                // A full ring stalls the source tailer. No record is dropped or rerouted.
                if (blocked != null && rings.offer(blocked)) {
                    fifo.addLast(blocked);
                    blocked = null;
                    progress = true;
                }
                if (progress) spinUntil = System.nanoTime() + 50_000L;
                else if (now - spinUntil < 0) Thread.onSpinWait();
                else LockSupport.parkNanos(250_000L);
            }
        }
    }

    private void process(Event event) {
        switch (role) {
            case "risk" -> {
                String reason = Risk.validate(event.command);
                if (reason != null) event.result = Event.reject(reason);
            }
            case "sequencer" -> {
                event.sequence = received;
                event.shard = ShardRings.route(event.command);
            }
            case "oms" -> {
                if (event.sequence != received || event.result == null)
                    throw new IllegalStateException("Missing matching outcome " + received);
                for (Resting delta : event.result.changes()) {
                    if (delta.qty() > 0) active.put(delta.id(), delta);
                    else if (delta.qty() < 0 || active.remove(delta.id()) == null)
                        throw new IllegalStateException("Invalid order lifecycle at " + received);
                }
            }
            default -> throw new AssertionError(role);
        }
    }

    private void commit(Journal output, Event event, Event prior, long start) {
        if (prior == null) {
            output.append(event, start);
        } else {
            // Replay validates causal identity and the deterministic business result.
            // Historical timings came from the original run and are never rewritten.
            if (!event.command.equals(prior.command) || event.sequence != prior.sequence
                    || event.shard != prior.shard || !Objects.equals(event.result, prior.result)
                    || prior.steps.size() != event.steps.size() + 1
                    || !prior.steps.subList(0, event.steps.size()).equals(event.steps))
                throw new IllegalStateException("Journal replay diverged in " + role + " at " + (processed + 1));
        }
        processed++;
    }

    private record Heartbeat(String stage, long pid, long at, long processed,
                             boolean recovering, int openOrders, List<ShardRings.Metrics> rings) {}

    private void heartbeat(ShardRings rings, boolean recovering) throws IOException {
        var sample = new Heartbeat(role, ProcessHandle.current().pid(), System.currentTimeMillis(),
                processed, recovering, active.size(), rings == null ? List.of() : rings.metrics());
        Path tmp = dir.resolve(role + ".json.tmp");
        Files.writeString(tmp, Event.JSON.toJson(sample));
        try {
            Files.move(tmp, dir.resolve(role + ".json"), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AccessDeniedException transientRead) {
            // Windows may hold a previous snapshot open. Try again at the next heartbeat.
        }
    }
}
