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

    /** 是否已经提示过“通知权限未开启”的引导，避免每次启动/动作重复弹 Snackbar。 */
    var notificationHintShown: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_HINT_SHOWN, false)
        set(value) {
            prefs.edit().putBoolean(KEY_NOTIFICATION_HINT_SHOWN, value).apply()
        }

    fun recordNotificationResult(granted: Boolean) {
        notificationDenied = !granted
        if (granted) notificationHintShown = false
    }

    private companion object {
        const val PREFS = "permissions"
        const val KEY_NOTIFICATION_DENIED = "notification_denied"
        const val KEY_NOTIFICATION_HINT_SHOWN = "notification_hint_shown"
    }
}
