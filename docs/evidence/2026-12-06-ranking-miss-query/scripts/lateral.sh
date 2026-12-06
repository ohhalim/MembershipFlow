set -u
q() { docker exec -i membershipflow-mysql-1 sh -c 'mysql -N -B -uroot -p"$MYSQL_ROOT_PASSWORD" membershipflow 2>/dev/null'; }
echo "SELECT VERSION();" | q
IDS=$(echo "SET SESSION group_concat_max_len=100000; SELECT GROUP_CONCAT(id ORDER BY id) FROM membership_course WHERE active=1;" | q)
NOW=$(echo "SELECT DATE_FORMAT(UTC_TIMESTAMP() + INTERVAL 9 HOUR, '%Y-%m-%d %H:%i:%s');" | q)
old() { cat <<SQL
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
new() { cat <<SQL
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
    FROM price_history b
    WHERE b.course_id = cur.course_id
      AND b.source_id = cur.source_id
      AND b.collected_at BETWEEN '$NOW' - INTERVAL $1 DAY - INTERVAL $2 DAY AND '$NOW' - INTERVAL $1 DAY
    ORDER BY b.collected_at DESC, b.id DESC
    LIMIT 1
) bas ON TRUE
WHERE cur.rn = 1
GROUP BY cur.course_id ORDER BY cur.course_id;
SQL
}
for P in 1 7 30 90; do
  B=$(( P > 7 ? P : 7 ))
  old $P $B | q > /tmp/old.$P; new $P $B | q > /tmp/new.$P
  same=$(cmp -s /tmp/old.$P /tmp/new.$P && echo SAME || echo DIFF)
  to=$( (echo "EXPLAIN ANALYZE"; old $P $B) | q | sed 's/\\n/\n/g' | head -1 | grep -oE 'actual time=[0-9.]+\.\.[0-9.]+' )
  tn=$( (echo "EXPLAIN ANALYZE"; new $P $B) | q | sed 's/\\n/\n/g' | head -1 | grep -oE 'actual time=[0-9.]+\.\.[0-9.]+' )
  echo "${P}d rows old=$(wc -l < /tmp/old.$P) new=$(wc -l < /tmp/new.$P) $same | old $to | new $tn"
done
echo "===== new 90d plan"
B=90; (echo "EXPLAIN ANALYZE"; new 90 90) | q | sed 's/\\n/\n/g' | cut -c1-200
rm -f /tmp/old.* /tmp/new.*
