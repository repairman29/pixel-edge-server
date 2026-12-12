#!/usr/bin/env python3
"""
Minimal Pixel agent: Telegram + Jarvis HTTP API (9090) + shell tool.
Run in Termux. Set TELEGRAM_TOKEN and optionally JARVIS_URL (default 127.0.0.1:9090).
Only one process should use the bot token (disable Telegram in Jarvis app if this runs).

Access control
  TELEGRAM_ALLOWED_USERS: comma-separated numeric Telegram user IDs (get yours from
  @userinfobot). When set, the bot answers only those users and ignores everyone else.
  `!shell` runs ONLY for users on this list. With the list unset or empty, `!shell` is
  disabled for everyone: a Telegram bot is reachable by anyone who finds its username, so an
  open `!shell` is remote code execution on the phone.
"""
import asyncio
import logging
import os
import subprocess
from typing import Optional

import requests
from telegram import Update
from telegram.ext import Application, ContextTypes, CommandHandler, MessageHandler, filters

logging.basicConfig(
    format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    level=logging.INFO,
)
log = logging.getLogger("pixel_agent")

JARVIS_URL = os.environ.get("JARVIS_URL", "http://127.0.0.1:9090")
TELEGRAM_TOKEN = os.environ.get("TELEGRAM_TOKEN", "").strip()
MAX_SHELL_OUTPUT = 2000
# Telegram rejects messages over 4096 characters.
MAX_REPLY = 4000


def parse_allowed_users(raw: Optional[str]) -> frozenset:
    """Parse TELEGRAM_ALLOWED_USERS. Non-numeric entries are dropped with a warning."""
    ids = set()
    for part in (raw or "").split(","):
        part = part.strip()
        if not part:
            continue
        try:
            ids.add(int(part))
        except ValueError:
            log.warning("TELEGRAM_ALLOWED_USERS: ignoring non-numeric entry %r", part)
    return frozenset(ids)


ALLOWED_USERS = parse_allowed_users(os.environ.get("TELEGRAM_ALLOWED_USERS"))


def is_allowed(user_id: Optional[int]) -> bool:
    """May this user talk to the bot at all? Open when no allowlist is configured."""
    if not ALLOWED_USERS:
        return True
    return user_id is not None and user_id in ALLOWED_USERS


def shell_allowed(user_id: Optional[int]) -> bool:
    """May this user run !shell? Only explicitly listed users; never when the list is empty."""
    return user_id is not None and user_id in ALLOWED_USERS


def jarvis_chat(user_message: str, system: Optional[str] = None) -> str:
    """Call Jarvis HTTP API (OpenAI-compatible). Never raises; errors come back as text."""
    url = f"{JARVIS_URL.rstrip('/')}/v1/chat/completions"
    messages = []
    if system:
        messages.append({"role": "system", "content": system})
    messages.append({"role": "user", "content": user_message})
    try:
        r = requests.post(
            url,
            json={
                "model": "gemma-3b",
                "messages": messages,
                "max_tokens": 1024,
            },
            timeout=60,
        )
        r.raise_for_status()
        data = r.json()
    except requests.exceptions.RequestException as e:
        return f"[Jarvis error: {e}]"
    except ValueError as e:
        return f"[Jarvis error: invalid JSON: {e}]"
    try:
        content = data["choices"][0]["message"]["content"]
    except (KeyError, IndexError, TypeError):
        return "[No response]"
    if not isinstance(content, str):
        return "[No response]"
    return content.strip() or "[No response]"


def run_shell(cmd: str) -> str:
    """Run a shell command, return truncated output."""
    try:
        out = subprocess.run(
            ["sh", "-c", cmd],
            capture_output=True,
            text=True,
            timeout=30,
            cwd=os.environ.get("HOME", "/data/data/com.termux/files/home"),
        )
        text = (out.stdout or "").strip() or (out.stderr or "").strip()
        return (text[:MAX_SHELL_OUTPUT] + "..." if len(text) > MAX_SHELL_OUTPUT else text) or "(no output)"
    except subprocess.TimeoutExpired:
        return "(timeout)"
    except Exception as e:
        return f"(error: {e})"


