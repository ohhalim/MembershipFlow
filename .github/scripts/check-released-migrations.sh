#!/usr/bin/env bash
set -euo pipefail

released_ref="${1:-origin/main}"
migration_directory="src/main/resources/db/migration"

if ! released_commit="$(git rev-parse --verify --quiet "${released_ref}^{commit}")"; then
  echo "ERROR: 비교 기준 ${released_ref} 을 찾을 수 없습니다. main 을 먼저 가져와 주세요."
  exit 1
fi

released_count="$(git ls-tree -r --name-only --full-tree "${released_commit}" -- "${migration_directory}" | wc -l | tr -d ' ')"
if [[ "${released_count}" -eq 0 ]]; then
  echo "ERROR: ${released_ref} 의 ${migration_directory} 에 마이그레이션 파일이 없습니다."
  exit 1
fi

changes="$(git -c core.quotePath=false diff --find-renames --name-status --diff-filter=a \
  "${released_commit}" HEAD -- ":(top)${migration_directory}")"

if [[ -z "${changes}" ]]; then
  echo "OK: 배포된 마이그레이션 ${released_count}개가 그대로입니다."
  exit 0
fi

echo "ERROR: main 에 이미 배포된 마이그레이션 파일이 바뀌었습니다."
while IFS=$'\t' read -r status path new_path; do
  case "${status}" in
    D) echo "  - 삭제: ${path}" ;;
    R*) echo "  - 이름 변경: ${path} -> ${new_path}" ;;
    *) echo "  - 수정: ${path}" ;;
  esac
done <<< "${changes}"
echo "Flyway 는 적용한 파일을 기록해 두고 비교하므로, 이대로 배포하면 앱이 뜨지 않습니다."
echo "파일을 원래대로 돌리고, 필요한 변경은 새 버전 파일로 추가해 주세요."
echo "지운 적이 없는데 삭제로 나오면 main 에만 있는 파일입니다. 최신 develop 을 합치고, develop 에도 없으면 main 을 develop 에 먼저 합쳐 주세요."
exit 1
