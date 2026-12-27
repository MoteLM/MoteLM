package dev.bicycle.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.bicycle.app.R
import dev.bicycle.app.core.EnginePrefs
import dev.bicycle.app.permissions.PermissionActions
import dev.bicycle.app.state.LocalModel
import dev.bicycle.app.state.ModelCatalog
import dev.bicycle.app.state.ModelSnapshot
import dev.bicycle.app.state.RepoCatalog
import dev.bicycle.app.state.RepoCatalogEntry
import dev.bicycle.app.state.WorkerState
import dev.bicycle.app.state.profileOf
import dev.bicycle.app.state.userMessage
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.ui.components.CompactSearchBar
import dev.bicycle.app.ui.components.ConfirmDialog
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

internal enum class LocalModelScope(@param:StringRes val labelRes: Int) {
    All(R.string.common_all),
    Installed(R.string.common_installed),
    Unready(R.string.common_not_ready),
}

internal enum class LocalModelOrder(@param:StringRes val labelRes: Int) {
    Recent(R.string.models_order_recent),
    Size(R.string.models_order_size),
    Name(R.string.models_order_name),
}

internal fun visibleLocalModels(
    models: List<LocalModel>,
    catalogMeta: Map<String, RepoCatalogEntry>,
    activeModel: String,
    defaultModel: String,
    query: String,
    scope: LocalModelScope,
    order: LocalModelOrder,
    context: Context? = null,
): List<LocalModel> {
    val needle = query.trim()
    val filtered = models.filter { model ->
        val matchesScope = when (scope) {
            LocalModelScope.All -> true
            LocalModelScope.Installed -> model.installed
            LocalModelScope.Unready -> !model.installed
        }
        if (!matchesScope) return@filter false
        if (needle.isEmpty()) return@filter true
        val profile = profileOf(model.id)
        val spec = catalogMeta[model.id]
        val familyNote = profile.familyNoteRes?.let { context?.getString(it) }.orEmpty()
        model.id.contains(needle, ignoreCase = true) ||
            profile.displayName.contains(needle, ignoreCase = true) ||
            spec?.displayName?.contains(needle, ignoreCase = true) == true ||
            profile.quant.contains(needle, ignoreCase = true) ||
            spec?.quant?.contains(needle, ignoreCase = true) == true ||
            familyNote.contains(needle, ignoreCase = true)
    }
    return when (order) {
        LocalModelOrder.Recent -> filtered.sortedWith(
            compareByDescending<LocalModel> { it.id == activeModel }
                .thenByDescending { it.id == defaultModel }
                .thenByDescending { it.lastUsed },
        )
        LocalModelOrder.Size -> filtered.sortedByDescending { it.sizeBytes }
        LocalModelOrder.Name -> filtered.sortedBy {
            (catalogMeta[it.id]?.displayName?.ifEmpty { null } ?: profileOf(it.id).displayName).lowercase()
        }
    }
}

private fun localDisplayName(modelId: String, meta: RepoCatalogEntry?): String =
    meta?.displayName?.ifEmpty { null } ?: profileOf(modelId).displayName

