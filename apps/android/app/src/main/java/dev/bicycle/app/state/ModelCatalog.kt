package dev.bicycle.app.state

import android.content.Context
import android.os.StatFs
import dev.bicycle.app.R
import dev.bicycle.app.core.AppConfig
import org.json.JSONObject
import java.io.File

/** One model recorded by the Rust model store in `models/state.json`. */
data class LocalModel(
    val id: String,
    val sizeBytes: Long,
    val state: String,
    val lastUsed: Long,
    val verified: Boolean,
) {
    /** DiskState::Present: the file is complete and verified. */
    val installed: Boolean get() = state == "present"
}

/** Everything the 模型 page shows. */
data class ModelSnapshot(
    val models: List<LocalModel> = emptyList(),
    val activeModel: String? = null,
    val usedBytes: Long = 0,
    val freeBytes: Long = 0,
    val quotaBytes: Long = AppConfig.MODEL_QUOTA_BYTES,
)

/**
 * Outcome of deleting a local model through the Rust model store.
 *
 * `code` is stable (`model_active`, `model_syncing`, `no_store`,
 * `not_running`, `invalid_id`, `io_error`, ...); `message` carries the raw
 * Rust error for the fallback path.
 */
data class DeleteModelResult(
    val ok: Boolean,
    val code: String = "",
    val message: String = "",
) {
    companion object {
        fun parse(json: String): DeleteModelResult = runCatching {
            val obj = JSONObject(json)
            DeleteModelResult(
                ok = obj.optBoolean("ok"),
                code = obj.optString("code"),
                message = obj.optString("message"),
            )
        }.getOrElse { err ->
            DeleteModelResult(ok = false, code = "internal", message = err.message.orEmpty())
        }
    }
}

/** Stable classification of a delete outcome, independent of UI language. */
enum class DeleteModelMessage {
    Deleted,
    Active,
    Syncing,
    NoStore,
    NotRunning,
    InvalidId,
    IoError,
    Raw,
    Failed,
}

fun DeleteModelResult.messageKind(): DeleteModelMessage = when {
    ok -> DeleteModelMessage.Deleted
    code == "model_active" -> DeleteModelMessage.Active
    code == "model_syncing" -> DeleteModelMessage.Syncing
    code == "no_store" -> DeleteModelMessage.NoStore
    code == "not_running" -> DeleteModelMessage.NotRunning
    code == "invalid_id" -> DeleteModelMessage.InvalidId
    code == "io_error" && message.isNotEmpty() -> DeleteModelMessage.IoError
    message.isNotEmpty() -> DeleteModelMessage.Raw
    else -> DeleteModelMessage.Failed
}

/** User-facing, localized snackbar text for either outcome. */
fun DeleteModelResult.userMessage(context: Context): String = when (messageKind()) {
    DeleteModelMessage.Deleted -> context.getString(R.string.model_delete_deleted)
    DeleteModelMessage.Active -> context.getString(R.string.model_delete_error_active)
    DeleteModelMessage.Syncing -> context.getString(R.string.model_delete_error_syncing)
    DeleteModelMessage.NoStore -> context.getString(R.string.model_delete_error_no_store)
    DeleteModelMessage.NotRunning -> context.getString(R.string.model_delete_error_not_running)
    DeleteModelMessage.InvalidId -> context.getString(R.string.model_delete_error_invalid_id)
    DeleteModelMessage.IoError -> context.getString(R.string.model_delete_error_io, message)
    DeleteModelMessage.Raw -> message
    DeleteModelMessage.Failed -> context.getString(R.string.model_delete_error_failed)
}

/**
 * Read-only view of the Rust model store.
 *
 * `worker-core::store::ModelStore` persists `state.json` under the models
 * directory; the UI parses the same file instead of duplicating the store
 * logic or adding another JNI entry point.
 */
object ModelCatalog {
    private const val STATE_FILE = "state.json"

    fun load(context: Context): ModelSnapshot {
        val root = AppConfig.modelsDir(context)
        val free = runCatching { StatFs(root.absolutePath).availableBytes }.getOrDefault(0L)
        val json = runCatching {
            val file = File(root, STATE_FILE)
            if (file.isFile) JSONObject(file.readText()) else null
        }.getOrNull() ?: return ModelSnapshot(freeBytes = free)

        val modelsObj = json.optJSONObject("models") ?: JSONObject()
        val models = buildList {
            val keys = modelsObj.keys()
            while (keys.hasNext()) {
                val record = modelsObj.optJSONObject(keys.next()) ?: continue
                add(
                    LocalModel(
                        id = record.optString("id"),
                        sizeBytes = record.optLong("size_bytes"),
                        state = record.optString("state"),
                        lastUsed = record.optLong("last_used"),
                        verified = record.optBoolean("sha256_verified"),
                    ),
                )
            }
        }.sortedByDescending { it.lastUsed }

        return ModelSnapshot(
            models = models,
            activeModel = json.optString("active_model").ifEmpty { null },
            usedBytes = models.filter { it.installed }.sumOf { it.sizeBytes },
            freeBytes = free,
            quotaBytes = AppConfig.MODEL_QUOTA_BYTES,
        )
    }
}
