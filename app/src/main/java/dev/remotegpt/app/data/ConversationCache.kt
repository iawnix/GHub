package dev.remotegpt.app.data

import dev.remotegpt.client.Conversation
import dev.remotegpt.client.wireJson
import kotlinx.serialization.encodeToString

private const val MAX_CACHED_EDITS = 8
private const val MAX_CACHED_TAIL_CHARS = 8_192
private const val CHUNK_PREFIX = "remote-gpt-cache-v3\n"
private const val OLD_CHUNK_PREFIX = "remote-gpt-cache-v2\n"

/** Split serialized data, not Markdown. Cutting the start of a reply can remove
 * fences/table headers and makes the cached answer render differently after reopening. */
internal fun encodeConversationCache(conversation: Conversation): List<String> {
    val compact = compactConversation(conversation)
    return splitCacheText(wireJson.encodeToString(compact)).map { CHUNK_PREFIX + it }
}

private fun String.cacheTail(): String {
    if (length <= MAX_CACHED_TAIL_CHARS) return this
    var start = length - MAX_CACHED_TAIL_CHARS
    // Stay within the UTF-16 budget without leaving half a character for SQLite's UTF-8 encoder.
    if (this[start].isLowSurrogate() && this[start - 1].isHighSurrogate()) start++
    return substring(start)
}

internal fun compactConversation(conversation: Conversation): Conversation {
    require(conversation.baselineLoaded) { "Cannot persist a conversation without its body baseline" }
    val truncated = conversation.historyTruncated || conversation.items.size > 64
    return conversation.copy(items = conversation.items.takeLast(64).map { item ->
        val text = if (item.kind in setOf("agentMessage", "userMessage", "plan")) item.text else item.text.cacheTail()
        item.copy(
            text = text,
            imagePaths = item.imagePaths.take(8),
            fileEditsTruncated = item.fileEditsTruncated || item.fileEdits.size > MAX_CACHED_EDITS,
            fileEdits = item.fileEdits.take(MAX_CACHED_EDITS).map { edit ->
                val diff = edit.diff.cacheTail()
                edit.copy(diff = diff, truncated = edit.truncated || diff.length < edit.diff.length)
            },
            commandExecution = item.commandExecution?.let {
                it.copy(outputTruncated = it.outputTruncated || text.length < item.text.length)
            },
        )
    }, historyTruncated = truncated, nextCursor = conversation.nextCursor.takeUnless { truncated })
}

internal fun splitCacheText(json: String): List<String> {
    return buildList {
        var start = 0
        while (start < json.length) {
            var end = minOf(start + 32_768, json.length)
            // SQLite stores UTF-8: never split a UTF-16 surrogate pair between rows.
            if (end < json.length && json[end - 1].isHighSurrogate()) end--
            add(json.substring(start, end))
            start = end
        }
    }
}

internal fun decodeConversationCache(chunks: List<String>): Conversation? {
    if (chunks.isEmpty()) return null
    return runCatching {
        if (chunks.first().startsWith(CHUNK_PREFIX) || chunks.first().startsWith(OLD_CHUNK_PREFIX)) {
            val prefix = if (chunks.first().startsWith(CHUNK_PREFIX)) CHUNK_PREFIX else OLD_CHUNK_PREFIX
            require(chunks.all { it.startsWith(prefix) })
            val restored = wireJson.decodeFromString<Conversation>(chunks.joinToString("") { it.removePrefix(prefix) })
            // Old versions did not record whether the 64-item window was truncated.
            if (prefix == OLD_CHUNK_PREFIX || restored.historyTruncated) restored.copy(historyTruncated = true, nextCursor = null) else restored
        } else {
            // Existing installed versions stored one complete Conversation per row.
            chunks.map { wireJson.decodeFromString<Conversation>(it) }.reduce { first, next ->
                first.copy(items = first.items + next.items, activeTurn = next.activeTurn,
                    nextCursor = next.nextCursor, status = next.status)
            }.copy(historyTruncated = true, nextCursor = null)
        }
    }.getOrNull()
}
