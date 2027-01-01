@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.remotegpt.app.ui

import dev.remotegpt.app.tr
import dev.remotegpt.app.R

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.markdownDimens
import com.mikepenz.markdown.model.NoOpImageTransformerImpl
import com.mikepenz.markdown.model.markdownPadding
import dev.remotegpt.app.*
import dev.remotegpt.client.*

/** All lightweight feedback uses the workbench snackbar instead of platform toasts. */
internal val LocalWorkbenchMessage = staticCompositionLocalOf<(String) -> Unit> { {} }

/** Requests FLAG_SECURE / recents screenshot protection while a sensitive screen is composed. */
internal val LocalSecureScreen = staticCompositionLocalOf<(Boolean) -> Unit> { {} }

@Composable internal fun SecureScreenEffect() {
    val setSecure = LocalSecureScreen.current
    DisposableEffect(Unit) {
        setSecure(true)
        onDispose { setSecure(false) }
    }
}

@Composable fun EmptyPanel(icon: ImageVector, title: String, description: String, action: String? = null, onAction: () -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) { Icon(icon, null, Modifier.padding(18.dp).size(28.dp), tint = MaterialTheme.colorScheme.primary) }
        Spacer(Modifier.height(24.dp)); Text(title, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp)); Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (action != null) { Spacer(Modifier.height(24.dp)); Button(onClick = onAction) { Text(action); Spacer(Modifier.width(8.dp)); Icon(WorkbenchIcons.ArrowForward, null, Modifier.size(18.dp)) } }
    }
}

/** One mapping for every connection indicator: header and server rows. */
@Composable internal fun connectionColor(status: ConnectionStatus): androidx.compose.ui.graphics.Color = when (status) {
    ConnectionStatus.ONLINE -> LocalWorkbenchSemanticColors.current.success
    ConnectionStatus.CONNECTING, ConnectionStatus.CHECKING, ConnectionStatus.WAITING_NETWORK, ConnectionStatus.RECONNECTING, ConnectionStatus.SYNCING -> accentColor(WorkbenchAccent.BLUE)
    ConnectionStatus.ERROR -> MaterialTheme.colorScheme.error
    ConnectionStatus.OFFLINE -> MaterialTheme.colorScheme.onSurfaceVariant
}

/** One snackbar treatment shared by the workbench, settings, editors and dialogs. */
@Composable internal fun WorkbenchSnackbarHost(hostState: SnackbarHostState, modifier: Modifier = Modifier) {
    SnackbarHost(hostState, modifier) { data ->
        val queued = data.visuals.message == tr(R.string.ui_message_queued)
        Surface(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).widthIn(max = 560.dp).fillMaxWidth(),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            tonalElevation = 3.dp,
            shadowElevation = 4.dp,
        ) {
            Column(Modifier.padding(start = 16.dp, top = 10.dp, end = 8.dp, bottom = if (data.visuals.actionLabel != null) 4.dp else 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Messages carry their meaning in words; a generic glyph on every one
                    // only made errors and confirmations look alike.
                    if (queued) {
                        Icon(WorkbenchIcons.OutputPending, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.inverseOnSurface)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(data.visuals.message, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (data.visuals.withDismissAction) {
                        IconButton(onClick = { data.dismiss() }, modifier = Modifier.size(48.dp)) {
                            Icon(WorkbenchIcons.Close, tr(R.string.ui_close), Modifier.size(18.dp))
                        }
                    }
                }
                data.visuals.actionLabel?.let { label ->
                    TextButton(
                        onClick = { data.performAction() },
                        modifier = Modifier.align(Alignment.End),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) { Text(label) }
                }
            }
        }
    }
}

/** A single connection notice for reconnecting, offline and setup states: one quiet line
 * beside the header's status glyph, plus the next action when there is one. */
@Composable internal fun ConnectionNotice(
    status: ConnectionStatus,
    detail: String,
    action: String? = null,
    onAction: () -> Unit = {},
) {
    val label = connectionLabel(status)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(Modifier.heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ConnectionIndicator(status, showLabel = false)
            Text(if (detail.startsWith(label)) detail else "$label · $detail", Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            action?.let { TextButton(onClick = onAction) { Text(it) } }
        }
    }
}

@Composable fun InfoCard(text: String, action: String? = null, onAction: () -> Unit = {}) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(14.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            if (action != null) TextButton(onClick = onAction, contentPadding = PaddingValues(top = 8.dp)) { Text(action) }
        }
    }
}

