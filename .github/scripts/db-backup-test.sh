#!/usr/bin/env bash
set -euo pipefail

script_directory="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
fixture_directory="$(mktemp -d)"
trap 'rm -rf "${fixture_directory}"' EXIT

cat > "${fixture_directory}/docker" <<'FAKE_DOCKER'
#!/usr/bin/env bash
set -euo pipefail

case "${FAKE_DUMP:-complete}" in
  complete)
    printf '%s\n' "-- MySQL dump" "INSERT INTO t VALUES (1);" "-- Dump completed on 2026-12-03  4:00:00"
    ;;
  truncated)
    printf '%s\n' "-- MySQL dump" "INSERT INTO t VALUES (1);"
    ;;
  failed)
    printf '%s\n' "mysqldump: Got error: 1045: Access denied" >&2
    exit 2
    ;;
esac
FAKE_DOCKER

cat > "${fixture_directory}/aws" <<'FAKE_AWS'
#!/usr/bin/env bash
set -euo pipefail

printf '%s\n' "$*" >> "${FAKE_AWS_CALLS}"
body=""
while [[ $# -gt 0 ]]; do
  if [[ "$1" == "--body" ]]; then
    body="$2"
  fi
  shift
done
if [[ "${FAKE_ETAG:-match}" == "mismatch" ]]; then
  printf '"%s"\n' "00000000000000000000000000000000"
else
  printf '"%s"\n' "$(md5sum "${body}" | cut -d' ' -f1)"
fi
FAKE_AWS
chmod +x "${fixture_directory}/docker" "${fixture_directory}/aws"

aws_calls="${fixture_directory}/aws-calls"

run_backup() {
  local backup_directory="$1"
  shift
  env PATH="${fixture_directory}:${PATH}" \
    BACKUP_DIR="${backup_directory}" \
    BACKUP_S3_BUCKET=test-bucket \
    FAKE_AWS_CALLS="${aws_calls}" \
    "$@" bash "${script_directory}/db-backup.sh" 2>&1
}

new_backup_directory() {
  : > "${aws_calls}"
  mktemp -d "${fixture_directory}/backups.XXXXXX"
}

count_files() {
  find "$1" -name "$2" | wc -l | tr -d ' '
}

backup_directory="$(new_backup_directory)"
touch -d "20 days ago" "${backup_directory}/membershipflow_20261101_000000.sql.gz"
touch "${backup_directory}/membershipflow_20261202_000000.sql.gz"
output="$(run_backup "${backup_directory}")"
[[ "${output}" == *"Backup completed: membershipflow_"* ]]
[[ "${output}" != *"test-bucket"* ]]
[[ "$(count_files "${backup_directory}" 'membershipflow_*.sql.gz')" == "2" ]]
[[ ! -e "${backup_directory}/membershipflow_20261101_000000.sql.gz" ]]
[[ "$(count_files "${backup_directory}" '*.partial')" == "0" ]]
[[ "$(wc -l < "${aws_calls}" | tr -d ' ')" == "1" ]]
grep -q -- "--bucket test-bucket --key mysql/membershipflow_" "${aws_calls}"
latest_backup="$(find "${backup_directory}" -name 'membershipflow_*.sql.gz' ! -name 'membershipflow_20261202_000000.sql.gz')"
[[ "$(gzip -dc "${latest_backup}" | tail -n 1)" == "-- Dump completed on"* ]]

backup_directory="$(new_backup_directory)"
if output="$(run_backup "${backup_directory}" FAKE_DUMP=failed)"; then
  echo "expected mysqldump failure" >&2
  exit 1
fi
[[ "${output}" == *"Access denied"* ]]
[[ "${output}" != *"dump is incomplete"* ]]
[[ "$(count_files "${backup_directory}" 'membershipflow_*')" == "0" ]]
[[ ! -s "${aws_calls}" ]]

backup_directory="$(new_backup_directory)"
if output="$(run_backup "${backup_directory}" FAKE_DUMP=truncated)"; then
  echo "expected incomplete dump failure" >&2
  exit 1
fi
[[ "${output}" == *"dump is incomplete"* ]]
[[ "$(count_files "${backup_directory}" 'membershipflow_*')" == "0" ]]
[[ ! -s "${aws_calls}" ]]

backup_directory="$(new_backup_directory)"
if output="$(run_backup "${backup_directory}" FAKE_ETAG=mismatch)"; then
  echo "expected checksum mismatch failure" >&2
  exit 1
fi
[[ "${output}" == *"uploaded checksum mismatch"* ]]

backup_directory="$(new_backup_directory)"
if output="$(env -u BACKUP_S3_BUCKET PATH="${fixture_directory}:${PATH}" \
  BACKUP_DIR="${backup_directory}" FAKE_AWS_CALLS="${aws_calls}" \
  bash "${script_directory}/db-backup.sh" 2>&1)"; then
  echo "expected missing bucket failure" >&2
  exit 1
fi
[[ "${output}" == *"BACKUP_S3_BUCKET is required"* ]]
[[ "$(count_files "${backup_directory}" 'membershipflow_*')" == "0" ]]

echo "DB backup script tests passed"
