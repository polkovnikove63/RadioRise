package app.radiorise.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Add
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.radiorise.core.model.AlarmCore
import app.radiorise.core.model.AlarmDetail
import app.radiorise.core.model.RampCurve
import app.radiorise.core.model.SoundType
import app.radiorise.data.ce.UiSettings
import app.radiorise.data.repository.StationRepository
import app.radiorise.di.AppContainer
import app.radiorise.ui.LocalSoundCatalog
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch

/**
 * Редактор будильника (04.5). Черновик хранится только в VM; сохранение — строго
 * через repository.saveDraftAndSchedule (07.2): CE detail → STAGED → OS → SCHEDULED.
 */
class AlarmEditorViewModel(private val container: AppContainer) : ViewModel() {

    data class EditorState(
        val loading: Boolean = true,
        val core: AlarmCore? = null,
        val detail: AlarmDetail? = null,
        val stations: List<app.radiorise.core.model.Station> = emptyList(),
        val saving: Boolean = false,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state

    /** Защита от повторной загрузки (перезапуск LaunchedEffect) — не затирать несохранённый черновик. */
    private var loadedKey: String? = null

    init {
        // Избранные станции — для выбора радио-звука. Один коллектор на жизнь VM.
        viewModelScope.launch {
            container.stationRepository.observeFavorites().collect { stations ->
                _state.value = _state.value.copy(stations = stations)
            }
        }
    }

    fun load(alarmId: String?) {
        if (alarmId == null) {
            // «Новый» — всегда чистый дефолт с новым id (B-07): переиспользованный VM
            // (тот же key «new») не должен показывать или пересохранять чужой/удалённый
            // черновик. LaunchedEffect запускает load один раз на вход в редактор,
            // поэтому сброс не затирает черновик, который пользователь уже правит.
            loadedKey = "new"
            viewModelScope.launch {
                val core = defaultCore(settings())
                _state.value = _state.value.copy(
                    loading = false,
                    saving = false,
                    error = null,
                    core = core,
                    detail = defaultDetail(core.id),
                )
            }
            return
        }
        if (loadedKey == alarmId) return
        loadedKey = alarmId
        viewModelScope.launch {
            val core = container.alarmRepository.alarmById(alarmId) ?: defaultCore(settings())
            val detail = container.alarmRepository.detailOf(alarmId)
            // copy, а не новый EditorState (B-02): иначе дефолтный stations=emptyList()
            // затирает список, уже собранный init-коллектором, — «Нет избранных станций».
            _state.value = _state.value.copy(
                loading = false,
                core = core,
                detail = detail ?: defaultDetail(core.id),
            )
        }
    }

    private suspend fun settings(): UiSettings =
        container.settingsRepository.settings.firstOrNull() ?: UiSettings()

    private fun defaultDetail(alarmId: String) = AlarmDetail(
        alarmId = alarmId,
        revision = 0,
        label = null,
        soundType = SoundType.LOCAL,
        stationId = null,
        stationNameSnapshot = null,
        streamUrlSnapshot = null,
    )

    private fun defaultCore(s: UiSettings) = AlarmCore(
        id = java.util.UUID.randomUUID().toString(),
        revision = 0,
        hour = 7,
        minute = 0,
        repeatMask = 0,
        oneShotEpochDay = null,
        // Новый черновик выключен: пользователь явно включает при сохранении/тоггле (B-07).
        enabled = false,
        localSoundId = LocalSoundCatalog.sounds.first().id,
        fallbackSoundId = s.defaultFallbackSoundId,
        rampEnabled = true,
        startPercent = s.defaultStartPercent,
        targetPercent = s.defaultTargetPercent,
        durationSeconds = s.defaultDurationSeconds,
        curve = s.defaultCurve,
        snoozeMinutes = s.defaultSnoozeMinutes,
        autoStopMinutes = s.defaultAutoStopMinutes,
        vibration = s.defaultVibration,
        lastDeliveredEpochDay = null,
        lastDeliveredRevision = null,
    )

    fun update(core: AlarmCore) {
        _state.value = _state.value.copy(core = core, error = null)
    }

    fun updateDetail(detail: AlarmDetail) {
        // Сбрасываем ошибку валидации (B-05), как только пользователь меняет выбор.
        _state.value = _state.value.copy(detail = detail, error = null)
    }

    fun save() {
        val core = _state.value.core ?: return
        val detail = _state.value.detail
        // Радио без станции сохранять нельзя (B-05): выбор молча терялся — при звонке
        // срабатывал fallback-локальный сигнал.
        if (detail?.soundType == SoundType.RADIO && detail.stationId == null) {
            _state.value = _state.value.copy(
                error = "Выберите станцию для радио-звука — или верните «Локальный сигнал».",
            )
            return
        }
        // Черновик стартует enabled=false (B-07), но «Сохранить» = поставить будильник.
        val toSave = if (!core.enabled) core.copy(enabled = true) else core
        _state.value = _state.value.copy(saving = true, error = null, core = toSave)
        viewModelScope.launch {
            val result = try {
                container.alarmRepository.saveDraftAndSchedule(toSave, detail)
            } catch (t: Throwable) {
                android.util.Log.e("AlarmEditor", "saveDraftAndSchedule failed", t)
                null
            }
            _state.value = when (result) {
                is app.radiorise.alarm.schedule.SchedulingActor.SaveResult.Success ->
                    _state.value.copy(saving = false)
                is app.radiorise.alarm.schedule.SchedulingActor.SaveResult.ExactAlarmsUnavailable ->
                    _state.value.copy(saving = false, error = "Точные будильники недоступны (SCHEDULE_EXACT_ALARM)")
                is app.radiorise.alarm.schedule.SchedulingActor.SaveResult.RegistrationFailed ->
                    _state.value.copy(saving = false, error = "Не удалось зарегистрировать будильник в системе")
                null -> _state.value.copy(saving = false, error = "Ошибка сохранения")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlarmEditorScreen(
    container: AppContainer,
    alarmId: String?,
    onDone: () -> Unit,
    vm: AlarmEditorViewModel = viewModel(key = alarmId ?: "new") { AlarmEditorViewModel(container) },
) {
    // Загрузка один раз на alarmId: повторный запуск эффекта (рекомпозиция)
    // не должен затирать несохранённый черновик.
    LaunchedEffect(alarmId) {
        vm.load(alarmId)
    }
    val state by vm.state.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (alarmId == null) "Новый будильник" else "Редактор") },
                // Статус-бар уже учтён внешним Scaffold в AppRoot — без повторного инсета.
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                },
            )
        },
    ) { padding ->
        val core = state.core
        val detail = state.detail
        when {
            state.loading || core == null || detail == null -> {
                Surface(Modifier.fillMaxSize().padding(padding), color = MaterialTheme.colorScheme.background) {
                    Column(
                        Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) { CircularProgressIndicator() }
                }
            }
            else -> Box(Modifier.padding(padding)) {
                EditorForm(
                    core = core,
                    detail = detail,
                    stations = state.stations,
                    saving = state.saving,
                    error = state.error,
                    onChange = vm::update,
                    onDetailChange = { vm.updateDetail(it) },
                    onSave = {
                        vm.save()
                        // onDone вызывает screen-владелец после успешного сохранения.
                    },
                    onSaved = onDone,
                )
            }
        }
    }
}

