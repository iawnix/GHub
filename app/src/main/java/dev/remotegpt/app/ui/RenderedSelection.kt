package dev.remotegpt.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import dev.remotegpt.app.R
import dev.remotegpt.app.tr
import org.intellij.markdown.ast.ASTNode
import kotlin.math.roundToInt

internal val LocalChatSelection = staticCompositionLocalOf<ChatSelection?> { null }
internal val LocalReplyId = staticCompositionLocalOf<String?> { null }
internal val LocalReplyBlock = staticCompositionLocalOf<ChatMarkdownBlock?> { null }
internal val LocalCodeNode = staticCompositionLocalOf<ASTNode?> { null }

@Composable internal fun ChatSelectionContainer(content: @Composable () -> Unit) {
    if (LocalChatSelection.current == null) SelectionContainer(content = content) else content()
}

// The node's source offset orders runs. The index within it is in rendered UTF-16 text,
// so punctuation consumed by the Markdown renderer never shifts a selection endpoint.
internal data class TextPoint(val node: Int, val index: Int) : Comparable<TextPoint> {
    override fun compareTo(other: TextPoint) = compareValuesBy(this, other, TextPoint::node, TextPoint::index)
}

internal data class RenderedRun(
    val offset: Int, val block: Int, val text: String, val prefix: String = "", val tableRow: Int? = null,
) {
    // Keep the measured end with the captured text even after the layout is recycled.
    var visibleEnd: Int = text.length

    fun range(first: TextPoint, last: TextPoint): TextRange? {
        if (offset !in first.node..last.node) return null
        val start = if (offset == first.node) first.index.coerceIn(0, visibleEnd) else 0
        val end = if (offset == last.node) last.index.coerceIn(0, visibleEnd) else visibleEnd
        return if (start < end) TextRange(start, end) else null
    }
}

internal fun selectionText(runs: Collection<RenderedRun>, first: TextPoint, last: TextPoint) = buildString {
    // Bail out before materializing a potentially huge selection on the UI
    // thread. Keep one extra character so the toolbar can report the limit.
    fun appendChecked(value: String, start: Int, end: Int): Boolean {
        val available = (MAX_CLIPBOARD_CHARS + 1 - length).coerceAtLeast(0)
        append(value, start, start + minOf(available, end - start))
        return length <= MAX_CLIPBOARD_CHARS
    }
    var previous: RenderedRun? = null
    for (run in runs.sortedBy { it.offset }) {
        val range = run.range(first, last) ?: continue
        val prior = previous
        if (prior != null) {
            if (run.tableRow != null && prior.tableRow == run.tableRow) append('\t')
            else {
                val breaks = if (prior.block == run.block) 1 else 2
                repeat((breaks - if (endsWith('\n')) 1 else 0).coerceAtLeast(0)) { append('\n') }
            }
        }
        if (range.start == 0 && !appendChecked(run.prefix, 0, run.prefix.length)) break
        if (!appendChecked(run.text, range.start, range.end)) break
        previous = run
    }
}

/** Only attached runs retain a layout. A selection keeps plain text as LazyColumn recycles rows. */
internal class RenderedTarget(val reply: String, val run: RenderedRun, val atomic: Boolean) {
    var layout: TextLayoutResult? = null
    var coordinates: LayoutCoordinates? = null
    fun bounds(): Rect? {
        val c = coordinates?.takeIf { it.isAttached } ?: return null
        return Rect(c.positionInRoot(), c.size.toSize())
    }

    fun hit(position: Offset, word: Boolean): TextRange? {
        if (atomic) return TextRange(0, run.text.length)
        val result = layout ?: return null
        val length = minOf(run.visibleEnd, result.layoutInput.text.length)
        if (length == 0) return null
        // An inline formula is an InlineTextContent placeholder whose alternate text is
        // its original LaTeX, delimiters included. Never leave the cursor inside it.
        val index = result.getOffsetForPosition(position).coerceIn(0, length)
        result.layoutInput.placeholders.forEachIndexed { i, range ->
            if (result.placeholderRects.getOrNull(i)?.contains(position) == true ||
                index > range.start && index < range.end) return TextRange(range.start, range.end)
        }
        // Raw fallback text may wrap. At a delimiter, distinguish the last half of
        // its glyph from a cursor in the adjacent prose at the same offset.
        result.layoutInput.text.getStringAnnotations(FALLBACK_MATH_TAG,
            (index - 1).coerceAtLeast(0), (index + 1).coerceAtMost(length)).forEach { range ->
            if (index > range.start && index < range.end ||
                index == range.start && result.getBoundingBox(range.start).contains(position) ||
                index == range.end && result.getBoundingBox(range.end - 1).contains(position))
                return TextRange(range.start, range.end)
        }
        if (!word) return TextRange(index)
        val char = index.coerceAtMost(length - 1)
        val boundary = result.getWordBoundary(char)
        return if (boundary.collapsed) TextRange(char, char + 1)
            else TextRange(boundary.min, minOf(boundary.max, length))
    }

