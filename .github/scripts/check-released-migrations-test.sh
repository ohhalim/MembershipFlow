#!/usr/bin/env bash
set -euo pipefail

script_directory="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
fixture_directory="$(mktemp -d)"
trap 'rm -rf "${fixture_directory}"' EXIT

export GIT_CONFIG_GLOBAL=/dev/null
export GIT_CONFIG_NOSYSTEM=1
export GIT_AUTHOR_NAME=test GIT_AUTHOR_EMAIL=test@example.com
export GIT_COMMITTER_NAME=test GIT_COMMITTER_EMAIL=test@example.com

origin="${fixture_directory}/origin"
checkout="${fixture_directory}/checkout"
migrations="src/main/resources/db/migration"

commit_all() {
  git -C "${origin}" add -A
  git -C "${origin}" commit -q -m "$1"
}

git init -q -b main "${origin}"
mkdir -p "${origin}/${migrations}"
printf '%s\n' "CREATE TABLE member (" "  id BIGINT PRIMARY KEY," "  email VARCHAR(255) NOT NULL" ");" \
  > "${origin}/${migrations}/V1__member.sql"
printf '%s\n' "CREATE TABLE course (" "  id BIGINT PRIMARY KEY," "  region VARCHAR(20) NOT NULL" ");" \
  > "${origin}/${migrations}/V2__course.sql"
commit_all "released"
git -C "${origin}" checkout -q -b develop
printf '%s\n' "ALTER TABLE member ADD COLUMN name VARCHAR(50);" > "${origin}/${migrations}/V3__name.sql"
commit_all "unreleased"

run_check() {
  rm -rf "${checkout}"
  git clone -q --depth=1 --branch "$1" "file://${origin}" "${checkout}"
  git -C "${checkout}" fetch -q --no-tags --depth=1 origin main
  (cd "${checkout}" && bash "${script_directory}/check-released-migrations.sh" FETCH_HEAD 2>&1)
}

start_branch() {
  git -C "${origin}" checkout -q -b "$1" develop
}

expect_failure() {
  if output="$(run_check "$1")"; then
    echo "expected failure: $1" >&2
    exit 1
  fi
  [[ "${output}" == *"새 버전 파일로 추가해 주세요"* ]]
}

output="$(run_check develop)"
[[ "${output}" == *"마이그레이션 2개가 그대로입니다"* ]]

start_branch add
printf '%s\n' "ALTER TABLE course ADD COLUMN phone VARCHAR(20);" > "${origin}/${migrations}/V4__phone.sql"
commit_all "add"
run_check add >/dev/null

start_branch modify-unreleased
printf '%s\n' "ALTER TABLE member ADD COLUMN name VARCHAR(100);" > "${origin}/${migrations}/V3__name.sql"
commit_all "modify unreleased"
run_check modify-unreleased >/dev/null

start_branch modify
printf '%s\n' "-- changed" >> "${origin}/${migrations}/V1__member.sql"
commit_all "modify"
expect_failure modify
[[ "${output}" == *"수정: ${migrations}/V1__member.sql"* ]]
[[ "${output}" != *"V2__course.sql"* ]]
[[ "${output}" != *"V3__name.sql"* ]]

start_branch delete
rm "${origin}/${migrations}/V2__course.sql"
commit_all "delete"
expect_failure delete
[[ "${output}" == *"삭제: ${migrations}/V2__course.sql"* ]]

start_branch rename
git -C "${origin}" mv "${migrations}/V2__course.sql" "${migrations}/V5__course.sql"
commit_all "rename"
expect_failure rename
[[ "${output}" == *"이름 변경: ${migrations}/V2__course.sql -> ${migrations}/V5__course.sql"* ]]

start_branch move-out
mkdir "${origin}/archive"
git -C "${origin}" mv "${migrations}/V2__course.sql" archive/V2__course.sql
commit_all "move out"
expect_failure move-out
[[ "${output}" == *"삭제: ${migrations}/V2__course.sql"* ]]

if output="$(cd "${checkout}" && bash "${script_directory}/check-released-migrations.sh" missing-ref 2>&1)"; then
  echo "expected missing base failure" >&2
  exit 1
fi
[[ "${output}" == *"비교 기준 missing-ref 을 찾을 수 없습니다"* ]]

echo "Released migration check tests passed"
