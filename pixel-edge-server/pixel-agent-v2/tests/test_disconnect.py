"""Client-disconnect cleanup in server.py: a client that hangs up, stalls or floods the gateway
must never leak a handler thread, keep Jarvis generating for nobody, or trip the reflexive
breaker.

Runs the real HTTP server against SlowJarvis, a raw-socket upstream that holds each request for
a while and records whether the gateway hung up on it first.
"""

import json
import random
import socket
import threading
import time

import pytest

from contracts_support import battery_status
from test_server import FakeCmds, load_module

CHAT = ("/chat", {"message": "hi"})
STREAM = ("/v1/chat/completions", {"stream": True, "messages": [{"role": "user", "content": "hi"}]})
REPLY = {"choices": [{"message": {"role": "assistant", "content": "from jarvis"}}]}


class SlowJarvis:
    """Answers each request after `delay` seconds, unless the caller hangs up first."""

    def __init__(self, delay):
        self.delay = delay
        self.lock = threading.Lock()
        self.opened = 0
        self.answered = 0
        self.hung_up = []  # monotonic times at which the gateway hung up mid-request
        self.got_request = threading.Event()
        self.sock = socket.create_server(("127.0.0.1", 0))
        self.url = f"http://127.0.0.1:{self.sock.getsockname()[1]}"
        threading.Thread(target=self._accept, daemon=True).start()

    def _accept(self):
        while True:
            try:
                conn, _ = self.sock.accept()
            except OSError:
                return
            threading.Thread(target=self._serve, args=(conn,), daemon=True).start()

    def _serve(self, conn):
        with conn:
            with self.lock:
                self.opened += 1
            data = b""
            conn.settimeout(5)
            try:
                while b"\r\n\r\n" not in data:
                    chunk = conn.recv(65536)
                    if not chunk:
                        return
                    data += chunk
                head, _, body = data.partition(b"\r\n\r\n")
                length = next(int(line.split(b":")[1]) for line in head.split(b"\r\n")
                              if line.lower().startswith(b"content-length:"))
                while len(body) < length:
                    body += conn.recv(65536)
            except OSError:
                return
            self.got_request.set()
            conn.settimeout(self.delay)
            try:
                if conn.recv(1) == b"":
                    with self.lock:
                        self.hung_up.append(time.monotonic())
                    return
            except socket.timeout:
                pass
            except OSError:
                with self.lock:
                    self.hung_up.append(time.monotonic())
                return
            payload = json.dumps(REPLY).encode()
            try:
                conn.sendall(b"HTTP/1.0 200 OK\r\nContent-Type: application/json\r\n"
                             b"Content-Length: " + str(len(payload)).encode() + b"\r\n\r\n" + payload)
                with self.lock:
                    self.answered += 1
            except OSError:
                pass

    def close(self):
        self.sock.close()


@pytest.fixture
def live(monkeypatch, tmp_path):
    """server.py's real server with Jarvis replaced by a SlowJarvis (set .jarvis first)."""
    for var in ("GATEWAY_TOKEN", "GATEWAY_ALLOWED_HOSTS", "GATEWAY_ALLOWED_ORIGINS"):
        monkeypatch.delenv(var, raising=False)
    monkeypatch.setenv("GATEWAY_TOKEN_FILE", str(tmp_path / "no-such-token"))
    mod = load_module()
    mod.run_cmd = FakeCmds()
    mod.cached_battery = lambda clock=None: battery_status(30.0, 80, False)
    mod.REFLEXIVE_TIMEOUT = 10
    servers = []

    class Live:
        def start(self, jarvis_delay=10.0, max_connections=None, client_timeout=None):
            self.jarvis = SlowJarvis(jarvis_delay)
            mod.REFLEXIVE_URL = self.jarvis.url
            if client_timeout is not None:
                monkeypatch.setattr(mod.GatewayHandler, "timeout", client_timeout)
            self.httpd = mod.make_server("127.0.0.1", 0)
            if max_connections is not None:
                self.httpd.max_connections = max_connections
            self.port = self.httpd.server_address[1]
            servers.append(self)
            threading.Thread(target=self.httpd.serve_forever, kwargs={"poll_interval": 0.02},
                             daemon=True).start()
            return self

        def request_bytes(self, path, body):
            data = json.dumps(body).encode()
            return (f"POST {path} HTTP/1.1\r\nHost: 127.0.0.1:{self.port}\r\n"
                    f"Content-Type: application/json\r\nContent-Length: {len(data)}\r\n\r\n"
                    ).encode() + data

        def connect(self):
            return socket.create_connection(("127.0.0.1", self.port), timeout=5)

        def call(self, path, body, timeout=5):
            with self.connect() as c:
                c.settimeout(timeout)
                c.sendall(self.request_bytes(path, body))
                return read_all(c)

    lv = Live()
    lv.mod = mod
    yield lv
    for s in servers:
        s.httpd.shutdown()
        s.httpd.server_close()
        s.jarvis.close()


