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
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.Conversation
import dev.remotegpt.client.ThreadSummary
import dev.remotegpt.client.TimelineItem
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WriterObservationDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun occupiedConversationShowsSavedMessagesWithoutMutationControls() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RemoteApplication
        val vm = compose.runOnIdle { app.workbench() }
        val thread = ThreadSummary("example", "Review parser tests", "/workspace/example")
        val question = "Which cases still need coverage?"
        val snapshot = Conversation(thread.id, items = listOf(
            TimelineItem("prompt", "one", "userMessage", question, complete = true),
            TimelineItem("answer", "one", "agentMessage", "Both empty and malformed input are covered. I am checking the streaming parser next.", complete = true),
        ), activeTurn = "one")
        val ws = HostWorkspace(connection = ConnectionStatus.ONLINE, threads = listOf(thread), selectedThread = thread.id,
            conversations = mapOf(thread.id to snapshot), results = mapOf(thread.id to ResultReceipt("one", "inProgress")),
            threadProblems = mapOf(thread.id to ThreadProblem(tr(R.string.observer_detail), writerConflict = true)))
        val state = WorkbenchState(activeHost = "sample", workspaces = mapOf("sample" to ws))
        compose.setContent { WorkbenchTheme("light") {
            GlassWorkbenchScaffold(topBar = { WorkbenchHeader(thread.title, ConnectionStatus.ONLINE, false, {}) }) { padding ->
                Box(Modifier.padding(padding)) { ChatScreen(state, vm, {}, {}, {}) }
            }
        } }
        compose.onNodeWithText(question).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_output_receiving)).assertDoesNotExist()
        compose.onNodeWithText(tr(R.string.observer_label)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.observer_retry_write)).assertIsEnabled()
        compose.onNodeWithContentDescription(tr(R.string.ui_sync_session)).assertIsEnabled()
        for (action in listOf(R.string.ui_send_message, R.string.ui_stop_task, R.string.ui_message_input)) {
            compose.onNodeWithContentDescription(tr(action)).assertDoesNotExist()
        }
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)

        if (InstrumentationRegistry.getArguments().getString("captureObserverScreenshot") == "true") {
            val screenshot = compose.onRoot().captureToImage().asAndroidBitmap()
            File(app.filesDir, "device-observer.png").outputStream().use {
                screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
    }

    @Test fun refreshAndRetryAreDifferentActionsEvenAfterAnError() {
        val actions = mutableListOf<String>()
        compose.setContent { WorkbenchTheme("dark") {
            ObserverBar(tr(R.string.observer_sync_failed), ConnectionStatus.ONLINE, busy = false, archived = false,
                onRefresh = { actions += "read" }, onRetry = { actions += "resume" }, onConnect = { actions += "connect" })
        } }
        compose.onNodeWithText(tr(R.string.observer_sync_failed)).assertIsDisplayed()
        compose.onNodeWithContentDescription(tr(R.string.ui_sync_session)).performClick()
        compose.runOnIdle { assertEquals(listOf("read"), actions) }
        compose.onNodeWithText(tr(R.string.observer_retry_write)).performClick()
        compose.runOnIdle { assertEquals(listOf("read", "resume"), actions) }
    }

    @Test fun offlineAllowsReconnectionWithoutOfferingWriterAccess() {
        var connects = 0
        compose.setContent { WorkbenchTheme("dark") {
            ObserverBar(tr(R.string.observer_detail), ConnectionStatus.OFFLINE, busy = false, archived = false,
                onRefresh = {}, onRetry = {}, onConnect = { connects++ })
        } }
        compose.onNodeWithText(tr(R.string.observer_offline)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.observer_retry_write)).assertDoesNotExist()
        compose.onNodeWithText(tr(R.string.ui_connect)).performClick()
        compose.runOnIdle { assertEquals(1, connects) }
    }
}
