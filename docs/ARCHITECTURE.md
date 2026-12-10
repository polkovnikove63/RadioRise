# ARCHITECTURE — RadioRise

Радио-будильник: Kotlin / Compose / Media3 1.11.1. Слои: `ui` → `alarm` (orchestration) →
`core` (чистая логика) + `data` (CE/DE, remote). Внешний spec: `RADIO_ALARM_SPEC.txt`
(разделы 05 — громкость, 7.x — сценарии будильника, 8.x — надёжность).

```
ui/            Compose-экраны + Navigation 3
 ├─ AlarmsScreen, RingScreen, RadioScreen, AlarmEditorScreen, SettingsScreen
 └─ AppRoot (Routes), theme/
alarm/
 ├─ receiver/AlarmReceiver      — точка входа exact-alarm (spec 7.3: быстрый, без сети/БД)
 ├─ schedule/AlarmScheduler     — AlarmManager exact / окно; ACTION_EVENT public
 │   └─ SchedulingActor        — домен→entity, buildEvent → AlarmEvent, stageAndActivate
 ├─ playback/AlarmPlaybackService — FGS mediaPlayback, wake lock, Direct Boot
 │   ├─ AlarmCoordinator       — запуск сессии, audio focus, терминальные причины
 │   ├─ SessionController      — состояние сессии (PLAYING/PAUSED_BY_SYSTEM/…)
 │   └─ ClaimCoordinator       — подтверждение пробуждения пользователем
 └─ notification/Notifications — канал будильника, full-screen intent
core/
 ├─ time/    NextOccurrence, ZoneChangePolicy, TimeSource/SystemTime
 ├─ audio/   VolumeRamp (единая формула gain), SilenceMonitor (release gate, spec 8.3)
 ├─ model/   Models.kt (AlarmDetail, AlarmEvent, RampCurve, TerminalReason…)
 └─ permissions/CapabilityChecker — exact alarm / notification permission
data/
 ├─ ce/      CeDatabase (device-encrypted: settings, session detail — читается до unlock)
 ├─ de/      AlarmDeDatabase, DeDaos (stageAndActivate: STAGED → core upsert)
 ├─ remote/  RadioBrowserApi (Retrofit+kotlinx.serialization), SafeUrlPolicy, Dtos
 ├─ repository/ AlarmRepository, StationRepository, Mappers
 └─ di/AppGraph — ручной DI-граф
radio/playback/NormalRadioService — обычное прослушивание радио вне будильника
```

## Ключевые решения

- **CE/DE**: детали сессии будильника — в device-encrypted БД (доступны до первого unlock),
  core-данные — в default-encrypted. Radio URL читается из CE detail только после
  Direct Boot unlock, не через extras.
- **Audio focus**: transient-loss → pause + `PAUSED_BY_SYSTEM` (возобновление), permanent →
  `TerminalReason.FAILED`. ExoPlayer создан с `handleAudioFocus=false` — фокусом управляет
  `AlarmCoordinator`, а не плеер.
- **Silence gate (8.3)**: `PcmSilenceProcessor` (extends Media3 `BaseAudioProcessor`) анализирует
  декодированный PCM ДО per-player gain. Окна 250 мс, агрегаты RMS→dBFS копятся атомарно
  (raw long bits), audio thread не блокируется. `SilenceDetector`: verified после 1.5 c
  сигнала > −50 dBFS; silence при ≥8 c < −55 dBFS; гистерезис; reset на discontinuity.
  `@UnstableApi` изолирован в этом файле.
- **Media3 1.11.1 pending-форматы**: `configure()` не применяет `inputAudioFormat` сразу —
  только после `flush(StreamMetadata)`/`reset()`. Процессор держит собственный
  `@Volatile activeFormat`, установленный в `onConfigure` (регрессия покрыта тестом P10).
- **VolumeRamp (05)**: gain 0..1 — линейный коэффициент (не dB). `GENTLE → p²`, `LINEAR → p`,
  `SMOOTH → p²(3−2p)`; `durationMs ≤ 0` → сразу target. `audibleElapsedMs` не тикает во время
  доказанной паузы. Crossfade local/radio: `local=g·(1−w)`, `radio=g·w`, w за 0.75–1.5 c,
  суммарный коэффициент ≤ g.
- **NextOccurrence (7.1)**: маска дней bit0=Пн..bit6=Вс (1..127), системная зона, перебор
  0..7 дат; one-shot — строго будущее (пропущенное время → завтра, не +24 ч); DST gap —
  сдвиг на длину gap, overlap — ранний offset.
- **AlarmReceiver (7.3)**: без сети/БД, extras не источник истины; API 36+ — nested
  `BroadcastReceiver.PendingResult` с `goAsync`.
- **STAGED-события** не играют: `stageAndActivate` = insertStrict(STAGED) + upsertCore.

## Сборка

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest --console=plain
```
Нужны JDK 17+ и Android SDK (compileSdk из `app/build.gradle.kts`).
