"""Windows paper exchange integration checks. See qa/README.md for phase ordering."""

import argparse
import concurrent.futures
import http.client
import json
import math
import socket
import sys
import threading
import time
import uuid
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path


STAGES = ["gateway", "risk", "sequencer", "matching", "oms", "telemetry"]
HOST = "127.0.0.1"


def check(condition, detail):
    # Keep checks enabled under python -O too.
    if not condition:
        raise AssertionError(detail)


def wait_for(probe, description, timeout=12):
    end = time.monotonic() + timeout
    last = None
    while time.monotonic() < end:
        try:
            value = probe()
            if value:
                return value
        except (OSError, http.client.HTTPException) as exc:
            last = exc
        time.sleep(0.06)
    raise TimeoutError(f"{description} after {timeout}s" + (f" ({last})" if last else ""))


def command(symbol, side="BUY", qty=1, price=100, kind="LIMIT", action="NEW", target=""):
    return dict(id=str(uuid.uuid4()), action=action, targetId=target, symbol=symbol,
                side=side, type=kind, price=price, qty=qty)


def expected_shard(symbol):
    # Java Math.floorMod(String.hashCode(), 4) for the accepted ASCII symbols.
    value = 0
    for char in symbol:
        value = (31 * value + ord(char)) % 4
    return value


def verify_trace(event):
    steps = event["steps"]
    check([step["stage"] for step in steps] == STAGES, f"Unexpected event path {steps}")
    check(event["sequence"] > 0, "Missing sequencer assignment")
    check(event["shard"] == expected_shard(event["command"]["symbol"]), "Incorrect symbol shard")
    prev = 0
    for step in steps:
        check(0 <= step["durationNs"] <= step["elapsedNs"], f"Invalid duration {step}")
        check(step["elapsedNs"] >= prev and step["timestamp"] > 0, f"Invalid cumulative time {step}")
        prev = step["elapsedNs"]
        index = step["index"]
        check(isinstance(index, str) and index.isdecimal() and int(index) > 0,
              f"Queue index must be a lossless decimal string {step}")
    check(prev > 0, "Final latency was zero")


def verify_fills(event, expected):
    trades = event["result"]["trades"]
    check([(t["makerId"], t["price"], t["qty"]) for t in trades] == expected,
          f"Expected {expected}, got {trades}")
    check(all(t["takerId"] == event["command"]["id"] for t in trades), "Wrong taker ID")


def open_orders(state):
    rows = [row for row in state["open"] if row["symbol"] == state["symbol"]]
    result = {row["id"]: (row["side"], row["price"], row["qty"]) for row in rows}
    check(len(rows) == len(result), "Duplicate open order rows")
    return result


def quantiles(values):
    samples = sorted(values)
    return {f"p{q}": samples[math.ceil(len(samples) * q / 100) - 1] for q in (50, 95, 99, 100)}


def save(path, value):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")
    tmp.replace(path)


class Stream:
    """Read SSE in a browser-like client. Closing the underlying socket simulates a tab drop."""

    def __init__(self, port):
        self.conn = http.client.HTTPConnection(HOST, port, timeout=20)
        self.events = defaultdict(list)
        self.error = None
        self.thread = threading.Thread(target=self.read, daemon=True)

    def __enter__(self):
        self.conn.request("GET", "/api/events", headers={"Accept": "text/event-stream"})
        self.sock = self.conn.sock
        self.response = self.conn.getresponse()
        check(self.response.status == 200 and
              self.response.getheader("Content-Type", "").startswith("text/event-stream"),
              f"Invalid SSE response {self.response.status}")
        self.thread.start()
        return self

    def read(self):
        try:
            lines = []
            while True:
                line = self.response.readline(1_048_576)
                if not line:
                    raise EOFError("SSE socket closed before final event")
                if line.startswith(b"data:"):
                    lines.append(line[5:].strip())
                elif not line.strip() and lines:
                    event = json.loads(b"\n".join(lines))
                    lines.clear()
                    if "command" in event:
                        self.events[event["command"]["id"]].append(event)
        except Exception as exc:
            self.error = exc

    def timeline(self, order_id):
        def probe():
            events = self.events[order_id].copy()
            if events and events[-1]["steps"][-1]["stage"] == "telemetry":
                return events
            if self.error:
                raise RuntimeError(str(self.error))
        events = wait_for(probe, "SSE delivery timed out")
        paths = [[s["stage"] for s in e["steps"]] for e in events]
        check(paths == [STAGES[:n] for n in range(1, 7)], f"Missing/duplicate SSE stages {paths}")
        verify_trace(events[-1])
        return paths

    def __exit__(self, *_):
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.thread.join(timeout=2)
        self.conn.close()


