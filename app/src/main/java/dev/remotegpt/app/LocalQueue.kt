package dev.remotegpt.app

import dev.remotegpt.client.SessionSync

/**
 * A local FIFO is persisted, but permission to advance it is specific to the running turn
 * and its live subscription. A reconnect, a read-only snapshot or replay cannot grant it.
 */
internal class LocalQueue(private val sessions: SessionSync) {
    data class Trigger(val thread: String, val turn: String, val subscription: Long)

    private val pending = mutableMapOf<String, Trigger>() // local item ID -> expected predecessor

    fun trigger(thread: String, turn: String): Trigger? =
        if (turn.isNotBlank() && sessions.isSubscribed(thread)) Trigger(thread, turn, sessions.subscriptionVersion(thread))
        else null

    fun add(id: String, after: Trigger?) {
        if (after != null) pending[id] = after
    }

    fun remove(id: String) { pending.remove(id) }

    fun pause(thread: String) { pending.entries.removeAll { it.value.thread == thread } }

    /** Check both after history synchronization and after persisting the delivery fence. */
    fun ready(ws: HostWorkspace, after: Trigger): Boolean {
        val thread = after.thread
        val receipt = ws.results[thread] ?: return false
        return trigger(thread, after.turn) == after && ws.connection == ConnectionStatus.ONLINE &&
            receipt.turnId == after.turn && receipt.status == "completed" &&
            thread !in ws.threadProblems && thread !in ws.stoppingTurns &&
            thread !in ws.historySyncingThreads && thread !in ws.attentionSyncingThreads &&
            (ws.selectedThread != thread || (!ws.loadingHistory && sessions.isCurrent(thread))) &&
            ws.conversations[thread]?.activeTurn == null &&
            ws.approvals.none { it.request.threadId == thread } && ws.pendingQuestions.none { it.request.threadId == thread }
    }

    fun claim(ws: HostWorkspace, thread: String, completed: String): Trigger? {
        val draft = ws.drafts[thread] ?: return null
        if (draft.delivery != "draft" || draft.pendingId != null || draft.edit != null ||
            draft.text.isNotBlank() || draft.attachments.isNotEmpty() || draft.queued.any { it.remoteId != null }) return null
        val head = draft.queued.firstOrNull()?.takeIf { it.error == null } ?: return null
        val after = pending[head.id] ?: return null
        if (thread != after.thread || completed != after.turn || !ready(ws, after)) return null
        pending.remove(head.id)
        return after
    }

    /** The remaining FIFO waits for the newly accepted turn, never a duplicate of the old completion. */
    fun accepted(after: Trigger, nextTurn: String) {
        if (nextTurn.isBlank() || nextTurn == after.turn) return pause(after.thread)
        for (entry in pending.entries) if (entry.value == after) entry.setValue(after.copy(turn = nextTurn))
    }
}