    fun handle(index: Int, start: Boolean): Offset? {
        val rect = bounds() ?: return null
        if (atomic) return if (start) rect.bottomLeft else rect.bottomRight
        val result = layout ?: return null
        val i = index.coerceIn(0, minOf(run.visibleEnd, result.layoutInput.text.length))
        val line = result.getLineForOffset(if (start) i else (i - 1).coerceAtLeast(0))
        val x = if (!start && i == result.getLineEnd(line)) result.getLineRight(line)
            else result.getHorizontalPosition(i, usePrimaryDirection = true)
        return rect.topLeft + Offset(x, result.getLineBottom(line))
    }
}

@Composable internal fun rememberRenderedTarget(
    node: ASTNode?, text: String, atomic: Boolean = false, row: Int? = null,
): RenderedTarget? {
    val reply = LocalReplyId.current ?: return null
    val block = LocalReplyBlock.current ?: return null
    val selection = LocalChatSelection.current ?: return null
    if (node == null || text.isEmpty()) return null
    val target = remember(reply, block, node, text, atomic, row) {
        val start = node.startOffset
        val line = block.source.lastIndexOf('\n', start - 1) + 1
        val prefix = if (row == null && start > line)
            block.source.substring(line, start).takeIf { listMarker.matches(it) }.orEmpty() else ""
        RenderedTarget(reply, RenderedRun(block.offset + start, block.offset, text, prefix,
            row?.let { it + block.offset }), atomic)
    }
    DisposableEffect(selection, target) {
        selection.attach(target)
        onDispose { selection.detach(target) }
    }
    return target
}

private val listMarker = Regex("""\s*(?:[-*+]|\d+[.)])\s+""")

@Composable internal fun Modifier.selectableRun(target: RenderedTarget?): Modifier {
    if (target == null) return this
    val selection = LocalChatSelection.current ?: return this
    val color = MaterialTheme.colorScheme.primary.copy(alpha = .29f)
    return onGloballyPositioned {
        target.coordinates = it
        selection.updateHandles(target)
    }.drawWithContent {
        drawContent()
        val range = selection.range(target) ?: return@drawWithContent
        if (target.atomic) drawRect(color)
        else target.layout?.let { layout ->
            val end = range.end.coerceAtMost(layout.layoutInput.text.length)
            if (range.start < end) drawPath(layout.getPathForRange(range.start, end), color)
        }
    }
}

private data class Span(val reply: String, val first: TextPoint, val last: TextPoint)

internal class ChatSelection {
    private val targets = mutableSetOf<RenderedTarget>()
    private val captured = mutableMapOf<Int, RenderedRun>()
    private var span by mutableStateOf<Span?>(null)
    private var anchor: Span? = null
    var origin = Offset.Zero
    var drag by mutableStateOf<Offset?>(null)
    var handles by mutableStateOf<Pair<Offset?, Offset?>>(null to null)
        private set
    val active by derivedStateOf { span != null }

    fun attach(target: RenderedTarget) {
        targets += target
        if (span?.reply == target.reply) captured[target.run.offset] = target.run
    }

    fun detach(target: RenderedTarget) {
        targets -= target
        updateHandles(target)
    }

    fun updateHandles(moved: RenderedTarget? = null) {
        val current = span ?: return
        if (moved != null && (moved.reply != current.reply ||
            moved.run.offset != current.first.node && moved.run.offset != current.last.node)) return
        fun position(point: TextPoint, start: Boolean): Offset? = targets.firstOrNull {
            it.reply == current.reply && it.run.offset == point.node
        }?.handle(point.index, start)?.minus(origin)
        handles = position(current.first, true) to position(current.last, false)
    }

    fun clear() {
        span = null
        anchor = null
        captured.clear()
        handles = null to null
        drag = null
    }

    fun range(target: RenderedTarget): TextRange? = span?.takeIf { it.reply == target.reply }
        ?.let { target.run.range(it.first, it.last) }

    fun copyText() = span?.let { selectionText(captured.values, it.first, it.last) }.orEmpty()

