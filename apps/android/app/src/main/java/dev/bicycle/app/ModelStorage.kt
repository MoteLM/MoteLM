package dev.bicycle.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import dev.bicycle.app.core.AppConfig
import java.io.File

/**
 * Storage helpers shared by onboarding, the UI gate and the worker service.
 *
 * Models always live on shared public storage (`<volume>/Bicycle/models`,
 * removable SD card preferred). The old app-private directory is only a
 * migration source; normal operation never falls back to it, so the UI
 * (`ModelCatalog`/`StorageScreen`), the Rust session and the `:llm` engine
 * always point at the same `state.json`.
 */
object ModelStorage {
    private const val TAG = "BicycleWorker"

    /** Request code for the API 26-29 storage permission dialog. */
    const val REQUEST_STORAGE = 2

    /** Result of checking the shared dir and migrating legacy models. */
    data class Preparation(
        val ready: Boolean,
        val dir: File,
        val migratedEntries: Int = 0,
        val error: String = "",
    )

    /** Canonical public directory shared by the sync manager and `:llm`. */
    fun modelsDir(context: Context): File = AppConfig.modelsDir(context)

    /** Legacy app-specific dir, contents deleted on uninstall. */
    fun legacyDir(context: Context): File = AppConfig.legacyDir(context)

    /** Public model dir on shared storage. */
    fun publicDir(context: Context): File = AppConfig.publicDir(context)

    /** True when the app may read and write public storage. */
    fun hasPublicAccess(context: Context): Boolean = AppConfig.hasPublicAccess(context)

    /** 检查当前记录的存储卷是否不是内置主存储卷，用于错误页提供切换入口。 */
    fun canUsePrimaryVolume(context: Context): Boolean {
        val remembered = AppConfig.rememberedVolumeRoot(context) ?: return false
        return remembered.absolutePath != AppConfig.primarySharedRoot(context).absolutePath
    }

    /** SD 卡移除后把后续模型存储切回内置存储。 */
    fun usePrimaryVolume(context: Context) {
        AppConfig.rememberPrimaryVolume(context)
    }

    /** 主动切换存储卷的结果。 */
    data class VolumeSwitchResult(
        val ok: Boolean,
        val error: String = "",
        val migratedEntries: Int = 0,
    )

    /** 当前记录的存储卷根目录（尚未记录时为内置主存储）。 */
    fun currentVolumeRoot(context: Context): File =
        AppConfig.rememberedVolumeRoot(context) ?: AppConfig.primarySharedRoot(context)

    /** 当前可切换的共享存储卷根目录。 */
    fun availableSharedVolumes(context: Context): List<File> =
        AppConfig.availableSharedVolumes(context)

    /**
     * 主动将模型目录迁移到另一个存储卷并切换后续使用目录。
     *
     * 会先合并/移动当前模型的 state.json 与文件；只有全部迁移成功后才持久化新卷，
     * 失败时保持原卷配置不变并返回错误，供用户重试。请在后台线程调用。
     */
    fun switchVolume(
        context: Context,
        targetRoot: File,
        onProgress: ((MigrationProgress) -> Unit)? = null,
    ): VolumeSwitchResult {
        val currentRoot = currentVolumeRoot(context)
        if (currentRoot.absolutePath == targetRoot.absolutePath) {
            return VolumeSwitchResult(ok = true)
        }
        if (!hasPublicAccess(context)) {
            return VolumeSwitchResult(false, "尚未授予共享存储访问权限")
        }
        if (!targetRoot.isDirectory && !targetRoot.mkdirs()) {
            return VolumeSwitchResult(false, "无法创建目标存储卷目录：${targetRoot.absolutePath}")
        }
        if (!targetRoot.canWrite()) {
            return VolumeSwitchResult(false, "目标存储卷不可写：${targetRoot.absolutePath}")
        }
        val sourceDir = AppConfig.publicDirForRoot(currentRoot)
        val targetDir = AppConfig.publicDirForRoot(targetRoot)
        if (!targetDir.isDirectory && !targetDir.mkdirs()) {
            return VolumeSwitchResult(false, "无法创建目标模型目录：${targetDir.absolutePath}")
        }
        val migration = ModelStorageMigration.migrate(sourceDir, targetDir, allowCopy = true, onProgress)
        if (migration.failedEntries > 0) {
            return VolumeSwitchResult(
                ok = false,
                error = migration.error.ifEmpty {
                    "有 ${migration.failedEntries} 个模型条目未能迁移，请检查目标存储空间后重试"
                },
                migratedEntries = migration.movedEntries,
            )
        }
        AppConfig.rememberVolumeRoot(context, targetRoot)
        return VolumeSwitchResult(ok = true, migratedEntries = migration.movedEntries)
    }

