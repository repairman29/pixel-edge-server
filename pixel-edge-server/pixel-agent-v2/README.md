# pixel-agent-v2 (Rust)

Best-in-class Pixel agent: gateway + router + reflexive (Jarvis on device). **Runs on the Pixel** in Termux; the Mac is only for building and pushing the binary.

**Prerequisites:** Phase 1 done (Termux + Termux:API). See [GETTING_STARTED.md](../GETTING_STARTED.md). **Step-by-step:** [PHASE2_WORKING.md](../PHASE2_WORKING.md).

## Build and push (Mac → Pixel)

The Pixel runs **Linux (aarch64)**; a Mac build won’t run there. Use one of:

**A. Script (recommended)**, from `pixel-edge-server`:
```bash
./scripts/build-and-push-pixel.sh
```
Requires `cross` (`cargo install cross`) or a working `aarch64-unknown-linux-gnu` target + linker.

**B. Manual cross-compile**, in `pixel-agent-v2`:
```bash
cross build --release --target aarch64-unknown-linux-gnu
adb push target/aarch64-unknown-linux-gnu/release/pixel-agent-v2 /sdcard/jarvis/pixel-agent-v2
```
**C. Build in Termux**, push the project to the device, then in Termux: `pkg install rust -y`, `cd ~/pixel-agent-v2`, `cargo build --release`. Binary: `target/release/pixel-agent-v2`.

## Deploy and run on the Pixel

1. **Push the binary** (if you didn’t use the script): see paths above; destination `/sdcard/jarvis/pixel-agent-v2`.
2. **On the Pixel, in Termux:**
   ```bash
   cp /sdcard/jarvis/pixel-agent-v2 ~/pixel-agent-v2
   chmod +x ~/pixel-agent-v2
   ```
3. **Start Jarvis** on the Pixel (open the app so the HTTP API is listening on 9090). If the model doesn’t load at boot, you can try `curl -X POST http://127.0.0.1:9090/load-model` from Termux (same device), note this can crash the app on some devices.
4. **Run the gateway** in Termux:
   ```bash
   ./pixel-agent-v2
   ```
   Gateway listens on `127.0.0.1:18789` (loopback only; `adb forward` reaches it); it talks to Jarvis at `127.0.0.1:9090` on the same device.
5. **Chat** from the native app (when built) or from Termux: `curl -s -X POST http://127.0.0.1:18789/chat -H "Content-Type: application/json" -d '{"message":"hi"}'` (add `-H "Authorization: Bearer $(cat ~/.config/pixel-gateway/token)"` once a token is set)

All runtime is on the Pixel: no Mac in the loop.

The Jarvis app's `GatewayClient` uses the OpenAI-shaped route instead of `/chat`: `GET /health`,
then `POST /v1/chat/completions` (last message is the prompt). It answers in the OpenAI
`chat.completion` shape, 400 when there is no message text, and 502 with an `error` object when
neither Jarvis nor the HF fallback answers, so the app falls back to its own local model. The
request and response are pinned in [`contracts/gateway_chat.json`](../../contracts/README.md).
`"stream": true` gets server-sent events (`text/event-stream`): the whole reply in one
`chat.completion.chunk`, a final chunk with `finish_reason: "stop"`, then `data: [DONE]`. Both
gateways do this. Any other `stream` value is a 400, and errors stay plain JSON.

## Config (on device)

