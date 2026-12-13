"""Recovery soak for the gateway -> Jarvis hop, on a virtual clock (runs in well under a second).

One gateway request per virtual second for hours of simulated time, through the real
query_reflexive_model, Breaker and EdgeGuard. Jarvis is simulated with its own PowerGuard-style
hysteresis (503 + Retry-After while hot), so these pin what the phone sees in practice:

- the gateway never calls the model while its own guard blocks,
- a hot or dead Jarvis is called a bounded number of times (not once per request),
- local replies always come back within the breaker's cap once Jarvis recovers.
"""

import io
import json
import urllib.error

import pytest

from contracts_support import battery_status
from test_server import FakeCmds, load_module

CYCLES = 4
HALF = 180  # 0.1 C per virtual second: 30 -> 48 -> 30 C per cycle


class Clock:
    t = 1000.0

    def __call__(self):
        return self.t


class Resp:
    def __init__(self, payload):
        self.data = json.dumps(payload).encode()

    def read(self):
        return self.data

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False


class SimJarvis:
    """Jarvis's /v1/chat/completions: hot latch at 45 C until 42 C, like PowerGuard."""

    def __init__(self, clock):
        self.clock = clock
        self.temp = 30.0
        self.hot = False
        self.down = False
        self.calls = []

    def urlopen(self, req, timeout=0):
        self.calls.append(self.clock())
        if self.down:
            raise urllib.error.URLError("connection refused")
        if self.temp >= 45.0:
            self.hot = True
        elif self.hot and self.temp <= 42.0:
            self.hot = False
        if self.hot:
            raise urllib.error.HTTPError(req.full_url, 503, "Service Unavailable",
                                         {"Retry-After": "60"}, io.BytesIO(b"{}"))
        return Resp({"choices": [{"message": {"content": "local reply"}}]})


@pytest.fixture
def rig(monkeypatch, tmp_path):
    monkeypatch.delenv("GATEWAY_TOKEN", raising=False)
    monkeypatch.setenv("GATEWAY_TOKEN_FILE", str(tmp_path / "no-such-token"))
    mod = load_module()
    mod.run_cmd = FakeCmds()
    clock = Clock()
    mod.REFLEXIVE_BREAKER = mod.Breaker("reflexive", initial_s=2.0, max_s=120.0, clock=clock)
    sim = SimJarvis(clock)
    monkeypatch.setattr(mod.urllib.request, "urlopen", sim.urlopen)
    reading = {"bat": {}}
    mod.cached_battery = lambda clock=None: reading["bat"]
    return mod, clock, sim, reading


def temperature(step):
    pos = step % (2 * HALF)
    return round(30.0 + 0.1 * (pos if pos < HALF else 2 * HALF - pos), 1)


def test_gateway_guard_keeps_requests_off_a_hot_phone(rig):
    """Both see the same battery: the gateway's EdgeGuard stops before Jarvis has to refuse."""
    mod, clock, sim, reading = rig
    blocked_spells, was_blocked, replies = 0, False, 0
    for step in range(CYCLES * 2 * HALF):
        clock.t += 1
        sim.temp = temperature(step)
        reading["bat"] = battery_status(sim.temp, 80, False)
        before = len(sim.calls)
        reply = mod.query_reflexive_model("hi")
        blocked = not mod.guard_decision()["local_inference_allowed"]
        if blocked:
            assert reply is None and len(sim.calls) == before, f"step {step}: called Jarvis while blocked"
            assert sim.temp > 42.0
        else:
            assert reply == "local reply", f"step {step} at {sim.temp} C"
            replies += 1
        blocked_spells += blocked and not was_blocked
        was_blocked = blocked
    assert blocked_spells == CYCLES  # one per heat cycle, no flapping
    assert mod.REFLEXIVE_BREAKER.failures == 0  # a guard skip is not a dependency failure
    assert replies == len(sim.calls)


def test_hot_jarvis_is_not_hammered_and_replies_return(rig):
    """The gateway cannot read the battery (termux-api missing): only Jarvis's 503 protects it."""
    mod, clock, sim, reading = rig
    reading["bat"] = {}
    spell_start = cooled_at = None
    spells = []  # (Jarvis latched hot, actually cooled to 42 C, gateway saw it cool)
    for step in range(CYCLES * 2 * HALF + 300):
        clock.t += 1
        sim.temp = temperature(step) if step < CYCLES * 2 * HALF else 30.0
        if spell_start is not None and cooled_at is None and sim.temp <= 42.0:
            cooled_at = clock.t
        was_hot = sim.hot
        reply = mod.query_reflexive_model("hi")
        if sim.hot and not was_hot:
            spell_start, cooled_at = clock.t, None
        if was_hot and not sim.hot:
            assert reply == "local reply"  # the call that finds it cool is answered locally
            spells.append((spell_start, cooled_at, clock.t))
            spell_start = None

    assert len(spells) == CYCLES
    for start, cooled, seen in spells:
        during = [t for t in sim.calls if start <= t < seen]
        # At most one call per Retry-After (60 s) plus the call that found it hot; the breaker's
        # exponential backoff only stretches the gaps.
        assert len(during) <= (seen - start) / 60 + 2, (start, seen, during)
        # Recovery: local replies resume within the breaker cap (120 s) of the phone cooling.
        assert 0 <= seen - cooled <= 120 + 1, (cooled, seen)
    # Cooled for 300 s at the end: breaker closed, replies flowing.
    assert mod.REFLEXIVE_BREAKER.snapshot()["state"] == "closed"


def test_jarvis_outage_backs_off_then_recovers(rig):
    """Jarvis (the app) is dead for an hour: bounded calls, then replies within the 120 s cap."""
    mod, clock, sim, reading = rig
    reading["bat"] = battery_status(30.0, 80, False)
    sim.down = True
    outage_s = 3600
    for _ in range(outage_s):
        clock.t += 1
        assert mod.query_reflexive_model("hi") is None
    # 2+4+...+64 (7 calls, 126 s), then one every 120 s.
    assert len(sim.calls) <= 7 + (outage_s - 126) / 120 + 1
    assert mod.REFLEXIVE_BREAKER.snapshot()["state"] == "open"

    sim.down = False
    back_at = clock.t
    while mod.query_reflexive_model("hi") is None:
        clock.t += 1
        assert clock.t - back_at <= 120, "no reply within the breaker cap after Jarvis came back"
    assert mod.REFLEXIVE_BREAKER.snapshot()["state"] == "closed"
    # Steady again: every request answered locally.
    for _ in range(100):
        clock.t += 1
        assert mod.query_reflexive_model("hi") == "local reply"
