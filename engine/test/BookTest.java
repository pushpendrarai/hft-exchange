import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;

/** Standalone Java 21 tests. Assertions are always enabled, even without -ea. */
public final class BookTest {
    private static int passed;

    public static void main(String[] args) {
        test("Risk and input bounds", BookTest::riskBounds);
        test("Price priority, FIFO, maker price and depth", BookTest::priority);
        test("IOC, MARKET and LIMIT remainders", BookTest::remainders);
        test("FOK atomicity in both directions", BookTest::allOrNone);
        test("Cancel, duplicate and symbol isolation", BookTest::cancel);
        test("Modify priority and repricing", BookTest::modify);
        test("Fill cap and mutation-free rollback", BookTest::fillLimit);
        test("Top 20 levels, shard and symbol bounds", BookTest::bookLimits);
        test("Seeded command replay and OMS consistency", BookTest::replay);
        System.out.println("BookTest: " + passed + " passed, 0 failed");
    }

    private static void test(String name, Runnable test) {
        test.run();
        passed++;
        System.out.println("PASS " + name);
    }

    private static void eq(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    private static Command order(String id, String side, String type, long price, long qty) {
        return new Command(id, "NEW", null, "TEST", side, type, price, qty);
    }

    private static Command amend(String id, String target, long price, long qty) {
        return new Command(id, "MODIFY", target, "TEST", null, null, price, qty);
    }

    private static Command cancel(String id, String target) {
        return new Command(id, "CANCEL", target, "TEST", null, null, 0, 0);
    }

    private static void riskBounds() {
        eq(null, Risk.validate(order("a", "BUY", "LIMIT", 1, 1)));
        eq(null, Risk.validate(order("z".repeat(64), "SELL", "FOK", 100_000_000, 100_000)));
        eq(null, Risk.validate(order("a-b_1", "BUY", "MARKET", 0, 1)));
        eq(null, Risk.validate(cancel("c", "a")));
        eq(null, Risk.validate(amend("d", "a", 2, 1)));
        eq(true, Risk.validSymbol("ABC1234567890123"));
        eq(false, Risk.validSymbol("ABC12345678901234"));
        eq(false, Risk.validSymbol("aBc"));
        eq(false, Risk.validSymbol("A\n"));
        eq(false, Risk.validSymbol("ABC\u0661"));
        eq(false, Risk.validSymbol(null));
        eq(false, Risk.validId("a/b"));
        eq(false, Risk.validId("a".repeat(65)));
        eq(false, Risk.validId(""));
        var book = new OrderBook();
        for (Command bad : List.of(
                order("q", "BUY", "LIMIT", 0, 1),
                order("q", "BUY", "LIMIT", 1, 0),
                order("q", "BUY", "IOC", 1, 100_001),
                order("q", "BUY", "FOK", 100_000_001, 1),
                order("q", "SELL", "MARKET", -1, 1),
                order("q", "SELL", "MARKET", 1, Long.MIN_VALUE),
                order("q", "SELL", "LIMIT", Long.MAX_VALUE, 1),
                order("q", null, "LIMIT", 1, 1),
                order("q", "SELL", null, 1, 1),
                order("q", "BID", "LIMIT", 1, 1),
                order("q", "BUY", "STOP", 1, 1),
                cancel("a", "a"), cancel("b", null), amend("b", "a", 0, 2),
                new Command("a", "NEW", "b", "TEST", "BUY", "LIMIT", 1, 1),
                new Command("a", null, null, "TEST", "BUY", "LIMIT", 1, 1))) {
            Result result = book.apply(bad);
            eq("REJECTED", result.status());
            eq(List.of(), result.changes());
            eq(List.of(), result.trades());
        }
    }

    private static void priority() {
        var book = new OrderBook();
        book.apply(order("a", "SELL", "LIMIT", 101, 5));
        book.apply(order("b", "SELL", "LIMIT", 100, 2));
        Result before = book.apply(order("c", "SELL", "LIMIT", 100, 3));
        eq(List.of(new Level(100, 5), new Level(101, 5)), before.asks());
        Result first = book.apply(order("d", "BUY", "LIMIT", 102, 4));
        eq("FILLED", first.status());
        eq(List.of(new Trade("b", "d", 100, 2), new Trade("c", "d", 100, 2)), first.trades());
        eq(List.of(new Resting("b", "TEST", "SELL", 100, 0),
                new Resting("c", "TEST", "SELL", 100, 1)), first.changes());
        eq(List.of(new Level(100, 1), new Level(101, 5)), first.asks());
        Result second = book.apply(order("e", "BUY", "LIMIT", 103, 6));
        eq(List.of(new Trade("c", "e", 100, 1), new Trade("a", "e", 101, 5)), second.trades());
        eq(List.of(), second.asks());
        eq(List.of(new Level(100, 5), new Level(101, 5)), before.asks());
    }

    private static void remainders() {
        var book = new OrderBook();
        book.apply(order("a", "BUY", "LIMIT", 99, 2));
        book.apply(order("b", "BUY", "LIMIT", 101, 4));
        Result ioc = book.apply(order("c", "SELL", "IOC", 100, 6));
        eq("CANCELLED", ioc.status());
        eq(2L, ioc.remaining());
        eq(List.of(new Trade("b", "c", 101, 4)), ioc.trades());
        eq(List.of(new Level(99, 2)), ioc.bids());
        eq(List.of(), ioc.asks());
        Result market = book.apply(order("d", "SELL", "MARKET", 0, 3));
        eq("CANCELLED", market.status());
        eq(1L, market.remaining());
        eq(List.of(), market.bids());
        eq(List.of(), market.asks());
        book.apply(order("e", "SELL", "LIMIT", 104, 2));
        Result partial = book.apply(order("f", "BUY", "LIMIT", 105, 5));
        eq("PARTIAL", partial.status());
        eq(3L, partial.remaining());
        eq(List.of(new Level(105, 3)), partial.bids());
        eq("FILLED", book.apply(order("g", "SELL", "MARKET", 0, 3)).status());
    }

    private static void allOrNone() {
        for (boolean buy : List.of(true, false)) {
            var book = new OrderBook();
            String maker = buy ? "SELL" : "BUY";
            String taker = buy ? "BUY" : "SELL";
            int outer = buy ? 101 : 99;
            book.apply(order("a", maker, "LIMIT", 100, 2));
            Result before = book.apply(order("b", maker, "LIMIT", outer, 4));
            Result failed = book.apply(order("c", taker, "FOK", 100, 3));
            eq("CANCELLED", failed.status());
            eq(3L, failed.remaining());
            eq(List.of(), failed.trades());
            eq(List.of(), failed.changes());
            eq(before.asks(), failed.asks());
            eq(before.bids(), failed.bids());
            Result filled = book.apply(order("d", taker, "FOK", outer, 6));
            eq("FILLED", filled.status());
            eq(List.of(new Trade("a", "d", 100, 2), new Trade("b", "d", outer, 4)), filled.trades());
        }
    }

    private static void cancel() {
        var book = new OrderBook();
        book.apply(order("a", "BUY", "LIMIT", 90, 6));
        eq("REJECTED", book.apply(order("a", "SELL", "LIMIT", 90, 1)).status());
        eq("REJECTED", book.apply(new Command("c", "CANCEL", "a", "OTHER", null, null, 0, 0)).status());
        Result isolated = book.apply(new Command("d", "NEW", null, "OTHER", "SELL", "LIMIT", 90, 6));
        eq("OPEN", isolated.status());
        eq(List.of(), isolated.bids());
        Result cancelled = book.apply(cancel("e", "a"));
        eq("CANCELLED", cancelled.status());
        eq(0L, cancelled.remaining());
        eq(List.of(new Resting("a", "TEST", "BUY", 90, 0)), cancelled.changes());
        eq(List.of(), cancelled.bids());
        eq("REJECTED", book.apply(cancel("f", "a")).status());
    }

    private static void modify() {
        var book = new OrderBook();
        book.apply(order("a", "BUY", "LIMIT", 100, 5));
        book.apply(order("b", "BUY", "LIMIT", 100, 7));
        Result reduced = book.apply(amend("c", "a", 100, 4));
        eq(List.of(new Level(100, 11)), reduced.bids());
        eq("a", book.apply(order("d", "SELL", "MARKET", 0, 3)).trades().getFirst().makerId());
        Result increased = book.apply(amend("e", "a", 100, 6));
        eq(List.of(new Level(100, 13)), increased.bids());
        eq("b", book.apply(order("f", "SELL", "LIMIT", 100, 7)).trades().getFirst().makerId());
        eq("REJECTED", book.apply(new Command("g", "MODIFY", "a", "TEST", "SELL", "LIMIT", 100, 3)).status());
        book.apply(order("h", "SELL", "LIMIT", 101, 9));
        Result repriced = book.apply(amend("i", "a", 102, 6));
        eq("FILLED", repriced.status());
        eq(List.of(new Trade("h", "a", 101, 6)), repriced.trades());
        eq(List.of(new Resting("h", "TEST", "SELL", 101, 3),
                new Resting("a", "TEST", "BUY", 102, 0)), repriced.changes());
        eq(List.of(), repriced.bids());
        eq("REJECTED", book.apply(cancel("j", "a")).status());
    }

    private static void fillLimit() {
        var book = new OrderBook();
        book.apply(order("x", "BUY", "LIMIT", 99, 2));
        for (int i = 0; i <= OrderBook.MAX_FILLS; i++) {
            book.apply(order("m" + i, "SELL", "LIMIT", i < 5 ? 100 : 101, 1));
        }
        int max = OrderBook.MAX_FILLS;
        for (Command c : List.of(order("t", "BUY", "MARKET", 0, max + 1),
                order("u", "BUY", "FOK", 101, max + 1), amend("v", "x", 101, max + 1))) {
            Result failure = book.apply(c);
            eq("REJECTED", failure.status());
            eq(List.of(), failure.trades());
            eq(List.of(), failure.changes());
        }
        Result exact = book.apply(order("w", "BUY", "FOK", 101, max));
        eq("FILLED", exact.status());
        eq(max, exact.trades().size());
        eq(List.of(new Level(99, 2)), exact.bids());
        eq(List.of(new Level(101, 1)), exact.asks());
        eq("m0", exact.trades().getFirst().makerId());
    }

    private static void bookLimits() {
        var book = new OrderBook();
        for (int i = 1; i <= 25; i++) book.apply(order("a" + i, "SELL", "LIMIT", 100 + i, 1));
        Result depth = book.apply(order("b", "BUY", "LIMIT", 100, 5));
        eq(OrderBook.DEPTH, depth.asks().size());
        eq(101L, depth.asks().getFirst().price());
        eq(120L, depth.asks().getLast().price());

        book = new OrderBook();
        for (int i = 0; i < OrderBook.MAX_OPEN; i++) {
            String symbol = "S" + i / OrderBook.MAX_PER_SYMBOL;
            eq("OPEN", book.apply(new Command("o" + i, "NEW", null, symbol, "BUY", "LIMIT", 3, 1)).status());
        }
        eq("REJECTED", book.apply(order("z", "BUY", "LIMIT", 4, 1)).status());
        eq("REJECTED", book.apply(new Command("x", "NEW", null, "S0", "BUY", "LIMIT", 4, 1)).status());
        eq("FILLED", book.apply(new Command("y", "NEW", null, "S0", "SELL", "LIMIT", 3, 1)).status());
        eq("OPEN", book.apply(order("zz", "BUY", "LIMIT", 4, 1)).status());

        book = new OrderBook();
        for (int i = 0; i < OrderBook.MAX_SYMBOLS; i++) {
            eq("OPEN", book.apply(new Command("m" + i, "NEW", null, "T" + i, "BUY", "LIMIT", 5, 2)).status());
        }
        eq("REJECTED", book.apply(order("x", "BUY", "LIMIT", 1, 1)).status());
        book.apply(new Command("evict", "CANCEL", "m0", "T0", null, null, 0, 0));
        eq("OPEN", book.apply(order("y", "BUY", "LIMIT", 1, 1)).status());
    }

    private static void replay() {
        var random = new Random(42);
        var original = new OrderBook();
        var recovered = new OrderBook();
        var open = new HashMap<String, Resting>();
        var commands = new ArrayList<Command>();
        var results = new ArrayList<Result>();
        String[] types = {"LIMIT", "LIMIT", "LIMIT", "IOC", "FOK", "MARKET"};
        for (int i = 0; i < 2_000; i++) {
            String id = "r" + i;
            long price = 90 + random.nextInt(21);
            long qty = 1 + random.nextInt(10);
            Command c;
            if (!open.isEmpty() && random.nextInt(5) == 0) {
                String target = open.keySet().iterator().next();
                c = random.nextBoolean() ? cancel(id, target) : amend(id, target, price, qty);
            } else {
                c = order(id, random.nextBoolean() ? "BUY" : "SELL",
                        types[random.nextInt(types.length)], price, qty);
            }
            Result r = original.apply(c);
            eq(false, r.status().equals("REJECTED"));
            eq(c.qty(), r.remaining() + r.trades().stream().mapToLong(Trade::qty).sum());
            for (Trade t : r.trades()) {
                Resting maker = open.get(t.makerId());
                eq(maker.price(), t.price());
                eq(true, t.qty() > 0 && t.qty() <= maker.qty());
            }
            for (Resting change : r.changes()) {
                if (change.qty() == 0) eq(true, open.remove(change.id()) != null);
                else open.put(change.id(), change);
            }
            eq(aggregate(open, "BUY"), r.bids());
            eq(aggregate(open, "SELL"), r.asks());
            if (!r.bids().isEmpty() && !r.asks().isEmpty()) {
                eq(true, r.bids().getFirst().price() < r.asks().getFirst().price());
            }
            commands.add(c);
            results.add(r);
        }
        for (int i = 0; i < commands.size(); i++) eq(results.get(i), recovered.apply(commands.get(i)));
    }

    private static List<Level> aggregate(Map<String, Resting> open, String side) {
        Comparator<Long> order = "BUY".equals(side) ? Comparator.reverseOrder() : Comparator.naturalOrder();
        var levels = new TreeMap<Long, Long>(order);
        for (Resting o : open.values()) {
            if (side.equals(o.side())) levels.merge(o.price(), o.qty(), Long::sum);
        }
        return levels.entrySet().stream().limit(20).map(e -> new Level(e.getKey(), e.getValue())).toList();
    }
}
