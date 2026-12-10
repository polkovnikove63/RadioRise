package app.radiorise.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.radiorise.core.model.AlarmCore
import app.radiorise.core.model.RampCurve
import app.radiorise.di.AppContainer
import app.radiorise.ui.theme.FabAccent
import app.radiorise.ui.theme.FabOnAccent
import app.radiorise.ui.theme.cardBorder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Список будильников: каноническое состояние — DE (observeAlarms), UI ничего не кэширует. */
class AlarmsViewModel(private val container: AppContainer) : ViewModel() {

    val alarms = container.alarmRepository.observeAlarms()

    val nextSnoozeWallMs = container.alarmRepository.observeNextSnoozeWallMs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Активный звонок (STARTING/RINGING/PAUSED): баннер snooze во время звонка скрыт. */
    val activeSession = container.alarmRepository.observeSession()

    suspend fun cancelSnooze(): Boolean = container.alarmRepository.cancelActiveSnooze()

    fun toggle(id: String, enabled: Boolean) = viewModelScope.launch {
        container.alarmRepository.toggle(id, enabled)
    }

    fun delete(id: String) = viewModelScope.launch {
        container.alarmRepository.delete(id)
    }

    fun duplicate(id: String) = viewModelScope.launch {
        container.alarmRepository.duplicate(id)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlarmsScreen(
    container: AppContainer,
    onEdit: (String) -> Unit,
    onCreate: () -> Unit,
    vm: AlarmsViewModel = viewModel { AlarmsViewModel(container) },
) {
    val alarms by vm.alarms.collectAsStateWithLifecycle(initialValue = emptyList())
    val nextSnooze by vm.nextSnoozeWallMs.collectAsStateWithLifecycle()
    val activeSession by vm.activeSession.collectAsStateWithLifecycle(initialValue = null)

    Scaffold(
        topBar = {
            // WindowInsets(0): статус-бар уже учтён внешним Scaffold в AppRoot,
            // повторный inset топбара давал двойной отступ ~48 dp.
            TopAppBar(
                title = { Text("Будильники") },
                windowInsets = WindowInsets(0, 0, 0, 0),
            )
        },
        floatingActionButton = {
            // Оранжевый акцент AMOLED-темы: FAB — единственный «цветной» элемент экрана.
            // Цвет из Theme.kt — тот же на всех экранах с FAB.
            FloatingActionButton(
                onClick = onCreate,
                containerColor = FabAccent,
                contentColor = FabOnAccent,
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Новый будильник")
            }
        },
    ) { padding ->
        // BoxWithConstraints вместо calculateWindowSizeClass: isWide считается из
        // фактической ширины контента и всегда согласован с тем, что отрисовано,
        // независимо от момента расчёта window size class. Обёртка охватывает
        // весь контент экрана — и пустое состояние, и список.
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
            // Телефон в ландшафте: ширина как у планшета, но высота < 480 dp — короткий
            // экран: onePane, иначе двухпанельная вёрстка не помещается по вертикали.
            val isPhoneLandscape = maxWidth > maxHeight && maxHeight < 480.dp
            // Wide = планшет (после отсечения телефона в ландшафте): одна композиция
            // по центру, без «погода слева в воздухе / заглушка справа сверху».
            val contentWidth = maxWidth
            val isWide = contentWidth > 600.dp && !isPhoneLandscape
            if (alarms.isEmpty() && nextSnooze == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        Modifier
                            .widthIn(max = if (isWide) 440.dp else contentWidth)
                            .fillMaxWidth()
                            .padding(horizontal = if (isWide) 24.dp else 0.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (isWide) {
                            EmptyAlarmsCard(onCreate = onCreate)
                        } else {
                            Text(
                                "Нет будильников.\nНажмите «+», чтобы создать первый.",
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                        }
                        WeatherSummaryCard(container)
                    }
                }
            } else {
                // Будильники + snooze-баннер: общие items для одно- и двухпанельной вёрстки.
                // Во время активного звонка баннер и кнопка отмены скрыты — snooze уже CLAIMED.
                val alarmItems: LazyListScope.() -> Unit = {
                    if (activeSession == null) {
                        nextSnooze?.let { wallMs ->
                            item(key = "snooze-banner") {
                                SnoozeBannerCard(
                                    wallMs = wallMs,
                                    onCancel = { vm.cancelSnooze() },
                                )
                            }
                        }
                    }
                    items(alarms, key = { it.id }) { alarm ->
                        AlarmCard(
                            alarm = alarm,
                            onClick = { onEdit(alarm.id) },
                            onToggle = { vm.toggle(alarm.id, it) },
                            onDelete = { vm.delete(alarm.id) },
                            onDuplicate = { vm.duplicate(alarm.id) },
                        )
                    }
                }
                if (isWide) {
                    // Планшет: колонка виджетов сверху слева + список справа,
                    // весь блок ограничен и центрирован — не разъезжается на 12".
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Row(
                            Modifier
                                .widthIn(max = 960.dp)
                                .fillMaxWidth()
                                .fillMaxSize(),
                        ) {
                            Column(
                                Modifier
                                    .weight(0.38f)
                                    .verticalScroll(rememberScrollState())
                                    .padding(end = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SleepCountdownCard(container)
                                WeatherSummaryCard(container)
                            }
                            LazyColumn(
                                modifier = Modifier.weight(0.62f),
                                contentPadding = PaddingValues(bottom = 88.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                content = alarmItems,
                            )
                        }
                    }
                } else {
                    // Телефон: сон → погода → список в одной колонке.
                    Column(Modifier.fillMaxSize()) {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(bottom = 88.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            item(key = "sleep-countdown") {
                                // Телефон в ландшафте: карточка сна остаётся, но максимально
                                // компактная (кольцо 120 dp) — экран и так низкий.
                                SleepCountdownCard(container, compact = isPhoneLandscape)
                            }
                            item(key = "weather") {
                                WeatherSummaryCard(container)
                            }
                            alarmItems()
                        }
                    }
                }
            }
        }
    }
}

/**
 * Баннер «Отложено»: время следующего snooze-сигнала и кнопка отмены справа
 * (24 dp, onSurfaceVariant). Отмена касается только snooze — план будильника живёт.
 */
@Composable
private fun SnoozeBannerCard(wallMs: Long, onCancel: suspend () -> Boolean) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        border = cardBorder(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(vertical = 14.dp)) {
                Text(
                    "Отложено",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "Следующий сигнал в ${formatWallClock(wallMs)}",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            IconButton(onClick = {
                scope.launch {
                    if (onCancel()) {
                        Toast.makeText(context, "Отложенный сигнал отменён", Toast.LENGTH_SHORT).show()
                    }
                }
            }) {
                Icon(
                    Icons.Outlined.Close,
                    contentDescription = "Отменить отложенный сигнал",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }
}

/**
 * Заглушка пустого списка на планшете (two-pane): иконка, текст и большая
 * оранжевая кнопка создания — FAB в углу на широком экране легко пропустить.
 */
@Composable
private fun EmptyAlarmsCard(onCreate: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().widthIn(max = 400.dp),
        border = cardBorder(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Filled.Alarm,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                "У вас пока нет будильников",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = onCreate,
                colors = ButtonDefaults.buttonColors(
                    containerColor = FabAccent,
                    contentColor = FabOnAccent,
                ),
            ) {
                Text("Создать будильник")
            }
        }
    }
}

/** HH:mm в системной зоне — toast после «Отложить» и баннер на списке. */
fun formatWallClock(wallMs: Long): String {
    val fmt = DateTimeFormatter.ofPattern("HH:mm")
    return Instant.ofEpochMilli(wallMs).atZone(ZoneId.systemDefault()).format(fmt)
}

@Composable
private fun AlarmCard(
    alarm: AlarmCore,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
    onDuplicate: () -> Unit,
) {
    // Выключенный будильник приглушается плавно — без резкого «скачка» цвета.
    val cardAlpha by animateFloatAsState(
        targetValue = if (alarm.enabled) 1f else 0.5f,
        animationSpec = tween(durationMillis = 200),
        label = "alarmCardAlpha",
    )
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = cardAlpha }
            .clickable(onClick = onClick),
        border = cardBorder(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                // displaySmall + Switch + 2 IconButton не влезают → «19:4\n4».
                // Одна строка, без переноса; headlineLarge уже читаем на карточке.
                Text(
                    text = String.format(Locale.US, "%02d:%02d", alarm.hour, alarm.minute),
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Clip,
                )
                Text(
                    text = describeRepeat(alarm),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                Text(
                    text = describeSound(alarm),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
            val haptics = LocalHapticFeedback.current
            Switch(
                checked = alarm.enabled,
                onCheckedChange = { checked ->
                    // Тактильный отклик только на включение — как в системных настройках.
                    if (checked) haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                    onToggle(checked)
                },
                // B-06: имя контроля + явное состояние для TalkBack.
                modifier = Modifier
                    .padding(start = 8.dp)
                    .toggleSemantics(
                        name = "Будильник ${String.format(Locale.US, "%02d:%02d", alarm.hour, alarm.minute)}",
                        checked = alarm.enabled,
                    ),
            )
            // Иконки столбиком. До края карточки и так ~32 dp (pad end 16 + pad ряда 12),
            // тесно было не с краем, а сразу после тумблера (4 dp) — теперь 12 dp.
            Column(
                modifier = Modifier.padding(start = 12.dp, end = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = onDuplicate) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = "Дублировать")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Filled.Delete, contentDescription = "Удалить")
                }
            }
        }
    }
}

