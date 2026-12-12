#!/usr/bin/env python3
"""Zero-device security & health verification for pixel-edge-server.

Runs entirely on a dev machine or CI runner: no phone, adb, Termux or network needed.

Checks
  1. secrets   Tracked files (git ls-files) are scanned for token / key patterns.
               Matches are printed redacted. Entries in .gitleaksignore
               (path:rule:line fingerprints) are honoured. Any finding is a FAIL.
  2. bind      The Python gateway (pixel-agent-v2/server.py) and the Rust gateway
               (pixel-agent-v2/src/main.rs) must default to loopback (FAIL if not).
               Tracked scripts / configs that bind 0.0.0.0 are listed as WARN, as is
               a BIND_HOST in the current environment that is not loopback.
  3. health    A local mock gateway is started on 127.0.0.1 (ephemeral port) serving
               the /health payloads server.py produces (auth off, bearer + anonymous,
               bearer + authorized). Each response is fetched over HTTP and validated
               against the expected schema, including "anonymous callers get no device
               readings". Use --health-url to validate a real gateway the same way.

Exit status: 0 = pass (warnings allowed), 1 = at least one FAIL, 2 = usage error.
With --strict, warnings also exit 1.
"""

import argparse
import http.server
import json
import os
import re
import subprocess
import sys
import threading
import urllib.error
import urllib.parse
import urllib.request

PASS, WARN, FAIL = "PASS", "WARN", "FAIL"

# --------------------------------------------------------------------------- results


class Report:
    def __init__(self):
        self.items = []  # (level, check, message)

    def add(self, level, check, message):
        self.items.append((level, check, message))

    def count(self, level):
        return sum(1 for lvl, _, _ in self.items if lvl == level)

    def exit_code(self, strict=False):
        if self.count(FAIL):
            return 1
        if strict and self.count(WARN):
            return 1
        return 0

    def render(self, out=sys.stdout):
        for level, check, message in self.items:
            out.write(f"[{level}] {check}: {message}\n")
        p, w, f = self.count(PASS), self.count(WARN), self.count(FAIL)
        overall = FAIL if f else (WARN if w else PASS)
        out.write(f"\nSummary: {p} pass, {w} warn, {f} fail -> {overall}\n")


# --------------------------------------------------------------------------- secrets

SECRET_RULES = [
    ("private-key", re.compile(r"-----BEGIN (?:RSA |EC |DSA |OPENSSH |PGP |ENCRYPTED )?PRIVATE KEY(?: BLOCK)?-----")),
    ("aws-access-key", re.compile(r"\b(?:AKIA|ASIA)[0-9A-Z]{16}\b")),
    ("github-token", re.compile(r"\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{36,}\b")),
    ("github-pat", re.compile(r"\bgithub_pat_[A-Za-z0-9_]{60,}\b")),
    ("anthropic-key", re.compile(r"\bsk-ant-[A-Za-z0-9_\-]{20,}")),
    ("openai-key", re.compile(r"\bsk-(?:proj-)?[A-Za-z0-9_\-]{32,}")),
    ("huggingface-token", re.compile(r"\bhf_[A-Za-z0-9]{30,}\b")),
    ("slack-token", re.compile(r"\bxox[abposr]-[A-Za-z0-9\-]{10,}")),
    ("google-api-key", re.compile(r"\bAIza[0-9A-Za-z_\-]{35}\b")),
    ("telegram-bot-token", re.compile(r"\b\d{8,10}:AA[A-Za-z0-9_\-]{33}\b")),
    ("discord-bot-token", re.compile(r"\b[MN][A-Za-z\d]{23,25}\.[\w\-]{6}\.[\w\-]{27,38}\b")),
    ("stripe-key", re.compile(r"\b(?:sk|rk)_live_[A-Za-z0-9]{20,}\b")),
    # key = "value" style assignments with a long opaque value.
    ("generic-secret", re.compile(
        r"""(?i)\b(?:api[_-]?key|secret|token|passw(?:or)?d|bot[_-]?token|auth[_-]?token)\b["']?\s*[:=]\s*["']([A-Za-z0-9_\-+/=.]{24,})["']""")),
]

