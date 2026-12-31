package dev.bicycle.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DataObject
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.bicycle.app.R
import dev.bicycle.app.core.DeviceInfo
import dev.bicycle.app.core.UiPrefs
import dev.bicycle.app.pairing.PairingStore
import dev.bicycle.app.permissions.PermissionActions
import dev.bicycle.app.state.ModelCatalog
import dev.bicycle.app.state.ModelSnapshot
import dev.bicycle.app.state.RepoCatalog
import dev.bicycle.app.state.RepoCatalogEntry
import dev.bicycle.app.state.RepoCatalogSnapshot
import dev.bicycle.app.state.RepoSourceOrigin
import dev.bicycle.app.state.SyncTask
import dev.bicycle.app.state.SyncTaskState
import dev.bicycle.app.state.SyncTasks
import dev.bicycle.app.state.WorkerState
import dev.bicycle.app.state.providerBadgeRes
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.ui.components.CompactSearchBar
import dev.bicycle.app.ui.components.EmptyState
import dev.bicycle.app.ui.components.InfoRow
import dev.bicycle.app.ui.components.LeadingIcon
import dev.bicycle.app.ui.components.ModelFamilyLogo
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.StatusDot
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.components.formatBytes
import dev.bicycle.app.ui.components.formatRelativeTime
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.ui.theme.MonoFontFamily
import dev.bicycle.app.worker.WorkerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class RepoFilter(@param:StringRes val labelRes: Int) {
    All(R.string.common_all),
    Chat(R.string.repo_ui_filter_chat),
    Embedding(R.string.repo_ui_filter_embedding),
    Runnable(R.string.repo_ui_filter_runnable),
    PcReady(R.string.repo_ui_pc_cached),
}

private fun repoMatchesFilter(
    item: RepoCatalogEntry,
    filter: RepoFilter,
    phoneRamMb: Long,
): Boolean = when (filter) {
    RepoFilter.All -> true
    RepoFilter.Chat -> !item.isEmbedding
    RepoFilter.Embedding -> item.isEmbedding
    RepoFilter.Runnable -> phoneRamMb <= 0L || item.minRamMb <= 0L || item.minRamMb <= phoneRamMb
    RepoFilter.PcReady -> item.downloadedOnPc
}

internal fun visibleRepoEntries(
    entries: List<RepoCatalogEntry>,
    query: String,
    filter: RepoFilter,
    phoneRamMb: Long,
): List<RepoCatalogEntry> {
    val needle = query.trim()
    return entries.filter { item ->
        repoMatchesFilter(item, filter, phoneRamMb) &&
            (
                needle.isEmpty() ||
                    item.id.contains(needle, ignoreCase = true) ||
                    item.displayName.contains(needle, ignoreCase = true) ||
                    item.family.contains(needle, ignoreCase = true) ||
                    item.quant.contains(needle, ignoreCase = true) ||
                    item.formattedParams.contains(needle, ignoreCase = true)
                )
    }
}

