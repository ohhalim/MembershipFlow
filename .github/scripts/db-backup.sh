#!/usr/bin/env bash
set -euo pipefail

s3_bucket="${BACKUP_S3_BUCKET:?BACKUP_S3_BUCKET is required}"
s3_prefix="${BACKUP_S3_PREFIX:-mysql}"
s3_region="${BACKUP_S3_REGION:-ap-northeast-2}"
backup_directory="${BACKUP_DIR:-${HOME}/backups}"
mysql_container="${MYSQL_CONTAINER:-membershipflow-mysql-1}"
retention_days="${BACKUP_RETENTION_DAYS:-14}"

mkdir -p "${backup_directory}"
backup_name="membershipflow_$(date -u +%Y%m%d_%H%M%S).sql.gz"
backup_file="${backup_directory}/${backup_name}"
partial_file="${backup_file}.partial"
trap 'rm -f "${partial_file}"' EXIT

docker exec "${mysql_container}" sh -c \
  'exec mysqldump --single-transaction --routines --triggers -u root -p"$MYSQL_ROOT_PASSWORD" membershipflow' \
  | gzip > "${partial_file}"

last_line="$(gzip -dc "${partial_file}" | tail -n 1 || true)"
if [[ "${last_line}" != "-- Dump completed"* ]]; then
  echo "ERROR: dump is incomplete: ${backup_name}" >&2
  exit 1
fi
mv "${partial_file}" "${backup_file}"

local_md5="$(md5sum "${backup_file}" | cut -d' ' -f1)"
uploaded_etag="$(aws s3api put-object \
  --region "${s3_region}" \
  --bucket "${s3_bucket}" \
  --key "${s3_prefix}/${backup_name}" \
  --body "${backup_file}" \
  --query ETag \
  --output text | tr -d '"')"
if [[ "${uploaded_etag}" != "${local_md5}" ]]; then
  echo "ERROR: uploaded checksum mismatch: ${backup_name}" >&2
  exit 1
fi

find "${backup_directory}" -name 'membershipflow_*.sql.gz' -mtime +"${retention_days}" -delete
echo "Backup completed: ${backup_name} $(du -h "${backup_file}" | cut -f1) uploaded to ${s3_prefix}/${backup_name}"
