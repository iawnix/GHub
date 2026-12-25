package dev.remotegpt.app

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.ui.connectionLabel
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.remotegpt.app.ui.HostDetailsScreen
import dev.remotegpt.app.ui.WorkbenchTheme
import dev.remotegpt.client.AccountRateLimits
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.RateLimitWindow
import dev.remotegpt.client.SshEndpoint
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HostDetailsDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun remoteEnvironmentShowsLoadingUnavailableAndAccountWindows() {
        val profile = HostProfile(name = "Development", endpoint = SshEndpoint(host = "dev.example", username = "dev"))
        var workspace by mutableStateOf(HostWorkspace(connection = ConnectionStatus.ONLINE, account = "dev@example.com"))
        var opened = 0
        compose.setContent { WorkbenchTheme {
            HostDetailsScreen(profile, workspace, {}, {}, {}, {}, onOpenEnvironment = {
                opened++
                workspace = workspace.copy(loadingAccountRateLimits = true)
            })
        } }
        compose.onNodeWithText(tr(R.string.ui_remote_environment)).performClick()
        compose.onNodeWithText(tr(R.string.ui_loading_usage_limits)).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, opened)
            workspace = workspace.copy(loadingAccountRateLimits = false)
        }
        compose.onNodeWithText(tr(R.string.ui_unavailable)).assertIsDisplayed()
        compose.runOnIdle {
            workspace = workspace.copy(accountRateLimits = AccountRateLimits(
                RateLimitWindow(25, null, 1790000000), RateLimitWindow(0, null, 1790500000)))
        }
        compose.onNodeWithText(tr(R.string.ui_primary_usage_window)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_secondary_usage_window)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_unavailable)).assertDoesNotExist()
        if (InstrumentationRegistry.getArguments().getString("captureScreenshot") == "true") {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val screenshot = instrumentation.uiAutomation.takeScreenshot()
            try {
                File(instrumentation.targetContext.filesDir, "codex-usage-limits.png").outputStream().use {
                    screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            } finally {
                screenshot.recycle()
            }
        }
    }

    @Test fun connectionActionsStayInSettingsAndFollowTheConnectionState() {
        var workspace by mutableStateOf(HostWorkspace())
        var connections = 0
        var disconnections = 0
        var edits = 0
        val profile = HostProfile(name = "Development", endpoint = SshEndpoint(host = "dev.example", username = "dev"))
        compose.setContent { WorkbenchTheme {
            HostDetailsScreen(profile, workspace, {}, { edits++ },
                onConnect = { connections++; workspace = workspace.copy(connection = ConnectionStatus.CONNECTING) },
                onDisconnect = { disconnections++; workspace = workspace.copy(connection = ConnectionStatus.OFFLINE) })
        } }
        compose.onNodeWithText(tr(R.string.ui_connect)).assertDoesNotExist()
        compose.onNodeWithText(tr(R.string.ui_connection_overview)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_authentication)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_jump_hosts)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_remote_codex)).assertIsDisplayed()
        compose.onNodeWithContentDescription(tr(R.string.ui_connect)).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, connectionLabel(ConnectionStatus.OFFLINE))).performClick()
        compose.onNodeWithContentDescription(tr(R.string.ui_cancel_connection)).assertIsDisplayed().performClick()
        assertEquals(1, connections)
        assertEquals(1, disconnections)
        compose.onNodeWithContentDescription(tr(R.string.ui_connect)).assertIsDisplayed()

        compose.runOnIdle { workspace = workspace.copy(connection = ConnectionStatus.ONLINE, serverVersion = "0.165.0") }
        compose.onNodeWithText(tr(R.string.ui_open_projects)).assertDoesNotExist()
        compose.onAllNodesWithContentDescription(tr(R.string.ui_disconnect)).assertCountEquals(1)
        compose.onNodeWithContentDescription(tr(R.string.ui_disconnect))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, connectionLabel(ConnectionStatus.ONLINE)))
        compose.onNodeWithText(tr(R.string.ui_remote_environment)).performClick()
        compose.onNodeWithText(tr(R.string.ui_app_server) + " · 0.165.0").assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.ui_close)).performClick()
        compose.onNodeWithText(tr(R.string.ui_connection_overview)).performClick()
        assertEquals(1, edits)
        assertEquals(ConnectionStatus.ONLINE, workspace.connection)
        compose.onNodeWithContentDescription(tr(R.string.ui_disconnect)).performClick()
        compose.onNodeWithText(tr(R.string.ui_remote_environment)).assertDoesNotExist()
        assertEquals(2, disconnections)

        compose.runOnIdle { workspace = workspace.copy(connection = ConnectionStatus.WAITING_NETWORK) }
        compose.onNodeWithContentDescription(tr(R.string.ui_stop_reconnecting)).performClick()
        assertEquals(ConnectionStatus.OFFLINE, workspace.connection)
        assertEquals(3, disconnections)

        compose.runOnIdle { workspace = workspace.copy(connection = ConnectionStatus.ERROR, needsBootstrap = true) }
        compose.onNodeWithContentDescription(tr(R.string.ui_set_up_and_connect)).performClick()
        assertEquals(2, connections)
        compose.onNodeWithContentDescription(tr(R.string.ui_cancel_connection)).assertIsDisplayed()
    }
}
