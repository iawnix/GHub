@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.remotegpt.app.ui

import android.content.Context
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView
import dev.remotegpt.app.*
import dev.remotegpt.app.R
import dev.remotegpt.terminal.ViewCallbacks
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

@Composable fun TerminalsScreen(state: WorkbenchState, vm: WorkbenchViewModel, onWorkspace: () -> Unit = {}, onBottomControls: (Int) -> Unit = {}) {
    val ws = state.workspace
    LaunchedEffect(state.activeHost, ws.selectedProject, ws.connection) { vm.ensureTerminal() }
    TerminalPane(
        terminals = ws.terminals.filter { it.projectPath == ws.selectedProject }, selectedId = ws.selectedTerminal,
        project = state.project?.name ?: projectName(ws.selectedProject.orEmpty()), projectPath = ws.selectedProject.orEmpty(),
        connection = ws.connection, opening = ws.selectedProject in ws.openingTerminalProjects, preferences = state.terminalPreferences,
        onBack = vm::navigateBack, onWorkspace = onWorkspace, onSelect = vm::selectTerminal,
        onNew = { vm.newTerminal() }, onClose = vm::closeTerminal, onConnect = { vm.connect() },
        onFontSize = vm::terminalFontSize, onExtraKeys = vm::terminalExtraKeys, onBottomControls = onBottomControls,
        onFiles = if (ws.selectedProject?.startsWith('/') == true) ({ vm.selectTab(WorkspaceTab.FILES) }) else null,
        backLabel = tr(if (ws.selectedThread != null) R.string.ui_back_to_session else R.string.ui_back_to_projects),
    )
}

