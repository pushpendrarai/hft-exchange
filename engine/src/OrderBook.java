import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One instance per single-writer matching shard. All decisions depend only on
 * command order. Published results contain value snapshots, never live maps.
 */
final class OrderBook {
    static final int MAX_SYMBOLS = 4_096;
    static final int MAX_OPEN = 32_768;
    static final int MAX_PER_SYMBOL = 4_096;
    static final int MAX_FILLS = 64;
    static final int DEPTH = 20;

    private static final class Queue {
        final LinkedHashMap<String, Resting> fifo = new LinkedHashMap<>();
        long total;
    }

    private static final class Ladder {
        final TreeMap<Long, Queue> bids = new TreeMap<>(Comparator.reverseOrder());
        final TreeMap<Long, Queue> asks = new TreeMap<>();
        int count;

        TreeMap<Long, Queue> side(boolean buy) {
            return buy ? bids : asks;
        }
    }

    private final Map<String, Ladder> symbols = new HashMap<>();
    private final Map<String, Resting> active = new HashMap<>();

    Result apply(Command c) {
        String problem = Risk.validate(c);
        if (problem != null) return Event.reject(problem);
        if (active.containsKey(c.id())) return Event.reject("Command ID already in use");

        Ladder book = symbols.get(c.symbol());
        Resting original = null;
        if (!"NEW".equals(c.action())) {
            original = active.get(c.targetId());
            if (original == null || !original.symbol().equals(c.symbol())) {
                return Event.reject("Target order is not open for this symbol");
            }
            if ("CANCEL".equals(c.action())) {
                remove(book, original);
                return report(c.symbol(), book, "CANCELLED", "", 0,
                        List.of(), List.of(resize(original, 0)));
            }
            if (c.side() != null && !c.side().isEmpty() && !original.side().equals(c.side())) {
                return Event.reject("MODIFY cannot change the side");
            }
            // A same-price reduction retains time priority. All other amendments
            // enter the matching loop anew, with qty denoting the new open size.
            if (c.price() == original.price() && c.qty() <= original.qty()) {
                Resting reduced = resize(original, c.qty());
                replace(book, original, reduced);
                return report(c.symbol(), book, "OPEN", "", c.qty(), List.of(), List.of(reduced));
            }
        }

        String id = original == null ? c.id() : original.id();
        String side = original == null ? c.side() : original.side();
        String type = original == null ? c.type() : "LIMIT";
        boolean buy = "BUY".equals(side);
        boolean limit = "LIMIT".equals(type);
        boolean fok = "FOK".equals(type);
        boolean market = "MARKET".equals(type);
        if (book == null) book = new Ladder();
        TreeMap<Long, Queue> opposite = book.side(!buy);
        boolean crosses = !opposite.isEmpty() && (market || crosses(buy, opposite.firstKey(), c.price()));

        // A crossing LIMIT can only rest after removing at least one maker.
        // Check the limits before mutation so a rejected MODIFY keeps its order.
        if (original == null && limit && !crosses) {
            if (book.count >= MAX_PER_SYMBOL) return Event.reject("Symbol order limit reached");
            if (active.size() >= MAX_OPEN) return Event.reject("Shard order limit reached");
            if (book.count == 0 && symbols.size() >= MAX_SYMBOLS) {
                return Event.reject("Shard symbol limit reached");
            }
        }
        if (fok || (crosses && book.count > MAX_FILLS)) {
            Coverage coverage = coverage(opposite, buy, market, c.price(), c.qty());
            if (coverage == Coverage.EXCESS) return Event.reject("Too many fills in one command");
            if (fok && coverage != Coverage.FULL) {
                return report(c.symbol(), book, "CANCELLED", "Insufficient liquidity for FOK",
                        c.qty(), List.of(), List.of());
            }
        }
        if (original != null) remove(book, original);

        long left = c.qty();
        List<Trade> trades = new ArrayList<>(1);
        List<Resting> changes = new ArrayList<>(2);
        while (left > 0 && !opposite.isEmpty()) {
            var best = opposite.firstEntry();
            if (!market && !crosses(buy, best.getKey(), c.price())) break;
            Resting maker = best.getValue().fifo.firstEntry().getValue();
            long qty = Math.min(maker.qty(), left);
            left -= qty;
            trades.add(new Trade(maker.id(), id, maker.price(), qty));
            Resting updated = resize(maker, maker.qty() - qty);
            if (updated.qty() == 0) remove(book, maker);
            else replace(book, maker, updated);
            changes.add(updated);
        }
        if (limit && left > 0) {
            Resting order = new Resting(id, c.symbol(), side, c.price(), left);
            Queue queue = book.side(buy).computeIfAbsent(c.price(), price -> new Queue());
            queue.fifo.put(id, order);
            queue.total += left;
            book.count++;
            active.put(id, order);
            changes.add(order);
            symbols.putIfAbsent(c.symbol(), book);
        } else if (original != null) {
            // A repriced order may execute completely and disappear from depth.
            changes.add(new Resting(id, c.symbol(), side, c.price(), 0));
        }
        String status = left == 0 ? "FILLED" : !limit ? "CANCELLED"
                : left == c.qty() ? "OPEN" : "PARTIAL";
        String reason = "CANCELLED".equals(status) ? "Unfilled quantity cancelled" : "";
        return report(c.symbol(), book, status, reason, left, trades, changes);
    }

