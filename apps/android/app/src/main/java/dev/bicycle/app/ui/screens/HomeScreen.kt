package dev.bicycle.app.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WifiFind
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.bicycle.app.R
import dev.bicycle.app.core.AppConfig
import dev.bicycle.app.core.EnginePrefs
import dev.bicycle.app.pairing.PairingController
import dev.bicycle.app.pairing.PairingStore
import dev.bicycle.app.permissions.PermissionActions
import dev.bicycle.app.state.WorkerState
import dev.bicycle.app.state.WorkerStatus
import dev.bicycle.app.state.profileOf
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.ui.components.BentoMetricTile
import dev.bicycle.app.ui.components.BicycleLogoMark
import dev.bicycle.app.ui.components.ConfirmDialog
import dev.bicycle.app.ui.components.LeadingIcon
import dev.bicycle.app.ui.components.LinkDiagnostics
import dev.bicycle.app.ui.components.ModelFamilyLogo
import dev.bicycle.app.ui.components.PollWhileResumed
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.SectionHeader
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.StatusDot
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.components.formatBytes
import dev.bicycle.app.ui.scan.QrScannerActivity
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.ui.theme.MonoFontFamily
import dev.bicycle.app.worker.WorkerService
import java.util.Locale

/** 概览: real-time inference node instrument panel & onboarding flow. */
@Composable
fun HomeScreen(
    onOpenConnect: () -> Unit,
    onOpenModels: () -> Unit = {},
    onOpenRepo: () -> Unit = {},
    onOpenTuning: () -> Unit = {},
    onOpenPermissions: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val status by WorkerState.status.collectAsStateWithLifecycle()
    val store = remember { PairingStore(context) }
    val enginePrefs = remember { EnginePrefs(context) }

    var resumeEpoch by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumeEpoch++ }

    val clientName = remember(resumeEpoch) { store.clientName }
    val defaultModel = remember(resumeEpoch) { enginePrefs.defaultModel }
    val kvType = remember(resumeEpoch) { enginePrefs.kvType.uppercase() }
    val loadMode = remember(resumeEpoch) { enginePrefs.loadMode }
    val lastNCtx = remember(resumeEpoch) { enginePrefs.lastNCtx }

    val batteryUnrestricted = remember(resumeEpoch) {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val notificationGranted = remember(resumeEpoch) {
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }
    val storageGranted = remember(resumeEpoch) { AppConfig.hasPublicAccess(context) }

    // 1-tap QR scan directly from the unpaired onboarding hero.
    val scanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val qr = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR)
            ?: return@rememberLauncherForActivityResult
        val controller = PairingController(context)
        store.pairingViaDiscovery = false
        val error = controller.connectScanned(qr, store.clientName, null)
        if (error != null) {
            UiMessages.show(error)
        } else {
            PermissionActions.startOrRestartService(context)
            WorkerState.refreshStatic(context)
            UiMessages.show(context.getString(R.string.home_pairing_success))
        }
    }

    PollWhileResumed(2_000) { WorkerState.refreshStatic(context) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (!status.paired) {
            UnpairedOnboardingHero(
                onScanQr = {
                    scanLauncher.launch(Intent(context, QrScannerActivity::class.java))
                },
                onOpenConnect = onOpenConnect,
            )
            OnboardingStepsCard()
            ReadinessCheckCard(
                notificationGranted = notificationGranted,
                batteryUnrestricted = batteryUnrestricted,
                storageGranted = storageGranted,
                onOpenPermissions = onOpenPermissions,
            )
        } else {
            NodeLinkHeroCard(
                status = status,
                clientName = clientName,
                onOpenConnect = onOpenConnect,
            )

            if (!batteryUnrestricted || (status.batteryPercent in 1..20 && !status.batteryCharging) || status.temperatureC >= 44f) {
                HealthAdvisoryBanner(
                    batteryUnrestricted = batteryUnrestricted,
                    batteryLow = status.batteryPercent in 1..20 && !status.batteryCharging,
                    tempHigh = status.temperatureC >= 44f,
                    onOpenPermissions = onOpenPermissions,
                )
            }

            ActiveEngineCard(
                status = status,
                defaultModel = defaultModel,
                kvType = kvType,
                loadMode = loadMode,
                lastNCtx = lastNCtx,
                onOpenModels = onOpenModels,
                onOpenRepo = onOpenRepo,
                onOpenTuning = onOpenTuning,
            )

            SectionHeader(stringResource(R.string.home_telemetry_header))
            TelemetryBentoGrid(status = status)
        }

        RuntimeFooter(status = status)
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun UnpairedOnboardingHero(
    onScanQr: () -> Unit,
    onOpenConnect: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(20.dp)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = tokens.cardSurface,
        border = BorderStroke(1.dp, tokens.brandBorder),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(tokens.heroGradientStart, tokens.heroGradientEnd),
                        ),
                    )
                    .padding(horizontal = 20.dp, vertical = 22.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        BicycleLogoMark(size = 42.dp)
                        StatusChip(stringResource(R.string.home_unpaired_chip), Tone.Brand, withDot = true)
                    }
                    Text(
                        stringResource(R.string.home_unpaired_title),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Text(
                        stringResource(R.string.home_unpaired_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onScanQr,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.home_scan_qr_button), style = MaterialTheme.typography.labelLarge)
                }
                OutlinedButton(
                    onClick = onOpenConnect,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.WifiFind, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.home_lan_or_manual_pairing))
                }
            }
        }
    }
}

