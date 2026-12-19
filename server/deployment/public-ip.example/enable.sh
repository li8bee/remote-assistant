#!/usr/bin/env bash
# Run as screen on the VPS. sudo prompts locally for the privileged port and firewall.
set -euo pipefail

cd /home/screen/codex/service/deployment/public-ip
if [[ $(id -un) != screen ]]; then
    echo 'Запустите скрипт от пользователя screen.' >&2
    exit 1
fi

sudo -v
sudo install -m 0644 screen-public-challenge.socket screen-public-challenge.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now screen-public-challenge.socket
if command -v ufw >/dev/null && sudo env LC_ALL=C ufw status | grep -q '^Status: active'; then
    for port in 80/tcp 5173/tcp 7891/tcp 7892/udp; do
        sudo ufw allow in to 192.0.2.10 port "${port%/*}" proto "${port#*/}"
    done
fi
sudo loginctl enable-linger screen
systemctl --user enable --now "$PWD/screen-public-https.service"

url=https://192.0.2.10:5173
for ((i=0; i<60; i++)); do
    if curl -fsS --noproxy '*' --max-time 3 "$url/api/health" 2>/dev/null | grep -q '"ok":true'; then
        printf 'HTTPS проверен. Клиент: %s/  Администратор: %s/admin\n' "$url" "$url"
        exit 0
    fi
    sleep 2
done
echo 'Сертификат или HTTPS пока недоступен. Проверьте входящие порты у провайдера и журнал службы:' >&2
journalctl --user -u screen-public-https.service -n 12 --no-pager
exit 1
