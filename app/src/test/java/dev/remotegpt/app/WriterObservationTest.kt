package dev.remotegpt.app

import dev.remotegpt.client.RpcException
import dev.remotegpt.client.SessionSync
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class WriterObservationTest {
    private val conflict = ThreadProblem("locked", writerConflict = true)
    private val watching = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "a",
        threadProblems = mapOf("a" to conflict, "b" to ThreadProblem("unavailable", unavailable = true)))

    @Test fun concurrentOpenAndReconnectRequireExplicitRetryToAttach() = runTest {
        var workspace = HostWorkspace()
        var attempts = 0
        var occupied = true
        suspend fun open(sync: SessionSync, retry: Boolean = false) {
            sync.subscribeThread("a", retry, observing = { workspace.observing("a") }, onConflict = {
                sync.closed("a")
                workspace = watching
            }) {
                attempts++
                delay(1)
                if (occupied) throw RpcException(-32603, "thread a already has an active writer", "thread/resume")
                true
            }
        }
        val first = SessionSync()
        val requests = List(2) { launch { open(first) } }
        requests.forEach { it.join() }
        assertEquals(1, attempts)
        assertTrue(workspace.observing("a"))
        assertFalse(first.isSubscribed("a"))

        val next = SessionSync()
        open(next)
        assertEquals(1, attempts)
        open(next, retry = true)
        assertEquals(2, attempts)
        assertFalse(next.isSubscribed("a"))
        occupied = false
        open(next)
        assertEquals(2, attempts)
        open(next, retry = true)
        assertEquals(3, attempts)
        assertTrue(next.isSubscribed("a"))
        assertFalse(next.isCurrent("a"))
    }

    @Test fun unrelatedRpcErrorsRetainTheOriginalRestorePath() = runTest {
        val error = RpcException(-32603, "thread-store conflict: stale revision", "thread/resume")
        val result = runCatching {
            SessionSync().subscribeThread("a", retryWriter = false, observing = { false },
                onConflict = { fail("Unexpected writer conflict") }) { throw error }
        }
        assertSame(error, result.exceptionOrNull())
    }

    @Test fun onlyTheVisibleOccupiedConversationPollsMessageBodies() {
        val state = WorkbenchState(activeHost = "host")
        assertTrue(state.chatVisible("host", true))
        assertFalse(state.chatVisible("host", false))
        assertFalse(state.chatVisible("other", true))
        assertFalse(state.copy(tab = WorkspaceTab.FILES).chatVisible("host", true))
        assertFalse(state.copy(tab = WorkspaceTab.TERMINAL).chatVisible("host", true))
        assertEquals(ResultRead.SNAPSHOT, watching.resultRead("a", subscribed = false, visible = true))
        assertEquals(ResultRead.STATUS_ONLY, watching.resultRead("a", subscribed = false, visible = false))
        assertEquals(ResultRead.STATUS_ONLY, watching.copy(selectedThread = "b").resultRead("a", false, true))
        assertEquals(ResultRead.NORMAL, watching.resultRead("b", false, true))
        assertEquals(ResultRead.DEFER, watching.resultRead("a", true, true))
        assertEquals(ResultRead.DEFER, watching.copy(loadingHistory = true).resultRead("a", false, true))
        assertEquals(ResultRead.DEFER, watching.copy(historySyncingThreads = setOf("a")).resultRead("a", false, true))
    }

    @Test fun incompleteRolloutIsNotAnInterruptionOrACompletedResult() {
        val partial = observeResult(null, "one", snapshotStatus("interrupted"), 1)
        assertEquals("unknown", partial.status)
        assertNull(partial.completedTurnId)
        val workspace = watching.copy(selectedThread = null, results = mapOf("a" to partial, "b" to partial))
        assertEquals(listOf("a"), workspace.unresolvedSnapshots())
        val done = observeResult(partial, "one", snapshotStatus("completed"), 2)
        assertTrue(done.unread)
        assertTrue(workspace.copy(results = mapOf("a" to done)).unresolvedSnapshots().isEmpty())
        assertEquals("failed", snapshotStatus("failed"))
        assertEquals("inProgress", snapshotStatus("inProgress"))
    }

    @Test fun anUncertainOrAlreadyAcceptedSendCannotBeRequeuedByAConflict() {
        val item = QueuedInput("queued", MessageInput("continue"))
        val rejected = Draft().withInput(item.input)
        val restored = rejected.restoreQueuedInput(item, "busy")
        assertEquals("", restored.text)
        assertEquals(listOf(item.copy(error = "busy")), restored.queued)
        for (draft in listOf(rejected.copy(delivery = "uncertain", pendingId = "pending"), Draft(), Draft("another input"))) {
            assertSame(draft, draft.restoreQueuedInput(item, "busy"))
        }
    }

    @Test fun foregroundSnapshotsRespectBackoffAndBackgroundIntervals() {
        val schedule = SessionPollSchedule()
        val target = listOf(SessionPollSchedule.Target("a", selected = true, observing = true))
        schedule.pushed("a", 0)
        assertTrue(schedule.targets(target, 5_999, true).isEmpty())
        assertEquals(target, schedule.targets(target, 6_000, true))
        assertTrue(schedule.targets(target, 59_999, false).isEmpty())
        assertEquals(target, schedule.targets(target, 60_000, false))
        schedule.attempted("a", 60_000)
        schedule.retry("a", 60_000)
        schedule.hint("a", 60_001, immediate = true)
        assertTrue(schedule.targets(target, 64_999, true).isEmpty())
        assertEquals(target, schedule.targets(target, 65_000, true))
    }
}
