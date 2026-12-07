**미리 보기(pre-release)입니다.** 이번에 더한 기능은 모두 **기기 검증 안 됨** — 단위 테스트와 CI 의 APK 빌드로만
확인했고, 로그인한 진짜 카카오톡에서는 돌려 보지 않았습니다. 운영 기기에 올리기 전에 시험 기기에서 먼저 확인하세요.

> **English summary.** Iris-EX 0.2.0 (pre-release) adds reply confirmation: `POST /reply` now also returns
> `ex_request_id`, and `GET /ex/reply/{id}` / `WS /ex/ws` report whether the bot's message actually appeared in the
> chat (`delivered` / `timeout` / `failed`). Per-path send health is in `/ex/info` (`send`) and `GET /healthz?deep=1`.
> The daemon re-reads the text-reply referer and bot user ID when they may be stale (file change, KakaoTalk restart,
> or an unconfirmed text reply, at most once per 30 s), records KakaoTalk state, and writes rotated log files
> (`<work dir>/logs/iris.log`, `GET /ex/logs`) with secrets and message bodies redacted by default. The install
> scripts now download this repository's APK. None of the new features have been verified on a real device yet.

## 무엇이 바뀌었나

### 보낸 결과 확인 (#13)

upstream Iris 의 `/reply` 는 큐에 넣기만 하고 `"Enqueued"` 로 답합니다. 그래서 텍스트 답장이 몇 시간 동안 방에
나가지 않아도 알 수 없었습니다. 이제 데몬이 DB 에 봇 자신의 메시지가 생겼는지 보고 결과를 알려 줍니다.

- `/reply` 응답에 `ex_request_id` 가 붙습니다.
- `GET /ex/reply/{id}` 로 결과를 묻거나, `WS /ex/ws` 로 결과 이벤트를 받습니다.
  결과는 `delivered`(방에 나감), `timeout`(시간 안에 확인 못 함), `failed`(예외·서비스 거절) 셋 중 하나입니다.
- 텍스트·미디어 길마다 상태(`ok`/`degraded`)를 `/ex/info` 의 `send` 에 보여 줍니다.
- `GET /healthz?deep=1` 은 한 길이라도 `degraded` 면 503 을 돌려줍니다. 기본 `/healthz` 는 그대로입니다.
- 안드로이드가 답장 서비스를 거절할 때 돌려주는 값(null·`"!"`·`"!!"`·`"?"`)도 실패로 셉니다.

### 답장에 쓰는 값 다시 읽기, 카카오톡 상태 기록, 남는 로그 (#14, #15)

- 텍스트 답장에 쓰는 referer 와 봇 계정 ID 를 기동할 때 한 번만 읽지 않고, 설정 파일이 바뀌거나 카카오톡이 다시
  뜨면 다시 읽습니다. 보낸 텍스트가 확인되지 않아도(`timeout`·`failed`) 저절로 다시 읽습니다(30초에 한 번까지).
- 카카오톡 버전·업데이트 시각·프로세스 시작 시각을 기록합니다(`/ex/info` 의 `kakao`).
- 로그를 파일로 남깁니다. 아래 "달라지는 동작"을 보세요.

### 설치 스크립트 (#17)

- `iris_control`·`iris_control.ps1`·`iris_control_termux` 의 `install` 이 upstream APK 가 아니라 이 저장소의
  `Iris-EX.apk`(이 릴리스, `ex-v0.2.0`)를 받습니다. 다른 APK 를 쓰려면 환경변수 `IRIS_APK_URL` 을 줍니다.
- `iris_control.ps1` 이 `.MD5` 파일(`해시  파일이름` 형식)을 바르게 읽습니다. 예전에는 늘 불일치로 나왔습니다.
- `/process-status` 응답의 로그에서 referer 를 가립니다.

### 문서 (#16)

- README 에 "답장이 안 나갈 때" 안내를 더하고, API·구조·검증 문서를 위 기능에 맞췄습니다.

### upstream

0.1.0 이후 새로 합친 upstream 변경은 없습니다(매일 동기화가 돌았지만 새 커밋이 없었습니다).
기준 upstream 커밋은 0.1.0 과 같은 `dolidolih/Iris@e63ddd6` 입니다.

## 새 엔드포인트

