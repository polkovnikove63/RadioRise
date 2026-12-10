# PROGRESS — RadioRise

Дата: 2026-12-06 · Версия: 0.1.0-alpha · Статус: сборка зелёная, юнит-тесты core зелёные

## Что готово

### Сборка
- `./gradlew :app:assembleDebug` → **BUILD SUCCESSFUL**.
  APK: `app/build/outputs/apk/debug/app-debug.apk` (~26.8 MB).
- Gradle 9.7.1, AGP 9.5.3, JDK 17, Kotlin 2.2.10 + KSP 2.2.10-2.0.2.
- compileSdk 37.2 / targetSdk 37 / minSdk 26 (Compose BOM 2026.11.01 требует SDK 37.1+;
  платформа `android-37.2_r02` установлена вручную в `~/Library/Android/sdk/platforms/android-37.2`).

### Слой core
- `core/time/NextOccurrence` — повторы (LocalTime + маска дней bit0=Пн..bit6=Вс), one-shot,
  DST gap/overlap, смена зоны, epoch day. ✅ T01 (12 тестов).
- `core/audio/VolumeRamp` — единая формула gain: GENTLE (p²) / LINEAR / SMOOTH (smoothstep),
  OFF (duration ≤ 0 → сразу target), клампы, crossfade handoff local/radio. ✅ T02–T05 (12 тестов).
- `core/audio/SilenceMonitor` — `PcmSilenceProcessor` (BaseAudioProcessor, окна 250 мс,
  dBFS, thread-safe агрегаты) + `SilenceDetector` (verified 1.5 c / silence 8 c, гистерезис).
  ✅ P10 regression + детектор (10 тестов).

### Слой alarm/playback
- `AlarmCoordinator` / `AlarmPlaybackService` — foreground service `mediaPlayback`,
  audio focus (transient → pause+`PAUSED_BY_SYSTEM`, permanent → `TerminalReason.FAILED`),
  ExoPlayer: `handleAudioFocus=false`, `WAKE_MODE_LOCAL`, `REPEAT_MODE_ONE`, initial gain,
  `android.resource://` URI; radio URL из CE detail после Direct Boot unlock.
- `SilenceMonitor` подключён как release gate (раздел 8.3): PCM-анализ до gain, без аллокаций.
- `AlarmReceiver` — по spec 7.3: быстрая проверка action/id, делегация в service,
  без сети/БД; API 36 — nested `PendingResult` для `goAsync`.

### Данные
- CE/DE разделение: `CeDatabase`/`CeEntities` + `AlarmDeDatabase`, `DeDaos` (`stageAndActivate`
  = insertStrict(STAGED) + upsertCore; STAGED-события не играют).
- `AlarmRepository` — `observeSession()` pure map; `activeSession()` грузит participants отдельно.
- `SchedulingActor.buildEvent` возвращает доменный `AlarmEvent`, DAO-вызовы через `.toEntity()`.
- Remote: `RadioBrowserApi` (Retrofit + kotlinx.serialization), `SafeUrlPolicy` (BLOCKED_URL/TIMEOUT).

### UI (Compose, Material 3)
- Экраны: Alarms, Ring, Radio, AlarmEditor, Settings + навигация Navigation 3 (`Routes.*`).
- `AlarmEditorScreen` — value-based `updateDetail(detail)`; `RadioScreen` — обработка
  `BLOCKED_URL`/`TIMEOUT`.

## E2E-верификация конвейера (эмулятор, метод подмены часов)
Прогон 2026-12-06, эмулятор Pixel, clock jump на момент срабатывания:
1. **Доставка**: alarm `ALARM_MANAGER_ALARM_CLOCK` → `AlarmReceiver` claim (DE-транзакция,
   deliveryDelay 18–23 мс) → FGS `AlarmPlaybackService` разрешён из фона
   (allowlist alarm-clock) → `startForeground(mediaPlayback)` ok.
