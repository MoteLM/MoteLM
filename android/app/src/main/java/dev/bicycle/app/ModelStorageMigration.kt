package dev.bicycle.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Localized error text used by the pure migration engine. */
internal data class MigrationStrings(
    val cannotCreatePublicDir: (String) -> String = {
        "Cannot create the public model directory: $it"
    },
    val insufficientSpace: (String, String) -> String = { need, available ->
        "Not enough space on the target storage: migration needs $need, available $available"
    },
) {
    companion object {
        fun from(context: Context): MigrationStrings = MigrationStrings(
            cannotCreatePublicDir = {
                context.getString(R.string.storage_error_create_public_dir, it)
            },
            insufficientSpace = { need, available ->
                context.getString(R.string.storage_error_insufficient_space, need, available)
            },
        )
    }
}

/** 迁移过程中向 UI 汇报的进度。 */
data class MigrationProgress(
    val processedEntries: Int = 0,
    val totalEntries: Int = 0,
    val copiedBytes: Long = 0L,
    val totalCopyBytes: Long = 0L,
)

/**
 * 将旧版应用私有目录中的模型迁移到公共存储时返回的结果。
 */
data class MigrationResult(
    /** Number of non-state entries moved or merged into the public dir. */
    val movedEntries: Int = 0,
    /** Entries that could not be moved (retry after fixing storage space). */
    val failedEntries: Int = 0,
    /** True when `state.json` was created or merged in the public dir. */
    val stateMerged: Boolean = false,
    /** 迁移预检或执行失败时展示给用户的原因。 */
    val error: String = "",
) {
    val ok: Boolean get() = failedEntries == 0
}

/**
 * Pure file-system migration from the old app-private models dir to the
 * canonical public dir.
 *
 * Two builds of the same app may have written `state.json` and model folders
 * into different roots (before/after the storage grant). Moving only missing
 * entries leaves a stale `state.json` that hides the migrated models, so this
 * merges both stores:
 *
 * - model files are moved (rename, or atomic copy-then-delete when crossing
 *   volumes); existing target files win, duplicates on the source are removed;
 * - `state.json` records from both roots are merged, preferring a verified
 *   `present` record whose GGUF actually exists at the expected size in the
 *   target dir; records whose files are missing are demoted to `failed`;
 * - the merge is idempotent, so retrying after a partial failure is safe.
 */
internal object ModelStorageMigration {
    private const val STATE_FILE = "state.json"
    private const val STATE_TMP = "state.json.tmp"
    private const val STATE_CORRUPT = "state.json.corrupt"
    private const val PRESENT = "present"
    private const val FAILED = "failed"
    private const val SYNCING = "syncing"

    private enum class Outcome { MOVED, MERGED, FAILED }