/** Uses the real terminal view in production, previews and device regressions. */
@Composable internal fun TerminalPane(
    terminals: List<TerminalTab>, selectedId: String?, project: String, projectPath: String,
    connection: ConnectionStatus, opening: Boolean, preferences: TerminalPreferences,
    onBack: () -> Unit, onWorkspace: () -> Unit, onSelect: (String) -> Unit,
    onNew: () -> Unit, onClose: (String) -> Unit, onConnect: () -> Unit,
    onFontSize: (Float) -> Unit, onExtraKeys: (Boolean) -> Unit, onBottomControls: (Int) -> Unit = {},
    onFiles: (() -> Unit)? = null, backLabel: String = tr(R.string.ui_back_to_session),
) {
    val selected = terminals.firstOrNull { it.id == selectedId } ?: terminals.firstOrNull()
    var switching by rememberSaveable { mutableStateOf(false) }
    var options by remember { mutableStateOf(false) }
    var sizing by rememberSaveable { mutableStateOf(false) }
    var closing by remember { mutableStateOf<String?>(null) }
    var fontSize by rememberSaveable { mutableFloatStateOf(preferences.fontSize) }
    var extraKeys by rememberSaveable { mutableStateOf(preferences.extraKeys) }
    LaunchedEffect(preferences.fontSize) { fontSize = preferences.fontSize }
    LaunchedEffect(preferences.extraKeys) { extraKeys = preferences.extraKeys }
    LaunchedEffect(fontSize) { delay(300); if (fontSize != preferences.fontSize) onFontSize(fontSize) }
    val lastFont by rememberUpdatedState(fontSize)
    val lastSavedFont by rememberUpdatedState(preferences.fontSize)
    val saveFont by rememberUpdatedState(onFontSize)
    DisposableEffect(Unit) { onDispose { if (lastFont != lastSavedFont) saveFont(lastFont) } }
    val modifiers = remember(selected?.id) { TerminalModifiers() }
    var view by remember { mutableStateOf<TerminalView?>(null) }
    var running by remember(selected?.session) { mutableStateOf(selected?.session?.isRunning() == true) }
    val palette = rememberTerminalPalette()
    val currentPalette by rememberUpdatedState(palette)
    var terminalBackground by remember(selected?.id) { mutableStateOf(Color(palette[TextStyle.COLOR_INDEX_BACKGROUND])) }
    fun updatePalette(terminal: TerminalView, colorsForTheme: IntArray) {
        terminal.mEmulator?.mColors?.let { colors ->
            colors.setDefaultColors(colorsForTheme)
            terminalBackground = Color(colors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND])
        }
        // Repainting must not reset scrollback, selection, or the live PTY session.
        terminal.invalidate()
    }
    val density = LocalDensity.current
    val imeVisible = WindowInsets.isImeVisible
    val keyboardHeight = (WindowInsets.ime.getBottom(density) - WindowInsets.navigationBars.getBottom(density)).coerceAtLeast(0)
    var controlsHeight by remember { mutableIntStateOf(0) }
    LaunchedEffect(controlsHeight, keyboardHeight) { onBottomControls(controlsHeight + keyboardHeight) }
    val haptic = rememberHaptic()
    val canCreate = connection == ConnectionStatus.ONLINE && !opening
    val inputEnabled = selected != null && running
    fun keyboard() {
        view?.let { terminal ->
            val manager = terminal.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (imeVisible) manager.hideSoftInputFromWindow(terminal.windowToken, 0)
            else { terminal.requestFocus(); manager.showSoftInput(terminal, InputMethodManager.SHOW_IMPLICIT) }
        }
    }
    fun sendKey(code: Int) {
        if (inputEnabled) view?.let { terminal ->
            haptic(false)
            terminal.requestFocus()
            terminal.onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))
            terminal.onKeyUp(code, KeyEvent(KeyEvent.ACTION_UP, code))
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        // Decide from the space actually left by the IME, including split windows.
        val compactInput = imeVisible && maxHeight < 240.dp
        val minimalInput = compactInput && maxHeight < 120.dp
        Column(Modifier.fillMaxSize()) {
            if (!compactInput || selected == null) TopAppBar(windowInsets = WindowInsets(0, 0, 0, 0), expandedHeight = (40.dp * density.fontScale + 16.dp).coerceAtLeast(64.dp), title = {
                Column(Modifier.clip(MaterialTheme.shapes.small).clickable(role = Role.Button,
                    onClickLabel = tr(R.string.terminal_sessions), onClick = { switching = true })
                    .heightIn(min = 48.dp).padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(selected?.name ?: tr(R.string.ui_terminal_290), Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (terminals.size > 1 && selected != null) {
                            val index = terminals.indexOfFirst { it.id == selected.id } + 1
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = MaterialTheme.shapes.extraSmall,
                                modifier = Modifier.padding(start = 6.dp),
                            ) {
                                Text(
                                    "$index/${terminals.size}",
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                        }
                        ConnectionIndicator(connection, showLabel = false)
                        Icon(WorkbenchIcons.ExpandMore, null, Modifier.padding(start = 4.dp).size(16.dp))
                    }
                }
            }, navigationIcon = {
                IconButton(onClick = onBack) { Icon(WorkbenchIcons.ArrowBack, backLabel) }
            }, actions = {
                onFiles?.let {
                    IconButton(onClick = it) { Icon(WorkbenchIcons.FolderOpen, tr(R.string.ui_files), Modifier.size(20.dp)) }
                }
                IconButton(onClick = ::keyboard, enabled = inputEnabled) {
                    Icon(WorkbenchIcons.Keyboard, tr(if (imeVisible) R.string.terminal_hide_keyboard else R.string.ui_show_keyboard), Modifier.size(20.dp))
                }
                IconButton(onClick = { options = true }) { Icon(WorkbenchIcons.MoreHoriz, tr(R.string.terminal_options), Modifier.size(20.dp)) }
            })
            if (selected == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (opening) Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        CircularProgressIndicator(); Text(tr(R.string.ui_opening_terminal))
                    } else EmptyPanel(WorkbenchIcons.Terminal, tr(R.string.ui_open_remote_terminal), tr(R.string.ui_supports_vim_tmux_and_common_terminal_programs))
                }
                Box(Modifier.fillMaxWidth().onSizeChanged { controlsHeight = it.height }.padding(16.dp), contentAlignment = Alignment.Center) {
                    Button(onClick = if (connection == ConnectionStatus.ONLINE) onNew else onConnect, enabled = !opening && !connection.busy) {
                        Text(tr(if (connection == ConnectionStatus.ONLINE) R.string.ui_new_terminal else R.string.ui_connect))
                    }
                }
            } else {
                // An outer inset keeps drawing, text selection and PTY dimensions in
                // the same coordinate system; TerminalView does not support padding.
                Row(Modifier.weight(1f).fillMaxWidth().background(terminalBackground)) {
                    Box(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 8.dp, vertical = if (compactInput) 2.dp else 6.dp)) {
                        key(selected.id) {
                            val appliedPalette = remember { arrayOfNulls<IntArray>(1) }
                            AndroidView(factory = { ctx ->
                                TerminalView(ctx, null).apply {
                                    isFocusable = true; isFocusableInTouchMode = true
                                    val pixels = (fontSize * density.density * density.fontScale).roundToInt()
                                    setTextSize(pixels)
                                    tag = pixels
                                    setTypeface(Typeface.MONOSPACE)
                                    setTerminalViewClient(object : ViewCallbacks() {
                                        override fun onEmulatorSet() {
                                            updatePalette(this@apply, currentPalette)
                                            appliedPalette[0] = currentPalette
                                        }
                                        override fun readControlKey() = modifiers.ctrl.active
                                        override fun readAltKey() = modifiers.alt.active
                                        override fun readShiftKey() = modifiers.shift.active
                                        override fun onKeyInput() = modifiers.consume()
                                        override fun shouldEnforceCharBasedInput() = true
                                        override fun onScale(scale: Float): Float { fontSize = (fontSize * scale).coerceIn(10f, 28f); return 1f }
                                        override fun onSingleTapUp(e: MotionEvent?) {
                                            requestFocus()
                                            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this@apply, InputMethodManager.SHOW_IMPLICIT)
                                        }
                                    })
                                    attachSession(selected.session)
                                    contentDescription = tr(R.string.ui_ssh_terminal)
                                    view = this
                                }
                            }, modifier = Modifier.fillMaxSize(), update = { terminal ->
                                val pixels = (fontSize * density.density * density.fontScale).roundToInt()
                                if (terminal.tag != pixels) { terminal.setTextSize(pixels); terminal.tag = pixels }
                                if (appliedPalette[0] !== palette) {
                                    updatePalette(terminal, palette)
                                    appliedPalette[0] = palette
                                }
                            }, onRelease = { terminal -> if (view === terminal) view = null })
                            DisposableEffect(selected.session, view) {
                                val attached = view
                                selected.session.onChanged = {
                                    running = selected.session.isRunning()
                                    attached?.let { terminal ->
                                        terminal.mEmulator?.mColors?.let { terminalBackground = Color(it.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]) }
                                        terminal.onScreenUpdated()
                                    }
                                }
                                onDispose { selected.session.onChanged = null }
                            }
                        }
                    }
                    if (minimalInput) Surface(Modifier.widthIn(min = 48.dp).fillMaxHeight()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ModifierKey("Ctrl", modifiers.ctrl, inputEnabled, Modifier.widthIn(min = 48.dp),
                                { modifiers.ctrl = modifiers.ctrl.tap() }, { modifiers.ctrl = modifiers.ctrl.lock() })
                            if (modifiers.alt.active) ModifierKey("Alt", modifiers.alt, inputEnabled, Modifier.widthIn(min = 48.dp),
                                { modifiers.alt = modifiers.alt.tap() }, { modifiers.alt = modifiers.alt.lock() })
                            if (modifiers.shift.active) ModifierKey("Shift", modifiers.shift, inputEnabled, Modifier.widthIn(min = 48.dp),
                                { modifiers.shift = modifiers.shift.tap() }, { modifiers.shift = modifiers.shift.lock() })
                            IconButton(onClick = ::keyboard) { Icon(WorkbenchIcons.Keyboard, tr(R.string.terminal_hide_keyboard), Modifier.size(20.dp)) }
                        }
                    }
                }
                if (minimalInput) SideEffect { controlsHeight = 0 }
                else Column(Modifier.fillMaxWidth().onSizeChanged { controlsHeight = it.height }.background(MaterialTheme.colorScheme.surface)) {
                    if (!running) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(R.string.terminal_ended), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { onClose(selected.id) }) {
                            Text(tr(R.string.ui_close))
                        }
                        TextButton(onClick = if (connection == ConnectionStatus.ONLINE) onNew else onConnect, enabled = !opening && !connection.busy) {
                            Text(tr(if (connection == ConnectionStatus.ONLINE) R.string.ui_new_terminal else R.string.ui_connect))
                        }
                    }
                    TerminalKeyBar(
                        modifiers = modifiers,
                        expanded = extraKeys && !compactInput,
                        enabled = inputEnabled,
                        send = ::sendKey,
                        paste = { selected.session.onPasteTextFromClipboard() },
                        keyboardToggle = compactInput,
                        onKeyboard = ::keyboard,
                        sendText = { text ->
                            if (inputEnabled) {
                                haptic(false)
                                view?.requestFocus()
                                var index = 0
                                while (index < text.length) {
                                    val first = text[index]
                                    val codePoint = if (Character.isHighSurrogate(first) && index + 1 < text.length &&
                                        Character.isLowSurrogate(text[index + 1])) {
                                        Character.toCodePoint(first, text[index + 1])
                                    } else first.code
                                    val shifted = if (modifiers.shift.active) Character.toUpperCase(codePoint) else codePoint
                                    val output = if (modifiers.ctrl.active) controlCodePoint(shifted) else shifted
                                    selected.session.writeCodePoint(modifiers.alt.active, output)
                                    modifiers.consume()
                                    index += Character.charCount(codePoint)
                                }
                            }
                        },
                    )
                }
            }
        }
    }
    // Same bottom-sheet menu as the rest of the workbench, not a one-off dropdown.
    if (options) WorkbenchBottomSheet(onDismissRequest = { options = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text(tr(R.string.terminal_options), Modifier.padding(16.dp), style = MaterialTheme.typography.titleLarge)
            SheetAction(tr(R.string.ui_new_terminal), WorkbenchIcons.Add, enabled = canCreate) { options = false; onNew() }
            SheetAction(tr(R.string.ui_close_terminal_339), WorkbenchIcons.Close, enabled = selected != null) { options = false; closing = selected?.id }
            SheetAction(tr(if (extraKeys) R.string.terminal_hide_extra_keys else R.string.terminal_show_extra_keys), WorkbenchIcons.Keyboard) {
                options = false; extraKeys = !extraKeys; onExtraKeys(extraKeys)
            }
            SheetAction(tr(R.string.terminal_font_size), WorkbenchIcons.TextIncrease) { options = false; sizing = true }
            SheetAction(tr(R.string.ui_workspace), WorkbenchIcons.Menu) { options = false; onWorkspace() }
        }
    }
    LaunchedEffect(terminals.isEmpty()) { if (terminals.isEmpty()) switching = false }
    if (switching) WorkbenchBottomSheet(onDismissRequest = { switching = false }) {
        Text(tr(R.string.terminal_sessions), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        Text(project, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium)
        Text(projectPath, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            items(terminals, key = { it.id }) { tab ->
                ListItem(
                    headlineContent = { Text(tab.name) },
                    supportingContent = { if (!tab.session.isRunning()) Text(tr(R.string.terminal_ended)) },
                    leadingContent = { Icon(if (tab.id == selected?.id) WorkbenchIcons.Check else WorkbenchIcons.Terminal, null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                    trailingContent = { IconButton(onClick = { closing = tab.id }) { Icon(WorkbenchIcons.Close, tr(R.string.ui_close_330, tab.name), Modifier.size(20.dp)) } },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { onSelect(tab.id); switching = false }.semantics { this.selected = tab.id == selected?.id },
                )
            }
        }
        TextButton(onClick = { switching = false; onNew() }, enabled = canCreate, modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Icon(WorkbenchIcons.Add, null); Spacer(Modifier.width(8.dp)); Text(tr(R.string.ui_new_terminal))
        }
    }
    if (sizing) AlertDialog(onDismissRequest = { sizing = false }, title = { Text(tr(R.string.terminal_font_size)) }, text = {
        Column {
            Text(tr(R.string.terminal_font_value, fontSize.roundToInt()), style = MaterialTheme.typography.titleMedium)
            Slider(value = fontSize, onValueChange = { fontSize = it }, valueRange = 10f..28f, steps = 17,
                modifier = Modifier.semantics { contentDescription = tr(R.string.terminal_font_size) })
            Text(tr(R.string.terminal_pinch_hint), style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = { TextButton(onClick = { sizing = false }) { Text(tr(R.string.ui_ok)) } },
        dismissButton = { TextButton(onClick = { fontSize = 14f }) { Text(tr(R.string.terminal_reset_font)) } })
    closing?.let { id -> AlertDialog(onDismissRequest = { closing = null }, title = { Text(tr(R.string.ui_close_terminal)) },
        text = { Text(tr(R.string.ui_programs_in_a_regular_shell_may_stop)) },
        confirmButton = {
            TextButton(
                onClick = { onClose(id); closing = null },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(tr(R.string.ui_close_terminal_339)) }
        },
        dismissButton = { TextButton(onClick = { closing = null }) { Text(tr(R.string.ui_cancel)) } }) }
}

private fun controlCodePoint(codePoint: Int): Int = when {
    codePoint in 'a'.code..'z'.code -> codePoint - 'a'.code + 1
    codePoint in 'A'.code..'Z'.code -> codePoint - 'A'.code + 1
    codePoint == ' '.code || codePoint == '2'.code -> 0
    codePoint == '['.code || codePoint == '3'.code -> 27
    codePoint == '\\'.code || codePoint == '4'.code -> 28
    codePoint == ']'.code || codePoint == '5'.code -> 29
    codePoint == '^'.code || codePoint == '6'.code -> 30
    codePoint == '_'.code || codePoint == '7'.code || codePoint == '/'.code -> 31
    codePoint == '8'.code -> 127
    else -> codePoint
}

@Composable internal fun TerminalKeyBar(modifiers: TerminalModifiers, expanded: Boolean, enabled: Boolean, send: (Int) -> Unit, paste: () -> Unit,
    keyboardToggle: Boolean = false, onKeyboard: () -> Unit = {}, sendText: (String) -> Unit = {}) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        val keyWidth = (48.dp * LocalDensity.current.fontScale).coerceAtLeast(48.dp)
        val singleRow = maxWidth >= keyWidth * if (keyboardToggle) 8 else 7
        val primary: @Composable RowScope.() -> Unit = {
            TerminalKey("Esc", tr(R.string.terminal_escape), enabled, Modifier.weight(1f)) { send(KeyEvent.KEYCODE_ESCAPE) }
            TerminalKey("Tab", tr(R.string.terminal_tab), enabled, Modifier.weight(1f)) { send(KeyEvent.KEYCODE_TAB) }
            ModifierKey("Ctrl", modifiers.ctrl, enabled, Modifier.weight(1f), { modifiers.ctrl = modifiers.ctrl.tap() }, { modifiers.ctrl = modifiers.ctrl.lock() })
        }
        val arrows: @Composable RowScope.() -> Unit = {
            // Conventional ← ↑ ↓ → order; vim users still get the same keys one slot apart.
            for ((label, code, description) in listOf(Triple("←", KeyEvent.KEYCODE_DPAD_LEFT, R.string.terminal_left),
                Triple("↑", KeyEvent.KEYCODE_DPAD_UP, R.string.terminal_up), Triple("↓", KeyEvent.KEYCODE_DPAD_DOWN, R.string.terminal_down),
                Triple("→", KeyEvent.KEYCODE_DPAD_RIGHT, R.string.terminal_right))) {
                TerminalKey(label, tr(description), enabled, Modifier.weight(1f)) { send(code) }
            }
            if (keyboardToggle) IconButton(onClick = onKeyboard, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                Icon(WorkbenchIcons.Keyboard, tr(R.string.terminal_hide_keyboard), Modifier.size(20.dp))
            }
        }
        Column {
            if (singleRow) Row(Modifier.fillMaxWidth()) { primary(); arrows() }
            else { Row(Modifier.fillMaxWidth(), content = primary); Row(Modifier.fillMaxWidth(), content = arrows) }
            if (expanded || modifiers.alt.active || modifiers.shift.active) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ModifierKey("Alt", modifiers.alt, enabled, Modifier.widthIn(min = keyWidth), { modifiers.alt = modifiers.alt.tap() }, { modifiers.alt = modifiers.alt.lock() })
                    ModifierKey("Shift", modifiers.shift, enabled, Modifier.widthIn(min = keyWidth), { modifiers.shift = modifiers.shift.tap() }, { modifiers.shift = modifiers.shift.lock() })
                    if (expanded) {
                        TerminalKey("Home", tr(R.string.terminal_home), enabled) { send(KeyEvent.KEYCODE_MOVE_HOME) }
                        TerminalKey("End", tr(R.string.terminal_end), enabled) { send(KeyEvent.KEYCODE_MOVE_END) }
                        TerminalKey("PgUp", tr(R.string.terminal_page_up), enabled) { send(KeyEvent.KEYCODE_PAGE_UP) }
                        TerminalKey("PgDn", tr(R.string.terminal_page_down), enabled) { send(KeyEvent.KEYCODE_PAGE_DOWN) }
                        TerminalKey("/", tr(R.string.terminal_slash), enabled) { sendText("/") }
                        TerminalKey("-", tr(R.string.terminal_dash), enabled) { sendText("-") }
                        TerminalKey("|", tr(R.string.terminal_pipe), enabled) { sendText("|") }
                        TerminalKey(tr(R.string.ui_paste), tr(R.string.ui_paste), enabled, onClick = paste)
                    }
                }
            }
        }
    }
}

@Composable private fun TerminalKey(label: String, description: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val haptic = rememberHaptic()
    TextButton(onClick = { haptic(false); onClick() }, enabled = enabled, modifier = modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
        .semantics { contentDescription = description }, shape = MaterialTheme.shapes.extraSmall, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
    }
}

@Composable private fun ModifierKey(label: String, state: TerminalModifier, enabled: Boolean, modifier: Modifier,
    onTap: () -> Unit, onLock: () -> Unit) {
    val haptic = rememberHaptic()
    val description = tr(when (state) { TerminalModifier.OFF -> R.string.terminal_modifier_off; TerminalModifier.ONCE -> R.string.terminal_modifier_once; TerminalModifier.LOCKED -> R.string.terminal_modifier_locked })
    Box(modifier.heightIn(min = 48.dp).clip(MaterialTheme.shapes.extraSmall)
        .background(if (state.active) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
        .combinedClickable(enabled = enabled, role = Role.Button, onClick = { haptic(false); onTap() },
            onLongClickLabel = tr(if (state == TerminalModifier.LOCKED) R.string.terminal_unlock_modifier else R.string.terminal_lock_modifier, label),
            onLongClick = { haptic(true); onLock() })
        .semantics { contentDescription = label; stateDescription = description; selected = state.active }
        .padding(horizontal = 6.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false, color = if (!enabled) MaterialTheme.colorScheme.onSurface.copy(alpha = .38f)
                else if (state.active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.primary)
            if (state == TerminalModifier.LOCKED) Icon(WorkbenchIcons.Key, null, Modifier.size(12.dp))
        }
    }
}
