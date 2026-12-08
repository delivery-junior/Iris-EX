이번 판에서 고친 것은 아직 실제 카카오톡에서 돌려 보지 않았습니다. 단위 테스트와 CI 의 APK 빌드로만 확인했으니,
운영 기기에 올리기 전에 시험 기기에서 먼저 확인하세요. 확인이 남은 항목은 아래 "실기에서 확인하지 않은 것"에 적었습니다.

> **English summary.** Iris-EX 0.3.1 is a fix release. If the daemon started before KakaoTalk was logged in, it
> could not find the bot account id and stayed that way until it was restarted, so values decrypted with the account
> key (nicknames, open chat members) came out broken. Iris-EX now keeps looking for the id after startup (every 3 s,
> doubling up to 60 s, or sooner when the KakaoTalk databases change) and uses it from the next poll once found. It
> also notices a login to a different account. `/ex/info` gains `bot_id_resolved` and a `bot_id_lookup` section, and
> `bot_id_resolved` in `/process-status` now turns `true` without a restart. Messages delivered before the id was found
> are not sent again. Existing endpoints and frames are unchanged. This has been checked by unit tests only, not on a
> real logged-in KakaoTalk.

## 무엇이 바뀌었나

### 로그인 뒤에도 봇 계정 ID 를 찾습니다 (#26)

카카오톡에 **로그인하기 전에** Iris-EX 가 뜨면 봇 계정 ID 를 찾지 못했고, 데몬을 다시 띄울 때까지 그대로였습니다.
메시지 본문은 보낸 사람 ID 로 풀지만 닉네임·오픈채팅 멤버 같은 값은 봇 계정 ID 로 풀기 때문에, 그동안 이런 값이 모두
깨져 나왔습니다. 원본 Iris 는 데몬을 띄울 때 한 번만 찾기 때문이고, 카카오톡 DB 폴더가 생기자마자 데몬을 띄우는
설치 방식에서 특히 잘 일어났습니다.

- **찾을 때까지 다시 찾습니다.** DB 를 읽기 직전마다 확인해 3초에서 시작해 두 배씩, 최대 60초 간격으로 다시 찾습니다.
  카카오톡 DB 파일이 바뀌면(로그인·동기화) 간격과 상관없이 3초만 지나도 찾습니다.
- **찾으면 바로 씁니다.** 설정에 저장하고, 그다음 읽기부터 맞는 값으로 풉니다. 데몬을 다시 띄우지 않아도 됩니다.
- **다른 계정으로 다시 로그인한 것도 알아챕니다.** 찾은 뒤에도 복호화 실패가 늘거나 카카오톡이 다시 뜨면 다시
  찾고, ID 가 바뀌었으면 새 ID 로 바꾸고 답장에 쓰는 값(`recipient_id`)도 다시 읽습니다.
- 못 찾았다고 저장된 값을 0 으로 되돌리지 않습니다.
- 로그에는 ID 를 남기지 않습니다. 못 찾는 동안은 1·2·4·8… 번째 시도에만 한 줄 남깁니다.
- 기동 로그의 `Configurable{… botId=… (unresolved!) …}` 는 DB 에서 찾기 전에 찍히는 원본 Iris 의 줄이라 값이 있어도
  늘 `(unresolved!)` 로 나옵니다. 실제 결과는 그 뒤의 `BotIdState: bot id confirmed …`
  (또는 `… unresolved at start …`) 줄을 보세요.

### 문서 (#25)