모두 토큰이 필요합니다(`/healthz` 제외). 자세한 형식은 [docs/API.md](https://github.com/delivery-junior/Iris-EX/blob/ex-v0.2.0/docs/API.md).

| 경로 | 하는 일 |
|---|---|
| `GET /ex/reply/{id}` | 보낸 결과 (모르는 ID 는 404) |
| `WS /ex/ws` | 보낸 결과 이벤트 (upstream `/ws` 형식과 섞지 않으려고 따로 둠) |
| `GET /ex/logs?since=&limit=` | 최근 로그 (읽기 전용, 한 번에 최대 500줄) |
| `POST /ex/sender/refresh` | referer·봇 계정 ID 를 지금 다시 읽기 |
| `GET /healthz?deep=1` | 보내는 길까지 확인 (`degraded` 면 503) |

`/ex/info` 에는 `send`, `sender`, `sender_auto_refresh`, `kakao`, `logs` 구역이 늘었습니다.

## 새 환경변수

| 이름 | 기본값 | 뜻 |
|---|---|---|
| `IRIS_REPLY_CONFIRM_S` | `10` | 전송을 시작한 뒤 방에 봇 메시지가 생기기를 기다리는 시간(초) |
| `IRIS_REPLY_QUEUE_TIMEOUT_S` | `60` | 큐에서 전송이 시작되기를 기다리는 시간(초) |
| `IRIS_REPLY_DEGRADED_AFTER` | `3` | 확인된 전송 없이 `timeout`·`failed` 가 이만큼 이어지면 `degraded` |
| `IRIS_EX_LOG` | `on` | `off` 면 `logs/iris.log` 를 쓰지 않음 (`iris.out` 은 그대로) |
| `IRIS_EX_LOG_BODIES` | `off` | `on` 이면 로그에 메시지 본문을 남김 |
| `IRIS_EX_LOG_MAX_BYTES`, `IRIS_EX_LOG_FILES` | `1048576`, `3` | 로그 파일 회전 크기와 남길 이전 파일 수 |
| `IRIS_EX_STDOUT_MAX_BYTES` | `8388608` | 한 번 실행에 `iris.out` 으로 넘기는 상한 (`0` 은 무제한) |
| `IRIS_EX_KAKAO_POLL_MS` | `30000` | 카카오톡 상태 확인 간격 (`off`·`0` 이면 기동 때 한 번) |
| `IRIS_APK_URL` | 이 릴리스의 APK | 설치 스크립트가 받을 APK 주소 |

## 달라지는 동작

- **`/reply` 응답에 `ex_request_id` 필드가 하나 늘었습니다.** 나머지 필드는 그대로입니다. 응답을 엄격하게 검사하는
  클라이언트(모르는 필드를 오류로 보는 것)만 영향을 받습니다.
- **로그가 파일에 남습니다.** `<작업 폴더>/logs/iris.log`(기본 `/data/local/tmp/Iris.work/logs/`, 1 MiB 마다 회전,
  이전 파일 3개, 소유자만 읽기). `iris_control start`·`iris_control.ps1 start` 는 출력을 `/dev/null` 대신
  `<작업 폴더>/iris.out` 에 남깁니다. referer 같은 비밀 값은 늘 가리고, 메시지 본문은 기본으로 뺍니다.
  `IRIS_EX_LOG=off` 는 `logs/iris.log` 만 끕니다. `iris_control start` 의 `iris.out` 은 그래도 남습니다(남기지
  않으려면 데몬을 직접 띄우며 출력을 `/dev/null` 로 보냅니다).
- **`install` 이 받는 APK 가 바뀌었습니다.** upstream Iris APK 대신 Iris-EX APK 입니다.

## 올리는 법

- 같은 APK 를 바꿔 끼우면 됩니다. 설정·토큰·작업 폴더는 그대로 씁니다.
- **봇 쪽**: [node-iris](https://github.com/delivery-junior/node-iris) 의 `reply(…, { confirm: true })` 가 이 기능
  (`ex_request_id` 와 `GET /ex/reply/{id}`)을 씁니다. node-iris main 에 들어가 있고, 1.9.0 다음 릴리스에 실립니다.
  `confirm` 을 주지 않으면 예전과 똑같이 동작하고, 0.1.0·upstream Iris 에 붙으면 확인을 건너뜁니다(`unsupported`).

## 기기 검증 안 됨

아래는 단위 테스트로만 확인했습니다. 진짜 카카오톡이 있어야 하는 확인이 남아 있습니다
([VERIFICATION](https://github.com/delivery-junior/Iris-EX/blob/ex-v0.2.0/docs/VERIFICATION.md)).

- 보낸 결과 확인: 진짜 카카오톡의 봇 행(`isMine`·`user_id`·`created_at`·본문)이 판정과 맞는지, 서비스가 거절할 때
  실제로 돌려주는 값
- referer·봇 계정 ID 다시 읽기, 저절로 다시 읽기: 진짜 장애에서 다시 읽기만으로 텍스트가 다시 나가는지
- 카카오톡 상태 기록, 로그 파일
- 설치 스크립트로 기기에 올리기, `iris_control.ps1` 실행

## 받기와 확인

`Iris-EX.apk` 와 `Iris-EX.apk.SHA256`·`Iris-EX.apk.MD5` 가 붙어 있습니다. 빌드 출처 증명 확인:

```bash
gh attestation verify Iris-EX.apk -R delivery-junior/Iris-EX
```
