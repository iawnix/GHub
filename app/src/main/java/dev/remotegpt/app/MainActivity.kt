package dev.remotegpt.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.appcompat.app.AppCompatDelegate
import dev.remotegpt.app.ui.*

class MainActivity : AppCompatActivity() {
    // The connection owner is process scoped so the foreground service and
    // Activity always observe the same SSH/RPC state.
    private val vm: WorkbenchViewModel by lazy { (application as RemoteApplication).workbench() }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by vm.uiState.collectAsStateWithLifecycle()
            val secureCount = remember { mutableIntStateOf(0) }
            LaunchedEffect(secureCount.intValue) {
                val secure = secureCount.intValue > 0
                if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!secure)
            }
            LaunchedEffect(state.theme) {
                delegate.localNightMode = when (state.theme) {
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            }
            CompositionLocalProvider(LocalSecureScreen provides { enabled ->
                secureCount.intValue = (secureCount.intValue + if (enabled) 1 else -1).coerceAtLeast(0)
            }) {
                WorkbenchTheme(state.theme) {
                    val dark = LocalWorkbenchDarkTheme.current
                    DisposableEffect(dark) {
                        val bars = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                            else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                        onDispose {}
                    }
                    Workbench(vm, state)
                }
            }
        }
        // Recreation (rotation, theme) must not reopen a conversation the user has since left.
        if (savedInstanceState == null) openFromNotification(intent)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openFromNotification(intent)
    }
    private fun openFromNotification(intent: Intent?) {
        if (intent == null) return
        val nonce = intent.getStringExtra(TaskNotifier.EXTRA_NONCE)
        val host = intent.getStringExtra(TaskNotifier.EXTRA_HOST)
        val thread = intent.getStringExtra(TaskNotifier.EXTRA_THREAD)
        // Consume extras unconditionally so a later recreation never replays navigation.
        intent.removeExtra(TaskNotifier.EXTRA_HOST)
        intent.removeExtra(TaskNotifier.EXTRA_THREAD)
        intent.removeExtra(TaskNotifier.EXTRA_NONCE)
        if (nonce != TaskNotifier.launchNonce(this) || host == null || thread == null) return
        vm.openFromNotification(host, thread)
    }
    override fun onStart() {
        super.onStart()
        vm.onForeground()
        if ((application as RemoteApplication).keepAliveRequested && !vm.state.value.backgroundKeepAlive) {
            runCatching { RemoteConnectionService.requestStart(this) }
                .onFailure { vm.message(tr(R.string.ui_cannot_keep_the_connection_active_check_notification)) }
        }
    }
    override fun onStop() { vm.onBackground(); super.onStop() }
}
