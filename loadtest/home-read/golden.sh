#!/bin/bash
set -euo pipefail
OUT=$1; mkdir -p "$OUT"; B=http://127.0.0.1:18081/api/v1/courses
curl -s "$B/summary" | python3 -m json.tool --sort-keys > "$OUT/summary.json"
curl -s "$B/source-comparison?limit=5" | python3 -m json.tool --sort-keys > "$OUT/source-comparison-5.json"
curl -s "$B/source-comparison?limit=50" | python3 -m json.tool --sort-keys > "$OUT/source-comparison-50.json"
curl -s "$B?courseType=GOLF&sort=latest&page=0&size=20" | python3 -m json.tool --sort-keys > "$OUT/list.json"
for v in "courseType=GOLF&sort=latest&page=1&size=20" "courseType=GOLF&sort=latest&page=2&size=20" "courseType=GOLF&sort=price_asc&page=0&size=20" "courseType=GOLF&sort=price_desc&page=0&size=20" "courseType=GOLF&membershipType=WEEKDAY&sort=latest&page=0&size=20" "courseType=GOLF&page=0&size=20" "courseType=GOLF&sort=latest&page=0&size=10" "courseType=GOLF&sort=latest&page=60&size=20"; do
  curl -s "$B?$v" | python3 -m json.tool --sort-keys > "$OUT/list-$(echo "$v" | tr '&=' '__').json"
done
curl -s -G "$B" --data-urlencode "q=레이크" --data-urlencode "courseType=GOLF" --data-urlencode "sort=latest" --data-urlencode "page=0" --data-urlencode "size=20" | python3 -m json.tool --sort-keys > "$OUT/list-keyword.json"
for p in 1d 7d 30d 90d; do for s in GAIN LOSS; do pg=0; while :; do f="$OUT/ranking-$p-$s-$pg.json"; curl -s "$B/ranking?period=$p&sort=$s&page=$pg&size=20" | python3 -m json.tool --sort-keys > "$f"; hn=$(python3 -c "import json;print(json.load(open('$f')).get('hasNext'))"); [ "$hn" = "True" ] || break; pg=$((pg+1)); [ $pg -gt 30 ] && break; done; done; done
curl -s "$B/ranking?period=7d&sort=GAIN&page=999&size=20" | python3 -m json.tool --sort-keys > "$OUT/ranking-7d-GAIN-999.json"
mkdir -p "$OUT/detail"
for id in $(tr ',' ' ' < "$(dirname "$0")/ids.txt"); do
  curl -s "$B/$id" | python3 -m json.tool --sort-keys > "$OUT/detail/$id.json"
done
ls "$OUT" | wc -l