def read_all(c):
    out = b""
    try:
        while chunk := c.recv(65536):
            out += chunk
    except (socket.timeout, ConnectionError):
        pass
    return out


def wait_until(cond, within=3.0):
    deadline = time.monotonic() + within
    while time.monotonic() < deadline:
        if cond():
            return True
        time.sleep(0.01)
    return cond()


def gateway_threads():
    return sum(1 for t in threading.enumerate() if t.name.startswith(("Thread-", "client-watch")))


@pytest.mark.parametrize("path,body", [CHAT, STREAM], ids=["chat", "stream"])
def test_hanging_up_aborts_the_jarvis_call_and_frees_the_thread(live, capfd, path, body):
    lv = live.start(jarvis_delay=10.0)
    c = lv.connect()
    c.sendall(lv.request_bytes(path, body))
    assert lv.jarvis.got_request.wait(3)
    c.close()  # the client gives up while Jarvis is still generating
    hung_up = time.monotonic()

    # Before the fix the gateway waited out Jarvis (REFLEXIVE_TIMEOUT, here 10 s; 15 s live).
    assert wait_until(lambda: lv.jarvis.hung_up, within=3), "the call to Jarvis outlived the client"
    assert lv.jarvis.hung_up[0] - hung_up < 1.5
    assert wait_until(lambda: lv.httpd.active_connections == 0, within=2)
    assert lv.jarvis.answered == 0

    # Our hang-up is not a Jarvis failure: the breaker stays closed for the next caller.
    assert lv.mod.REFLEXIVE_BREAKER.snapshot()["state"] == "closed"
    err = capfd.readouterr().err
    assert "Traceback" not in err
    assert "client hung up while Jarvis was working" in err


def test_an_aborted_half_open_probe_releases_the_breaker(live):
    """The one trial call a half-open breaker lets through must not stay 'probing' forever
    (all later callers would get the fallback) nor count as a failure."""
    lv = live.start(jarvis_delay=10.0)
    br = lv.mod.REFLEXIVE_BREAKER
    br.failures, br.open_until = 1, 0.0  # a failure whose wait is over: next call is the probe
    c = lv.connect()
    c.sendall(lv.request_bytes(*CHAT))
    assert lv.jarvis.got_request.wait(3)
    assert br._probing
    c.close()
    assert wait_until(lambda: not br._probing, within=3)
    assert br.failures == 1  # unchanged: no evidence either way
    assert br.allow()  # the next caller gets to probe


@pytest.mark.parametrize("path,body", [CHAT, STREAM], ids=["chat", "stream"])
def test_a_client_that_waits_gets_the_jarvis_reply(live, path, body):
    lv = live.start(jarvis_delay=0.4)  # several watch polls while Jarvis works
    out = lv.call(path, body)
    assert out.startswith(b"HTTP/1.0 200"), out[:80]
    assert b"from jarvis" in out
    assert lv.jarvis.hung_up == []


def test_connections_over_the_cap_are_closed_and_the_cap_frees_up(live):
    lv = live.start(max_connections=2, client_timeout=30)
    held = [lv.connect() for _ in range(2)]  # two clients that send nothing
    assert wait_until(lambda: lv.httpd.active_connections == 2)

    extra = lv.connect()
    extra.sendall(lv.request_bytes(*CHAT))
    assert read_all(extra) == b""  # closed without a thread
    assert lv.httpd.refused_connections == 1
    extra.close()

    for c in held:
        c.close()  # each handler sees EOF and returns
    assert wait_until(lambda: lv.httpd.active_connections == 0)
    lv.jarvis.delay = 0.0
    assert lv.call(*CHAT).startswith(b"HTTP/1.0 200")


