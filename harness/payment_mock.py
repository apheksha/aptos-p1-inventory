#!/usr/bin/env python3
"""Mock payment provider (stdlib only).

The order id is the payment reference ("ref"); charges are deduplicated by ref.

  POST /charges              {"ref", "amountMinor", "token"} -> 201 CHARGED | 402 DECLINED | slow (client times out)
  GET  /charges/{ref}        -> 200 {"ref", "status", "amountMinor"} | 404
  POST /charges/{ref}/void   -> 200 VOIDED (tombstone: a later charge for ref is rejected) | 409 CHARGED | 200 DECLINED
  GET  /charges              -> every record (used by the invariant checker)
  POST /reset                -> clear the ledger (harness only)
  GET  /health

Outcome by token:
  tok_success                 charged
  tok_decline                 declined
  tok_slow_success            charged immediately, answers after SLOW_SECONDS (a window to kill -9 the caller)
  tok_timeout_charged         charged, but answers after TIMEOUT_SECONDS (client gives up: outcome unknown)
  tok_timeout_not_charged     never charged, answers after TIMEOUT_SECONDS
  tok_timeout_late_charge     charge lands LATE_SECONDS later unless the ref was voided first
  anything else               random, seeded by ref: 80% success, 15% decline, 5% timeout (split over the 3 kinds)
"""
import json
import os
import random
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SEED = os.environ.get("MOCK_SEED", "aptos")
TIMEOUT_SECONDS = float(os.environ.get("MOCK_TIMEOUT_SECONDS", "4"))
SLOW_SECONDS = float(os.environ.get("MOCK_SLOW_SECONDS", "1.5"))
LATE_SECONDS = float(os.environ.get("MOCK_LATE_SECONDS", "3"))

ledger = {}  # ref -> {"ref", "status", "amountMinor"}
lock = threading.Lock()


def decide(token, ref):
    if token in ("tok_success", "tok_decline", "tok_slow_success", "tok_timeout_charged",
                 "tok_timeout_not_charged", "tok_timeout_late_charge"):
        return token[4:]
    r = random.Random(f"{SEED}:{ref}").random()
    if r < 0.15:
        return "decline"
    if r < 0.20:
        return ("timeout_charged", "timeout_not_charged", "timeout_late_charge")[int((r - 0.15) / 0.05 * 3) % 3]
    return "success"


def late_charge(ref, amount):
    time.sleep(LATE_SECONDS)
    with lock:
        if ref not in ledger:  # a void got there first: the late charge is rejected
            ledger[ref] = {"ref": ref, "status": "CHARGED", "amountMinor": amount}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # keep the container log quiet
        pass

    def reply(self, code, payload):
        body = json.dumps(payload).encode()
        try:
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass  # the client already gave up (that is the point of a timeout)

    def read_json(self):
        length = int(self.headers.get("Content-Length") or 0)
        return json.loads(self.rfile.read(length) or b"{}")

    def do_GET(self):
        if self.path == "/health":
            return self.reply(200, {"status": "UP"})
        if self.path == "/charges":
            with lock:
                return self.reply(200, list(ledger.values()))
        m = re.fullmatch(r"/charges/([\w-]+)", self.path)
        if m:
            with lock:
                rec = ledger.get(m.group(1))
            return self.reply(200, rec) if rec else self.reply(404, {"error": "NOT_FOUND"})
        self.reply(404, {"error": "NO_ROUTE"})

    def do_POST(self):
        if self.path == "/reset":
            self.read_json()
            with lock:
                ledger.clear()
            return self.reply(200, {"status": "RESET"})
        m = re.fullmatch(r"/charges/([\w-]+)/void", self.path)
        if m:
            self.read_json()
            ref = m.group(1)
            with lock:
                rec = ledger.get(ref)
                if rec is None:
                    ledger[ref] = {"ref": ref, "status": "VOIDED", "amountMinor": 0}
                    return self.reply(200, ledger[ref])
            return self.reply(409 if rec["status"] == "CHARGED" else 200, rec)
        if self.path == "/charges":
            return self.charge(self.read_json())
        self.reply(404, {"error": "NO_ROUTE"})

    def charge(self, req):
        ref, amount, token = req["ref"], int(req["amountMinor"]), req.get("token", "")
        outcome = decide(token, ref)
        with lock:
            rec = ledger.get(ref)
            if rec is not None:  # dedup: a retry gets the original outcome; a voided ref stays rejected
                return self.reply(201 if rec["status"] == "CHARGED" else 402, rec)
            if outcome in ("success", "slow_success", "timeout_charged"):
                ledger[ref] = {"ref": ref, "status": "CHARGED", "amountMinor": amount}
            elif outcome == "decline":
                ledger[ref] = {"ref": ref, "status": "DECLINED", "amountMinor": amount}
        if outcome == "timeout_late_charge":
            threading.Thread(target=late_charge, args=(ref, amount), daemon=True).start()
        if outcome == "slow_success":
            time.sleep(SLOW_SECONDS)
        if outcome.startswith("timeout"):
            time.sleep(TIMEOUT_SECONDS)
            return self.reply(504, {"status": "TIMEOUT"})
        with lock:
            rec = ledger[ref]
        self.reply(201 if rec["status"] == "CHARGED" else 402, rec)


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "9000"))
    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    server.daemon_threads = True
    print(f"payment mock listening on {port}", flush=True)
    server.serve_forever()
