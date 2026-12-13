//! The real binary refuses a non-loopback bind without a bearer token, before it listens.

use std::process::{Command, Output};

fn run(bind: &str, token: Option<&str>) -> Output {
    let dir =
        std::env::temp_dir().join(format!("pixel-agent-bind-{}-{}", std::process::id(), bind));
    std::fs::create_dir_all(&dir).unwrap();
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_pixel-agent-v2"));
    cmd.env_clear()
        .env("HOME", &dir)
        .env("BIND_HOST", bind)
        .env("PORT", "0")
        .env("GATEWAY_TOKEN_FILE", dir.join("no-token"));
    if let Some(t) = token {
        cmd.env("GATEWAY_TOKEN", t);
    }
    let out = cmd.output().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
    out
}

#[test]
fn wide_bind_without_a_token_exits_2_before_listening() {
    for bind in ["0.0.0.0", "::"] {
        let out = run(bind, None);
        let err = String::from_utf8_lossy(&out.stderr);
        assert_eq!(out.status.code(), Some(2), "{}", err);
        assert!(err.contains("refusing to bind"), "{}", err);
        assert!(!String::from_utf8_lossy(&out.stdout).contains("listening"));
    }
}

#[test]
fn unparsable_bind_host_exits_2_instead_of_binding_wider() {
    let out = run("not-an-ip", Some("t"));
    assert_eq!(out.status.code(), Some(2));
    assert!(String::from_utf8_lossy(&out.stderr).contains("invalid bind host"));
}