/**
 * 模型: local runtime status and installed GGUF models only. Remote discovery
 * and download queues live in 仓库; storage paths & quota details stay in 存储.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelsScreen(
    onOpenRepo: () -> Unit = {},
    onOpenTuning: () -> Unit = {},
    onOpenStorage: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val status by WorkerState.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val clipboard = remember { context.getSystemService(ClipboardManager::class.java) }

    var snapshot by remember { mutableStateOf(ModelSnapshot()) }
    var catalogMeta by remember { mutableStateOf<Map<String, RepoCatalogEntry>>(emptyMap()) }
    var refreshing by remember { mutableStateOf(true) }
    var query by rememberSaveable { mutableStateOf("") }
    var scopeFilter by rememberSaveable { mutableStateOf(LocalModelScope.All) }
    var sortOrder by rememberSaveable { mutableStateOf(LocalModelOrder.Recent) }
    var showSortMenu by remember { mutableStateOf(false) }
    val prefs = remember { EnginePrefs(context) }
    var defaultModel by remember { mutableStateOf(prefs.defaultModel) }
    var selectedModel by remember { mutableStateOf<LocalModel?>(null) }
    var pendingDelete by remember { mutableStateOf<LocalModel?>(null) }
    var deleting by remember { mutableStateOf(false) }

    val activeModel = status.activeModel.ifEmpty { snapshot.activeModel.orEmpty() }
    val switchingModel = status.switchingModel
    val syncInFlight = status.sync?.phase in setOf("downloading", "verifying")
    val visibleModels = remember(
        snapshot.models, catalogMeta, activeModel, defaultModel, query, scopeFilter, sortOrder, context,
    ) {
        visibleLocalModels(
            models = snapshot.models,
            catalogMeta = catalogMeta,
            activeModel = activeModel,
            defaultModel = defaultModel,
            query = query,
            scope = scopeFilter,
            order = sortOrder,
            context = context,
        )
    }
    val installedCount = snapshot.models.count { it.installed }
    val unreadyCount = snapshot.models.size - installedCount

    var reloadJob: kotlinx.coroutines.Job? by remember { mutableStateOf(null) }

    fun reload(showIndicator: Boolean = false) {
        if (showIndicator) refreshing = true
        reloadJob?.cancel()
        reloadJob = scope.launch {
            val (next, meta) = withContext(Dispatchers.IO) {
                ModelCatalog.load(context) to RepoCatalog.loadCachedMetadataMap(context)
            }
            snapshot = next
            catalogMeta = meta
            refreshing = false
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        defaultModel = prefs.defaultModel
        reload(showIndicator = snapshot.models.isEmpty())
    }
    LaunchedEffect(status.sync?.phase, status.serviceRunning, status.activeModel) { reload() }
    LaunchedEffect(status.switchingModel) {
        if (status.switchingModel.isEmpty()) defaultModel = prefs.defaultModel
        reload()
    }

    fun copyModelId(modelId: String) {
        clipboard?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.models_clip_model_id), modelId))
        UiMessages.show(context.getString(R.string.models_copied_model_id, modelId))
    }

    fun switchTo(model: LocalModel) {
        if (status.generating) {
            UiMessages.show(context.getString(R.string.models_generating_cannot_switch))
            return
        }
        PermissionActions.switchModel(context, model.id)
    }

    fun toggleDefault(model: LocalModel) {
        val next = if (defaultModel == model.id) "" else model.id
        prefs.defaultModel = next
        defaultModel = next
        if (WorkerService.running) PermissionActions.restartService(context)
        UiMessages.show(
            when {
                next.isEmpty() -> context.getString(R.string.models_preload_cleared)
                WorkerService.running -> context.getString(R.string.models_preload_set_restarting, next)
                else -> context.getString(R.string.models_preload_set_next_start, next)
            },
        )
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
                RuntimeHero(
                    activeModelId = activeModel,
                    activeSpec = catalogMeta[activeModel],
                    activeSizeBytes = snapshot.models.firstOrNull { it.id == activeModel }?.sizeBytes ?: 0L,
                    defaultLabel = defaultModel.takeIf { it.isNotEmpty() }?.let {
                        localDisplayName(it, catalogMeta[it])
                    }.orEmpty(),
                    switchingModel = switchingModel,
                    serviceRunning = status.serviceRunning,
                    generating = status.generating,
                    onOpenTuning = onOpenTuning,
                )
            }

            item {
                StorageStrip(
                    used = snapshot.usedBytes,
                    free = snapshot.freeBytes,
                    quota = snapshot.quotaBytes,
                    installed = installedCount,
                    onClick = onOpenStorage,
                )
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, start = 2.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.models_section_local), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "${visibleModels.size}/${snapshot.models.size}",
                        style = MaterialTheme.typography.labelMedium.copy(fontFamily = MonoFontFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Box {
                        IconButton(onClick = { showSortMenu = true }, modifier = Modifier.size(32.dp)) {
                            Icon(
                                Icons.AutoMirrored.Filled.Sort,
                                contentDescription = stringResource(R.string.models_sort_by, stringResource(sortOrder.labelRes)),
                                modifier = Modifier.size(19.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                            LocalModelOrder.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(option.labelRes)) },
                                    trailingIcon = {
                                        if (sortOrder == option) {
                                            Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                                        }
                                    },
                                    onClick = {
                                        sortOrder = option
                                        showSortMenu = false
                                    },
                                )
                            }
                        }
                    }
                }
            }

            item {
                CompactSearchBar(
                    query = query,
                    onQueryChange = { query = it },
                    placeholder = stringResource(R.string.models_search_placeholder),
                )
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LocalModelScope.entries.forEach { tab ->
                        val count = when (tab) {
                            LocalModelScope.All -> snapshot.models.size
                            LocalModelScope.Installed -> installedCount
                            LocalModelScope.Unready -> unreadyCount
                        }
                        FilterChip(
                            selected = scopeFilter == tab,
                            onClick = { scopeFilter = tab },
                            label = {
                                val tabLabel = stringResource(tab.labelRes)
                                Text(if (count > 0) "$tabLabel $count" else tabLabel)
                            },
                        )
                    }
                }
            }

            if (!refreshing && visibleModels.isEmpty()) {
                item {
                    EmptyState(
                        icon = Icons.Filled.Memory,
                        title = when {
                            query.isNotBlank() -> stringResource(R.string.models_empty_no_match_title)
                            scopeFilter == LocalModelScope.Unready -> stringResource(R.string.models_empty_unready_title)
                            else -> stringResource(R.string.models_empty_installed_title)
                        },
                        detail = if (query.isNotBlank()) {
                            stringResource(R.string.models_empty_match_detail)
                        } else {
                            stringResource(R.string.models_empty_installed_detail)
                        },
                        action = {
                            if (query.isNotBlank()) {
                                OutlinedButton(onClick = { query = "" }) { Text(stringResource(R.string.common_clear_search)) }
                            } else {
                                Button(onClick = onOpenRepo, shape = RoundedCornerShape(12.dp)) {
                                    Icon(Icons.Filled.Storefront, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.models_browse_repo))
                                }
                            }
                        },
                    )
                }
            } else {
                items(visibleModels, key = { it.id }) { model ->
                    val active = model.id == activeModel
                    val modelSyncing = model.state == "syncing" ||
                        (status.sync?.modelId == model.id && syncInFlight)
                    LocalModelCard(
                        modifier = Modifier.animateItem(),
                        model = model,
                        displayName = localDisplayName(model.id, catalogMeta[model.id]),
                        quant = catalogMeta[model.id]?.quant?.ifEmpty { null } ?: profileOf(model.id).quant,
                        paramsText = catalogMeta[model.id]?.formattedParams.orEmpty(),
                        active = active,
                        isDefault = model.id == defaultModel,
                        switching = switchingModel == model.id,
                        syncInFlight = modelSyncing,
                        switchEnabled = switchingModel.isEmpty() && !status.generating && !syncInFlight,
                        onOpenDetail = { selectedModel = model },
                        onSwitch = { switchTo(model) },
                    )
                }
            }

            item { Spacer(Modifier.height(8.dp)) }
        }
    }

    selectedModel?.let { model ->
        LocalModelDetailSheet(
            model = model,
            catalogSpec = catalogMeta[model.id],
            active = model.id == activeModel,
            isDefault = model.id == defaultModel,
            switching = switchingModel == model.id,
            switchEnabled = switchingModel.isEmpty() && !status.generating && !(status.sync?.phase in setOf("downloading", "verifying")),
            canDelete = model.id != activeModel &&
                model.id != switchingModel &&
                switchingModel.isEmpty() &&
                !(status.sync?.modelId == model.id && syncInFlight) &&
                !deleting,
            onDismiss = { selectedModel = null },
            onSwitch = {
                selectedModel = null
                switchTo(model)
            },
            onToggleDefault = { toggleDefault(model) },
            onCopyId = { copyModelId(model.id) },
            onOpenTuning = {
                selectedModel = null
                onOpenTuning()
            },
            onOpenRepo = {
                selectedModel = null
                onOpenRepo()
            },
            onDelete = {
                selectedModel = null
                pendingDelete = model
            },
        )
    }

    pendingDelete?.let { model ->
        val displayTitle = localDisplayName(model.id, catalogMeta[model.id])
        ConfirmDialog(
            title = stringResource(R.string.models_delete_dialog_title),
            text = stringResource(
                R.string.models_delete_dialog_text,
                displayTitle,
                formatBytes(model.sizeBytes),
            ),
            confirmLabel = if (deleting) stringResource(R.string.models_deleting) else stringResource(R.string.models_confirm_delete),
            dismissLabel = stringResource(R.string.common_cancel),
            destructive = true,
            onDismiss = { if (!deleting) pendingDelete = null },
            onConfirm = {
                if (!deleting) {
                    deleting = true
                    val wasDefault = prefs.defaultModel == model.id
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            WorkerService.deleteLocalModel(context, model.id)
                        }
                        deleting = false
                        pendingDelete = null
                        if (result.ok) {
                            if (wasDefault) {
                                prefs.defaultModel = ""
                                defaultModel = ""
                            }
                            UiMessages.show(
                                if (wasDefault && WorkerService.running) context.getString(R.string.models_deleted_cleared_preload)
                                else context.getString(R.string.models_deleted_named, displayTitle),
                            )
                            if (wasDefault && WorkerService.running) PermissionActions.restartService(context)
                        } else {
                            UiMessages.show(result.userMessage(context))
                        }
                        reload()
                    }
                }
            },
        )
    }
}

@Composable
private fun RuntimeHero(
    activeModelId: String,
    activeSpec: RepoCatalogEntry?,
    activeSizeBytes: Long,
    defaultLabel: String,
    switchingModel: String,
    serviceRunning: Boolean,
    generating: Boolean,
    onOpenTuning: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(20.dp)
    val hasActive = activeModelId.isNotEmpty()
    val profile = remember(activeModelId) { if (activeModelId.isEmpty()) null else profileOf(activeModelId) }
    val title = if (hasActive) {
        activeSpec?.displayName?.ifEmpty { null } ?: profile?.displayName.orEmpty()
    } else {
        stringResource(R.string.models_no_model_loaded)
    }
    val quant = activeSpec?.quant?.ifEmpty { null } ?: profile?.quant.orEmpty()
    val detail = if (hasActive) {
        listOf(quant, activeSpec?.formattedParams.orEmpty(), if (activeSizeBytes > 0) formatBytes(activeSizeBytes) else "")
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
            .ifEmpty { activeModelId }
    } else {
        if (serviceRunning) stringResource(R.string.models_pick_installed_hint) else stringResource(R.string.models_start_service_hint)
    }

    val (stateLabel, stateTone) = when {
        switchingModel.isNotEmpty() -> stringResource(R.string.models_state_switching) to Tone.Warn
        hasActive && generating -> stringResource(R.string.models_state_generating) to Tone.Ok
        hasActive -> stringResource(R.string.common_running) to Tone.Ok
        serviceRunning -> stringResource(R.string.models_state_idle) to Tone.Brand
        else -> stringResource(R.string.models_state_service_stopped) to Tone.Neutral
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = tokens.cardSurface,
        border = BorderStroke(1.dp, if (hasActive) tokens.okBorder else tokens.cardBorder),
    ) {
        Column(
            modifier = Modifier
                .background(
                    Brush.linearGradient(
                        listOf(
                            tokens.heroGradientStart.copy(alpha = 0.8f),
                            tokens.heroGradientEnd.copy(alpha = 0.8f),
                            tokens.cardSurface,
                        ),
                    ),
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(
                    color = when (stateTone) {
                        Tone.Ok -> tokens.ok
                        Tone.Warn -> tokens.warn
                        Tone.Brand -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    size = 7.dp,
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    stateLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onOpenTuning,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Icon(Icons.Filled.Tune, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.models_tuning_button), style = MaterialTheme.typography.labelMedium)
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (hasActive) {
                    ModelFamilyLogo(
                        modelId = activeModelId,
                        logo = activeSpec?.logo.orEmpty(),
                        family = activeSpec?.family.orEmpty(),
                        size = 50.dp,
                    )
                } else {
                    LeadingIcon(Icons.Filled.Memory, boxSize = 50.dp, tone = Tone.Neutral)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(tokens.cardSurface.copy(alpha = 0.78f))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    if (defaultLabel.isNotEmpty()) Icons.Filled.Star else Icons.Filled.StarBorder,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = if (defaultLabel.isNotEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (defaultLabel.isNotEmpty()) {
                        stringResource(R.string.models_preload_active, defaultLabel)
                    } else {
                        stringResource(R.string.models_preload_none)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StorageStrip(
    used: Long,
    free: Long,
    quota: Long,
    installed: Int,
    onClick: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(16.dp)
    val ratio = if (quota <= 0) 0f else (used.toFloat() / quota).coerceIn(0f, 1f)
    val percent = (ratio * 100).toInt()
    val remaining = (quota - used).coerceAtLeast(0)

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
            LeadingIcon(
                Icons.Filled.Storage,
                boxSize = 36.dp,
                tone = if (percent >= 85) Tone.Warn else Tone.Brand,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.models_storage_quota),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${formatBytes(used)} / ${formatBytes(quota)}",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                LinearProgressIndicator(
                    progress = { ratio },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(50)),
                    color = if (percent >= 85) tokens.warn else MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
                Text(
                    stringResource(
                        R.string.models_storage_summary,
                        installed,
                        formatBytes(remaining),
                        formatBytes(free),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = stringResource(R.string.models_storage_details),
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

@Composable
private fun LocalModelCard(
    model: LocalModel,
    displayName: String,
    quant: String,
    paramsText: String,
    active: Boolean,
    isDefault: Boolean,
    switching: Boolean,
    syncInFlight: Boolean,
    switchEnabled: Boolean,
    onOpenDetail: () -> Unit,
    onSwitch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(18.dp)
    val specLine = listOf(
        quant.ifEmpty { "GGUF" },
        paramsText,
        if (model.sizeBytes > 0) formatBytes(model.sizeBytes) else "",
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    val stateLabel = when {
        active -> stringResource(R.string.common_running)
        switching -> stringResource(R.string.models_state_switching_short)
        model.state == "syncing" || syncInFlight -> stringResource(R.string.models_state_syncing)
        model.state == "failed" -> stringResource(R.string.models_state_sync_failed)
        model.state == "evicted" -> stringResource(R.string.models_state_evicted)
        model.installed -> stringResource(R.string.models_state_ready)
        else -> model.state
    }
    val stateTone = when {
        active -> Tone.Ok
        switching || model.state == "syncing" || syncInFlight -> Tone.Brand
        model.state == "failed" -> Tone.Error
        model.installed -> Tone.Ok
        else -> Tone.Neutral
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onOpenDetail),
        shape = shape,
        color = tokens.cardSurface,
        border = BorderStroke(
            width = if (active || switching) 1.5.dp else 1.dp,
            color = when {
                active -> tokens.okBorder
                switching -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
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
                ModelFamilyLogo(modelId = model.id, size = 42.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        model.id,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (active || switching || !model.installed) {
                    StatusChip(stateLabel, stateTone, withDot = active || switching)
                } else {
                    FilledTonalButton(
                        onClick = onSwitch,
                        enabled = switchEnabled,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Icon(Icons.Filled.SwapHoriz, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.models_load), style = MaterialTheme.typography.labelMedium)
                    }
                }
                Icon(
                    Icons.Filled.ChevronRight,
                    contentDescription = stringResource(R.string.models_details),
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.outline,
                )
            }

            Row(
                modifier = Modifier.padding(start = 53.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    specLine,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isDefault) {
                    Icon(
                        Icons.Filled.Star,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(stringResource(R.string.models_preload_badge), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                } else if (model.lastUsed > 0 && model.installed) {
                    Text(
                        stringResource(R.string.models_last_used, formatRelativeTime(model.lastUsed)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }

            if (model.state == "syncing" && syncInFlight) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(50)),
                )
            } else if (model.state == "failed") {
                Text(
                    stringResource(R.string.models_file_not_ready),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalModelDetailSheet(
    model: LocalModel,
    catalogSpec: RepoCatalogEntry?,
    active: Boolean,
    isDefault: Boolean,
    switching: Boolean,
    switchEnabled: Boolean,
    canDelete: Boolean,
    onDismiss: () -> Unit,
    onSwitch: () -> Unit,
    onToggleDefault: () -> Unit,
    onCopyId: () -> Unit,
    onOpenTuning: () -> Unit,
    onOpenRepo: () -> Unit,
    onDelete: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val profile = remember(model.id) { profileOf(model.id) }
    val title = catalogSpec?.displayName?.ifEmpty { null } ?: profile.displayName
    val quant = catalogSpec?.quant?.ifEmpty { null } ?: profile.quant

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = tokens.cardSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ModelFamilyLogo(
                    modelId = model.id,
                    logo = catalogSpec?.logo.orEmpty(),
                    family = catalogSpec?.family.orEmpty(),
                    size = 48.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = MaterialTheme.typography.titleLarge)
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onCopyId),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text(
                            model.id,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Icon(
                            Icons.Filled.ContentCopy,
                            contentDescription = stringResource(R.string.models_copy_model_id),
                            modifier = Modifier.size(13.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                StatusChip(
                    text = if (active) {
                        stringResource(R.string.common_running)
                    } else if (model.installed) {
                        stringResource(R.string.common_installed)
                    } else {
                        stringResource(R.string.common_not_ready)
                    },
                    tone = if (active || model.installed) Tone.Ok else Tone.Neutral,
                )
            }

            when {
                active -> Button(
                    onClick = onOpenTuning,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.models_running_open_tuning))
                }
                model.installed -> Button(
                    onClick = onSwitch,
                    enabled = switchEnabled,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    if (switching) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    } else {
                        Icon(Icons.Filled.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (switching) stringResource(R.string.models_loading_model)
                        else stringResource(R.string.models_load_and_switch),
                    )
                }
                else -> Button(
                    onClick = onOpenRepo,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.models_go_repo_sync))
                }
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
                    InfoRow(stringResource(R.string.models_info_size), formatBytes(model.sizeBytes), mono = true)
                    if (quant.isNotEmpty()) InfoRow(stringResource(R.string.models_info_quant), quant, mono = true)
                    if (catalogSpec?.formattedParams?.isNotEmpty() == true) {
                        InfoRow(stringResource(R.string.models_info_params), catalogSpec.formattedParams, mono = true)
                    }
                    if (catalogSpec?.formattedCtxMax?.isNotEmpty() == true) {
                        InfoRow(stringResource(R.string.models_info_context), catalogSpec.formattedCtxMax, mono = true)
                    }
                    InfoRow(
                        label = stringResource(R.string.models_info_sha256),
                        value = if (model.verified) {
                            stringResource(R.string.models_sha256_passed)
                        } else {
                            stringResource(R.string.models_sha256_unverified)
                        },
                        valueColor = if (model.verified) tokens.ok else MaterialTheme.colorScheme.onSurface,
                    )
                    InfoRow(
                        label = stringResource(R.string.models_info_last_used),
                        value = if (model.lastUsed > 0) {
                            formatRelativeTime(model.lastUsed)
                        } else {
                            stringResource(R.string.models_never_used)
                        },
                    )
                    profile.familyNoteRes?.let { noteRes ->
                        InfoRow(stringResource(R.string.models_info_family), stringResource(noteRes))
                    }
                }
            }

            if (model.installed) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(tokens.brandContainer.copy(alpha = 0.45f))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(stringResource(R.string.models_preload_toggle_title), style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (isDefault) {
                                stringResource(R.string.models_preload_toggle_on)
                            } else {
                                stringResource(R.string.models_preload_toggle_hint)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = isDefault,
                        onCheckedChange = { onToggleDefault() },
                        enabled = !switching,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onCopyId,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.models_copy_id))
                }
                TextButton(
                    onClick = onDelete,
                    enabled = canDelete,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(stringResource(R.string.models_delete_model))
                }
            }
            if (!canDelete) {
                Text(
                    stringResource(R.string.models_delete_blocked_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 20.dp),
                )
            } else {
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}