# Values that look like secrets but are obviously placeholders.
PLACEHOLDER_RE = re.compile(
    r"(?i)(your[_-]?|example|placeholder|changeme|dummy|xxxx|<[^>]*>|\$\{|\$[A-Z_]+|redacted|test[_-]?token|fake)")

SKIP_EXTENSIONS = {".jar", ".png", ".jpg", ".jpeg", ".gif", ".ico", ".webp", ".zip", ".gz",
                   ".so", ".bin", ".apk", ".keystore", ".pdf", ".lock"}
MAX_FILE_BYTES = 2 * 1024 * 1024


def redact(value):
    if len(value) <= 8:
        return "****"
    return value[:4] + "…" + f"({len(value)} chars)"


def load_gitleaks_ignore(root):
    """Return a set of (path, rule, line) fingerprints from .gitleaksignore.

    gitleaks fingerprints are `path:rule:line` or `commit:path:rule:line`. Rule names
    differ between gitleaks and this script, so an entry suppresses any finding on that
    path + line.
    """
    entries = set()
    path = os.path.join(root, ".gitleaksignore")
    try:
        with open(path, encoding="utf-8") as fh:
            for raw in fh:
                line = raw.strip()
                if not line or line.startswith("#"):
                    continue
                parts = line.split(":")
                if len(parts) < 3 or not parts[-1].isdigit():
                    continue
                file_path = parts[-3] if len(parts) >= 3 else ""
                entries.add((file_path, int(parts[-1])))
    except OSError:
        pass
    return entries


def scan_text(rel_path, text):
    """Return findings [(rel_path, line_no, rule, redacted_value)] for one file's text."""
    findings = []
    for line_no, line in enumerate(text.splitlines(), 1):
        for rule, pattern in SECRET_RULES:
            for m in pattern.finditer(line):
                value = m.group(1) if m.groups() else m.group(0)
                if rule == "generic-secret" and PLACEHOLDER_RE.search(value):
                    continue
                if rule != "private-key" and PLACEHOLDER_RE.search(m.group(0)):
                    continue
                findings.append((rel_path, line_no, rule, redact(value)))
    return findings


def tracked_files(root):
    try:
        out = subprocess.run(["git", "-C", root, "ls-files", "-z"], capture_output=True,
                             check=True, timeout=60).stdout
    except (OSError, subprocess.SubprocessError):
        return None
    return [p for p in out.decode("utf-8", "replace").split("\0") if p]


def read_text(root, rel_path):
    full = os.path.join(root, rel_path)
    if os.path.splitext(rel_path)[1].lower() in SKIP_EXTENSIONS:
        return None
    try:
        if os.path.islink(full) or not os.path.isfile(full) or os.path.getsize(full) > MAX_FILE_BYTES:
            return None
        with open(full, "rb") as fh:
            data = fh.read()
    except OSError:
        return None
    if b"\0" in data[:8192]:
        return None
    return data.decode("utf-8", "replace")


def check_secrets(root, report, files=None):
    if files is None:
        files = tracked_files(root)
    if files is None:
        report.add(FAIL, "secrets", "could not list tracked files (is this a git checkout?)")
        return
    ignored = load_gitleaks_ignore(root)
    findings = []
    for rel in files:
        text = read_text(root, rel)
        if text is None:
            continue
        for f in scan_text(rel, text):
            if (f[0], f[1]) in ignored:
                continue
            findings.append(f)
    if findings:
        for rel, line_no, rule, shown in findings:
            report.add(FAIL, "secrets", f"{rel}:{line_no}: possible {rule} ({shown})")
    else:
        report.add(PASS, "secrets", f"no token/key patterns in {len(files)} tracked files")


# --------------------------------------------------------------------------- bind

PY_GATEWAY = "pixel-edge-server/pixel-agent-v2/server.py"
RS_GATEWAY = "pixel-edge-server/pixel-agent-v2/src/main.rs"
LOOPBACK = {"127.0.0.1", "localhost", "::1", "[::1]"}