def _clip(text: str) -> str:
    return text if len(text) <= MAX_REPLY else text[:MAX_REPLY] + "..."


def _user_id(update: Update) -> Optional[int]:
    user = update.effective_user
    return user.id if user else None


async def cmd_start(update: Update, context: ContextTypes.DEFAULT_TYPE) -> None:
    msg = update.effective_message
    if msg is None or not is_allowed(_user_id(update)):
        return
    await msg.reply_text(
        "Pixel agent here. Send a message for a reply from Jarvis (on-device LLM). "
        "Use !shell <cmd> to run a command (allowlisted users only)."
    )


async def cmd_status(update: Update, context: ContextTypes.DEFAULT_TYPE) -> None:
    msg = update.effective_message
    if msg is None or not is_allowed(_user_id(update)):
        return

    def probe() -> str:
        try:
            r = requests.get(f"{JARVIS_URL.rstrip('/')}/health", timeout=5)
            data = r.json() if r.ok else {}
            ready = isinstance(data, dict) and data.get("ready", False)
            return f"Jarvis: {'ready' if ready else 'not ready'} | URL: {JARVIS_URL}"
        except Exception as e:
            return f"Jarvis: unreachable: {e}"

    await msg.reply_text(await asyncio.to_thread(probe))


async def handle_message(update: Update, context: ContextTypes.DEFAULT_TYPE) -> None:
    # effective_message, not update.message: edited messages also reach this handler and
    # carry update.message = None.
    msg = update.effective_message
    if msg is None:
        return
    text = (msg.text or "").strip()
    if not text:
        return
    user_id = _user_id(update)
    if not is_allowed(user_id):
        log.warning("ignoring message from non-allowlisted user %s", user_id)
        return

    # !shell <command>
    if text.lower().startswith("!shell"):
        if not shell_allowed(user_id):
            log.warning("refused !shell from user %s", user_id)
            await msg.reply_text(
                "!shell is disabled: set TELEGRAM_ALLOWED_USERS to your numeric Telegram user ID."
            )
            return
        cmd = text[6:].strip()
        if not cmd:
            await msg.reply_text("Usage: !shell <command>")
            return
        log.info("!shell from user %s: %r", user_id, cmd)
        result = await asyncio.to_thread(run_shell, cmd)
        # Plain text: Markdown parsing fails on output that contains backticks or underscores,
        # and the reply would be lost.
        await msg.reply_text(_clip(result))
        return

    # Normal message -> Jarvis. Run the blocking HTTP call off the event loop.
    await msg.chat.send_action("typing")
    reply = await asyncio.to_thread(jarvis_chat, text)
    await msg.reply_text(_clip(reply))


def main() -> None:
    if not TELEGRAM_TOKEN:
        log.error("Set TELEGRAM_TOKEN in the environment")
        raise SystemExit(1)
    if ALLOWED_USERS:
        log.info("Allowlisted Telegram users: %s", sorted(ALLOWED_USERS))
    else:
        log.warning("TELEGRAM_ALLOWED_USERS is not set: anyone can chat with this bot and "
                    "!shell is disabled. Set it to your numeric Telegram user ID.")
    app = Application.builder().token(TELEGRAM_TOKEN).build()
    app.add_handler(CommandHandler("start", cmd_start))
    app.add_handler(CommandHandler("status", cmd_status))
    app.add_handler(MessageHandler(filters.TEXT & ~filters.COMMAND, handle_message))
    log.info("Pixel agent running; Jarvis URL=%s", JARVIS_URL)
    app.run_polling(allowed_updates=Update.ALL_TYPES)


if __name__ == "__main__":
    main()
