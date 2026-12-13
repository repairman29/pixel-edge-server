"""Contract tests shared with the Jarvis app and the Rust gateway (fixtures in <repo>/contracts).

- jarvis_api.json: server.py as a CONSUMER of Jarvis's local API. Each case is served by a real
  HTTP server (FakeJarvis) and must lead to the consumer action the fixture names.
- gateway_chat.json: server.py as a PRODUCER of the chat API the app's GatewayClient calls.
- thermal_traces.json: EdgeGuard gives the same level as the app's PowerGuard at every step.

The live chain app -> server.py -> real Jarvis HttpApiServer runs in the android-unit job
(EndToEndContractTest); these tests pin each hop from the gateway's side.
"""

import http.client
import json
import threading

import pytest

from contracts_support import (
    FakeJarvis,
    battery_status,
    json_path,
    load,
    soak_readings,
    soak_summary,
)
from test_server import FakeCmds, load_module

JARVIS_API = load("jarvis_api.json")
GATEWAY_CHAT = load("gateway_chat.json")
TRACES = load("thermal_traces.json")
COOL = battery_status(30.0, 80, False)


@pytest.fixture
def mod(monkeypatch, tmp_path):
    monkeypatch.delenv("GATEWAY_TOKEN", raising=False)
    monkeypatch.setenv("GATEWAY_TOKEN_FILE", str(tmp_path / "no-such-token"))
    m = load_module()
    m.run_cmd = FakeCmds()
    m.cached_battery = lambda clock=None: COOL
    return m


@pytest.fixture
def jarvis():
    fj = FakeJarvis()
    yield fj
    fj.close()


def cases():
    return [pytest.param(c, id=c["name"]) for c in JARVIS_API["cases"]]


# --- jarvis_api.json: server.py consumes Jarvis's answers ----------------------------------

@pytest.mark.parametrize("case", cases())
def test_consumer_handles_every_jarvis_answer(mod, jarvis, case):
    mod.REFLEXIVE_URL = jarvis.url
    jarvis.case = case
    reply = mod.query_reflexive_model("ping")

    # What the gateway sends is the contract request.
    (sent,) = jarvis.requests
    assert sent["path"] == JARVIS_API["endpoint"]
    assert sent["headers"]["content-type"] == "application/json"
    assert sent["body"] == JARVIS_API["request"]

    snap = mod.REFLEXIVE_BREAKER.snapshot()
    if case["consumer"] == "use_reply":
        assert reply == json_path(case["body"], "choices.0.message.content")
        assert snap["state"] == "closed"
        return

    # fall_back / fall_back_and_wait: no reply (the caller answers rule-based) and the breaker
    # keeps the gateway away for at least Retry-After, so a hot phone is not polled per request.
    assert reply is None
    assert snap["state"] == "open"
    assert snap["last_error"] == f"HTTP {case['status']}"
    wait = case["retry_after_s"] or mod.REFLEXIVE_BREAKER.initial_s
    assert snap["retry_in_s"] >= wait - 1
    assert mod.query_reflexive_model("ping") is None
    assert len(jarvis.requests) == 1


def test_fixture_bodies_are_what_jarvis_sends():
    """The producer test (JarvisApiContractTest) pins these; keep the shape obvious here too."""
    for case in JARVIS_API["cases"]:
        if case["status"] == 200:
            assert json_path(case["body"], "choices.0.message.role") == "assistant"
        else:
            assert case["error_contains"] in case["body"]["error"]
            assert (case["retry_after_s"] is not None) == (case["consumer"] == "fall_back_and_wait")
            if "retry_after_ms" in case["body"]:
                assert case["body"]["retry_after_ms"] == case["retry_after_s"] * 1000


# --- gateway_chat.json: server.py produces what GatewayClient expects ------------------------

