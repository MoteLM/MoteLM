package dev.bicycle.app.ui.screens

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.bicycle.app.NativeWorker
import dev.bicycle.app.R
import dev.bicycle.app.core.DeviceInfo
import dev.bicycle.app.discovery.RouterCandidate
import dev.bicycle.app.discovery.RouterCandidates
import dev.bicycle.app.discovery.RouterDiscovery
import dev.bicycle.app.discovery.RouterMatcher
import dev.bicycle.app.pairing.PairingController
import dev.bicycle.app.pairing.PairingStore
import dev.bicycle.app.permissions.PermissionActions
import dev.bicycle.app.state.AppLog
import dev.bicycle.app.state.WorkerState
import dev.bicycle.app.state.WorkerStatus
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.ui.components.ConfirmDialog
import dev.bicycle.app.ui.components.InfoRow
import dev.bicycle.app.ui.components.LeadingIcon
import dev.bicycle.app.ui.components.LinkDiagnostics
import dev.bicycle.app.ui.components.PollWhileResumed
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.scan.QrScannerActivity
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.ui.theme.MonoFontFamily
import dev.bicycle.app.worker.WorkerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 配对与连接: context-aware QR pairing, LAN discovery and manual configuration. */
@Composable
fun ConnectScreen(onDone: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val store = remember { PairingStore(context) }
    val controller = remember { PairingController(context) }
    val viewModel: ConnectViewModel = viewModel()
    val discovery by viewModel.discovery.collectAsStateWithLifecycle()
    val status by WorkerState.status.collectAsStateWithLifecycle()

    var endpoint by rememberSaveable { mutableStateOf(store.endpoint) }
    var payload by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf(store.clientName) }
    var formError by remember { mutableStateOf<String?>(null) }
    var manualExpanded by rememberSaveable { mutableStateOf(false) }
    var scanViaDiscovery by remember { mutableStateOf(false) }

    val localProtocol = remember {
        if (NativeWorker.available()) {
            runCatching { NativeWorker.protocolVersion() }.getOrDefault(0)
        } else {
            0
        }
    }

    PollWhileResumed(2_000) { WorkerState.refreshStatic(context) }
    LaunchedEffect(Unit) { viewModel.startDiscovery() }

    fun connectNow() {
        PermissionActions.startOrRestartService(context)
    }

    val clipboard = remember { context.getSystemService(ClipboardManager::class.java) }

    fun copyText(label: String, value: String) {
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, value))
        UiMessages.show(context.getString(R.string.common_copied_named, label))
    }

    fun discoveredEndpoint(routerId: String): String? {
        if (routerId.isEmpty()) return null
        return discovery.candidates
            .firstOrNull { it.routerId.isNotEmpty() && it.routerId == routerId }
            ?.endpoint
    }

    fun pastePayload(expandForm: Boolean = true) {
        val text = clipboard
            ?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) {
            UiMessages.show(context.getString(R.string.connect_clipboard_empty))
            return
        }
        payload = text
        formError = null
        if (expandForm) manualExpanded = true
        controller.preview(text)?.let { preview ->
            val preferred = discoveredEndpoint(preview.routerId) ?: preview.endpoint
            if (preferred != null) endpoint = preferred
        }
        UiMessages.show(context.getString(R.string.connect_paste_filled))
    }

    val scanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val qr = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR)
            ?: return@rememberLauncherForActivityResult
        payload = qr
        store.pairingViaDiscovery = scanViaDiscovery
        val preferred = controller.preview(qr)?.let { discoveredEndpoint(it.routerId) }
        val error = controller.connectScanned(qr, name, preferred)
        if (error != null) {
            formError = error
            manualExpanded = true
            UiMessages.show(error)
        } else {
            endpoint = store.endpoint
            formError = null
            connectNow()
            UiMessages.show(context.getString(R.string.connect_pair_success))
            onDone()
        }
    }

    fun openScanner(viaDiscovery: Boolean = false) {
        scanViaDiscovery = viaDiscovery
        scanLauncher.launch(Intent(context, QrScannerActivity::class.java))
    }

    LaunchedEffect(discovery.candidates) {
        if (endpoint.isBlank()) {
            discovery.candidates
                .firstOrNull { RouterMatcher.matches(it, store.routerId, store.fingerprint) }
                ?.let { endpoint = it.endpoint }
        }
    }

    fun saveAndConnect(viaDiscovery: Boolean = false) {
        store.pairingViaDiscovery = viaDiscovery
        val error = controller.save(endpoint, payload, name)
        if (error != null) {
            formError = error
            manualExpanded = true
            UiMessages.show(error)
            return
        }
        formError = null
        connectNow()
        UiMessages.show(context.getString(R.string.connect_saved_connecting))
        onDone()
    }

    val isPaired = store.paired

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (isPaired) {
            // Paired priority: Current Connection -> Quick Re-pair Actions -> LAN Discovery -> Collapsible Manual
            ConnectionCard(
                status = status,
                paired = true,
                routerName = store.routerName,
                endpoint = store.endpoint,
                hasToken = store.deviceToken.isNotEmpty(),
                fingerprint = store.fingerprint,
                onCopyEndpoint = {
                    if (store.endpoint.isNotEmpty()) {
                        copyText(context.getString(R.string.connect_router_address), store.endpoint)
                    }
                },
                onCopyFingerprint = {
                    if (store.fingerprint.isNotEmpty()) {
                        copyText(context.getString(R.string.connect_cert_fingerprint), store.fingerprint)
                    }
                },
                onStart = { connectNow() },
                onReconnect = {
                    connectNow()
                    UiMessages.show(context.getString(R.string.connect_reconnecting))
                },
                onStop = {
                    WorkerService.stop(context)
                    UiMessages.show(context.getString(R.string.connect_disconnected))
                },
            )

            QuickRepairActionsRow(
                onScan = { openScanner() },
                onPaste = { pastePayload(expandForm = true) },
            )
        } else {
            // Unpaired priority: Prominent QR Pairing Hero -> LAN Discovery -> Manual Form
            QrPairingHeroCard(
                onScan = { openScanner() },
                onPaste = { pastePayload(expandForm = true) },
            )
        }

        // LAN Auto-Discovery Section (immediately visible without scrolling past manual inputs)
        SectionCard(
            title = stringResource(R.string.connect_discovery_title),
            subtitle = stringResource(R.string.connect_discovery_subtitle),
            icon = Icons.Filled.Wifi,
            trailing = {
                if (discovery.searching) {
                    TextButton(onClick = { viewModel.stopDiscovery() }) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.common_stop))
                    }
                } else {
                    TextButton(onClick = { viewModel.startDiscovery() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.connect_rescan))
                    }
                }
            },
        ) {
            if (discovery.candidates.isEmpty()) {
                Text(
                    if (discovery.searching) {
                        stringResource(R.string.connect_discovery_searching)
                    } else {
                        stringResource(R.string.connect_discovery_empty)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                discovery.candidates
                    .sortedWith(
                        compareByDescending<RouterCandidate> {
                            RouterMatcher.matches(it, store.routerId, store.fingerprint)
                        }.thenByDescending {
                            localProtocol == 0 ||
                                it.protocolVersion == 0 ||
                                it.protocolVersion == localProtocol
                        }.thenBy { it.name.lowercase() },
                    )
                    .forEach { candidate ->
                        CandidateRow(
                            candidate = candidate,
                            matched = RouterMatcher.matches(candidate, store.routerId, store.fingerprint),
                            paired = store.paired,
                            current = endpoint.trimEnd('/') == candidate.endpoint.trimEnd('/'),
                            online = status.online,
                            protocolMismatch = localProtocol != 0 &&
                                candidate.protocolVersion != 0 &&
                                candidate.protocolVersion != localProtocol,
                            onUse = {
                                endpoint = candidate.endpoint
                                formError = null
                                val matched = RouterMatcher.matches(
                                    candidate,
                                    store.routerId,
                                    store.fingerprint,
                                )
                                val identityKnown =
                                    store.routerId.isNotEmpty() || store.fingerprint.isNotEmpty()
                                when {
                                    !store.paired -> {
                                        if (payload.isNotBlank()) {
                                            saveAndConnect(viaDiscovery = true)
                                        } else {
                                            store.endpoint = candidate.endpoint
                                            if (store.fingerprint.isEmpty() &&
                                                candidate.fingerprint.isNotEmpty()
                                            ) {
                                                store.fingerprint = candidate.fingerprint
                                            }
                                            if (store.routerId.isEmpty() &&
                                                candidate.routerId.isNotEmpty()
                                            ) {
                                                store.routerId = candidate.routerId
                                            }
                                            store.pairingViaDiscovery = true
                                            store.pairRequest = true
                                            connectNow()
                                            UiMessages.show(context.getString(R.string.connect_pair_requested))
                                        }
                                    }
                                    identityKnown && !matched -> {
                                        manualExpanded = true
                                        UiMessages.show(context.getString(R.string.connect_new_router_filled))
                                    }
                                    else -> {
                                        store.endpoint = candidate.endpoint
                                        connectNow()
                                        UiMessages.show(
                                            context.getString(R.string.connect_connecting_named, candidate.name),
                                        )
                                    }
                                }
                            },
                        )
                    }
            }
        }

        // Collapsible Manual Configuration Card
        ManualConnectCard(
            expanded = manualExpanded || formError != null,
            onToggleExpand = { manualExpanded = !manualExpanded },
            paired = isPaired,
            endpoint = endpoint,
            onEndpointChange = {
                endpoint = it
                formError = null
            },
            payload = payload,
            onPayloadChange = {
                payload = it
                formError = null
            },
            name = name,
            onNameChange = { name = it },
            formError = formError,
            onPaste = { pastePayload(expandForm = false) },
            onSave = { saveAndConnect() },
        )

        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun QrPairingHeroCard(
    onScan: () -> Unit,
    onPaste: () -> Unit,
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
                    .padding(18.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    LeadingIcon(Icons.Filled.QrCodeScanner, boxSize = 52.dp, tone = Tone.Brand)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.connect_scan_pair_title), style = MaterialTheme.typography.titleLarge)
                        Text(
                            stringResource(R.string.connect_scan_pair_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = onScan,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.connect_scan_qr_button), style = MaterialTheme.typography.labelLarge)
                }
                OutlinedButton(
                    onClick = onPaste,
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.connect_paste_pair_link))
                }
            }
        }
    }
}

