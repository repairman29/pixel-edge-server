#!/usr/bin/env bash
# Push HF token to the Pixel so the gateway can use it. Token is read from scripts/.hf-token (gitignored).
# /sdcard is shared storage: any app with storage access can read it. The file is only staged
# there; the Termux step below MOVES it into Termux's private home and locks it to 0600.
set -e
umask 077
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TOKEN_FILE="$SCRIPT_DIR/.hf-token"
if [ ! -f "$TOKEN_FILE" ]; then
  echo "Create $TOKEN_FILE with your Hugging Face token (one line), or pass token as first argument."
  if [ -n "$1" ]; then
    echo "$1" > "$TOKEN_FILE"
    echo "Wrote token to $TOKEN_FILE"
  else
    exit 1
  fi
fi
TOKEN=$(cat "$TOKEN_FILE" | tr -d '\r\n')
if [ -z "$TOKEN" ]; then
  echo "Token file $TOKEN_FILE is empty." >&2
  exit 1
fi
chmod 600 "$TOKEN_FILE"
TMP="$(mktemp "${TMPDIR:-/tmp}/env.pixel-agent.XXXXXX")"
trap 'rm -f "$TMP"' EXIT
printf 'export HF_TOKEN=%q\n' "$TOKEN" > "$TMP"
adb push "$TMP" /sdcard/jarvis/.env.pixel-agent
echo "Pushed to shared storage. In Termux run NOW (moves it off /sdcard):"
echo "  mv /sdcard/jarvis/.env.pixel-agent ~/.env.pixel-agent && chmod 600 ~/.env.pixel-agent"
echo "Then run the gateway with: ~/run-gateway.sh  (or: source ~/.env.pixel-agent && ./pixel-agent-v2)"
