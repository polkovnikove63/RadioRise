# DEPENDENCIES — RadioRise

Каталог версий: `gradle/libs.versions.toml`. Тулчейн: Gradle 9.7.1, AGP 9.5.3,
JDK 17, Kotlin 2.2.10, KSP 2.2.10-2.0.2.

## Платформа
| Компонент | Версия | Примечание |
|---|---|---|
| compileSdk | 37.2 | требуется Compose BOM 2026.11.01 (foundation 1.13.0 хочет 37.1+) |
| targetSdk | 37 | |
| minSdk | 26 | Direct Boot / Media3 совместимость |

⚠️ Платформа `android-37.2_r02` установлена вручную в
`~/Library/Android/sdk/platforms/android-37.2` (плейсхолдеры `${PLATFORM_VERSION}`
в `source.properties` исправлены) — через sdkmanager она недоступна.

## Основные
| Библиотека | Версия | Использование |
|---|---|---|
| androidx.compose:bom | 2026.11.01 | UI |
| compose-material3 | (BOM) | Material 3 |
| compose-material-icons-extended | (BOM) | иконки |
| androidx.navigation3:navigation3-{runtime,ui} | 1.2.2 | навигация |
| androidx.lifecycle:{runtime-ktx,viewmodel-compose,runtime-compose} | 2.11.1 | VM/lifecycle |
| androidx.activity:activity-compose | 1.13.0 | MainActivity |
| androidx.media3:{exoplayer,exoplayer-hls,session,datasource-okhttp,common} | 1.11.1 | playback |
| androidx.room3:room3-{runtime,compiler} | 3.0.3 | CE/DE БД (KSP) |
| androidx.datastore:datastore-preferences | 1.3.0 | настройки |
| com.squareup.okhttp3:{okhttp,logging-interceptor} | 5.5.1 | сеть, datasource |
| com.squareup.retrofit2:retrofit + converter-kotlinx-serialization | 3.0.0 | radio-browser API |
| org.jetbrains.kotlinx:kotlinx-serialization-json | 1.9.0 | DTO/alarms |
| org.jetbrains.kotlinx:coroutines-{core,android} | 1.10.2 | асинхронность |

## Тестовые
| Библиотека | Версия |
|---|---|
| junit | 4.13.2 |
| kotlinx-coroutines-test | 1.10.2 |
| mockwebserver3 | 5.5.1 |
| androidx.test:{core,ext-junit} | core 1.3.0 / ext 1.3.0 |

## Особенности Media3 1.11.1 (важно при апгрейде)
- `BaseAudioProcessor.buildAudioSink`-сигнатуры проверять по aar (`javap`): в 1.11.1 —
  `(Context, Boolean, Boolean): AudioSink`.
- `configure()` применяет форматы лениво (pending → `flush(StreamMetadata)`/`reset()`),
  поэтому `PcmSilenceProcessor` держит собственный `activeFormat` — см. P10-тест.
- `AudioProcessor.queueInput(ByteBuffer)` — не final, реализуется напрямую подклассом.
- `@UnstableApi` изолирован в `core/audio/SilenceMonitor.kt`.
