package dev.remotegpt.client

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** Refresh the latest turn, including newly flushed items even if its status did not change.
 * A different turn or missing baseline needs the usual page so we can reconcile earlier messages. */
suspend fun CodexApi.savedHistory(
    thread: String, current: Conversation, append: Boolean, polling: Boolean,
): JsonObject {
    val last = current.items.lastOrNull()?.turnId
    val cursor = if (append) current.nextCursor else null
    val peek = polling && !append && current.baselineLoaded && !current.historyTruncated && last != null
    if (peek) {
        val one = history(thread, limit = 1)
        val latest = one.array("data").singleOrNull() as? JsonObject
        val hasOlder = current.items.firstOrNull()?.turnId != last || current.nextCursor != null
        if (latest != null && latest.string("id") == last && latest.array("items").isNotEmpty() &&
            (!hasOlder || one.string("nextCursor") != null)) return one
    }
    val page = history(thread, cursor)
    // A missing body is not an authoritative deletion of the cached conversation.
    val turns = page["data"] as? JsonArray ?: error("Missing saved turns")
    check(append || current.items.isEmpty() || turns.any { it is JsonObject && it.array("items").isNotEmpty() }) {
        "No saved messages available yet"
    }
    check(turns.all { it is JsonObject && !it.string("id").isNullOrBlank() && it["items"] is JsonArray }) {
        "Incomplete saved turns"
    }
    return page
}
