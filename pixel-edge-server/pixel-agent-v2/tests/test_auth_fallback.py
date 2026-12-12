"""Auth / CORS edge cases and reflexive-model fallback handling of server.py.

Complements test_server.py (HTTP contract) and test_reliability.py (breakers, guard).
"""

import io
import json
import urllib.error

import pytest

from test_reliability import Resp, bat
from test_server import load_module, sms_calls


@pytest.fixture
def mod():
    return load_module()


# --- token_matches ---------------------------------------------------------------

@pytest.mark.parametrize("header", [
    "Bearer s3cret", "bearer s3cret", "BEARER s3cret", "BeArEr s3cret",
    "Bearer   s3cret", "  Bearer s3cret  ",
])
def test_bearer_scheme_is_case_insensitive(mod, header):
    assert mod.token_matches(header, "s3cret")


@pytest.mark.parametrize("header", [
    None, "", "Bearer", "Bearer ", "Bearer  ", "s3cret", "Basic s3cret", "Token s3cret",
    "Bearers3cret", "Bearer s3cre", "Bearer s3cret2", "Bearer S3CRET", "Bearer s3cret extra",
    "Bearer s3cret",
])
def test_bad_authorization_headers_are_refused(mod, header):
    assert not mod.token_matches(header, "s3cret")


@pytest.mark.parametrize("token", [None, ""])
def test_no_configured_token_never_matches(mod, token):
    assert not mod.token_matches("Bearer ", token)
    assert not mod.token_matches("Bearer anything", token)


def test_non_ascii_supplied_token_does_not_crash(mod):
    assert not mod.token_matches("Bearer s3crét", "s3cret")
    assert mod.token_matches("Bearer s3crét", "s3crét")


def test_lowercase_bearer_accepted_over_http(gw, monkeypatch):
    monkeypatch.setenv("GATEWAY_TOKEN", "s3cret")
    s, _, _ = gw.req("POST", "/actuate/sms", {"to": "5550001111", "message": "x"},
                     headers={"Authorization": "bearer s3cret"})
    assert s == 200 and len(sms_calls(gw.fake)) == 1


def test_401_checked_after_host_and_origin(gw, monkeypatch):
    """A rebinding / cross-site request learns nothing about auth: it is a 403 first."""
    monkeypatch.setenv("GATEWAY_TOKEN", "s3cret")
    assert gw.req("GET", "/telemetry", headers={"Host": "evil.example"})[0] == 403
    assert gw.req("GET", "/telemetry", headers={"Origin": "http://evil.example"})[0] == 403
    assert gw.req("GET", "/telemetry")[0] == 401


def test_public_paths_stay_public_only_for_get(gw, monkeypatch):
    monkeypatch.setenv("GATEWAY_TOKEN", "s3cret")
    assert gw.req("GET", "/health")[0] == 200
    assert gw.req("POST", "/health", {})[0] in (401, 404, 405)


# --- OPTIONS -----------------------------------------------------------------------

def test_options_applies_the_host_guard(gw):
    s, _, headers = gw.req("OPTIONS", "/chat", headers={"Host": "evil.example"})
    assert s == 403
    assert not any(k.lower().startswith("access-control") for k in headers)


def test_options_refuses_cross_origin_preflight(gw):
    s, _, headers = gw.req("OPTIONS", "/actuate/sms", headers={
        "Origin": "http://evil.example",
        "Access-Control-Request-Method": "POST",
        "Access-Control-Request-Headers": "content-type, authorization",
    })
    assert s == 403
    assert not any(k.lower().startswith("access-control") for k in headers)


def test_options_same_origin_is_204_without_cors(gw):
    s, _, headers = gw.req("OPTIONS", "/chat", headers={"Origin": f"http://127.0.0.1:{gw.port}"})
    assert s == 204
    assert not any(k.lower().startswith("access-control") for k in headers)


def test_options_allowed_origin_from_env(gw, monkeypatch):
    monkeypatch.setenv("GATEWAY_ALLOWED_ORIGINS", "http://dash.local")
    assert gw.req("OPTIONS", "/chat", headers={"Origin": "http://dash.local"})[0] == 204


# --- _retry_after_header -----------------------------------------------------------

def _http_error(retry_after):
    headers = {} if retry_after is None else {"Retry-After": retry_after}
    return urllib.error.HTTPError("http://x", 503, "busy", headers, io.BytesIO(b""))


@pytest.mark.parametrize("value,expected", [
    ("60", 60.0), ("0", 0.0), ("1.5", 1.5), (" 30 ", 30.0),
    (None, None), ("", None), ("soon", None),
    ("Wed, 21 Oct 2026 07:28:00 GMT", None),  # HTTP-date form: ignored, backoff applies
    ("-5", None), ("nan", None), ("inf", None), ("-inf", None),
])
def test_retry_after_parsing(mod, value, expected):
    assert mod._retry_after_header(_http_error(value)) == expected


