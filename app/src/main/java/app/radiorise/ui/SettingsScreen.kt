package app.radiorise.ui

import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.radiorise.core.model.AlarmCore
import app.radiorise.core.model.RampCurve
import app.radiorise.data.ce.StartTab
import app.radiorise.data.ce.ThemeMode
import app.radiorise.data.ce.UiSettings
import app.radiorise.di.AppContainer
import app.radiorise.ui.theme.FabAccent
import app.radiorise.ui.theme.FabOnAccent
import kotlinx.coroutines.launch

/** Настройки (04.6): тема + дефолты новых будильников. Существующие не переписываются молча. */
class SettingsViewModel(private val container: AppContainer) : ViewModel() {

    fun update(transform: (UiSettings) -> UiSettings) = viewModelScope.launch {
        container.settingsRepository.update(transform)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    vm: SettingsViewModel = viewModel { SettingsViewModel(container) },
) {
    val settings by container.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val s = settings ?: return
    val context = androidx.compose.ui.platform.LocalContext.current
    // Снимок на входе в экран: пересчитывается при следующем открытии настроек.
    val caps = remember { app.radiorise.core.permissions.CapabilityChecker.snapshot(context) }

    Scaffold(
        topBar = {
            // Статус-бар уже учтён внешним Scaffold в AppRoot — без повторного инсета.
            TopAppBar(
                title = { Text("Настройки") },
                windowInsets = WindowInsets(0, 0, 0, 0),
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Готовность системы: без этих разрешений будильник молча не сработает
            // (B-10: FSI deny на Samsung — экран звонка не включится над локскрином).
            Text(
                "Готовность системы",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            CapabilityRow(
                ok = caps.notifications,
                okText = "Уведомления разрешены",
                problemText = "Уведомления запрещены — кнопки Стоп/Отложить в звонке не видны",
                settingsIntent = {
                    Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                },
            )
            CapabilityRow(
                ok = caps.fullScreenIntent,
                okText = "Полноэкранный звонок разрешён",
                problemText = "Полноэкранные уведомления запрещены — экран звонка не включится на заблокированном телефоне",
                settingsIntent = {
                    app.radiorise.core.permissions.CapabilityChecker
                        .fullScreenIntentSettingsIntent(context)
                },
            )
            CapabilityRow(
                ok = caps.exactAlarms,
                okText = "Точные будильники разрешены",
                problemText = "Точные будильники запрещены — звонок может сработать с опозданием",
                settingsIntent = { app.radiorise.core.permissions.CapabilityChecker.exactAlarmSettingsIntent() },
            )

            HorizontalDivider()

            Text("Стартовая вкладка", style = MaterialTheme.typography.titleSmall)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val startTabChipColors = FilterChipDefaults.filterChipColors(
                    containerColor = Color.Transparent,
                    labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    selectedContainerColor = FabAccent,
                    selectedLabelColor = FabOnAccent,
                )
                FilterChip(
                    selected = s.startTab == StartTab.ALARMS,
                    onClick = { vm.update { it.copy(startTab = StartTab.ALARMS) } },
                    label = { Text("Будильники") },
                    colors = startTabChipColors,
                    border = if (s.startTab == StartTab.ALARMS) {
                        null
                    } else {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    },
                )
                FilterChip(
                    selected = s.startTab == StartTab.RADIO,
                    onClick = { vm.update { it.copy(startTab = StartTab.RADIO) } },
                    label = { Text("Радио") },
                    colors = startTabChipColors,
                    border = if (s.startTab == StartTab.RADIO) {
                        null
                    } else {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    },
                )
            }
            Text(
                "Какую вкладку открывать при запуске. Выберите «Радио», если используете " +
                    "приложение в основном для прослушивания.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()

            Text("Тема", style = MaterialTheme.typography.titleSmall)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { i, mode ->
                    SegmentedButton(
                        selected = s.themeMode == mode,
                        onClick = { vm.update { it.copy(themeMode = mode) } },
                        shape = SegmentedButtonDefaults.itemShape(i, ThemeMode.entries.size),
                    ) {
                        Text(
                            when (mode) {
                                ThemeMode.SYSTEM -> "Системная"
                                ThemeMode.LIGHT -> "Светлая"
                                ThemeMode.DARK -> "AMOLED"
                            }
                        )
                    }
                }
            }
            Text(
                "AMOLED — чистый чёрный фон, меньше расход OLED.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = s.dynamicColors,
                    onCheckedChange = { v -> vm.update { it.copy(dynamicColors = v) } },
                    modifier = Modifier.toggleSemantics("Динамические цвета", s.dynamicColors),
                )
                Text("Динамические цвета (Material You)", Modifier.padding(start = 8.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = s.showWeather,
                    onCheckedChange = { v -> vm.update { it.copy(showWeather = v) } },
                    modifier = Modifier.toggleSemantics("Показывать погоду", s.showWeather),
                )
                Text("Показывать погоду на «Будильниках»", Modifier.padding(start = 8.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = s.showSearch,
                    onCheckedChange = { v -> vm.update { it.copy(showSearch = v) } },
                    modifier = Modifier.toggleSemantics("Показывать строку поиска", s.showSearch),
                )
                Column(Modifier.padding(start = 8.dp)) {
                    Text("Показывать строку поиска на «Радио»")
                    Text(
                        "Выключите, если ищете станции редко — список станций получит больше места.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = s.autoHideNavBar,
                    onCheckedChange = { v -> vm.update { it.copy(autoHideNavBar = v) } },
                    modifier = Modifier.toggleSemantics("Скрывать панель навигации при прослушивании", s.autoHideNavBar),
                )
                Column(Modifier.padding(start = 8.dp)) {
                    Text("Скрывать панель навигации при прослушивании")
                    Text(
                        "Панель будет плавно убираться, когда играет радио. " +
                            "Удобно для вождения и планшетов. Вернуть — полоска внизу экрана.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            HorizontalDivider()

            Text("Дефолты новых будильников", style = MaterialTheme.typography.titleSmall)
            val startMax = s.defaultTargetPercent.coerceAtLeast(0)
            // Значение — постоянная часть подписи (как в редакторе будильника):
            // таскание слайдера вслепую даёт текущую цифру только на время драга.
            Text("Старт громкости: ${s.defaultStartPercent}%")
            Slider(
                value = s.defaultStartPercent.toFloat().coerceIn(0f, startMax.toFloat().coerceAtLeast(0.01f)),
                // Перекрёстная коэрсия: start <= target — иначе AlarmCore.init уронит редактор.
                onValueChange = { v ->
                    vm.update { it.copy(defaultStartPercent = v.toInt().coerceIn(0, it.defaultTargetPercent)) }
                },
                valueRange = 0f..startMax.toFloat().coerceAtLeast(0.01f),
            )
            val targetMin = maxOf(s.defaultStartPercent, 1)
            Text("Целевая громкость: ${s.defaultTargetPercent}%")
            Slider(
                value = s.defaultTargetPercent.toFloat().coerceIn(targetMin.toFloat(), 100f),
                // targetPercent ∈ 1..100 — иначе AlarmCore.init уронит новый черновик.
                onValueChange = { v ->
                    vm.update {
                        it.copy(
                            defaultTargetPercent = v.toInt()
                                .coerceAtLeast(maxOf(it.defaultStartPercent, 1))
                                .coerceAtMost(100),
                        )
                    }
                },
                valueRange = targetMin.toFloat()..100f,
            )
            if (s.defaultStartPercent >= s.defaultTargetPercent) {
                Text(
                    "Старт и цель совпадают — у новых будильников нарастания не будет.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text("Длительность нарастания: ${formatRampDuration(s.defaultDurationSeconds)}")
            Slider(
                value = s.defaultDurationSeconds.toFloat(),
                onValueChange = { v ->
                    val d = v.toInt().coerceIn(AlarmCore.MIN_RAMP_SECONDS, AlarmCore.MAX_RAMP_SECONDS)
                    vm.update {
                        it.copy(
                            defaultDurationSeconds = d,
                            defaultAutoStopMinutes = it.defaultAutoStopMinutes.coerceAtLeast(((d + 60) + 59) / 60),
                        )
                    }
                },
                valueRange = AlarmCore.MIN_RAMP_SECONDS.toFloat()..AlarmCore.MAX_RAMP_SECONDS.toFloat(),
            )
            Text("Отложить: ${s.defaultSnoozeMinutes} мин")
            Slider(
                value = s.defaultSnoozeMinutes.toFloat(),
                onValueChange = { v ->
                    vm.update { it.copy(defaultSnoozeMinutes = v.toInt()) }
                },
                valueRange = AlarmCore.MIN_SNOOZE.toFloat()..AlarmCore.MAX_SNOOZE.toFloat(),
            )
            Text("Автостоп: ${s.defaultAutoStopMinutes} мин")
            Slider(
                value = s.defaultAutoStopMinutes.toFloat(),
                onValueChange = { v ->
                    vm.update { it.copy(defaultAutoStopMinutes = v.toInt()) }
                },
                valueRange = AlarmCore.MIN_AUTO_STOP.toFloat()..AlarmCore.MAX_AUTO_STOP.toFloat(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = s.defaultVibration,
                    onCheckedChange = { v -> vm.update { it.copy(defaultVibration = v) } },
                    modifier = Modifier.toggleSemantics("Вибрация по умолчанию", s.defaultVibration),
                )
                Text("Вибрация", Modifier.padding(start = 8.dp))
            }

            HorizontalDivider()

            Text("Резервный локальный сигнал", style = MaterialTheme.typography.titleSmall)
            // B-03: горизонтальный скролл — чипы не сжимаются.
            LocalSoundChipRow(
                selectedId = s.defaultFallbackSoundId,
                onSelect = { id -> vm.update { it.copy(defaultFallbackSoundId = id) } },
            )

            HorizontalDivider()

            Text(
                "Кривая по умолчанию: ${s.defaultCurve.label()}",
                style = MaterialTheme.typography.bodySmall,
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                RampCurve.entries.forEachIndexed { i, curve ->
                    SegmentedButton(
                        selected = s.defaultCurve == curve,
                        onClick = { vm.update { it.copy(defaultCurve = curve) } },
                        shape = SegmentedButtonDefaults.itemShape(i, RampCurve.entries.size),
                    ) { Text(curve.label()) }
                }
            }
        }
    }
}

/** Строка готовности: статус + переход в системные настройки, если пункт проблемный. */
@Composable
private fun CapabilityRow(
    ok: Boolean,
    okText: String,
    problemText: String,
    settingsIntent: () -> Intent?,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (ok) "✓" else "⚠",
            style = MaterialTheme.typography.titleMedium,
            color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        )
        Text(
            if (ok) okText else problemText,
            Modifier.weight(1f).padding(start = 8.dp),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (!ok) {
        val intent = settingsIntent()
        if (intent != null) {
            androidx.compose.material3.TextButton(onClick = { context.startActivity(intent) }) {
                Text("Открыть настройки")
            }
        }
    }
}
