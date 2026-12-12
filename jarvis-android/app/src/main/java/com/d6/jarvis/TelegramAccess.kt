package com.d6.jarvis

/**
 * Who may do what over Telegram.
 *
 * A Telegram bot is reachable by anyone who finds its username, so the
 * device-control commands (`!shell`, `!exec`, `!write`, ...) must never be
 * open to strangers. Mirrors the policy of `pixel-agent/agent.py`:
 *
 *  - Allowlist set   : only listed user ids are served at all; others are ignored.
 *  - Allowlist empty : the bot still chats, but privileged commands are refused
 *                      (fails closed) and gateway chat runs without tools.
 *
 * Configure with `jarvis.telegramAllowedUsers=12345,67890` in local.properties.
 */
class TelegramAccess(val allowedUserIds: Set<Long>) {

    val isConfigured: Boolean get() = allowedUserIds.isNotEmpty()

    /** Whether to answer this sender at all. */
    fun mayChat(userId: Long?): Boolean =
        !isConfigured || (userId != null && userId in allowedUserIds)

    /** Whether this sender may run commands that touch the device. */
    fun mayControlDevice(userId: Long?): Boolean =
        isConfigured && userId != null && userId in allowedUserIds

    companion object {
        /** Commands that execute code, touch files, or change backend state. */
        val PRIVILEGED_PREFIXES = listOf(
            "!shell", "!exec", "!python", "!write", "!read", "!ls", "!find",
            "!ping", "!system", "!use"
        )

        fun isPrivileged(text: String): Boolean {
            val cmd = text.trimStart().substringBefore(' ').substringBefore('\n').lowercase()
            return PRIVILEGED_PREFIXES.any { cmd == it }
        }

        /** Parses "123, 456" (commas and/or whitespace). Invalid entries are dropped. */
        fun parse(raw: String?): TelegramAccess {
            val ids = raw.orEmpty()
                .split(',', ' ', '\n', '\t')
                .mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toLongOrNull() }
                .toSet()
            return TelegramAccess(ids)
        }
    }
}
