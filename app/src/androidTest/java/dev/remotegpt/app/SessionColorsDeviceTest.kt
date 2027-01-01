package dev.remotegpt.app

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionColorsDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun darkPatchAndLog() = checkSession("dark")
    @Test fun lightPatchAndLog() = checkSession("light")

    private fun checkSession(mode: String) {
        val diff = "@@ -24,2 +24,3 @@\n-batch_size = 16\n+batch_size = 32\n+use_amp = True\n seed = 42"
        val patch = TimelineItem("file", "t", "fileChange", "", true,
            fileEdits = listOf(FileEdit("src/train.py", diff, "update")))
        val summary = TimelineItem("reply", "t", "agentMessage",
            "### 训练配置已更新\n\n`src/train.py` 已启用混合精度，改动 +2 −1。", true)
        val log = "[INFO] step=1200 loss=0.034\n[PASS] validation"
        val run = TimelineItem("cmd", "t", "commandExecution", log, true, executionStatus = "completed",
            commandExecution = CommandExecutionDetails("python train.py --eval", "/example/project", 0, 2400))
        compose.setContent {
            WorkbenchTheme(mode) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        TimelineCard(summary, {})
                        FileSummary(listOf(patch), {})
                        CommandExecutionContent(run)
                    }
                }
            }
        }
        compose.onNodeWithText("train.py").performClick()
        compose.waitUntil(10_000) {
            listOf(diff, log, "训练配置已更新").all { compose.onAllNodesWithText(it).fetchSemanticsNodes().isNotEmpty() }
        }
        compose.waitForIdle()
        fun styled(value: String) = compose.onNodeWithText(value, substring = true).fetchSemanticsNode()
            .config[SemanticsProperties.Text].single()
        val spans = styled(diff).spanStyles
        assertEquals(4, spans.size)
        assertNotEquals(spans[1].item.color, spans[2].item.color)
        assertEquals(spans[2].item.color, spans[3].item.color)
        assertEquals(4, styled(log).spanStyles.size)
        val reply = styled("已启用混合精度")
        assertTrue(reply.spanStyles.any { it.item.color == spans[2].item.color })
        assertTrue(reply.spanStyles.any { it.item.color == spans[1].item.color })
        if (InstrumentationRegistry.getArguments().getString("captureSelection") == "true") {
            val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            app.cacheDir.resolve("session-$mode.png").outputStream().use {
                shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            shot.recycle()
        }
        compose.onNodeWithContentDescription(app.getString(R.string.ui_copy_diff)).performScrollTo().performClick()
        compose.runOnIdle {
            val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals(diff, clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
    }

    @Test fun copyRemovesTerminalColorsButKeepsWhitespace() {
        compose.setContent { WorkbenchTheme {
            CodeBlock("\u001b[31mERROR\u001b[0m\n\tmsg\n", "output", copyLabel = "copy log")
        } }
        compose.onNodeWithContentDescription("copy log").performClick()
        compose.runOnIdle {
            val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            assertEquals("ERROR\n\tmsg\n", clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
    }
}
