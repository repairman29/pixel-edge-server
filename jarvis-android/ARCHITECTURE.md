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
| `ModelSlot` | `ModelSlot.kt` | Owns the native model: one load and one generation at a time, timeouts, safe close |
| `RequestGuard` | `RequestGuard.kt` | Browser hardening for the unauthenticated `:9090` API |
| `StartCommand` + `BootSequencer` | `ServiceLifecycle.kt` | Start/stop/restart decisions and one-at-a-time boot |
| `HttpApiServer` + `HealthReport` | `HttpApiServer.kt`, `HealthReport.kt` | Local OpenAI-compatible API and health endpoint on `127.0.0.1:9090` |
| `ToolExecutor` | `ToolExecutor.kt` | Runs the tools the gateway asks for (shell, files, …) |

### Ports

| Port | Who listens | Bind |
|---|---|---|
| 18790 | pixel-agent-v2 Python gateway `server.py` (Termux): the app's default | `127.0.0.1` |
| 18789 | OpenClaw/clawdbot or Rust gateway (Termux) | set by the gateway |
| 9090 | Jarvis `HttpApiServer` | `127.0.0.1` (the API is unauthenticated) |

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
Load it with `!use local` in Telegram or `POST /load-model`. Both load the model path set in
the app (they used to always load the default path), and a second request while a load is
running is answered "already loading" instead of starting another load.

**Local inference limits** (`ModelSlot`):

| Situation | Telegram reply | HTTP (`/infer`, `/v1/chat/completions`) |
|---|---|---|
| Another reply is generating for > 30 s | "busy, try again in 30s" | `503` + `Retry-After: 30` |
| A reply takes > 120 s | "didn't answer within 120s" | `504` |
| Model not loaded / unloaded | offline message | `503` |

A timed-out generation keeps running natively (MediaPipe calls can't be interrupted) and holds
the model until it ends, so the model is never used by two requests at once. Stopping the
service, or reloading the model, while a reply is generating closes the native model only after
that reply finishes. Closing it mid-generation crashed the process.

**Service lifecycle and crash recovery** (`JarvisService`, `StartCommand`, `BootSequencer`):

- After Android kills the process, the `START_STICKY` restart arrives with a null intent. The
  service now boots from the saved settings; before, it matched no branch and sat there with no
  HTTP API and no bot.
- A second Start (button tapped twice, boot receiver plus the activity, changed settings)
  cancels the running boot, stops the old bot, HTTP server and monitors, then boots once. Before,
  it ran a second Telegram poller on the same token (409 conflicts forever) and leaked a wakelock.
- Start after Stop recreates the coroutine scope instead of launching into a cancelled one.
  Stop then onDestroy shuts down once.
- An uncaught error in any service coroutine is logged and shown in the app; it no longer
  kills the process.
- If `startForeground` is refused (Android 12+ background-start limits), the service stops
  cleanly instead of crashing in a loop.
- `BootReceiver` also starts the service after an app update (`MY_PACKAGE_REPLACED`), and stays
  quiet on boot and update after the user pressed Stop.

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
