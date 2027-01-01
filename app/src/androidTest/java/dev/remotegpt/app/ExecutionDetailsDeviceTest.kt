package dev.remotegpt.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.*
import dev.remotegpt.client.TimelineItem
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExecutionDetailsDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun commandFailureTakesPriorityOverImageCountDuringALiveTurn() {
        val calls = List(4) { TimelineItem("i$it", "t", "imageView", "", true, listOf("/shot$it.png")) }
        val failed = TimelineItem("command", "t", "commandExecution", "Check failed", true, failed = true)
        compose.setContent { WorkbenchTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { TurnContent(calls + failed, true, {}) }
        } }
        compose.onNodeWithText(app.resources.getQuantityString(R.plurals.ui_failed_operations_count, 1, 1)).assertIsDisplayed()
        compose.onNodeWithText("shot0.png").assertDoesNotExist()
    }

    @Test fun missingImagePreviewAndUnknownTurnDoNotReportRunningOrSuccessful() {
        val viewed = TimelineItem("view", "t", "imageView", "", complete = true)
        val generated = TimelineItem("image", "t", "imageGeneration", "", complete = true)
        compose.setContent { WorkbenchTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TurnContent(listOf(viewed, generated), false, {}, turnStatus = "unknown")
            }
        } }
        compose.onNodeWithText(app.getString(R.string.chat_image_preview_missing)).assertIsDisplayed()
        compose.onNodeWithContentDescription(app.getString(R.string.task_unknown)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.ui_running)).assertDoesNotExist()
    }

    @Test fun executionStaysFoldedAcrossMoreImagesAndCanPageThroughEveryPath() {
        var count by mutableIntStateOf(23)
        compose.setContent { WorkbenchTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TurnContent(List(count) { TimelineItem("i$it", "t", "imageView", "", true, listOf("/shot$it.png")) }, false, {})
            }
        } }
        val title = app.resources.getQuantityString(R.plurals.chat_viewed_images, 23, 23)
        compose.onNodeWithText(title).performClick()
        compose.onNodeWithText("shot22.png").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.chat_next)).performClick()
        compose.onNodeWithText("shot22.png").assertExists()
        compose.onNodeWithText(title).performClick()
        compose.runOnIdle { count++ }
        compose.onNodeWithText(app.resources.getQuantityString(R.plurals.chat_viewed_images, 24, 24)).assertIsDisplayed()
        compose.onNodeWithText("shot22.png").assertDoesNotExist()
    }
}
