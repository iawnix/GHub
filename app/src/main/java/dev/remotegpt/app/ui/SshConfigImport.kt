package dev.remotegpt.app.ui

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.remotegpt.app.R
import dev.remotegpt.app.WorkbenchViewModel
import dev.remotegpt.app.data.OpenSshConfig
import dev.remotegpt.app.data.identityFileName
import dev.remotegpt.app.data.readPrivateKey
import dev.remotegpt.app.tr
import dev.remotegpt.app.trq
import dev.remotegpt.client.Credential
import dev.remotegpt.client.SshEndpoint
import dev.remotegpt.client.readLimited
import kotlinx.coroutines.*

internal suspend fun readPrivateKeyDocument(resolver: ContentResolver, uri: Uri): String = withContext(Dispatchers.IO) {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    resolver.openInputStream(uri)?.use(::readPrivateKey) ?: error("Cannot read document")
}

internal suspend fun linkIdentityFiles(
    resolver: ContentResolver, folder: Uri, paths: List<String>,
): Map<String, Credential> = withContext(Dispatchers.IO) {
    val candidates = paths.mapNotNull { path -> identityFileName(path)?.let { path to it } }.toMap()
    // Distinct spellings that normalize to a single name require an explicit choice.
    val counts = candidates.values.groupingBy { it }.eachCount()
    val requested = candidates.filterValues { counts[it] == 1 }
    if (requested.isEmpty()) return@withContext emptyMap()
    val names = requested.values.toSet()
    require(folder.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(folder))
    val root = DocumentsContract.getTreeDocumentId(folder)
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, root)
    val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    val files = mutableMapOf<String, Uri?>()
    resolver.query(children, projection, null, null, null)?.use { cursor ->
        require(cursor.count <= 4096)
        val nameColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
        val typeColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
        val idColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
        var seen = 0
        while (cursor.moveToNext()) {
            require(++seen <= 4096)
            val name = cursor.getString(nameColumn) ?: continue
            if (name !in names) continue
            val id = cursor.getString(idColumn)
            // Treat duplicate names (including directories) and missing IDs as ambiguous.
            files[name] = if (name in files || id.isNullOrBlank() || cursor.getString(typeColumn) == Document.MIME_TYPE_DIR)
                null else DocumentsContract.buildDocumentUriUsingTree(folder, id)
        }
    } ?: error("Cannot list folder")
    val linked = mutableMapOf<String, Credential>()
    var remaining = OpenSshConfig.MAX_KEY_CHARS
    for ((name, uri) in files) {
        if (uri == null) continue
        ensureActive()
        val key = try { readPrivateKeyDocument(resolver, uri) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { continue } // Still offer individual selection for unreadable keys.
        remaining -= key.length
        require(remaining >= 0)
        linked[name] = Credential(privateKey = key)
    }
    requested.mapNotNull { (path, name) -> linked[name]?.let { path to it } }.toMap()
}

@Composable internal fun rememberSshConfigImport(vm: WorkbenchViewModel): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf<OpenSshConfig?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                config = withContext(Dispatchers.IO) {
                    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                    val bytes = context.contentResolver.openInputStream(uri)?.use { readLimited(it, OpenSshConfig.MAX_BYTES) }
                        ?: error("Cannot read document")
                    try { OpenSshConfig.parse(bytes.decodeToString(throwOnInvalidSequence = true)) }
                    finally { bytes.fill(0) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { vm.message(tr(R.string.ssh_config_failed)) }
        }
    }
    config?.let { file ->
        key(file) {
            SshConfigDialog(file, { config = null }) { names, keys, username ->
                config = null
                vm.importSshConfig(file, names, keys, username)
            }
        }
    }
    return {
        try { picker.launch(arrayOf("*/*")) }
        catch (_: ActivityNotFoundException) { vm.message(tr(R.string.ssh_config_failed)) }
    }
}

private fun SshEndpoint.importLabel(defaultUser: String): String {
    val user = username.ifBlank { defaultUser.trim() }
    val address = if (':' in host && !host.startsWith('[')) "[$host]" else host
    return (if (user.isBlank()) "" else "$user@") + "$address:$port"
}

