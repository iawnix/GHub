package dev.remotegpt.app.ui

import dev.remotegpt.client.TimelineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationRowsTest {
    @Test fun imageViewsJoinToolsButAttachmentsAndQuestionsStayVisible() {
        val user = TimelineItem("u", "t", "userMessage", "inspect", imagePaths = listOf("/a.png"))
        val images = List(23) { TimelineItem("i$it", "t", "imageView", "", imagePaths = listOf("/$it.png")) }
        val job = TimelineItem("cmd", "t", "commandExecution", "failed", failed = true)
        val question = TimelineItem("q", "t", "agentMessage", "", questions = listOf(dev.remotegpt.client.AsyncUserQuestion("?", listOf("ok"))))
        val answer = TimelineItem("a", "t", "agentMessage", "Done", true, imagePaths = listOf("/result.png"))
        fun rows(items: List<TimelineItem>) = buildConversationRows(items.groupBy { it.turnId }.entries.toList(),
            emptyMap(), "t", null, "inProgress")
        val first = rows(listOf(user) + images)
        assertEquals(listOf("user:1:tu", "execution:t"), first.map { it.key })
        val result = rows(listOf(user) + images + listOf(job, question, answer))
        val execution = result.filterIsInstance<ConversationRow.Execution>().single()
        assertEquals(images + job, execution.items)
        assertEquals(23, execution.imageCount)
        assertEquals(first.last().key, execution.key)
        assertEquals(user, result.filterIsInstance<ConversationRow.User>().single().item)
        assertEquals(question, result.filterIsInstance<ConversationRow.Question>().single().item)
        assertEquals(answer, result.filterIsInstance<ConversationRow.AssistantFallback>().single().item)
    }

    @Test fun largeToolBurstsUseOneStableRowBeforeProgressAndKeepGeneratedImagesSeparate() {
        val tools = List(10_000) { TimelineItem("$it", "t", "imageView", "", true) }
        val answer = TimelineItem("text", "t", "agentMessage", "Work in progress", true)
        val output = TimelineItem("output", "t", "imageGeneration", "", true, imagePaths = listOf("/output.png"))
        val rows = buildConversationRows(
            listOf(java.util.AbstractMap.SimpleEntry("t", listOf(tools.first(), answer) + tools.drop(1) + output)),
            emptyMap(), "t", null, "inProgress",
        )
        assertEquals(listOf("execution:t", "assistant:${answer.identityKey}:fallback", "image:${output.identityKey}"),
            rows.map { it.key })
        assertEquals(tools, (rows.first() as ConversationRow.Execution).items)
        assertEquals(output, (rows.last() as ConversationRow.Image).item)
    }

    @Test fun completedCommandsInActiveHistoryAreNotPresentedAsRunning() {
        val event = TimelineItem("1", "t", "commandExecution", "", complete = false, executionStatus = "completed")
        assertTrue(!event.isRunningCommand())
        assertTrue(event.copy(executionStatus = "inProgress").isRunningCommand())
    }

    @Test fun planBlocksStayVisibleOutsideExecutionSummary() {
        val plan = TimelineItem("plan", "turn", "plan", "Step one", complete = true)
        val tool = TimelineItem("tool", "turn", "commandExecution", "ls", complete = true)
        val rows = buildConversationRows(listOf(java.util.AbstractMap.SimpleEntry("turn", listOf(plan, tool))),
            mapOf(plan.identityKey to listOf("Step one", "Step two")), null, "turn", "completed")
        assertEquals(listOf("Step one", "Step two"), rows.filterIsInstance<ConversationRow.AssistantBlock>().map { it.source })
        assertEquals(listOf(tool), rows.filterIsInstance<ConversationRow.Execution>().single().items)
    }

    @Test fun allAssistantMessagesRemainVisibleWhenLaterMessageArrives() {
        val first = TimelineItem("a1", "turn", "agentMessage", "I will inspect the project.", complete = true)
        val second = TimelineItem("a2", "turn", "agentMessage", "The issue is fixed.", complete = false)
        val command = TimelineItem("cmd", "turn", "commandExecution", "echo ok", complete = false)
        val rows = buildConversationRows(
            listOf(java.util.AbstractMap.SimpleEntry("turn", listOf(first, command, second))),
            mapOf("${first.identityKey}" to listOf(first.text), "${second.identityKey}" to listOf(second.text)),
            activeTurn = "turn", completedTurn = null, turnStatus = "inProgress",
        )
        val assistants = rows.filterIsInstance<ConversationRow.AssistantBlock>()
        assertEquals(listOf("I will inspect the project.", "The issue is fixed."), assistants.map { it.source })
        assertTrue(rows.any { it is ConversationRow.Execution && it.items.single().id == "cmd" })
        assertEquals(
            listOf("assistant:${first.identityKey}:0", "execution:turn", "assistant:${second.identityKey}:0"),
            rows.map { it.key },
        )
    }

    @Test fun executionSummaryPrecedesFinalAnswerWhenToolsRunBeforeReply() {
        val user = TimelineItem("u1", "turn", "userMessage", "Fix it", complete = true)
        val command = TimelineItem("cmd", "turn", "commandExecution", "./gradlew test", complete = true)
        val finalReply = TimelineItem("a1", "turn", "agentMessage", "All tests pass.", complete = true)
        val rows = buildConversationRows(
            listOf(java.util.AbstractMap.SimpleEntry("turn", listOf(user, command, finalReply))),
            mapOf(finalReply.identityKey to listOf(finalReply.text)),
            activeTurn = null, completedTurn = "turn", turnStatus = "completed",
        )
        assertEquals(
            listOf("user:${user.identityKey}", "execution:turn", "assistant:${finalReply.identityKey}:0", "reply:turn"),
            rows.map { it.key },
        )
    }

    @Test fun completedReplyActionsAttachOnlyToFinalAssistantMessage() {
        val first = TimelineItem("a1", "turn", "agentMessage", "first", complete = true)
        val second = TimelineItem("a2", "turn", "agentMessage", "final", complete = true)
        val rows = buildConversationRows(
            listOf(java.util.AbstractMap.SimpleEntry("turn", listOf(first, second))),
            mapOf(first.identityKey to listOf(first.text), second.identityKey to listOf(second.text)),
            activeTurn = null, completedTurn = "turn", turnStatus = "completed",
        )
        assertEquals(1, rows.filterIsInstance<ConversationRow.Reply>().size)
        assertEquals("a2", rows.filterIsInstance<ConversationRow.Reply>().single().item.id)
    }

    @Test fun preparsedAstBlocksCarryDocumentReferenceLinksAndAttachImagesOnce() = kotlinx.coroutines.runBlocking {
        val source = "First paragraph with [Guide][docs].\n\nSecond paragraph.\n\n[docs]: https://example.com/guide"
        val parsed = ChatMarkdownParser().parse(source)
        val preparsed = (parsed.node as ChatMarkdownRoot).blocks.map { block ->
            PreparsedMarkdownBlock(block, parsed.referenceLinkHandler)
        }
        val item = TimelineItem("a1", "turn", "agentMessage", source, complete = true,
            imagePaths = listOf("/tmp/diagram.png"))
        val rows = buildConversationRowsWithAst(
            listOf(java.util.AbstractMap.SimpleEntry("turn", listOf(item))),
            mapOf(item.identityKey to preparsed),
            activeTurn = null, completedTurn = "turn", turnStatus = "completed",
        )
        val blocks = rows.filterIsInstance<ConversationRow.AssistantBlock>()
        assertEquals(2, blocks.size)
        assertEquals("https://example.com/guide", blocks.first().preparsed!!.links.find("[docs]"))
        assertEquals(listOf(false, true), blocks.map { it.isLastBlock })
    }
}