    /**
     * Asks for public storage access: the "All files access" settings page on
     * API 30+, a runtime dialog on API 26-29. No-op when already granted.
     */
    fun requestAccess(activity: Activity) {
        if (hasPublicAccess(activity)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            openAllFilesSettings(activity)
        } else {
            activity.requestPermissions(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
                REQUEST_STORAGE,
            )
        }
    }

    /** Opens the system "All files access" screen for this app (API 30+). */
    fun openAllFilesSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val appPage = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        )
        if (runCatching { context.startActivity(appPage) }.isSuccess) return
        runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
    }

    /**
     * Checks the public storage grant and directory, then migrates any models
     * left in the old private directory.
     *
     * Call off the main thread: moving cross-volume legacy models copies
     * multi-GB files. [allowCopy] is false on worker/boot paths so a service
     * start never blocks on a large copy; the onboarding gate runs with it on.
     */
    fun prepare(
        context: Context,
        allowCopy: Boolean = true,
        onProgress: ((MigrationProgress) -> Unit)? = null,
    ): Preparation {
        val target = publicDir(context)
        if (!hasPublicAccess(context)) {
            return Preparation(
                ready = false,
                dir = target,
                error = "尚未授予共享存储访问权限，无法读写公共模型目录",
            )
        }
        val remembered = AppConfig.rememberedVolumeRoot(context)
        if (remembered != null && !remembered.isDirectory) {
            return Preparation(
                ready = false,
                dir = target,
                error = "已选择的存储卷不可用（${remembered.absolutePath}），请重新插入存储卡或改用手机内置存储",
            )
        }
        if (!target.isDirectory && !target.mkdirs()) {
            return Preparation(
                ready = false,
                dir = target,
                error = "无法创建公共模型目录：${target.absolutePath}",
            )
        }
        if (!target.canWrite()) {
            return Preparation(
                ready = false,
                dir = target,
                error = "公共模型目录不可写：${target.absolutePath}",
            )
        }
        val migration = ModelStorageMigration.migrate(legacyDir(context), target, allowCopy, onProgress)
        if (migration.failedEntries > 0) {
            return Preparation(
                ready = false,
                dir = target,
                migratedEntries = migration.movedEntries,
                error = migration.error.ifEmpty {
                    "有 ${migration.failedEntries} 个旧模型条目未能迁移到公共目录，请检查存储空间后重试"
                },
            )
        }
        if (migration.movedEntries > 0) {
            Log.i(TAG, "migrated ${migration.movedEntries} entries from legacy models dir to ${target.absolutePath}")
        }
        return Preparation(
            ready = true,
            dir = target,
            migratedEntries = migration.movedEntries,
        )
    }

    /**
     * Fast, side-effect-light readiness check for background starts such as
     * [dev.bicycle.app.worker.BootReceiver]: permission granted, public dir
     * usable and no unmigrated legacy entries left behind.
     */
    fun isReady(context: Context): Boolean {
        if (!hasPublicAccess(context)) return false
        val target = publicDir(context)
        if (!target.isDirectory && !target.mkdirs()) return false
        val legacy = legacyDir(context)
        return !legacy.isDirectory || legacy.list().isNullOrEmpty()
    }
}

