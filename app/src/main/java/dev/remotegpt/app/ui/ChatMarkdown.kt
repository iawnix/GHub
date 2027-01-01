@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.remotegpt.app.ui

import dev.remotegpt.app.tr
import dev.remotegpt.app.R

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.mikepenz.markdown.annotator.annotatorSettings
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import org.intellij.markdown.ast.findChildOfType
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mikepenz.markdown.compose.MarkdownElement
import com.mikepenz.markdown.compose.elements.MarkdownText
import com.mikepenz.markdown.compose.components.*
import com.mikepenz.markdown.model.*
import com.mikepenz.markdown.model.State
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.*
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes

@Immutable
internal class PreparsedMarkdownBlock(
    val block: ChatMarkdownBlock,
    val links: ReferenceLinkHandler,
) {
    fun toState(): State.Success = State.Success(
        node = ChatMarkdownRoot(block.node, listOf(block)),
        content = block.source,
        linksLookedUp = true,
        referenceLinkHandler = links,
    )
}

private class ChatMarkdownState(initial: State = State.Loading()) : MarkdownState {
    override val state = MutableStateFlow(initial)
    override val links = MutableStateFlow<Map<String, String?>>(emptyMap())
    override suspend fun parse(): State = state.value
    fun update(next: State) {
        if (state.value !== next) state.value = next
    }
}

@Composable internal fun rememberPreparsedMarkdown(preparsed: PreparsedMarkdownBlock): MarkdownState {
    val current = remember(preparsed.block, preparsed.links) { preparsed.toState() }
    val state = remember { ChatMarkdownState(current) }
    SideEffect { state.update(current) }
    return state
}