2. **Звонок**: focus granted (USAGE_ALARM) → локальный ExoPlayer играет
   (`gentle_alarm`, `android.resource://`, REPEAT_ONE), рампа громкости идёт
   (checkpoint каждые 5 с: audibleMs 35→90 с, gain 0.159→…), `firstAudioObservedAtWallMs` выставлен.
3. **Snooze через уведомление**: кнопка «Отложить на 5 минут» → сессия TERMINAL,
   создано событие `SNOOZE_GROUP` +5 мин → по наступлении новая сессия создалась и звонит. ✅
4. **Stop через уведомление**: кнопка «Выключить» → TERMINAL/STOPPED, уведомление снято,
   лишних событий нет (только регулярный следующий SCHEDULED). ✅
5. Терминальные причины в БД корректны (STOPPED; FAILED больше не воспроизводится).

## Исправлено в этой итерации
- **ROOT CAUSE «ring_session → FAILED»** (E2E-отладка конвейера будильника, 2026-12-06):
  `startSession` вызывался из корутины сервиса на `Dispatchers.Default`, а ExoPlayer
  требует main thread → `IllegalStateException: Player is accessed on the wrong thread`
  в `startLocal`→`setMediaItem` (~26 мс после старта), молча глотался catch'ем сервиса,
  сессия падала в `FAILED`. Диагностика осложнялась тем, что процесс приложения после
  быстрого завершения замораживался системой и не писал ничего в logcat.
  Фикс: `AlarmCoordinator.scope` → `Dispatchers.Main.immediate` (все paths трогают
  players), вызов `startSession` из `AlarmPlaybackService` — через
  `withContext(Main.immediate)`; `onTerminal` сам хопает на main.
- **POST_NOTIFICATIONS**: разрешение объявлено, но не запрашивалось в рантайме — на
  API 33+ уведомление будильника (кнопки стоп/отложить) молча блокировалось
  (`numBlocked=3` в dumpsys). Фикс: runtime-запрос в `MainActivity.onCreate`.
  При adb-тестах: `adb shell pm grant app.radiorise android.permission.POST_NOTIFICATIONS`.
- **Баг в `AlarmEditorScreen`**: ветка `else -> EditorForm(...)` без Scaffold `padding` —
  степперы времени уходили под TopAppBar и не нажимались.
- **Баг в `PcmSilenceProcessor`** (найден юнит-тестом): в Media3 1.11.1 `configure()` пишет
  только pending-форматы — `inputAudioFormat` применяется позже (`flush(StreamMetadata)`/
  `reset()`). Процессор читал `inputAudioFormat` и получал `NOT_SET` (encoding=0,
  sampleRate=-1): данные трактовались как float (мусорные dBFS), окно эмитилось сразу.
  Фикс: активный формат сохраняется в `onConfigure` в собственное `@Volatile`-поле.
- **Nav3-крэш старта**: routes не были `@Serializable` → `SerializationException` в
  `rememberNavBackStack`. Все 4 NavKey помечены `@Serializable`; проверено на эмуляторе.
- **P0**: wrap-around в `TimeStepper`; cross-coercion слайдеров настроек; Direct Boot
  (`AlarmRepository` c `detailDaoProvider` — pre-unlock CE-записи молча пропускаются);
  `CoroutineGoAsync` — handler + strict `finish()`.
- **P1**: `USE_EXACT_ALARM` в манифесте; upsert detail через `PK=alarmId`;
  `SafeUrlPolicy` (IPv6, без DNS в `isBlockedHostname`); `NetworkFactory` разделён —
  streaming-клиент без `callTimeout(30s)` (стримы обрывались на 30 с).
- **P2**: безопасные fallback в `Mappers` (`runCatching` для enum);
  flush/reset-гонка в `PcmSilenceProcessor` — пара (sum, count) консистентна под `aggLock`;
  `NormalRadioService` — явный `startForeground` при `ACTION_PLAY` (FGS-таймаут при
  зависшем prepare).
