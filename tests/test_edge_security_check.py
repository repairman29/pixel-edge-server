"""Unit tests for scripts/edge_security_check.py (stdlib unittest, no device needed).

Run from the repo root:
    python3 -m unittest discover -s tests -p 'test_edge_security_check.py' -v
"""

import importlib.util
import io
import os
import subprocess
import sys
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCRIPT = os.path.join(ROOT, "scripts", "edge_security_check.py")
WRAPPER = os.path.join(ROOT, "scripts", "verify-edge-security.sh")

_spec = importlib.util.spec_from_file_location("edge_security_check", SCRIPT)
esc = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(esc)

# Fake credentials are assembled at runtime so this file never contains a literal
# token-shaped string that would trip the scanner (or gitleaks) on the repo itself.
FAKE_GH = "ghp" + "_" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8"
FAKE_AWS = "AKIA" + "ABCDEFGHIJKLMNOP"
FAKE_TG = "123456789" + ":AA" + "B" * 33
FAKE_PEM = "-----BEGIN " + "RSA PRIVATE KEY-----"
FAKE_HF = "hf" + "_" + "abcdefghijklmnopqrstuvwxyzABCDEF"
FAKE_GENERIC = 'api_key = "' + "Zq8" * 10 + '"'


def git_repo(files):
    """Create a temp git repo with the given {path: content} committed to the index."""
    tmp = tempfile.TemporaryDirectory()
    root = tmp.name
    subprocess.run(["git", "init", "-q", root], check=True)
    for rel, content in files.items():
        full = os.path.join(root, rel)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "w", encoding="utf-8") as fh:
            fh.write(content)
    subprocess.run(["git", "-C", root, "add", "-A"], check=True)
    return tmp


def levels(report, check=None):
    return [lvl for lvl, chk, _ in report.items if check is None or chk == check]


class SecretScanTests(unittest.TestCase):
    def test_detects_known_token_shapes(self):
        for value, rule in ((FAKE_GH, "github-token"), (FAKE_AWS, "aws-access-key"),
                            (FAKE_TG, "telegram-bot-token"), (FAKE_PEM, "private-key"),
                            (FAKE_HF, "huggingface-token"), (FAKE_GENERIC, "generic-secret")):
            with self.subTest(rule=rule):
                findings = esc.scan_text("f.txt", f"x = 1\n{value}\n")
                self.assertIn(rule, [f[2] for f in findings])
                self.assertEqual(findings[0][1], 2)

    def test_findings_are_redacted(self):
        findings = esc.scan_text("f.sh", f"TOKEN={FAKE_GH}\n")
        self.assertTrue(findings)
        for f in findings:
            self.assertNotIn(FAKE_GH, f[3])

    def test_placeholders_and_env_refs_are_ignored(self):
        text = ('api_key = "YOUR_API_KEY_GOES_HERE_PLEASE_1234"\n'
                'token: "${GATEWAY_TOKEN_FROM_THE_ENVIRONMENT}"\n'
                'GATEWAY_TOKEN="$(cat ~/.gateway-token)"\n')
        self.assertEqual(esc.scan_text("cfg.yaml", text), [])

    def test_check_secrets_fails_on_tracked_secret(self):
        with git_repo({"a/config.json": f'{{"bot_token": "{FAKE_TG}"}}\n', "ok.txt": "hi\n"}) as root:
            report = esc.Report()
            esc.check_secrets(root, report)
            self.assertIn(esc.FAIL, levels(report, "secrets"))
            self.assertEqual(report.exit_code(), 1)
            self.assertNotIn(FAKE_TG, "".join(m for _, _, m in report.items))

    def test_check_secrets_passes_clean_repo(self):
        with git_repo({"README.md": "nothing here\n"}) as root:
            report = esc.Report()
            esc.check_secrets(root, report)
            self.assertEqual(levels(report, "secrets"), [esc.PASS])

    def test_gitleaksignore_suppresses_fingerprint(self):
        files = {"s.sh": f"\n{FAKE_AWS}\n", ".gitleaksignore": "s.sh:aws-access-key:2\n"}
        with git_repo(files) as root:
            report = esc.Report()
            esc.check_secrets(root, report)
            self.assertEqual(levels(report, "secrets"), [esc.PASS])

    def test_untracked_files_are_not_scanned(self):
        with git_repo({"README.md": "clean\n"}) as root:
            with open(os.path.join(root, "local.env"), "w") as fh:
                fh.write(f"TOKEN={FAKE_GH}\n")
            report = esc.Report()
            esc.check_secrets(root, report)
            self.assertEqual(levels(report, "secrets"), [esc.PASS])


