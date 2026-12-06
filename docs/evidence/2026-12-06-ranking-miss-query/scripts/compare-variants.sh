set -u
q() { docker exec -i membershipflow-mysql-1 sh -c 'mysql -N -B -uroot -p"$MYSQL_ROOT_PASSWORD" membershipflow 2>/dev/null'; }
IDS=$(echo "SET SESSION group_concat_max_len=100000; SELECT GROUP_CONCAT(id ORDER BY id) FROM membership_course WHERE active=1;" | q)
NOW=$(echo "SELECT DATE_FORMAT(UTC_TIMESTAMP() + INTERVAL 9 HOUR, '%Y-%m-%d %H:%i:%s');" | q)
CUR_WIN="SELECT ph.course_id, ph.source_id, ph.price,
           ROW_NUMBER() OVER (PARTITION BY ph.course_id, ph.source_id ORDER BY ph.collected_at DESC, ph.id DESC) AS rn
    FROM price_history ph
    WHERE ph.course_id IN ($IDS)
      AND ph.collected_at BETWEEN '$NOW' - INTERVAL 48 HOUR AND '$NOW'"
SEL="SELECT cur.course_id, MIN(cur.price), MIN(bas.price), ROUND((MIN(cur.price) - MIN(bas.price)) * 100.0 / NULLIF(MIN(bas.price), 0), 2)"
ref() { cat <<SQL
$SEL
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
v0() { cat <<SQL
$SEL
FROM ($CUR_WIN) cur
JOIN (
    SELECT ph.course_id, ph.source_id, ph.price,
           ROW_NUMBER() OVER (PARTITION BY ph.course_id, ph.source_id ORDER BY ph.collected_at DESC, ph.id DESC) AS rn
    FROM price_history ph
    WHERE ph.course_id IN ($IDS)
      AND ph.collected_at BETWEEN '$NOW' - INTERVAL $1 DAY - INTERVAL $2 DAY AND '$NOW' - INTERVAL $1 DAY
) bas ON bas.course_id = cur.course_id AND bas.source_id = cur.source_id
JOIN crawl_source cs ON cs.id = cur.source_id AND cs.active = TRUE
WHERE cur.rn = 1 AND bas.rn = 1
GROUP BY cur.course_id ORDER BY cur.course_id;
SQL
}
v1() { cat <<SQL
$SEL
FROM ($CUR_WIN) cur
JOIN crawl_source cs ON cs.id = cur.source_id AND cs.active = TRUE
JOIN LATERAL (
    SELECT b.price FROM price_history b
    WHERE b.course_id = cur.course_id AND b.source_id = cur.source_id
      AND b.collected_at BETWEEN '$NOW' - INTERVAL $1 DAY - INTERVAL $2 DAY AND '$NOW' - INTERVAL $1 DAY
    ORDER BY b.collected_at DESC, b.id DESC LIMIT 1
) bas ON TRUE
WHERE cur.rn = 1
GROUP BY cur.course_id ORDER BY cur.course_id;
SQL
}
v6() { cat <<SQL
$SEL
FROM ($CUR_WIN) cur
JOIN crawl_source cs ON cs.id = cur.source_id AND cs.active = TRUE
JOIN (
    SELECT p.course_id, p.source_id, p.price
    FROM (
        SELECT g.course_id, g.source_id, MAX(t.id) AS id
        FROM (
            SELECT course_id, source_id, MAX(collected_at) AS at
            FROM price_history
            WHERE course_id IN ($IDS)
              AND collected_at BETWEEN '$NOW' - INTERVAL $1 DAY - INTERVAL $2 DAY AND '$NOW' - INTERVAL $1 DAY
            GROUP BY course_id, source_id
        ) g
        JOIN price_history t ON t.course_id = g.course_id AND t.source_id = g.source_id AND t.collected_at = g.at
        GROUP BY g.course_id, g.source_id
    ) last
    JOIN price_history p ON p.id = last.id
) bas ON bas.course_id = cur.course_id AND bas.source_id = cur.source_id
WHERE cur.rn = 1
GROUP BY cur.course_id ORDER BY cur.course_id;
SQL
}
tm() { (echo "EXPLAIN ANALYZE"; "$@") | q | sed 's/\\n/\n/g' | head -1 | grep -oE 'actual time=[0-9.]+' | head -1 | cut -d= -f2; }
for P in 1 7 30 90; do
  B=$(( P > 7 ? P : 7 ))
  ref $P $B | q > /tmp/r
  line="${P}d"
  for v in ref v0 v1 v6; do
    $v $P $B | q > /tmp/x; s=$(cmp -s /tmp/r /tmp/x && echo "=" || echo "DIFF")
    ts="$(tm $v $P $B)/$(tm $v $P $B)/$(tm $v $P $B)"
    line="$line | $v$s $ts"
  done
  echo "$line"
done
echo "===== v6 90d plan (g part)"
(echo "EXPLAIN ANALYZE"; v6 90 90) | q | sed 's/\\n/\n/g' | grep -E 'group-by|Group|on g|on t |on p |Covering|range scan' | cut -c1-190
rm -f /tmp/r /tmp/x
