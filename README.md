# Buds Switch

Android-приложение и компактный 2×1 виджет рабочего стола для быстрого переключения режимов шумоподавления (**ANC** / **Прозрачность** / **Выкл**) на наушниках **Sony** и **Nothing / CMF**.

> ⚠️ **Проверка совместимости:** приложение проверялось **только на Google Pixel 8a**. На других смартфонах, оболочках Android и версиях прошивок наушников поведение может отличаться.

- **Application ID:** `com.xm4widget.app` (историческое внутреннее имя проекта — `Xm4Widget`)
- **Версия:** `1.2.0` (`versionCode 4`)
- **Android:** `minSdk 26` (Android 8.0+), `targetSdk 35`
- **Стек:** Kotlin `2.0.21`, AGP `8.7.2`, Gradle `8.10.2`, JDK 17, Material 3, Coroutines

## Возможности
- **2×1 виджет рабочего стола** — мгновенное переключение между **Шумодавом (ANC)** и **Прозрачностью** (или выключением), отображение состояния отключения и автообновление при подключении/отключении наушников.
- **Поддержка Sony** (`WF-1000XM4` и др., протоколы MDR V1/V2):
  - Переключение ANC / Ambient Sound / Off
  - Уровень прозрачности (`1–20`) и фокус на голосе (`Voice Focus`)
  - Чтение заряда батареи (левый / правый / кейс)
- **Поддержка Nothing / CMF** (`Ear (stick)`, `Ear (2)`, `Ear (a)`, `CMF Buds` и др., RFCOMM SPP UUID `aeac4a03-dff5-498f-843a-34487cf133eb`):
  - Переключение ANC / Прозрачность (учёт возможностей модели, например без прозрачности на `Ear (stick)` / `Open`)
  - Чтение заряда батареи и версии прошивки
- **Автоопределение подключённой гарнитуры** и опция «Повторный тап выключает».
- **Минимальные разрешения** — на Android 12+ используется только `BLUETOOTH_CONNECT` (без запроса геолокации для уже сопряжённых устройств).

## Структура проекта
```text
├── .github/workflows/android-ci.yml   # CI: unit-тесты и debug-сборка
├── app/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/kotlin/com/xm4widget/app/
│       │   ├── bluetooth/             # RFCOMM-клиенты Sony и Nothing + контроллер
│       │   ├── data/                  # SharedPreferences
│       │   ├── protocol/              # Кодеки и модели протоколов
│       │   ├── ui/                    # MainActivity
│       │   └── widget/                # AppWidgetProvider и BroadcastReceiver
│       └── test/kotlin/com/xm4widget/app/   # JUnit unit-тесты кодеков, клиента и UI state
├── keystore.properties.example        # Шаблон конфига для release-подписи
├── build.gradle.kts
└── settings.gradle.kts
```

## Сборка и тесты
1. Откройте проект в **Android Studio** (JDK 17, Android SDK 35) или соберите из консоли.
2. Убедитесь, что `local.properties` содержит путь к вашему Android SDK (`sdk.dir=...`).
3. Запустите unit-тесты и сборку:
   ```bash
   ./gradlew testDebugUnitTest assembleDebug
   ```
   *(На Windows PowerShell: `.\gradlew.bat testDebugUnitTest assembleDebug`)*

### Release-подпись (опционально)
Keystore и пароли не хранятся в репозитории. Чтобы подписать release APK:
1. Скопируйте `keystore.properties.example` в `keystore.properties` (игнорируется git) и укажите путь к своему `.jks` и пароли.
2. Либо передайте переменные окружения: `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.
3. Выполните `./gradlew assembleRelease` — готовый APK появится в `app/build/outputs/apk/release/`.

Если `keystore.properties` и переменные окружения не заданы, release-сборка выполнится без подписи.

## Лицензия
[MIT](LICENSE)
