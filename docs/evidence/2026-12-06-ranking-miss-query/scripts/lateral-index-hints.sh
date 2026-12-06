set -u
q() { docker exec -i membershipflow-mysql-1 sh -c 'mysql -N -B -uroot -p"$MYSQL_ROOT_PASSWORD" membershipflow 2>/dev/null'; }
IDS=$(echo "SET SESSION group_concat_max_len=100000; SELECT GROUP_CONCAT(id ORDER BY id) FROM membership_course WHERE active=1;" | q)
NOW=$(echo "SELECT DATE_FORMAT(UTC_TIMESTAMP() + INTERVAL 9 HOUR, '%Y-%m-%d %H:%i:%s');" | q)
ref() { cat <<SQL
SELECT cur.course_id, MIN(cur.price), MIN(bas.price),
       ROUND((MIN(cur.price) - MIN(bas.price)) * 100.0 / NULLIF(MIN(bas.price), 0), 2)
FROM (
    SELECT ph.course_id, ph.source_id, ph.price,
           ROW_NUMBER() OVER (PARTITION BY ph.course_id, ph.source_id ORDER BY ph.collected_at DESC, ph.id DESC) AS rn
    FROM price_history ph JOIN crawl_source cs ON cs.id = ph.source_id
    WHERE ph.course_id IN ($IDS) AND cs.active = TRUE
      AND ph.collected_at BETWEEN '$NOW' - INTERVAL 48 HOUR AND '$NOW'
) cur
JOIN (
    SELECT ph.course_id, ph.source_id, ph.price,
           ROW_NUMBER() OVER (PARTITION BY ph.course_id, ph.source_id ORDER BY ph.collected_at DESC, ph.id DESC) AS rn
    FROM price_history ph JOIN crawl_source cs ON cs.id = ph.source_id
    WHERE ph.course_id IN ($IDS) AND cs.active = TRUE
      AND ph.collected_at BETWEEN '$NOW' - INTERVAL $1 DAY - INTERVAL $2 DAY AND '$NOW' - INTERVAL $1 DAY
) bas ON bas.course_id = cur.course_id AND bas.source_id = cur.source_id
WHERE cur.rn = 1 AND bas.rn = 1
GROUP BY cur.course_id ORDER BY cur.course_id;
SQL
}
var() {
cat <<SQL
SELECT cur.course_id, MIN(cur.price), MIN(bas.price),
       ROUND((MIN(cur.price) - MIN(bas.price)) * 100.0 / NULLIF(MIN(bas.price), 0), 2)
FROM (
    SELECT ph.course_id, ph.source_id, ph.price,
           ROW_NUMBER() OVER (PARTITION BY ph.course_id, ph.source_id ORDER BY ph.collected_at DESC, ph.id DESC) AS rn
    FROM price_history ph
    WHERE ph.course_id IN ($IDS)
      AND ph.collected_at BETWEEN '$NOW' - INTERVAL 48 HOUR AND '$NOW'
) cur
JOIN crawl_source cs ON cs.id = cur.source_id AND cs.active = TRUE
JOIN LATERAL (
    SELECT b.price
    FROM price_history b $3
    WHERE b.course_id = cur.course_id
      AND b.source_id = cur.source_id
      AND b.collected_at BETWEEN '$NOW' - INTERVAL $1 DAY - INTERVAL $2 DAY AND '$NOW' - INTERVAL $1 DAY
    ORDER BY $4
    LIMIT 1
) bas ON TRUE
WHERE cur.rn = 1
GROUP BY cur.course_id ORDER BY cur.course_id;
SQL
}
run() {
  for P in 1 90; do
    B=$(( P > 7 ? P : 7 ))
    ref $P $B | q > /tmp/r.$P
    var $P $B "$2" "$3" | q > /tmp/v.$P
    same=$(cmp -s /tmp/r.$P /tmp/v.$P && echo SAME || echo DIFF)
    plan=$( (echo "EXPLAIN ANALYZE"; var $P $B "$2" "$3") | q | sed 's/\\n/\n/g')
    t=$(echo "$plan" | head -1 | grep -oE 'actual time=[0-9.]+\.\.[0-9.]+')
    acc=$(echo "$plan" | grep -E 'on b ' | head -1 | sed -E 's/^ *-> //' | cut -c1-110)
    echo "$1 ${P}d $same total[$t] b: $acc"
  done
}
run V1-base "" "b.collected_at DESC, b.id DESC"
run V2-force "FORCE INDEX (idx_price_history_course_source_time_id)" "b.collected_at DESC, b.id DESC"
run V3-fullkey "" "b.course_id DESC, b.source_id DESC, b.collected_at DESC, b.id DESC"
run V4-force-fullkey "FORCE INDEX (idx_price_history_course_source_time_id)" "b.course_id DESC, b.source_id DESC, b.collected_at DESC, b.id DESC"
rm -f /tmp/r.* /tmp/v.*
