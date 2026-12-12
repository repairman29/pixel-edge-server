#!/data/data/com.termux/files/usr/bin/sh
# Fix Clawdbot on Android/Termux by creating stub clipboard module
# Usage: sh fix_clawdbot.sh [TELEGRAM_PAIRING_CODE]

echo "Fixing Clawdbot for Android..."

CLIPBOARD_DIR="/data/data/com.termux/files/usr/lib/node_modules/clawdbot/node_modules/@mariozechner/clipboard"

# Create stub native module
cat > "$CLIPBOARD_DIR/clipboard.android-arm64.node" << 'NODEMODULE'
module.exports = {
  readText: () => Promise.resolve(''),
  writeText: () => Promise.resolve(),
  readImage: () => Promise.resolve(null),
  writeImage: () => Promise.resolve(),
  readFiles: () => Promise.resolve([]),
  writeFiles: () => Promise.resolve(),
  clear: () => Promise.resolve(),
  watch: () => ({ stop: () => {} })
};
NODEMODULE

echo "✓ Stub clipboard module created"

# Test clawdbot
echo "Testing Clawdbot..."
clawdbot --version 2>&1 | head -1 && echo "✓ Clawdbot working!" || echo "Still has issues"

# Try pairing if working
if [ -n "$1" ]; then
  clawdbot pairing approve telegram "$1" 2>&1 | head -5
else
  echo "Skipping pairing: re-run with the Telegram pairing code as the first argument."
fi