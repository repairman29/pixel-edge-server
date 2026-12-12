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

**Telegram.** On HTTP 409 (another client is polling the same bot token, usually the
gateway or `pixel-agent`), polling backs off for 45 s instead of retrying every 5 s.
Use a given bot token in only one place.

The local model is not loaded automatically (it has crashed the app on some builds).
Load it with `!use local` in Telegram or `POST /load-model`.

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
  "telegram": { "running": false, "last_error": null, "allowlist_configured": true }
}
```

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
