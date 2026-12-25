package dev.remotegpt.app

import dev.remotegpt.client.ThreadSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThreadProjectsTest {
    private val original = ThreadSummary("original", "Original", "/home/dev/repos/project-name")
    private val fork = ThreadSummary("fork", "Fork", "/home/dev/.codex/worktrees/6a45/project-name", forkedFromId = original.id)

    @Test fun `fork shares the source project and keeps its working directory`() {
        val grouping = ThreadProjects(emptyMap(), listOf(fork, original))
        assertEquals(original.cwd, grouping.path(fork))
        assertEquals("/home/dev/.codex/worktrees/6a45/project-name", fork.cwd)
        assertEquals(original, grouping.parent(fork))
        assertNull(grouping.parent(original))
    }

    @Test fun `cached relationships collapse stale project cards even when the parent is not in the visible page`() {
        val grouping = ThreadProjects(mapOf(original.id to original, fork.id to fork), listOf(fork.copy(forkedFromId = null)))
        val visible = listOf(fork).groupBy(grouping::path)
        val saved = listOf(ProjectProfile(original.cwd, "Custom name"), ProjectProfile(fork.cwd))
        assertEquals(saved.take(1), grouping.profiles(saved, visible, emptySet()))
        assertEquals(emptyList<ProjectProfile>(), grouping.profiles(saved, visible, setOf(original.cwd)))
    }

    @Test fun `unrelated worktrees and unresolved sources keep their own paths`() {
        val independent = fork.copy(id = "independent", forkedFromId = null)
        val elsewhere = fork.copy(id = "elsewhere", cwd = "/home/dev/other/project-name")
        val grouping = ThreadProjects(emptyMap(), listOf(original, fork, independent, elsewhere))
        assertEquals(independent.cwd, grouping.path(independent))
        assertEquals(elsewhere.cwd, grouping.path(elsewhere))
        assertEquals(fork.cwd, ThreadProjects(emptyMap(), listOf(fork)).path(fork))
        assertNull(grouping.parent(independent))
        assertEquals(setOf(original.cwd, independent.cwd), grouping.profiles(listOf(ProjectProfile(independent.cwd)),
            listOf(original, fork, independent).groupBy(grouping::path), emptySet()).map { it.path }.toSet())
    }

    @Test fun `nested forks follow the source chain without following cycles`() {
        val nested = fork.copy(id = "nested", cwd = "/home/dev/.codex/worktrees/ab12/project-name/subdir", forkedFromId = fork.id)
        assertEquals(original.cwd, ThreadProjects(emptyMap(), listOf(original, fork, nested)).path(nested))
        assertEquals(nested.cwd, ThreadProjects(emptyMap(), listOf(fork.copy(forkedFromId = nested.id), nested)).path(nested))
    }
}