@Composable
private fun QuickRepairActionsRow(
    onScan: () -> Unit,
    onPaste: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FilledTonalButton(
            onClick = onScan,
            modifier = Modifier.weight(1f).height(44.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.connect_rescan_pair))
        }
        OutlinedButton(
            onClick = onPaste,
            modifier = Modifier.weight(1f).height(44.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.connect_paste_link))
        }
    }
}

/** Current router link and the actions that apply to it. */
@Composable
private fun ConnectionCard(
    status: WorkerStatus,
    paired: Boolean,
    routerName: String,
    endpoint: String,
    hasToken: Boolean,
    fingerprint: String,
    onCopyEndpoint: () -> Unit,
    onCopyFingerprint: () -> Unit,
    onStart: () -> Unit,
    onReconnect: () -> Unit,
    onStop: () -> Unit,
) {
    var confirmStop by remember { mutableStateOf(false) }
    val statusBadge = when {
        status.online -> stringResource(R.string.common_connected) to Tone.Ok
        status.serviceRunning -> stringResource(R.string.common_connecting) to Tone.Warn
        paired -> stringResource(R.string.connect_service_not_running) to Tone.Neutral
        else -> stringResource(R.string.common_unpaired) to Tone.Neutral
    }

    SectionCard(
        title = stringResource(R.string.connect_current_connection),
        icon = Icons.Filled.Hub,
        iconTone = statusBadge.second,
        highlighted = status.online,
        trailing = {
            StatusChip(statusBadge.first, statusBadge.second, withDot = true)
        },
    ) {
        InfoRow(stringResource(R.string.connect_router_name), routerName.ifEmpty { "Bicycle Router" })
        InfoRow(
            label = stringResource(R.string.connect_grpc_address),
            value = endpoint.ifEmpty { stringResource(R.string.common_not_set) },
            mono = endpoint.isNotEmpty(),
            onCopy = if (endpoint.isNotEmpty()) onCopyEndpoint else null,
        )
        if (paired) {
            InfoRow(
                stringResource(R.string.connect_auth_credentials),
                if (hasToken) {
                    stringResource(R.string.connect_device_token)
                } else {
                    stringResource(R.string.connect_pairing_key_once)
                },
            )
        }
        if (fingerprint.isNotEmpty()) {
            InfoRow(
                label = stringResource(R.string.connect_tls_fingerprint),
                value = fingerprint.take(22) + "…",
                mono = true,
                onCopy = onCopyFingerprint,
            )
        }
        if (!status.online && status.serviceRunning) {
            LinkDiagnostics(status.failedAttempts, status.linkError, status.retryInMs)
        }

        HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            when {
                status.serviceRunning -> {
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
                        Text(stringResource(R.string.connect_disconnect_service))
                    }
                    Button(
                        onClick = onReconnect,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.connect_reconnect_now))
                    }
                }
                paired -> Button(
                    onClick = onStart,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.connect_start_connection))
                }
            }
        }
    }

    if (confirmStop) {
        ConfirmDialog(
            title = stringResource(R.string.connect_disconnect_confirm_title),
            text = stringResource(R.string.connect_disconnect_confirm_message),
            confirmLabel = stringResource(R.string.connect_disconnect_confirm_action),
            destructive = true,
            onConfirm = {
                confirmStop = false
                onStop()
            },
            onDismiss = { confirmStop = false },
        )
    }
}

