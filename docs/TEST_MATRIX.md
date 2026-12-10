# TEST_MATRIX — RadioRise

Запуск: `gradle :app:testDebugUnitTest` (см. PROGRESS.md). Отчёты:
`app/build/reports/tests/testDebugUnitTest/`, XML: `app/build/test-results/`.

Текущий прогон (2026-12-06): **34 теста, 0 failures, 0 errors**.

## Юнит-тесты (JVM)

### T01 — NextOccurrence (`core/time/NextOccurrenceTest.kt`, 12 тестов) ✅
| Кейс | Что проверяет |
|---|---|
| repeat today after now | повтор срабатывает сегодня, если время ещё впереди |
| repeat today before now | перенос на следующую подходящую неделю |
| every day mask | ежедневный будильник — завтра |
| bit0 monday / bit6 sunday | семантика битов маски |
| invalid masks rejected | маски 0, -1, 0b1000_0000 |
| one-shot future today | остаётся сегодня |
| one-shot missed → TOMORROW | не +24 ч |
| universal next delegates | mask=0 → one-shot путь, mask≠0 → repeat |
| DST gap | сдвиг вперёд на длину gap (America/New_York, март) |
| DST overlap | ранний offset (EDT −04:00, ноябрь) |
| zone change | сохраняет локальное время или MISSED (null) |
| epoch day | канонический маппинг дат |

### T02–T05 — VolumeRamp (`core/audio/VolumeRampTest.kt`, 12 тестов) ✅
| ID | Кейс |
|---|---|
| T02 | контрольные точки примера ТЗ: 15→80 %, GENTLE, 300 с (75/150/225/300 с → 0.190625/0.3125/0.515625/0.80) |
| T02 | percent() UI согласован с gain (15 % → 80 %) |
| T03 | GENTLE = p² (0.5→0.25); LINEAR = p; SMOOTH = smoothstep (0.5→0.5) |
| T03 | SMOOTH S-образность: q1 < 0.25 < q3 |
| T04 | OFF (duration ≤ 0, в т.ч. отрицательный) → сразу target |
| T04 | elapsed > duration → кламп к target |
| T04 | отрицательный elapsed → как 0 |
| T04 | границы 0..1; require: target ≥ 1, start ≤ 100 |
| T05 | пауза не расходует audible-время (100 c − 60 c паузы → p=0.2 из 200 c) |
| — | crossfade: сумма весов = g, границы 0/1, кламп w, суммарный ≤ g |

### P10 + SilenceMonitor (`core/audio/SilenceMonitorTest.kt`, 10 тестов) ✅
| ID | Кейс |
|---|---|
| P10 | configure: PCM-16bit/float проходят, остальное → UnhandledAudioFormatException |
| P10 | queueInput: passthrough без изменений (посемпловое сравнение) |
| P10 | queueEndOfStream: residual-окно (< 250 мс) выходит с inputEnded=true, dBFS ≈ −9 для синуса 0.5 |
| P10 | flush/reset очищают агрегаты (после flush — пусто, после reset — работает) |
| P10 | окно 250 мс → ровно один агрегат, inputEnded=false |
| — | verified после 1.5 c громкого сигнала (6 окон по 250 мс) |
| — | гистерезис: пауза в подтверждении сбрасывает счётчик |
| — | silence при ≥ 8 c < −55 dBFS ровно один раз, после verified |
| — | громкое окно между тихими сбрасывает silence-счётчик |
| — | reset() снимает verified, подтверждение требуется заново |

## Не покрыто (план)
| Область | Тип | Когда |
|---|---|---|
| E2E будильника (receiver → service → звук) | androidTest / эмулятор API 37 | следующая итерация |
| Калибровка порогов −50/−55 dBFS на реальном потоке | ручная, на устройстве | перед beta |
| SafeUrlPolicy / RadioBrowserApi | юнит + MockWebServer3 (зависимости уже подключены) | следующая итерация |
| AlarmRepository / SchedulingActor (Room in-memory) | instrumentation | следующая итерация |
| UI Compose (ui-test-junit4) | instrumentation | после стабилизации UX |
| lint | `gradle lint` | перед релизной сборкой |