PY_DEFAULT_RE = re.compile(r"""BIND_HOST\s*=\s*os\.environ\.get\(\s*["']BIND_HOST["']\s*,\s*["']([^"']*)["']""")
RS_DEFAULT_RE = re.compile(r"None\s*=>\s*IpAddr::V4\(\s*Ipv4Addr::(\w+)\s*\)")

# A wildcard bind in code / config: host-ish key followed by 0.0.0.0 (or `::` / `[::]`).
WILDCARD_BIND_RE = re.compile(
    r"""(?ix)
    (?:bind[_-]?host|host(?:name)?|bind|listen|addr(?:ess)?|--bind|--host|--listen|-b|-H)
    ["']?\s*[:=,(]?\s*["']?\s*(?:https?://)?
    (0\.0\.0\.0|\[::\]|::)(?=[\s"':/,)\]]|$)
    """)
BIND_SCAN_EXTENSIONS = {".sh", ".py", ".js", ".ts", ".rs", ".kt", ".json", ".yaml", ".yml",
                        ".toml", ".conf", ".service", ".env", ".ini"}


def is_comment(line):
    s = line.lstrip()
    return s.startswith(("#", "//", "*", "/*", "<!--")) and not s.startswith("#!")


def is_test_path(rel_path):
    parts = rel_path.replace("\\", "/").split("/")
    name = parts[-1]
    return "tests" in parts or "test" in parts or name.startswith("test_") or name.endswith("_test.py")


def find_wildcard_binds(rel_path, text):
    """Wildcard binds in code, skipping comments, Python docstrings and Rust test modules."""
    hits = []
    is_py = rel_path.endswith(".py")
    is_rs = rel_path.endswith(".rs")
    in_docstring = None  # the open triple quote, if inside one
    for line_no, line in enumerate(text.splitlines(), 1):
        if is_rs and line.strip().startswith("#[cfg(test)]"):
            break
        if is_py:
            if in_docstring:
                if in_docstring in line:
                    in_docstring = None
                continue
            for q in ('"""', "'''"):
                if line.count(q) % 2 == 1:
                    in_docstring = q
                    break
            if in_docstring or line.lstrip().startswith(('"""', "'''")):
                continue
        if is_comment(line):
            continue
        if WILDCARD_BIND_RE.search(line):
            hits.append((rel_path, line_no, line.strip()[:120]))
    return hits


def check_gateway_defaults(root, report):
    for rel, regex, ok_values, label in (
        (PY_GATEWAY, PY_DEFAULT_RE, LOOPBACK, "BIND_HOST default"),
        (RS_GATEWAY, RS_DEFAULT_RE, {"LOCALHOST"}, "default IpAddr"),
    ):
        text = read_text(root, rel)
        if text is None:
            report.add(WARN, "bind", f"{rel} not found; default bind not verified")
            continue
        m = regex.search(text)
        if not m:
            report.add(WARN, "bind", f"{rel}: could not find {label}; verify it by hand")
        elif m.group(1) in ok_values:
            report.add(PASS, "bind", f"{rel}: {label} is loopback ({m.group(1)})")
        else:
            report.add(FAIL, "bind", f"{rel}: {label} is {m.group(1)!r}, expected loopback")


def check_bind_env(report, environ=None):
    environ = os.environ if environ is None else environ
    value = environ.get("BIND_HOST", "").strip()
    if not value:
        return
    if value.strip("[]") in {"127.0.0.1", "localhost", "::1"}:
        report.add(PASS, "bind", f"BIND_HOST in this environment is loopback ({value})")
    else:
        report.add(WARN, "bind", f"BIND_HOST={value} in this environment: gateway would be reachable "
                                 "off-device (Wi-Fi / cellular / Tailscale)")


