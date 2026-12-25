package dev.remotegpt.app

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.GlassWorkbenchScaffold
import dev.remotegpt.app.ui.ProjectsScreen
import dev.remotegpt.app.ui.WorkbenchHeader
import dev.remotegpt.app.ui.WorkbenchTheme
import dev.remotegpt.client.ThreadSummary
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ForkProjectsDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun worktreeForkAppearsUnderItsSourceProjectAndOpensItsOwnSession() {
        val source = ThreadSummary("source", "Refine parser", "/home/dev/projects/reader")
        val fork = ThreadSummary("fork", "Try an alternative", "/home/dev/.codex/worktrees/6a45/reader", forkedFromId = source.id)
        val workspace = HostWorkspace(connection = ConnectionStatus.ONLINE, threads = listOf(source, fork),
            projects = listOf(ProjectProfile(source.cwd, "Reader"), ProjectProfile(fork.cwd, "Worktree folder")))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        var opened: String? = null
        compose.setContent { WorkbenchTheme("light") {
            GlassWorkbenchScaffold(topBar = { WorkbenchHeader("Demo server", ConnectionStatus.ONLINE, false, {}) }) { padding ->
                Box(Modifier.padding(padding)) { ProjectsScreen(workspace, {}, {}, {}, onContinue = { opened = it }) }
            }
        } }

        compose.onNodeWithText("Worktree folder").assertDoesNotExist()
        compose.onNodeWithText("Reader").performClick()
        compose.onNodeWithText(source.title).assertIsDisplayed()
        compose.onNodeWithText(fork.title).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_forked_from, source.title)).assertIsDisplayed()
        compose.onNodeWithText(fork.title).performClick()
        compose.runOnIdle { assertEquals(fork.id, opened) }

        if (InstrumentationRegistry.getArguments().getString("captureForkScreenshot") == "true") {
            val screenshot = compose.onRoot().captureToImage().asAndroidBitmap()
            File(context.filesDir, "device-fork-projects.png").outputStream().use {
                screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }
}
