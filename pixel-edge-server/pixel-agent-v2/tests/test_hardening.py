"""Bearer-auth rejection, request-body limits and bind-host safety for server.py.

Uses the `gw` / `token_file` fixtures from test_server.py (via conftest.py): a real server on
127.0.0.1 with every Termux call mocked.
"""

import json
import socket
import subprocess
import sys

import pytest

from test_server import SERVER_PATH, load_module, sms_calls

J = {"Content-Type": "application/json"}
SMS = {"to": "5550001111", "message": "hi"}


def raw_http(port, data, timeout=5):
    with socket.create_connection(("127.0.0.1", port), timeout=timeout) as s:
        s.sendall(data)
        out = b""
        while chunk := s.recv(65536):
            out += chunk
    head, _, body = out.partition(b"\r\n\r\n")
    status = int(head.split()[1])
    return status, head.decode("latin-1").lower(), body


# --- bearer auth rejection ------------------------------------------------------------------

@pytest.mark.parametrize("auth", [
    None,                              # no header
    "",                                # empty header
    "Bearer",                          # scheme, no token
    "Bearer ",                         # scheme, blank token
    "Basic file-s3cret",               # wrong scheme, right secret
    "file-s3cret",                     # no scheme
    "Bearer file-s3cret-and-more",     # prefix of a longer value
    "Bearer file-s3cre",               # truncated
    "Bearer FILE-S3CRET",              # token is case-sensitive (only the scheme is not)
    "Bearer file-s3cret extra",        # trailing junk
])
def test_bad_credentials_are_401_with_challenge(gw, token_file, auth):
    headers = {} if auth is None else {"Authorization": auth}
    s, body, h = gw.req("POST", "/actuate/sms", SMS, headers=headers)
    assert s == 401
    assert body == {"status": "error", "error": "unauthorized: missing or invalid bearer token"}
    assert h.get("WWW-Authenticate", "").startswith("Bearer")
    assert "file-s3cret" not in json.dumps(body) + json.dumps(h)  # never echoed
    assert sms_calls(gw.fake) == []


def test_auth_is_checked_before_the_body_is_parsed(gw, token_file):
    """An unauthenticated caller learns nothing about body handling: 401, not 400 / 413."""
    gw.mod.MAX_BODY = 10
    assert gw.req("POST", "/chat", raw=b"{nope", headers=J)[0] == 401
    assert gw.req("POST", "/chat", raw=b'{"message": "far too long"}', headers=J)[0] == 401


def test_good_token_passes_and_public_routes_stay_open(gw, token_file):
    ok = {"Authorization": "bearer file-s3cret"}
    assert gw.req("POST", "/actuate/sms", SMS, headers=ok)[0] == 200
    assert gw.req("GET", "/health")[0] == 200
    assert gw.req("GET", "/")[0] == 200
    assert gw.req("GET", "/telemetry")[0] == 401


def test_token_rotation_takes_effect_without_restart(gw, token_file):
    assert gw.req("GET", "/telemetry", headers={"Authorization": "Bearer file-s3cret"})[0] == 200
    token_file.write_text("rotated\n")
    assert gw.req("GET", "/telemetry", headers={"Authorization": "Bearer file-s3cret"})[0] == 401
    assert gw.req("GET", "/telemetry", headers={"Authorization": "Bearer rotated"})[0] == 200


# --- malformed and oversized payloads ---------------------------------------------------------

@pytest.mark.parametrize("raw,why", [
    (b"{nope", "syntax error"),
    (b'{"message": "hi"', "truncated"),
    (b'{"message": "hi", "temperature": NaN}', "NaN is not JSON"),
    (b'{"message": "hi", "temperature": -Infinity}', "Infinity is not JSON"),
    (b"\xff\xfe{}", "invalid UTF-8"),
    (b"[1, 2]", "array, not object"),
    (b'"hello"', "string, not object"),
    (b"null", "null, not object"),
    (b"[" * 100_000 + b"]" * 100_000, "nested past the parser's recursion limit"),
])
def test_malformed_json_is_400(gw, raw, why):
    # /chat would answer 200 to any JSON object with a message, so only the parser can say 400.
    s, body, _ = gw.req("POST", "/chat", raw=raw, headers=J)
    assert s == 400, why
    assert body["status"] == "error"


def test_body_at_the_limit_is_accepted_and_one_byte_over_is_413(gw):
    data = json.dumps(SMS).encode()
    gw.mod.MAX_BODY = len(data)
    assert gw.req("POST", "/actuate/sms", raw=data, headers=J)[0] == 200
    gw.mod.MAX_BODY = len(data) - 1
    s, body, _ = gw.req("POST", "/actuate/sms", raw=data, headers=J)
    assert s == 413 and str(len(data) - 1) in body["error"]
    assert len(sms_calls(gw.fake)) == 1


