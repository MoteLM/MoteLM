package dev.bicycle.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.bicycle.app.BuildConfig
import dev.bicycle.app.R
import dev.bicycle.app.core.AppConfig
import dev.bicycle.app.core.AppLanguage
import dev.bicycle.app.core.DeviceInfo
import dev.bicycle.app.core.EnginePrefs
import dev.bicycle.app.core.ThemeMode
import dev.bicycle.app.pairing.PairingStore
import dev.bicycle.app.state.ModelCatalog
import dev.bicycle.app.state.RepoCatalog
import dev.bicycle.app.state.SyncTasks
import dev.bicycle.app.state.WorkerState
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.ui.components.ConfirmDialog
import dev.bicycle.app.ui.components.LeadingIcon
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.SectionHeader
import dev.bicycle.app.ui.components.SettingsRow
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.components.formatBytes
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.ui.theme.MonoFontFamily
import dev.bicycle.app.worker.WorkerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 设置: device identity card, inline quick theme switcher, live status summaries
 * for every subsystem, and isolated pairing reset.
 */
@Composable
fun SettingsScreen(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    onOpenDeviceName: () -> Unit,
    onOpenAppearance: () -> Unit,
    onOpenLanguage: () -> Unit,
    onOpenConnect: () -> Unit,
    onOpenTuning: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenAbout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val store = remember { PairingStore(context) }
    val enginePrefs = remember { EnginePrefs(context) }
    val status by WorkerState.status.collectAsStateWithLifecycle()

    var epoch by remember { mutableIntStateOf(0) }
    var clientName by remember { mutableStateOf(store.clientName) }
    var confirmClear by remember { mutableStateOf(false) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        epoch++
        clientName = store.clientName
        WorkerState.refreshStatic(context)
    }

    val threadsText = if (enginePrefs.threads <= 0) {
        stringResource(R.string.settings_admin_threads)
    } else {
        stringResource(R.string.settings_threads_count, enginePrefs.threads)
    }
    val tuningSummary = remember(epoch, threadsText) {
        "$threadsText · KV ${enginePrefs.kvType.uppercase()} · ${enginePrefs.loadMode}"
    }
    val permissionsReady = remember(epoch) {
        val notif = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val battery = context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
        val storage = AppConfig.hasPublicAccess(context)
        listOf(notif, battery, storage).count { it }
    }
    var storageSummary by remember {
        mutableStateOf(context.getString(R.string.settings_reading_storage))
    }
    LaunchedEffect(epoch) {
        // 在 IO 线程读取 state.json 与 StatFs，避免进入设置页时主线程 I/O。
        storageSummary = withContext(Dispatchers.IO) {
            val snap = ModelCatalog.load(context)
            val used = formatBytes(snap.usedBytes)
            val quota = formatBytes(snap.quotaBytes)
            val installedCount = snap.models.count { it.installed }
            context.getString(R.string.settings_storage_summary, used, quota, installedCount)
        }
    }
    val cpuText = stringResource(R.string.settings_hardware_cpu, DeviceInfo.cpuCores())
    val hardwareSummary = remember(cpuText) {
        val ram = DeviceInfo.totalMemoryBytes(context)
        val abi = DeviceInfo.primaryAbi()
        listOfNotNull(
            cpuText,
            if (ram > 0) "${formatBytes(ram)} RAM" else null,
            abi.ifEmpty { null },
        ).joinToString(" · ")
    }
    val languageSummary = stringResource(AppLanguage.current().labelRes)

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Node Identity Header Card
        DeviceIdentityCard(
            clientName = clientName,
            hardwareSummary = hardwareSummary,
            onEditName = onOpenDeviceName,
        )

        // Inline Quick Theme Segmented Bar
        QuickThemeCard(
            themeMode = themeMode,
            onThemeModeChange = onThemeModeChange,
            onOpenAppearance = onOpenAppearance,
        )

        SectionHeader(stringResource(R.string.settings_section_connection))
        SectionCard {
            SettingsRow(
                icon = Icons.Filled.Hub,
                title = stringResource(R.string.settings_connect_title),
                subtitle = status.endpoint.ifEmpty { stringResource(R.string.settings_endpoint_empty) },
                onClick = onOpenConnect,
                trailing = {
                    when {
                        status.online -> StatusChip(
                            stringResource(R.string.settings_connect_online),
                            Tone.Ok,
                        )
                        status.serviceRunning -> StatusChip(
                            stringResource(R.string.settings_connect_connecting),
                            Tone.Warn,
                        )
                        status.paired -> StatusChip(
                            stringResource(R.string.settings_connect_stopped),
                            Tone.Neutral,
                        )
                        else -> StatusChip(
                            stringResource(R.string.settings_connect_unpaired),
                            Tone.Brand,
                        )
                    }
                },
            )
            HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)
            SettingsRow(
                icon = Icons.Filled.Tune,
                title = stringResource(R.string.settings_tuning_title),
                subtitle = tuningSummary,
                onClick = onOpenTuning,
            )
            HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)
            SettingsRow(
                icon = Icons.Filled.Security,
                iconTone = if (permissionsReady == 3) Tone.Ok else Tone.Warn,
                title = stringResource(R.string.settings_permissions_title),
                subtitle = stringResource(R.string.settings_permissions_subtitle),
                onClick = onOpenPermissions,
                trailing = {
                    StatusChip(
                        "$permissionsReady/3",
                        if (permissionsReady == 3) Tone.Ok else Tone.Warn,
                        mono = true,
                    )
                },
            )
        }

        SectionHeader(stringResource(R.string.settings_section_system))
        SectionCard {
            SettingsRow(
                icon = Icons.Filled.Storage,
                title = stringResource(R.string.settings_storage_title),
                subtitle = storageSummary,
                onClick = onOpenStorage,
            )
            HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)
            SettingsRow(
                icon = Icons.Filled.Palette,
                title = stringResource(R.string.settings_appearance_title),
                subtitle = stringResource(R.string.settings_appearance_subtitle),
                onClick = onOpenAppearance,
            )
            HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)
            SettingsRow(
                icon = Icons.Filled.Translate,
                title = stringResource(R.string.settings_language_title),
                subtitle = languageSummary,
                onClick = onOpenLanguage,
            )
            HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)
            SettingsRow(
                icon = Icons.Filled.Info,
                title = stringResource(R.string.settings_about_title),
                subtitle = stringResource(
                    R.string.settings_about_subtitle,
                    DeviceInfo.appVersion(context).substringBefore(' '),
                    BuildConfig.GIT_HASH,
                ),
                onClick = onOpenAbout,
            )
        }

        if (status.paired || store.endpoint.isNotEmpty()) {
            SectionHeader(stringResource(R.string.settings_section_danger))
            SectionCard {
                SettingsRow(
                    icon = Icons.Filled.DeleteOutline,
                    iconTone = Tone.Error,
                    title = stringResource(R.string.settings_clear_pairing_title),
                    titleColor = MaterialTheme.colorScheme.error,
                    subtitle = stringResource(R.string.settings_clear_pairing_subtitle),
                    showChevron = false,
                    onClick = { confirmClear = true },
                )
            }
        }
    }

    if (confirmClear) {
        ConfirmDialog(
            title = stringResource(R.string.settings_clear_pairing_confirm_title),
            text = stringResource(R.string.settings_clear_pairing_confirm_text),
            confirmLabel = stringResource(R.string.settings_clear_pairing_confirm),
            destructive = true,
            onConfirm = {
                confirmClear = false
                WorkerService.stop(context)
                store.clearPairing()
                RepoCatalog.clearCache(context)
                SyncTasks.clearAll(context)
                clientName = store.clientName
                WorkerState.refreshStatic(context)
                UiMessages.show(context.getString(R.string.settings_pairing_cleared))
            },
            onDismiss = { confirmClear = false },
        )
    }
}

