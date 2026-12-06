set -u
W=$(mktemp -d)
snap() {
  docker exec -i membershipflow-mysql-1 sh -c 'mysql -N -B -uroot -p"$MYSQL_ROOT_PASSWORD" 2>/dev/null' <<'SQL'
SELECT DIGEST, COUNT_STAR, SUM_TIMER_WAIT, SUM_ROWS_EXAMINED, SUM_ROWS_SENT, REPLACE(LEFT(DIGEST_TEXT,70),'\t',' ')
FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME='membershipflow';
SQL
}
metric() {
  docker exec membershipflow-backend-1 sh -c 'wget -qO- http://localhost:8081/actuator/prometheus 2>/dev/null || curl -s http://localhost:8081/actuator/prometheus' \
    | grep -E '^http_server_requests_seconds_(count|sum)\{' | grep 'uri="/api/v1/courses/ranking"' | grep 'status="200"' | awk '{print $2}' | paste -sd' ' -
}
call() {
  curl -sk -o /dev/null -w '%{http_code} %{time_total}' -H 'Host: membershipflow.site' "https://127.0.0.1/api/v1/courses/ranking?period=$1&sort=GAIN"
}
for p in 1d 7d 30d 90d 90d; do
  snap > $W/b; m0=$(metric)
  r=$(call $p)
  m1=$(metric); snap > $W/a
  set -- $m0 $m1
  srv=$(awk -v c0="$1" -v s0="$2" -v c1="$3" -v s1="$4" 'BEGIN{ if (c1>c0) printf "%.0f", (s1-s0)*1000; else print "?" }')
  echo "== period=$p curl(http,total s)=$r  server_ms=$srv"
  awk -F'\t' 'NR==FNR{c[$1]=$2;t[$1]=$3;e[$1]=$4;s[$1]=$5;next}
    { dc=$2-c[$1]; if (dc>0) printf "   sql x%d  db_ms=%.1f  rows_exam=%d rows_sent=%d  %s\n", dc, ($3-t[$1])/1e9, $4-e[$1], $5-s[$1], $6 }' $W/b $W/a
done
rm -rf "$W"
