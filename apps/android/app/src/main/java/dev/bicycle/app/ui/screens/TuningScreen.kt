package dev.bicycle.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.bicycle.app.R
import dev.bicycle.app.core.DeviceInfo
import dev.bicycle.app.core.EnginePrefs
import dev.bicycle.app.state.WorkerState
import dev.bicycle.app.state.profileOf
import dev.bicycle.app.worker.WorkerService
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.ui.components.InfoRow
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.StatusChip
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.theme.BicycleThemeTokens
import dev.bicycle.app.ui.theme.MonoFontFamily
import org.json.JSONObject
import java.util.Locale

private data class EngineDraft(
    val autoTune: Boolean,
    val threads: String,
    val threadsManual: Boolean,
    val kvType: String,
    val kvManual: Boolean,
    val loadMode: String,
    val loadManual: Boolean,
    val ctxCap: String,
    val ctxManual: Boolean,
    val gpuLayers: String,
    val gpuManual: Boolean,
)

private fun Boolean.flag(): String = if (this) "1" else "0"

private fun String.flag(): Boolean = this == "1"

private val EngineDraftSaver = listSaver<EngineDraft, String>(
    save = {
        listOf(
            it.autoTune.flag(),
            it.threads,
            it.threadsManual.flag(),
            it.kvType,
            it.kvManual.flag(),
            it.loadMode,
            it.loadManual.flag(),
            it.ctxCap,
            it.ctxManual.flag(),
            it.gpuLayers,
            it.gpuManual.flag(),
        )
    },
    restore = {
        EngineDraft(
            autoTune = it[0].flag(),
            threads = it[1],
            threadsManual = it[2].flag(),
            kvType = it[3],
            kvManual = it[4].flag(),
            loadMode = it[5],
            loadManual = it[6].flag(),
            ctxCap = it[7],
            ctxManual = it[8].flag(),
            gpuLayers = it[9],
            gpuManual = it[10].flag(),
        )
    },
)

private fun EnginePrefs.draft() = EngineDraft(
    autoTune = autoTune,
    threads = threads.toString(),
    threadsManual = threadsManual,
    kvType = kvType,
    kvManual = kvManual,
    loadMode = loadMode,
    loadManual = loadManual,
    ctxCap = ctxCap.toString(),
    ctxManual = ctxManual,
    gpuLayers = gpuLayers.toString(),
    gpuManual = gpuManual,
)

private fun EnginePrefs.applyDraft(draft: EngineDraft) {
    autoTune = draft.autoTune
    threads = draft.threads.toIntOrNull() ?: 0
    threadsManual = draft.threadsManual
    kvType = draft.kvType
    kvManual = draft.kvManual
    loadMode = draft.loadMode
    loadManual = draft.loadManual
    ctxCap = draft.ctxCap.toIntOrNull() ?: 0
    ctxManual = draft.ctxManual
    gpuLayers = draft.gpuLayers.toIntOrNull() ?: 0
    gpuManual = draft.gpuManual
}

private val DEFAULT_ENGINE_DRAFT = EngineDraft(
    autoTune = true,
    threads = "0",
    threadsManual = false,
    kvType = EnginePrefs.KV_Q8_0,
    kvManual = false,
    loadMode = EnginePrefs.LOAD_MLOCK,
    loadManual = false,
    ctxCap = "0",
    ctxManual = false,
    gpuLayers = "0",
    gpuManual = false,
)

/**
 * 模型优化: interactive engine parameters applied on model load.
 */
