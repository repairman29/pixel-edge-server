"""Reliability features of server.py: circuit breakers with backoff, the thermal / battery guard,
and the structured /health fields. Network calls are faked; no phone needed."""

import io
import json
import urllib.error

import pytest

from test_server import load_module


class Clock:
    def __init__(self, t=1000.0):
        self.t = t

    def __call__(self):
        return self.t


@pytest.fixture
def mod():
    return load_module()


# --- Breaker -------------------------------------------------------------------

def test_breaker_backs_off_exponentially_and_caps(mod):
    clock = Clock()
    b = mod.Breaker("x", initial_s=2, max_s=10, clock=clock)
    assert b.allow() and b.snapshot()["state"] == "closed"
    waits = []
    for _ in range(5):
        b.failure("refused")
        waits.append(b.retry_after())
        assert not b.allow()
        clock.t += waits[-1]
        assert b.allow()  # half-open trial
    assert waits == [2, 4, 8, 10, 10]


def test_breaker_half_open_lets_one_caller_through(mod):
    clock = Clock()
    b = mod.Breaker("x", initial_s=1, max_s=5, clock=clock)
    b.failure("down")
    clock.t += 1
    assert b.snapshot()["state"] == "half_open"
    assert b.allow()
    assert not b.allow()  # a second concurrent caller keeps failing fast
    b.success()
    assert b.allow() and b.allow()
    snap = b.snapshot()
    assert snap["state"] == "closed" and snap["consecutive_failures"] == 0 and snap["last_error"] is None


def test_breaker_honours_retry_after_and_release(mod):
    clock = Clock()
    b = mod.Breaker("x", initial_s=2, max_s=120, clock=clock)
    b.failure("HTTP 503", retry_after_s=60)
    assert b.retry_after() == 60 and b.snapshot()["state"] == "open"
    b.failure("HTTP 503", retry_after_s=9999)  # capped at max_s
    assert b.retry_after() == 120
    clock.t += 120
    assert b.allow()
    b.release()
    assert b.allow()  # released trial: next caller may probe
    with pytest.raises(ValueError):
        mod.Breaker("bad", initial_s=0)


# --- EdgeGuard -----------------------------------------------------------------

def bat(temp=30.0, pct=80, plugged="UNPLUGGED", status="DISCHARGING"):
    return {"temperature": temp, "percentage": pct, "plugged": plugged, "status": status}


def test_guard_levels_and_hysteresis(mod):
    g = mod.EdgeGuard()
    assert g.evaluate(bat())["level"] == "ok"
    assert g.evaluate(bat(temp=41))["level"] == "throttle"
    d = g.evaluate(bat(temp=45.5))
    assert d["level"] == "block" and not d["local_inference_allowed"] and "45.5" in d["reasons"][0]
    assert g.evaluate(bat(temp=43))["level"] == "block"  # latched until it cools to 42
    assert g.evaluate(bat(temp=42))["level"] == "throttle"
    assert g.evaluate(bat(temp=35))["level"] == "ok"


def test_guard_low_battery_unless_charging(mod):
    g = mod.EdgeGuard()
    assert g.evaluate(bat(pct=15))["level"] == "block"
    assert g.evaluate(bat(pct=18))["level"] == "block"
    assert g.evaluate(bat(pct=20))["level"] == "ok"
    assert g.evaluate(bat(pct=5, plugged="PLUGGED_USB", status="CHARGING"))["level"] == "ok"
    assert g.evaluate(bat(pct=5, plugged=None, status=None))["level"] == "ok"  # unknown charging


def test_guard_fails_open_on_unknown_readings(mod):
    g = mod.EdgeGuard()
    for reading in ({}, None, {"temperature": None, "percentage": None},
                    {"temperature": "n/a", "percentage": True}):
        assert g.evaluate(reading)["level"] == "ok"


def test_guard_thresholds_from_env(monkeypatch):
    monkeypatch.setenv("EDGE_BLOCK_TEMP_C", "50")
    monkeypatch.setenv("EDGE_RESUME_TEMP_C", "47")
    m = load_module()
    assert m.EDGE_GUARD.evaluate(bat(temp=48))["level"] == "throttle"
    assert m.EDGE_GUARD.evaluate(bat(temp=50))["level"] == "block"


def test_battery_reading_is_cached(mod, monkeypatch):
    calls = []
    monkeypatch.setattr(mod, "get_battery", lambda: calls.append(1) or bat())
    clock = Clock()
    mod.cached_battery(clock)
    mod.cached_battery(clock)
    clock.t += mod.BATTERY_CACHE_S
    mod.cached_battery(clock)
    assert len(calls) == 2


# --- query_reflexive_model -------------------------------------------------------

class Resp:
    def __init__(self, payload):
        self._data = json.dumps(payload).encode()

    def read(self):
        return self._data

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


