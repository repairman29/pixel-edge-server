//! Pixel agent v2: gateway, router, reflexive/neocortex (Phase 2).
//! Binds 127.0.0.1:18789 by default. PORT env sets the port. BIND_HOST env (or `--bind <host>`)
//! binds elsewhere on purpose, e.g. `BIND_HOST=0.0.0.0`; a non-loopback bind prints a warning,
//! because /chat is then reachable off-device (Wi-Fi, cellular, Tailscale).
//! REFLEXIVE_URL defaults to http://127.0.0.1:9090 (Jarvis on device).
//!
//! Browser hardening (same contract as server.py): no CORS headers are sent, the Host header
//! must name a loopback address (or the bound host, or GATEWAY_ALLOWED_HOSTS) to block DNS
//! rebinding, and a request carrying an Origin header must be same-origin (or listed in
//! GATEWAY_ALLOWED_ORIGINS). Before this, `CorsLayer::permissive()` let any web page open in a
//! browser on the phone, or on a Mac with `adb forward`, drive /chat and read the replies.
//!
//! Bearer token (same contract as server.py), OFF unless configured: GATEWAY_TOKEN if set, else
//! the contents of GATEWAY_TOKEN_FILE (default ~/.config/pixel-gateway/token), whitespace
//! stripped, read per request so rotating the file needs no restart. When on, every route but
//! `GET /` and `GET /health` needs `Authorization: Bearer <token>` (401 otherwise). It stops
//! other apps on the phone, which can all reach loopback, from using /chat.

