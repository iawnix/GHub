package dev.remotegpt.app

import dev.remotegpt.app.data.*
import dev.remotegpt.app.ui.TaskStatus
import dev.remotegpt.app.ui.itemTaskStatus
import dev.remotegpt.client.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ConversationCacheTest {
    @Test fun shortenedFileListsRemainMarkedAfterBothCacheFormatsAndRepeatedSaves() {
        val edits = List(9) { FileEdit("file$it", "+line") }
        val item = TimelineItem("change", "turn", "fileChange", "", fileEdits = edits)
        val original = Conversation("t", listOf(item, item.copy(id = "exact", fileEdits = edits.take(8))))
        val cached = decodeConversationCache(encodeConversationCache(original))!!
        assertEquals(edits.take(8), cached.items.first().fileEdits)
        assertTrue(cached.items.first().fileEditsTruncated)
        assertFalse(cached.items.last().fileEditsTruncated)
        assertEquals(cached, planConversationCache(null, original).snapshot)
        assertEquals(cached, decodeConversationCache(encodeConversationCache(cached)))
    }

    @Test fun truncatedCacheRebuildsPaginationAndCanReachEveryEarlierTurn() {
        fun items(start: Int, end: Int) = (start..end).map { TimelineItem("i$it", "t$it", "agentMessage", "body$it", true) }
        val original = Conversation("thread", items(1, 100), nextCursor = "before-t1")
        val cached = decodeConversationCache(encodeConversationCache(original))!!
        assertEquals("t37", cached.items.first().turnId)
        assertTrue(cached.historyTruncated)
        assertNull(cached.nextCursor)
        val latest = Conversation("thread", items(81, 100), nextCursor = "before-t81")
        var restored = Timeline.refresh(cached, cached, latest)
        assertFalse(restored.historyTruncated)
        assertEquals("before-t81", restored.nextCursor)
        assertEquals(latest.items, restored.items)
        for (start in listOf(61, 41, 21, 1, 0)) {
            val end = if (start == 0) 0 else start + 19
            restored = Timeline.older(restored, Conversation("thread", items(start, end), nextCursor = if (start == 0) null else "before-t$start"))
        }
        assertEquals(items(0, 100), restored.items)
        assertNull(restored.nextCursor)
    }

    @Test fun oldChunkedCacheCannotReuseCursorEvenWhenOriginalTruncationWasNotRecorded() {
        val original = Conversation("thread", listOf(TimelineItem("i", "t", "agentMessage", "old", true)), nextCursor = "unsafe")
        val old = listOf("remote-gpt-cache-v2\n" + wireJson.encodeToString(original))
        val restored = decodeConversationCache(old)!!
        assertEquals(original.items, restored.items)
        assertTrue(restored.historyTruncated)
        assertNull(restored.nextCursor)
        val savedAgain = decodeConversationCache(encodeConversationCache(restored))!!
        assertTrue(savedAgain.historyTruncated)
        assertNull(savedAgain.nextCursor)
    }

    @Test fun completeWindowKeepsItsCursorAndTruncatedWindowCannotBePagedDirectly() {
        val original = Conversation("thread", listOf(TimelineItem("i", "t", "agentMessage", "body", true)), nextCursor = "valid")
        assertEquals(original, decodeConversationCache(encodeConversationCache(original)))
        try {
            Timeline.older(original.copy(historyTruncated = true), original)
            fail("A truncated window must fetch a new first page before loading older pages")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun commandCacheKeepsExactCommandAndMarksShortenedOutput() {
        val command = "printf '%s' \"\$HOME\"\n\t" + "中文".repeat(5_000)
        val output = "line\n".repeat(5_000)
        val item = TimelineItem("cmd", "turn", "commandExecution", output, true,
            commandExecution = CommandExecutionDetails(command, "/tmp/a b", 0, 123))
        val cached = decodeConversationCache(encodeConversationCache(Conversation("t", listOf(item))))!!.items.single()
        assertEquals(command, cached.commandExecution?.command)
        assertEquals(output.takeLast(8192), cached.text)
        assertTrue(cached.commandExecution!!.outputTruncated)
        assertEquals(0, cached.commandExecution?.exitCode)
    }

    @Test fun cachedCommandAndPatchTailsNeverStartWithHalfAnEmoji() {
        val tail = "x".repeat(8_191)
        val output = "😀" + tail
        val command = TimelineItem("cmd", "turn", "commandExecution", output, true,
            commandExecution = CommandExecutionDetails("run"))
        val change = TimelineItem("file", "turn", "fileChange", output, true,
            fileEdits = listOf(FileEdit("a", output, "add")))
        val original = Conversation("thread", listOf(command, change))
        val cached = planConversationCache(null, original).snapshot
        assertEquals(tail, cached.items.first().text)
        assertTrue(cached.items.first().commandExecution!!.outputTruncated)
        assertEquals(tail, cached.items.last().text)
        val edit = cached.items.last().fileEdits.single()
        assertEquals(tail, edit.diff)
        assertTrue(edit.truncated)
        assertNull(edit.lineCounts)
        val rows = encodeConversationCache(original).map { it.toByteArray().toString(Charsets.UTF_8) }
        assertEquals(cached, decodeConversationCache(rows))
        assertEquals(cached, compactConversation(cached))
    }

    @Test fun intactEmojiAtTheCacheBoundaryIsRetainedWithAccurateFlags() {
        val exact = "😀" + "x".repeat(8_190)
        val command = TimelineItem("cmd", "turn", "commandExecution", exact, true,
            commandExecution = CommandExecutionDetails("run"))
        val change = TimelineItem("file", "turn", "fileChange", "", true,
            fileEdits = listOf(FileEdit("a", exact, "add")))
        val original = Conversation("thread", listOf(command, change))
        assertEquals(original, compactConversation(original))
        val longer = change.copy(fileEdits = listOf(FileEdit("a", "x" + exact, "add")))
        val cached = compactConversation(original.copy(items = listOf(command.copy(text = "x" + exact), longer)))
        assertEquals(exact, cached.items.first().text)
        assertTrue(cached.items.first().commandExecution!!.outputTruncated)
        assertEquals(exact, cached.items.last().fileEdits.single().diff)
        assertNull(cached.items.last().fileEdits.single().lineCounts)
    }

    @Test fun incompletePatchesCannotReportEvenRecognizableLinesAsFullCounts() {
        val diff = "x".repeat(8_193) + "\n@@ -1 +1 @@\n-old\n+new\n"
        val edits = listOf("add", "delete", "update").map { FileEdit(it, diff, it) }
        val item = TimelineItem("file", "turn", "fileChange", "", true, fileEdits = edits)
        val cached = decodeConversationCache(encodeConversationCache(Conversation("thread", listOf(item))))!!
        val files = cached.items.single()
        assertFalse(files.fileEditsTruncated)
        assertEquals(3, files.fileEdits.size)
        for (edit in files.fileEdits) {
            assertEquals(diff.takeLast(8_192), edit.diff)
            assertTrue(edit.truncated)
            assertNull(edit.lineCounts)
        }
        assertEquals(cached, planConversationCache(null, cached).snapshot)
    }

    @Test fun longMarkdownSurvivesDiskChunksWithFencesAndUnicodeIntact() {
        val text = "# Long reply\n\n```text\n" + "中文 😀 `code`\n".repeat(20_000) + "```\n\n[link][ref]\n\n[ref]: https://example.com"
        val original = Conversation("thread", listOf(TimelineItem("reply", "turn", "agentMessage", text, true)))
        val rows = encodeConversationCache(original)
        assertTrue(rows.size > 2)
        // Exercise the UTF-8 round-trip performed by SQLite, not only Kotlin strings.
        val stored = rows.map { it.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) }
        assertEquals(original, decodeConversationCache(stored))
        assertTrue(rows.all { it.toByteArray(Charsets.UTF_8).size < 131_072 })
        assertNull(decodeConversationCache(rows.dropLast(1)))
    }

    @Test fun dynamicToolMetadataAndLongStructuredResultsSurviveCacheRoundTrip() {
        val output = "中文😀\n".repeat(5000)
        val item = Timeline.parseItem(buildJsonObject {
            put("id", "tool"); put("type", "dynamicToolCall"); put("tool", "search")
            put("status", "completed"); put("success", false)
            putJsonObject("arguments") { put("query", "test") }
            putJsonArray("contentItems") { add(buildJsonObject { put("type", "inputText"); put("text", output) }) }
        }, "turn", true)
        val original = Conversation("thread", listOf(item))
        assertEquals(original, decodeConversationCache(encodeConversationCache(original)))
        assertEquals(original, planConversationCache(null, original).snapshot)
        assertEquals(TaskStatus.FAILED, itemTaskStatus(item))
    }

    @Test fun existingInstalledCachesStillLoad() {
        val one = Conversation("t", listOf(TimelineItem("one", "turn", "userMessage", "Hello", true)))
        val two = Conversation("t", listOf(TimelineItem("two", "turn", "agentMessage", "**Answer**", true)))
        assertEquals(one.items + two.items, decodeConversationCache(listOf(wireJson.encodeToString(one), wireJson.encodeToString(two)))?.items)
    }

    @Test fun longPlanItemsKeepTheirOpeningHeadingsAndCodeFencesInCache() {
        val planText = "# Implementation Plan\n\n```kotlin\nfun entry() = Unit\n```\n\n" + "- Step detail line\n".repeat(1_000)
        assertTrue(planText.length > 8_192)
        val original = Conversation("thread", listOf(TimelineItem("plan-1", "turn", "plan", planText, true)))
        val decoded = decodeConversationCache(encodeConversationCache(original))!!
        assertEquals(planText, decoded.items.single().text)
        assertEquals(planText, planConversationCache(null, original).snapshot.items.single().text)
    }
}
