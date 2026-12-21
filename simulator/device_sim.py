"""
Lightweight device simulator for the Real-Time Operations Platform.

It behaves like an unreliable field device:
  * generates events with a unique idempotency key and the time they REALLY happened,
  * keeps them in a durable local buffer (JSONL file) whenever the platform is unreachable,
    overloaded (HTTP 429) or failing (HTTP 5xx),
  * on reconnect replays the buffer, possibly out of order and with duplicates,
  * honours Retry-After / backs off exponentially instead of hammering the platform.

Delivery rules (this is the device side of the platform's protocol):
  2xx            -> delivered (201 = new, 200 = the platform had already seen this key)
  429, 408, 5xx, -> NOT delivered: keep in the buffer, retry later with the SAME key
  network error
  other 4xx      -> rejected for good (malformed / unknown device): moved to a dead-letter file,
                    never retried, never blocks the events behind it

Commands
  demo    Scripted end-to-end scenario (start here):
          online -> link down + offline buffering -> reconnect -> out-of-order burst replay
          + duplicate deliveries, then prints a summary.
  run     Continuous generation. Buffers automatically when the platform is down and replays on
          reconnect (stop the backend while it runs, then start it again).
  burst   Send 3 events now (or buffer them with --offline).
  flush   Replay whatever is in the buffer.

Examples
  python simulator/device_sim.py demo
  python simulator/device_sim.py demo --offline-seconds 40        # long enough to trip a stale rule
  python simulator/device_sim.py run --interval 2
  python simulator/device_sim.py burst --offline
  python simulator/device_sim.py flush
"""
import argparse
import json
import os
import random
import socket
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timezone

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_BUFFER = os.path.join(HERE, "offline_buffer.jsonl")
DEAD_LETTER = os.path.join(HERE, "rejected_events.jsonl")

DELIVERED = "DELIVERED"   # platform stored a new event (HTTP 201)
DUPLICATE = "DUPLICATE"   # platform already had this key (HTTP 200, deduplicated=true)
RETRY = "RETRY"           # keep it and try again later
REJECTED = "REJECTED"     # will never succeed; park it


# ----------------------------------------------------------------------------- helpers
def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def make_event(device_code, metric_name, metric_value, tag):
    ev = {
        "idempotencyKey": f"sim-{device_code.lower()}-{tag}-{uuid.uuid4().hex[:6]}",
        "deviceCode": device_code,
        "metricName": metric_name,
        "occurredAt": utc_now_iso(),
    }
    if metric_value is not None:
        ev["metricValue"] = metric_value
    return ev


def _parse(raw):
    try:
        return json.loads(raw) if raw else {}
    except json.JSONDecodeError:
        return raw