@Composable
fun TuningScreen(
    onOpenModels: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val status by WorkerState.status.collectAsStateWithLifecycle()
    val cpuCores = remember { DeviceInfo.cpuCores() }

    val engine = remember { EnginePrefs(context) }
    var engineDraft by rememberSaveable(stateSaver = EngineDraftSaver) {
        mutableStateOf(engine.draft())
    }
    var engineBaseline by rememberSaveable(stateSaver = EngineDraftSaver) {
        mutableStateOf(engine.draft())
    }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    val engineDirty = engineDraft != engineBaseline
    var calibrationRevision by remember { mutableIntStateOf(0) }
    val calibration = remember(status.calibrationResult, status.activeModel, calibrationRevision) {
        engine.calibration()
    }
    val calibrationMatches = remember(status.activeModel, calibrationRevision) {
        engine.calibrationValid(status.activeModel)
    }
    val calibrationApplies = engineDraft.autoTune &&
        !engineDraft.threadsManual &&
        calibrationMatches

    var defaultModel by remember { mutableStateOf(engine.defaultModel) }
    var lastNCtx by remember { mutableIntStateOf(engine.lastNCtx) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        defaultModel = engine.defaultModel
        lastNCtx = engine.lastNCtx
        calibrationRevision++
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SectionCard(
            title = stringResource(R.string.tuning_resident_title),
            icon = Icons.Filled.Memory,
            trailing = {
                if (status.activeModel.isNotEmpty()) {
                    StatusChip(stringResource(R.string.common_running), Tone.Ok, withDot = true)
                } else {
                    StatusChip(stringResource(R.string.tuning_standby), Tone.Neutral)
                }
            },
        ) {
            InfoRow(
                stringResource(R.string.tuning_resident_model),
                if (status.activeModel.isNotEmpty()) {
                    profileOf(status.activeModel).displayName
                } else {
                    stringResource(R.string.tuning_not_loaded)
                },
            )
            InfoRow(
                stringResource(R.string.tuning_last_context),
                if (lastNCtx > 0) "$lastNCtx tokens" else stringResource(R.string.tuning_decided_by_router),
                mono = lastNCtx > 0,
            )
            if (status.engineConfig.isNotEmpty()) {
                InfoRow(
                    stringResource(R.string.tuning_last_load_params),
                    engineConfigSummary(status.engineConfig),
                )
            }
            InfoRow(
                stringResource(R.string.tuning_default_preload_model),
                if (defaultModel.isNotEmpty()) {
                    profileOf(defaultModel).displayName
                } else {
                    stringResource(R.string.common_not_set)
                },
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onOpenModels) {
                    Text(stringResource(R.string.tuning_go_models))
                }
            }
        }

        SectionCard(
            title = stringResource(R.string.tuning_calibration_title),
            subtitle = stringResource(R.string.tuning_calibration_subtitle),
            icon = Icons.Filled.Tune,
            trailing = {
                when {
                    status.calibrating -> StatusChip(
                        stringResource(R.string.tuning_calibrating),
                        Tone.Warn,
                        withDot = true,
                    )
                    calibration == null -> Unit
                    calibrationApplies -> StatusChip(stringResource(R.string.tuning_calibration_applied), Tone.Ok)
                    calibrationMatches -> StatusChip(
                        stringResource(R.string.tuning_calibration_user_priority),
                        Tone.Neutral,
                    )
                    else -> StatusChip(stringResource(R.string.tuning_calibration_not_applicable), Tone.Neutral)
                }
            },
        ) {
            Text(
                stringResource(R.string.tuning_calibration_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = { WorkerService.calibrate(context) },
                    enabled = status.serviceRunning &&
                        status.activeModel.isNotEmpty() &&
                        !status.calibrating,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        stringResource(
                            if (status.calibrating) {
                                R.string.tuning_calibrating_ellipsis
                            } else {
                                R.string.tuning_start_calibration
                            },
                        ),
                    )
                }
                OutlinedButton(
                    onClick = {
                        engine.clearCalibration()
                        WorkerState.publishCalibration()
                        calibrationRevision++
                    },
                    enabled = calibration != null && !status.calibrating,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.tuning_clear_calibration))
                }
            }
            if (status.calibrationError.isNotEmpty()) {
                Text(
                    status.calibrationError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (calibration != null) {
                InfoRow(stringResource(R.string.tuning_calibration_result), calibrationSummary(calibration))
                when {
                    !calibrationMatches -> TuningHint(
                        stringResource(
                            R.string.tuning_calibration_other_model_line,
                            engine.calibrationModel.ifEmpty { stringResource(R.string.tuning_other_model) },
                        ),
                    )
                    !engineDraft.autoTune -> TuningHint(stringResource(R.string.tuning_manual_mode_hint))
                    engineDraft.threadsManual -> TuningHint(stringResource(R.string.tuning_threads_manual_hint))
                }
            } else if (status.activeModel.isEmpty()) {
                TuningHint(stringResource(R.string.tuning_load_model_first_hint))
            }
        }

        SectionCard(
            title = stringResource(R.string.tuning_recommended_title),
            subtitle = stringResource(R.string.tuning_recommended_subtitle),
            icon = Icons.Filled.Tune,
            highlighted = engineDirty,
            trailing = { if (engineDirty) StatusChip(stringResource(R.string.tuning_unsaved), Tone.Warn) },
        ) {
            GroupLabel(stringResource(R.string.tuning_param_mode))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = engineDraft.autoTune,
                    onClick = { engineDraft = engineDraft.copy(autoTune = true) },
                    label = { Text(stringResource(R.string.tuning_mode_auto_recommended)) },
                )
                FilterChip(
                    selected = !engineDraft.autoTune,
                    onClick = { engineDraft = engineDraft.copy(autoTune = false) },
                    label = { Text(stringResource(R.string.tuning_mode_manual)) },
                )
            }
            TuningHint(
                if (engineDraft.autoTune) {
                    stringResource(R.string.tuning_auto_mode_hint)
                } else {
                    stringResource(R.string.tuning_manual_mode_hint)
                },
            )
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)
                GroupHeader(
                    label = stringResource(R.string.tuning_threads_header, cpuCores),
                    manual = engineDraft.threadsManual,
                    showMode = engineDraft.autoTune,
                ) { engineDraft = engineDraft.copy(threadsManual = it) }
                    val threadPresets = mutableListOf(
                        "0" to stringResource(R.string.tuning_threads_auto_recommended),
                    )
                    for (threads in listOf(4, 6, 8)) {
                        if (threads <= cpuCores) {
                            threadPresets += threads.toString() to
                                stringResource(R.string.tuning_threads_preset, threads)
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        threadPresets.forEach { (valStr, label) ->
                            FilterChip(
                                selected = engineDraft.threads == valStr,
                                onClick = { engineDraft = engineDraft.copy(threads = valStr) },
                                label = { Text(label) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = engineDraft.threads,
                        onValueChange = { value ->
                            engineDraft = engineDraft.copy(threads = value.filter(Char::isDigit).take(2))
                        },
                        label = { Text(stringResource(R.string.tuning_custom_threads)) },
                        supportingText = {
                            Text(stringResource(R.string.tuning_custom_threads_help))
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)

                    GroupHeader(
                        label = stringResource(R.string.tuning_kv_title),
                        manual = engineDraft.kvManual,
                        showMode = engineDraft.autoTune,
                    ) { engineDraft = engineDraft.copy(kvManual = it) }
                    OptionChoiceCard(
                        title = stringResource(R.string.tuning_kv_q8_title),
                        badge = stringResource(R.string.tuning_default_badge),
                        detail = stringResource(R.string.tuning_kv_q8_detail),
                        selected = engineDraft.kvType == EnginePrefs.KV_Q8_0,
                        onClick = { engineDraft = engineDraft.copy(kvType = EnginePrefs.KV_Q8_0) },
                    )
                    OptionChoiceCard(
                        title = stringResource(R.string.tuning_kv_f16_title),
                        badge = null,
                        detail = stringResource(R.string.tuning_kv_f16_detail),
                        selected = engineDraft.kvType == EnginePrefs.KV_F16,
                        onClick = { engineDraft = engineDraft.copy(kvType = EnginePrefs.KV_F16) },
                    )

                    HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)

                    GroupHeader(
                        label = stringResource(R.string.tuning_load_title),
                        manual = engineDraft.loadManual,
                        showMode = engineDraft.autoTune,
                    ) { engineDraft = engineDraft.copy(loadManual = it) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TuningChip(
                            stringResource(R.string.tuning_load_mlock),
                            engineDraft.loadMode == EnginePrefs.LOAD_MLOCK,
                        ) {
                            engineDraft = engineDraft.copy(loadMode = EnginePrefs.LOAD_MLOCK)
                        }
                        TuningChip("mmap + mlock", engineDraft.loadMode == EnginePrefs.LOAD_MMAP_MLOCK) {
                            engineDraft = engineDraft.copy(loadMode = EnginePrefs.LOAD_MMAP_MLOCK)
                        }
                        TuningChip("mmap", engineDraft.loadMode == EnginePrefs.LOAD_MMAP) {
                            engineDraft = engineDraft.copy(loadMode = EnginePrefs.LOAD_MMAP)
                        }
                        TuningChip(stringResource(R.string.common_auto), engineDraft.loadMode == EnginePrefs.LOAD_AUTO) {
                            engineDraft = engineDraft.copy(loadMode = EnginePrefs.LOAD_AUTO)
                        }
                    }
                    TuningHint(
                        when (engineDraft.loadMode) {
                            EnginePrefs.LOAD_AUTO -> stringResource(R.string.tuning_load_auto_hint)
                            EnginePrefs.LOAD_MMAP -> stringResource(R.string.tuning_load_mmap_hint)
                            EnginePrefs.LOAD_MLOCK -> stringResource(R.string.tuning_load_mlock_hint)
                            else -> stringResource(R.string.tuning_load_mmap_mlock_hint)
                        },
                    )

                    HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)

                    // Collapsible Advanced Parameters
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { advancedExpanded = !advancedExpanded }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.tuning_advanced_title), style = MaterialTheme.typography.titleSmall)
                            Text(
                                stringResource(R.string.tuning_advanced_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            if (advancedExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    AnimatedVisibility(visible = advancedExpanded) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            GroupHeader(
                                label = stringResource(R.string.tuning_ctx_cap_title),
                                manual = engineDraft.ctxManual,
                                showMode = engineDraft.autoTune,
                            ) { engineDraft = engineDraft.copy(ctxManual = it) }
                            val ctxPresets = listOf(
                                "0" to stringResource(R.string.tuning_ctx_unlimited),
                                "4096" to "4K",
                                "8192" to "8K",
                                "16384" to "16K",
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ctxPresets.forEach { (valStr, label) ->
                                    FilterChip(
                                        selected = engineDraft.ctxCap == valStr,
                                        onClick = { engineDraft = engineDraft.copy(ctxCap = valStr) },
                                        label = { Text(stringResource(R.string.tuning_ctx_preset, label)) },
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = engineDraft.ctxCap,
                                onValueChange = { value ->
                                    engineDraft = engineDraft.copy(ctxCap = value.filter(Char::isDigit).take(6))
                                },
                                label = { Text(stringResource(R.string.tuning_ctx_cap_label)) },
                                supportingText = {
                                    Text(stringResource(R.string.tuning_ctx_cap_help))
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            GroupHeader(
                                label = stringResource(R.string.tuning_gpu_layers),
                                manual = engineDraft.gpuManual,
                                showMode = engineDraft.autoTune,
                            ) { engineDraft = engineDraft.copy(gpuManual = it) }
                            OutlinedTextField(
                                value = engineDraft.gpuLayers,
                                onValueChange = { value ->
                                    engineDraft = engineDraft.copy(gpuLayers = value.filter(Char::isDigit).take(3))
                                },
                                label = { Text(stringResource(R.string.tuning_gpu_layers)) },
                                supportingText = { Text(stringResource(R.string.tuning_gpu_layers_help)) },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

            HorizontalDivider(color = BicycleThemeTokens.colors.cardBorder)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = {
                        engineDraft = DEFAULT_ENGINE_DRAFT
                        UiMessages.show(context.getString(R.string.tuning_defaults_filled))
                    },
                    enabled = engineDraft != DEFAULT_ENGINE_DRAFT,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.RestartAlt, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.tuning_restore_defaults))
                }
                Button(
                    onClick = {
                        engine.applyDraft(engineDraft)
                        engineBaseline = engineDraft
                        UiMessages.show(
                            context.getString(
                                if (engineDraft.autoTune) {
                                    R.string.tuning_saved_auto
                                } else {
                                    R.string.tuning_saved_manual
                                },
                            ),
                        )
                    },
                    enabled = engineDirty,
                    modifier = Modifier.weight(1f).height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Filled.Save, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.tuning_save_config))
                }
            }
        }
    }
}