@Composable
private fun EditorForm(
    core: AlarmCore,
    detail: AlarmDetail,
    stations: List<app.radiorise.core.model.Station>,
    saving: Boolean,
    error: String?,
    onChange: (AlarmCore) -> Unit,
    onDetailChange: (AlarmDetail) -> Unit,
    onSave: () -> Unit,
    onSaved: () -> Unit,
) {
    var wasSaving by rememberSaveable { mutableStateOf(false) }
    // Успешное сохранение (переход saving true→false без ошибки) закрывает экран один раз.
    LaunchedEffect(saving, error) {
        if (wasSaving && !saving && error == null) onSaved()
        wasSaving = saving
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- Время ----
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TimeStepper(
                modifier = Modifier.weight(1f),
                label = "Часы",
                value = core.hour,
                range = 0..23,
            ) { onChange(core.copy(hour = it)) }
            TimeStepper(
                modifier = Modifier.weight(1f),
                label = "Минуты",
                value = core.minute,
                range = 0..59,
            ) { onChange(core.copy(minute = it)) }
        }

        // ---- Дни повтора ----
        Text("Повтор", style = MaterialTheme.typography.titleSmall)
        // Один ряд на всю ширину: 7 равных чипов, без переноса и без обрезания «Вс».
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс").forEachIndexed { index, day ->
                val bit = 1 shl index
                FilterChip(
                    selected = core.repeatMask and bit != 0,
                    onClick = {
                        onChange(core.copy(repeatMask = core.repeatMask xor bit, oneShotEpochDay = null))
                    },
                    modifier = Modifier.weight(1f),
                    label = {
                        Text(
                            day,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    },
                )
            }
        }
        if (core.repeatMask == 0) {
            Text("Однократный запуск: ближайшее время после текущего", style = MaterialTheme.typography.bodySmall)
        }

        // ---- Метка ----
        OutlinedTextField(
            value = detail.label.orEmpty(),
            onValueChange = { onDetailChange(detail.copy(label = it.take(60).ifBlank { null })) },
            label = { Text("Метка (до 60 символов)") },
            modifier = Modifier.fillMaxWidth(),
        )

        HorizontalDivider()

        // ---- Тип звука ----
        Text("Звук", style = MaterialTheme.typography.titleSmall)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = detail.soundType == SoundType.LOCAL,
                onClick = {
                    onDetailChange(
                        // Радио-снимок обнуляется: отсутствие URL = безопасный локальный сигнал.
                        detail.copy(
                            soundType = SoundType.LOCAL,
                            stationId = null,
                            stationNameSnapshot = null,
                            streamUrlSnapshot = null,
                        )
                    )
                },
                shape = SegmentedButtonDefaults.itemShape(0, 2),
                label = { Text("Локальный", maxLines = 1) },
            )
            SegmentedButton(
                selected = detail.soundType == SoundType.RADIO,
                onClick = { onDetailChange(detail.copy(soundType = SoundType.RADIO)) },
                shape = SegmentedButtonDefaults.itemShape(1, 2),
                label = { Text("Радио", maxLines = 1) },
            )
        }

        when (detail.soundType) {
            SoundType.LOCAL -> {
                LocalSoundChipRow(
                    selectedId = core.localSoundId,
                    onSelect = { onChange(core.copy(localSoundId = it)) },
                )
            }
            SoundType.RADIO -> {
                if (stations.isEmpty()) {
                    Text(
                        "Нет избранных станций. Добавьте их на вкладке «Радио».",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    stations.forEach { station ->
                        FilterChip(
                            selected = detail.stationId == station.id,
                            onClick = {
                                onDetailChange(
                                    detail.copy(
                                        stationId = station.id,
                                        stationNameSnapshot = station.name,
                                        streamUrlSnapshot = station.url,
                                    )
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(station.name) },
                        )
                    }
                }
                if (detail.stationId == null) {
                    Text(
                        "Станция не выбрана — при звонке будет только резервный локальный сигнал.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    "Если радио недоступно при звонке — автоматически включится локальный сигнал «${LocalSoundCatalog.titleOf(core.fallbackSoundId)}».",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        HorizontalDivider()

        // ---- Нарастание громкости (05) ----
        Text("Нарастание громкости", style = MaterialTheme.typography.titleSmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = core.rampEnabled,
                onCheckedChange = { onChange(core.copy(rampEnabled = it)) },
                modifier = Modifier.toggleSemantics("Нарастание громкости", core.rampEnabled),
            )
            Text(
                if (core.rampEnabled) "Включено" else "Выкл. (сразу целевая громкость)",
                Modifier.padding(start = 8.dp),
            )
        }
        if (core.rampEnabled) {
            val startMax = core.targetPercent.coerceAtLeast(0)
            Text("Старт: ${core.startPercent}%")
            Slider(
                value = core.startPercent.toFloat().coerceIn(0f, startMax.toFloat().coerceAtLeast(0.01f)),
                onValueChange = { onChange(core.copy(startPercent = it.toInt().coerceIn(0, core.targetPercent))) },
                // Диапазон до цели — иначе ползунок едет до 100% и визуально врёт.
                valueRange = 0f..startMax.toFloat().coerceAtLeast(0.01f),
            )
            val targetMin = maxOf(core.startPercent, 1)
            Text("Цель: ${core.targetPercent}%")
            Slider(
                value = core.targetPercent.toFloat().coerceIn(targetMin.toFloat(), 100f),
                // targetPercent ∈ 1..100 (AlarmCore.init) — 0% цели ломает copy().
                onValueChange = {
                    onChange(
                        core.copy(
                            targetPercent = it.toInt().coerceIn(maxOf(core.startPercent, 1), 100),
                        ),
                    )
                },
                valueRange = targetMin.toFloat()..100f,
            )
            if (core.startPercent >= core.targetPercent) {
                Text(
                    "Старт и цель совпадают — громкость не будет нарастать. Поднимите цель или выключите нарастание.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text("Длительность: ${formatRampDuration(core.durationSeconds)}")
            Slider(
                value = core.durationSeconds.toFloat(),
                onValueChange = {
                    val v = it.toInt().coerceIn(AlarmCore.MIN_RAMP_SECONDS, AlarmCore.MAX_RAMP_SECONDS)
                    onChange(
                        core.copy(
                            durationSeconds = v,
                            // Автостоп не меньше ramp + 60 c (05).
                            autoStopMinutes = core.autoStopMinutes.coerceAtLeast(((v + 60) + 59) / 60),
                        )
                    )
                },
                valueRange = AlarmCore.MIN_RAMP_SECONDS.toFloat()..AlarmCore.MAX_RAMP_SECONDS.toFloat(),
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                RampCurve.entries.forEachIndexed { i, curve ->
                    SegmentedButton(
                        selected = core.curve == curve,
                        onClick = { onChange(core.copy(curve = curve)) },
                        shape = SegmentedButtonDefaults.itemShape(i, RampCurve.entries.size),
                    ) { Text(curve.label()) }
                }
            }
        }

        HorizontalDivider()

        // ---- Отложить / автостоп / вибрация ----
        Text("Отложить: ${core.snoozeMinutes} мин", style = MaterialTheme.typography.titleSmall)
        Slider(
            value = core.snoozeMinutes.toFloat(),
            onValueChange = { onChange(core.copy(snoozeMinutes = it.toInt().coerceIn(AlarmCore.MIN_SNOOZE, AlarmCore.MAX_SNOOZE))) },
            valueRange = AlarmCore.MIN_SNOOZE.toFloat()..AlarmCore.MAX_SNOOZE.toFloat(),
        )
        val minAutoStop = core.minAutoStopMinutes
        Text(
            "Автостоп: ${core.autoStopMinutes} мин" + if (core.autoStopMinutes == minAutoStop) " (минимум)" else "",
            style = MaterialTheme.typography.titleSmall,
        )
        Slider(
            value = core.autoStopMinutes.toFloat(),
            onValueChange = {
                onChange(core.copy(autoStopMinutes = it.toInt().coerceIn(minAutoStop, AlarmCore.MAX_AUTO_STOP)))
            },
            valueRange = minAutoStop.toFloat()..AlarmCore.MAX_AUTO_STOP.toFloat(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = core.vibration,
                onCheckedChange = { onChange(core.copy(vibration = it)) },
                modifier = Modifier.toggleSemantics("Вибрация", core.vibration),
            )
            Text("Вибрация", Modifier.padding(start = 8.dp))
        }

        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }

        val radioNeedsStation = detail.soundType == SoundType.RADIO && detail.stationId == null
        Button(
            onClick = onSave,
            enabled = !saving && !radioNeedsStation,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                when {
                    saving -> "Сохранение…"
                    radioNeedsStation -> "Выберите станцию"
                    else -> "Сохранить"
                },
            )
        }
    }
}

@Composable
private fun TimeStepper(
    label: String,
    value: Int,
    range: IntRange,
    modifier: Modifier = Modifier,
    onChange: (Int) -> Unit,
) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            IconButton(onClick = {
                onChange(
                    ((value - 1 - range.first + (range.last - range.first + 1)) %
                        (range.last - range.first + 1)) + range.first,
                )
            }) {
                Icon(Icons.Filled.Remove, contentDescription = "Меньше")
            }
            // Фиксированная ширина цифр — «−»/«+» не пляшут при 09↔10.
            Text(
                text = String.format(Locale.US, "%02d", value),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.width(56.dp),
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            IconButton(onClick = { onChange(if (value + 1 > range.last) range.first else value + 1) }) {
                Icon(Icons.Filled.Add, contentDescription = "Больше")
            }
        }
    }
}
