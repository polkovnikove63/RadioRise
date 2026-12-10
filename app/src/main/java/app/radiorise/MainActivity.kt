package app.radiorise

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.radiorise.di.AppGraph
import app.radiorise.ui.AppRoot
import app.radiorise.ui.theme.RadioRiseTheme
import kotlinx.coroutines.flow.map

class MainActivity : ComponentActivity() {

    // POST_NOTIFICATIONS: без рантайм-разрешения уведомление будильника (стоп/отложить)
    // молча блокируется системой на API 33+.
    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        val container = AppGraph.get(this)
        // Cold start: одноразовое сеяние bundled-станций (CE доступен только после unlock,
        // поэтому здесь, а не в Application.onCreate — раздел 7.5).
        container.seedDefaultStationsIfNeeded()
        setContent {
            val settings by container.settingsRepository.settings
                .collectAsStateWithLifecycle(initialValue = null)
            RadioRiseTheme(
                darkTheme = app.radiorise.ui.theme.resolveDarkTheme(
                    settings?.themeMode,
                    isSystemDarkDefault(),
                ),
                dynamicColors = settings?.dynamicColors ?: false,
            ) {
                AppRoot(container)
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) return
        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    @androidx.compose.runtime.Composable
    private fun isSystemDarkDefault(): Boolean =
        androidx.compose.foundation.isSystemInDarkTheme()
}
