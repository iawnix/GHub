@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.remotegpt.app.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import kotlinx.coroutines.flow.first
import dev.remotegpt.client.ThreadSummary

import dev.remotegpt.app.tr
import dev.remotegpt.app.R

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.remotegpt.app.*

@Composable fun ProjectsScreen(
    ws: HostWorkspace, onAdd: () -> Unit, onRefresh: () -> Unit,
    onMore: () -> Unit, onContinue: (String) -> Unit = {},
    onCreate: (String) -> Unit = {}, onProjectMenu: (String) -> Unit = {},
    onArchive: (String) -> Unit = {},
    onExitArchive: () -> Unit = {},
) {
    val list = rememberLazyListState()
    val refresh = rememberPullToRefreshState()
    val topInset = LocalWorkbenchTopInset.current
    val topPixels = with(LocalDensity.current) { topInset.toPx() }
    val grouping = remember(ws.projectThreads, ws.threads) { ThreadProjects(ws.projectThreads, ws.threads) }
    val threadsByProject = remember(grouping, ws.threads, ws.hiddenProjects, ws.archived) {
        ws.threads.filter { (!it.awaitingFirstMessage || !ws.archived) && !grouping.isHidden(it, ws.hiddenProjects) }
            .distinctBy { it.id }.groupBy(grouping::path)
    }
    val profiles = remember(grouping, ws.projects, threadsByProject, ws.hiddenProjects) {
        grouping.profiles(ws.projects, threadsByProject, ws.hiddenProjects)
    }
    val selectedProject = ws.selectedSummary?.let(grouping::path) ?: ws.selectedProject
    var expanded by rememberSaveable { mutableStateOf(listOfNotNull(selectedProject)) }
    var all by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var focusedProject by rememberSaveable { mutableStateOf<String?>(null) }
    var revealedArchiveThread by remember { mutableStateOf<String?>(null) }
    val onArchiveRevealChange: (String, Boolean) -> Unit = { thread, revealed ->
        if (revealed) revealedArchiveThread = thread
        else if (revealedArchiveThread == thread) revealedArchiveThread = null
    }
    // Only direct expansion requests may reveal a project. Network updates never scroll.
    var revealProject by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(selectedProject) {
        selectedProject?.let { if (it !in expanded) expanded = expanded + it }
    }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) {
                revealProject = null
                revealedArchiveThread = null
            }
        }
    }
    androidx.compose.material3.pulltorefresh.PullToRefreshBox(isRefreshing = ws.loadingThreads, onRefresh = onRefresh,
        state = refresh, modifier = Modifier.fillMaxSize(), indicator = {
            PullToRefreshDefaults.Indicator(state = refresh, isRefreshing = ws.loadingThreads,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = topInset))
        }) {
        val threadsById = remember(ws.threads) { ws.threads.associateBy { it.id } }
        LazyColumn(Modifier.fillMaxSize().workbenchBackdropSource().pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val revealed = revealedArchiveThread ?: return@awaitEachGesture
                // Observe the tap after clickable children have handled it. Consumption is
                // expected on rows and buttons, so distinguish a tap by pointer motion.
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Final).changes.singleOrNull() ?: break
                    if (change.id != down.id || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    if (!change.pressed) {
                        if (revealedArchiveThread == revealed) revealedArchiveThread = null
                        break
                    }
                }
            }
        }, state = list,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = topInset + 8.dp, bottom = 8.dp)) {
            if (ws.archived) item(key = "control:archived") {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = .55f),
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(WorkbenchIcons.Archive, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer)
                        Text(tr(R.string.ui_archived_sessions), Modifier.weight(1f),
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer)
                        TextButton(onClick = { onExitArchive() }) {
                            Text(tr(R.string.ui_back_to_recent))
                        }
                    }
                }
            }
            if (profiles.isEmpty() && ws.loadingThreads) item(key = "control:syncing") {
                SyncStatusRow(tr(R.string.ui_syncing_projects_and_sessions))
            }
            if (profiles.isEmpty() && !ws.loadingThreads) item(key = "control:empty") {
                // Lazy items have no maximum height, but EmptyPanel scrolls for large text.
                Box(Modifier.fillParentMaxHeight()) {
                    when {
                        ws.archived -> EmptyPanel(WorkbenchIcons.Archive, tr(R.string.ui_no_archived_projects), tr(R.string.ui_no_archived_projects_body), tr(R.string.ui_back_to_recent), onExitArchive)
                        ws.connection == ConnectionStatus.ONLINE -> EmptyPanel(WorkbenchIcons.FolderOpen, tr(R.string.ui_add_your_project), tr(R.string.ui_choose_a_remote_working_directory_to_start), tr(R.string.ui_add_project), onAdd)
                        else -> EmptyPanel(WorkbenchIcons.Lan, tr(R.string.ui_offline_files_title), tr(R.string.ui_offline_projects_body))
                    }
                }
            }
            val projectEntries = profiles.map { project ->
                val threads = threadsByProject[project.path].orEmpty()
                    .sortedWith(compareByDescending<ThreadSummary> { ws.results[it.id]?.unread == true }.thenByDescending { it.updatedAt })
                project to threads
            }
            projectEntries.forEachIndexed { projectIndex, (project, threads) ->
                val open = project.path in expanded
                val threadIds = threads.mapTo(HashSet(threads.size)) { it.id }
                val unread = threads.count { ws.results[it.id]?.unread == true }
                val running = threads.count { ws.results[it.id]?.status == "inProgress" || it.status == "active" }
                val failures = threads.count { ws.results[it.id]?.status == "failed" }
                val blockingQuestions = ws.pendingQuestions.count { it.request.isBlocking && it.request.threadId in threadIds }
                val approvals = ws.approvals.count { pending -> pending.request.threadId in threadIds || pending.request.workingDirectory?.let(::projectPath) == project.path }
                item(key = "project:${project.path}") {
                    val visibility = remember { MutableTransitionState(open) }
                    visibility.targetState = open
                    val emphasis by animateFloatAsState(if (focusedProject == project.path && open) 1f else 0f, tween(Motion.SHORT), label = "project-focus")
                    val reveal = remember { BringIntoViewRequester() }
                    var headerHeight by remember { mutableIntStateOf(0) }
                    var firstHeight by remember { mutableIntStateOf(0) }
                    var width by remember { mutableIntStateOf(0) }
                    LaunchedEffect(revealProject, open) {
                        if (revealProject == project.path && open) {
                            snapshotFlow { visibility.isIdle && visibility.currentState && firstHeight > 0 }.first { it }
                            // Includes the obscured area above the header, so it cannot land under the app bar.
                            reveal.bringIntoView(Rect(0f, -topPixels, width.toFloat(), (headerHeight + firstHeight).toFloat()))
                            if (revealProject == project.path) revealProject = null
                        }
                    }
                    // Added or removed projects fade; no placement motion, which would chase the expand animation.
                    Column(Modifier.animateItem(fadeInSpec = tween(Motion.EXPAND), placementSpec = null, fadeOutSpec = tween(Motion.SHORT))
                        .fillMaxWidth().bringIntoViewRequester(reveal).onSizeChanged { width = it.width }) {
                        Row(Modifier.fillMaxWidth().onSizeChanged { headerHeight = it.height }
                            .clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = emphasis)),
                            verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).semantics { stateDescription = tr(if (open) R.string.ui_project_expanded else R.string.ui_project_collapsed) }
                                .clickable(role = Role.Button, onClickLabel = tr(if (open) R.string.ui_collapse_269 else R.string.ui_expand)) {
                                    focusedProject = project.path
                                    revealProject = if (open) null else project.path
                                    expanded = if (open) expanded - project.path else expanded + project.path
                                }.heightIn(min = 56.dp).padding(horizontal = 8.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                // The chevron already marks the hierarchy; a folder glyph only cost width.
                                DisclosureChevron(open, WorkbenchIcons.ChevronRight, null, MaterialTheme.colorScheme.onSurfaceVariant)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(project.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    // Collapsed rows otherwise look identical; size and recency tell them apart.
                                    Text(projectSummary(threads.size, ws.nextThreads != null, threads.maxOfOrNull { it.updatedAt } ?: 0),
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                                }
                                val projectStatus = when {
                                    approvals > 0 -> TaskStatus.APPROVAL
                                    blockingQuestions > 0 -> TaskStatus.QUESTION
                                    running > 0 -> TaskStatus.RUNNING
                                    failures > 0 -> TaskStatus.FAILED
                                    unread > 0 -> TaskStatus.COMPLETED
                                    else -> null
                                }
                                when (projectStatus) {
                                    null -> Unit
                                    TaskStatus.COMPLETED -> UnreadResultLabel(tr(R.string.ui_new_results_count, unread))
                                    else -> TaskStatusLabel(projectStatus, showLabel = true, text = when (projectStatus) {
                                        TaskStatus.APPROVAL -> tr(R.string.ui_approval_needed, approvals)
                                        TaskStatus.FAILED -> tr(R.string.task_failed_count, failures)
                                        else -> taskStatusLabel(projectStatus)
                                    })
                                }
                            }
                            IconButton(onClick = { onProjectMenu(project.path) }) { Icon(WorkbenchIcons.MoreHoriz, tr(R.string.ui_actions_for_project, project.name), Modifier.size(18.dp)) }
                        }
                        // Only four rows participate in size animation. Older history remains lazy.
                        Disclosure(visibility) {
                            // An archived or new session closes or opens its gap instead of jumping.
                            Column(Modifier.animateContentSize(tween(Motion.EXPAND, easing = Motion.Standard))) {
                                threads.take(4).forEachIndexed { index, thread -> key(thread.id) {
                                    ProjectThreadRow(ws, thread, threadsById, onContinue, onArchive,
                                        revealedArchiveThread == thread.id, onArchiveRevealChange,
                                        if (index == 0) Modifier.onSizeChanged { firstHeight = it.height } else Modifier)
                                } }
                                if (threads.isEmpty()) Text(tr(if (ws.nextThreads != null) R.string.ui_you_can_load_earlier_sessions else R.string.ui_no_sessions_yet),
                                    Modifier.onSizeChanged { firstHeight = it.height }.padding(start = ThreadIndent, top = 12.dp, bottom = 12.dp),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                if (open && project.path in all) {
                    items(threads.drop(4), key = { "thread:${it.id}" }) {
                        Box(Modifier.animateItem(fadeInSpec = tween(Motion.EXPAND), placementSpec = tween(Motion.EXPAND, easing = Motion.Standard),
                            fadeOutSpec = tween(Motion.SHORT))) {
                            ProjectThreadRow(ws, it, threadsById, onContinue, onArchive,
                                revealedArchiveThread == it.id, onArchiveRevealChange)
                        }
                    }
                }
                item(key = "project-actions:${project.path}") {
                    val visibility = remember { MutableTransitionState(open) }
                    visibility.targetState = open
                    Disclosure(visibility) {
                        Row(Modifier.fillMaxWidth().padding(start = ThreadIndent - 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (!ws.archived) {
                                TextButton(onClick = { onCreate(project.path) }, enabled = ws.creatingThreadCwd == null && project.path.startsWith('/')) {
                                    if (ws.creatingThreadCwd == project.path) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                    else Icon(WorkbenchIcons.Add, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (ws.creatingThreadCwd == project.path) tr(R.string.ui_creating) else tr(R.string.ui_new_session), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            Spacer(Modifier.weight(1f))
                            if (threads.size > 4) {
                                TextButton(onClick = {
                                    all = if (project.path in all) all - project.path else all + project.path
                                }) {
                                    Text(if (project.path !in all) tr(R.string.ui_view_all) else tr(R.string.ui_collapse_list), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            if (ws.nextThreads != null && (threads.size <= 4 || project.path in all)) {
                                TextButton(onClick = onMore, enabled = !ws.loadingThreads && ws.connection == ConnectionStatus.ONLINE) {
                                    Text(tr(R.string.ui_load_earlier), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
                if (projectIndex < projectEntries.lastIndex) {
                    item(key = "divider:${project.path}") { HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f)) }
                }
            }
            if (ws.nextThreads != null) item(key = "control:more") { TextButton(onClick = onMore, enabled = !ws.loadingThreads && ws.connection == ConnectionStatus.ONLINE, modifier = Modifier.fillMaxWidth()) { Text(tr(R.string.ui_load_more_projects_and_sessions), style = MaterialTheme.typography.bodySmall) } }
        }
    }
}

@Composable private fun ProjectThreadRow(ws: HostWorkspace, thread: ThreadSummary, threadsById: Map<String, ThreadSummary>,
    onContinue: (String) -> Unit, onArchive: (String) -> Unit, archiveRevealed: Boolean,
    onArchiveRevealChange: (String, Boolean) -> Unit, modifier: Modifier = Modifier) {
    val unreadResult = ws.results[thread.id]?.unread == true
    val questions = ws.pendingQuestions.filter { it.request.threadId == thread.id }
    val waiting = ws.approvals.any { it.request.threadId == thread.id }
    val active = ws.results[thread.id]?.status == "inProgress" || thread.status == "active"
    val archiving = thread.id in ws.archivingThreads
    val unavailable = ws.threadProblems[thread.id]?.unavailable == true
    // A completed result that has been read is the normal resting state: it needs no label.
    val status = if (unavailable) null else taskStatus(ws.results[thread.id]?.status, active, waiting, questions.any { it.request.isBlocking })
        ?.takeUnless { it == TaskStatus.COMPLETED && !unreadResult }
    SwipeArchiveRow(enabled = ws.connection == ConnectionStatus.ONLINE && !ws.archived &&
        !thread.archived && !active && !waiting && questions.isEmpty() && !archiving && !unavailable && !ws.observing(thread.id),
        revealed = archiveRevealed, onRevealChange = { onArchiveRevealChange(thread.id, it) },
        onArchive = { onArchive(thread.id) }) {
        Row(Modifier.fillMaxWidth().clickable(enabled = !archiving) {
            if (archiveRevealed) onArchiveRevealChange(thread.id, false) else onContinue(thread.id)
        }.then(modifier).heightIn(min = 48.dp)
            .padding(start = ThreadIndent, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(thread.title.ifBlank { tr(R.string.ui_new_session) }, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                thread.forkSourceId(ws.projectThreads)?.let { sourceId ->
                    val source = threadsById[sourceId] ?: ws.projectThreads[sourceId]
                    val sourceTitle = source?.title?.takeIf { it.isNotBlank() }
                    Text(if (sourceTitle == null) tr(R.string.ui_forked_session) else tr(R.string.ui_forked_from, sourceTitle),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                relativeUpdateTime(thread.updatedAt)?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
            // Status owns one trailing slot. The icon is
            // beside its label so a running spinner never
            // competes with a second status on the left.
            when {
                archiving -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(tr(R.string.ui_archiving), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                }
                unavailable -> Text(tr(R.string.ui_unavailable), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                status == TaskStatus.COMPLETED -> UnreadResultLabel(tr(R.string.ui_new_result))
                // Same order as the project row: glyph, then words.
                status != null -> TaskStatusLabel(status, showLabel = true)
            }
        }
    }

}

/** An unread result is news, not a routine completed state: a blue dot, never a check. */
@Composable private fun UnreadResultLabel(text: String) {
    val tint = accentColor(WorkbenchAccent.BLUE)
    Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(tint))
        Text(text, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1)
    }
}

@Composable fun ProjectWorkspaceMenu(project: ProjectProfile?, selected: WorkspaceTab, hasConversation: Boolean,
    onSelect: (WorkspaceTab) -> Unit, onProjects: () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(project?.name ?: tr(R.string.ui_workspace), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleLarge)
        project?.let { Text(it.path, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.height(12.dp))
        if (project != null) {
            listOf(
                Triple(WorkspaceTab.SESSIONS, if (hasConversation) tr(R.string.ui_return_to_current_session) else tr(R.string.ui_back_to_projects), WorkbenchIcons.ChatBubbleOutline),
                Triple(WorkspaceTab.FILES, tr(R.string.ui_files), WorkbenchIcons.FolderOpen),
                Triple(WorkspaceTab.TERMINAL, tr(R.string.ui_terminal_290), WorkbenchIcons.Terminal),
            ).forEach { (tab, label, icon) ->
                SheetAction(label, icon, selected = selected == tab, enabled = tab == WorkspaceTab.SESSIONS || project.path.startsWith('/')) { onSelect(tab) }
            }
        }
        SheetAction(if (project == null) tr(R.string.ui_choose_project) else tr(R.string.ui_switch_project), WorkbenchIcons.FolderCopy, onClick = onProjects)
        Spacer(Modifier.height(16.dp))
    }
}

@Composable fun SheetAction(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean = false, enabled: Boolean = true, supporting: String? = null, onClick: () -> Unit) {
    Surface(onClick = { onClick() }, enabled = enabled, shape = MaterialTheme.shapes.medium,
        color = androidx.compose.ui.graphics.Color.Transparent) {
        Row(Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.38f).heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal)
                supporting?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (selected) Icon(WorkbenchIcons.Check, tr(R.string.ui_selected), Modifier.size(18.dp))
        }
    }
}

@Composable fun ProjectEditor(initialPath: String, onDismiss: () -> Unit, onSave: (String, String) -> Unit,
    busy: Boolean = false, error: String? = null) {
    var path by rememberSaveable(initialPath) { mutableStateOf(initialPath) }
    var name by rememberSaveable { mutableStateOf("") }
    val saving by rememberUpdatedState(busy)
    WorkbenchBottomSheet(onDismissRequest = { if (!busy) onDismiss() },
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !busy),
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden || !saving })) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(tr(R.string.ui_add_project), style = MaterialTheme.typography.titleLarge)
            Text(tr(R.string.ui_project_directory_hint), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(name, { name = it }, enabled = !busy, modifier = Modifier.fillMaxWidth(), label = { Text(tr(R.string.ui_project_name_optional)) }, leadingIcon = { Icon(WorkbenchIcons.Project, null) }, singleLine = true)
            val trimmedPath = path.trim()
            val invalidPathHint = if (trimmedPath.isNotEmpty() && !trimmedPath.startsWith('/')) tr(R.string.ui_path_must_start_with_slash) else null
            val pathSupporting = error ?: invalidPathHint
            OutlinedTextField(path, { path = it }, enabled = !busy, isError = pathSupporting != null, modifier = Modifier.fillMaxWidth(), label = { Text(tr(R.string.ui_remote_working_directory)) }, leadingIcon = { Icon(WorkbenchIcons.FolderOpen, null) }, placeholder = { Text("/home/user/projects/app") }, singleLine = true,
                supportingText = pathSupporting?.let { { Text(it) } })
            Button(onClick = { onSave(name, path) }, enabled = !busy && path.trim().startsWith('/') && '\n' !in path && '\u0000' !in path,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr(if (busy) R.string.ui_creating else R.string.ui_add_project)) }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable fun ProjectPicker(projects: List<ProjectProfile>, current: String?, onSelect: (String) -> Unit, onAdd: () -> Unit) {
    val duplicateNames = projects.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys
    SelectionList(tr(R.string.ui_choose_project), projects.map { project ->
        SelectionOption(project.path, project.name, detail = project.path.takeIf { project.name in duplicateNames })
    }, current, onSelect, footer = {
        TextButton(onClick = { onAdd() }, modifier = Modifier.padding(horizontal = 12.dp).fillMaxWidth().heightIn(min = 48.dp)) {
            Icon(WorkbenchIcons.Add, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text(tr(R.string.ui_add_project))
        }
    })
}

/** Session titles line up with the project name: 8dp padding + 16dp chevron + 10dp gap. */
private val ThreadIndent = 34.dp

/** Codex reports thread times in Unix seconds; millisecond values are accepted defensively. */
internal fun threadUpdatedMillis(updatedAt: Long): Long? = when {
    updatedAt <= 0 -> null
    updatedAt < 100_000_000_000L -> updatedAt * 1_000
    else -> updatedAt
}

@Composable private fun relativeUpdateTime(updatedAt: Long): String? {
    val millis = threadUpdatedMillis(updatedAt) ?: return null
    // Recomputed on recomposition; list refreshes keep it fresh enough for a hint.
    return android.text.format.DateUtils.getRelativeTimeSpanString(millis, System.currentTimeMillis(),
        android.text.format.DateUtils.MINUTE_IN_MILLIS, android.text.format.DateUtils.FORMAT_ABBREV_RELATIVE).toString()
}

/** "3 sessions · 22 min ago"; a "+" marks a count that more pages could still raise. */
@Composable private fun projectSummary(count: Int, more: Boolean, latest: Long): String {
    if (count == 0) return tr(if (more) R.string.ui_you_can_load_earlier_sessions else R.string.ui_no_sessions_yet)
    val sessions = AppStrings.quantity(R.plurals.ui_project_sessions, count, if (more) "$count+" else "$count")
    return relativeUpdateTime(latest)?.let { "$sessions · $it" } ?: sessions
}
