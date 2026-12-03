#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
out_dir="$1"
shift
mkdir -p "${out_dir}"
for spec in "$@"; do
  vus="${spec%%:*}"
  tag="${spec#*:}"
  (
    for _ in 1 2 3 4 5 6; do
      sleep 8
      docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' mf-readload-backend-1 mf-readload-mysql-1
    done
  ) > "${out_dir}/stats-${tag}.txt" &
  k6 run -q -e VUS="${vus}" -e DURATION=60s -e OUT="${out_dir}/step-${tag}" home-browse.js > "${out_dir}/step-${tag}.log" 2>&1 || true
  wait
  sleep 5
done
