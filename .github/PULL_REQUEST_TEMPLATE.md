<!-- markdownlint-disable-file MD041 -->
## Summary

<!-- What does this change, and why? Link the issue: Fixes #123 -->

## Component

- [ ] Python gateway (`pixel-agent-v2/server.py`)
- [ ] Rust gateway (`pixel-agent-v2/src/main.rs`)
- [ ] Jarvis Android app (`jarvis-android/`)
- [ ] Termux boot / supervisor / keepalive scripts
- [ ] Documentation only

## How it was tested

<!-- Commands you ran and what they printed: unit tests, curl against 127.0.0.1, on-device run. -->

## Security checklist

See [SECURITY.md](https://github.com/repairman29/pixel-edge-server/blob/main/SECURITY.md).

- [ ] No secrets, tokens, keys, APKs or build output are added (`gitleaks detect` is clean).
- [ ] Nothing new listens on `0.0.0.0` or LAN by default; any wider bind is opt-in and needs a token.
- [ ] Any new route that can send messages, read data or use hardware requires the bearer token.
- [ ] Any Telegram/Discord entry point stays behind a fail-closed allowlist and doesn't expose a raw shell.
- [ ] Subprocess calls use argv lists (no `shell=True` or `sh -c` with user input).

## Appliance impact

See [docs/APPLIANCE_DEPLOYMENT.md](https://github.com/repairman29/pixel-edge-server/blob/main/docs/APPLIANCE_DEPLOYMENT.md).

- [ ] Doesn't change ports, boot scripts, wakelocks or health endpoints; or, if it does, the
      post-reboot checklist in `docs/APPLIANCE_DEPLOYMENT.md` is updated to match.
