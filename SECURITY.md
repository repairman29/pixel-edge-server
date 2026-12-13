# Security Policy

Pixel Edge Server turns a personal Android phone (Pixel 8 Pro, GrapheneOS or stock Android,
Termux) into an always-on agent host. That phone holds your SMS inbox, camera, contacts and
messaging accounts, so a bug here is a bug on a device you carry. This document describes what
we defend against, how to run the stack safely, and how to report a problem.

## Supported versions

This project has no tagged releases. Only the tip of the default branch (`main`) gets
security fixes. If you run an older checkout, update before reporting.

| Component | Path | Supported |
| --- | --- | --- |
| Python gateway | `pixel-edge-server/pixel-agent-v2/server.py` | Yes |
| Rust gateway | `pixel-edge-server/pixel-agent-v2/src/main.rs` | Yes |
| Jarvis Android app | `jarvis-android/` | Yes |
| Termux helper and boot scripts | `pixel-edge-server/*.sh`, `pixel-edge-server/scripts/` | Best effort |
| Historical notes and experiments | other `*.md` under `pixel-edge-server/` | No; they can describe insecure setups that are no longer recommended |

## Reporting a vulnerability

**Do not open a public issue, pull request or discussion that describes the vulnerability.**

1. Use GitHub private vulnerability reporting: open the repository's **Security** tab and
   choose **Report a vulnerability**
   (`https://github.com/repairman29/pixel-edge-server/security/advisories/new`).
2. If that button is not shown, open a public issue titled `Security contact request` that
   contains **no technical details**, and the maintainer will arrange a private channel.

Include, where you can:

- the component and commit SHA;
- the bind address and auth mode you ran with (`BIND_HOST`, whether a gateway token was set);
- steps to reproduce, and what an attacker gains (for example: sends SMS, reads the inbox, runs
  shell commands, reads tokens);
- whether the attacker needs to be on the device, on the same LAN or Tailnet, or anywhere on the
  internet (for example, any Telegram user).

What to expect: this is a single-maintainer project with no service-level agreement. We aim to
acknowledge a report within 7 days and to agree on a fix and disclosure date with you. Please
allow up to 90 days before public disclosure, or less once a fix is on `main`. We will credit you
in the fix unless you ask us not to.

**Never include live secrets in a report.** That covers Telegram or Discord bot tokens, the
gateway bearer token, `HF_TOKEN`, SSH keys, and `~/.clawdbot` or `~/.openclaw` configs.
If a secret has already leaked, rotate it first (for example, regenerate the bot token with
BotFather) and then report.

## Threat model

### What we protect

| Asset | Where it lives |
| --- | --- |
| SMS send and inbox read | `/actuate/sms`, `/inbound/sms` and `/inbound/sync` in the Python gateway (through Termux:API) |
| Camera, torch, vibration | the `/actuate/*` routes in the Python gateway |
| Device telemetry | `/telemetry`; `/health` also carries readings when auth is on and the caller holds the token |
| LLM endpoint and compute | Jarvis HTTP API (`/infer`, `/v1/chat/completions`, `/load-model`), the gateway's `/chat` and `/v1/chat/completions` |
| Shell inside Termux | Termux bridge scripts and agent tools |
| Credentials | bot tokens, `GATEWAY_TOKEN` and `~/.config/pixel-gateway/token`, `HF_TOKEN`, SSH keys, `.env` files |

### Who we defend against

| Attacker | Where they are | Main defence |
| --- | --- | --- |
| A web page open in a browser on the phone, or on a Mac with an `adb forward` | Can make the browser send requests to `127.0.0.1` | Host-header check (blocks DNS rebinding), strict `Origin` check, no CORS headers, JSON-only POST bodies (see `server.py`, security contract items 2–4) |
| Another app installed on the phone | Can reach the phone's loopback if it has the INTERNET permission | Bearer token (`GATEWAY_TOKEN` or the token file) |
| A device on the same Wi-Fi, hotspot or Tailnet | Can reach any port bound to `0.0.0.0` or a LAN IP | Loopback bind by default; token required if you widen the bind |
| Any Telegram user who finds the bot's username | Anywhere on the internet | A chat-ID allowlist (required, see below) |
| Someone who reads the git history or a leaked APK | Offline | Secrets are kept out of git: see `.gitignore` and the 2026-12-08 history purge |

