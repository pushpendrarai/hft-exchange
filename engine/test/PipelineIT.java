import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Standalone, real process/IPC test. From engine/ after build.ps1:
 *   $cp = Get-Content -Raw classpath.txt
 *   javac -cp $cp -d out test/PipelineIT.java
 *   java '@jvm.args' -cp $cp PipelineIT
 */
public final class PipelineIT {
    private static final List<String> STAGES = List.of("gateway", "risk", "sequencer", "matching", "oms");
    private final List<Process> workers = new ArrayList<>();
    private final Path dir;
    private final long[] indices = new long[STAGES.size()];
    private int received;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("hft-pipeline-");
        System.out.println("Test journals " + dir);
        new PipelineIT(dir).run();
    }

    private PipelineIT(Path dir) { this.dir = dir; }

    private void start() throws Exception {
        Files.deleteIfExists(dir.resolve("stop"));
        for (String role : STAGES.subList(1, STAGES.size())) {
            var builder = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                    "@jvm.args", "-cp", System.getProperty("java.class.path"),
                    "Worker", role, dir.toString());
            workers.add(builder.inheritIO().start());
        }
        System.out.println("Worker PIDs " + workers.stream().map(Process::pid).toList());
    }

    private void stop() throws Exception {
        Files.writeString(dir.resolve("stop"), "stop");
        for (var worker : workers) {
            if (!worker.waitFor(15, TimeUnit.SECONDS) || worker.exitValue() != 0)
                throw new AssertionError("Worker failed: " + worker.pid());
        }
        workers.clear();
    }

    private void run() throws Exception {
        try (Journal input = new Journal(dir, "gateway"); Journal output = new Journal(dir, "oms");
             Journal.Reader results = output.reader()) {
            start();
            // A maker on each shard, followed by enough records to cross ring boundaries.
            for (int i = 0; i < 1200; i++) {
                emit(input, "m" + i, "A" + i % 4, "SELL", 1);
            }
            emit(input, "invalid", "A0", "BUY", 0);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
            for (int i = 0; i < 1200; i++) {
                Event e = next(results, deadline);
                if (!e.command.id().equals("m" + i) || !e.result.status().equals("OPEN"))
                    throw new AssertionError("Maker " + i);
            }
            if (!next(results, deadline).result.status().equals("REJECTED"))
                throw new AssertionError("Risk validation");
            stop();
            // Simulate an unconsumed durable suffix. Recovery must neither duplicate
            // old outputs nor lose the original price/time queues.
            emit(input, "take", "A1", "BUY", 2);
            start();
            Event trade = next(results, System.nanoTime() + TimeUnit.SECONDS.toNanos(120));
            if (!trade.result.trades().equals(List.of(
                    new Trade("m1", "take", 101, 1), new Trade("m5", "take", 101, 1))))
                throw new AssertionError("Restored FIFO " + trade.result);
            stop();
            if (results.poll() != null) throw new AssertionError("Duplicate output");
            System.out.println("PASS " + received + " commands, ordered across 4 shards, recovered FIFO and CQ indexes");
        } finally {
            for (var worker : workers) if (worker.isAlive()) worker.destroyForcibly();
        }
    }

    private void emit(Journal input, String id, String symbol, String side, long qty) {
        Event event = new Event(new Command(id, "NEW", null, symbol, side, "LIMIT", 101, qty));
        input.append(event, event.startedNs);
    }

    private Event next(Journal.Reader results, long deadline) throws Exception {
        Event event;
        while ((event = results.poll()) == null) {
            if (workers.stream().anyMatch(p -> !p.isAlive()) || System.nanoTime() > deadline)
                throw new AssertionError("Stopped after " + received);
            Thread.sleep(1);
        }
        if (++received != event.sequence || event.shard != Math.floorMod(event.command.symbol().hashCode(), 4)
                || event.steps.size() != STAGES.size()) throw new AssertionError("Sequencing " + received);
        long elapsed = 0;
        for (int i = 0; i < STAGES.size(); i++) {
            Step step = event.steps.get(i);
            long index = Long.parseLong(step.index());
            if (!STAGES.get(i).equals(step.stage()) || indices[i] >= index
                    || step.durationNs() < 0 || step.elapsedNs() < elapsed + step.durationNs())
                throw new AssertionError("Step " + step);
            indices[i] = index;
            elapsed = step.elapsedNs();
        }
        return event;
    }
}
