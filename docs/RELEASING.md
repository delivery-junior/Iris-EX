# 릴리스 내는 법

릴리스는 **태그를 push 하면 워크플로가 초안(draft)을 만들고, 저장소 관리자가 직접 공개**합니다.
워크플로는 공개 버튼을 누르지 않습니다.

## 순서

1. **버전 올리기 PR.** 한 PR 에 아래를 같이 넣습니다.
   - `app/src/main/java/party/qwer/iris/ex/ExServer.kt` 의 `ExVersion.VERSION` (예: `"0.2.0"`).
     태그와 다르면 워크플로가 멈춥니다.
   - 릴리스 노트 `docs/releases/ex-v<버전>.md`. 없거나 비어 있으면 워크플로가 멈춥니다. 쉬운 한국어로 쓰고 맨 위에
     짧은 영어 요약을 둡니다. 바뀐 것, 새 엔드포인트·환경변수, 달라지는 동작, 기기 검증이 안 된 것, 기준 upstream
     커밋을 적습니다. 이 파일 뒤에 GitHub 가 만든 PR 목록이 저절로 붙습니다.
   - `iris_control`·`iris_control.ps1`·`iris_control_termux` 의 `IRIS_APK_URL` 기본값과 README "빠르게 써 보기"
     의 태그를 새 태그로. **이 주소는 릴리스를 공개한 뒤에야 열립니다**(그 전에는 404). 그래서 main 에 합친 뒤
     공개하기 전까지는 `install` 이 실패합니다. 그 사이에는 `IRIS_APK_URL` 로 이전 판 주소를 주거나, 합치고 바로
     태그를 push 해 공개까지 짧게 끝냅니다.
2. **합치기.** 리뷰를 받고 main 에 합칩니다.
3. **태그 push.** 합친 main 커밋에 태그를 붙입니다. 태그는 `ex-v` 로 시작합니다(upstream 의 `v0.36` 같은 태그와
   섞이지 않게).

   ```bash
   git fetch origin && git checkout origin/main
   git tag ex-v0.2.0
   git push origin ex-v0.2.0
   ```

4. **워크플로가 초안을 만듭니다** (`.github/workflows/release.yml`). 태그·`VERSION` 확인 → 릴리스 노트 확인 →
   단위 테스트·APK 빌드 → 체크섬(SHA256·MD5) → 빌드 출처 증명(attestation) → **초안 + 미리 보기(pre-release)**
   릴리스에 `Iris-EX.apk`·`.SHA256`·`.MD5` 를 올립니다.
5. **관리자가 공개합니다.** 릴리스 화면에서 초안을 열어 본문과 파일을 확인하고 "Publish release" 를 누릅니다.
   기기 검증이 끝난 판이면 이때 "Set as a pre-release" 를 풀어 정식 릴리스로 냅니다.
6. **Iris-Box 의 고정 판 올리기.** Iris-Box 도 `releases/latest` 대신 판을 고정해 받으므로, 공개한 뒤 Iris-Box 에서
   APK 주소와 체크섬을 새 태그로 올리는 PR 을 냅니다.

## 왜 이렇게 하나

- `releases/latest/download/…` 를 쓰지 않는 까닭: 미리 보기(pre-release)는 `latest` 로 잡히지 않아 404 가 납니다.
  그래서 스크립트와 Iris-Box 가 태그를 고정합니다.
- 초안으로 만드는 까닭: 공개는 되돌리기 어렵고(받아 간 사람이 생김), 본문·파일을 사람이 한 번 보고 내기 위해서입니다.

## `app/build.gradle.kts` 의 `versionName`/`versionCode` 는 올리지 않습니다

`versionName = "1.0"`, `versionCode = 1` 은 upstream 값 그대로 둡니다.

- `app/build.gradle.kts` 는 upstream 파일이라 고치면 연결 지점이 하나 늘고, upstream 이 이 줄을 바꿀 때마다
  충돌합니다 ([UPSTREAM](UPSTREAM.md) 규칙 2).
- Iris 는 앱으로 설치하지 않고 `app_process` 로 APK 를 실행하므로 안드로이드가 이 값을 쓰지 않습니다.
- Iris-EX 의 버전은 `ExVersion.VERSION` 하나이고, `/ex/info` 의 `version` 과 태그가 이 값을 따릅니다.
