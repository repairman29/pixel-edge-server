//! Pixel agent v2: gateway, router, reflexive/neocortex (Phase 2).
//! Binds 127.0.0.1:18789 by default. PORT env sets the port. BIND_HOST env (or `--bind <host>`)
//! binds elsewhere on purpose, e.g. `BIND_HOST=0.0.0.0`. /chat is then reachable off-device
//! (Wi-Fi, cellular, Tailscale), so a non-loopback bind refuses to start without a bearer token
//! (exit 2) and prints a warning with one.
//!
//! Request bodies: at most GATEWAY_MAX_BODY bytes (default 1 MiB, same as server.py), else 413.
//! Every JSON rejection answers with a JSON error object, like server.py: 415 without
//! `Content-Type: application/json`, 413 over the cap, 400 for malformed JSON or the wrong shape
//! (axum's default would be a plain-text 422).
//! REFLEXIVE_URL defaults to http://127.0.0.1:9090 (Jarvis on device).
//!
//! Browser hardening (same contract as server.py): no CORS headers are sent, the Host header
//! must name a loopback address (or the bound host, or GATEWAY_ALLOWED_HOSTS) to block DNS
//! rebinding, and a request carrying an Origin header must be same-origin (or listed in
//! GATEWAY_ALLOWED_ORIGINS). Before this, `CorsLayer::permissive()` let any web page open in a
//! browser on the phone, or on a Mac with `adb forward`, drive /chat and read the replies.
//!
//! Bearer token (same sources as server.py): GATEWAY_TOKEN, else the file GATEWAY_TOKEN_FILE
//! (default ~/.config/pixel-gateway/token), re-read per request so rotation needs no restart.
//! When set, every route except GET / and GET /health needs `Authorization: Bearer <token>`
//! (scheme case-insensitive, constant-time compare). Without one, any app on the phone can use
//! /chat through the loopback port, so set it.
//!
//! Routes: GET / and GET /health (liveness), POST /chat ({"message"} -> {"reply"}), and
//! POST /v1/chat/completions (OpenAI shape, the contract in contracts/gateway_chat.json that the
//! Jarvis app's GatewayClient speaks; before it existed, the app pointed at this gateway passed
//! its health check and then got 404 for every message). When Jarvis and the optional Hugging
//! Face fallback both fail, /v1/chat/completions answers 502 so the app uses its local model.
//! `"stream": true` answers as server-sent events (the whole reply in one chunk, then [DONE]);
//! errors stay plain JSON.
//!
//! Timeouts: REFLEXIVE_TIMEOUT_SECS (default 60) for Jarvis, HF_TIMEOUT_SECS (default 30) for
//! the Hugging Face fallback, so a hung backend costs at most their sum per request.

use axum::{
    extract::{rejection::JsonRejection, DefaultBodyLimit, Extension, Request, State},
    http::{header, StatusCode},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::get,
    routing::post,
    Json, Router,
};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;

#[derive(Debug, Deserialize)]
struct ChatRequest {
    message: String,
}

#[derive(Debug, Serialize)]
struct ChatResponse {
    reply: String,
}

/// OpenAI-compatible request/response for /v1/chat/completions (Jarvis, Ollama, etc.)
#[derive(Debug, Serialize)]
struct ChatCompletionRequest {
    model: String,
    messages: Vec<ChatMessage>,
    #[serde(skip_serializing_if = "Option::is_none")]
    max_tokens: Option<u32>,
}

#[derive(Debug, Serialize, Deserialize)]
struct ChatMessage {
    role: String,
    content: String,
}

#[derive(Debug, Deserialize)]
struct ChatCompletionResponse {
    choices: Option<Vec<Choice>>,
}

#[derive(Debug, Deserialize)]
struct Choice {
    message: Option<ChatMessage>,
}

/// Where /chat and /v1/chat/completions get replies from. Read from env once at startup;
/// tests point it at a fake Jarvis and turn the Hugging Face fallback off.
#[derive(Debug, Clone)]
struct Upstream {
    reflexive_url: String,
    reflexive_model: String,
    reflexive_timeout_secs: u64,
    hf_fallback: bool,
}

impl Upstream {
    fn from_env() -> Self {
        Upstream {
            reflexive_url: std::env::var("REFLEXIVE_URL")
                .unwrap_or_else(|_| "http://127.0.0.1:9090".to_string()),
            reflexive_model: std::env::var("REFLEXIVE_MODEL")
                .unwrap_or_else(|_| "gemma-3b".to_string()),
            reflexive_timeout_secs: env_secs("REFLEXIVE_TIMEOUT_SECS", 60),
            hf_fallback: true,
        }
    }

    /// Jarvis at `url`, no Hugging Face fallback (tests).
    #[cfg(test)]
    fn jarvis_only(url: &str) -> Self {
        Upstream {
            reflexive_url: url.to_string(),
            reflexive_model: "gemma-3b".to_string(),
            reflexive_timeout_secs: 5,
            hf_fallback: false,
        }
    }
}

/// Seconds from env `name`, else `default` (also for 0 or junk: a zero timeout is never meant).
fn env_secs(name: &str, default: u64) -> u64 {
    parse_secs(std::env::var(name).ok().as_deref(), default)
}

fn parse_secs(value: Option<&str>, default: u64) -> u64 {
    value
        .and_then(|v| v.trim().parse::<u64>().ok())
        .filter(|&n| n > 0)
        .unwrap_or(default)
}

/// Readable reason for a non-2xx answer from Jarvis. Jarvis sends `{"error": "..."}` (model not
/// loaded, busy, thermal guard, timeout); fall back to the raw body, truncated.
fn describe_jarvis_error(status: u16, body: &str) -> String {
    let detail = serde_json::from_str::<serde_json::Value>(body)
        .ok()
        .and_then(|v| v.get("error").and_then(|e| e.as_str()).map(str::to_string))
        .unwrap_or_else(|| body.trim().to_string());
    if status == 503 && detail.contains("Model not loaded") {
        return "Jarvis: model not loaded yet. Open the app, wait for the model to load, then try again."
            .to_string();
    }
    let detail: String = detail.chars().take(300).collect();
    format!("Jarvis returned {}: {}", status, detail)
}

async fn call_reflexive(up: &Upstream, user_message: &str) -> Result<String, String> {
    let base = up.reflexive_url.trim_end_matches('/').to_string();
    let url = format!("{}/v1/chat/completions", base);
    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(up.reflexive_timeout_secs))
        .build()
        .map_err(|e| e.to_string())?;
    let body = ChatCompletionRequest {
        model: up.reflexive_model.clone(),
        messages: vec![ChatMessage {
            role: "user".to_string(),
            content: user_message.to_string(),
        }],
        max_tokens: Some(1024),
    };
    let res = client
        .post(&url)
        .json(&body)
        .send()
        .await
        .map_err(|e| format!("Jarvis unreachable (is the app running?): {}", e))?;
    let status = res.status();
    let text = res.text().await.unwrap_or_default();
    if !status.is_success() {
        return Err(describe_jarvis_error(status.as_u16(), &text));
    }
    let data: ChatCompletionResponse =
        serde_json::from_str(&text).map_err(|e| format!("Invalid Jarvis response: {}", e))?;
    let content = data
        .choices
        .and_then(|c| c.into_iter().next())
        .and_then(|c| c.message)
        .map(|m| m.content)
        .unwrap_or_default()
        .trim()
        .to_string();
    Ok(if content.is_empty() {
        "[No response from model]".to_string()
    } else {
        content
    })
}

/// Jarvis first, then (if enabled) Hugging Face. Err carries Jarvis's error.
async fn reply_for(up: &Upstream, message: &str) -> Result<String, String> {
    match call_reflexive(up, message).await {
        Ok(r) => Ok(r),
        Err(e) => {
            if up.hf_fallback {
                if let Ok(r) = call_hf_fallback(message).await {
                    return Ok(r);
                }
            }
            Err(e)
        }
    }
}

/// The JSON error for a body axum could not turn into the handler's type. Status follows
/// server.py: 413 (over GATEWAY_MAX_BODY), 415 (not application/json), otherwise 400 (axum
/// says 422 for valid JSON of the wrong shape; one "bad request" status is simpler for clients).
fn json_rejection(r: JsonRejection) -> Response {
    let status = match r.status() {
        StatusCode::PAYLOAD_TOO_LARGE => StatusCode::PAYLOAD_TOO_LARGE,
        StatusCode::UNSUPPORTED_MEDIA_TYPE => StatusCode::UNSUPPORTED_MEDIA_TYPE,
        _ => StatusCode::BAD_REQUEST,
    };
    let error = match status {
        StatusCode::PAYLOAD_TOO_LARGE => "body too large (GATEWAY_MAX_BODY)".to_string(),
        StatusCode::UNSUPPORTED_MEDIA_TYPE => "Content-Type must be application/json".to_string(),
        _ => format!("invalid json: {}", r.body_text()),
    };
    (
        status,
        Json(serde_json::json!({ "status": "error", "error": error })),
    )
        .into_response()
}

async fn chat(
    Extension(up): Extension<Arc<Upstream>>,
    body: Result<Json<ChatRequest>, JsonRejection>,
) -> Response {
    let Json(body) = match body {
        Ok(b) => b,
        Err(r) => return json_rejection(r),
    };
    if body.message.trim().is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({ "status": "error", "error": "missing message" })),
        )
            .into_response();
    }
    let reply = reply_for(&up, &body.message)
        .await
        .unwrap_or_else(|e| format!("[Error: {}]", e));
    Json(ChatResponse { reply }).into_response()
}

/// The prompt an OpenAI-style request asks about: the last message's text (string content, or
/// the text parts of multi-part content). None when there is no usable text.
fn prompt_from_messages(body: &serde_json::Value) -> Option<String> {
    let last = body.get("messages")?.as_array()?.last()?;
    let text = match last.get("content")? {
        serde_json::Value::String(s) => s.clone(),
        serde_json::Value::Array(parts) => parts
            .iter()
            .filter_map(|p| p.get("text").and_then(|t| t.as_str()))
            .collect::<Vec<_>>()
            .join(" "),
        _ => return None,
    };
    let text = text.trim().to_string();
    (!text.is_empty()).then_some(text)
}

fn completion_body(model: &str, reply: &str, created: u64) -> serde_json::Value {
    serde_json::json!({
        "id": format!("chatcmpl-pixel-agent-v2-{}", created),
        "object": "chat.completion",
        "created": created,
        "model": model,
        "choices": [{
            "index": 0,
            "message": { "role": "assistant", "content": reply },
            "finish_reason": "stop"
        }],
        "usage": { "prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0 }
    })
}

/// OpenAI's `"stream"`: true / false, null or absent = false; anything else is an error.
fn stream_requested(body: &serde_json::Value) -> Result<bool, &'static str> {
    match body.get("stream") {
        None | Some(serde_json::Value::Null) => Ok(false),
        Some(serde_json::Value::Bool(b)) => Ok(*b),
        Some(_) => Err("'stream' must be true or false"),
    }
}

