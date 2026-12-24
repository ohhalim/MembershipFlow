#!/usr/bin/env bash
set -euo pipefail

script_directory="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
fixture_directory="$(mktemp -d)"
trap 'rm -rf "${fixture_directory}"' EXIT

mkdir "${fixture_directory}/resources"
cat > "${fixture_directory}/resources/application.yml" <<'APPLICATION'
app:
  required: ${REQUIRED_VALUE}
  timeout: ${READ_TIMEOUT:5s}
  nested: ${OUTER_VALUE:${INNER_VALUE:default}}
  property: ${app.timeout}
  # disabled: ${COMMENTED_VALUE:}
APPLICATION

write_compose() {
  local name
  {
    printf '%s\n' "services:" "  backend:" "    image: test" "    environment:"
    for name in "$@"; do
      printf '      - %s\n' "${name}"
    done
    printf '%s\n' "  other:" "    image: test" "    environment:" "      - OTHER_VALUE=1"
  } > "${fixture_directory}/compose.yml"
}

run_check() {
  bash "${script_directory}/check-compose-env.sh" \
    "${fixture_directory}/resources" \
    "${fixture_directory}/compose.yml" \
    "${fixture_directory}/exceptions.txt" 2>&1
}

expect_failure() {
  if output="$(run_check)"; then
    echo "expected failure: $1" >&2
    exit 1
  fi
}

: > "${fixture_directory}/exceptions.txt"
all_variables=('REQUIRED_VALUE=${REQUIRED_VALUE}' READ_TIMEOUT OUTER_VALUE 'INNER_VALUE=${INNER_VALUE:-}')

write_compose "${all_variables[@]}"
output="$(run_check)"
[[ "${output}" == *"환경변수 4개 확인, 예외 0개"* ]]

write_compose 'REQUIRED_VALUE=${REQUIRED_VALUE}' OUTER_VALUE 'INNER_VALUE=${INNER_VALUE:-}'
expect_failure "missing variable"
[[ "${output}" == *"  - READ_TIMEOUT"* ]]
[[ "${output}" != *"  - OUTER_VALUE"* ]]
[[ "${output}" == *".env 에 값을 적어도 컨테이너에 전달되지 않습니다"* ]]

printf '%s\n' "READ_TIMEOUT 로컬에서만 사용" > "${fixture_directory}/exceptions.txt"
output="$(run_check)"
[[ "${output}" == *"예외 1개"* ]]

printf '%s\n' "READ_TIMEOUT" > "${fixture_directory}/exceptions.txt"
expect_failure "exception without reason"
[[ "${output}" == *"READ_TIMEOUT 예외에 이유가 없습니다"* ]]

write_compose "${all_variables[@]}"
printf '%s' "READ_TIMEOUT 로컬에서만 사용" > "${fixture_directory}/exceptions.txt"
expect_failure "exception already passed"
[[ "${output}" == *"READ_TIMEOUT 은 이미"* ]]

printf '%s\n' "REMOVED_VALUE 로컬에서만 사용" > "${fixture_directory}/exceptions.txt"
expect_failure "exception no longer read"
[[ "${output}" == *"REMOVED_VALUE 은 application 설정이 더는 읽지 않습니다"* ]]

: > "${fixture_directory}/exceptions.txt"
printf '%s\n' 'local-only: ${LOCAL_ONLY_VALUE:}' > "${fixture_directory}/resources/application-local.yml"
expect_failure "missing variable in profile file"
[[ "${output}" == *"  - LOCAL_ONLY_VALUE"* ]]
rm "${fixture_directory}/resources/application-local.yml"

printf '%s\n' "services:" "  other:" "    image: test" > "${fixture_directory}/compose.yml"
expect_failure "backend service without environment"
[[ "${output}" == *"environment 목록이 비어 있습니다"* ]]

echo "Compose environment check tests passed"
