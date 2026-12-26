#!/usr/bin/env bash
# 本地开发：只运行当前工作区源码生成的网关。
set -euo pipefail
cd -P "$(dirname "${BASH_SOURCE[0]}")"

# 仅接收 Query 配置，不执行 .env.local 中的命令或变量替换。已导出值优先。
if [[ -f .env.local ]]; then
  assignment='^[[:space:]]*(export[[:space:]]+)?(AIO_QUERY_[A-Z_]+)[[:space:]]*=[[:space:]]*(.*)$'
  quoted="^('.*'|\".*\")[[:space:]]*(#.*)?$"
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ "$line" =~ $assignment ]] || continue
    name="${BASH_REMATCH[2]}"
    value="${BASH_REMATCH[3]}"
    case "$name" in
      AIO_QUERY_DATABASE_URL|AIO_QUERY_MCP_ALLOWED_ORIGINS|AIO_QUERY_ACCESS_URL|\
      AIO_QUERY_REDIS_HOST|AIO_QUERY_REDIS_PORT|AIO_QUERY_REDIS_PASSWORD|\
      AIO_QUERY_PORT|AIO_QUERY_MANAGEMENT_PORT|AIO_QUERY_MANAGEMENT_ADDRESS|AIO_QUERY_AUDIT_DIRECTORY) ;;
      *) continue ;;
    esac
    [[ -z "${!name+x}" ]] || continue
    if [[ "$value" =~ $quoted ]]; then
      value="${BASH_REMATCH[1]}"
      value="${value:1:${#value}-2}"
    else
      value="${value%%[[:space:]]#*}"
      value="${value%"${value##*[![:space:]]}"}"
    fi
    export "$name=$value"
  done < .env.local
fi
if [[ -z "${AIO_QUERY_DATABASE_URL:-}" ]]; then
  printf '请在 aio-life-query/.env.local 或环境变量中设置只读 AIO_QUERY_DATABASE_URL。\n' >&2
  exit 1
fi
export AIO_QUERY_SERVICE_KEY="${AIO_QUERY_SERVICE_KEY:-${AIO_LIFE_QUERY_ACCESS_SERVICE_KEY:-}}"
if [[ "${#AIO_QUERY_SERVICE_KEY}" -lt 32 ]]; then
  printf '请设置与后端一致的 AIO_QUERY_SERVICE_KEY（至少 32 个字符），或从主仓库启动。\n' >&2
  exit 1
fi

# 兼容旧版容器示例中的宿主机地址，保留凭据、端口和 TLS 参数。
AIO_QUERY_DATABASE_URL="${AIO_QUERY_DATABASE_URL/@host.docker.internal:/@127.0.0.1:}"
AIO_QUERY_DATABASE_URL="${AIO_QUERY_DATABASE_URL/@host.docker.internal\//@127.0.0.1/}"
export AIO_QUERY_REDIS_HOST="${AIO_QUERY_REDIS_HOST:-${AIO_LIFE_REDIS_HOST:-127.0.0.1}}"
if [[ "$AIO_QUERY_REDIS_HOST" == host.docker.internal ]]; then export AIO_QUERY_REDIS_HOST=127.0.0.1; fi
export AIO_QUERY_REDIS_PORT="${AIO_QUERY_REDIS_PORT:-${AIO_LIFE_REDIS_PORT:-6379}}"
export AIO_QUERY_REDIS_PASSWORD="${AIO_QUERY_REDIS_PASSWORD-${AIO_LIFE_REDIS_PASSWORD:-}}"
export AIO_QUERY_ACCESS_URL="${AIO_QUERY_ACCESS_URL:-http://127.0.0.1:${SERVER_PORT:-45678}/api/internal/query/access/check-token}"
# SERVER_PORT 是业务后端端口，不能覆盖 Query 自己的 Spring Boot 配置。
export SERVER_PORT="${AIO_QUERY_PORT:-45680}" SERVER_ADDRESS=127.0.0.1

if [[ -n "${AIO_QUERY_JAVA_HOME:-}" ]]; then
  export JAVA_HOME="$AIO_QUERY_JAVA_HOME"
elif [[ -z "${JAVA_HOME:-}" ]] && command -v java >/dev/null; then
  # Homebrew 的 mvn 可能默认选择另一个 JDK。
  export JAVA_HOME="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.home = //p')"
fi
if [[ -z "${JAVA_HOME:-}" || ! -x "$JAVA_HOME/bin/javac" ]] || ! "$JAVA_HOME/bin/javac" -version 2>&1 | grep -Eq '^javac 21([.]|$)'; then
  printf 'Query 需要 JDK 21，请设置 AIO_QUERY_JAVA_HOME 或 JAVA_HOME。\n' >&2
  exit 1
fi
for tool in mvn curl; do
  command -v "$tool" >/dev/null || { printf 'Query 本地启动需要 %s。\n' "$tool" >&2; exit 1; }
done

mkdir -p .cache
if ! mkdir .cache/local-running; then
  printf '本地 Query 已启动，或 .cache/local-running 仍被占用。\n' >&2
  exit 1
fi
child=""
cleanup() {
  trap '' HUP INT TERM
  if [[ -n "$child" ]]; then
    kill -TERM "$child" 2>/dev/null || true
    wait "$child" 2>/dev/null || true
  fi
  rmdir .cache/local-running
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

printf '正在从当前源码编译 Query（%s）...\n' "$PWD"
mvn -B -ntp -Plocal-start -Dmaven.test.skip=true clean package &
child=$!
wait "$child"
child=""

jar="$PWD/.cache/local-build/aio-life-query.jar"
printf '正在本机运行 Query（%s）...\n' "$jar"
"$JAVA_HOME/bin/java" -jar "$jar" &
child=$!
health="http://${AIO_QUERY_MANAGEMENT_ADDRESS:-127.0.0.1}:${AIO_QUERY_MANAGEMENT_PORT:-45681}/actuator/health"
for attempt in {1..45}; do
  if ! kill -0 "$child" 2>/dev/null; then
    wait "$child"
    exit 1
  fi
  if curl -q --noproxy '*' -fs --max-time 2 "$health" | grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"'; then
    printf 'Query 已就绪，健康检查 %s\n' "$health"
    wait "$child"
    exit 0
  fi
  sleep 2
done
printf 'Query 健康检查超时，请检查 %s 和启动日志。\n' "$health" >&2
exit 1
