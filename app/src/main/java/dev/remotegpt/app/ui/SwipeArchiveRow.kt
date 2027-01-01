package dev.remotegpt.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.remotegpt.app.R
import dev.remotegpt.app.tr
import kotlinx.coroutines.flow.drop
import kotlin.math.roundToInt

private enum class ArchiveAction { Hidden, Revealed }
private val ArchiveActionWidth = 112.dp

@Composable
fun SwipeArchiveRow(
    enabled: Boolean,
    revealed: Boolean,
    onRevealChange: (Boolean) -> Unit,
    onArchive: () -> Unit,
    content: @Composable () -> Unit,
) {
    val actionWidth = with(LocalDensity.current) { ArchiveActionWidth.toPx() }
    val anchors = remember(actionWidth) { DraggableAnchors {
        ArchiveAction.Hidden at 0f
        ArchiveAction.Revealed at -actionWidth
    } }
    val swipe = remember { AnchoredDraggableState(ArchiveAction.Hidden, anchors) }
    SideEffect { swipe.updateAnchors(anchors) }
    val reportRevealChange by rememberUpdatedState(onRevealChange)
    LaunchedEffect(swipe) {
        snapshotFlow { swipe.settledValue }.drop(1).collect {
            reportRevealChange(it == ArchiveAction.Revealed)
        }
    }
    LaunchedEffect(enabled, revealed) {
        val target = if (enabled && revealed) ArchiveAction.Revealed else ArchiveAction.Hidden
        if (swipe.targetValue != target || swipe.settledValue != target) swipe.animateTo(target)
    }
    val actionAvailable = enabled && revealed && swipe.settledValue == ArchiveAction.Revealed
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val revealKey = if (isRtl) Key.DirectionRight else Key.DirectionLeft
    val hideKey = if (isRtl) Key.DirectionLeft else Key.DirectionRight
    val haptic = rememberHaptic()
    Box(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
        .anchoredDraggable(state = swipe, reverseDirection = isRtl, orientation = Orientation.Horizontal, enabled = enabled)
        .onPreviewKeyEvent { event ->
            when {
                event.type != KeyEventType.KeyDown || !enabled -> false
                !revealed && event.key == revealKey -> { onRevealChange(true); true }
                revealed && (event.key == hideKey || event.key == Key.Escape) -> { onRevealChange(false); true }
                else -> false
            }
        }) {
        Box(Modifier.fillMaxWidth().zIndex(1f)
            .offset { IntOffset(swipe.requireOffset().roundToInt(), 0) }
            .background(MaterialTheme.colorScheme.background)
            .semantics {
                if (enabled && !revealed) customActions = listOf(
                    CustomAccessibilityAction(tr(R.string.ui_show_archive_action)) {
                        onRevealChange(true)
                        true
                    },
                )
            }) { content() }
        Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
            TextButton(
                onClick = {
                    onRevealChange(false)
                    haptic(false)
                    onArchive()
                },
                enabled = actionAvailable,
                modifier = Modifier.width(ArchiveActionWidth).fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .then(if (actionAvailable) Modifier else Modifier.clearAndSetSemantics {}),
                shape = MaterialTheme.shapes.small,
                contentPadding = PaddingValues(horizontal = 8.dp),
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) { Text(tr(R.string.ui_archive), style = MaterialTheme.typography.labelLarge) }
        }
    }
}
