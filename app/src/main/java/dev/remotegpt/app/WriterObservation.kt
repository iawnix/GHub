package dev.remotegpt.app

import dev.remotegpt.client.*

/** The existing writer conflict is the only access flag. Never infer it from a cached body. */
internal fun HostWorkspace.observing(thread: String) = threadProblems[thread]?.writerConflict == true

internal fun WorkbenchState.chatVisible(host: String, foreground: Boolean) =
    foreground && activeHost == host && tab == WorkspaceTab.SESSIONS

/** Keep only a rejected queued draft retryable. Never restore an accepted or uncertain send. */
internal fun Draft.restoreQueuedInput(item: QueuedInput, error: String?): Draft =
    if (delivery != "draft" || input() != item.input) this
    else copy(text = "", attachments = emptyList(), queued = listOf(item.copy(error = error)) + queued)

internal enum class ResultRead { NORMAL, SNAPSHOT, STATUS_ONLY, DEFER }

internal fun HostWorkspace.resultRead(thread: String, subscribed: Boolean, visible: Boolean): ResultRead = when {
    !observing(thread) -> ResultRead.NORMAL
    subscribed || thread in historySyncingThreads || selectedThread == thread && loadingHistory -> ResultRead.DEFER
    selectedThread == thread && visible -> ResultRead.SNAPSHOT
    else -> ResultRead.STATUS_ONLY
}

// A different server may read an unfinished rollout as interrupted. Keep polling until confirmed.
internal fun snapshotStatus(status: String) = if (status == "interrupted") "unknown" else status

internal fun HostWorkspace.unresolvedSnapshots() =
    threadProblems.keys.filter { observing(it) && results[it]?.status == "unknown" }

/** Recheck access inside the subscription mutex. Publish a conflict before releasing the next opener. */
internal suspend fun SessionSync.subscribeThread(
    id: String,
    retryWriter: Boolean,
    observing: () -> Boolean,
    onConflict: (RpcException) -> Unit,
    attach: suspend () -> Boolean,
) = subscribe(id) {
    if (!retryWriter && observing()) return@subscribe false
    try {
        attach()
    } catch (error: RpcException) {
        if (!error.isThreadWriterConflict()) throw error
        onConflict(error)
        false
    }
}
