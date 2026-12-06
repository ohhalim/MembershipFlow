set -u
q() { docker exec -i membershipflow-mysql-1 sh -c 'mysql -N -B -uroot -p"$MYSQL_ROOT_PASSWORD" membershipflow 2>/dev/null'; }
IDS=$(echo "SET SESSION group_concat_max_len=100000; SELECT GROUP_CONCAT(id ORDER BY id) FROM membership_course WHERE active=1;" | q)
NOW=$(echo "SELECT DATE_FORMAT(UTC_TIMESTAMP() + INTERVAL 9 HOUR, '%Y-%m-%d %H:%i:%s');" | q)
echo "active ids: $(echo $IDS | tr ',' '\n' | wc -l), now(KST)=$NOW"
for P in 1 90; do
  B=$(( P > 7 ? P : 7 ))
  echo "===== period ${P}d (baseFrom = baseTime - ${B}d)"
  cat <<SQL | q | sed 's/\\n/\n/g'
EXPLAIN ANALYZE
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
      AND ph.collected_at BETWEEN '$NOW' - INTERVAL $P DAY - INTERVAL $B DAY AND '$NOW' - INTERVAL $P DAY
) bas ON bas.course_id = cur.course_id AND bas.source_id = cur.source_id
WHERE cur.rn = 1 AND bas.rn = 1
GROUP BY cur.course_id;
SQL
done
echo "===== price_history size"
echo "SELECT COUNT(*), MIN(collected_at), MAX(collected_at) FROM price_history;" | q
