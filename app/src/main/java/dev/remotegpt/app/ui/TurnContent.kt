@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.remotegpt.app.ui

import dev.remotegpt.app.tr
import dev.remotegpt.app.trq
import dev.remotegpt.app.R

import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.remotegpt.client.*

/** One compact turn: prompt, process disclosure, final response, file summary. */
@Composable fun TurnContent(
    items: List<TimelineItem>,
    active: Boolean,
    preview: (String) -> Unit,
    turnStatus: String? = null,
    syncing: Boolean = false,
    connected: Boolean = true,
    imagePreviews: Map<String, String> = emptyMap(),
    imageLoading: Set<String> = emptySet(),
    onLoadImage: (String) -> Unit = {},
    revision: MessageRevisionActions? = null,
) {
    val turns = items.groupBy { it.turnId }.entries.toList()
    val id = turns.lastOrNull()?.key
    val rows = buildConversationRows(turns, emptyMap(), id.takeIf { active }, id, turnStatus)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        rows.forEach { row ->
            key(row.key) {
                ConversationRowContent(row, preview, turnStatus, syncing, connected, imagePreviews, imageLoading,
                    onLoadImage, revision)
            }
        }
    }
}

/** Render one independently measured row in the conversation LazyColumn. */
@Composable internal fun ConversationRowContent(
    row: ConversationRow,
    preview: (String) -> Unit,
    turnStatus: String?,
    syncing: Boolean,
    connected: Boolean,
    imagePreviews: Map<String, String>,
    imageLoading: Set<String>,
    onLoadImage: (String) -> Unit,
    revision: MessageRevisionActions?,
    onExpand: () -> Unit = {},
    selection: ChatSelection? = null,
) {
    when (row) {
        is ConversationRow.User -> Column {
            TimelineCard(row.item, preview, imagePreviews = imagePreviews, imageLoading = imageLoading, onLoadImage = onLoadImage)
            UserMessageActions(row.item.text, if (revision?.editableItemId == row.item.id && revision.edit == null)
                ({ revision.onBegin(row.item.id) }) else null)
        }
        is ConversationRow.AssistantBlock -> CompositionLocalProvider(
            LocalChatSelection provides selection, LocalReplyId provides row.item.identityKey,
        ) {
            TimelineCard(
                row.item.copy(
                    text = row.source,
                    imagePaths = if (row.isLastBlock) row.item.imagePaths else emptyList(),
                ),
                preview,
                assistantOutput = row.showSync && row.index == 0,
                assistantSyncing = syncing,
                assistantConnected = connected,
                assistantShowSync = row.showSync && row.index == 0,
                imagePreviews = imagePreviews,
                imageLoading = imageLoading,
                onLoadImage = onLoadImage,
                preparsedMarkdown = row.preparsed,
            )
        }
        is ConversationRow.AssistantFallback -> TimelineCard(
            row.item, preview, assistantOutput = row.showSync, assistantSyncing = syncing,
            assistantConnected = connected, imagePreviews = imagePreviews,
            imageLoading = imageLoading, onLoadImage = onLoadImage,
        )
        is ConversationRow.Question -> TimelineCard(row.item, preview)
        is ConversationRow.Execution -> ExecutionSummary(
            row.items, row.active, row.imageCount, syncing, connected,
            preview, turnStatus, imagePreviews, imageLoading, onLoadImage, onExpand,
        )
        is ConversationRow.Image -> TimelineCard(row.item, preview, imagePreviews = imagePreviews,
            imageLoading = imageLoading, onLoadImage = onLoadImage)
        is ConversationRow.Files -> FileSummary(row.items, preview)
        is ConversationRow.Reply -> ReplyActions(row.item.text, completed = row.completed)
    }
}

private const val EXECUTION_PAGE_SIZE = 20

// History marks a whole active turn incomplete, even when individual commands have finished.
internal fun TimelineItem.isRunningCommand(): Boolean =
    kind == "commandExecution" && itemTaskStatus(this) == TaskStatus.RUNNING