    fun migrate(
        legacy: File,
        target: File,
        allowCopy: Boolean,
        strings: MigrationStrings = MigrationStrings(),
        onProgress: ((MigrationProgress) -> Unit)? = null,
    ): MigrationResult {
        if (legacy.absolutePath == target.absolutePath) {
            return MigrationResult()
        }
        if (!target.isDirectory && !target.mkdirs()) {
            return MigrationResult(
                failedEntries = 1,
                error = strings.cannotCreatePublicDir(target.absolutePath),
            )
        }

        val entries = if (legacy.isDirectory) {
            legacy.listFiles().orEmpty()
                .filter { !it.name.startsWith(STATE_FILE) }
                .sortedBy { it.name }
        } else {
            emptyList()
        }

        // 跨卷复制预检：仅确认两边位于不同文件系统时才检查空间，
        // 避免同卷 rename 被“空间不足”的启发式误判。
        var totalCopyBytes = 0L
        if (allowCopy && entries.isNotEmpty()) {
            val sameStore = sameFileStore(legacy, target)
            if (sameStore != true) {
                totalCopyBytes = entries.sumOf(::treeBytes)
                if (sameStore == false) {
                    val available = target.usableSpace
                    if (available > 0 && available < totalCopyBytes) {
                        return MigrationResult(
                            failedEntries = 1,
                            error = strings.insufficientSpace(
                                formatSize(totalCopyBytes),
                                formatSize(available),
                            ),
                        )
                    }
                }
            }
        }

        var moved = 0
        var failed = 0
        var stateMerged = false
        var processed = 0
        var copied = 0L
        var lastProgressAt = 0L
        val totalEntries = entries.size

        fun reportProgress(force: Boolean) {
            if (onProgress == null) return
            val now = System.currentTimeMillis()
            if (!force && now - lastProgressAt < 100L) return
            lastProgressAt = now
            onProgress(
                MigrationProgress(
                    processedEntries = processed,
                    totalEntries = totalEntries,
                    copiedBytes = copied,
                    totalCopyBytes = totalCopyBytes,
                ),
            )
        }

        reportProgress(force = true)
        val legacyState = File(legacy, STATE_FILE)
        val targetState = File(target, STATE_FILE)

        // 1. 先移动旧目录中的模型文件/目录，让后续状态校验基于目标目录的真实磁盘布局。
        for (entry in entries) {
            when (
                moveEntry(
                    src = entry,
                    dst = File(target, entry.name),
                    allowCopy = allowCopy,
                    onBytesCopied = { delta ->
                        copied += delta
                        reportProgress(force = false)
                    },
                )
            ) {
                Outcome.MOVED, Outcome.MERGED -> moved++
                Outcome.FAILED -> failed++
            }
            processed++
            reportProgress(force = true)
        }

        // 2. 合并两边的元数据。
        if (legacyState.isFile) {
            val targetJson = readJson(targetState)
            val legacyJson = readJson(legacyState)
            val merged = when {
                targetJson != null || legacyJson != null ->
                    mergeState(targetJson, legacyJson, target)
                // 两边都不是合法 JSON：优先保留合法目标状态；
                // 否则保留损坏的旧状态文件，交给对账流程（或 Rust store）从 `.verified` 重建。
                targetState.exists() -> null
                else -> {
                    if (copyFileAtomically(legacyState, targetState)) {
                        stateMerged = true
                    } else {
                        failed++
                    }
                    null
                }
            }
            if (merged != null) {
                stateMerged = true
                if (!writeState(targetState, merged)) failed++
            }
            // 仅在所有模型条目均已迁移成功后删除旧元数据。
            if (failed == 0) {
                legacyState.delete()
                File(legacy, STATE_TMP).delete()
                File(legacy, STATE_CORRUPT).delete()
            }
        } else if (legacy.isDirectory) {
            // 清理上次旧版写入中断遗留的临时状态文件。
            File(legacy, STATE_TMP).delete()
        }

        // 3. 即使不存在旧目录，也对目标状态与真实文件做对账：
        // 修复孤儿已校验模型以及历史版本/异常崩溃留下的失效 present / syncing 记录。
        if (failed == 0) {
            val current = if (targetState.isFile) readJson(targetState) else null
            val reconciled = reconcileState(current, target)
            if (reconciled != null) {
                if (writeState(targetState, reconciled)) {
                    stateMerged = true
                } else {
                    failed++
                }
            }
            if (legacy.isDirectory && legacy.list().isNullOrEmpty()) {
                legacy.delete()
            }
        }
        return MigrationResult(
            movedEntries = moved,
            failedEntries = failed,
            stateMerged = stateMerged,
        )
    }

    private fun sameFileStore(legacy: File, target: File): Boolean? = runCatching {
        Files.getFileStore(legacy.toPath()) == Files.getFileStore(target.toPath())
    }.getOrNull()

