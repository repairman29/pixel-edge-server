"""Auth middleware edge cases and reflexive-model timeout / fallback handling in server.py."""

import io
import json
import urllib.error

import pytest

from test_server import load_module


@pytest.fixture
def mod():
    return load_module()


# --- bearer parsing ------------------------------------------------------------------

@pytest.mark.parametrize("header", [
    "Bearer s3cret", "bearer s3cret", "BEARER s3cret", "Bearer   s3cret  ", "Bearer\ts3cret", "  Bearer s3cret",
])
def test_bearer_scheme_is_case_insensitive(mod, header):
    assert mod.token_matches(header, "s3cret")


@pytest.mark.parametrize("header", [
    None, "", "Bearer", "Bearer ", "Basic s3cret", "s3cret", "Bearers3cret", "Bearer s3cre", "Bearer s3cret2",
    "Bearer S3CRET", "Token s3cret",
])
def test_bearer_rejects_everything_else(mod, header):
    assert not mod.token_matches(header, "s3cret")


def test_no_token_never_matches(mod):
    assert not mod.token_matches("Bearer ", "")
    assert not mod.token_matches("Bearer x", "")


def test_lowercase_scheme_works_over_http(gw, token_file):
    s, _, _ = gw.req("GET", "/telemetry", headers={"Authorization": "bearer file-s3cret"})
    assert s == 200
    s, body, _ = gw.req("GET", "/telemetry", headers={"Authorization": "Basic file-s3cret"})
    assert s == 401 and "file-s3cret" not in json.dumps(body)


def test_host_guard_runs_before_auth(gw, token_file):
    # A rebinding page must learn nothing, not even whether auth is on.
    s, body, _ = gw.req("GET", "/telemetry", headers={"Host": "evil.example"})
    assert s == 403 and "Host" in body["error"]


def test_post_without_token_is_401_even_with_valid_json(gw, token_file):
    s, _, _ = gw.req("POST", "/chat", {"message": "hi"})
    assert s == 401


# --- reflexive timeout / fallback ----------------------------------------------------------

def test_reflexive_timeout_env(monkeypatch):
    monkeypatch.setenv("REFLEXIVE_TIMEOUT", "90")
    assert load_module().REFLEXIVE_TIMEOUT == 90
    for junk in ("0", "-3", "soon"):
        monkeypatch.setenv("REFLEXIVE_TIMEOUT", junk)
        assert load_module().REFLEXIVE_TIMEOUT == 15


def battery_ok(mod, monkeypatch):
    monkeypatch.setattr(mod, "get_battery", lambda: {"temperature": 30, "percentage": 80, "plugged": "UNPLUGGED"})


def test_reflexive_call_uses_configured_timeout(monkeypatch):
    monkeypatch.setenv("REFLEXIVE_TIMEOUT", "42")
    mod = load_module()
    battery_ok(mod, monkeypatch)
    seen = {}

    class Resp:
        def read(self):
            return json.dumps({"choices": [{"message": {"content": "pong"}}]}).encode()

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    def fake(req, timeout=None):
        seen["timeout"] = timeout
        return Resp()

    monkeypatch.setattr(mod.urllib.request, "urlopen", fake)
    assert mod.query_reflexive_model("ping") == "pong"
    assert seen["timeout"] == 42


def test_socket_timeout_falls_back_and_opens_breaker(mod, monkeypatch):
    battery_ok(mod, monkeypatch)

    def slow(req, timeout=None):
        raise TimeoutError("timed out")

    monkeypatch.setattr(mod.urllib.request, "urlopen", slow)
    assert mod.query_reflexive_model("hi") is None
    snap = mod.REFLEXIVE_BREAKER.snapshot()
    assert snap["state"] == "open" and "timed out" in snap["last_error"]


@pytest.mark.parametrize("code,retry_after,min_wait", [
    (503, "30", 29),    # Jarvis busy with another reply / thermal guard
    (504, None, 1),     # Jarvis's own 120 s generation timeout
    (500, None, 1),
])
def test_jarvis_error_answers_fall_back(mod, monkeypatch, code, retry_after, min_wait):
    battery_ok(mod, monkeypatch)
    headers = {"Retry-After": retry_after} if retry_after else {}

    def err(req, timeout=None):
        raise urllib.error.HTTPError(req.full_url, code, "x", headers, io.BytesIO(b'{"error":"busy"}'))

    monkeypatch.setattr(mod.urllib.request, "urlopen", err)
    assert mod.query_reflexive_model("hi") is None
    snap = mod.REFLEXIVE_BREAKER.snapshot()
    assert snap["last_error"] == f"HTTP {code}" and snap["retry_in_s"] >= min_wait


def test_malformed_model_answer_is_a_fallback_not_a_crash(mod, monkeypatch):
    battery_ok(mod, monkeypatch)

    class Resp:
        def read(self):
            return b"<html>not json</html>"

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    monkeypatch.setattr(mod.urllib.request, "urlopen", lambda req, timeout=None: Resp())
    assert mod.query_reflexive_model("hi") is None
    assert mod.REFLEXIVE_BREAKER.failures == 1


def test_chat_answers_from_rules_when_reflexive_is_down(gw, monkeypatch):
    # gw patches query_reflexive_model to None (model down): /chat must still answer 200.
    s, body, _ = gw.req("POST", "/chat", {"message": "battery?"})
    assert s == 200 and body["reply"]
    s, body, _ = gw.req("POST", "/v1/chat/completions", {"messages": [{"role": "user", "content": "hello"}]})
    assert s == 200 and body["choices"][0]["message"]["content"]
