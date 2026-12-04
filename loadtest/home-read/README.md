# 홈 화면 조회 부하 측정 (#492)

운영과 같은 코드와 시세 데이터로 홈 화면 조회 API의 동시 사용자별 지연을 잰다.

## 구성

- `docker-compose.yml`: MySQL 8.0과 백엔드 jar. 두 컨테이너가 CPU 2개(`cpuset 0,1`)를 함께 쓰고, 힙은 운영 기본값과 같은 476MB다
- `home-browse.js`: 한 사용자가 홈 화면(API 5개 동시 호출) → 3초 → 상세 화면(API 2개) → 3초를 반복한다
- `run-levels.sh`: 동시 사용자 단계별로 60초씩 k6를 돌리고 8초 간격으로 `docker stats`를 남긴다
- `analyze.py`: 단계별 처리량, 실패율, 홈 화면 p50/p95/p99, API별 p95, CPU를 표로 만든다
- `profile-queries.sh`: API 요청 1건이 실행한 SQL과 DB 시간을 `performance_schema`에서 읽는다
- `golden.sh`: 요약, 출처 비교, 목록, 랭킹(1d, 7d, 30d, 90d × 상승, 하락, 모든 페이지), 활성 코스 전체 상세 응답을 저장한다. 변경 전후 `diff -r`로 응답이 같은지 본다
- `measure-cache-miss.sh`: 백엔드를 재시작해 캐시를 비운 뒤 요약, 랭킹, 목록을 한 번씩 호출하고 요청별 DB 시간을 합산한다

## 준비

1. 운영 DB에서 개인정보가 없는 테이블만 덤프해 `data/public-tables.sql.gz`로 둔다. 회원, 결제, 토큰 테이블은 구조만 넣고 데이터는 넣지 않는다

```bash
mysqldump --single-transaction --no-data membershipflow
mysqldump --single-transaction --no-create-info membershipflow \
  flyway_schema_history crawl_source membership_course course_info course_alias \
  course_source_mapping collect_run price_history subscription_plan batch_heartbeat
```

2. 측정할 코드로 `./gradlew bootJar -x test`를 실행하고 jar를 `app.jar`로 복사한다
3. `docker compose up -d` 후 `./prepare.sh`를 실행한다. 모든 테이블에 `ANALYZE TABLE`을 돌리고 활성 코스 ID를 `ids.txt`에 쓴다

`ANALYZE TABLE`을 빼면 덤프 직후 통계가 0행이라 옵티마이저가 인덱스를 쓰지 않고 `price_history` 전체를 읽는다. 이 상태의 측정은 운영과 실행 계획이 달라 쓸 수 없다.

## 실행

```bash
k6 run -q -e VUS=10 -e DURATION=20s -e OUT=results/warmup home-browse.js
./run-levels.sh results/before 1:1 10:10 25:25 50:50a 100:100 50:50b 50:50c
python3 analyze.py results/before 1 10 25 50a 50b 50c 100
./golden.sh golden-before
```

응답이 수십 ms 수준이면 호스트 포트 전달 계층의 지연(약 1초)과 연결 재설정이 결과를 좌우한다. 이때는 k6를 같은 Docker 네트워크에서 실행한다.

```bash
docker run --rm --network mf-readload_default --cpuset-cpus 4-9 \
  -v "$PWD:/scripts" -w /scripts grafana/k6:latest run -q \
  -e BASE=http://backend:8081 -e VUS=50 -e DURATION=60s -e OUT=results/net/step-50a /scripts/home-browse.js
```

## 해석할 때

- 요청 1건 기준으로 이 환경은 운영(t3.small)보다 2~2.5배 빠르다. CPU 할당량(`docker update --cpus`)을 줄여도 요청 1건 속도는 거의 변하지 않아 맞추지 않았다
- 그래서 이 환경의 수치는 같은 조건의 변경 전후 비교에만 쓰고, 운영 절대치는 배포 후 운영 지표로 확인한다
- k6와 Docker가 같은 맥에서 돈다. 호스트 k6에서 동시 50명 이상일 때 생기는 약 1초 꼬리와 `connection reset by peer`는 Docker 포트 전달 계층에서 생긴다(서버 측 최대 응답 시간과 Docker 내부 측정으로 확인, #494 증거 문서)