def test_writing_to_a_client_that_is_gone_logs_one_line(live, capfd):
    lv = live.start()
    for exc in (BrokenPipeError(32, "Broken pipe"), ConnectionResetError(104, "reset")):
        try:
            raise exc
        except OSError:
            lv.httpd.handle_error(None, ("127.0.0.1", 5555))
    err = capfd.readouterr().err
    assert "Traceback" not in err
    assert err.count("hung up before the reply was sent") == 2
    try:
        raise RuntimeError("a real bug")
    except RuntimeError:
        lv.httpd.handle_error(None, ("127.0.0.1", 5555))
    assert "Traceback" in capfd.readouterr().err  # real errors still show in full


def test_max_connections_env(monkeypatch):
    for raw, want in (("8", 8), ("0", 32), ("-3", 32), ("lots", 32), (None, 32)):
        if raw is None:
            monkeypatch.delenv("GATEWAY_MAX_CONNECTIONS", raising=False)
        else:
            monkeypatch.setenv("GATEWAY_MAX_CONNECTIONS", raw)
        assert load_module().MAX_CONNECTIONS == want


def test_soak_random_hang_ups_never_leak_threads_or_wedge_jarvis(live, capfd):
    """240 clients, 16 at a time: hang up mid-headers, stall mid-headers, hang up mid-body, hang
    up while Jarvis works (plain and streaming), or wait for the reply. Afterwards no handler or
    watch thread is left, every Jarvis call is finished, the breaker is closed, and the gateway
    still answers."""
    lv = live.start(jarvis_delay=0.3, max_connections=8, client_timeout=0.5)
    baseline = gateway_threads()  # with the accept loops of the gateway and SlowJarvis
    rng = random.Random(20261213)
    plan = [(rng.randrange(7), rng.uniform(0, 0.4)) for _ in range(240)]
    lock = threading.Lock()
    results = {"ok": 0, "closed": 0}

    def worker():
        while True:
            with lock:
                if not plan:
                    return
                kind, wait = plan.pop()
            try:
                c = lv.connect()
            except OSError:
                continue
            with c:
                path, body = STREAM if kind == 4 else CHAT
                req = lv.request_bytes(path, body)
                try:
                    if kind in (0, 1):
                        c.sendall(req[:20])  # mid-headers
                    elif kind in (2, 3):
                        c.sendall(req[:-4])  # mid-body
                    elif kind in (4, 5):
                        c.sendall(req)  # then hang up while Jarvis works
                    else:
                        c.sendall(req)
                        out = read_all(c)
                        with lock:
                            results["ok" if out.startswith(b"HTTP/1.0 200") else "closed"] += 1
                        continue
                    if kind in (1, 3):
                        read_all(c)  # stall until the gateway times us out
                    else:
                        time.sleep(wait)
                except OSError:
                    pass

    workers = [threading.Thread(target=worker) for _ in range(16)]
    for w in workers:
        w.start()
    for w in workers:
        w.join(60)
    assert not any(w.is_alive() for w in workers)

    assert results["ok"] > 0
    assert wait_until(lambda: lv.httpd.active_connections == 0, within=5), lv.httpd.active_connections
    assert wait_until(lambda: lv.jarvis.answered + len(lv.jarvis.hung_up) == lv.jarvis.opened, within=3)
    assert lv.jarvis.hung_up, "no hang-up ever reached Jarvis"
    assert lv.mod.REFLEXIVE_BREAKER.snapshot()["state"] == "closed"
    assert wait_until(lambda: gateway_threads() <= baseline, within=3), gateway_threads()

    lv.jarvis.delay = 0.0
    t0 = time.monotonic()
    assert lv.call(*CHAT).startswith(b"HTTP/1.0 200")
    assert time.monotonic() - t0 < 2
    assert "Traceback" not in capfd.readouterr().err