- **REFLEXIVE_URL**, default `http://127.0.0.1:9090` (Jarvis on same Pixel). Leave unset unless you point at another host.
- **REFLEXIVE_MODEL**, default `gemma-3b`; override if your backend expects a different model name.
- **PORT**, gateway listen port (default 18789).
- **BIND_HOST** (or `--bind <host>`), listen address, default `127.0.0.1`. Set `0.0.0.0` only on purpose: it exposes `/chat` on Wi-Fi / cellular / Tailscale, so any non-loopback bind refuses to start (exit 2) unless a bearer token is set, and prints a warning when it does start.
- **GATEWAY_TOKEN** / **GATEWAY_TOKEN_FILE** (default `~/.config/pixel-gateway/token`), bearer token, the same one `server.py` uses. When set, `/chat` needs `Authorization: Bearer <token>`; `GET /` and `GET /health` stay open. Without one, any app on the phone can use `/chat`, and the gateway prints a note at startup.
- **GATEWAY_MAX_BODY**, request body cap in bytes (default 1 MiB, same as `server.py`); larger bodies get 413. An invalid or zero value keeps the default.
- **GATEWAY_MAX_CONNECTIONS** (default 32), connections served at once (both gateways); one over the cap is closed on accept. An invalid or zero value keeps the default.
- **GATEWAY_TIMEOUT** (default 30 s, both gateways), how long a client gets to send a request's headers and body, and how long an idle kept-alive connection stays open. A body that does not arrive in time gets 408 (Rust); `server.py` drops the connection.
- **REFLEXIVE_TIMEOUT_SECS** (default 60) and **HF_TIMEOUT_SECS** (default 30), how long `/chat` waits for Jarvis and then for the optional Hugging Face fallback (`HF_TOKEN`). Jarvis's own errors (model not loaded, busy, thermal guard, its 120 s generation timeout) come back as readable `[Error: …]` replies.
- **GATEWAY_ALLOWED_HOSTS** / **GATEWAY_ALLOWED_ORIGINS**, comma-separated extras. The Rust gateway sends no CORS headers and answers 403 unless the `Host` header is `127.0.0.1:<port>`, `localhost:<port>`, `[::1]:<port>` or the bound address (DNS-rebinding guard), and unless any `Origin` header is same-origin. Add a host here if you reach it by name (e.g. a Tailscale MagicDNS name with `BIND_HOST` set).

## Troubleshooting

Both gateways answer errors as JSON `{"status": "error", "error": "..."}`. Find the status below.

| Symptom | Cause | Fix |
| --- | --- | --- |
| Exits at once with `error: refusing to bind 0.0.0.0` (exit 2) | Non-loopback `BIND_HOST` / `--bind` with no token | Set `GATEWAY_TOKEN` or write the token file, or use `BIND_HOST=127.0.0.1`. `adb forward` only needs loopback. |
| `error: invalid bind host` (exit 2) | `BIND_HOST` is not an IP address (Rust) | Use an IP such as `127.0.0.1` or `::1`, not a hostname. |
| `error: cannot listen on ...` | Port taken, usually a gateway that is already running | `pkill -f pixel-agent-v2` (or `pkill -f server.py` for :18790), then start again. |
| `401` + `WWW-Authenticate: Bearer` | Token missing, wrong, or sent without the `Bearer ` prefix | Send `Authorization: Bearer $(cat ~/.config/pixel-gateway/token)`. The token is case-sensitive; the scheme is not. Rotated the file? It is re-read per request, so update the client, not the gateway. |
| `403 forbidden: Host header not allowed` | Reached by a name or IP that is not loopback or the bound address | Add it to `GATEWAY_ALLOWED_HOSTS` (e.g. `my-pixel.tailnet.ts.net:18789`). |
| `403 forbidden: cross-origin request` | A browser page sent an `Origin` header | Expected for web pages. Allow a specific origin with `GATEWAY_ALLOWED_ORIGINS`. |
| `415` | Missing `Content-Type: application/json` | Add the header (`curl -H "Content-Type: application/json"`). |
| `400 invalid json` | Malformed JSON, a non-object body, NaN/Infinity, or a wrong field type (e.g. `"message": 5`) | Check the body with `python3 -m json.tool`. `/chat` takes `{"message": "<text>"}`. |
| `413` | Body over `GATEWAY_MAX_BODY` (default 1 MiB), checked against `Content-Length` before reading | Send less, or raise `GATEWAY_MAX_BODY` on the phone. |
| `408` (Rust) | The body did not arrive within `GATEWAY_TIMEOUT` (slow or dropped link) | Retry; on a very slow link raise `GATEWAY_TIMEOUT`. |
| Connection closed at once, no reply | Over `GATEWAY_MAX_CONNECTIONS` (default 32) open connections | Close idle connections or raise the cap. Refusals are not logged. |
| Log line `client hung up while Jarvis was working` (`server.py`) | The caller gave up before Jarvis answered | Expected. The call to Jarvis was aborted at once (Jarvis stops generating) and the breaker is not tripped. If it is frequent, raise the caller's timeout. |
| `411` (`server.py` only) | Chunked body without `Content-Length` | Send a normal body; `curl -d` does. |
| `502` on `/v1/chat/completions` | Neither Jarvis nor the HF fallback answered | The app falls back to its local model. Check that Jarvis is up: `curl -s http://127.0.0.1:9090/health`. |