@Composable internal fun SshConfigDialog(
    config: OpenSshConfig, dismiss: () -> Unit,
    resolver: ContentResolver = LocalContext.current.contentResolver,
    submit: (Set<String>, Map<String, Credential>, String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val all = remember(config) { config.entries.mapTo(linkedSetOf()) { it.profile.name } }
    var selected by remember { mutableStateOf<Set<String>>(if (all.size == 1) all else emptySet()) }
    val chosen = remember(selected) { config.entries.filter { it.profile.name in selected } }
    val missingUser = chosen.any { entry -> entry.endpoints.any { it.username.isBlank() } }
    var username by remember { mutableStateOf("") }
    val pathOwners = remember(chosen, username.trim()) {
        buildMap<String, MutableList<String>> {
            for (entry in chosen) {
                for (path in entry.keysFor(username).values.distinct()) {
                    getOrPut(path) { mutableListOf() }.add(entry.profile.name)
                }
            }
        }
    }
    val paths = pathOwners.keys.toList()
    var reviewing by remember { mutableStateOf(false) }
    var credentials by remember { mutableStateOf<Map<String, Credential>>(emptyMap()) }
    var pending by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingFolderPaths by remember { mutableStateOf<List<String>?>(null) }
    val linking = pendingFolderPaths != null
    var linkResult by remember { mutableStateOf<String?>(null) }
    val unlinked = paths.filter { it !in credentials && identityFileName(it) != null }
    fun link(matches: Map<String, Credential>): Boolean {
        val updated = credentials + matches
        if (!config.fitsCredentialBudget(selected, updated, username)) {
            error = tr(R.string.ssh_config_key_limit)
            return false
        }
        credentials = updated
        error = null
        return true
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val requested = pendingFolderPaths
        if (uri == null || requested == null) pendingFolderPaths = null
        else scope.launch {
            try {
                val matches = linkIdentityFiles(resolver, uri, requested)
                if (link(matches)) linkResult = tr(R.string.ssh_link_result, matches.size, requested.size)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = tr(R.string.ssh_link_failed) }
            finally { pendingFolderPaths = null }
        }
    }
    val selectKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val path = pending
        if (path == null || uri == null) pending = null
        else scope.launch {
            try {
                val key = readPrivateKeyDocument(resolver, uri)
                link(mapOf(path to Credential(privateKey = key)))
            } catch (e: CancellationException) { throw e }
            catch (_: IllegalArgumentException) { error = tr(R.string.ui_select_a_private_key_not_a_pub) }
            catch (_: Exception) { error = tr(R.string.ui_cannot_read_private_key) }
            finally { pending = null }
        }
    }
    fun back() {
        if (linking || pending != null) return
        if (reviewing) {
            // A different selection needs an explicit review of every key association.
            reviewing = false
            credentials = emptyMap()
            error = null
            linkResult = null
        } else dismiss()
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = ::back,
        title = { Text(tr(if (reviewing) R.string.ssh_config_review else R.string.ssh_config_import)) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!reviewing) {
                    item {
                        Text(tr(R.string.ssh_config_choose, selected.size, all.size), style = MaterialTheme.typography.bodyMedium)
                        if (config.partial || config.skipped > 0) Text(trq(R.plurals.ssh_config_partial, config.skipped),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { selected = if (selected == all) emptySet() else all }) {
                            Text(tr(if (selected == all) R.string.ssh_config_clear else R.string.ssh_config_select_all))
                        }
                    }
                    items(config.entries, key = { it.profile.name }) { entry ->
                        val alias = entry.profile.name
                        val checked = alias in selected
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) {
                            selected = if (it) selected + alias else selected - alias
                        }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked, onCheckedChange = null)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                                Text(alias, style = MaterialTheme.typography.titleSmall)
                                Text(entry.endpoints.joinToString(" → ") { it.importLabel(username) },
                                    style = MaterialTheme.typography.bodySmall)
                                Text(authenticationSummary(entry.profile.endpoint, null), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                } else {
                    item {
                        Text(trq(R.plurals.ssh_config_confirm, chosen.size), style = MaterialTheme.typography.bodyMedium)
                        if (missingUser) OutlinedTextField(username, { value ->
                            if (value.length > 255) return@OutlinedTextField
                            if (value.trim() != username.trim()) {
                                // Keep explicit paths, discard links made with a previous %r expansion.
                                if (credentials.isNotEmpty()) {
                                    val fixed = chosen.flatMap { it.keys.values }.toSet()
                                    credentials = credentials.filterKeys { it in fixed }
                                }
                                linkResult = null
                                error = null
                            }
                            username = value
                        }, enabled = !linking && pending == null, singleLine = true,
                            label = { Text(tr(R.string.ssh_config_user)) }, modifier = Modifier.fillMaxWidth())
                        if (paths.isNotEmpty()) Text(tr(R.string.ssh_config_key_hint),
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 10.dp))
                        if (unlinked.isNotEmpty()) OutlinedButton(enabled = !linking && pending == null, onClick = {
                            pendingFolderPaths = unlinked
                            linkResult = null
                            try { folderPicker.launch(null) }
                            catch (_: ActivityNotFoundException) {
                                error = tr(R.string.ssh_link_failed)
                                pendingFolderPaths = null
                            }
                        }) { Text(tr(R.string.ssh_link_folder)) }
                        if (linking) LinearProgressIndicator(Modifier.fillMaxWidth())
                        linkResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                    items(paths, key = { it }) { path ->
                        val credential = credentials[path]
                        Column(Modifier.fillMaxWidth()) {
                            HorizontalDivider()
                            Text(path, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                            Text(pathOwners.getValue(path).joinToString(),
                                style = MaterialTheme.typography.bodySmall)
                            OutlinedButton(enabled = !linking && pending == null, onClick = {
                                pending = path
                                try { selectKey.launch(arrayOf("*/*")) }
                                catch (_: ActivityNotFoundException) {
                                    error = tr(R.string.ui_cannot_read_private_key)
                                    pending = null
                                }
                            }) { Text(tr(if (credential == null) R.string.ui_import_private_key else R.string.ui_key_imported_replace)) }
                            if (credential != null) {
                                SecretField(credential.passphrase, { credentials = credentials + (path to credential.copy(passphrase = it)) },
                                    R.string.ui_key_passphrase_optional, !linking && pending == null)
                                TextButton(enabled = !linking && pending == null, onClick = { credentials = credentials - path; linkResult = null }) { Text(tr(R.string.ssh_config_unlink)) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                val validUsername = username.trim().let { it.isNotEmpty() && it.none { c -> c.isWhitespace() || c.isISOControl() } }
                TextButton(enabled = !linking && pending == null && selected.isNotEmpty() &&
                    (!reviewing || !missingUser || validUsername), onClick = {
                    if (!reviewing) reviewing = true
                    else if (!config.fitsCredentialBudget(selected, credentials, username)) error = tr(R.string.ssh_config_key_limit)
                    else submit(selected, credentials.filterKeys { it in paths }, username.trim())
                }) { Text(tr(if (reviewing) R.string.ssh_config_save else R.string.ssh_config_next)) }
            }
        },
        dismissButton = { TextButton(onClick = ::back) { Text(tr(if (reviewing) R.string.ui_back else R.string.ui_cancel)) } },
    )
}
