#!/bin/sh
# SPDX-License-Identifier: MIT
# deploy/backup/backup.sh
# 每日 PostgreSQL 逻辑备份（依据架构设计 §9.3.1）。
# 由 entrypoint.sh 写入的 crond 任务在每日 01:30 调用。
#
# 依赖环境变量：PGHOST / PGDATABASE / PGUSER / PGPASSWORD、
#               BACKUP_DIR、BACKUP_KEEP_DAYS（由 docker-compose.yml 注入）。
#
# U-06（未验证）：postgres:16-alpine 是否包含 crond，以及其 busybox find
# 对 -mtime "+N"、-maxdepth、-delete 的行为。落地时执行：
#   docker run --rm postgres:16-alpine which crond
#   docker run --rm postgres:16-alpine find --help
# 若 crond 缺失，改用 busybox 镜像或宿主 cron（架构 §9.3.1 备选方案）。

set -eu

: "${BACKUP_DIR:?BACKUP_DIR is required}"
: "${BACKUP_KEEP_DAYS:?BACKUP_KEEP_DAYS is required}"

STAMP=$(date +%Y%m%d-%H%M%S)
FILE="${BACKUP_DIR}/steadtrack-${STAMP}.dump"

echo "[backup] start ${FILE}"
pg_dump -Fc --no-owner --no-privileges -f "${FILE}.tmp"
mv "${FILE}.tmp" "${FILE}"

# 校验可读性（不恢复，只列目录）
pg_restore -l "${FILE}" > /dev/null
echo "[backup] ok $(du -h "${FILE}" | cut -f1)"

# 保留策略：只清理 BACKUP_DIR 顶层的日备份。
# 架构 §9.3.1 的原始 find 未限制深度，会递归删除 weeklies/ 下的周备份，
# 与 §9.3.2「周备份保留 8 周」冲突，故这里补 -maxdepth 1。
find "${BACKUP_DIR}" -maxdepth 1 -name 'steadtrack-*.dump' -type f \
  -mtime "+${BACKUP_KEEP_DAYS}" -print -delete

# 每周日额外保留一份「周备份」到 weeklies/（防日备份被连续覆盖）
if [ "$(date +%u)" = "7" ]; then
  mkdir -p "${BACKUP_DIR}/weeklies"
  cp "${FILE}" "${BACKUP_DIR}/weeklies/"
  find "${BACKUP_DIR}/weeklies" -maxdepth 1 -name 'steadtrack-*.dump' -mtime +56 -delete
fi

# 成功标记：供外部监控检查 mtime < 26h（架构 §9.3.4，M2 接入）
touch "${BACKUP_DIR}/.last_success"
echo "[backup] done"