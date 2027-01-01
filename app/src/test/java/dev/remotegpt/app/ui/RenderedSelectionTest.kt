package dev.remotegpt.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class RenderedSelectionTest {
    @Test fun partialEndsPreserveInteriorListsCodeAndTablesInDocumentOrder() {
        val parts = listOf(
            RenderedRun(0, 0, "Before start"),
            RenderedRun(17, 15, "first", "- "),
            RenderedRun(25, 15, "second", "  - "),
            RenderedRun(40, 40, "def f():\n    pass\n"),
            RenderedRun(80, 79, "one", tableRow = 79),
            RenderedRun(86, 79, "two", tableRow = 79),
            RenderedRun(92, 79, "end after", tableRow = 91),
        )
        assertEquals("start\n\n- first\n  - second\n\ndef f():\n    pass\n\none\ttwo\nend",
            selectionText(parts.reversed(), TextPoint(0, 7), TextPoint(92, 3)))
    }

    @Test fun collapsedCodeIsClippedForInteriorRunsAndBothEndpoints() {
        val code = RenderedRun(10, 10, "first\nsecond hidden")
        val runs = listOf(RenderedRun(0, 0, "A"), code, RenderedRun(40, 40, "B"))
        code.visibleEnd = "first\nsecond".length
        assertEquals("A\n\nfirst\nsecond\n\nB", selectionText(runs, TextPoint(0, 0), TextPoint(40, 1)))
        assertEquals("second", selectionText(runs, TextPoint(10, 6), TextPoint(10, code.text.length)))
        assertEquals("B", selectionText(runs, TextPoint(10, 15), TextPoint(40, 1)))
        code.visibleEnd = code.text.length
        assertEquals(code.text, selectionText(runs, TextPoint(10, 0), TextPoint(10, code.text.length)))
    }

    @Test fun overLimitSelectionStopsBeforeBuildingTheFullReply() {
        val run = RenderedRun(0, 0, "x".repeat(MAX_CLIPBOARD_CHARS * 4))
        fun copy(end: Int) = selectionText(listOf(run), TextPoint(0, 0), TextPoint(0, end))
        assertEquals(MAX_CLIPBOARD_CHARS, copy(MAX_CLIPBOARD_CHARS).length)
        assertEquals(MAX_CLIPBOARD_CHARS + 1, copy(run.text.length).length)
    }

    @Test fun singleVisibleWordUsesRenderedIndicesAndDropsListMarkerOnPartialSelection() {
        val part = RenderedRun(3, 0, "one two three", "1. ")
        assertEquals("two", selectionText(listOf(part), TextPoint(3, 4), TextPoint(3, 7)))
    }
}
