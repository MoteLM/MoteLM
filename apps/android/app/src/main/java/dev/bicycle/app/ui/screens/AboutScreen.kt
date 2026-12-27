package dev.bicycle.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.bicycle.app.BuildConfig
import dev.bicycle.app.R
import dev.bicycle.app.core.DeviceInfo
import dev.bicycle.app.state.WorkerState
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.ui.components.BicycleAppBadge
import dev.bicycle.app.ui.components.InfoRow
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.components.formatBytes
import dev.bicycle.app.ui.theme.BicycleThemeTokens

/** 关于: brand identity hero, version/protocol facts and copyable diagnostics. */
@Composable
fun AboutScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val tokens = BicycleThemeTokens.colors
    val status by WorkerState.status.collectAsStateWithLifecycle()
    val appVer = remember { DeviceInfo.appVersion(context).ifEmpty { "-" } }
    val totalRam = remember { DeviceInfo.totalMemoryBytes(context) }

    fun copyDiagnostics() {
        val report = buildString {
            appendLine("Bicycle Worker Android")
            appendLine("App Version: $appVer (${BuildConfig.GIT_HASH})")
            appendLine("Worker Core: ${status.version.ifEmpty { "not loaded" }}")
            appendLine("Protocol: bicycle.v1")
            appendLine("Device: ${DeviceInfo.defaultName()} (${DeviceInfo.primaryAbi()})")
            appendLine("OS: Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("CPU Cores: ${DeviceInfo.cpuCores()}")
            if (totalRam > 0) appendLine("Total RAM: ${formatBytes(totalRam)}")
        }.trim()
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(
                ClipData.newPlainText(context.getString(R.string.about_diagnostics_clip_label), report),
            )
        UiMessages.show(context.getString(R.string.about_diagnostics_copied))
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Brand Identity Hero Card
        val shape = RoundedCornerShape(20.dp)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = shape,
            color = tokens.cardSurface,
            border = BorderStroke(1.dp, tokens.brandBorder),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(tokens.heroGradientStart, tokens.heroGradientEnd),
                        ),
                    )
                    .padding(vertical = 24.dp, horizontal = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BicycleAppBadge(boxSize = 64.dp)
                Text("Bicycle Worker", style = MaterialTheme.typography.headlineSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusChip("v$appVer", Tone.Brand, mono = true)
                    StatusChip(BuildConfig.GIT_HASH.ifEmpty { "dev" }, Tone.Neutral, mono = true)
                }
                Text(
                    stringResource(R.string.about_hero_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }

        SectionCard(stringResource(R.string.about_section_version_protocol), icon = Icons.Filled.Info) {
            InfoRow(stringResource(R.string.about_app_version), appVer, mono = true)
            InfoRow(stringResource(R.string.about_git_build), BuildConfig.GIT_HASH.ifEmpty { "-" }, mono = true)
            InfoRow(
                stringResource(R.string.about_rust_core),
                status.version.ifEmpty { stringResource(R.string.about_rust_not_loaded) },
                mono = true,
            )
            InfoRow(stringResource(R.string.about_protocol), "bicycle.v1 (gRPC + TLS)", mono = true)
        }

        SectionCard(stringResource(R.string.about_section_hardware), icon = Icons.Filled.DeveloperBoard) {
            InfoRow(stringResource(R.string.about_device_model), DeviceInfo.defaultName())
            InfoRow(
                stringResource(R.string.about_android_version),
                "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            )
            InfoRow(stringResource(R.string.about_abi), DeviceInfo.primaryAbi().ifEmpty { "-" }, mono = true)
            InfoRow(stringResource(R.string.about_cpu_cores), stringResource(R.string.about_cpu_cores_value, DeviceInfo.cpuCores()))
            if (totalRam > 0) {
                InfoRow(stringResource(R.string.about_ram), formatBytes(totalRam), mono = true)
            }
        }

        FilledTonalButton(
            onClick = { copyDiagnostics() },
            modifier = Modifier.fillMaxWidth().height(44.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            Icon(Icons.Filled.ContentCopy, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.about_copy_diagnostics))
        }

        Spacer(Modifier.height(4.dp))
    }
}
