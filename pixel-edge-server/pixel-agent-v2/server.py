#!/usr/bin/env python3
"""pixel-agent-v2 gateway: the edge HTTP daemon for the Pixel 8 Pro (GrapheneOS, Termux).

This is the single home of the gateway. Froogle's launch/scripts/pixel_gateway.py was a fork
of this file; the two were merged here (union of features, strictest security) and Froogle now
keeps only a shim that execs this copy.

Routes
  GET  /                      -> "pixel-agent-v2 ok"                         (never needs token)
  GET  /health                -> liveness, auth mode; device readings only if authorized (open)
  GET  /telemetry             -> battery, telephony (real readings only), storage
  GET  /inbound/sms           -> recent inbox via termux-sms-list (alias /sms/inbox)
  POST /inbound/sync          -> push recent inbox to INBOUND_SYNC_URL (sovereign-carrier)
  POST /chat                  -> edge chat / reflex inference
  POST /v1/chat/completions   -> OpenAI-compatible endpoint for swarm dispatch (pixel-8/ models);
                                 "stream": true answers as server-sent events (whole reply in
                                 one chunk, then [DONE]; contracts/gateway_chat.json)
  POST /actuate/sms           -> termux-sms-send
  POST /actuate/camera        -> termux-camera-photo
  POST /actuate/torch         -> termux-torch
  POST /actuate/vibrate       -> termux-vibrate

Security contract (phone-side version of the Froogle local-daemon contract)
  1. Bind: BIND_HOST, default 127.0.0.1. The Mac reaches the gateway through
     `adb forward tcp:18790 tcp:18790`, and adbd connects to the PHONE's loopback, so 127.0.0.1
     is all adb needs. The old 0.0.0.0 bind also exposed the gateway (SMS send, inbox read) on
     Wi-Fi / cellular / Tailscale. Set BIND_HOST=0.0.0.0 only on purpose: any non-loopback
     bind refuses to start without a bearer token (item 5), and prints a warning with one.
  2. Host header must be 127.0.0.1:<port>, localhost:<port> or [::1]:<port> (plus the bound
     non-wildcard host, plus GATEWAY_ALLOWED_HOSTS). Blocks DNS rebinding.
  3. If an Origin header is present it must be exactly http://<Host> or listed in
     GATEWAY_ALLOWED_ORIGINS. No CORS headers are sent (the old `Access-Control-Allow-Origin: *`
     let any web page in the Mac's browser read the SMS inbox through the adb forward).
  4. POST bodies must be Content-Type application/json and a JSON object (415 / 400), capped
     at GATEWAY_MAX_BODY bytes (413, default 1 MiB), with a Content-Length (chunked: 411).
     NaN / Infinity and invalid UTF-8 are malformed JSON (400). A text/plain "simple" cross-site POST can no longer fire
     an SMS.
  5. Optional bearer token: GATEWAY_TOKEN, else the file GATEWAY_TOKEN_FILE (default
     ~/.config/pixel-gateway/token, stripped). OFF when neither exists, so the live phone flow
     keeps working. When on, every route except GET / and GET /health needs
     `Authorization: Bearer <token>` (hmac.compare_digest): /telemetry, the inbox reads,
     /inbound/sync, /chat, /v1/chat/completions and every /actuate/* route. /health reports
     "auth": "bearer"|"off" and, with auth on, shows device readings only to a token holder.
     Recommended: any Android app with INTERNET permission can reach the phone's loopback, so
     without a token any installed app can send SMS or read the inbox.
  6. Inputs validated: phone numbers, message length, camera id, camera output path (confined
     to CAMERA_DIRS, .jpg/.jpeg basename, no symlink), vibrate duration, torch flag.
  7. Every subprocess call is an argv list (no shell=True). termux-sms-send gets `--` before
     the message so a message starting with "-" cannot be parsed as an option.
  8. SMS sends are rate limited (SMS_RATE_PER_MIN, default 10, 0 disables).
  9. Never report success for a failed action (torch / vibrate used to ignore the exit code).

  10. Every connection has a socket timeout (GATEWAY_TIMEOUT seconds, default 30). Without it a
      client that opened a connection and never finished its request held a handler thread
      forever; enough of them exhaust threads/memory on the phone.
  11. At most GATEWAY_MAX_CONNECTIONS (default 32) connections are served at once; one over
      the cap is closed on accept instead of getting a thread. A client that hangs up while
      the gateway waits on Jarvis is noticed within ~0.1 s: the call to Jarvis is aborted (so
      Jarvis stops generating for nobody), the handler thread is freed, and the reflexive
      breaker is left as it was (a hang-up is not a Jarvis failure). A reply to a client that
      is already gone logs one line, not a traceback.

Reliability
  - Circuit breakers with exponential backoff guard the two outbound dependencies: the reflexive
    model (REFLEXIVE_URL, Jarvis on :9090) and INBOUND_SYNC_URL (usually across Tailscale).
    While a breaker is open, /chat and /v1/chat/completions answer from the rule-based fallback
    at once (no 15 s timeout per request) and /inbound/sync answers 503 + Retry-After instead
    of timing out once per message. A Retry-After from Jarvis (its thermal guard) is honoured.
  - Thermal / battery guard (EdgeGuard) from termux-battery-status: at EDGE_BLOCK_TEMP_C
    (default 45) battery temperature, or at <= EDGE_LOW_BATTERY_PCT (default 15) while not
    charging, reflexive inference is skipped. Hysteresis: resumes at EDGE_RESUME_TEMP_C (42) /
    EDGE_RESUME_BATTERY_PCT (20). Unknown readings never block.
  - /health (with the token, or with auth off) adds "degraded", "guard" and "dependencies"
    (breaker state per dependency).

Env: PORT, BIND_HOST, REFLEXIVE_URL, GATEWAY_TOKEN, GATEWAY_TOKEN_FILE, GATEWAY_ALLOWED_HOSTS,
     GATEWAY_ALLOWED_ORIGINS, GATEWAY_MAX_BODY, GATEWAY_TIMEOUT, INBOUND_SYNC_URL, CAMERA_DIRS,
     SMS_MAX_LEN, SMS_RATE_PER_MIN, GATEWAY_WAKELOCK (default 1), EDGE_THROTTLE_TEMP_C,
     EDGE_BLOCK_TEMP_C, EDGE_RESUME_TEMP_C, EDGE_LOW_BATTERY_PCT, EDGE_RESUME_BATTERY_PCT,
     REFLEXIVE_TIMEOUT (seconds, default 15), GATEWAY_MAX_CONNECTIONS (default 32).
"""

