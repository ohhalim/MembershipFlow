#!/usr/bin/env bash
set -euo pipefail

resources_directory="${1:-src/main/resources}"
compose_file="${2:-docker-compose.yml}"
exceptions_file="${3:-.github/scripts/compose-env-exceptions.txt}"
service_name="backend"

work_directory="$(mktemp -d)"
trap 'rm -rf "${work_directory}"' EXIT
export LC_ALL=C

grep -hv '^[[:space:]]*#' "${resources_directory}"/application* \
  | { grep -oE '\$\{[A-Z][A-Z0-9_]*' || true; } \
  | sed 's/^\${//' \
  | sort -u > "${work_directory}/read"

docker compose --env-file /dev/null -f "${compose_file}" config --no-interpolate --format json \
  | jq -r --arg service "${service_name}" \
    '.services[$service].environment // {} | if type == "array" then .[] | split("=")[0] else keys[] end' \
  | sort -u > "${work_directory}/passed"

if [[ ! -s "${work_directory}/read" ]]; then
  echo "ERROR: ${resources_directory} 의 application 설정에서 환경변수를 찾지 못했습니다."
  exit 1
fi
if [[ ! -s "${work_directory}/passed" ]]; then
  echo "ERROR: ${compose_file} 의 ${service_name} environment 목록이 비어 있습니다."
  exit 1
fi

failed=0
: > "${work_directory}/exceptions"
while read -r name reason || [[ -n "${name}" ]]; do
  if [[ -z "${name}" ]]; then
    continue
  fi
  printf '%s\n' "${name}" >> "${work_directory}/exceptions"
  if [[ -z "${reason}" ]]; then
    echo "ERROR: ${name} 예외에 이유가 없습니다. ${exceptions_file} 에 '변수이름 이유' 형식으로 적어 주세요."
    failed=1
  fi
  if ! grep -qxF "${name}" "${work_directory}/read"; then
    echo "ERROR: ${name} 은 application 설정이 더는 읽지 않습니다. ${exceptions_file} 에서 지워 주세요."
    failed=1
  elif grep -qxF "${name}" "${work_directory}/passed"; then
    echo "ERROR: ${name} 은 이미 ${compose_file} 에 연결되어 있습니다. ${exceptions_file} 에서 지워 주세요."
    failed=1
  fi
done < "${exceptions_file}"
sort -u -o "${work_directory}/exceptions" "${work_directory}/exceptions"

comm -23 "${work_directory}/read" "${work_directory}/passed" \
  | comm -23 - "${work_directory}/exceptions" > "${work_directory}/missing"

if [[ -s "${work_directory}/missing" ]]; then
  echo "ERROR: application 설정이 읽지만 ${compose_file} 의 ${service_name} environment 에 없는 변수입니다."
  sed 's/^/  - /' "${work_directory}/missing"
  echo "이 상태로는 서버의 .env 에 값을 적어도 컨테이너에 전달되지 않습니다."
  echo "${compose_file} 의 ${service_name} environment 에 위 줄을 추가해 주세요."
  echo "일부러 넘기지 않는 변수라면 ${exceptions_file} 에 '변수이름 이유' 를 한 줄로 적어 주세요."
  failed=1
fi

if [[ "${failed}" -ne 0 ]]; then
  exit 1
fi

echo "OK: application 설정이 읽는 환경변수 $(wc -l < "${work_directory}/read" | tr -d ' ')개 확인, 예외 $(wc -l < "${work_directory}/exceptions" | tr -d ' ')개"
