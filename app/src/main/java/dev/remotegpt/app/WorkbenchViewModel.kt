package dev.remotegpt.app

import android.app.Application
import android.os.SystemClock
import android.content.Context
import android.net.*
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.termux.terminal.*
import dev.remotegpt.app.data.*
import dev.remotegpt.client.*
import dev.remotegpt.terminal.SessionCallbacks
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.util.UUID
import kotlin.random.Random

class WorkbenchViewModel(application: Application) : AndroidViewModel(application), SshPrompts {
    private val app = application as RemoteApplication
    private val dao = app.database.workbench()
    private val mutable = MutableStateFlow(WorkbenchState())
    val state = mutable.asStateFlow()
    private data class FileRuntime(val ssh: SshConnection, val files: RemoteFiles)
    private data class Runtime(
        val ssh: SshConnection,
        val rpc: RpcClient,
        val api: CodexApi,
        val files: RemoteFiles,
        val scope: CoroutineScope,
    ) {
        val observedThreads = mutableMapOf<String, ThreadSummary>()
        val persistedThreads = mutableMapOf<String, ThreadSummary>()
        val polls = SessionPollSchedule()
        val sessions = SessionSync()
        val localQueue = LocalQueue(sessions)
        val currentReads = Semaphore(1)
        val activeReads = Semaphore(2)
        val idleReads = Semaphore(2)
        val readingResults = mutableSetOf<String>()
        var ancillary: Job? = null
        var rateLimitsRead: Job? = null
        var loadedThreads: Set<String> = emptySet()
        val statusVersions = mutableMapOf<String, Long>()
        var goalVersion = 0L
        var overviewVersion = 0L
        val syncWake = Channel<Unit>(Channel.CONFLATED)
        var overviewAt = 0L
        var loadedAt = 0L
        var overviewReading = false
        var loadedReading = false
        val forkParentLookups = ForkParentLookups()
        var forkParentLookup: Job? = null
        /** Null until the first queue probe; false means this older server lacks the API. */
        var queueSupported: Boolean? = null
    }
    private val runtimes = mutableMapOf<String, Runtime>()
    /** SSH/SFTP remains usable while the optional Codex proxy is restarting. */
    private val fileRuntimes = mutableMapOf<String, FileRuntime>()
    private val connections = mutableMapOf<String, Job>()
    private val resultMonitors = mutableMapOf<String, Job>()
    private val creatingThreads = mutableSetOf<String>()
    private val reconnectJobs = mutableMapOf<String, Job>()
    private val desiredConnections = mutableSetOf<String>()
    private val connectionEpochs = mutableMapOf<String, String>()
    private val retryBlocked = mutableSetOf<String>()
    private val healthChecks = mutableMapOf<String, Job>()
    private val checkAgain = mutableSetOf<String>()
    private var foreground = false
    private var backgroundKeepAlive = false
    private val connectionActive get() = foreground || backgroundKeepAlive
    private val uploads = mutableMapOf<String, Job>()
    private val persistence = mutableMapOf<String, Job>()
    private val imageLoads = mutableMapOf<String, Job>()
    private val terminalOpenings = mutableMapOf<Pair<String, String>, Job>()
    private val queueDrains = mutableMapOf<Pair<String, String>, Job>()
    private val terminalManager = TerminalManager(
        parentScope = viewModelScope,
        isTabVisible = { host, tabId ->
            foreground && state.value.activeHost == host && state.value.tab == WorkspaceTab.TERMINAL &&
                ui(host).selectedTerminal == tabId
        },
        onClipboardCopy = { text, fromRemote ->
            mutable.update { it.copy(clipboardRequest = ClipboardRequest(text, fromRemote = fromRemote)) }
        },
        onClipboardPaste = { session ->
            mutable.update { it.copy(clipboardRequest = ClipboardRequest(null, session)) }
        },
        onInputOverflow = { message(tr(R.string.ui_terminal_input_is_too_fast_please_try)) },
    )
    private val resultStore = ResultReceiptStore(dao, app.settings)
    private val dirtyResults = mutableSetOf<Pair<String, String>>()
    private val dirtyDrafts = mutableSetOf<Pair<String, String>>()
    private val dirtyEditors = mutableSetOf<String>()
    private val editorDrafts = EditorDraftStore(File(app.filesDir, "editor-drafts"))
    private val imageCache = RemoteImageCache(File(app.cacheDir, "remote-images"))
    private var imageGeneration = 0
    private var clearingImages = false
    private val memoryBudgets = mutableMapOf<String, ConversationMemoryBudget>()
    private val trims = mutableMapOf<String, Job>()
    private val cacheWrites = Mutex()
    private val draftWrites = Mutex()
    private var conversationCacheGeneration = 0L
    private val savedConversations = mutableMapOf<Pair<String, String>, Conversation>()
    private val conversationCheckpoints = ConversationCheckpoints<Pair<String, String>>(
        viewModelScope, SystemClock::elapsedRealtime,
        { (host, thread) -> writeConversation(host, thread) }, ::storageFailed,
    )
    private val backgroundRelease = BackgroundRelease(viewModelScope) {
        if (!connectionActive) {
            (fileRuntimes.keys + runtimes.keys + connections.keys).toSet().forEach { releaseConnection(it) }
            trimMemory()
        }
    }
    private val promptMutex = Mutex()
    private val diagnostic = ArrayDeque<String>()
    internal val syncTimings = SyncTimings()
    private val publication = StatePublication(state, viewModelScope,
        { before, after -> publicationFor(before, after, foreground) },
        { syncTimings.increment("ui_publications") })
    val uiState = publication.state
    /** Mirrors [foreground] so tray notifications react to app visibility as well as state. */
    private val visible = MutableStateFlow(false)
    private val taskTracker = TaskNotificationTracker()
    private val taskNotifier = TaskNotifier(app)
    init {
        TaskNotifier.createChannels(app)
        viewModelScope.launch(Dispatchers.Default) {
            // Conflated: streaming text emits often, but only transitions matter here.
            combine(state, visible) { s, v -> s to v }.conflate().collect { (s, v) ->
                taskNotifier.apply(taskTracker.update(s, v))
            }
        }
    }
    private val renderPending = mutableMapOf<String, Pair<Conversation, Long>>()
    private fun timing(operation: String, started: Long) = syncTimings.add(operation, SystemClock.elapsedRealtime() - started)
    fun conversationComposed(host: String, conversation: Conversation?) {
        val pending = renderPending[host] ?: return
        if (pending.first !== conversation) return
        timing("state_to_compose", pending.second)
        renderPending.remove(host)
    }
    private val network = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { viewModelScope.launch { networkChanged("available") } }
        override fun onLost(network: Network) { viewModelScope.launch { networkChanged("lost") } }
    }

    init {
        network.registerDefaultNetworkCallback(networkCallback)
        launchStorage { StorageUsage.clearSharedTemporaryFiles(app, maxAgeMs = 86_400_000L) }
        launchStorage { app.settings.theme.collect { value -> mutable.update { it.copy(theme = value) } } }
        launchStorage { app.settings.terminal.collect { value -> mutable.update { it.copy(terminalPreferences = value) } } }
        viewModelScope.launch { app.keepAliveState.collect { value -> mutable.update { it.copy(keepAliveRequested = value) } } }
        launchStorage {
            desiredConnections += app.settings.reconnectHosts()
            dao.hosts().collect { rows ->
                val profiles = rows.mapNotNull { runCatching { wireJson.decodeFromString<HostProfile>(it.json) }.getOrNull() }
                val storedActive = app.settings.activeHost.first()
                mutable.update { it.copy(profiles = profiles, activeHost = it.activeHost?.takeIf { id -> profiles.any { p -> p.id == id } }
                    ?: storedActive?.takeIf { id -> profiles.any { p -> p.id == id } } ?: profiles.firstOrNull()?.id) }
                for (profile in profiles) if (profile.id !in mutable.value.workspaces) {
                    val summaries = dao.threads(profile.id).mapNotNull { runCatching { wireJson.decodeFromString<ThreadSummary>(it.json) }.getOrNull() }.distinctBy { it.id }
                    val receipts = resultStore.loadHost(profile.id)
                    val hidden = app.settings.hiddenProjects(profile.id)
                    val projectThreads = app.settings.forkProjects(profile.id).associateBy { it.id }.withThreadSummaries(summaries)
                    val grouping = ThreadProjects(projectThreads, emptyList())
                    val last = app.settings.lastThread(profile.id)?.takeUnless { id ->
                        projectThreads[id]?.let { grouping.isHidden(it, hidden) } == true
                    }
                    val selected = summaries.firstOrNull { it.id == last }
                    val projects = (app.settings.projects(profile.id) + summaries.filterNot { it.archived }.map { ProjectProfile(projectPath(it.cwd)) }
                        + listOfNotNull(profile.defaultCwd.takeIf { it.startsWith('/') }?.let { ProjectProfile(projectPath(it)) }))
                        .distinctBy { it.path }.filterNot { it.path in hidden }
                    val project = (app.settings.lastProject(profile.id) ?: selected?.cwd?.let(::projectPath))?.takeUnless { it in hidden }
                    update(profile.id) { it.copy(results = receipts, threads = summaries.filterNot { t -> t.archived }, selectedThread = last, selectedSummary = selected,
                        projects = projects, hiddenProjects = hidden, projectThreads = projectThreads,
                        selectedProject = project, filePath = project.orEmpty()) }
                    editorDrafts.read(profile.id)?.let { draft -> update(profile.id) {
                        it.copy(editor = TextFile(draft.path, draft.original, draft.sha256), editorText = draft.text)
                    } }
                    if (last != null) loadCached(profile.id, last)
                    if (connectionActive && profile.id in desiredConnections) connect(profile.id)
                }
            }
        }
    }

    private fun launchStorage(start: CoroutineStart = CoroutineStart.DEFAULT, block: suspend CoroutineScope.() -> Unit) = viewModelScope.launch(start = start) {
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: java.io.IOException) { storageFailed(e) }
        catch (e: android.database.SQLException) { storageFailed(e) }
        catch (e: java.security.GeneralSecurityException) { storageFailed(e) }
    }
    private fun storageFailed(e: Exception) {
        record("storage_failed", e.javaClass.simpleName)
        message(tr(R.string.ui_cannot_read_or_write_local_data_check))
    }

    private fun update(host: String, block: (HostWorkspace) -> HostWorkspace) {
        val previous = ui(host)
        mutable.update { all ->
            val before = all.workspaces[host]
            val candidate = block(before ?: HostWorkspace())
            val stops = candidate.stoppingTurns.filterNot { (thread, turn) ->
                candidate.results[thread]?.let { it.turnId == turn && it.status in setOf("interrupted", "completed", "failed") } == true
            }
            val after = if (stops == candidate.stoppingTurns) candidate else candidate.copy(stoppingTurns = stops)
            if (after === before || after == before) all else all.copy(workspaces = all.workspaces + (host to after))
        }
        val current = ui(host)
        val budget = memoryBudgets.getOrPut(host) { ConversationMemoryBudget() }
        (current.conversations.keys - previous.conversations.keys).forEach(budget::touch)
        if (current.selectedThread != previous.selectedThread) current.selectedThread?.let(budget::touch)
        val budgetChanged = current.conversations !== previous.conversations &&
            (current.conversations.keys != previous.conversations.keys || current.conversations.any { (thread, conversation) ->
                conversation !== previous.conversations[thread] && conversation.activeTurn == null
            })
        if (budgetChanged || current.selectedThread != previous.selectedThread ||
            current.historySyncingThreads != previous.historySyncingThreads || current.approvals != previous.approvals || current.pendingQuestions != previous.pendingQuestions) scheduleTrim(host)
    }
    private fun pinned(ws: HostWorkspace) = setOfNotNull(ws.selectedThread) +
        ws.approvals.map { it.request.threadId } + ws.pendingQuestions.map { it.request.threadId } + ws.historySyncingThreads + ws.attentionSyncingThreads

    private fun scheduleTrim(host: String, aggressive: Boolean = false) {
        if (trims[host]?.isActive == true) return
        val job = launchStorage(start = CoroutineStart.LAZY) {
            try {
                delay(750)
                val budget = memoryBudgets.getOrPut(host) { ConversationMemoryBudget() }
                for (thread in budget.evictions(ui(host).conversations, pinned(ui(host)), aggressive)) {
                    val snapshot = ui(host).conversations[thread]?.takeIf { it.baselineLoaded } ?: continue
                    cacheWrites.withLock {
                        val ws = ui(host)
                        if (ws.conversations[thread] === snapshot && thread !in pinned(ws) && snapshot.activeTurn == null) {
                            saveConversation(host, thread, snapshot)
                            if (ui(host).conversations[thread] === snapshot && thread !in pinned(ui(host))) {
                                conversationCheckpoints.cancel(host to thread)
                                savedConversations.remove(host to thread)
                                runtimes[host]?.sessions?.dirty(thread)
                                update(host) { it.copy(conversations = it.conversations - thread) }
                            }
                        }
                    }
                }
            } finally { if (trims[host] === currentCoroutineContext()[Job]) trims.remove(host) }
        }
        trims[host] = job
        job.start()
    }
    fun trimMemory() { state.value.workspaces.keys.forEach { host -> trims.remove(host)?.cancel(); scheduleTrim(host, aggressive = true) } }

    private fun ui(host: String) = mutable.value.workspaces[host] ?: HostWorkspace()
    fun message(text: String?) { mutable.update { it.copy(message = text) } }
    fun selectTab(tab: WorkspaceTab) {
        if (state.value.workspace.selectedProject == null) return
        mutable.update { it.copy(tab = tab) }
        if (tab == WorkspaceTab.SESSIONS) state.value.activeHost?.let(::wakeObserver)
        if (tab == WorkspaceTab.FILES && state.value.workspace.files.isEmpty()) listFiles()
    }

    private fun rememberProjects(host: String, summaries: List<ThreadSummary>, paths: List<String> = summaries.map { it.cwd }) {
        val previous = ui(host)
        val projects = (previous.projects + paths.map { ProjectProfile(projectPath(it)) }).distinctBy { it.path }
            .filterNot { it.path in previous.hiddenProjects }
        val projectThreads = previous.projectThreads.withThreadSummaries(summaries)
        update(host) { it.copy(projects = projects, projectThreads = projectThreads) }
        if (previous.projects != projects) launchStorage { app.settings.projects(host, ui(host).projects) }
        persistForkProjects(host, previous.projectThreads)
        runtimes[host]?.let { resolveForkParents(host, it) }
    }

    private fun persistForkProjects(host: String, previous: Map<String, ThreadSummary>) {
        val current = ui(host).projectThreads
        if (current == previous || current.forkProjectMetadata() == previous.forkProjectMetadata()) return
        launchStorage {
            cacheWrites.withLock {
                // The paged thread cache can evict sources independently of the
                // visible forks that need them after an offline restart.
                state.value.workspaces[host]?.let { app.settings.forkProjects(host, it.projectThreads.forkProjectMetadata()) }
            }
        }
    }

    private fun resolveForkParents(host: String, rt: Runtime) {
        if (rt.forkParentLookup?.isActive == true) return
        // The source thread can be on a different page or archived. Read its
        // metadata without resuming it or adding it to the current session list.
        rt.forkParentLookup = rt.scope.launch {
            repeat(8) {
                if (runtimes[host] !== rt) return@launch
                val parentId = rt.forkParentLookups.next(ui(host).projectThreads, SystemClock.elapsedRealtime()) ?: return@launch
                val parent = try {
                    withTimeoutOrNull(3_000) { threadSummary(rt.api.read(parentId).obj("thread")) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (runtimes[host] !== rt) return@launch
                val previous = ui(host).projectThreads
                if (parent != null && parent.id == parentId && parent.cwd.startsWith('/') && parentId !in previous) {
                    rt.forkParentLookups.resolved(parentId)
                    update(host) { it.copy(projectThreads = previous + (parentId to parent)) }
                    persistForkProjects(host, previous)
                }
            }
        }
    }

    /** Local labels/visibility only. New projects go through createProject first. */
    internal fun saveProject(name: String, path: String) {
        val host = state.value.activeHost ?: return
        val root = projectPath(path.trim())
        if (!root.startsWith('/') || '\n' in root || '\u0000' in root) { message(tr(R.string.ui_enter_an_absolute_remote_directory)); return }
        update(host) { it.copy(projects = it.projects.filterNot { project -> project.path == root } + ProjectProfile(root, name.trim().ifBlank { projectName(root) }),
            hiddenProjects = it.hiddenProjects - root) }
        launchStorage { app.settings.projectVisibility(host, root, false); app.settings.projects(host, ui(host).projects) }
        openProject(root)
    }

    fun createProject(name: String, path: String, onSaved: (Boolean) -> Unit = {}) = viewModelScope.launch {
        val host = state.value.activeHost ?: return@launch
        if (ui(host).creatingProjectPath != null) return@launch
        val root = projectPath(path.trim())
        if (!root.startsWith('/') || '\n' in root || '\u0000' in root) {
            update(host) { it.copy(projectCreationError = tr(R.string.ui_enter_an_absolute_remote_directory)) }
            onSaved(false)
            return@launch
        }
        val origin = ui(host)
        val originTab = state.value.tab
        var saved = false
        update(host) { it.copy(creatingProjectPath = root, projectCreationError = null) }
        try {
            val rt = waitForFileRuntime(host) ?: error(tr(R.string.ui_remote_files_are_temporarily_unavailable_please_try))
            rt.files.ensureDirectory(root)
            if (host !in state.value.workspaces) return@launch
            // A reconnect/profile change must not attach the old server's result
            // to a new connection. Retrying mkdirs after an uncertain result is safe.
            if (fileRuntimes[host]?.ssh !== rt.ssh && runtimes[host]?.ssh !== rt.ssh)
                error(tr(R.string.ui_remote_files_are_temporarily_unavailable_please_try))
            val projects = ui(host).projects.filterNot { it.path == root } +
                ProjectProfile(root, name.trim().ifBlank { projectName(root) })
            app.settings.projectVisibility(host, root, false)
            app.settings.projects(host, projects)
            if (host !in state.value.workspaces) return@launch
            update(host) { it.copy(projects = projects, hiddenProjects = it.hiddenProjects - root) }
            saved = true
            if (state.value.activeHost == host && ui(host).selectedProject == origin.selectedProject &&
                ui(host).selectedThread == origin.selectedThread && state.value.tab == originTab) openProject(root)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (host in state.value.workspaces) update(host) { it.copy(projectCreationError =
                tr(R.string.ui_project_directory_failed, errorText(e))) }
        } finally {
            if (host in state.value.workspaces) update(host) { it.copy(creatingProjectPath = null) }
            onSaved(saved)
        }
    }

    fun clearProjectCreationError() {
        state.value.activeHost?.let { host ->
            if (ui(host).projectCreationError != null) update(host) { it.copy(projectCreationError = null) }
        }
    }

    /** Local navigation preference only. Remote sessions, files and drafts survive. */
    fun hideProject(path: String) {
        val host = state.value.activeHost ?: return
        val root = projectPath(path)
        val removed = ui(host).projects.firstOrNull { it.path == root } ?: ProjectProfile(root)
        val ws = ui(host)
        val selectedGroup = ws.selectedSummary?.let(ThreadProjects(ws.projectThreads, ws.threads)::path)
        if (ws.selectedProject == root || selectedGroup == root) {
            switchProject(host, null)
            mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
        }
        update(host) { it.copy(projects = it.projects.filterNot { project -> project.path == root }, hiddenProjects = it.hiddenProjects + root) }
        launchStorage { app.settings.projectVisibility(host, root, true); app.settings.projects(host, ui(host).projects) }
        mutable.update { it.copy(projectHideUndo = ProjectHideUndo(host, removed)) }
    }

    fun dismissProjectHideUndo(token: String) {
        mutable.update { if (it.projectHideUndo?.token == token) it.copy(projectHideUndo = null) else it }
    }

    fun undoHideProject(token: String) {
        val undo = state.value.projectHideUndo?.takeIf { it.token == token } ?: return
        mutable.update { it.copy(projectHideUndo = null) }
        if (undo.host !in state.value.workspaces) return
        val root = undo.project.path
        update(undo.host) { ws ->
            ws.copy(
                projects = (ws.projects.filterNot { it.path == root } + undo.project),
                hiddenProjects = ws.hiddenProjects - root,
            )
        }
        launchStorage {
            app.settings.projectVisibility(undo.host, root, false)
            app.settings.projects(undo.host, ui(undo.host).projects)
        }
    }

    fun openProject(path: String) {
        val host = state.value.activeHost ?: return
        switchProject(host, projectPath(path))
        mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
    }

    private fun switchProject(host: String, root: String?) {
        update(host) { ws ->
            val files = ws.projectFiles + listOfNotNull(ws.selectedProject?.let { it to ProjectFiles(ws.filePath, ws.files) })
            val remembered = files[root]
            ws.copy(selectedProject = root, selectedThread = null, selectedSummary = null,
                filePath = remembered?.path ?: root.orEmpty(), files = remembered?.entries.orEmpty(), projectFiles = files,
                selectedTerminal = ws.projectTerminals[root] ?: ws.terminals.firstOrNull { it.projectPath == root }?.id,
                loadingFiles = false, loadingHistory = false)
        }
        launchStorage { app.settings.location(host, root, null) }
    }

    fun backToProjects() {
        state.value.activeHost?.let { switchProject(it, null) }
        mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
        state.value.activeHost?.let { host ->
            val ws = ui(host)
            if (ws.archived) {
                update(host) { it.copy(archived = false) }
                refreshThreads(host)
            }
        }
    }

    fun navigateBack() {
        when {
            state.value.tab != WorkspaceTab.SESSIONS -> selectTab(WorkspaceTab.SESSIONS)
            state.value.workspace.selectedThread != null -> backToProjects()
            state.value.workspace.selectedProject != null -> backToProjects()
        }
    }
    fun theme(value: String) { launchStorage { app.settings.theme(value) } }
    fun terminalFontSize(value: Float) { launchStorage { app.settings.terminalFontSize(value) } }
    fun terminalExtraKeys(value: Boolean) { launchStorage { app.settings.terminalExtraKeys(value) } }
    fun selectHost(id: String) {
        mutable.update { it.copy(activeHost = id, tab = WorkspaceTab.SESSIONS) }
        wakeObserver(id)
        launchStorage { app.settings.activeHost(id) }
    }

    private fun wakeObserver(host: String) {
        val rt = runtimes[host] ?: return
        val thread = ui(host).selectedThread ?: return
        if (!ui(host).observing(thread) || !state.value.chatVisible(host, foreground)) return
        rt.polls.hint(thread, SystemClock.elapsedRealtime(), immediate = true)
        rt.syncWake.trySend(Unit)
    }

    private val profileWrites = Mutex()
    private var replacingHosts = emptySet<String>()

    // Read Room under profileWrites. The Flow may still expose pre-restore credential IDs.
    private suspend fun storedProfile(id: String) = dao.savedHosts().firstOrNull { it.id == id }
        ?.let { wireJson.decodeFromString<HostProfile>(it.json) }

    // A null baseline means create only. Never infer the baseline from a later UI snapshot.
    fun saveProfile(profile: HostProfile, credentials: Map<String, Credential>,
        opened: HostProfile? = null, onSaved: (Boolean) -> Unit = {}) = viewModelScope.launch {
        if (!profileWrites.tryLock()) {
            message(tr(R.string.backup_busy))
            onSaved(false)
            return@launch
        }
        try {
            require(profile.name.isNotBlank()) { tr(R.string.ui_enter_a_connection_name) }
            require(profile.codexPath.isNotBlank() && '\n' !in profile.codexPath) { tr(R.string.ui_enter_the_codex_executable_path) }
            for (endpoint in profile.jumps + profile.endpoint) {
                require(endpoint.host.isNotBlank() && endpoint.username.isNotBlank() && endpoint.port in 1..65535) { tr(R.string.ui_enter_a_host_username_and_valid_port) }
            }
            val endpoints = profile.jumps + profile.endpoint
            val used = endpoints.map { it.credentialId }.toSet()
            val previous = storedProfile(profile.id)
            if (!HostProfilePolicy.matchesEditor(profile.id, opened, previous)) {
                message(tr(R.string.ssh_edit_outdated))
                onSaved(false)
                return@launch
            }
            val credentialsChanged = withContext(Dispatchers.IO) {
                var anyChanged = false
                for (endpoint in endpoints) {
                    val id = endpoint.credentialId
                    val raw = credentials[id]
                    val existing = runCatching { app.secrets.read(id) }.getOrNull() ?: Credential()
                    if (endpoint.auth == AuthKind.INTERACTIVE) {
                        if (!HostProfilePolicy.isEmpty(existing)) {
                            app.secrets.remove(id)
                            anyChanged = true
                        }
                        continue
                    }
                    if (raw == null) continue
                    val scrubbed = HostProfilePolicy.scrubCredential(endpoint.auth, raw)
                    if (existing != scrubbed) {
                        if (HostProfilePolicy.shouldRemoveSecret(endpoint.auth, scrubbed)) app.secrets.remove(id)
                        else app.secrets.save(id, scrubbed)
                        anyChanged = true
                    }
                }
                anyChanged
            }
            val connectionChanged = previous != null && (previous.endpoint != profile.endpoint || previous.jumps != profile.jumps ||
                previous.codexPath != profile.codexPath || previous.socketPath != profile.socketPath || credentialsChanged)
            val needsReconnect = connectionChanged && (profile.id in desiredConnections || ui(profile.id).connection != ConnectionStatus.OFFLINE)
            if (connectionChanged) disconnect(profile.id)
            dao.putHost(HostRow(profile.id, wireJson.encodeToString(profile)))
            withContext(Dispatchers.IO) { previous?.let { old -> (old.jumps + old.endpoint).filter { it.credentialId !in used }.forEach { app.secrets.remove(it.credentialId) } } }
            if (previous == null && state.value.profiles.none { it.id != profile.id }) selectHost(profile.id)
            message(tr(if (needsReconnect) R.string.ui_connection_saved_reconnect else R.string.ui_connection_saved))
            onSaved(true)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { message(e.message ?: tr(R.string.ui_save_failed)); onSaved(false) }
        finally { profileWrites.unlock() }
    }
    fun deleteProfile(profile: HostProfile) = launchStorage {
        if (!profileWrites.tryLock()) {
            message(tr(R.string.backup_busy))
            return@launchStorage
        }
        try {
            val current = storedProfile(profile.id) ?: return@launchStorage
            if (!HostProfilePolicy.matchesEditor(profile.id, profile, current)) {
                message(tr(R.string.ssh_edit_outdated))
                return@launchStorage
            }
            removeProfile(current)
        } finally { profileWrites.unlock() }
    }
    private suspend fun removeProfile(profile: HostProfile) {
        disconnect(profile.id)
        conversationCacheGeneration++
        conversationCheckpoints.cancelMatching { it.first == profile.id }
        trims.remove(profile.id)?.cancel()
        memoryBudgets.remove(profile.id)
        renderPending.remove(profile.id)
        queueDrains.keys.filter { it.first == profile.id }.toList().forEach { queueDrains.remove(it)?.cancel() }
        dirtyResults.removeAll { it.first == profile.id }
        dirtyDrafts.removeAll { it.first == profile.id }
        dirtyEditors.remove(profile.id)
        editorDrafts.write(profile.id, null)
        persistence.keys.filter { it.contains(":${profile.id}:") }.forEach { persistence.remove(it)?.cancel() }
        ui(profile.id).drafts.values.forEach { draft ->
            (draft.attachments + draft.edit?.input?.attachments.orEmpty() + draft.queued.flatMap { it.input.attachments })
                .forEach { uploads.remove(it.id)?.cancel() }
        }
        imageCache.clearHost(profile.id)
        val remainingHostKeys = state.value.profiles.filter { it.id != profile.id }.flatMapTo(HashSet(), ::profileHostKeyNames)
        val unusedHostKeys = profileHostKeyNames(profile) - remainingHostKeys
        mutable.update { it.copy(workspaces = it.workspaces - profile.id) }
        cacheWrites.withLock {
            savedConversations.keys.removeAll { it.first == profile.id }
            dao.deleteWorkspace(profile.id)
        }
        app.settings.removeHost(profile.id, unusedHostKeys)
        withContext(Dispatchers.IO) { (profile.jumps + profile.endpoint).forEach { app.secrets.remove(it.credentialId) } }
    }

    override suspend fun credential(id: String) = withContext(Dispatchers.IO) { app.secrets.read(id) }
    override suspend fun knownHostKeyAlgorithms(route: String, host: String, port: Int): List<String> =
        app.settings.hostKeyAlgorithms(host, port, route)
    override suspend fun verifyHostKey(host: String, port: Int, algorithm: String, fingerprint: String): Boolean =
        verifyHostKey("", host, port, algorithm, fingerprint)
    override suspend fun verifyHostKey(route: String, host: String, port: Int, algorithm: String, fingerprint: String): Boolean = promptMutex.withLock {
        val previous = app.settings.fingerprint(host, port, route)
        if (previous == fingerprint) return@withLock true
        val answer = CompletableDeferred<Boolean>()
        val entry = ConnectionPrompt.HostKey(HostKeyChallenge(host, port, algorithm, fingerprint, previous, route), answer)
        withContext(Dispatchers.Main) { mutable.update { it.copy(prompt = entry) } }
        try {
            val trusted = withTimeout(110_000) { answer.await() }
            if (trusted) app.settings.trust(host, port, fingerprint, route, algorithm)
            trusted
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                mutable.update { if (it.prompt === entry) it.copy(prompt = null) else it }
            }
        }
    }
    override suspend fun keyboard(prompt: KeyboardPrompt): List<String> = promptMutex.withLock {
        val answer = CompletableDeferred<List<String>>()
        val entry = ConnectionPrompt.Keyboard(prompt, answer)
        withContext(Dispatchers.Main) { mutable.update { it.copy(prompt = entry) } }
        try { withTimeout(110_000) { answer.await() } }
        finally {
            withContext(NonCancellable + Dispatchers.Main) {
                mutable.update { if (it.prompt === entry) it.copy(prompt = null) else it }
            }
        }
    }

    fun connect(host: String? = state.value.activeHost, bootstrap: Boolean = false) {
        if (host == null) return
        if (host in replacingHosts) { message(tr(R.string.backup_busy)); return }
        retryBlocked.remove(host)
        desiredConnections += host
        if (runtimes[host] != null) { checkConnection(host); return }
        reconnectJobs.remove(host)?.cancel()
        startConnection(host, bootstrap, recovering = false)
    }

    private fun startConnection(host: String, bootstrap: Boolean = false, recovering: Boolean = true) {
        if (connections[host]?.isActive == true || runtimes[host] != null || host in retryBlocked) return
        val profile = state.value.profiles.firstOrNull { it.id == host } ?: return
        if (!hasNetwork()) {
            update(host) { it.copy(connection = ConnectionStatus.WAITING_NETWORK) }
            scheduleReconnect(host)
            return
        }
        val epoch = UUID.randomUUID().toString()
        connectionEpochs[host] = epoch
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            update(host) { it.copy(connection = if (recovering) ConnectionStatus.RECONNECTING else ConnectionStatus.CONNECTING,
                error = null, needsBootstrap = false, attentionSyncingThreads = attentionThreads(it),
                approvals = emptyList(), pendingQuestions = emptyList()) }
            var ssh: SshConnection? = null
            var rpc: RpcClient? = null
            var stage = "ssh"
            try {
                record("connect_start", "epoch=${epoch} attempt=${ui(host).reconnectAttempt}")
                ssh = SshConnection.connect(profile, this@WorkbenchViewModel)
                fileRuntimes.remove(host)?.let { previous -> if (previous.ssh !== ssh) withContext(NonCancellable + Dispatchers.IO) { runCatching { previous.ssh.close() } } }
                fileRuntimes[host] = FileRuntime(ssh, RemoteFiles(ssh))
                stage = "cli_version"
                val cliVersion = ssh.command("${shellQuote(profile.codexPath)} --version").trim()
                if (!CodexCompatibility.isSupported(cliVersion)) throw UnsupportedServer(tr(R.string.ui_unsupported_cli_version_the_minimum_is_the , cliVersion.ifBlank { tr(R.string.ui_unknown) }, CodexCompatibility.MINIMUM_VERSION))
                val connection = ssh
                val (client, version) = connectSharedSocket(
                    customSocket = profile.socketPath.isNotBlank(),
                    allowBootstrap = bootstrap,
                    probe = {
                        stage = "proxy_initialize"
                        connectAppServer(connection)
                    },
                    bootstrap = {
                        stage = "bootstrap"
                        connection.bootstrap()
                    },
                )
                rpc = client
                val rt = Runtime(
                    ssh = connection,
                    rpc = client,
                    api = CodexApi(client),
                    files = RemoteFiles(connection),
                    scope = CoroutineScope(SupervisorJob(viewModelScope.coroutineContext[Job]) + Dispatchers.Main.immediate),
                )
                ensureActive()
                if (connectionEpochs[host] != epoch) {
                    rt.scope.cancel()
                    return@launch
                }
                runtimes[host] = rt
                record("proxy_ready", "epoch=${epoch} rpc=${client.epoch} cli=${CodexCompatibility.parse(cliVersion)} protocol=$version")
                // The protocol is ready. Metadata and discovery must not gate the selected conversation.
                update(host) { it.copy(connection = ConnectionStatus.ONLINE, serverVersion = version,
                    error = null, reconnectAttempt = 0, loadingHistory = it.selectedThread != null) }
                rt.scope.launch { consume(host, rt) }
                launchStorage { app.settings.reconnect(host, true) }
                update(host) { it.copy(collaborationModes = emptySet(), goalSupported = null, goalBusy = emptySet()) }
                stage = "synchronize"
                val restoreStarted = SystemClock.elapsedRealtime()
                coroutineScope {
                    val restore = async(start = CoroutineStart.UNDISPATCHED) { restoreSelectedThread(host, rt) }
                    startAncillarySync(host, rt, reportDaemonVersion = profile.socketPath.isBlank())
                    monitorResults(host, rt)
                    restore.await()
                    restorePendingAttention(host, rt)
                }
                ensureActive()
                if (runtimes[host] !== rt || connectionEpochs[host] != epoch) return@launch
                timing("connection_restore", restoreStarted)
                record("connected", "epoch=${epoch} version=$version")
            } catch (e: Exception) {
                val current = connectionEpochs[host] == epoch
                if (current) {
                    runtimes[host]?.takeIf { it.rpc === rpc }?.let { retireRuntime(host, it) }
                    if (e !is CancellationException || e is TimeoutCancellationException) {
                        val permanent = requiresAttention(e, stage)
                        if (permanent) retryBlocked += host
                        update(host) { it.copy(connection = if (permanent) ConnectionStatus.ERROR else recoveryStatus(),
                            error = errorText(e), needsBootstrap = e is DaemonNotRunning,
                            approvals = emptyList(), pendingQuestions = emptyList()) }
                        record("connect_failed", "epoch=${epoch} stage=${stage} reason=${connectionDiagnostic(e)} retry=${!permanent}")
                    }
                }
                val closeSsh = ssh == null || fileRuntimes[host]?.ssh !== ssh
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { rpc?.close() }
                    if (closeSsh) runCatching { ssh?.close() }
                }
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
            } finally {
                if (connectionEpochs[host] == epoch) {
                    connections.remove(host)
                    if (runtimes[host] == null) scheduleReconnect(host)
                    else if (host in checkAgain) checkConnection(host)
                }
            }
        }
        connections[host] = job
        job.start()
    }

    private suspend fun connectAppServer(ssh: SshConnection): Pair<RpcClient, String> {
        val rpc = RpcClient(ProxyTransport(ssh), onTiming = { method, milliseconds, outcome ->
            syncTimings.add("rpc.$method.$outcome", milliseconds)
        }, onTraffic = { direction, bytes ->
            syncTimings.increment("rpc_${direction}_messages")
            syncTimings.increment("rpc_${direction}_bytes", bytes)
        }, clientVersion = BuildConfig.VERSION_NAME)
        try {
            val reported = CodexCompatibility.reportedServerVersion(rpc.connect())
            if (!CodexCompatibility.isSupported(reported)) {
                throw UnsupportedServer(tr(R.string.ui_the_socket_did_not_report_a_supported,
                    CodexCompatibility.versionText(reported) ?: tr(R.string.ui_unknown), CodexCompatibility.MINIMUM_VERSION))
            }
            return rpc to requireNotNull(CodexCompatibility.versionText(reported))
        } catch (e: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { rpc.close() } }
            throw e
        }
    }

    private fun requiresAttention(error: Throwable, stage: String): Boolean {
        val causes = generateSequence(error) { it.cause }.take(8).toList()
        if (causes.any { it is HostKeyRejected || it is UnsupportedServer || it is DaemonNotRunning ||
                it is SharedSocketUnavailable || it is SharedSocketInUse || it is SharedSocketAccessDenied ||
                it is SharedSocketNotReady }) return true
        if (stage == "proxy_initialize" && error is ClientStateException &&
            error.code == ClientErrorCode.PROXY_CONNECT_FAILED) return true
        if (causes.any { it is java.net.SocketException || it is java.net.SocketTimeoutException || it is java.io.EOFException }) return false
        return causes.any { it is RpcException || it.javaClass.simpleName == "UserAuthException" ||
            it is IllegalArgumentException || it is java.security.GeneralSecurityException } ||
            (stage == "ssh" && error is TimeoutCancellationException) ||
            ((stage == "cli_version" || stage == "bootstrap") && error is RemoteCommandFailed)
    }

    private fun hasNetwork() = network.activeNetwork != null
    private fun recoveryStatus() = if (hasNetwork()) ConnectionStatus.RECONNECTING else ConnectionStatus.WAITING_NETWORK

    /** Remove ownership before asynchronous close: late callbacks cannot change a new connection. */
    private fun retireRuntime(host: String, rt: Runtime) {
        if (runtimes[host] !== rt) return
        runtimes.remove(host)
        rt.ancillary?.cancel()
        rt.scope.cancel()
        renderPending.remove(host)
        resultMonitors.remove(host)?.cancel()
        rt.rateLimitsRead?.cancel()
        rt.rpc.invalidate()
        update(host) { it.copy(attentionSyncingThreads = attentionThreads(it), stoppingTurns = emptyMap(), historySyncingThreads = emptySet(),
            approvals = emptyList(), pendingQuestions = emptyList(), loadingHistory = false, loadingThreads = false,
            account = "", accountPlanType = null, accountRateLimits = null, loadingAccountRateLimits = false) }
        // Keep the SSH transport for SFTP/terminal while only the Codex proxy
        // is being rebuilt. Full disconnect closes it below.
        viewModelScope.launch(Dispatchers.IO) { rt.rpc.close() }
    }

    fun disconnect(host: String? = state.value.activeHost) {
        if (host == null) return
        desiredConnections.remove(host)
        retryBlocked.remove(host)
        launchStorage { app.settings.reconnect(host, false) }
        releaseConnection(host)
    }

    private fun releaseConnection(host: String) {
        terminalOpenings.keys.filter { it.first == host }.toList().forEach { terminalOpenings.remove(it)?.cancel() }
        terminalManager.releaseHost(host, ui(host).terminals)
        imageLoads.keys.filter { it.startsWith("$host:") }.toList().forEach { imageLoads.remove(it)?.cancel() }
        connectionEpochs[host] = UUID.randomUUID().toString()
        reconnectJobs.remove(host)?.cancel()
        healthChecks.remove(host)?.cancel()
        checkAgain.remove(host)
        connections.remove(host)?.cancel()
        runtimes[host]?.let { retireRuntime(host, it) }
        fileRuntimes.remove(host)?.let { runtime -> viewModelScope.launch(Dispatchers.IO) { runCatching { runtime.ssh.close() } } }
        update(host) { it.copy(connection = ConnectionStatus.OFFLINE, approvals = emptyList(), pendingQuestions = emptyList(), error = null, reconnectAttempt = 0,
            terminals = emptyList(), selectedTerminal = null, projectTerminals = emptyMap(), openingTerminalProjects = emptySet(), imageLoading = emptySet()) }
    }

    private fun reconnectOffline(immediate: Boolean = false) {
        if (!connectionActive) return
        desiredConnections.toList().forEach { host ->
            if (runtimes[host] == null && connections[host]?.isActive != true) scheduleReconnect(host, immediate)
        }
    }
    private fun scheduleReconnect(host: String, immediate: Boolean = false) {
        if (!connectionActive || host !in desiredConnections || host in retryBlocked || runtimes[host] != null) return
        if (immediate) reconnectJobs.remove(host)?.cancel()
        if (reconnectJobs[host]?.isActive == true) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var attempt = 0
            while (isActive && connectionActive && host in desiredConnections && host !in retryBlocked) {
                if (runtimes[host] != null) break
                if (!hasNetwork()) {
                    update(host) { it.copy(connection = ConnectionStatus.WAITING_NETWORK) }
                    // A network callback wakes the next attempt; no connection attempts while offline.
                    break
                }
                update(host) { it.copy(connection = ConnectionStatus.RECONNECTING) }
                val base = listOf(1000L, 2000L, 4000L, 8000L, 15000L, 30000L)[attempt.coerceAtMost(5)]
                if (!(immediate && attempt == 0)) delay((base * Random.nextDouble(0.8, 1.2)).toLong().coerceAtMost(30_000))
                if (!connectionActive || !hasNetwork()) continue
                update(host) { it.copy(reconnectAttempt = it.reconnectAttempt + 1) }
                record("reconnect_attempt", "attempt=${ui(host).reconnectAttempt}")
                startConnection(host)
                connections[host]?.join()
                attempt++
            }
        }
        reconnectJobs[host] = job
        job.start()
    }

    private fun networkChanged(event: String) {
        val caps = network.activeNetwork?.let { network.getNetworkCapabilities(it) }
        val type = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
        record("network", "${event} transport=${type} foreground=${foreground} keepAlive=${backgroundKeepAlive}")
        if (!connectionActive) return
        (runtimes.keys + connections.keys).toSet().forEach { checkConnection(it) }
        reconnectOffline(immediate = true)
    }

    private fun checkConnection(host: String) {
        if (!connectionActive) return
        if (connections[host]?.isActive == true) { checkAgain += host; return }
        val rt = runtimes[host] ?: return
        if (healthChecks[host]?.isActive == true) { checkAgain += host; return }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                do {
                    checkAgain.remove(host)
                    if (runtimes[host] !== rt) return@launch
                    record("health_check", "epoch=${rt.rpc.epoch}")
                    try {
                        // Stable, read-only API; a response proves both proxy and daemon are reachable.
                        withTimeout(8_000) { rt.rpc.request("thread/loaded/list", buildJsonObject { put("limit", 1) }) }
                    } catch (e: RpcException) {
                        // A protocol error is also proof of liveness; never tear down SSH for it.
                        record("health_response", "rpc_error code=${e.code}")
                    }
                    if (runtimes[host] !== rt) return@launch
                    // A healthy transport stays usable while the selected conversation catches up.
                    ui(host).selectedThread?.let { thread ->
                        if (ui(host).conversations[thread]?.activeTurn != null) rt.sessions.dirty(thread)
                    }
                    restoreSelectedThread(host, rt)
                    restorePendingAttention(host, rt)
                } while (host in checkAgain && connectionActive)
                if (runtimes[host] === rt) {
                    update(host) { it.copy(connection = ConnectionStatus.ONLINE, error = null) }
                    monitorResults(host, rt)
                    record("health_ok", "epoch=${rt.rpc.epoch}")
                }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                if (runtimes[host] === rt) {
                    record("health_failed", "epoch=${rt.rpc.epoch} reason=${connectionDiagnostic(e)}")
                    if (e is RpcException && rt.rpc.isConnected) {
                        // A rejected thread resume/read does not make an otherwise healthy SSH
                        // connection unusable. Keep independent terminals and file transfers alive.
                        retryBlocked += host
                        update(host) { it.copy(connection = ConnectionStatus.ERROR, approvals = emptyList(), pendingQuestions = emptyList(),
                            error = tr(R.string.ui_the_server_is_connected_but_session_sync)) }
                        return@launch
                    }
                    retireRuntime(host, rt)
                    if (requiresAttention(e, "health")) retryBlocked += host
                    update(host) { it.copy(connection = if (host in retryBlocked) ConnectionStatus.ERROR else recoveryStatus(), error = errorText(e)) }
                    scheduleReconnect(host, immediate = true)
                }
            } finally {
                if (healthChecks[host] === currentCoroutineContext()[Job]) {
                    healthChecks.remove(host)
                    checkAgain.remove(host)
                }
            }
        }
        healthChecks[host] = job
        job.start()
    }

    fun onForeground() {
        foreground = true
        visible.value = true
        publication.flush()
        backgroundRelease.update(connectionActive)
        record("lifecycle", "foreground")
        (runtimes.keys + connections.keys).toSet().forEach { checkConnection(it) }
        reconnectOffline(immediate = true)
    }
    fun onBackground() {
        foreground = false
        visible.value = false
        backgroundRelease.update(connectionActive)
        runtimes.values.forEach { it.syncWake.trySend(Unit) }
        record("lifecycle", "background")
        if (backgroundKeepAlive) {
            reconnectOffline(immediate = true)
            flush()
            return
        }
        resultMonitors.values.forEach { it.cancel() }
        reconnectJobs.values.forEach { it.cancel() }; reconnectJobs.clear()
        healthChecks.values.forEach { it.cancel() }; healthChecks.clear(); checkAgain.clear()
        flush()
    }

    /** Called by the foreground service; the remote daemon remains authoritative. */
    fun setBackgroundKeepAlive(enabled: Boolean) {
        if (backgroundKeepAlive == enabled) return
        backgroundKeepAlive = enabled
        backgroundRelease.update(connectionActive)
        mutable.update { it.copy(backgroundKeepAlive = enabled) }
        record("keep_alive", if (enabled) "enabled" else "disabled")
        if (enabled) {
            reconnectOffline(immediate = true)
            runtimes.forEach { (host, runtime) -> monitorResults(host, runtime) }
        } else if (!foreground) {
            resultMonitors.values.forEach { it.cancel() }
            reconnectJobs.values.forEach { it.cancel() }; reconnectJobs.clear()
            healthChecks.values.forEach { it.cancel() }; healthChecks.clear(); checkAgain.clear()
        }
    }

    private suspend fun consume(host: String, rt: Runtime) {
        var failure: Throwable? = null
        try { for (event in rt.rpc.events) {
            if (runtimes[host] !== rt || !rt.rpc.isConnected) break
            val applyStarted = SystemClock.elapsedRealtime()
            val received = when (event) {
                is RpcEvent.Notification -> event.receivedNanos
                is RpcEvent.Request -> event.receivedNanos
                else -> null
            }
            received?.let { syncTimings.add("event_queue", (System.nanoTime() - it) / 1_000_000) }
            when (event) {
                is RpcEvent.Barrier -> event.applied.complete(Unit)
                is RpcEvent.Disconnected -> { failure = event.reason; break }
                is RpcEvent.Request -> {
                    val request = event.request
                    if (request.supportedApproval) update(host) { ws ->
                        val previous = ws.approvals.firstOrNull { it.request.key == request.key }
                        ws.copy(approvals = ws.approvals.filterNot { it.request.key == request.key } +
                            (previous?.copy(request = request) ?: PendingApproval(request)))
                    }
                    else if (request.userQuestions != null) update(host) { ws ->
                        val previous = ws.pendingQuestions.firstOrNull { it.request.key == request.key }
                        ws.copy(pendingQuestions = ws.pendingQuestions.filterNot { it.request.key == request.key } +
                            (previous?.copy(request = request) ?: PendingQuestions(request)))
                    }
                    else if (request.isDynamicToolCall) {
                        message(tr(R.string.ui_dynamic_tool_unavailable, request.dynamicToolName ?: request.method, tr(R.string.ui_stop_task)))
                    }
                    else if (!ui(host).observing(request.threadId)) {
                        rt.rpc.rejectUnsupported(request)
                        message(tr(R.string.ui_this_client_cannot_handle_no_permission_was, request.method))
                    }
                }
                is RpcEvent.Notification -> {
                    val thread = event.params.string("threadId")
                    if (thread != null && event.method in setOf("thread/goal/updated", "thread/goal/cleared")) {
                        rt.goalVersion++
                        val goal = parseThreadGoal(event.params["goal"])
                        update(host) { it.copy(goalSupported = true, goals = if (goal == null) it.goals - thread else it.goals + (thread to goal)) }
                    }
                    if (event.method in setOf("turn/started", "turn/completed", "thread/status/changed", "thread/started", "thread/archived", "thread/unarchived", "thread/name/updated")) {
                        val changed = thread ?: event.params.obj("thread").string("id")
                        changed?.let { rt.statusVersions[it] = (rt.statusVersions[it] ?: 0) + 1 }
                        rt.overviewVersion++
                        val now = SystemClock.elapsedRealtime()
                        changed?.let { rt.polls.pushed(it, now) }
                        if (event.method in setOf("thread/started", "thread/archived", "thread/unarchived", "thread/name/updated")) {
                            rt.overviewAt = minOf(rt.overviewAt, now + 750)
                            if (event.method == "thread/started") rt.loadedAt = minOf(rt.loadedAt, now + 750)
                        }
                        rt.syncWake.trySend(Unit)
                    }
                    if (event.method == "thread/queue/changed" && thread != null) {
                        rt.scope.launch { syncRemoteQueue(host, rt, thread) }
                    }
                    if (event.method == "serverRequest/resolved") update(host) { ws -> ws.copy(approvals = ws.approvals.filterNot { it.request.id == event.params["requestId"] },
                        pendingQuestions = ws.pendingQuestions.filterNot { it.request.id == event.params["requestId"] }) }
                    if (event.method == "thread/started") {
                        val summary = threadSummary(event.params.obj("thread"))
                        rt.observedThreads[summary.id] = summary
                        update(host) { ws ->
                            if (ws.archived) return@update ws
                            val existing = ws.threads.firstOrNull { it.id == summary.id }
                            val merged = summary.copy(awaitingFirstMessage = existing?.awaitingFirstMessage == true)
                            ws.copy(threads = listOf(merged) + ws.threads.filterNot { it.id == summary.id })
                        }
                        rememberProjects(host, listOf(summary))
                    }
                    if (thread != null) {
                        if (event.method == "turn/completed") rt.sessions.dirty(thread)
                        if (event.method in setOf("thread/closed", "thread/archived", "thread/unarchived") ||
                            (event.method == "thread/status/changed" && event.params.obj("status").string("type") == "notLoaded")) {
                            rt.sessions.closed(thread)
                        }
                        if (event.method == "turn/started" || event.method == "turn/completed") {
                            val turn = event.params.obj("turn")
                            turn.string("id")?.let { turnId ->
                                update(host) { ws -> ws.copy(results = ws.results + (thread to observeResult(ws.results[thread], turnId,
                                    if (event.method == "turn/started") "inProgress" else turn.string("status").orEmpty(), 0, liveEvent = true)),
                                    threads = ws.threads.map { if (it.id == thread) it.copy(status = if (event.method == "turn/started") "active" else "idle") else it }) }
                                persistResults(host, thread)
                            }
                        }
                        // Hydrate the durable body before applying a delta. The ordered
                        // event consumer holds subsequent events while this read completes.
                        val after = applyConversationNotification(thread, event.method, event.params,
                            current = { ui(host).conversations[thread] },
                            restore = { loadConversationCache(host, thread) },
                            isCurrent = { runtimes[host] === rt && rt.rpc.isConnected },
                        )
                        if (runtimes[host] !== rt || !rt.rpc.isConnected) break
                        var conversationChanged = false
                        update(host) { ws ->
                            val before = ws.conversations[thread]
                            val threads = when (event.method) {
                                "thread/name/updated" -> ws.threads.map { if (it.id == thread) it.copy(title = event.params.string("name") ?: it.title) else it }
                                "thread/status/changed" -> ws.threads.map { if (it.id == thread) it.copy(status = event.params.obj("status").string("type") ?: it.status) else it }
                                "thread/archived", "thread/unarchived" -> ws.threads.filterNot {
                                    it.id == thread && it.archived != (event.method == "thread/archived")
                                }
                                else -> ws.threads
                            }
                            conversationChanged = after != null && after != before
                            ws.copy(conversations = if (conversationChanged && after != null) ws.conversations + (thread to after) else ws.conversations, threads = threads,
                                threadListRevision = ws.threadListRevision +
                                    if (event.method in setOf("thread/archived", "thread/unarchived")) 1 else 0)
                        }
                        if (conversationChanged) {
                            if (Timeline.needsBaseline(event.method)) persistConversation(host, thread, immediate = event.method == "turn/completed")
                            if (ui(host).selectedThread == thread) ui(host).conversations[thread]?.let {
                                renderPending[host] = it to SystemClock.elapsedRealtime()
                            }
                        }
                        if (event.method == "turn/completed") {
                            val turn = event.params.obj("turn")
                            val completed = turn.string("id")?.takeIf { turn.string("status") == "completed" }
                            if (completed == null) rt.localQueue.pause(thread)
                            if (!ui(host).observing(thread)) rt.scope.launch {
                                try {
                                    // The event consumer must remain free to apply the history barrier.
                                    if (ui(host).selectedThread == thread) synchronizeHistory(host, thread, rt)
                                    if (completed != null) drainQueued(host, rt, thread, completed)
                                } catch (e: CancellationException) { throw e }
                                catch (e: RpcException) {
                                    if (e.isThreadWriterConflict() && runtimes[host] === rt) threadProblem(host, thread, e)
                                    else record("history_sync_failed", e.javaClass.simpleName)
                                }
                                catch (e: Exception) { record("history_sync_failed", e.javaClass.simpleName) }
                            }
                            rt.scope.launch { syncRemoteQueue(host, rt, thread) }
                        }
                    }
                }
            }
            // Critical protocol events bypass visual throttling; message order and
            // persistence are already applied to authoritative state above.
            when (event) {
                is RpcEvent.Request -> publication.flush()
                is RpcEvent.Notification -> when (event.method) {
                    "item/started", "item/completed", "turn/started", "turn/completed",
                    "thread/status/changed", "thread/queue/changed", "serverRequest/resolved", "error" -> publication.flush()
                }
                else -> Unit
            }
            if (received != null) timing("event_apply", applyStarted)
        }
        } catch (e: Exception) {
            failure = e
            if (e is CancellationException) throw e
        } finally {
            if (runtimes[host] === rt) {
                val reason = failure ?: rt.rpc.disconnectReason
                record("disconnected", "epoch=${rt.rpc.epoch} reason=${connectionDiagnostic(reason)} foreground=${foreground}")
                retireRuntime(host, rt)
                update(host) { it.copy(connection = recoveryStatus(), error = when (reason) {
                    is EventBacklog -> tr(R.string.ui_output_processing_is_behind_restoring_the_session)
                    is ProxyClosed -> if (reason.heartbeat) tr(R.string.ui_connection_heartbeat_timed_out_reconnecting) else tr(R.string.ui_the_remote_proxy_closed_reconnecting)
                    else -> tr(R.string.ui_connection_interrupted_restoring_the_original_session)
                }) }
                scheduleReconnect(host)
            }
        }
    }

    private fun record(event: String, detail: String) {
        if (diagnostic.size >= 200) diagnostic.removeFirst()
        diagnostic.addLast("${System.currentTimeMillis()} ${event} ${detail}")
    }
    private fun errorText(e: Throwable): String = when (e) {
        is UncertainDelivery -> tr(R.string.ui_uncertain_delivery)
        is ThreadUnavailable -> tr(R.string.ui_thread_unavailable_detail)
        is FileConflict -> tr(R.string.ui_the_file_changed_after_you_opened_it)
        is HostKeyRejected -> tr(R.string.ui_host_key_rejected_error)
        is DaemonNotRunning -> tr(R.string.ui_daemon_not_running_error)
        is SharedSocketUnavailable -> tr(R.string.ui_shared_socket_unavailable)
        is SharedSocketInUse -> tr(R.string.ui_shared_socket_in_use)
        is SharedSocketAccessDenied -> tr(R.string.ui_shared_socket_access_denied)
        is SharedSocketNotReady -> tr(R.string.ui_shared_socket_not_ready)
        is RemoteCommandFailed -> tr(R.string.ui_remote_command_failed_error)
        is RemoteCommandTimeout -> tr(R.string.ui_remote_command_timeout_error)
        is EventBacklog -> tr(R.string.ui_output_processing_is_behind_restoring_the_session)
        is ProxyClosed -> if (e.heartbeat) tr(R.string.ui_connection_heartbeat_timed_out_reconnecting) else tr(R.string.ui_the_remote_proxy_closed_reconnecting)
        is ClientArgumentException -> clientErrorText(e.code)
        is ClientStateException -> clientErrorText(e.code)
        is RpcException -> if (e.isThreadWriterConflict()) tr(R.string.ui_thread_active_writer) else e.message.orEmpty()
        is UnsupportedServer -> e.message.orEmpty()
        else -> when {
            isOversizedCache(e) -> tr(R.string.ui_local_session_cache_was_too_large_and)
            e.javaClass.simpleName.contains("UserAuth") -> tr(R.string.ui_ssh_authentication_failed_check_the_username_key)
            e.javaClass.simpleName.contains("Transport") -> tr(R.string.ui_ssh_connection_failed_check_the_host_fingerprint)
            else -> e.message?.take(240) ?: tr(R.string.ui_operation_failed_check_the_connection_and_try)
        }
    }

    private fun clientErrorText(code: ClientErrorCode): String = tr(when (code) {
        ClientErrorCode.INVALID_SSH_ENDPOINT -> R.string.ui_enter_a_host_username_and_valid_port
        ClientErrorCode.MISSING_PRIVATE_KEY -> R.string.ui_import_private_key
        ClientErrorCode.PROXY_CONNECT_FAILED -> R.string.ui_proxy_connect_failed_error
        ClientErrorCode.CONNECTION_CLOSED -> R.string.ui_you_can_continue_after_reconnecting_your_draft
        ClientErrorCode.REQUEST_EXPIRED -> R.string.ui_request_expired_error
        ClientErrorCode.UNSUPPORTED_APPROVAL, ClientErrorCode.UNSUPPORTED_QUESTION -> R.string.ui_unsupported_request_error
        ClientErrorCode.APPROVAL_ALREADY_SUBMITTED, ClientErrorCode.ANSWER_ALREADY_SUBMITTED -> R.string.ui_submitted_waiting_for_server_confirmation
        ClientErrorCode.INCOMPLETE_ANSWERS -> R.string.ui_answer_every_question_error
        ClientErrorCode.INVALID_OPTION_ANSWER -> R.string.ui_select_provided_option_error
        ClientErrorCode.THREAD_ID_MISMATCH -> R.string.ui_thread_id_mismatch_error
        ClientErrorCode.INVALID_REMOTE_DIRECTORY -> R.string.ui_enter_an_absolute_remote_directory
        ClientErrorCode.PATH_OCCUPIED_BY_FILE -> R.string.ui_path_occupied_by_file_error
        ClientErrorCode.TEXT_TOO_LARGE_TO_EDIT -> R.string.ui_text_too_large_to_edit_error
        ClientErrorCode.NOT_EDITABLE_TEXT -> R.string.ui_not_editable_text_error
        ClientErrorCode.UNSUPPORTED_TEXT_ENCODING -> R.string.ui_unsupported_text_encoding_error
        ClientErrorCode.TEXT_EXCEEDS_SAVE_LIMIT -> R.string.ui_text_exceeds_save_limit_error
        ClientErrorCode.PREVIEW_TOO_LARGE -> R.string.ui_preview_too_large_error
        ClientErrorCode.REPEATED_MODEL_CURSOR -> R.string.ui_operation_failed_check_the_connection_and_try
        ClientErrorCode.OUTPUT_LIMIT_EXCEEDED -> R.string.ui_output_limit_exceeded_error
    })

    /** File and terminal actions use SSH independently from the Codex proxy. */
    private suspend fun waitForFileRuntime(host: String): FileRuntime? {
        fileRuntimes[host]?.let { return it }
        runtimes[host]?.let { runtime -> return FileRuntime(runtime.ssh, runtime.files) }
        if (!foreground || host in replacingHosts) return null
        desiredConnections += host
        connect(host)
        withTimeoutOrNull(45_000) {
            while (currentCoroutineContext().isActive) {
                fileRuntimes[host]?.let { return@withTimeoutOrNull it }
                if (host in retryBlocked && connections[host]?.isActive != true) break
                delay(200)
            }
            null
        }?.let { return it }
        return fileRuntimes[host]
    }

    private fun perform(host: String? = state.value.activeHost, block: suspend (String, Runtime) -> Unit) = viewModelScope.launch {
        if (host == null) return@launch
        val rt = runtimes[host] ?: run { message(tr(R.string.ui_you_can_continue_after_reconnecting_your_draft)); return@launch }
        if (ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected) return@launch
        try { block(host, rt) } catch (e: Exception) {
            if (runtimes[host] === rt && generateSequence<Throwable>(e) { it.cause }.take(8).any { it is TimeoutCancellationException }) {
                record("request_failed", "timeout"); checkConnection(host)
            }
            if (e !is CancellationException && runtimes[host] === rt) message(errorText(e))
        }
    }

    private fun performFile(host: String? = state.value.activeHost, block: suspend (String, FileRuntime) -> Unit) = viewModelScope.launch {
        if (host == null) return@launch
        val rt = waitForFileRuntime(host)
        if (rt == null) {
            update(host) { it.copy(loadingFiles = false) }
            message(tr(R.string.ui_remote_files_are_temporarily_unavailable_please_try))
            return@launch
        }
        try { block(host, rt) } catch (e: Exception) {
            if (e !is CancellationException) message(errorText(e))
        }
    }

    fun refreshThreads(host: String? = state.value.activeHost, more: Boolean = false, background: Boolean = false) = perform(host) { id, rt ->
        refreshThreadsNow(id, rt, more, background)
    }
    private suspend fun refreshThreadsNow(id: String, rt: Runtime, more: Boolean = false, background: Boolean = false, observe: Boolean = true) {
        if (!background) update(id) { it.copy(loadingThreads = true) }
        try {
            val ws = ui(id)
            val page = rt.api.threads(if (more) ws.nextThreads else null, ws.archived)
            if (runtimes[id] !== rt || ui(id).archived != ws.archived ||
                ui(id).threadListRevision != ws.threadListRevision) return
            // Empty threads are not listed by the daemon until the first message.
            // Preserve them locally, including across explicit refresh and filters.
            val pending = ui(id).threads.filter { it.awaitingFirstMessage }
            val threads = (page.items + pending + if (background || more) ui(id).threads else emptyList()).distinctBy { it.id }
            update(id) { it.copy(threads = threads, nextThreads = if (background && ws.threads.isNotEmpty()) it.nextThreads else page.nextCursor) }
            rememberProjects(id, page.items)
            if (!background && !more && !ws.archived) {
                dao.deleteThreads(id)
                rt.persistedThreads.clear()
            }
            dao.putThreads((page.items + pending).distinctBy { it.id }.map { ThreadRow(id, it.id, wireJson.encodeToString(it)) })
            if (observe) observeResults(id, rt, if (background) (page.items + ws.threads.filter { ws.results[it.id]?.status == "inProgress" }).distinctBy { it.id } else page.items)
        } finally { if (!background && runtimes[id] === rt) update(id) { it.copy(loadingThreads = false) } }
    }

    fun refreshAccountRateLimits(host: String) {
        val rt = runtimes[host] ?: return
        if (ui(host).connection != ConnectionStatus.ONLINE || rt.rateLimitsRead?.isActive == true) return
        update(host) { it.copy(loadingAccountRateLimits = true) }
        rt.rateLimitsRead = rt.scope.launch {
            var fetched = false
            val limits = try {
                rt.api.accountRateLimits().also { fetched = true }
            } catch (e: TimeoutCancellationException) {
                record("rate_limits_sync_failed", "timeout")
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                record("rate_limits_sync_failed", e.javaClass.simpleName)
                null
            }
            if (runtimes[host] === rt) {
                update(host) { current ->
                    current.copy(
                        accountRateLimits = if (fetched) limits else current.accountRateLimits,
                        loadingAccountRateLimits = false,
                    )
                }
            }
        }
    }

    private fun startAncillarySync(host: String, rt: Runtime, reportDaemonVersion: Boolean) {
        rt.ancillary = viewModelScope.launch {
            supervisorScope {
                suspend fun optional(name: String, work: suspend () -> Unit) {
                    try { work() }
                    catch (e: TimeoutCancellationException) { record(name, "timeout") }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { record(name, e.javaClass.simpleName) }
                }
                if (ui(host).archived) launch {
                    optional("filtered_list_sync_failed") { refreshThreadsNow(host, rt, background = true, observe = false) }
                }
                if (reportDaemonVersion) launch { optional("daemon_version_unavailable") {
                    val daemon = wireJson.parseToJsonElement(rt.ssh.version()).jsonObject
                    val version = daemon.string("appServerVersion")
                    if (runtimes[host] === rt) record("daemon_version",
                        "running=${daemon.string("status") == "running"} version=${CodexCompatibility.versionText(version)} supported=${CodexCompatibility.isSupported(version)}")
                } }
                launch { optional("account_sync_failed") {
                    val response = rt.api.account()
                    val account = response.obj("account")
                    val label = account.string("email") ?: account.string("type")?.let(::accountTypeLabel)
                        ?: if (response["requiresOpenaiAuth"]?.jsonPrimitive?.booleanOrNull == false) tr(R.string.ui_custom_model_provider)
                        else tr(R.string.ui_run_codex_login_on_the_server_first)
                    val planType = (account["planType"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?.trim()?.takeUnless { it.isEmpty() || it == "unknown" }
                    if (runtimes[host] === rt) update(host) { it.copy(account = label, accountPlanType = planType) }
                } }
                launch { optional("modes_sync_failed") {
                    val modes = rt.api.collaborationModes()
                    if (runtimes[host] === rt) update(host) { it.copy(collaborationModes = modes) }
                } }
                launch { optional("models_sync_failed") {
                    val models = rt.api.models()
                    if (runtimes[host] === rt) update(host) { it.copy(models = models.map { model -> model.id to model.name }, modelOptions = models) }
                } }
            }
        }
    }

    private fun urgentThreads(host: String): Set<String> {
        val ws = ui(host)
        return listOfNotNull(ws.selectedThread).toSet() + ws.results.filterValues { it.status == "inProgress" }.keys +
            ws.threads.filter { it.status == "active" }.map { it.id }
    }

    private fun pollTargets(host: String, rt: Runtime): List<SessionPollSchedule.Target> {
        val ws = ui(host)
        val ids = rt.loadedThreads + urgentThreads(host) + ws.unresolvedSnapshots() + rt.polls.pendingIds() + rt.readingResults
        rt.polls.retain(ids)
        val visible = state.value.chatVisible(host, foreground)
        return ids.map { id ->
            val observing = ws.observing(id)
            SessionPollSchedule.Target(id, ws.selectedThread == id && (!observing || visible),
                ws.results[id]?.status == "inProgress" || summary(host, id)?.status == "active",
                rt.sessions.isSubscribed(id), observing)
        }
    }

    private fun monitorResults(host: String, rt: Runtime) {
        if (!connectionActive || runtimes[host] !== rt || ui(host).connection != ConnectionStatus.ONLINE) return
        // Startup / successful foreground health check requests one reconciliation.
        urgentThreads(host).forEach { rt.polls.hint(it, SystemClock.elapsedRealtime(), immediate = true) }
        rt.overviewAt = 0; rt.loadedAt = 0
        rt.syncWake.trySend(Unit)
        val previousMonitor = resultMonitors[host]
        if (previousMonitor?.isActive == true) return
        resultMonitors[host] = viewModelScope.launch {
            // Reusing the same connection after a quick background/foreground
            // transition must wait for canceled workers to release their slots.
            previousMonitor?.join()
            coroutineScope {
                while (isActive && connectionActive && runtimes[host] === rt) {
                    val now = SystemClock.elapsedRealtime()
                    if (ui(host).connection == ConnectionStatus.ONLINE) {
                        if (!rt.overviewReading && now >= rt.overviewAt) {
                            rt.overviewReading = true
                            rt.overviewAt = Long.MAX_VALUE
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try { discoverRecentResults(host, rt) }
                                catch (e: TimeoutCancellationException) { record("overview_sync_failed", "timeout") }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { record("overview_sync_failed", e.javaClass.simpleName) }
                                finally {
                                    rt.overviewReading = false
                                    rt.overviewAt = minOf(rt.overviewAt, SystemClock.elapsedRealtime() + if (foreground) 15_000 else 30_000)
                                    rt.syncWake.trySend(Unit)
                                }
                            }
                        }
                        if (!rt.loadedReading && now >= rt.loadedAt) {
                            rt.loadedReading = true
                            rt.loadedAt = Long.MAX_VALUE
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try {
                                    val loaded = withTimeout(8_000) { rt.api.loadedThreads().toSet() }
                                    (loaded - rt.loadedThreads).forEach { rt.polls.hint(it, SystemClock.elapsedRealtime(), immediate = true) }
                                    rt.loadedThreads = loaded
                                }
                                catch (e: TimeoutCancellationException) { record("loaded_sync_failed", "timeout") }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { record("loaded_sync_failed", e.javaClass.simpleName) }
                                finally {
                                    rt.loadedReading = false
                                    rt.loadedAt = minOf(rt.loadedAt, SystemClock.elapsedRealtime() + if (foreground) 15_000 else 30_000)
                                    rt.syncWake.trySend(Unit)
                                }
                            }
                        }
                        val candidates = pollTargets(host, rt)
                        val reads = rt.polls.reserve(candidates, rt.readingResults, now, foreground)
                        reads.forEach { target ->
                            rt.readingResults += target.id
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                try { observeThreadResult(host, rt, target.id) }
                                finally { rt.readingResults.remove(target.id); rt.syncWake.trySend(Unit) }
                            }
                        }
                    }
                    val at = SystemClock.elapsedRealtime()
                    val pollDelay = rt.polls.delay(pollTargets(host, rt).filterNot { it.id in rt.readingResults }, at, foreground)
                    val discoveryDelay = minOf(if (rt.overviewReading) Long.MAX_VALUE else rt.overviewAt,
                        if (rt.loadedReading) Long.MAX_VALUE else rt.loadedAt) - at
                    // Under backlog, pace batches instead of spinning on due work.
                    val wait = minOf(pollDelay, discoveryDelay, 60_000L).coerceAtLeast(250L)
                    withTimeoutOrNull(wait) { rt.syncWake.receive() }
                }
            }
        }
    }

    private suspend fun discoverRecentResults(host: String, rt: Runtime) {
        val revision = ui(host).threadListRevision
        val version = rt.overviewVersion
        // Explicitly query non-archived sessions, regardless of the displayed page.
        val page = withTimeout(8_000) { rt.api.threads(archived = false) }
        if (runtimes[host] !== rt || ui(host).threadListRevision != revision || rt.overviewVersion != version) return
        page.items.forEach { rt.observedThreads[it.id] = it }
        update(host) { ws ->
            if (ws.archived) ws
            else ws.copy(threads = (page.items + ws.threads).distinctBy { it.id },
                nextThreads = if (ws.threads.isEmpty()) page.nextCursor else ws.nextThreads)
        }
        rememberProjects(host, page.items)
        // Never delete the paged cache or overwrite the archive list from a monitor.
        val changedRows = page.items.filter { rt.persistedThreads[it.id] != it }
        if (changedRows.isNotEmpty()) {
            val rows = withContext(Dispatchers.Default) { changedRows.map { ThreadRow(host, it.id, wireJson.encodeToString(it)) } }
            dao.putThreads(rows)
            if (runtimes[host] === rt) changedRows.forEach { rt.persistedThreads[it.id] = it }
        }
        observeResults(host, rt, page.items)
        ui(host).selectedThread?.let { refreshGoal(host, it, rt) }
    }

    private suspend fun observeResults(host: String, rt: Runtime, summaries: List<ThreadSummary>) {
        val changed = summaries.filter { summary ->
            rt.observedThreads[summary.id] = summary
            val before = ui(host).results[summary.id]
            !summary.awaitingFirstMessage && (before == null || before.updatedAt != summary.updatedAt ||
                (summary.status == "active" && before.status != "inProgress"))
        }
        changed.forEach { rt.polls.hint(it.id, SystemClock.elapsedRealtime()) }
        if (changed.isNotEmpty()) rt.syncWake.trySend(Unit)
    }

    private suspend fun observeThreadResult(host: String, rt: Runtime, id: String) {
        val ws = ui(host)
        val permits = when {
            ws.selectedThread == id && (!ws.observing(id) || state.value.chatVisible(host, foreground)) -> rt.currentReads
            ws.results[id]?.status == "inProgress" || summary(host, id)?.status == "active" -> rt.activeReads
            else -> rt.idleReads
        }
        val queued = SystemClock.elapsedRealtime()
        permits.withPermit {
            if (runtimes[host] !== rt || !connectionActive) return@withPermit
            timing(if (permits === rt.idleReads) "status_queue_idle" else "status_queue_priority", queued)
            rt.polls.attempted(id, SystemClock.elapsedRealtime())
            val before = ui(host).results[id]
            val version = rt.statusVersions[id] ?: 0
            val revision = ui(host).threadListRevision
            var confirmed = false
            var changedStatus = false
            var canceled = false
            try {
                fun scope() = ui(host).resultRead(id, rt.sessions.isSubscribed(id), state.value.chatVisible(host, foreground))
                val read = scope()
                when (read) {
                    ResultRead.DEFER -> { confirmed = true; return@withPermit }
                    ResultRead.SNAPSHOT -> {
                        confirmed = refreshSnapshot(host, id, rt, polling = true)
                        return@withPermit
                    }
                    else -> Unit
                }
                // Loaded threads can include a CLI session outside the first
                // list page, and a brand-new thread with no persisted rollout.
                val summary = rt.observedThreads[id] ?: summary(host, id) ?: withTimeout(8_000) {
                    threadSummary(rt.api.read(id).obj("thread"))
                }
                val turn = withTimeout(8_000) { rt.api.latestTurnStatus(id) } ?: return@withPermit
                val turnId = turn.string("id")?.takeIf { it.isNotBlank() } ?: return@withPermit
                val rawStatus = turn.string("status") ?: return@withPermit
                if (rawStatus !in setOf("inProgress", "completed", "failed", "interrupted")) return@withPermit
                val status = if (read == ResultRead.STATUS_ONLY) snapshotStatus(rawStatus) else rawStatus
                if (scope() != read) { confirmed = true; return@withPermit }
                if (runtimes[host] !== rt || ui(host).results[id] != before ||
                    (rt.statusVersions[id] ?: 0) != version || ui(host).threadListRevision != revision) return@withPermit
                confirmed = true
                val observed = summary.copy(status = if (status == "inProgress") "active" else "idle", awaitingFirstMessage = false)
                rt.observedThreads[id] = observed
                val receipt = observeResult(before, turnId, status, summary.updatedAt)
                val changed = before?.turnId != turnId || before?.status != status
                changedStatus = changed
                if (changed) { rt.overviewVersion++; rt.sessions.dirty(id) }
                update(host) { ws ->
                    val row = ws.threads.firstOrNull { it.id == id }
                    val rowChanged = row != null && (row.status != observed.status || row.awaitingFirstMessage)
                    if (receipt == before && !changed && !rowChanged) return@update ws
                    // Only update existing rows here. A metadata read does not
                    // establish whether an unknown thread belongs in archive view.
                    val conversation = ws.conversations[id]
                    ws.copy(results = ws.results + (id to receipt),
                        threads = ws.threads.map { if (it.id == id) it.copy(status = observed.status, awaitingFirstMessage = false) else it },
                        conversations = if (conversation != null && changed) ws.conversations + (id to conversation.copy(
                            activeTurn = if (status == "inProgress") turnId else null, status = status, stateRevision = conversation.stateRevision + 1)) else ws.conversations)
                }
                if (receipt != before) persistResults(host, id)
                if (read == ResultRead.STATUS_ONLY) return@withPermit
                // Full message history is fetched only for the selected session,
                // including when polling repairs a missed completion notification.
                if (ui(host).selectedThread == id && !ui(host).loadingHistory && !rt.sessions.isCurrent(id))
                    resumeThread(host, id, rt)
                if (status == "completed" && changed) drainQueued(host, rt, id, turnId)
                if (status == "failed" || status == "interrupted") rt.localQueue.pause(id)
            } catch (e: TimeoutCancellationException) { record("result_sync_failed", "timeout") }
            catch (e: CancellationException) { canceled = true; throw e }
            catch (e: RpcException) {
                if (e.isThreadWriterConflict() && runtimes[host] === rt && !ui(host).observing(id)) threadProblem(host, id, e)
                else record("result_sync_failed", e.javaClass.simpleName)
            }
            catch (e: Exception) { record("result_sync_failed", e.javaClass.simpleName) }
            finally {
                // A newer push already supplied the result; do not replace its
                // fresh deadline with failure backoff from an obsolete read.
                if (!canceled && (rt.statusVersions[id] ?: 0) == version) {
                    if (confirmed) rt.polls.confirmed(id, changedStatus) else rt.polls.retry(id, SystemClock.elapsedRealtime())
                }
            }
        }
    }

    private fun persistResults(host: String, thread: String) {
        val pair = host to thread
        dirtyResults += pair
        val key = "results:${host}:${thread}"
        persistLater(key, 200) { flushResult(host, thread) }
    }

    private suspend fun flushResult(host: String, thread: String) {
        dirtyResults.remove(host to thread)
        val receipt = ui(host).results[thread]
        if (receipt != null) resultStore.save(host, thread, receipt)
    }

    fun markResultRead(thread: String) {
        val host = state.value.activeHost ?: return
        if (!foreground || ui(host).selectedThread != thread || state.value.tab != WorkspaceTab.SESSIONS) return
        val receipt = ui(host).results[thread] ?: return
        if (!receipt.unread || ui(host).conversations[thread]?.items?.any { it.turnId == receipt.completedTurnId } != true) return
        update(host) { ws -> ws.copy(results = ws.results + (thread to receipt.copy(seenTurnId = receipt.completedTurnId))) }
        persistResults(host, thread)
    }

    fun showArchived(value: Boolean) {
        state.value.activeHost?.let { id ->
            update(id) { it.copy(archived = value) }
            refreshThreads(id)
        }
    }
    fun createThread(cwd: String) = viewModelScope.launch {
        val host = state.value.activeHost ?: return@launch
        val root = projectPath(cwd.trim())
        if (!root.startsWith('/') || '\n' in root || '\u0000' in root) {
            message(tr(R.string.ui_choose_a_valid_remote_project_directory_first))
            return@launch
        }
        val rt = runtimes[host]
        if (rt == null || ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected) {
            message(tr(R.string.ui_the_server_is_not_connected_reconnect_before))
            return@launch
        }
        if (!creatingThreads.add(host)) return@launch
        val originProject = ui(host).selectedProject
        val originThread = ui(host).selectedThread
        val originTab = state.value.tab
        update(host) { it.copy(creatingThreadCwd = root) }
        try {
            val summary = rt.api.create(root).copy(awaitingFirstMessage = true)
            if (runtimes[host] !== rt) {
                message(tr(R.string.ui_session_created_open_it_from_the_project))
                return@launch
            }
            rt.sessions.created(summary.id)
            val createdRoot = projectPath(summary.cwd.ifBlank { root })
            rememberProjects(host, listOf(summary), listOf(createdRoot))
            update(host) { ws -> ws.copy(
                threads = listOf(summary) + ws.threads.filterNot { it.id == summary.id },
                conversations = if (summary.id in ws.conversations) ws.conversations
                    else ws.conversations + (summary.id to Conversation(summary.id)),
            ) }
            // thread/start already attaches this client. A fresh thread may not have
            // persisted history yet; do not immediately resume it or read its turns.
            if (state.value.activeHost == host && state.value.tab == originTab &&
                ui(host).selectedProject == originProject && ui(host).selectedThread == originThread) {
                switchProject(host, createdRoot)
                update(host) { it.copy(selectedThread = summary.id, selectedSummary = summary,
                    archived = false, loadingHistory = false) }
                mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
                launchStorage { app.settings.location(host, createdRoot, summary.id) }
            }
            launchStorage { dao.putThreads(listOf(ThreadRow(host, summary.id, wireJson.encodeToString(summary)))) }
        } catch (e: UncertainDelivery) {
            message(tr(R.string.ui_session_creation_is_unconfirmed_reconnect_and_check))
            if (runtimes[host] === rt) checkConnection(host)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message(tr(R.string.ui_could_not_create_session , errorText(e)))
        } finally {
            creatingThreads.remove(host)
            update(host) { it.copy(creatingThreadCwd = null) }
        }
    }
    fun openThread(thread: String) {
        val host = state.value.activeHost ?: return
        mutable.update { it.copy(tab = WorkspaceTab.SESSIONS) }
        openThread(host, thread)
    }
    private fun openThread(host: String, thread: String, force: Boolean = false,
        retryWriterConflict: Boolean = false) = viewModelScope.launch {
        val opened = SystemClock.elapsedRealtime()
        val rt = runtimes[host]
        if (force) rt?.sessions?.dirty(thread)
        val summary = ui(host).threads.firstOrNull { it.id == thread } ?: ui(host).selectedSummary?.takeIf { it.id == thread }
        val root = summary?.cwd?.let(::projectPath) ?: ui(host).selectedProject
        if (root != ui(host).selectedProject) switchProject(host, root)
        update(host) { it.copy(selectedThread = thread, loadingHistory = runtimes[host]?.sessions?.isCurrent(thread) != true, selectedSummary = summary) }
        try {
            launchStorage { app.settings.location(host, root, thread) }
            loadCached(host, thread)
            timing("open_cache", opened)
            if (runtimes[host] !== rt || ui(host).selectedThread != thread) return@launch
            if (rt != null && rt.rpc.isConnected && ui(host).connection in setOf(ConnectionStatus.ONLINE, ConnectionStatus.ERROR)) {
                resumeThread(host, thread, rt, retryWriterConflict)
                if (runtimes[host] !== rt) return@launch
                if (ui(host).connection == ConnectionStatus.ERROR && ui(host).selectedThread == thread) {
                    retryBlocked.remove(host)
                    update(host) { it.copy(connection = ConnectionStatus.ONLINE, error = null) }
                    monitorResults(host, rt)
                }
                val selected = ui(host).selectedSummary?.takeIf { it.id == thread && it.cwd.isNotBlank() }
                if (selected != null && ui(host).selectedThread == thread) {
                    val cwd = selected.cwd
                    update(host) { it.copy(selectedProject = projectPath(cwd), filePath = it.filePath.ifBlank { cwd }) }
                    launchStorage { app.settings.lastProject(host, projectPath(cwd)) }
                }
            }
        } catch (e: Exception) {
            if (runtimes[host] === rt && (e !is CancellationException || e is TimeoutCancellationException))
                threadProblem(host, thread, e)
        } finally {
            timing("open_ready", opened)
            if (runtimes[host] === rt) update(host) { if (it.selectedThread == thread) it.copy(loadingHistory = false) else it }
        }
    }
    fun backToThreads() { state.value.activeHost?.let { id -> update(id) { it.copy(selectedThread = null, selectedSummary = null) }; launchStorage { app.settings.lastThread(id, null) } } }

    private fun attentionThreads(ws: HostWorkspace) = ws.attentionSyncingThreads +
        ws.approvals.map { it.request.threadId } + ws.pendingQuestions.map { it.request.threadId }

    private suspend fun restorePendingAttention(host: String, rt: Runtime) {
        // Requests may belong to conversations other than the one currently selected.
        for (thread in ui(host).attentionSyncingThreads) {
            if (runtimes[host] !== rt) return
            if (!ui(host).observing(thread)) resumeThread(host, thread, rt)
        }
    }

    private suspend fun attentionRestored(host: String, thread: String, rt: Runtime) {
        if (thread !in ui(host).attentionSyncingThreads) return
        rt.rpc.awaitEventsApplied()
        if (runtimes[host] === rt) update(host) { it.copy(attentionSyncingThreads = it.attentionSyncingThreads - thread) }
    }

    private suspend fun restoreSelectedThread(host: String, rt: Runtime) {
        do {
            val thread = ui(host).selectedThread ?: return
            update(host) { it.copy(loadingHistory = !rt.sessions.isCurrent(thread)) }
            try { resumeThread(host, thread, rt) }
            finally {
                if (runtimes[host] === rt) update(host) {
                    if (it.selectedThread == thread) it.copy(loadingHistory = false) else it
                }
            }
            if (runtimes[host] !== rt) return
        } while (ui(host).selectedThread != thread)
    }

    private fun summary(host: String, thread: String): ThreadSummary? =
        ui(host).threads.firstOrNull { it.id == thread } ?: ui(host).selectedSummary?.takeIf { it.id == thread }

    private fun rememberSummary(host: String, summary: ThreadSummary) {
        update(host) { ws ->
            val syncedPermissions = if (summary.approvalPolicy != null || summary.sandboxPolicy != null) {
                val existing = ws.permissions[summary.id] ?: PermissionSettings()
                ws.permissions + (summary.id to PermissionSettings(
                    approval = summary.approvalPolicy ?: existing.approval,
                    sandbox = summary.sandboxPolicy ?: existing.sandbox,
                ))
            } else ws.permissions
            ws.copy(
                threads = ws.threads.filterNot { it.id == summary.id } + summary,
                selectedSummary = if (ws.selectedThread == summary.id) summary else ws.selectedSummary,
                permissions = syncedPermissions,
            )
        }
        rememberProjects(host, listOf(summary))
        launchStorage { dao.putThreads(listOf(ThreadRow(host, summary.id, wireJson.encodeToString(summary)))) }
    }

    private fun threadProblem(host: String, thread: String, error: Throwable) {
        val unavailable = error is ThreadUnavailable
        val rpc = generateSequence(error) { it.cause }.take(8).filterIsInstance<RpcException>().firstOrNull()
        val writerConflict = rpc?.isThreadWriterConflict() == true
        if (!writerConflict && ui(host).observing(thread)) {
            // A failed manual retry is not evidence that the writer was released.
            message(if (unavailable) errorText(error) else tr(R.string.observer_retry_failed))
            record("writer_retry_failed", error.javaClass.simpleName)
            return
        }
        val detail = when {
            writerConflict -> tr(R.string.observer_detail)
            unavailable -> errorText(error)
            else -> tr(R.string.ui_could_not_restore_this_session, errorText(error))
        }
        if (writerConflict) runtimes[host]?.let { rt ->
            rt.sessions.closed(thread)
            rt.localQueue.pause(thread)
            rt.statusVersions[thread] = (rt.statusVersions[thread] ?: 0) + 1
            rt.polls.hint(thread, SystemClock.elapsedRealtime(), immediate = true)
        }
        update(host) { ws ->
            val next = ws.copy(threadProblems = ws.threadProblems + (thread to ThreadProblem(detail, unavailable, writerConflict)))
            if (!writerConflict) next else next.copy(
                stoppingTurns = ws.stoppingTurns - thread,
                goalEditorThread = ws.goalEditorThread?.takeUnless { it == thread },
                permissionEditorThread = ws.permissionEditorThread?.takeUnless { it == thread },
                modePickerThread = ws.modePickerThread?.takeUnless { it == thread },
            )
        }
        if (writerConflict) runtimes[host]?.syncWake?.trySend(Unit)
        val kind = when {
            writerConflict -> "active_writer"
            unavailable -> "unavailable"
            else -> "request"
        }
        record("thread_restore_failed", "kind=$kind method=${rpc?.method ?: "unknown"} code=${rpc?.code ?: 0}")
    }

    private suspend fun resumeThread(host: String, thread: String, rt: Runtime, retryWriterConflict: Boolean = false) {
        try {
            if (ui(host).conversations[thread] == null) rt.sessions.dirty(thread)
            val current = summary(host, thread)
            if (current?.archived != true) {
                rt.sessions.subscribeThread(thread, retryWriterConflict,
                    observing = { ui(host).observing(thread) },
                    onConflict = { error ->
                        if (runtimes[host] === rt) {
                            threadProblem(host, thread, error)
                            if (retryWriterConflict) message(tr(R.string.observer_still_busy))
                        }
                    },
                ) {
                    if (runtimes[host] !== rt) return@subscribeThread false
                    val resumed = rt.api.resumeOrReadEmpty(thread)
                    if (runtimes[host] !== rt) return@subscribeThread false
                    if (resumed.id != thread) throw ClientStateException(ClientErrorCode.THREAD_ID_MISMATCH, "Server returned mismatched thread ID")
                    rememberSummary(host, resumed)
                    !resumed.awaitingFirstMessage
                }
                if (runtimes[host] !== rt) return
                if (ui(host).observing(thread)) {
                    if (!retryWriterConflict || !rt.sessions.isSubscribed(thread)) {
                        if (!rt.sessions.isSubscribed(thread) && ui(host).selectedThread == thread && state.value.chatVisible(host, foreground)) {
                            refreshSnapshot(host, thread, rt)
                        }
                        return
                    }
                    // Only a successful explicit subscription, never a history read, restores access.
                    update(host) { it.copy(threadProblems = it.threadProblems - thread) }
                }
                if (summary(host, thread)?.awaitingFirstMessage == true) {
                    update(host) { it.copy(threadProblems = it.threadProblems - thread) }
                    attentionRestored(host, thread, rt)
                    return
                }
            } else {
                if (ui(host).observing(thread)) {
                    refreshSnapshot(host, thread, rt)
                    return
                }
                rt.sessions.dirty(thread) // Archived threads have no live subscription.
            }
            synchronizeHistory(host, thread, rt)
            if (runtimes[host] !== rt || ui(host).observing(thread)) return
            syncRemoteQueue(host, rt, thread)
            rt.scope.launch { refreshGoal(host, thread, rt) }
            attentionRestored(host, thread, rt)
            if (runtimes[host] === rt && !ui(host).observing(thread)) update(host) { it.copy(threadProblems = it.threadProblems - thread) }
        } catch (e: ThreadUnavailable) {
            attentionRestored(host, thread, rt)
            if (runtimes[host] === rt) threadProblem(host, thread, e)
        } catch (e: RpcException) {
            // A rejected thread lookup does not invalidate the healthy server
            // connection. Keep the failure scoped to this conversation.
            if (runtimes[host] === rt) threadProblem(host, thread, e)
        }
    }

    /** No subscription, queue or goal requests for an occupied thread. Keep the last readable body on errors. */
    private suspend fun refreshSnapshot(host: String, thread: String, rt: Runtime, polling: Boolean = false): Boolean {
        val problem = ui(host).threadProblems[thread]?.takeIf { it.writerConflict } ?: return false
        val failure = try {
            rt.sessions.dirty(thread)
            synchronizeHistory(host, thread, rt, observing = true, polling = polling)
            null
        } catch (e: TimeoutCancellationException) { e }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { e }
        if (runtimes[host] !== rt || rt.sessions.isSubscribed(thread) || ui(host).threadProblems[thread] !== problem) return false
        val detail = tr(if (failure == null) R.string.observer_detail else R.string.observer_sync_failed)
        if (detail != problem.detail) update(host) { it.copy(threadProblems = it.threadProblems + (thread to problem.copy(detail = detail))) }
        if (failure != null) {
            record("snapshot_failed", failure.javaClass.simpleName)
            if (!polling) rt.polls.retry(thread, SystemClock.elapsedRealtime())
        }
        rt.syncWake.trySend(Unit)
        return failure == null
    }

    fun retryThreadWrite() {
        val host = state.value.activeHost ?: return
        val ws = ui(host)
        val thread = ws.selectedThread ?: return
        if (ws.observing(thread) && ws.connection == ConnectionStatus.ONLINE && !ws.loadingHistory &&
            thread !in ws.historySyncingThreads && summary(host, thread)?.archived != true) {
            openThread(host, thread, force = true, retryWriterConflict = true)
        }
    }

    fun removeEmptyRecord(thread: String) = launchStorage {
        val host = state.value.activeHost ?: return@launchStorage
        if (!canRemoveEmptyRecord(ui(host), thread)) return@launchStorage
        val original = summary(host, thread)
        // Read persisted data conservatively. A failed read/parse is not evidence
        // that a record is empty; never delete message or draft rows here.
        val empty = runCatching {
            val rows = dao.conversationSnapshot(host, thread)
            val cached = if (rows.header.isEmpty()) null else withContext(Dispatchers.Default) {
                requireNotNull(decodeStoredConversation(rows))
            }
            val saved = listOfNotNull(cached, dao.conversation(host, thread)?.let { wireJson.decodeFromString<Conversation>(it.json) })
            val draft = dao.draft(host, thread)?.let { wireJson.decodeFromString<Draft>(it.json) } ?: Draft()
            saved.all { it.items.isEmpty() && it.activeTurn == null && it.nextCursor == null } &&
                draft.text.isEmpty() && draft.attachments.isEmpty() && draft.delivery == "draft" && draft.pendingId == null && draft.queued.isEmpty()
        }.getOrElse { error ->
            if (error is CancellationException) throw error
            message(tr(R.string.ui_cannot_verify_that_the_local_record_is))
            return@launchStorage
        }
        if (!empty || !canRemoveEmptyRecord(ui(host), thread)) {
            message(tr(R.string.ui_this_session_still_has_local_content_its))
            return@launchStorage
        }
        dao.deleteThread(host, thread)
        if (!canRemoveEmptyRecord(ui(host), thread)) {
            original?.let { dao.putThreads(listOf(ThreadRow(host, thread, wireJson.encodeToString(it)))) }
            return@launchStorage
        }
        resultStore.delete(host, thread)
        dao.deleteDraft(host, thread)
        dirtyResults.remove(host to thread)
        dirtyDrafts.remove(host to thread)
        val selected = ui(host).selectedThread == thread
        update(host) { ws -> ws.copy(threads = ws.threads.filterNot { it.id == thread },
            selectedThread = if (selected) null else ws.selectedThread,
            selectedSummary = if (selected) null else ws.selectedSummary,
            results = ws.results - thread, drafts = ws.drafts - thread,
            threadProblems = ws.threadProblems - thread, threadListRevision = ws.threadListRevision + 1) }
        app.settings.clearLastThreadIf(host, thread)
        message(tr(R.string.ui_empty_local_record_removed))
    }

    /** Serialize cache hydration with writes and eviction. A failed read must not
     * be treated as an empty baseline that is then allowed to overwrite disk. */
    private suspend fun loadConversationCache(host: String, thread: String) = cacheWrites.withLock {
        if (ui(host).conversations[thread]?.baselineLoaded == true) return@withLock
        val generation = conversationCacheGeneration
        val rows = dao.conversationSnapshot(host, thread)
        val restored = if (rows.header.isNotEmpty()) {
            withContext(Dispatchers.Default) { decodeStoredConversation(rows) }
        } else {
            // Legacy single-row caches use the same conservative pagination migration.
            val legacy = try { dao.conversation(host, thread) }
            catch (e: Exception) {
                if (!isOversizedCache(e)) throw e
                record("cache_read_failed", "cursor_window")
                dao.deleteConversation(host, thread)
                message(tr(R.string.ui_local_session_cache_was_too_large_and))
                null
            }
            legacy?.let { withContext(Dispatchers.Default) { decodeConversationCache(listOf(it.json)) } }
        }
        if (generation != conversationCacheGeneration || host !in state.value.workspaces) return@withLock
        // A successful read establishes what is recoverable locally. Missing or
        // malformed serialized data requires a fresh server page and a new cursor.
        // IO/SQLite failures propagate above; those never establish a baseline.
        if (rows.header.isNotEmpty() && restored == null) record("cache_read_failed", "invalid_serialization")
        if (rows.isIncremental() && restored?.threadId == thread) savedConversations[host to thread] = restored
        val baseline = restored?.takeIf { it.threadId == thread }?.let(Timeline::normalized)
            ?: Conversation(thread, historyTruncated = true)
        update(host) { ws ->
            if (ws.conversations[thread]?.baselineLoaded == true) ws
            else ws.copy(conversations = ws.conversations + (thread to baseline))
        }
    }

    private suspend fun loadCached(host: String, thread: String) {
        loadConversationCache(host, thread)
        if (ui(host).drafts[thread] == null) {
            val draft = dao.draft(host, thread)?.let { runCatching { wireJson.decodeFromString<Draft>(it.json) }.getOrNull() } ?: Draft()
            val restored = draft.restored()
            update(host) { it.copy(drafts = it.drafts + (thread to restored)) }
        }
    }
    private suspend fun synchronizeHistory(host: String, thread: String, rt: Runtime, more: Boolean = false,
        observing: Boolean = false, polling: Boolean = false) {
        if (!observing && summary(host, thread)?.awaitingFirstMessage == true) return
        val subscription = rt.sessions.subscriptionVersion(thread)
        fun currentAccess() = runtimes[host] === rt && rt.sessions.subscriptionVersion(thread) == subscription &&
            ui(host).observing(thread) == observing && (!observing || !rt.sessions.isSubscribed(thread))
        if (!currentAccess()) return
        if (!polling) update(host) { it.copy(historySyncingThreads = it.historySyncingThreads + thread) }
        try {
            rt.sessions.history(thread, more) {
                if (!currentAccess()) return@history false
                val started = SystemClock.elapsedRealtime()
                loadConversationCache(host, thread)
                if (!currentAccess()) return@history false
                val generation = conversationCacheGeneration
                val current = ui(host).conversations[thread] ?: Conversation(thread, baselineLoaded = false)
                val append = more && current.baselineLoaded && !current.historyTruncated
                if (append && current.nextCursor == null) return@history true
                val beforeReceipt = ui(host).results[thread]
                val response = if (observing) rt.api.savedHistory(thread, current, append, polling)
                    else rt.api.history(thread, if (append) current.nextCursor else null)
                rt.rpc.awaitEventsApplied()
                val page = withContext(Dispatchers.Default) { Timeline.history(thread, response) }
                if (!currentAccess() || generation != conversationCacheGeneration) return@history false
                update(host) { ws ->
                    val live = ws.conversations[thread] ?: current
                    val merged = if (append) Timeline.older(live, page) else Timeline.refresh(current, live, page)
                    val latest = response.array("data").firstOrNull() as? JsonObject
                    val status = latest?.string("status").orEmpty()
                    val results = if (!append && ws.results[thread] == beforeReceipt) ws.results + (thread to observeResult(beforeReceipt,
                        latest?.string("id").orEmpty(), if (observing) snapshotStatus(status) else status,
                        ws.threads.firstOrNull { it.id == thread }?.updatedAt ?: 0)) else ws.results
                    ws.copy(conversations = ws.conversations + (thread to merged), results = results)
                }
                if (polling && ui(host).conversations[thread] == current && ui(host).results[thread] == beforeReceipt)
                    return@history true
                if (!append) {
                    rt.polls.pushed(thread, SystemClock.elapsedRealtime())
                    persistResults(host, thread)
                }
                persistConversation(host, thread, immediate = page.activeTurn == null)
                timing(if (append) "history_older" else "history_latest", started)
                true
            }
        } finally {
            if (!polling && runtimes[host] === rt) update(host) { it.copy(historySyncingThreads = it.historySyncingThreads - thread) }
        }
    }
    fun loadOlder() = perform { id, rt ->
        ui(id).selectedThread?.let { synchronizeHistory(id, it, rt, more = true, observing = ui(id).observing(it)) }
    }
    fun refreshConversation() {
        val host = state.value.activeHost ?: return
        ui(host).selectedThread?.let { openThread(host, it, force = true) }
    }

    // Check the live workspace at dispatch, including after draft persistence, queue or file I/O.
    private suspend fun <T> writeThread(host: String, thread: String, rt: Runtime, write: suspend () -> T): T {
        check(runtimes[host] === rt && rt.rpc.isConnected) { tr(R.string.ui_restore_this_session_before_sending_your_draft) }
        check(!ui(host).observing(thread)) { tr(R.string.observer_detail) }
        return try { write() } catch (e: RpcException) {
            if (runtimes[host] === rt && e.isThreadWriterConflict()) threadProblem(host, thread, e)
            throw e
        }
    }

    fun rename(thread: String, name: String) = perform { host, rt ->
        writeThread(host, thread, rt) { rt.api.rename(thread, name) }
        refreshThreads(host)
    }
    fun archive(thread: String, value: Boolean, host: String? = state.value.activeHost, allowUndo: Boolean = false,
        restoreSummary: ThreadSummary? = null) = perform(host) { id, rt ->
        if (thread in ui(id).archivingThreads || ui(id).observing(thread)) return@perform
        val original = summary(id, thread) ?: restoreSummary
        if (value && (original?.status == "active" || ui(id).results[thread]?.status == "inProgress" ||
                ui(id).conversations[thread]?.activeTurn != null || ui(id).approvals.any { it.request.threadId == thread } ||
                ui(id).pendingQuestions.any { it.request.threadId == thread })) {
            message(tr(R.string.ui_this_session_is_running_or_waiting_for))
            return@perform
        }
        update(id) { it.copy(archivingThreads = it.archivingThreads + thread) }
        try {
            writeThread(id, thread, rt) { rt.api.archive(thread, value) }
            rt.sessions.closed(thread)
            // Only remove after acknowledgement; invalidate older list snapshots.
            update(id) { ws -> ws.copy(threads = ws.threads.filterNot { it.id == thread } +
                if (ws.archived == value) listOfNotNull(original?.copy(archived = value)) else emptyList(),
                threadListRevision = ws.threadListRevision + 1,
                selectedThread = if (ws.selectedThread == thread) null else ws.selectedThread,
                selectedSummary = if (ws.selectedThread == thread) null else ws.selectedSummary) }
            if (value && allowUndo && original != null) mutable.update {
                it.copy(archiveUndo = ArchiveUndo(id, original))
            }
            original?.let { saved -> launchStorage {
                dao.putThreads(listOf(ThreadRow(id, thread, wireJson.encodeToString(saved.copy(archived = value)))))
            } }
            launchStorage { app.settings.clearLastThreadIf(id, thread) }
            refreshThreads(id, background = true)
        } finally {
            update(id) { it.copy(archivingThreads = it.archivingThreads - thread) }
        }
    }
    fun dismissArchiveUndo(token: String) {
        mutable.update { if (it.archiveUndo?.token == token) it.copy(archiveUndo = null) else it }
    }
    fun undoArchive(undo: ArchiveUndo) {
        dismissArchiveUndo(undo.token)
        if (ui(undo.host).connection != ConnectionStatus.ONLINE) {
            message(tr(R.string.ui_the_original_server_is_disconnected_reconnect_and))
            return
        }
        archive(undo.thread, false, host = undo.host, restoreSummary = undo.summary)
    }
    private suspend fun refreshGoal(host: String, thread: String, rt: Runtime) {
        if (runtimes[host] !== rt || ui(host).observing(thread) || ui(host).goalSupported == false || thread in ui(host).goalBusy) return
        val version = rt.goalVersion
        try {
            val goal = withTimeout(8_000) { rt.api.goal(thread) }
            if (runtimes[host] === rt && !ui(host).observing(thread) && rt.goalVersion == version) update(host) {
                it.copy(goalSupported = true, goals = if (goal == null) it.goals - thread else it.goals + (thread to goal))
            }
        } catch (e: RpcException) {
            if (runtimes[host] === rt && e.isThreadWriterConflict()) threadProblem(host, thread, e)
            else if (runtimes[host] === rt && e.code == -32601) update(host) { it.copy(goalSupported = false) }
        } catch (e: TimeoutCancellationException) { record("goal_sync_failed", "timeout") }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { record("goal_sync_failed", e.javaClass.simpleName) }
    }
    fun executePlan() = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        if (ui(host).observing(thread)) return@perform
        val draft = ui(host).drafts[thread] ?: return@perform
        if (draft.mode != "plan" || draft.edit != null || draft.delivery != "draft" ||
            draft.text.isNotBlank() || draft.attachments.isNotEmpty() || ui(host).conversations[thread]?.activeTurn != null) return@perform
        val conversation = ui(host).conversations[thread] ?: return@perform
        val latestTurn = conversation.items.lastOrNull()?.turnId
        if (ui(host).results[thread]?.status != "completed" || conversation.items.none {
            it.turnId == latestTurn && it.kind == "plan" && it.complete
        }) return@perform
        if ("default" !in ui(host).collaborationModes) { message(tr(R.string.ui_mode_unavailable)); return@perform }
        updateDraft(host, thread) { it.copy(mode = "default", text = tr(R.string.ui_plan_execute_prompt)) }
        sendInput(host, rt, edited = false)
    }
    fun showModePicker(show: Boolean = true) {
        val host = state.value.activeHost ?: return
        update(host) { it.copy(modePickerThread = if (show) it.selectedThread else null) }
    }
    fun selectMode(mode: String) {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        if (mode !in ui(host).collaborationModes) { message(tr(R.string.ui_mode_unavailable)); return }
        updateMessageInput(host, thread, ui(host).drafts[thread]?.edit?.id) { it.copy(mode = mode) }
    }
    fun showGoalEditor(show: Boolean = true) {
        val host = state.value.activeHost ?: return
        update(host) { it.copy(goalEditorThread = if (show) it.selectedThread else null) }
        if (show) {
            val thread = ui(host).selectedThread ?: return
            val rt = runtimes[host] ?: return
            viewModelScope.launch { refreshGoal(host, thread, rt) }
        }
    }
    fun changeGoal(thread: String, objective: String? = null, status: String? = null, clear: Boolean = false, budget: Long? = null) = perform { host, rt ->
        val ws = ui(host)
        if (thread != ws.selectedThread || ws.observing(thread) || thread in ws.goalBusy || summary(host, thread)?.archived == true) return@perform
        if (ws.goalSupported != true) { message(tr(R.string.ui_goal_unavailable)); return@perform }
        if (objective != null && objective.isBlank()) return@perform
        val originalText = ws.drafts[thread]?.text
        rt.goalVersion++
        update(host) { it.copy(goalBusy = it.goalBusy + thread) }
        try {
            val version = rt.goalVersion
            val goal = writeThread(host, thread, rt) {
                if (clear) { rt.api.clearGoal(thread); null } else rt.api.setGoal(thread, objective, status, budget)
            }
            if (runtimes[host] === rt) update(host) { it.copy(
                goals = if (rt.goalVersion != version) it.goals else if (goal == null) it.goals - thread else it.goals + (thread to goal),
                goalEditorThread = null) }
            if (runtimes[host] === rt && objective != null && originalText != null && sessionCommand(originalText)?.name == "/goal") {
                updateDraft(host, thread) { if (it.text == originalText) it.copy(text = "") else it }
            }
        } finally {
            if (runtimes[host] === rt) {
                rt.goalVersion++
                update(host) { it.copy(goalBusy = it.goalBusy - thread) }
                refreshGoal(host, thread, rt)
            }
        }
    }

    fun selectModel(model: String?) {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        if (model != null && ui(host).modelOptions.none { it.id == model }) return
        updateMessageInput(host, thread, ui(host).drafts[thread]?.edit?.id) { it.copy(model = model, effort = null) }
    }
    fun selectEffort(effort: String?) {
        val host = state.value.activeHost ?: return
        val thread = ui(host).selectedThread ?: return
        val draft = ui(host).drafts[thread] ?: Draft()
        val input = draft.edit?.input ?: draft.input()
        val model = input.model ?: summary(host, thread)?.model ?: ui(host).modelOptions.firstOrNull { it.isDefault }?.id
        if (effort != null && ui(host).modelOptions.firstOrNull { it.id == model }?.efforts?.contains(effort) != true) return
        updateMessageInput(host, thread, draft.edit?.id) { it.copy(effort = effort) }
    }
    fun showPermissionEditor(show: Boolean = true) {
        val host = state.value.activeHost ?: return
        update(host) { it.copy(permissionEditorThread = if (show) it.selectedThread else null) }
    }
    fun applyPermissions(approval: String, sandbox: String) = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        writeThread(host, thread, rt) { rt.api.updatePermissions(thread, approval, sandbox) }
        update(host) { it.copy(permissions = it.permissions + (thread to PermissionSettings(approval, sandbox)), permissionEditorThread = null) }
    }
    fun reloadModels() = perform { host, rt ->
        val models = rt.api.models()
        if (runtimes[host] === rt) update(host) { it.copy(modelOptions = models, models = models.map { model -> model.id to model.name }) }
    }

    private fun updateDraft(host: String, thread: String, block: (Draft) -> Draft) {
        update(host) { it.copy(drafts = it.drafts + (thread to block(it.drafts[thread] ?: Draft()))) }
        persistDraft(host, thread)
    }
    fun draftText(value: String) { val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: return
        updateMessageInput(host, thread, s.draft.edit?.id) { it.copy(text = value) }
    }
    fun editInterruptedInput(itemId: String) {
        val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: return
        val item = editableInterruptedMessage(s.workspace, thread)?.takeIf { it.id == itemId } ?: return
        val draft = s.workspace.drafts[thread] ?: Draft()
        if (draft.delivery != "draft" || draft.edit != null) return
        val input = inputForInterruptedMessage(s.workspace, thread, item)
        updateDraft(host, thread) { it.copy(edit = InterruptedInputEdit(UUID.randomUUID().toString(), item.turnId, item.id, input)) }
    }

    fun cancelInterruptedEdit() {
        val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: return
        val edit = s.draft.edit?.takeIf { it.delivery == "draft" } ?: return
        edit.input.attachments.forEach { uploads.remove(it.id)?.cancel() }
        updateDraft(host, thread) { if (it.edit?.id == edit.id) it.copy(edit = null) else it }
    }

    /** Capture the edit id before asynchronous uploads so late results cannot enter another draft. */
    private fun updateMessageInput(host: String, thread: String, editId: String?, block: (MessageInput) -> MessageInput) {
        updateDraft(host, thread) { draft ->
            if (editId == null) {
                if (draft.delivery == "draft") draft.withInput(block(draft.input())) else draft
            } else draft.edit?.takeIf { it.id == editId && it.delivery == "draft" }?.let { edit ->
                draft.copy(edit = edit.copy(input = block(edit.input), error = null))
            } ?: draft
        }
    }

    fun resolveUncertain() {
        val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: return
        updateDraft(host, thread) { draft ->
            if (draft.edit?.delivery == "uncertain") draft.copy(edit = draft.edit.copy(delivery = "draft", pendingId = null, error = null))
            else if (draft.delivery == "uncertain") draft.copy(delivery = "draft", pendingId = null) else draft
        }
    }
    fun send() = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        if (ui(host).observing(thread)) return@perform
        val draft = ui(host).drafts[thread] ?: return@perform
        if (draft.delivery != "draft" || draft.edit != null) return@perform
        val command = sessionCommand(draft.text)
        if (command != null) {
            when (command.name) {
                "/goal" -> {
                    showGoalEditor()
                    return@perform
                }
                "/plan" -> {
                    if (command.argument.isBlank()) {
                        updateDraft(host, thread) { it.copy(text = "") }
                        showModePicker()
                        return@perform
                    }
                    if ("plan" !in ui(host).collaborationModes) { message(tr(R.string.ui_mode_unavailable)); return@perform }
                    updateDraft(host, thread) { it.copy(mode = "plan", text = command.argument) }
                }
            }
        }
        if (ui(host).conversations[thread]?.activeTurn != null) {
            queueDraft(host, rt, thread)
            return@perform
        }
        sendInput(host, rt, edited = false)
    }
    fun resendInterruptedInput() = perform { host, rt -> sendInput(host, rt, edited = true) }

    /** Inject the current composer input into the active turn through the official API. */
    fun steer() = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        if (ui(host).observing(thread)) return@perform
        val turn = ui(host).conversations[thread]?.activeTurn ?: return@perform
        val draft = ui(host).drafts[thread] ?: return@perform
        if (draft.delivery != "draft" || draft.edit != null) return@perform
        val input = draft.input()
        if (input.attachments.any { it.state != "ready" } || (input.text.isBlank() && input.attachments.isEmpty())) return@perform
        if (sessionCommand(input.text) != null) { message(tr(R.string.ui_steer_commands_not_supported)); return@perform }
        val messageId = UUID.randomUUID().toString()
        val text = (listOf(input.text) + input.attachments.filterNot { it.image }.map { tr(R.string.ui_attachment, it.remotePath) })
            .filter { it.isNotBlank() }.joinToString("\n\n")
        val images = input.attachments.filter { it.image }.map { it.remotePath }
        updateDraft(host, thread) { it.copy(delivery = "sending", pendingId = messageId) }
        try {
            flushDraft(host, thread)
            val response = writeThread(host, thread, rt) { rt.api.steer(thread, turn, text, images, messageId) }
            val acceptedTurn = response.string("turnId") ?: turn
            updateDraft(host, thread) { it.acceptedSubmission(input, acceptedTurn, messageId, edited = false) }
            flushDraft(host, thread)
        } catch (e: Exception) {
            updateDraft(host, thread) { it.copy(delivery = if (e is UncertainDelivery) "uncertain" else "draft",
                pendingId = messageId.takeIf { e is UncertainDelivery }) }
            withContext(NonCancellable) { flushDraft(host, thread) }
            if (e is RpcException && e.code == -32601) {
                message(tr(R.string.ui_steer_unavailable)); return@perform
            }
            throw e
        }
    }

    /** Add the current composer contents to the local FIFO while a turn is running. */
    private suspend fun queueDraft(host: String, rt: Runtime, thread: String) {
        val draft = ui(host).drafts[thread] ?: return
        if (draft.delivery != "draft" || draft.edit != null) return
        val input = draft.input()
        if (input.attachments.any { it.state != "ready" } || (input.text.isBlank() && input.attachments.isEmpty())) return
        if (sessionCommand(input.text) != null) {
            message(tr(R.string.ui_queue_commands_not_supported)); return
        }
        val active = ui(host).conversations[thread]?.activeTurn ?: return
        val after = rt.localQueue.trigger(thread, active)
        val itemId = UUID.randomUUID().toString()
        val text = (listOf(input.text) + input.attachments.filterNot { it.image }.map { tr(R.string.ui_attachment, it.remotePath) })
            .filter { it.isNotBlank() }.joinToString("\n\n")
        val images = input.attachments.filter { it.image }.map { it.remotePath }
        val remoteId = if (rt.queueSupported != false) {
            try {
                val response = writeThread(host, thread, rt) { rt.api.queueAdd(thread, text, images, itemId) }
                rt.queueSupported = true
                response.obj("queuedSubmission").string("id")
                    ?: throw IllegalStateException("Queued submission has no ID")
            } catch (e: RpcException) {
                if (e.isThreadWriterConflict() || !queueApiUnavailable(e)) throw e
                rt.queueSupported = false
                null
            }
        } else null
        if (remoteId == null) {
            val ws = ui(host)
            if (runtimes[host] !== rt || ws.observing(thread) || thread in ws.stoppingTurns ||
                ws.conversations[thread]?.activeTurn != active || ws.drafts[thread]?.input() != input) return
            rt.localQueue.add(itemId, after)
        }
        val item = QueuedInput(itemId, input, remoteId = remoteId)
        updateDraft(host, thread) { current ->
            current.copy(text = "", attachments = emptyList(), mode = null, queued = current.queued + item)
        }
        message(tr(R.string.ui_message_queued))
    }

    fun removeQueuedInput(id: String) {
        val localHost = state.value.activeHost
        val localThread = localHost?.let { ui(it).selectedThread }
        if (localHost != null && localThread != null && ui(localHost).observing(localThread)) return
        val localItem = if (localHost != null && localThread != null) ui(localHost).drafts[localThread]?.queued?.firstOrNull { it.id == id } else null
        if (localItem?.remoteId == null && localItem != null) {
            runtimes[localHost]?.localQueue?.remove(id)
            updateDraft(localHost!!, localThread!!) { draft -> draft.copy(queued = draft.queued.filterNot { it.id == id }) }
            return
        }
        perform { host, rt ->
            val thread = ui(host).selectedThread ?: return@perform
            val item = ui(host).drafts[thread]?.queued?.firstOrNull { it.id == id } ?: return@perform
            item.remoteId?.let { remote -> writeThread(host, thread, rt) { rt.api.queueDelete(thread, remote) } }
            updateDraft(host, thread) { draft -> draft.copy(queued = draft.queued.filterNot { it.id == id }) }
        }
    }

    fun editQueuedInput(id: String) {
        val localHost = state.value.activeHost
        val localThread = localHost?.let { ui(it).selectedThread }
        if (localHost != null && localThread != null && ui(localHost).observing(localThread)) return
        val localDraft = if (localHost != null && localThread != null) ui(localHost).drafts[localThread] else null
        val localItem = localDraft?.queued?.firstOrNull { it.id == id }
        if (localItem?.remoteId == null && localItem != null) {
            if (localDraft.delivery != "draft" || localDraft.edit != null || localDraft.text.isNotBlank() || localDraft.attachments.isNotEmpty()) {
                message(tr(R.string.ui_clear_draft_before_editing_queued))
                return
            }
            runtimes[localHost]?.localQueue?.remove(id)
            updateDraft(localHost!!, localThread!!) { current -> current.copy(
                text = localItem.input.text, attachments = localItem.input.attachments, model = localItem.input.model,
                effort = localItem.input.effort, mode = localItem.input.mode,
                queued = current.queued.filterNot { it.id == id })
            }
            return
        }
        perform { host, rt ->
            val thread = ui(host).selectedThread ?: return@perform
            val draft = ui(host).drafts[thread] ?: return@perform
            if (draft.delivery != "draft" || draft.edit != null || draft.text.isNotBlank() || draft.attachments.isNotEmpty()) {
                message(tr(R.string.ui_clear_draft_before_editing_queued))
                return@perform
            }
            val item = draft.queued.firstOrNull { it.id == id } ?: return@perform
            item.remoteId?.let { remote -> writeThread(host, thread, rt) { rt.api.queueDelete(thread, remote) } }
            updateDraft(host, thread) { current -> current.copy(
                text = item.input.text, attachments = item.input.attachments, model = item.input.model,
                effort = item.input.effort, mode = item.input.mode,
                queued = current.queued.filterNot { it.id == id })
            }
        }
    }

    private fun queueApiUnavailable(error: RpcException): Boolean =
        error.code == -32601 || error.message.orEmpty().contains("experimental", ignoreCase = true) ||
            error.message.orEmpty().contains("queue", ignoreCase = true) &&
            error.message.orEmpty().contains("unavailable", ignoreCase = true)

    private fun parseQueuedInput(raw: JsonObject): QueuedInput? {
        val id = raw.string("id") ?: return null
        val elements = raw.array("input")
        val text = elements.mapNotNull { element ->
            element.jsonObject.takeIf { it.string("type") == "text" }?.string("text")
        }.joinToString("\n\n")
        val attachments = elements.mapIndexedNotNull { index, element ->
            val input = element.jsonObject
            if (input.string("type") != "localImage") return@mapIndexedNotNull null
            val path = input.string("path") ?: return@mapIndexedNotNull null
            Attachment("remote:$id:$index", path.substringAfterLast('/'), image = true, remotePath = path, state = "ready")
        }
        return QueuedInput(id, MessageInput(text, attachments), remoteId = id)
    }

    private suspend fun syncRemoteQueue(host: String, rt: Runtime, thread: String) {
        fun current() = rt.queueSupported != false && runtimes[host] === rt && rt.rpc.isConnected && !ui(host).observing(thread)
        if (!current()) return
        try {
            val remote = mutableListOf<QueuedInput>()
            var cursor: String? = null
            do {
                val page = rt.api.queueList(thread, cursor)
                if (!current()) return
                rt.queueSupported = true
                page.items.mapNotNullTo(remote) { it.obj("queuedSubmission").takeIf { obj -> obj.isNotEmpty() }?.let(::parseQueuedInput) ?: parseQueuedInput(it) }
                cursor = page.nextCursor
            } while (cursor != null)
            updateDraft(host, thread) { draft -> draft.copy(queued = remote + draft.queued.filter { it.remoteId == null }) }
            flushDraft(host, thread)
        } catch (e: RpcException) {
            if (runtimes[host] === rt && e.isThreadWriterConflict()) threadProblem(host, thread, e)
            else if (queueApiUnavailable(e)) rt.queueSupported = false else record("queue_sync_failed", e.javaClass.simpleName)
        }
    }

    /** Send the next queued item after a normal turn completion. */
    private fun drainQueued(host: String, rt: Runtime, thread: String, completed: String) {
        val key = host to thread
        if (queueDrains[key]?.isActive == true || runtimes[host] !== rt || !rt.rpc.isConnected) return
        val ws = ui(host)
        val after = rt.localQueue.claim(ws, thread, completed) ?: return
        val previous = ws.drafts.getValue(thread).lastSubmission
        val item = ws.drafts.getValue(thread).queued.first()
        updateDraft(host, thread) { current -> current.copy(
            text = item.input.text, attachments = item.input.attachments,
            model = item.input.model, effort = item.input.effort, mode = item.input.mode,
            queued = current.queued.drop(1))
        }
        val job = viewModelScope.launch {
            try {
                // A completion on a different thread must never send the selected draft.
                sendInput(host, rt, edited = false, after = after)
                if (ui(host).drafts[thread]?.lastSubmission == previous &&
                    ui(host).drafts[thread]?.input() == item.input) {
                    updateDraft(host, thread) { it.restoreQueuedInput(item, item.error) }
                    flushDraft(host, thread)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Preserve the delivery fence when a disconnect made acceptance uncertain.
                if (ui(host).drafts[thread]?.lastSubmission == previous) {
                    updateDraft(host, thread) { it.restoreQueuedInput(item, errorText(e)) }
                    flushDraft(host, thread)
                }
            } finally {
                queueDrains.remove(key)
            }
        }
        queueDrains[key] = job
    }

    private suspend fun sendInput(host: String, rt: Runtime, edited: Boolean, after: LocalQueue.Trigger? = null) {
        val thread = after?.thread ?: ui(host).selectedThread ?: return
        val ws = ui(host)
        if (thread in ws.threadProblems || (ws.selectedThread == thread && ws.loadingHistory) || thread in ws.historySyncingThreads) {
            message(tr(R.string.ui_restore_this_session_before_sending_your_draft)); return
        }
        if (summary(host, thread)?.archived == true || ws.conversations[thread]?.activeTurn != null || thread in ws.stoppingTurns) return
        val draft = ws.drafts[thread] ?: return
        val edit = draft.edit
        if (draft.delivery != "draft" || (edited && edit?.delivery != "draft") || (!edited && edit != null)) return
        if (edited && editableInterruptedMessage(ws, thread)?.let { it.id == edit!!.itemId && it.turnId == edit.turnId } != true) {
            message(tr(R.string.ui_edit_task_changed)); return
        }
        val input = if (edited) edit!!.input else draft.input()
        if (edited && sessionCommand(input.text) != null) { message(tr(R.string.ui_edit_command_hint)); return }
        if (input.mode != null && input.mode !in ws.collaborationModes) { message(tr(R.string.ui_mode_unavailable)); return }
        if (input.attachments.any { it.state != "ready" } || (input.text.isBlank() && input.attachments.isEmpty())) return
        val firstMessage = summary(host, thread)?.awaitingFirstMessage == true
        val messageId = UUID.randomUUID().toString()
        val option = ws.modelOptions.firstOrNull { it.id == (input.model ?: summary(host, thread)?.model ?: ws.modelOptions.firstOrNull { it.isDefault }?.id) }
        val effort = input.effort ?: if (input.model != null) option?.defaultEffort else null
        require(effort == null || option?.efforts?.contains(effort) == true) { tr(R.string.ui_the_current_model_does_not_support_this) }
        val submitted = input.copy(model = input.model ?: summary(host, thread)?.model ?: option?.id,
            effort = effort ?: summary(host, thread)?.reasoningEffort)
        if (input.mode != null && submitted.model.isNullOrBlank()) { message(tr(R.string.ui_choose_model)); return }
        updateDraft(host, thread) {
            if (edited) it.copy(edit = edit!!.copy(delivery = "sending", pendingId = messageId, error = null))
            else it.copy(delivery = "sending", pendingId = messageId)
        }
        val response = try {
            // The original/edit input and its delivery fence reach disk before any mutation.
            flushDraft(host, thread)
            if (edited) {
                val missingPath = rt.files.readableFiles(input.attachments.map { it.remotePath })
                if (missingPath != null) {
                    val missingName = input.attachments.firstOrNull { it.remotePath == missingPath }?.name ?: missingPath
                    throw IllegalArgumentException(tr(R.string.ui_edit_attachment_unavailable, missingName))
                }
                val latest = rt.api.latestTurnStatus(thread)
                rt.rpc.awaitEventsApplied()
                if (latest?.string("id") != edit!!.turnId || latest.string("status") != "interrupted") {
                    rt.sessions.dirty(thread)
                    synchronizeHistory(host, thread, rt)
                    error(tr(R.string.ui_edit_task_changed))
                }
                check(editableInterruptedMessage(ui(host), thread)?.let { it.id == edit.itemId && it.turnId == edit.turnId } == true) {
                    tr(R.string.ui_edit_task_changed)
                }
            }
            check(runtimes[host] === rt && rt.rpc.isConnected && ui(host).conversations[thread]?.activeTurn == null) {
                tr(R.string.ui_restore_this_session_before_sending_your_draft)
            }
            val text = (listOf(input.text) + input.attachments.filterNot { it.image }.map { tr(R.string.ui_attachment, it.remotePath) })
                .filter { it.isNotBlank() }.joinToString("\n\n")
            if (after != null) check(rt.localQueue.ready(ui(host), after)) { tr(R.string.ui_restore_this_session_before_sending_your_draft) }
            writeThread(host, thread, rt) {
                rt.api.send(thread, text, input.attachments.filter { it.image }.map { it.remotePath },
                    if (input.mode != null) submitted.model else input.model, messageId, if (input.mode != null) submitted.effort else effort, input.mode)
            }
        } catch (e: Exception) {
            updateDraft(host, thread) {
                val delivery = if (e is UncertainDelivery) "uncertain" else "draft"
                if (edited) it.copy(edit = it.edit?.let { current ->
                    if (current.id == edit!!.id) current.copy(delivery = delivery, error = errorText(e),
                        pendingId = messageId.takeIf { delivery == "uncertain" }) else current
                }) else it.copy(delivery = delivery, pendingId = messageId.takeIf { delivery == "uncertain" })
            }
            withContext(NonCancellable) { flushDraft(host, thread) }
            throw e
        }
        // An accepted turn must never become sendable again because a later disk/sync operation fails.
        val turn = response.obj("turn").string("id").orEmpty()
        if (after != null) rt.localQueue.accepted(after, turn)
        summary(host, thread)?.let { rememberSummary(host, it.copy(model = submitted.model, reasoningEffort = submitted.effort)) }
        updateDraft(host, thread) { it.acceptedSubmission(submitted, turn, messageId, edited) }
        flushDraft(host, thread)
        if (firstMessage && runtimes[host] === rt) {
            summary(host, thread)?.let { rememberSummary(host, it.copy(awaitingFirstMessage = false)) }
            rt.sessions.dirty(thread)
            try { resumeThread(host, thread, rt) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                message(tr(R.string.ui_message_sent_restoring_session_state_please_do))
                record("first_turn_sync_failed", e.javaClass.simpleName); checkConnection(host)
            }
        }
    }

    fun interrupt() = perform { host, rt ->
        val thread = ui(host).selectedThread ?: return@perform
        if (ui(host).observing(thread)) return@perform
        val turn = ui(host).conversations[thread]?.activeTurn ?: return@perform
        if (thread in ui(host).stoppingTurns) return@perform
        rt.localQueue.pause(thread)
        update(host) { it.copy(stoppingTurns = it.stoppingTurns + (thread to turn)) }
        try { writeThread(host, thread, rt) { rt.api.interrupt(thread, turn) } }
        catch (e: Exception) {
            update(host) { it.copy(stoppingTurns = it.stoppingTurns - thread) }
            throw e
        }
    }
    /** Notification action: only for a still-pending request on a live connection. */
    fun approveFromNotification(host: String, requestKey: String, decision: String): Boolean {
        val pending = ui(host).approvals.firstOrNull { it.request.key == requestKey && !it.submitted } ?: return false
        val rt = runtimes[host] ?: return false
        if (ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected) return false
        if (ui(host).observing(pending.request.threadId)) return false
        approve(pending.request, decision)
        return ui(host).approvals.any { it.request.key == requestKey && it.submitted }
    }

    /** Opens the conversation a notification refers to, switching server if needed. */
    fun openFromNotification(host: String, thread: String) = viewModelScope.launch {
        // A cold start from the tray arrives before saved servers are loaded from disk.
        withTimeoutOrNull(10_000) { state.first { s -> s.profiles.any { it.id == host } && host in s.workspaces } } ?: return@launch
        if (state.value.activeHost != host) selectHost(host)
        mutable.update { it.copy(tab = WorkspaceTab.SESSIONS, previewImage = null,
            notificationNavigationId = UUID.randomUUID().toString()) }
        openThread(host, thread)
    }

    fun approve(request: ServerRequest, decision: String) {
        val host = state.value.workspaces.entries.firstOrNull { (_, ws) -> ws.approvals.any { it.request.key == request.key } }?.key ?: return
        val rt = runtimes[host] ?: return
        if (ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected) return
        if (ui(host).observing(request.threadId)) return
        try {
            rt.rpc.approve(request, decision)
        } catch (e: Exception) { message(errorText(e)) }
        finally {
            if (rt.rpc.approvalSubmitted(request)) update(host) {
                it.copy(approvals = it.approvals.map { p -> if (p.request.key == request.key) p.copy(submitted = true) else p })
            }
        }
    }

    fun answerQuestions(request: ServerRequest, answers: Map<String, List<String>>) {
        val host = state.value.workspaces.entries.firstOrNull { (_, ws) -> ws.pendingQuestions.any { it.request.key == request.key } }?.key ?: return
        val rt = runtimes[host] ?: return
        if (ui(host).connection != ConnectionStatus.ONLINE || !rt.rpc.isConnected) return
        if (ui(host).observing(request.threadId)) return
        try {
            rt.rpc.answerQuestions(request, answers)
        } catch (e: Exception) { message(errorText(e)) }
        finally {
            if (rt.rpc.questionsSubmitted(request)) update(host) {
                it.copy(pendingQuestions = it.pendingQuestions.map { p -> if (p.request.key == request.key) p.copy(submitted = true) else p })
            }
        }
    }

    fun listFiles(path: String? = null) {
        state.value.activeHost?.let { host -> update(host) { it.copy(loadingFiles = true) } }
        performFile { host, rt ->
        val project = ui(host).selectedProject
        if (project == null) {
            update(host) { it.copy(loadingFiles = false) }
            return@performFile
        }
        try {
            val cwd = path ?: ui(host).filePath.takeIf { it.isNotBlank() } ?: rt.files.home()
            val entries = rt.files.list(cwd)
            update(host) { ws ->
                val cache = ws.projectFiles + (project to ProjectFiles(cwd, entries))
                if (ws.selectedProject == project) ws.copy(filePath = cwd, files = entries, projectFiles = cache)
                else ws.copy(projectFiles = cache)
            }
        } finally { update(host) { it.copy(loadingFiles = false) } }
        }
    }
    fun editFile(path: String) {
        state.value.activeHost?.let { host -> update(host) { it.copy(loadingEditor = true) } }
        performFile { host, rt ->
            try {
                val text = rt.files.readText(path)
                update(host) { it.copy(editor = text, editorText = text.text, fileConflict = false) }
            } finally {
                update(host) { it.copy(loadingEditor = false) }
            }
        }
    }
    fun editorText(text: String) {
        state.value.activeHost?.let { id ->
            dirtyEditors += id
            update(id) { it.copy(editorText = text) }
            persistLater("editor:$id:draft", 200) { flushEditor(id) }
        }
    }
    fun dismissFileConflict() {
        state.value.activeHost?.let { id -> update(id) { it.copy(fileConflict = false) } }
    }
    fun closeEditor() {
        state.value.activeHost?.let { id ->
            dirtyEditors += id
            update(id) { it.copy(editor = null, editorText = "", fileConflict = false, savingFile = false) }
            persistLater("editor:$id:draft", 0) { flushEditor(id) }
        }
    }
    fun saveFile(overwrite: Boolean = false) = performFile { host, rt ->
        val ws = ui(host); val file = ws.editor ?: return@performFile
        if (ws.savingFile) return@performFile
        update(host) { it.copy(savingFile = true) }
        try {
            val saved = rt.files.saveText(file, ws.editorText, overwrite)
            update(host) { current -> if (current.editor != file) current else current.copy(editor = saved,
                editorText = if (current.editorText == ws.editorText) saved.text else current.editorText, fileConflict = false) }
            flushEditor(host)
            message(tr(R.string.ui_file_saved))
        } catch (e: FileConflict) {
            update(host) { it.copy(fileConflict = true) }
        } finally {
            update(host) { it.copy(savingFile = false) }
        }
    }
    private suspend fun flushEditor(host: String) {
        dirtyEditors.remove(host)
        val ws = ui(host)
        editorDrafts.write(host, ws.editor?.takeIf { it.text != ws.editorText }?.let {
            EditorDraft(it.path, it.text, it.sha256, ws.editorText)
        })
    }
    fun attachRemote(file: RemoteFile) {
        val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: run { message(tr(R.string.ui_choose_a_session_first)); return }
        if (s.workspace.observing(thread)) return
        val editId = s.draft.edit?.id
        updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments + Attachment(UUID.randomUUID().toString(), file.name, image = imageName(file.name), remotePath = file.path, state = "ready")) }
        selectTab(WorkspaceTab.SESSIONS)
    }

    fun upload(uri: Uri, image: Boolean) {
        val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: run { message(tr(R.string.ui_select_a_session_first)); return }
        if (s.workspace.observing(thread)) return
        val editId = s.draft.edit?.id
        val delivery = s.draft.edit?.delivery ?: s.draft.delivery
        if (delivery != "draft") return
        val id = UUID.randomUUID().toString()
        updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments + Attachment(id, if (image) tr(R.string.ui_image) else tr(R.string.ui_attachment_57), uri.toString(), image)) }
        startAttachmentUpload(host, thread, editId, id, uri, image)
    }

    fun retryAttachment(id: String) {
        val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: return
        if (s.workspace.observing(thread)) return
        val editId = s.draft.edit?.id
        val input = s.draft.edit?.input ?: s.draft.input()
        val item = input.attachments.firstOrNull { it.id == id && it.state == "failed" } ?: return
        val uri = item.localUri.takeIf { it.isNotBlank() }?.let(Uri::parse) ?: return
        uploads.remove(id)?.cancel()
        updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments.map { a -> if (a.id == id) a.copy(state = "uploading", error = null) else a }) }
        startAttachmentUpload(host, thread, editId, id, uri, item.image)
    }

    private fun startAttachmentUpload(host: String, thread: String, editId: String?, id: String, uri: Uri, image: Boolean) {
        val job = viewModelScope.launch {
            var succeeded = false
            try {
                val rt = waitForFileRuntime(host) ?: error(tr(R.string.ui_remote_files_are_temporarily_unavailable))
                val name = withContext(Dispatchers.IO) {
                    app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                } ?: if (image) "image.jpg" else "attachment"
                updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments.map { a -> if (a.id == id) a.copy(name = name) else a }) }
                val cwd = (ui(host).threads.firstOrNull { it.id == thread } ?: ui(host).selectedSummary?.takeIf { it.id == thread })?.cwd ?: error(tr(R.string.ui_cannot_determine_the_session_working_directory))
                check(!ui(host).observing(thread)) { tr(R.string.observer_detail) }
                val path = withContext(Dispatchers.IO) { app.contentResolver.openInputStream(uri)?.use { rt.files.upload(cwd, name, it) } ?: error(tr(R.string.ui_cannot_open_file)) }
                updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments.map { a -> if (a.id == id) a.copy(remotePath = path, state = "ready", error = null) else a }) }
                succeeded = true
            } catch (e: Exception) {
                if (e !is CancellationException) updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments.map { a -> if (a.id == id) a.copy(state = "failed", error = errorText(e)) else a }) }
            } finally {
                uploads.remove(id)
                if (succeeded) deleteAppSharedCapture(uri)
            }
        }
        uploads[id] = job
    }

    private fun deleteAppSharedCapture(uri: Uri) {
        if (uri.scheme != "content" || uri.authority != "${app.packageName}.files") return
        val fileName = uri.lastPathSegment?.takeIf { '/' !in it && it != ".." && it != "." } ?: return
        val sharedDir = File(app.cacheDir, "shared")
        val target = File(sharedDir, fileName)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                if (target.canonicalFile.parentFile == sharedDir.canonicalFile) target.delete()
            }
        }
    }
    fun removeAttachment(id: String) {
        uploads.remove(id)?.cancel()
        val s = state.value; val host = s.activeHost ?: return; val thread = s.workspace.selectedThread ?: return
        val editId = s.draft.edit?.id
        updateMessageInput(host, thread, editId) { it.copy(attachments = it.attachments.filterNot { a -> a.id == id }) }
    }
    fun download(path: String, uri: Uri) = performFile { _, rt -> withContext(Dispatchers.IO) {
        app.contentResolver.openOutputStream(uri, "w")?.use { rt.files.download(path, it) } ?: error(tr(R.string.ui_cannot_open_the_save_location))
    }; message(tr(R.string.ui_download_complete)) }
    private fun requestImage(path: String, show: Boolean) {
        if (clearingImages) return
        val host = state.value.activeHost ?: return
        val key = "$host:$path"
        if (imageLoads[key]?.isActive == true) {
            if (show) {
                val generation = imageGeneration
                viewModelScope.launch { imageLoads[key]?.join(); if (generation == imageGeneration) ui(host).imagePreviews[path]?.let { file -> mutable.update { it.copy(previewImage = file) } } }
            }
            return
        }
        val generation = imageGeneration
        update(host) { it.copy(imageLoading = it.imageLoading + path) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val entry = imageCache.get(key, { state.value.previewImage }, host = host) { output ->
                    val rt = withContext(Dispatchers.Main) { waitForFileRuntime(host) }
                        ?: error(tr(R.string.ui_remote_files_are_temporarily_unavailable))
                    rt.files.download(path, output, maxBytes = 20L * 1024 * 1024)
                }
                ensureActive()
                if (generation != imageGeneration) return@launch
                mutable.update { all -> all.copy(workspaces = all.workspaces.mapValues { (id, ws) ->
                    ws.copy(imagePreviews = ws.imagePreviews.filterValues { it in entry.retained } +
                        if (id == host) mapOf(path to entry.file.absolutePath) else emptyMap())
                }, previewImage = if (show) entry.file.absolutePath else all.previewImage) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message(errorText(e)) }
            finally {
                if (imageLoads[key] === currentCoroutineContext()[Job]) {
                    imageLoads.remove(key)
                    update(host) { it.copy(imageLoading = it.imageLoading - path) }
                }
            }
        }
        imageLoads[key] = job
        job.start()
    }
    fun loadImagePreview(path: String) = requestImage(path, show = false)
    fun previewImage(path: String) = requestImage(path, show = true)
    fun dismissImage() { mutable.update { it.copy(previewImage = null) } }

    fun ensureTerminal() {
        val ws = state.value.workspace
        if (ws.connection == ConnectionStatus.ONLINE && ws.terminals.none { it.projectPath == ws.selectedProject }) newTerminal()
    }

    fun newTerminal(): Job? {
        val host = state.value.activeHost ?: return null
        val project = ui(host).selectedProject ?: return null
        val key = host to project
        terminalOpenings[key]?.let { return it }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val rt = waitForFileRuntime(host) ?: error(tr(R.string.ui_terminal_connection_unavailable))
                openTerminal(host, project, rt)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message(errorText(e)) }
            finally {
                if (terminalOpenings[key] === currentCoroutineContext()[Job]) {
                    terminalOpenings.remove(key)
                    update(host) { it.copy(openingTerminalProjects = it.openingTerminalProjects - project) }
                }
            }
        }
        terminalOpenings[key] = job
        update(host) { it.copy(openingTerminalProjects = it.openingTerminalProjects + project) }
        job.start()
        return job
    }

    private suspend fun openTerminal(host: String, project: String, rt: FileRuntime) {
        val remote = rt.ssh.terminal(cwd = project.ifBlank { ui(host).filePath })
        if (fileRuntimes[host] !== rt) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { remote.close() } }
            return
        }
        val tab = terminalManager.createTab(host, project, remote)
        update(host) { it.copy(terminals = it.terminals + tab,
            selectedTerminal = if (it.selectedProject == project) tab.id else it.selectedTerminal,
            projectTerminals = it.projectTerminals + (project to tab.id)) }
    }
    fun selectTerminal(id: String) { state.value.activeHost?.let { host -> update(host) { ws ->
        val tab = ws.terminals.firstOrNull { it.id == id && it.projectPath == ws.selectedProject }
        if (tab == null) ws else ws.copy(selectedTerminal = id, projectTerminals = ws.projectTerminals + (tab.projectPath to id))
    } } }
    fun closeTerminal(id: String) {
        state.value.activeHost?.let { host ->
            terminalManager.closeTab(host, ui(host).terminals.firstOrNull { it.id == id })
            update(host) { ws ->
                val remaining = ws.terminals.filterNot { it.id == id }
                val selected = if (ws.selectedTerminal == id) remaining.firstOrNull { it.projectPath == ws.selectedProject }?.id else ws.selectedTerminal
                ws.copy(terminals = remaining, selectedTerminal = selected, projectTerminals = ws.projectTerminals.filterValues { it != id })
            }
        }
    }
    fun dismissClipboard() { mutable.update { it.copy(clipboardRequest = null) } }

    private fun persistConversation(host: String, thread: String, immediate: Boolean = false) {
        if (ui(host).conversations[thread]?.baselineLoaded == true)
            conversationCheckpoints.changed(host to thread, immediate)
    }

    private suspend fun writeConversation(host: String, thread: String) = cacheWrites.withLock {
        val conversation = ui(host).conversations[thread]?.takeIf { it.baselineLoaded } ?: return@withLock
        saveConversation(host, thread, conversation)
    }

    /** Caller owns cacheWrites. Commit the baseline only after the atomic Room patch succeeds. */
    private suspend fun saveConversation(host: String, thread: String, conversation: Conversation) {
        val generation = conversationCacheGeneration
        val started = SystemClock.elapsedRealtime()
        val previous = savedConversations[host to thread]
        val patch = withContext(Dispatchers.Default) { planConversationCache(previous, conversation) }
        timing("cache_prepare", started)
        if (generation != conversationCacheGeneration || host !in state.value.workspaces) return
        if (patch.empty) { syncTimings.increment("cache_unchanged"); return }
        val rows = patch.changed.flatMap { (key, chunks) -> chunks.mapIndexed { index, json ->
            ConversationItemRow(host, thread, key, index, json)
        } }
        val writing = SystemClock.elapsedRealtime()
        dao.patchConversation(host, thread, patch.header, patch.reset, patch.removed, rows)
        timing("cache_write", writing)
        syncTimings.increment("cache_items_written", patch.changed.size.toLong())
        syncTimings.increment("cache_characters_written", patch.characters)
        if (generation == conversationCacheGeneration && host in state.value.workspaces)
            savedConversations[host to thread] = patch.snapshot
    }
    private fun persistLater(key: String, milliseconds: Long, block: suspend () -> Unit) {
        persistence.remove(key)?.cancel()
        val job = launchStorage(start = CoroutineStart.LAZY) {
            try { delay(milliseconds); block() }
            finally { if (persistence[key] === currentCoroutineContext()[Job]) persistence.remove(key) }
        }
        persistence[key] = job
        job.start()
    }
    private fun persistDraft(host: String, thread: String) {
        dirtyDrafts += host to thread
        val key = "draft:${host}:${thread}"
        persistLater(key, 200) { flushDraft(host, thread) }
    }
    private suspend fun flushDraft(host: String, thread: String) = draftWrites.withLock {
        dirtyDrafts.remove(host to thread)
        ui(host).drafts[thread]?.let { dao.putDraft(DraftRow(host, thread, wireJson.encodeToString(it))) }
    }
    fun flush() = launchStorage {
        // Flush only entries with pending local mutations rather than rewriting every host unconditionally.
        dirtyEditors.toList().forEach { host -> flushEditor(host) }
        dirtyResults.toList().forEach { (host, thread) -> flushResult(host, thread) }
        dirtyDrafts.toList().forEach { (host, thread) -> flushDraft(host, thread) }
        state.value.workspaces.forEach { (host, ws) ->
            ws.conversations.keys.forEach { thread -> writeConversation(host, thread) }
        }
    }

    private fun isOversizedCache(error: Throwable): Boolean {
        return generateSequence(error) { it.cause }.any { cause ->
            cause.javaClass.simpleName in setOf("CursorWindowAllocationException", "SQLiteBlobTooBigException") ||
                cause.message?.contains("CursorWindow", ignoreCase = true) == true ||
                cause.message?.contains("Row too big", ignoreCase = true) == true
        }
    }
    fun clearCache(onComplete: () -> Unit = {}) = launchStorage {
        imageGeneration++
        imageLoads.values.forEach { it.cancel() }; imageLoads.clear()
        mutable.update { all -> all.copy(previewImage = null, workspaces = all.workspaces.mapValues { (_, ws) ->
            ws.copy(imagePreviews = emptyMap(), imageLoading = emptySet())
        }) }
        clearingImages = true
        try {
            imageCache.clear()
            StorageUsage.clearSharedTemporaryFiles(app)
        } finally { clearingImages = false }
        cacheWrites.withLock {
            // Invalidate at the actual clear boundary, after any suspended image
            // cleanup and previous body IO, so neither can reinstall an old base.
            conversationCacheGeneration++
            conversationCheckpoints.clear()
            trims.values.forEach { it.cancel() }; trims.clear()
            memoryBudgets.clear()
            savedConversations.clear()
            runtimes.values.forEach { it.sessions.clearHistory() }
            mutable.update { all -> all.copy(workspaces = all.workspaces.mapValues { (_, ws) -> ws.copy(conversations = emptyMap(),
                threads = emptyList(), projectThreads = emptyMap(), nextThreads = null) }) }
            runtimes.values.forEach {
                it.persistedThreads.clear()
                it.forkParentLookup?.cancel()
                it.forkParentLookups.clear()
            }
            app.settings.clearForkProjects()
            dao.clearConversations(); dao.clearConversationChunks(); dao.clearConversationItems(); dao.clearThreads()
        }
        message(tr(R.string.ui_local_session_cache_cleared_drafts_are_preserved))
        withContext(Dispatchers.Main.immediate) { onComplete() }
    }
    fun exportDiagnostics(uri: Uri) = viewModelScope.launch {
        try {
            val content = "${app.getString(R.string.app_name)} ${BuildConfig.VERSION_NAME}\nProtocol compatibility ${tr(R.string.ui_0_164_0_and_newer_0_x)}\n" + diagnostic.joinToString("\n") +
                "\n\nSync timings (local aggregates, milliseconds)\n" + syncTimings.report() +
                "\n\nLast crash (safe category, screen, class names and stack frames only)\n" + withContext(Dispatchers.IO) { app.crashes.read() }
            withContext(Dispatchers.IO) { app.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) } ?: error(tr(R.string.ui_cannot_open_the_save_location)) }
            message(tr(R.string.ui_diagnostics_exported_without_credentials_or_message_content))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { record("export_failed", e.javaClass.simpleName); message(tr(R.string.ui_could_not_export_diagnostics_choose_a_writable)) }
    }

    private suspend fun savedProfiles(): List<HostProfile> =
        dao.savedHosts().map { wireJson.decodeFromString<HostProfile>(it.json) }

    private fun profileTransfer(failure: Int, password: CharArray? = null, action: suspend () -> Unit) =
        viewModelScope.launch {
            if (!profileWrites.tryLock()) {
                message(tr(R.string.backup_busy))
                return@launch
            }
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: ServerBackup.AmbiguousRestore) { message(tr(R.string.backup_ambiguous)) }
            catch (_: Exception) { message(tr(failure)) }
            finally { profileWrites.unlock() }
        }.also { job ->
            // Including cancellation before the launch block starts.
            job.invokeOnCompletion { password?.fill('\u0000') }
        }

    fun exportServerBackup(uri: Uri, password: CharArray? = null) =
        profileTransfer(R.string.ui_server_backup_export_failed, password) {
            withContext(Dispatchers.IO) {
                require(uri.scheme == android.content.ContentResolver.SCHEME_CONTENT)
                val profiles = savedProfiles()
                require(profiles.isNotEmpty())
                val bytes = if (password == null) HostProfileBackup.encode(profiles)
                    else ServerBackup.encrypt(profiles, password, app.secrets::read)
                try {
                    ensureActive()
                    val destination = app.contentResolver.openOutputStream(uri, "wt") ?: error("Cannot open backup file")
                    destination.use { it.write(bytes) }
                } finally { bytes.fill(0) }
            }
            message(tr(if (password == null) R.string.ui_server_backup_exported else R.string.backup_full_saved))
        }

    internal fun importSshConfig(
        config: OpenSshConfig, names: Set<String>, keys: Map<String, Credential>, defaultUser: String,
    ) = profileTransfer(R.string.ssh_config_failed) {
        val current = savedProfiles()
        val plan = withContext(Dispatchers.Default) { config.plan(names, keys, current, defaultUser) }
        if (plan.hosts.isNotEmpty() && !commitRestore(current, plan)) return@profileTransfer
        val missing = plan.hosts.flatMap { it.jumps + it.endpoint }.count {
            it.auth == AuthKind.PRIVATE_KEY && it.credentialId !in plan.secrets
        }
        message(AppStrings.quantity(R.plurals.ssh_config_result, missing, plan.hosts.size, plan.skipped, missing))
    }

    private suspend fun commitRestore(current: List<HostProfile>, plan: RestorePlan): Boolean {
        if (plan.replacements.any { ui(it).connection != ConnectionStatus.OFFLINE || it in desiredConnections ||
                it in fileRuntimes || it in runtimes || connections[it]?.isActive == true }) {
            message(tr(R.string.backup_disconnect))
            return false
        }
        currentCoroutineContext().ensureActive()
        replacingHosts = plan.replacements
        try {
            // Finish or undo staged Keystore writes even if the Activity is closed during commit.
            val clean = withContext(NonCancellable + Dispatchers.IO) {
                plan.commit(app.secrets::save, app.secrets::remove) {
                    app.database.withTransaction {
                        check(savedProfiles().associateBy { it.id } == current.associateBy { it.id })
                        val (updates, adds) = plan.hosts.map { HostRow(it.id, wireJson.encodeToString(it)) }
                            .partition { it.id in plan.replacements }
                        if (adds.isNotEmpty()) dao.insertHosts(adds)
                        updates.forEach { dao.putHost(it) }
                    }
                }
            }
            if (!clean) message(tr(R.string.backup_cleanup_failed))
            return clean
        } finally { replacingHosts = emptySet() }
    }

    internal fun importServerBackup(file: ByteArray, password: CharArray?, overwrite: Boolean) =
        profileTransfer(R.string.ui_server_backup_import_failed, password) {
            val backup = try {
                withContext(Dispatchers.Default) { ServerBackup.decode(file, password) }
            } catch (_: javax.crypto.BadPaddingException) {
                message(tr(R.string.backup_bad_password))
                return@profileTransfer
            }
            val current = savedProfiles()
            val plan = withContext(Dispatchers.Default) { backup.plan(current, overwrite) }
            if (plan.hosts.isEmpty()) {
                message(tr(R.string.ui_server_backup_no_new_connections))
            } else if (commitRestore(current, plan)) {
                val updated = plan.replacements.size
                message(if (password == null && updated == 0 && plan.skipped == 0)
                    tr(R.string.ui_server_backup_imported, plan.hosts.size)
                else tr(if (password == null) R.string.backup_import_plain else R.string.backup_import_full,
                    plan.hosts.size - updated, updated, plan.skipped))
            }
        }.also { job -> job.invokeOnCompletion { file.fill(0) } }

    override fun onCleared() {
        network.unregisterNetworkCallback(networkCallback)
        terminalManager.clearAll(state.value.workspaces.values.flatMap { it.terminals })
        runtimes.values.forEach { it.scope.cancel() }
        val rpc = runtimes.values.map { it.rpc }
        val ssh = fileRuntimes.values.map { it.ssh }
        CoroutineScope(Dispatchers.IO).launch {
            rpc.forEach { runCatching { it.close() } }
            ssh.forEach { runCatching { it.close() } }
        }
        super.onCleared()
    }
}

fun imageName(name: String) = name.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif")
