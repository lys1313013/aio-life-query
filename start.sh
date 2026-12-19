#!/usr/bin/env bash
# 本地开发：从源码启动网关、Hasura 和 PostgreSQL Connector。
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

AIO_QUERY_WEBHOOK_KEY="${AIO_QUERY_WEBHOOK_KEY:-$(openssl rand -hex 32)}"
AIO_QUERY_CONNECTOR_KEY="${AIO_QUERY_CONNECTOR_KEY:-$(openssl rand -hex 32)}"
export AIO_QUERY_SERVICE_KEY AIO_QUERY_WEBHOOK_KEY AIO_QUERY_CONNECTOR_KEY
export AIO_QUERY_ACCESS_URL="http://host.docker.internal:${SERVER_PORT:-45678}/api/internal/query/access/check-token"
export AIO_QUERY_HASURA_URL=http://hasura:3000/graphql
export AIO_QUERY_CONNECTOR_URL=http://postgresql-connector:8080
export AIO_QUERY_AUTH_WEBHOOK_URL=http://aio-life-query:45680/internal/hasura/auth
AIO_QUERY_CONFIG_GID="$(id -g)"
export AIO_QUERY_CONFIG_GID AIO_QUERY_METADATA_DIRECTORY="$PWD/.cache/hasura-local"

compose_pid=""
cleanup() {
  trap '' HUP INT TERM
  if [[ -n "${compose_pid}" ]]; then
    kill -TERM "${compose_pid}" 2>/dev/null || true
    wait "${compose_pid}" 2>/dev/null || true
    "${compose[@]}" down || printf '未能清理本地 Query 容器，请检查 Docker。\n' >&2
  fi
  rm -rf -- "${AIO_QUERY_METADATA_DIRECTORY}"
}

"${compose[@]}" config --quiet
mkdir -p .cache
if ! mkdir -m 750 "${AIO_QUERY_METADATA_DIRECTORY}"; then
  printf '无法创建 Query 元数据目录，请确认本地 Query 未在运行。\n' >&2
  exit 1
fi
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

python3 scripts/build_metadata.py --output "${AIO_QUERY_METADATA_DIRECTORY}"
COMPOSE_MENU=false "${compose[@]}" up --build --pull never --abort-on-container-exit &
compose_pid=$!
wait "${compose_pid}"