import hmac
import http.client
import http.server
import json
import os
import re
import select
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

PORT = int(os.environ.get("PORT", "18790"))
BIND_HOST = os.environ.get("BIND_HOST", "127.0.0.1").strip() or "127.0.0.1"
REFLEXIVE_URL = os.environ.get("REFLEXIVE_URL", "http://127.0.0.1:9090")
INBOUND_SYNC_URL = os.environ.get("INBOUND_SYNC_URL", "http://127.0.0.1:8795/incoming")
DEFAULT_MAX_BODY = 1024 * 1024


def _max_body_env():
    """GATEWAY_MAX_BODY in bytes. A typo or a non-positive value keeps the 1 MiB default
    instead of crashing at import (which took the gateway down at boot) or disabling the cap."""
    try:
        value = int(os.environ.get("GATEWAY_MAX_BODY", DEFAULT_MAX_BODY))
    except ValueError:
        return DEFAULT_MAX_BODY
    return value if value > 0 else DEFAULT_MAX_BODY


MAX_BODY = _max_body_env()
SMS_MAX_LEN = int(os.environ.get("SMS_MAX_LEN", "1600"))
SMS_RATE_PER_MIN = int(os.environ.get("SMS_RATE_PER_MIN", "10"))
# Per-connection socket timeout (seconds). Applies to reading the request line, headers, body.
REQUEST_TIMEOUT = float(os.environ.get("GATEWAY_TIMEOUT", "30"))


def _positive_float_env(name, default):
    try:
        value = float(os.environ.get(name, default))
    except ValueError:
        return float(default)
    return value if value > 0 else float(default)


# How long /chat waits for the reflexive model. Jarvis itself gives up after 120 s (504) and
# answers 503 + Retry-After when busy or too hot; past this the gateway uses the rule-based reply.
REFLEXIVE_TIMEOUT = _positive_float_env("REFLEXIVE_TIMEOUT", 15)


def _max_connections_env():
    try:
        n = int(os.environ.get("GATEWAY_MAX_CONNECTIONS", "32"))
    except ValueError:
        return 32
    return n if n > 0 else 32  # 0 or a typo keeps the cap rather than lifting it


MAX_CONNECTIONS = _max_connections_env()
START_TIME = time.time()

LOOPBACK_HOSTS = ("127.0.0.1", "localhost", "::1")
# Digits with an optional leading +, 3..15 digits (E.164 max is 15; short codes are 3+).
PHONE_RE = re.compile(r"^\+?[0-9]{3,15}$")
PHONE_STRIP_RE = re.compile(r"[\s().-]")
CAMERA_NAME_RE = re.compile(r"^[A-Za-z0-9._-]{1,64}\.(jpg|jpeg)$", re.IGNORECASE)
DEFAULT_CAMERA_PATH = "/sdcard/snapshot.jpg"
VIBRATE_MAX_MS = 5000
PUBLIC_GET_PATHS = ("", "/", "/health")


# ---------------------------------------------------------------------------
# Config helpers (read at call time so tests and operators can change env)
# ---------------------------------------------------------------------------

def _csv_env(name):
    return [p.strip() for p in os.environ.get(name, "").split(",") if p.strip()]


DEFAULT_TOKEN_FILE = "~/.config/pixel-gateway/token"


def gateway_token_file():
    return os.path.expanduser(os.environ.get("GATEWAY_TOKEN_FILE", "").strip() or DEFAULT_TOKEN_FILE)


def gateway_token():
    """The bearer token, or "" when auth is off.

    GATEWAY_TOKEN (env) wins. If it is unset or blank, read GATEWAY_TOKEN_FILE (default
    ~/.config/pixel-gateway/token), stripped. Neither present = auth off (today's behavior).
    Read on every call so rotating the file takes effect without a restart.
    """
    token = os.environ.get("GATEWAY_TOKEN", "").strip()
    if token:
        return token
    try:
        with open(gateway_token_file(), "r", encoding="utf-8") as f:
            return f.read().strip()
    except (OSError, UnicodeDecodeError):
        return ""