    private fun treeBytes(file: File): Long =
        if (file.isDirectory) {
            file.listFiles().orEmpty().sumOf(::treeBytes)
        } else {
            file.length()
        }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return if (unit == 0) "$bytes B" else String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
    }

    private fun moveEntry(
        src: File,
        dst: File,
        allowCopy: Boolean,
        onBytesCopied: (Long) -> Unit,
    ): Outcome {
        if (!src.exists()) return Outcome.MERGED
        if (!dst.exists()) {
            if (src.renameTo(dst)) return Outcome.MOVED
            if (!allowCopy) return Outcome.FAILED
            if (!copyAtomically(src, dst, onBytesCopied)) return Outcome.FAILED
            val removed = if (src.isDirectory) src.deleteRecursively() else src.delete()
            return if (removed) Outcome.MOVED else Outcome.FAILED
        }
        if (src.isDirectory && dst.isDirectory) {
            var failedAny = false
            for (child in src.listFiles().orEmpty()) {
                when (moveEntry(child, File(dst, child.name), allowCopy, onBytesCopied)) {
                    Outcome.MOVED, Outcome.MERGED -> Unit
                    Outcome.FAILED -> failedAny = true
                }
            }
            if (failedAny) return Outcome.FAILED
            if (src.list().isNullOrEmpty()) src.delete()
            return Outcome.MERGED
        }
        if (src.isFile && dst.isFile) {
            // The target copy is authoritative (it may be a newer sync);
            // remove the duplicate from legacy so migration can settle.
            return if (src.delete()) Outcome.MERGED else Outcome.FAILED
        }
        // Directory/file type collision: keep the source for a retry/cleanup
        // and report the failure instead of silently losing data.
        return Outcome.FAILED
    }

    /** Copy [src] next to [dst], then rename it into place atomically. */
    private fun copyAtomically(src: File, dst: File, onBytesCopied: (Long) -> Unit): Boolean {
        val parent = dst.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        val temp = File(parent, ".${dst.name}.migrating")
        temp.deleteRecursively()
        if (!copyRecursively(src, temp, onBytesCopied)) {
            temp.deleteRecursively()
            return false
        }
        val moved = replace(temp, dst)
        if (!moved) temp.deleteRecursively()
        return moved
    }

    private fun copyFileAtomically(src: File, dst: File): Boolean {
        val parent = dst.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        val temp = File(parent, ".${dst.name}.migrating")
        temp.deleteRecursively()
        val copied = copyFile(src, temp)
        if (!copied) {
            temp.delete()
            return false
        }
        val moved = replace(temp, dst)
        if (!moved) temp.delete()
        return moved
    }

    private fun replace(src: File, dst: File): Boolean =
        runCatching {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        }.recoverCatching {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.isSuccess

    private fun copyRecursively(
        src: File,
        dst: File,
        onBytesCopied: (Long) -> Unit,
    ): Boolean {
        if (src.isDirectory) {
            if (!dst.isDirectory && !dst.mkdirs()) return false
            return src.listFiles().orEmpty().all { child ->
                copyRecursively(child, File(dst, child.name), onBytesCopied)
            }
        }
        return copyFile(src, dst, onBytesCopied)
    }

    private fun copyFile(
        src: File,
        dst: File,
        onBytesCopied: ((Long) -> Unit)? = null,
    ): Boolean = runCatching {
        val parent = dst.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) error("mkdir failed")
        src.inputStream().use { input ->
            dst.outputStream().use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    onBytesCopied?.invoke(read.toLong())
                }
            }
        }
        if (dst.length() != src.length()) error("copied length mismatch")
        true
    }.getOrElse { err ->
        dst.delete()
        false
    }

    private fun readJson(file: File): JSONObject? {
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun writeState(path: File, json: JSONObject): Boolean {
        val parent = path.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        val tmp = File(parent, STATE_TMP)
        return runCatching {
            tmp.writeText(json.toString(2), Charsets.UTF_8)
            replace(tmp, path)
        }.getOrElse {
            tmp.delete()
            false
        }
    }

    /**
     * 校验 `state.json` 记录并校验目标目录中的真实文件。
     */
    internal fun mergeState(
        primary: JSONObject?,
        legacy: JSONObject?,
        targetDir: File,
    ): JSONObject {
        val models = JSONObject()
        val ids = LinkedHashSet<String>()
        fun collectIds(source: JSONObject?) {
            val obj = source?.optJSONObject("models") ?: return
            val keys = obj.keys()
            while (keys.hasNext()) ids.add(keys.next())
        }
        collectIds(primary)
        collectIds(legacy)

        for (id in ids) {
            val p = primary?.optJSONObject("models")?.optJSONObject(id)
            val l = legacy?.optJSONObject("models")?.optJSONObject(id)
            val record = chooseRecord(p, l, targetDir) ?: continue
            models.put(id, record)
        }

        val active = chooseActive(primary, models, targetDir)
            ?: chooseActive(legacy, models, targetDir)
        return JSONObject().apply {
            put("models", models)
            if (active != null) put("active_model", active) else put("active_model", JSONObject.NULL)
        }
    }

    private fun chooseRecord(
        primary: JSONObject?,
        legacy: JSONObject?,
        targetDir: File,
    ): JSONObject? {
        val p = primary?.let { JSONObject(it.toString()) }
        val l = legacy?.let { JSONObject(it.toString()) }
        val pValid = p != null && isPresentOnDisk(p, targetDir)
        val lValid = l != null && isPresentOnDisk(l, targetDir)
        val chosen = when {
            pValid && lValid -> if (lastUsed(l!!) > lastUsed(p!!)) l else p
            pValid -> p
            lValid -> l
            p == null -> l
            l == null -> p
            else -> if (lastUsed(l) > lastUsed(p)) l else p
        } ?: return null
        val state = chosen.optString("state")
        if (state == PRESENT && !isPresentOnDisk(chosen, targetDir)) {
            // The record claims a complete model but the target copy is
            // missing or the wrong size: do not let the UI show it installed.
            chosen.put("state", FAILED)
            chosen.put("sha256_verified", false)
        } else if (state == SYNCING) {
            // A crashed process left this record; ModelStore::open makes the
            // same transition, keep the UI consistent before Rust opens it.
            chosen.put("state", FAILED)
            chosen.put("sha256_verified", false)
        }
        return chosen
    }

    /** 校验状态记录与目标目录真实文件，并恢复带 `.verified` 标记的孤儿模型目录
     * （与 Rust `ModelStore::recover_from_disk` 一致）。无变化时返回 null。
     */
    private fun verifiedGgufSize(dir: File): Long? {
        if (!dir.isDirectory) return null
        val marker = runCatching { File(dir, ".verified").readText().trim() }.getOrNull()
            ?: return null
        if (marker.length != 64) return null
        return dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
            .maxOfOrNull { it.length() }
            ?.takeIf { it > 0L }
    }

    private fun reconcileState(state: JSONObject?, targetDir: File): JSONObject? {
        var changed = false
        val models = JSONObject()
        val existing = state?.optJSONObject("models")
        if (existing != null) {
            val keys = existing.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val record = existing.optJSONObject(id)?.let { JSONObject(it.toString()) } ?: continue
                val before = record.toString()
                val diskState = record.optString("state")
                if (diskState == PRESENT && !isPresentOnDisk(record, targetDir)) {
                    // 记录声称模型完整但文件缺失或大小不符，不能展示为已安装。
                    record.put("state", FAILED)
                    record.put("sha256_verified", false)
                } else if (diskState == SYNCING) {
                    // 进程崩溃遗留的同步中记录；与 ModelStore::open 保持同样迁移。
                    record.put("state", FAILED)
                    record.put("sha256_verified", false)
                } else if (diskState == FAILED) {
                    // 文件与 `.verified` 标记都完整时，修复错误标记为 failed 的记录。
                    val verifiedSize = verifiedGgufSize(File(targetDir, id))
                    val recordedSize = record.optLong("size_bytes")
                    if (verifiedSize != null &&
                        (recordedSize <= 0L || recordedSize == verifiedSize)
                    ) {
                        record.put("state", PRESENT)
                        record.put("size_bytes", verifiedSize)
                        record.put("sha256_verified", true)
                        record.put("partial_bytes", 0)
                    }
                }
                if (record.toString() != before) changed = true
                models.put(id, record)
            }
        }

        // 目标目录中存在有效 `.verified` 标记但 state.json 没有记录的孤儿模型
        // （例如旧版本迁移跳过了元数据）。
        for (dir in targetDir.listFiles().orEmpty()) {
            if (!dir.isDirectory || dir.name.startsWith(".")) continue
            val id = dir.name
            if (existing?.has(id) == true) continue
            val size = verifiedGgufSize(dir) ?: continue
            models.put(
                id,
                JSONObject()
                    .put("id", id)
                    .put("size_bytes", size)
                    .put("state", PRESENT)
                    .put("last_used", 0L)
                    .put("sha256_verified", true)
                    .put("partial_bytes", 0),
            )
            changed = true
        }

        var active: String? = state?.optString("active_model")?.takeIf { it.isNotEmpty() }
        if (active != null) {
            val record = models.optJSONObject(active)
            if (record == null || record.optString("state") != PRESENT ||
                !isPresentOnDisk(record, targetDir)
            ) {
                active = null
                changed = true
            }
        }
        if (state != null && !changed) return null
        if (state == null && models.length() == 0) return null
        return JSONObject().apply {
            put("models", models)
            if (active != null) put("active_model", active) else put("active_model", JSONObject.NULL)
        }
    }

    private fun chooseActive(
        source: JSONObject?,
        models: JSONObject,
        targetDir: File,
    ): String? {
        val active = source?.optString("active_model").orEmpty()
        if (active.isEmpty()) return null
        val record = models.optJSONObject(active) ?: return null
        return active.takeIf {
            record.optString("state") == PRESENT && isPresentOnDisk(record, targetDir)
        }
    }

    private fun lastUsed(record: JSONObject?): Long = record?.optLong("last_used") ?: 0L

    /** True when a `present` record has a GGUF of its recorded size on disk. */
    internal fun isPresentOnDisk(record: JSONObject, targetDir: File): Boolean {
        if (record.optString("state") != PRESENT) return false
        val id = record.optString("id").ifEmpty { return false }
        val size = record.optLong("size_bytes")
        if (size <= 0L) return false
        val files = File(targetDir, id).listFiles().orEmpty()
        return files.any { file ->
            file.isFile &&
                file.name.endsWith(".gguf", ignoreCase = true) &&
                file.length() == size
        }
    }
}
