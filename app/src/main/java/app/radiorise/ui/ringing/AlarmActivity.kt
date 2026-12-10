package app.radiorise.ui.ringing

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.radiorise.core.model.RingSession
import app.radiorise.core.model.SessionPhase
import app.radiorise.di.AppGraph
import app.radiorise.ui.RingScreen
import app.radiorise.ui.formatWallClock
import app.radiorise.ui.theme.RadioRiseTheme
import java.util.UUID
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Экран звонка над локскрином (8.5): показывается full-screen intent'ом уведомления
 * будильника. showWhenLocked/turnScreenOn включают экран и выводят активность поверх
 * ключа — заодно приложение уходит в форграунд, и Samsung AudioHardening не глушит
 * USAGE_ALARM-воспроизведение фонового процесса.
 * Источник истины — активная RingSession в DE; сессия TERMINAL (или исчезла) — финиш.
 */
class AlarmActivity : ComponentActivity() {

    // Compose-состояние, а не локальная val: singleTask-активность получает
    // повторные FSI (snooze → новая сессия, второй будильник) через onNewIntent,
    // и проверка на чужую сессию должна сравнивать с актуальным id.
    private var currentSessionId by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableLockscreenFlags()

        currentSessionId = intent?.getStringExtra(EXTRA_SESSION_ID)
        val container = AppGraph.get(this)
        setContent {
            // Звонок всегда AMOLED-тёмный: экономия OLED и читаемость над локскрином.
            RadioRiseTheme(darkTheme = true, dynamicColors = false) {
                // Оборачиваем в Ready/NoSession: initialValue не должен путаться
                // с «сессии нет» — иначе finish() срабатывает до первой эмиссии
                // и FSI-активность мгновенно закрывается над локскрином.
                val sessionState by remember {
                    container.alarmRepository.observeSession().map { RingUi.Ready(it) }
                }.collectAsStateWithLifecycle(initialValue = RingUi.Loading)
                when (val state = sessionState) {
                    RingUi.Loading -> Unit
                    is RingUi.Ready -> {
                        val current = state.session
                        if (current == null || current.phase == SessionPhase.TERMINAL) {
                            finish()
                            return@RadioRiseTheme
                        }
                        // FSI несёт sessionId — не показывать чужую/zombie-сессию.
                        if (currentSessionId != null && current.sessionId != currentSessionId) {
                            finish()
                            return@RadioRiseTheme
                        }
                        val ringUi by container.ringUiState.collectAsStateWithLifecycle()
                        val appCtx = applicationContext
                        RingScreen(
                            onStopped = {
                                // appScope переживает finish() после TERMINAL.
                                container.appScope.launch {
                                    container.sessionController.stop(current.sessionId, UUID.randomUUID().toString())
                                }
                            },
                            onSnoozed = {
                                container.appScope.launch {
                                    val next = container.sessionController.snooze(
                                        current.sessionId,
                                        UUID.randomUUID().toString(),
                                    )
                                    if (next != null) {
                                        Toast.makeText(
                                            appCtx,
                                            "Следующий сигнал в ${formatWallClock(next)}",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } else {
                                        Toast.makeText(appCtx, "Не удалось отложить", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            uiState = ringUi,
                            container = container,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Новый FSI (snooze/второй будильник) — перерисовать экран под новую сессию.
        intent.getStringExtra(EXTRA_SESSION_ID)?.let { currentSessionId = it }
    }

    private fun enableLockscreenFlags() {
        // setShowWhenLocked/setTurnScreenOn — API 27+; на minSdk 26 — оконные флаги.
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            )
        }
    }

    companion object {
        const val EXTRA_SESSION_ID = "session_id"
    }
}

private sealed interface RingUi {
    data object Loading : RingUi
    data class Ready(val session: RingSession?) : RingUi
}