internal fun describeRepeat(alarm: AlarmCore): String {
    if (!alarm.isRepeat) return "Однократно"
    val days = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
    val selected = (0..6).filter { alarm.repeatMask and (1 shl it) != 0 }.map { days[it] }
    return if (selected.size == 7) "Каждый день" else selected.joinToString(", ")
}

internal fun describeSound(alarm: AlarmCore): String {
    if (!alarm.rampEnabled) return "Нарастание: выкл"
    if (alarm.startPercent >= alarm.targetPercent) {
        return "Нарастание: нет (старт=цель ${alarm.targetPercent}%)"
    }
    return "Нарастание: ${alarm.startPercent}→${alarm.targetPercent}% за ${formatRampDuration(alarm.durationSeconds)}"
}

/** Секунды не теряем: «за 1 мин» для 77 с вводило в заблуждение. */
internal fun formatRampDuration(seconds: Int): String {
    val m = seconds / 60
    val s = seconds % 60
    return when {
        m <= 0 -> "$s с"
        s == 0 -> "$m мин"
        else -> "$m мин $s с"
    }
}

/** Единые русские подписи кривых нарастания (B-04) — редактор и настройки. */
internal fun RampCurve.label(): String = when (this) {
    RampCurve.GENTLE -> "Плавная"
    RampCurve.LINEAR -> "Линейная"
    RampCurve.SMOOTH -> "Сглаженная"
}

