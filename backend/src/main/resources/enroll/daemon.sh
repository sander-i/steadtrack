#!/usr/bin/env bash
# SPDX-License-Identifier: MIT
# SteadTrack 轻量后台心跳守护脚本（Linux / macOS / WSL）
# 用法:
#   STEADTRACK_EXECUTOR_CONFIG=~/.steadtrack-executor/config.env bash daemon.sh
#   bash daemon.sh /path/to/config.env
#   bash daemon.sh /path/to/config.env --once

set -u

CONFIG_PATH="${STEADTRACK_EXECUTOR_CONFIG:-$HOME/.steadtrack-executor/config.env}"
RUN_ONCE="false"

for arg in "$@"; do
  if [ "$arg" = "--once" ]; then
    RUN_ONCE="true"
  else
    CONFIG_PATH="$arg"
  fi
done

if [ ! -f "$CONFIG_PATH" ]; then
  echo "[steadtrack-heartbeat] 配置文件不存在: $CONFIG_PATH" >&2
  exit 1
fi

# 逐行解析 KEY=VALUE，避免 source 触发任意命令执行。
while IFS= read -r raw_line || [ -n "$raw_line" ]; do
  line="${raw_line%$'\r'}"
  case "$line" in
    ""|\#*) continue ;;
  esac
  key="${line%%=*}"
  val="${line#*=}"
  key="$(printf '%s' "$key" | tr -d '[:space:]')"
  case "$key" in
    STEADTRACK_BASE_URL) STEADTRACK_BASE_URL="$val" ;;
    STEADTRACK_EXECUTOR_NODE_NAME) STEADTRACK_EXECUTOR_NODE_NAME="$val" ;;
    STEADTRACK_EXECUTOR_TOKEN) STEADTRACK_EXECUTOR_TOKEN="$val" ;;
    HEARTBEAT_INTERVAL_SECONDS) HEARTBEAT_INTERVAL_SECONDS="$val" ;;
    STEADTRACK_CLIENT) STEADTRACK_CLIENT="$val" ;;
    TLS_VERIFY) TLS_VERIFY="$val" ;;
  esac
done < "$CONFIG_PATH"

STEADTRACK_BASE_URL="${STEADTRACK_BASE_URL:-}"
STEADTRACK_BASE_URL="${STEADTRACK_BASE_URL%/}"
STEADTRACK_EXECUTOR_TOKEN="${STEADTRACK_EXECUTOR_TOKEN:-}"
HEARTBEAT_INTERVAL_SECONDS="${HEARTBEAT_INTERVAL_SECONDS:-15}"
STEADTRACK_CLIENT="${STEADTRACK_CLIENT:-heartbeat-daemon}"
TLS_VERIFY="${TLS_VERIFY:-true}"

if [ -z "$STEADTRACK_BASE_URL" ] || [ -z "$STEADTRACK_EXECUTOR_TOKEN" ]; then
  echo "[steadtrack-heartbeat] config.env 缺少 STEADTRACK_BASE_URL 或 STEADTRACK_EXECUTOR_TOKEN" >&2
  exit 1
fi

if ! printf '%s' "$HEARTBEAT_INTERVAL_SECONDS" | grep -Eq '^[0-9]+$' || [ "$HEARTBEAT_INTERVAL_SECONDS" -lt 5 ]; then
  HEARTBEAT_INTERVAL_SECONDS=15
fi

NODE_HOST="$(hostname 2>/dev/null || uname -n 2>/dev/null || echo unknown)"
NODE_OS="$(uname -s 2>/dev/null | tr '[:upper:]' '[:lower:]' || echo unknown)"
NODE_ARCH="$(uname -m 2>/dev/null || echo unknown)"
PLATFORM="${NODE_OS}-${NODE_ARCH}"
ENDPOINT="${STEADTRACK_BASE_URL}/api/v1/ai/executor/heartbeat"

CURL_OPTS=(-fsS --max-time 15 -X POST -H "Content-Type: application/json")
if [ "$(printf '%s' "$TLS_VERIFY" | tr '[:upper:]' '[:lower:]')" = "false" ]; then
  CURL_OPTS+=(-k)
fi

APPLIED_CONFIG_VERSION=""

build_payload() {
  if [ -n "$APPLIED_CONFIG_VERSION" ]; then
    printf '{"capabilities":{"hostname":"%s","platform":"%s","client":"%s","version":"1.1.0","daemon":"heartbeat-sh","supportsHotConfig":true},"appliedConfigVersion":%s}' \
      "$NODE_HOST" "$PLATFORM" "$STEADTRACK_CLIENT" "$APPLIED_CONFIG_VERSION"
  else
    printf '{"capabilities":{"hostname":"%s","platform":"%s","client":"%s","version":"1.1.0","daemon":"heartbeat-sh","supportsHotConfig":true}}' \
      "$NODE_HOST" "$PLATFORM" "$STEADTRACK_CLIENT"
  fi
}

send_heartbeat() {
  local payload resp next_ver next_interval
  payload="$(build_payload)"
  # 优先通过进程替换将 Authorization 传给 curl -K，避免 Token 出现在 ps 参数中。
  if [ -e /dev/fd/3 ] || [ -d /dev/fd ]; then
    resp="$(curl "${CURL_OPTS[@]}" \
      -K <(printf 'header = "Authorization: Bearer %s"\n' "$STEADTRACK_EXECUTOR_TOKEN") \
      -d "$payload" \
      "$ENDPOINT")" || return 1
  else
    resp="$(curl "${CURL_OPTS[@]}" \
      -H "Authorization: Bearer ${STEADTRACK_EXECUTOR_TOKEN}" \
      -d "$payload" \
      "$ENDPOINT")" || return 1
  fi
  # 兼容后端 Jackson 将 Long 序列化为字符串（"configVersion":"5"）或数字（"configVersion":5）
  next_ver="$(printf '%s' "$resp" | sed -n 's/.*"configVersion"[[:space:]]*:[[:space:]]*"\{0,1\}\([0-9][0-9]*\)"\{0,1\}.*/\1/p' | head -n 1)"
  if [ -n "$next_ver" ] && [ "$next_ver" != "$APPLIED_CONFIG_VERSION" ]; then
    APPLIED_CONFIG_VERSION="$next_ver"
    echo "[steadtrack-heartbeat] config hot-reloaded version=${APPLIED_CONFIG_VERSION}"
  fi
  next_interval="$(printf '%s' "$resp" | sed -n 's/.*"heartbeatIntervalSeconds"[[:space:]]*:[[:space:]]*"\{0,1\}\([0-9][0-9]*\)"\{0,1\}.*/\1/p' | head -n 1)"
  if [ -n "$next_interval" ] && [ "$next_interval" -ge 5 ] 2>/dev/null; then
    HEARTBEAT_INTERVAL_SECONDS="$next_interval"
  fi
}

echo "[steadtrack-heartbeat] 已启动：endpoint=${ENDPOINT} interval=${HEARTBEAT_INTERVAL_SECONDS}s host=${NODE_HOST} platform=${PLATFORM}"

while true; do
  ts="$(date '+%Y-%m-%d %H:%M:%S')"
  if send_heartbeat; then
    echo "[${ts}] heartbeat ok"
  else
    echo "[${ts}] heartbeat failed (will retry in ${HEARTBEAT_INTERVAL_SECONDS}s)" >&2
  fi
  if [ "$RUN_ONCE" = "true" ]; then
    break
  fi
  sleep "$HEARTBEAT_INTERVAL_SECONDS"
done
