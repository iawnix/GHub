@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.remotegpt.app.ui

import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import dev.remotegpt.app.tr
import dev.remotegpt.app.R

import androidx.activity.compose.BackHandler
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.animation.Crossfade
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.*
import dev.remotegpt.app.data.StorageUsage
import dev.remotegpt.client.HostProfile
import dev.remotegpt.client.RateLimitWindow
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale

@Composable fun ManagementPage(title: String, onBack: () -> Unit, bottom: @Composable () -> Unit = {}, snackbar: SnackbarHostState? = null, actions: @Composable RowScope.() -> Unit = {}, content: @Composable (PaddingValues) -> Unit) {
    BackHandler(onBack = onBack)
    Scaffold(containerColor = MaterialTheme.colorScheme.background, topBar = {
        TopAppBar(title = { Text(title, style = MaterialTheme.typography.titleLarge) }, actions = actions,
            navigationIcon = { IconButton(onClick = onBack) { Icon(WorkbenchIcons.ArrowBack, tr(R.string.ui_back)) } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
    }, bottomBar = bottom, snackbarHost = { snackbar?.let { WorkbenchSnackbarHost(it, Modifier.imePadding()) } }, content = content)
}

@Composable private fun SectionLabel(label: String) {
    Text(label, Modifier.padding(start = 24.dp, end = 24.dp, top = 28.dp, bottom = 8.dp),
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
}

@Composable fun PreferenceRow(title: String, icon: ImageVector, value: String? = null, description: String? = null, accent: WorkbenchAccent? = null, onClick: (() -> Unit)? = null,
    tint: androidx.compose.ui.graphics.Color? = null, descriptionColor: androidx.compose.ui.graphics.Color? = null,
    descriptionMonospace: Boolean = false, trailing: (@Composable () -> Unit)? = null) {
    val iconTint = tint ?: accent?.let { accentColor(it) } ?: functionalIconColor(icon)
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = { onClick() }) else Modifier)
        .heightIn(min = 60.dp).padding(horizontal = 24.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .10f)), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(20.dp), tint = iconTint)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            description?.let { Text(it, style = MaterialTheme.typography.bodySmall,
                fontFamily = if (descriptionMonospace) androidx.compose.ui.text.font.FontFamily.Monospace else null,
                color = descriptionColor ?: MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        value?.let {
            Spacer(Modifier.width(12.dp))
            Text(it, Modifier.widthIn(max = 128.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing?.let { Spacer(Modifier.width(8.dp)); it() }
        if (onClick != null) { Spacer(Modifier.width(8.dp)); Icon(WorkbenchIcons.ChevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable fun SettingsScreen(theme: String, hostCount: Int, backgroundKeepAlive: Boolean, onBack: () -> Unit, onTheme: (String) -> Unit,
    onHosts: () -> Unit, onKeepAlive: (Boolean) -> Unit, onClearCache: ((() -> Unit) -> Unit), onExport: () -> Unit, onLegal: () -> Unit, snackbar: SnackbarHostState? = null) {
    var section by rememberSaveable { mutableStateOf<String?>(null) }
    when (section) {
        "appearance" -> AppearanceSettings(theme, onTheme, snackbar) { section = null }
        "language" -> LanguageSettings(snackbar) { section = null }
        "data" -> DataSettings(onClearCache, onExport, onLegal, snackbar) { section = null }
        else -> ManagementPage(tr(R.string.ui_settings), onBack, snackbar = snackbar) { padding ->
            LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
                item { SectionLabel(tr(R.string.ui_connection)) }
                item {
                    WorkbenchSurface(Modifier.padding(horizontal = 20.dp)) {
                        PreferenceRow(tr(R.string.ui_servers), WorkbenchIcons.Dns, tr(R.string.ui_servers_189 , hostCount), description = tr(R.string.ui_ssh_connections_keys_and_jump_hosts), onClick = onHosts)
                        GroupDivider()
                        PreferenceRow(tr(R.string.ui_keep_connected_in_background), WorkbenchIcons.Lan,
                            trailing = { Switch(checked = backgroundKeepAlive, onCheckedChange = onKeepAlive) })
                    }
                }
                item { SectionLabel(tr(R.string.ui_application)) }
                item {
                    WorkbenchSurface(Modifier.padding(horizontal = 20.dp)) {
                        PreferenceRow(tr(R.string.ui_appearance), WorkbenchIcons.SunMoon, when(theme) { "light" -> tr(R.string.ui_light); "dark" -> tr(R.string.ui_dark); else -> tr(R.string.ui_system_default) }, onClick = { section = "appearance" })
                        GroupDivider()
                        PreferenceRow(tr(R.string.ui_language), WorkbenchIcons.Language, languageLabel(), onClick = { section = "language" })
                        GroupDivider()
                        PreferenceRow(tr(R.string.ui_data_and_diagnostics), WorkbenchIcons.Database, description = tr(R.string.ui_cache_diagnostic_logs_and_licenses), onClick = { section = "data" })
                    }
                }
                item {
                    Text("${tr(R.string.app_name)} ${BuildConfig.VERSION_NAME}",
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 32.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable private fun AppearanceSettings(theme: String, onTheme: (String) -> Unit, snackbar: SnackbarHostState?, onBack: () -> Unit) {
    ManagementPage(tr(R.string.ui_appearance), onBack, snackbar = snackbar) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { SectionLabel(tr(R.string.ui_theme)) }
            item {
                WorkbenchSurface(Modifier.padding(horizontal = 20.dp)) {
                    Column(Modifier.selectableGroup()) {
                        listOf("system" to tr(R.string.ui_system_default), "light" to tr(R.string.ui_light), "dark" to tr(R.string.ui_dark)).forEachIndexed { index, (id, title) ->
                            if (index > 0) GroupDivider()
                            val selected = theme == id
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
                                .clip(MaterialTheme.shapes.small)
                                .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .72f) else androidx.compose.ui.graphics.Color.Transparent)
                                .selectable(selected, role = Role.RadioButton, onClick = { onTheme(id) })
                                .heightIn(min = 56.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                RadioButton(selected = selected, onClick = null)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun languageLabel(): String = when (AppCompatDelegate.getApplicationLocales().get(0)?.language) {
    "zh" -> "中文"
    "en" -> "English"
    else -> tr(R.string.ui_system_default)
}

@Composable private fun LanguageSettings(snackbar: SnackbarHostState?, onBack: () -> Unit) {
    val current = AppCompatDelegate.getApplicationLocales().get(0)?.language.orEmpty()
    ManagementPage(tr(R.string.ui_language), onBack, snackbar = snackbar) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(20.dp)) {
            item {
                WorkbenchSurface {
                    Column(Modifier.selectableGroup()) {
                        listOf("" to tr(R.string.ui_system_default), "zh" to "中文", "en" to "English").forEachIndexed { index, (tag, title) ->
                            if (index > 0) GroupDivider()
                            val select = { AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag)) }
                            val selected = current == tag
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
                                .clip(MaterialTheme.shapes.small)
                                .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = .72f) else androidx.compose.ui.graphics.Color.Transparent)
                                .selectable(selected, role = Role.RadioButton, onClick = select)
                                .heightIn(min = 56.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                                RadioButton(selected = selected, onClick = null)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun DataSettings(onClearCache: ((() -> Unit) -> Unit), onExport: () -> Unit, onLegal: () -> Unit, snackbar: SnackbarHostState?, onBack: () -> Unit) {
    var clear by rememberSaveable { mutableStateOf(false) }
    var usageRefresh by rememberSaveable { mutableIntStateOf(0) }
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val usage by produceState<StorageUsage?>(initialValue = null, usageRefresh) {
        value = StorageUsage.read(context)
    }
    ManagementPage(tr(R.string.ui_data_and_diagnostics), onBack, snackbar = snackbar) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { SectionLabel(tr(R.string.ui_local_data)) }
            item { StorageUsageCard(usage) }
            item { Spacer(Modifier.height(12.dp)) }
            item {
                WorkbenchSurface(Modifier.padding(horizontal = 20.dp)) {
                    PreferenceRow(tr(R.string.ui_clear_session_cache), WorkbenchIcons.Trash, description = tr(R.string.ui_keep_drafts_server_connections_and_remote_sessions), onClick = { clear = true })
                }
            }
            item { SectionLabel(tr(R.string.ui_help_and_diagnostics)) }
            item {
                WorkbenchSurface(Modifier.padding(horizontal = 20.dp)) {
                    PreferenceRow(tr(R.string.ui_export_diagnostics), WorkbenchIcons.Download, description = tr(R.string.ui_excludes_keys_passwords_and_message_content), onClick = onExport)
                    GroupDivider()
                    PreferenceRow(tr(R.string.ui_open_source_licenses), WorkbenchIcons.FileCode, "GPL-3.0", onClick = onLegal)
                }
            }
        }
    }
    if (clear) AlertDialog(onDismissRequest = { clear = false }, title = { Text(tr(R.string.ui_clear_local_session_cache)) },
        text = { Text(tr(R.string.ui_drafts_connections_and_remote_sessions_are_kept)) },
        confirmButton = { TextButton(onClick = { clear = false; onClearCache { usageRefresh++ } }) { Text(tr(R.string.ui_clear_cache)) } },
        dismissButton = { TextButton(onClick = { clear = false }) { Text(tr(R.string.ui_cancel)) } })
}

private data class StorageSegment(val label: String, val detail: String, val bytes: Long, val color: androidx.compose.ui.graphics.Color)

@Composable private fun StorageUsageCard(usage: StorageUsage?) {
    val colors = MaterialTheme.colorScheme
    val segments = listOf(
        StorageSegment(tr(R.string.ui_storage_database), tr(R.string.ui_storage_database_detail), usage?.databaseBytes ?: 0, colors.primary),
        StorageSegment(tr(R.string.ui_storage_image_previews), tr(R.string.ui_storage_image_previews_detail), usage?.imagePreviewBytes ?: 0, LocalWorkbenchSemanticColors.current.success),
        StorageSegment(tr(R.string.ui_storage_editor_drafts), tr(R.string.ui_storage_editor_drafts_detail), usage?.editorDraftBytes ?: 0, LocalWorkbenchSemanticColors.current.warning),
        StorageSegment(tr(R.string.ui_storage_temporary_files), tr(R.string.ui_storage_temporary_files_detail), usage?.temporaryBytes ?: 0, colors.onSurfaceVariant),
        StorageSegment(tr(R.string.ui_storage_diagnostics), tr(R.string.ui_storage_diagnostics_detail), usage?.diagnosticBytes ?: 0, colors.tertiary),
    )
    val total = usage?.totalBytes ?: 0
    WorkbenchSurface(Modifier.padding(horizontal = 20.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(tr(R.string.ui_storage_used), style = MaterialTheme.typography.titleMedium)
                    Text(if (usage == null) tr(R.string.ui_storage_calculating) else formatStorageBytes(total),
                        style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
                }
                if (usage == null) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
            val visible = segments.filter { it.bytes > 0 }
            Row(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(colors.surfaceContainerLow)) {
                if (visible.isNotEmpty()) visible.forEach { segment ->
                    Box(Modifier.weight(segment.bytes.toFloat()).fillMaxHeight().background(segment.color))
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                segments.forEach { segment ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(segment.color))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(segment.label, style = MaterialTheme.typography.bodyMedium)
                            Text(segment.detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(if (usage == null) "—" else formatStorageBytes(segment.bytes), style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun formatStorageBytes(bytes: Long): String {
    if (bytes < 1024) return "${bytes} B"
    val value = bytes.toDouble()
    val units = arrayOf("KB", "MB", "GB", "TB")
    var index = -1
    var scaled = value
    while (scaled >= 1024 && index < units.lastIndex) {
        scaled /= 1024
        index++
    }
    return String.format(Locale.getDefault(), "%.1f %s", scaled, units[index])
}

@Composable fun HostsScreen(profiles: List<HostProfile>, workspaces: Map<String, HostWorkspace>, onBack: () -> Unit,
    onOpen: (HostProfile) -> Unit, onAdd: () -> Unit, snackbar: SnackbarHostState? = null) {
    ManagementPage(tr(R.string.ui_servers), onBack, snackbar = snackbar, bottom = {
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(20.dp), horizontalArrangement = Arrangement.End) {
            Button(onClick = onAdd, modifier = Modifier.heightIn(min = 48.dp)) { Icon(WorkbenchIcons.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(tr(R.string.ui_add_server)) }
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(vertical = 12.dp)) {
            if (profiles.isEmpty()) item { Text(tr(R.string.ui_add_an_ssh_connection_to_access_projects), Modifier.padding(24.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(profiles, key = { it.id }) { profile ->
                val connection = workspaces[profile.id]?.connection ?: ConnectionStatus.OFFLINE
                WorkbenchSurface(Modifier.padding(horizontal = 20.dp, vertical = 6.dp), onClick = { onOpen(profile) }) {
                    Row(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(WorkbenchIcons.Dns, null, Modifier.size(20.dp), tint = functionalIconColor(WorkbenchIcons.Dns))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(profile.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (connection != ConnectionStatus.ONLINE) ConnectionIndicator(connection)
                        }
                        Spacer(Modifier.width(8.dp))
                        if (connection == ConnectionStatus.ONLINE) ConnectionIndicator(connection)
                    }
                }
            }
        }
    }
}

@Composable fun HostSwitcherSheet(
    profiles: List<HostProfile>, activeId: String?, workspaces: Map<String, HostWorkspace>,
    onSelect: (HostProfile) -> Unit, onDismiss: () -> Unit,
) {
    SelectionSheet(tr(R.string.ui_switch_server), profiles.map { profile ->
        SelectionOption(profile.id, profile.name, connection = workspaces[profile.id]?.connection ?: ConnectionStatus.OFFLINE)
    }, activeId, onSelect = { id -> profiles.firstOrNull { it.id == id }?.let(onSelect) }, onDismiss = onDismiss,
        emptyText = if (profiles.isEmpty()) tr(R.string.ui_no_server_connections_yet) else null)
}

@Composable fun HostDetailsScreen(profile: HostProfile, workspace: HostWorkspace, onBack: () -> Unit, onEdit: () -> Unit,
    onConnect: () -> Unit, onDisconnect: () -> Unit, snackbar: SnackbarHostState? = null,
    onEditSection: (HostEditorSection) -> Unit = { onEdit() }, onOpenEnvironment: () -> Unit = {}) {
    val connected = workspace.connection == ConnectionStatus.ONLINE
    var showEnvironment by rememberSaveable(profile.id) { mutableStateOf(false) }
    LaunchedEffect(connected) { if (!connected) showEnvironment = false }
    ManagementPage(profile.name, onBack, snackbar = snackbar, actions = {
        HostConnectionButton(workspace, onConnect, onDisconnect)
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            workspace.error?.let { error -> item {
                Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            } }
            item {
                ServerSettingRow(tr(R.string.ui_connection_overview), WorkbenchIcons.Dns,
                    listOf(profile.name, profile.endpoint.host, profile.endpoint.username)
                        .filter(String::isNotBlank).joinToString(" · "), onClick = onEdit)
                ServerSettingRow(tr(R.string.ui_authentication), WorkbenchIcons.Key, authenticationSummary(profile.endpoint, null)) { onEditSection(HostEditorSection.AUTH) }
                ServerSettingRow(tr(R.string.ui_jump_hosts), WorkbenchIcons.Route,
                    if (profile.jumps.isEmpty()) null else tr(R.string.ui_hops, profile.jumps.size)) { onEditSection(HostEditorSection.JUMPS) }
                ServerSettingRow(tr(R.string.ui_remote_codex), WorkbenchIcons.Terminal,
                    if (profile.codexPath == "codex" && profile.defaultCwd.isBlank() && profile.socketPath.isBlank()) null else tr(R.string.ui_custom_configuration)) { onEditSection(HostEditorSection.REMOTE) }
            }
            if (connected) item {
                ServerSettingRow(tr(R.string.ui_remote_environment), WorkbenchIcons.Info) {
                    onOpenEnvironment()
                    showEnvironment = true
                }
            }
        }
    }
    if (showEnvironment && connected) AlertDialog(onDismissRequest = { showEnvironment = false },
        title = { Text(tr(R.string.ui_remote_environment)) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(workspace.account.ifBlank { tr(R.string.ui_available_after_connecting) })
                Text(tr(R.string.ui_app_server) + " · " + workspace.serverVersion.ifBlank { tr(R.string.ui_not_loaded) },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr(R.string.ui_codex_usage_limits), style = MaterialTheme.typography.titleSmall)
                    when {
                        workspace.loadingAccountRateLimits -> Text(tr(R.string.ui_loading_usage_limits))
                        workspace.accountRateLimits == null -> Text(tr(R.string.ui_unavailable))
                        else -> {
                            workspace.accountRateLimits.primary?.let { RateLimitWindowDetails(it, tr(R.string.ui_primary_usage_window)) }
                            workspace.accountRateLimits.secondary?.let { RateLimitWindowDetails(it, tr(R.string.ui_secondary_usage_window)) }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { showEnvironment = false }) { Text(tr(R.string.ui_close)) } })
}

@Composable private fun RateLimitWindowDetails(window: RateLimitWindow, defaultTitle: String) {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val percent = NumberFormat.getPercentInstance(locale)
    val duration = window.durationMinutes?.let { minutes ->
        val measure = when {
            minutes % 1_440 == 0L -> Measure(minutes / 1_440, MeasureUnit.DAY)
            minutes % 60 == 0L -> Measure(minutes / 60, MeasureUnit.HOUR)
            else -> Measure(minutes, MeasureUnit.MINUTE)
        }
        MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.WIDE).format(measure)
    }
    val reset = window.resetsAt?.let {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(it * 1000))
    } ?: tr(R.string.ui_unavailable)
    Column {
        Text(duration?.let { tr(R.string.ui_usage_window_duration, it) } ?: defaultTitle,
            style = MaterialTheme.typography.labelLarge)
        Text(tr(R.string.ui_usage_window_percentages, percent.format(window.usedPercent / 100.0),
            percent.format((100 - window.usedPercent).coerceAtLeast(0) / 100.0)))
        Text(tr(R.string.ui_usage_window_reset, reset))
    }
}

/** One stable control owns both connection state and its next action. */
@Composable private fun HostConnectionButton(workspace: HostWorkspace, onConnect: () -> Unit, onDisconnect: () -> Unit) {
    val status = workspace.connection
    val canStop = status == ConnectionStatus.ONLINE || status.busy
    val interactionSource = remember { MutableInteractionSource() }
    val action = tr(when (status) {
        ConnectionStatus.ONLINE, ConnectionStatus.CHECKING, ConnectionStatus.SYNCING -> R.string.ui_disconnect
        ConnectionStatus.CONNECTING -> R.string.ui_cancel_connection
        ConnectionStatus.RECONNECTING, ConnectionStatus.WAITING_NETWORK -> R.string.ui_stop_reconnecting
        else -> if (workspace.needsBootstrap) R.string.ui_set_up_and_connect
            else if (status == ConnectionStatus.ERROR) R.string.ui_retry_now else R.string.ui_connect
    })
    // The glyph shows where the connection is; the label and tooltip name what a tap does.
    val icon: ImageVector? = when {
        status.busy && status != ConnectionStatus.WAITING_NETWORK -> null // the ring spinner says it
        status == ConnectionStatus.ONLINE -> WorkbenchIcons.Connected
        status == ConnectionStatus.ERROR -> WorkbenchIcons.TaskError
        else -> WorkbenchIcons.Disconnected
    }
    val state = connectionLabel(status)
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text("$state · $action") } }, state = rememberTooltipState()) {
        val haptic = rememberHaptic()
        Box(Modifier.size(48.dp).workbenchPressScale(true, interactionSource).clickable(
            interactionSource = interactionSource,
            indication = LocalIndication.current,
            onClick = {
            haptic(false)
            if (canStop) onDisconnect() else onConnect()
        }).semantics { contentDescription = action; stateDescription = state }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(36.dp).border(1.dp, connectionColor(status), CircleShape), contentAlignment = Alignment.Center) {
                Crossfade(icon, animationSpec = Motion.short(), label = "connectionAction") {
                    if (it != null) Icon(it, null, Modifier.size(16.dp), tint = connectionColor(status))
                }
                if (status.busy && status != ConnectionStatus.WAITING_NETWORK) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 1.5.dp, color = connectionColor(status))
            }
        }
    }
}
