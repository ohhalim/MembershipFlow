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
SELECT course_id, MIN(price), MIN(base_price),
       ROUND((MIN(price) - MIN(base_price)) * 100.0 / NULLIF(MIN(base_price), 0), 2)
FROM (
    SELECT cur.course_id, cur.price,
           (SELECT b.price
            FROM price_history b
            WHERE b.course_id = cur.course_id
              AND b.source_id = cur.source_id
              AND b.collected_at BETWEEN '$NOW' - INTERVAL $1 DAY - INTERVAL $2 DAY AND '$NOW' - INTERVAL $1 DAY
            ORDER BY b.collected_at DESC, b.id DESC
            LIMIT 1) AS base_price
    FROM (
        SELECT ph.course_id, ph.source_id, ph.price,
               ROW_NUMBER() OVER (PARTITION BY ph.course_id, ph.source_id ORDER BY ph.collected_at DESC, ph.id DESC) AS rn
        FROM price_history ph
        WHERE ph.course_id IN ($IDS)
          AND ph.collected_at BETWEEN '$NOW' - INTERVAL 48 HOUR AND '$NOW'
    ) cur
    JOIN crawl_source cs ON cs.id = cur.source_id AND cs.active = TRUE
    WHERE cur.rn = 1
) pairs
WHERE base_price IS NOT NULL
GROUP BY course_id ORDER BY course_id;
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
    acc=$(echo "$plan" | grep -E ' b ' | head -1 | sed -E 's/^ *-> //' | cut -c1-110)
    echo "$1 ${P}d $same total[$t] b: $acc"
  done
}
for P in 7 30; do B=$(( P > 7 ? P : 7 )); ref $P $B | q > /tmp/r.$P; var $P $B | q > /tmp/v.$P; echo "V5-scalar ${P}d $(cmp -s /tmp/r.$P /tmp/v.$P && echo SAME || echo DIFF) rows=$(wc -l < /tmp/v.$P)"; done
run V5-scalar "" ""
echo "===== V5 90d plan"
(echo "EXPLAIN ANALYZE"; var 90 90) | q | sed 's/\\n/\n/g' | cut -c1-170
rm -f /tmp/r.* /tmp/v.*
