#!/usr/bin/env bash
set -euo pipefail

NAME=mf536-lock
MIGRATION="$(git rev-parse --show-toplevel)/src/main/resources/db/migration/V29__alert_mail_outbox.sql"
DUE="SELECT * FROM alert_mail_outbox WHERE next_attempt_at <= NOW(6) ORDER BY next_attempt_at, id LIMIT 1 FOR UPDATE SKIP LOCKED"

q() { docker exec -i "$NAME" mysql -h127.0.0.1 -uroot -pt -N t 2>&1 | grep -v "Using a password" || true; }

docker run -d --rm --name "$NAME" -e MYSQL_ROOT_PASSWORD=t -e MYSQL_DATABASE=t mysql:8.0.36 > /dev/null
trap 'docker rm -f "$NAME" > /dev/null' EXIT
until docker exec "$NAME" mysql -h127.0.0.1 -uroot -pt -e "SELECT 1" t > /dev/null 2>&1; do sleep 1; done

echo "CREATE TABLE alert_log (id BIGINT PRIMARY KEY); INSERT INTO alert_log VALUES (1);" | q
q < "$MIGRATION"

for iso in "REPEATABLE READ" "READ COMMITTED"; do
  echo "== 발송 작업 격리 수준 $iso, 보낼 행이 없을 때 새 발송 행 저장"
  echo "SET SESSION TRANSACTION ISOLATION LEVEL $iso; START TRANSACTION; $DUE;
    SELECT '발송 작업이 잡은 잠금', index_name, lock_mode, lock_data FROM performance_schema.data_locks
    WHERE lock_type = 'RECORD' AND object_name = 'alert_mail_outbox';
    DO SLEEP(4); COMMIT;" | q &
  sleep 1.5
  echo "SET innodb_lock_wait_timeout = 1;
    INSERT INTO alert_mail_outbox (alert_log_id, target_price, status, attempt_count, next_attempt_at, created_at)
    VALUES (1, 1, 'PENDING', 0, NOW(6), NOW(6)); SELECT '저장됨';" | q
  wait
  echo "DELETE FROM alert_mail_outbox;" | q
done
