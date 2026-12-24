#!/usr/bin/env bash
set -euo pipefail
image="${1:?Usage: smoke_image.sh IMAGE [PLATFORM]}"
run_arguments=(docker run)
if [ -n "${2:-}" ]; then run_arguments+=(--platform "$2"); fi
name="aio-life-query-smoke-$(date +%s)-$$"
task_temporary="$(mktemp -d)"
cleanup() {
  docker rm -fv "$name" "$name-config" "$name-postgres" "$name-redis" >/dev/null 2>&1 || true
  docker network rm "$name" >/dev/null 2>&1 || true
  rm -rf "$task_temporary"
}
trap cleanup EXIT
docker network create "$name" >/dev/null
docker run -d --name "$name-postgres" --network "$name" --network-alias db \
  -e POSTGRES_PASSWORD=fixture-root -e POSTGRES_DB=aio_life postgres:18-alpine >/dev/null
docker run -d --name "$name-redis" --network "$name" --network-alias redis redis:7-alpine >/dev/null
for attempt in {1..60}; do
  if docker exec "$name-postgres" pg_isready -h 127.0.0.1 -U postgres -d aio_life >/dev/null 2>&1; then break; fi
  sleep 1
done
docker exec -i "$name-postgres" psql -v ON_ERROR_STOP=1 -U postgres -d aio_life <<'SQL'
CREATE ROLE fixture_write LOGIN PASSWORD 'fixture-write';
ALTER ROLE fixture_write SET statement_timeout = '5s';
CREATE ROLE fixture_read LOGIN PASSWORD 'fixture-read';
ALTER ROLE fixture_read SET default_transaction_read_only = on;
ALTER ROLE fixture_read SET statement_timeout = '5s';
SQL
# 配置缺失或连接到默认可写的账号必须在提供查询前失败。
for url in '' 'postgresql://fixture_write:fixture-write@db:5432/aio_life'; do
  "${run_arguments[@]}" -d --name "$name-config" --network "$name" \
    -e AIO_QUERY_REDIS_HOST=redis \
    -e AIO_QUERY_DATABASE_URL="$url" \
    -e AIO_QUERY_SERVICE_KEY=fixture-service-key-at-least-32-characters \
    "$image" >/dev/null
  for attempt in {1..45}; do
    if [ "$(docker inspect --format '{{.State.Running}}' "$name-config")" = false ]; then break; fi
    sleep 1
  done
  test "$(docker inspect --format '{{.State.ExitCode}}' "$name-config")" -ne 0 || {
    echo 'Image accepted an invalid database configuration'; exit 1;
  }
  docker logs "$name-config" > "$task_temporary/config.log" 2>&1
  grep -Eq 'AIO_QUERY_DATABASE_URL|statement_timeout' "$task_temporary/config.log"
  if grep -Fq 'fixture-write' "$task_temporary/config.log"; then echo 'Database credentials in logs'; exit 1; fi
  docker rm -v "$name-config" >/dev/null
done
"${run_arguments[@]}" -d --network "$name" --name "$name" -p 127.0.0.1::45680 \
  -e AIO_QUERY_REDIS_HOST=redis \
  -e AIO_QUERY_ACCESS_URL=http://127.0.0.1:9/unavailable \
  -e AIO_QUERY_DATABASE_URL=postgresql://fixture_read:fixture-read@db:5432/aio_life \
  -e AIO_QUERY_SERVICE_KEY=fixture-service-key-at-least-32-characters \
  "$image" > /dev/null
port="$(docker port "$name" 45680 | awk -F: '{print $NF}')"
ready=false
for attempt in {1..60}; do
  status="$(curl --silent --output "$task_temporary/response.json" --write-out '%{http_code}' "http://127.0.0.1:$port/api/v1/datasets" || true)"
  if [ "$status" = 401 ]; then ready=true; break; fi
  if [ "$(docker inspect --format '{{.State.Running}}' "$name")" != true ]; then break; fi
  sleep 1
done
test "$ready" = true || { docker logs "$name"; echo 'Image startup or REST authentication check failed'; exit 1; }
python3 - "$task_temporary/response.json" <<'PY'
import json, sys
assert json.load(open(sys.argv[1]))['rscode'] == 'AUTH_REQUIRED'
PY
test "$(curl --silent --output "$task_temporary/response.json" --write-out '%{http_code}' \
  -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  --data '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}' "http://127.0.0.1:$port/mcp")" = 401
python3 - "$task_temporary/response.json" <<'PY'
import json, sys
assert json.load(open(sys.argv[1]))['rscode'] == 'AUTH_REQUIRED'
PY
test "$(curl --silent --output "$task_temporary/response.json" --write-out '%{http_code}' \
  -H 'Authorization: Bearer fixture-invalid-credential' "http://127.0.0.1:$port/api/v1/datasets")" = 503
python3 - "$task_temporary/response.json" <<'PY'
import json, sys
assert json.load(open(sys.argv[1]))['rscode'] == 'UPSTREAM_UNAVAILABLE'
PY
docker exec "$name" wget -q -T 3 -t 1 -O /dev/null http://127.0.0.1:45681/actuator/health
test "$(docker exec "$name" id -u)" = 10001
docker exec "$name" sh -c 'test -w /app/audit && test "$(date +%Z)" = CST && test "$(cat /proc/1/comm)" = java'
echo 'Runtime image verified: invalid database configuration rejected, REST/MCP require authentication, dependency failure denied, audit writable, non-root Java PID 1, Asia/Shanghai timezone.'