    private fun targetAt(point: Offset, reply: String?): RenderedTarget? {
        var best: RenderedTarget? = null
        var sameLine = false
        var distance = Float.POSITIVE_INFINITY
        for (target in targets) {
            if (reply != null && reply != target.reply) continue
            val b = target.bounds() ?: continue
            val dx = point.x - point.x.coerceIn(b.left, b.right)
            val dy = point.y - point.y.coerceIn(b.top, b.bottom)
            if (dx == 0f && dy == 0f) return target
            if (reply == null) continue
            if (sameLine && dy != 0f) continue
            val d = dy * dy * 16 + dx * dx
            if (d < distance || !sameLine && dy == 0f) {
                sameLine = dy == 0f
                best = target
                distance = d
            }
        }
        return best
    }

    fun contains(position: Offset) = targetAt(position + origin, null) != null

    fun begin(position: Offset): Boolean {
        val point = position + origin
        val target = targetAt(point, null) ?: return false
        val hit = target.hit(point - (target.bounds() ?: return false).topLeft, true) ?: return false
        clear()
        targets.filter { it.reply == target.reply }.forEach { captured[it.run.offset] = it.run }
        val selected = Span(target.reply, TextPoint(target.run.offset, hit.min), TextPoint(target.run.offset, hit.max))
        anchor = selected
        span = selected
        updateHandles()
        return true
    }

    fun grab(position: Offset, radius: Float): Offset? {
        val current = span ?: return null
        val (a, b) = handles
        val start = a?.plus(Offset(-radius / 3, radius / 3))
        val end = b?.plus(Offset(radius / 3, radius / 3))
        val da = start?.minus(position)?.getDistance() ?: Float.POSITIVE_INFINITY
        val db = end?.minus(position)?.getDistance() ?: Float.POSITIVE_INFINITY
        if (minOf(da, db) > radius) return null
        val fixed = if (da < db) current.last else current.first
        anchor = Span(current.reply, fixed, fixed)
        val handle = (if (da < db) a else b) ?: return null
        return handle - position - Offset(0f, radius * .5f)
    }

    // Do not scroll through unrelated messages once the selected reply leaves the edge.
    fun reachesEdge(direction: Int, boundary: Float): Boolean {
        val reply = span?.reply ?: return false
        return targets.any { target ->
            val rect = if (reply == target.reply) target.bounds() else null
            rect != null && if (direction < 0) rect.top - origin.y <= boundary else rect.bottom - origin.y >= boundary
        }
    }

    fun move(position: Offset) {
        val fixed = anchor ?: return
        val point = position + origin
        val target = targetAt(point, fixed.reply) ?: return
        val bounds = target.bounds() ?: return
        val hit = when {
            point.y < bounds.top -> TextRange(0)
            point.y > bounds.bottom -> TextRange(target.run.visibleEnd)
            else -> target.hit(point - bounds.topLeft, false) ?: return
        }
        val from = TextPoint(target.run.offset, hit.min)
        val to = TextPoint(target.run.offset, hit.max)
        span = when {
            from < fixed.first -> fixed.copy(first = from)
            to > fixed.last -> fixed.copy(last = to)
            fixed.first != fixed.last -> fixed
            else -> return
        }
        updateHandles()
    }
}

/** Gesture owner stays attached when the paragraph under the initial finger leaves the screen. */
@Composable internal fun Modifier.chatSelectionInput(selection: ChatSelection, onStart: () -> Unit): Modifier {
    val latestStart by rememberUpdatedState(onStart)
    val haptic = rememberHaptic()
    return onGloballyPositioned {
        selection.origin = it.positionInRoot()
        selection.updateHandles()
    }.pointerInput(selection) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val handleOffset = selection.grab(down.position, 24.dp.toPx())
            var last = down.position
            if (handleOffset == null) {
                if (!selection.active && !selection.contains(down.position)) return@awaitEachGesture
                val timeout = viewConfiguration.longPressTimeoutMillis
                val cancelled = withTimeoutOrNull(timeout) {
                    var cancel = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null || event.changes.size != 1 || change.isConsumed) {
                            cancel = true
                            break
                        }
                        last = change.position
                        if (change.uptimeMillis - down.uptimeMillis >= timeout) break
                        if (!change.pressed || (last - down.position).getDistance() > viewConfiguration.touchSlop) {
                            if (!change.pressed) selection.clear()
                            cancel = true
                            break
                        }
                    }
                    cancel
                }
                if (cancelled == true || !selection.begin(down.position)) return@awaitEachGesture
                haptic(true)
                latestStart()
            } else down.consume()

            fun extend(point: Offset) {
                if (handleOffset == null && (point - down.position).getDistance() < viewConfiguration.touchSlop) return
                val tip = point + (handleOffset ?: Offset.Zero)
                selection.drag = tip
                selection.move(tip)
            }
            try {
                if (last != down.position) extend(last)
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    change.consume()
                    if (!change.pressed || event.changes.size > 1) break
                    extend(change.position)
                }
            } finally { selection.drag = null }
        }
    }
}

