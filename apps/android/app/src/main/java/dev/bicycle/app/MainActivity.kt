package dev.bicycle.app

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.bicycle.app.core.UiPrefs
import dev.bicycle.app.state.AppLog
import dev.bicycle.app.ui.BicycleRoot
import dev.bicycle.app.ui.theme.BicycleTheme
import dev.bicycle.app.worker.WorkerService

/**
 * Single UI activity: every screen is a Compose route inside [BicycleApp].
 *
 * The worker itself lives in `worker.WorkerService` (foreground service), so
 * this activity can be destroyed without stopping inference. The first-launch
 * permission gate lives in [BicycleRoot], which also runs the storage
 * migration before the shell (and its auto-start) becomes visible.
 */
class MainActivity : AppCompatActivity() {
    /** 通知栏动作请求打开的目标详情路由，由主界面消费。 */
    private var pendingRoute by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.attach(applicationContext)
        pendingRoute = intent?.getStringExtra(WorkerService.EXTRA_OPEN_ROUTE)
        enableEdgeToEdge()
        setContent {
            // Theme is a UI preference: hoisted here so the settings page can
            // change it live, and persisted so it survives restarts.
            val prefs = remember { UiPrefs(applicationContext) }
            var themeMode by remember { mutableStateOf(prefs.themeMode) }
            val darkTheme = themeMode.isDark(isSystemInDarkTheme())

            // Sync system status & navigation bar icon contrast when the user
            // overrides light/dark mode instead of following the OS theme.
            DisposableEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                )
                onDispose {}
            }

            BicycleTheme(darkTheme = darkTheme) {
                BicycleRoot(
                    themeMode = themeMode,
                    onThemeModeChange = {
                        themeMode = it
                        prefs.themeMode = it
                    },
                    openRoute = pendingRoute,
                    onRouteHandled = { pendingRoute = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingRoute = intent.getStringExtra(WorkerService.EXTRA_OPEN_ROUTE)
    }
}