class BindTests(unittest.TestCase):
    PY_OK = 'import os\nBIND_HOST = os.environ.get("BIND_HOST", "127.0.0.1").strip()\n'
    PY_BAD = 'import os\nBIND_HOST = os.environ.get("BIND_HOST", "0.0.0.0").strip()\n'
    RS_OK = "let ip = match h {\n    None => IpAddr::V4(Ipv4Addr::LOCALHOST),\n};\n"
    RS_BAD = "let ip = match h {\n    None => IpAddr::V4(Ipv4Addr::UNSPECIFIED),\n};\n"

    def _run(self, files, environ=None):
        with git_repo(files) as root:
            report = esc.Report()
            esc.check_binds(root, report, environ=environ or {})
            return report

    def test_loopback_defaults_pass(self):
        report = self._run({esc.PY_GATEWAY: self.PY_OK, esc.RS_GATEWAY: self.RS_OK})
        self.assertEqual(levels(report, "bind"), [esc.PASS, esc.PASS, esc.PASS])

    def test_wildcard_python_default_fails(self):
        report = self._run({esc.PY_GATEWAY: self.PY_BAD, esc.RS_GATEWAY: self.RS_OK})
        self.assertIn(esc.FAIL, levels(report, "bind"))

    def test_wildcard_rust_default_fails(self):
        report = self._run({esc.PY_GATEWAY: self.PY_OK, esc.RS_GATEWAY: self.RS_BAD})
        self.assertIn(esc.FAIL, levels(report, "bind"))

    def test_missing_gateways_warn_not_fail(self):
        report = self._run({"README.md": "x\n"})
        self.assertNotIn(esc.FAIL, levels(report, "bind"))
        self.assertIn(esc.WARN, levels(report, "bind"))

    def test_script_wildcard_bind_warns(self):
        files = {esc.PY_GATEWAY: self.PY_OK, esc.RS_GATEWAY: self.RS_OK,
                 "run.sh": "#!/bin/sh\nopenclaw gateway --host 0.0.0.0 --port 18789\n",
                 "cfg.yaml": "server:\n  host: '0.0.0.0'\n"}
        report = self._run(files)
        warned = [m for lvl, chk, m in report.items if lvl == esc.WARN]
        self.assertEqual(len(warned), 2, warned)
        self.assertEqual(report.exit_code(), 0)
        self.assertEqual(report.exit_code(strict=True), 1)

    def test_comments_docstrings_tests_and_rust_test_modules_skipped(self):
        files = {
            esc.PY_GATEWAY: '"""Doc.\nSet BIND_HOST=0.0.0.0 only on purpose.\n"""\n' + self.PY_OK +
                            'if bound not in ("0.0.0.0", "::"):\n    pass\n',
            esc.RS_GATEWAY: self.RS_OK + '#[cfg(test)]\nmod t { fn f() { b(&["--bind", "0.0.0.0"]); } }\n',
            "start.sh": "# do not use --host 0.0.0.0 here\nnode gw.js --host 127.0.0.1\n",
            "tests/test_x.py": 'BIND_HOST = "0.0.0.0"\n',
        }
        report = self._run(files)
        self.assertNotIn(esc.WARN, levels(report, "bind"), report.items)

    def test_bind_env(self):
        r = esc.Report()
        esc.check_bind_env(r, {"BIND_HOST": "0.0.0.0"})
        self.assertEqual(levels(r), [esc.WARN])
        r = esc.Report()
        esc.check_bind_env(r, {"BIND_HOST": "[::1]"})
        self.assertEqual(levels(r), [esc.PASS])
        r = esc.Report()
        esc.check_bind_env(r, {})
        self.assertEqual(levels(r), [])


