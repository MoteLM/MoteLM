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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.bicycle.app.ModelStorage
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
            title = "配额与容量占用",
            icon = Icons.Filled.Storage,
            trailing = { StatusChip("$percent% 配额已用", Tone.Brand, mono = true) },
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

            InfoRow("已就绪模型数", "${snapshot.models.count { it.installed }} 个")
            InfoRow("模型已占空间", formatBytes(snapshot.usedBytes), mono = true)
            InfoRow("模型存储配额", formatBytes(snapshot.quotaBytes), mono = true)
            InfoRow("磁盘剩余可用", formatBytes(snapshot.freeBytes), mono = true)
        }

        SectionCard(
            title = "本地存储目录",
            icon = Icons.Filled.Folder,
        ) {
            InfoRow(
                label = "路径",
                value = modelsDir,
                mono = true,
                onCopy = {
                    copyToClipboard(context, modelsDir)
                    UiMessages.show("已复制模型目录路径")
                },
            )
            Text(
                "配额为软上限：当 PC 端下发新模型导致超出配额时，存储引擎会按照最近最少使用 (LRU) 顺序自动淘汰未驻留内存的旧模型。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(
            title = "存储卷切换",
            icon = Icons.Filled.Storage,
        ) {
            InfoRow("当前存储卷", currentVolume.absolutePath, mono = true)
            Text(
                "主动切换存储卷时会先停止推理服务，并把当前卷中的模型与 state.json 迁移到目标卷；空间不足或迁移失败时保持原卷不变，可重试。",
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
                    "正在停止服务并迁移模型数据，请勿关闭应用…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                if (otherVolumes.isEmpty()) {
                    Text(
                        "当前没有其他可用的共享存储卷（未检测到可移动 SD 卡）。",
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
                                    "迁移并切换到手机内置存储"
                                } else {
                                    "迁移并切换到 ${target.absolutePath}"
                                },
                            )
                        }
                    }
                }
                switchError?.let { message ->
                    Text(
                        "切换失败：$message",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }

    switchTarget?.let { target ->
        ConfirmDialog(
            title = "切换存储卷？",
            text = "将停止推理服务，并把模型从\n${currentVolume.absolutePath}\n迁移到\n${target.absolutePath}\n迁移期间请勿关闭应用；若空间不足或失败会保留原存储卷配置。",
            confirmLabel = "停止服务并迁移",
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
                            switchError = "推理服务未能停止，请稍后重试"
                            return@launch
                        }
                    }
                    val result = withContext(Dispatchers.IO) {
                        ModelStorage.switchVolume(context, destination)
                    }
                    switching = false
                    if (result.ok) {
                        UiMessages.show("存储卷已切换，正在重新加载应用")
                        val activity = context as? Activity
                        if (activity != null) activity.recreate() else epoch++
                    } else {
                        switchError = result.error.ifEmpty { "切换存储卷失败" }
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
    clipboard.setPrimaryClip(ClipData.newPlainText("模型目录", text))
}
