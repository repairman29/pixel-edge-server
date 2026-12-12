# Jarvis Android: architecture & onboarding

Start here if you're new to the app. This covers what runs where, how the app
behaves when the gateway or network goes away, how to check its health, and how
to build and test it. Setup for Termux, SSH and models is in [README.md](README.md),
[SETUP.md](SETUP.md) and [SSH_SETUP.md](SSH_SETUP.md).

## What runs where

```
                 Telegram (internet)
                        │  long polling (only when the gateway is down at boot)
                        ▼
┌──────────────────────── Pixel (one device, shared loopback) ────────────────────────┐
│                                                                                       │
│  Jarvis app (com.d6.jarvis)                       Termux                              │
│  ┌──────────────────────────────┐ HTTP 18790/89  ┌──────────────────────────────┐     │
│  │ JarvisService (foreground)   │──────────────▶ │ server.py :18790 (default) or │     │
│  │  ├ GatewayClient             │  /health       │ OpenClaw/clawdbot :18789      │     │
│  │  ├ GatewayHealthMonitor      │  /v1/chat/…    └──────────────┬───────────────┘     │
│  │  ├ LlmEngine (MediaPipe)     │                               │ LLM calls           │
│  │  ├ TelegramBot (fallback)    │   HTTP 9090 (127.0.0.1 only)  │                     │
│  │  └ HttpApiServer ◀───────────┼───────────────────────────────┘                     │
│  └──────────────────────────────┘                                                     │
└───────────────────────────────────────────────────────────────────────────────────────┘
```

| Component | File | Role |
|---|---|---|
| `JarvisService` | `JarvisService.kt` | Foreground service; boots everything, routes messages |
| `GatewayClient` | `GatewayClient.kt` | Talks to the gateway: health probe + OpenAI-style chat with a tool-call loop |
| `GatewayProtocol` | `GatewayProtocol.kt` | Pure request/response parsing for that chat protocol |
| `GatewayHealthMonitor` + `Backoff` | `GatewayHealthMonitor.kt`, `Backoff.kt` | Reconnect loop: probes the gateway, backs off while it's down |
| `BackendRouter` | `BackendRouter.kt` | Picks gateway vs. local model for each chat message |
| `LlmEngine` | `LlmEngine.kt` | On-device MediaPipe model (GPU first, CPU fallback). Loaded on demand |
| `TelegramBot` + `TelegramAccess` | `TelegramBot.kt`, `TelegramAccess.kt` | In-app Telegram bot and its allowlist |
| `ReconnectLoop` | `ReconnectLoop.kt` | Telegram long-poll retry loop: backoff, 409 handling, wake on network change |
| `NetworkWatcher` + `NetworkSnapshot` | `NetworkWatcher.kt`, `NetworkSnapshot.kt` | Follows the default network (Wi-Fi, cellular, VPN/Tailscale) |
| `PowerGuard` + `DeviceSensors` | `PowerGuard.kt`, `DeviceSensors.kt` | Thermal / battery guardrails for on-device inference |
| `HttpApiServer` + `HealthReport` | `HttpApiServer.kt`, `HealthReport.kt` | Local OpenAI-compatible API and health endpoint on `127.0.0.1:9090` |
| `ToolExecutor` | `ToolExecutor.kt` | Runs the tools the gateway asks for (shell, files, …) |

### Ports

| Port | Who listens | Bind |
|---|---|---|
| 18790 | pixel-agent-v2 Python gateway `server.py` (Termux): the app's default | `127.0.0.1` |
| 18789 | OpenClaw/clawdbot or Rust gateway (Termux) | set by the gateway |
| 9090 | Jarvis `HttpApiServer` | `127.0.0.1` (no token; Host/Origin/JSON guard, see "Local API guard") |

To reach 9090 from a computer, use `adb forward tcp:9090 tcp:9090` or
`ssh -L 9090:localhost:9090 …`. Both arrive on loopback.

> The app's gateway is set at runtime in the **GATEWAY URL** field (default
> `http://127.0.0.1:18790`, i.e. `server.py`; enter `18789` for OpenClaw/clawdbot). Only
> loopback URLs are accepted (`GatewayConfig.normalizeUrl`). The bearer token goes in
> **GATEWAY TOKEN**: paste `cat ~/.config/pixel-gateway/token` from Termux. Both are stored
> in the app-private `jarvis_prefs` and read on every service start.

## Resilience: what happens when things go away

**Gateway down at boot.** The app starts anyway. It starts the in-app Telegram bot
(the gateway normally owns Telegram), keeps the HTTP API up, and starts
`GatewayHealthMonitor`.

