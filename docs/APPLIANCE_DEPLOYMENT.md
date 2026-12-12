# 24/7 Appliance Deployment (Pixel 8 Pro)

This guide covers running the Pixel 8 Pro as an always-on, always-plugged-in edge server: how to
protect the battery, keep heat down, stop Android from putting the stack to sleep, and check that
everything is back up after a reboot.

Every script and path named here exists in this repository. Where a setting depends on the OS
build (stock Pixel OS or GrapheneOS, and its version), the guide says so; check the exact menu
names on your own phone.

> Read [`SECURITY.md`](../SECURITY.md) first. An appliance runs unattended, so a wide bind or an
> open Telegram bot stays exposed for weeks before anyone notices.

## 1. What runs, and where

| Process | Started by | Port | Health check |
| --- | --- | --- | --- |
| Jarvis Android app (`JarvisService`, foreground service) | `BootReceiver` on `BOOT_COMPLETED` | 9090 | `curl -s http://127.0.0.1:9090/health` |
| OpenClaw/clawdbot gateway | `pixel-jarvis-autoboot.sh` | 18789 | `curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18789/` |
| Pixel chat server (`scripts/pixel-chat-server.js` in `~/JARVIS`) | `pixel-jarvis-autoboot.sh` | 18888 | `curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18888/` |
| Ollama-compatible proxy (`~/JARVIS/scripts/ollama-proxy.js`, forwards to :8889) | `pixel-jarvis-autoboot.sh` | 11434 | `curl -s http://127.0.0.1:11434/api/tags` |
| Python edge gateway (`pixel-agent-v2/server.py`) | started by hand or by your own boot script | 18790 | `curl -s http://127.0.0.1:18790/health` |
| Supervisor loop | `~/.termux/boot/start-jarvis` → `pixel-jarvis-supervisor.sh` | n/a | `tail ~/jarvis-supervisor.log` |

`pixel-jarvis-supervisor.sh` runs `pixel-jarvis-autoboot.sh` once, then every 300 s runs
`pixel-jarvis-keepalive.sh`. The keepalive restarts the stack unless a `clawdbot-gateway` process
exists **and** both `:18789` and `:18888` return HTTP 200. This replaces cron, so it works
without `crontab` (see `pixel-edge-server/PIXEL_JARVIS_BOOT.md`).

Consecutive restarts back off exponentially: the first is immediate, then the keepalive waits
300 s, 600 s, 1200 s, … up to 1 h between restarts (`KEEPALIVE_BASE_S`, `KEEPALIVE_MAX_S`). One
healthy check resets it. State is kept in `~/.jarvis-keepalive.state`; delete it to force an
immediate restart on the next check.

## 2. Battery: charging limits for 24/7 power

A lithium-ion cell that sits at 100 % charge and warm ages fastest. A phone that stays plugged in
forever spends all its time in that state unless you cap the charge.

**Do:**

1. **Turn on the 80 % charge limit, if your build has it.** On recent Pixel OS releases for the
   Pixel 8 Pro, go to **Settings → Battery → Charging optimization → Limit to 80%**. Recent
   GrapheneOS builds expose a similar charge-limit option under **Settings → Battery**. Menu names
   vary between builds; look for "charging optimization" or "charge limit". This is the single
   most effective step for a 24/7 phone.
2. **If you don't have a charge limit, use Adaptive Charging** (**Settings → Battery → Adaptive
   Charging** on Pixel OS). It's weaker than a hard cap, because it targets an alarm time.
3. **Use a wired USB-C charger** that does USB Power Delivery, with a good cable. A low-power
   (around 15–18 W) charger is enough to hold a capped phone and makes less heat than a fast
   charger.
4. **Don't use a wireless (Qi) pad for 24/7 duty.** Wireless charging wastes energy as heat in the
   coil, right next to the battery.