- **Snooze-group cancel-by-action (7.2)**: отключение/удаление будильника инвалидирует
  его membership; snooze-группа без участников отменяется (CANCELED в DE → cancel
  OS-intent → cleanup) — в `SchedulingActor.saveAlarm`/`deleteAlarm`/`reconcile` и
  defense-in-depth при доставке в `ClaimCoordinator` (`GROUP_EMPTY`).
- После Direct Boot/manifest-рефакторинга: `assembleDebug` + `testDebugUnitTest`
  → BUILD SUCCESSFUL; smoke на эмуляторе (Pixel 3a API 36) — старт без крашей.

## Фикс-пасс по код-ревью (2026-12-06)
- **P1 one-shot save**: новый будильник (и снятые все дни повтора) не сохранялся —
  `NextOccurrence.next` с `oneShotEpochDay=null` давал null → `RegistrationFailed`
  («Не удалось зарегистрировать будильник в системе»). В `SchedulingActor.saveAlarm`
  one-shot без явной даты базируется на «сегодня» (семантика «ближайшее время после
  текущего»; прошедшее время переносит на завтра).
- **P1 audioHook reason**: `AlarmPlaybackService` жёстко звал `onTerminal(STOPPED)` —
  терминальная причина snooze перезаписывалась на STOPPED в DE. Хук теперь получает
  `TerminalReason` (STOPPED/SNOOZED) от `SessionController`.
- **P2 ClaimCoordinator zombie**: активная same-boot сессия с прошедшим deadline
  (процесс погиб до markTerminal) поглощала новый триггер. Перед присоединением —
  freshness gate по монотонным часам: просроченная сессия force-terminal (`AUTO_STOPPED`),
  стартует свежая.
- **P2 SilenceMonitor tail**: `emitWindow` сбрасывал весь агрегат одним окном, а
  консьюмер считал окно за 250 мс — большие буферы недосчитывали время тишины/звука.
  Порционная эмиссия полных окон (RMS у равных долей совпадает с общим), хвост — до
  следующей порции, EOS — финальное окно с inputEnded.
- **P2 StationRepository**: сетевой цикл (включая блокирующий DNS discovery) — на
  `Dispatchers.IO`; `SocketTimeoutException` → `TIMEOUT` (не OFFLINE); `refreshById`
  возвращает реальную ошибку; `primaryApi` ленивый.
- **P2 SettingsDataStore**: атомарный read-modify-write — `update(transform)` применяет
  трансформацию внутри `dataStore.edit` (параллельные писатели не затирают друг друга).
- **P2 NormalRadioService**: player listener — ошибка/конец потока → `stopSelf()`
  (сервис не висит в foreground со stale-нотификацией).
- **P2 snooze TIME_SET**: `recomputeSnoozeAfterTimeChange` перерегистрирует OS-intent
  после сдвига wall (раньше аларм оставался на старом времени и терялся в прошлом).
- **P3**: `SCHEDULE_EXACT_ALARM` → `maxSdkVersion="32"` (на 33+ хватает USE_EXACT_ALARM);
  NAT64 `64:ff9b::/96` не блокируется целиком — вложенный IPv4 проверяется по общим
  v4-правилам (легитимный путь в интернет на IPv6-only сетях).
