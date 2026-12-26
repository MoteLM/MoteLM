package dev.bicycle.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.bicycle.app.MigrationProgress
import dev.bicycle.app.ModelStorage
import dev.bicycle.app.core.OnboardingPrefs
import dev.bicycle.app.core.ThemeMode
import dev.bicycle.app.permissions.PermissionActions
import dev.bicycle.app.permissions.PermissionRequestHost
import dev.bicycle.app.state.AppLog
import dev.bicycle.app.state.ModelCatalog
import dev.bicycle.app.state.SyncTasks
import dev.bicycle.app.ui.components.BicycleAppBadge
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.components.formatBytes
import dev.bicycle.app.ui.screens.OnboardingScreen
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.ui.theme.MonoFontFamily
import dev.bicycle.app.worker.WorkerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

private sealed interface StorageState {
    data object Checking : StorageState
    data class Ready(val dir: String) : StorageState
    data class Failed(val message: String, val dir: String) : StorageState
}

/** 跨配置变更保留已准备好的模型目录，避免旋转/分屏时重复执行存储准备。 */
class AppRootViewModel : ViewModel() {
    var preparedPath: String? = null
}

/**
 * App root: onboarding gate -> shared-storage preparation -> main shell.
 *
 * The worker is only started after this gate confirms the canonical public
 * model directory is ready and legacy models have been migrated, so the UI and
 * the Rust worker session always read/write the same `state.json`.
 */
@Composable
fun BicycleRoot(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    openRoute: String? = null,
    onRouteHandled: () -> Unit = {},
) {
    val context = LocalContext.current
    val rootViewModel: AppRootViewModel = viewModel()
    val onboarding = remember { OnboardingPrefs(context) }
    var completed by remember { mutableStateOf(onboarding.completed) }
    var resumeEpoch by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumeEpoch++ }
    val storageGranted = remember(resumeEpoch) { ModelStorage.hasPublicAccess(context) }
    var retryToken by remember { mutableIntStateOf(0) }
    val cachedPath = rootViewModel.preparedPath
    var storageState by remember {
        mutableStateOf<StorageState>(
            if (cachedPath != null) StorageState.Ready(cachedPath) else StorageState.Checking,
        )
    }
    val migrationProgress = remember { MutableStateFlow<MigrationProgress?>(null) }
    val progress by migrationProgress.collectAsStateWithLifecycle()

    // 归属所有页面的权限门禁动作（下载、启动/重启服务、切换模型）
    // 的 ActivityResult 宿主。
    PermissionRequestHost()

    // 共享存储权限被撤销时必须停止推理/同步，不能让运行中的会话
    // 继续使用 UI 已经无法展示的目录。
    LaunchedEffect(storageGranted) {
        if (!storageGranted && WorkerService.running) {
            WorkerService.stop(context)
            AppLog.warn("存储", "共享存储访问权限已失效，推理服务已停止")
        }
    }

    val shouldPrepare = completed && storageGranted
    LaunchedEffect(shouldPrepare, retryToken) {
        if (!shouldPrepare) {
            rootViewModel.preparedPath = null
            migrationProgress.value = null
            storageState = StorageState.Checking
            return@LaunchedEffect
        }
        val expectedDir = ModelStorage.publicDir(context).absolutePath
        if (retryToken == 0 &&
            rootViewModel.preparedPath == expectedDir &&
            ModelStorage.isReady(context)
        ) {
            // 配置变更（旋转/分屏）后复用上次成功准备结果，不重复扫描模型目录。
            migrationProgress.value = null
            storageState = StorageState.Ready(expectedDir)
            return@LaunchedEffect
        }
        migrationProgress.value = null
        storageState = StorageState.Checking
        val prepared = withContext(Dispatchers.IO) {
            val result = ModelStorage.prepare(
                context = context,
                allowCopy = true,
                onProgress = { migrationProgress.value = it },
            )
            if (result.ready) {
                // 修复旧版本遗留的同步历史：下载可能完成在旧的私有目录。
                val snapshot = ModelCatalog.load(context)
                SyncTasks.ensureLoaded(context)
                SyncTasks.reconcileInstalled(
                    context,
                    snapshot.models.filter { it.installed }.map { it.id }.toSet(),
                )
            }
            result
        }
        migrationProgress.value = null
        storageState = if (prepared.ready) {
            rootViewModel.preparedPath = prepared.dir.absolutePath
            if (prepared.migratedEntries > 0) {
                AppLog.info("存储", "已迁移 ${prepared.migratedEntries} 个旧模型条目到 ${prepared.dir.absolutePath}")
            }
            StorageState.Ready(prepared.dir.absolutePath)
        } else {
            rootViewModel.preparedPath = null
            AppLog.warn("存储", "模型存储未就绪：${prepared.error}")
            StorageState.Failed(prepared.error, prepared.dir.absolutePath)
        }
    }

    if (!completed || !storageGranted) {
        OnboardingScreen(
            alreadyCompleted = completed,
            onComplete = {
                if (!completed) {
                    onboarding.completedAt = System.currentTimeMillis()
                    onboarding.completed = true
                    completed = true
                }
            },
        )
    } else {
        when (val state = storageState) {
            StorageState.Checking -> StoragePreparingScreen(progress = progress)
            is StorageState.Ready -> BicycleApp(
                themeMode = themeMode,
                onThemeModeChange = onThemeModeChange,
                openRoute = openRoute,
                onRouteHandled = onRouteHandled,
            )
            is StorageState.Failed -> StorageErrorScreen(
                message = state.message,
                dir = state.dir,
                onRetry = { retryToken++ },
                onUsePrimary = if (ModelStorage.canUsePrimaryVolume(context)) {
                    {
                        ModelStorage.usePrimaryVolume(context)
                        retryToken++
                    }
                } else {
                    null
                },
            )
        }
    }
}

