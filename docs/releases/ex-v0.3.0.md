이번 판에 더한 기능은 아직 실제 카카오톡에서 돌려 보지 않았습니다. 단위 테스트와 CI 의 APK 빌드로만 확인했으니,
운영 기기에 올리기 전에 시험 기기에서 먼저 확인하세요. 확인이 남은 항목은 아래 "실기에서 확인하지 않은 것"에 적었습니다.

> **English summary.** Iris-EX 0.3.0 adds two opt-in read features and a better dashboard. `GET /rooms?all=true`
> lists every room, including quiet ones, in pages (`cursor`, `next_cursor`, `has_more`) with `type` and
> `member_count`. `GET /room/{id}/members?roles=true` adds a `role` (`HOST` / `MANAGER` / `NORMAL` / `BOT` /
> `UNKNOWN`, or `null`) to each member of an open chat. Nickname change events (`member_profile_changed` frames on
> `/ws` and the webhook) are **off by default**; turn them on with `POST /config/memberevents {"enable":true}`.
> The built-in dashboard now shows text-reply health, KakaoTalk state and daemon logs from `/ex/logs`, and follows
> each sent message to `delivered` / `timeout` / `failed`. Existing endpoints and frames are unchanged unless you
> pass the new parameters or turn the events on. None of the new features have been verified on a real device yet.

## 무엇이 바뀌었나

### 전체 방 목록과 멤버 역할 (#9)

- **`GET /rooms?all=true`** — 한동안 대화가 없던 방까지 모든 방을 방 ID 순으로 페이지에 나눠 줍니다.
  - `limit`(1~100, 기본 30)과 `cursor`(앞 페이지의 `next_cursor`)로 넘깁니다. `has_more` 가 `false` 가 될 때까지 부르면
    끝까지 읽습니다.
  - 방마다 기존 `id`·`name`·`updated_at` 에 `type`(`DirectChat`·`MultiChat`·`MemoChat`·`OM`·`OD` 등)과
    `member_count` 가 붙습니다.
  - `cursor` 가 숫자가 아니면 400 입니다.
- **`GET /room/{id}/members?roles=true`** — 오픈채팅 멤버마다 `role` 을 붙입니다.
  - `HOST`(방장), `MANAGER`(부방장), `NORMAL`(일반), `BOT`(오픈채팅 봇), `UNKNOWN`(그 밖의 값) 가운데 하나입니다.
  - 오픈채팅이 아니거나 역할을 읽지 못하면 `null` 입니다.
  - 값의 대응은 node-iris `User.getType()`·irispy-client 와 같습니다.