use axum::{
    extract::{Request, State},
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
use std::path::PathBuf;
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

fn reflexive_url() -> String {
    std::env::var("REFLEXIVE_URL").unwrap_or_else(|_| "http://127.0.0.1:9090".to_string())
}

fn reflexive_model() -> String {
    std::env::var("REFLEXIVE_MODEL").unwrap_or_else(|_| "gemma-3b".to_string())
}

async fn call_reflexive(user_message: &str) -> Result<String, String> {
    let base = reflexive_url().trim_end_matches('/').to_string();
    let url = format!("{}/v1/chat/completions", base);
    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(60))
        .build()
        .map_err(|e| e.to_string())?;
    let body = ChatCompletionRequest {
        model: reflexive_model(),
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
        let msg = if status.as_u16() == 503 && text.contains("Model not loaded") {
            "Jarvis: model not loaded yet. Open the app, wait for the model to load, then try again."
        } else {
            text.as_str()
        };
        return Err(format!("Jarvis returned {}: {}", status, msg));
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

async fn chat(Json(body): Json<ChatRequest>) -> Json<ChatResponse> {
    let reply = match call_reflexive(&body.message).await {
        Ok(r) => r,
        Err(ref e) => {
            if let Ok(r) = call_hf_fallback(&body.message).await {
                r
            } else {
                format!("[Error: {}]", e)
            }
        }
    };
    Json(ChatResponse { reply })
}

/// Hugging Face Inference API fallback when Jarvis is down (free tier; set HF_TOKEN).
async fn call_hf_fallback(user_message: &str) -> Result<String, String> {
    let token = std::env::var("HF_TOKEN").map_err(|_| "HF_TOKEN not set")?;
    let model = std::env::var("HF_MODEL").unwrap_or_else(|_| "google/gemma-2-2b-it".to_string());
    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(90))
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

/// GET paths that stay open when the bearer token is on (liveness probes).
const PUBLIC_GET_PATHS: [&str; 2] = ["/", "/health"];

/// Where the bearer token comes from. Resolved on every request (file rotation, no restart).
#[derive(Debug, Clone, Default)]
struct TokenSource {
    env_token: Option<String>,
    file: Option<PathBuf>,
}

impl TokenSource {
    /// From GATEWAY_TOKEN / GATEWAY_TOKEN_FILE / HOME, like server.py's gateway_token().
    fn from_env(token: Option<String>, file: Option<String>, home: Option<String>) -> Self {
        let file = file
            .map(|f| f.trim().to_string())
            .filter(|f| !f.is_empty())
            .unwrap_or_else(|| DEFAULT_TOKEN_FILE.to_string());
        let file = match (file.strip_prefix("~/"), home) {
            (Some(rest), Some(h)) if !h.is_empty() => Some(PathBuf::from(h).join(rest)),
            (Some(_), _) => None, // no HOME: no default file
            (None, _) => Some(PathBuf::from(file)),
        };
        TokenSource {
            env_token: token,
            file,
        }
    }

    /// The token, or None when auth is off (nothing set, blank, or an unreadable file).
    fn current(&self) -> Option<String> {
        if let Some(t) = self.env_token.as_deref().map(str::trim) {
            if !t.is_empty() {
                return Some(t.to_string());
            }
        }
        let path = self.file.as_ref()?;
        let text = std::fs::read_to_string(path).ok()?;
        let t = text.trim();
        (!t.is_empty()).then(|| t.to_string())
    }
}

/// Constant-time byte comparison (the length is not secret; the contents are).
fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// True when `authorization` is `Bearer <token>` (scheme case-insensitive, RFC 7235).
fn token_matches(authorization: Option<&str>, token: &str) -> bool {
    if token.is_empty() {
        return false;
    }
    let Some(value) = authorization.map(str::trim) else {
        return false;
    };
    let Some((scheme, supplied)) = value.split_once(' ') else {
        return false;
    };
    let supplied = supplied.trim();
    scheme.eq_ignore_ascii_case("bearer")
        && !supplied.is_empty()
        && ct_eq(supplied.as_bytes(), token.as_bytes())
}

/// Host / Origin allowlists, fixed at startup from the bound address and env, plus the
/// optional bearer token.
#[derive(Debug, Clone)]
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
            token: TokenSource::default(),
        }
    }

    fn with_token(mut self, token: TokenSource) -> Self {
        self.token = token;
        self
    }

    /// None = authorized (or auth off, or a public liveness GET); Some(reason) = 401.
    fn check_auth(
        &self,
        method: &str,
        path: &str,
        authorization: Option<&str>,
    ) -> Option<&'static str> {
        if method.eq_ignore_ascii_case("GET") && PUBLIC_GET_PATHS.contains(&path) {
            return None;
        }
        let token = self.token.current()?;
        if token_matches(authorization, &token) {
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
    // A non-UTF-8 Authorization header is simply wrong, not a crash.
    let auth = h
        .get(header::AUTHORIZATION)
        .map(|v| v.to_str().unwrap_or(""));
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

fn app(guard: Guard) -> Router {
    Router::new()
        .route("/", get(|| async { "pixel-agent-v2 ok" }))
        .route("/health", get(|| async { "ok" }))
        .route("/chat", post(chat))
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
    if !addr.ip().is_loopback() {
        eprintln!(
            "WARNING: binding {}: /chat is reachable off-device (Wi-Fi, cellular, Tailscale). \
             adb forward only needs 127.0.0.1.",
            addr
        );
    }
    let token = TokenSource::from_env(
        std::env::var("GATEWAY_TOKEN").ok(),
        std::env::var("GATEWAY_TOKEN_FILE").ok(),
        std::env::var("HOME").ok(),
    );
    if token.current().is_none() {
        eprintln!("note: no GATEWAY_TOKEN / token file: /chat is open to every app on this device");
    }
    let guard = Guard::new(
        addr,
        csv_env("GATEWAY_ALLOWED_HOSTS"),
        csv_env("GATEWAY_ALLOWED_ORIGINS"),
    )
    .with_token(token);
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

    if let Err(e) = axum::serve(listener, app(guard)).await {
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
        tokio::spawn(async move { axum::serve(listener, app(guard)).await.unwrap() });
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

    // ---------------------------------------------------------------- bearer token

    fn tmp_file(name: &str, contents: Option<&str>) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("pixel-agent-v2-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let p = dir.join(name);
        match contents {
            Some(c) => std::fs::write(&p, c).unwrap(),
            None => {
                let _ = std::fs::remove_file(&p);
            }
        }
        p
    }

    fn file_source(p: &std::path::Path) -> TokenSource {
        TokenSource {
            env_token: None,
            file: Some(p.to_path_buf()),
        }
    }

    #[test]
    fn ct_eq_compares_contents_and_length() {
        assert!(ct_eq(b"abc", b"abc"));
        assert!(ct_eq(b"", b""));
        assert!(!ct_eq(b"abc", b"abd"));
        assert!(!ct_eq(b"abc", b"abcd"));
        assert!(!ct_eq(b"abc", b""));
    }

    #[test]
    fn bearer_scheme_is_case_insensitive() {
        for h in [
            "Bearer s3cret",
            "bearer s3cret",
            "BEARER s3cret",
            "Bearer   s3cret",
            "  Bearer s3cret  ",
        ] {
            assert!(token_matches(Some(h), "s3cret"), "{}", h);
        }
    }

    #[test]
    fn bad_authorization_is_refused() {
        for h in [
            "",
            "Bearer",
            "Bearer ",
            "s3cret",
            "Basic s3cret",
            "Bearers3cret",
            "Bearer s3cre",
            "Bearer s3cret2",
            "Bearer S3CRET",
            "Bearer s3cret extra",
        ] {
            assert!(!token_matches(Some(h), "s3cret"), "{:?}", h);
        }
        assert!(!token_matches(None, "s3cret"));
        assert!(!token_matches(Some("Bearer "), ""));
        assert!(!token_matches(Some("Bearer x"), ""));
    }

    #[test]
    fn token_env_wins_and_blank_env_falls_back_to_file() {
        let f = tmp_file("env-wins", Some("  from-file\n"));
        let src = TokenSource {
            env_token: Some(" from-env ".into()),
            file: Some(f.clone()),
        };
        assert_eq!(src.current().as_deref(), Some("from-env"));
        let src = TokenSource {
            env_token: Some("   ".into()),
            file: Some(f),
        };
        assert_eq!(src.current().as_deref(), Some("from-file"));
    }

    #[test]
    fn missing_or_empty_token_file_keeps_auth_off() {
        assert_eq!(TokenSource::default().current(), None);
        let missing = tmp_file("missing", None);
        assert_eq!(file_source(&missing).current(), None);
        let empty = tmp_file("empty", Some(" \n\t"));
        assert_eq!(file_source(&empty).current(), None);
    }

    #[test]
    fn token_file_rotation_needs_no_restart() {
        let f = tmp_file("rotate", Some("one"));
        let g = loopback_guard().with_token(file_source(&f));
        assert!(g.check_auth("POST", "/chat", Some("Bearer one")).is_none());
        std::fs::write(&f, "two").unwrap();
        assert!(g.check_auth("POST", "/chat", Some("Bearer one")).is_some());
        assert!(g.check_auth("POST", "/chat", Some("Bearer two")).is_none());
        std::fs::remove_file(&f).unwrap();
        assert!(
            g.check_auth("POST", "/chat", None).is_none(),
            "auth off again"
        );
    }

    #[test]
    fn token_source_paths_from_env() {
        let s = TokenSource::from_env(None, None, Some("/home/u".into()));
        assert_eq!(
            s.file,
            Some(PathBuf::from("/home/u/.config/pixel-gateway/token"))
        );
        let s = TokenSource::from_env(None, Some("  ".into()), Some("/home/u".into()));
        assert_eq!(
            s.file,
            Some(PathBuf::from("/home/u/.config/pixel-gateway/token"))
        );
        let s = TokenSource::from_env(None, Some("/etc/tok".into()), None);
        assert_eq!(s.file, Some(PathBuf::from("/etc/tok")));
        let s = TokenSource::from_env(None, Some("~/t".into()), Some("/h".into()));
        assert_eq!(s.file, Some(PathBuf::from("/h/t")));
        let s = TokenSource::from_env(Some("x".into()), None, None);
        assert_eq!(s.file, None);
        assert_eq!(s.current().as_deref(), Some("x"));
    }

    #[test]
    fn auth_off_by_default_and_public_paths_stay_open() {
        let g = loopback_guard();
        assert!(g.check_auth("POST", "/chat", None).is_none());
        let g = loopback_guard().with_token(TokenSource {
            env_token: Some("s3cret".into()),
            file: None,
        });
        assert!(g.check_auth("GET", "/", None).is_none());
        assert!(g.check_auth("GET", "/health", None).is_none());
        assert!(g.check_auth("POST", "/health", None).is_some());
        assert!(g.check_auth("POST", "/chat", None).is_some());
        assert!(g.check_auth("GET", "/chat", None).is_some());
        assert!(g.check_auth("OPTIONS", "/chat", None).is_some());
        assert!(g
            .check_auth("POST", "/chat", Some("bearer s3cret"))
            .is_none());
    }

    #[tokio::test]
    async fn http_bearer_token() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let guard = Guard::new(addr, vec![], vec![]).with_token(TokenSource {
            env_token: Some("s3cret".into()),
            file: None,
        });
        tokio::spawn(async move { axum::serve(listener, app(guard)).await.unwrap() });
        let port = addr.port();
        let req = |extra: &str, method: &str, path: &str| {
            format!(
                "{} {} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n{}Content-Type: text/plain\r\nContent-Length: 2\r\nConnection: close\r\n\r\nhi",
                method, path, port, extra
            )
        };

        let health = raw(addr, req("", "GET", "/health")).await;
        assert!(health.starts_with("http/1.1 200"), "{}", health);

        let none = raw(addr, req("", "POST", "/chat")).await;
        assert!(none.starts_with("http/1.1 401"), "{}", none);
        assert!(none.contains("www-authenticate: bearer"), "{}", none);
        assert!(!none.contains("access-control-allow-origin"), "{}", none);

        let wrong = raw(addr, req("Authorization: Bearer nope\r\n", "POST", "/chat")).await;
        assert!(wrong.starts_with("http/1.1 401"), "{}", wrong);

        // Right token (lower-case scheme): auth passes, and the text/plain body is then a 415
        // from the Json extractor (no model call needed to prove the token was accepted).
        let right = raw(
            addr,
            req("Authorization: bearer s3cret\r\n", "POST", "/chat"),
        )
        .await;
        assert!(right.starts_with("http/1.1 415"), "{}", right);

        // Host / Origin are checked first: a rebinding page learns nothing about auth.
        let rebind = raw(
            addr,
            "POST /chat HTTP/1.1\r\nHost: evil.example\r\nAuthorization: Bearer s3cret\r\nConnection: close\r\n\r\n".to_string(),
        )
        .await;
        assert!(rebind.starts_with("http/1.1 403"), "{}", rebind);
    }
}
