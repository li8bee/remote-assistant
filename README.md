# Remote Assistant

Android-клиент находится в корне репозитория. [Сервер, веб-админка и Electron](server/README.md) находятся в `server/`. Для версии 0.3.6 запускайте Gradle из корня, а команды npm и Docker Compose из `server/`.

Описание серверного контракта для режима управления: [REMOTE_CONTROL.md](REMOTE_CONTROL.md).

## Сборка без Android Studio

Скопируйте `gradle.properties.example` в `gradle.properties`. Укажите IPv4 сервера в `SERVER_IP`, порт в `SERVER_PORT` и код доступа в `ACCESS_CODE`. Сертификат HTTPS должен соответствовать адресу сервера. Для VPN скопируйте `vpn.properties.example` в `vpn.properties` и замените демонстрационную ссылку. Не редактируйте примеры для локальной сборки.

Файлы с профилями храните в игнорируемой папке `vpn-profiles/`. Для проверки подготовленных файлов перед каждым коммитом выполните `git config --local core.hooksPath .githooks`, если в проекте нет других хуков. Приватные параметры попадают в debug APK. Не распространяйте такие APK.

Из корня проекта в PowerShell:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$gradle = 'gradle.bat' # Gradle 8.9 в PATH

# Без встроенного VPN
& $gradle assembleDirectDebug --no-daemon --console=plain

# Со встроенным VPN
& $gradle assembleVpnDebug --no-daemon --console=plain

# Модульные тесты обоих вариантов
& $gradle testDirectDebugUnitTest testVpnDebugUnitTest --no-daemon --console=plain
```

| Вариант | APK | Настройка |
| --- | --- | --- |
| Direct | `app\build\outputs\apk\direct\debug\app-direct-debug.apk` | `ACCESS_CODE` в локальном `gradle.properties` или через `-PACCESS_CODE=...`. Телефон должен иметь доступ к серверу трансляции через обычную сеть Android. Эта версия не запускает VPN и не отключает уже работающий VPN. |
| VPN | `app\build\outputs\apk\vpn\debug\app-vpn-debug.apk` | Тот же `ACCESS_CODE` и `subscriptionUrl` в локальном `vpn.properties`. Если VPN-библиотеки нет в кэше, первая сборка скачает её и проверит SHA-256. |

`assembleDebug` собирает оба варианта. Не публикуйте APK, в которых заданы приватные параметры.
Оба варианта имеют ID пакета `com.codex.screenshare`, поэтому один заменяет другой при установке через `adb install -r` (с той же подписью).
