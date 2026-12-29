#!/bin/sh
# SPDX-License-Identifier: MIT
# deploy/backup/entrypoint.sh —— 极简 cron：每日 01:30 执行备份（架构 §9.3.1）
# 由 docker-compose.yml 的 backup 服务以 /bin/sh 调用。
#
# U-06（未验证）：postgres:16-alpine 是否包含 crond 与 /etc/crontabs。
# 启动后用 `docker compose logs backup` 确认；若报 crond: not found，
# 改用 busybox 镜像或宿主 cron（架构 §9.3.1 备选方案）。

set -eu

echo "[backup] installing crontab: daily 01:30"
echo "30 1 * * * /bin/sh /usr/local/bin/backup.sh >> /proc/1/fd/1 2>&1" > /etc/crontabs/root

exec crond -f -l 2