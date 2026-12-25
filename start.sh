#!/usr/bin/env bash
# 本地开发：只启动 GitHub Actions 发布的 Query 镜像。
set -euo pipefail

cd -P "$(dirname "${BASH_SOURCE[0]}")"
env_file=/dev/null
if [[ -f .env.local ]]; then
  env_file="$PWD/.env.local"
elif [[ -z "${AIO_QUERY_DATABASE_URL:-}" ]]; then
  printf '请在 aio-life-query/.env.local 或环境变量中设置只读 AIO_QUERY_DATABASE_URL。\n' >&2
  exit 1
fi

AIO_QUERY_SERVICE_KEY="${AIO_QUERY_SERVICE_KEY:-${AIO_LIFE_QUERY_ACCESS_SERVICE_KEY:-}}"
if [[ "${#AIO_QUERY_SERVICE_KEY}" -lt 32 ]]; then
  printf '请设置与后端一致的 AIO_QUERY_SERVICE_KEY（至少 32 个字符），或从主仓库启动。\n' >&2
  exit 1
fi
if ! docker compose version >/dev/null 2>&1 || ! docker info >/dev/null 2>&1; then
  printf 'Query 需要 Docker Compose 和正在运行的 Docker。\n' >&2
  exit 1
fi

# 保持原有本地 Compose 项目名，复用同一工作区的审计卷。
read -r workspace_checksum _ <<< "$(printf '%s' "${PWD%/*}" | cksum)"
compose=(docker compose --project-name "aio-life-query-local-${workspace_checksum}"
  --project-directory "$PWD" --env-file "${env_file}"
  -f deploy/compose.yml -f deploy/compose.local.yml)

redis_host="${AIO_LIFE_REDIS_HOST:-127.0.0.1}"
case "${redis_host}" in
  localhost|127.0.0.1|::1) redis_host=host.docker.internal ;;
esac
export AIO_QUERY_REDIS_HOST="${AIO_QUERY_REDIS_HOST:-${redis_host}}"
export AIO_QUERY_REDIS_PORT="${AIO_QUERY_REDIS_PORT:-${AIO_LIFE_REDIS_PORT:-6379}}"
export AIO_QUERY_REDIS_PASSWORD="${AIO_QUERY_REDIS_PASSWORD-${AIO_LIFE_REDIS_PASSWORD:-}}"

export AIO_QUERY_SERVICE_KEY
export AIO_QUERY_ACCESS_URL="http://host.docker.internal:${SERVER_PORT:-45678}/api/internal/query/access/check-token"

compose_pid=""
cleanup() {
  trap '' HUP INT TERM
  if [[ -n "${compose_pid}" ]]; then
    kill -TERM "${compose_pid}" 2>/dev/null || true
    wait "${compose_pid}" 2>/dev/null || true
    "${compose[@]}" down || printf '未能清理本地 Query 容器，请检查 Docker。\n' >&2
  fi
  rmdir .cache/local-running
}

"${compose[@]}" config --quiet
if [[ -n "$("${compose[@]}" ps --quiet aio-life-query)" ]]; then
  printf '本地 Query 已在运行，请先停止原启动进程。\n' >&2
  exit 1
fi
mkdir -p .cache
if ! mkdir .cache/local-running; then
  printf '本地 Query 已启动，或 .cache/local-running 仍被占用。\n' >&2
  exit 1
fi
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

COMPOSE_MENU=false "${compose[@]}" up --no-build --pull always --remove-orphans --abort-on-container-exit &
compose_pid=$!
wait "${compose_pid}"