/** One-line summary of the JSON published by the `:llm` engine. */
@Composable
private fun engineConfigSummary(json: String): String {
    val obj = runCatching { JSONObject(json) }.getOrNull() ?: return json
    val kv = obj.optString("kv_type").uppercase().ifEmpty { "?" }
    val load = when (obj.optString("load_mode")) {
        "mlock" -> "mlock"
        "mmap" -> "mmap"
        "mmap_mlock" -> "mmap+mlock"
        else -> stringResource(R.string.common_auto)
    }
    return buildString {
        append("ctx ${obj.optInt("n_ctx")} · KV $kv · $load")
        append(" · ")
        append(
            stringResource(
                R.string.tuning_summary_threads,
                obj.optInt("n_threads"),
                obj.optInt("n_threads_batch"),
            ),
        )
        append(" · ")
        append(
            stringResource(
                R.string.tuning_summary_batch,
                obj.optInt("n_batch"),
                obj.optInt("n_ubatch"),
            ),
        )
        val gpu = obj.optInt("n_gpu_layers", 0)
        if (gpu > 0) {
            append(" · ")
            append(stringResource(R.string.tuning_summary_gpu_layers, gpu))
        }
        val tenthsOfGb = obj.optLong("budget_bytes", 0L) * 10 / (1024L * 1024 * 1024)
        if (tenthsOfGb > 0) {
            append(" · ")
            append(
                stringResource(
                    R.string.tuning_summary_budget,
                    "${tenthsOfGb / 10}.${tenthsOfGb % 10}",
                ),
            )
        }
    }
}