private data class ExecutionMetrics(
    val commands: Int,
    val unknown: Boolean,
    val failures: Int,
    val status: TaskStatus,
    val runningCommand: String?,
)

@Composable private fun ExecutionSummary(
    steps: List<TimelineItem>,
    active: Boolean,
    imageCount: Int,
    syncing: Boolean,
    connected: Boolean,
    preview: (String) -> Unit,
    turnStatus: String?,
    imagePreviews: Map<String, String>,
    imageLoading: Set<String>,
    onLoadImage: (String) -> Unit,
    onExpand: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var page by rememberSaveable { mutableIntStateOf(0) }
    val lastPage = (steps.size - 1).coerceAtLeast(0) / EXECUTION_PAGE_SIZE
    val currentPage = page.coerceAtMost(lastPage)
    val metrics = remember(steps, active, turnStatus) {
        var commands = 0
        var unknown = false
        var failures = 0
        var allCompleted = true
        var runningCommand: String? = null
        for (step in steps) {
            if (step.kind == "commandExecution") commands++
            if (step.kind !in knownTimelineKinds) unknown = true
            if (step.failed) failures++
            if (allCompleted && itemTaskStatus(step) != TaskStatus.COMPLETED) allCompleted = false
            if (active && step.isRunningCommand()) {
                runningCommand = step.commandExecution?.command?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
            }
        }
        val status = when {
            active -> TaskStatus.RUNNING
            failures > 0 || turnStatus == "failed" -> TaskStatus.FAILED
            turnStatus == "interrupted" -> TaskStatus.INTERRUPTED
            turnStatus == "unknown" -> TaskStatus.UNKNOWN
            allCompleted -> TaskStatus.COMPLETED
            else -> TaskStatus.UNKNOWN
        }
        ExecutionMetrics(commands, unknown, failures, status, runningCommand)
    }
    val commands = metrics.commands
    val unknown = metrics.unknown
    val failures = metrics.failures
    val status = metrics.status
    val summary = when {
        failures > 0 -> trq(R.plurals.ui_failed_operations_count, failures)
        active -> tr(R.string.ui_output_receiving)
        unknown -> tr(R.string.ui_execution_details_includes_unsupported_types)
        imageCount > 0 -> listOfNotNull(
            trq(R.plurals.chat_viewed_images, imageCount),
            if (commands > 0) trq(R.plurals.chat_command_count, commands) else null,
            if (steps.size > imageCount + commands) trq(R.plurals.chat_other_count, steps.size - commands - imageCount) else null,
        ).joinToString(" · ")
        commands > 0 -> trq(R.plurals.ui_commands_run_count, commands)
        else -> trq(R.plurals.ui_events_count, steps.size)
    }
    // While a turn runs, the command in flight says more than event counts do.
    val runningCommand = metrics.runningCommand
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f)),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .semantics { stateDescription = if (expanded) tr(R.string.ui_expanded) else tr(R.string.ui_collapsed) }
                    .clickable(role = Role.Button, onClickLabel = if (expanded) tr(R.string.ui_collapse_execution_details) else tr(R.string.ui_view_execution_details)) {
                        if (!expanded) onExpand()
                        expanded = !expanded
                    }
                    .heightIn(min = 52.dp)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TaskStatusIcon(status)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(summary, style = MaterialTheme.typography.bodySmall,
                        color = if (failures > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    runningCommand?.let {
                        Text("\$ $it", style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = sessionColors().path, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    }
                }
                // "Synced" is the quiet default, and a live turn already shows its spinner.
                if (syncing || !connected) OutputSyncBadge(active = active, syncing = syncing, connected = connected)
                DisclosureChevron(expanded, WorkbenchIcons.ChevronRight, null,
                    MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Disclosure(expanded) {
                Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Bound composition even for a turn with hundreds of images.
                    if (lastPage > 0) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { page = currentPage - 1 }, enabled = currentPage > 0) { Text(tr(R.string.chat_prev)) }
                        Text("${currentPage + 1} / ${lastPage + 1}", style = MaterialTheme.typography.labelMedium)
                        TextButton(onClick = { page = currentPage + 1 }, enabled = currentPage < lastPage) { Text(tr(R.string.chat_next)) }
                    }
                    steps.subList(currentPage * EXECUTION_PAGE_SIZE, minOf(steps.size, (currentPage + 1) * EXECUTION_PAGE_SIZE)).forEach { item ->
                        key(item.identityKey) {
                            TimelineCard(item, preview, imagePreviews = imagePreviews, imageLoading = imageLoading, onLoadImage = onLoadImage)
                        }
                    }
                }
            }
        }
    }
}

