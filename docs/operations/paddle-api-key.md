# Paddle API 키 운영

## 현재 키

- 이름: `membershipflow-sandbox-2026-11` (샌드박스)
- 발급: 2026-11-30
- 만료: 발급 시 선택 가능한 최대 기간으로 설정. 2027년 말 무렵(발급자 기억, 정확한 날짜는 대시보드 Authentication의 Expires 열에서 확인 필요)
- 권한: Customers 읽기, Discounts 읽기·쓰기, Prices 읽기, Products 읽기, Subscriptions 읽기·쓰기, Transactions 읽기·쓰기
- 사용처: 운영 `/opt/membershipflow/.env`의 `PADDLE_API_KEY`, 로컬 `.env`
- 쓰는 기능: 결제 거래 생성, 구독 해지 예약, 할인 생성과 거래 미리보기(운영 작업)

## 지난 만료 기록

- 2026-08-24 발급 키가 2026-11-22 00:45 만료. 발급 화면 기본값인 90일 만료를 그대로 둔 결과
- 2026-11-30 12:27 교체까지 8일 동안 거래 생성과 구독 해지 요청이 모두 403
- 그 기간 운영 결제 시도는 0건이라 실제로 막힌 사용자는 없었음
- 거래 생성 4xx는 WARN만 남기고 서킷 집계에서도 빠져 알림이 없었음. #471에서 401과 403을 ERROR로 분리

## 교체 절차

1. Paddle 대시보드 Developer tools → Authentication → New API key. 권한은 위와 같게 고르고 만료일을 기록한다
2. 로컬 `.env`의 `PADDLE_API_KEY`를 바꾼다
3. 운영 서버에서 `.env`를 백업하고 `PADDLE_API_KEY` 줄만 바꾼다. 키는 명령줄 인자 대신 표준 입력으로 넘겨 셸 기록에 남기지 않는다
4. `/opt/membershipflow`에서 `bash wait-for-backend-health.sh`로 백엔드를 다시 띄운다. 약 30초 중단된다
5. 확인
   - 컨테이너 환경변수 `PADDLE_API_KEY` 앞자리가 새 키와 같다
   - `/actuator/health`가 UP이다
   - 새 키로 샌드박스 `GET /discounts?per_page=1`이 200이다
6. 이 문서의 키 정보와 만료일을 고치고, 만료 2주 전에 교체 일정을 잡는다

## 알림

- 거래 생성이나 구독 해지에서 Paddle이 401이나 403으로 응답하면 ERROR 로그가 남고 Discord 알림이 온다
  - `Paddle 인증 실패로 거래 생성 불가, API 키 만료와 권한 확인 필요`
  - `Paddle 인증 실패로 구독 해지 예약 불가, API 키 만료와 권한 확인 필요`
- 이때 사용자는 503 `PAYMENT_TEMPORARILY_UNAVAILABLE`을 받고, 거래 생성 시도는 FAILED로 바뀌어 바로 다시 시도할 수 있다
