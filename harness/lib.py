"""Shared helpers for the harness. Python 3.9+, standard library only.

Defaults match docker compose; override with environment variables:
  TARGETS      comma-separated base URLs for load (default: the nginx load balancer)
  APP1_URL     replica 1 directly       APP2_URL   replica 2 directly
  PAYMENT_URL  the payment mock
  PSQL         command that runs psql against the inventory database
  KILL_CMD     command that kill -9s replica 1     START_CMD   command that starts it again
"""
import json
import os
import random
import shlex
import subprocess
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)  # project folder: docker compose commands must run here
OUT = os.path.join(HERE, "out")
os.makedirs(OUT, exist_ok=True)

TARGETS = os.environ.get("TARGETS", "http://localhost:8080").split(",")
APP1 = os.environ.get("APP1_URL", "http://localhost:8081")
APP2 = os.environ.get("APP2_URL", "http://localhost:8082")
PAYMENT_URL = os.environ.get("PAYMENT_URL", "http://localhost:9000")
PSQL = os.environ.get("PSQL", "docker compose exec -T postgres psql -U inventory -d inventory")
KILL_CMD = os.environ.get("KILL_CMD", "docker compose kill -s SIGKILL app1")
START_CMD = os.environ.get("START_CMD", "docker compose start app1")

TERMINAL = ("CONFIRMED", "PAYMENT_DECLINED", "PAYMENT_FAILED")
UNFINISHED = ("CREATED", "PAYMENT_PENDING", "PAYMENT_UNKNOWN", "PAID")


def http(method, url, body=None, headers=None, timeout=90):
    """Returns (status, text, headers). HTTP errors are returned, not raised; network errors raise OSError."""
    data = None if body is None else body.encode()
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, r.read().decode(), dict(r.headers)
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(), dict(e.headers)


def get_json(url, timeout=30):
    status, text, _ = http("GET", url, timeout=timeout)
    return status, (json.loads(text) if text else None)


def read(path):
    """GET from the first target that gives a real answer (a replica may be down, or nginx may still
    be starting and answer 502)."""
    last = None
    for attempt in range(10):
        for base in TARGETS + [APP1, APP2]:
            try:
                status, text, _ = http("GET", base + path)
                if status < 500:
                    return status, (json.loads(text) if text else None)
                last = OSError(f"GET {base}{path} answered {status}")
            except OSError as e:
                last = e
        time.sleep(0.5)
    raise last


def post_with_retry(path, body, key, targets=None, attempts=12):
    """Behaves like a real client: on a network error or 5xx, retry with the SAME Idempotency-Key,
    failing over to the next target. Returns (status, text, attempts_used)."""
    targets = targets or TARGETS
    start = random.randrange(len(targets))
    last = (0, "never sent")
    for i in range(attempts):
        base = targets[(start + i) % len(targets)]
        try:
            status, text, _ = http("POST", base + path, body, {"Idempotency-Key": key})
            in_progress = status == 409 and "REQUEST_IN_PROGRESS" in text
            if status < 500 and not in_progress:
                return status, text, i + 1
            last = (status, text)
        except OSError as e:  # connection refused/reset, timeouts
            last = (0, repr(e))
        time.sleep(min(0.2 * 2 ** i, 3.0) + random.random() * 0.2)
    return last[0], last[1], attempts


def psql(sql):
    """Runs one query, returns rows as lists of strings."""
    cmd = shlex.split(PSQL) + ["-At", "-F", "\t", "-v", "ON_ERROR_STOP=1", "-c", sql]
    out = subprocess.run(cmd, check=True, capture_output=True, text=True, cwd=ROOT).stdout
    return [line.split("\t") for line in out.splitlines() if line.strip()]


def psql_script(sql_text):
    cmd = shlex.split(PSQL) + ["-q", "-v", "ON_ERROR_STOP=1"]
    subprocess.run(cmd, input=sql_text, text=True, check=True, capture_output=True, cwd=ROOT)


def scalar(sql):
    rows = psql(sql)
    return rows[0][0] if rows else None


def run_cmd(cmd):
    print(f"    $ {cmd}", flush=True)
    return subprocess.run(cmd, shell=True, capture_output=True, text=True, cwd=ROOT)


def wait_healthy(urls, timeout=180):
    """Waits until every URL's /actuator/health answers 200 (through nginx too, if it is in the list)."""
    deadline = time.time() + timeout
    for url in dict.fromkeys(urls):  # each URL once, in order
        while True:
            try:
                status, _, _ = http("GET", url + "/actuator/health", timeout=5)
                if status == 200:
                    break
            except OSError:
                pass
            if time.time() > deadline:
                raise SystemExit(f"{url} is not healthy after {timeout}s")
            time.sleep(1)


def percentile(values, p):
    if not values:
        return 0.0
    s = sorted(values)
    return s[min(len(s) - 1, int(round(p / 100.0 * (len(s) - 1))))]


class Report:
    """Collects PASS/FAIL lines and prints them in one block."""

    def __init__(self, title):
        self.title = title
        self.rows = []

    def check(self, name, ok, detail=""):
        self.rows.append((name, bool(ok), detail))
        print(f"  [{'PASS' if ok else 'FAIL'}] {name}{(' - ' + detail) if detail else ''}", flush=True)
        return ok

    @property
    def ok(self):
        return all(r[1] for r in self.rows)

    def summary(self):
        failed = [r[0] for r in self.rows if not r[1]]
        print(f"== {self.title}: {len(self.rows) - len(failed)}/{len(self.rows)} passed"
              + (f"; FAILED: {failed}" if failed else ""), flush=True)
        return self.ok
