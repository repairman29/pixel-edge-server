"""Tests for pixel-edge-server/pixel-jarvis-keepalive.sh: restart backoff and recovery.

curl, pgrep and `date +%s` are shimmed in a fake $PREFIX/bin, so nothing touches a phone.
Run from the repo root: python3 -m pytest -q tests/  (or python3 -m unittest discover -s tests)
"""

import os
import shutil
import subprocess
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCRIPT = os.path.join(ROOT, "pixel-edge-server", "pixel-jarvis-keepalive.sh")
BASH = shutil.which("bash")
REAL_DATE = shutil.which("date")


@unittest.skipUnless(BASH and REAL_DATE, "needs bash and date")
class KeepaliveBackoffTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp)
        self.home = os.path.join(self.tmp, "home")
        self.prefix = os.path.join(self.tmp, "usr")
        os.makedirs(self.home)
        os.makedirs(os.path.join(self.prefix, "bin"))
        self.restarts = os.path.join(self.tmp, "restarts")
        self._shim("curl", 'printf "%s" "$(cat "$FAKE_HTTP_CODE_FILE")"')
        self._shim("pgrep", '[ "$(cat "$FAKE_HTTP_CODE_FILE")" = 200 ]')
        self._shim("date", f'if [ "$1" = "+%s" ]; then printf "%s\\n" "$FAKE_NOW"; else exec {REAL_DATE} "$@"; fi')
        self.start = os.path.join(self.home, "autoboot.sh")
        with open(self.start, "w") as f:
            f.write(f'echo restart >> "{self.restarts}"\n')
        self.code_file = os.path.join(self.tmp, "code")
        self.set_healthy(False)

    def _shim(self, name, body):
        path = os.path.join(self.prefix, "bin", name)
        with open(path, "w") as f:
            f.write(f"#!{BASH}\n{body}\n")
        os.chmod(path, 0o755)

    def set_healthy(self, healthy):
        with open(self.code_file, "w") as f:
            f.write("200" if healthy else "000")

    def run_at(self, now, **extra_env):
        env = {
            "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
            "TERMUX_HOME": self.home,
            "PREFIX": self.prefix,
            "START_SCRIPT": self.start,
            "FAKE_NOW": str(now),
            "FAKE_HTTP_CODE_FILE": self.code_file,
            "KEEPALIVE_BASE_S": "300",
            "KEEPALIVE_MAX_S": "1200",
        }
        env.update(extra_env)
        subprocess.run([BASH, SCRIPT], env=env, check=True, timeout=30)

    def restart_count(self):
        if not os.path.exists(self.restarts):
            return 0
        with open(self.restarts) as f:
            return len(f.read().split())

    def state(self):
        with open(os.path.join(self.home, ".jarvis-keepalive.state")) as f:
            return f.read().split()

    def log(self):
        with open(os.path.join(self.home, "jarvis-keepalive.log")) as f:
            return f.read()

    def test_first_restart_is_immediate_then_backs_off_exponentially(self):
        t = 10_000
        restarted_at = []
        # Supervisor cadence: one check every 300 s for 2 hours, stack never comes up.
        for i in range(24):
            before = self.restart_count()
            self.run_at(t + i * 300)
            if self.restart_count() > before:
                restarted_at.append(i * 300)
        # Waits after each restart: 300, 600, 1200, 1200 (cap), ...
        self.assertEqual(restarted_at[:5], [0, 300, 900, 2100, 3300])
        self.assertIn("backing off", self.log())

    def test_healthy_check_resets_backoff(self):
        self.run_at(1000)
        self.run_at(1300)
        self.assertEqual(self.state(), ["2", "1300"])
        self.set_healthy(True)
        self.run_at(1600)
        self.assertEqual(self.state(), ["0", "0"])
        self.assertIn("recovered after 2 restart(s)", self.log())
        self.set_healthy(False)
        self.run_at(1900)  # immediate again after a healthy period
        self.assertEqual(self.restart_count(), 3)

    def test_healthy_stack_is_left_alone(self):
        self.set_healthy(True)
        self.run_at(1000)
        self.assertEqual(self.restart_count(), 0)
        self.assertIn("healthy gateway=200 chat=200", self.log())

    def test_corrupt_state_file_is_treated_as_fresh(self):
        with open(os.path.join(self.home, ".jarvis-keepalive.state"), "w") as f:
            f.write("garbage; rm -rf /\n")
        self.run_at(5000)
        self.assertEqual(self.restart_count(), 1)
        self.assertEqual(self.state(), ["1", "5000"])

    def test_bad_backoff_settings_fall_back_to_defaults(self):
        self.run_at(1000, KEEPALIVE_BASE_S="-5", KEEPALIVE_MAX_S="abc")
        self.run_at(1200, KEEPALIVE_BASE_S="-5", KEEPALIVE_MAX_S="abc")
        self.assertEqual(self.restart_count(), 1)  # default 300 s backoff still applies


if __name__ == "__main__":
    unittest.main()
