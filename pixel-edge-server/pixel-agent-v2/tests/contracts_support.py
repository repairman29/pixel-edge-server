"""Helpers for the cross-language contract tests (fixtures in <repo>/contracts)."""

import hashlib
import http.server
import json
import threading
from pathlib import Path

CONTRACTS = Path(__file__).resolve().parents[3] / "contracts"

MASK64 = (1 << 64) - 1


def load(name):
    with open(CONTRACTS / name, encoding="utf-8") as f:
        return json.load(f)


def json_path(doc, path):
    """'choices.0.message.content' -> value; KeyError/IndexError if absent."""
    cur = doc
    for part in path.split("."):
        cur = cur[int(part)] if isinstance(cur, list) else cur[part]
    return cur


def battery_status(temp_c, pct, charging):
    """A termux-battery-status reading for a contract step (None = field absent)."""
    reading = {}
    if temp_c is not None:
        reading["temperature"] = temp_c
    if pct is not None:
        reading["percentage"] = pct
    if charging is True:
        reading.update(plugged="PLUGGED_AC", status="CHARGING")
    elif charging is False:
        reading.update(plugged="UNPLUGGED", status="DISCHARGING")
    return reading


def soak_readings(seed, steps):
    """The thermal_traces.json soak walk: yields (temp_c, pct, charging) with None = unknown."""
    x = seed & MASK64

    def nxt():
        nonlocal x
        x = (x * 6364136223846793005 + 1442695040888963407) & MASK64
        return x >> 33

    tenths, pct, charging = 350, 60, False
    for _ in range(steps):
        tenths = min(520, max(250, tenths + nxt() % 21 - 10))
        if nxt() % 100 < 2:
            charging = not charging
        if nxt() % 7 == 0:
            pct = min(100, pct + 1) if charging else max(0, pct - 1)
        if nxt() % 500 == 0:
            yield None, None, None
        else:
            yield tenths / 10.0, pct, charging


LETTER = {"ok": "O", "throttle": "T", "block": "B"}


def soak_summary(levels):
    """levels: iterable of 'ok'/'throttle'/'block' -> the digest stored in the contract."""
    s = "".join(LETTER[lv] for lv in levels)
    return {
        "transitions": sum(1 for a, b in zip(s, s[1:]) if a != b),
        "counts": {"O": s.count("O"), "T": s.count("T"), "B": s.count("B")},
        "levels_sha256": hashlib.sha256(s.encode()).hexdigest(),
    }


class FakeJarvis:
    """A real HTTP server that answers /v1/chat/completions from a contract case."""

    def __init__(self):
        self.case = None
        self.requests = []
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                outer.requests.append({
                    "path": self.path,
                    "headers": {k.lower(): v for k, v in self.headers.items()},
                    "body": json.loads(self.rfile.read(length) or b"{}"),
                })
                case = outer.case
                data = json.dumps(case["body"]).encode()
                self.send_response(case["status"])
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                if case.get("retry_after_s") is not None:
                    self.send_header("Retry-After", str(case["retry_after_s"]))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *a):
                pass

        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.httpd.server_address[1]}"
        threading.Thread(target=self.httpd.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True).start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()