**Reconnect.** `GatewayHealthMonitor` probes `GET /health` (5 s timeout):
- every 30 s while the gateway is up;
- while it's down, with capped exponential backoff and jitter: 2 s, 4 s, 8 s, … up to 60 s.

It announces transitions only ("Gateway offline" / "Gateway reconnected") in the
app log and the notification.

**Gateway dies mid-conversation.** A connection failure, timeout or
502/503/504 marks the gateway unavailable at once and raises
`GatewayUnavailableException`. If the local model is loaded, the message is answered
locally. If not, the user gets a clear "gateway offline, reconnecting" reply instead
of an error string. 401/403 does not mark the gateway down: it means the token is wrong
or missing (GATEWAY TOKEN in the app; the reply says where to get it).

**Which backend answers** (`BackendRouter`):

| Prefer gateway (`!use …`) | Gateway up | Local model loaded | Answered by |
|---|---|---|---|
| yes | yes | any | gateway |
| yes | no | yes | local |
| no | any | yes | local |
| no | yes | no | gateway (local not loaded yet) |
| any | no | no | nobody: "offline" message |

**Telegram.** `ReconnectLoop` retries failed polls with capped exponential backoff and
jitter (2 s, 4 s, … up to 60 s; it used to retry every 5 s forever). On HTTP 409 (another
client is polling the same bot token, usually the gateway or `pixel-agent`), it waits 45 s.
Use a given bot token in only one place. `NetworkWatcher` follows the default network; when
it comes back online or switches transport (Wi-Fi ↔ cellular, Tailscale up/down), the bot
cancels its stale long poll and retries at once instead of finishing a long backoff.

**Thermal / battery guard** (`PowerGuard`, re-read every minute and before each local
generation):

| Condition | Level | Effect on local inference |
|---|---|---|
| battery ≥ 40 °C, or `PowerManager` thermal status `moderate` | throttle | at most one generation per 20 s |
| battery ≥ 45 °C (held until 42 °C), or thermal status `severe`+ | block | none; no model load either |
| battery ≤ 15 % and not charging (held until 20 % or charging) | block | none |

Unknown readings never block. While blocked, `BackendRouter` treats the local model as
unavailable, so chat goes to the gateway if it's up. `/infer`, `/v1/chat/completions` and
`/load-model` answer `503` with `Retry-After`; `!use local` explains why it refused. Level
changes are announced in the app log and notification.

The local model is not loaded automatically (it has crashed the app on some builds).
Load it with `!use local` in Telegram or `POST /load-model` (POST only; `GET` is 405). A second
load request while one is running is a no-op (`202 "already in progress"`): two native loads
at once leak GPU/NPU memory.

## Local API guard (`ApiGuard`)

Every request to `127.0.0.1:9090` passes the same browser checks as the gateways:

| Check | Refusal |
|---|---|
| `Host` is `127.0.0.1`, `localhost` or `[::1]` (any port, so `adb forward tcp:19090 tcp:9090` works) | 403 (DNS rebinding) |
| `Origin`, when sent, is `http://<Host>`; `Sec-Fetch-Site`, when sent, is `none` or `same-origin` | 403 (a web page you visit cannot drive the API) |
| A POST with a body is `Content-Type: application/json` | 415 |
| `Content-Length` is valid and at most 256 KiB | 400 / 411 / 413, before any buffer is allocated |
| `messages` entries are objects with a known role and content | 400 (was a 500) |

No CORS headers are sent. curl, the gateways and OpenClaw send no `Origin` and are unaffected.

## Local inference timeouts (`LocalInferenceGate`)

MediaPipe's `generateResponse` blocks and cannot be interrupted, so a timeout around it does
not return early on its own. `LocalInferenceGate` runs it on a worker and the caller only
waits for the result:

- One native generation at a time. A caller that times out gets its answer, but the native
  call keeps the slot until it really ends, so stuck calls never pile up.
- Waiting for the slot and generating share one 90 s deadline. If the slot does not free up in
  time, the reply is `503` + `Retry-After`; if the generation runs past the deadline, it is
  `504`. A model unloaded mid-request is `503 Model not loaded`. Telegram users get a short
  "busy" or "took too long" reply instead of an error.
- Reload and shutdown never close the native model under a running generation (that is a
  native use-after-free, which kills the process). The close waits until the generation
  returns, and `onDestroy` does not block on it.

## Service lifecycle and crash recovery (`ServiceLifecycle`)

