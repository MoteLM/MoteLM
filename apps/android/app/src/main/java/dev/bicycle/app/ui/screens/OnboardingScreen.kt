package dev.bicycle.app.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.bicycle.app.ModelStorage
import dev.bicycle.app.R
import dev.bicycle.app.core.AppConfig
import dev.bicycle.app.pairing.PairingController
import dev.bicycle.app.pairing.PairingStore
import dev.bicycle.app.permissions.PermissionPrefs
import dev.bicycle.app.ui.components.BicycleAppBadge
import dev.bicycle.app.ui.components.LeadingIcon
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.SectionHeader
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.scan.QrScannerActivity
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.ui.theme.MonoFontFamily

/**
 * First-launch setup guide.
 *
 * Shared storage access is mandatory: models live in public
 * `<volume>/Bicycle/models` so reinstalling/updating the app never loses
 * multi-GB weights, and the app no longer silently falls back to private
 * storage (which split `state.json` between directories and caused repeated
 * downloads / inconsistent model state). Notifications and battery exemption
 * are recommended steps the user may finish later in 设置 → 保活与权限.
 */
@Composable
fun OnboardingScreen(
    alreadyCompleted: Boolean,
    onComplete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val tokens = BicycleThemeTokens.colors
    var epoch by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { epoch++ }

    val storageGranted = remember(epoch) { ModelStorage.hasPublicAccess(context) }
    val notificationGranted = remember(epoch) {
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }
    val batteryUnrestricted = remember(epoch) {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val storagePath = remember(epoch) { AppConfig.publicDir(context).absolutePath }
    val permissionPrefs = remember { PermissionPrefs(context) }
    LaunchedEffect(notificationGranted) {
        if (notificationGranted) permissionPrefs.recordNotificationResult(true)
    }
    val notificationNeedsSettings = remember(epoch, notificationGranted) {
        !notificationGranted && permissionPrefs.notificationDenied
    }

    val legacyStorageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { epoch++ }
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionPrefs.recordNotificationResult(granted)
        epoch++
    }
    var scanError by remember { mutableStateOf<String?>(null) }
    val scanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val qr = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR)
            ?: return@rememberLauncherForActivityResult
        val store = PairingStore(context)
        store.pairingViaDiscovery = false
        val error = PairingController(context).connectScanned(qr, store.clientName, null)
        if (error != null) {
            scanError = error
        } else {
            scanError = null
            onComplete()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        tokens.heroGradientStart,
                        MaterialTheme.colorScheme.background,
                        MaterialTheme.colorScheme.background,
                    ),
                ),
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .systemBarsPadding()
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            BrandHeader(alreadyCompleted = alreadyCompleted)

            if (alreadyCompleted) {
                SectionCard(
                    title = stringResource(R.string.onboarding_storage_revoked_title),
                    icon = Icons.Filled.Security,
                    iconTone = Tone.Warn,
                    highlighted = true,
                    trailing = { StatusChip(stringResource(R.string.onboarding_reauth_needed), Tone.Warn) },
                ) {
                    Text(
                        stringResource(R.string.onboarding_storage_revoked_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                ProgressCard(
                    storageGranted = storageGranted,
                    notificationGranted = notificationGranted,
                    batteryUnrestricted = batteryUnrestricted,
                )
            }

            SectionHeader(stringResource(R.string.onboarding_required_permissions_header))
            PermissionGuideCard(
                icon = Icons.Filled.Folder,
                title = stringResource(R.string.onboarding_shared_storage_title),
                granted = storageGranted,
                grantedLabel = stringResource(R.string.onboarding_storage_granted_label),
                actionLabel = if (Build.VERSION.SDK_INT >= 30) {
                    stringResource(R.string.onboarding_action_grant_all_files)
                } else {
                    stringResource(R.string.onboarding_action_grant_storage)
                },
                detail = if (storageGranted) {
                    stringResource(R.string.onboarding_storage_granted_detail)
                } else {
                    stringResource(R.string.onboarding_storage_required_detail)
                },
                extra = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(tokens.cardSurfaceSubtle)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                Icons.Filled.Storage,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                storagePath,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                            )
                        }
                        Text(
                            if (Build.VERSION.SDK_INT >= 30) {
                                stringResource(R.string.onboarding_all_files_hint)
                            } else {
                                stringResource(R.string.onboarding_legacy_storage_hint)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                onAction = {
                    if (Build.VERSION.SDK_INT >= 30) {
                        ModelStorage.openAllFilesSettings(context)
                    } else {
                        legacyStorageLauncher.launch(
                            arrayOf(
                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE,
                            ),
                        )
                    }
                },
                highlighted = !storageGranted,
            )

            if (!alreadyCompleted) {
                SectionHeader(stringResource(R.string.onboarding_recommended_settings_header))
                PermissionGuideCard(
                    icon = Icons.Filled.Notifications,
                    title = stringResource(R.string.onboarding_notification_title),
                    granted = notificationGranted,
                    grantedLabel = stringResource(R.string.onboarding_notification_granted_label),
                    actionLabel = if (notificationNeedsSettings) {
                        stringResource(R.string.onboarding_action_open_notification_settings)
                    } else {
                        stringResource(R.string.onboarding_action_enable_notifications)
                    },
                    detail = when {
                        notificationGranted ->
                            stringResource(R.string.onboarding_notification_granted_detail)
                        notificationNeedsSettings ->
                            stringResource(R.string.onboarding_notification_denied_detail)
                        else ->
                            stringResource(R.string.onboarding_notification_required_detail)
                    },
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
                PermissionGuideCard(
                    icon = Icons.Filled.BatteryFull,
                    title = stringResource(R.string.onboarding_battery_title),
                    granted = batteryUnrestricted,
                    grantedLabel = stringResource(R.string.onboarding_battery_granted_label),
                    actionLabel = stringResource(R.string.onboarding_action_open_settings),
                    detail = if (batteryUnrestricted) {
                        stringResource(R.string.onboarding_battery_granted_detail)
                    } else {
                        stringResource(R.string.onboarding_battery_required_detail)
                    },
                    onAction = { requestBatteryUnrestricted(context) },
                )
            }

            SectionCard(title = stringResource(R.string.onboarding_next_title), icon = Icons.Filled.PlayArrow) {
                Text(
                    stringResource(R.string.onboarding_next_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (storageGranted && !alreadyCompleted) {
                    FilledTonalButton(
                        onClick = {
                            scanError = null
                            scanLauncher.launch(Intent(context, QrScannerActivity::class.java))
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Icon(
                            Icons.Filled.QrCodeScanner,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.onboarding_scan_now_button),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    scanError?.let { message ->
                        Text(
                            stringResource(R.string.onboarding_pair_failed, message),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            Spacer(Modifier.height(2.dp))
            Button(
                onClick = onComplete,
                enabled = storageGranted,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(
                    if (storageGranted) Icons.Filled.CheckCircle else Icons.Filled.Folder,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        !storageGranted -> stringResource(R.string.onboarding_complete_button_need_storage)
                        alreadyCompleted -> stringResource(R.string.onboarding_complete_button_restored)
                        else -> stringResource(R.string.onboarding_complete_button_finish)
                    },
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            if (!storageGranted) {
                Text(
                    stringResource(R.string.onboarding_authorize_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun BrandHeader(alreadyCompleted: Boolean) {
    val tokens = BicycleThemeTokens.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BicycleAppBadge(boxSize = 48.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (alreadyCompleted) {
                        "Bicycle Worker"
                    } else {
                        stringResource(R.string.onboarding_welcome_title)
                    },
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    stringResource(R.string.onboarding_tagline),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(tokens.brandContainer.copy(alpha = 0.7f))
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Text(
                if (alreadyCompleted) {
                    stringResource(R.string.onboarding_banner_restored)
                } else {
                    stringResource(R.string.onboarding_banner_first_launch)
                },
                style = MaterialTheme.typography.bodySmall,
                color = tokens.onBrandContainer,
            )
        }
    }
}

@Composable
private fun ProgressCard(
    storageGranted: Boolean,
    notificationGranted: Boolean,
    batteryUnrestricted: Boolean,
) {
    val tokens = BicycleThemeTokens.colors
    val readyCount = listOf(storageGranted, notificationGranted, batteryUnrestricted).count { it }
    SectionCard(
        title = if (storageGranted) {
            stringResource(R.string.onboarding_progress_title_ready)
        } else {
            stringResource(R.string.onboarding_progress_title_todo)
        },
        icon = if (storageGranted) Icons.Filled.CheckCircle else Icons.Filled.Security,
        iconTone = if (storageGranted) Tone.Ok else Tone.Warn,
        trailing = {
            StatusChip(
                stringResource(R.string.onboarding_progress_count, readyCount),
                if (readyCount == 3) Tone.Ok else Tone.Warn,
            )
        },
    ) {
        HorizontalDivider(color = tokens.cardBorder)
        GuideStep(
            number = "1",
            title = stringResource(R.string.onboarding_step1_title),
            detail = if (storageGranted) {
                stringResource(R.string.onboarding_step1_detail_ready)
            } else {
                stringResource(R.string.onboarding_step1_detail_required)
            },
            done = storageGranted,
            required = true,
        )
        GuideStep(
            number = "2",
            title = stringResource(R.string.onboarding_step2_title),
            detail = if (notificationGranted && batteryUnrestricted) {
                stringResource(R.string.onboarding_step2_detail_ready)
            } else {
                stringResource(R.string.onboarding_step2_detail_recommended)
            },
            done = notificationGranted && batteryUnrestricted,
            required = false,
        )
        GuideStep(
            number = "3",
            title = stringResource(R.string.onboarding_step3_title),
            detail = if (storageGranted) {
                stringResource(R.string.onboarding_step3_detail_ready)
            } else {
                stringResource(R.string.onboarding_step3_detail_wait_storage)
            },
            done = false,
            required = false,
        )
    }
}

@Composable
private fun GuideStep(
    number: String,
    title: String,
    detail: String,
    done: Boolean,
    required: Boolean,
) {
    val tokens = BicycleThemeTokens.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(50))
                .background(if (done) tokens.okContainer else tokens.brandContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                number,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = MonoFontFamily,
                    fontWeight = FontWeight.Bold,
                ),
                color = if (done) tokens.onOkContainer else tokens.onBrandContainer,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold))
            Text(
                detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (required && !done) StatusChip(stringResource(R.string.onboarding_chip_required), Tone.Warn)
        else if (done) StatusChip(stringResource(R.string.onboarding_chip_done), Tone.Ok)
    }
}

@Composable
private fun PermissionGuideCard(
    icon: ImageVector,
    title: String,
    granted: Boolean,
    grantedLabel: String,
    actionLabel: String,
    detail: String,
    onAction: () -> Unit,
    highlighted: Boolean = false,
    extra: (@Composable () -> Unit)? = null,
) {
    val tokens = BicycleThemeTokens.colors
    SectionCard(
        title = title,
        icon = icon,
        iconTone = if (granted) Tone.Ok else Tone.Warn,
        highlighted = highlighted,
        trailing = {
            if (granted) StatusChip(grantedLabel, Tone.Ok, withDot = true)
            else StatusChip(stringResource(R.string.onboarding_chip_pending), Tone.Warn)
        },
    ) {
        Text(
            detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (extra != null) extra()
        if (!granted) {
            FilledTonalButton(
                onClick = onAction,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            ) {
                LeadingIcon(icon = icon, boxSize = 22.dp, tone = Tone.Brand)
                Spacer(Modifier.width(8.dp))
                Text(actionLabel, style = MaterialTheme.typography.labelLarge)
            }
        } else if (highlighted) {
            HorizontalDivider(color = tokens.cardBorder)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = tokens.ok,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    stringResource(R.string.onboarding_storage_ready_message),
                    style = MaterialTheme.typography.labelMedium,
                    color = tokens.onOkContainer,
                )
            }
        }
    }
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
