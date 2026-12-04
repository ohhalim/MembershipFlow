#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
base_url=http://127.0.0.1:18081
mysql_exec() { docker compose exec -T mysql mysql -uroot -ploadtest-root -N -B "$@" 2>/dev/null; }
docker compose restart backend >/dev/null 2>&1
for _ in $(seq 1 60); do [ "$(curl -s -o /dev/null -w '%{http_code}' $base_url/actuator/health)" = 200 ] && break; sleep 2; done
curl -s -o /dev/null "$base_url/api/v1/courses/29"
for endpoint in "summary|/api/v1/courses/summary" "ranking_1d|/api/v1/courses/ranking?period=1d&sort=GAIN&page=0&size=20" "ranking_7d|/api/v1/courses/ranking?period=7d&sort=GAIN&page=0&size=20" "ranking_30d|/api/v1/courses/ranking?period=30d&sort=GAIN&page=0&size=20" "ranking_90d|/api/v1/courses/ranking?period=90d&sort=GAIN&page=0&size=20" "list|/api/v1/courses?courseType=GOLF&sort=latest&page=0&size=20"; do
  name="${endpoint%%|*}"; path="${endpoint#*|}"
  mysql_exec -e "TRUNCATE performance_schema.events_statements_history_long"
  elapsed="$(curl -s -o /dev/null -w '%{time_total}' "${base_url}${path}")"
  db="$(mysql_exec -e "SELECT ROUND(SUM(TIMER_WAIT)/1e9,1), COUNT(*) FROM performance_schema.events_statements_history_long WHERE CURRENT_SCHEMA='membershipflow' AND SQL_TEXT NOT LIKE 'SET %' AND SQL_TEXT NOT LIKE 'SELECT @@%' AND SQL_TEXT NOT LIKE 'TRUNCATE%' AND SQL_TEXT <> 'COMMIT'")"
  printf "%-12s http=%ss db_ms=%s statements=%s\n" "$name" "$elapsed" "$(echo "$db" | cut -f1)" "$(echo "$db" | cut -f2)"
done
