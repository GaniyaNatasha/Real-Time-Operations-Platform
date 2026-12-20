"""
Fake external notification service for testing the outbox retry logic.

  python scripts/mock_webhook.py                 # always answers 200
  python scripts/mock_webhook.py --fail-first 3  # answers 503 to the first 3 calls, then 200
  python scripts/mock_webhook.py --port 9099

Point the backend at it:   $env:NOTIFY_WEBHOOK_URL="http://localhost:9099/hook"
To simulate an OUTAGE, simply stop this script (connection refused), then start it again
and watch the pending notifications get delivered.
"""
import argparse
import json
from http.server import BaseHTTPRequestHandler, HTTPServer

state = {"calls": 0}


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(length).decode("utf-8", "replace")
        state["calls"] += 1
        key = self.headers.get("Idempotency-Key")
        if state["calls"] <= self.server.fail_first:
            print(f"[{state['calls']}] -> 503 (simulated outage)  key={key}", flush=True)
            self.send_response(503)
            self.end_headers()
            return
        try:
            data = json.loads(body)
            print(f"[{state['calls']}] -> 200  key={key}  to={data.get('recipient')}  "
                  f"{data.get('severity')}  {data.get('title')}", flush=True)
        except json.JSONDecodeError:
            print(f"[{state['calls']}] -> 200  key={key}  (non-JSON body)", flush=True)
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"ok")

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=9099)
    ap.add_argument("--fail-first", type=int, default=0)
    args = ap.parse_args()
    srv = HTTPServer(("0.0.0.0", args.port), Handler)
    srv.fail_first = args.fail_first
    print(f"mock webhook on :{args.port}, failing first {args.fail_first} call(s)", flush=True)
    srv.serve_forever()
