#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
for _ in $(seq 1 60); do
  if [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18081/actuator/health)" = 200 ]; then
    break
  fi
  sleep 3
done
mysql_exec() {
  docker compose exec -T mysql mysql -uroot -ploadtest-root membershipflow -N -B "$@" 2>/dev/null
}
tables="$(mysql_exec -e "SELECT GROUP_CONCAT(table_name) FROM information_schema.tables WHERE table_schema='membershipflow'")"
mysql_exec -e "ANALYZE TABLE ${tables}" > /dev/null
mysql_exec -e "SELECT n_rows FROM mysql.innodb_table_stats WHERE database_name='membershipflow' AND table_name='price_history'"
mysql_exec -e "SELECT id FROM membership_course WHERE active = 1" | paste -sd, - > ids.txt
mysql_exec -e "UPDATE performance_schema.setup_consumers SET ENABLED='YES' WHERE NAME='events_statements_history_long'"