class Suite:
    def __init__(self, args):
        self.port = args.port
        self.phase = args.phase
        self.root = args.results
        self.root.mkdir(parents=True, exist_ok=True)
        self.checkpoint = self.root / "checkpoint.json"
        self.prefix = "QA" + uuid.uuid4().hex[:9].upper()
        self.results = []
        self.metrics = {}

    def request(self, path, body=None, expected=200):
        conn = http.client.HTTPConnection(HOST, self.port, timeout=8)
        try:
            if body is None:
                conn.request("GET", path)
            else:
                payload = body if isinstance(body, bytes) else json.dumps(body).encode()
                conn.request("POST", path, payload, {"Content-Type": "application/json"})
            response = conn.getresponse()
            raw = response.read()
            check(response.status == expected,
                  f"{path} expected HTTP {expected}, got {response.status}, {raw[:200]!r}")
            return json.loads(raw)
        finally:
            conn.close()

    def state(self, symbol):
        snapshot = self.request("/api/state?symbol=" + symbol)
        check(snapshot["symbol"] == symbol, "State symbol mismatch")
        return snapshot

    def submit(self, cmd):
        answer = self.request("/api/orders", cmd, 202)
        check(answer["id"] == cmd["id"], "Gateway changed the client ID")

    def completed(self, symbol, ids):
        def probe():
            records = [e for e in self.state(symbol)["history"]
                       if e["command"]["id"] in ids and e["steps"][-1]["stage"] == "telemetry"]
            by_id = {e["command"]["id"]: e for e in records}
            check(len(records) == len(by_id), "Duplicate completion in history")
            if set(by_id) == ids:
                return by_id
        return wait_for(probe, f"Missing completions for {symbol}")

    def order(self, cmd, status, remaining):
        self.submit(cmd)
        event = self.completed(cmd["symbol"], {cmd["id"]})[cmd["id"]]
        result = event["result"]
        check((result["status"], result["remaining"]) == (status, remaining),
              f"Expected {status}/{remaining}, got {result}")
        return event

    def service_pids(self):
        def probe():
            state = self.state(self.prefix)
            if state["online"] and all(row["online"] for row in state["services"]):
                return state["services"]
        services = wait_for(probe, "Six-JVM cluster did not become healthy", 30)
        pids = {row["stage"]: row["pid"] for row in services}
        check(len(services) == 6 and set(pids) == set(STAGES), f"Missing or extra JVM {pids}")
        check(len(set(pids.values())) == 6 and min(pids.values()) > 0, f"Shared or invalid PID {pids}")
        self.metrics["pids"] = pids
        return pids

    def live_disconnect(self):
        symbol = self.prefix + "S"
        with Stream(self.port) as live:
            first = command(symbol)
            self.submit(first)
            live.timeline(first["id"])
        missed = command(symbol)
        self.order(missed, "OPEN", 1)
        with Stream(self.port) as reconnected:
            last = command(symbol)
            self.submit(last)
            reconnected.timeline(last["id"])
            self.completed(symbol, {first["id"], missed["id"], last["id"]})
        check(len(open_orders(self.state(symbol))) == 3, "Disconnect lost or duplicated a command")

    def risk_and_protocol(self):
        symbol = self.prefix + "R"
        self.request("/api/orders", b'{"id":', 400)
        for bad in [command(symbol, qty=0), command(symbol, qty=100001), command(symbol, price=0)]:
            event = self.order(bad, "REJECTED", 0)
            verify_trace(event)
            check(event["result"]["reason"], "No rejection reason")
            verify_fills(event, [])
        check(not open_orders(self.state(symbol)), "A rejected order entered the book")

    def fifo_and_maker_price(self):
        symbol = self.prefix + "F"
        a, b, best = [command(symbol, "SELL", q, p) for q, p in [(3, 101), (4, 101), (1, 99)]]
        for c in [a, b, best]:
            self.order(c, "OPEN", c["qty"])
        event = self.order(command(symbol, qty=6, price=105), "FILLED", 0)
        verify_fills(event, [(best["id"], 99, 1), (a["id"], 101, 3), (b["id"], 101, 2)])
        check(open_orders(self.state(symbol)) == {b["id"]: ("SELL", 101, 2)}, "Wrong residual order")

    def immediate_and_atomic_orders(self):
        symbol = self.prefix + "I"
        maker = command(symbol, "SELL", 3, 100)
        self.order(maker, "OPEN", 3)
        failed = self.order(command(symbol, qty=4, kind="FOK"), "CANCELLED", 4)
        verify_fills(failed, [])
        check(self.state(symbol)["asks"] == [{"price": 100, "qty": 3}], "Failed FOK changed depth")
        filled = self.order(command(symbol, qty=2, kind="FOK"), "FILLED", 0)
        verify_fills(filled, [(maker["id"], 100, 2)])
        partial = self.order(command(symbol, qty=3, kind="IOC"), "CANCELLED", 2)
        verify_fills(partial, [(maker["id"], 100, 1)])
        verify_fills(self.order(command(symbol, price=1, kind="MARKET"), "CANCELLED", 1), [])
        check(not open_orders(self.state(symbol)), "Immediate remainder rested")

    def replace_cancel_duplicate(self):
        symbol = self.prefix + "M"
        a, b = command(symbol, qty=2), command(symbol, qty=2)
        for c in [a, b]:
            self.order(c, "OPEN", 2)
        self.request("/api/orders", dict(a, qty=7), 409)
        self.order(command(symbol, qty=4, action="MODIFY", target=a["id"]), "OPEN", 4)
        fill = self.order(command(symbol, "SELL", 2), "FILLED", 0)
        verify_fills(fill, [(b["id"], 100, 2)])
        self.order(command(symbol, action="CANCEL", target=a["id"]), "CANCELLED", 0)
        self.order(command(symbol, action="CANCEL", target=a["id"]), "REJECTED", 0)
        check(not open_orders(self.state(symbol)), "Cancelled order still open")

    def concurrent_burst(self):
        symbols = [self.prefix + str(n) for n in range(4)]
        cmds = [command(symbol, qty=n + 1) for n in range(6) for symbol in symbols]

        def post(c):
            start = time.perf_counter_ns()
            self.submit(c)
            return time.perf_counter_ns() - start

        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
            start = time.perf_counter_ns()
            ack_times = list(pool.map(post, cmds))
            events = []
            for symbol in symbols:
                ids = {c["id"] for c in cmds if c["symbol"] == symbol}
                events.extend(self.completed(symbol, ids).values())
            elapsed = time.perf_counter_ns() - start
        for event in events:
            verify_trace(event)
            check(event["result"]["status"] == "OPEN", "Unexpected concurrent order result")
        check({e["shard"] for e in events} == set(range(4)), "Missing matching shard")
        ordered = sorted(events, key=lambda e: e["sequence"])
        first = ordered[0]["sequence"]
        check([e["sequence"] for e in ordered] == list(range(first, first + len(cmds))),
              "Missing or duplicate sequence assignment")
        for n, name in enumerate(STAGES):
            indexes = [int(e["steps"][n]["index"]) for e in ordered]
            check(len(set(indexes)) == len(cmds), f"Repeated {name} queue index")
            check(indexes == sorted(indexes), f"Out-of-order {name} index")
        for symbol in symbols:
            snapshot = self.state(symbol)
            check(snapshot["bids"] == [{"price": 100, "qty": 21}], "Lost concurrent quantity")
            check(len(open_orders(snapshot)) == 6, "Unexpected open order count")
        self.metrics["burst"] = {
            "commands": len(events), "clients": 6, "through_history_ns": elapsed,
            "observed_commands_per_second": round(len(events) * 1e9 / elapsed, 2),
            "http_ack_ns": quantiles(ack_times),
            "gateway_to_telemetry_ns": quantiles([e["steps"][-1]["elapsedNs"] for e in events]),
        }

    def ring_metrics(self):
        def probe():
            matching = next(s for s in self.state(self.prefix)["services"] if s["stage"] == "matching")
            rings = matching["rings"]
            if len(rings) == 4 and all(r["processed"] >= 6 for r in rings):
                return rings
        rings = wait_for(probe, "Missing or stale ring metrics")
        check({r["shard"] for r in rings} == set(range(4)), "Missing per-shard metrics")
        for ring in rings:
            check(ring["highWater"] >= 1 and 0 <= ring["used"] <= ring["highWater"] <= ring["capacity"],
                  f"Invalid ring measurement {ring}")
        self.metrics["rings"] = rings

    def seed_restart(self):
        symbol = self.prefix + "P"
        makers = [command(symbol, "SELL", qty) for qty in (3, 5)]
        for maker in makers:
            self.order(maker, "OPEN", maker["qty"])
        event = self.order(command(symbol, qty=2), "FILLED", 0)
        verify_fills(event, [(makers[0]["id"], 100, 2)])
        save(self.checkpoint, dict(symbol=symbol, makers=makers, last=event,
                                   pids=self.metrics["pids"], offline=command(symbol)))

    def worker_down(self):
        seed = json.loads(self.checkpoint.read_text(encoding="utf-8"))
        symbol = seed["symbol"]

        def probe():
            state = self.state(symbol)
            if not state["online"]:
                return [s["stage"] for s in state["services"] if not s["online"]]
        self.metrics["unavailable"] = wait_for(probe, "Worker outage was not visible", 25)
        self.request("/api/orders", seed["offline"], 503)

    def recovery(self):
        seed = json.loads(self.checkpoint.read_text(encoding="utf-8"))
        pids = self.service_pids()
        check(all(pids[k] != seed["pids"][k] for k in STAGES), "Full restart not observed")
        symbol, makers, original = seed["symbol"], seed["makers"], seed["last"]
        old_id = original["command"]["id"]
        replay = self.completed(symbol, {old_id})[old_id]
        check(replay["sequence"] == original["sequence"] and replay["result"] == original["result"],
              "Replay changed the persisted outcome")
        check(replay["steps"] == original["steps"], "Replay changed original queue steps")
        expected = {makers[0]["id"]: ("SELL", 100, 1), makers[1]["id"]: ("SELL", 100, 5)}
        state = self.state(symbol)
        check(open_orders(state) == expected, "Restart lost quantities or accepted an offline command")
        check(not any(e["command"]["id"] == seed["offline"]["id"] for e in state["history"]),
              "An unavailable worker allowed an order into the journal")
        self.request("/api/orders", original["command"], 409)
        event = self.order(command(symbol, qty=2, kind="MARKET", price=1), "FILLED", 0)
        verify_fills(event, [(makers[0]["id"], 100, 1), (makers[1]["id"], 100, 1)])
        check(event["sequence"] == original["sequence"] + 1,
              "Dedicated exchange replay introduced a duplicate command or a sequence gap")
        for old, new in zip(original["steps"], event["steps"]):
            check(int(new["index"]) > int(old["index"]), f"Index reset after restart: {new}")
        check(open_orders(self.state(symbol)) == {makers[1]["id"]: ("SELL", 100, 4)},
              "Post-restart depth is inconsistent")

    def run(self):
        cases = {
            "exercise": [self.service_pids, self.live_disconnect, self.risk_and_protocol,
                         self.fifo_and_maker_price, self.immediate_and_atomic_orders,
                         self.replace_cancel_duplicate, self.concurrent_burst,
                         self.ring_metrics, self.seed_restart],
            "worker-down": [self.worker_down],
            "recover": [self.recovery],
        }[self.phase]
        for case in cases:
            start = time.perf_counter()
            row = {"name": case.__name__, "status": "passed"}
            try:
                case()
            except Exception as exc:
                row.update(status="failed", error=f"{type(exc).__name__}: {exc}")
            row["ms"] = round(1000 * (time.perf_counter() - start), 2)
            self.results.append(row)
            print(json.dumps(row), file=sys.stderr, flush=True)
            if case == self.service_pids and row["status"] == "failed":
                break
        passed = sum(r["status"] == "passed" for r in self.results)
        report = dict(phase=self.phase, finished=datetime.now(timezone.utc).isoformat(),
                      total=len(cases), passed=passed, failed=len(self.results) - passed,
                      skipped=len(cases) - len(self.results), tests=self.results, metrics=self.metrics)
        save(self.root / (self.phase + ".json"), report)
        print(json.dumps(report))
        return 0 if passed == len(cases) else 1


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("phase", choices=["exercise", "worker-down", "recover"])
    cli.add_argument("--port", default=8711, type=int)
    cli.add_argument("--results", type=Path, default=Path(__file__).resolve().parent / "results")
    sys.exit(Suite(cli.parse_args()).run())