- Мусор: неиспользуемый `AppGraph.radioApi` удалён; `saveAlarm` catch логирует ошибку.
- **P1 radio search «Нет сети» (продолжение, 2026-12-06)** — корневых причин несколько,
  все в сетевом слое каталога:
  1. `ServerDiscovery.candidates()` вставлял **IP-литералы** в URL (DNS-discovery
     отдавал `hostAddress`) → `SSLHandshakeException`: у сертификатов зеркал нет IP SAN.
     Теперь — reverse-DNS (`hostName`), hostname-only, IP-литералы отфильтровываются
     (в т.ч. сырые IPv6 без скобок); DNS-кандидаты перемешиваются (по докам API).
  2. **`HostGuard.isBlockedAddress`: знаковое сравнение байта** —
     `a[0] >= 240.toByte()` (== -16) блокировал ВСЕ IPv4 с первым октетом 0..239,
     то есть практически весь интернет; легитимный IPv4 зеркал (91.98.4.78)
     отфильтровывался в `SafeDns`. Фикс: `(a[0].toInt() and 0xFF) >= 240`.
  3. **NAT64-проверка никогда не срабатывала**: префикс `64:ff9b::/96` в байтах —
     `00 64 ff 9b` (старший hextet 0x0064), а код сравнивал `a[0]==0x64 && a[1]==0x64`.
  4. `SafeDns` теперь сортирует адреса IPv4-первыми (HappyEyeballs-подобно): DNS может
     отдать AAAA раньше A, а IPv6-маршрут бывает недоступен — OkHttp перебирает адреса
     последовательно и без сортировки ждёт таймаут на мёртвом IPv6.
  - Тесты: `ServerDiscoveryTest` (hostname-only, отсутствие IP-литералов, last-working
    первым, fallback на bootstrap), `HostGuardTest` (регрессия знакового байта,
    приватные/reserved/CGNAT-диапазоны, IPv4-mapped и NAT64-вложенные адреса),
    `SchedulingActorOneShotTest` (регрессия one-shot default-date: прошедшее сегодня
    → завтра, будущее сегодня → сегодня, событие доходит до scheduler).
  - Верификация: 49/49 unit-тестов зелёные, `assembleDebug` ок; на эмуляторе подтверждено
    логами: hostname-URL вместо IP, IPv4 зеркала больше не блокируется, failover зеркал
    работает, `TIMEOUT` корректно отображается («Превышено время ожидания»). Финальный
    шаг «станции отрисовались списком» на этой машине невоспроизводим: TLS до
    `*.api.radio-browser.info` из эмулятора обрывается на хендшейке во ВСЕХ приложениях
    (Chrome падает так же, `net_error -103/-100`), при этом с хоста curl/python до тех же
    IP проходят за 0.3 c — на сетевом пути хоста действует фильтрация SNI radio-browser,
    обходящая только VPN-туннель хоста; процесс эмулятора (slirp) в туннель не попадает.
    К коду приложения отношения не имеет — на устройстве/сети без фильтрации каталог
    доступен.
- Верификация: `assembleDebug` + `testDebugUnitTest` — 34/34 зелёные; E2E на эмуляторе
  (clock jump): звонок 07:00 → snooze из уведомления (`TERMINAL/SNOOZED`, группа +5 мин
  через актора) → перезвон 07:05:45 → stop (`TERMINAL/STOPPED`, нотификация снята).

## Fallback поиска на order=votes (2026-12-06, вторая половина)

Контекст: на устройстве (Samsung SM-S942B) поиск зависает на всех зеркалах —
`order=clickcount` деградировал СЕРВЕРНО: полный скан кликов не укладывается ни в один
таймаут (curl с хоста: ответ обрывается после ~13–16 КБ, stall до timeout; `order=votes`
на те же параметры отвечает за 0.4–0.7 c). Спецификация (`RADIO_ALARM_SPEC.txt:233`)
требует clickcount, поэтому:

- **`StationRepository.search()`**: основной проход строго по спецификации
  (`SEARCH_ORDER="clickcount"`); резервный проход с `FALLBACK_ORDER="votes"` — по
  сигнатуре деградации: был `TIMEOUT` и нет `SERVER`/`BAD_RESPONSE`. Условие
  сознательно НЕ «все зеркала TIMEOUT»: живой прогон показал смесь
  `TIMEOUT, TIMEOUT, OFFLINE` (у fi1 после долгих зависаний отваливается DNS) —
  строгое «все» оставило бы пользователя с ошибкой. Чистый OFFLINE резервный
  проход не маскирует: упадёт быстро и вернёт исходную ошибку.
- **Вынесено из наблюдений на устройстве**: зеркало `fi1.api.radio-browser.info`
  исчезло из DNS (A/AAAA пустые) — bootstrap-список `ServerDiscovery` устарел,
  но не вреден: candidates с ним просто дают быстрый `UnknownHostException`.
