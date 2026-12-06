set -u
q() { docker exec -i membershipflow-mysql-1 sh -c 'mysql -N -B -uroot -p"$MYSQL_ROOT_PASSWORD" membershipflow 2>/dev/null'; }
echo "mysql $(echo 'SELECT VERSION();' | q)"
IDS=$(echo "SET SESSION group_concat_max_len=100000; SELECT GROUP_CONCAT(id ORDER BY id) FROM membership_course WHERE active=1;" | q)
NOW=$(echo "SELECT DATE_FORMAT(UTC_TIMESTAMP() + INTERVAL 9 HOUR, '%Y-%m-%d %H:%i:%s');" | q)
echo "active courses $(echo "$IDS" | tr ',' '\n' | wc -l), now(KST) $NOW, price_history $(echo 'SELECT COUNT(*) FROM price_history;' | q) rows"
SEL="SELECT cur.course_id, MIN(cur.price), MIN(bas.price), ROUND((MIN(cur.price) - MIN(bas.price)) * 100.0 / NULLIF(MIN(bas.price), 0), 2)"
win() { cat <<SQL
    SELECT ph.course_id, ph.source_id, ph.price,
           ROW_NUMBER() OVER (PARTITION BY ph.course_id, ph.source_id ORDER BY ph.collected_at DESC, ph.id DESC) AS rn
    FROM price_history ph $1
    WHERE ph.course_id IN ($IDS) $2
      AND ph.collected_at BETWEEN $3 AND $4
SQL
}
ref() {
  local bf="'$NOW' - INTERVAL $1 DAY - INTERVAL $2 DAY" bt="'$NOW' - INTERVAL $1 DAY"
  local j="JOIN crawl_source cs ON cs.id = ph.source_id" a="AND cs.active = TRUE"
  cat <<SQL
$SEL
FROM ($(win "$j" "$a" "'$NOW' - INTERVAL 48 HOUR" "'$NOW'")) cur
JOIN ($(win "$j" "$a" "$bf" "$bt")) bas ON bas.course_id = cur.course_id AND bas.source_id = cur.source_id
WHERE cur.rn = 1 AND bas.rn = 1
GROUP BY cur.course_id ORDER BY cur.course_id;
SQL
}
v0() {
  local bf="'$NOW' - INTERVAL $1 DAY - INTERVAL $2 DAY" bt="'$NOW' - INTERVAL $1 DAY"
  cat <<SQL
$SEL
FROM ($(win "" "" "'$NOW' - INTERVAL 48 HOUR" "'$NOW'")) cur
JOIN ($(win "" "" "$bf" "$bt")) bas ON bas.course_id = cur.course_id AND bas.source_id = cur.source_id
JOIN crawl_source cs ON cs.id = cur.source_id AND cs.active = TRUE
WHERE cur.rn = 1 AND bas.rn = 1
GROUP BY cur.course_id ORDER BY cur.course_id;
SQL
}
tm() { (echo "EXPLAIN ANALYZE"; "$@") | q | sed 's/\\n/\n/g' | head -1 | grep -oE 'actual time=[0-9.]+' | head -1 | cut -d= -f2; }
T=$(mktemp -d)
echo "== 결과 비교와 실행 시간(ms, EXPLAIN ANALYZE 최상위 actual time, 3회)"
for P in 1 7 30 90; do
  B=$(( P > 7 ? P : 7 ))
  ref $P $B | q > $T/r; v0 $P $B | q > $T/v
  same=$(cmp -s $T/r $T/v && echo "같음" || echo "다름")
  echo "${P}d 행 현행=$(wc -l < $T/r | tr -d ' ') 변경=$(wc -l < $T/v | tr -d ' ') 결과=$same | 현행 $(tm ref $P $B)/$(tm ref $P $B)/$(tm ref $P $B) | 변경 $(tm v0 $P $B)/$(tm v0 $P $B)/$(tm v0 $P $B)"
done
for P in 1 90; do
  B=$(( P > 7 ? P : 7 ))
  echo "== 변경 후 실행 계획 ${P}d"
  (echo "EXPLAIN ANALYZE"; v0 $P $B) | q | sed 's/\\n/\n/g' | cut -c1-240
done
rm -rf "$T"