internal data class FilePatch(val edit: FileEdit, val status: TaskStatus)

private fun List<TaskStatus>.fileIssue(): TaskStatus? = when {
    TaskStatus.FAILED in this -> TaskStatus.FAILED
    TaskStatus.RUNNING in this -> TaskStatus.RUNNING
    else -> firstOrNull { it != TaskStatus.COMPLETED }
}

private inline fun <T> List<T>.sumChanges(counts: (T) -> Pair<Int, Int>?): Pair<Int, Int>? {
    if (isEmpty()) return null
    var added = 0
    var removed = 0
    for (value in this) {
        val lines = counts(value) ?: return null
        added += lines.first
        removed += lines.second
    }
    return added to removed
}

internal class FileChangeGroup(val path: String, val patches: List<FilePatch>, completeList: Boolean) {
    val issue = patches.map { it.status }.fileIssue()
    val changed = patches.any { it.status == TaskStatus.COMPLETED }
    // An omitted patch could belong to this same path.
    val counts = if (completeList) patches.filter { it.status == TaskStatus.COMPLETED }.sumChanges { it.edit.lineCounts } else null
}

internal class FileChangeSummary(items: List<TimelineItem>) {
    private val statuses = items.map { itemTaskStatus(it) }
    val issue = statuses.fileIssue()
    val failures = statuses.count { it == TaskStatus.FAILED }
    val truncated = items.any { it.fileEditsTruncated }
    private val completeList = !truncated && items.all { it.fileEdits.isNotEmpty() }
    // Keep the outcome attached to each patch. A later successful retry can target the same path.
    val files = items.flatMapIndexed { index, item ->
        item.fileEdits.map { FilePatch(it, statuses[index]) }
    }.groupBy { it.edit.path }.map { (path, patches) -> FileChangeGroup(path, patches, completeList) }

    private val changed = files.filter { it.changed }
    val changedFiles = changed.size.takeIf { completeList && it > 0 }
    val total = changed.sumChanges { it.counts }
}

@Composable internal fun FileSummary(items: List<TimelineItem>, preview: (String) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    val summary = remember(items) { FileChangeSummary(items) }
    val grouped = summary.files
    val repeatedNames = remember(grouped) { grouped.groupingBy { it.path.substringAfterLast('/') }.eachCount().filterValues { it > 1 }.keys }
    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))) {
        Column {
            Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)
                .semantics { stateDescription = if (expanded) tr(R.string.ui_expanded) else tr(R.string.ui_collapsed) }
                .clickable(role = Role.Button, onClickLabel = if (expanded) tr(R.string.ui_collapse_details) else tr(R.string.ui_expand_details)) { expanded = !expanded }
                .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (summary.issue != null) TaskStatusIcon(summary.issue)
                else Icon(WorkbenchIcons.Difference, null, Modifier.size(16.dp), tint = sessionColors().keyword)
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val allFailed = summary.failures > 0 && summary.failures == items.size
                    Text(when {
                        allFailed -> tr(R.string.ui_file_changes_failed)
                        summary.changedFiles != null -> trq(R.plurals.chat_turn_files, summary.changedFiles)
                        else -> tr(R.string.ui_file_change_details)
                    }, style = MaterialTheme.typography.labelMedium)
                    ChangeCounts(summary.total)
                    if (!allFailed && summary.failures > 0) Text(tr(R.string.task_failed_count, summary.failures),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                }
                DisclosureChevron(expanded, WorkbenchIcons.ChevronRight, null,
                    MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Disclosure(expanded) {
                Column {
                    if (summary.truncated) Text(tr(R.string.ui_cached_file_changes), Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall, color = sessionColors().literal)
                    grouped.take(3).forEach { file -> key(file.path) { FileDiffRow(file, file.path.substringAfterLast('/') in repeatedNames) } }
                    Disclosure(showAll) {
                        Column {
                            grouped.drop(3).forEach { file -> key(file.path) { FileDiffRow(file, file.path.substringAfterLast('/') in repeatedNames) } }
                        }
                    }
                    if (grouped.size > 3) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
                        TextButton(onClick = { showAll = !showAll }, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(if (showAll) tr(R.string.chat_fewer_files) else trq(R.plurals.chat_more_files, grouped.size - 3), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                            DisclosureChevron(showAll, WorkbenchIcons.ChevronRight, null, LocalContentColor.current)
                        }
                    }
                    items.filter { it.fileEdits.isEmpty() }.forEach { key(it.identityKey) { Box(Modifier.padding(horizontal = 12.dp)) { TimelineCard(it, preview) } } }
                }
            }
        }
    }
}