@Composable
private fun StoragePreparingScreen(progress: MigrationProgress? = null) {
    val tokens = BicycleThemeTokens.colors
    val totalEntries = progress?.totalEntries ?: 0
    val processedEntries = progress?.processedEntries ?: 0
    val totalCopyBytes = progress?.totalCopyBytes ?: 0L
    val copiedBytes = progress?.copiedBytes ?: 0L
    val ratio: Float? = when {
        totalCopyBytes > 0L && copiedBytes > 0L ->
            (copiedBytes.toFloat() / totalCopyBytes.toFloat()).coerceIn(0f, 1f)
        totalEntries > 0 -> (processedEntries.toFloat() / totalEntries.toFloat()).coerceIn(0f, 1f)
        else -> null
    }
    val detail = when {
        totalCopyBytes > 0L && copiedBytes > 0L ->
            "正在复制旧模型数据：${formatBytes(copiedBytes)} / ${formatBytes(totalCopyBytes)}"
        totalEntries > 0 ->
            "正在迁移旧模型：已处理 $processedEntries / $totalEntries 项"
        else -> "正在检查公共存储目录并迁移旧模型记录，模型较大时可能需要一点时间，请勿关闭应用。"
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(tokens.heroGradientStart, MaterialTheme.colorScheme.background),
                ),
            )
            .systemBarsPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.padding(horizontal = 32.dp),
        ) {
            BicycleAppBadge(boxSize = 56.dp)
            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
            Text("正在准备模型存储…", style = MaterialTheme.typography.titleMedium)
            if (ratio != null) {
                LinearProgressIndicator(
                    progress = { ratio },
                    modifier = Modifier.fillMaxWidth().height(5.dp),
                )
            }
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun StorageErrorScreen(
    message: String,
    dir: String,
    onRetry: () -> Unit,
    onUsePrimary: (() -> Unit)? = null,
) {
    val tokens = BicycleThemeTokens.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .systemBarsPadding()
            .padding(18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = tokens.cardSurface,
            border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Filled.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(32.dp),
                )
                Text("无法准备模型存储", style = MaterialTheme.typography.titleLarge)
                Text(
                    message.ifEmpty { "共享存储目录暂时不可用，请检查权限与剩余空间后重试。" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                SectionCard(title = "目标目录", icon = Icons.Filled.Folder, iconTone = Tone.Warn) {
                    Text(
                        dir,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Button(
                    onClick = onRetry,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("重试", modifier = Modifier.padding(start = 8.dp))
                }
                if (onUsePrimary != null) {
                    TextButton(onClick = onUsePrimary) {
                        Text("改用手机内置存储（原存储卡中的模型不自动迁移）")
                    }
                }
            }
        }
    }
}