def check_binds(root, report, files=None, environ=None):
    check_gateway_defaults(root, report)
    check_bind_env(report, environ)
    if files is None:
        files = tracked_files(root) or []
    hits = []
    for rel in files:
        if os.path.splitext(rel)[1].lower() not in BIND_SCAN_EXTENSIONS or is_test_path(rel):
            continue
        text = read_text(root, rel)
        if text is not None:
            hits.extend(find_wildcard_binds(rel, text))
    if hits:
        for rel, line_no, snippet in hits:
            report.add(WARN, "bind", f"{rel}:{line_no}: wildcard bind: {snippet}")
    else:
        report.add(PASS, "bind", "no 0.0.0.0 / [::] binds in tracked scripts or configs")


# --------------------------------------------------------------------------- health

HEALTH_REQUIRED = {"status": str, "agent": str, "capabilities": list, "auth": str}
HEALTH_DEVICE_KEYS = ("device", "os", "uptime_seconds", "battery", "storage")
BATTERY_KEYS = ("percentage", "health", "temperature", "status")


def validate_health(payload, authorized=True):
    """Return a list of schema errors for a server.py /health payload ([] means valid).

    authorized=False means the request carried no (valid) bearer token: if the gateway
    reports auth == "bearer" it must not include device readings.
    """
    errors = []
    if not isinstance(payload, dict):
        return ["payload is not a JSON object"]
    for key, typ in HEALTH_REQUIRED.items():
        if key not in payload:
            errors.append(f"missing required key {key!r}")
        elif not isinstance(payload[key], typ):
            errors.append(f"{key!r} should be {typ.__name__}, got {type(payload[key]).__name__}")
    if payload.get("status") not in (None, "ok") and isinstance(payload.get("status"), str):
        errors.append(f"status is {payload['status']!r}, expected 'ok'")
    caps = payload.get("capabilities")
    if isinstance(caps, list) and not all(isinstance(c, str) for c in caps):
        errors.append("capabilities must be a list of strings")
    auth = payload.get("auth")
    if isinstance(auth, str) and auth not in ("bearer", "off"):
        errors.append(f"auth is {auth!r}, expected 'bearer' or 'off'")

    present = [k for k in HEALTH_DEVICE_KEYS if k in payload]
    if auth == "bearer" and not authorized and present:
        errors.append(f"anonymous caller received device readings: {', '.join(present)}")
    should_have_readings = auth == "off" or (auth == "bearer" and authorized)
    if should_have_readings:
        missing = [k for k in HEALTH_DEVICE_KEYS if k not in payload]
        if missing:
            errors.append(f"missing device readings: {', '.join(missing)}")
    if "uptime_seconds" in payload:
        up = payload["uptime_seconds"]
        if not isinstance(up, int) or isinstance(up, bool) or up < 0:
            errors.append("uptime_seconds must be a non-negative integer")
    if "battery" in payload:
        bat = payload["battery"]
        if not isinstance(bat, dict):
            errors.append("battery must be an object")
        else:
            missing = [k for k in BATTERY_KEYS if k not in bat]
            if missing:
                errors.append(f"battery missing keys: {', '.join(missing)}")
    if "storage" in payload and not isinstance(payload["storage"], dict):
        errors.append("storage must be an object")
    for key in ("device", "os"):
        if key in payload and not isinstance(payload[key], str):
            errors.append(f"{key!r} must be a string")
    return errors


MOCK_TOKEN = "mock-gateway-token-not-a-secret"


def mock_health_payload(auth_on, authorized):
    """The /health body server.py returns, with canned readings instead of Termux calls."""
    body = {
        "status": "ok",
        "agent": "pixel-8-alpha",
        "capabilities": ["chat", "telemetry", "camera", "sms", "sms_inbox", "torch", "vibrate"],
        "auth": "bearer" if auth_on else "off",
    }
    if not auth_on or authorized:
        body.update({
            "device": "Pixel 8 Pro",
            "os": "GrapheneOS (Android ARM64)",
            "uptime_seconds": 42,
            "battery": {"percentage": 80, "health": "GOOD", "temperature": 30.5, "status": "DISCHARGING"},
            "storage": {"total": "100G", "used": "40G", "available": "60G", "use_percent": "40%"},
        })
    return body


