package app.radiorise

import android.app.Application
import app.radiorise.alarm.notification.Notifications
import app.radiorise.di.AppGraph

/**
 * Application: БЕЗ открытия CE в onCreate (раздел 7.5 / P01).
 * Ленивая инициализация DE/CE в AppContainer.
 */
class RadioRiseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppGraph.get(this)
        // Каналы уведомлений безопасно создавать сразу (не CE).
        Notifications.ensureChannels(this)
    }
}
