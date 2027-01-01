package dev.remotegpt.app.ui

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.remotegpt.app.R
import dev.remotegpt.app.WorkbenchViewModel
import dev.remotegpt.app.data.ServerBackup
import dev.remotegpt.app.tr
import dev.remotegpt.client.readLimited
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class BackupActions(val plain: () -> Unit, val full: () -> Unit, val restore: () -> Unit)

@Composable internal fun rememberBackupActions(vm: WorkbenchViewModel): BackupActions {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var exporting by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf<ByteArray?>(null) }
    // A lost in-memory password (e.g. activity recreation) must never downgrade an export.
    var pending by remember { mutableStateOf<CharArray?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            pending?.fill('\u0000')
            input?.fill(0)
        }
    }
    val plain = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) vm.exportServerBackup(uri)
    }
    val full = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val password = pending
        pending = null
        when {
            uri == null -> password?.fill('\u0000')
            password == null -> vm.message(tr(R.string.ui_server_backup_export_failed))
            else -> vm.exportServerBackup(uri, password)
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                input = withContext(Dispatchers.IO) {
                    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                    context.contentResolver.openInputStream(uri)?.use { readLimited(it, ServerBackup.MAX_BYTES) }
                        ?: error("Source unavailable")
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { vm.message(tr(R.string.ui_server_backup_import_failed)) }
        }
    }
    val file = input
    if (exporting || file != null) {
        BackupDialog(exporting, file == null || ServerBackup.encrypted(file),
            close = { exporting = false; input?.fill(0); input = null },
            confirm = { password, overwrite ->
                if (file == null) {
                    pending = requireNotNull(password)
                    try { full.launch("ghub-ssh-servers.ghub") }
                    catch (_: ActivityNotFoundException) {
                        pending?.fill('\u0000')
                        pending = null
                        vm.message(tr(R.string.ui_server_backup_export_failed))
                    }
                } else {
                    input = null // The transfer owns the buffer until it completes.
                    vm.importServerBackup(file, password, overwrite)
                }
            })
    }
    return BackupActions(
        plain = {
            try { plain.launch("ghub-ssh-servers.json") }
            catch (_: ActivityNotFoundException) { vm.message(tr(R.string.ui_server_backup_export_failed)) }
        },
        full = { exporting = true },
        restore = {
            try { open.launch(arrayOf("*/*")) }
            catch (_: ActivityNotFoundException) { vm.message(tr(R.string.ui_server_backup_import_failed)) }
        },
    )
}

@Composable private fun BackupDialog(
    exporting: Boolean, encrypted: Boolean, close: () -> Unit, confirm: (CharArray?, Boolean) -> Unit,
) {
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    var overwrite by remember { mutableStateOf(false) }
    val valid = !encrypted || first.length in 10..512 && first.isNotBlank() && (!exporting || first == second)
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = close,
        title = { Text(tr(if (exporting) R.string.backup_full else R.string.ui_import_server_backup)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(when {
                    exporting -> R.string.backup_secret_hint
                    encrypted -> R.string.backup_encrypted_hint
                    else -> R.string.backup_plain_hint
                }))
                if (encrypted) {
                    PasswordBox(first, R.string.backup_password) { first = it }
                    if (exporting) PasswordBox(second, R.string.backup_repeat) { second = it }
                }
                if (!exporting) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(value = overwrite, role = Role.Checkbox, onValueChange = { overwrite = it }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = overwrite, onCheckedChange = null)
                        Text(tr(R.string.backup_overwrite), modifier = Modifier.padding(start = 8.dp))
                    }
                    Text(tr(if (overwrite) R.string.backup_overwrite_hint else R.string.backup_merge_hint),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = {
            confirm(if (encrypted) first.toCharArray() else null, overwrite)
            close()
        }) { Text(tr(if (exporting) R.string.ui_continue else R.string.ui_confirm)) } },
        dismissButton = { TextButton(onClick = close) { Text(tr(R.string.ui_cancel)) } },
    )
}

@Composable private fun PasswordBox(value: String, label: Int, change: (String) -> Unit) {
    OutlinedTextField(value = value, onValueChange = { if (it.length <= 512) change(it) },
        modifier = Modifier.fillMaxWidth(), label = { Text(tr(label)) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
}