/**
 * 仓库: discover remote catalog models and sync them to this phone. Installed
 * model lifecycle (switch/preload/delete) belongs to 模型; source JSON/URL
 * tooling lives in the source sheet rather than a top-of-page developer card.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RepositoryScreen(
    onOpenModels: () -> Unit = {},
    onOpenConnect: () -> Unit = {},
    onOpenSyncTasks: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val status by WorkerState.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = remember { context.getSystemService(ClipboardManager::class.java) }
    val uiPrefs = remember { UiPrefs(context) }
    val store = remember { PairingStore(context) }
    val phoneRamMb = remember {
        val total = DeviceInfo.totalMemoryBytes(context)
        if (total > 0) total / (1024 * 1024) else 0L
    }
    val routerBase = remember(store.endpoint) { RepoCatalog.deriveRouterHttpBase(store.endpoint) }
    val copyRepoUrlLabel = stringResource(R.string.repo_ui_copy_repo_url)
    val copyRepoJsonLabel = stringResource(R.string.repo_ui_copy_repo_json)

    var catalogSnapshot by remember { mutableStateOf(RepoCatalogSnapshot()) }
    var localDiskModels by remember { mutableStateOf(ModelSnapshot()) }
    var refreshing by remember { mutableStateOf(true) }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(RepoFilter.All) }
    var selectedEntry by remember { mutableStateOf<RepoCatalogEntry?>(null) }
    var showRawJsonSheet by remember { mutableStateOf(false) }
    var showSourceDialog by remember { mutableStateOf(false) }
    var showSourceSheet by remember { mutableStateOf(false) }
    val syncTasks by SyncTasks.tasks.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { SyncTasks.ensureLoaded(context) }

    val entries = remember(catalogSnapshot.entries, status.repo, localDiskModels) {
        RepoCatalog.mergeLiveState(catalogSnapshot.entries, status.repo, localDiskModels)
    }
    val visibleEntries = remember(entries, query, filter, phoneRamMb) {
        visibleRepoEntries(entries, query, filter, phoneRamMb)
    }
    val sourceError = remember(catalogSnapshot.error, status.repo?.error) {
        listOf(catalogSnapshot.error, status.repo?.error.orEmpty())
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString("\n")
    }

    var reloadJob: kotlinx.coroutines.Job? by remember { mutableStateOf(null) }

    fun reload(showIndicator: Boolean = false) {
        if (showIndicator) refreshing = true
        if (WorkerService.running) WorkerService.requestRepoModels()
        reloadJob?.cancel()
        reloadJob = scope.launch {
            val (local, loaded) = withContext(Dispatchers.IO) {
                val disk = ModelCatalog.load(context)
                disk to RepoCatalog.load(context, status.repo, disk)
            }
            localDiskModels = local
            catalogSnapshot = loaded
            refreshing = false
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        reload(showIndicator = catalogSnapshot.entries.isEmpty())
    }
    LaunchedEffect(status.online) {
        if (status.online) WorkerService.requestRepoModels()
    }
    LaunchedEffect(status.sync?.phase) {
        if (status.sync?.phase == "done") reload()
    }

    fun copyText(label: String, text: String) {
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
        UiMessages.show(context.getString(R.string.common_copied_named, label))
    }

    fun requestModelSync(item: RepoCatalogEntry) {
        if (!store.paired) {
            UiMessages.show(context.getString(R.string.repo_ui_pair_pc_first))
            onOpenConnect()
            return
        }
        PermissionActions.requestModelSync(
            context = context,
            modelId = item.id,
            displayName = item.displayName,
            sizeBytes = item.sizeBytes,
        ) {
            UiMessages.show(
                if (item.downloadedOnPc) {
                    context.getString(R.string.repo_ui_sync_queued, item.displayName)
                } else {
                    context.getString(R.string.repo_ui_pc_download_notified, item.displayName)
                },
            )
        }
    }

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = { reload(showIndicator = true) },
        modifier = modifier.fillMaxSize(),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                RepoSourceStrip(
                    snapshot = catalogSnapshot,
                    total = entries.size,
                    pcReady = entries.count { it.downloadedOnPc },
                    installed = entries.count { it.installedOnPhone },
                    onClick = { showSourceSheet = true },
                    onRefresh = { reload(showIndicator = true) },
                    refreshing = refreshing,
                )
            }

            // Single sync card: status.sync and SyncTasks are no longer rendered twice.
            item {
                SyncTasksSummaryCard(
                    tasks = syncTasks,
                    onOpenAll = onOpenSyncTasks,
                    onPause = { WorkerService.pauseSync(context, it) },
                    onResume = { PermissionActions.resumeSync(context, it) },
                )
            }

            if (sourceError.isNotEmpty() && entries.isNotEmpty()) {
                item {
                    SourceErrorStrip(
                        message = sourceError,
                        onClick = { showSourceSheet = true },
                    )
                }
            }

            item {
                CompactSearchBar(
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = stringResource(R.string.repo_ui_search_placeholder),
                )
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RepoFilter.entries.forEach { option ->
                        FilterChip(
                            selected = filter == option,
                            onClick = { filter = option },
                            label = { Text(stringResource(option.labelRes)) },
                        )
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.repo_ui_catalog_models),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (query.isBlank() && filter == RepoFilter.All) {
                            stringResource(R.string.repo_ui_total_count, entries.size)
                        } else {
                            stringResource(R.string.repo_ui_showing_count, visibleEntries.size, entries.size)
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (!refreshing && visibleEntries.isEmpty()) {
                item {
                    RepositoryEmptyState(
                        query = query,
                        filter = filter,
                        entriesEmpty = entries.isEmpty(),
                        unpaired = catalogSnapshot.origin == RepoSourceOrigin.Unpaired,
                        onOpenConnect = onOpenConnect,
                        onConfigureSource = { showSourceDialog = true },
                        onRefresh = { reload(showIndicator = true) },
                        onResetFilter = {
                            filter = RepoFilter.All
                            query = ""
                        },
                    )
                }
            } else {
                items(visibleEntries, key = { it.id }) { item ->
                    RepoModelCard(
                        modifier = Modifier.animateItem(),
                        entry = item,
                        activeOnPhone = status.activeModel == item.id && item.id.isNotEmpty(),
                        task = syncTasks.firstOrNull { it.modelId == item.id },
                        phoneRamMb = phoneRamMb,
                        routerOnline = status.online,
                        onInspect = { selectedEntry = item },
                        onSync = { requestModelSync(item) },
                        onResume = { PermissionActions.resumeSync(context, item.id) },
                        onOpenLocal = onOpenModels,
                        onOpenConnect = onOpenConnect,
                    )
                }
            }

            item { Spacer(Modifier.height(8.dp)) }
        }
    }

    selectedEntry?.let { entry ->
        val liveEntry = entries.firstOrNull { it.id == entry.id } ?: entry
        ModalBottomSheet(
            onDismissRequest = { selectedEntry = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = BicycleThemeTokens.colors.cardSurface,
        ) {
            RepoModelDetailSheetContent(
                entry = liveEntry,
                task = syncTasks.firstOrNull { it.modelId == liveEntry.id },
                activeOnPhone = status.activeModel == liveEntry.id && liveEntry.id.isNotEmpty(),
                routerOnline = status.online,
                routerBase = routerBase,
                phoneRamMb = phoneRamMb,
                onCopy = { label, text -> copyText(label, text) },
                onSync = {
                    requestModelSync(liveEntry)
                },
                onPause = { WorkerService.pauseSync(context, liveEntry.id) },
                onResume = { PermissionActions.resumeSync(context, liveEntry.id) },
                onOpenLocal = {
                    selectedEntry = null
                    onOpenModels()
                },
                onOpenConnect = {
                    selectedEntry = null
                    onOpenConnect()
                },
            )
        }
    }

    if (showSourceSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSourceSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = BicycleThemeTokens.colors.cardSurface,
        ) {
            RepoSourceSheetContent(
                snapshot = catalogSnapshot,
                error = sourceError,
                total = entries.size,
                pcReady = entries.count { it.downloadedOnPc },
                installed = entries.count { it.installedOnPhone },
                loading = refreshing,
                onCopyUrl = { copyText(copyRepoUrlLabel, it) },
                onRefresh = { reload(showIndicator = true) },
                onConfigUrl = {
                    showSourceSheet = false
                    showSourceDialog = true
                },
                onRawJson = {
                    showSourceSheet = false
                    showRawJsonSheet = true
                },
            )
        }
    }

    if (showRawJsonSheet) {
        ModalBottomSheet(
            onDismissRequest = { showRawJsonSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = BicycleThemeTokens.colors.cardSurface,
        ) {
            RawJsonSheetContent(
                snapshot = catalogSnapshot,
                onCopyAll = { copyText(copyRepoJsonLabel, catalogSnapshot.rawJson) },
            )
        }
    }

    if (showSourceDialog) {
        RepoSourceConfigDialog(
            initialUrl = uiPrefs.repoJsonUrl,
            autoRouterUrl = RepoCatalog.deriveRouterModelsUrl(store.endpoint),
            onDismiss = { showSourceDialog = false },
            onSave = { nextUrl ->
                uiPrefs.repoJsonUrl = nextUrl
                showSourceDialog = false
                UiMessages.show(
                    context.getString(
                        if (nextUrl.isEmpty()) R.string.repo_ui_source_restored_auto else R.string.repo_ui_source_updated,
                    ),
                )
                reload(showIndicator = true)
            },
        )
    }
}

@Composable
private fun shortOriginLabel(origin: RepoSourceOrigin): String = when (origin) {
    RepoSourceOrigin.RouterHttp -> stringResource(R.string.repo_ui_origin_router_http)
    RepoSourceOrigin.RouterSession -> stringResource(R.string.repo_ui_origin_router_session)
    RepoSourceOrigin.CustomHttp -> stringResource(R.string.repo_ui_origin_custom_http)
    RepoSourceOrigin.RouterCache -> stringResource(R.string.repo_ui_origin_router_cache)
    RepoSourceOrigin.Unpaired -> stringResource(R.string.repo_ui_origin_unpaired)
}

private fun originTone(origin: RepoSourceOrigin): Tone = when (origin) {
    RepoSourceOrigin.RouterHttp, RepoSourceOrigin.RouterSession -> Tone.Ok
    RepoSourceOrigin.CustomHttp -> Tone.Brand
    RepoSourceOrigin.RouterCache -> Tone.Warn
    RepoSourceOrigin.Unpaired -> Tone.Neutral
}

@Composable
private fun RepoSourceStrip(
    snapshot: RepoCatalogSnapshot,
    total: Int,
    pcReady: Int,
    installed: Int,
    onClick: () -> Unit,
    onRefresh: () -> Unit,
    refreshing: Boolean,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(18.dp)
    val tone = originTone(snapshot.origin)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = tokens.cardSurface,
        border = BorderStroke(1.dp, tokens.cardBorder),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            LeadingIcon(Icons.Filled.DataObject, boxSize = 36.dp, tone = tone)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    if (snapshot.origin != RepoSourceOrigin.Unpaired) {
                        StatusDot(
                            color = when (tone) {
                                Tone.Ok -> tokens.ok
                                Tone.Warn -> tokens.warn
                                else -> MaterialTheme.colorScheme.primary
                            },
                            size = 7.dp,
                        )
                    }
                    Text(
                        shortOriginLabel(snapshot.origin),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    stringResource(R.string.repo_ui_source_summary, total, pcReady, installed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onRefresh,
                enabled = !refreshing,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    Icons.Filled.Refresh,
                    contentDescription = stringResource(R.string.repo_ui_refresh_catalog),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = stringResource(R.string.repo_ui_source_json_settings),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

@Composable
private fun SourceErrorStrip(message: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f))
            .border(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.25f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            Icons.Filled.ErrorOutline,
            contentDescription = null,
            modifier = Modifier.size(17.dp),
            tint = MaterialTheme.colorScheme.error,
        )
        Text(
            message,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            stringResource(R.string.repo_ui_details),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun RepositoryEmptyState(
    query: String,
    filter: RepoFilter,
    entriesEmpty: Boolean,
    unpaired: Boolean,
    onOpenConnect: () -> Unit,
    onConfigureSource: () -> Unit,
    onRefresh: () -> Unit,
    onResetFilter: () -> Unit,
) {
    val filteredEmpty = !entriesEmpty && (query.isNotBlank() || filter != RepoFilter.All)
    EmptyState(
        icon = Icons.Filled.Storefront,
        title = when {
            filteredEmpty -> stringResource(R.string.repo_ui_empty_filtered_title)
            unpaired -> stringResource(R.string.repo_ui_empty_unpaired_title)
            else -> stringResource(R.string.repo_ui_empty_no_catalog_title)
        },
        detail = when {
            filteredEmpty -> stringResource(R.string.repo_ui_empty_filtered_detail)
            unpaired -> stringResource(R.string.repo_ui_empty_unpaired_detail)
            else -> stringResource(R.string.repo_ui_empty_no_catalog_detail)
        },
        action = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    filteredEmpty -> OutlinedButton(onClick = onResetFilter) {
                        Text(stringResource(R.string.repo_ui_reset_filters))
                    }
                    unpaired -> Button(onClick = onOpenConnect, shape = RoundedCornerShape(12.dp)) {
                        Icon(Icons.Filled.Hub, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.repo_ui_go_pairing))
                    }
                    else -> Button(onClick = onRefresh, shape = RoundedCornerShape(12.dp)) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.repo_ui_refetch_catalog))
                    }
                }
                if (!filteredEmpty) {
                    TextButton(onClick = onConfigureSource) {
                        Text(stringResource(R.string.repo_ui_configure_custom_api))
                    }
                }
            }
        },
    )
}

@Composable
private fun RepoModelCard(
    entry: RepoCatalogEntry,
    activeOnPhone: Boolean,
    task: SyncTask?,
    phoneRamMb: Long,
    routerOnline: Boolean,
    onInspect: () -> Unit,
    onSync: () -> Unit,
    onResume: () -> Unit,
    onOpenLocal: () -> Unit,
    onOpenConnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = BicycleThemeTokens.colors
    val pcBusy = entry.pcDownloadState in setOf("queued", "downloading", "verifying")
    val syncingHere =
        task?.state == SyncTaskState.Downloading || task?.state == SyncTaskState.Verifying
    val pcPercent = if (entry.sizeBytes > 0) {
        ((entry.pcReceivedBytes * 100) / entry.sizeBytes).toInt().coerceIn(0, 100)
    } else {
        0
    }

    val (badgeLabel, badgeTone) = when {
        activeOnPhone -> stringResource(R.string.common_running) to Tone.Ok
        task?.state == SyncTaskState.Downloading ->
            stringResource(R.string.repo_ui_badge_syncing, task.percent) to Tone.Brand
        task?.state == SyncTaskState.Verifying -> stringResource(R.string.repo_ui_badge_verifying) to Tone.Brand
        task?.state == SyncTaskState.WaitingPc -> (
            if (pcBusy && pcPercent > 0) {
                stringResource(R.string.repo_ui_badge_pc_percent, pcPercent)
            } else {
                stringResource(R.string.repo_ui_badge_waiting_push)
            }
        ) to Tone.Warn
        task?.state == SyncTaskState.Queued -> stringResource(R.string.repo_ui_badge_queued) to Tone.Brand
        task?.state == SyncTaskState.Paused -> stringResource(R.string.repo_ui_badge_paused) to Tone.Neutral
        task?.state == SyncTaskState.Failed -> stringResource(R.string.repo_ui_badge_sync_failed) to Tone.Error
        entry.installedOnPhone -> stringResource(R.string.common_installed) to Tone.Ok
        pcBusy -> stringResource(R.string.repo_ui_badge_pc_fetching) to Tone.Warn
        entry.pcDownloadState == "failed" -> stringResource(R.string.repo_ui_badge_pc_download_failed) to Tone.Error
        entry.downloadedOnPc -> stringResource(R.string.repo_ui_pc_cached) to Tone.Brand
        else -> stringResource(R.string.repo_ui_badge_cloud_model) to Tone.Neutral
    }

    val ramTight = phoneRamMb > 0L && entry.minRamMb > phoneRamMb
    val errorText = when {
        task?.state == SyncTaskState.Failed && task.error.isNotEmpty() -> task.error
        entry.pcDownloadState == "failed" && entry.pcDownloadError.isNotEmpty() -> entry.pcDownloadError
        else -> ""
    }
    val specLine = listOf(
        stringResource(
            if (entry.isEmbedding) R.string.repo_ui_spec_embedding else R.string.repo_ui_spec_chat,
        ),
        entry.formattedParams,
        entry.quant,
        if (entry.sizeBytes > 0) formatBytes(entry.sizeBytes) else "",
    ).filter { it.isNotEmpty() }.joinToString(" · ")
    val footnote = when {
        errorText.isNotEmpty() -> ""
        ramTight -> stringResource(
            R.string.repo_ui_footnote_ram_tight,
            formatBytes(entry.minRamMb * 1024L * 1024L),
        )
        entry.license.isNotEmpty() -> stringResource(R.string.repo_ui_footnote_license, entry.license)
        entry.downloadedOnPc -> stringResource(R.string.repo_ui_footnote_pc_lan)
        else -> stringResource(R.string.repo_ui_footnote_view_specs)
    }

    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onInspect),
        shape = shape,
        color = tokens.cardSurface,
        border = BorderStroke(
            width = if (activeOnPhone || syncingHere) 1.5.dp else 1.dp,
            color = when {
                activeOnPhone -> tokens.okBorder
                syncingHere -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                else -> tokens.cardBorder
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                ModelFamilyLogo(
                    modelId = entry.id,
                    logo = entry.logo,
                    family = entry.family,
                    size = 42.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        entry.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        specLine,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                StatusChip(badgeLabel, badgeTone, withDot = activeOnPhone || syncingHere)
            }

            if (syncingHere || task?.state == SyncTaskState.WaitingPc && pcPercent > 0 || (pcBusy && task == null)) {
                val progress = when {
                    syncingHere -> (task?.percent ?: 0) / 100f
                    pcPercent > 0 -> pcPercent / 100f
                    else -> 0f
                }
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(50)),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }

            when {
                errorText.isNotEmpty() -> Text(
                    errorText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                footnote.isNotEmpty() -> Text(
                    footnote,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (ramTight) tokens.warn else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    entry.id,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                RepoCardAction(
                    entry = entry,
                    task = task,
                    pcBusy = pcBusy,
                    syncingHere = syncingHere,
                    onSync = onSync,
                    onResume = onResume,
                    onOpenLocal = onOpenLocal,
                    onOpenConnect = onOpenConnect,
                    routerOnline = routerOnline,
                )
            }
        }
    }
}

@Composable
private fun RepoCardAction(
    entry: RepoCatalogEntry,
    task: SyncTask?,
    pcBusy: Boolean,
    syncingHere: Boolean,
    onSync: () -> Unit,
    onResume: () -> Unit,
    onOpenLocal: () -> Unit,
    onOpenConnect: () -> Unit,
    routerOnline: Boolean,
) {
    val compactPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp)
    val textStyle = MaterialTheme.typography.labelMedium

    when {
        entry.installedOnPhone -> OutlinedButton(
            onClick = onOpenLocal,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(14.dp), tint = BicycleThemeTokens.colors.ok)
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.repo_ui_action_manage_local), style = textStyle)
        }
        syncingHere -> FilledTonalButton(
            onClick = {},
            enabled = false,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(5.dp))
            Text(stringResource(R.string.repo_ui_action_syncing), style = textStyle)
        }
        task?.state == SyncTaskState.WaitingPc -> FilledTonalButton(
            onClick = {},
            enabled = false,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            Text(
                stringResource(
                    if (pcBusy) R.string.repo_ui_action_pc_downloading else R.string.repo_ui_action_waiting_push,
                ),
                style = textStyle,
            )
        }
        task?.state == SyncTaskState.Queued -> FilledTonalButton(
            onClick = {},
            enabled = false,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            Text(stringResource(R.string.repo_ui_action_queued), style = textStyle)
        }
        task?.state == SyncTaskState.Paused -> FilledTonalButton(
            onClick = onResume,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(3.dp))
            Text(stringResource(R.string.common_continue), style = textStyle)
        }
        task?.state == SyncTaskState.Failed -> FilledTonalButton(
            onClick = onResume,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.common_retry), style = textStyle)
        }
        pcBusy -> FilledTonalButton(
            onClick = onSync,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            Text(stringResource(R.string.repo_ui_action_queue_sync), style = textStyle)
        }
        entry.downloadedOnPc -> Button(
            onClick = onSync,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.repo_ui_action_sync_to_device), style = textStyle)
        }
        routerOnline -> Button(
            onClick = onSync,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.repo_ui_action_fetch_and_sync), style = textStyle)
        }
        else -> OutlinedButton(
            onClick = onOpenConnect,
            shape = RoundedCornerShape(10.dp),
            contentPadding = compactPadding,
        ) {
            Text(stringResource(R.string.repo_ui_action_connect_to_sync), style = textStyle)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RepoModelDetailSheetContent(
    entry: RepoCatalogEntry,
    task: SyncTask?,
    activeOnPhone: Boolean,
    routerOnline: Boolean,
    routerBase: String,
    phoneRamMb: Long,
    onCopy: (String, String) -> Unit,
    onSync: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onOpenLocal: () -> Unit,
    onOpenConnect: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    var showEntryJson by remember(entry.id) { mutableStateOf(false) }
    val pcBusy = entry.pcDownloadState in setOf("queued", "downloading", "verifying")
    val modelIdLabel = stringResource(R.string.repo_ui_info_model_id)
    val downloadLinkLabel = stringResource(R.string.repo_ui_copy_source_link)
    val modelJsonLabel = stringResource(R.string.repo_ui_copy_model_json)

    ModalBottomSheetContentColumn {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ModelFamilyLogo(modelId = entry.id, logo = entry.logo, family = entry.family, size = 48.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(entry.displayName, style = MaterialTheme.typography.titleLarge)
                Text(
                    entry.id,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusChip(
                        text = when {
                            activeOnPhone -> stringResource(R.string.repo_ui_detail_active_on_phone)
                            entry.installedOnPhone -> stringResource(R.string.repo_ui_detail_installed_on_phone)
                            entry.downloadedOnPc -> stringResource(R.string.repo_ui_pc_cached)
                            else -> stringResource(R.string.repo_ui_detail_not_downloaded)
                        },
                        tone = when {
                            activeOnPhone || entry.installedOnPhone -> Tone.Ok
                            entry.downloadedOnPc -> Tone.Brand
                            else -> Tone.Neutral
                        },
                    )
                    if (entry.isEmbedding) StatusChip(stringResource(R.string.repo_ui_embedding_model), Tone.Brand)
                }
            }
        }

        when {
            entry.installedOnPhone -> Button(
                onClick = onOpenLocal,
                modifier = Modifier.fillMaxWidth().height(44.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.repo_ui_open_local_models))
            }
            task != null && task.state in setOf(SyncTaskState.Downloading, SyncTaskState.Verifying) -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinearProgressIndicator(
                        progress = { task.percent / 100f },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(
                                R.string.repo_ui_progress_detail,
                                stringResource(task.state.labelRes),
                                task.percent,
                                formatBytes(task.receivedBytes),
                                formatBytes(task.totalBytes),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = onPause) { Text(stringResource(R.string.common_pause)) }
                    }
                }
            }
            task != null && task.state in setOf(SyncTaskState.WaitingPc, SyncTaskState.Queued) -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (task.state == SyncTaskState.WaitingPc && task.totalBytes > 0 && task.pcReceivedBytes > 0) {
                        LinearProgressIndicator(
                            progress = { task.pcPercent / 100f },
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)),
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (task.state == SyncTaskState.WaitingPc && task.pcReceivedBytes > 0) {
                                stringResource(
                                    R.string.repo_ui_progress_waiting_phone,
                                    task.pcPercent,
                                    formatBytes(task.pcReceivedBytes),
                                    formatBytes(task.totalBytes),
                                )
                            } else {
                                stringResource(task.state.labelRes)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = onPause) { Text(stringResource(R.string.repo_ui_action_cancel_queued)) }
                    }
                }
            }
            task?.state == SyncTaskState.Paused -> Button(
                onClick = onResume,
                modifier = Modifier.fillMaxWidth().height(44.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.repo_ui_action_resume_sync))
            }
            task?.state == SyncTaskState.Failed -> Button(
                onClick = onResume,
                modifier = Modifier.fillMaxWidth().height(44.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.repo_ui_action_retry_sync))
            }
            routerOnline -> Button(
                onClick = onSync,
                modifier = Modifier.fillMaxWidth().height(44.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    stringResource(
                        if (entry.downloadedOnPc) {
                            R.string.repo_ui_action_sync_lan_now
                        } else {
                            R.string.repo_ui_action_notify_pc_sync
                        },
                    ),
                )
            }
            else -> OutlinedButton(
                onClick = onOpenConnect,
                modifier = Modifier.fillMaxWidth().height(44.dp),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Filled.Hub, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.repo_ui_action_connect_to_sync_model))
            }
        }

        if (task?.state == SyncTaskState.Failed && task.error.isNotEmpty()) {
            Text(task.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        Text(stringResource(R.string.repo_ui_detail_specs), style = MaterialTheme.typography.titleSmall)
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = tokens.cardSurfaceSubtle,
            border = BorderStroke(1.dp, tokens.cardBorder),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                InfoRow(modelIdLabel, entry.id, mono = true, onCopy = { onCopy(modelIdLabel, entry.id) })
                if (entry.file.isNotEmpty()) InfoRow(stringResource(R.string.repo_ui_info_weights_file), entry.file, mono = true)
                if (entry.sizeBytes > 0) InfoRow(stringResource(R.string.repo_ui_info_file_size), formatBytes(entry.sizeBytes), mono = true)
                if (entry.formattedParams.isNotEmpty()) InfoRow(stringResource(R.string.repo_ui_info_params), entry.formattedParams, mono = true)
                if (entry.quant.isNotEmpty()) InfoRow(stringResource(R.string.repo_ui_info_quant), entry.quant, mono = true)
                if (entry.nCtxMax > 0) {
                    val ctxText = if (entry.nCtxDefault > 0) {
                        stringResource(R.string.repo_ui_info_ctx_default_max, entry.nCtxDefault, entry.nCtxMax)
                    } else {
                        stringResource(R.string.repo_ui_info_ctx_max, entry.nCtxMax)
                    }
                    InfoRow(stringResource(R.string.repo_ui_info_context_window), ctxText, mono = true)
                }
                if (entry.minRamMb > 0) {
                    val fits = phoneRamMb <= 0L || entry.minRamMb <= phoneRamMb
                    val ramBytes = formatBytes(entry.minRamMb * 1024L * 1024L)
                    InfoRow(
                        label = stringResource(R.string.repo_ui_info_min_ram),
                        value = stringResource(
                            if (fits) R.string.repo_ui_info_ram_ok else R.string.repo_ui_info_ram_exceeds,
                            ramBytes,
                        ),
                        valueColor = if (!fits) tokens.warn else tokens.ok,
                    )
                }
                if (entry.chatTemplate.isNotEmpty()) InfoRow(stringResource(R.string.repo_ui_info_chat_template), entry.chatTemplate, mono = true)
                if (entry.license.isNotEmpty()) InfoRow(stringResource(R.string.repo_ui_info_license), entry.license, mono = true)
                if (entry.sha256.isNotEmpty()) {
                    InfoRow("SHA-256", entry.sha256.take(16) + "…", mono = true, onCopy = { onCopy("SHA-256", entry.sha256) })
                }
                if (pcBusy) {
                    val pcProgress = if (entry.sizeBytes > 0) {
                        ((entry.pcReceivedBytes * 100) / entry.sizeBytes).coerceIn(0, 100)
                    } else {
                        0
                    }
                    InfoRow(stringResource(R.string.repo_ui_info_pc_progress), "$pcProgress%", mono = true)
                }
            }
        }

        val allSources = remember(entry.sources, entry.downloadPath, entry.file, routerBase) {
            RepoCatalog.sourcesWithRouter(entry, routerBase)
        }
        if (allSources.isNotEmpty()) {
            Text(stringResource(R.string.repo_ui_sources_title, allSources.size), style = MaterialTheme.typography.titleSmall)
            allSources.forEach { src ->
                val srcShape = RoundedCornerShape(12.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(srcShape)
                        .background(tokens.cardSurfaceSubtle)
                        .border(1.dp, tokens.cardBorder, srcShape)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            StatusChip(stringResource(src.providerBadgeRes()), Tone.Brand)
                            Text(
                                stringResource(R.string.repo_ui_source_priority, src.priority),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            src.url,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = { onCopy(downloadLinkLabel, src.url) }, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Filled.ContentCopy,
                            contentDescription = stringResource(R.string.repo_ui_copy_download_link),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        if (entry.rawJson.isNotBlank()) {
            HorizontalDivider(color = tokens.cardBorder)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.repo_ui_entry_raw_json),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onCopy(modelJsonLabel, entry.rawJson) }) {
                    Text(stringResource(R.string.common_copy))
                }
                TextButton(onClick = { showEntryJson = !showEntryJson }) {
                    Text(stringResource(if (showEntryJson) R.string.common_collapse else R.string.common_expand))
                }
            }
            if (showEntryJson) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(tokens.cardSurfaceSubtle)
                        .border(1.dp, tokens.cardBorder, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                ) {
                    SelectionContainer {
                        Text(entry.rawJson, style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily))
                    }
                }
            }
        }

        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun ModalBottomSheetContentColumn(content: @Composable () -> Unit) {
    // Shared scroll container for repository bottom sheets.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        content()
    }
}

@Composable
private fun RepoSourceSheetContent(
    snapshot: RepoCatalogSnapshot,
    error: String,
    total: Int,
    pcReady: Int,
    installed: Int,
    loading: Boolean,
    onCopyUrl: (String) -> Unit,
    onRefresh: () -> Unit,
    onConfigUrl: () -> Unit,
    onRawJson: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.repo_ui_source_sheet_title), style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(R.string.repo_ui_source_sheet_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatusChip(shortOriginLabel(snapshot.origin), originTone(snapshot.origin))
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = tokens.cardSurfaceSubtle,
            border = BorderStroke(1.dp, tokens.cardBorder),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (snapshot.sourceUrl.isNotEmpty()) {
                    InfoRow(
                        stringResource(R.string.repo_ui_info_api_url),
                        snapshot.sourceUrl,
                        mono = true,
                        onCopy = { onCopyUrl(snapshot.sourceUrl) },
                    )
                }
                InfoRow(stringResource(R.string.repo_ui_catalog_models), stringResource(R.string.repo_ui_count_value, total), mono = true)
                InfoRow(stringResource(R.string.repo_ui_pc_cached), stringResource(R.string.repo_ui_count_value, pcReady), mono = true)
                InfoRow(
                    stringResource(R.string.repo_ui_detail_installed_on_phone),
                    stringResource(R.string.repo_ui_count_value, installed),
                    mono = true,
                )
                if (snapshot.fetchedAtMs > 0) {
                    InfoRow(
                        stringResource(R.string.repo_ui_info_last_fetched),
                        formatRelativeTime(snapshot.fetchedAtMs / 1000),
                    )
                }
            }
        }

        if (error.isNotEmpty()) {
            Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        Button(
            onClick = onRefresh,
            enabled = !loading,
            modifier = Modifier.fillMaxWidth().height(44.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.repo_ui_refresh_catalog))
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = onConfigUrl,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.repo_ui_configure_api))
            }
            OutlinedButton(
                onClick = onRawJson,
                enabled = snapshot.rawJson.isNotBlank(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Filled.Code, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.repo_ui_raw_json))
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun RawJsonSheetContent(
    snapshot: RepoCatalogSnapshot,
    onCopyAll: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.repo_ui_raw_json_sheet_title), style = MaterialTheme.typography.titleLarge)
                Text(
                    "${shortOriginLabel(snapshot.origin)} · ${snapshot.sourceUrl}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            FilledTonalButton(onClick = onCopyAll, shape = RoundedCornerShape(10.dp)) {
                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.repo_ui_copy_all))
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 260.dp, max = 480.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(tokens.cardSurfaceSubtle)
                .border(1.dp, tokens.cardBorder, RoundedCornerShape(14.dp))
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
        ) {
            SelectionContainer {
                Text(
                    snapshot.rawJson,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun RepoSourceConfigDialog(
    initialUrl: String,
    autoRouterUrl: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var urlDraft by rememberSaveable { mutableStateOf(initialUrl) }
    val tokens = BicycleThemeTokens.colors

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = tokens.cardSurface,
        title = { Text(stringResource(R.string.repo_ui_config_dialog_title), style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    stringResource(R.string.repo_ui_config_dialog_text),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = urlDraft,
                    onValueChange = { urlDraft = it },
                    label = { Text(stringResource(R.string.repo_ui_config_url_label)) },
                    placeholder = { Text(autoRouterUrl.ifEmpty { "http://192.168.1.10:8443/models" }) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onSave(urlDraft.trim()) }),
                    trailingIcon = {
                        if (urlDraft.isNotEmpty()) {
                            IconButton(onClick = { urlDraft = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.repo_ui_clear_to_auto))
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (autoRouterUrl.isNotEmpty()) {
                    Text(
                        stringResource(R.string.repo_ui_auto_derived, autoRouterUrl),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(urlDraft.trim()) }) { Text(stringResource(R.string.repo_ui_save_and_refresh)) }
        },
        dismissButton = {
            Row {
                if (urlDraft.isNotEmpty()) {
                    TextButton(onClick = { onSave("") }) { Text(stringResource(R.string.repo_ui_restore_auto)) }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
            }
        },
    )
}
