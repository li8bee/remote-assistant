#!/usr/bin/env bash
set -euo pipefail

sudo -v
for port in 5173/tcp 7891/tcp 7892/udp; do
    sudo ufw allow in to 192.0.2.10 port "${port%/*}" proto "${port#*/}"
done

sudo env LC_ALL=C ufw status numbered | grep -E 'Status:|5173/|7891/|7892/|DENY|REJECT'
curl --noproxy '*' --max-time 8 -fsS -w ' HTTP %{http_code}\n' https://192.0.2.10:5173/api/health