def test_reflexive_breaker_fails_fast_after_error(mod, monkeypatch):
    monkeypatch.setattr(mod, "get_battery", lambda: bat())
    calls = []

    def down(req, timeout=0):
        calls.append(req.full_url)
        raise urllib.error.URLError("connection refused")

    monkeypatch.setattr(mod.urllib.request, "urlopen", down)
    assert mod.query_reflexive_model("hi") is None
    assert mod.query_reflexive_model("hi") is None
    assert len(calls) == 1  # second call short-circuited by the open breaker
    assert mod.REFLEXIVE_BREAKER.snapshot()["state"] == "open"

    mod.REFLEXIVE_BREAKER.open_until = 0  # wait elapsed
    monkeypatch.setattr(mod.urllib.request, "urlopen",
                        lambda req, timeout=0: Resp({"choices": [{"message": {"content": "pong"}}]}))
    assert mod.query_reflexive_model("hi") == "pong"
    assert mod.REFLEXIVE_BREAKER.snapshot()["state"] == "closed"


def test_reflexive_503_retry_after_is_honoured(mod, monkeypatch):
    monkeypatch.setattr(mod, "get_battery", lambda: bat())

    def hot(req, timeout=0):
        raise urllib.error.HTTPError(req.full_url, 503, "busy", {"Retry-After": "60"}, io.BytesIO(b"{}"))

    monkeypatch.setattr(mod.urllib.request, "urlopen", hot)
    assert mod.query_reflexive_model("hi") is None
    snap = mod.REFLEXIVE_BREAKER.snapshot()
    assert snap["last_error"] == "HTTP 503" and snap["retry_in_s"] >= 59


def test_reflexive_skipped_when_guard_blocks(mod, monkeypatch):
    monkeypatch.setattr(mod, "get_battery", lambda: bat(temp=47))

    def boom(*a, **k):
        raise AssertionError("must not call the model while too hot")

    monkeypatch.setattr(mod.urllib.request, "urlopen", boom)
    assert mod.query_reflexive_model("hi") is None
    assert mod.REFLEXIVE_BREAKER.failures == 0  # a guard skip is not a dependency failure


# --- HTTP: /inbound/sync and /health ------------------------------------------------

def inbox(n):
    return json.dumps([{"number": f"+1555000{i}", "body": f"m{i}"} for i in range(n)])


def test_sync_stops_at_first_connection_failure_then_fails_fast(gw, monkeypatch):
    gw.fake.results["termux-sms-list"] = (0, inbox(5), "")
    attempts = []

    def unreachable(req, timeout=0):
        attempts.append(1)
        raise OSError("No route to host")

    monkeypatch.setattr(gw.mod.urllib.request, "urlopen", unreachable)
    s, body, _ = gw.req("POST", "/inbound/sync", {})
    assert s == 502 and body["failed"] == 5 and body["synced"] == 0
    assert "unreachable" in body["error"] and body["retry_after_s"] >= 1
    assert len(attempts) == 1  # not 5 x 5 s timeouts

    s, body, headers = gw.req("POST", "/inbound/sync", {})
    assert s == 503 and body["status"] == "unavailable" and int(headers["Retry-After"]) >= 1
    assert len(attempts) == 1


def test_sync_recovers_after_backoff(gw, monkeypatch):
    gw.fake.results["termux-sms-list"] = (0, inbox(2), "")
    gw.mod.SYNC_BREAKER.failure("earlier outage")
    gw.mod.SYNC_BREAKER.open_until = 0

    class Ok:
        status = 200

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    monkeypatch.setattr(gw.mod.urllib.request, "urlopen", lambda req, timeout=0: Ok())
    s, body, _ = gw.req("POST", "/inbound/sync", {})
    assert s == 200 and body["synced"] == 2
    assert gw.mod.SYNC_BREAKER.snapshot()["state"] == "closed"


def test_sync_http_error_is_not_an_outage(gw, monkeypatch):
    gw.fake.results["termux-sms-list"] = (0, inbox(2), "")

    def rejects(req, timeout=0):
        raise urllib.error.HTTPError(req.full_url, 400, "bad", {}, io.BytesIO(b""))

    monkeypatch.setattr(gw.mod.urllib.request, "urlopen", rejects)
    s, body, _ = gw.req("POST", "/inbound/sync", {})
    assert s == 502 and body["failed"] == 2 and "error" not in body
    assert gw.mod.SYNC_BREAKER.failures == 0


def test_health_reports_guard_and_dependencies(gw):
    gw.fake.results["termux-battery-status"] = (0, json.dumps(bat(temp=46.0)), "")
    gw.mod.SYNC_BREAKER.failure("No route to host")
    s, body, _ = gw.req("GET", "/health")
    assert s == 200 and body["status"] == "ok"
    assert body["degraded"] is True
    assert body["guard"]["level"] == "block" and body["guard"]["readings"]["battery_temp_c"] == 46.0
    assert body["dependencies"]["reflexive"]["state"] == "closed"
    assert body["dependencies"]["inbound_sync"]["state"] == "open"
    assert body["dependencies"]["inbound_sync"]["last_error"] == "No route to host"


def test_health_not_degraded_when_cool(gw):
    gw.fake.results["termux-battery-status"] = (0, json.dumps(bat()), "")
    s, body, _ = gw.req("GET", "/health")
    assert body["degraded"] is False and body["guard"]["level"] == "ok"


def test_health_hides_guard_and_dependencies_without_token(gw, token_file):
    s, body, _ = gw.req("GET", "/health")
    for hidden in ("guard", "dependencies", "degraded"):
        assert hidden not in body
    assert gw.fake.calls == []
    s, body, _ = gw.req("GET", "/health", headers={"Authorization": "Bearer file-s3cret"})
    assert "guard" in body and "dependencies" in body
