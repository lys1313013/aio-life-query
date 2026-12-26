#!/usr/bin/env bash
set -euo pipefail
task_root="$(cd "$(dirname "$0")/.." && pwd)"
if [ -n "${AIO_QUERY_JAVA_HOME:-}" ]; then export JAVA_HOME="$AIO_QUERY_JAVA_HOME"; export PATH="$JAVA_HOME/bin:$PATH"; fi
life_root="${AIO_LIFE_SOURCE:-$task_root/../aio-life-server}"
test -f "$life_root/pom.xml" || { echo '设置 AIO_LIFE_SOURCE 指向配套 aio-life-server'; exit 1; }
# 只允许本地 Docker。Maven 和派生的 JVM 不继承业务环境、Spring 覆盖项和外部连接。
socket="${DOCKER_HOST:-$(docker context inspect --format '{{.Endpoints.docker.Host}}')}"
[[ "$socket" == unix:///* ]] || { echo '需要本机 Docker Unix socket'; exit 1; }
unset DOCKER_CONTEXT
export DOCKER_HOST="$socket"
run_maven() {
  env -i PATH="$PATH" HOME="$HOME" JAVA_HOME="${JAVA_HOME:-}" DOCKER_HOST="$DOCKER_HOST" \
    LANG="${LANG:-en_US.UTF-8}" SERVER_ADDRESS=127.0.0.1 "$@"
}
umask 077
work="$(mktemp -d "${TMPDIR:-/tmp}/aio-query.XXXXXXXX")"
test_name="aio-life-query-e2e-$(date +%s)-$$"
postgres_id= redis_id= minio_id=
cleanup() {
  local result=$?
  for id in "$postgres_id" "$redis_id" "$minio_id"; do
    if [ -n "$id" ]; then docker rm -fv "$id" >/dev/null || result=1; fi
  done
  rm -rf "$work"
  exit "$result"
}
trap cleanup EXIT
# 使用已跟踪文件当前内容，排除已有构建、未跟踪的本地配置以及 docker/.env。
echo "Server $(git -C "$life_root" rev-parse HEAD)"
mkdir "$work/server" "$work/query"
git -C "$life_root" ls-files -z -- pom.xml src sql tools/flyway |
  (cd "$life_root" && tar -cf - --null -T -) | tar -xf - -C "$work/server"
life_root="$work/server"
cp "$task_root/tests/QueryIsolationEndToEndTest.java" "$life_root/src/test/java/top/aiolife/sso/query/"
cp -R "$task_root"/{pom.xml,src,examples} "$work/query/"
AIO_QUERY_TEST_GATEWAY_PORT="$(python3 - <<'PY'
import os, socket
with socket.socket() as sock:
    sock.bind(('127.0.0.1', int(os.environ.get('AIO_QUERY_TEST_GATEWAY_PORT') or '0')))
    print(sock.getsockname()[1])
PY
)"
postgres_id=$(docker run -d --name "$test_name-postgres" -p 127.0.0.1::5432 \
  -e POSTGRES_PASSWORD=aio-life-query-fixture-root -e POSTGRES_DB=aio_life postgres:18-alpine)
redis_id=$(docker run -d --name "$test_name-redis" -p 127.0.0.1::6379 \
  "${AIO_QUERY_TEST_REDIS_IMAGE:-redis@sha256:520775a41a63e77e06c73e35d2fd9cc15921a609516818796b4ecbb813078bc7}")
minio_id=$(docker run -d --name "$test_name-minio" -p 127.0.0.1::9000 \
  -e MINIO_ROOT_USER=query-test -e MINIO_ROOT_PASSWORD=fixture-query-minio \
  "${AIO_QUERY_TEST_MINIO_IMAGE:-quay.io/minio/minio:RELEASE.2025-06-13T11-33-47Z}" server /data)
local_port() {
  local address
  address="$(docker port "$1" "$2")"
  [[ "$address" =~ ^127\.0\.0\.1:([0-9]+)$ ]] || exit 1
  echo "${BASH_REMATCH[1]}"
}
postgres_port="$(local_port "$postgres_id" 5432)"
redis_port="$(local_port "$redis_id" 6379)"
minio_port="$(local_port "$minio_id" 9000)"
ready=false
for attempt in {1..60}; do
  if docker exec -e PGPASSWORD=aio-life-query-fixture-root "$postgres_id" psql -h 127.0.0.1 -U postgres -d aio_life -c 'SELECT 1' >/dev/null 2>&1 &&
    [ "$(docker exec "$redis_id" redis-cli ping)" = PONG ] &&
    curl -q --noproxy '*' -fsS "http://127.0.0.1:$minio_port/minio/health/ready" >/dev/null 2>&1; then ready=true; break; fi
  sleep 1
done
test "$ready" = true || { echo '隔离 PostgreSQL、Redis 或 MinIO 未就绪'; exit 1; }
FLYWAY_URL="jdbc:postgresql://127.0.0.1:$postgres_port/aio_life"
(cd "$life_root" && run_maven FLYWAY_URL="$FLYWAY_URL" FLYWAY_USER=postgres FLYWAY_PASSWORD=aio-life-query-fixture-root \
  mvn -B -ntp -f tools/flyway/pom.xml compile flyway:info flyway:migrate flyway:validate)
sed 's/REPLACE_WITH_RANDOM_PASSWORD/fixture-query-read-password/g' "$task_root/deploy/readonly-account.sql.example" |
  docker exec -i "$postgres_id" psql -v ON_ERROR_STOP=1 -U postgres -d aio_life
docker exec -i "$postgres_id" psql -X -v ON_ERROR_STOP=1 -U postgres -d aio_life < "$task_root/tests/isolation-fixture.sql"
reader() {
  docker exec "$postgres_id" psql -XAt -v ON_ERROR_STOP=1 -v VERBOSITY=verbose -U aio_query_read -d aio_life -c "$1"
}
test "$(reader 'SHOW transaction_read_only')" = on
test "$(reader 'SHOW default_transaction_read_only')" = on
test "$(reader 'SHOW statement_timeout')" = 5s
test "$(reader 'SELECT rolsuper FROM pg_roles WHERE rolname=current_user')" = f
test "$(reader 'SELECT count(gross_amount) FROM income WHERE user_id=9007199254740992 AND is_deleted=0')" = 7
expect_sqlstate() {
  local error
  if error="$(reader "$2" 2>&1)" || [[ "$error" != *"$1:"* ]]; then
    echo "只读权限验证失败，期望 SQLSTATE $1，实际 $error"; exit 1
  fi
}
expect_sqlstate 25006 'UPDATE time_record SET duration_minutes=duration_minutes WHERE false'
expect_sqlstate 42501 'BEGIN READ WRITE; UPDATE event_record SET ticket_price=ticket_price WHERE false'
expect_sqlstate 42501 'SELECT password FROM sys_user LIMIT 0'
expect_sqlstate 42501 'SELECT id FROM income LIMIT 0'
expect_sqlstate 42501 'SELECT tax_amount FROM income LIMIT 0'
(cd "$work/query" && run_maven AIO_QUERY_TEST_REDIS_PORT="$redis_port" mvn -B -ntp -DfailIfNoTests=true package)
(cd "$life_root" && run_maven AIO_QUERY_E2E=1 \
  AIO_QUERY_TEST_GATEWAY_PORT="$AIO_QUERY_TEST_GATEWAY_PORT" \
  AIO_QUERY_TEST_DATABASE_URL="postgresql://aio_query_read:fixture-query-read-password@127.0.0.1:$postgres_port/aio_life" \
  AIO_QUERY_TEST_GATEWAY_JAR="$work/query/target/aio-life-query-0.1.0-SNAPSHOT.jar" \
  AIO_LIFE_DB_URL="127.0.0.1:$postgres_port" AIO_LIFE_DB_USERNAME=postgres AIO_LIFE_DB_PASSWORD=aio-life-query-fixture-root \
  AIO_LIFE_REDIS_HOST=127.0.0.1 AIO_LIFE_REDIS_PORT="$redis_port" AIO_LIFE_REDIS_PASSWORD= \
  AIO_LIFE_NEO4J_ENABLED=false AIO_LIFE_SCHEDULING_ENABLED=false \
  AIO_LIFE_JWT_SECRET="$(python3 -c 'import secrets; print(secrets.token_hex(32))')" \
  mvn -B -ntp -DfailIfNoTests=true \
  -Dtest=QueryAccessHttpIntegrationTest,QueryPostgresEndToEndTest,QueryIsolationEndToEndTest,PersistenceArchitectureTest \
  -Daio.life.server.minio.endpoint="http://127.0.0.1:$minio_port" -Daio.life.server.minio.bucket-name=query-test \
  -Daio.life.server.minio.access-key=query-test -Daio.life.server.minio.secret-key=fixture-query-minio \
  -Dspring.datasource.url="jdbc:postgresql://127.0.0.1:$postgres_port/aio_life?stringtype=unspecified" \
  -Dspring.datasource.username=postgres -Dspring.datasource.password=aio-life-query-fixture-root -Dspring.data.redis.host=127.0.0.1 \
  -Dspring.data.redis.port="$redis_port" -Dspring.data.redis.password= test)
# Surefire 即使条件不成立、整类跳过也可能返回成功，检查本轮新生成的报告。
python3 - "$work" <<'PYTHON'
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

required = {"ExecutionStoreIntegrationTest", "QueryAccessHttpIntegrationTest",
            "QueryPostgresEndToEndTest", "QueryIsolationEndToEndTest", "PersistenceArchitectureTest"}
for path in Path(sys.argv[1]).glob("*/target/surefire-reports/TEST-*.xml"):
    suite = ET.parse(path).getroot()
    name = suite.attrib["name"].split(".")[-1]
    if int(suite.attrib["skipped"]) or not int(suite.attrib["tests"]):
        sys.exit(f"{name} 存在跳过或未执行的测试")
    required.discard(name)
if required:
    sys.exit(f"缺少测试报告 {sorted(required)}")
PYTHON
echo '当前数据集完整授权链测试完成；隔离容器会自动清理。'
