# Android Screen Share

Описание серверного контракта для режима управления: [REMOTE_CONTROL.md](REMOTE_CONTROL.md).

## Сборка без Android Studio

Из корня проекта в PowerShell:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
$env:ANDROID_HOME = 'C:\Users\Admin\AppData\Local\Android\Sdk'
$env:GRADLE_USER_HOME = 'C:\Users\Admin\Documents\ChatGPT\android 2\.gradle-home'
$gradle = 'C:\Users\Admin\Documents\ChatGPT\android 2\gradle-local\gradle-8.9\bin\gradle.bat'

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
