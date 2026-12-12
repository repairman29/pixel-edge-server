#!/data/data/com.termux/files/usr/bin/bash
# Health check + self-heal for the Jarvis stack; pixel-jarvis-supervisor.sh runs it every 300 s.
#
# Healthy (clawdbot-gateway process up, gateway and chat ports answer 200): reset the backoff.
# Unhealthy: restart via pixel-jarvis-autoboot.sh, with exponential backoff between consecutive
# restarts (KEEPALIVE_BASE_S x 2^(n-1), capped at KEEPALIVE_MAX_S) so a stack that cannot come
# up (no network, bad config, phone too hot) is not restarted every 5 minutes forever. The first
# restart after a healthy period is immediate. State: KEEPALIVE_STATE ("<restarts> <epoch>").
#
# Every path and URL can be overridden from the environment (used by the tests).

TERMUX_HOME="${TERMUX_HOME:-/data/data/com.termux/files/home}"
PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
HEALTH_LOG="${HEALTH_LOG:-$TERMUX_HOME/jarvis-keepalive.log}"
START_SCRIPT="${START_SCRIPT:-$TERMUX_HOME/pixel-jarvis-autoboot.sh}"
STATE_FILE="${KEEPALIVE_STATE:-$TERMUX_HOME/.jarvis-keepalive.state}"
GATEWAY_URL="${JARVIS_GATEWAY_URL:-http://127.0.0.1:18789/}"
CHAT_URL="${JARVIS_CHAT_URL:-http://127.0.0.1:18888/}"
BASE_S="${KEEPALIVE_BASE_S:-300}"
MAX_S="${KEEPALIVE_MAX_S:-3600}"

mkdir -p "$TERMUX_HOME/tmp"
touch "$HEALTH_LOG"
exec >> "$HEALTH_LOG" 2>&1

export HOME="$TERMUX_HOME"
export PATH="$PREFIX/bin:$PATH"
export TMPDIR="$TERMUX_HOME/tmp"
export TMP="$TMPDIR"
export TEMP="$TMPDIR"

log() {
  printf '[%s] %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*"
}

is_uint() {
  case "$1" in ''|*[!0-9]*) return 1 ;; *) return 0 ;; esac
}

is_uint "$BASE_S" && [ "$BASE_S" -gt 0 ] || BASE_S=300
is_uint "$MAX_S" && [ "$MAX_S" -ge "$BASE_S" ] || MAX_S=3600

# Seconds to wait after the n-th consecutive restart before the next one.
backoff_for() {
  local n="$1" d="$BASE_S"
  while [ "$n" -gt 1 ] && [ "$d" -lt "$MAX_S" ]; do
    d=$((d * 2))
    n=$((n - 1))
  done
  [ "$d" -gt "$MAX_S" ] && d="$MAX_S"
  printf '%s' "$d"
}

restarts=0
last_restart=0
if [ -r "$STATE_FILE" ]; then
  read -r restarts last_restart < "$STATE_FILE" || true
fi
is_uint "$restarts" || restarts=0
is_uint "$last_restart" || last_restart=0

save_state() {
  printf '%s %s\n' "$1" "$2" > "$STATE_FILE.tmp" && mv -f "$STATE_FILE.tmp" "$STATE_FILE"
}

probe() {
  curl -s -m 10 -o /dev/null -w '%{http_code}' "$1" 2>/dev/null || printf '000'
}

gateway_code="$(probe "$GATEWAY_URL")"
chat_code="$(probe "$CHAT_URL")"

if pgrep -f 'clawdbot-gateway' >/dev/null 2>&1 && [ "$gateway_code" = "200" ] && [ "$chat_code" = "200" ]; then
  if [ "$restarts" -gt 0 ]; then
    log "healthy gateway=$gateway_code chat=$chat_code (recovered after $restarts restart(s))"
  else
    log "healthy gateway=$gateway_code chat=$chat_code"
  fi
  save_state 0 0
  exit 0
fi

now="$(date +%s)"
if [ "$restarts" -gt 0 ]; then
  wait_s="$(backoff_for "$restarts")"
  elapsed=$((now - last_restart))
  if [ "$elapsed" -ge 0 ] && [ "$elapsed" -lt "$wait_s" ]; then
    log "unhealthy gateway=$gateway_code chat=$chat_code -- backing off (restart #$((restarts + 1)) in $((wait_s - elapsed))s)"
    exit 0
  fi
fi

restarts=$((restarts + 1))
save_state "$restarts" "$now"
log "unhealthy gateway=$gateway_code chat=$chat_code -- restarting (attempt $restarts, next backoff $(backoff_for "$restarts")s)"
if [ -x "$PREFIX/bin/bash" ]; then
  "$PREFIX/bin/bash" "$START_SCRIPT"
else
  bash "$START_SCRIPT"
fi