@Composable internal fun SyncStatusRow(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = accentColor(WorkbenchAccent.BLUE))
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal val knownTimelineKinds = dev.remotegpt.client.structuredToolKinds + setOf(
    "imageGeneration",
    "userMessage", "agentMessage", "plan", "commandExecution",
    "fileChange", "imageView", "dynamicToolCall", "contextCompaction", "reasoning",
)

@Composable fun TimelineCard(
    item: TimelineItem,
    preview: (String) -> Unit,
    assistantOutput: Boolean = false,
    assistantSyncing: Boolean = false,
    assistantConnected: Boolean = true,
    assistantShowSync: Boolean = true,
    imagePreviews: Map<String, String> = emptyMap(),
    imageLoading: Set<String> = emptySet(),
    onLoadImage: (String) -> Unit = {},
    preparsedMarkdown: Any? = null,
) {
    // Compaction is a lifecycle marker, with no parameters or summary body to expand.
    // Ignore the old placeholder text as well, so existing offline caches display correctly.
    if (item.kind == "contextCompaction") {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TaskStatusIcon(itemTaskStatus(item))
            Text(tr(if (item.complete) R.string.ui_context_compaction_completed else R.string.ui_context_compaction_running),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val user = item.kind == "userMessage"
    val questionReply = remember(item.kind, item.text) { if (user) UserQuestions.parseReply(item.text) else null }
    val tool = item.kind !in setOf("userMessage", "agentMessage", "plan")
    // Tool output is secondary context. Keep command results, reasoning and
    // failures compact by default; the final assistant answer stays open.
    var expanded by rememberSaveable(item.identityKey) { mutableStateOf(!tool || item.kind == "imageView" || item.kind == "imageGeneration") }
    Column(Modifier.fillMaxWidth().padding(start = if (user) 32.dp else 0.dp), horizontalAlignment = if (user) Alignment.End else Alignment.Start) {
        val content: @Composable () -> Unit = {
            Column(Modifier.padding(horizontal = if (user) 14.dp else 0.dp, vertical = if (user) 12.dp else 0.dp)) {
                // The answer needs no author label in a single-agent workspace.
                // Transport state appears only when it is not the quiet, synced default;
                // completion is shown once, beside the reply actions.
                if (assistantOutput && assistantShowSync && (assistantSyncing || !assistantConnected || !item.complete)) {
                    OutputSyncBadge(
                        active = !item.complete,
                        syncing = assistantSyncing,
                        connected = assistantConnected,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                if (tool) Row(
                    Modifier.fillMaxWidth()
                        .semantics { stateDescription = if (expanded) tr(R.string.ui_expanded) else tr(R.string.ui_collapsed) }
                        .clickable(role = Role.Button, onClickLabel = if (expanded) tr(R.string.ui_collapse_details) else tr(R.string.ui_expand_details)) { expanded = !expanded }
                        .heightIn(min = 48.dp).padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(when (item.kind) { "fileChange" -> WorkbenchIcons.Difference; "commandExecution" -> WorkbenchIcons.Terminal; "imageView", "imageGeneration" -> WorkbenchIcons.Image; else -> WorkbenchIcons.Checklist }, null, Modifier.size(16.dp),
                        tint = if (item.kind == "commandExecution") sessionColors().path else sessionColors().keyword)
                    Text(when (item.kind) { "fileChange" -> tr(R.string.ui_file_changes); "commandExecution" -> tr(R.string.ui_command_execution); "imageView" -> tr(R.string.ui_image_view); "imageGeneration" -> tr(R.string.chat_generated_image); "plan" -> tr(R.string.ui_execution_plan); "reasoning" -> tr(R.string.ui_reasoning_summary); "dynamicToolCall" -> item.dynamicToolCall?.displayName?.takeIf { it.isNotBlank() } ?: tr(R.string.ui_tool_call); else -> item.kind }, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TaskStatusIcon(itemTaskStatus(item))

                    DisclosureChevron(expanded, WorkbenchIcons.ChevronRight, null, MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // Messages stay open; tool details share the app's one disclosure motion.
                val details: @Composable () -> Unit = {
                    if (item.kind == "commandExecution") CommandExecutionContent(item)
                    else if (item.kind == "dynamicToolCall") DynamicToolCallContent(item)
                    else if (item.kind in dev.remotegpt.client.structuredToolKinds) {
                        CodeBlock(item.text, "json", item.kind, tr(R.string.ui_copy_record), initiallyWrapped = true)
                    }
                    else if (questionReply != null) QuestionReplyContent(questionReply)
                    else ChatSelectionContainer {
                        if (item.kind in setOf("agentMessage", "plan")) {
                            key(item.identityKey) {
                                StyledMarkdown(item.text.ifBlank { "…" }, item.complete, preparsedMarkdown as? PreparsedMarkdownBlock)
                            }
                        } else {
                            val displayText = if (item.kind !in knownTimelineKinds) {
                                tr(R.string.ui_unsupported_timeline_item, item.kind)
                            } else {
                                item.text.ifBlank {
                                    val status = itemTaskStatus(item)
                                    when {
                                        item.imagePaths.isNotEmpty() -> tr(R.string.ui_image_attachment)
                                        item.kind == "imageGeneration" && status == TaskStatus.COMPLETED ->
                                            tr(R.string.chat_image_preview_missing)
                                        status == TaskStatus.RUNNING -> tr(R.string.ui_running)
                                        else -> taskStatusLabel(status)
                                    }
                                }
                            }
                            Text(displayText, style = if (tool) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                                fontFamily = if (tool) FontFamily.Monospace else FontFamily.Default,
                                modifier = Modifier.padding(bottom = if (tool) 14.dp else 0.dp))
                        }
                    }
                    item.questions.forEach { question ->
                        Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(question.title, style = MaterialTheme.typography.bodyLarge)
                            question.options.forEach { option -> Text("• $option", style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                    if (item.imagePaths.isNotEmpty() && item.text.isNotBlank()) Spacer(Modifier.height(8.dp))
                    item.imagePaths.forEachIndexed { index, path ->
                        key(path, index) {
                            ConversationImage(
                                path = path,
                                local = imagePreviews[path],
                                loading = path in imageLoading,
                                onLoad = { onLoadImage(path) },
                                onOpen = { preview(path) },
                            )
                        }
                    }
                }
                if (!tool) details() else Disclosure(expanded) { Column { details() } }
            }
        }
        if (user) Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium,
            contentColor = MaterialTheme.colorScheme.onSurface, content = content)
        else content()
    }
}

/** Compact Markdown styling for the conversation stream.
 * The library defaults are tuned for documents and use display-sized headings;
 * chat answers need a smaller hierarchy and tighter blocks. */
@Composable private fun StyledMarkdown(content: String, complete: Boolean, preparsed: PreparsedMarkdownBlock? = null) {
    val colors = MaterialTheme.colorScheme
    val syntax = sessionColors()
    val body = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface)
    val compact = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface)
    val context = LocalContext.current
    val onMessage = LocalWorkbenchMessage.current
    var pendingUri by remember { mutableStateOf<String?>(null) }
    val safeUriHandler = remember(onMessage) {
        object : UriHandler {
            override fun openUri(uri: String) {
                val parsed = runCatching { Uri.parse(uri) }.getOrNull()
                val scheme = parsed?.scheme?.lowercase()
                if (scheme in setOf("https", "http") && !parsed?.host.isNullOrBlank()) {
                    pendingUri = uri
                } else {
                    onMessage(tr(R.string.ui_unsupported_link_scheme))
                }
            }
        }
    }
    CompositionLocalProvider(LocalUriHandler provides safeUriHandler) {
        Markdown(
            markdownState = if (preparsed != null) rememberPreparsedMarkdown(preparsed) else rememberChatMarkdown(content, complete),
            components = remember { chatMarkdownComponents() },
            imageTransformer = remember { NoOpImageTransformerImpl() },
            loading = { Text(content, style = body) },
            error = { Text(content, style = body) },
            success = { parsed, components, modifier -> StableMarkdownContent(parsed, components, modifier) },
            modifier = Modifier.fillMaxWidth(),
            colors = markdownColor(
                text = colors.onSurface,
                codeBackground = colors.surfaceContainerLow,
                inlineCodeBackground = syntax.path.copy(alpha = .08f),
                dividerColor = colors.outlineVariant,
                tableBackground = colors.surfaceContainerLow,
            ),
            typography = markdownTypography(
                h1 = MaterialTheme.typography.titleLarge.copy(color = syntax.path, fontWeight = FontWeight.Bold),
                h2 = MaterialTheme.typography.titleMedium.copy(color = syntax.path, fontWeight = FontWeight.Bold),
                h3 = body.copy(color = syntax.keyword, fontWeight = FontWeight.SemiBold),
                h4 = body.copy(fontWeight = FontWeight.SemiBold),
                h5 = body.copy(fontWeight = FontWeight.Medium),
                h6 = body.copy(fontWeight = FontWeight.Medium),
                text = body,
                code = compact.copy(fontFamily = FontFamily.Monospace, lineHeight = MaterialTheme.typography.bodyMedium.lineHeight),
                inlineCode = compact.copy(fontFamily = FontFamily.Monospace, color = syntax.path),
                quote = compact.copy(color = colors.onSurfaceVariant),
                paragraph = body,
                ordered = body,
                bullet = body,
                list = body,
                table = compact,
            ),
            padding = markdownPadding(
                block = 8.dp,
                list = 3.dp,
                listItemTop = 2.dp,
                listItemBottom = 2.dp,
                listIndent = 16.dp,
                codeBlock = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                blockQuote = PaddingValues(horizontal = 12.dp),
                blockQuoteText = PaddingValues(vertical = 4.dp),
                blockQuoteBar = PaddingValues.Absolute(left = 3.dp, top = 2.dp, right = 5.dp, bottom = 2.dp),
            ),
            dimens = markdownDimens(
                codeBackgroundCornerSize = 10.dp,
                blockQuoteThickness = 2.dp,
                tableCellPadding = 8.dp,
                tableCornerSize = 10.dp,
            ),
        )
    }
    pendingUri?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingUri = null },
            title = { Text(tr(R.string.ui_open_external_link)) },
            text = { Text(target, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace) },
            confirmButton = {
                TextButton(onClick = {
                    pendingUri = null
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                    } catch (_: ActivityNotFoundException) {
                        onMessage(tr(R.string.ui_cannot_open_link))
                    } catch (_: IllegalArgumentException) {
                        onMessage(tr(R.string.ui_unsupported_link_scheme))
                    }
                }) { Text(tr(R.string.ui_open_link)) }
            },
            dismissButton = { TextButton(onClick = { pendingUri = null }) { Text(tr(R.string.ui_cancel)) } },
        )
    }
}

internal fun sanitizeApprovalCommand(raw: String): Pair<String, Boolean> {
    var hasHidden = false
    val sb = StringBuilder(raw.length)
    for (ch in raw) {
        val isBidi = ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' || ch == '\u200E' || ch == '\u200F'
        val isSuspiciousControl = (ch.isISOControl() && ch != '\n' && ch != '\t')
        if (isBidi || isSuspiciousControl) {
            hasHidden = true
            sb.append("\\u%04X".format(ch.code))
        } else {
            sb.append(ch)
        }
    }
    return sb.toString() to hasHidden
}


/** A blocking request: amber edge and tint so it never reads like ordinary output. */
@Composable fun ApprovalCard(pending: PendingApproval, enabled: Boolean = true, onDecision: (String) -> Unit) {
    val req = pending.request
    val haptic = rememberHaptic()
    val amber = accentColor(WorkbenchAccent.AMBER)
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, amber.copy(alpha = .45f))) {
        Column(Modifier.fillMaxWidth()
            .drawBehind {
                drawRect(amber.copy(alpha = .06f))
                drawRect(amber, size = Size(4.dp.toPx(), size.height))
            }
            .padding(start = 20.dp, top = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Icon(WorkbenchIcons.FrontHand, null, Modifier.size(20.dp), tint = amber); Spacer(Modifier.width(8.dp)); Text(tr(R.string.ui_approval_required), style = MaterialTheme.typography.titleMedium) }
            if (req.command != null) {
                val rawCommand = req.command!!
                val (displayCommand, hasHiddenChars) = remember(rawCommand) { sanitizeApprovalCommand(rawCommand) }
                val totalLines = remember(displayCommand) { displayCommand.count { it == '\n' } + 1 }
                val truncated = remember(displayCommand) { codeSlice(displayCommand).end < displayCommand.length || totalLines > 12 }
                CodeBlock(displayCommand, "sh", tr(R.string.ui_output_command_short), tr(R.string.ui_copy_command), inlineControls = true)
                if (truncated) {
                    Text(
                        tr(R.string.ui_approval_command_truncated, totalLines),
                        style = MaterialTheme.typography.labelMedium,
                        color = LocalWorkbenchSemanticColors.current.warning,
                    )
                }
                if (hasHiddenChars) {
                    Text(
                        tr(R.string.ui_approval_hidden_chars_warning),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else SelectionContainer { Text(req.reason ?: tr(R.string.ui_codex_is_requesting_permission_to_modify_files), style = MaterialTheme.typography.bodyMedium) }
            req.workingDirectory?.let { Text(tr(R.string.ui_working_directory , it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            req.reason?.takeIf { req.command != null }?.let { Text(it) }
            req.writeRoot?.let { Text(tr(R.string.ui_requested_write_scope , it)) }
            req.networkHost?.let { Text(tr(R.string.ui_network_access , it)) }
            Text(tr(R.string.ui_permission_applies_to_this_operation_only_no), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (pending.submitted) Text(tr(R.string.ui_submitted_waiting_for_server_confirmation), style = MaterialTheme.typography.bodySmall)
            // "decline" lets the turn continue without this action; "cancel" also interrupts the turn.
            else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Button(onClick = { haptic(true); onDecision("accept") }, enabled = enabled) { Text(tr(R.string.ui_allow_once)) }
                OutlinedButton(onClick = { haptic(true); onDecision("decline") }, enabled = enabled) { Text(tr(R.string.ui_approval_decline_continue)) }
                TextButton(onClick = { haptic(false); onDecision("cancel") }, enabled = enabled,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(tr(R.string.ui_approval_cancel_turn)) }
            }
        }
    }
}

/** Pinned above the composer while a blocking request is scrolled out of view. */
@Composable internal fun PendingActionBanner(text: String, question: Boolean = false, onView: () -> Unit) {
    val amber = accentColor(WorkbenchAccent.AMBER)
    Surface(onClick = { onView() }, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(top = 8.dp),
        shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, amber.copy(alpha = .45f))) {
        Row(Modifier.fillMaxWidth().background(amber.copy(alpha = .08f)).heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            // Same glyphs as TaskStatusIcon: a shield for approvals, a bubble for questions.
            Icon(if (question) WorkbenchIcons.ChatBubbleOutline else WorkbenchIcons.FrontHand, null, Modifier.size(18.dp), tint = amber)
            Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(tr(R.string.ui_approval_view), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Preview(showBackground = true) @Composable private fun MessagePreview() = WorkbenchTheme {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        TimelineCard(TimelineItem("1", "t", "userMessage", tr(R.string.ui_check_connection_recovery_and_avoid_duplicate_messages), true), {})
        TimelineCard(TimelineItem("2", "t", "agentMessage", tr(R.string.ui_found_the_connection_recovery_logic_n_ni), true), {})
        TimelineCard(TimelineItem("3", "t", "commandExecution", "git status --short\nWorking tree clean", true), {})
    }
}