/// `chat.completion.chunk` events for a reply that is already complete: role and the whole
/// text in one delta, then an empty delta with finish_reason "stop" (contracts/gateway_chat.json).
fn completion_chunks(model: &str, reply: &str, created: u64) -> Vec<serde_json::Value> {
    let id = format!("chatcmpl-pixel-agent-v2-{}", created);
    let chunk = |delta: serde_json::Value, finish: serde_json::Value| {
        serde_json::json!({
            "id": id, "object": "chat.completion.chunk", "created": created, "model": model,
            "choices": [{ "index": 0, "delta": delta, "finish_reason": finish }]
        })
    };
    vec![
        chunk(
            serde_json::json!({ "role": "assistant", "content": reply }),
            serde_json::Value::Null,
        ),
        chunk(serde_json::json!({}), serde_json::json!("stop")),
    ]
}

/// Server-sent events: `data: <json>` per event, then `data: [DONE]`.
fn sse_response(events: &[serde_json::Value]) -> Response {
    let mut body = String::new();
    for e in events {
        body.push_str("data: ");
        body.push_str(&e.to_string());
        body.push_str("\n\n");
    }
    body.push_str("data: [DONE]\n\n");
    (
        [
            (header::CONTENT_TYPE, "text/event-stream"),
            (header::CACHE_CONTROL, "no-cache"),
        ],
        body,
    )
        .into_response()
}

/// OpenAI-compatible chat for the Jarvis app's GatewayClient (contracts/gateway_chat.json).
/// Tools in the request are accepted and ignored: this gateway never asks for tool calls.
async fn chat_completions(
    Extension(up): Extension<Arc<Upstream>>,
    body: Result<Json<serde_json::Value>, JsonRejection>,
) -> Response {
    let Json(body) = match body {
        Ok(b) => b,
        Err(r) => return json_rejection(r),
    };
    // Checked before anything else, so a bad value never costs an upstream call.
    let stream = match stream_requested(&body) {
        Ok(s) => s,
        Err(e) => {
            return (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({
                    "error": { "message": e, "type": "invalid_request_error" }
                })),
            )
                .into_response()
        }
    };
    let Some(prompt) = prompt_from_messages(&body) else {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({
                "error": { "message": "'messages' must end with a message that has text content", "type": "invalid_request_error" }
            })),
        )
            .into_response();
    };
    let model = body
        .get("model")
        .and_then(|m| m.as_str())
        .filter(|m| !m.is_empty() && m.len() <= 128)
        .unwrap_or("pixel-agent-v2")
        .to_string();
    match reply_for(&up, &prompt).await {
        Ok(reply) => {
            let created = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_secs())
                .unwrap_or(0);
            if stream {
                return sse_response(&completion_chunks(&model, &reply, created));
            }
            Json(completion_body(&model, &reply, created)).into_response()
        }
        // 502: the gateway is up but has no backend; the app then falls back to its local model.
        Err(e) => (
            StatusCode::BAD_GATEWAY,
            Json(serde_json::json!({ "error": { "message": e, "type": "upstream_unavailable" } })),
        )
            .into_response(),
    }
}

/// Hugging Face Inference API fallback when Jarvis is down (free tier; set HF_TOKEN).
async fn call_hf_fallback(user_message: &str) -> Result<String, String> {
    let token = std::env::var("HF_TOKEN").map_err(|_| "HF_TOKEN not set")?;
    let model = std::env::var("HF_MODEL").unwrap_or_else(|_| "google/gemma-2-2b-it".to_string());
    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(env_secs(
            "HF_TIMEOUT_SECS",
            30,
        )))
        .build()
        .map_err(|e| e.to_string())?;
    let url = format!("https://api-inference.huggingface.co/models/{}", model);
    let body = serde_json::json!({
        "inputs": user_message,
        "parameters": { "max_new_tokens": 512, "return_full_text": false }
    });
    let res = client
        .post(&url)
        .bearer_auth(&token)
        .json(&body)
        .send()
        .await
        .map_err(|e| e.to_string())?;
    let status = res.status();
    let text = res.text().await.unwrap_or_default();
    if !status.is_success() {
        return Err(format!("HF API {}: {}", status, text));
    }
    let arr: Vec<serde_json::Value> = serde_json::from_str(&text).map_err(|e| e.to_string())?;
    let out = arr
        .first()
        .and_then(|o| o.get("generated_text"))
        .and_then(|t| t.as_str())
        .unwrap_or("")
        .trim()
        .to_string();
    Ok(if out.is_empty() {
        "[No response from HF]".to_string()
    } else {
        out
    })
}

const DEFAULT_PORT: u16 = 18789;
const DEFAULT_MAX_BODY: usize = 1024 * 1024;
const DEFAULT_MAX_CONNECTIONS: usize = 32;
const DEFAULT_CLIENT_TIMEOUT_SECS: u64 = 30;

/// How the listener treats clients (not upstreams): see [`serve_with_limits`].
#[derive(Debug, Clone, Copy)]
struct ConnLimits {
    /// Connections served at once; more are closed on accept (GATEWAY_MAX_CONNECTIONS).
    max_connections: usize,
    /// Time a client gets to send a request's headers, and its body (GATEWAY_TIMEOUT, the same
    /// variable and default as server.py's per-connection socket timeout).
    client_timeout: std::time::Duration,
}

impl ConnLimits {
    fn from_env() -> Self {
        ConnLimits {
            max_connections: std::env::var("GATEWAY_MAX_CONNECTIONS")
                .ok()
                .and_then(|v| v.trim().parse::<usize>().ok())
                .filter(|&n| n > 0)
                .unwrap_or(DEFAULT_MAX_CONNECTIONS),
            client_timeout: std::time::Duration::from_secs(env_secs(
                "GATEWAY_TIMEOUT",
                DEFAULT_CLIENT_TIMEOUT_SECS,
            )),
        }
    }
}

/// Serves `router` on `listener` with limits `axum::serve` does not have.
///
/// `axum::serve` sets no timer, so hyper's header-read timeout never ran: a client that
/// connected and stalled (or vanished without a FIN: phone asleep, Wi-Fi or Tailscale dropped)
/// held its task and file descriptor forever, and nothing capped how many there were. Here:
///
/// - at most `max_connections` connections at once; one over the cap is closed on accept;
/// - a request's headers must arrive within `client_timeout`, also when a kept-alive connection
///   is waiting for its next request (the body has the same deadline, see
///   [`declared_length_cap`]);
/// - a client hanging up mid-request drops the handler future, which drops the call to Jarvis
///   or Hugging Face (reqwest closes that connection), so the upstream stops working for nobody.
async fn serve_with_limits(
    listener: tokio::net::TcpListener,
    router: Router,
    limits: ConnLimits,
) -> std::io::Result<()> {
    let permits = Arc::new(tokio::sync::Semaphore::new(limits.max_connections));
    loop {
        let (stream, _) = match listener.accept().await {
            Ok(c) => c,
            Err(e) => {
                // EMFILE and friends: back off instead of spinning.
                eprintln!("accept failed: {}", e);
                tokio::time::sleep(std::time::Duration::from_millis(100)).await;
                continue;
            }
        };
        let Ok(permit) = permits.clone().try_acquire_owned() else {
            drop(stream); // over the cap: close at once
            continue;
        };
        let _ = stream.set_nodelay(true);
        let service = hyper_util::service::TowerToHyperService::new(router.clone());
        let timeout = limits.client_timeout;
        tokio::spawn(async move {
            let _permit = permit;
            let _ = hyper::server::conn::http1::Builder::new()
                .timer(hyper_util::rt::TokioTimer::new())
                .header_read_timeout(timeout)
                .serve_connection(hyper_util::rt::TokioIo::new(stream), service)
                .await;
        });
    }
}

/// GATEWAY_MAX_BODY in bytes; a typo or 0 keeps the 1 MiB default rather than lifting the cap.
fn max_body_bytes(env: Option<String>) -> usize {
    env.and_then(|v| v.trim().parse::<usize>().ok())
        .filter(|&n| n > 0)
        .unwrap_or(DEFAULT_MAX_BODY)
}

/// Why the gateway must not start on `ip`, or None. A non-loopback bind (0.0.0.0, ::, a LAN or
/// Tailscale address) exposes /chat off the phone, so it needs a bearer token (SECURITY.md).
fn bind_refusal(ip: IpAddr, has_token: bool) -> Option<String> {
    if ip.is_loopback() || has_token {
        return None;
    }
    Some(format!(
        "refusing to bind {}: a non-loopback bind needs a bearer token. Set GATEWAY_TOKEN or \
         GATEWAY_TOKEN_FILE, or bind 127.0.0.1 (adb forward only needs loopback).",
        ip
    ))
}

/// Resolve the listen address. Precedence for the host: `--bind <host>` / `--bind=<host>`,
/// then BIND_HOST, then 127.0.0.1. Port: PORT, else 18789. Errors on an unparsable host
/// instead of silently falling back to a wider bind.
fn resolve_bind(
    args: &[String],
    bind_env: Option<String>,
    port_env: Option<String>,
) -> Result<SocketAddr, String> {
    let mut flag: Option<String> = None;
    let mut i = 0;
    while i < args.len() {
        let a = &args[i];
        if a == "--bind" {
            flag = Some(args.get(i + 1).cloned().ok_or("--bind needs a host")?);
            i += 1;
        } else if let Some(v) = a.strip_prefix("--bind=") {
            flag = Some(v.to_string());
        }
        i += 1;
    }
    let host = flag
        .or(bind_env)
        .map(|h| h.trim().trim_matches(|c| c == '[' || c == ']').to_string())
        .filter(|h| !h.is_empty());
    let ip: IpAddr = match host.as_deref() {
        None => IpAddr::V4(Ipv4Addr::LOCALHOST),
        Some("localhost") => IpAddr::V4(Ipv4Addr::LOCALHOST),
        Some(h) => h
            .parse()
            .map_err(|_| format!("invalid bind host {:?}: use an IP address", h))?,
    };
    let port = port_env
        .and_then(|s| s.trim().parse::<u16>().ok())
        .unwrap_or(DEFAULT_PORT);
    Ok(SocketAddr::new(ip, port))
}

fn csv_env(name: &str) -> Vec<String> {
    std::env::var(name)
        .unwrap_or_default()
        .split(',')
        .map(|s| s.trim().to_ascii_lowercase())
        .filter(|s| !s.is_empty())
        .collect()
}

const DEFAULT_TOKEN_FILE: &str = "~/.config/pixel-gateway/token";

