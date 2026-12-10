package app.radiorise.radio.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Состояние обычного радио для UI (04.4): экран должен знать, что играет и уметь стопить.
 * Пауза живого эфира = stop + новое подключение, поэтому промежуточных статусов нет:
 * IDLE → CONNECTING → PLAYING | ERROR. Источник истины — NormalRadioService.
 */
object RadioPlayback {

    enum class Status { IDLE, CONNECTING, PLAYING, ERROR }

    data class State(
        val url: String? = null,
        val title: String? = null,
        val status: Status = Status.IDLE,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    internal fun connecting(url: String, title: String?) {
        _state.value = State(url = url, title = title, status = Status.CONNECTING)
    }

    internal fun update(status: Status) {
        val current = _state.value
        // Не воскрешать состояние после stop: запоздалые события плеера игнорируются.
        if (current.status == Status.IDLE || current.url == null) return
        _state.value = current.copy(status = status)
    }

    internal fun idle() {
        _state.value = State()
    }

    /** UI-скрытие ошибки (крестик на мини-плеере) — плеер не трогает. */
    fun dismiss() {
        if (_state.value.status == Status.ERROR) idle()
    }
}
