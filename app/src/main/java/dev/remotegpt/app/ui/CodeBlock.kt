@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.remotegpt.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.remotegpt.app.R
import dev.remotegpt.app.tr
import dev.remotegpt.client.TimelineItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class CodeDocument(val code: HighlightedCode, val pages: List<CodeSlice>, val shortened: Boolean)

/** One worker per visible block, conflating streaming updates without reparsing
 * on the UI thread. Disposing/collapsing the block also disposes its worker. */
@Composable private fun rememberCodeDocument(source: String, language: String, full: Boolean): CodeDocument? {
    val latest by rememberUpdatedState(Triple(source, language, full))
    var document by remember { mutableStateOf<CodeDocument?>(null) }
    LaunchedEffect(Unit) {
        snapshotFlow { latest }.conflate().collect { (raw, lang, all) ->
            document = withContext(Dispatchers.Default) {
                val end = if (all) raw.length else codeSlice(raw).end
                val highlighted = highlightCode(raw.substring(0, end), lang)
                CodeDocument(highlighted, if (all) codePages(highlighted.text) else emptyList(), end < raw.length)
            }
            delay(120)
        }
    }
    return document
}

@Composable internal fun CodeBlock(
    source: String,
    language: String = "text",
    title: String = language,
    copyLabel: String = tr(R.string.ui_copy_code),
    framed: Boolean = true,
    initiallyWrapped: Boolean = language in setOf("sh", "bash", "zsh", "shell", "shellscript", "output", "text"),
    /** Short, always-wrapped snippets (a single command) keep copy beside the text instead of a header row. */
    inlineControls: Boolean = false,
) {
    var wrap by rememberSaveable { mutableStateOf(initiallyWrapped || inlineControls) }
    var full by rememberSaveable { mutableStateOf(false) }
    var overflow by remember { mutableStateOf(false) }
    val document = rememberCodeDocument(source, language, full = false)
    val initialCode = remember(source, language) {
        val slice = codeSlice(source)
        val raw = source.substring(0, slice.end)
        HighlightedCode(if (language == "output") cleanCommandOutput(raw) else raw, emptyList())
    }
    val content: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth()) {
            val code: @Composable (Modifier) -> Unit = { modifier ->
                Box(modifier) {
                    ChatSelectionContainer {
                        val preview = document?.code ?: initialCode
                        val target = rememberRenderedTarget(LocalCodeNode.current, preview.text)
                        CodeText(preview, wrap, language !in setOf("output", "text", "diff", "patch"),
                            maxLines = 12, target = target, onOverflow = { overflow = it })
                    }
                }
            }
            if (inlineControls) Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.Top) {
                // 6dp + the text's 8dp inset centers the first 20sp line on the 48dp button.
                if (language == "sh") Text("$", Modifier.padding(start = 12.dp, top = 14.dp),
                    style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp,
                        fontWeight = FontWeight.Bold), color = sessionColors().added)
                code(Modifier.weight(1f).padding(top = 6.dp, bottom = 6.dp))
                Column {
                    ConversationCopyButton(source, copyLabel, commandOutput = language == "output")
                    if (document?.shortened == true || overflow) ConversationActionButton(
                        WorkbenchIcons.Fullscreen, tr(R.string.ui_view_full_content), { full = true })
                }
            } else {
                CodeToolbar(title, source, copyLabel, wrap, initiallyWrapped, { wrap = !wrap }, language == "output",
                    onExpand = if (document?.shortened == true || overflow) ({ full = true }) else null)
                code(Modifier.fillMaxWidth())
            }
        }
    }
    if (framed) Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f)), content = content)
    else content()
    if (full) FullCodeDialog(source, language, title, copyLabel, wrap, initiallyWrapped, { wrap = !wrap }) { full = false }
}

@Composable private fun CodeToolbar(title: String, source: String, copyLabel: String, wrap: Boolean, defaultWrap: Boolean,
    onWrap: () -> Unit, commandOutput: Boolean, onExpand: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        WrapControl(wrap, defaultWrap, onWrap)
        if (onExpand != null) ConversationActionButton(WorkbenchIcons.Fullscreen, tr(R.string.ui_view_full_content), onExpand)
        ConversationCopyButton(source, copyLabel, commandOutput = commandOutput)
    }
}