**Out of scope:** an attacker with physical access to an unlocked phone, root, or `adb` access;
compromise of the Android OS, Termux, or an upstream model provider; and the safety of what an
LLM writes when you have chosen to give it tools.

### Trust boundaries

```text
 Internet ──(Telegram / Discord Bot API, outbound polling)──┐
                                                            ▼
 LAN / Tailnet ──X (blocked by the loopback bind)──▶  [ Pixel 8 Pro ]
                                                      ├─ Jarvis app       :9090  (LLM HTTP API)
 Mac ──adb forward──▶ phone loopback 127.0.0.1 ─────▶ ├─ Python gateway   :18790 (SMS, camera, telemetry)
                                                      ├─ Rust gateway     :18789 (chat proxy)
 Other Android apps ──▶ phone loopback ─────────────▶ └─ OpenClaw / clawdbot gateway :18789
```

`adbd` connects to the **phone's** loopback, so `adb forward tcp:18790 tcp:18790` works with a
`127.0.0.1` bind. Nothing needs `0.0.0.0` to be reached from the Mac over USB.

## Loopback vs LAN binding

**Default to loopback.** Both gateways bind `127.0.0.1` out of the box:

- `pixel-agent-v2/server.py`: `BIND_HOST` defaults to `127.0.0.1` and `PORT` to `18790`.
- `pixel-agent-v2/src/main.rs`: `--bind <host>`, then `BIND_HOST`, then `127.0.0.1`; `PORT`
  defaults to `18789`.

A non-loopback bind (`0.0.0.0`, `::`, a LAN or Tailscale IP) refuses to start (exit 2) unless a
bearer token is set; with a token, both print a warning at startup.

Widen the bind only when a second machine really has to reach the phone without adb. When you
do:

1. **Set a token first.** For example:

   ```bash
   mkdir -p ~/.config/pixel-gateway
   head -c 32 /dev/urandom | base64 > ~/.config/pixel-gateway/token
   chmod 600 ~/.config/pixel-gateway/token
   ```

   Every route except `GET /` and `GET /health` then needs `Authorization: Bearer <token>`
   (the scheme is case-insensitive). Both gateways read the same token: the Python gateway
   (`server.py`, :18790) and the Rust gateway (`src/main.rs`, :18789) check `GATEWAY_TOKEN`,
   then this file, re-read per request so rotating it needs no restart. In the Jarvis app,
   paste it into GATEWAY TOKEN.
2. **Bind the narrowest address**, such as the phone's Tailscale IP, rather than `0.0.0.0`.
   A specific bound host is added to the allowed `Host` values automatically. List any other
   names in `GATEWAY_ALLOWED_HOSTS`.
3. **Prefer an overlay network** (Tailscale or WireGuard) with ACLs over a shared Wi-Fi network.
   Never port-forward the phone to the internet.
4. **Keep `SMS_RATE_PER_MIN`** at its default (10) or lower.

Even on loopback, **set a token anyway**: any app on the phone with the INTERNET permission can
reach `127.0.0.1`, and without a token it can send SMS or read the inbox through the gateway.

### Known wide binds on `main` (as of 2026-12)

These parts of the tree still listen beyond loopback, or document doing so. Treat them as
LAN-exposed until they are fixed:

| Location | Binding | Risk |
| --- | --- | --- |
| `pixel-jarvis-autoboot.sh` | writes `gateway.bind = "lan"` into `~/.clawdbot/clawdbot.json` and exports `BIND_LAN=1` | OpenClaw/clawdbot gateway on `:18789` is reachable from the LAN |
| `setup-resilient-jarvy.sh`, `jarvy-health-check.sh`, `start-chroot-master.sh` | `--bind lan` on `:18790` | Same |
| `start-gateway-debug.sh`, `start-gateway-native.sh`, `fix-gateway.sh`, `debug-gateway.sh`, `emergency-fix.sh` | `BIND_LAN=1` | Same |
| `TERMUX_OPENCLAW_INSTALL.md` | `--bind 0.0.0.0` | Same |

