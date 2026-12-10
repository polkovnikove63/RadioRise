# RadioRise

Радио-будильник для Android: просыпаешься под любимую станцию, а не под писк.

Без аккаунтов, рекламы и аналитики. Каталог станций — [Radio Browser](https://www.radio-browser.info/), запасной звук всегда локальный.

> Статус: **0.2.0-alpha**. Приложение уже можно ставить на телефон, но это ранняя версия — до релиза в магазине лучше оставить системный будильник как запасной.

## Что умеет

- Будильники с точным временем (exact alarm), в том числе после перезагрузки
- Станция на звонок + тихий prewarm за ~10 с, чтобы радио успело подключиться
- Если радио не заиграло за ~5 с — слышен локальный резервный сигнал
- Плавный подъём громкости (gentle ramp)
- Обычное радио в приложении (не только будильник)
- Карточка погоды на экране будильников (грубая геолокация; можно отказать)

## Скриншоты

| Будильники | Радио | Настройки |
|:---:|:---:|:---:|
| ![Будильники](docs/screens/alarms.jpg) | ![Радио](docs/screens/radio.jpg) | ![Настройки](docs/screens/settings.jpg) |

## Скачать APK

Готовые сборки — на вкладке [Releases](https://github.com/polkovnikove63/RadioRise/releases)  
(файл вида `RadioRise-0.2.0-alpha.apk`, ~4 MB).

Установка: скачать APK → разрешить установку из этого источника → установить.  
На Android 12+ после установки проверить разрешения: уведомления, точные будильники, показ поверх экрана блокировки (full-screen intent).

Через `adb`:

```bash
adb install -r RadioRise-0.2.0-alpha.apk
```

## Сборка из исходников

Нужны **JDK 17+** и Android SDK (см. `compileSdk` в `app/build.gradle.kts`).

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleRelease   # нужен app/keystore.properties + app/release.jks
```

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`  
Release APK: `app/build/outputs/apk/release/app-release.apk` (~4 MB с minify)

Подпись релиза настраивается локально (файлы с паролями в git не входят):

```bash
cp app/keystore.properties.example app/keystore.properties
# указать storeFile / пароли; положить .jks рядом
```

`applicationId`: `app.radiorise`.

## Структура

```
app/src/main/java/app/radiorise/
  alarm/     # расписание, FGS, prewarm, claim
  radio/     # обычное воспроизведение
  data/      # Room CE/DE, Radio Browser, погода
  ui/        # Compose-экраны
docs/        # архитектура, прогресс, матрица тестов
```

Подробности для разработчиков: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Конфиденциальность

- Нет аккаунтов и бэкенда приложения
- Нет трекеров и рекламных SDK
- Интернет — каталог станций, поток радио, опционально погода (Open-Meteo)
- `ACCESS_COARSE_LOCATION` только для погоды; при отказе карточка скрывается

## Лицензия

[MIT](LICENSE) — можно свободно использовать, менять и распространять при сохранении копирайта и текста лицензии.