/// The bearer token, or None when auth is off. GATEWAY_TOKEN wins; else GATEWAY_TOKEN_FILE
/// (default ~/.config/pixel-gateway/token), trimmed. Read on every call (rotation).
fn gateway_token() -> Option<String> {
    if let Some(t) = std::env::var("GATEWAY_TOKEN")
        .ok()
        .map(|t| t.trim().to_string())
        .filter(|t| !t.is_empty())
    {
        return Some(t);
    }
    let path = token_file_path(
        std::env::var("GATEWAY_TOKEN_FILE").ok().as_deref(),
        std::env::var("HOME").ok().as_deref(),
    );
    std::fs::read_to_string(path)
        .ok()
        .map(|t| t.trim().to_string())
        .filter(|t| !t.is_empty())
}

fn token_file_path(configured: Option<&str>, home: Option<&str>) -> String {
    let p = configured
        .map(str::trim)
        .filter(|p| !p.is_empty())
        .unwrap_or(DEFAULT_TOKEN_FILE);
    match (p.strip_prefix("~/"), home) {
        (Some(rest), Some(h)) => format!("{}/{}", h.trim_end_matches('/'), rest),
        _ => p.to_string(),
    }
}

/// Constant-time byte comparison (only the length can leak).
fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// Does an Authorization header value carry `token`? Scheme is case-insensitive (RFC 7235).
fn bearer_matches(header: Option<&str>, token: &str) -> bool {
    let Some(value) = header.map(str::trim) else {
        return false;
    };
    let Some((scheme, supplied)) = value.split_once(char::is_whitespace) else {
        return false;
    };
    let supplied = supplied.trim();
    scheme.eq_ignore_ascii_case("bearer")
        && !supplied.is_empty()
        && !token.is_empty()
        && ct_eq(supplied.as_bytes(), token.as_bytes())
}

type TokenSource = Arc<dyn Fn() -> Option<String> + Send + Sync>;

/// Host / Origin allowlists, fixed at startup from the bound address and env, plus the bearer
/// token source.
#[derive(Clone)]
struct Guard {
    hosts: HashSet<String>,
    origins: HashSet<String>,
    token: TokenSource,
}

impl Guard {
    fn new(addr: SocketAddr, extra_hosts: Vec<String>, extra_origins: Vec<String>) -> Self {
        let port = addr.port();
        let mut hosts: HashSet<String> = [
            format!("127.0.0.1:{}", port),
            format!("localhost:{}", port),
            format!("[::1]:{}", port),
        ]
        .into_iter()
        .collect();
        let ip = addr.ip();
        if !ip.is_loopback() && !ip.is_unspecified() {
            // SocketAddr's Display brackets IPv6, matching the Host header form.
            hosts.insert(addr.to_string().to_ascii_lowercase());
        }
        hosts.extend(extra_hosts);
        Guard {
            hosts,
            origins: extra_origins.into_iter().collect(),
            token: Arc::new(|| None),
        }
    }

    fn with_token(mut self, token: TokenSource) -> Self {
        self.token = token;
        self
    }

    /// None = allowed; Some(reason) = reject with 401. GET / and GET /health stay open.
    fn check_auth(
        &self,
        method: &str,
        path: &str,
        authorization: Option<&str>,
    ) -> Option<&'static str> {
        let token = (self.token)().filter(|t| !t.is_empty())?;
        let public = (method == "GET" || method == "HEAD") && (path == "/" || path == "/health");
        if public || bearer_matches(authorization, &token) {
            None
        } else {
            Some("unauthorized: missing or invalid bearer token")
        }
    }

    /// None = allowed; Some(reason) = reject with 403.
    fn check(&self, host: Option<&str>, origin: Option<&str>) -> Option<&'static str> {
        let host = match host {
            Some(h) => h.trim().to_ascii_lowercase(),
            None => return Some("forbidden: Host header not allowed"),
        };
        if !self.hosts.contains(&host) {
            return Some("forbidden: Host header not allowed");
        }
        if let Some(o) = origin {
            let o = o.trim().to_ascii_lowercase();
            if o != format!("http://{}", host) && !self.origins.contains(&o) {
                return Some("forbidden: cross-origin request");
            }
        }
        None
    }
}

async fn guard_mw(State(guard): State<Arc<Guard>>, req: Request, next: Next) -> Response {
    let h = req.headers();
    let host = h.get(header::HOST).and_then(|v| v.to_str().ok());
    let origin = h.get(header::ORIGIN).map(|v| v.to_str().unwrap_or("\u{0}"));
    if let Some(reason) = guard.check(host, origin) {
        return (
            StatusCode::FORBIDDEN,
            Json(serde_json::json!({ "status": "error", "error": reason })),
        )
            .into_response();
    }
    let auth = h.get(header::AUTHORIZATION).and_then(|v| v.to_str().ok());
    if let Some(reason) = guard.check_auth(req.method().as_str(), req.uri().path(), auth) {
        return (
            StatusCode::UNAUTHORIZED,
            [(header::WWW_AUTHENTICATE, "Bearer")],
            Json(serde_json::json!({ "status": "error", "error": reason })),
        )
            .into_response();
    }
    next.run(req).await
}

/// 413 at once when Content-Length already says the body is over the cap. DefaultBodyLimit
/// alone only trips once that many bytes have arrived, so a client declaring 10 GB and sending
/// nothing held the connection (and a task) open while the handler waited for the body.
///
/// Then the whole body (at most `max` bytes) must arrive within `body_timeout`, else 408. hyper
/// has no body read timeout, so a client that sent its headers and then stalled or vanished
/// mid-body held the request open forever.
async fn declared_length_cap(
    State((max, body_timeout)): State<(usize, std::time::Duration)>,
    req: Request,
    next: Next,
) -> Response {
    let declared = req
        .headers()
        .get(header::CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.trim().parse::<u64>().ok());
    if declared.is_some_and(|n| n > max as u64) {
        return close_after(
            StatusCode::PAYLOAD_TOO_LARGE,
            "body too large (GATEWAY_MAX_BODY)",
        );
    }
    let (parts, body) = req.into_parts();
    let bytes = match tokio::time::timeout(body_timeout, axum::body::to_bytes(body, max)).await {
        Ok(Ok(b)) => b,
        // A chunked body over the cap (http_body_util's LengthLimitError), or a broken body.
        Ok(Err(e)) if e.to_string().contains("length limit exceeded") => {
            return close_after(
                StatusCode::PAYLOAD_TOO_LARGE,
                "body too large (GATEWAY_MAX_BODY)",
            )
        }
        Ok(Err(_)) => {
            return close_after(StatusCode::BAD_REQUEST, "could not read the request body")
        }
        Err(_) => {
            return close_after(
                StatusCode::REQUEST_TIMEOUT,
                "request body not received in time (GATEWAY_TIMEOUT)",
            )
        }
    };
    next.run(Request::from_parts(parts, axum::body::Body::from(bytes)))
        .await
}

/// An error response that also closes the connection: the unread rest of the body must not
/// be parsed as a next request.
fn close_after(status: StatusCode, error: &str) -> Response {
    let mut res = (
        status,
        Json(serde_json::json!({ "status": "error", "error": error })),
    )
        .into_response();
    res.headers_mut().insert(
        header::CONNECTION,
        header::HeaderValue::from_static("close"),
    );
    res
}

#[cfg(test)]
fn app(guard: Guard, upstream: Upstream) -> Router {
    app_with_limit(guard, upstream, DEFAULT_MAX_BODY)
}

#[cfg(test)]
fn app_with_limit(guard: Guard, upstream: Upstream, max_body: usize) -> Router {
    app_with_limits(
        guard,
        upstream,
        max_body,
        std::time::Duration::from_secs(DEFAULT_CLIENT_TIMEOUT_SECS),
    )
}