@Composable
private fun DeviceIdentityCard(
    clientName: String,
    hardwareSummary: String,
    onEditName: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onEditName),
        shape = shape,
        color = tokens.cardSurface,
        border = BorderStroke(1.dp, tokens.brandBorder.copy(alpha = 0.7f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            tokens.heroGradientStart.copy(alpha = 0.55f),
                            tokens.heroGradientEnd.copy(alpha = 0.55f),
                        ),
                    ),
                )
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LeadingIcon(Icons.Filled.PhoneAndroid, boxSize = 44.dp, tone = Tone.Brand)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    clientName,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    hardwareSummary,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onEditName) {
                Icon(
                    Icons.Filled.Edit,
                    contentDescription = stringResource(R.string.settings_edit_device_name),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
    }
}

@Composable
private fun QuickThemeCard(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    onOpenAppearance: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val options: List<Triple<ThemeMode, String, ImageVector>> = listOf(
        Triple(ThemeMode.System, stringResource(R.string.settings_theme_system), Icons.Filled.BrightnessAuto),
        Triple(ThemeMode.Light, stringResource(R.string.settings_theme_light), Icons.Filled.LightMode),
        Triple(ThemeMode.Dark, stringResource(R.string.settings_theme_dark), Icons.Filled.DarkMode),
    )

    SectionCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.clickable(onClick = onOpenAppearance),
        ) {
            Text(
                stringResource(R.string.settings_theme_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Text(
                stringResource(R.string.settings_quick_switch),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(tokens.cardSurfaceSubtle)
                .border(1.dp, tokens.cardBorder, RoundedCornerShape(12.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { (mode, label, icon) ->
                val selected = themeMode == mode
                val itemShape = RoundedCornerShape(9.dp)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(itemShape)
                        .then(
                            if (selected) {
                                Modifier
                                    .background(tokens.brandContainer)
                                    .border(1.dp, tokens.brandBorder, itemShape)
                            } else {
                                Modifier
                            },
                        )
                        .clickable { onThemeModeChange(mode) }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            icon,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
    }
}