- **`StationRepositorySearchTest`** (4 теста): all-TIMEOUT → votes-фолбэк; успешный
  clickcount-проход не запускает фолбэк; не-timeout ошибки (SERVER/OFFLINE без
  TIMEOUT) не запускают фолбэк; смесь TIMEOUT+OFFLINE запускает фолбэк.
  Регрессия по пути: пробел в URL пути даёт `URI` MALFORMED → станция
  отфильтровывается (тестовые DTO используют URL без пробелов).
- Верификация: `assembleDebug` + `testDebugUnitTest` — **53/53 зелёные**; APK
  установлен на устройство; живой лог устройства подтверждает запуск votes-фолбэка
  при смеси `TIMEOUT+OFFLINE`. Финальный шаг «результаты отрисовались» на устройстве
  в момент прогона не достигнут: в 15:03 все зеркала давали read-timeout даже на
  `order=votes` с устройства (при этом с хоста те же запросы — 200 за <1 c);
  гипотеза — сетевой путь устройства (NAT64/PMTU) либо временная деградация,
  требуется повторный прогон, когда устройство свободно.

## Bootstrap и диагностика сетевого пути (2026-12-06, вечер)

- **Пул зеркал radio-browser сжался до одного сервера**: `dig` показывает, что
  `fi1`, `nl1`, `at1` не имеют ни A, ни AAAA-записей; `all.api` и `de1` указывают
  на один и тот же IP `91.98.4.78`. `BOOTSTRAP_BASE_URLS` сокращён до `de1`
  (главный источник кандидатов — DNS-discovery через `all.api`).
  Замечание: failover-логика сохранена, но пока в DNS один сервер, перебирать
  нечего — деградация `clickcount` бьёт по всем «зеркалам» одновременно.
- **`NetworkFactory`**: в клиент каталога добавлен `EventListener pathDebug`
  (тег `NetPath`): `connectStart` логирует фактический адрес и семейство
  (`Inet4Address`/`Inet6Address` — NAT64 виден сразу), `connectFailed`/`callFailed`
  — причины. Назначение — следующий прогон на устройстве должен ответить,
  соединяется ли OkHttp по IPv4 или по NAT64-префиксу, и где именно рвётся вызов.
- Отклонённый совет (из внешнего ревью): уменьшение `SO_SNDBUF` клиента не лечит
  PMTU blackhole в направлении сервер→клиент — размер пакетов ответа определяет
  отправитель по negotiated MSS, клиентский send-буфер на них не влияет.
  Проверка MTU (`ping -M do -s N 91.98.4.78` с устройства) остаётся в плане —
  устройство было отключено от adb.
- Верификация: `assembleDebug` + `testDebugUnitTest` — 53/53 зелёные; тесты
  `StationRepositorySearchTest` переведены на одно-зеркальный bootstrap
  (+ инварианты вместо порядка обхода: `candidates()` перемешивает DNS-хосты).
- Подтверждение от сервиса: `GET /json/servers` возвращает ровно один сервер —
  `de1` (IPv4 `91.98.4.78`, IPv6 `2a01:4f8:1c1d:699::1`). Список совпадает с
  сокращённым bootstrap. `curl -6` с хоста идёт через v4-mapped `::ffff:91.98.4.78`
  (реального IPv6-маршрута у хоста нет) — чистый IPv6-путь к зеркалу с хоста
  не проверить; решающий тест — `NetPath` с устройства (устройство было отключено
  от adb, прогон отложен).

## Итоговый диагноз read-timeout: DPI-тарпит TLS по отпечатку клиента (2026-12-06)

Прогон на устройстве (Samsung SM-S942B, authorized) + серия host-экспериментов сняли
все сетевые гипотезы по очереди:

1. **`NetPath` на устройстве**: `connectStart 91.98.4.78 (Inet4Address)` — путь
   чисто IPv4, никакой IPv6/NAT64. Гипотеза IPv6 снята.
2. **MTU не при чём**: `ping -M do -s 1472 91.98.4.78` с устройства проходит
   (полные 1500). PMTU-чёрная дыра снята.
