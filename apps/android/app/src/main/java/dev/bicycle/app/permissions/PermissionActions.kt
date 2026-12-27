package dev.bicycle.app.permissions

import android.content.Context
import dev.bicycle.app.R
import dev.bicycle.app.ui.UiMessages
import dev.bicycle.app.worker.WorkerService

/**
 * Permission-gated UI actions.
 *
 * Every model download and every worker service start/restart/switch goes
 * through here: missing shared-storage access is requested first and the
 * action runs only after the user grants it. Missing notification permission
 * is requested too (recommended, not blocking service start).
 */
object PermissionActions {
    /** 启动服务/同步/下载前缺失的权限，按申请顺序返回。 */
    internal fun missingStartPermissions(
        hasStorage: Boolean,
        hasNotifications: Boolean,
    ): List<AppPermission> = buildList {
        if (!hasStorage) add(AppPermission.Storage)
        if (!hasNotifications) add(AppPermission.Notification)
    }

    /** 只有共享存储是必需权限，拒绝通知仍允许启动 Worker。 */
    internal fun blocksServiceStart(permission: AppPermission): Boolean =
        permission == AppPermission.Storage

    /**
     * 通知权限已被拒绝过一次后，跳过可选的重复通知请求，
     * 让调用方改为引导用户到系统设置手动开启。
     */
    internal fun requestableStartPermissions(
        missing: List<AppPermission>,
        notificationPermanentlyDenied: Boolean,
    ): List<AppPermission> =
        if (notificationPermanentlyDenied) {
            missing.filterNot { it == AppPermission.Notification }
        } else {
            missing
        }

    /** 立即执行 [onGranted]，或先申请共享存储权限后再执行。 */
    fun ensureStorage(
        context: Context,
        onDenied: (() -> Unit)? = null,
        onGranted: () -> Unit,
    ) {
        if (AppPermissions.hasStorage(context)) {
            onGranted()
        } else {
            PermissionRequests.request(
                permission = AppPermission.Storage,
                onGranted = onGranted,
                onDenied = onDenied,
            )
        }
    }

    /**
     * 按顺序申请缺失的共享存储（必需）与通知（可选）权限。
     * 拒绝共享存储会调用 [onBlocked] 且不执行动作；拒绝通知仍继续执行。
     */
    fun ensureStartPermissions(
        context: Context,
        onBlocked: () -> Unit,
        onReady: () -> Unit,
    ) {
        val prefs = PermissionPrefs(context)
        val notificationsGranted = AppPermissions.hasNotifications(context)
        if (notificationsGranted && (prefs.notificationDenied || prefs.notificationHintShown)) {
            // 用户可能在系统设置中重新授予了通知权限，及时清理失效提示状态。
            prefs.recordNotificationResult(true)
        }
        val missingBeforeFilter = missingStartPermissions(
            hasStorage = AppPermissions.hasStorage(context),
            hasNotifications = notificationsGranted,
        )
        val notificationPermanentlyDenied =
            !notificationsGranted && prefs.notificationDenied
        val missing = requestableStartPermissions(
            missing = missingBeforeFilter,
            notificationPermanentlyDenied = notificationPermanentlyDenied,
        )
        if (notificationPermanentlyDenied &&
            AppPermission.Notification !in missing &&
            AppPermission.Storage !in missing &&
            !prefs.notificationHintShown
        ) {
            prefs.notificationHintShown = true
            UiMessages.show(context.getString(R.string.permissions_toast_notification_hint))
        }
        if (missing.isEmpty()) {
            onReady()
            return
        }
        fun enqueue(index: Int) {
            if (index >= missing.size) {
                onReady()
                return
            }
            val permission = missing[index]
            PermissionRequests.request(
                permission = permission,
                onGranted = { enqueue(index + 1) },
                onDenied = {
                    if (blocksServiceStart(permission)) onBlocked()
                    else enqueue(index + 1)
                },
            )
        }
        enqueue(0)
    }

    /** App 启动/自动重连：先补齐缺失权限，再执行 [action]。 */
    fun onAppStarted(context: Context, action: () -> Unit) {
        ensureStartPermissions(
            context = context,
            onBlocked = {
                UiMessages.show(
                    context.getString(R.string.permissions_toast_storage_needed_connect),
                )
            },
            onReady = action,
        )
    }

    fun startService(context: Context) {
        ensureStartPermissions(
            context = context,
            onBlocked = {
                UiMessages.show(
                    context.getString(R.string.permissions_toast_storage_needed_start),
                )
            },
            onReady = { WorkerService.start(context) },
        )
    }

    fun restartService(context: Context) {
        ensureStartPermissions(
            context = context,
            onBlocked = {
                UiMessages.show(
                    context.getString(R.string.permissions_toast_storage_needed_restart),
                )
            },
            onReady = { WorkerService.restart(context) },
        )
    }

    fun startOrRestartService(context: Context) {
        ensureStartPermissions(
            context = context,
            onBlocked = {
                UiMessages.show(
                    context.getString(R.string.permissions_toast_storage_needed_start),
                )
            },
            onReady = {
                if (WorkerService.running) WorkerService.restart(context) else WorkerService.start(context)
            },
        )
    }

    fun switchModel(context: Context, modelId: String) {
        ensureStartPermissions(
            context = context,
            onBlocked = {
                UiMessages.show(
                    context.getString(R.string.permissions_toast_storage_needed_switch),
                )
            },
            onReady = { WorkerService.switchModel(context, modelId) },
        )
    }

    /** 模型下载：必须先授权共享存储成功，才开始入队与同步。 */
    fun requestModelSync(
        context: Context,
        modelId: String,
        displayName: String,
        sizeBytes: Long,
        onScheduled: () -> Unit = {},
    ) {
        ensureStartPermissions(
            context = context,
            onBlocked = {
                UiMessages.show(
                    context.getString(R.string.permissions_toast_storage_needed_download_start),
                )
            },
            onReady = {
                val ok = WorkerService.requestModelSync(context, modelId, displayName, sizeBytes)
                if (ok) {
                    onScheduled()
                } else {
                    UiMessages.show(
                        context.getString(R.string.permissions_toast_download_not_ready),
                    )
                }
            },
        )
    }

    fun resumeSync(context: Context, modelId: String) {
        ensureStartPermissions(
            context = context,
            onBlocked = {
                UiMessages.show(
                    context.getString(R.string.permissions_toast_storage_needed_resume),
                )
            },
            onReady = { WorkerService.resumeSync(context, modelId) },
        )
    }
}
