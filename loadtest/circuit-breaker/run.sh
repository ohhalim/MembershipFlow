#!/usr/bin/env bash
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
LABEL="${1:?usage: run.sh <label>}"
OUT_DIR="$ROOT/build/loadtest/$LABEL"
mkdir -p "$OUT_DIR"
BACKEND_LOG="$ROOT/build/loadtest/backend.log"
MANAGEMENT_URL="http://localhost:${MANAGEMENT_PORT:-8082}/actuator"

python3 -I "$HERE/seed.py" --members "${MEMBERS:-150}"

RESET_TOKEN=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))[-1]["accessToken"])' \
  "$ROOT/build/loadtest/paddle-test-users.json")
curl -fsS -o /dev/null -X POST -H 'Content-Type: application/json' -H "Authorization: Bearer $RESET_TOKEN" \
  -d '{"updateState":"CLOSE"}' "$MANAGEMENT_URL/circuitbreakers/paddleTransaction" \
  && echo "circuit reset to CLOSED" || echo "circuit reset skipped"
LOG_START=$(wc -l < "$BACKEND_LOG" 2>/dev/null || echo 0)

"$HERE/sample-threads.sh" "$OUT_DIR/threads.csv" &
SAMPLER=$!
trap 'kill $SAMPLER 2>/dev/null || true' EXIT
sleep 2

cd "$ROOT/k6"
K6_CSV_TIME_FORMAT=unix_milli k6 run \
  --out "csv=$OUT_DIR/k6.csv" \
  --summary-export "$OUT_DIR/summary.json" \
  -e RUN_ID="$LABEL" \
  -e TOKENS_FILE="$ROOT/build/loadtest/paddle-test-users.json" \
  paddle-slow-upstream.js | tee "$OUT_DIR/k6-stdout.txt"

sleep 2
kill $SAMPLER 2>/dev/null || true
tail -n +"$((LOG_START + 1))" "$BACKEND_LOG" 2>/dev/null | grep "서킷" > "$OUT_DIR/circuit-events.log" || true
python3 -I "$HERE/analyze.py" "$OUT_DIR"
