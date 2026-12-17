# 단풍 문서 및 작업 이력 분류 정책 (`DOCUMENTATION_POLICY_KO.md`)

이 문서는 **단풍(Danpung) 공개 개발 저장소(`Danpung/docs/`)**와 **비공개 동반 볼트(`$DANPUNG_PRIVATE/history/`)** 사이의 엄격한 엔지니어링·법적·프라이버시 분류 경계를 정의하는 공식 기준서입니다.

`$DANPUNG_PRIVATE`는 개발자가 공개 저장소 외부에 지정한 비공개 보관소의 루트를 가리킵니다.

- **핵심 원칙:** 공개 저장소(`Danpung`)는 누구든 단독 클론(standalone clone)만으로 아키텍처를 이해하고, 다른 차종에 포팅하고, 클린룸 호스트 검증과 패키지 조립을 실행할 수 있는 **자족적·익명화된 공개 지식 베이스**를 유지합니다. 반면 세션별 작업 일지, 미배포 내부 반복 이력, 실차 원시 로그 부검, 개인 차량 시험 메모, 로컬 테스트 영수증은 모두 로컬 비공개 동반 볼트(`$DANPUNG_PRIVATE/history/`)에 분리 보관합니다.
- **독립 클론 링크 규칙:** 공개 저장소(`Danpung`) 내부의 모든 Markdown 문서에서는 비공개 볼트 경로를 클릭 가능한 상대 링크가 아니라 인라인 코드(예: `$DANPUNG_PRIVATE/history/`)로만 표기합니다. 비공개 보관소가 없는 외부 클론에서도 깨진 Markdown 링크 `0`건을 보장하기 위함입니다.

---

## 1. 문서·산출물 분류 의사결정 흐름도

```mermaid
flowchart TD
    Start["새 문서 · 로그 · 분석 · 영수증 작성"] --> Sec{"비밀번호 · 서명 패스프레이즈 ·\n실제 계정 토큰 포함 여부?"}
    Sec -->|"예"| Never["절대 기록 금지\n(비공개 보관소 포함 모든 MD/JSON/로그 금지)"]
    Sec -->|"아니오"| Bin{"OEM 순정 바이너리 · 서명 키스토어 ·\n구형 미수리 결함 델타 인가?"}
    Bin -->|"예"| VaultBin["비공개 바이너리 금고 보관\n$DANPUNG_PRIVATE/{stock,keys,withheld}/\n(r5-native-source-plans 포함 · MANIFEST.json 추적 · .gitignore 차단)"]
    Bin -->|"아니오"| Priv{"세션 일지 · 미배포 내부 반복 ·\n실차 원시 로그/증상 · 개발자 모드 명세 ·\n로컬 빌드/시험 영수증인가?"}
    Priv -->|"예"| VaultHist["비공개 작업 이력 보관\n$DANPUNG_PRIVATE/history/\n(sessions / chronicle / reviews-and-diagnosis)"]
    Priv -->|"아니오"| Clean{"3계층 귀속 · 4단계 검증 분리 ·\n익명화 · 클린룸 기준 충족?"}
    Clean -->|"예"| Pub["공개 저장소 반영\nDanpung/docs/ 또는 toolchain/*/README.md"]
    Clean -->|"아니오"| Sanitize["개인/차량 식별자 제거 및\n일반화된 플랫폼 원리로 정제"]
    Sanitize --> Pub
    VaultHist -.->|"일반화 · 익명화 승격\n(제3장 승격 절차)"| Sanitize
```

---

## 2. 카테고리별 배치 기준표 (Routing Table)

### 2.1 공개 저장소 (`Danpung/docs/` 및 공개 루트)