/** B-06: имя + stateDescription, чтобы TalkBack не путал действие и состояние. */
internal fun Modifier.toggleSemantics(name: String, checked: Boolean): Modifier = semantics {
    contentDescription = name
    stateDescription = if (checked) "Включено" else "Выключено"
}

/** Каталог локальных звуков — общий для редактора и настроек. */
internal object LocalSoundCatalog {
    data class LocalSound(val id: String, val title: String, val resName: String)

    val sounds = listOf(
        LocalSound("gentle_alarm", "Нежный сигнал", "gentle_alarm"),
        LocalSound("calm_chime", "Спокойный перезвон", "calm_chime"),
        LocalSound("morning_pulse", "Утренний пульс", "morning_pulse"),
    )

    fun titleOf(id: String): String = sounds.firstOrNull { it.id == id }?.title ?: id
}

/** B-03: горизонтальный скролл — чипы не сжимаются («Утренний пульс» читается целиком). */
@Composable
internal fun LocalSoundChipRow(
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LocalSoundCatalog.sounds.forEach { sound ->
            FilterChip(
                selected = selectedId == sound.id,
                onClick = { onSelect(sound.id) },
                label = {
                    Text(
                        sound.title,
                        maxLines = 1,
                        softWrap = false,
                    )
                },
            )
        }
    }
}
