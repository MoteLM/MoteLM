package dev.bicycle.app.ui.screens

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.bicycle.app.ModelStorage
import dev.bicycle.app.R
import dev.bicycle.app.core.AppConfig
import dev.bicycle.app.state.ModelCatalog
import dev.bicycle.app.state.ModelSnapshot
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.ui.components.ConfirmDialog
import dev.bicycle.app.ui.components.InfoRow
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.components.formatBytes
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.ui.theme.MonoFontFamily
import dev.bicycle.app.worker.WorkerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 存储：容量进度条、模型目录路径与 LRU 配额说明。 */
@Composable
fun StorageScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val tokens = BicycleThemeTokens.colors
    var epoch by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { epoch++ }

    val modelsDir = remember(epoch) { AppConfig.modelsDir(context).absolutePath }
    val scope = rememberCoroutineScope()
    val currentVolume = remember(epoch) { ModelStorage.currentVolumeRoot(context) }
    val otherVolumes = remember(epoch, currentVolume) {
        ModelStorage.availableSharedVolumes(context)
            .filterNot { it.absolutePath == currentVolume.absolutePath }
    }
    var switchTarget by remember { mutableStateOf<File?>(null) }
    var switching by remember { mutableStateOf(false) }
    var switchError by remember { mutableStateOf<String?>(null) }
    var storage by remember { mutableStateOf<ModelSnapshot?>(null) }
    LaunchedEffect(epoch) {
        // 在 IO 线程读取 state.json 与 StatFs，避免页面切换阻塞主线程。
        storage = withContext(Dispatchers.IO) { ModelCatalog.load(context) }
    }
    val snapshot = storage
    if (snapshot == null) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.padding(24.dp))
        }
        return
    }
    val percent = if (snapshot.quotaBytes <= 0) 0 else {
        ((snapshot.usedBytes * 100) / snapshot.quotaBytes).toInt().coerceIn(0, 100)
    }
    val ratio = if (snapshot.quotaBytes <= 0) 0f else {
        (snapshot.usedBytes.toFloat() / snapshot.quotaBytes).coerceIn(0f, 1f)
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SectionCard(
            title = stringResource(R.string.storage_quota_section_title),
            icon = Icons.Filled.Storage,
            trailing = {
                StatusChip(
                    stringResource(R.string.storage_quota_used_chip, percent),
                    Tone.Brand,
                    mono = true,
                )
            },
        ) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    formatBytes(snapshot.usedBytes),
                    style = MaterialTheme.typography.headlineMedium.copy(fontFamily = MonoFontFamily),
                )
                Text(
                    "/ ${formatBytes(snapshot.quotaBytes)}",
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MonoFontFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(50))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                if (ratio > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(ratio.coerceAtLeast(0.02f))
                            .height(10.dp)
                            .clip(RoundedCornerShape(50))
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(tokens.wheelBlue, tokens.wheelGreen),
                                ),
                            ),
                    )
                }
            }

            HorizontalDivider(color = tokens.cardBorder)

            InfoRow(
                stringResource(R.string.storage_models_ready),
                stringResource(R.string.storage_models_ready_value, snapshot.models.count { it.installed }),
            )
            InfoRow(stringResource(R.string.storage_models_used), formatBytes(snapshot.usedBytes), mono = true)
            InfoRow(stringResource(R.string.storage_quota), formatBytes(snapshot.quotaBytes), mono = true)
            InfoRow(stringResource(R.string.storage_free), formatBytes(snapshot.freeBytes), mono = true)
        }

        SectionCard(
            title = stringResource(R.string.storage_dir_section_title),
            icon = Icons.Filled.Folder,
        ) {
            InfoRow(
                label = stringResource(R.string.storage_path),
                value = modelsDir,
                mono = true,
                onCopy = {
                    copyToClipboard(context, modelsDir)
                    UiMessages.show(context.getString(R.string.storage_dir_copied))
                },
            )
            Text(
                stringResource(R.string.storage_quota_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(
            title = stringResource(R.string.storage_volume_section_title),
            icon = Icons.Filled.Storage,
        ) {
            InfoRow(stringResource(R.string.storage_current_volume), currentVolume.absolutePath, mono = true)
            Text(
                stringResource(R.string.storage_volume_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (switching) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp),
                )
                Text(
                    stringResource(R.string.storage_switching_message),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                if (otherVolumes.isEmpty()) {
                    Text(
                        stringResource(R.string.storage_no_other_volumes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val primaryPath = AppConfig.primarySharedRoot(context).absolutePath
                    otherVolumes.forEach { target ->
                        OutlinedButton(
                            onClick = {
                                switchError = null
                                switchTarget = target
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(
                                if (target.absolutePath == primaryPath) {
                                    stringResource(R.string.storage_switch_to_internal)
                                } else {
                                    stringResource(R.string.storage_switch_to_path, target.absolutePath)
                                },
                            )
                        }
                    }
                }
                switchError?.let { message ->
                    Text(
                        stringResource(R.string.storage_switch_failed, message),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }

    switchTarget?.let { target ->
        ConfirmDialog(
            title = stringResource(R.string.storage_confirm_title),
            text = stringResource(
                R.string.storage_confirm_text,
                currentVolume.absolutePath,
                target.absolutePath,
            ),
            confirmLabel = stringResource(R.string.storage_confirm_action),
            onConfirm = {
                val destination = target
                switchTarget = null
                switching = true
                switchError = null
                scope.launch {
                    if (WorkerService.running) {
                        WorkerService.stop(context)
                        var waited = 0
                        while (WorkerService.running && waited < 3_000) {
                            delay(100)
                            waited += 100
                        }
                        if (WorkerService.running) {
                            switching = false
                            switchError = context.getString(R.string.storage_worker_stop_failed)
                            return@launch
                        }
                    }
                    val result = withContext(Dispatchers.IO) {
                        ModelStorage.switchVolume(context, destination)
                    }
                    switching = false
                    if (result.ok) {
                        UiMessages.show(context.getString(R.string.storage_switched))
                        val activity = context as? Activity
                        if (activity != null) activity.recreate() else epoch++
                    } else {
                        switchError = result.error.ifEmpty {
                            context.getString(R.string.storage_switch_error)
                        }
                    }
                }
            },
            onDismiss = { switchTarget = null },
        )
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return
    clipboard.setPrimaryClip(
        ClipData.newPlainText(context.getString(R.string.storage_clip_label), text),
    )
}