| 카테고리 | 대상 경로 | 포함 기준 | 제외 기준 |
|---|---|---|---|
| **클린룸 아키텍처 · 프로토콜 명세** | [`docs/ARCHITECTURE_KO.md`](ARCHITECTURE_KO.md), [`docs/technical/`](technical/README.md) | Gen5W LivePatch 토폴로지, IPC 스키마(`DCC4`, `ApLease`, 프로퍼티), AA/CP 와이어 프로토콜, 재현 예제(`docs/technical/examples/`) | OEM 전체 역컴파일 소스, 특정 소유자 차량의 타임라인·원시 캡처 덤프 |
| **순정 대비 1:1 시스템 변경 근거** | [`docs/technical/modifications/`](technical/modifications/README.md), [`docs/technical/stock-changes-evidence.md`](technical/stock-changes-evidence.md) | 22개 순정 지문, `[patch.1..13]`(네이티브 5종 `bin/lp-native-porter` + `files/native-porter/` 조각 포터 · 앱 7종 `engine=dex` `files/porter/` 지문 팩[순정 옵코드 0바이트 포함] · `[patch.12]` `featurexml.cfg`)·`[file.1..7]`(선택형 `[file.8]` `libev6aac.so`)·`[prop.1..4]`·`[service.0..3]`(`dp-native-health`·`dp-climate` 포함), 네이티브 5종(`libautoreceiver_infobank.so`·`libiap2session.so`·`libCarPlayCore.so`·`libCarPlayAudio.so`·`libCarPlayUtils.so`)·스말리 훅·패키징 파일별 1:1 공학 근거(설치 ZIP `.lpd` 0개 원칙 포함) | OEM 원본 바이너리 및 구형 미수리 결함 델타(`HELD_DELTA = a3e880b0…`) |
| **일반화된 플랫폼 불변식 · 기각 가설** | [`docs/RESEARCH_KO.md`](RESEARCH_KO.md), [`docs/research/EVOLUTION_AND_INSIGHTS_KO.md`](research/EVOLUTION_AND_INSIGHTS_KO.md) | 익명화된 정량 실험표, 반복 재발을 막는 플랫폼 함정과 기각된 가설의 공학적 결론 | 개별 주행 날짜의 원시 로그 발췌, 차량·휴대전화 식별자, 미정제 디버깅 메모 |
| **공식 배포 사용자 문서 · 안전 모드 · 변경 기록** | [`docs/USER_GUIDE_KO.md`](USER_GUIDE_KO.md), [`docs/INSTALL_AND_SAFEMODE_KO.md`](INSTALL_AND_SAFEMODE_KO.md), [`docs/CHANGELOG_KO.md`](CHANGELOG_KO.md), [`docs/changelogs/`](changelogs/README.md) | `docs/CHANGELOG_KO.md`(직전 릴리스 또는 차량 시험판 → 현행 릴리스 변경 기록) 및 `docs/changelogs/`(이전 릴리스·차량 시험판 구간별 변경 기록 누적 보관), 일반 사용자용 7개 탭 안내, 안전 모드 절차, **메타데이터(EXIF) 제거 및 마스킹이 완료된 스크린샷** | 미배포 내부 스크래치 빌드(`-r1..r7` 중간판) 변경 기록, `DANPUNG-DEV.ini` 개발자 모드 잠금 해제 절차, `dev-*.png` 내부 화면 |
| **서드파티 차종 포팅 · 비공개 보관소 구성 · 클린룸 툴체인 안내** | [`docs/PORTING_KO.md`](PORTING_KO.md), [`docs/PRIVATE_VAULT_SETUP_KO.md`](PRIVATE_VAULT_SETUP_KO.md), [`BUILD_HOSTS_KO.md`](BUILD_HOSTS_KO.md), [`toolchain/README.md`](../toolchain/README.md), [`toolchain/chain/README.md`](../toolchain/chain/README.md), [`docs/VERIFICATION_KO.md`](VERIFICATION_KO.md), [`docs/CONNECTION_CHECK_KO.md`](CONNECTION_CHECK_KO.md) | 새 Gen5W 차종 순정 추출 USB(`packaging/stock-extract/`, `--stock-extract-only`), `$DANPUNG_PRIVATE` 구조·서명 키 발급 가이드, `NEMESIS 1.17.2+` `engine=dex` 지문 팩(`files/porter/`)·17단계 리빌드·호스트 검증·정차/주행 확인표 | 로컬 개발자 머신의 절대 경로, 구형 비공개 워크스페이스 명령, 실제 OEM 바이너리·비밀번호 원문 |

