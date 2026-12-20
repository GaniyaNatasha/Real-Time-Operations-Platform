import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timezone

DEFAULT_BUFFER = os.path.join(os.path.dirname(__file__), "offline_buffer.jsonl")


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def post_event(base_url: str, event: dict, timeout: float = 5.0) -> tuple[int, dict | str, str]:
    req_id = f"sim-{uuid.uuid4().hex[:10]}"
    body = json.dumps(event).encode("utf-8")
    req = urllib.request.Request(
        f"{base_url.rstrip('/')}/api/v1/events",
        data=body,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "X-Request-Id": req_id,
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            echoed = resp.headers.get("X-Request-Id") or req_id
            raw = resp.read().decode("utf-8")
            parsed = json.loads(raw) if raw else {}
            return resp.status, parsed, echoed
    except urllib.error.HTTPError as exc:
        echoed = exc.headers.get("X-Request-Id") or req_id if exc.headers else req_id
        raw = exc.read().decode("utf-8") if exc.fp else ""
        return exc.code, raw, echoed


def append_buffer(path: str, event: dict) -> None:
    with open(path, "a", encoding="utf-8") as fh:
        fh.write(json.dumps(event) + "\n")


def load_buffer(path: str) -> list[dict]:
    if not os.path.exists(path):
        return []
    items = []
    with open(path, "r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if line:
                items.append(json.loads(line))
    return items


def clear_buffer(path: str) -> None:
    if os.path.exists(path):
        os.remove(path)


def make_event(device_code: str, metric_name: str, metric_value: float, tag: str) -> dict:
    return {
        "idempotencyKey": f"sim-{device_code.lower()}-{tag}-{uuid.uuid4().hex[:6]}",
        "deviceCode": device_code,
        "metricName": metric_name,
        "metricValue": metric_value,
        "occurredAt": utc_now_iso(),
    }


def cmd_burst(args: argparse.Namespace) -> None:
    values = [72.0, 86.5, 96.0]
    buffered = []
    for idx, val in enumerate(values, start=1):
        ev = make_event(args.device, args.metric, val, f"burst{idx}")
        if args.offline:
            append_buffer(args.buffer, ev)
            buffered.append(ev)
            print(f"[BUFFERED] key={ev['idempotencyKey']} val={val} occurredAt={ev['occurredAt']}")
        else:
            status, data, req_id = post_event(args.url, ev)
            print(f"[SENT] status={status} reqId={req_id} key={ev['idempotencyKey']} val={val} resp={data}")

    if args.replay_dup and not args.offline:
        last_ev = make_event(args.device, args.metric, 96.0, "dupcheck")
        status1, data1, req1 = post_event(args.url, last_ev)
        print(f"[FIRST]  status={status1} reqId={req1} key={last_ev['idempotencyKey']} resp={data1}")
        status2, data2, req2 = post_event(args.url, last_ev)
        print(f"[REPLAY] status={status2} reqId={req2} key={last_ev['idempotencyKey']} resp={data2}")

    if args.offline:
        print(f"Buffered {len(buffered)} events in {args.buffer}")


def cmd_flush(args: argparse.Namespace) -> None:
    items = load_buffer(args.buffer)
    if not items:
        print(f"No buffered events in {args.buffer}")
        return

    remaining = []
    for i, ev in enumerate(items):
        try:
            status, data, req_id = post_event(args.url, ev)
            print(f"[FLUSHED] status={status} reqId={req_id} key={ev['idempotencyKey']} resp={data}")
        except Exception as exc:
            print(f"[RETRY_LATER] key={ev['idempotencyKey']} err={exc}")
            remaining.extend(items[i:])
            break
        if args.delay_ms > 0:
            time.sleep(args.delay_ms / 1000.0)

    if remaining:
        with open(args.buffer, "w", encoding="utf-8") as fh:
            for ev in remaining:
                fh.write(json.dumps(ev) + "\n")
        print(f"Buffer still has {len(remaining)} events.")
    else:
        clear_buffer(args.buffer)
        print("Buffer drained and cleared.")


def main() -> int:
    parser = argparse.ArgumentParser(description="Lightweight Real-Time-Operations-Platform device simulator")
    parser.add_argument("--url", default="http://localhost:8080", help="Backend base URL")
    parser.add_argument("--buffer", default=DEFAULT_BUFFER, help="Local JSONL offline buffer path")

    sub = parser.add_subparsers(dest="command", required=True)

    p_burst = sub.add_parser("burst", help="Generate events (online or buffered offline)")
    p_burst.add_argument("--device", default="DEV-01")
    p_burst.add_argument("--metric", default="TEMPERATURE")
    p_burst.add_argument("--offline", action="store_true", help="Write events to local buffer instead of POSTing")
    p_burst.add_argument("--replay-dup", action="store_true", help="Send one event twice to verify idempotency")
    p_burst.set_defaults(func=cmd_burst)

    p_flush = sub.add_parser("flush", help="Replay buffered offline events on reconnect")
    p_flush.add_argument("--delay-ms", type=int, default=150)
    p_flush.set_defaults(func=cmd_flush)

    args = parser.parse_args()
    args.func(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())