@Composable internal fun BoxScope.SelectionOverlay(
    selection: ChatSelection, list: LazyListState, padding: PaddingValues,
) {
    if (!selection.active) return
    BackHandler { selection.clear() }
    val density = LocalDensity.current
    val top = with(density) { padding.calculateTopPadding().toPx() }
    // Auto-scrolling updates layoutInfo on every frame; only changes in the viewport affect the overlay.
    val viewport by remember(list) { derivedStateOf { list.layoutInfo.viewportSize } }
    val bottom = viewport.height - with(density) { padding.calculateBottomPadding().toPx() }
    val edge = with(density) { 42.dp.toPx() }
    val color = MaterialTheme.colorScheme.primary
    val (a, b) = selection.handles
    val width = viewport.width
    val bounds = Modifier.align(androidx.compose.ui.Alignment.TopCenter).widthIn(max = 760.dp).fillMaxSize()
    Canvas(bounds) {
        fun drawHandle(tip: Offset?, sign: Int) {
            if (tip == null || tip.y !in top..bottom || tip.x !in 0f..size.width) return
            val r = 8.dp.toPx()
            drawCircle(color, r, tip + Offset(sign * r, r))
            drawRect(color, tip + Offset(if (sign < 0) -r else 0f, 0f), androidx.compose.ui.geometry.Size(r, r))
        }
        drawHandle(a, -1)
        drawHandle(b, 1)
    }

    val finger = selection.drag
    if (finger != null) {
        val direction = when {
            finger.y < top + edge -> -1
            finger.y > bottom - edge -> 1
            else -> 0
        }
        LaunchedEffect(direction, top, bottom) {
            if (direction == 0) return@LaunchedEffect
            var last = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                val point = selection.drag ?: break
                val distance = point.y - if (direction < 0) top + edge else bottom - edge
                val elapsed = ((now - last) / 1_000_000_000f).coerceAtMost(.05f)
                last = now
                if (!selection.reachesEdge(direction, if (direction < 0) top + edge else bottom - edge)) break
                if (direction * distance <= 0 || list.scrollBy(distance.coerceIn(-edge, edge) * 12f * elapsed) == 0f) break
                selection.move(point)
            }
        }
        return
    }

    // The moving endpoint can sit underneath the dock or the app bar on release.
    val tips = listOfNotNull(a, b)
    val tip = tips.firstOrNull { it.y in top..bottom } ?: tips.firstOrNull() ?: Offset(width / 2f, bottom)
    val context = LocalContext.current
    val report = LocalWorkbenchMessage.current
    val label = tr(R.string.chat_copy_selection)
    val menuWidth = 148.dp
    val minToolbarWidth = with(density) { menuWidth.roundToPx() }
    var toolbarWidth by remember { mutableIntStateOf(minToolbarWidth) }
    val gap = with(density) { 92.dp.toPx() }
    val margin = with(density) { 8.dp.roundToPx() }
    val x = (tip.x.roundToInt() - toolbarWidth / 2).coerceIn(margin, (width - toolbarWidth - margin).coerceAtLeast(margin))
    val y = when {
        a != null && a.y >= top + gap -> a.y - gap
        b != null && b.y in top..(bottom - gap) -> b.y + edge * .65f
        else -> top
    }.coerceIn(top, maxOf(top, bottom - edge * 1.25f))
    Box(bounds) {
        Surface(
            Modifier.offset { IntOffset(x, y.roundToInt()) }
                .widthIn(min = menuWidth, max = 260.dp)
                .onSizeChanged { if (it.width > 0) toolbarWidth = it.width },
            shape = MaterialTheme.shapes.large, tonalElevation = 6.dp, shadowElevation = 5.dp,
        ) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                TextButton(modifier = Modifier.widthIn(max = 204.dp).testTag("copy-rendered-selection"), onClick = {
                    val value = selection.copyText()
                    if (value.isEmpty()) selection.clear()
                    else if (value.length > MAX_CLIPBOARD_CHARS) report(tr(R.string.ui_copy_too_long))
                    else runCatching {
                        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, value))
                    }.onSuccess { selection.clear() }.onFailure { report(tr(R.string.ui_copy_too_long)) }
                }) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                IconButton(onClick = { selection.clear() }) { Icon(WorkbenchIcons.Close, tr(R.string.ui_close)) }
            }
        }
    }
}
