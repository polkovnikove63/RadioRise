package app.radiorise.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.radiorise.core.model.AlarmCore
import app.radiorise.core.time.NextOccurrence
import app.radiorise.di.AppContainer
import app.radiorise.ui.theme.FabAccent
import app.radiorise.ui.theme.cardBorder
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Карточка «сколько осталось до будильника»: кольцо прогресса ночи + обратный отсчёт.
 * Показывается на вкладках «Будильники» и «Радио»; без включённых будильников и активного
 * snooze не рисуется. При активном snooze отсчёт ведётся до snooze-сигнала, не до плана.
 *
 * @param compact уменьшенное кольцо для «Радио», где карточка делит экран с плеером.
 */
@Composable
fun SleepCountdownCard(
    container: AppContainer,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val alarms by container.alarmRepository.observeAlarms()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val nextSnooze by container.alarmRepository.observeNextSnoozeWallMs()
        .collectAsStateWithLifecycle(initialValue = null)

    // Тик раз в 1 сек, только пока экран в STARTED: свёрнутое приложение секунды не тратит.
    val lifecycleOwner = LocalLifecycleOwner.current
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(alarms, nextSnooze, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                nowMs = System.currentTimeMillis()
                delay(1_000)
            }
        }
    }

    // Ближайший сигнал: активный snooze приоритетнее плана (реальный сигнал — snooze).
    // Для плана — NextOccurrence, тот же движок, что у планировщика.
    val countdown = remember(alarms, nextSnooze, nowMs) {
        val now = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault())
        val fromSnooze = nextSnooze?.let { wallMs ->
            val at = Instant.ofEpochMilli(wallMs).atZone(now.zone)
            SleepCountdown(
                alarm = null,
                signalAt = at,
                remaining = Duration.between(now, at),
                isToday = at.toLocalDate() == now.toLocalDate(),
            )
        }
        fromSnooze ?: alarms.asSequence()
            .filter { it.enabled }
            .mapNotNull { alarm ->
                NextOccurrence.next(
                    now, alarm.hour, alarm.minute, alarm.repeatMask,
                    alarm.oneShotEpochDay?.let(LocalDate::ofEpochDay),
                )?.let {
                    SleepCountdown(
                        alarm = alarm,
                        signalAt = it,
                        remaining = Duration.between(now, it),
                        isToday = it.toLocalDate() == now.toLocalDate(),
                    )
                }
            }
            .minByOrNull { it.remaining }
    } ?: return

    // Ландшафт/планшет: карточка не растягивается шире 400 dp — внешняя Box центрирует её.
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Card(
            modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth(),
            border = cardBorder(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            ),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = if (compact) 12.dp else 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
            ) {
                Text(
                    "Спать осталось",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                CountdownRing(
                    remaining = countdown.remaining,
                    ringSize = if (compact) 120.dp else 168.dp,
                    nowMs = nowMs,
                )
                Text(
                    text = describeSignal(countdown),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Ближайший сигнал: будильник (null при snooze — описания повтора нет), момент и остаток. */
private data class SleepCountdown(
    val alarm: AlarmCore?,
    val signalAt: ZonedDateTime,
    val remaining: Duration,
    /** Сигнал сегодня — иначе в подписи добавляется дата. */
    val isToday: Boolean,
)

/**
 * Кольцо: полный круг = 24 часа, дуга = «сколько ночи уже прошло» (окно минус остаток).
 * 24-часовая шкала выбрана, чтобы дуга была видна всегда: даже при 13–16 часах до сигнала
 * закрашено больше половины круга, кольцо не выглядит «мёртвым» (как было с окном в 8 часов).
 * Остаток больше суток (далёкий one-shot) — дуга пустая, это честно: ночь ещё не началась.
 */
private const val RING_WINDOW_HOURS = 24L

/** Дуга кольца 0..1: полный круг = 24 ч; остаток ≥ 24 ч → 0, сигнал прошёл → 1. Тестируется. */
internal fun ringProgress(remaining: Duration): Float =
    (1f - remaining.toMinutes().toFloat() / (RING_WINDOW_HOURS * 60).toFloat()).coerceIn(0f, 1f)

@Composable
private fun CountdownRing(remaining: Duration, ringSize: Dp, nowMs: Long) {
    val progress = remember(remaining) { ringProgress(remaining) }
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val progressColor = FabAccent
    Box(modifier = Modifier.size(ringSize), contentAlignment = Alignment.Center) {
        // Размер держит Box: Canvas заполняет его, а не дублирует константу.
        Canvas(Modifier.matchParentSize()) {
            val stroke = Stroke(width = if (ringSize >= 150.dp) 10.dp.toPx() else 8.dp.toPx(), cap = StrokeCap.Round)
            drawArc(
                color = trackColor,
                startAngle = 0f, sweepAngle = 360f, useCenter = false,
                style = stroke,
            )
            drawArc(
                color = progressColor,
                startAngle = -90f, sweepAngle = 360f * progress, useCenter = false,
                style = stroke,
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = formatRemaining(remaining),
                style = if (ringSize >= 150.dp) {
                    MaterialTheme.typography.headlineMedium
                } else {
                    MaterialTheme.typography.titleLarge
                },
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                // «меньше минуты» не влезает в кольцо одной строкой — переносим, а не режем.
                maxLines = 2,
            )
            Text(
                "до сигнала",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Пульс-точка: мигает раз в секунду — видно, что отсчёт живой (C-02, тик 1 с).
            val dotAlpha by animateFloatAsState(
                targetValue = if (nowMs / 1000 % 2 == 0L) 1f else 0.25f,
                animationSpec = tween(durationMillis = 350),
                label = "sleepCountdownPulse",
            )
            Box(
                Modifier
                    .size(6.dp)
                    .graphicsLayer { alpha = dotAlpha }
                    .background(FabAccent, CircleShape),
            )
        }
    }
}

/** «7 ч 23 мин» / «23 мин» / «меньше минуты» — округление вниз, чтобы не обещать лишнего. */
internal fun formatRemaining(remaining: Duration): String {
    val totalMin = remaining.toMinutes()
    if (totalMin < 1) return "меньше минуты"
    val h = totalMin / 60
    val m = totalMin % 60
    return when {
        h == 0L -> "$m мин"
        m == 0L -> "$h ч"
        else -> "$h ч $m мин"
    }
}

/** «сигнал в 07:30 · Будни»; snooze — «сигнал после «Отложить» в 07:35»; не-сегодняшние — с датой. */
private fun describeSignal(countdown: SleepCountdown): String {
    val time = countdown.signalAt.format(DateTimeFormatter.ofPattern("HH:mm"))
    val whenText = if (!countdown.isToday) {
        "$time · " + countdown.signalAt.format(DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()))
    } else {
        time
    }
    val alarm = countdown.alarm ?: return "сигнал после «Отложить» в $whenText"
    return "сигнал в $whenText · ${describeRepeat(alarm)}"
}