자세한 형식은 [docs/API.md 의 `GET /rooms`](https://github.com/delivery-junior/Iris-EX/blob/ex-v0.3.0/docs/API.md#get-rooms)
와 [`GET /room/{id}/members`](https://github.com/delivery-junior/Iris-EX/blob/ex-v0.3.0/docs/API.md#get-roomidmembers)
를 보세요.

### 닉네임 변경 이벤트 (#8)

오픈채팅 멤버가 닉네임을 바꾸면 `/ws` 와 webhook 에 `member_profile_changed` 프레임을 보냅니다. 지금까지는 봇이
`/query` 로 멤버 테이블을 주기적으로 읽어 직접 비교해야 했습니다.

**기본은 꺼져 있습니다.** 켜려면 토큰을 붙여 아래처럼 보냅니다.

```bash
curl -X POST -H "Authorization: Bearer <토큰>" -H "Content-Type: application/json" \
     -d '{"enable":true}' http://<기기 IP>:3000/config/memberevents
```

- 끌 때는 `{"enable":false}` 를 보냅니다. 값은 `<작업 폴더>/member_events` 에 저장되어 다시 시작해도 그대로입니다.
- 켜졌는지, 지켜보는 멤버 수, 보낸 이벤트 수, 마지막으로 읽은 시각, 오류는 `/ex/info` 의 `member_events` 에서 봅니다.
- 켜 두면 `IRIS_MEMBER_EVENTS_MS`(기본 3000ms, 최소 500ms)마다 멤버 테이블을 한 번 읽습니다. 꺼 두면 DB 를 더
  읽지 않습니다.

```jsonc
{ "event": "member_profile_changed", "room": "…", "chat_id": "…", "user_id": "…",
  "changes": { "nickname": { "from": "…", "to": "…" } }, "detected_at_ms": 1796551234567 }
```

알아 둘 점:

- 오픈채팅 멤버만 봅니다. 일반 단톡방과 1:1 의 이름 변경은 알리지 않습니다.
- 켠 직후와 데몬을 다시 시작한 직후의 첫 읽기는 기준만 잡습니다. 꺼져 있던 동안의 변경은 알리지 않습니다.
- 새로 들어온 사람, 이름이 비었거나 복호화하지 못한 경우는 보내지 않습니다. 프로필 사진 변경은 넣지 않았습니다.
- 닉네임은 로그에 남기지 않습니다.
- 이 프레임에는 채팅 프레임의 `msg`·`json` 이 없습니다. node-iris 는 이런 프레임을 무시하지만, 다른 클라이언트는
  `json` 이 늘 있다고 가정할 수 있으니 **켜기 전에 쓰는 클라이언트를 확인하세요.**

자세한 내용은 [docs/API.md 의 "닉네임 변경 이벤트"](https://github.com/delivery-junior/Iris-EX/blob/ex-v0.3.0/docs/API.md#닉네임-변경-이벤트-ex)
에 있습니다.

### 대시보드 (#22)

`/dashboard` 에서 텍스트 답장이 실제로 나가는지 바로 볼 수 있습니다. 0.2.0 에 들어간 API 만 씁니다.

- 텍스트 답장이 멈추면(`degraded`) 맨 위 요약이 "텍스트 답장이 나가지 않고 있습니다"로 바뀝니다.
- **답장 전송** 구역이 생겼습니다.
  - 보내는 길(텍스트·미디어)마다 상태, 마지막으로 확인된 전송, 연속 실패, 마지막 오류, `/healthz?deep=1` 결과를 보여 줍니다.
  - 카카오톡 버전·실행 여부와, 답장에 쓰는 값을 다시 읽은 기록을 보여 줍니다. "지금 다시 읽기" 버튼도 있습니다.
- 메시지를 보내면 `delivered`·`timeout`·`failed` 가운데 어떻게 끝났는지 알려 줍니다(최대 90초까지 기다림).
- "데몬 로그" 탭이 `/ex/logs` 를 읽습니다. 비밀 값과 메시지 본문은 데몬이 가린 그대로 나옵니다.
- 한글이 고정폭 글꼴 자리에서도 깨지지 않게 한글 글꼴을 대체 글꼴로 넣었습니다.

### 문서 (#19, #20)

README 를 실제 대시보드 화면 중심으로 다시 쓰고 헤더 이미지를 새로 그렸습니다.

### upstream

0.2.0 이후 새로 합친 upstream 변경은 없습니다. 기준 upstream 커밋은 0.2.0 과 같은 `dolidolih/Iris@e63ddd6` 입니다.

## 새 엔드포인트·매개변수

모두 토큰이 필요합니다.

| 경로 | 하는 일 |
|---|---|
| `GET /rooms?all=true&limit=&cursor=` | 모든 방을 페이지로 (`type`·`member_count` 포함) |
| `GET /room/{id}/members?roles=true` | 멤버마다 오픈채팅 역할 `role` |
| `POST /config/memberevents` | 닉네임 변경 이벤트 켜기·끄기 (`{"enable":true}`) |

`/ex/info` 에는 `member_events` 구역이 늘었습니다.

## 새 환경변수

| 이름 | 기본값 | 뜻 |
|---|---|---|
| `IRIS_MEMBER_EVENTS_MS` | `3000` | 닉네임 변경 이벤트를 켰을 때 멤버 테이블을 읽는 간격(ms, 최소 500) |

## 호환성

기존 API 와 프레임은 그대로입니다.

- `/rooms` 에 `all` 을, `/room/{id}/members` 에 `roles` 를 붙이지 않으면 응답이 0.2.0 과 같습니다.
- 닉네임 변경 이벤트를 켜지 않으면 `/ws`·webhook 프레임이 0.2.0 과 같습니다. 켜면 `msg`·`json` 이 없는 프레임이
  하나 더 생깁니다(위 "알아 둘 점").
- 설정·토큰·작업 폴더 형식은 바뀌지 않았습니다.

## 올리는 법

- 같은 APK 를 바꿔 끼우면 됩니다. 설정·토큰·작업 폴더는 그대로 씁니다.
- 설치 스크립트(`iris_control`·`iris_control.ps1`·`iris_control_termux`)의 `install` 은 이제 이 릴리스(`ex-v0.3.0`)의
  APK 를 받습니다. 다른 APK 를 쓰려면 전처럼 환경변수 `IRIS_APK_URL` 을 줍니다.
- node-iris 에서 닉네임 변경 이벤트를 이벤트로 받는 기능은 아직 없습니다
  ([delivery-junior/node-iris#41](https://github.com/delivery-junior/node-iris/issues/41)).

## 실기에서 확인하지 않은 것

아래는 단위 테스트와 실제 스키마로 만든 SQLite 로만 확인했습니다. 로그인한 진짜 카카오톡에서 확인할 것이 남아
있습니다 ([VERIFICATION](https://github.com/delivery-junior/Iris-EX/blob/ex-v0.3.0/docs/VERIFICATION.md)).

- 전체 방 목록: `?all=true` 가 대화가 없는 방까지 다 담는지, 실제 `type` 값, `member_count` 에 봇 자신이 들어가는지
- 멤버 역할: `open_chat_member.link_member_type` 열이 있는지, 방장·부방장 값이 맞는지
- 닉네임 변경 이벤트: 닉네임을 바꾸면 `open_chat_member.nickname` 이 바뀌고 간격 안에 프레임이 오는지, 같은 이름이면
  암호문도 같은지, 멤버가 많은 계정에서 한 번 읽는 데 걸리는 시간
- 대시보드: 실제 데몬에 붙여 열어 보지 않았습니다(예시 응답으로만 화면 확인)
- 0.2.0 에서 남은 항목(보낸 결과 확인, 답장 값 다시 읽기, 카카오톡 상태 기록, 로그 파일, 설치 스크립트)도 그대로
  남아 있습니다

## 받기와 확인

`Iris-EX.apk` 와 `Iris-EX.apk.SHA256`·`Iris-EX.apk.MD5` 가 붙어 있습니다. 빌드 출처 증명 확인:

```bash
gh attestation verify Iris-EX.apk -R delivery-junior/Iris-EX
```