### 2.2 비공개 동반 볼트 (`$DANPUNG_PRIVATE/history/` 및 바이너리 금고)

| 카테고리 | 대상 경로 (비공개 동반 볼트) | 보관 내용 | 공개 승격 가능성 |
|---|---|---|---|
| **연대기 세션 작업 일지** | `$DANPUNG_PRIVATE/history/sessions/YYYY-MM-DD_NNN_<slug>_KO.md` | 에이전트·개발자 세션별 목표, 가설, 수정 파일, 중간 빌드 시도, A/B 체인 영수증, 인수인계 체크리스트 | 발견된 일반 플랫폼 규칙만 제3장 절차로 선별 승격 |
| **미배포 내부 반복 이력 · 사전 이관 연대기** | `$DANPUNG_PRIVATE/history/chronicle/` | Leafia `.03-r8`..`.04-r1` 및 단풍 내부 반복(`0.8.0-r1..r6c`, `0.8.1-r1..r7`, `0.8.2`, `0.8.2-r1/r2`, `0.9.0..0.9.3-r1`, 내부 테스트판 `0.9.4`) 요약·인계 기록 | 공식 공개 릴리스 및 차량 시험판 구간 요약만 `docs/CHANGELOG_KO.md`(직전 → 현행) 및 `docs/changelogs/`(이전 구간 누적 보관)에 반영 |
| **내부 개발자 모드 · 진단 줄 · 로그 v2 명세** | `$DANPUNG_PRIVATE/history/chronicle/internal-specs/` | `DANPUNG-DEV.ini`, `DIAG_LINES_KO.md`, `LOG_V2_SPEC.md`, `FAST_TRACK_KO.md`, `DEV_ENV_KO.md`, `FILE_OWNERSHIP_KO.md`, `IPHONE_SESSION_BLOCK_KO.md`, `STATE_KO.md`, 비공개 Stock Extractor 명세(일반 사용자 보고서 수집은 `DanpungManager` `[기록] → [USB 저장]` 사용) | 일반화된 로그 보안·아키텍처 원리만 `docs/technical/manager-operations.md`에 요약 |
| **실차·벤치 증상 보고 · 원시 로그 부검 · Pi 4 랩 인계** | `$DANPUNG_PRIVATE/history/reviews-and-diagnosis/` | 소유자 차량 주행 증상 메모, 원시 로그 부검 보고서, 62건 통합 런타임 리뷰 원문, Pi 4 순정 홈 실험 인계 | 근본 원인과 재발 방지 불변식만 익명화해 `docs/technical/`·`docs/research/` 승격 |
| **로컬 빌드·릴리스 영수증** | `$DANPUNG_PRIVATE/history/sessions/` (및 `templates/RELEASE_RECEIPT_TEMPLATE_KO.md` 기반 영수증) | 로컬 17단계 클린룸 체인 실행 결과, 설치 ZIP과 비공개 도구의 SHA-256 및 검수 영수증 | 설치 파일의 지문은 주석 태그 본문과 릴리스 첨부 `SHA256SUMS`에, 공용 안전 모드 ON·OFF 지문은 [공용 목록](../artifacts/usb/SHA256SUMS)에 반영 |
| **비공개 바이너리 · 서명키 · 소스 플랜** | `$DANPUNG_PRIVATE/{stock,keys,withheld}/` | V039 4종과 V040 3종의 순정 `/system` 입력(수량은 프로필·볼트 인벤토리 기준), `control-ui.jks`, `signing-password.txt`, `withheld/r5-native-source-plans/`(네이티브 3종 `aa-receiver`·`carplay-core`·`iap2-session` 소스 플랜·`feature.bin` 및 `upstream/tbt-v039.thumb` — `MANIFEST.json` 추적; 구축·추출 방법은 [`PRIVATE_VAULT_SETUP_KO.md`](PRIVATE_VAULT_SETUP_KO.md)) | 순정 바이너리·서명키·비공개 소스 플랜은 영구 비공개 |
| **공식·테스트 릴리스 번들 (`dist/`)** | `$DANPUNG_PRIVATE/dist/` | 내부 빌드 출력, 시험본, 선택적 오프라인 문서, 비공개 자료를 공개 첨부 파일과 분리 보관 | [GitHub 릴리스](PUBLIC_RELEASE_KO.md)에는 Fast·Universal 설치 ZIP과 이 두 파일의 `SHA256SUMS`만 첨부 |