@pytest.fixture
def live(mod, jarvis, monkeypatch):
    """The real server.py HTTP server, with a token, forwarding to FakeJarvis."""
    monkeypatch.setenv("GATEWAY_TOKEN", "contract-token")
    mod.REFLEXIVE_URL = jarvis.url
    httpd = mod.make_server("127.0.0.1", 0)
    threading.Thread(target=httpd.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True).start()
    port = httpd.server_address[1]

    def request(method, path, body=None, token="contract-token"):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        headers = {}
        if token:
            headers[GATEWAY_CHAT["auth"]["header"]] = f"{GATEWAY_CHAT['auth']['scheme']} {token}"
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        conn.request(method, path, body=data, headers=headers)
        resp = conn.getresponse()
        status, payload = resp.status, json.loads(resp.read() or b"null")
        conn.close()
        return status, payload

    yield request
    httpd.shutdown()
    httpd.server_close()


def assert_chat_shape(body):
    spec = GATEWAY_CHAT["response"]
    for path in spec["required_paths"]:
        json_path(body, path)  # raises if absent
    for path, value in spec["fixed"].items():
        assert json_path(body, path) == value, path
    assert isinstance(json_path(body, "choices.0.message.content"), str)


@pytest.mark.parametrize("case", cases())
def test_producer_answers_the_app_whatever_jarvis_says(live, jarvis, case):
    jarvis.case = case
    chat = GATEWAY_CHAT["chat"]
    status, body = live(chat["method"], chat["path"], GATEWAY_CHAT["request"])
    assert status == 200  # never one of unavailable_statuses: the gateway always has a fallback
    assert status not in GATEWAY_CHAT["unavailable_statuses"]
    assert_chat_shape(body)
    content = json_path(body, "choices.0.message.content")
    if case["consumer"] == "use_reply":
        assert content == json_path(case["body"], "choices.0.message.content")
    else:
        assert "acknowledged" in content  # rule-based fallback
    # The app's last message is what reaches Jarvis.
    assert jarvis.requests[0]["body"]["messages"] == [{"role": "user", "content": "ping"}]


def test_producer_health_is_public_and_chat_needs_the_token(live, jarvis):
    jarvis.case = JARVIS_API["cases"][0]
    health = GATEWAY_CHAT["health"]
    status, _ = live(health["method"], health["path"], token=None)
    assert status == health["status"] and health["public"]
    chat = GATEWAY_CHAT["chat"]
    unauthorized = GATEWAY_CHAT["auth"]["unauthorized_status"]
    assert live(chat["method"], chat["path"], GATEWAY_CHAT["request"], token=None)[0] == unauthorized
    assert live(chat["method"], chat["path"], GATEWAY_CHAT["request"], token="wrong")[0] == unauthorized
    assert jarvis.requests == []


# --- thermal_traces.json: EdgeGuard == PowerGuard ---------------------------------------------

def test_fixture_limits_are_edgeguard_defaults(mod):
    g = mod.EdgeGuard()
    lim = TRACES["limits"]
    assert (g.throttle_temp_c, g.block_temp_c, g.resume_temp_c) == (
        lim["throttle_temp_c"], lim["block_temp_c"], lim["resume_temp_c"])
    assert (g.low_battery_pct, g.resume_battery_pct) == (lim["low_battery_pct"], lim["resume_battery_pct"])


@pytest.mark.parametrize("trace", [pytest.param(t, id=t["name"]) for t in TRACES["traces"]])
def test_edgeguard_hand_traces(mod, trace):
    g = mod.EdgeGuard()
    for i, step in enumerate(trace["steps"]):
        d = g.evaluate(battery_status(step["temp_c"], step["pct"], step["charging"]))
        assert d["level"] == step["expect"], f"step {i}: {step}"
        if "reasons" in step:
            assert len(d["reasons"]) == step["reasons"], f"step {i}: {d['reasons']}"


def test_edgeguard_soak_matches_powerguard(mod):
    soak = TRACES["soak"]
    g = mod.EdgeGuard()
    levels = [g.evaluate(battery_status(*r))["level"] for r in soak_readings(soak["seed"], soak["steps"])]
    assert soak_summary(levels) == soak["expected"]
