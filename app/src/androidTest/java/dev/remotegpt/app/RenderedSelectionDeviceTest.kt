package dev.remotegpt.app

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RenderedSelectionDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RemoteApplication
    private val formula = "\\[\\frac{a}{b}\\]"
    private val inline = "\\(x_i^2\\)"
    private fun render(text: String, next: TimelineItem? = null) {
        val item = TimelineItem("answer", "turn", "agentMessage", text, true)
        val ws = HostWorkspace(connection = ConnectionStatus.ONLINE, selectedThread = "history",
            conversations = mapOf("history" to Conversation("history", listOfNotNull(item, next))))
        val state = WorkbenchState(activeHost = "local", workspaces = mapOf("local" to ws))
        compose.setContent { WorkbenchTheme { ChatScreen(state, app.workbench(), {}, {}, {}) } }
        compose.waitUntil(12_000) {
            compose.onAllNodesWithContentDescription(formula, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    private fun copy(): String {
        compose.onNodeWithTag("copy-rendered-selection").performClick()
        return compose.runOnIdle {
            (app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .primaryClip!!.getItemAt(0).text.toString()
        }
    }

    @Test fun draggingIntoAnotherReplyWithTheSameItemIdStopsAtTheTurnBoundary() {
        render("Alpha\n\n$formula", TimelineItem("answer", "other-turn", "agentMessage", "Next reply", true))
        val first = compose.onNodeWithText("Alpha", useUnmergedTree = true)
        val next = compose.onNodeWithText("Next reply", useUnmergedTree = true)
        val offset = next.fetchSemanticsNode().boundsInRoot.center - first.fetchSemanticsNode().boundsInRoot.topLeft
        first.performTouchInput {
            down(Offset(3f, center.y))
            advanceEventTime(800)
            moveTo(offset, 80)
            up()
        }
        assertEquals("Alpha\n\n$formula", copy())
    }

    @Test fun longPressOnDisplayMathCopiesItsOriginalDelimiters() {
        render("Before\n\n$formula\n\nAfter")
        compose.onNodeWithContentDescription(formula, useUnmergedTree = true).performTouchInput { longClick() }
        assertEquals(formula, copy())
        compose.onNodeWithTag("reply-reader").assertDoesNotExist()
    }

    @Test fun dragAcrossRenderedBlocksCopiesOnlyVisibleWordsAndCompleteFormulas() {
        render("First **bold** $inline\n\n$formula\n\nLast")
        val first = compose.onNodeWithText("First", substring = true, useUnmergedTree = true)
        val last = compose.onNodeWithText("Last", useUnmergedTree = true)
        val offset = last.fetchSemanticsNode().boundsInRoot.centerRight - first.fetchSemanticsNode().boundsInRoot.topLeft
        first.performTouchInput {
            down(Offset(3f, center.y))
            advanceEventTime(800)
            moveTo(offset + Offset(4f, 0f), 80)
            up()
        }
        assertEquals("First bold $inline\n\n$formula\n\nLast", copy())
    }

    private fun SemanticsNodeInteraction.layout(): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    @Test fun unsupportedInlineMathKeepsBothDelimitersForLongPressAndDrag() {
        val raw = "\\(\\notARealCommand{x}\\)"
        val text = "Before $raw after"
        render("**Before** $raw after\n\n$formula")
        val paragraph = compose.onNodeWithText(text, useUnmergedTree = true)
        val layout = paragraph.layout()
        assertTrue(layout.layoutInput.placeholders.isEmpty())
        val inside = layout.getBoundingBox(text.indexOf("Real")).center
        paragraph.performTouchInput { longClick(inside) }
        assertEquals(raw, copy())
        paragraph.performTouchInput {
            down(layout.getBoundingBox(0).center)
            advanceEventTime(800)
            moveTo(inside, 80)
            up()
        }
        assertEquals("Before $raw", copy())
    }

    private fun selectAcrossCode(source: String, language: String, expected: (TextLayoutResult) -> String) {
        render("Before\n\n```$language\n$source```\n\n$formula")
        val preview = source.take(codeSlice(source).end)
        compose.waitUntil(8_000) {
            compose.onAllNodesWithText(preview, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val layout = compose.onNodeWithText(preview, useUnmergedTree = true).layout()
        val first = compose.onNodeWithText("Before", useUnmergedTree = true)
        val last = compose.onNodeWithContentDescription(formula, useUnmergedTree = true)
        val end = last.fetchSemanticsNode().boundsInRoot.center - first.fetchSemanticsNode().boundsInRoot.topLeft
        first.performTouchInput {
            down(Offset(3f, center.y))
            advanceEventTime(800)
            moveTo(end, 80)
            up()
        }
        assertEquals("Before\n\n" + expected(layout).removeSuffix("\n") + "\n\n$formula", copy())
        compose.onNodeWithContentDescription(app.getString(R.string.ui_copy_code)).performClick()
        compose.runOnIdle {
            val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(source, clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
    }

    @Test fun codeSelectionSkipsHiddenLinesWhileTheCodeButtonCopiesAll() {
        val visible = (1..12).joinToString("\n", postfix = "\n") { "line $it" }
        selectAcrossCode(visible + "hidden\n", "kotlin") { visible }
    }

    @Test fun codeSelectionSkipsCharactersBeyondThePreviewLimit() {
        val visible = "x".repeat(4_000)
        selectAcrossCode(visible + "hidden\n", "kotlin") { visible }
    }

    @Test fun codeSelectionStopsBeforeTheEllipsizedTailAfterWrapping() {
        val source = "x".repeat(3_000) + "\n"
        selectAcrossCode(source, "text") { layout ->
            val last = layout.lineCount - 1
            assertTrue(layout.isLineEllipsized(last))
            source.take(layout.getLineEnd(last, visibleEnd = true))
        }
    }

    @Test fun draggingUpPastRecycledRowsKeepsFormulaAndParagraphOrder() {
        val lines = (1..60).map { "Paragraph $it" }
        render(lines.joinToString("\n\n") + "\n\n$formula")
        val math = compose.onNodeWithContentDescription(formula, useUnmergedTree = true)
        val origin = math.fetchSemanticsNode().boundsInRoot.topLeft
        compose.mainClock.autoAdvance = false
        try {
            math.performTouchInput {
                down(center)
                advanceEventTime(800)
                moveTo(Offset(8f, 6f - origin.y), 90)
            }
            compose.mainClock.advanceTimeBy(3100)
            compose.onRoot().performTouchInput { up() }
        } finally { compose.mainClock.autoAdvance = true }
        val text = copy()
        val selected = text.split("\n\n")
        assertTrue("Expected more than a screen of paragraphs, got $text", selected.size > 18)
        assertEquals(formula, selected.last())
        assertEquals(lines.takeLast(selected.size - 2), selected.drop(1).dropLast(1))
    }

    @Test fun longPressThenDragEndHandleExtendsRangeIntoNextBlock() {
        render("Alpha\n\nBeta\n\n$formula")
        val start = compose.onNodeWithText("Alpha", useUnmergedTree = true)
        val end = compose.onNodeWithText("Beta", useUnmergedTree = true)
        start.performTouchInput { longClick() }
        val startBounds = start.fetchSemanticsNode().boundsInRoot
        val endBounds = end.fetchSemanticsNode().boundsInRoot
        compose.onRoot().performTouchInput {
            down(startBounds.bottomRight + Offset(12f, 12f))
            moveTo(endBounds.bottomRight + Offset(20f, 14f), 180)
            up()
        }
        assertEquals("Alpha\n\nBeta", copy())
    }

    @Test fun selectSeveralEquationsAndChineseProseWithoutLeavingTheConversation() {
        val second = "$$" + "L = \\sum_{i=1}^{n} x_i^2" + "$$"
        val start = "记 $inline 为第 i 项的平方。"
        val end = "比较两次实验的损失。"
        val middle = "对所有样本求和，可得"
        val selected = listOf(start, formula, middle, second, end).joinToString("\n\n")
        render("## 实验记录\n\n$selected\n\n**无需复制的后文**")
        compose.waitUntil(8_000) {
            compose.onAllNodesWithContentDescription(second, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        val first = compose.onNodeWithText(start, useUnmergedTree = true)
        val last = compose.onNodeWithText(end, useUnmergedTree = true)
        val offset = last.fetchSemanticsNode().boundsInRoot.centerRight - first.fetchSemanticsNode().boundsInRoot.topLeft
        first.performTouchInput {
            down(Offset(2f, center.y))
            advanceEventTime(800)
            moveTo(offset + Offset(4f, 0f), 80)
            up()
        }
        compose.waitForIdle()
        if (InstrumentationRegistry.getArguments().getString("captureSelection") == "true") {
            val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            app.cacheDir.resolve("selection-preview.png").outputStream().use {
                shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            shot.recycle()
        }
        assertEquals(selected, copy())
    }

    @Test fun inlineEquationIsOneSelectionUnit() {
        render("Energy $inline now\n\n$formula")
        compose.onNodeWithContentDescription(inline, useUnmergedTree = true).performTouchInput { longClick() }
        assertEquals(inline, copy())
    }
}
