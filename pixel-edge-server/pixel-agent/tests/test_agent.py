"""Tests for pixel-agent/agent.py. No Telegram or Jarvis traffic: requests and run_shell are
mocked, and Update objects are built locally.

Regression coverage:
  - `!shell` used to run for ANY Telegram user (no allowlist): remote code execution.
  - Editing a message crashed handle_message (update.message is None for edited messages).
  - jarvis_chat raised IndexError on `"choices": []` instead of returning text.
  - Shell output with backticks was sent with parse_mode=Markdown, which Telegram rejects.
"""

import asyncio
import datetime
import importlib.util
from pathlib import Path

import pytest
import requests
from telegram import Chat, Message, Update, User

AGENT_PATH = Path(__file__).resolve().parent.parent / "agent.py"
OWNER, STRANGER = 1111, 2222


def load_agent(monkeypatch, allowed):
    if allowed is None:
        monkeypatch.delenv("TELEGRAM_ALLOWED_USERS", raising=False)
    else:
        monkeypatch.setenv("TELEGRAM_ALLOWED_USERS", allowed)
    spec = importlib.util.spec_from_file_location("pixel_agent_under_test", AGENT_PATH)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class Recorder:
    def __init__(self):
        self.replies = []
        self.shell = []

    def install(self, monkeypatch, mod):
        async def reply_text(msg_self, text, **kwargs):
            self.replies.append((text, kwargs))

        async def send_action(chat_self, *a, **k):
            return True

        monkeypatch.setattr(Message, "reply_text", reply_text)
        monkeypatch.setattr(Chat, "send_action", send_action)

        def fake_shell(cmd):
            self.shell.append(cmd)
            return "`out_put` *x*"

        monkeypatch.setattr(mod, "run_shell", fake_shell)
        monkeypatch.setattr(mod, "jarvis_chat", lambda text, system=None: f"jarvis:{text}")


def make_update(text, user_id, edited=False):
    now = datetime.datetime.now(datetime.timezone.utc)
    msg = Message(
        message_id=1,
        date=now,
        chat=Chat(id=user_id, type="private"),
        from_user=User(id=user_id, first_name="t", is_bot=False),
        text=text,
        edit_date=now if edited else None,
    )
    return Update(update_id=1, edited_message=msg) if edited else Update(update_id=1, message=msg)


def run(coro):
    return asyncio.run(coro)


# -- allowlist parsing ------------------------------------------------------------------

def test_parse_allowed_users(monkeypatch):
    mod = load_agent(monkeypatch, None)
    assert mod.parse_allowed_users(" 1, 22 ,,abc, 333") == frozenset({1, 22, 333})
    assert mod.parse_allowed_users("") == frozenset()
    assert mod.parse_allowed_users(None) == frozenset()


# -- !shell authorization (the RCE) -----------------------------------------------------

def test_shell_disabled_for_everyone_without_allowlist(monkeypatch):
    mod = load_agent(monkeypatch, None)
    rec = Recorder()
    rec.install(monkeypatch, mod)
    run(mod.handle_message(make_update("!shell id", STRANGER), None))
    assert rec.shell == []
    assert "disabled" in rec.replies[0][0]


def test_shell_refused_for_non_allowlisted_user(monkeypatch):
    mod = load_agent(monkeypatch, str(OWNER))
    rec = Recorder()
    rec.install(monkeypatch, mod)
    run(mod.handle_message(make_update("!shell rm -rf ~", STRANGER), None))
    assert rec.shell == []
    # A stranger is ignored entirely once an allowlist exists.
    assert rec.replies == []


def test_shell_runs_for_allowlisted_user_and_replies_plain_text(monkeypatch):
    mod = load_agent(monkeypatch, f"{OWNER},3333")
    rec = Recorder()
    rec.install(monkeypatch, mod)
    run(mod.handle_message(make_update("!shell ls ~", OWNER), None))
    assert rec.shell == ["ls ~"]
    text, kwargs = rec.replies[0]
    assert text == "`out_put` *x*"
    assert "parse_mode" not in kwargs


