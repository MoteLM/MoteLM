package dev.bicycle.app.permissions

import android.content.Context

/**
 * 记录 Android 13+ 通知权限是否已被拒绝，以便后续引导用户
 * 直接打开系统通知设置页，而不是反复发起不会生效的运行时权限请求。
 */
class PermissionPrefs(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var notificationDenied: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_DENIED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_NOTIFICATION_DENIED, value).apply()
        }

    fun recordNotificationResult(granted: Boolean) {
        notificationDenied = !granted
    }

    private companion object {
        const val PREFS = "permissions"
        const val KEY_NOTIFICATION_DENIED = "notification_denied"
    }
}
