package com.d6.jarvis

import org.json.JSONObject

/**
 * Body of `GET /health` and `GET /status` on the app's HTTP API.
 *
 * `ok` means "the HTTP API is up". `ready` means "the local model can answer".
 * `degraded` is true when no backend can answer chat right now, which is the
 * thing a supervisor script actually wants to alert on.
 */
object HealthReport {
    /**
     * @param localBlocked the thermal/battery guard currently forbids local inference, so a
     *        loaded model can't answer either (see PowerGuard).
     */
    fun build(
        localReady: Boolean,
        localError: String?,
        diagnostics: JSONObject?,
        localBlocked: Boolean = false
    ): JSONObject {
        val body = JSONObject()
        body.put("ok", true)
        body.put("ready", localReady)
        body.put("error", localError ?: JSONObject.NULL)
        if (diagnostics != null) {
            val keys = diagnostics.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (!body.has(k)) body.put(k, diagnostics.get(k))
            }
        }
        val gatewayUp = diagnostics?.optJSONObject("gateway")?.optBoolean("available", false) ?: false
        body.put("local_available", localReady && !localBlocked)
        body.put("degraded", !(localReady && !localBlocked) && !gatewayUp)
        return body
    }
}