@Composable private fun ChangeCounts(counts: Pair<Int, Int>?) {
    if (counts == null) return
    val syntax = sessionColors()
    val style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("+${counts.first}", style = style, color = if (counts.first == 0) MaterialTheme.colorScheme.onSurfaceVariant else syntax.added)
        Text("−${counts.second}", style = style, color = if (counts.second == 0) MaterialTheme.colorScheme.onSurfaceVariant else syntax.removed)
    }
}

// Prefix file contents only in the patch viewer. Preserve the original data,
// final newline and empty interior lines, including when the file starts with + or -.
internal fun FileEdit.patchText(): String {
    val sign = when (kind) { "add" -> '+'; "delete" -> '-'; else -> return diff }
    return buildString {
        diff.forEachIndexed { index, char ->
            if (index == 0 || diff[index - 1] == '\n') append(sign)
            append(char)
        }
    }
}

@Composable private fun FileDiffRow(file: FileChangeGroup, showParent: Boolean) {
    val path = file.path
    var expanded by rememberSaveable(path) { mutableStateOf(false) }
    val largeText = LocalDensity.current.fontScale > 1.3f
    Column {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = tr(R.string.chat_show_diff, path)) { expanded = !expanded }
            .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(WorkbenchIcons.FileCode, null, Modifier.size(16.dp), tint = sessionColors().path)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace), color = sessionColors().path)
                if (showParent) path.substringBeforeLast('/', "").takeIf { it.isNotBlank() }?.let {
                    Text(it, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (file.issue != null) TaskStatusLabel(file.issue)
                if (largeText) ChangeCounts(file.counts)
            }
            if (!largeText) ChangeCounts(file.counts)
            DisclosureChevron(expanded, WorkbenchIcons.ChevronRight, null, MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Disclosure(expanded) {
            Column {
                SelectionContainer { Text(path, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall) }
                val missing = tr(R.string.ui_the_server_did_not_provide_a_diff)
                if (file.issue == null) {
                    if (file.patches.any { it.edit.truncated }) CachedPatchNotice()
                    DiffContent(remember(file.patches, missing) {
                        file.patches.joinToString("\n\n") { it.edit.patchText().ifEmpty { missing } }
                    }, tr(R.string.ui_file_change_details))
                } else {
                    // Put the status outside the patch so copying it never includes a UI label.
                    file.patches.forEachIndexed { index, patch ->
                        key(index, patch.status) {
                            if (patch.edit.truncated) CachedPatchNotice()
                            DiffContent(remember(patch, missing) { patch.edit.patchText().ifEmpty { missing } },
                                taskStatusLabel(patch.status))
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun CachedPatchNotice() {
    Text(tr(R.string.ui_cached_output_tail), Modifier.padding(horizontal = 12.dp),
        style = MaterialTheme.typography.bodySmall, color = sessionColors().literal)
}

@Composable private fun DiffContent(text: String, title: String) {
    CodeBlock(text, "diff", title, tr(R.string.ui_copy_diff), framed = false, initiallyWrapped = false)
}
