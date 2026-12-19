#!/usr/bin/env bash
set -euo pipefail

sudo -v
sudo systemctl disable --now screen-public-challenge.socket
sudo systemctl stop screen-public-challenge.service

if command -v ufw >/dev/null; then
    for port in 80/tcp 5173/tcp 7891/tcp 7892/udp; do
        sudo ufw --force delete allow in to 192.0.2.10 port "${port%/*}" proto "${port#*/}"
    done
fi

ss -H -lntu | awk '$5 ~ /:(80|5173|788[012]|789[012]|15173|18080)$/ {print; found=1} END {exit found}'
echo 'Проверено: все порты сервиса свободны.'
