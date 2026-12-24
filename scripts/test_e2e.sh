#!/usr/bin/env bash
set -euo pipefail
task_root="$(cd "$(dirname "$0")/.." && pwd)"
if [ -n "${AIO_QUERY_JAVA_HOME:-}" ]; then export JAVA_HOME="$AIO_QUERY_JAVA_HOME"; export PATH="$JAVA_HOME/bin:$PATH"; fi
life_root="${AIO_LIFE_SOURCE:-$task_root/../aio-life-server}"
test_name="aio-life-query-e2e-$(date +%s)-$$"
cleanup() {
  docker rm -fv "$test_name-postgres" "$test_name-redis" "$test_name-minio" >/dev/null 2>&1 || true
}
trap cleanup EXIT
test -f "$life_root/pom.xml" || { echo '设置 AIO_LIFE_SOURCE 指向配套 aio-life-server'; exit 1; }
AIO_QUERY_TEST_GATEWAY_PORT="$(python3 - <<'PY'
import os, socket
with socket.socket() as sock:
    sock.bind(('127.0.0.1', int(os.environ.get('AIO_QUERY_TEST_GATEWAY_PORT') or '0')))
    print(sock.getsockname()[1])
PY
)"
export AIO_QUERY_TEST_GATEWAY_PORT
docker run -d --name "$test_name-postgres" -p 127.0.0.1::5432 \
  -e POSTGRES_PASSWORD=aio-life-query-fixture-root -e POSTGRES_DB=aio_life postgres:18-alpine >/dev/null
docker run -d --name "$test_name-redis" -p 127.0.0.1::6379 \
  "${AIO_QUERY_TEST_REDIS_IMAGE:-redis@sha256:520775a41a63e77e06c73e35d2fd9cc15921a609516818796b4ecbb813078bc7}" >/dev/null
docker run -d --name "$test_name-minio" -p 127.0.0.1::9000 \
  -e MINIO_ROOT_USER=query-test -e MINIO_ROOT_PASSWORD=fixture-query-minio \
  quay.io/minio/minio:RELEASE.2025-06-13T11-33-47Z server /data >/dev/null
postgres_port="$(docker port "$test_name-postgres" 5432 | awk -F: '{print $NF}')"
redis_port="$(docker port "$test_name-redis" 6379 | awk -F: '{print $NF}')"
minio_port="$(docker port "$test_name-minio" 9000 | awk -F: '{print $NF}')"
ready=false
for attempt in {1..60}; do
  if docker exec -e PGPASSWORD=aio-life-query-fixture-root "$test_name-postgres" psql -h 127.0.0.1 -U postgres -d aio_life -c 'SELECT 1' >/dev/null 2>&1 &&
    curl -fsS "http://127.0.0.1:$minio_port/minio/health/ready" >/dev/null 2>&1; then ready=true; break; fi
  sleep 1
done
test "$ready" = true || { echo '隔离 PostgreSQL 或 MinIO 未就绪'; exit 1; }
export FLYWAY_URL="jdbc:postgresql://127.0.0.1:$postgres_port/aio_life"
export FLYWAY_USER=postgres FLYWAY_PASSWORD=aio-life-query-fixture-root
(cd "$life_root" && mvn -B -ntp -f tools/flyway/pom.xml compile flyway:migrate flyway:validate)
sed 's/REPLACE_WITH_RANDOM_PASSWORD/fixture-query-read-password/g' "$task_root/deploy/readonly-account.sql.example" |
  docker exec -i "$test_name-postgres" psql -v ON_ERROR_STOP=1 -U postgres -d aio_life
for rejected in 'UPDATE time_record SET duration_minutes=duration_minutes WHERE 1=0' 'SELECT password FROM sys_user LIMIT 0' 'UPDATE event_record SET ticket_price=ticket_price WHERE 1=0'; do
  if docker exec "$test_name-postgres" psql -U aio_query_read -d aio_life -c "$rejected" >/dev/null 2>&1; then
    echo '只读列权限验证失败'; exit 1
  fi
done
(cd "$task_root" && AIO_QUERY_TEST_REDIS_PORT="$redis_port" mvn -B -ntp package)
export AIO_QUERY_E2E=1
export AIO_QUERY_TEST_DATABASE_URL="postgresql://aio_query_read:fixture-query-read-password@127.0.0.1:$postgres_port/aio_life"
export AIO_QUERY_TEST_GATEWAY_JAR="$task_root/target/aio-life-query-0.1.0-SNAPSHOT.jar"
export AIO_LIFE_DB_URL="127.0.0.1:$postgres_port" AIO_LIFE_DB_USERNAME=postgres AIO_LIFE_DB_PASSWORD=aio-life-query-fixture-root
export AIO_LIFE_REDIS_HOST=127.0.0.1 AIO_LIFE_REDIS_PORT="$redis_port" AIO_LIFE_REDIS_PASSWORD=
export AIO_LIFE_NEO4J_ENABLED=false AIO_LIFE_SCHEDULING_ENABLED=false
(cd "$life_root" && mvn -B -ntp -Dtest=QueryAccessHttpIntegrationTest,QueryPostgresEndToEndTest,PersistenceArchitectureTest \
  -Daio.life.server.minio.endpoint="http://127.0.0.1:$minio_port" -Daio.life.server.minio.bucket-name=query-test \
  -Daio.life.server.minio.access-key=query-test -Daio.life.server.minio.secret-key=fixture-query-minio \
  -Dspring.datasource.url="jdbc:postgresql://127.0.0.1:$postgres_port/aio_life?stringtype=unspecified" \
  -Dspring.datasource.username=postgres -Dspring.datasource.password=aio-life-query-fixture-root -Dspring.data.redis.host=127.0.0.1 \
  -Dspring.data.redis.port="$redis_port" -Dspring.data.redis.password= test)
echo '当前数据集完整授权链测试完成；隔离容器会自动清理。'