3. **Не VPN на устройстве**: `ip rule`/`ip link` — только wlan0, tunl0 DOWN;
   Wi-Fi validated, DNS — роутер 192.168.31.1.
4. **Не провайдер «вообще»**: curl с хоста по ПРЯМОМУ пути (`--interface en0`,
   в обход VPN) — 200 за 0.57 c; 6/6 повторов стабильно; с заголовком
   `Accept-Encoding: gzip` — тоже.
5. **Не устройство**: OkHttp-проба с хоста (тот же OkHttp 5.5.0, те же таймауты,
   что в приложении) воспроизвела зависание НА ХОСТЕ — `SocketTimeoutException`
   внутри `Http2Stream$FramingSource.read`; с форсом HTTP/1.1 — то же (timeout по
   callTimeout). При этом curl на тех же URL (и на h2) стабилен 6/6.
6. **Не содержимое запроса**: тот же OkHttp-клиент по plain HTTP к de1 —
   200/190 мс; контрольные google/github через TLS — 200.
7. Проект на OkHttp 5.5.0 — `fastFallback` уже активен, но не при чём: IPv4
   единственный путь, и коннект сам по себе проходит.

**Вывод**: на прямом (не-VPN) пути этой сети DPI классифицирует TLS-потоки к
`*.api.radio-browser.info` по ClientHello-отпечатку: OpenSSL/браузерные
отпечатки проходят с данными, прочие (JVM TLS; на устройстве — Conscrypt/OkHttp)
получают завершённый хендшейк, но данные ответа тарпитятся (хендшейк — это
несколько КБ от сервера, они доходят; HTTP-ответ 5–6 КБ — нет; таймаут ровно по
readTimeout). Согласуется с более ранним наблюдением на эмуляторе (slirp, прямой
путь): там TLS обрывался целиком. Клиентскими средствами приложения это не
обходится (подделка TLS-отпечатка — не вариант).

**Рабочий обход для пользователя устройства**: включить VPN на телефоне
(v2rayNG установлен, был выключен) — трафик уйдёт в туннель, как у хоста, где
всё работает. Проверка после включения: поиск «jazz» в приложении → ожидаем
список станций через fallback `clickcount→votes` (либо сразу clickcount, если
деградация скана на сервере прошла).

**E2E-подтверждение (2026-12-06, ~17:49)**: VPN на устройстве включён —
поиск «jazz» успешно вернул и отрисовал список станций («Результаты поиска»:
Smooth Jazz Lounge, Radio Swiss Jazz и др.); в логах — connectStart без
callFailed, ошибок поиска нет. Пользователь запустил воспроизведение — радио
играет. Тем самым закрыт последний пункт E2E-верификации каталога
(«станции отрисовались списком» на реальном устройстве), считавшийся
невоспроизводимым на этой машине из-за сетевой фильтрации. Осторожно: вне VPN
на этой сети каталог снова недоступен (DPI-тарпит, см. выше) — это ограничение
среды, не приложения.

Проверка «сервер или сеть» для деградации clickcount: curl h2 с хоста обрывал
ОТВЕТ на ~13 КБ (exit 28, partial body) — серверный скан кликов действительно
деградировал на момент тестов; fallback на `votes` в приложении остаётся
обоснованным независимо от сетевой проблемы.

## Локальный каталог RU-холдингов как аварийный источник (2026-12-06, вечер)

Radio-browser.info недоступен из РФ без VPN (см. «Итоговый диагноз») — добавлен
аварийный источник каталога, живущий на российских хостах:

- **Проверка источников** (curl с хоста): API `Дача` и `Love Radio` отвечают
  (77 и 61 опубликованных станций, формат `{"data":[{title, code, streamUrl,
  published}]}`, потоки — HTTPS `stream2.n340.com/...`, HEAD → 200 `audio/mpeg`);
  `meta.hostingradio.ru/stations.json` бесполезен (только идентификаторы потоков,
  хост воспроизведения не резолвится); `fmstream.org` не проверялся.