Auth is checked before the body: a request without a valid token gets 401, never 400 or 413.

A client that hangs up mid-request frees everything on the way down: the Rust gateway drops the
handler and its call to Jarvis, `server.py` aborts its call to Jarvis within about 0.1 s, and
Jarvis cancels a generation (or a queued request) whose client is gone, so its one model slot is
free for the next caller.

## 503 / Jarvis crashes

The on-device model load (at boot or via `/load-model`) can crash the app on some devices. The stack is **Jarvis on Pixel only** (no paid APIs, no Mac as LLM). Until the crash is fixed or another on-device option is added, chat will work only when Jarvis stays up with the model loaded.

## Optional: test from Mac with adb forward

To hit the gateway from your Mac while it runs on the Pixel: `adb forward tcp:18789 tcp:18789`, then `curl -X POST http://127.0.0.1:18789/chat -H "Content-Type: application/json" -d '{"message":"hi"}'`.

## Phases

- **Phase 2:** `/chat` → reflexive (Jarvis 9090 on Pixel). Pass test checkpoint.
- **Phase 3–5:** Heartbeat, outbox, memory, app, voice, see [BLUEPRINT_BEST_IN_CLASS.md](../BLUEPRINT_BEST_IN_CLASS.md).

## Python gateway (`server.py`)

`server.py` is the live Python edge gateway on :18790 (stdlib only, runs in Termux). It is the
single home of the gateway: Froogle's `launch/scripts/pixel_gateway.py` was a fork and is now a
shim that execs this file. The full security contract and every env var are in the module
docstring. Short version:

- Binds `127.0.0.1` by default (`BIND_HOST`). `adb forward tcp:18790 tcp:18790` lands on the
  phone's loopback, so that is all adb needs.
- Host and Origin checks, JSON-only POSTs, no CORS, input validation, no `shell=True`,
  SMS rate limit (`SMS_RATE_PER_MIN`, default 10).
- Bearer token, OFF by default. The token is `GATEWAY_TOKEN` if set, else the contents of
  `GATEWAY_TOKEN_FILE` (default `~/.config/pixel-gateway/token`, whitespace stripped). If
  neither exists, auth stays off. When on, every route except `GET /` and `GET /health` needs
  `Authorization: Bearer <token>` (compared with `hmac.compare_digest`), and every Mac caller
  must send it. That covers `/telemetry`, `/inbound/sms` + `/sms/inbox`, `/inbound/sync`,
  `/chat`, `/v1/chat/completions` and every `/actuate/*` route (sms, camera, torch, vibrate).
  `GET /health` stays open and reports `"auth": "bearer"` or `"off"`; with auth on it shows
  battery, storage and uptime only to a caller that sends the token. To turn auth on:
  `mkdir -p ~/.config/pixel-gateway && head -c 32 /dev/urandom | base64 > ~/.config/pixel-gateway/token && chmod 600 ~/.config/pixel-gateway/token`. No restart needed: the file is re-read on every request.
- Every connection has a socket timeout (`GATEWAY_TIMEOUT`, default 30 s), so a client that stalls
  mid-request cannot hold a thread forever; a body shorter than its `Content-Length` is a 400.
  At most `GATEWAY_MAX_CONNECTIONS` (default 32) handler threads run at once. A write to a
  client that already hung up logs one line instead of a traceback.
  `BIND_HOST=::1` (IPv6 loopback) works.
- Camera output is confined to `CAMERA_DIRS` (default `/sdcard`), `.jpg`/`.jpeg` names only.
- `/inbound/sync` posts only to `INBOUND_SYNC_URL` (default `http://127.0.0.1:8795/incoming`).

Tests run on the Mac with every Termux call mocked: `pytest -q tests/`. Rust: `cargo test --locked`,
`cargo clippy --locked --all-targets -- -D warnings`, `cargo audit`. CI runs all of these
(`.github/workflows/ci.yml`).
