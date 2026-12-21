"""
Burst / load test: many parallel "devices" hammer POST /api/v1/events at once.

Shows how the platform behaves when ingestion exceeds processing capacity:
  201 = stored, 200 = duplicate, 429 = platform said "back off" (backpressure), other = problem.
Every 429 is retried (like a real device would) with the SAME idempotency key, so at the end
every event must be stored exactly once even though the platform pushed back.

  python scripts/load_test.py                       # 200 events, 20 parallel workers
  python scripts/load_test.py --events 1000 --workers 50
  python scripts/load_test.py --no-retry            # just count how many get HTTP 429
Tip: start the backend with INGEST_MAX_CONCURRENT=2 to make the backpressure easy to see.
"""
import argparse
import json
import statistics
import time
import urllib.error
import urllib.request
import uuid
from collections import Counter
from concurrent.futures import ThreadPoolExecutor


def post(url, body):
    req = urllib.request.Request(
        url.rstrip("/") + "/api/v1/events",
        data=json.dumps(body).encode(),
        method="POST",
        headers={"Content-Type": "application/json"},
    )
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            r.read()
            return r.status, None, time.perf_counter() - t0
    except urllib.error.HTTPError as e:
        ra = e.headers.get("Retry-After")
        return e.code, float(ra) if ra else None, time.perf_counter() - t0
    except Exception:
        return 0, None, time.perf_counter() - t0


def worker(args, run_id, i):
    body = {
        "idempotencyKey": f"load-{run_id}-{i}",
        "deviceCode": args.device,
        "metricName": "TEMPERATURE",
        "metricValue": 55.0,
    }
    first_status, attempts, latencies = None, 0, []
    while True:
        attempts += 1
        status, retry_after, dt = post(args.url, body)
        latencies.append(dt)
        if first_status is None:
            first_status = status
        if status == 429 and not args.no_retry and attempts < 20:
            time.sleep(retry_after or 1)
            continue
        return first_status, status, attempts, latencies


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8080")
    ap.add_argument("--device", default="DEV-01")
    ap.add_argument("--events", type=int, default=200)
    ap.add_argument("--workers", type=int, default=20)
    ap.add_argument("--no-retry", action="store_true")
    args = ap.parse_args()

    run_id = uuid.uuid4().hex[:6]
    t0 = time.perf_counter()
    with ThreadPoolExecutor(max_workers=args.workers) as pool:
        results = list(pool.map(lambda i: worker(args, run_id, i), range(args.events)))
    elapsed = time.perf_counter() - t0

    first = Counter(r[0] for r in results)
    final = Counter(r[1] for r in results)
    lat = [x for r in results for x in r[3]]
    retried = sum(1 for r in results if r[2] > 1)
    print(f"events={args.events} workers={args.workers} elapsed={elapsed:.1f}s "
          f"throughput={args.events / elapsed:.0f}/s")
    print(f"first response : {dict(first)}   (429 = backpressure)")
    print(f"final outcome  : {dict(final)}   events that needed a retry: {retried}")
    print(f"latency ms     : p50={statistics.median(lat)*1000:.0f}  "
          f"p95={sorted(lat)[int(len(lat)*0.95)-1]*1000:.0f}  max={max(lat)*1000:.0f}")
    stored = final.get(201, 0) + final.get(200, 0)
    print(f"stored exactly once: {stored}/{args.events}"
          + ("  OK" if stored == args.events else "  (some were never accepted)"))


if __name__ == "__main__":
    main()