5. **Watch battery health** through the gateway or Termux:

   ```bash
   termux-battery-status            # JSON: percentage, health, status, temperature, plugged
   # or, with the token if auth is on:
   curl -s -H "Authorization: Bearer $(cat ~/.config/pixel-gateway/token)" \
     http://127.0.0.1:18790/telemetry
   ```

   On recent Pixel OS releases, **Settings → Battery → Battery health** also shows capacity.
6. **Inspect the battery every month.** Check for swelling: a back panel lifting or the screen
   separating from the frame. Swelling means **unplug and retire the device now**; don't keep
   charging it.

**Don't:**

- Use a third-party "battery limiter" app that needs root. GrapheneOS and stock builds don't
  need root to run this stack, and rooting widens the attack surface in `SECURITY.md`.
- Toggle charging with a smart plug, swinging between 20 % and 80 %, if a built-in limit exists.
  The extra cycles do more harm than a steady capped float.

## 3. Thermal guidance

Heat is the other half of battery wear, and it also makes the CPU throttle, which slows local
inference.

- **Take the case off**, and stand the phone upright or on a metal or ventilated stand so air
  reaches the back glass.
- **Keep it out of sunlight** and away from other heat sources (routers, NAS, monitors). Don't
  put it in a closed drawer or cabinet.
- **Keep the screen off.** Don't turn on **Developer options → Stay awake** on an OLED appliance:
  it adds heat and burns in the screen. The wakelocks in section 4 keep the CPU running with the
  screen off.
- **Targets for battery temperature** (from `termux-battery-status` → `temperature`, in °C):

  | Range | Meaning | Action |
  | --- | --- | --- |
  | Below 35 °C | Healthy idle or light load | None |
  | 35–40 °C | Under sustained load | OK for a while; check airflow if it stays here for hours |
  | 40–45 °C | Hot | Reduce load: stop local LLM inference and fall back to a remote model |
  | Above 45 °C | Too hot | Android will slow or stop charging and throttle the CPU. Stop heavy work and fix cooling |

  These are operating targets for this project, not manufacturer limits.
- **Local model load is the main heat source.** The Jarvis app's on-device LLM and a llama.cpp
  server (port 8889 in `CHROOT_MASTER_ARCHITECTURE.md`) can hold the SoC at full load. For 24/7
  duty, consider a hosted primary model, with local inference on demand. As shipped,
  `pixel-jarvis-autoboot.sh` sets the primary model to `ollama/Granite 4.0 Helper 1B`, a small
  local model served through the `:11434 → :8889` proxy, so every reply runs on the phone. (The
  Groq model in `PIXEL_JARVIS_BOOT.md` describes an older version of the script.)
