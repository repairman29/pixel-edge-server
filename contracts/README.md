# Cross-component contracts

The Jarvis app (`jarvis-android/`) and the gateways (`pixel-edge-server/pixel-agent-v2/`,
`server.py` and the Rust binary) talk over HTTP on the phone's loopback. These JSON files pin
what each side sends and accepts. Every side's tests read the same files, so a change on one
side that breaks the other fails CI on the side that changed.

| File | What it pins | Producer tests | Consumer tests |
| --- | --- | --- | --- |
| `jarvis_api.json` | Jarvis `POST /v1/chat/completions` on :9090: status, `Retry-After` and body for a reply, model not loaded, thermal block, throttle cooldown, busy, timeout, plus the request guard's refusals | `JarvisApiContractTest` (real `HttpApiServer`) | `test_contracts.py` (`server.py`), `contract_tests` in `src/main.rs` |
| `gateway_chat.json` | Gateway `GET /health` and `POST /v1/chat/completions` as the app's `GatewayClient` calls them: request body, bearer auth (and 11 credential failures that must be a 401 JSON error with a `Bearer` challenge), response fields, `"stream": true` as server-sent events, which statuses mean "gateway down" | `test_contracts.py`, `contract_tests` in `src/main.rs` | `GatewayChatContractTest` |
| `thermal_traces.json` | Thermal/battery guard levels: hand traces plus a 20,000-step random walk with a SHA-256 of the level sequence | `PowerGuardContractTest` (app `PowerGuard`) | `test_contracts.py` (gateway `EdgeGuard`) |

Live end-to-end (android-unit CI job): `EndToEndContractTest` runs `GatewayClient` →
a real `python3 server.py` process → a real `HttpApiServer` with a fake model. It covers a
reply, a thermal block (the gateway falls back and its breaker stops polling Jarvis), recovery
after cooling, a wrong token, and the gateway dying.

Soak tests: `ThrottleRecoverySoakTest` (about 1,500 HTTP requests through four heat cycles
and a battery drain) and `test_recovery_soak.py` (hours of virtual time through the gateway's
breaker and guard: a hot phone, a hot Jarvis the gateway cannot see, and an hour-long outage).

## Changing a contract

Change the JSON, then make every listed test pass. If you change `thermal_traces.json`'s soak
spec or the guard's thresholds, recompute `soak.expected` with either implementation (for
example `soak_summary` in `pixel-agent-v2/tests/contracts_support.py`) and check the other
one agrees before committing.
