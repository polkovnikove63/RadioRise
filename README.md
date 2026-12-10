# RadioRise

Радио-будильник для Android: просыпаешься под любимую станцию, а не под писк.

Без аккаунтов, рекламы и аналитики. Каталог станций — [Radio Browser](https://www.radio-browser.info/), запасной звук всегда локальный.

> Статус: **0.2.0-alpha**. Работает на телефоне, но это личный pet-проект, не «готовый продукт из магазина». Параллельно держи системный будильник.

## Что умеет

- Будильники с точным временем (exact alarm), в том числе после перезагрузки
- Станция на звонок + тихий prewarm за ~10 с, чтобы радио успело подключиться
- Если радио не заиграло за ~5 с — слышен локальный резервный сигнал
- Плавный подъём громкости (gentle ramp)
- Обычное радио в приложении (не только будильник)
- Карточка погоды на экране будильников (грубая геолокация, можно отказать)

## Скриншоты

| Будильники | Радио | Настройки |
|:---:|:---:|:---:|
| ![Будильники](docs/screens/alarms.jpg) | ![Радио](docs/screens/radio.jpg) | ![Настройки](docs/screens/settings.jpg) |

## Сборка

Нужны **JDK 17+** и Android SDK (см. `compileSdk` в `app/build.gradle.kts`).

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleRelease   # нужен app/keystore.properties + app/release.jks
```

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`  
Release APK: `app/build/outputs/apk/release/app-release.apk` (~4 MB с minify)

Подпись релиза — локально:

```bash
cp app/keystore.properties.example app/keystore.properties
# заполни storeFile / пароли; положи .jks рядом
```

Файлы `app/release.jks` и `app/keystore.properties` в git не попадают.

## Скачать APK

Готовые сборки — на вкладке [Releases](https://github.com/polkovnikove63/RadioRise/releases)  
(файл вида `RadioRise-0.2.0-alpha.apk`, ~4 MB).

Репозиторий сейчас **private**: скачать могут только ты и те, кому дан доступ. Когда сделаешь public — ссылка заработает для всех.

На телефоне: скачал → «Установить неизвестные приложения» для браузера/Telegram → установить.  
Параллельно держи системный будильник.

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

После смены `applicationId` на `app.radiorise` это **новое** приложение рядом со старым `com.example…`. Старое можно удалить.

На Android 12+ проверь разрешения: точные будильники, уведомления, full-screen intent (показ поверх блокировки).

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
- `ACCESS_COARSE_LOCATION` только для погоды; при отказе карточка просто скрывается

## Лицензия

[MIT](LICENSE) — можно свободно использовать, менять и распространять; сохрани копирайт и текст лицензии.
