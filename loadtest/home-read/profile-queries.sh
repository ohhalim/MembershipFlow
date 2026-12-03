#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
base_url=http://127.0.0.1:18081
mysql_exec() {
  docker compose exec -T mysql mysql -uroot -ploadtest-root -N -B "$@" 2>/dev/null
}
for endpoint in \
  "list|/api/v1/courses?courseType=GOLF&sort=latest&page=0&size=20" \
  "summary|/api/v1/courses/summary" \
  "ranking_gain|/api/v1/courses/ranking?period=7d&sort=GAIN&page=0&size=20" \
  "source_comparison|/api/v1/courses/source-comparison?limit=5" \
  "detail|/api/v1/courses/29"; do
  name="${endpoint%%|*}"
  path="${endpoint#*|}"
  for _ in 1 2 3; do curl -s -o /dev/null "${base_url}${path}"; done
  mysql_exec -e "TRUNCATE performance_schema.events_statements_history_long"
  elapsed="$(curl -s -o /dev/null -w '%{time_total}' "${base_url}${path}")"
  echo "### ${name} http=${elapsed}s"
  mysql_exec -e "SELECT ROUND(TIMER_WAIT/1e9,1), ROWS_EXAMINED, ROWS_SENT, LEFT(REGEXP_REPLACE(SQL_TEXT,'\\\\s+',' '),90) FROM performance_schema.events_statements_history_long WHERE CURRENT_SCHEMA='membershipflow' AND SQL_TEXT NOT LIKE 'SET %' AND SQL_TEXT NOT LIKE 'SELECT @@%' AND SQL_TEXT NOT LIKE 'TRUNCATE%' AND SQL_TEXT <> 'COMMIT' ORDER BY EVENT_ID" \
    | awk -F'\t' '{ total += $1; printf "  %8sms examined=%-7s sent=%-5s %s\n", $1, $2, $3, $4 } END { printf "  DB total %.1fms\n", total }'
done
