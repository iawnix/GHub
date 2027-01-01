package dev.remotegpt.app.ui

import org.junit.Assert.*
import org.junit.Test

class CodeHighlightTest {
    @Test fun fullFilePatchesShowEachSignOnceWithoutAnExtraTrailingEdit() {
        val add = dev.remotegpt.client.FileEdit("a", "a\n\n+b\n", "add")
        assertEquals("+a\n+\n++b\n", add.patchText())
        assertEquals("-a\n-\n-+b\n", add.copy(kind = "delete").patchText())
        assertEquals(add.diff, add.copy(kind = null).patchText())
    }

    @Test fun diffContextAndRealSignsInSourceStayDistinct() {
        val input = "diff --git a/a b/a\n--- a/a\n+++ b/a\n@@ -1 +1 @@\n---i\n+++i\n"
        val code = highlightCode(input, "output")
        assertTrue(code.diff)
        assertEquals(input, code.text)
        assertEquals(listOf(CodeTone.REMOVE, CodeTone.ADD), code.tokens.takeLast(2).map { it.tone })
        assertFalse(highlightCode("-0.1\n+0.2\n", "output").diff)
    }

    @Test fun trainingOutputHighlightsSeverityAndMetricsWithoutChangingValues() {
        val log = "[INFO] step=150 loss=0.025 lr=2e-5\nWARN warmup\nERROR out of memory\nPASS\n"
        val code = highlightCode(log, "output")
        assertEquals(log, code.text)
        val styles = code.tokens.associate { log.substring(it.start, it.end) to it.tone }
        assertEquals(CodeTone.COMMAND, styles["INFO"])
        assertEquals(CodeTone.NUMBER, styles["0.025"])
        assertEquals(CodeTone.NUMBER, styles["2e-5"])
        assertEquals(CodeTone.REMOVE, styles["ERROR"])
        assertEquals(CodeTone.ADD, styles["PASS"])
        assertEquals(CodeTone.NUMBER, styles["WARN"])
        assertTrue(highlightCode(log.repeat(5000), "output").tokens.size <= 4096)
    }

    @Test fun shellHighlightPreservesQuotesTabsUnicodeAndContinuations() {
        val source = "rg --line-number '中文 #string' \"\$HOME\" \\\n\tapp/src | head -20\n# comment"
        val result = highlightCode(source, "bash")
        assertEquals(source, result.text)
        fun has(value: String, tone: CodeTone) = result.tokens.any { source.substring(it.start, it.end) == value && it.tone == tone }
        assertTrue(has("rg", CodeTone.COMMAND))
        assertTrue(has("--line-number", CodeTone.OPTION))
        assertTrue(has("'中文 #string'", CodeTone.STRING))
        assertTrue(has("# comment", CodeTone.COMMENT))
        assertTrue(has("|", CodeTone.OPERATOR))
        assertTrue(has("head", CodeTone.COMMAND))
        assertFalse(result.tokens.any { it.tone == CodeTone.COMMENT && it.start < source.indexOf("# comment") })
    }

    @Test fun incompleteCodeAndUnknownLanguagesRemainReadableWithoutReformatting() {
        val partial = "{\n  \"key\": \"incomplete\\\""
        assertEquals(partial, highlightCode(partial, "json").text)
        assertTrue(highlightCode(partial, "json").tokens.any { it.tone == CodeTone.STRING && it.end == partial.length })
        val source = "\tunknown <syntax> # keep it\n"
        assertEquals(HighlightedCode(source, emptyList()), highlightCode(source, "unknown"))
        assertEquals(source, highlightCode(source, "text").text)
        val python = "def hello():\n    print(\"中文\")\n"
        assertEquals(python, highlightCode(python, "python").text)
        assertEquals(CodeTone.KEYWORD, highlightCode(python, "python").tokens.first().tone)
    }

    @Test fun terminalProgressUpdatesKeepTheirOwnLinesAndCopyLikeThePreview() {
        val raw = "\u001b[32m10%\u001b[0m\r\u001b[2K\u001b[33m20%\u001b[0m\r\n100%\r"
        val display = highlightCode(raw, "output")
        assertEquals("10%\n20%\n100%\n", display.text)
        assertEquals(display.text, cleanCommandOutput(raw))
        assertEquals(listOf(CodeToken(0, 3, CodeTone.ADD), CodeToken(4, 7, CodeTone.NUMBER)), display.tokens)
        assertEquals("a\n\nb\nc\n", cleanCommandOutput("a\r\rb\r\nc\n"))
        assertEquals(raw, highlightCode(raw, "text").text)
    }

    @Test fun controlStringsAndIncompleteCsiDoNotLeakOrEatTheNextLine() {
        val raw = "\u009b32mPASS\u009b0m\u009d8;;link\u009c\tA\u001bPpayload\u001b\\B\u001b(B\u001b[33\n下一行"
        val plain = "PASS\tAB\n下一行"
        assertEquals(plain, cleanCommandOutput(raw))
        assertEquals(plain, highlightCode(raw, "output").text)
        assertEquals(listOf(CodeToken(0, 4, CodeTone.ADD)), highlightCode(raw, "output").tokens)
        assertEquals(raw, highlightCode(raw, "sh").text)
    }

    @Test fun logsConsumeTerminalControlsWithoutInterpretingTextAsCode() {
        val result = highlightCode("\u001b[31merror\u001b[0m plain\n\u001b]8;;https://example.com\u0007link\u001b]8;;\u0007\u001b[2K", "output")
        assertEquals("error plain\nlink", result.text)
        assertEquals(listOf(CodeToken(0, 5, CodeTone.REMOVE)), result.tokens)
        assertEquals("hello", highlightCode("hello\u001b[31", "output").text)
        assertEquals("red?", highlightCode("\u001b[38;2;31;32;33mred?", "output").text)
        assertTrue(highlightCode("\u001b[38;2;31;32;33mred?", "output").tokens.isEmpty())
    }

    @Test fun hugeSingleLinesAndManyLinesHaveBoundedPreviewsAndLosslessPages() {
        val source = "中😀\t".repeat(6000) + "\nrow\n".repeat(200)
        val excerpt = codeSlice(source)
        assertTrue(excerpt.end <= 4000)
        assertFalse(source[excerpt.end - 1].isHighSurrogate())
        val pages = codePages(source)
        assertEquals(source, pages.joinToString("") { source.substring(it.start, it.end) })
        assertTrue(pages.all { it.end - it.start <= 8000 })
        assertTrue(pages.zipWithNext().all { (a, b) -> a.end == b.start })
        val multiline = "a\n".repeat(1000)
        assertEquals(24, codeSlice(multiline).end)
        val highlighted = highlightCode("{}".repeat(100_000), "json")
        assertTrue(highlighted.tokens.size <= 4096)
        assertEquals(200_000, highlighted.text.length)
    }

    @Test fun diffFileHeadersAreNotMistakenForAddedOrRemovedLines() {
        val source = "--- a/file\n+++ b/file\n@@ -1 +1 @@\n-old\n+new\n"
        assertEquals(listOf(CodeTone.META, CodeTone.META, CodeTone.META, CodeTone.REMOVE, CodeTone.ADD), highlightCode(source, "diff").tokens.map { it.tone })
    }
}
