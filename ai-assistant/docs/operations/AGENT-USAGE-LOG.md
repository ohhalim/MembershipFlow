# 채팅 도우미 사용량 로그

`/agent/chat` 요청 하나마다 JSON 한 줄을 남깁니다. LLM을 몇 번 불렀는지, 토큰을 얼마나 썼는지,
어디서 시간이 걸렸는지, 왜 실패했는지를 이 줄만 보고 알 수 있습니다.
기록 코드는 `src/membershipflow_ai/price_alert/usage.py`에 있습니다.

## 지금 볼 수 있는 곳

**이 로그는 아직 Loki에 들어가지 않습니다.** 2026-12-24에 저장소의 설정 파일로 확인했습니다.

- `alloy/config.alloy`는 `/var/log/membershipflow/*.json`, 즉 백엔드의 JSON 파일과 MySQL 잠금 정보만 읽습니다.
- `docker-compose.yml`의 `ai-agent`는 볼륨이 없고 로그를 컨테이너 표준 오류로만 내보냅니다.

수집을 연결하기 전에는 애플리케이션 서버에서 컨테이너 로그로 봅니다.

```bash
docker compose logs --no-log-prefix --since 24h ai-agent \
  | grep '^{"event": "agent_chat"' \
  | jq -s '{requests: length,
            llm_calls: (map(.llm_calls) | add),
            quota: (map(select(.llm_quota_errors > 0)) | length),
            fallback: (map(select(.fallback_used)) | length),
            input_tokens: (map(.input_tokens // 0) | add)}'
```

## 예시

주 모델이 두 번째 호출에서 하루 한도를 넘겨 예비 모델이 답한 요청입니다. 가짜 Gemini 서버로 만든 값입니다.

```json
{"event": "agent_chat", "time": "2026-12-24T04:43:44.420+09:00", "outcome": "ok", "steps": 2, "model": "gemini-2.5-flash-lite", "fallback_used": true, "llm_calls": 3, "llm_calls_by_model": {"gemini-3.5-flash-lite": 2, "gemini-2.5-flash-lite": 1}, "llm_quota_errors": 1, "llm_timeout_errors": 0, "llm_other_errors": 0, "llm_errors": [{"model": "gemini-3.5-flash-lite", "kind": "quota", "type": "GoogleRateLimitError", "status": 429, "quota_period": "day"}], "input_tokens": 2487, "output_tokens": 43, "total_ms": 62, "llm_ms": 48, "tool_ms": 1, "tool_errors": 0, "tools": [{"name": "FindCourse", "ok": true, "ms": 1}], "proposal": false}
```

## 기록 항목

| 항목 | 뜻 |
|---|---|
| `event`, `time` | 항상 `agent_chat`, 기록 시각(한국 시간) |
| `outcome` | 요청의 결과. 아래 표 참고 |
| `steps` | 에이전트 단계 수. 실패로 끝난 단계도 셉니다 |
| `model` | 마지막 답을 만든 모델. API가 알려 준 이름이며 답이 없으면 `null` |
| `fallback_used` | 예비 모델의 답을 한 번이라도 썼는지 |
| `llm_calls` | LLM 호출 수. 실패한 호출과 예비 모델 호출을 모두 포함합니다 |
| `llm_calls_by_model` | 요청한 모델 이름별 호출 수 |
| `llm_quota_errors`, `llm_timeout_errors`, `llm_other_errors` | 실패한 호출을 원인별로 센 수 |
| `llm_errors` | 실패한 호출마다 모델, 종류, 예외 이름, 상태 코드, 한도 기간(`day`, `minute`, 모르면 `null`) |
| `input_tokens`, `output_tokens` | 답을 받은 호출의 토큰 합계. 출력에는 추론 토큰이 들어갑니다 |
| `total_ms`, `llm_ms`, `tool_ms` | 요청 전체, LLM 호출 합계, 도구 실행 합계(ms) |
| `tool_errors`, `tools` | 실패한 도구 수, 도구별 이름과 성공 여부와 시간 |
| `proposal` | 알림 등록, 알림 끄기, 관심 종목 삭제 확인 카드를 응답에 담았는지. 종류는 `tools`의 이름으로 구분합니다 |

| `outcome` | 응답 코드 | 뜻 |
|---|---|---|
| `ok` | 200 | 정상 답변 |
| `step_limit` | 200 | 단계 상한에 걸려 안내 문구로 답함 |
| `empty_reply` | 200 | 모델이 빈 답을 보내 안내 문구로 답함 |
| `unauthorized` | 401 | 로그인하지 않았거나 만료됨 |
| `daily_limit` | 429 | 회원의 하루 사용 횟수를 넘김. Gemini 한도와 다릅니다 |
| `backend_unavailable` | 503 | 회원 확인 단계에서 백엔드 응답이 없음 |
| `llm_quota`, `llm_timeout`, `llm_error` | 503 | 모든 모델이 실패함. 이름은 처음 실패한 주 모델의 원인을 따릅니다 |
| `not_configured` | 503 | Gemini 키가 없음 |
| `internal_error` | 503 또는 500 | 위에 해당하지 않는 오류 |
| `cancelled` | 없음 | 처리 중에 요청이 취소됨 |

읽을 때 주의할 점입니다.

