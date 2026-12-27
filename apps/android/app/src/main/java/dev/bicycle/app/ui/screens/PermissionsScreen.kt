package dev.bicycle.app.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.bicycle.app.ModelStorage
import dev.bicycle.app.R
import dev.bicycle.app.core.AppConfig
import dev.bicycle.app.pairing.PairingStore
import dev.bicycle.app.permissions.PermissionActions
import dev.bicycle.app.permissions.PermissionPrefs
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.SettingsRow
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.worker.WorkerService

/** 保活与权限: readiness scorecard, auto-start toggle and system background grants. */
@Composable
fun PermissionsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val store = remember { PairingStore(context) }
    var autoStart by remember { mutableStateOf(store.autoStart) }
    var epoch by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { epoch++ }

    val notificationGranted = remember(epoch) {
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }
    val permissionPrefs = remember { PermissionPrefs(context) }
    LaunchedEffect(notificationGranted) {
        if (notificationGranted) permissionPrefs.recordNotificationResult(true)
    }
    val notificationNeedsSettings = remember(epoch, notificationGranted) {
        !notificationGranted && permissionPrefs.notificationDenied
    }
    val batteryUnrestricted = remember(epoch) {
        val power = context.getSystemService(PowerManager::class.java)
        power?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val storageGranted = remember(epoch) { AppConfig.hasPublicAccess(context) }

    val grantedCount = listOf(notificationGranted, batteryUnrestricted, storageGranted).count { it }
    val allGranted = grantedCount == 3

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionPrefs.recordNotificationResult(granted)
        epoch++
    }
    val storageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { epoch++ }

    fun setAutoStart(enabled: Boolean) {
        autoStart = enabled
        store.autoStart = enabled
        if (enabled && store.paired && !WorkerService.running) {
            PermissionActions.startService(context)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SectionCard(
            title = stringResource(
                if (allGranted) R.string.permissions_ready_title else R.string.permissions_improve_title,
            ),
            icon = if (allGranted) Icons.Filled.CheckCircle else Icons.Filled.Security,
            iconTone = if (allGranted) Tone.Ok else Tone.Warn,
            highlighted = !allGranted,
            trailing = {
                StatusChip(
                    stringResource(R.string.permissions_enabled_count, grantedCount),
                    tone = if (allGranted) Tone.Ok else Tone.Warn,
                )
            },
        ) {
            Text(
                stringResource(
                    if (allGranted) R.string.permissions_ready_detail else R.string.permissions_improve_detail,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(stringResource(R.string.permissions_section_autostart), icon = Icons.Filled.PowerSettingsNew) {
            SettingsRow(
                icon = Icons.Filled.PowerSettingsNew,
                title = stringResource(R.string.permissions_autostart_title),
                subtitle = stringResource(R.string.permissions_autostart_subtitle),
                onClick = { setAutoStart(!autoStart) },
                showChevron = false,
                trailing = {
                    Switch(
                        checked = autoStart,
                        onCheckedChange = { setAutoStart(it) },
                    )
                },
            )
        }

        SectionCard(stringResource(R.string.permissions_section_list), icon = Icons.Filled.Notifications) {
            PermissionRow(
                icon = Icons.Filled.Notifications,
                title = stringResource(R.string.permissions_notification_title),
                detail = stringResource(
                    when {
                        notificationGranted -> R.string.permissions_notification_detail_granted
                        notificationNeedsSettings -> R.string.permissions_notification_detail_settings
                        else -> R.string.permissions_notification_detail_required
                    },
                ),
                granted = notificationGranted,
                action = stringResource(
                    if (notificationNeedsSettings) R.string.permissions_action_settings
                    else R.string.permissions_action_enable,
                ),
                onAction = {
                    if (notificationNeedsSettings) {
                        openNotificationSettings(context)
                    } else if (Build.VERSION.SDK_INT >= 33) {
                        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        openNotificationSettings(context)
                    }
                },
            )
            HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)
            PermissionRow(
                icon = Icons.Filled.BatteryFull,
                title = stringResource(R.string.permissions_battery_title),
                detail = stringResource(
                    if (batteryUnrestricted) R.string.permissions_battery_detail_granted
                    else R.string.permissions_battery_detail_denied,
                ),
                granted = batteryUnrestricted,
                action = stringResource(R.string.permissions_action_settings),
                onAction = { requestBatteryUnrestricted(context) },
            )
            HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)
            PermissionRow(
                icon = Icons.Filled.Folder,
                title = stringResource(R.string.permissions_storage_title),
                detail = stringResource(
                    if (storageGranted) R.string.permissions_storage_detail_granted
                    else R.string.permissions_storage_detail_denied,
                ),
                granted = storageGranted,
                action = stringResource(R.string.permissions_action_grant),
                onAction = {
                    if (Build.VERSION.SDK_INT >= 30) {
                        ModelStorage.openAllFilesSettings(context)
                    } else {
                        storageLauncher.launch(
                            arrayOf(
                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE,
                            ),
                        )
                    }
                },
            )
        }
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    detail: String,
    granted: Boolean,
    action: String,
    onAction: () -> Unit,
) {
    SettingsRow(
        icon = icon,
        iconTone = if (granted) Tone.Ok else Tone.Warn,
        title = title,
        subtitle = detail,
        onClick = if (granted) null else onAction,
        showChevron = false,
        trailing = {
            if (granted) {
                StatusChip(stringResource(R.string.permissions_status_ready), Tone.Ok)
            } else {
                FilledTonalButton(
                    onClick = onAction,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(action, style = MaterialTheme.typography.labelMedium)
                }
            }
        },
    )
}

private fun openNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    runCatching { context.startActivity(intent) }
}

private fun requestBatteryUnrestricted(context: Context) {
    val intent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    )
    runCatching { context.startActivity(intent) }.onFailure {
        runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }
}


