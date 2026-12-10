package app.radiorise.alarm.schedule

import app.radiorise.data.remote.ServerDiscovery

/** Ленивый holder discovery — создаётся только после unlock (раздел 7.5). */
object ServerDiscoveryHolder {
    @Volatile
    private var instance: ServerDiscovery? = null

    fun get(): ServerDiscovery =
        instance ?: synchronized(this) {
            instance ?: ServerDiscovery().also { instance = it }
        }
}