README 의 "상태" 절 첫머리를 "정식 판으로 내고 있지만 아직 모든 기능을 실제 환경에서 검증하지는 못했다" 로
고쳤습니다(#25). 이 판에서는 README 와 설치 스크립트의 받는 주소를 `ex-v0.3.1` 로 올리고, 단위 테스트로만 확인한
항목에 봇 계정 ID 다시 찾기를 더했습니다.

### upstream

0.3.0 이후 새로 합친 upstream 변경은 없습니다. 기준 upstream 커밋은 0.3.0 과 같은 `dolidolih/Iris@e63ddd6` 입니다.
원본 파일에는 연결 지점 한 줄(`DBObserver.kt` 의 폴링 태스크, `// [EX]`)만 더했고
[docs/UPSTREAM.md](https://github.com/delivery-junior/Iris-EX/blob/ex-v0.3.1/docs/UPSTREAM.md) 표에 적었습니다.

## 상태 확인

토큰이 필요한 `/ex/info` 에 필드가 늘었습니다.

| 필드 | 뜻 |
|---|---|
| `bot_id_resolved` | 봇 계정 ID 를 찾았는가. `false` 인 동안은 "카카오톡 로그인 뒤 준비 중"으로 보면 됩니다 |
| `bot_id_lookup` | 다시 찾은 횟수, 마지막 시각과 이유, 마지막 오류, 다음 확인 시각, 찾은 시각, 계정이 바뀐 횟수 |

`/process-status` 의 기존 `bot_id_resolved` 도 같은 값이라, 이제 데몬을 다시 띄우지 않아도 `true` 로 바뀝니다.
`/healthz?deep=1` 은 바꾸지 않았습니다(보내는 길의 상태만 봅니다).

자세한 형식은 [docs/API.md 의 `GET /ex/info`](https://github.com/delivery-junior/Iris-EX/blob/ex-v0.3.1/docs/API.md#get-exinfo-ex)
를 보세요.

새 엔드포인트와 새 환경변수는 없습니다.

## 알아 둘 점

- ID 를 찾기 전에 들어온 메시지는 그때의 값으로 이미 `/ws`·webhook 에 보냈으므로 **다시 보내지 않습니다**(중복 전송을
  막기 위해서). `/query`·`/chat` 처럼 읽을 때 푸는 경로는 찾은 뒤부터 맞는 값을 줍니다.
- ID 는 봇 계정이 보낸 메시지에서 찾습니다. 로그인했어도 그 계정이 보낸 메시지가 DB 에 하나도 없으면 계속
  `false` 입니다(원본 Iris 와 같음). 봇 계정으로 메시지를 하나 보내면 찾습니다.
- 로그아웃 뒤 다시 로그인할 때 카카오톡이 DB 파일을 새로 만들면, 원본 Iris 가 붙여 둔 DB 연결이 옛 파일을 볼 수
  있습니다. 이 판에서는 고치지 않았습니다. 그런 경우에는 데몬을 다시 띄우세요.

## 호환성

기존 API 와 프레임은 그대로입니다.

- `/ex/info` 에는 필드만 늘었습니다. 기존 필드의 뜻과 형식은 같습니다.
- `/ws`·webhook 프레임, 설정·토큰·작업 폴더 형식은 바뀌지 않았습니다.

## 올리는 법

- 같은 APK 를 바꿔 끼우면 됩니다. 설정·토큰·작업 폴더는 그대로 씁니다.
- 설치 스크립트(`iris_control`·`iris_control.ps1`·`iris_control_termux`)의 `install` 은 이제 이 릴리스(`ex-v0.3.1`)의
  APK 를 받습니다. 다른 APK 를 쓰려면 전처럼 환경변수 `IRIS_APK_URL` 을 줍니다.

## 실기에서 확인하지 않은 것

아래는 단위 테스트로만 확인했습니다. 로그인한 진짜 카카오톡에서 확인할 것이 남아 있습니다
([VERIFICATION](https://github.com/delivery-junior/Iris-EX/blob/ex-v0.3.1/docs/VERIFICATION.md)).

- 로그인 전에 데몬을 띄운 뒤 로그인하면, 다시 띄우지 않고 `bot_id_resolved` 가 `true` 가 되고 닉네임이 제대로 풀리는지
- 다른 계정으로 다시 로그인했을 때 새 ID 로 바뀌는지
- 다시 찾기가 폴링 스레드와 카카오톡 상태 스레드에서 같은 DB 연결을 써도 문제가 없는지
- 0.3.0·0.2.0 에서 남은 항목(전체 방 목록·멤버 역할, 닉네임 변경 이벤트, 대시보드, 보낸 결과 확인, 답장 값 다시
  읽기, 카카오톡 상태 기록, 로그 파일, 설치 스크립트)도 그대로 남아 있습니다

## 받기와 확인

`Iris-EX.apk` 와 `Iris-EX.apk.SHA256`·`Iris-EX.apk.MD5` 가 붙어 있습니다. 빌드 출처 증명 확인:

```bash
gh attestation verify Iris-EX.apk -R delivery-junior/Iris-EX
```