- **Built-in guardrails.** Both the Jarvis app and the Python gateway apply these targets to
  on-device inference automatically (same thresholds, with hysteresis so they don't flap):

  | Condition | Jarvis app (`PowerGuard`) | Python gateway (`EdgeGuard`) |
  | --- | --- | --- |
  | Battery ≥ 40 °C, or Android thermal status `moderate` | **throttle**: at most one local generation per 20 s | reported only |
  | Battery ≥ 45 °C (until it cools to 42 °C), or thermal status `severe` or worse | **block**: no local inference or model load; the gateway path keeps working | **block**: skips the reflexive model and answers with the rule-based reply |
  | Battery ≤ 15 % and not charging (until 20 % or charging) | **block** | **block** |

  A blocked Jarvis request gets HTTP 503 with `Retry-After`; the gateway honours that header
  before it calls Jarvis again. Unknown readings never block. The gateway's thresholds can be
  changed with `EDGE_THROTTLE_TEMP_C`, `EDGE_BLOCK_TEMP_C`, `EDGE_RESUME_TEMP_C`,
  `EDGE_LOW_BATTERY_PCT` and `EDGE_RESUME_BATTERY_PCT`.
- **Simple temperature check.** Both `/health` endpoints (section 6) show the current reading and
  guard level. By hand:

  ```bash
  termux-battery-status | grep -E '"(temperature|status|percentage)"'
  ```

## 4. Keeping Android from killing the stack

Android tries hard to suspend background work. An appliance needs every one of these settings.

### 4.1 Wakelocks (already in code)

| Component | Mechanism | Control |
| --- | --- | --- |
| Jarvis app | `PowerManager.PARTIAL_WAKE_LOCK` named `Jarvis::InferenceLock`, held by the foreground `JarvisService` | Always on while the service runs |
| Python gateway | runs `termux-wake-lock` at start | `GATEWAY_WAKELOCK=0` turns it off (default `1`) |
| Autoboot | `pixel-jarvis-autoboot.sh` runs `termux-wake-lock` if it's installed | needs the `termux-api` package and the Termux:API app |

You can also hold the lock by hand from Termux with `termux-wake-lock`, or with **Acquire
wakelock** in the Termux notification. Release it with `termux-wake-unlock`.

### 4.2 Battery optimization (Doze and App Standby)

For **each** of **Termux**, **Termux:API**, **Termux:Boot** and **Jarvis**:

1. **Settings → Apps → *app* → App battery usage → Unrestricted.** The menu name varies a little
   by OS version, for example "Battery → Unrestricted".
2. **Notifications stay on.** The foreground-service notification is what keeps
   `JarvisService` alive; don't block it.
3. **Turn off "Pause app activity if unused"** (or "Remove permissions if app isn't used") on the
   same app info screen.

From a computer with `adb`, you can confirm or force the Doze allowlist:

```bash
adb shell dumpsys deviceidle whitelist              # list allowlisted packages
adb shell dumpsys deviceidle whitelist +com.termux  # add Termux
adb shell dumpsys deviceidle whitelist +com.termux.api
adb shell dumpsys deviceidle whitelist +com.termux.boot
adb shell dumpsys deviceidle whitelist +com.d6.jarvis
adb shell am get-standby-bucket com.termux          # 5 or 10 = active
```

To test that the stack survives deep Doze without waiting hours:

```bash
adb shell dumpsys battery unplug
adb shell dumpsys deviceidle force-idle
# ...check the health endpoints in section 6 from adb shell, then restore:
adb shell dumpsys deviceidle unforce
adb shell dumpsys battery reset
```

### 4.3 Phantom process killer (Android 12+)

Android kills "phantom" child processes, which is exactly what Termux's `node`, `python` and
`proot` processes are. Run this from a computer with the phone connected:

```bash
pixel-edge-server/scripts/phantom_bypass.sh
```

It sets `max_phantom_processes` to `2147483647`, turns off
`settings_enable_monitor_phantom_procs`, and makes the device config persistent. An OS update or a
reboot can reset these settings, so the post-reboot checklist re-checks them. On Android 14 and
later, **Developer options → Disable child process restrictions** does the same thing, if your
build shows it.

### 4.4 Other settings

- **Turn off Battery Saver** and its automatic schedule (**Settings → Battery → Battery Saver**).
- **Wi-Fi:** keep it on during sleep. Turn off MAC randomization for your home network only if a
  DHCP reservation needs a stable address.
- **System updates:** let them install, but expect a reboot. Do the post-reboot checklist after
  every update.
- **GrapheneOS auto-reboot:** it's a security feature that clears keys from memory. Keep it on and
  rely on the boot path below. Until the first unlock after a reboot, the device is in
  "Before First Unlock" state and Termux:Boot can't run.

## 5. Boot path

```text
power on → unlock once (credential-encrypted storage) →
  ├─ BootReceiver (Jarvis) ─▶ JarvisService.start()  [needs a saved model_path]
  └─ Termux:Boot ─▶ ~/.termux/boot/start-jarvis
                      └─ nohup pixel-jarvis-supervisor.sh
                           ├─ pixel-jarvis-autoboot.sh (wakelock, config, gateway, chat server, proxy)
                           └─ every 300 s: pixel-jarvis-keepalive.sh
```

**Point the Jarvis app at the gateway you run.** The app's GATEWAY URL field defaults to
`http://127.0.0.1:18790` (the Python gateway, `server.py`). This appliance stack runs the
OpenClaw/clawdbot gateway on 18789, so open the app once, set GATEWAY URL to `18789`, and fill
GATEWAY TOKEN if that gateway requires one. Both settings are saved and reused by `BootReceiver`
on every boot.

To install the boot hook, follow `pixel-edge-server/PIXEL_JARVIS_BOOT.md`. In short:

```bash
mkdir -p ~/.termux/boot
cat > ~/.termux/boot/start-jarvis <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
export HOME=/data/data/com.termux/files/home
export PATH=/data/data/com.termux/files/usr/bin:$PATH
nohup "$HOME/pixel-jarvis-supervisor.sh" >> "$HOME/jarvis-boot.log" 2>&1 &
EOF
chmod +x ~/.termux/boot/start-jarvis
```

Termux:Boot must be installed **from the same source as Termux** (both from F-Droid or both from
GitHub), because the signing keys must match, and it must have been **opened once by hand**.
`scripts/setup_phase1_adb.sh` explains the signer mismatch.

## 6. Post-reboot checklist

Run this after every reboot, OS update or crash, and once a week anyway. Each step is a command
from this repository's scripts or code.

### On the phone

- [ ] Unlock the phone once (Before First Unlock blocks Termux:Boot).
- [ ] The Jarvis foreground notification is showing.
- [ ] The Termux notification shows "wake lock held".

### In Termux (or over `adb shell` or SSH)

```bash
# 1. Boot hook ran
tail -n 20 ~/jarvis-boot.log ~/jarvis-supervisor.log ~/jarvis-autoboot.log

# 2. Processes exist (the keepalive checks for this name)
pgrep -fa clawdbot-gateway

# 3. Endpoints answer (the same checks as pixel-jarvis-keepalive.sh, plus the Jarvis API)
curl -s -o /dev/null -w 'gateway  %{http_code}\n' http://127.0.0.1:18789/
curl -s -o /dev/null -w 'chat     %{http_code}\n' http://127.0.0.1:18888/
curl -s -o /dev/null -w 'proxy    %{http_code}\n' http://127.0.0.1:11434/api/tags
curl -s http://127.0.0.1:9090/health; echo          # Jarvis: {"ok":true,"ready":...}
#    ...and its "gateway" block shows the URL the app uses and whether it's reachable:
#    expect "url": "http://127.0.0.1:18789" (this stack) and "available": true
curl -s http://127.0.0.1:18790/health; echo         # Python gateway, if you run it
#    (with a gateway token set, add: -H "Authorization: Bearer $(cat ~/.config/pixel-gateway/token)")

# 4. Keepalive is reporting healthy
tail -n 5 ~/jarvis-keepalive.log                    # expect: healthy gateway=200 chat=200

# 5. Battery and heat
termux-battery-status
```

### From a computer with `adb`

```bash
# 6. Phantom-process settings survived the reboot
adb shell device_config get activity_manager max_phantom_processes   # 2147483647
adb shell settings get global settings_enable_monitor_phantom_procs  # false
#    if not: pixel-edge-server/scripts/phantom_bypass.sh

# 7. Doze allowlist is intact
adb shell dumpsys deviceidle whitelist | grep -E 'com\.termux|com\.d6\.jarvis'

# 8. Only the expected ports are listening
adb shell "ss -ltn 2>/dev/null || netstat -ltn"
#    see SECURITY.md: 18789/18790 should be on 127.0.0.1 unless you chose otherwise
```

### Exposure check (from another device on the same network)

- [ ] `nc -zv <phone-ip> 18790` is refused. If `9090` or `18789` answer, see "Known wide binds"
      in `SECURITY.md`.

### If something is down

| Symptom | Likely cause | Fix |
| --- | --- | --- |
| No `jarvis-boot.log` entry since the reboot | Termux:Boot never ran (not opened once, signer mismatch, or phone still in BFU) | Open Termux:Boot once; reinstall from the matching source; unlock the phone |
| Keepalive log shows a restart every 5 minutes | Gateway crashes on start | `tail ~/gateway.log ~/chat-server.log`; check that `~/JARVIS` exists (autoboot exits if it's missing) |
| Stack dies a few minutes after the screen turns off | Doze or phantom killer | Sections 4.2 and 4.3 |
| Jarvis `/health` shows `"gateway": {"available": false}` while `:18789` answers | The app's GATEWAY URL is the default `127.0.0.1:18790`, not this stack's 18789 | Open the app, set GATEWAY URL to `18789`, restart the service |
| Jarvis replies "HTTP 401: gateway rejected the credentials (token)" | Gateway has auth on; the app has no or a wrong token | Paste `cat ~/.config/pixel-gateway/token` (or the gateway's own token) into GATEWAY TOKEN |
| Jarvis `/health` doesn't answer after boot or after an app update | The service was stopped from the app (it then stays off on boot / update), or it was never started | Open the app once and press Start |
| `/infer` or Telegram says the local model is busy (503) or didn't answer in time (504) | A long reply is still generating; generations run one at a time | Wait for `Retry-After`; use shorter prompts or the gateway |
| `curl http://<name>:9090/...` answers 403 | The Jarvis API only accepts loopback `Host` names (DNS-rebinding guard) | Use `127.0.0.1` / `localhost` (any port works with `adb forward`) |
| `temperature` above 45 °C, slow replies | Thermal throttling | Section 3: airflow, less local inference |
| Jarvis `/health` shows `"guard": {"level": "block"}` / replies "Local inference paused" | Phone too hot, or battery low and unplugged | Cool it down or plug it in; it resumes on its own (section 3) |
| Gateway `/health` shows `"dependencies": {"inbound_sync": {"state": "open"}}` | The sync target (usually over Tailscale) is unreachable | Check `tailscale status`; `/inbound/sync` answers 503 + `Retry-After` until the back-off ends |
| Keepalive log shows "backing off" | Restarts keep failing | Same as the restart-every-5-minutes row; delete `~/.jarvis-keepalive.state` to retry at once |

### `/health` fields

Jarvis app (`:9090/health`, loopback only, no auth):

| Field | Meaning |
| --- | --- |
| `ok`, `ready`, `error` | Service up; local model loaded; last model load error |
| `local_available` | Model loaded **and** not paused by the guard |
| `degraded` | Neither the local model nor the gateway can answer right now |
| `active_backend` | `gateway`, `local` or `none` for the next chat message |
| `gateway` | URL, availability, latency, consecutive failures, last error |
| `device` | `battery_pct`, `charging`, `battery_temp_c`, `thermal_status` / `thermal` |
| `guard` | `level` (`ok` / `throttle` / `block`), `local_inference_allowed`, `reasons`, `limits` |
| `network` | Default network: `online`, `validated`, `transports` (`wifi`, `cellular`, `vpn` for Tailscale, …), `metered`, `changes` |
| `telegram` | `running`, `consecutive_failures`, `last_error`, `next_retry_at_ms`, `network_wakeups` |

The Telegram poller backs off 2 s → 60 s on errors (45 s on a 409 conflict) and retries at once
when Wi-Fi, cellular or Tailscale comes back or the default network changes.

Python gateway (`:18790/health`): `status` and `auth` for everyone; with the token (or with auth
off) also battery, storage, `degraded`, `guard` and `dependencies` — one circuit breaker per
outbound dependency (`reflexive` = Jarvis on 9090, `inbound_sync` = `INBOUND_SYNC_URL`), each
with `state` (`closed` / `open` / `half_open`), `consecutive_failures`, `retry_in_s` and
`last_error`.

## 7. Monthly maintenance

- Battery: check health and temperature trend, and check for swelling.
- Apply OS updates and Termux package updates (`pkg upgrade`), then do the post-reboot checklist.
- Rotate log files that are growing (`~/gateway.log`, `~/jarvis-*.log`, `~/tmp/clawdbot.log`).
- Look over `SECURITY.md`'s hardening checklist.
