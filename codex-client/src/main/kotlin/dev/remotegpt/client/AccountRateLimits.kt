package dev.remotegpt.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

data class RateLimitWindow(val usedPercent: Int, val durationMinutes: Long?, val resetsAt: Long?)

data class AccountRateLimits(val primary: RateLimitWindow?, val secondary: RateLimitWindow?)

internal fun parseAccountRateLimits(response: JsonObject): AccountRateLimits? {
    val snapshot = response.obj("rateLimitsByLimitId")["codex"] as? JsonObject
        ?: response.obj("rateLimits").takeIf { it.string("limitId") in listOf(null, "codex") }
        ?: return null
    val primary = parseWindow(snapshot.obj("primary"))
    val secondary = parseWindow(snapshot.obj("secondary"))
    return if (primary == null && secondary == null) null else AccountRateLimits(primary, secondary)
}

private fun parseWindow(window: JsonObject): RateLimitWindow? {
    val used = (window["usedPercent"] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 } ?: return null
    val duration = (window["windowDurationMins"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
    val resetsAt = (window["resetsAt"] as? JsonPrimitive)?.longOrNull?.takeIf { it in 1..Long.MAX_VALUE / 1000 }
    return RateLimitWindow(used, duration, resetsAt)
}