class HealthSchemaTests(unittest.TestCase):
    def test_mock_payloads_validate(self):
        self.assertEqual(esc.validate_health(esc.mock_health_payload(False, False)), [])
        self.assertEqual(esc.validate_health(esc.mock_health_payload(True, False), authorized=False), [])
        self.assertEqual(esc.validate_health(esc.mock_health_payload(True, True), authorized=True), [])

    def test_missing_required_key(self):
        p = esc.mock_health_payload(False, False)
        del p["capabilities"]
        self.assertTrue(any("capabilities" in e for e in esc.validate_health(p)))

    def test_wrong_types_and_values(self):
        p = esc.mock_health_payload(False, False)
        p.update(status="degraded", auth="basic", uptime_seconds=-1, battery={"percentage": 5})
        errors = " | ".join(esc.validate_health(p))
        for needle in ("status", "auth", "uptime_seconds", "battery missing"):
            self.assertIn(needle, errors)

    def test_anonymous_leak_is_flagged(self):
        leaky = esc.mock_health_payload(True, True)  # readings present, auth=bearer
        errors = esc.validate_health(leaky, authorized=False)
        self.assertTrue(any("anonymous caller" in e for e in errors), errors)

    def test_non_object(self):
        self.assertEqual(esc.validate_health(["ok"]), ["payload is not a JSON object"])

    def test_mock_gateway_round_trip_passes(self):
        report = esc.Report()
        esc.check_health_mock(report)
        self.assertEqual(levels(report, "health"), [esc.PASS] * 3)

    def test_mock_gateway_binds_loopback(self):
        with esc.MockGateway() as gw:
            self.assertTrue(gw.url.startswith("http://127.0.0.1:"))

    def test_broken_gateway_fails(self):
        def leaky(auth_on, authorized):
            return esc.mock_health_payload(auth_on, True)
        report = esc.Report()
        esc.check_health_mock(report, payload_fn=leaky)
        self.assertIn(esc.FAIL, levels(report, "health"))

    def test_unreachable_live_url_fails(self):
        report = esc.Report()
        esc.check_health_endpoint(report, "http://127.0.0.1:1/health", "dead")
        self.assertEqual(levels(report), [esc.FAIL])


class ReportAndCliTests(unittest.TestCase):
    def test_summary_line(self):
        r = esc.Report()
        r.add(esc.PASS, "a", "x")
        r.add(esc.WARN, "b", "y")
        buf = io.StringIO()
        r.render(buf)
        self.assertIn("Summary: 1 pass, 1 warn, 0 fail -> WARN", buf.getvalue())

    def test_cli_on_clean_repo(self):
        files = {esc.PY_GATEWAY: BindTests.PY_OK, esc.RS_GATEWAY: BindTests.RS_OK}
        with git_repo(files) as root:
            env = {k: v for k, v in os.environ.items() if k != "BIND_HOST"}
            out = subprocess.run([sys.executable, SCRIPT, "--root", root], capture_output=True,
                                 text=True, env=env, timeout=60)
        self.assertEqual(out.returncode, 0, out.stdout + out.stderr)
        self.assertIn("-> PASS", out.stdout)

    def test_cli_on_dirty_repo(self):
        with git_repo({"leak.txt": FAKE_GH + "\n"}) as root:
            out = subprocess.run([sys.executable, SCRIPT, "--root", root, "--only", "secrets"],
                                 capture_output=True, text=True, timeout=60)
        self.assertEqual(out.returncode, 1)
        self.assertIn("-> FAIL", out.stdout)
        self.assertNotIn(FAKE_GH, out.stdout)

    def test_wrapper_syntax(self):
        out = subprocess.run(["bash", "-n", WRAPPER], capture_output=True, text=True)
        self.assertEqual(out.returncode, 0, out.stderr)


if __name__ == "__main__":
    unittest.main()