The Jarvis app's local API (`HttpApiServer`, :9090) binds `127.0.0.1` and has no token: only
on-device clients (the gateways, `adb forward`) are expected. It refuses browser traffic instead:
a non-loopback `Host` (DNS rebinding), `Sec-Fetch-Site: cross-site`/`same-site` (so an
`<img src=…/load-model>` on a web page can't start a model load), a foreign `Origin`,
non-JSON request bodies, and bodies over 1 MiB.

`MAKE_IT_WORK.md` and `OPENCLAW_SETUP.md` already use `--bind 127.0.0.1`; follow those. Until the
remaining ones are changed, run the phone only on a network you trust, and use a firewall or
Tailscale ACLs to block ports 9090, 18789 and 18790 from other hosts.

## Telegram allowlist (required)

A Telegram bot is public: anyone who learns or guesses its username can message it. The bot
reaches an LLM that can call tools (shell, SMS, files), so **a bot without an allowlist is
remote code execution for any Telegram user**.

Requirements for any deployment that enables Telegram, in the Jarvis app, OpenClaw/clawdbot, or a
bridge script:

1. **Allowlist numeric chat IDs (or user IDs), not usernames.** Usernames can be changed and
   reused. To find your own ID, message the bot once and read `message.chat.id` from the
   `getUpdates` response, or from the app log line `Message from <name> (<chatId>)`.
2. **Fail closed.** With an empty or missing allowlist, the bot must drop every message, not
   accept every message.
3. **Drop, don't reply.** Ignore messages from unknown chats rather than answering "not
   authorized", so the bot doesn't confirm it exists. Log the chat ID locally if you need it.
4. **No raw shell from chat.** Commands such as `!shell` that pass chat text to `sh -c` must
   not be reachable from Telegram, even for allowlisted users. A stolen Telegram session would
   otherwise be a shell on the phone.
5. **Treat the token as a password.** Keep it out of git (it was purged from history on
   2026-12-08) and out of world-readable files. If it is exposed, revoke it with BotFather
   (`/revoke`).

**Status on `main` (2026-12):** `jarvis-android/.../TelegramBot.kt` answers every chat that
messages it and has no allowlist. Until an allowlist lands on `main`, leave the Telegram token
empty in the Jarvis app. `pixel-jarvis-autoboot.sh` already disables the Telegram plugin and
strips `TELEGRAM_BOT_TOKEN` from `~/.clawdbot/.env` on every boot; Discord is the channel it
leaves on.

## Secrets hygiene

- `.gitignore` blocks `.env`, `*.apk`, `*.dex`, `*.so`, keystores, SSH keys
  (`id_ed25519*`, `id_rsa*`, `termux_key*`), `local.properties` and the `clawdbot-config*.json`
  files. Don't force-add them.
- **Don't commit or share a debug APK.** A 62 MB debug APK with the Termux SSH private key inside
  was purged from history on 2026-12-08.
- Keep tokens in files with mode `600` under `~/.config/` or `~/.clawdbot/`, not in shell
  history or in scripts.
- Before pushing, run a secret scanner (for example, `gitleaks detect`). `.gitleaksignore`
  lists the known false positives.

## Hardening checklist

- [ ] Gateways are bound to `127.0.0.1`, or to one specific overlay IP with a token set.
- [ ] `~/.config/pixel-gateway/token` exists, is mode `600`, and clients send it.
- [ ] No Telegram bot is running without a fail-closed numeric allowlist.
- [ ] No chat-reachable raw-shell command.
- [ ] Ports 9090, 18789 and 18790 can't be reached from another device: from a laptop on the
      same network, `nc -zv <phone-ip> 9090` (and the same for 18789 and 18790) is refused.
- [ ] `adb` is off, or authorized only for your own computers ("Revoke USB debugging
      authorizations" after lending a cable or computer).
- [ ] Termux `sshd` uses key auth only (`PasswordAuthentication no`).
- [ ] The phone receives OS security updates, and on GrapheneOS, auto-reboot is on.