    private static boolean crosses(boolean buy, long makerPrice, long price) {
        return buy ? makerPrice <= price : makerPrice >= price;
    }

    private enum Coverage { FULL, SHORT, EXCESS }

    /** Use cached totals for whole price levels. Inspect individual makers only
     * at the boundary where a single command might exceed the fill budget. */
    private static Coverage coverage(TreeMap<Long, Queue> opposite, boolean buy, boolean market,
                                     long limit, long needed) {
        int makers = 0;
        for (var level : opposite.entrySet()) {
            if (!market && !crosses(buy, level.getKey(), limit)) break;
            Queue q = level.getValue();
            if (makers + q.fifo.size() <= MAX_FILLS) {
                if (q.total >= needed) return Coverage.FULL;
                needed -= q.total;
                makers += q.fifo.size();
            } else {
                for (Resting maker : q.fifo.values()) {
                    if (++makers > MAX_FILLS) return Coverage.EXCESS;
                    needed -= maker.qty();
                    if (needed <= 0) return Coverage.FULL;
                }
            }
        }
        return Coverage.SHORT;
    }

    private static Resting resize(Resting old, long qty) {
        return new Resting(old.id(), old.symbol(), old.side(), old.price(), qty);
    }

    private void replace(Ladder book, Resting old, Resting updated) {
        Queue q = book.side("BUY".equals(old.side())).get(old.price());
        q.total += updated.qty() - old.qty();
        q.fifo.put(old.id(), updated); // LinkedHashMap preserves insertion order on replacement.
        active.put(old.id(), updated);
    }

    private void remove(Ladder book, Resting old) {
        TreeMap<Long, Queue> side = book.side("BUY".equals(old.side()));
        Queue q = side.get(old.price());
        q.total -= old.qty();
        q.fifo.remove(old.id());
        if (q.fifo.isEmpty()) side.remove(old.price());
        active.remove(old.id());
        book.count--;
    }

    private Result report(String symbol, Ladder book, String status, String reason, long remaining,
                          List<Trade> trades, List<Resting> changes) {
        if (book.count == 0) symbols.remove(symbol);
        return new Result(status, reason, remaining, List.copyOf(trades),
                levels(book.bids), levels(book.asks), List.copyOf(changes));
    }

    private static List<Level> levels(TreeMap<Long, Queue> side) {
        if (side.isEmpty()) return List.of();
        List<Level> levels = new ArrayList<>(Math.min(DEPTH, side.size()));
        for (var level : side.entrySet()) {
            levels.add(new Level(level.getKey(), level.getValue().total));
            if (levels.size() == DEPTH) break;
        }
        return List.copyOf(levels);
    }
}
