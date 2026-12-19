# Remote Assistant

Remote Assistant 0.3.6 помогает показать экран телефона специалисту через браузер. Приложение «Помощь внука!» передаёт видео без звука и записи. Владелец телефона может отдельно разрешить одному оператору нажатия, свайпы, «Назад» и «Домой» на срок до 15 минут. Для каждого нового сеанса Android запрашивает согласие.

Android-проект находится в корне. В [server/](server/README.md) лежат API на NestJS, веб-клиент и админка на React, клиент Electron и конфигурация LiveKit. API создаёт комнаты и выдаёт права, LiveKit передаёт видео и команды. [Протокол управления](REMOTE_CONTROL.md) описывает проверку оператора и подтверждения жестов.

| Цель | Порядок действий |
| --- | --- |
| Проверить показ экрана между двумя вкладками на ПК | [Собрать сервер](#server-build) → [запустить локально](#local) |
| Подключить телефон к готовому серверу | [Проверить адрес сервера](#phone-server) → [собрать APK](#android-build) → [установить и запустить](#phone) |
| Поднять новый сервер для телефона | [Собрать сервер](#server-build) → [настроить VPS](#phone-server) → [собрать APK](#android-build) → [начать сеанс](#phone) |

<a id="server-build"></a>
## 1. Сборка серверной части

Нужны Node.js 22.12 или новее и npm. Выполняйте команды из корня репозитория в терминале Linux. Для отдельной копии на VPS, где уже лежит содержимое `server/`, начните сразу с `npm ci`.

```bash
cd server
node --version
npm ci
npm run typecheck
npm test
npm run build
```

Сборка создаст `apps/web/dist/index.html` и `apps/server/dist/main.js`. Сервер отдаёт веб-интерфейс из первой папки. Для запуска понадобится отдельный LiveKit Server 1.14.0. При старте API удаляет оставшиеся комнаты с префиксом `screensvc-`. Не подключайте тестовую копию к рабочему LiveKit.

<a id="local"></a>
## 2. Локальный запуск в браузере

Выполняйте команды из `server/`. При первом запуске `setup` создаст `.env` со случайным паролем администратора и кодом клиента. Для LiveKit ниже используется Docker Compose на Linux с сетью хоста.

```bash
test -f .env || npm run setup
docker compose -f compose.dev.yaml up -d
npm run dev
```

Без Docker вместо команды Compose запустите в отдельном терминале `livekit-server --config deployment/livekit.local.yaml`. Оставьте его работающим. `npm run dev` запускает API на порту 3000 и Vite на 5173. Для запуска уже собранного сервера без Vite используйте отдельное окружение с согласованным `APP_ORIGIN` и передайте переменные процессу Node. Обычный `npm start` сам файл `.env` не загружает.

1. В другом терминале выполните `curl -fsS http://localhost:5173/api/health`. Ожидается `{"ok":true}`.
2. Откройте [админку](http://localhost:5173/admin) и войдите с `ADMIN_PASSWORD` из локального `server/.env`.
3. Во второй вкладке откройте [страницу клиента](http://localhost:5173/), укажите имя и `CLIENT_ACCESS_CODE` из того же файла. Нажмите «Поделиться экраном» и выберите окно с тестовым содержимым.
4. Измените содержимое окна и убедитесь, что изображение обновляется в админке. Нажмите «Остановить демонстрацию» и проверьте, что карточка исчезла.
5. Для остановки нажмите `Ctrl+C` в терминале разработки. Затем выполните `docker compose -f compose.dev.yaml down` либо остановите отдельный процесс LiveKit.

Для автоматической проверки после сборки оставьте запущенным только тестовый LiveKit, освободите порт 3000 и выполните `npx playwright install chromium`, затем `npm run test:e2e` и `node check-feedback.mjs`. Последний тест имитирует телефон.

<a id="phone-server"></a>
## 3. Сервер для Android

**Если сервер уже настроен**, проверьте с внешней сети `https://<IPv4>:5173/api/health` и `https://<IPv4>:5173/admin`. При действующем сертификате и ответе `{"ok":true}` переходите к сборке APK. Не запускайте настройку повторно.

Клиент 0.3.6 принимает IPv4 и один порт для HTTPS и WSS. Сертификат должен быть доверенным на телефоне и включать этот IP. Локальный HTTP-стенд предназначен для браузера. [Вариант Compose с двумя доменами](server/README.md) подходит для веб-клиента и Electron. Для него потребуются изменения адресации и проверки URL в Android.

### Подготовка нового VPS

Далее приведён вариант для Linux с systemd. Шаблоны рассчитаны на пользователя `screen`, каталог `/home/screen/codex/service` и публичный IPv4 на сетевом интерфейсе сервера. При другом пути или пользователе исправьте пути и имя в локальной копии шаблонов. Команды выполняйте от этого пользователя.

1. Разместите **содержимое** `server/` в `~/codex/service/`. Файл `package.json` должен лежать прямо в этом каталоге. Установите Node.js и выполните сборку из раздела 1 на VPS.
2. Подготовьте каталоги и локальную копию конфигурации. Адрес `192.0.2.10` в шаблонах зарезервирован для примеров. Замените его своим IPv4 во всех файлах `deployment/public-ip/`. В `screen-public-app.service` укажите полный путь к Node из `command -v node`.

```bash
cd ~/codex/service
umask 077
mkdir -p deployment/generated/bin
test -d deployment/public-ip || cp -R deployment/public-ip.example deployment/public-ip
command -v node
```

3. Поместите исполняемые файлы `livekit-server` и `caddy` в `deployment/generated/bin/`. Нужна сборка Caddy с поддержкой короткоживущих сертификатов для IP и профиля `shortlived`. Проверьте конфигурацию командой `deployment/generated/bin/caddy validate --config deployment/public-ip/Caddyfile --adapter caddyfile`.
4. Разрешите входящие TCP 80 для проверки сертификата, TCP 5173 для HTTPS/WSS, TCP 7891 и UDP 7892 для WebRTC. Проверьте также правила провайдера и сохраните доступ по SSH. Порты 15173, 7890 и 18080 предназначены для локальных соединений.

### Параметры и запуск служб

Создайте следующие файлы в `deployment/generated/` с правами `600`. Они исключены из Git.

- В `access.env` задайте отдельными строками `ADMIN_PASSWORD`, `CLIENT_ACCESS_CODE`, `LIVEKIT_API_KEY` и `LIVEKIT_API_SECRET` в формате `ИМЯ=значение`. Сгенерируйте четыре независимых случайных значения, например по 32 случайных байта в шестнадцатеричном виде. Сохраните их в менеджере паролей.
- В `public.env` используйте следующие параметры, заменив оба вхождения `192.0.2.10` своим адресом.

```dotenv
NODE_ENV=production
APP_ORIGIN=https://192.0.2.10:5173
HOST=127.0.0.1
PORT=15173
TRUST_PROXY=1
LIVEKIT_INTERNAL_URL=http://127.0.0.1:7890
LIVEKIT_PUBLIC_URL=wss://192.0.2.10:5173
MAX_SESSIONS=30
```

В `livekit-public.yaml` замените IP и оба обозначения в угловых скобках фактическими значениями из `access.env`. LiveKit читает ключ и секрет из YAML.

```yaml
port: 7890
bind_addresses: [127.0.0.1]
rtc:
  node_ip: 192.0.2.10
  use_external_ip: false
  tcp_port: 7891
  udp_port: 7892
room:
  auto_create: false
logging:
  level: warn
keys:
  "<LIVEKIT_API_KEY>": "<LIVEKIT_API_SECRET>"
```

Запустите LiveKit, затем API и HTTPS. Перед запуском изучите `enable.sh`. Он запрашивает sudo, настраивает сокет TCP 80, автозапуск пользовательских служб и правила активного UFW.

```bash
cd ~/codex/service
chmod 600 deployment/generated/{access.env,public.env,livekit-public.yaml}
systemctl --user enable --now "$PWD/deployment/public-ip/screen-public-media.service"
systemctl --user enable --now "$PWD/deployment/public-ip/screen-public-app.service"
bash deployment/public-ip/enable.sh
systemctl --user is-active screen-public-{media,app,https}.service
```

Ожидаются три строки `active`. Проверьте HTTPS и админку с внешней сети, как в начале раздела. При перезапуске API текущие сеансы и входы администраторов сбрасываются. Для временной остановки после завершения сеансов выполните `systemctl --user stop screen-public-{https,app,media}.service`. Это оставляет настройки автозапуска и сокета проверки сертификата.

<a id="android-build"></a>
## 4. Сборка Android

Нужны JDK 17 или совместимый JBR, Android SDK Platform 36, Platform-Tools и **Gradle 8.9**. Поддерживаются телефоны с Android 8.0 (API 26) и новее. Для воспроизведения проверенной сборки используйте установленный Gradle 8.9. Wrapper в репозитории указывает на другую версию.

Откройте PowerShell в корне репозитория. Если JDK и SDK установлены в другие каталоги, исправьте пути. Если `gradle.bat` отсутствует в `PATH`, укажите полный путь к нему.

```powershell
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$gradle = 'gradle.bat'
& $gradle --version
if (-not (Test-Path .\gradle.properties)) {
    Copy-Item .\gradle.properties.example .\gradle.properties
}
```

В локальном `gradle.properties` замените параметры подключения. Сохраните остальные строки из примера.

| Параметр | Значение |
| --- | --- |
| `SERVER_IP` | IPv4 сервера без схемы, порта и пути |
| `SERVER_PORT` | Внешний HTTPS-порт, в приведённой конфигурации `5173` |
| `ACCESS_CODE` | Точное значение `CLIENT_ACCESS_CODE` сервера |

**Direct** работает через обычное подключение телефона. Для него достаточно `gradle.properties`.

```powershell
& $gradle testDirectDebugUnitTest assembleDirectDebug --no-daemon --console=plain
```

**VPN** дополнительно использует встроенный Xray. Создайте `vpn.properties` из примера и укажите личный HTTPS-адрес подписки в `subscriptionUrl`. При первой сборке Gradle скачивает `libv2ray.aar` и проверяет SHA-256.

```powershell
if (-not (Test-Path .\vpn.properties)) {
    Copy-Item .\vpn.properties.example .\vpn.properties
}
# Перед сборкой заполните subscriptionUrl в vpn.properties
& $gradle testVpnDebugUnitTest assembleVpnDebug --no-daemon --console=plain
```

| Вариант | Путь от корня репозитория |
| --- | --- |
| Direct | `app\build\outputs\apk\direct\debug\app-direct-debug.apk` |
| VPN | `app\build\outputs\apk\vpn\debug\app-vpn-debug.apk` |

Команда `assembleDebug` собирает оба варианта. Проверяйте, что вывод заканчивается `BUILD SUCCESSFUL`. Код доступа и, для VPN, ссылка на подписку встраиваются в отладочный APK. Не публикуйте такие файлы.

<a id="phone"></a>
## 5. Установка и первый сеанс

1. Включите отладку по USB, подключите телефон и подтвердите доступ этого компьютера. Выполните команды ниже в том же окне PowerShell. В списке `adb devices` телефон должен иметь статус `device`. При нескольких устройствах укажите `-s <серийный номер>` перед командой ADB.
2. Выберите `direct` или `vpn`. У вариантов один идентификатор пакета. При совпадении подписи установка с `-r` заменит прежний вариант с сохранением данных.

```powershell
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"
& $adb devices
$variant = 'direct'
$apk = ".\app\build\outputs\apk\$variant\debug\app-${variant}-debug.apk"
& $adb install -r $apk
& $adb shell am start -n com.codex.screenshare/.MainActivity
```

3. На компьютере откройте `https://<IPv4>:5173/admin` и войдите с `ADMIN_PASSWORD`.
4. На телефоне нажмите **«Начать трансляцию»** для просмотра. Для управления выберите **«Разрешить управление»**. При первом запуске управления вручную включите «Удалённую помощь» в специальных возможностях, вернитесь в приложение, повторите нажатие и выберите «Разрешить на этот сеанс».
5. В варианте VPN подтвердите соединение, если Android его запросит. Подтвердите системный диалог показа экрана. Для управления нужен весь экран.
6. В админке дождитесь «В эфире». Убедитесь, что изображение меняется. Для сеанса с управлением нажмите «Управлять», подтвердите действие и дождитесь «Управление включено». Проверьте свайп в обычном приложении. Админка покажет результат или причину отказа.
7. Завершите сеанс кнопкой «Остановить» на телефоне или «Завершить» в админке. Проверьте, что карточка и системный индикатор исчезли. После блокировки, поворота экрана или разрыва связи для управления потребуется новый сеанс с согласием владельца.

## Если что-то пошло не так

| Симптом | Что проверить |
| --- | --- |
| `/api/health` возвращает 503 | Доступность LiveKit для API, внутренний адрес и совпадение ключей в конфигурациях |
| Телефон получает 401 или 403 | Код клиента, точное совпадение `APP_ORIGIN` со схемой, IP и портом, настройку `TRUST_PROXY`. После изменения параметров APK пересоберите и установите его заново |
| Сеанс создан, но видео нет | Доверие к сертификату на телефоне, WSS на том же IP и порту, проксирование `/rtc`, внешнюю доступность UDP 7892 и TCP 7891 |
| Видео есть, кнопки «Управлять» нет | На телефоне выбран именно режим управления, а оператор ещё не получил право управления в другой вкладке |
| Жест отклонён | Прочитайте сообщение админки. Защищённые системные окна, пароли и перекрытые области исключены из управления |

## Защита настроек

Личные параметры храните в игнорируемых файлах `gradle.properties`, `vpn.properties`, `server/.env` и папках `vpn-profiles/`, `server/deployment/generated/` и `server/deployment/public-ip/`. В Git оставляйте только примеры. Не включайте пароль администратора и ключи LiveKit в приложение.

Если проект не использует другие хуки, один раз выполните из корня `git config --local core.hooksPath .githooks`. Перед коммитом проверяйте `git diff --cached`, особенно новые конфигурации и журналы.
