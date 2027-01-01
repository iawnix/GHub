package dev.remotegpt.app

import dev.remotegpt.client.Conversation
import dev.remotegpt.client.ServerRequest
import dev.remotegpt.client.SessionSync
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test

class LocalQueueTest {
    private val first = QueuedInput("first", MessageInput("from A"))
    private val second = QueuedInput("second", MessageInput("then A"))
    private val draft = Draft(queued = listOf(first, second))
    private val state = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "a",
        results = mapOf("a" to ResultReceipt("one", "completed")),
        drafts = mapOf("a" to draft, "b" to Draft("unrelated draft")))
    private val sync = SessionSync().apply { created("a") }
    private val queue = LocalQueue(sync).apply {
        for (item in draft.queued) add(item.id, trigger("a", "one"))
    }

    @Test fun selectedCompletionWaitsForHistoryAndAdvancesOnlyOncePerAcceptedTurn() = runTest {
        sync.dirty("a")
        val reading = state.copy(historySyncingThreads = setOf("a"))
        sync.history("a") {
            assertNull(queue.claim(reading, "a", "one"))
            true
        }
        val after = requireNotNull(queue.claim(state, "a", "one"))
        assertNull(queue.claim(state, "a", "one"))
        queue.accepted(after, "two")
        val next = state.copy(drafts = mapOf("a" to Draft(queued = listOf(second))))
        assertNull(queue.claim(next, "a", "one"))
        val done = next.copy(results = mapOf("a" to ResultReceipt("two", "completed")))
        assertNotNull(queue.claim(done, "a", "two"))
    }

    @Test fun loadingAnotherConversationNeverTargetsItsDraft() {
        val other = state.copy(selectedThread = "b", loadingHistory = true)
        assertNull(queue.claim(other, "b", "one"))
        assertEquals("a", queue.claim(other, "a", "one")?.thread)
        assertEquals("unrelated draft", other.drafts.getValue("b").text)
    }

    @Test fun readOnlyRetryAndConnectionReplacementNeverReplaySavedQueue() {
        val conflict = state.copy(threadProblems = mapOf("a" to ThreadProblem("locked", writerConflict = true)))
        assertNull(queue.claim(conflict, "a", "one"))
        sync.closed("a")
        sync.created("a")
        assertNull(queue.claim(state, "a", "one"))
        val reconnect = LocalQueue(SessionSync().apply { created("a") })
        assertNull(reconnect.claim(state, "a", "one"))
    }

    @Test fun accessAndAttentionAreRecheckedAfterDraftPersistence() {
        val after = requireNotNull(queue.claim(state, "a", "one"))
        val params = buildJsonObject { put("threadId", JsonPrimitive("a")) }
        val request = ServerRequest("epoch", JsonPrimitive(1), "item/commandExecution/requestApproval", params)
        for (blocked in listOf(
            state.copy(connection = ConnectionStatus.RECONNECTING),
            state.copy(threadProblems = mapOf("a" to ThreadProblem("locked", writerConflict = true))),
            state.copy(approvals = listOf(PendingApproval(request))),
            state.copy(pendingQuestions = listOf(PendingQuestions(request))),
            state.copy(attentionSyncingThreads = setOf("a")),
            state.copy(stoppingTurns = mapOf("a" to "one")),
            state.copy(conversations = mapOf("a" to Conversation("a", activeTurn = "new"))),
            state.copy(results = mapOf("a" to ResultReceipt("new", "completed"))),
        )) assertFalse(queue.ready(blocked, after))
        sync.closed("a")
        sync.created("a")
        assertFalse(queue.ready(state, after))
    }

    @Test fun failedOrStoppedTurnsAndUncertainOrServerOwnedDraftsNeverAdvance() {
        for (status in listOf("failed", "interrupted", "inProgress", "unknown")) {
            assertNull(queue.claim(state.copy(results = mapOf("a" to ResultReceipt("one", status))), "a", "one"))
        }
        for (blocked in listOf(draft.copy(delivery = "uncertain", pendingId = "pending"),
            draft.copy(queued = listOf(first.copy(remoteId = "remote"))),
            draft.copy(queued = listOf(first.copy(error = "rejected"))),
            draft.copy(text = "user edit"))) {
            assertNull(queue.claim(state.copy(drafts = mapOf("a" to blocked)), "a", "one"))
        }
        queue.pause("a")
        assertNull(queue.claim(state, "a", "one"))
    }
}