- **`data/remote/LocalCatalogSource.kt`**: `LocalCatalogApi` (Retrofit,
  `GET backend/api/v1/{holding}/music-stream/list`), hosts = `[radiodacha.ru,
  loveradio.ru]`; успех хотя бы одного хоста — успех источника. Станции маппятся
  в доменную модель с `id=loc:<code>@<host>`, `externalUuid=null` (клики и
  refresh-by-uuid определены только для radio-browser), `countryCode=RU`;
  streamUrl проверяется `HostGuard.checkHttpsUrl` (HTTPS-only, раздел 10).
  Поиск — клиентская фильтрация по подстроке имени + пагинация (offset/limit 30).
- **`StationRepository.search()`**: цепочка стала `clickcount → votes →
  ЛОКАЛЬНЫЙ каталог → stale-кэш → ошибка`. Локальный источник запускается при
  полном провале обоих проходов по зеркалам (сетевая блокировка) и стоит ДО
  stale-кэша (свежие данные ценнее). Конструктор: `localSource: LocalCatalogSource? = null`.
- **DI**: `AppGraph.stationRepository` получает `LocalCatalogSource` на том же
  `NetworkFactory.okHttp(VERSION_NAME)`.
- **Тесты**: `full radio-browser failure falls back to local catalog`,
  `local catalog failure falls through to error` — всего 55/55 зелёные.
- Устройственная верификация (без VPN) — после установки сборки пользователем.

## Плеер: состояние в UI, stop, фиксы ревью (2026-12-06, вечер)

Ревью кнопок воспроизведения (ТЗ §4.4 + P15) выявило: UI не знал, что играет,
stop из приложения был недоступен (только системная media-нотификация), плюс 6 багов.

- **Мини-плеер + stop (§4.4)**: `RadioPlayback` (singleton StateFlow: URL/title/status
  IDLE→CONNECTING→PLAYING|ERROR) обновляется `NormalRadioService` (listener плеера;
  ERROR переживает destroy до следующего play/крестика). В `RadioScreen`: мини-плеер
  над списком («В эфире / Подключение… / Ошибка» + ⏹), на играющей карточке ▶ меняется
  на ⏹. Пауза live = stop + reconnect (по ТЗ), отдельного ⏸ нет.
- **B1 избранное из поиска**: результаты поиска не сохранялись в DAO, а `setFavorite`
  был `UPDATE` → тихий no-op. Новый `StationRepository.setFavorite(station, favorite)`
  делает upsert; несохранённая станция при favoriting сохраняется.
- **B2 клики**: `onUserStarted` теперь `withContext(IO)` — ленивый `primaryApi`
  делал блокирующий DNS на Main; `NetworkOnMainThreadException` глотался,
  click-count не регистрировался никогда.
- **B3 пустой поиск**: честное «Ничего не найдено» вместо «Результаты поиска»
  над сохранёнными; при успешном `addCustom` поиск сбрасывается (новая станция видна).
- **B4 HLS-детект** в `AlarmCoordinator`: по `Uri.lastPathSegment`, не по хвосту строки
  (`*.m3u8?token=…` с точкой в query ломал определение → ложный fallback будильника).
- **B5 будильник глушит радио**: `AlarmPlaybackService` перед стартом сессии вызывает
  `NormalRadioService.stop()` (ТЗ P15: на alarm обычное радио stop, не resume) —
  раньше радио лишь паузилось по focus и висело FGS-нотификацией весь звонок.
- **B6**: валидация пустого имени/URL в диалоге добавления станции.
- **Тесты**: 57/57 зелёные (+ favorite-upsert, + onUserStarted click/failure).
- **Эмулятор Pixel 3a API 36 (emulator-5554)**: добавление своей станции (radio-browser
  недоступен и с эмулятора — DPI сети хоста), плей SomaFM → «В эфире» + FGS mediaPlayback,
  stop из мини-плеера → сервис и мини-плеер исчезли, favorite → `favorite=1` в CE-БД.
  Крашов нет.

## Поиск без VPN: гонка с локальным каталогом (2026-12-06, вечер)

