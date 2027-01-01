package dev.remotegpt.app.ui

import dev.remotegpt.client.FileEdit
import dev.remotegpt.client.TimelineItem
import org.junit.Assert.*
import org.junit.Test

class FileSummaryTest {
    private val applied = FileEdit("src/A.kt", "@@ -1 +1,2 @@\n-old\n+new\n+more\n", "update")
    private val rejected = FileEdit(applied.path, "ignored\n", "add")

    private fun change(id: String, status: String?, vararg edits: FileEdit) =
        TimelineItem(id, "turn", "fileChange", "", complete = status != "inProgress",
            fileEdits = edits.toList(), executionStatus = status)

    @Test fun mixedEditsKeepTheOriginalPatchOrderAndCountOnlyAppliedLines() {
        val summary = FileChangeSummary(listOf(
            change("one", "declined", rejected),
            change("two", "completed", applied).copy(complete = false),
            change("three", "failed", rejected.copy(path = "src/B.kt")),
            change("four", "completed", FileEdit(applied.path, "old\n", "delete")),
        ))
        assertEquals(listOf("src/A.kt", "src/B.kt"), summary.files.map { it.path })
        val first = summary.files.first()
        assertEquals(listOf(TaskStatus.FAILED, TaskStatus.COMPLETED, TaskStatus.COMPLETED),
            first.patches.map { it.status })
        assertEquals(rejected, first.patches.first().edit)
        assertEquals(2 to 2, first.counts)
        assertNull(summary.files.last().counts)
        assertEquals(1, summary.changedFiles)
        assertEquals(2 to 2, summary.total)
        assertEquals(2, summary.failures)
    }

    @Test fun unconfirmedOrFailedPatchesNeverLookApplied() {
        val items = listOf(
            change("one", "completed", rejected).copy(failed = true),
            change("two", "inProgress", applied),
            change("three", "interrupted", applied),
            change("four", null, applied),
        )
        val summary = FileChangeSummary(items)
        val file = summary.files.single()
        assertEquals(listOf(TaskStatus.FAILED, TaskStatus.RUNNING, TaskStatus.INTERRUPTED, TaskStatus.UNKNOWN),
            file.patches.map { it.status })
        assertEquals(1, summary.failures)
        assertNull(file.counts)
        assertNull(summary.total)
        assertNull(summary.changedFiles)
    }

    @Test fun truncatedFileListsKeepAvailablePatchesButHideUnverifiableCounts() {
        val partial = change("one", "completed", applied).copy(fileEditsTruncated = true)
        val summary = FileChangeSummary(listOf(partial, change("two", "completed", rejected.copy(path = "b"))))
        assertTrue(summary.truncated)
        assertEquals(applied, summary.files.first().patches.single().edit)
        assertTrue(summary.files.all { it.counts == null })
        assertNull(summary.total)
        assertNull(summary.changedFiles)
    }

    @Test fun truncatedOrMissingDiffDoesNotProducePartialTotals() {
        for (edit in listOf(applied.copy(truncated = true), applied.copy(diff = ""))) {
            val summary = FileChangeSummary(listOf(change("one", "completed", applied, edit)))
            assertNull(summary.files.single().counts)
            assertNull(summary.total)
        }
        val missing = FileChangeSummary(listOf(change("one", "completed", applied), change("two", "completed")))
        assertNull(missing.total)
        assertNull(missing.changedFiles)
    }
}
