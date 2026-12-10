package app.radiorise.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.radiorise.alarm.playback.RingUiState
import app.radiorise.di.AppContainer
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Полноэкранный звонок (AOD-friendly): чистый чёрный фон, крупное светлое время,
 * минимум заливок. Источник истины — активная RingSession в DE.
 */
@Composable
fun RingScreen(
    onStopped: () -> Unit,
    onSnoozed: () -> Unit,
    uiState: RingUiState = RingUiState(),
    /** Для компактной погодной строки; null — строка не показывается. */
    container: AppContainer? = null,
) {
    val rampClimbing = uiState.rampEnabled &&
        uiState.durationMs > 0L &&
        uiState.startPercent < uiState.targetPercent
    val volumeLine = when {
        !rampClimbing ->
            "Громкость ${uiState.gainPercent}%"
        else -> {
            val secs = (uiState.durationMs / 1000L).toInt()
            val mins = secs / 60
            val rem = secs % 60
            val dur = when {
                mins <= 0 -> "$secs с"
                rem == 0 -> "$mins мин"
                else -> "$mins мин $rem с"
            }
            val curve = when (uiState.curveLabel) {
                "GENTLE" -> "Плавная"
                "LINEAR" -> "Линейная"
                "SMOOTH" -> "Сглаженная"
                else -> uiState.curveLabel.orEmpty()
            }
            "Громкость ${uiState.gainPercent}% · ${uiState.startPercent}→${uiState.targetPercent}% за $dur" +
                if (curve.isNotEmpty()) " ($curve)" else ""
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // Непрозрачный фон (AOD-friendly, AMOLED): звонок — модальный оверлей,
            // список будильников под ним не должен просвечивать.
            .background(Color.Black)
            // Поглощаем тапы по фону: под оверлеем остаются FAB «+» и вкладки,
            // случайные нажатия сквозь RingScreen недопустимы (кнопки ниже
            // получают свои клики сами — хит-тест идёт сверху вниз).
            // pointerInput вместо clickable: не добавляет «clickable»-семантику,
            // TalkBack продолжает видеть тексты отдельными узлами.
            .pointerInput(Unit) { detectTapGestures { } }
            .systemBarsPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Будильник",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")),
            style = MaterialTheme.typography.displayLarge,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = volumeLine,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        uiState.sourceLabel?.takeIf { it.isNotBlank() }?.let { label ->
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        if (rampClimbing) {
            val elapsedSec = (uiState.elapsedRampMs / 1000L).coerceAtLeast(0)
            Text(
                text = "Прошло ${elapsedSec} с нарастания",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        // Компактная погода между статусом и кнопками: сама решает, показываться или нет.
        container?.let {
            RingWeatherLine(container = it, modifier = Modifier.padding(top = 20.dp))
        }

        // Зазор между контентом и кнопками: без него Row наезжает на текст.
        Spacer(Modifier.height(24.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        ) {
            OutlinedButton(
                onClick = onSnoozed,
                modifier = Modifier.weight(1f).height(52.dp),
            ) {
                Text("Отложить")
            }
            Button(
                onClick = onStopped,
                modifier = Modifier.weight(1f).height(52.dp),
            ) {
                Text("Стоп")
            }
        }
    }
}