/// The guard is the outermost layer, so Host/Origin and the token are checked before any body
/// byte is read: an unauthenticated caller gets 401, never 400 or 413.
fn app_with_limits(
    guard: Guard,
    upstream: Upstream,
    max_body: usize,
    body_timeout: std::time::Duration,
) -> Router {
    Router::new()
        .route("/", get(|| async { "pixel-agent-v2 ok" }))
        .route("/health", get(|| async { "ok" }))
        .route("/chat", post(chat))
        .route("/v1/chat/completions", post(chat_completions))
        .layer(Extension(Arc::new(upstream)))
        .layer(DefaultBodyLimit::max(max_body))
        .layer(middleware::from_fn_with_state(
            (max_body, body_timeout),
            declared_length_cap,
        ))
        .layer(middleware::from_fn_with_state(Arc::new(guard), guard_mw))
}

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let addr = match resolve_bind(
        &args,
        std::env::var("BIND_HOST").ok(),
        std::env::var("PORT").ok(),
    ) {
        Ok(a) => a,
        Err(e) => {
            eprintln!("error: {}", e);
            std::process::exit(2);
        }
    };
    if let Some(reason) = bind_refusal(addr.ip(), gateway_token().is_some()) {
        eprintln!("error: {}", reason);
        std::process::exit(2);
    }
    if !addr.ip().is_loopback() {
        eprintln!(
            "WARNING: binding {}: /chat is reachable off-device (Wi-Fi, cellular, Tailscale); \
             the bearer token is required. adb forward only needs 127.0.0.1.",
            addr
        );
    }
    let max_body = max_body_bytes(std::env::var("GATEWAY_MAX_BODY").ok());
    let guard = Guard::new(
        addr,
        csv_env("GATEWAY_ALLOWED_HOSTS"),
        csv_env("GATEWAY_ALLOWED_ORIGINS"),
    )
    .with_token(Arc::new(gateway_token));
    if gateway_token().is_none() {
        eprintln!(
            "note: no GATEWAY_TOKEN and no token file at {}; any app on the phone can use /chat.",
            token_file_path(
                std::env::var("GATEWAY_TOKEN_FILE").ok().as_deref(),
                std::env::var("HOME").ok().as_deref()
            )
        );
    }
    let listener = match tokio::net::TcpListener::bind(addr).await {
        Ok(l) => l,
        Err(e) => {
            eprintln!(
                "error: cannot listen on {}: {} (is another gateway already running?)",
                addr, e
            );
            std::process::exit(1);
        }
    };
    println!("Gateway listening on http://{}", addr);

    let limits = ConnLimits::from_env();
    let router = app_with_limits(guard, Upstream::from_env(), max_body, limits.client_timeout);
    if let Err(e) = serve_with_limits(listener, router, limits).await {
        eprintln!("error: server stopped: {}", e);
        std::process::exit(1);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(v: &[&str]) -> Vec<String> {
        v.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn default_is_loopback_18789() {
        let a = resolve_bind(&[], None, None).unwrap();
        assert_eq!(a, "127.0.0.1:18789".parse().unwrap());
        assert!(a.ip().is_loopback());
    }

    #[test]
    fn port_env_still_works() {
        let a = resolve_bind(&[], None, Some("9999".into())).unwrap();
        assert_eq!(a, "127.0.0.1:9999".parse().unwrap());
        let a = resolve_bind(&[], None, Some("nope".into())).unwrap();
        assert_eq!(a.port(), DEFAULT_PORT);
    }

    #[test]
    fn bind_host_env_binds_elsewhere() {
        let a = resolve_bind(&[], Some("0.0.0.0".into()), None).unwrap();
        assert_eq!(a, "0.0.0.0:18789".parse().unwrap());
        assert!(!a.ip().is_loopback());
        let a = resolve_bind(&[], Some("[::1]".into()), None).unwrap();
        assert!(a.ip().is_loopback());
        let a = resolve_bind(&[], Some("localhost".into()), None).unwrap();
        assert!(a.ip().is_loopback());
        let a = resolve_bind(&[], Some("   ".into()), None).unwrap();
        assert!(a.ip().is_loopback());
    }

    #[test]
    fn flag_beats_env() {
        let a = resolve_bind(
            &args(&["--bind", "0.0.0.0"]),
            Some("127.0.0.1".into()),
            None,
        )
        .unwrap();
        assert_eq!(a.ip().to_string(), "0.0.0.0");
        let a = resolve_bind(&args(&["--bind=127.0.0.1"]), Some("0.0.0.0".into()), None).unwrap();
        assert!(a.ip().is_loopback());
    }

    #[test]
    fn bad_host_is_an_error_not_a_wider_bind() {
        assert!(resolve_bind(&[], Some("not-an-ip".into()), None).is_err());
        assert!(resolve_bind(&args(&["--bind"]), None, None).is_err());
    }

    fn loopback_guard() -> Guard {
        Guard::new("127.0.0.1:18789".parse().unwrap(), vec![], vec![])
    }

    #[test]
    fn guard_allows_loopback_hosts() {
        let g = loopback_guard();
        for h in [
            "127.0.0.1:18789",
            "localhost:18789",
            "LOCALHOST:18789",
            "[::1]:18789",
        ] {
            assert_eq!(g.check(Some(h), None), None, "{}", h);
        }
        assert_eq!(
            g.check(Some("127.0.0.1:18789"), Some("http://127.0.0.1:18789")),
            None
        );
    }

    #[test]
    fn guard_blocks_rebinding_and_cross_origin() {
        let g = loopback_guard();
        assert!(g.check(None, None).is_some());
        assert!(g.check(Some("evil.example:18789"), None).is_some());
        assert!(g.check(Some("127.0.0.1:9999"), None).is_some());
        assert!(g
            .check(Some("127.0.0.1:18789"), Some("https://evil.example"))
            .is_some());
        assert!(g.check(Some("127.0.0.1:18789"), Some("null")).is_some());
    }

    #[test]
    fn guard_bound_host_and_env_extras() {
        let g = Guard::new("192.168.1.5:18789".parse().unwrap(), vec![], vec![]);
        assert_eq!(g.check(Some("192.168.1.5:18789"), None), None);
        let g = Guard::new("0.0.0.0:18789".parse().unwrap(), vec![], vec![]);
        assert!(g.check(Some("0.0.0.0:18789"), None).is_some());
        let g = Guard::new(
            "127.0.0.1:18789".parse().unwrap(),
            vec!["pixel.tail:18789".into()],
            vec!["http://app.local".into()],
        );
        assert_eq!(
            g.check(Some("pixel.tail:18789"), Some("http://app.local")),
            None
        );
    }

    /// End to end over a real socket: no CORS headers, 403 for a foreign Host or Origin.
    async fn raw(addr: SocketAddr, req: String) -> String {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let mut s = tokio::net::TcpStream::connect(addr).await.unwrap();
        s.write_all(req.as_bytes()).await.unwrap();
        let mut out = String::new();
        s.read_to_string(&mut out).await.unwrap();
        out.to_ascii_lowercase()
    }

    #[tokio::test]
    async fn http_guard_and_no_cors() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let guard = Guard::new(addr, vec![], vec![]);
        tokio::spawn(async move {
            axum::serve(
                listener,
                app(guard, Upstream::jarvis_only("http://127.0.0.1:9")),
            )
            .await
            .unwrap()
        });
        let port = addr.port();

        let ok = raw(
            addr,
            format!(
                "GET /health HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nConnection: close\r\n\r\n",
                port
            ),
        )
        .await;
        assert!(ok.starts_with("http/1.1 200"), "{}", ok);

        let rebind = raw(
            addr,
            format!(
                "GET /health HTTP/1.1\r\nHost: evil.example:{}\r\nConnection: close\r\n\r\n",
                port
            ),
        )
        .await;
        assert!(rebind.starts_with("http/1.1 403"), "{}", rebind);

        let body = r#"{"message":"hi"}"#;
        let xorigin = raw(addr, format!(
            "POST /chat HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nOrigin: https://evil.example\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
            port, body.len(), body)).await;
        assert!(xorigin.starts_with("http/1.1 403"), "{}", xorigin);
        assert!(
            !xorigin.contains("access-control-allow-origin"),
            "{}",
            xorigin
        );

        let preflight = raw(addr, format!(
            "OPTIONS /chat HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nOrigin: https://evil.example\r\nAccess-Control-Request-Method: POST\r\nConnection: close\r\n\r\n",
            port)).await;
        assert!(
            !preflight.contains("access-control-allow-origin"),
            "{}",
            preflight
        );
    }

    // --- bearer token -------------------------------------------------------------

    fn token_guard(token: &str) -> Guard {
        let t = token.to_string();
        loopback_guard().with_token(Arc::new(move || Some(t.clone())))
    }

    #[test]
    fn ct_eq_compares_bytes() {
        assert!(ct_eq(b"s3cret", b"s3cret"));
        assert!(!ct_eq(b"s3cret", b"s3creT"));
        assert!(!ct_eq(b"s3cret", b"s3cret-longer"));
        assert!(ct_eq(b"", b""));
    }

    #[test]
    fn bearer_scheme_is_case_insensitive_and_strict_otherwise() {
        for ok in [
            "Bearer s3cret",
            "bearer s3cret",
            "BEARER  s3cret ",
            "Bearer\ts3cret",
        ] {
            assert!(bearer_matches(Some(ok), "s3cret"), "{:?}", ok);
        }
        for bad in [
            "",
            "Bearer",
            "Bearer ",
            "Basic s3cret",
            "s3cret",
            "Bearer s3cre",
            "Bearer s3cret2",
            "Bearers3cret",
            "Token s3cret",
        ] {
            assert!(!bearer_matches(Some(bad), "s3cret"), "{:?}", bad);
        }
        assert!(!bearer_matches(None, "s3cret"));
        assert!(!bearer_matches(Some("Bearer "), ""));
    }

    #[test]
    fn auth_off_without_a_token() {
        let g = loopback_guard();
        assert_eq!(g.check_auth("POST", "/chat", None), None);
        let empty = loopback_guard().with_token(Arc::new(|| Some(String::new())));
        assert_eq!(empty.check_auth("POST", "/chat", None), None);
    }

    #[test]
    fn auth_on_protects_chat_but_not_liveness() {
        let g = token_guard("s3cret");
        assert!(g.check_auth("POST", "/chat", None).is_some());
        assert!(g
            .check_auth("POST", "/chat", Some("Bearer wrong"))
            .is_some());
        assert_eq!(g.check_auth("POST", "/chat", Some("Bearer s3cret")), None);
        assert_eq!(g.check_auth("GET", "/", None), None);
        assert_eq!(g.check_auth("GET", "/health", None), None);
        assert_eq!(g.check_auth("HEAD", "/health", None), None);
        // Only GET/HEAD of the two liveness routes are public.
        assert!(g.check_auth("POST", "/health", None).is_some());
        assert!(g.check_auth("GET", "/chat", None).is_some());
        assert!(g.check_auth("GET", "/health/x", None).is_some());
    }

    #[test]
    fn token_file_path_expands_home() {
        assert_eq!(
            token_file_path(None, Some("/data/home")),
            "/data/home/.config/pixel-gateway/token"
        );
        assert_eq!(
            token_file_path(None, Some("/data/home/")),
            "/data/home/.config/pixel-gateway/token"
        );
        assert_eq!(token_file_path(Some(" /etc/tok "), Some("/h")), "/etc/tok");
        assert_eq!(token_file_path(Some("~/t"), Some("/h")), "/h/t");
        assert_eq!(token_file_path(Some(""), None), DEFAULT_TOKEN_FILE);
    }

    #[test]
    fn timeouts_parse_with_safe_defaults() {
        assert_eq!(parse_secs(None, 60), 60);
        assert_eq!(parse_secs(Some(" 120 "), 60), 120);
        assert_eq!(parse_secs(Some("0"), 60), 60);
        assert_eq!(parse_secs(Some("-5"), 60), 60);
        assert_eq!(parse_secs(Some("soon"), 60), 60);
    }

    #[test]
    fn jarvis_errors_are_readable() {
        assert!(
            describe_jarvis_error(503, r#"{"error":"Model not loaded"}"#)
                .contains("model not loaded yet")
        );
        assert_eq!(
            describe_jarvis_error(
                503,
                r#"{"error":"Local inference paused: battery temperature 46.0°C","retry_after_ms":60000}"#
            ),
            "Jarvis returned 503: Local inference paused: battery temperature 46.0°C"
        );
        assert_eq!(
            describe_jarvis_error(504, r#"{"error":"Local model did not answer within 120s"}"#),
            "Jarvis returned 504: Local model did not answer within 120s"
        );
        assert_eq!(
            describe_jarvis_error(500, "  boom \n"),
            "Jarvis returned 500: boom"
        );
        let long = "x".repeat(1000);
        assert_eq!(
            describe_jarvis_error(500, &long).len(),
            "Jarvis returned 500: ".len() + 300
        );
    }

    async fn serve_with(guard: Guard) -> SocketAddr {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(
                listener,
                app(guard, Upstream::jarvis_only("http://127.0.0.1:9")),
            )
            .await
            .unwrap()
        });
        addr
    }

    fn chat_req(port: u16, auth: Option<&str>, body: &str) -> String {
        let auth = auth
            .map(|a| format!("Authorization: {}\r\n", a))
            .unwrap_or_default();
        format!(
            "POST /chat HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n{}Content-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
            port, auth, body.len(), body
        )
    }

    #[tokio::test]
    async fn http_bearer_token_enforced_end_to_end() {
        let base = loopback_guard();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let guard = Guard {
            hosts: Guard::new(addr, vec![], vec![]).hosts,
            ..base
        }
        .with_token(Arc::new(|| Some("s3cret".to_string())));
        tokio::spawn(async move {
            axum::serve(
                listener,
                app(guard, Upstream::jarvis_only("http://127.0.0.1:9")),
            )
            .await
            .unwrap()
        });
        let port = addr.port();

        let health = raw(
            addr,
            format!(
                "GET /health HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nConnection: close\r\n\r\n",
                port
            ),
        )
        .await;
        assert!(health.starts_with("http/1.1 200"), "{}", health);

        let anon = raw(addr, chat_req(port, None, r#"{"message":"hi"}"#)).await;
        assert!(anon.starts_with("http/1.1 401"), "{}", anon);
        assert!(anon.contains("www-authenticate: bearer"), "{}", anon);
        assert!(!anon.contains("s3cret"));

        let wrong = raw(
            addr,
            chat_req(port, Some("Bearer nope"), r#"{"message":"hi"}"#),
        )
        .await;
        assert!(wrong.starts_with("http/1.1 401"), "{}", wrong);

        // Right token gets past auth; an empty message is then refused by the handler
        // (no network call to Jarvis or Hugging Face in tests).
        let empty = raw(
            addr,
            chat_req(port, Some("bearer s3cret"), r#"{"message":"  "}"#),
        )
        .await;
        assert!(empty.starts_with("http/1.1 400"), "{}", empty);
        assert!(empty.contains("missing message"), "{}", empty);
    }

    #[tokio::test]
    async fn http_host_guard_runs_before_auth() {
        // Port 0 binds anywhere; the Host below is foreign whatever the port is.
        let g = loopback_guard().with_token(Arc::new(|| Some("t".into())));
        let addr = serve_with(g).await;
        let r = raw(addr, "POST /chat HTTP/1.1\r\nHost: evil.example\r\nAuthorization: Bearer t\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".to_string()).await;
        assert!(r.starts_with("http/1.1 403"), "{}", r);
    }
}

/// Cross-language contract tests: the fixtures in <repo>/contracts are shared with the Jarvis
/// app (Kotlin) and server.py (Python), so all three agree on the wire format.
#[cfg(test)]
mod contract_tests {
    use super::*;
    use serde_json::Value;
    use std::sync::Mutex;

    const JARVIS_API: &str = include_str!("../../../contracts/jarvis_api.json");
    const GATEWAY_CHAT: &str = include_str!("../../../contracts/gateway_chat.json");

    fn fixture(text: &str) -> Value {
        serde_json::from_str(text).expect("contract fixture is valid JSON")
    }

    fn jpath<'a>(v: &'a Value, path: &str) -> Option<&'a Value> {
        path.split('.')
            .try_fold(v, |cur, part| match part.parse::<usize>() {
                Ok(i) if cur.is_array() => cur.get(i),
                _ => cur.get(part),
            })
    }

    type Seen = Arc<Mutex<Vec<(String, Option<String>, Value)>>>;

    /// A fake Jarvis answering every request with one jarvis_api.json case; records requests.
    async fn fake_jarvis(case: Value) -> (String, Seen) {
        let seen: Seen = Arc::new(Mutex::new(Vec::new()));
        let log = seen.clone();
        let handler = move |req_headers: axum::http::HeaderMap,
                            uri: axum::http::Uri,
                            body: axum::body::Bytes| {
            let case = case.clone();
            let log = log.clone();
            async move {
                let ctype = req_headers
                    .get(header::CONTENT_TYPE)
                    .and_then(|v| v.to_str().ok())
                    .map(str::to_string);
                let json: Value = serde_json::from_slice(&body).unwrap_or(Value::Null);
                log.lock()
                    .unwrap()
                    .push((uri.path().to_string(), ctype, json));
                let status = StatusCode::from_u16(case["status"].as_u64().unwrap() as u16).unwrap();
                let mut resp = (status, Json(case["body"].clone())).into_response();
                if let Some(s) = case["retry_after_s"].as_u64() {
                    resp.headers_mut()
                        .insert(header::RETRY_AFTER, s.to_string().parse().unwrap());
                }
                resp
            }
        };
        let router = Router::new().route("/v1/chat/completions", post(handler));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
        (format!("http://{}", addr), seen)
    }

    #[test]
    fn fixtures_are_self_consistent() {
        let api = fixture(JARVIS_API);
        for case in api["cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            if let Some(needle) = case.get("error_contains").and_then(|v| v.as_str()) {
                let err = case["body"]["error"].as_str().unwrap();
                assert!(
                    err.contains(needle),
                    "{}: {:?} lacks {:?}",
                    name,
                    err,
                    needle
                );
            }
            let status = case["status"].as_u64().unwrap();
            assert_eq!(status == 200, case["consumer"] == "use_reply", "{}", name);
            if case["consumer"] == "fall_back_and_wait" {
                assert!(case["retry_after_s"].as_u64().is_some(), "{}", name);
            }
        }
    }

    /// Consumer side of contracts/jarvis_api.json: what call_reflexive does with each answer.
    #[tokio::test]
    async fn consumes_every_jarvis_api_case() {
        let api = fixture(JARVIS_API);
        for case in api["cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            let (url, seen) = fake_jarvis(case.clone()).await;
            let got = call_reflexive(&Upstream::jarvis_only(&url), "ping").await;
            match case["consumer"].as_str().unwrap() {
                "use_reply" => assert_eq!(
                    got.as_deref(),
                    Ok(case["state"]["reply"].as_str().unwrap()),
                    "{}",
                    name
                ),
                _ => {
                    let err = got.expect_err(name).to_lowercase();
                    let needle = case["error_contains"].as_str().unwrap().to_lowercase();
                    assert!(err.contains(&needle), "{}: {}", name, err);
                }
            }
            // The request we sent matches the producer's documented request shape.
            let seen = seen.lock().unwrap();
            let (path, ctype, body) = &seen[0];
            assert_eq!(path, api["endpoint"].as_str().unwrap());
            assert!(ctype
                .as_deref()
                .unwrap_or("")
                .starts_with("application/json"));
            assert_eq!(body["messages"][0]["role"], "user");
            assert_eq!(body["messages"][0]["content"], "ping");
            for key in api["request"].as_object().unwrap().keys() {
                assert!(body.get(key).is_some(), "{}: request lacks {}", name, key);
            }
        }
    }

    async fn post_json(
        addr: SocketAddr,
        path: &str,
        token: Option<&str>,
        body: &Value,
    ) -> (u16, Value) {
        let mut req = reqwest::Client::new()
            .post(format!("http://{}{}", addr, path))
            .json(body);
        if let Some(t) = token {
            req = req.bearer_auth(t);
        }
        let res = req.send().await.unwrap();
        let status = res.status().as_u16();
        (status, res.json().await.unwrap_or(Value::Null))
    }

    async fn gateway(upstream: Upstream, token: &str) -> SocketAddr {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let t = token.to_string();
        let guard = Guard::new(addr, vec![], vec![]).with_token(Arc::new(move || Some(t.clone())));
        tokio::spawn(async move { axum::serve(listener, app(guard, upstream)).await.unwrap() });
        addr
    }

    /// Producer side of contracts/gateway_chat.json: the app's request gets an answer it parses.
    #[tokio::test]
    async fn serves_the_gateway_chat_contract() {
        let api = fixture(JARVIS_API);
        let contract = fixture(GATEWAY_CHAT);
        let reply_case = api["cases"]
            .as_array()
            .unwrap()
            .iter()
            .find(|c| c["name"] == "reply")
            .unwrap()
            .clone();
        let (jarvis, _) = fake_jarvis(reply_case.clone()).await;
        let addr = gateway(Upstream::jarvis_only(&jarvis), "tok").await;

        let health = reqwest::get(format!(
            "http://{}{}",
            addr,
            contract["health"]["path"].as_str().unwrap()
        ))
        .await
        .unwrap();
        assert_eq!(
            health.status().as_u16() as u64,
            contract["health"]["status"].as_u64().unwrap()
        );

        let path = contract["chat"]["path"].as_str().unwrap();
        let (status, body) = post_json(addr, path, Some("tok"), &contract["request"]).await;
        assert_eq!(status, 200, "{}", body);
        for p in contract["response"]["required_paths"].as_array().unwrap() {
            assert!(
                jpath(&body, p.as_str().unwrap()).is_some(),
                "missing {} in {}",
                p,
                body
            );
        }
        for (p, want) in contract["response"]["fixed"].as_object().unwrap() {
            assert_eq!(jpath(&body, p), Some(want), "{}", p);
        }
        assert_eq!(
            jpath(&body, "choices.0.message.content").and_then(|c| c.as_str()),
            reply_case["state"]["reply"].as_str()
        );

        let unauthorized = contract["auth"]["unauthorized_status"].as_u64().unwrap() as u16;
        assert_eq!(
            post_json(addr, path, None, &contract["request"]).await.0,
            unauthorized
        );
        assert_eq!(
            post_json(addr, path, Some("wrong"), &contract["request"])
                .await
                .0,
            unauthorized
        );
    }

    /// When Jarvis can't answer, the app must see an "unavailable" status so it falls back.
    #[tokio::test]
    async fn upstream_failure_is_an_unavailable_status_with_an_error_object() {
        let contract = fixture(GATEWAY_CHAT);
        let unavailable: Vec<u16> = contract["unavailable_statuses"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_u64().unwrap() as u16)
            .collect();
        let path = contract["chat"]["path"].as_str().unwrap();

        // Jarvis process gone (connection refused) and Jarvis refusing (thermal guard).
        let api = fixture(JARVIS_API);
        let guard_case = api["cases"]
            .as_array()
            .unwrap()
            .iter()
            .find(|c| c["name"] == "thermal_guard_block")
            .unwrap()
            .clone();
        let (hot_jarvis, _) = fake_jarvis(guard_case).await;
        for upstream in [
            Upstream::jarvis_only("http://127.0.0.1:9"),
            Upstream::jarvis_only(&hot_jarvis),
        ] {
            let addr = gateway(upstream, "tok").await;
            let (status, body) = post_json(addr, path, Some("tok"), &contract["request"]).await;
            assert!(unavailable.contains(&status), "{} {}", status, body);
            assert!(
                body["error"]["message"]
                    .as_str()
                    .is_some_and(|m| !m.is_empty()),
                "{}",
                body
            );
        }
    }

    #[tokio::test]
    async fn chat_completions_rejects_requests_without_text() {
        let addr = gateway(Upstream::jarvis_only("http://127.0.0.1:9"), "tok").await;
        for bad in [
            serde_json::json!({}),
            serde_json::json!({"messages": []}),
            serde_json::json!({"messages": [{"role": "user", "content": "   "}]}),
            serde_json::json!({"messages": [{"role": "user", "content": 42}]}),
        ] {
            let (status, body) = post_json(addr, "/v1/chat/completions", Some("tok"), &bad).await;
            assert_eq!(status, 400, "{} -> {}", bad, body);
        }
    }

    #[test]
    fn prompt_is_the_last_message_text() {
        let multi = serde_json::json!({"messages": [
            {"role": "system", "content": "sys"},
            {"role": "user", "content": [{"type": "text", "text": "a"}, {"type": "image_url"}, {"type": "text", "text": "b"}]}
        ]});
        assert_eq!(prompt_from_messages(&multi).as_deref(), Some("a b"));
        let contract = fixture(GATEWAY_CHAT);
        assert_eq!(
            prompt_from_messages(&contract["request"]).as_deref(),
            Some("ping")
        );
        let body = completion_body("auto", "hi", 7);
        assert_eq!(body["choices"][0]["message"]["content"], "hi");
        assert_eq!(body["created"], 7);
    }

    // --- gateway_chat.json: auth failures and streaming -------------------------------------

    fn reply_case() -> Value {
        fixture(JARVIS_API)["cases"]
            .as_array()
            .unwrap()
            .iter()
            .find(|c| c["consumer"] == "use_reply")
            .unwrap()
            .clone()
    }

    /// POST with an exact Authorization value (None = no header): status, headers, body text.
    async fn post_raw(
        addr: SocketAddr,
        authorization: Option<&str>,
        body: &Value,
    ) -> (u16, reqwest::header::HeaderMap, String) {
        let path = fixture(GATEWAY_CHAT)["chat"]["path"]
            .as_str()
            .unwrap()
            .to_string();
        let mut req = reqwest::Client::new()
            .post(format!("http://{}{}", addr, path))
            .json(body);
        if let Some(a) = authorization {
            req = req.header(header::AUTHORIZATION, a);
        }
        let res = req.send().await.unwrap();
        let status = res.status().as_u16();
        let headers = res.headers().clone();
        (status, headers, res.text().await.unwrap())
    }

    fn with_stream(contract: &Value, value: Value) -> Value {
        let mut body = contract["request"].clone();
        body[contract["streaming"]["request_field"].as_str().unwrap()] = value;
        body
    }

    #[tokio::test]
    async fn auth_failures_are_401_json_with_challenge() {
        let contract = fixture(GATEWAY_CHAT);
        let auth = &contract["auth"];
        let token = auth["valid_token"].as_str().unwrap();
        let (jarvis, seen) = fake_jarvis(reply_case()).await;
        let addr = gateway(Upstream::jarvis_only(&jarvis), token).await;
        let challenge = auth["challenge_header"].as_str().unwrap();
        for case in auth["failures"].as_array().unwrap() {
            for stream in [false, true] {
                let name = format!("{} stream={}", case["name"], stream);
                let body = with_stream(&contract, Value::Bool(stream));
                let (status, headers, text) =
                    post_raw(addr, case["authorization"].as_str(), &body).await;
                assert_eq!(
                    status as u64,
                    auth["unauthorized_status"].as_u64().unwrap(),
                    "{}",
                    name
                );
                let ch = headers
                    .get(challenge)
                    .and_then(|v| v.to_str().ok())
                    .unwrap_or("");
                assert!(
                    ch.starts_with(auth["challenge_scheme"].as_str().unwrap()),
                    "{}: {:?}",
                    name,
                    ch
                );
                let ctype = headers[header::CONTENT_TYPE].to_str().unwrap();
                assert!(ctype.starts_with("application/json"), "{}: {}", name, ctype);
                let err: Value = serde_json::from_str(&text).unwrap();
                assert!(
                    err["error"]
                        .as_str()
                        .unwrap()
                        .contains(auth["error_contains"].as_str().unwrap()),
                    "{}: {}",
                    name,
                    text
                );
                assert!(!text.contains(token), "{}: token echoed", name);
            }
        }
        assert!(
            seen.lock().unwrap().is_empty(),
            "a rejected request reached Jarvis"
        );
        for ok in auth["accepted"].as_array().unwrap() {
            let (status, _, text) = post_raw(addr, ok.as_str(), &contract["request"]).await;
            assert_eq!(status, 200, "{}: {}", ok, text);
        }
    }

    /// `data: <json>` events and whether `data: [DONE]` ended the stream.
    fn parse_sse(text: &str, terminator: &str) -> (Vec<Value>, bool) {
        let mut events = Vec::new();
        let mut done = false;
        for block in text.split("\n\n").filter(|b| !b.is_empty()) {
            let data = block
                .strip_prefix("data: ")
                .unwrap_or_else(|| panic!("not an SSE data line: {:?}", block));
            assert!(!done, "event after the terminator");
            if data == terminator {
                done = true;
            } else {
                events.push(serde_json::from_str(data).unwrap());
            }
        }
        (events, done)
    }

    #[tokio::test]
    async fn stream_true_is_server_sent_events() {
        let contract = fixture(GATEWAY_CHAT);
        let st = &contract["streaming"];
        let case = reply_case();
        let (jarvis, _) = fake_jarvis(case.clone()).await;
        let token = contract["auth"]["valid_token"].as_str().unwrap();
        let addr = gateway(Upstream::jarvis_only(&jarvis), token).await;
        let (status, headers, text) = post_raw(
            addr,
            Some(&format!("Bearer {}", token)),
            &with_stream(&contract, Value::Bool(true)),
        )
        .await;
        assert_eq!(status, 200, "{}", text);
        let ctype = headers[header::CONTENT_TYPE].to_str().unwrap();
        assert!(
            ctype.starts_with(st["content_type"].as_str().unwrap()),
            "{}",
            ctype
        );
        let (events, done) = parse_sse(&text, st["terminator"].as_str().unwrap());
        assert!(done && !events.is_empty(), "{}", text);
        for e in &events {
            assert_eq!(e["object"], st["chunk_object"]);
            for p in st["required_chunk_paths"].as_array().unwrap() {
                assert!(
                    jpath(e, p.as_str().unwrap()).is_some(),
                    "missing {} in {}",
                    p,
                    e
                );
            }
            assert_eq!(
                (&e["id"], &e["created"], &e["model"]),
                (&events[0]["id"], &events[0]["created"], &events[0]["model"])
            );
        }
        assert_eq!(
            events[0]["choices"][0]["delta"]["role"],
            st["first_delta_role"]
        );
        let content: String = events
            .iter()
            .filter_map(|e| e["choices"][0]["delta"]["content"].as_str())
            .collect();
        assert_eq!(Some(content.as_str()), case["state"]["reply"].as_str());
        let last = events.last().unwrap();
        assert_eq!(
            last["choices"][0]["finish_reason"],
            st["final_finish_reason"]
        );
        for e in &events[..events.len() - 1] {
            assert!(e["choices"][0]["finish_reason"].is_null());
        }
    }

    #[tokio::test]
    async fn stream_false_null_or_absent_is_plain_json_and_bad_values_are_400() {
        let contract = fixture(GATEWAY_CHAT);
        let st = &contract["streaming"];
        let (jarvis, seen) = fake_jarvis(reply_case()).await;
        let token = contract["auth"]["valid_token"].as_str().unwrap();
        let addr = gateway(Upstream::jarvis_only(&jarvis), token).await;
        let auth = format!("Bearer {}", token);

        let mut plain: Vec<Value> = st["plain_values"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| with_stream(&contract, v.clone()))
            .collect();
        plain.push(contract["request"].clone()); // absent
        for body in &plain {
            let (status, headers, text) = post_raw(addr, Some(&auth), body).await;
            assert_eq!(status, 200, "{}", text);
            assert!(headers[header::CONTENT_TYPE]
                .to_str()
                .unwrap()
                .starts_with("application/json"));
            let v: Value = serde_json::from_str(&text).unwrap();
            assert_eq!(v["object"], "chat.completion");
        }
        let calls_before = seen.lock().unwrap().len();
        for bad in st["invalid_values"].as_array().unwrap() {
            let (status, headers, text) =
                post_raw(addr, Some(&auth), &with_stream(&contract, bad.clone())).await;
            assert_eq!(
                status as u64,
                st["invalid_status"].as_u64().unwrap(),
                "{}: {}",
                bad,
                text
            );
            assert!(headers[header::CONTENT_TYPE]
                .to_str()
                .unwrap()
                .starts_with("application/json"));
            assert!(text.contains("stream"), "{}", text);
        }
        assert_eq!(
            seen.lock().unwrap().len(),
            calls_before,
            "a bad stream value reached Jarvis"
        );
    }

    #[tokio::test]
    async fn stream_request_with_no_upstream_is_a_plain_json_error() {
        let contract = fixture(GATEWAY_CHAT);
        let token = contract["auth"]["valid_token"].as_str().unwrap();
        let addr = gateway(Upstream::jarvis_only("http://127.0.0.1:9"), token).await;
        let (status, headers, text) = post_raw(
            addr,
            Some(&format!("Bearer {}", token)),
            &with_stream(&contract, Value::Bool(true)),
        )
        .await;
        let unavailable: Vec<u64> = contract["unavailable_statuses"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_u64().unwrap())
            .collect();
        assert!(unavailable.contains(&(status as u64)), "{}", status);
        assert!(headers[header::CONTENT_TYPE]
            .to_str()
            .unwrap()
            .starts_with("application/json"));
        let v: Value = serde_json::from_str(&text).unwrap();
        assert!(v["error"]["message"].is_string(), "{}", text);
    }
}

/// Bearer-auth rejection, body limits and malformed JSON over a real socket, plus bind safety.
#[cfg(test)]
mod hardening_tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    const TOKEN: &str = "hardening-s3cret";

    async fn serve(token: Option<&'static str>, max_body: usize) -> SocketAddr {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let guard =
            Guard::new(addr, vec![], vec![]).with_token(Arc::new(move || token.map(String::from)));
        tokio::spawn(async move {
            axum::serve(
                listener,
                app_with_limit(guard, Upstream::jarvis_only("http://127.0.0.1:9"), max_body),
            )
            .await
            .unwrap()
        });
        addr
    }

    /// (status, lower-cased head, body) of one request on its own connection.
    async fn send(addr: SocketAddr, req: Vec<u8>) -> (u16, String, String) {
        let mut s = tokio::net::TcpStream::connect(addr).await.unwrap();
        s.write_all(&req).await.unwrap();
        let mut out = Vec::new();
        s.read_to_end(&mut out).await.unwrap();
        let text = String::from_utf8_lossy(&out).to_string();
        let (head, body) = text.split_once("\r\n\r\n").unwrap_or((&text, ""));
        let status = head.split_whitespace().nth(1).unwrap().parse().unwrap();
        (status, head.to_ascii_lowercase(), body.to_string())
    }

    fn post(addr: SocketAddr, path: &str, extra: &str, body: &[u8]) -> Vec<u8> {
        let mut req = format!(
            "POST {} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n{}Content-Length: {}\r\nConnection: close\r\n\r\n",
            path,
            addr.port(),
            extra,
            body.len()
        )
        .into_bytes();
        req.extend_from_slice(body);
        req
    }

    const JSON: &str = "Content-Type: application/json\r\n";

    fn error_of(body: &str) -> String {
        let v: serde_json::Value =
            serde_json::from_str(body).unwrap_or_else(|_| panic!("not JSON: {}", body));
        assert_eq!(v["status"], "error", "{}", body);
        v["error"].as_str().unwrap().to_string()
    }

    // --- bearer auth -----------------------------------------------------------------

    #[tokio::test]
    async fn bad_credentials_are_401_with_challenge_and_no_echo() {
        let addr = serve(Some(TOKEN), DEFAULT_MAX_BODY).await;
        let bad = [
            None,
            Some(""),
            Some("Bearer"),
            Some("Bearer "),
            Some("Basic hardening-s3cret"),
            Some("hardening-s3cret"),
            Some("Bearer hardening-s3cret-and-more"),
            Some("Bearer hardening-s3cre"),
            Some("Bearer HARDENING-S3CRET"),
            Some("Bearer hardening-s3cret extra"),
        ];
        for path in ["/chat", "/v1/chat/completions"] {
            for auth in bad {
                let extra = auth
                    .map(|a| format!("{}Authorization: {}\r\n", JSON, a))
                    .unwrap_or_else(|| JSON.to_string());
                let (status, head, body) =
                    send(addr, post(addr, path, &extra, br#"{"message":"hi"}"#)).await;
                assert_eq!(status, 401, "{} {:?}", path, auth);
                assert!(head.contains("www-authenticate: bearer"), "{}", head);
                assert!(error_of(&body).contains("bearer token"));
                assert!(!body.contains(TOKEN) && !head.contains(TOKEN));
            }
        }
    }

    #[tokio::test]
    async fn auth_runs_before_the_body_is_read() {
        // An unauthenticated caller learns nothing about body handling: 401, not 400/413/415.
        let addr = serve(Some(TOKEN), 16).await;
        for (extra, body) in [
            (JSON, &b"{nope"[..]),
            (JSON, &br#"{"message":"well over sixteen bytes"}"#[..]),
            ("Content-Type: text/plain\r\n", &br#"{"message":"hi"}"#[..]),
        ] {
            let (status, _, _) = send(addr, post(addr, "/chat", extra, body)).await;
            assert_eq!(status, 401);
        }
        // Liveness stays public.
        let (status, _, _) = send(
            addr,
            format!(
                "GET /health HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nConnection: close\r\n\r\n",
                addr.port()
            )
            .into_bytes(),
        )
        .await;
        assert_eq!(status, 200);
    }

    // --- malformed and oversized JSON -----------------------------------------------------

    #[tokio::test]
    async fn malformed_json_is_400_with_a_json_error() {
        let addr = serve(None, DEFAULT_MAX_BODY).await;
        let deep = format!("{}{}", "[".repeat(10_000), "]".repeat(10_000));
        let cases: [(&str, &[u8]); 10] = [
            ("syntax", b"{nope"),
            ("truncated", br#"{"message":"hi""#),
            ("NaN", br#"{"message":"hi","t":NaN}"#),
            ("invalid utf-8", b"\xff\xfe{}"),
            ("array", b"[1,2]"),
            ("null", b"null"),
            ("empty", b""),
            ("wrong type", br#"{"message":5}"#),
            ("missing field", br#"{"msg":"hi"}"#),
            ("deep nesting", deep.as_bytes()),
        ];
        for (why, body) in cases {
            let (status, head, resp) = send(addr, post(addr, "/chat", JSON, body)).await;
            assert_eq!(status, 400, "/chat {}: {}", why, resp);
            assert!(head.contains("content-type: application/json"), "{}", head);
            assert!(error_of(&resp).starts_with("invalid json"), "{}", resp);
        }
        // /v1/chat/completions: same parser; valid JSON without messages is its own 400.
        let (status, _, resp) =
            send(addr, post(addr, "/v1/chat/completions", JSON, b"{nope")).await;
        assert_eq!(status, 400);
        error_of(&resp);
        let (status, _, _) = send(addr, post(addr, "/v1/chat/completions", JSON, b"[]")).await;
        assert_eq!(status, 400);
    }

    #[tokio::test]
    async fn non_json_content_type_is_415() {
        let addr = serve(None, DEFAULT_MAX_BODY).await;
        for extra in [
            "",
            "Content-Type: text/plain\r\n",
            "Content-Type: application/x-www-form-urlencoded\r\n",
        ] {
            let (status, _, resp) =
                send(addr, post(addr, "/chat", extra, br#"{"message":"hi"}"#)).await;
            assert_eq!(status, 415, "{:?}", extra);
            assert!(error_of(&resp).contains("application/json"));
        }
    }

    #[tokio::test]
    async fn body_cap_is_exact_and_over_it_is_413() {
        // `{"message":"  "}` is 16 bytes: at the cap it reaches the handler (400 "missing
        // message", no upstream call); one byte over is 413 before parsing.
        let at = br#"{"message":"  "}"#;
        assert_eq!(at.len(), 16);
        let addr = serve(None, 16).await;
        let (status, _, resp) = send(addr, post(addr, "/chat", JSON, at)).await;
        assert_eq!(status, 400, "{}", resp);
        assert!(resp.contains("missing message"));
        for path in ["/chat", "/v1/chat/completions"] {
            let (status, _, resp) =
                send(addr, post(addr, path, JSON, br#"{"message":"   "}"#)).await;
            assert_eq!(status, 413, "{} {}", path, resp);
            assert!(error_of(&resp).contains("too large"));
        }
    }

    #[tokio::test]
    async fn chunked_body_over_the_cap_is_413() {
        let addr = serve(None, 16).await;
        let chunk = br#"{"message":"well over sixteen bytes"}"#;
        let mut req = format!(
            "POST /chat HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n{}Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n{:x}\r\n",
            addr.port(), JSON, chunk.len()
        )
        .into_bytes();
        req.extend_from_slice(chunk);
        req.extend_from_slice(b"\r\n0\r\n\r\n");
        let (status, _, resp) = send(addr, req).await;
        assert_eq!(status, 413, "{}", resp);
    }

    #[tokio::test]
    async fn huge_declared_length_is_413_without_waiting_for_the_body() {
        let addr = serve(None, DEFAULT_MAX_BODY).await;
        let req = format!(
            "POST /chat HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n{}Content-Length: {}\r\nConnection: close\r\n\r\n{{",
            addr.port(),
            JSON,
            10u64 * 1024 * 1024 * 1024
        );
        let r = tokio::time::timeout(
            std::time::Duration::from_secs(5),
            send(addr, req.into_bytes()),
        )
        .await
        .expect("server waited for a 10 GB body instead of refusing it");
        assert_eq!(r.0, 413, "{}", r.2);
    }

    #[test]
    fn max_body_env_is_parsed_safely() {
        assert_eq!(max_body_bytes(None), 1024 * 1024);
        assert_eq!(max_body_bytes(Some(" 2048 ".into())), 2048);
        for bad in ["", "abc", "0", "-5", "1e6"] {
            assert_eq!(
                max_body_bytes(Some(bad.into())),
                DEFAULT_MAX_BODY,
                "{:?}",
                bad
            );
        }
    }

    // --- bind-host safety -----------------------------------------------------------------

    #[test]
    fn default_and_blank_bind_are_loopback_and_allowed() {
        for env in [None, Some(String::new()), Some("   ".into())] {
            let a = resolve_bind(&[], env, None).unwrap();
            assert!(a.ip().is_loopback(), "{}", a);
            assert_eq!(bind_refusal(a.ip(), false), None);
        }
    }

    #[test]
    fn wide_bind_needs_a_token() {
        for host in ["0.0.0.0", "::", "192.168.1.20", "100.64.0.7"] {
            let ip: IpAddr = host.parse().unwrap();
            let reason = bind_refusal(ip, false).unwrap_or_else(|| panic!("{} allowed", host));
            assert!(
                reason.contains("token") && reason.contains(host),
                "{}",
                reason
            );
            assert_eq!(bind_refusal(ip, true), None);
        }
        for host in ["127.0.0.1", "::1"] {
            assert_eq!(bind_refusal(host.parse().unwrap(), false), None);
        }
    }
}

/// Clients that hang up while the gateway waits on Jarvis, and connections that go idle.
#[cfg(test)]
mod disconnect_tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::time::{Duration, Instant};
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    /// An upstream that reads a request and never answers. `closed` counts connections the
    /// gateway closed (read returned 0), with when it happened.
    async fn silent_upstream() -> (
        String,
        Arc<AtomicUsize>,
        Arc<std::sync::Mutex<Vec<Instant>>>,
    ) {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let opened = Arc::new(AtomicUsize::new(0));
        let closed = Arc::new(std::sync::Mutex::new(Vec::new()));
        let (o, c) = (opened.clone(), closed.clone());
        tokio::spawn(async move {
            loop {
                let (mut s, _) = listener.accept().await.unwrap();
                o.fetch_add(1, Ordering::SeqCst);
                let c = c.clone();
                tokio::spawn(async move {
                    let mut buf = [0u8; 4096];
                    loop {
                        match s.read(&mut buf).await {
                            Ok(0) | Err(_) => {
                                c.lock().unwrap().push(Instant::now());
                                return;
                            }
                            Ok(_) => {}
                        }
                    }
                });
            }
        });
        (format!("http://{}", addr), opened, closed)
    }

    async fn serve(upstream: Upstream) -> SocketAddr {
        serve_limited(
            upstream,
            ConnLimits {
                max_connections: DEFAULT_MAX_CONNECTIONS,
                client_timeout: Duration::from_secs(DEFAULT_CLIENT_TIMEOUT_SECS),
            },
        )
        .await
    }

    /// The gateway as `main` runs it: [`serve_with_limits`] with these limits.
    async fn serve_limited(upstream: Upstream, limits: ConnLimits) -> SocketAddr {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let guard = Guard::new(addr, vec![], vec![]);
        let router = app_with_limits(guard, upstream, DEFAULT_MAX_BODY, limits.client_timeout);
        tokio::spawn(async move { serve_with_limits(listener, router, limits).await.unwrap() });
        addr
    }

    fn limits(max_connections: usize, client_timeout_ms: u64) -> ConnLimits {
        ConnLimits {
            max_connections,
            client_timeout: Duration::from_millis(client_timeout_ms),
        }
    }

    /// Reads until the server closes the connection. Returns what arrived, or None when the
    /// connection was still open at the deadline.
    async fn read_until_closed(c: &mut tokio::net::TcpStream, within: Duration) -> Option<String> {
        let mut out = Vec::new();
        let mut buf = [0u8; 4096];
        let deadline = tokio::time::Instant::now() + within;
        loop {
            match tokio::time::timeout_at(deadline, c.read(&mut buf)).await {
                Err(_) => return None,
                Ok(Ok(0)) | Ok(Err(_)) => return Some(String::from_utf8_lossy(&out).into_owned()),
                Ok(Ok(n)) => out.extend_from_slice(&buf[..n]),
            }
        }
    }

    /// GET /health on a kept-alive connection; the status line of the reply.
    async fn health(c: &mut tokio::net::TcpStream, addr: SocketAddr) -> String {
        let req = format!(
            "GET /health HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n\r\n",
            addr.port()
        );
        c.write_all(req.as_bytes()).await.unwrap();
        let mut buf = [0u8; 1024];
        let n = tokio::time::timeout(Duration::from_secs(3), c.read(&mut buf))
            .await
            .expect("no reply to /health")
            .unwrap();
        String::from_utf8_lossy(&buf[..n])
            .lines()
            .next()
            .unwrap_or("")
            .to_string()
    }

    #[tokio::test]
    async fn a_client_stalled_mid_headers_is_closed_after_the_timeout() {
        let addr = serve_limited(Upstream::jarvis_only("http://127.0.0.1:9"), limits(8, 300)).await;
        let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
        c.write_all(b"POST /chat HTTP/1.1\r\nHost: 127.0")
            .await
            .unwrap();
        // Before the fix this connection (and its task) stayed open for good.
        assert!(
            read_until_closed(&mut c, Duration::from_secs(3))
                .await
                .is_some(),
            "a stalled client held its connection open"
        );
    }

    #[tokio::test]
    async fn an_idle_kept_alive_connection_is_closed_after_the_timeout() {
        let addr = serve_limited(Upstream::jarvis_only("http://127.0.0.1:9"), limits(8, 300)).await;
        let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
        assert!(health(&mut c, addr).await.contains("200"));
        let opened = Instant::now();
        assert!(
            read_until_closed(&mut c, Duration::from_secs(3))
                .await
                .is_some(),
            "an idle keep-alive connection was never closed"
        );
        assert!(
            opened.elapsed() >= Duration::from_millis(250),
            "closed before the timeout"
        );
    }

    #[tokio::test]
    async fn a_client_stalled_mid_body_gets_408_and_is_closed() {
        let (url, opened, _) = silent_upstream().await;
        let addr = serve_limited(Upstream::jarvis_only(&url), limits(8, 300)).await;
        let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
        let req = format!(
            "POST /chat HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nContent-Type: application/json\r\nContent-Length: 40\r\n\r\n{{\"message\"",
            addr.port()
        );
        c.write_all(req.as_bytes()).await.unwrap();
        let reply = read_until_closed(&mut c, Duration::from_secs(3))
            .await
            .expect("a client stalled mid-body held its connection open");
        assert!(reply.starts_with("HTTP/1.1 408"), "{}", reply);
        assert!(reply.contains("GATEWAY_TIMEOUT"), "{}", reply);
        assert_eq!(
            opened.load(Ordering::SeqCst),
            0,
            "a partial body reached Jarvis"
        );
    }

    #[tokio::test]
    async fn a_chunked_body_over_the_cap_is_still_413() {
        let addr =
            serve_limited(Upstream::jarvis_only("http://127.0.0.1:9"), limits(8, 2000)).await;
        let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
        let head = format!(
            "POST /chat HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nTransfer-Encoding: chunked\r\n\r\n",
            addr.port()
        );
        c.write_all(head.as_bytes()).await.unwrap();
        let chunk = vec![b'a'; 64 * 1024];
        let mut sent = 0;
        // Write until the server answers and closes (over 1 MiB); errors mean it hung up.
        while sent <= DEFAULT_MAX_BODY + chunk.len() {
            let frame = format!("{:x}\r\n", chunk.len());
            if c.write_all(frame.as_bytes()).await.is_err()
                || c.write_all(&chunk).await.is_err()
                || c.write_all(b"\r\n").await.is_err()
            {
                break;
            }
            sent += chunk.len();
        }
        let reply = read_until_closed(&mut c, Duration::from_secs(3))
            .await
            .unwrap_or_default();
        assert!(
            reply.starts_with("HTTP/1.1 413"),
            "{:?}",
            reply.lines().next()
        );
    }

    #[tokio::test]
    async fn connections_over_the_cap_are_closed_and_the_cap_frees_up() {
        let addr = serve_limited(
            Upstream::jarvis_only("http://127.0.0.1:9"),
            limits(2, 30_000),
        )
        .await;
        let mut held = Vec::new();
        for _ in 0..2 {
            let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
            assert!(health(&mut c, addr).await.contains("200"));
            held.push(c);
        }
        let mut extra = tokio::net::TcpStream::connect(addr).await.unwrap();
        let _ = extra
            .write_all(
                format!(
                    "GET /health HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n\r\n",
                    addr.port()
                )
                .as_bytes(),
            )
            .await;
        let reply = read_until_closed(&mut extra, Duration::from_secs(2))
            .await
            .expect("a connection over the cap was left open");
        assert!(reply.is_empty(), "over the cap but served: {}", reply);

        held.clear(); // both clients hang up: their slots come back
        let deadline = Instant::now() + Duration::from_secs(3);
        loop {
            let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
            let req = format!(
                "GET /health HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n\r\n",
                addr.port()
            );
            let _ = c.write_all(req.as_bytes()).await;
            let mut buf = [0u8; 256];
            let n = tokio::time::timeout(Duration::from_secs(1), c.read(&mut buf))
                .await
                .ok()
                .and_then(|r| r.ok())
                .unwrap_or(0);
            if String::from_utf8_lossy(&buf[..n]).starts_with("HTTP/1.1 200") {
                break;
            }
            assert!(
                Instant::now() < deadline,
                "slots never came back after the clients hung up"
            );
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    }

    /// 240 clients, 16 at a time, each doing one of: hang up mid-headers, stall mid-headers,
    /// hang up mid-body, stall mid-body, hang up while Jarvis is working (plain and streaming),
    /// or wait for the answer. Afterwards every upstream call is closed, every connection slot
    /// is back, and the gateway still answers.
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn soak_random_hang_ups_never_leak_slots_or_upstream_calls() {
        const MAX: usize = 8;
        let (url, opened, closed) = silent_upstream().await;
        let mut up = Upstream::jarvis_only(&url);
        up.reflexive_timeout_secs = 1; // patient clients get their 502/504 after a second
        let addr = serve_limited(up, limits(MAX, 400)).await;

        let mut seed: u64 = 20261213;
        let mut plan = Vec::new();
        for _ in 0..240 {
            seed = seed
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            plan.push(((seed >> 33) % 7, (seed >> 20) % 150));
        }
        let plan = Arc::new(std::sync::Mutex::new(plan));
        let answered = Arc::new(AtomicUsize::new(0));
        let mut workers = Vec::new();
        for _ in 0..16 {
            let (plan, answered) = (plan.clone(), answered.clone());
            workers.push(tokio::spawn(async move {
                loop {
                    let Some((kind, wait_ms)) = plan.lock().unwrap().pop() else {
                        return;
                    };
                    let Ok(mut c) = tokio::net::TcpStream::connect(addr).await else {
                        continue;
                    };
                    let chat = chat_request(addr, "/chat", r#"{"message":"hi"}"#);
                    let stream = chat_request(
                        addr,
                        "/v1/chat/completions",
                        r#"{"stream":true,"messages":[{"role":"user","content":"hi"}]}"#,
                    );
                    let wait = Duration::from_millis(wait_ms);
                    match kind {
                        0 | 1 => {
                            let _ = c.write_all(&chat[..20]).await; // mid-headers
                            if kind == 1 {
                                let _ = read_until_closed(&mut c, Duration::from_secs(3)).await;
                            }
                        }
                        2 | 3 => {
                            let _ = c.write_all(&chat[..chat.len() - 4]).await; // mid-body
                            if kind == 3 {
                                let _ = read_until_closed(&mut c, Duration::from_secs(3)).await;
                            }
                        }
                        4 | 5 => {
                            let _ = c.write_all(if kind == 4 { &chat } else { &stream }).await;
                        }
                        _ => {
                            let _ = c.write_all(&chat).await;
                            let mut buf = [0u8; 64];
                            if let Ok(Ok(n)) =
                                tokio::time::timeout(Duration::from_secs(5), c.read(&mut buf)).await
                            {
                                if n > 0 {
                                    answered.fetch_add(1, Ordering::SeqCst);
                                }
                            }
                            continue;
                        }
                    }
                    tokio::time::sleep(wait).await;
                    drop(c);
                }
            }));
        }
        for w in workers {
            w.await.unwrap();
        }
        assert!(
            answered.load(Ordering::SeqCst) > 0,
            "no patient client was ever answered"
        );

        // Every call to Jarvis was closed: by a hang-up, or by the 1 s upstream timeout.
        let deadline = Instant::now() + Duration::from_secs(5);
        while closed.lock().unwrap().len() < opened.load(Ordering::SeqCst)
            && Instant::now() < deadline
        {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert_eq!(
            closed.lock().unwrap().len(),
            opened.load(Ordering::SeqCst),
            "upstream calls leaked"
        );
        assert!(opened.load(Ordering::SeqCst) > 0);

        // All MAX slots are free again: MAX clients at once are all served.
        tokio::time::sleep(Duration::from_millis(600)).await; // stalled ones time out
        let mut held = Vec::new();
        for i in 0..MAX {
            let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
            let status = health(&mut c, addr).await;
            assert!(
                status.contains("200"),
                "client {} of {} refused: {:?}",
                i + 1,
                MAX,
                status
            );
            held.push(c);
        }
    }

    fn chat_request(addr: SocketAddr, path: &str, body: &str) -> Vec<u8> {
        format!(
            "POST {} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{}",
            path, addr.port(), body.len(), body
        )
        .into_bytes()
    }

    #[tokio::test]
    async fn hanging_up_cancels_the_upstream_call() {
        let (url, opened, closed) = silent_upstream().await;
        let mut up = Upstream::jarvis_only(&url);
        up.reflexive_timeout_secs = 30;
        let addr = serve(up).await;
        for (path, body) in [
            ("/chat", r#"{"message":"hi"}"#),
            (
                "/v1/chat/completions",
                r#"{"stream":true,"messages":[{"role":"user","content":"hi"}]}"#,
            ),
        ] {
            let before = closed.lock().unwrap().len();
            let mut c = tokio::net::TcpStream::connect(addr).await.unwrap();
            c.write_all(&chat_request(addr, path, body)).await.unwrap();
            let deadline = Instant::now() + Duration::from_secs(3);
            while opened.load(Ordering::SeqCst) <= before && Instant::now() < deadline {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            drop(c); // the client hangs up while the gateway waits on Jarvis
            let hung_up = Instant::now();
            let deadline = hung_up + Duration::from_secs(3);
            while closed.lock().unwrap().len() <= before && Instant::now() < deadline {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
            let when = closed.lock().unwrap().get(before).copied();
            assert!(
                when.is_some_and(|t| t.duration_since(hung_up) < Duration::from_secs(2)),
                "{}: the upstream call outlived the client (would wait {} s)",
                path,
                30
            );
        }
    }
}