Ревью логов поиска на телефоне: пользователь ретапал «Найти», каждый ретап **отменял**
начатую цепочку (JobCancellationException), а сама цепочка на тарпит-сети занимала
~2 мин (4×30 с callTimeout + локальный) — до локального каталога поиск не доживал.

- **Гонка с приоритетом** (`StationRepository.search`): локальный каталог фетчится
  параллельно цепочке зеркал; если после его готовности цепочка не ответила за
  `LOCAL_GRACE_MS = 12 с` — показываем локальный и отменяем цепочку. Успех зеркал
  в грейс — они приоритетнее (06). Локальный пуст (запрос не в названиях Дача/Love) —
  ждём цепочку до конца (stale-кэш).
- **Таймауты каталога**: callTimeout 30→12 с, readTimeout 15→10 с (`NetworkFactory.okHttp`;
  стриминг не тронут). Тарпит-зеркало больше не съедает 30 с на проход.
- **Дедуп «Найти»** (`RadioViewModel.search`): повторный тап с тем же запросом не
  перезапускает активный поиск.
- **Телефон (Samsung SM-S942B, без VPN)**: запрос «love» — результат через ~13 с
  (локальный каталог LoveRadio), в логах цепочка отменена ровно по истечении грейса.
  57/57 юнит-тестов зелёные.
- Русский поиск работает (подстрока без учёта регистра): «дача», «диско», города;
  «джаз»/«европа плюс» в аварийном каталоге не найдутся — там только Дача/Love Radio.

## Фикс-пасс по ревью надёжности (2026-12-06, вечер)

Блокеры из code-review закрыты в коде; `testDebugUnitTest` зелёный (59 тестов).

- **Self-cancel при save**: `cancelOldEventsOf(alarmId, keepEventId)` больше не отменяет
  только что `SCHEDULED` event; регрессия в `SchedulingActorOneShotTest`.
- **AlarmCoordinator lifecycle**: не синглтон — `AppGraph.createAudioCoordinator()` на
  каждый `AlarmPlaybackService`; `shutdown()` больше не убивает следующий звонок.
- **Claim после FGS**: `AlarmReceiver` только стартует сервис; durable claim — внутри
  сервиса после `startForeground`; sticky recovery активной сессии.
- **B-08**: reconcile после Stop **и** Snooze; `endHook` координатора — после AUTO_STOPPED/FAILED;
  restore ERROR/PENDING + будущих snooze-групп.
- **Stop/Snooze**: mutex + идемпотентность `commandId`; snooze-group → реальные memberships.
- **SilenceMonitor**: `queueInput` потребляет входной буфер; radio stall watch + fallback.
- **SafeUrl**: multicast `224/4`, `Proxy.NO_PROXY`, лимит редиректов.
- **FSI/API26**: оконные флаги на API 26; `sessionId` в FSI; B-09 padding; CE detail до DE +
  сверка ревизии; `fallbackSoundId` для радио; target% ≥ 1.

Устройственная проверка (Samsung/OnePlus) после этих правок — ещё нужна.

## Что осталось
0. Устройственная верификация локального каталога без VPN: выключить VPN →
   поиск → ожидаем станции Дача/Love Radio.
1. Инструментальные тесты (androidTest) — E2E будильника на устройстве/эмуляторе API 37.
2. Калибровка порогов `PcmSilenceProcessor` (AUDIBLE −50 / SILENCE −55 dBFS) на реальном аудио.
3. `gradle lint` + полный прогон перед релизной сборкой.
4. ~~Radio-каталог: финальное E2E «станции отрисовались списком»~~ — выполнено 2026-12-06
   на устройстве (Samsung SM-S942B) через VPN; вне VPN каталог на этой сети недоступен
   из-за DPI-тарпита TLS (см. «Итоговый диагноз»), к приложению отношения не имеет.
5. Device matrix после reliability-патча: два звонка без kill процесса, edit enabled-alarm,
   reboot+PIN, Samsung FSI, OnePlus save+ring.


## Команды
```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest --console=plain
```
