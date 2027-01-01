package dev.remotegpt.app.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.remotegpt.app.R
import dev.remotegpt.app.tr
import kotlinx.coroutines.launch

/** Only this on-demand view lays out the whole original Markdown in one selection domain. */
@Composable internal fun ReplyReader(source: String, close: () -> Unit) {
    // Do not serialize a large reply into the activity saved-state Bundle.
    val field = remember(source) { TextFieldState(source, TextRange.Zero) }
    val scroll = rememberScrollState()
    val snackbars = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var drag by remember { mutableStateOf<Offset?>(null) }
    val edge = with(LocalDensity.current) { 40.dp.toPx() }
    val rangeNow = field.selection
    // Read-only BasicTextField hides its cursor and does not follow it automatically.
    // Follow whichever handle moved, including handles hosted by a separate popup.
    LaunchedEffect(field) {
        var previous = field.selection
        snapshotFlow { field.selection }.collect { range ->
            val moving = if (range.start != previous.start) range.start else range.end
            previous = range
            if (range.collapsed || range.length == source.length || drag != null) return@collect
            val rect = layout?.getCursorRect(moving) ?: return@collect
            val top = rect.top - scroll.value
            val bottom = rect.bottom - scroll.value
            when {
                top < edge -> scroll.scrollBy(top - edge)
                bottom > scroll.viewportSize - edge -> scroll.scrollBy(bottom - scroll.viewportSize + edge)
            }
        }
    }
    // Keep extending the initial long-press selection even with the finger stationary.
    val direction = drag?.let { when {
        it.y < edge -> -1
        it.y > scroll.viewportSize - edge -> 1
        else -> 0
    } } ?: 0
    LaunchedEffect(direction) {
        if (direction == 0) return@LaunchedEffect
        var lastFrame = withFrameNanos { it }
        while (drag != null) {
            val now = withFrameNanos { it }
            val seconds = ((now - lastFrame) / 1_000_000_000f).coerceAtMost(.05f)
            lastFrame = now
            val point = drag ?: break
            val height = scroll.viewportSize.toFloat()
            val distance = when {
                point.y < edge -> point.y - edge
                point.y > height - edge -> point.y - height + edge
                else -> continue
            }
            val result = layout ?: continue
            if (scroll.scrollBy(distance.coerceIn(-edge, edge) * 11f * seconds) == 0f) break
            val end = result.getOffsetForPosition(Offset(point.x, point.y.coerceIn(0f, height) + scroll.value))
            if (field.selection.end != end) field.edit { selection = TextRange(selection.start, end) }
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = close) { Icon(WorkbenchIcons.Close, tr(R.string.ui_close)) }
                    Text(tr(R.string.chat_select_reply), modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { field.edit { selection = TextRange(0, length) } }) { Text(tr(R.string.chat_select_all)) }
                    CompositionLocalProvider(LocalWorkbenchMessage provides { message ->
                        scope.launch { snackbars.showSnackbar(message, withDismissAction = true) }
                    }) {
                        ConversationCopyButton(source, tr(if (rangeNow.collapsed) R.string.chat_copy_reply else R.string.chat_copy_selection),
                            range = rangeNow.takeUnless { it.collapsed })
                    }
                }
                Text(tr(R.string.chat_select_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                WorkbenchSnackbarHost(snackbars)
                BasicTextField(
                    state = field, readOnly = true, scrollState = scroll,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    onTextLayout = { result -> layout = result() },
                    modifier = Modifier.fillMaxSize().testTag("reply-reader").pointerInput(field) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            var movedEarly = false
                            try {
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!pointer.pressed) break
                                    if (pointer.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) {
                                        if ((pointer.position - down.position).getDistance() > viewConfiguration.touchSlop) movedEarly = true
                                    } else if (!movedEarly && !field.selection.collapsed) drag = pointer.position
                                } while (true)
                            } finally { drag = null }
                        }
                    },
                )
            }
        }
    }
}