def test_shell_case_insensitive_prefix_still_gated(monkeypatch):
    mod = load_agent(monkeypatch, None)
    rec = Recorder()
    rec.install(monkeypatch, mod)
    for t in ("!SHELL id", "!Shell id", "!shell"):
        run(mod.handle_message(make_update(t, STRANGER), None))
    assert rec.shell == []


def test_shell_empty_command_usage(monkeypatch):
    mod = load_agent(monkeypatch, str(OWNER))
    rec = Recorder()
    rec.install(monkeypatch, mod)
    run(mod.handle_message(make_update("!shell   ", OWNER), None))
    assert rec.shell == []
    assert rec.replies[0][0].startswith("Usage")


# -- chat ---------------------------------------------------------------------------------

def test_chat_open_without_allowlist(monkeypatch):
    mod = load_agent(monkeypatch, None)
    rec = Recorder()
    rec.install(monkeypatch, mod)
    run(mod.handle_message(make_update("hello", STRANGER), None))
    assert rec.replies[0][0] == "jarvis:hello"


def test_chat_ignored_for_stranger_with_allowlist(monkeypatch):
    mod = load_agent(monkeypatch, str(OWNER))
    rec = Recorder()
    rec.install(monkeypatch, mod)
    run(mod.handle_message(make_update("hello", STRANGER), None))
    run(mod.cmd_start(make_update("/start", STRANGER), None))
    run(mod.cmd_status(make_update("/status", STRANGER), None))
    assert rec.replies == []


def test_edited_message_does_not_crash(monkeypatch):
    mod = load_agent(monkeypatch, None)
    rec = Recorder()
    rec.install(monkeypatch, mod)
    run(mod.handle_message(make_update("edited text", STRANGER, edited=True), None))
    assert rec.replies[0][0] == "jarvis:edited text"


def test_long_reply_is_clipped(monkeypatch):
    mod = load_agent(monkeypatch, None)
    rec = Recorder()
    rec.install(monkeypatch, mod)
    monkeypatch.setattr(mod, "jarvis_chat", lambda text, system=None: "x" * 10000)
    run(mod.handle_message(make_update("hi", STRANGER), None))
    assert len(rec.replies[0][0]) <= 4096


# -- jarvis_chat parsing ----------------------------------------------------------------

class FakeResp:
    def __init__(self, payload, status=200):
        self.payload = payload
        self.status_code = status

    def raise_for_status(self):
        if self.status_code >= 400:
            raise requests.exceptions.HTTPError(f"{self.status_code}")

    def json(self):
        if isinstance(self.payload, Exception):
            raise self.payload
        return self.payload


@pytest.mark.parametrize("payload,expected", [
    ({"choices": [{"message": {"content": " hi "}}]}, "hi"),
    ({"choices": []}, "[No response]"),
    ({}, "[No response]"),
    ({"choices": [{"message": None}]}, "[No response]"),
    ({"choices": [{"message": {"content": None}}]}, "[No response]"),
    ([1, 2], "[No response]"),
])
def test_jarvis_chat_parsing(monkeypatch, payload, expected):
    mod = load_agent(monkeypatch, None)
    monkeypatch.setattr(mod.requests, "post", lambda *a, **k: FakeResp(payload))
    assert mod.jarvis_chat("q") == expected


def test_jarvis_chat_errors_are_text(monkeypatch):
    mod = load_agent(monkeypatch, None)

    def boom(*a, **k):
        raise requests.exceptions.ConnectionError("refused")

    monkeypatch.setattr(mod.requests, "post", boom)
    assert mod.jarvis_chat("q").startswith("[Jarvis error")
    monkeypatch.setattr(mod.requests, "post", lambda *a, **k: FakeResp({}, status=503))
    assert mod.jarvis_chat("q").startswith("[Jarvis error")
    monkeypatch.setattr(mod.requests, "post", lambda *a, **k: FakeResp(ValueError("bad json")))
    assert mod.jarvis_chat("q").startswith("[Jarvis error")
