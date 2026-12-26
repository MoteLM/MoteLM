package dev.bicycle.app.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import java.io.File

/**
 * 应用与 Worker 共享的路径和配额配置。
 *
 * 模型体积可达数 GB，固定放在公共存储（内置 `/sdcard` 或已挂载的可移动 SD 卡）。
 * API 30+ 写入需要「所有文件访问权限」（MANAGE_EXTERNAL_STORAGE），API 26-29
 * 需要 WRITE_EXTERNAL_STORAGE。应用不再回退到应用私有目录：必须先在引导页完成授权，
 * 保证 UI、Worker 会话与 Rust 模型存储始终读写同一份 `state.json`。
 *
 * 首次解析出的共享存储卷会记录在 [STORAGE_PREFS] 中。之后即使可移动 SD 卡被拔出，
 * 规范路径仍保持在该卷上并显式报错，而不是悄悄切换到另一个空目录导致模型被重新下载。
 */
object AppConfig {
    /** Soft quota for downloaded models (docs/roadmap.md, decision D4). */
    const val MODEL_QUOTA_BYTES = 20L * 1024 * 1024 * 1024

    /** Folder under the shared storage root. */
    private const val MODEL_DIR = "Bicycle/models"

    private const val STORAGE_PREFS = "storage"
    private const val KEY_VOLUME_ROOT = "volume_root"

    /**
     * Canonical directory the Rust sync manager writes models (and state.json)
     * into. Only public storage is ever used; [legacyDir] is migration input.
     */
    fun modelsDir(context: Context): File = publicDir(context)

    /**
     * Legacy app-specific dir: `/sdcard/Android/data/<pkg>/files/models`.
     *
     * Older builds fell back here without the storage grant. It is kept only
     * as the migration source moved into [publicDir] after authorization.
     */
    fun legacyDir(context: Context): File =
        context.getExternalFilesDir(null)?.resolve("models") ?: File(context.filesDir, "models")

    /**
     * 公共模型目录：`<volume>/Bicycle/models`。
     *
     * 优先使用已记录的存储卷；首次调用时优先选择已挂载的可移动 SD 卡，
     * 否则选择内置共享存储，并持久化所选根目录，确保后续挂载变化时行为可预期。
     */
    fun publicDir(context: Context): File = publicDirForRoot(resolveSharedStorageRoot(context))

    /** 指定存储卷根目录下的模型目录。 */
    fun publicDirForRoot(root: File): File = File(root, MODEL_DIR)

    /** 当前可用的共享存储卷根列表：内置主存储 + 已挂载的可移动 SD 卡。 */
    fun availableSharedVolumes(context: Context): List<File> {
        val roots = LinkedHashSet<File>()
        val primary = primarySharedRoot(context)
        if (primary.isDirectory) roots.add(primary)
        for (files in context.getExternalFilesDirs(null).drop(1)) {
            if (files == null) continue
            val root = rootFromExternalFilesDir(files) ?: continue
            if (root.isDirectory) roots.add(root)
        }
        return roots.toList()
    }

    /** 内置主共享存储卷的根目录（`/storage/emulated/0`）。 */
    fun primarySharedRoot(context: Context): File {
        val files = context.getExternalFilesDir(null)
        if (files != null) rootFromExternalFilesDir(files)?.let { return it }
        @Suppress("DEPRECATION")
        return Environment.getExternalStorageDirectory()
    }

    /** 首次启动时选择并持久化的存储卷根目录，尚未选择时为 null。 */
    fun rememberedVolumeRoot(context: Context): File? {
        val value = context.getSharedPreferences(STORAGE_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_VOLUME_ROOT, null)
        return value?.takeIf { it.isNotBlank() }?.let(::File)
    }

    /** 显式将后续模型存储切换到内置主存储卷（用于 SD 卡移除后的恢复）。 */
    fun rememberPrimaryVolume(context: Context) {
        rememberVolumeRoot(context, primarySharedRoot(context))
    }

    /** 记录下一次启动/迁移使用的目标存储卷根目录。 */
    fun rememberVolumeRoot(context: Context, root: File) {
        context.getSharedPreferences(STORAGE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VOLUME_ROOT, root.absolutePath)
            .apply()
    }

    private fun resolveSharedStorageRoot(context: Context): File {
        val prefs = context.getSharedPreferences(STORAGE_PREFS, Context.MODE_PRIVATE)
        val remembered = prefs.getString(KEY_VOLUME_ROOT, null)?.takeIf { it.isNotBlank() }
        if (remembered != null) return File(remembered)
        val preferred = detectPreferredRoot(context)
        prefs.edit().putString(KEY_VOLUME_ROOT, preferred.absolutePath).apply()
        return preferred
    }

    /**
     * 首次选择存储卷：`getExternalFilesDirs` 中主存储之后的条目为可移动 SD 卡，
     * 存在时优先于内置共享存储。
     */
    private fun detectPreferredRoot(context: Context): File {
        for (files in context.getExternalFilesDirs(null).drop(1)) {
            if (files == null) continue
            rootFromExternalFilesDir(files)?.let { return it }
        }
        @Suppress("DEPRECATION")
        return Environment.getExternalStorageDirectory()
    }

    /**
     * 从应用专属外部文件目录提取存储卷根，例如：
     * `/storage/1A2B-3C4D/Android/data/<pkg>/files` -> `/storage/1A2B-3C4D`。
     */
    internal fun rootFromExternalFilesDir(files: File): File? {
        var dir: File? = files
        while (dir != null && dir.name != "Android") dir = dir.parentFile
        return dir?.parentFile
    }

    /** True when the app may read and write public storage. */
    fun hasPublicAccess(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> Environment.isExternalStorageManager()
        else -> context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }
}
