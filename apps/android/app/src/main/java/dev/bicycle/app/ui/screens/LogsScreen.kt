package dev.bicycle.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.bicycle.app.R
import dev.bicycle.app.state.AppLog
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.ui.components.ConfirmDialog
import dev.bicycle.app.ui.components.EmptyState
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.ui.theme.MonoFontFamily
import kotlinx.coroutines.launch

/**
 * 日志: high-density structured console view of Kotlin & Rust worker events.
 */
@Composable
fun LogsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val tokens = BicycleThemeTokens.colors
    val entries by AppLog.entries.collectAsStateWithLifecycle()
    var level by rememberSaveable { mutableStateOf<AppLog.Level?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val needle = query.trim()

    val filtered = remember(entries, level, needle) {
        entries.filter { entry ->
            (level == null || entry.level == level) &&
                (needle.isEmpty() ||
                    entry.message.contains(needle, ignoreCase = true) ||
                    entry.tag.contains(needle, ignoreCase = true))
        }
    }
    val levelCounts = remember(entries) {
        AppLog.Level.entries.associateWith { item -> entries.count { it.level == item } }
    }

    val listState = rememberLazyListState()
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            last >= info.totalItemsCount - 1
        }
    }
    LaunchedEffect(filtered.size) {
        if (atBottom && filtered.isNotEmpty()) listState.scrollToItem(filtered.lastIndex)
    }
    LaunchedEffect(level, needle) {
        if (filtered.isNotEmpty()) listState.scrollToItem(filtered.lastIndex)
    }

    Column(modifier.fillMaxSize().imePadding()) {
        // Sticky Console Toolbar (Search + Copy + Clear + Level Filter Chips)
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text(stringResource(R.string.logs_search_placeholder)) },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { query = "" }) {
                                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.common_clear_search))
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { copyLogs(context, filtered) },
                        enabled = filtered.isNotEmpty(),
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = stringResource(R.string.logs_copy_filtered))
                    }
                    IconButton(
                        onClick = { confirmClear = true },
                        enabled = entries.isNotEmpty(),
                    ) {
                        Icon(
                            Icons.Filled.DeleteSweep,
                            contentDescription = stringResource(R.string.logs_clear_logs),
                            tint = if (entries.isNotEmpty()) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.outline
                            },
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LevelChip(stringResource(R.string.common_all), entries.size, level == null) { level = null }
                    AppLog.Level.entries.forEach { item ->
                        LevelChip(
                            label = levelName(item),
                            count = levelCounts[item] ?: 0,
                            selected = level == item,
                        ) { level = item }
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        stringResource(R.string.logs_capacity_limit, AppLog.CAPACITY),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        HorizontalDivider(color = tokens.cardBorder.copy(alpha = 0.6f))

        if (filtered.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                contentAlignment = Alignment.TopCenter,
            ) {
                EmptyState(
                    icon = Icons.Filled.Terminal,
                    title = stringResource(
                        if (entries.isEmpty()) R.string.logs_empty_title else R.string.logs_no_match_title,
                    ),
                    detail = stringResource(
                        if (entries.isEmpty()) R.string.logs_empty_detail else R.string.logs_no_match_detail,
                    ),
                    action = if (level != null || needle.isNotEmpty()) {
                        {
                            OutlinedButton(
                                onClick = {
                                    level = null
                                    query = ""
                                },
                            ) {
                                Text(stringResource(R.string.logs_reset_filters))
                            }
                        }
                    } else {
                        null
                    },
                )
            }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(filtered, key = { it.id }) { entry ->
                        ConsoleLogRow(
                            entry = entry,
                            onCopy = { copySingleEntry(context, entry) },
                        )
                    }
                }
                if (!atBottom) {
                    ExtendedFloatingActionButton(
                        onClick = {
                            scope.launch { listState.animateScrollToItem(filtered.lastIndex) }
                        },
                        icon = {
                            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null)
                        },
                        text = { Text(stringResource(R.string.logs_latest)) },
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(16.dp),
                    )
                }
            }
        }
    }

    if (confirmClear) {
        ConfirmDialog(
            title = stringResource(R.string.logs_clear_confirm_title),
            text = stringResource(R.string.logs_clear_confirm_text, entries.size),
            confirmLabel = stringResource(R.string.common_clear),
            destructive = true,
            onConfirm = {
                confirmClear = false
                AppLog.clear()
                UiMessages.show(context.getString(R.string.logs_cleared))
            },
            onDismiss = { confirmClear = false },
        )
    }
}

@Composable
private fun LevelChip(label: String, count: Int, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(if (count > 0) "$label $count" else label) },
    )
}

@Composable
private fun levelName(level: AppLog.Level): String = when (level) {
    AppLog.Level.INFO -> stringResource(R.string.logs_level_info)
    AppLog.Level.WARN -> stringResource(R.string.logs_level_warn)
    AppLog.Level.ERROR -> stringResource(R.string.logs_level_error)
}

private fun copyLogs(context: Context, entries: List<AppLog.Entry>) {
    if (entries.isEmpty()) return
    val text = entries.joinToString("\n") { it.line() }
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.logs_clip_label), text))
    UiMessages.show(context.getString(R.string.logs_copied_count, entries.size))
}

private fun copySingleEntry(context: Context, entry: AppLog.Entry) {
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.logs_clip_single_label), entry.line()))
    UiMessages.show(context.getString(R.string.logs_copied_single))
}

@Composable
private fun ConsoleLogRow(
    entry: AppLog.Entry,
    onCopy: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val (tone, barColor) = when (entry.level) {
        AppLog.Level.INFO -> Tone.Brand to MaterialTheme.colorScheme.primary
        AppLog.Level.WARN -> Tone.Warn to tokens.warn
        AppLog.Level.ERROR -> Tone.Error to MaterialTheme.colorScheme.error
    }

    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = tokens.cardSurface,
        border = BorderStroke(
            1.dp,
            when (entry.level) {
                AppLog.Level.ERROR -> MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
                AppLog.Level.WARN -> tokens.warnBorder
                AppLog.Level.INFO -> tokens.cardBorder
            },
        ),
    ) {
        Row(modifier = Modifier.height(IntrinsicSize.Min)) {
            // Left semantic accent stripe
            Box(
                modifier = Modifier
                    .width(3.5.dp)
                    .fillMaxHeight()
                    .background(barColor),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 10.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatusChip(entry.level.name, tone, mono = true)
                    Text(
                        entry.tag,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontFamily = MonoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        entry.time(),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    IconButton(
                        onClick = onCopy,
                        modifier = Modifier.size(24.dp),
                    ) {
                        Icon(
                            Icons.Filled.ContentCopy,
                            contentDescription = stringResource(R.string.logs_copy_this_entry),
                            modifier = Modifier.size(13.dp),
                            tint = MaterialTheme.colorScheme.outline,
                        )
                    }
                }
                SelectionContainer {
                    Text(
                        entry.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}