def post_event(base_url, event, timeout=5.0):
    """Returns (status or None, parsed body, request id, retry_after_seconds or None).
    status None means the platform could not be reached at all."""
    req_id = f"sim-{uuid.uuid4().hex[:10]}"
    req = urllib.request.Request(
        f"{base_url.rstrip('/')}/api/v1/events",
        data=json.dumps(event).encode("utf-8"),
        method="POST",
        headers={"Content-Type": "application/json", "X-Request-Id": req_id},
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, _parse(raw), resp.headers.get("X-Request-Id") or req_id, None
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8") if exc.fp else ""
        retry_after = None
        header = exc.headers.get("Retry-After") if exc.headers else None
        if header:
            try:
                retry_after = float(header)
            except ValueError:
                retry_after = None
        echoed = (exc.headers.get("X-Request-Id") if exc.headers else None) or req_id
        return exc.code, _parse(raw), echoed, retry_after
    except (urllib.error.URLError, socket.timeout, ConnectionError, OSError) as exc:
        return None, str(getattr(exc, "reason", exc)), req_id, None


def classify(status, body):
    if status is None:
        return RETRY
    if 200 <= status < 300:
        if isinstance(body, dict) and body.get("deduplicated"):
            return DUPLICATE
        return DELIVERED
    if status in (408, 425, 429) or status >= 500:
        return RETRY
    return REJECTED


def deliver(args, ev, max_attempts, stats, label=""):
    """Send one event, backing off on RETRY outcomes. Returns the final outcome."""
    delay = 0.5
    outcome = RETRY
    for attempt in range(1, max_attempts + 1):
        status, body, _req_id, retry_after = post_event(args.url, ev)
        outcome = classify(status, body)
        shown = status if status is not None else "NO-CONNECTION"
        extra = f" retry-after={retry_after}s" if retry_after else ""
        print(f"  {label}[{outcome:<9}] http={shown} key={ev['idempotencyKey']} "
              f"val={ev.get('metricValue', '-')} attempt={attempt}/{max_attempts}{extra}")
        if outcome != RETRY:
            break
        stats["retries"] = stats.get("retries", 0) + 1
        if status == 429:
            stats["throttled"] = stats.get("throttled", 0) + 1
        if attempt < max_attempts:
            wait = retry_after if retry_after else delay
            time.sleep(wait + random.uniform(0, 0.25))   # jitter avoids synchronized retry storms
            delay = min(delay * 2, 10)
    return outcome


# ----------------------------------------------------------------------------- buffer
def append_buffer(path, event):
    with open(path, "a", encoding="utf-8") as fh:
        fh.write(json.dumps(event) + "\n")


def load_buffer(path):
    if not os.path.exists(path):
        return []
    items = []
    with open(path, "r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if line:
                items.append(json.loads(line))
    return items


def save_buffer(path, items):
    """Atomic rewrite: a crash mid-write can never lose buffered events."""
    if not items:
        if os.path.exists(path):
            os.remove(path)
        return
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        for ev in items:
            fh.write(json.dumps(ev) + "\n")
    os.replace(tmp, path)


def replay_buffer(args, stats, order="original", extra_duplicates=0):
    """Replay buffered events. Returns True if the buffer was fully drained."""
    items = load_buffer(args.buffer)
    if not items:
        print("  (buffer is empty)")
        return True

    if order == "shuffled":
        random.shuffle(items)
        print(f"  replaying {len(items)} buffered events OUT OF ORDER")
    else:
        print(f"  replaying {len(items)} buffered events in original order")

    queue = list(items)
    if extra_duplicates > 0:
        dupes = random.sample(items, min(extra_duplicates, len(items)))
        queue.extend(dupes)
        print(f"  adding {len(dupes)} duplicate deliveries (simulating a lost ACK / double send)")

    undelivered = []
    for i, ev in enumerate(queue):
        outcome = deliver(args, ev, args.max_attempts, stats, "replay ")
        stats[outcome] = stats.get(outcome, 0) + 1
        if outcome == REJECTED:
            append_buffer(DEAD_LETTER, ev)
            print(f"  -> moved to dead-letter file {os.path.basename(DEAD_LETTER)}")
        elif outcome == RETRY:
            undelivered = queue[i:]       # platform unavailable: stop, keep this and the rest
            break
        if args.delay_ms > 0:
            time.sleep(args.delay_ms / 1000.0)

    unique, seen = [], set()
    for ev in undelivered:
        if ev["idempotencyKey"] not in seen:
            seen.add(ev["idempotencyKey"])
            unique.append(ev)
    save_buffer(args.buffer, unique)
    if unique:
        print(f"  buffer still holds {len(unique)} events (platform unavailable); will retry later")
        return False
    print("  buffer drained")
    return True


def print_summary(stats, buffer_path):
    print("\n================ SUMMARY ================")
    print(f"  new events stored (201)        : {stats.get(DELIVERED, 0)}")
    print(f"  recognised as duplicates (200) : {stats.get(DUPLICATE, 0)}")
    print(f"  rejected (dead-letter)         : {stats.get(REJECTED, 0)}")
    print(f"  retries performed              : {stats.get('retries', 0)}  "
          f"(of which HTTP 429 throttled: {stats.get('throttled', 0)})")
    print(f"  still buffered                 : {len(load_buffer(buffer_path))}")
    print("=========================================")


# ----------------------------------------------------------------------------- commands
def cmd_burst(args):
    stats = {}
    for idx, val in enumerate([72.0, 86.5, 96.0], start=1):
        ev = make_event(args.device, args.metric, val, f"burst{idx}")
        if args.offline:
            append_buffer(args.buffer, ev)
            print(f"[BUFFERED] key={ev['idempotencyKey']} val={val} occurredAt={ev['occurredAt']}")
        else:
            outcome = deliver(args, ev, args.max_attempts, stats)
            stats[outcome] = stats.get(outcome, 0) + 1
            if outcome == RETRY:
                append_buffer(args.buffer, ev)
                print("  -> platform unavailable, event kept in the offline buffer")
    if args.replay_dup and not args.offline:
        ev = make_event(args.device, args.metric, 96.0, "dupcheck")
        deliver(args, ev, 1, stats, "first  ")
        deliver(args, ev, 1, stats, "REPLAY ")


def cmd_flush(args):
    stats = {}
    replay_buffer(args, stats, order="original")
    print_summary(stats, args.buffer)


def next_value(prev):
    """Random walk around 60C with an occasional spike above the 80C threshold."""
    if random.random() < 0.08:
        return round(random.uniform(88, 99), 1)
    return round(min(78.0, max(45.0, prev + random.uniform(-3, 3))), 1)


def cmd_run(args):
    stats, value, n = {}, 60.0, 0
    print(f"Running as {args.device} against {args.url}. Ctrl+C to stop. "
          f"Stop the backend to see buffering, start it again to see replay.")
    try:
        while args.count == 0 or n < args.count:
            n += 1
            value = next_value(value)
            ev = make_event(args.device, args.metric, value, f"run{n}")

            if load_buffer(args.buffer):
                print("-- buffered events pending, trying to replay first")
                replay_buffer(args, stats, order="original")

            outcome = deliver(args, ev, 1, stats)
            stats[outcome] = stats.get(outcome, 0) + 1
            if outcome == RETRY:
                append_buffer(args.buffer, ev)
                print("  -> offline: buffered locally")
            time.sleep(args.interval)
    except KeyboardInterrupt:
        pass
    print_summary(stats, args.buffer)


def cmd_demo(args):
    stats = {}
    base = args.interval

    print(f"\n### PHASE 1: device online, normal reporting ({args.online_events} events)")
    for i in range(args.online_events):
        ev = make_event(args.device, args.metric, round(random.uniform(58, 70), 1), f"on{i+1}")
        outcome = deliver(args, ev, args.max_attempts, stats)
        stats[outcome] = stats.get(outcome, 0) + 1
        time.sleep(base / 2)

    print(f"\n### PHASE 2: LINK DOWN for {args.offline_seconds}s - the device keeps measuring and buffers locally")
    print("    (the platform now receives nothing: watch the device go OFFLINE / a stale-device incident open)")
    t_end = time.time() + args.offline_seconds
    spike_at = time.time() + args.offline_seconds / 2
    spiked = False
    i = 0
    while time.time() < t_end:
        i += 1
        if not spiked and time.time() >= spike_at:
            value, spiked = 96.0, True      # an abnormal reading happens while offline
        else:
            value = round(random.uniform(58, 72), 1)
        ev = make_event(args.device, args.metric, value, f"off{i}")
        append_buffer(args.buffer, ev)
        print(f"  [BUFFERED] key={ev['idempotencyKey']} val={value} occurredAt={ev['occurredAt']}")
        time.sleep(base)

    print("\n### PHASE 3: LINK UP - burst replay of everything buffered, OUT OF ORDER, with duplicate deliveries")
    print("    (original occurredAt timestamps are kept; the platform must cope with old + shuffled + repeated events)")
    drained = replay_buffer(
        args, stats,
        order="original" if args.no_shuffle else "shuffled",
        extra_duplicates=args.duplicates,
    )

    print("\n### PHASE 4: back to normal, one more live event")
    ev = make_event(args.device, args.metric, 63.0, "after")
    outcome = deliver(args, ev, args.max_attempts, stats)
    stats[outcome] = stats.get(outcome, 0) + 1

    print_summary(stats, args.buffer)
    if not drained:
        print("NOTE: the platform was unavailable during replay; run `flush` later to deliver the rest.")


def main():
    parser = argparse.ArgumentParser(description="Device simulator for the Real-Time Operations Platform")
    parser.add_argument("--url", default="http://localhost:8080", help="Backend base URL")
    parser.add_argument("--buffer", default=DEFAULT_BUFFER, help="Local JSONL offline buffer path")
    parser.add_argument("--device", default="DEV-01")
    parser.add_argument("--metric", default="TEMPERATURE")
    parser.add_argument("--max-attempts", type=int, default=5,
                        help="Attempts per event when the platform answers 429/5xx")
    parser.add_argument("--delay-ms", type=int, default=0,
                        help="Pause between replayed events (0 = true burst, may trigger HTTP 429 backpressure)")

    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("burst", help="Send 3 events now, or buffer them with --offline")
    p.add_argument("--offline", action="store_true")
    p.add_argument("--replay-dup", action="store_true", help="Send one event twice to verify idempotency")
    p.set_defaults(func=cmd_burst)

    p = sub.add_parser("flush", help="Replay the offline buffer")
    p.set_defaults(func=cmd_flush)

    p = sub.add_parser("run", help="Continuous generation with automatic buffering / replay")
    p.add_argument("--interval", type=float, default=2.0)
    p.add_argument("--count", type=int, default=0, help="0 = run until Ctrl+C")
    p.set_defaults(func=cmd_run)

    p = sub.add_parser("demo", help="Scripted scenario: online -> offline buffering -> reconnect -> replay")
    p.add_argument("--online-events", type=int, default=4)
    p.add_argument("--offline-seconds", type=int, default=20)
    p.add_argument("--interval", type=float, default=2.0, help="Seconds between generated events")
    p.add_argument("--duplicates", type=int, default=2, help="Extra duplicate deliveries during replay")
    p.add_argument("--no-shuffle", action="store_true", help="Replay in original order instead of shuffled")
    p.set_defaults(func=cmd_demo)

    args = parser.parse_args()
    args.func(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