@Composable
private fun ManualConnectCard(
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    paired: Boolean,
    endpoint: String,
    onEndpointChange: (String) -> Unit,
    payload: String,
    onPayloadChange: (String) -> Unit,
    name: String,
    onNameChange: (String) -> Unit,
    formError: String?,
    onPaste: () -> Unit,
    onSave: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(18.dp)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = tokens.cardSurface,
        border = BorderStroke(1.dp, tokens.cardBorder),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LeadingIcon(Icons.Filled.Edit, boxSize = 34.dp, tone = Tone.Neutral)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.connect_manual_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.connect_manual_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = stringResource(
                        if (expanded) R.string.common_collapse else R.string.common_expand,
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HorizontalDivider(color = tokens.cardBorder)
                    OutlinedTextField(
                        value = endpoint,
                        onValueChange = onEndpointChange,
                        label = { Text(stringResource(R.string.connect_router_address_field)) },
                        placeholder = { Text("http://192.168.1.10:8444") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Next,
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = payload,
                        onValueChange = onPayloadChange,
                        label = { Text(stringResource(R.string.connect_pairing_info_label)) },
                        placeholder = { Text(stringResource(R.string.connect_pairing_info_placeholder)) },
                        supportingText = {
                            Text(stringResource(R.string.connect_pairing_info_help))
                        },
                        minLines = 2,
                        maxLines = 5,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                        shape = RoundedCornerShape(12.dp),
                        trailingIcon = {
                            Row {
                                IconButton(onClick = onPaste) {
                                    Icon(
                                        Icons.Filled.ContentPaste,
                                        contentDescription = stringResource(R.string.connect_paste_pairing_info),
                                    )
                                }
                                if (payload.isNotEmpty()) {
                                    IconButton(onClick = { onPayloadChange("") }) {
                                        Icon(
                                            Icons.Filled.Close,
                                            contentDescription = stringResource(R.string.connect_clear_pairing_info),
                                        )
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = onNameChange,
                        label = { Text(stringResource(R.string.connect_device_name_label)) },
                        singleLine = true,
                        supportingText = {
                            Text(stringResource(R.string.connect_device_name_help, DeviceInfo.defaultName()))
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { onSave() }),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    formError?.let { error ->
                        Text(
                            error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Button(
                        onClick = onSave,
                        enabled = endpoint.isNotBlank() || payload.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            stringResource(
                                if (paired) R.string.connect_save_reconnect else R.string.connect_save_start,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CandidateRow(
    candidate: RouterCandidate,
    matched: Boolean,
    paired: Boolean,
    current: Boolean,
    online: Boolean,
    protocolMismatch: Boolean,
    onUse: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = tokens.cardSurfaceSubtle,
        border = BorderStroke(
            1.dp,
            if (matched) tokens.brandBorder else tokens.cardBorder,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LeadingIcon(
                Icons.Filled.Router,
                boxSize = 36.dp,
                tone = when {
                    protocolMismatch -> Tone.Error
                    matched -> Tone.Ok
                    else -> Tone.Brand
                },
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        candidate.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (current) StatusChip(stringResource(R.string.connect_current), Tone.Brand)
                }
                Text(
                    candidate.endpoint +
                        if (candidate.protocolVersion > 0) " · v${candidate.protocolVersion}" else "",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        protocolMismatch -> stringResource(
                            R.string.connect_protocol_mismatch,
                            candidate.protocolVersion,
                        )
                        matched && current -> stringResource(R.string.connect_trusted_current)
                        matched -> stringResource(R.string.connect_trusted_switch)
                        paired -> stringResource(R.string.connect_identity_differs)
                        else -> stringResource(R.string.connect_request_pair_hint)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        protocolMismatch -> MaterialTheme.colorScheme.error
                        matched -> tokens.ok
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            val (label, enabled) = when {
                protocolMismatch -> stringResource(R.string.connect_version_mismatch) to false
                !paired -> stringResource(R.string.connect_request_pair) to true
                matched -> stringResource(
                    if (current && online) R.string.common_connected else R.string.connect_connect,
                ) to !(current && online)
                else -> stringResource(R.string.connect_fill_in) to true
            }
            FilledTonalButton(
                onClick = onUse,
                enabled = enabled,
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(label, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold))
            }
        }
    }
}

/** Discovery lives in a ViewModel so it survives rotation and stops with the route. */
class ConnectViewModel(application: Application) : AndroidViewModel(application) {
    data class DiscoveryState(
        val searching: Boolean = false,
        val candidates: List<RouterCandidate> = emptyList(),
    )

    private val _discovery = MutableStateFlow(DiscoveryState())
    val discovery: StateFlow<DiscoveryState> = _discovery.asStateFlow()

    private var browse: RouterDiscovery? = null

    fun startDiscovery() {
        if (browse != null) return
        _discovery.update { it.copy(searching = true) }
        AppLog.info(TAG, "开始搜索局域网内的路由端")
        browse = RouterDiscovery(
            getApplication(),
            onFound = { candidate ->
                _discovery.update {
                    it.copy(candidates = RouterCandidates.merge(it.candidates, candidate))
                }
            },
            onLost = { candidate ->
                _discovery.update {
                    it.copy(candidates = RouterCandidates.remove(it.candidates, candidate))
                }
            },
        ).also { it.start() }
    }

    fun stopDiscovery() {
        browse?.stop()
        browse = null
        _discovery.update { it.copy(searching = false) }
    }

    override fun onCleared() {
        stopDiscovery()
    }

    private companion object {
        const val TAG = "发现"
    }
}
