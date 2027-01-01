@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.remotegpt.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.ConnectionStatus
import dev.remotegpt.app.R
import dev.remotegpt.app.tr

/** Keep the passive refresh separate from the explicit attempt to resume writing. */
@Composable internal fun ObserverBar(
    detail: String, connection: ConnectionStatus, busy: Boolean, archived: Boolean,
    onRefresh: () -> Unit, onRetry: () -> Unit, onConnect: () -> Unit,
) {
    val online = connection == ConnectionStatus.ONLINE
    Surface(Modifier.widthIn(max = 760.dp).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(start = 20.dp, end = 12.dp, bottom = 12.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(tr(R.string.observer_label), Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!online) {
                        TextButton(onClick = onConnect, enabled = !connection.busy) { Text(tr(R.string.ui_connect)) }
                    } else {
                        IconButton(onClick = onRefresh, enabled = !busy) {
                            Icon(WorkbenchIcons.Refresh, tr(R.string.ui_sync_session), Modifier.size(20.dp))
                        }
                        if (!archived) TextButton(onClick = onRetry, enabled = !busy) { Text(tr(R.string.observer_retry_write)) }
                    }
                }
            }
            Text(if (online) detail else tr(R.string.observer_offline),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