@Composable
private fun OnboardingStepsCard() {
    SectionCard(title = stringResource(R.string.home_steps_title), icon = Icons.Filled.Hub) {
        StepItem(
            "1",
            stringResource(R.string.home_step1_title),
            stringResource(R.string.home_step1_detail),
        )
        StepItem(
            "2",
            stringResource(R.string.home_step2_title),
            stringResource(R.string.home_step2_detail),
        )
        StepItem(
            "3",
            stringResource(R.string.home_step3_title),
            stringResource(R.string.home_step3_detail),
        )
    }
}

@Composable
private fun StepItem(number: String, title: String, detail: String) {
    val tokens = BicycleThemeTokens.colors
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(tokens.brandContainer)
                .border(1.dp, tokens.brandBorder, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                number,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = MonoFontFamily,
                    fontWeight = FontWeight.Bold,
                ),
                color = tokens.onBrandContainer,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ReadinessCheckCard(
    notificationGranted: Boolean,
    batteryUnrestricted: Boolean,
    storageGranted: Boolean,
    onOpenPermissions: () -> Unit,
) {
    val readyCount = listOf(notificationGranted, batteryUnrestricted, storageGranted).count { it }
    val allReady = readyCount == 3
    SectionCard(
        title = stringResource(R.string.home_readiness_title),
        icon = Icons.Filled.Security,
        iconTone = if (allReady) Tone.Ok else Tone.Warn,
        trailing = {
            StatusChip(
                text = stringResource(R.string.home_readiness_count, readyCount),
                tone = if (allReady) Tone.Ok else Tone.Warn,
            )
        },
    ) {
        Text(
            if (allReady) {
                stringResource(R.string.home_readiness_ready_detail)
            } else {
                stringResource(R.string.home_readiness_todo_detail)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!allReady) {
            FilledTonalButton(
                onClick = onOpenPermissions,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(stringResource(R.string.home_configure_background_permissions))
            }
        }
    }
}

/** Primary connection topology & service control card for a paired phone. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NodeLinkHeroCard(
    status: WorkerStatus,
    clientName: String,
    onOpenConnect: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = BicycleThemeTokens.colors
    var confirmStop by remember { mutableStateOf(false) }

    val headline = when {
        status.generating -> stringResource(R.string.home_headline_generating)
        status.online && status.llmConnected -> stringResource(R.string.home_headline_connected_ready)
        status.online -> stringResource(R.string.home_headline_connected)
        status.serviceRunning && !status.sessionRunning ->
            stringResource(R.string.home_headline_session_not_running)
        status.serviceRunning && status.failedAttempts > 0 ->
            stringResource(R.string.home_headline_reconnecting)
        status.serviceRunning -> stringResource(R.string.home_headline_connecting)
        else -> stringResource(R.string.home_headline_service_stopped)
    }
    val endpointNotConfigured = stringResource(R.string.home_endpoint_not_configured)
    val endpointNotConfiguredAddress = stringResource(R.string.home_endpoint_not_configured_address)
    val subline = when {
        status.generating ->
            stringResource(
                R.string.home_subline_generating,
                status.generatingTokens,
                status.routerName.ifEmpty { "Bicycle Router" },
            )
        status.online && status.llmConnected ->
            stringResource(
                R.string.home_subline_connected,
                status.routerName.ifEmpty { "Bicycle Router" },
            )
        status.online ->
            stringResource(
                R.string.home_subline_waiting_llm,
                status.routerName.ifEmpty { "Bicycle Router" },
            )
        status.serviceRunning && status.failedAttempts > 0 ->
            stringResource(
                R.string.home_subline_reconnect_target,
                status.endpoint.ifEmpty { endpointNotConfigured },
            )
        status.serviceRunning ->
            stringResource(
                R.string.home_subline_handshaking,
                status.endpoint.ifEmpty { endpointNotConfiguredAddress },
            )
        else ->
            stringResource(R.string.home_subline_start_hint)
    }

    val tone = when {
        status.online -> Tone.Ok
        status.serviceRunning -> Tone.Warn
        else -> Tone.Neutral
    }
    val dotColor = when (tone) {
        Tone.Ok -> tokens.ok
        Tone.Warn -> tokens.warn
        else -> MaterialTheme.colorScheme.outline
    }

    val shape = RoundedCornerShape(20.dp)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = tokens.cardSurface,
        border = BorderStroke(
            width = if (status.generating) 1.5.dp else 1.dp,
            color = when {
                status.generating -> tokens.ok.copy(alpha = 0.7f)
                status.online -> tokens.okBorder
                status.serviceRunning -> tokens.warnBorder
                else -> tokens.cardBorder
            },
        ),
    ) {
        Column(
            modifier = Modifier.animateContentSize(),
        ) {
            // Clickable topology header -> opens ConnectScreen
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (status.online) {
                            Modifier.background(
                                Brush.horizontalGradient(
                                    colors = listOf(
                                        tokens.heroGradientStart.copy(alpha = 0.55f),
                                        tokens.heroGradientEnd.copy(alpha = 0.55f),
                                    ),
                                ),
                            )
                        } else {
                            Modifier
                        },
                    )
                    .clickable(onClick = onOpenConnect)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LeadingIcon(
                        icon = if (status.generating) Icons.Filled.Bolt else Icons.Filled.Hub,
                        boxSize = 42.dp,
                        tone = tone,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StatusDot(
                                color = dotColor,
                                pulsing = status.generating || (status.serviceRunning && !status.online),
                            )
                            Crossfade(
                                targetState = headline,
                                animationSpec = tween(180),
                                label = "hero-headline",
                            ) { text ->
                                Text(
                                    text,
                                    style = MaterialTheme.typography.titleLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Text(
                            subline,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        Icons.Filled.ChevronRight,
                        contentDescription = stringResource(R.string.home_pairing_details_content_desc),
                        tint = MaterialTheme.colorScheme.outline,
                    )
                }

                // Topology summary strip
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    StatusChip(stringResource(R.string.home_local_node_chip, clientName), Tone.Neutral)
                    if (status.endpoint.isNotEmpty()) {
                        StatusChip(
                            status.endpoint.removePrefix("http://").removePrefix("https://"),
                            Tone.Brand,
                            mono = true,
                        )
                    }
                }

                if (!status.online && status.serviceRunning) {
                    LinkDiagnostics(status.failedAttempts, status.linkError, status.retryInMs)
                }
            }

            HorizontalDivider(color = tokens.cardBorder)

            // Integrated Service Action Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (status.serviceRunning) {
                    OutlinedButton(
                        onClick = { confirmStop = true },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(
                            Icons.Filled.StopCircle,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                            tint = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.home_stop_service))
                    }
                    FilledTonalButton(
                        onClick = {
                            PermissionActions.restartService(context)
                            UiMessages.show(context.getString(R.string.home_headline_reconnecting))
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.home_reconnect_button))
                    }
                } else {
                    Button(
                        onClick = {
                            PermissionActions.startService(context)
                            UiMessages.show(context.getString(R.string.home_starting_service))
                        },
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(19.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.home_start_service), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }

    if (confirmStop) {
        ConfirmDialog(
            title = stringResource(R.string.home_stop_service_dialog_title),
            text = stringResource(R.string.home_stop_service_dialog_text),
            confirmLabel = stringResource(R.string.home_stop_service),
            destructive = true,
            onConfirm = {
                confirmStop = false
                WorkerService.stop(context)
                UiMessages.show(context.getString(R.string.home_service_stopped_toast))
            },
            onDismiss = { confirmStop = false },
        )
    }
}

/** Active model resident in `:llm`, engine tuning pills and quick actions. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveEngineCard(
    status: WorkerStatus,
    defaultModel: String,
    kvType: String,
    loadMode: String,
    lastNCtx: Int,
    onOpenModels: () -> Unit,
    onOpenRepo: () -> Unit,
    onOpenTuning: () -> Unit,
) {
    val loaded = status.activeModel.isNotEmpty() && status.llmConnected
    val chip = when {
        status.generating -> stringResource(R.string.home_engine_chip_generating) to Tone.Ok
        loaded -> stringResource(R.string.home_engine_chip_loaded) to Tone.Ok
        status.llmConnected -> stringResource(R.string.home_engine_chip_standby) to Tone.Neutral
        else -> stringResource(R.string.home_engine_chip_llm_not_ready) to Tone.Neutral
    }

    SectionCard(
        title = stringResource(R.string.home_engine_title),
        icon = Icons.Filled.Memory,
        iconTone = if (loaded) Tone.Ok else Tone.Brand,
        trailing = { StatusChip(chip.first, chip.second, withDot = status.generating || loaded) },
    ) {
        if (status.activeModel.isNotEmpty()) {
            val profile = remember(status.activeModel) { profileOf(status.activeModel) }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ModelFamilyLogo(modelId = status.activeModel, size = 44.dp)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            profile.displayName,
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            status.activeModel,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (profile.quant.isNotEmpty()) {
                        StatusChip(profile.quant, Tone.Brand, mono = true)
                    }
                    StatusChip("KV $kvType", Tone.Neutral, mono = true)
                    StatusChip(loadMode, Tone.Neutral, mono = true)
                    if (lastNCtx > 0) {
                        StatusChip("CTX $lastNCtx", Tone.Neutral, mono = true)
                    }
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.home_no_model_loaded),
                    style = MaterialTheme.typography.titleMedium,
                )
                val defaultHint = if (defaultModel.isNotEmpty()) {
                    stringResource(
                        R.string.home_default_model_hint,
                        profileOf(defaultModel).displayName,
                    )
                } else {
                    stringResource(R.string.home_no_default_model_hint)
                }
                Text(
                    defaultHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onOpenModels,
                contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
            ) {
                Icon(Icons.Filled.Memory, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.home_nav_models))
            }
            TextButton(
                onClick = onOpenRepo,
                contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
            ) {
                Icon(Icons.Filled.Storefront, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.home_nav_repo))
            }
            TextButton(
                onClick = onOpenTuning,
                contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
            ) {
                Icon(Icons.Filled.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.home_nav_tuning))
            }
        }
    }
}

/** 2x2 Bento grid presenting inference throughput, session count, RAM and thermal/battery. */
@Composable
private fun TelemetryBentoGrid(status: WorkerStatus) {
    val speedValue = when {
        status.generating -> "⚡ ${status.generatingTokens} tok"
        status.lastTokPerSec > 0.0 -> String.format(Locale.US, "%.1f tok/s", status.lastTokPerSec)
        else -> stringResource(R.string.home_speed_idle)
    }
    val speedDetail = when {
        status.generating -> stringResource(R.string.home_speed_decoding)
        status.lastTtftMs > 0 ->
            stringResource(R.string.home_speed_last_ttft, status.lastTtftMs)
        status.online -> stringResource(R.string.home_speed_waiting_router)
        else -> stringResource(R.string.home_speed_connect_hint)
    }

    val ramUsed = (status.ramTotalBytes - status.ramFreeBytes).coerceAtLeast(0L)
    val ramRatio = if (status.ramTotalBytes > 0L) {
        (ramUsed.toFloat() / status.ramTotalBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }
    val ramValue = if (status.ramTotalBytes > 0L) {
        stringResource(R.string.home_ram_available, formatBytes(status.ramFreeBytes))
    } else {
        stringResource(R.string.home_cpu_cores, status.cpuCores)
    }
    val ramDetail = if (status.ramTotalBytes > 0L) {
        stringResource(R.string.home_ram_detail, formatBytes(status.ramTotalBytes), status.cpuCores)
    } else {
        stringResource(R.string.home_cpu_inference_backend)
    }

    val batteryLow = status.batteryPercent in 1..20 && !status.batteryCharging
    val tempHigh = status.temperatureC >= 44f
    val tempWarn = status.temperatureC >= 39f
    val powerTone = when {
        batteryLow || tempHigh -> Tone.Error
        tempWarn || status.batteryPercent in 21..35 -> Tone.Warn
        else -> Tone.Ok
    }
    val chargingSuffix = stringResource(R.string.home_charging_suffix)
    val powerValue = buildString {
        append("${status.batteryPercent}%")
        if (status.batteryCharging) append(chargingSuffix)
    }
    val powerDetail = if (status.temperatureC > 0f) {
        stringResource(R.string.home_battery_temp, status.temperatureC)
    } else {
        stringResource(R.string.home_battery_normal)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BentoMetricTile(
                icon = Icons.Filled.Speed,
                label = stringResource(R.string.home_metric_speed),
                value = speedValue,
                detail = speedDetail,
                tone = if (status.generating || status.lastTokPerSec > 0) Tone.Ok else Tone.Brand,
                monoValue = status.lastTokPerSec > 0.0 || status.generating,
                modifier = Modifier.weight(1f),
            )
            BentoMetricTile(
                icon = Icons.Filled.Forum,
                label = stringResource(R.string.home_metric_session_requests),
                value = stringResource(R.string.home_requests_count, status.totalRequests),
                detail = stringResource(R.string.home_tokens_detail, status.totalTokensGenerated),
                tone = Tone.Brand,
                monoValue = true,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            BentoMetricTile(
                icon = Icons.Filled.DeveloperBoard,
                label = stringResource(R.string.home_metric_ram),
                value = ramValue,
                detail = ramDetail,
                tone = if ((ramRatio ?: 0f) > 0.88f) Tone.Warn else Tone.Brand,
                progress = ramRatio,
                modifier = Modifier.weight(1f),
            )
            BentoMetricTile(
                icon = if (status.batteryCharging) Icons.Filled.BatteryChargingFull else Icons.Filled.BatteryFull,
                label = stringResource(R.string.home_metric_power),
                value = powerValue,
                detail = powerDetail,
                tone = powerTone,
                progress = (status.batteryPercent / 100f).coerceIn(0f, 1f),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun HealthAdvisoryBanner(
    batteryUnrestricted: Boolean,
    batteryLow: Boolean,
    tempHigh: Boolean,
    onOpenPermissions: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val isUrgent = batteryLow || tempHigh
    val bg = if (isUrgent) MaterialTheme.colorScheme.errorContainer else tokens.warnContainer
    val fg = if (isUrgent) MaterialTheme.colorScheme.onErrorContainer else tokens.onWarnContainer
    val border = if (isUrgent) MaterialTheme.colorScheme.error.copy(alpha = 0.35f) else tokens.warnBorder
    val shape = RoundedCornerShape(14.dp)

    val message = when {
        tempHigh -> stringResource(R.string.home_advisory_temp_high)
        batteryLow -> stringResource(R.string.home_advisory_battery_low)
        else -> stringResource(R.string.home_advisory_battery_optimization)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .then(if (!batteryUnrestricted) Modifier.clickable(onClick = onOpenPermissions) else Modifier)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            Icons.Filled.Security,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(18.dp),
        )
        Text(
            message,
            style = MaterialTheme.typography.bodySmall,
            color = fg,
            modifier = Modifier.weight(1f),
        )
        if (!batteryUnrestricted) {
            Text(
                stringResource(R.string.home_advisory_enable_action),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = fg,
            )
        }
    }
}

@Composable
private fun RuntimeFooter(status: WorkerStatus) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            Icons.Filled.CheckCircle,
            contentDescription = null,
            modifier = Modifier.size(13.dp),
            tint = if (status.nativeAvailable) {
                BicycleThemeTokens.colors.ok
            } else {
                MaterialTheme.colorScheme.outline
            },
        )
        Spacer(Modifier.width(6.dp))
        val runtimeLabel = if (status.nativeAvailable) {
            stringResource(R.string.home_runtime_loaded)
        } else {
            stringResource(R.string.home_runtime_preview_only)
        }
        val runtimeText = buildString {
            append(runtimeLabel)
            if (status.version.isNotEmpty()) {
                append(" · ")
                append(status.version)
            }
        }
        Text(
            runtimeText,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
