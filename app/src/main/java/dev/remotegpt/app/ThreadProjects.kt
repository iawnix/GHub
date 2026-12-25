package dev.remotegpt.app

import dev.remotegpt.client.ThreadSummary

internal fun ThreadSummary.forkSourceId(known: Map<String, ThreadSummary>) = forkedFromId ?: known[id]?.forkedFromId

/** Project-list grouping never changes the session or workspace working directory. */
internal class ThreadProjects(known: Map<String, ThreadSummary>, visible: List<ThreadSummary>) {
    private val sessions = known + visible.associateBy({ it.id }, { thread ->
        val source = thread.forkSourceId(known)
        if (source != thread.forkedFromId) thread.copy(forkedFromId = source) else thread
    })

    fun parent(thread: ThreadSummary) = thread.forkSourceId(sessions)?.let(sessions::get)

    fun path(thread: ThreadSummary): String {
        val cwd = projectPath(thread.cwd)
        var path = cwd
        var current = thread
        val visited = mutableSetOf(thread.id)
        while (isCodexWorktree(path)) {
            val parent = parent(current) ?: break
            if (!visited.add(parent.id)) return cwd
            if (!parent.cwd.startsWith('/')) break
            current = parent
            path = projectPath(parent.cwd)
        }
        return path
    }

    private fun isCodexWorktree(path: String): Boolean {
        if (!path.startsWith('/')) return false
        val suffix = path.substringAfter("/.codex/worktrees/", "")
        return suffix.substringBefore('/').isNotEmpty() && suffix.substringAfter('/', "").isNotEmpty()
    }

    fun profiles(saved: List<ProjectProfile>, threadsByProject: Map<String, List<ThreadSummary>>, hidden: Set<String>): List<ProjectProfile> {
        // Legacy caches may already contain a project card for the fork's worktree.
        // Keep independently used paths, even if another thread at that path moved.
        val redundant = sessions.values.groupBy { projectPath(it.cwd) }.filter { (cwd, threads) ->
            threads.all { path(it) != cwd }
        }.keys
        return (saved.filterNot { it.path in redundant } + threadsByProject.keys.map { ProjectProfile(it) })
            .distinctBy { it.path }.filterNot { it.path in hidden }
    }
}