/** One-line summary of a CPU calibration result. */
@Composable
private fun calibrationSummary(obj: JSONObject): String {
    fun rate(key: String): String {
        val value = obj.optDouble(key, 0.0)
        return if (value > 0) String.format(Locale.US, "%.1f", value) else "?"
    }
    return stringResource(R.string.tuning_calibration_decode, rate("decode_tokens_per_sec")) +
        " · " + stringResource(R.string.tuning_calibration_prefill, rate("prefill_tokens_per_sec")) +
        " · " + stringResource(
        R.string.tuning_calibration_threads,
        obj.optInt("n_threads"),
        obj.optInt("n_threads_batch"),
    )
}

@Composable
private fun OptionChoiceCard(
    title: String,
    badge: String?,
    detail: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = shape,
        color = if (selected) tokens.brandContainer.copy(alpha = 0.55f) else tokens.cardSurfaceSubtle,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else tokens.cardBorder,
        ),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontFamily = MonoFontFamily,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.weight(1f),
                )
                if (badge != null) {
                    StatusChip(badge, if (selected) Tone.Brand else Tone.Neutral)
                }
            }
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun GroupLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun GroupHeader(
    label: String,
    manual: Boolean,
    showMode: Boolean,
    onManualChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        if (showMode) {
            FilterChip(
                selected = manual,
                onClick = { onManualChange(!manual) },
                label = {
                    Text(
                        stringResource(
                            if (manual) R.string.tuning_user_specified else R.string.common_auto,
                        ),
                    )
                },
            )
        }
    }
}

@Composable
private fun TuningChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label) })
}

@Composable
private fun TuningHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