def token_matches(header_value, token):
    """Constant-time check of an Authorization header against the token.

    The scheme is case-insensitive (RFC 7235: "bearer x" and "Bearer x" are the same); some
    clients lower-case it and were refused before.
    """
    if not token:
        return False
    parts = (header_value or "").strip().split(None, 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return False
    supplied = parts[1].strip()
    return bool(supplied) and hmac.compare_digest(supplied.encode("utf-8"), token.encode("utf-8"))


def bind_refusal(host, token):
    """Why the gateway must not start on `host`, or None.

    Loopback is always fine. Any other address (0.0.0.0, ::, a LAN or Tailscale IP) puts SMS
    send and inbox read on the network, so it needs a bearer token, as SECURITY.md says. Before
    this the gateway only printed a warning and served every route unauthenticated.
    """
    if is_loopback(host):
        return None
    if token:
        return None
    return (f"refusing to bind {host}: a non-loopback bind needs a bearer token. Set GATEWAY_TOKEN "
            f"or write one to {gateway_token_file()}, or use BIND_HOST=127.0.0.1 (adb forward "
            "only needs loopback).")


def camera_dirs():
    raw = os.environ.get("CAMERA_DIRS", "")
    dirs = [d for d in raw.split(os.pathsep) if d.strip()] if raw else ["/sdcard"]
    return [os.path.realpath(os.path.expanduser(d.strip())) for d in dirs]


def is_loopback(host):
    return host.strip("[]") in LOOPBACK_HOSTS


# ---------------------------------------------------------------------------
# Device helpers (argv lists only, never shell=True)
# ---------------------------------------------------------------------------

def run_cmd(cmd, timeout=10):
    if not isinstance(cmd, (list, tuple)):
        raise TypeError("run_cmd takes an argv list, never a shell string")
    try:
        r = subprocess.run(list(cmd), capture_output=True, text=True, timeout=timeout)
        return r.returncode, r.stdout.strip(), r.stderr.strip()
    except Exception as e:
        return 1, "", str(e)


def get_battery():
    rc, out, _ = run_cmd(["termux-battery-status"], timeout=5)
    if rc == 0 and out:
        try:
            return json.loads(out)
        except Exception:
            pass
    return {"percentage": None, "health": "UNKNOWN", "status": "UNKNOWN", "temperature": None}


def get_telephony():
    """Real readings only: termux-telephony-deviceinfo plus the SIM operator getprops.

    The Froogle fork returned a hardcoded dual-SIM / 5G / IN_SERVICE description regardless of
    what the phone reported; that was removed. Unknown means unknown.
    """
    info = None
    rc, out, _ = run_cmd(["termux-telephony-deviceinfo"], timeout=5)
    if rc == 0 and out:
        try:
            info = json.loads(out)
        except Exception:
            info = None
    _, alpha, _ = run_cmd(["getprop", "gsm.sim.operator.alpha"], timeout=5)
    _, numeric, _ = run_cmd(["getprop", "gsm.sim.operator.numeric"], timeout=5)
    names = [s.strip() for s in alpha.split(",")] if alpha else []
    nums = [s.strip() for s in numeric.split(",")] if numeric else []
    operators = []
    for i in range(max(len(names), len(nums))):
        operators.append({
            "slot_index": i,
            "operator": names[i] if i < len(names) and names[i] else None,
            "numeric": nums[i] if i < len(nums) and nums[i] else None,
        })
    info = info if isinstance(info, dict) else {}
    return {
        "network_type": info.get("data_network_type") or info.get("network_type") or "unknown",
        "sim_state": info.get("sim_state", "unknown"),
        "sim_operators": operators,
        "deviceinfo": info or None,
    }


def get_disk_info():
    try:
        usage = shutil.disk_usage(os.path.expanduser("~"))
        return {
            "total_gb": round(usage.total / (1024**3), 2),
            "used_gb": round(usage.used / (1024**3), 2),
            "free_gb": round(usage.free / (1024**3), 2),
            "free_pct": round(usage.free / usage.total * 100, 1),
        }
    except Exception:
        return {}


def acquire_wakelock():
    """Hold a Termux wakelock so the CPU does not sleep with the screen off."""
    rc, _, _ = run_cmd(["termux-wake-lock"], timeout=5)
    return rc == 0


def get_inbound_sms(limit=10):
    limit = max(1, min(int(limit), 100))
    rc, out, _ = run_cmd(["termux-sms-list", "-l", str(limit), "-t", "inbox"], timeout=10)
    if rc == 0 and out:
        try:
            data = json.loads(out)
            return data if isinstance(data, list) else []
        except Exception:
            pass
    return []


# ---------------------------------------------------------------------------
# Reliability: circuit breakers and the thermal / battery guard
# ---------------------------------------------------------------------------

def _float_env(name, default):
    try:
        return float(os.environ.get(name, default))
    except ValueError:
        return float(default)


class Breaker:
    """Circuit breaker with exponential backoff for one outbound dependency.

    Closed: calls go through. After a failure the breaker opens for initial_s, doubling per
    consecutive failure up to max_s; while open, allow() is False so callers fail fast instead
    of waiting out a timeout. When the wait ends one caller gets through (half-open); success
    closes the breaker, failure re-opens it for the next, longer delay. Thread-safe.
    """

    def __init__(self, name, initial_s=2.0, max_s=300.0, clock=time.monotonic):
        if initial_s <= 0 or max_s < initial_s:
            raise ValueError("need 0 < initial_s <= max_s")
        self.name = name
        self.initial_s = initial_s
        self.max_s = max_s
        self._clock = clock
        self._lock = threading.Lock()
        self.failures = 0
        self.open_until = 0.0
        self.last_error = None
        self.last_ok = None
        self._probing = False

    def _delay(self):
        return min(self.max_s, self.initial_s * (2 ** max(0, self.failures - 1)))

    def allow(self):
        with self._lock:
            if self.failures == 0:
                return True
            if self._clock() < self.open_until or self._probing:
                return False
            self._probing = True  # half-open: one trial call
            return True

    def success(self):
        with self._lock:
            self.failures = 0
            self.open_until = 0.0
            self.last_error = None
            self.last_ok = self._clock()
            self._probing = False

    def failure(self, error, retry_after_s=None):
        """Record a failure. retry_after_s (e.g. a dependency's Retry-After) extends the wait."""
        with self._lock:
            self.failures += 1
            wait = self._delay()
            if retry_after_s is not None:
                wait = max(wait, min(float(retry_after_s), self.max_s))
            self.open_until = self._clock() + wait
            self.last_error = str(error)[:200]
            self._probing = False

    def release(self):
        """End a half-open trial that made no call (nothing to send); state is unchanged."""
        with self._lock:
            self._probing = False

    def retry_after(self):
        """Seconds until the next call may go through (0 when closed)."""
        with self._lock:
            if self.failures == 0:
                return 0
            return max(0, int(self.open_until - self._clock() + 0.999))

    def snapshot(self):
        retry = self.retry_after()
        with self._lock:
            state = "closed" if self.failures == 0 else ("open" if retry > 0 else "half_open")
            return {
                "state": state,
                "consecutive_failures": self.failures,
                "retry_in_s": retry,
                "last_error": self.last_error,
                "last_ok_age_s": None if self.last_ok is None else int(self._clock() - self.last_ok),
            }


REFLEXIVE_BREAKER = Breaker("reflexive", initial_s=2.0, max_s=120.0)
SYNC_BREAKER = Breaker("inbound_sync", initial_s=5.0, max_s=600.0)


def _retry_after_header(err):
    try:
        value = err.headers.get("Retry-After") if getattr(err, "headers", None) else None
        return float(value) if value is not None else None
    except (TypeError, ValueError):
        return None


class EdgeGuard:
    """Thermal / battery guardrails for on-device inference, from termux-battery-status.

    Same thresholds and hysteresis as the Jarvis app's PowerGuard: "block" at block_temp_c or
    at <= low_battery_pct while not charging (holds until resume_temp_c / resume_battery_pct or
    charging); "throttle" (reported only) at throttle_temp_c. Unknown readings never block.
    """

    def __init__(self, throttle_temp_c=40.0, block_temp_c=45.0, resume_temp_c=42.0,
                 low_battery_pct=15, resume_battery_pct=20):
        if not resume_temp_c < block_temp_c or resume_battery_pct < low_battery_pct:
            raise ValueError("resume thresholds must sit inside the block thresholds")
        self.throttle_temp_c = throttle_temp_c
        self.block_temp_c = block_temp_c
        self.resume_temp_c = resume_temp_c
        self.low_battery_pct = low_battery_pct
        self.resume_battery_pct = resume_battery_pct
        self._lock = threading.Lock()
        self._hot = False
        self._low = False

    @classmethod
    def from_env(cls):
        return cls(
            throttle_temp_c=_float_env("EDGE_THROTTLE_TEMP_C", 40),
            block_temp_c=_float_env("EDGE_BLOCK_TEMP_C", 45),
            resume_temp_c=_float_env("EDGE_RESUME_TEMP_C", 42),
            low_battery_pct=_float_env("EDGE_LOW_BATTERY_PCT", 15),
            resume_battery_pct=_float_env("EDGE_RESUME_BATTERY_PCT", 20),
        )

    @staticmethod
    def _num(value):
        if isinstance(value, bool):
            return None
        try:
            return float(value)
        except (TypeError, ValueError):
            return None

    @staticmethod
    def _charging(bat):
        plugged = str(bat.get("plugged") or "").upper()
        status = str(bat.get("status") or "").upper()
        if plugged.startswith("PLUGGED") or status in ("CHARGING", "FULL"):
            return True
        if plugged == "UNPLUGGED" or status in ("DISCHARGING", "NOT_CHARGING"):
            return False
        return None

    def evaluate(self, bat):
        bat = bat if isinstance(bat, dict) else {}
        temp = self._num(bat.get("temperature"))
        pct = self._num(bat.get("percentage"))
        charging = self._charging(bat)
        block, throttle = [], []
        with self._lock:
            if temp is None:
                self._hot = False
            elif temp >= self.block_temp_c:
                self._hot = True
            elif self._hot and temp <= self.resume_temp_c:
                self._hot = False
            if pct is None or charging is not False:
                self._low = False
            elif pct <= self.low_battery_pct:
                self._low = True
            elif self._low and pct >= self.resume_battery_pct:
                self._low = False
            hot, low = self._hot, self._low
        if hot:
            block.append(f"battery temperature {temp:.1f}C (blocks at {self.block_temp_c:g}, "
                         f"resumes at {self.resume_temp_c:g})")
        elif temp is not None and temp >= self.throttle_temp_c:
            throttle.append(f"battery temperature {temp:.1f}C")
        if low:
            block.append(f"battery {pct:g}% and not charging")
        level = "block" if block else ("throttle" if throttle else "ok")
        return {
            "level": level,
            "local_inference_allowed": level != "block",
            "reasons": block or throttle,
            "readings": {"battery_temp_c": temp, "battery_pct": pct, "charging": charging},
        }


EDGE_GUARD = EdgeGuard.from_env()
_BATTERY_CACHE = {"at": None, "value": None}
_BATTERY_CACHE_LOCK = threading.Lock()
BATTERY_CACHE_S = 30.0


def cached_battery(clock=time.monotonic):
    """termux-battery-status costs a termux-api round trip; the guard reuses a 30 s old reading."""
    with _BATTERY_CACHE_LOCK:
        now = clock()
        at = _BATTERY_CACHE["at"]
        if at is None or now - at >= BATTERY_CACHE_S or _BATTERY_CACHE["value"] is None:
            _BATTERY_CACHE["value"] = get_battery()
            _BATTERY_CACHE["at"] = now
        return _BATTERY_CACHE["value"]


def guard_decision():
    return EDGE_GUARD.evaluate(cached_battery())


class ClientWatch:
    """Notices a client hanging up while its handler thread waits on Jarvis, and aborts that
    call so neither the thread nor Jarvis keeps working for nobody.

    Before this, a client that gave up (its own timeout, Ctrl-C, Wi-Fi gone) kept the handler
    thread blocked for up to REFLEXIVE_TIMEOUT and Jarvis generating a reply nobody would read,
    holding its one model slot. With the watch, a helper thread polls the client socket every
    POLL_S; on end-of-stream or a reset it shuts the upstream socket down, which wakes the
    blocked read in the handler thread at once.

    Used as `with ClientWatch(sock) as watch:` around the call; the HTTP connection to Jarvis is
    registered by _TrackedHTTPConnection, found through the current thread. A client that only
    half-closes (shutdown(SHUT_WR)) after its request looks gone too; HTTP clients do not do that.
    """

    POLL_S = 0.1
    ATTR = "pixel_gateway_client_watch"

    def __init__(self, client_sock):
        self._client = client_sock
        self._upstream = []
        self._lock = threading.Lock()
        self._done = threading.Event()
        self._thread = None
        self.gone = False

    @classmethod
    def current(cls):
        return getattr(threading.current_thread(), cls.ATTR, None)

    def __enter__(self):
        setattr(threading.current_thread(), self.ATTR, self)
        self._thread = threading.Thread(target=self._watch, name="client-watch", daemon=True)
        self._thread.start()
        return self

    def __exit__(self, *exc):
        self._done.set()
        setattr(threading.current_thread(), self.ATTR, None)
        self._thread.join(timeout=1.0)
        return False

    def client_gone(self):
        """True once the client has closed or reset its end. Never blocks, never consumes."""
        try:
            fd = self._client.fileno()
            if fd < 0:
                return True
            if hasattr(select, "poll"):
                p = select.poll()
                p.register(fd, select.POLLIN)
                if not p.poll(0):
                    return False
            elif not select.select([self._client], [], [], 0)[0]:
                return False
            return self._client.recv(1, socket.MSG_PEEK) == b""
        except (BlockingIOError, InterruptedError, socket.timeout):
            return False
        except (OSError, ValueError):
            return True

    def track(self, upstream_sock):
        with self._lock:
            self._upstream.append(upstream_sock)
            gone = self.gone
        if gone:
            _shut(upstream_sock)

    def _watch(self):
        while not self._done.wait(self.POLL_S):
            if self.client_gone():
                with self._lock:
                    self.gone = True
                    upstream = list(self._upstream)
                for sock in upstream:
                    _shut(sock)
                return


def _shut(sock):
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass


class _TrackedHTTPConnection(http.client.HTTPConnection):
    """An HTTPConnection that registers its socket with the thread's ClientWatch, if any."""

    def connect(self):
        super().connect()
        watch = ClientWatch.current()
        if watch is not None:
            watch.track(self.sock)


class _TrackedHTTPHandler(urllib.request.HTTPHandler):
    def http_open(self, req):
        return self.do_open(_TrackedHTTPConnection, req)


def install_upstream_tracking():
    """Route urllib's plain-HTTP calls through _TrackedHTTPConnection. Outside a ClientWatch it
    behaves exactly like the stock handler. Done in make_server, so the call to Jarvis stays a
    plain urllib.request.urlopen."""
    urllib.request.install_opener(urllib.request.build_opener(_TrackedHTTPHandler))


def query_reflexive_model(prompt):
    """Forward to the on-device reflexive model (REFLEXIVE_URL, port 9090).

    Returns None (caller uses the rule-based reply) when the guard blocks local inference,
    when the breaker is open, or when the call fails. A call aborted because the client hung up
    (ClientWatch) is not a Jarvis failure: the breaker is released, not tripped.
    """
    if not guard_decision()["local_inference_allowed"]:
        return None
    if not REFLEXIVE_BREAKER.allow():
        return None
    try:
        url = f"{REFLEXIVE_URL.rstrip('/')}/v1/chat/completions"
        payload = json.dumps({
            "model": "gemma-2b",
            "messages": [{"role": "user", "content": prompt}],
            "max_tokens": 512,
        }).encode("utf-8")
        req = urllib.request.Request(url, data=payload, headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=REFLEXIVE_TIMEOUT) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        REFLEXIVE_BREAKER.success()
        choices = data.get("choices", []) if isinstance(data, dict) else []
        if choices:
            return choices[0].get("message", {}).get("content", "")
    except urllib.error.HTTPError as e:
        # 503 + Retry-After is Jarvis saying "model not loaded" or "too hot": wait that long.
        REFLEXIVE_BREAKER.failure(f"HTTP {e.code}", retry_after_s=_retry_after_header(e))
    except Exception as e:
        watch = ClientWatch.current()
        if watch is not None and watch.gone:
            REFLEXIVE_BREAKER.release()  # we hung up on Jarvis, not the other way round
        else:
            REFLEXIVE_BREAKER.failure(e)
    return None


def health_details():
    """Guard + dependency state for authorized /health callers."""
    guard = guard_decision()
    deps = {"reflexive": REFLEXIVE_BREAKER.snapshot(), "inbound_sync": SYNC_BREAKER.snapshot()}
    return {
        # The gateway always answers (rule-based fallback); degraded means the reflexive model
        # cannot be used right now.
        "degraded": guard["level"] == "block" or deps["reflexive"]["state"] == "open",
        "guard": guard,
        "dependencies": deps,
    }


def stream_requested(body):
    """OpenAI's "stream": true / false; null or absent is false. Anything else is a 400: a
    client sending "stream": "yes" used to get plain JSON it could not parse as events."""
    value = body.get("stream")
    if value is None or isinstance(value, bool):
        return bool(value)
    raise Invalid("'stream' must be true or false")


def completion_chunks(cid, created, model, reply):
    """The chat.completion.chunk events for a reply that is already complete: the role and the
    whole text in one delta, then an empty delta with finish_reason "stop"."""
    base = {"id": cid, "object": "chat.completion.chunk", "created": created, "model": model}
    return [
        {**base, "choices": [{"index": 0, "delta": {"role": "assistant", "content": reply},
                              "finish_reason": None}]},
        {**base, "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]},
    ]


def edge_agent_reply(message):
    """Rule-based fallback when the reflexive model is absent."""
    msg_lower = message.lower().strip()
    bat = get_battery()

    if any(k in msg_lower for k in ["battery", "charge", "power"]):
        return (f"Pixel 8 Pro Battery: {bat.get('percentage', '?')}% | Status: {bat.get('status', '?')} | "
                f"Health: {bat.get('health', '?')} | Temp: {bat.get('temperature', '?')}°C")

    if any(k in msg_lower for k in ["telemetry", "status", "health", "system"]):
        disk = get_disk_info()
        uptime = int(time.time() - START_TIME)
        return (f"Pixel 8 Pro (GrapheneOS) Edge Node Online. Uptime: {uptime}s. "
                f"Battery: {bat.get('percentage', '?')}%. Storage free: {disk.get('free_gb', '?')} GB.")

    if any(k in msg_lower for k in ["camera", "snap", "photo"]):
        return "Edge Camera ready. Actuate via POST /actuate/camera with {'camera_id': 0}."

    if any(k in msg_lower for k in ["sms", "text", "cellular"]):
        return "Cellular SMS ready. Actuate via POST /actuate/sms with {'to': '<number>', 'message': '<text>'}."

    return f"pixel-8-alpha edge node acknowledged: '{message[:100]}'. Local hardware responsive."


# ---------------------------------------------------------------------------
# Validation
# ---------------------------------------------------------------------------

class Invalid(ValueError):
    pass


def validate_number(value):
    if not isinstance(value, str):
        raise Invalid("'to' must be a string")
    num = PHONE_STRIP_RE.sub("", value.strip())
    if not PHONE_RE.match(num):
        raise Invalid("'to' must be a phone number: optional +, then 3 to 15 digits")
    return num


def validate_sms_text(value):
    if not isinstance(value, str):
        raise Invalid("'message' must be a string")
    text = value.strip()
    if not text:
        raise Invalid("'message' is required")
    if len(text) > SMS_MAX_LEN:
        raise Invalid(f"'message' longer than {SMS_MAX_LEN} characters")
    if "\x00" in text:
        raise Invalid("'message' contains a NUL byte")
    return text


def validate_camera_id(value):
    if isinstance(value, int) and not isinstance(value, bool):
        cid = value
    elif isinstance(value, str) and re.fullmatch(r"[0-9]", value.strip()):
        cid = int(value.strip())
    else:
        raise Invalid("'camera_id' must be an integer 0-9")
    if not 0 <= cid <= 9:
        raise Invalid("'camera_id' must be an integer 0-9")
    return cid


def validate_camera_path(value):
    if value is None:
        value = DEFAULT_CAMERA_PATH
    if not isinstance(value, str) or not value.strip():
        raise Invalid("'output_path' must be a string")
    path = os.path.expanduser(value.strip())
    if not os.path.isabs(path):
        raise Invalid("'output_path' must be absolute")
    name = os.path.basename(path)
    if not CAMERA_NAME_RE.match(name):
        raise Invalid("'output_path' file name must be [A-Za-z0-9._-] ending .jpg or .jpeg")
    if os.path.islink(path):
        raise Invalid("'output_path' must not be a symlink")
    parent = os.path.realpath(os.path.dirname(path))
    if parent not in camera_dirs():
        raise Invalid("'output_path' must be directly inside one of CAMERA_DIRS")
    return os.path.join(parent, name)


def validate_vibrate_ms(value):
    if isinstance(value, bool):
        raise Invalid("'duration_ms' must be an integer")
    try:
        ms = int(value)
    except (TypeError, ValueError):
        raise Invalid("'duration_ms' must be an integer")
    if isinstance(value, float) and value != ms:
        raise Invalid("'duration_ms' must be an integer")
    if not 1 <= ms <= VIBRATE_MAX_MS:
        raise Invalid(f"'duration_ms' must be 1-{VIBRATE_MAX_MS}")
    return ms


def prompt_from_messages(messages):
    if not isinstance(messages, list):
        raise Invalid("'messages' must be a list")
    if not messages:
        return "ping"
    last = messages[-1]
    if not isinstance(last, dict):
        raise Invalid("'messages' entries must be objects")
    content = last.get("content", "")
    if isinstance(content, str):
        return content
    if isinstance(content, list):  # OpenAI multi-part content
        return " ".join(p.get("text", "") for p in content
                        if isinstance(p, dict) and isinstance(p.get("text"), str))
    raise Invalid("'content' must be a string or a list of parts")


class RateLimiter:
    """Sliding one-minute window. limit <= 0 disables."""

    def __init__(self, limit, window=60.0, clock=time.monotonic):
        self.limit = limit
        self.window = window
        self.clock = clock
        self.hits = []
        self.lock = threading.Lock()

    def allow(self):
        if self.limit <= 0:
            return True
        with self.lock:
            now = self.clock()
            self.hits = [t for t in self.hits if now - t < self.window]
            if len(self.hits) >= self.limit:
                return False
            self.hits.append(now)
            return True


SMS_LIMITER = RateLimiter(SMS_RATE_PER_MIN)


# ---------------------------------------------------------------------------
# HTTP
# ---------------------------------------------------------------------------

def _reject_constant(name):
    """json.loads accepts NaN / Infinity / -Infinity, which are not JSON; refuse them (400)."""
    raise ValueError(f"{name} is not valid JSON")


class GatewayHandler(http.server.BaseHTTPRequestHandler):
    server_version = "pixel-agent-v2"
    sys_version = ""
    # StreamRequestHandler applies this as the socket timeout, so a stalled client is dropped.
    timeout = REQUEST_TIMEOUT

    def _send_json(self, status_code, data, headers=None):
        body = json.dumps(data, indent=2).encode("utf-8")
        self.send_response(status_code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Content-Type-Options", "nosniff")
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _send_sse(self, events):
        """Server-sent events for "stream": true: each event as `data: <json>`, then [DONE].
        The whole reply is known before the first byte, so the length is exact and the
        connection closes after it (HTTP/1.0)."""
        lines = [f"data: {json.dumps(e)}\n\n" for e in events] + ["data: [DONE]\n\n"]
        body = "".join(lines).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(body)

    def _send_text(self, status_code, text):
        body = text.encode("utf-8")
        self.send_response(status_code)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(body)

    # -- contract -----------------------------------------------------------

    def _allowed_hosts(self):
        bound, port = self.server.server_address[:2]
        allowed = {f"127.0.0.1:{port}", f"localhost:{port}", f"[::1]:{port}"}
        if bound and not is_loopback(bound) and bound not in ("0.0.0.0", "::"):
            allowed.add(f"[{bound}]:{port}" if ":" in bound else f"{bound}:{port}")
        allowed.update(h.lower() for h in _csv_env("GATEWAY_ALLOWED_HOSTS"))
        return allowed

    def _guard(self, path):
        """Apply the contract. True = proceed; False = an error was already sent."""
        host = (self.headers.get("Host") or "").strip().lower()
        if host not in self._allowed_hosts():
            self._send_json(403, {"status": "error", "error": "forbidden: Host header not allowed"})
            return False
        origin = self.headers.get("Origin")
        if origin is not None:
            o = origin.strip().lower()
            if o != f"http://{host}" and o not in {x.lower() for x in _csv_env("GATEWAY_ALLOWED_ORIGINS")}:
                self._send_json(403, {"status": "error", "error": "forbidden: cross-origin request"})
                return False
        if self.command == "POST":
            ctype = (self.headers.get("Content-Type") or "").split(";")[0].strip().lower()
            if ctype != "application/json":
                self._send_json(415, {"status": "error", "error": "Content-Type must be application/json"})
                return False
        token = gateway_token()
        if token and not (self.command == "GET" and path in PUBLIC_GET_PATHS):
            if not token_matches(self.headers.get("Authorization"), token):
                # RFC 6750: say which scheme is expected. Never echo the supplied value.
                self._send_json(401, {"status": "error", "error": "unauthorized: missing or invalid bearer token"},
                                headers={"WWW-Authenticate": 'Bearer realm="pixel-gateway"'})
                return False
        return True

    def _read_body(self):
        """Returns (ok, dict). On failure the error has been sent."""
        if self.headers.get("Transfer-Encoding"):
            # http.server does not decode chunked bodies: the body used to be read as empty
            # ({}), so e.g. /chat answered a message nobody sent. Require a Content-Length.
            self.close_connection = True
            self._send_json(411, {"status": "error", "error": "Content-Length required (chunked bodies are not supported)"})
            return False, None
        raw = self.headers.get("Content-Length")
        try:
            length = int(raw) if raw is not None else 0
        except ValueError:
            self._send_json(400, {"status": "error", "error": "invalid Content-Length"})
            return False, None
        if length < 0:
            self._send_json(400, {"status": "error", "error": "invalid Content-Length"})
            return False, None
        if length > MAX_BODY:
            self._send_json(413, {"status": "error", "error": f"body larger than {MAX_BODY} bytes"})
            return False, None
        try:
            data = self.rfile.read(length) if length else b""
        except (socket.timeout, TimeoutError, ConnectionError):
            # Client stalled or vanished mid-body: drop the connection, free the thread.
            self.close_connection = True
            return False, None
        if len(data) < length:
            self.close_connection = True
            self._send_json(400, {"status": "error", "error": "body shorter than Content-Length"})
            return False, None
        if not data.strip():
            return True, {}
        try:
            body = json.loads(data.decode("utf-8"), parse_constant=_reject_constant)
        except Exception:
            self._send_json(400, {"status": "error", "error": "invalid json"})
            return False, None
        if not isinstance(body, dict):
            self._send_json(400, {"status": "error", "error": "body must be a JSON object"})
            return False, None
        return True, body

    # -- verbs --------------------------------------------------------------

    def do_OPTIONS(self):
        # No CORS: browsers get no Access-Control-Allow-* headers, so cross-origin preflights fail.
        self.send_response(204)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_PUT(self):
        self._send_json(405, {"status": "error", "error": "method not allowed"})

    do_DELETE = do_PUT
    do_PATCH = do_PUT

    def do_GET(self):
        path = urllib.parse.urlsplit(self.path).path.rstrip("/")
        if not self._guard(path):
            return
        if path == "":
            return self._send_text(200, "pixel-agent-v2 ok\n")

        if path == "/health":
            # Open route. With auth on, an unauthenticated caller gets liveness + auth mode only;
            # device readings (battery, storage, uptime) need the token like /telemetry does.
            token = gateway_token()
            health = {
                "status": "ok",
                "agent": "pixel-8-alpha",
                "capabilities": ["chat", "telemetry", "camera", "sms", "sms_inbox", "torch", "vibrate"],
                "auth": "bearer" if token else "off",
            }
            if not token or token_matches(self.headers.get("Authorization"), token):
                bat = get_battery()
                health.update({
                    "device": "Pixel 8 Pro",
                    "os": "GrapheneOS (Android ARM64)",
                    "uptime_seconds": int(time.time() - START_TIME),
                    "battery": {k: bat.get(k) for k in ("percentage", "health", "temperature", "status")},
                    "storage": get_disk_info(),
                })
                health.update(health_details())
            return self._send_json(200, health)

        if path == "/telemetry":
            return self._send_json(200, {
                "timestamp": time.time(),
                "agent": "pixel-8-alpha",
                "device": "Pixel 8 Pro",
                "uptime_seconds": int(time.time() - START_TIME),
                "battery": get_battery(),
                "telephony": get_telephony(),
                "storage": get_disk_info(),
            })

        if path in ("/inbound/sms", "/sms/inbox"):
            messages = get_inbound_sms(limit=20)
            return self._send_json(200, {"inbox_count": len(messages), "messages": messages})

        return self._send_json(404, {"error": "endpoint not found"})

    def do_POST(self):
        path = urllib.parse.urlsplit(self.path).path.rstrip("/")
        if not self._guard(path):
            return
        ok, body = self._read_body()
        if not ok:
            return
        try:
            return self._route_post(path, body)
        except Invalid as e:
            return self._send_json(400, {"status": "error", "error": str(e)})

    def _route_post(self, path, body):
        if path == "/inbound/sync":
            target = INBOUND_SYNC_URL
            asked = body.get("target_url")
            # The fork let the caller pick target_url: an open relay for the SMS inbox (2FA
            # codes included). The target is operator config only.
            if asked is not None and asked != target:
                raise Invalid("target_url is fixed by INBOUND_SYNC_URL on the phone")
            if not SYNC_BREAKER.allow():
                # Target unreachable recently (Tailscale / Wi-Fi down): fail fast with a hint
                # instead of a 5 s timeout per message.
                retry = max(1, SYNC_BREAKER.retry_after())
                return self._send_json(503, {"status": "unavailable", "synced": 0, "failed": 0,
                                             "target": target, "retry_after_s": retry,
                                             "error": SYNC_BREAKER.last_error},
                                       headers={"Retry-After": str(retry)})
            synced = 0
            failed = 0
            skipped = 0
            unreachable = None
            reached = False
            for m in get_inbound_sms(limit=10):
                if not isinstance(m, dict):
                    continue
                sender = m.get("number") or m.get("address") or m.get("sender") or m.get("from")
                text = m.get("body") or m.get("message")
                if not sender or not text:
                    continue
                if unreachable is not None:
                    skipped += 1
                    continue
                try:
                    req = urllib.request.Request(
                        target,
                        data=json.dumps({"From": sender, "Body": text}).encode("utf-8"),
                        headers={"Content-Type": "application/json"},
                    )
                    with urllib.request.urlopen(req, timeout=5) as resp:
                        reached = True
                        if resp.status in (200, 201):
                            synced += 1
                        else:
                            failed += 1
                except urllib.error.HTTPError:
                    reached = True  # the target answered; this message was refused
                    failed += 1
                except Exception as e:
                    # Connection refused / timeout / DNS: the rest would fail the same way.
                    unreachable = e
                    failed += 1
            if unreachable is not None:
                SYNC_BREAKER.failure(unreachable)
            elif reached:
                SYNC_BREAKER.success()
            else:
                SYNC_BREAKER.release()  # nothing was sent: no evidence either way
            failed += skipped
            status = "ok" if failed == 0 else ("partial" if synced else "error")
            body = {"status": status, "synced": synced, "failed": failed, "target": target}
            if unreachable is not None:
                body["error"] = f"target unreachable: {str(unreachable)[:200]}"
                body["retry_after_s"] = max(1, SYNC_BREAKER.retry_after())
            return self._send_json(200 if failed == 0 else 502, body)

        if path == "/chat":
            msg = body.get("message", "")
            if not isinstance(msg, str) or not msg.strip():
                raise Invalid("missing message")
            msg = msg.strip()
            reply = self._reflexive_unless_gone(msg)
            if reply is self.CLIENT_GONE:
                return None
            return self._send_json(200, {"reply": reply or edge_agent_reply(msg)})

        if path == "/v1/chat/completions":
            stream = stream_requested(body)  # checked first: a bad value never costs a model call
            last_prompt = prompt_from_messages(body.get("messages", []))
            reply = self._reflexive_unless_gone(last_prompt)
            if reply is self.CLIENT_GONE:
                return None
            reply = reply or edge_agent_reply(last_prompt)
            model = body.get("model")
            if not isinstance(model, str) or not model or len(model) > 128:
                model = "pixel-8/edge"
            created = int(time.time())
            cid = f"chatcmpl-pixel8-{created}"
            if stream:
                return self._send_sse(completion_chunks(cid, created, model, reply))
            p_tok, c_tok = len(last_prompt.split()), len(reply.split())
            return self._send_json(200, {
                "id": cid,
                "object": "chat.completion",
                "created": created,
                "model": model,
                "choices": [{
                    "index": 0,
                    "message": {"role": "assistant", "content": reply},
                    "finish_reason": "stop",
                }],
                "usage": {"prompt_tokens": p_tok, "completion_tokens": c_tok, "total_tokens": p_tok + c_tok},
            })

        if path == "/actuate/sms":
            if not body.get("to") or not body.get("message"):
                raise Invalid("both 'to' and 'message' are required")
            recipient = validate_number(body.get("to"))
            text = validate_sms_text(body.get("message"))
            if not SMS_LIMITER.allow():
                return self._send_json(429, {"status": "error", "error": "sms rate limit exceeded"})
            # `--` ends getopts in termux-sms-send so a message starting with "-" stays text.
            rc, _, stderr = run_cmd(["termux-sms-send", "-n", recipient, "--", text], timeout=15)
            if rc == 0:
                return self._send_json(200, {
                    "status": "sent",
                    "to": recipient,
                    "message_length": len(text),
                    "timestamp": time.time(),
                })
            return self._send_json(500, {"status": "error", "error": stderr or "failed to send sms"})

        if path == "/actuate/camera":
            cid = validate_camera_id(body.get("camera_id", 0))
            out_path = validate_camera_path(body.get("output_path"))
            # Fork fix kept: clear the stale file, then poll, since the capture lands async.
            if os.path.exists(out_path):
                try:
                    os.remove(out_path)
                except Exception:
                    pass
            rc, _, stderr = run_cmd(["termux-camera-photo", "-c", str(cid), out_path], timeout=15)
            size = 0
            for _ in range(30):
                if os.path.exists(out_path) and os.path.getsize(out_path) > 0:
                    size = os.path.getsize(out_path)
                    break
                time.sleep(0.1)
            if size > 0:
                return self._send_json(200, {
                    "status": "captured",
                    "camera_id": str(cid),
                    "output_path": out_path,
                    "bytes": size,
                    "timestamp": time.time(),
                })
            return self._send_json(500, {"status": "error", "error": stderr or "camera capture failed"})

        if path == "/actuate/torch":
            enabled = body.get("enabled", True)
            if not isinstance(enabled, bool):
                raise Invalid("'enabled' must be true or false")
            state = "on" if enabled else "off"
            rc, _, stderr = run_cmd(["termux-torch", state], timeout=5)
            if rc != 0:
                return self._send_json(500, {"status": "error", "error": stderr or "torch failed"})
            return self._send_json(200, {"status": "ok", "torch": state})

        if path == "/actuate/vibrate":
            ms = validate_vibrate_ms(body.get("duration_ms", 300))
            rc, _, stderr = run_cmd(["termux-vibrate", "-d", str(ms)], timeout=5)
            if rc != 0:
                return self._send_json(500, {"status": "error", "error": stderr or "vibrate failed"})
            return self._send_json(200, {"status": "ok", "duration_ms": ms})

        return self._send_json(404, {"error": "endpoint not found"})

    CLIENT_GONE = object()

    def _reflexive_unless_gone(self, prompt):
        """query_reflexive_model under a ClientWatch. CLIENT_GONE when the client hung up while
        Jarvis was working: nothing is sent and the connection closes."""
        with ClientWatch(self.connection) as watch:
            reply = query_reflexive_model(prompt)
        if watch.gone:
            self.close_connection = True
            self.log_message('"%s" client hung up while Jarvis was working; call aborted',
                             self.requestline)
            return self.CLIENT_GONE
        return reply

    def log_message(self, fmt, *args):
        sys.stderr.write(f"pixel-gateway: {self.address_string()} {fmt % args}\n")
        sys.stderr.flush()


# A write to a client that already hung up raises one of these; it is not a server error.
CLIENT_GONE_ERRORS = (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError)


class GatewayServer(http.server.ThreadingHTTPServer):
    """ThreadingHTTPServer with a connection cap: at most max_connections handler threads.

    The stock server starts a thread per accepted connection with no limit, so a flood of
    connections (or many slow clients, each allowed GATEWAY_TIMEOUT per read) grew threads and
    memory on the phone without bound. A connection over the cap is closed on accept.
    """

    daemon_threads = True

    def __init__(self, *args, max_connections=None, **kwargs):
        self.max_connections = max_connections or MAX_CONNECTIONS
        self.active_connections = 0
        self.refused_connections = 0
        self._count_lock = threading.Lock()
        super().__init__(*args, **kwargs)

    def process_request(self, request, client_address):
        with self._count_lock:
            full = self.active_connections >= self.max_connections
            if full:
                self.refused_connections += 1
            else:
                self.active_connections += 1
        if full:
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except BaseException:
            self._release()  # the thread never started
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self._release()

    def _release(self):
        with self._count_lock:
            self.active_connections -= 1

    def handle_error(self, request, client_address):
        exc = sys.exc_info()[1]
        if isinstance(exc, CLIENT_GONE_ERRORS):
            sys.stderr.write(f"pixel-gateway: {client_address[0]} hung up before the reply was "
                             f"sent ({type(exc).__name__})\n")
            return
        super().handle_error(request, client_address)


class GatewayServer6(GatewayServer):
    address_family = socket.AF_INET6


def make_server(host=None, port=None):
    """Bind host (default BIND_HOST). An IPv6 literal such as ::1 or [::1] gets an AF_INET6
    socket; the stock server is AF_INET only and crashed on BIND_HOST=::1."""
    host = (host or BIND_HOST).strip()
    port = PORT if port is None else port
    install_upstream_tracking()
    if ":" in host:
        return GatewayServer6((host.strip("[]"), port), GatewayHandler)
    return GatewayServer((host, port), GatewayHandler)


def main():
    if os.environ.get("GATEWAY_WAKELOCK", "1") != "0":
        acquire_wakelock()
    refusal = bind_refusal(BIND_HOST, gateway_token())
    if refusal:
        print(f"error: {refusal}", file=sys.stderr)
        sys.exit(2)
    if not is_loopback(BIND_HOST):
        print(f"WARNING: binding {BIND_HOST}: the gateway (SMS send, inbox read) is reachable off-device "
              f"(token required on every route but GET / and /health). adb forward only needs 127.0.0.1.",
              file=sys.stderr)
    if not gateway_token():
        print(f"note: no GATEWAY_TOKEN and no token file at {gateway_token_file()}; "
              "any local process or app on the phone can call every route.",
              file=sys.stderr)
    httpd = make_server()
    print(f"Pixel Edge Gateway listening on http://{BIND_HOST}:{PORT} (REFLEXIVE_URL={REFLEXIVE_URL})",
          file=sys.stderr)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down Pixel Edge Gateway...", file=sys.stderr)
        httpd.server_close()


if __name__ == "__main__":
    main()
