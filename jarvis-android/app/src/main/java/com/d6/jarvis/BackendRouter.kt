package com.d6.jarvis

/**
 * Decides which LLM answers a chat message. Pure so the offline-fallback rules
 * are unit-testable.
 */
object BackendRouter {

    enum class Backend { GATEWAY, LOCAL, NONE }

    /**
     * @param preferGateway user's choice (`!use gateway` / `!use local`), default true
     * @param gatewayUp     latest health / request outcome
     * @param localReady    local MediaPipe model is loaded
     */
    fun choose(preferGateway: Boolean, gatewayUp: Boolean, localReady: Boolean): Backend = when {
        preferGateway && gatewayUp -> Backend.GATEWAY
        localReady -> Backend.LOCAL
        // User asked for local but it isn't loaded: the gateway is still better than nothing.
        gatewayUp -> Backend.GATEWAY
        else -> Backend.NONE
    }

    fun unavailableMessage(preferGateway: Boolean): String =
        if (preferGateway) {
            "Gateway is offline (reconnecting in the background) and no local model is loaded. " +
                "Try again shortly, or send '!use local' to load the on-device model."
        } else {
            "Local model is not loaded and the gateway is offline. Send '!use local' to load it."
        }
}