- 도구가 백엔드 조회에 실패해도 모델이 안내 문구로 답하면 `outcome`은 `ok`입니다. `tool_errors`로 확인합니다.
- 토큰 수를 하나라도 받지 못하면 합계를 0이나 일부 값으로 적지 않고 `null`로 둡니다. 실패한 호출은 토큰 수를 알려 주지 않으므로 합계에 없습니다.
- `llm_calls`는 LangChain 호출 기준입니다. Google SDK가 연결 오류 때 안에서 한 번 더 보내는 요청은 세지 못합니다.
- 요청 형식이 잘못되어 422로 끝난 요청은 남지 않습니다.
- 대화 내용, 회원 이름과 이메일, 토큰, 도구 인자, 예외 메시지는 남기지 않습니다. 목록에 없는 도구 이름은 `unknown`으로 바꿉니다.
- 기록에 실패하면 `agent usage log failed` 경고만 남기고 답변은 그대로 보냅니다.

## LogQL

아래 쿼리는 수집을 연결한 뒤에 쓸 수 있습니다. 로컬 Loki 3.7.2에 1,204줄을 넣어 실행했고,
같은 줄을 Python으로 직접 센 값과 일치했습니다.

LLM 호출 수

```logql
sum(sum_over_time({job="membershipflow-agent"} | json calls="llm_calls" | unwrap calls [24h]))
```

모델 하나의 호출 수

```logql
sum(sum_over_time({job="membershipflow-agent"} | json calls="llm_calls_by_model[\"gemini-3.5-flash-lite\"]" | calls != "" | unwrap calls [24h]))
```

한도 초과를 겪은 요청 비율. LLM을 부른 요청이 분모입니다.

```logql
(sum(count_over_time({job="membershipflow-agent"} | json quota="llm_quota_errors" | quota > 0 [24h])) or vector(0))
/
sum(count_over_time({job="membershipflow-agent"} | json calls="llm_calls" | calls > 0 [24h]))
```

예비 모델이 답한 요청 비율

```logql
(sum(count_over_time({job="membershipflow-agent"} | json fallback="fallback_used" | fallback = "true" [24h])) or vector(0))
/
sum(count_over_time({job="membershipflow-agent"} | json calls="llm_calls" | calls > 0 [24h]))
```

10초를 넘긴 요청

```logql
{job="membershipflow-agent"} | json outcome="outcome", model="model", total_ms="total_ms", llm_ms="llm_ms", tool_ms="tool_ms" | total_ms > 10000 | line_format "{{.outcome}} {{.model}} total={{.total_ms}} llm={{.llm_ms}} tool={{.tool_ms}}"
```

입력 토큰 합계. 출력 토큰은 `output_tokens`로 바꿉니다.

```logql
sum(sum_over_time({job="membershipflow-agent"} | json tokens="input_tokens" | tokens != "" | unwrap tokens [24h]))
```

`[24h]`는 조회 시각부터 거꾸로 24시간입니다. Gemini 하루 한도는 태평양 시간 자정에 초기화되므로
([공식 문서](https://ai.google.dev/gemini-api/docs/rate-limits)) 한국 시간으로 겨울에는 17시,
서머타임에는 16시부터 세어야 남은 한도와 맞습니다.

## Loki 수집 연결 제안

아직 적용하지 않은 제안입니다. 도우미에는 같은 줄을 파일로도 남기는 설정 `AI_AGENT_USAGE_LOG_FILE`이 있고 기본값은 꺼짐입니다.
파일은 10MB마다 바꾸고 이전 파일은 2개까지 둡니다. 네 곳을 함께 바꿔야 합니다.

1. `ai-assistant/Dockerfile.agent`: `USER agent` 앞에 `RUN install -d -o agent /var/log/membershipflow-agent`를 넣습니다.
   이 줄이 없으면 볼륨 소유자가 root가 되어 도우미가 파일을 쓰지 못합니다. 이때는 경고를 남기고 표준 오류로만 기록합니다.
2. `docker-compose.yml`의 `ai-agent`: 환경변수 `AI_AGENT_USAGE_LOG_FILE=/var/log/membershipflow-agent/usage.json`과
   볼륨 `agent_logs:/var/log/membershipflow-agent`를 넣고, `volumes`에 `agent_logs`를 선언합니다.
3. `docker-compose.telemetry.yml`의 `alloy`: 볼륨 `agent_logs:/var/log/membershipflow-agent:ro`를 넣습니다.
4. `alloy/config.alloy`: 아래 블록을 넣습니다.

```alloy
loki.source.file "membershipflow_agent" {
	targets = [
		{
			__path__ = "/var/log/membershipflow-agent/*.json",
			job      = "membershipflow-agent",
		},
	]

	forward_to    = [loki.process.membershipflow_agent.receiver]
	tail_from_end = false

	file_match {
		enabled     = true
		sync_period = "5s"
	}
}

loki.process "membershipflow_agent" {
	stage.static_labels {
		values = {
			environment = sys.env("APP_ENVIRONMENT"),
			service     = "MembershipFlow-Agent",
		}
	}

	forward_to = [loki.write.remote.receiver]
}
```

로컬에서 Alloy 1.18.0과 Loki 3.7.2로 이 블록과 볼륨 권한을 확인했습니다. 실제 도우미 이미지와 운영 서버에서는 확인하지 않았습니다.