/** Resting default stays visually quiet; a compact pill appears only when toggled away from default. */
@Composable private fun WrapControl(wrap: Boolean, defaultWrap: Boolean, onWrap: () -> Unit) {
    val customized = wrap != defaultWrap
    val haptic = rememberHaptic()
    val interaction = remember { MutableInteractionSource() }
    val label = tr(R.string.ui_wrap_lines)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconToggleButton(checked = wrap, onCheckedChange = { haptic(false); onWrap() },
            interactionSource = interaction,
            modifier = Modifier.workbenchPressScale(true, interaction).semantics {
                stateDescription = if (wrap) tr(R.string.ui_wrap_enabled) else tr(R.string.ui_wrap_disabled)
            },
            colors = IconButtonDefaults.iconToggleButtonColors(
                containerColor = Color.Transparent,
                checkedContainerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                checkedContentColor = if (customized) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )) {
            Box(
                modifier = Modifier.size(30.dp).background(
                    if (customized) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
                    MaterialTheme.shapes.extraSmall,
                ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    WorkbenchIcons.WrapText,
                    label,
                    Modifier.size(18.dp),
                    tint = if (customized) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable private fun codeColors(): Map<CodeTone, Color> {
    val colors = MaterialTheme.colorScheme
    val syntax = sessionColors()
    return remember(colors, syntax) { mapOf(
        CodeTone.KEYWORD to syntax.keyword, CodeTone.COMMAND to syntax.path,
        CodeTone.STRING to syntax.added, CodeTone.ADD to syntax.added,
        CodeTone.NUMBER to syntax.literal, CodeTone.VARIABLE to syntax.path,
        CodeTone.OPTION to syntax.keyword, CodeTone.COMMENT to colors.onSurfaceVariant,
        CodeTone.OPERATOR to colors.onSurface, CodeTone.REMOVE to syntax.removed,
        CodeTone.META to syntax.path,
    ) }
}

@Composable private fun CodeText(code: HighlightedCode, wrap: Boolean, indentWrappedLines: Boolean, slice: CodeSlice? = null,
    maxLines: Int = Int.MAX_VALUE, horizontalScrollState: ScrollState? = null,
    target: RenderedTarget? = null, onOverflow: (Boolean) -> Unit = {}) {
    val colors = codeColors()
    val annotated = remember(code, colors, slice) {
        val start = slice?.start ?: 0
        val end = slice?.end ?: code.text.length
        val visible = code.text.substring(start, end)
        // A full patch can exceed the lexer budget. Only style mounted pages.
        val pageDiff = code.diff && slice != null
        val offset = if (pageDiff) 0 else start
        val tokens = if (pageDiff) highlightCode(visible, "diff").tokens else code.tokens
        buildAnnotatedString {
            append(visible)
            tokens.forEach { token ->
                val from = maxOf(0, token.start - offset)
                val to = minOf(visible.length, token.end - offset)
                if (from < to) addStyle(SpanStyle(color = colors.getValue(token.tone)), from, to)
            }
        }
    }
    // Draw each patch line behind its actual layout. Wrapped lines share a gutter,
    // and horizontal scrolling doesn't move the tint or affect text selection.
    var layout by remember(annotated) { mutableStateOf<TextLayoutResult?>(null) }
    val patch = if (!code.diff) Modifier else Modifier.drawBehind {
        val text = layout ?: return@drawBehind
        if (text.lineCount == 0) return@drawBehind
        val visibleEnd = text.getLineEnd(text.lineCount - 1)
        for (span in annotated.spanStyles) {
            if (span.start >= visibleEnd) break
            val header = span.item.color == colors[CodeTone.META]
            val top = text.getLineTop(text.getLineForOffset(span.start))
            val bottom = text.getLineBottom(text.getLineForOffset(minOf(visibleEnd, span.end) - 1))
            drawRect(span.item.color.copy(alpha = if (header) .07f else .12f),
                Offset(0f, top), Size(size.width, bottom - top))
            if (!header) drawRect(span.item.color.copy(alpha = .85f),
                Offset(0f, top), Size(2.dp.toPx(), bottom - top))
        }
    }
    // Keep a delayed highlight/layout update inside this code block. This is
    // especially important for approval cards, where the command is followed
    // by explanatory text in the same parent column.
    val scroll = horizontalScrollState ?: rememberScrollState()
    Box(Modifier.fillMaxWidth().clipToBounds().padding(vertical = if (slice == null) 8.dp else 0.dp)
        .then(patch).padding(horizontal = 12.dp)) {
        Text(annotated,
            modifier = (if (wrap) Modifier.fillMaxWidth() else Modifier.horizontalScroll(scroll)).selectableRun(target),
            style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp,
                fontWeight = FontWeight.Normal, letterSpacing = 0.sp, textDirection = TextDirection.Ltr,
                textIndent = if (wrap && indentWrappedLines) TextIndent(restLine = 1.2.em) else TextIndent.None),
            color = MaterialTheme.colorScheme.onSurface, softWrap = wrap, maxLines = maxLines,
            // Compose treats softWrap=false + Ellipsis as a single line, even
            // when the source contains newlines. Scrolling code must use Clip.
            overflow = if (wrap) TextOverflow.Ellipsis else TextOverflow.Clip,
            onTextLayout = {
                if (code.diff) layout = it
                if (target != null) {
                    target.layout = it
                    val last = it.lineCount - 1
                    target.run.visibleEnd = when {
                        last < 0 -> 0
                        it.didOverflowHeight || it.isLineEllipsized(last) -> it.getLineEnd(last, visibleEnd = true)
                        else -> annotated.length
                    }
                }
                onOverflow(it.didOverflowHeight)
            })
    }
}

@Composable private fun FullCodeDialog(source: String, language: String, title: String, copyLabel: String,
    wrap: Boolean, defaultWrap: Boolean, onWrap: () -> Unit, onClose: () -> Unit) {
    val document = rememberCodeDocument(source, language, full = true)
    val dialogSnackbars = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val sharedHorizontalScroll = rememberScrollState()
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(LocalWorkbenchMessage provides { msg ->
            scope.launch { dialogSnackbars.showSnackbar(msg, withDismissAction = true) }
        }) {
            Scaffold(
                snackbarHost = { WorkbenchSnackbarHost(dialogSnackbars) },
                topBar = {
                    TopAppBar(
                        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        navigationIcon = {
                            IconButton(onClick = onClose) { Icon(WorkbenchIcons.ArrowBack, tr(R.string.ui_back_to_session)) }
                        },
                        actions = { WrapControl(wrap, defaultWrap, onWrap); ConversationCopyButton(source, copyLabel, commandOutput = language == "output") },
                    )
                },
            ) { padding ->
                val current = document
                if (current == null) Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                else SelectionContainer {
                    LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(vertical = 12.dp)) {
                        items(current.pages, key = { it.start }) { page ->
                            CodeText(current.code, wrap, language !in setOf("output", "text", "diff", "patch"), page,
                                horizontalScrollState = sharedHorizontalScroll)
                        }
                    }
                }
            }
        }
    }
}

@Composable internal fun CommandExecutionContent(item: TimelineItem) {
    val details = item.commandExecution
    if (details == null) {
        CodeBlock(item.text, title = tr(R.string.ui_original_record), copyLabel = tr(R.string.ui_copy_record))
        return
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.small,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f))) {
        Column {
            Column(
                modifier = Modifier.fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = .65f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TaskStatusLabel(itemTaskStatus(item))
                    // Exit code 0 restates "completed"; only a non-zero code adds information.
                    details.exitCode?.takeIf { it != 0 }?.let { Text(tr(R.string.ui_exit_code, it), style = MaterialTheme.typography.bodySmall, color = sessionColors().removed) }
                    details.durationMs?.let { ms ->
                        val duration = durationText(ms)
                        Text(tr(duration.id, *duration.args.toTypedArray()),
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                details.workingDirectory?.takeIf { it.isNotBlank() }?.let {
                    SelectionContainer {
                        Text(it, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = sessionColors().path, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f))
            details.command?.let { command ->
                CodeBlock(command, "sh", tr(R.string.ui_output_command_short), tr(R.string.ui_copy_command), framed = false,
                    inlineControls = true)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f))
            }
            if (details.outputTruncated) Text(tr(R.string.ui_cached_output_tail), Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (item.text.isNotEmpty()) CodeBlock(item.text, "output", tr(R.string.ui_command_output), tr(R.string.ui_copy_output), framed = false)
            else Text(tr(if (item.isRunningCommand()) R.string.ui_waiting_command_output else R.string.ui_no_command_output),
                Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal data class DurationText(@param:androidx.annotation.StringRes val id: Int, val args: List<Any>)

/** 850 ms · 2.1 s · 1 min 12 s; tenths are truncated so 59 999 ms never reads as 60.0 s. */
internal fun durationText(ms: Long): DurationText {
    val value = ms.coerceAtLeast(0)
    return when {
        value < 1_000 -> DurationText(R.string.ui_duration_ms, listOf(value))
        value < 60_000 -> DurationText(R.string.ui_duration_seconds,
            listOf("${value / 1_000}.${value % 1_000 / 100}"))
        else -> DurationText(R.string.ui_duration_minutes, listOf(value / 60_000, value % 60_000 / 1_000))
    }
}