@Composable internal fun rememberChatMarkdown(content: String, complete: Boolean): MarkdownState {
    val state = remember { ChatMarkdownState() }
    val parser = remember { ChatMarkdownParser() }
    val latest by rememberUpdatedState(content to complete)
    LaunchedEffect(state) {
        // Conflate intermediate deltas, but let each parse finish. Never replace
        // an existing result with a Loading/empty view while new text is parsed.
        snapshotFlow { latest }.conflate().collect { (text, done) ->
            try {
                state.state.value = withContext(Dispatchers.Default) { parser.parse(text) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { state.state.value = State.Error(e) }
            if (!done) delay(120)
        }
    }
    return state
}

@Composable internal fun StableMarkdownContent(state: State.Success, components: MarkdownComponents, modifier: Modifier) {
    Column(modifier) {
        val blocks = (state.node as ChatMarkdownRoot).blocks
        // Blocks present at first composition (history, scrolling back) never fade; blocks a
        // streaming reply appends fade in, which softens the chunked growth of the text.
        val initial = remember { blocks.mapTo(HashSet()) { it.offset } }
        blocks.forEach { block ->
            key(block.offset) { AppearOnce(block.offset !in initial) { StableMarkdownBlock(block, components) } }
        }
    }
}

@Composable private fun StableMarkdownBlock(block: ChatMarkdownBlock, components: MarkdownComponents) {
    CompositionLocalProvider(LocalReplyBlock provides block) {
        MathMarkdownContent(block.source, block.node) { MarkdownElement(block.node, components, block.source) }
    }
}

// Decorate plain paths and paired diff stats without inserting characters.
private val sessionReference = Regex(
    """(?:^|[\s(（])((?:[.~]?/)?(?:[\w.-]{1,64}/){0,8}[\w.-]{1,96}\.(?:py|kt|sh|rs|cpp|json|ya?ml|md|tsx?|jsx?|toml|log|txt)(?::\d+)?)(?![\w./])""" +
        """|(\+\d{1,8})[ \t]{1,4}([−-]\d{1,8})(?![\d.])""",
)

// Use the renderer's own annotator and MarkdownText so links, emphasis and inline
// placeholders keep the same metrics and offsets as the text the user can see.
@Composable private fun ChatText(
    source: String, node: ASTNode, style: TextStyle, heading: Boolean = false, row: Int? = null,
) {
    val settings = annotatorSettings()
    val annotated = remember(source, node, style, settings) {
        buildAnnotatedString {
            pushStyle(style.toSpanStyle())
            buildMarkdownAnnotatedString(content = source, node = node, annotatorSettings = settings)
            pop()
        }
    }
    val syntax = sessionColors()
    val text = remember(annotated, syntax) {
        val matches = sessionReference.findAll(annotated.text.take(8192)).take(96)
        buildAnnotatedString {
            append(annotated)
            for (match in matches) {
                for (index in 1..3) {
                    val range = match.groups[index]?.range ?: continue
                    val color = when (index) { 1 -> syntax.path; 2 -> syntax.added; else -> syntax.removed }
                    addStyle(SpanStyle(color = color), range.first, range.last + 1)
                }
            }
        }
    }
    val target = rememberRenderedTarget(node, text.text, row = row)
    val modifier = if (heading) Modifier.semantics { heading() } else Modifier
    if (target == null) MarkdownText(text, modifier, style)
    else MarkdownText(text, modifier.selectableRun(target), style, onTextLayout = { layout, _ -> target.layout = layout })
}

internal fun chatMarkdownComponents(): MarkdownComponents {
    lateinit var components: MarkdownComponents
    fun heading(style: (MarkdownComponentModel) -> TextStyle): MarkdownComponent = { model ->
        MathInlineWidth {
            val node = model.node.findChildOfType(MarkdownTokenTypes.ATX_CONTENT)
                ?: model.node.findChildOfType(MarkdownTokenTypes.SETEXT_CONTENT) ?: model.node
            ChatText(model.content, node, style(model), heading = true)
        }
    }
    components = markdownComponents(
        paragraph = { model -> MathInlineWidth { ChatText(model.content, model.node, model.typography.paragraph) } },
        heading1 = heading { it.typography.h1 },
        heading2 = heading { it.typography.h2 },
        heading3 = heading { it.typography.h3 },
        heading4 = heading { it.typography.h4 },
        heading5 = heading { it.typography.h5 },
        heading6 = heading { it.typography.h6 },
        setextHeading1 = heading { it.typography.h1 },
        setextHeading2 = heading { it.typography.h2 },
        table = { ChatTable(it, components) },
        codeFence = { ChatCode(it, fenced = true) },
        codeBlock = { ChatCode(it, fenced = false) },
        custom = { type, model ->
            if (type == MATH_DISPLAY) DisplayMath(model.content.substring(model.node.startOffset, model.node.endOffset), model.node)
            else model.node.children.forEach { MarkdownElement(it, components, model.content) }
        },
    )
    return components
}

@Composable private fun ChatCode(model: MarkdownComponentModel, fenced: Boolean) {
    val node = model.node
    val language = node.children.firstOrNull { it.type == MarkdownTokenTypes.FENCE_LANG }?.let { model.content.substring(it.startOffset, it.endOffset) }.orEmpty()
    val code = if (fenced) {
        val raw = model.content.substring(node.startOffset, node.endOffset)
        val start = raw.indexOf('\n').let { if (it < 0) raw.length else it + 1 }
        val end = node.children.firstOrNull { it.type == MarkdownTokenTypes.CODE_FENCE_END }?.startOffset?.minus(node.startOffset) ?: raw.length
        raw.substring(start.coerceAtMost(end), end)
    } else model.content.substring(node.startOffset, node.endOffset).lines().joinToString("\n") { it.removePrefix("    ") }
    CompositionLocalProvider(LocalCodeNode provides node) {
        CodeBlock(code, language, language.ifBlank { tr(R.string.ui_code) })
    }
}

@Composable private fun ChatTable(model: MarkdownComponentModel, components: MarkdownComponents, fullScreen: Boolean = false) {
    val rows = model.node.children.filter { it.type == GFMElementTypes.HEADER || it.type == GFMElementTypes.ROW }
    val count = rows.firstOrNull()?.children?.count { it.type == GFMTokenTypes.CELL } ?: 0
    if (count == 0) { Text(model.content.substring(model.node.startOffset, model.node.endOffset)); return }
    var expanded by rememberSaveable(model.node.startOffset) { mutableStateOf(false) }
    var showAll by rememberSaveable(model.node.startOffset) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val text = model.content.substring(model.node.startOffset, model.node.endOffset)
    val alignments = model.node.children.firstOrNull { it.type == GFMTokenTypes.TABLE_SEPARATOR }?.let {
        model.content.substring(it.startOffset, it.endOffset).trim().trim('|').split('|').map { cell ->
            val value = cell.trim()
            when {
                value.startsWith(':') && value.endsWith(':') -> TextAlign.Center
                value.endsWith(':') -> TextAlign.End
                else -> TextAlign.Start
            }
        }
    }.orEmpty()
    val fontScale = LocalDensity.current.fontScale
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            if (!fullScreen) ConversationActionButton(WorkbenchIcons.Fullscreen, tr(R.string.ui_expand_table), { expanded = true })
            ConversationCopyButton(text, tr(R.string.ui_copy_table))
        }
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.small) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val minimum = (if (count == 2) 120 else 152).dp * fontScale
                val total = maxOf(maxWidth, minimum * count)
                val widths = if (count == 2) listOf(maxOf(minimum, total * .35f), total - maxOf(minimum, total * .35f)) else List(count) { total / count }
                Column(Modifier.horizontalScroll(scroll).width(total)) {
                    val visible = if (!fullScreen && !showAll && rows.size > 13) rows.take(7) else rows
                    visible.forEachIndexed { index, row ->
                        val isHeader = row.type == GFMElementTypes.HEADER
                        val cells = row.children.filter { it.type == GFMTokenTypes.CELL }
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            Modifier.fillMaxWidth().then(
                                if (isHeader) Modifier.background(MaterialTheme.colorScheme.surfaceContainer) else Modifier
                            ),
                            verticalAlignment = Alignment.Top,
                        ) {
                            repeat(count) { column ->
                                val alignment = alignments.getOrNull(column) ?: TextAlign.Start
                                Box(Modifier.width(widths[column]).padding(10.dp), contentAlignment = when (alignment) {
                                    TextAlign.End -> Alignment.TopEnd
                                    TextAlign.Center -> Alignment.TopCenter
                                    else -> Alignment.TopStart
                                }) {
                                    cells.getOrNull(column)?.let { cell ->
                                        // A cell is an inline container, not a list of separate
                                        // blocks. Keep links, emphasis and formulas on one text run.
                                        MathMarkdownContent(model.content, cell) {
                                            MathInlineWidth {
                                                ChatText(model.content, cell,
                                                    style = model.typography.table.copy(
                                                        textAlign = alignment,
                                                        fontWeight = if (isHeader) FontWeight.SemiBold else model.typography.table.fontWeight,
                                                    ), row = row.startOffset)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (scroll.maxValue > 0) {
            Text(tr(R.string.ui_swipe_sideways_to_view), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            LinearProgressIndicator(progress = { (scroll.value.toFloat() / scroll.maxValue).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(2.dp))
        }
        if (!fullScreen && rows.size > 13) TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) tr(R.string.ui_collapse_table) else tr(R.string.ui_show_all_rows , rows.size - 1)) }
    }
    if (expanded && !fullScreen) {
        val dialogSnackbars = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        Dialog(onDismissRequest = { expanded = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            CompositionLocalProvider(LocalChatSelection provides null, LocalWorkbenchMessage provides { msg ->
                scope.launch { dialogSnackbars.showSnackbar(msg, withDismissAction = true) }
            }) {
                Scaffold(
                    snackbarHost = { WorkbenchSnackbarHost(dialogSnackbars) },
                    topBar = { TopAppBar(title = { Text(tr(R.string.ui_table)) }, navigationIcon = { IconButton(onClick = { expanded = false }) { Icon(WorkbenchIcons.ArrowBack, tr(R.string.ui_back_to_session)) } }) },
                ) { padding ->
                    SelectionContainer {
                        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp)) {
                            ChatTable(model, components, fullScreen = true)
                        }
                    }
                }
            }
        }
    }
}
