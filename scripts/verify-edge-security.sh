#!/usr/bin/env bash
# Zero-device security & health verification for pixel-edge-server.
#
# Needs only bash, git and python3 (stdlib). No phone, adb or Termux.
#   1. secrets  tracked files scanned for tokens / private keys (redacted output)
#   2. bind     gateways default to 127.0.0.1; 0.0.0.0 binds in scripts/configs are warned
#   3. health   /health schema validated against a local mock gateway on 127.0.0.1
#
# Usage:
#   scripts/verify-edge-security.sh                 # all checks
#   scripts/verify-edge-security.sh --strict        # warnings fail too
#   scripts/verify-edge-security.sh --only secrets  # one check (repeatable)
#   GATEWAY_TOKEN=... scripts/verify-edge-security.sh \
#       --health-url http://127.0.0.1:18790/health  # also check a real gateway via adb forward
#
# Exit: 0 pass (warnings allowed), 1 fail, 2 usage / environment error.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
checker="$here/edge_security_check.py"

if ! command -v python3 >/dev/null 2>&1; then
  echo "[FAIL] setup: python3 not found" >&2
  exit 2
fi
if ! command -v git >/dev/null 2>&1; then
  echo "[FAIL] setup: git not found" >&2
  exit 2
fi
if [[ ! -f "$checker" ]]; then
  echo "[FAIL] setup: $checker missing" >&2
  exit 2
fi

echo "== pixel-edge-server security & health verification (no device required)"
set +e
python3 -I "$checker" "$@"
rc=$?
set -e
case "$rc" in
  0) echo "== result: PASS (exit 0)" ;;
  1) echo "== result: FAIL (exit 1)" ;;
  *) echo "== result: ERROR (exit $rc)" ;;
esac
exit "$rc"