class MockGateway:
    """A loopback-only stand-in for the gateway's GET /health. No device required."""

    def __init__(self, auth_on=False, payload_fn=None):
        self.auth_on = auth_on
        self.payload_fn = payload_fn or mock_health_payload
        mock = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                if self.path.rstrip("/") != "/health":
                    self.send_response(404)
                    self.end_headers()
                    return
                authorized = self.headers.get("Authorization") == f"Bearer {MOCK_TOKEN}"
                body = json.dumps(mock.payload_fn(mock.auth_on, authorized)).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        self.server = http.server.HTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    @property
    def url(self):
        host, port = self.server.server_address[:2]
        return f"http://{host}:{port}/health"

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)


def fetch_health(url, token=None, timeout=5):
    req = urllib.request.Request(url, headers={"Accept": "application/json"})
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        status = resp.status
        ctype = resp.headers.get("Content-Type", "")
        body = resp.read().decode("utf-8")
    return status, ctype, json.loads(body)


def check_health_endpoint(report, url, label, token=None, authorized=True):
    try:
        status, ctype, payload = fetch_health(url, token=token)
    except (urllib.error.URLError, OSError, ValueError) as e:
        report.add(FAIL, "health", f"{label}: GET {url} failed: {e}")
        return
    errors = []
    if status != 200:
        errors.append(f"HTTP {status}, expected 200")
    if "application/json" not in ctype:
        errors.append(f"Content-Type {ctype!r}, expected application/json")
    errors.extend(validate_health(payload, authorized=authorized))
    if errors:
        for err in errors:
            report.add(FAIL, "health", f"{label}: {err}")
    else:
        report.add(PASS, "health", f"{label}: /health schema valid")


def check_health_mock(report, payload_fn=None):
    with MockGateway(auth_on=False, payload_fn=payload_fn) as gw:
        check_health_endpoint(report, gw.url, "mock (auth off)")
    with MockGateway(auth_on=True, payload_fn=payload_fn) as gw:
        check_health_endpoint(report, gw.url, "mock (bearer, anonymous)", authorized=False)
        check_health_endpoint(report, gw.url, "mock (bearer, authorized)", token=MOCK_TOKEN)


def check_health_live(report, url, token=None):
    host = urllib.parse.urlsplit(url).hostname or ""
    if host not in {"127.0.0.1", "localhost", "::1"}:
        report.add(WARN, "health", f"--health-url host {host!r} is not loopback; "
                                   "the gateway should only be reachable via adb forward")
    check_health_endpoint(report, url, "live (anonymous)", authorized=False)
    if token:
        check_health_endpoint(report, url, "live (authorized)", token=token)


# --------------------------------------------------------------------------- main

def repo_root():
    here = os.path.dirname(os.path.abspath(__file__))
    try:
        out = subprocess.run(["git", "-C", here, "rev-parse", "--show-toplevel"],
                             capture_output=True, check=True, timeout=30).stdout
        return out.decode().strip()
    except (OSError, subprocess.SubprocessError):
        return os.path.dirname(here)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--root", help="repository root (default: this checkout)")
    ap.add_argument("--only", choices=("secrets", "bind", "health"), action="append",
                    help="run only these checks (repeatable)")
    ap.add_argument("--health-url", help="also validate a running gateway, e.g. "
                                         "http://127.0.0.1:18790/health (via adb forward)")
    ap.add_argument("--strict", action="store_true", help="treat warnings as failures")
    args = ap.parse_args(argv)

    root = os.path.abspath(args.root) if args.root else repo_root()
    only = set(args.only or ("secrets", "bind", "health"))
    report = Report()
    files = tracked_files(root) if only & {"secrets", "bind"} else None

    if "secrets" in only:
        check_secrets(root, report, files)
    if "bind" in only:
        check_binds(root, report, files)
    if "health" in only:
        check_health_mock(report)
        if args.health_url:
            check_health_live(report, args.health_url, os.environ.get("GATEWAY_TOKEN") or None)

    report.render()
    return report.exit_code(strict=args.strict)


if __name__ == "__main__":
    sys.exit(main())