def test_huge_content_length_is_413_without_reading_or_allocating(gw):
    """The cap is checked against the header, before any read: a client claiming 10 GB gets
    an answer at once instead of the server trying to buffer it."""
    s, head, _ = raw_http(gw.port, (
        f"POST /chat HTTP/1.1\r\nHost: 127.0.0.1:{gw.port}\r\nContent-Type: application/json\r\n"
        f"Content-Length: {10 * 1024 ** 3}\r\n\r\n{{").encode())
    assert s == 413


@pytest.mark.parametrize("length", ["-1", "abc", "1e3", ""])
def test_bad_content_length_is_400(gw, length):
    s, _, _ = raw_http(gw.port, (
        f"POST /chat HTTP/1.1\r\nHost: 127.0.0.1:{gw.port}\r\nContent-Type: application/json\r\n"
        f"Content-Length: {length}\r\n\r\n{{}}").encode())
    assert s == 400


def test_chunked_body_is_refused_not_read_as_empty(gw):
    chunk = b'{"message": "hi"}'
    s, head, _ = raw_http(gw.port, (
        f"POST /chat HTTP/1.1\r\nHost: 127.0.0.1:{gw.port}\r\nContent-Type: application/json\r\n"
        f"Transfer-Encoding: chunked\r\n\r\n{len(chunk):x}\r\n").encode() + chunk + b"\r\n0\r\n\r\n")
    assert s == 411


@pytest.mark.parametrize("value,expected", [
    (None, 1024 * 1024), ("2048", 2048), ("abc", 1024 * 1024), ("0", 1024 * 1024), ("-5", 1024 * 1024),
])
def test_max_body_env_is_parsed_safely(monkeypatch, value, expected):
    if value is None:
        monkeypatch.delenv("GATEWAY_MAX_BODY", raising=False)
    else:
        monkeypatch.setenv("GATEWAY_MAX_BODY", value)
    assert load_module().MAX_BODY == expected  # a typo used to crash the gateway at import


# --- bind-host safety -------------------------------------------------------------------------

@pytest.mark.parametrize("value", [None, "", "   "])
def test_default_and_blank_bind_host_is_loopback(monkeypatch, value):
    if value is None:
        monkeypatch.delenv("BIND_HOST", raising=False)
    else:
        monkeypatch.setenv("BIND_HOST", value)
    mod = load_module()
    assert mod.BIND_HOST == "127.0.0.1"
    assert mod.bind_refusal(mod.BIND_HOST, "") is None


@pytest.mark.parametrize("host", ["127.0.0.1", "localhost", "::1", "[::1]"])
def test_loopback_bind_never_needs_a_token(host):
    assert load_module().bind_refusal(host, "") is None


@pytest.mark.parametrize("host", ["0.0.0.0", "::", "[::]", "192.168.1.20", "100.64.0.7"])
def test_wide_bind_needs_a_token(host):
    mod = load_module()
    reason = mod.bind_refusal(host, "")
    assert reason and "token" in reason and host in reason
    assert mod.bind_refusal(host, "s3cret") is None


def run_server(env, tmp_path, timeout=10):
    base = {"PATH": "/usr/bin:/bin", "HOME": str(tmp_path), "GATEWAY_WAKELOCK": "0", "PORT": "0",
            "GATEWAY_TOKEN_FILE": str(tmp_path / "no-token")}
    return subprocess.run([sys.executable, str(SERVER_PATH)], env={**base, **env}, cwd=tmp_path,
                          capture_output=True, text=True, timeout=timeout)


def test_wide_bind_without_token_exits_before_listening(tmp_path):
    r = run_server({"BIND_HOST": "0.0.0.0"}, tmp_path)
    assert r.returncode == 2
    assert "refusing to bind 0.0.0.0" in r.stderr
    assert "listening" not in r.stderr


def test_wide_bind_with_token_starts(tmp_path):
    try:
        run_server({"BIND_HOST": "0.0.0.0", "GATEWAY_TOKEN": "s3cret"}, tmp_path, timeout=2)
    except subprocess.TimeoutExpired as e:
        err = (e.stderr or b"").decode() if isinstance(e.stderr, bytes) else (e.stderr or "")
        assert "WARNING: binding 0.0.0.0" in err and "listening" in err
    else:
        pytest.fail("gateway exited instead of serving")