| Event | Before | Now |
|---|---|---|
| Process killed (low memory, native crash); `START_STICKY` restarts it with a null intent | nothing started: no HTTP API, no Telegram | boots from the saved Telegram token and model path |
| Second START while running (Start button, quick reboot) | second boot: Telegram 409 Conflict, "address in use" on :9090, a leaked wake lock | reloads settings and replaces the bot and HTTP server in place; one wake lock |
| STOP, then `onDestroy` | everything shut down twice | shut down once |
| START after STOP on the same instance | nothing ran (cancelled scope) | boots with a fresh scope |
| Exception in a service coroutine | process crash, then a sticky restart into the same crash | logged and shown in the app |

## Health & diagnostics

`GET /health` (alias `GET /status`) on `127.0.0.1:9090`:

```jsonc
{
  "ok": true,                 // HTTP API is up
  "ready": false,             // local model loaded
  "error": null,              // local model load error
  "degraded": false,          // true when NO backend can answer chat right now
  "uptime_ms": 123456,
  "prefer_gateway": true,
  "active_backend": "gateway",   // gateway | local | none
  "gateway": {
    "url": "http://127.0.0.1:18790",
    "available": true,
    "auth_configured": true,
    "consecutive_failures": 0,
    "last_ok_at_ms": 1765500000000,
    "last_check_at_ms": 1765500000000,
    "last_latency_ms": 12,
    "last_error": null
  },
  "local_available": false,   // model loaded AND not paused by the guard
  "device": { "battery_pct": 81, "charging": true, "battery_temp_c": 33.4,
              "thermal_status": 0, "thermal": "none" },
  "guard": { "level": "ok", "local_inference_allowed": true, "reasons": [],
             "limits": { "throttle_temp_c": 40.0, "block_temp_c": 45.0, "resume_temp_c": 42.0,
                         "low_battery_pct": 15, "throttle_cooldown_ms": 20000 } },
  "network": { "connected": true, "validated": true, "online": true,
               "transports": ["wifi", "vpn"], "vpn": true, "metered": false, "changes": 3 },
  "telegram": { "running": false, "consecutive_failures": 0, "last_error": null,
                "last_ok_at_ms": null, "next_retry_at_ms": null, "network_wakeups": 0,
                "allowlist_configured": true }
}
```

`degraded` is true when no backend can answer: the gateway is down and the local model is
not loaded or is paused by the guard.

Alert on `degraded`. No secrets appear in this payload. In Telegram, `/status` and
`/gateway` show the same information.

Logs: `adb logcat -s JarvisService GatewayClient TelegramBot HttpApiServer`. Gateway
transitions are logged as `gateway_state=up|down url=… error=…`. The Telegram bot
token is never logged (it's part of every Telegram API URL, so URLs aren't logged
either).

## Security model

- **Telegram allowlist.** Set `jarvis.telegramAllowedUsers=<id>[,<id>…]` in
  `local.properties`. With it set, messages from anyone else are ignored. Without
  it, the bot only chats: device commands (`!shell`, `!exec`, `!python`, `!write`,
  `!read`, `!ls`, `!find`, `!ping`, `!system`, `!use`) are refused, and gateway chat
  runs without tools, because the tool loop can run shell commands. Same policy as
  `pixel-agent/agent.py`. Get your id from @userinfobot.
- **HTTP API** binds `127.0.0.1` only.
- **`JarvisService` is not exported.** Other apps can't start it with their own
  token or stop it.
- Secrets (`jarvis.telegramToken`, `jarvis.gatewayApiKey`) live in `local.properties`
  (gitignored) and end up in `BuildConfig`. Don't commit them. `jarvis.gatewayApiKey` is
  only the fallback when the GATEWAY TOKEN field is blank; prefer the field, which keeps the
  token out of the APK.

### `local.properties` example

```properties
sdk.dir=/path/to/Android/sdk
jarvis.telegramToken=123456:ABC...
jarvis.gatewayApiKey=...
jarvis.telegramAllowedUsers=123456789
```

## Build & test

```bash
cd jarvis-android
./gradlew assembleDebug          # APK
./gradlew testDebugUnitTest      # JVM unit tests (no device needed)
scripts/run-jvm-unit-tests.sh    # same tests, no Android SDK or Gradle (what CI runs)
```

Unit tests live in `app/src/test/java/com/d6/jarvis/`. They cover the gateway
protocol and tool-call loop (against `MockWebServer`), the reconnect and backoff
logic, backend routing, the Telegram allowlist, and the health report. Keep new
logic Android-free where you can (see `GatewayProtocol`, `BackendRouter`) so it can
be tested the same way.
