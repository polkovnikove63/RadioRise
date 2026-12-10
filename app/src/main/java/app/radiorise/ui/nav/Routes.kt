package app.radiorise.ui.nav

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

/**
 * Маршруты Navigation 3. Editor — data class (alarmId null = новый будильник).
 * Все ключи @Serializable: rememberNavBackStack пишет back stack в SavedState.
 */
@Serializable
sealed interface Routes {
    @Serializable
    data object Alarms : NavKey

    @Serializable
    data object Radio : NavKey

    @Serializable
    data object Settings : NavKey

    @Serializable
    data class Editor(val alarmId: String? = null) : NavKey
}