---

### 2.3 GitHub 배포 범위

- `1.0.0-r4`에는 Native 설치 ZIP 한 개와 `SHA256SUMS`를 첨부합니다. 기존 Native 배포본과 그보다 앞선 Fast·Universal 배포본 및 각 지문 목록은 해당 버전에 보존합니다. 주석 태그 본문의 설치본 지문 목록과 릴리스의 `SHA256SUMS`는 파일명과 지문이 모두 일치해야 합니다.
- [README의 공용 안전 모드 USB](../README.md#공용-안전-모드-usb)는 매 릴리스에 첨부하지 않습니다. 빌드가 생성한 안전 모드 ON ZIP과 설치 영수증의 지문은 내부 검증용으로 보존합니다.
- 설치·복구·관리 앱 안내와 변경 기록은 태그별 Markdown 문서를 사용합니다. 오프라인 PDF는 별도로 보관합니다. [순정 파일 전용 Stock Extractor](../README.md#stock-extractor)는 공용 안전 모드 USB와 함께 저장소와 공용 체크섬에서 제공합니다. 비공개 도구와 차량에서 추출한 자료는 공개 배포에서 제외합니다.

---

## 3. 비공개 진단에서 공개 문서로의 승격 규칙 (Promotion Rules)

실차 주행 로그나 벤치 실험에서 중요한 공학적 사실을 발견했을 때는 다음 5단계 절차를 거쳐 **원시 자료는 비공개 볼트에 남기고, 일반화된 지식만 공개 저장소로 승격**합니다.

1. **1차 기록 (비공개):** 증상 재현 조건, 실차 타임스탬프, 원시 로그 발췌, 사진/캡처 대조, 중간 가설과 실패 시도는 먼저 `$DANPUNG_PRIVATE/history/reviews-and-diagnosis/` 또는 `$DANPUNG_PRIVATE/history/sessions/`에 빠짐없이 기록합니다.
2. **추상화 및 익명화 (Sanitization):**
   - 특정 날짜의 소유자 차량 주행 서사, 타임스탬프, VIN, MAC 주소, Wi-Fi SSID/PSK, 휴대전화·블루투스 기기명, 로컬 머신 절대 경로를 완전히 제거합니다.
   - 미배포 내부 빌드 번호(`0.8.1-r4` 등) 대신 **플랫폼 버전(`Gen5W V039 / Android 4.4.2`)**과 **기술적 메커니즘(예: `LocalSocketImpl.accept()` FD 누수, `ro.protocol.version=14` 제약)** 중심으로 서술합니다.
3. **3계층 귀속 및 4단계 검증 분리 확인:**
   - 현상과 수정이 **순정(Stock)** / **상류(Upstream)** / **단풍(Danpung)** 중 어느 계층인지 명시합니다.
   - 근거 수준을 **① PC 호스트·합성 입력**, **② 펌웨어 지문·델타 복원**, **③ 정차 헤드유닛 실행**, **④ 실제 주행·계기판 확인**으로 엄격히 분리합니다.
4. **공개 문서 대상별 배치:**
   - 와이어 프로토콜·상태 머신·IPC·동작 원리 → [`docs/technical/`](technical/README.md) 해당 주제 문서
   - 신규/변경된 시스템 패치 사이트·훅·스크립트 1:1 근거 → [`docs/technical/modifications/`](technical/modifications/README.md) (+ `tests/porting/test_modification_rationale_coverage.py` 통과)
   - 정량 실험·대조군 측정표 → [`docs/RESEARCH_KO.md`](RESEARCH_KO.md)
   - 플랫폼 함정·기각된 가설의 교훈 → [`docs/research/EVOLUTION_AND_INSIGHTS_KO.md`](research/EVOLUTION_AND_INSIGHTS_KO.md)
   - 재발 금지 개발 가드레일 → [`AGENTS.md`](../AGENTS.md) 4장
   - 공식 배포판·차량 시험판 사용자 가시 변화 → [`docs/CHANGELOG_KO.md`](CHANGELOG_KO.md)(직전 릴리스 또는 차량 시험판 → 현행 릴리스; 새 릴리스 발행 시 직전 본문을 [`docs/changelogs/`](changelogs/README.md)로 이관 보관) 및 [`docs/USER_GUIDE_KO.md`](USER_GUIDE_KO.md)
5. **역방향 추적 기록 (비공개 측에만):** 비공개 진단/세션 문서 하단의 **"공개 문서 승격 여부"** 칸에 반영된 공개 파일 경로와 커밋 해시를 남깁니다. 공개 문서에는 비공개 파일로 향하는 클릭 링크를 달지 않습니다.

---

## 4. 절대 금지선 (Hard Redlines)

### 4.1 공개 저장소 (`Danpung`) 절대 반입 금지

아래 항목은 어떤 브랜치·문서·테스트 픽스처·커밋에도 포함할 수 없습니다.

1. **OEM 저작권 바이너리 및 전체 역컴파일 소스:** `.apk`, `.odex`, `.so`, `.jar` 원본 및 OEM 앱/프레임워크 전체 역컴파일 코드(반면 `NEMESIS 1.17.2+` `engine=dex`용 `files/porter/` 지문 팩은 `package_format.validate_porter_fp_zip()`이 순정 옵코드·바이너리 `0`바이트를 보증하므로 클린룸 배포 대상에 포함).
2. **구형 미수리 결함 델타 (`HELD_DELTA = a3e880b0…`):** 상위 TLV 경계 검사가 빠져 있던 구형 결함 `libiap2session.tbt.lpd` (`a3e880b064627b9b31656a9a0daa8829c80e3be04880103ce8adc50bf60eb5b3`)는 `tools/vehicle_port.py` `HELD_DELTAS`로 영구 차단하며 공개 저장소에 재유입하지 않습니다.
3. **서명 키스토어 및 암호화 비밀키:** `*.jks`, `*.keystore`, `*.pk8`, `*.pem`, 개인키 백업.
4. **개인·차량·로컬 환경 식별 정보:** 차량 VIN, 실제 MAC 주소, 휴대전화·블루투스 기기명, Wi-Fi SSID/PSK, 사용자 계정·위치·실차 주행 경로, 개발자 PC의 사용자 홈·구형 워크스페이스 절대 경로.
5. **내부 개발자 모드 안내 및 미배포 스크래치 이력:** `DANPUNG-DEV.ini` 잠금 해제 안내, `dev-*.png` 스크린샷, 미배포 내부 빌드(`-r1..r7`)의 중간 시도 일지.
6. **서드파티 상용 앱 내부 심볼 및 비정제 스크린샷:** 난독화된 상용 스마트폰 APK의 내부 클래스명·파일 경로, EXIF 메타데이터 미제거 또는 개인 정보 미마스킹 사진·스크린샷.

### 4.2 비공개 보관소를 포함한 모든 문서·JSON·로그 파일 절대 기록 금지

비공개 동반 볼트(`$DANPUNG_PRIVATE/`)라도 다음 비밀 정보는 **어떠한 Markdown, JSON, 스크립트, 터미널 로그, 커밋 메시지에도 평문 또는 해시 형태로 절대 기록하지 않습니다.**

1. **`keys/danpung-control/signing-password.txt`의 실제 내용 및 그 해시값:** 서명 도구 실행 시 파일 경로로만 전달하며, `MANIFEST.json` 등에는 존재 여부와 `"secret_redacted": true`만 기록합니다.
2. **소유자·개발자의 실제 계정 비밀번호, API 키, 인증 토큰, SSH 개인키.**
3. **비공개 볼트의 공개 원격 푸시 행위:** 비공개 보관소는 설령 `history/*.md` 버전 관리를 위해 로컬 전용 Git 저장소를 초기화하더라도 공개 원격 저장소(`remote`)를 연결하거나 `git push`하지 않습니다. 또한 `$DANPUNG_PRIVATE/.gitignore`는 `stock/`, `keys/`, `withheld/`, `dist/`, `*.jks`, `signing-password.txt`, `*.lpd`, `*.odex`, `*.apk`, `*.so`, `*.zip`을 항상 명시적으로 차단합니다.

---

## 5. AI 에이전트 및 개발자 세션 운영 수칙

1. **세션 시작 시:**
   - 공개 저장소 루트의 [`AGENTS.md`](../AGENTS.md)를 먼저 읽고 작업 영역의 기술 문서와 검증 명령을 확인합니다.
   - 로컬에 `$DANPUNG_PRIVATE/history/`가 존재하면 그 아래 `sop/ORCHESTRATION_SOP_KO.md`와 `README_KO.md`를 먼저 읽습니다. `CURRENT_STATUS_KO.md`, `sop/BUILD_ENVIRONMENT_KO.md`, `sessions/`의 최신 시험과 정식 일지를 대조해 미해결 과제와 영수증을 인수합니다. 공개 [호스트 안내](BUILD_HOSTS_KO.md)에는 OS별 탐색 규칙과 재현 절차를, 개인별 캐시 위치와 장애 이력은 비공개 환경 문서에 기록합니다.
2. **작업 중 및 종료 시:**
   - 코드·공개 문서 수정 결과는 `Danpung`에 반영하고, 세션별 의사결정·중간 시도·로컬 체인 영수증·다음 할 일은 `$DANPUNG_PRIVATE/history/templates/SESSION_WORKLOG_TEMPLATE_KO.md` 형식으로 `$DANPUNG_PRIVATE/history/sessions/YYYY-MM-DD_NNN_<slug>_KO.md`에 기록합니다.
   - 실차·벤치 로그 분석 결과는 `$DANPUNG_PRIVATE/history/templates/VEHICLE_DIAGNOSIS_TEMPLATE_KO.md`를 사용해 `$DANPUNG_PRIVATE/history/reviews-and-diagnosis/YYYY-MM-DD_<topic>_KO.md`에 누적합니다.
   - 완성 `Install.zip` 빌드·배포 영수증은 `$DANPUNG_PRIVATE/history/templates/RELEASE_RECEIPT_TEMPLATE_KO.md`를 사용해 기록합니다.
3. **공개 저장소 위생 점검:**
   - 모든 텍스트 파일은 **LF(`\n`) 전용 · UTF-8(BOM 없음)** 을 유지합니다.
   - Python 명령은 항상 `python -B`로 실행해 `__pycache__`/`.pyc`를 남기지 않습니다.
   - 공개 저장소 내 모든 상대 Markdown 링크가 유효하고(`$DANPUNG_PRIVATE/...` 클릭 링크 `0`건), 로컬 경로·개인 식별자·비밀번호 유출이 `0`건인지 확인합니다.