def test_retry_after_without_headers(mod):
    class E:
        headers = None
    assert mod._retry_after_header(E()) is None


def test_huge_retry_after_is_clamped_to_breaker_max(mod):
    b = mod.Breaker("x", initial_s=2, max_s=10, clock=lambda: 0.0)
    b.failure("HTTP 503", retry_after_s=10_000)
    assert b.retry_after() <= 10


# --- query_reflexive_model: malformed replies are failures --------------------------

@pytest.fixture
def cool(mod, monkeypatch):
    monkeypatch.setattr(mod, "get_battery", lambda: bat())
    return mod


@pytest.mark.parametrize("payload", [
    {},
    [],
    "text",
    {"choices": []},
    {"choices": "nope"},
    {"choices": ["string"]},
    {"choices": [{"message": "string"}]},
    {"choices": [{"message": {}}]},
    {"choices": [{"message": {"content": None}}]},
    {"choices": [{"message": {"content": 42}}]},
    {"choices": [{"message": {"content": ""}}]},
    {"choices": [{"message": {"content": "   \n"}}]},
])
def test_malformed_or_empty_completion_counts_as_failure(cool, monkeypatch, payload):
    mod = cool
    monkeypatch.setattr(mod.urllib.request, "urlopen", lambda req, timeout=0: Resp(payload))
    assert mod.query_reflexive_model("hi") is None
    snap = mod.REFLEXIVE_BREAKER.snapshot()
    assert snap["consecutive_failures"] == 1
    assert snap["state"] == "open"
    assert snap["last_error"] == "malformed or empty completion"


def test_invalid_json_reply_counts_as_failure(cool, monkeypatch):
    mod = cool

    class Garbage(Resp):
        def read(self):
            return b"<html>proxy error</html>"

    monkeypatch.setattr(mod.urllib.request, "urlopen", lambda req, timeout=0: Garbage({}))
    assert mod.query_reflexive_model("hi") is None
    assert mod.REFLEXIVE_BREAKER.failures == 1


def test_good_completion_closes_breaker_and_returns_text(cool, monkeypatch):
    mod = cool
    mod.REFLEXIVE_BREAKER.failure("earlier")
    mod.REFLEXIVE_BREAKER.open_until = 0
    monkeypatch.setattr(mod.urllib.request, "urlopen",
                        lambda req, timeout=0: Resp({"choices": [{"message": {"content": "pong"}}]}))
    assert mod.query_reflexive_model("hi") == "pong"
    assert mod.REFLEXIVE_BREAKER.snapshot()["state"] == "closed"


def test_jarvis_504_timeout_opens_the_breaker(cool, monkeypatch):
    mod = cool

    def slow(req, timeout=0):
        raise urllib.error.HTTPError(req.full_url, 504, "timeout", {}, io.BytesIO(b"{}"))

    monkeypatch.setattr(mod.urllib.request, "urlopen", slow)
    assert mod.query_reflexive_model("hi") is None
    assert mod.REFLEXIVE_BREAKER.snapshot()["last_error"] == "HTTP 504"


def test_jarvis_busy_503_retry_after_is_honoured(cool, monkeypatch):
    mod = cool

    def busy(req, timeout=0):
        raise urllib.error.HTTPError(req.full_url, 503, "busy", {"Retry-After": "90"}, io.BytesIO(b"{}"))

    monkeypatch.setattr(mod.urllib.request, "urlopen", busy)
    assert mod.query_reflexive_model("hi") is None
    assert mod.REFLEXIVE_BREAKER.snapshot()["retry_in_s"] >= 89


def test_socket_timeout_is_a_failure(cool, monkeypatch):
    mod = cool

    def hang(req, timeout=0):
        raise TimeoutError("timed out")

    monkeypatch.setattr(mod.urllib.request, "urlopen", hang)
    assert mod.query_reflexive_model("hi") is None
    assert mod.REFLEXIVE_BREAKER.failures == 1


def test_request_to_jarvis_is_json_with_timeout(cool, monkeypatch):
    mod = cool
    seen = {}

    def capture(req, timeout=0):
        seen["url"] = req.full_url
        seen["type"] = req.get_header("Content-type")
        seen["timeout"] = timeout
        seen["body"] = json.loads(req.data)
        return Resp({"choices": [{"message": {"content": "ok"}}]})

    monkeypatch.setattr(mod.urllib.request, "urlopen", capture)
    assert mod.query_reflexive_model("hello") == "ok"
    assert seen["url"].endswith("/v1/chat/completions")
    assert seen["type"] == "application/json"
    assert 0 < seen["timeout"] <= 30
    assert seen["body"]["messages"] == [{"role": "user", "content": "hello"}]


def test_chat_falls_back_to_rules_when_model_returns_nothing(gw):
    # gw stubs query_reflexive_model -> None: the gateway still answers.
    s, body, _ = gw.req("POST", "/chat", {"message": "status"})
    assert s == 200
    assert isinstance(body, dict)
