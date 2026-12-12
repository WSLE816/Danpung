# 단풍 0.9.7-r6 설치 · 업그레이드 및 안전 모드 안내서

단풍의 첫 GitHub 공개판 **0.9.7-r6**은 국내형 Gen5W용입니다. 설치하려면 **NEMESIS 1.17.2 이상**이 필요합니다. 설치 후 NEMESIS에는 `0.9.7.6`으로 표시되며 관리 앱 버전은 36입니다.

**Releases → v0.9.7-r6 → Assets**에서 아래 설치 ZIP 중 하나와 `SHA256SUMS`를 받으세요. [차종별 펌웨어 표기](#23-지원-차량-안내)와 [설치 파일 확인 방법](PUBLIC_RELEASE_KO.md)을 참고하세요.

| 대상 | 설치 파일 |
|---|---|
| 공식 7개 조합 · 아이오닉 5, 캐스퍼, 투싼 하이브리드의 V039·V040 또는 아이오닉 6(2023)의 V039 | `Danpung_0.9.7-r6_Fast_Install.zip` |
| 그 밖의 국내형 Gen5W V039 이상 호환 후보 | `Danpung_0.9.7-r6_Universal_Install.zip` |

Universal은 기기에서 호환성을 확인하며 설치에 최대 15분이 걸릴 수 있습니다. 미등록 조합은 설치가 거부되거나 기능이 제한될 수 있습니다. 새로 설치하면 개발 모드, CarPlay 공조·테마, 로그 기록이 꺼져 있습니다. [변경 기록](CHANGELOG_KO.md)

> [!IMPORTANT]
> 공식 7개 조합은 PC와 순정 파일 복원 단계까지 확인했습니다. **0.9.7-r6의 정차·주행 시험은 전 차종에서 대기 중입니다.** [검증 범위](VERIFICATION_KO.md)
>
> **설치 전에 [공용 안전 모드 USB](../README.md#공용-안전-모드-usb)와 [복구 한계](#74-복구-한계-필수-숙지)를 확인하세요.** NEMESIS가 USB를 처리하지 못하면 비상 USB도 실행되지 않습니다.

---

## 1. 내 차 상태에 맞는 설치 경로 찾기

현재 차량 상태에 따라 아래 **4개 경로** 중 하나를 선택해 진행하세요.

| 현재 차량 상태 | 이동할 경로 | 순정 복구 필요? | 핵심 요약 |
|---|---|---|---|
| **기존 LivePatch 단풍 `0.9.3-r2 ~ 0.9.7-r5`** 사용 차량 | **바로 덮어쓰기** ([경로 B 2단계](#경로-b-단풍-미설치-순정-차량)) | **불필요** | `NEMESIS 1.17.2`+ 및 1회 재부팅 확인 → `0.9.7-r6` 바로 덮어쓰기 설치 *(같은 `0.9.7.6` 초기 시험본 사용 차량은 설치 후 `[패치 다시 빌드]` 권장)* |
| **기존 구형 단풍 `0.8.0-r6c`** (또는 `0.8.0` 계열) 사용 차량 | **[경로 A](#경로-a-기존-단풍-080-r6c-사용-차량)** | **필수 (1회)** | 1회 순정 복원 → `NEMESIS 1.17.2`+ 및 1회 재부팅 → `0.9.7-r6` 설치 |
| **단풍 미설치 순정 차량** (최초 설치) | **[경로 B](#경로-b-단풍-미설치-순정-차량)** | 불필요 | `NEMESIS 1.17.2`+ 및 1회 재부팅 → USB Wi-Fi 준비 → `0.9.7-r6` 설치 |
| **구형 Leafia 국내판** 사용 차량 | **[경로 C](#경로-c-구형-leafia-국내판-사용-차량)** | **필수 (1회)** | 기존 Leafia 순정 복원 → 경로 B 진행 |
| **기존에 여러 패키지를 깔아 두었거나 무엇이 설치되어 있는지 잘 모르는 차량** | **[경로 D](#경로-d-기존-설치-패키지를-잘-모르거나-모두-정리하고-새로-설치할-때)** | **권장 (일괄 정리)** | `My Packages`에서 기존 패키지 일괄 삭제(NEMESIS 유지) → `NEMESIS 1.17.2`+ 및 1회 재부팅 → `0.9.7-r6` 설치 |

> *참고:* LivePatch 기반 버전(`0.9.3-r2` 이상 / 현행 `0.9.7-r6`)을 설치한 이후부터는 차후 새 정식 버전이 나왔을 때 순정 복구 없이 바로 덮어쓰기 업데이트가 가능합니다. `Fast`, `Universal`, 시험용 `NEEV V040 Fast`/`NEEV Fast`/`NEEV+AX1 Fast`는 모두 동일한 `id=danpung`을 사용하므로 필요 시 한쪽에서 다른 쪽으로 덮어쓰기 전환할 수 있습니다.

---

## 2. 설치 전 확인 사항

### 2.1 `NEMESIS 1.17.2`의 LivePatch란 무엇이며 왜 `1.17.2` 이상 + 1회 재부팅이 필수인가요?

- **LivePatch(라이브패치)란?** 기존 방식의 패키지들은 차량의 순정 `/system` 파티션을 직접 덮어썼기 때문에, 여러 패키지가 같은 시스템 파일을 건드리면 서로 충돌하거나 순정 상태로 되돌리기가 번거로웠습니다. 반면 **NEMESIS `1.17.2`의 LivePatch**는 순정 `/system` 원본 파일을 **단 한 바이트도 수정하지 않고 그대로 보존**한 채, 별도 데이터 공간(`/data`)에 수정본을 만들어 부팅할 때 순정 파일 위에 읽기 전용으로 얹어(마운트) 실행하는 안전한 오버레이 방식입니다.
- **왜 꼭 `NEMESIS 1.17.2` 이상이어야 하나요?** 단풍 `0.9.7-r6`은 **`NEMESIS 1.17.2`** `version=1.3` 하이브리드 LivePatch(`depends=usb-handler@>=1.17.2`) 위에서 공식 두 가지 설치본(및 실차 시험용 Fast 설치본)을 제공합니다. `Fast`(`engine=exec` 34개 고유 `LPD1` 델타)는 공식 7프로필(V039 4차종 + V040 `261103` 3차종, `24`개 `os` 선택자 `751 B`, `models=neev_kr,ax1_kr,nx4_kr,ceev_kr`)에서 사전 검증된 34개 `LPD1` 델타로 빠르게 설치됩니다. `Universal`(`engine=dex` V039·V040 두 세대 지문 팩 56파일 중 설치 시 해당 세대 28파일을 `files/porter/`로 원자 게시, `30`개 `os` 선택자 `680 B`)은 `!depends` 배제 대상이 아닌 패키지에서 수정 메서드가 분리되면 메서드 단위 체이닝(`$nms<pos>`)을 지원하고, 기타 국내형 `>= V039` 차량의 자동 포팅을 처리합니다. 또한 `1.17.2`는 최초 래퍼 설치 시 `/system/bin/app_process.real` 선기록 보호와 설치·제거 큐 완료 후 단일 재부팅 카운트다운을 제공합니다.
- **왜 업데이트 직후 1회 재부팅이 필수인가요?** `NEMESIS 1.17.2` 이상을 설치·업데이트한 직후 **반드시 헤드유닛을 1회 재부팅**해야 LivePatch 엔진(래퍼, `wrapper=1`)이 실제로 켜집니다. 재부팅을 건너뛰고 바로 단풍을 설치하면 LivePatch 미활성 상태로 감지되어 설치가 자동으로 거부됩니다.
- **설치 화면 진행 안내 (`Fast` 고속 복원 / `Universal` 최대 15분 소요):** `Package A (Fast)`는 사전 검증된 34개 고유 `LPD1` 델타를 적용해 빠르게 완료되며, `Package B (Universal)`는 설치 전 훅이 V039·V040 두 세대 지문 팩(56파일) 중 해당 세대 28파일을 `files/porter/`로 원자 게시한 뒤 `engine=dex`가 7개 시스템 앱에 대해 `reading stock → matching names → porting / checking / building / optimizing` 단계를 기기 안에서 수행하므로 기기 상태에 따라 **최대 15분**까지 소요될 수 있습니다. 모든 작업이 끝나면 **단일 재부팅 카운트다운**으로 전환됩니다. 완료될 때까지 시동을 끄거나 USB를 분리하지 마세요. 순정 `/system` 원본은 단 1바이트도 변하지 않으므로 문제가 생겨도 안전 모드 부팅이나 `Uninstall` 1회로 즉시 **100% 순정 상태**로 돌아옵니다.

### 2.2 타 `/system` 직접 수정 패키지가 설치되어 있는 경우 — 왜 먼저 삭제한 뒤 업데이트해야 하나요?

- 단풍 `0.8.0-r6c`뿐 아니라 **이전에 설치해 `/system` 파일을 직접 수정하는 서드파티 패키지**가 남아 있으면 두 가지 문제가 생깁니다. 구형 `HMG-API`(`1.1.0-rc.9` 이하), **`/system/app/HKMC_Navi_ExSL.odex` 등을 직접 변조하는 구형 `jmk-autoplay-hud`**, 그리고 `/system/bin/app_process`·`/system/app/*.odex`·`/system/lib/*.so`·`/system/build.prop` 등을 직접 덮어쓰는 구형 프로젝션·테마·사운드·편의 패키지가 여기에 해당합니다.
  1. **`NEMESIS 1.17.2` 업데이트 자체가 차단될 수 있습니다:** `NEMESIS 1.17.2`는 구버전 `HMG-API`(`1.1.0-rc.9` 이하)나 변조된 `app_process` 위에는 설치를 거부합니다.
  2. **단풍 LivePatch 설치·지문 매칭이 차단되거나 손상된 베이스 위에 적용될 수 있습니다:** LivePatch는 바탕이 되는 `/system` 파일이 순정 원본과 일치하는지 검증하므로, 구형 `jmk-autoplay-hud` 등으로 `/system`이 변조된 차량은 반드시 먼저 순정 `/system`으로 복원해야 합니다.
- **올바른 순서:** 반드시 **`NEMESIS 1.17.2` 업데이트 전에** `/system`을 직접 수정하던 기존 패키지를 `NEMESIS Manager → My Packages → Uninstall`(또는 해당 패키지의 전용 Recovery USB)로 먼저 삭제해 순정 `/system`으로 되돌리고 재부팅하세요. 그다음 **`NEMESIS 1.17.2` 이상 업데이트 + 필수 1회 재부팅** → **`단풍 0.9.7-r6` 설치** 순서로 진행합니다. 최신 LivePatch 방식의 호환 패키지는 단풍 설치 이후에 함께 설치할 수 있습니다.
- **내 차에 어떤 패키지가 깔려 있는지 잘 모르겠다면?** 어떤 패키지가 `/system`을 건드렸는지 확인하기 어렵다면 아래 **[경로 D: 기존 설치 패키지를 잘 모르거나 모두 정리하고 새로 설치할 때](#경로-d-기존-설치-패키지를-잘-모르거나-모두-정리하고-새로-설치할-때)** 안내에 따라 `My Packages`에서 기존 패키지를 한 번에 정리한 뒤 진행하세요.

### 2.3 지원 차량 안내

- **국내형 공식 지원 프로필 (7개: V039 4차종 + V040 `261103` 3차종):** `24`개 `os` 선택자(`751 B`)와 `models=neev_kr,ax1_kr,nx4_kr,ceev_kr`을 대상으로 하며 `Fast` · `Universal` 모두 지원합니다(공식 7프로필은 고속 `Fast` 권장; V040 `261103`은 아이오닉 5·캐스퍼·투싼 하이브리드 3차종 등록, 아이오닉 6은 V039만 등록).
  1. **현대 아이오닉 5 Gen5W (12.3인치 `1920×720`):** `NEEV.KOR.{0000,S5W_M}.{V039.001.260902,V040.001.261103}` 및 공용 `ECOHMC.KOR.{0000,S5W_M}.{V039.001.260902,V040.001.261103}`(활성 모델 `neev_kr` 확인)를 지원합니다. 기준 차량으로 `0.9.5-r5`까지의 실차 검증 이력을 보유하고 있으나, 정식 `0.9.7-r6` 출고본은 정차·주행 확인 대기 중입니다([변경 기록](CHANGELOG_KO.md)).
  2. **현대 캐스퍼 AX1:** 전용 `AX1.KOR.{0000,S5W_M}.{V039.001.260902,V040.001.261103}`와 공용 `HYUNDAI.KOR.{0000,S5W_M}.{V039.001.260902,V040.001.261103}`(활성 모델 `ax1_kr`)를 지원합니다. 물리 패널은 `1280×720`(@240 dpi)이며 `HKMC_GPM` `MainActivity.az()V` 훅(`fixCompactSurfaceLayout`)으로 순정 `1200×720` `SurfaceView`를 `1280×720`(`MATCH_PARENT`) 전체로 확장합니다. 순정 AA 유효 영상 선언은 `800×465`(코덱 `VIDEO_800x480`)이고, `aa_climate=on`일 때는 `compactHeroDpi`(`realDensity=276`)를 적용해 `1920×1080`(`16:9`)으로 1.5배 무크롭 풀스크린 슈퍼샘플링하며 비-USM 차량용 `BCM+VR` 이중 시트 백엔드를 적용합니다.
  3. **현대 투싼 하이브리드 Gen5W ([`hyundai/nx4/kor/260902`](../profiles/hyundai/nx4/kor/260902/profile.json) · [`261103`](../profiles/hyundai/nx4/kor/261103/profile.json), `nx4_kr`):** `NX4.KOR.{0000,S5W_M}.{V039.001.260902,V040.001.261103}` 및 공용 `HYUNDAI.KOR.{0000,S5W_M}.{V039.001.260902,V040.001.261103}`(활성 모델 `nx4_kr` 확인, V036 미지원)를 지원합니다. 현재 설치 지원 단계로, 수준 ①·②(22파일·`Fast` 34델타·`Universal` 두 세대 팩 `porter` 7/7·ARM `dexopt` `Bluetooth` `365/365`) 검증을 마쳤으며 실차 테스트가 필요합니다.
  4. **현대 아이오닉 6 2023 Gen5W ([`hyundai/ceev/kor/260902`](../profiles/hyundai/ceev/kor/260902/profile.json), `ceev_kr`):** `CEEV.KOR.{0000,S5W_M}.V039.001.260902`(활성 모델 비어 있거나 `ceev_kr`) 및 공용 `ECOHMCSE.KOR.{0000,S5W_M}.V039.001.260902`(활성 모델 `ceev_kr` 필수)를 지원합니다. 현재 설치 지원 단계로, 수준 ①·②(차량 추출본·22파일·`Fast` 34델타·`Universal` V039 팩 `porter` 7/7·ARM `dexopt` `Bluetooth` `365/365`) 검증을 마쳤으며 공식 암호화 매체 평문 대조와 실차 테스트가 필요합니다.
- **10.25인치 와이드(`1920×720`, `realDensity=200`) 및 기타 국내형 `>= V039` Gen5W 호환 검사 지원 (`Package B: Universal` 전용):** `DanpungAaSide`가 10.25인치 와이드 화면까지 자동 인식하며, 위 공식 7프로필 외의 국내형 **`>= V039`** Gen5W 차량(`30`개 `os` 선택자 `680 B`, `models=...,*_kr`)은 **`Danpung_0.9.7-r6_Universal_Install.zip`**으로 설치할 수 있습니다. 설치 시 `pre.sh`(`DCore hook pre`)가 `(펌웨어, 활성 모델)` 정합성(공용 펌웨어의 활성 모델 불일치, 모호한 조합 `ambiguous`, 비정형 펌웨어 즉시 거절)과 계기판 연동 API·CarPlay 오디오 공급자를 먼저 검사합니다(`Fail-Fast`). 검사를 통과하면 확인된 V040(`261103`) 세 차종에는 V040 지문 팩(28파일)을, 그 외 차량과 미등록 차세대 `V04x` 호환(`compat`) 후보에는 기본 V039 지문 팩(28파일)을 `files/porter/`로 원자 게시합니다. 이어서 네이티브 5종은 `bin/lp-native-porter` 어셈블리 포터가 레이아웃·함수·재배치 조건을 확인한 뒤 적용하고, 7개 시스템 앱은 `NEMESIS 1.17.2` `engine=dex` `porter`가 자동 매칭합니다. **포터 앵커가 일치하지 않거나 호환되지 않으면 커밋 전 설치 전체가 중단되어 `/system`을 한 바이트도 변경하지 않습니다(`Fail-Closed`).** 공식 V040 `verified` 프로필(아이오닉 5·캐스퍼·투싼 하이브리드 `261103`) 외의 미등록 V040 이상 펌웨어는 `compat` 후보로 평가되며 실차 검증 전입니다. **정식 `0.9.7-r6`의 정차(수준 ③)·주행(수준 ④) 실차 검증은 공식 7프로필 및 전 패키지 모두 대기 중이며, 직전 세대(`0.9.5-r5`)까지의 실차 테스트는 국내형 아이오닉 5(`NEEV`)에서만 수행했습니다.**
- **국내형 `>= V039`만 설치 대상입니다.** 단풍 설치 훅은 해외판과 V039 미만 펌웨어 및 불일치 조합에서 **`"펌웨어 버전을 확인해주세요"`**를 출력하고 안전 중단합니다. 공식 7프로필 전용 **`Fast`** 패키지는 미명시 차량(`compat`)이나 `ambiguous` 상태에서 `pre.sh`가 즉시 설치를 거절하고 **`Universal`** 패키지를 안내합니다. NEMESIS가 패키지의 펌웨어와 모델 선언을 먼저 확인해 설치를 거부하면 NEMESIS 자체 안내가 표시됩니다.

### 2.4 무선 연결용 USB Wi-Fi 준비 (내장 Wi-Fi 미탑재 차량)

- 아이오닉 5 · 캐스퍼 등 **내장 Wi-Fi가 없는 차량**에서 무선 CarPlay / 무선 Android Auto를 사용하려면 별도의 USB Wi-Fi 구성이 필요합니다.
- 단풍 `0.9.7-r6`은 특정 동글이나 단일 패키지에 종속되지 않으며 아래 구성을 모두 자동 인식해 연동합니다(외부 AP 환경의 CarPlay 테마 포함).
  1. 순정 Wi-Fi 스택 연동 USB `wlan0` 드라이버 패키지 (예: `jmk-wifi` 등)
  2. 외부 핫스팟/AP 제공 패키지 (예: `usbwifi.hotspot`, GRT USB Wi-Fi 등)
- **주의:** 단풍 자체에는 USB Wi-Fi 커널 드라이버가 들어 있지 않습니다. 기존에 사용하던 USB Wi-Fi 동글과 드라이버/핫스팟 패키지를 그대로 유지하시고(드라이버 패키지와 외부 핫스팟 패키지는 둘 중 하나만 설치), 최초 설치 차량이라면 별도로 먼저 준비하세요.

### 2.5 함께 쓸 수 있는 패키지와 사전 제거가 필요한 패키지

- **함께 설치 가능 (공존 허용):** `jmk-ambient-sound`, `jmk-wifi`, `jmk-map-menu`, `usbwifi.hotspot`.
- **사전 제거 필요 (충돌 패키지 20종):** 구형 단독 관리 앱(`danpung.manager`) 및 타 무선 프로젝션·자동실행 패키지 (`wireless.projection`, `enhanced.projection`, `wireless.carplay.aa`, `wireless.cp.aa.neev.kor`, `carplay.session`, `carplay.ultra.lite`, `korea.projection`, `projection.tbt`, `wireless.carplay.bt`, `carplay.wifi.audio`, `carplay.debuglog`, `projection.cardata`, `leafia.kr.capture`, `leafia.ioniq5.kr.combined.tbt`, `leafia.ioniq5.kr.wired.tbt`, `hmgapi.wireless-carplay-aa`, `hmgapi.wireless-carplay-aa-neev-kor`, `jmk-autoplay`, `jmk-autoplay-hud`).

---

## 3. 패키지 파일 구성 및 USB 준비

### 3.1 패키지 및 문서 구성

- 설치 ZIP의 SHA-256을 같은 릴리스에서 받은 `SHA256SUMS`와 [대조](PUBLIC_RELEASE_KO.md)하세요. GitHub의 `Source code`는 개발용 소스입니다.
- 안전 모드 ON·OFF는 [README의 공용 파일](../README.md#공용-안전-모드-usb)에서 받습니다. 설치 ZIP과 공용 파일은 체크섬 목록이 서로 다릅니다.
- 설치 후에는 [단풍 앱 사용 설명서](USER_GUIDE_KO.md)와 [Android Auto 공조 ADB 명령](ADB_KO.md)을 참고하세요.

### 3.2 설치용 USB 준비 (FAT32 메모리 1개면 충분)

설치·업데이트에는 **빈 FAT32 USB 메모리 1개**를 준비합니다. 선택한 설치 ZIP의 내용물을 USB 최상위에 풀고 다음 세 항목이 보이는지 확인하세요.

```text
NEMESIS.data
packages/
    danpung.zip
BUILD_RECEIPT.json
```

설치 ZIP과 안전 모드 ON·OFF ZIP은 모두 `NEMESIS.data`를 사용합니다. **한 USB에는 한 ZIP의 내용물만** 두세요. 복구용 USB를 미리 준비하려면 별도 메모리를 사용하세요.

---

## 4. 경로별 상세 설치 순서

모든 작업은 시동(또는 유틸리티 모드)을 켜고 헤드유닛 부팅이 완전히 끝난 뒤 **정차(P단)** 상태에서 진행하세요. 재부팅 중에는 절대 시동을 끄지 마세요.

### 경로 A: 기존 단풍 0.8.0-r6c 사용 차량

*(기존 `0.8.0` 계열 사용 차량 공통)*

#### 왜 이번 1회만 순정 복원이 필요한가요?

기존 `0.8.0-r6c`는 차량 `/system` 파일을 직접 수정하는 방식이었고, `0.9.7-r6`은 `/system`을 수정하지 않고 순정 파일 위에 적용하는 LivePatch 방식입니다. 설치 시 순정 시스템 파일 상태를 먼저 확인하므로 이번 전환에 한해 1회 순정 복원이 필요합니다. 이번 `0.9.7-r6` 설치 이후부터는 다음 정식 버전이 나왔을 때 순정 복구 없이 바로 덮어쓰기 업데이트가 가능합니다.

#### (선택) 사전 로그 백업

차량에 남아 있는 미저장 기록을 보관하려면 기존 단풍 앱을 열어 **`[기록] → [USB 저장]`**을 먼저 실행해 빈 USB에 백업하세요.

#### 1단계 — 기존 `0.8.0-r6c` 순정 복원 및 자동 재부팅 (방법 A-1 · A-2 중 택 1)

- **방법 A-1 (권장 · 기존 설정과 저장 전 기록 자동 유지):**
  1. 정차(P단) 상태에서 **`NEMESIS Manager → My Packages → Danpung (Wireless CarPlay/AA) → Uninstall(제거)`**를 실행합니다.
  2. 순정 `/system` 파일이 자동으로 복원되고 기존 단풍 설정이 안전하게 임시 보관된 뒤 **자동 재부팅**됩니다(재부팅이 끝날 때까지 시동을 끄지 마세요).
  3. 임시 보관된 설정은 3단계에서 `0.9.7-r6`을 설치할 때 자동으로 이어집니다.
- **방법 A-2 (초기화 복원 또는 Uninstall이 진행되지 않을 때):**
  1. 기존 `0.8.0-r6c` 배포본의 **`Danpung_0.8.0-r6c_Recovery.zip`** 내용물을 빈 FAT32 USB 최상위에 압축 해제해 차량에 꽂습니다.
  2. 화면에 뜨는 NEMESIS 확인 창에서 **`예`**를 선택하면 순정 `/system` 복원 및 패키지 등록 해제 후 **자동 재부팅**됩니다(재부팅이 시작되면 USB를 분리하세요; 기존 설정은 초기화되어 `0.9.7-r6` 기본값으로 시작합니다).
- **완료 확인:** 재부팅 후 **`NEMESIS Manager → My Packages`** 목록에서 **`Danpung (Wireless CarPlay/AA)`**가 사라졌는지 확인합니다. 함께 설치되어 있던 다른 `/system` 수정 패키지가 있다면 2단계 전에 함께 제거하세요(2.2절 참조).

#### 2단계 — `NEMESIS 1.17.2` 이상 업데이트 및 필수 1회 재부팅

1. 차량의 NEMESIS 버전이 `1.17.2` 미만이면 **`NEMESIS 1.17.2` 이상**으로 업데이트합니다.
2. 업데이트가 끝나면 **반드시 헤드유닛을 1회 재부팅**해 LivePatch 기반을 활성화합니다.
   - *(이미 `NEMESIS 1.17.2` 이상이 설치된 상태에서 1단계 복원과 재부팅을 마쳤다면 바로 3단계로 넘어가면 됩니다.)*

#### 3단계 — `0.9.7-r6` 설치 ZIP(`Fast` 또는 `Universal`) 설치 및 재부팅

1. 준비한 설치용 USB(최상위에 `NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json`이 바로 위치)를 차량 USB 단자에 꽂습니다.
2. 자동으로 뜨는 USB 설치 팝업(또는 **`NEMESIS Manager → Package Store / USB`**)에서 **`Danpung Wireless CarPlay/AA` (`0.9.7.6`)** 설치를 승인합니다.
3. 설치 전 `pre.sh`가 국내형 `>= V039` `(펌웨어, 활성 모델)` 정합성·계기판 API·CarPlay 오디오 공급자를 읽기 전용으로 검사합니다. 이어서 네이티브 5종은 `bin/lp-native-porter` 어셈블리 포터로, `featurexml.cfg`는 `bin/lp-danpung`으로 적용하고, 7개 시스템 앱은 **`Fast`**에서 `engine=exec` 34개 고유 `LPD1` 델타(`bin/lp-danpung`)로 고속 복원하거나 **`Universal`**에서 V039·V040 두 세대 팩(56파일) 중 해당 세대 28파일을 `files/porter/`로 원자 게시한 뒤 `engine=dex`(`matching names → porting → optimizing`)로 포팅해 LivePatch 오버레이를 구성합니다. **`Universal`은 최대 15분 소요될 수 있으므로** 완료될 때까지 시동을 끄거나 USB를 분리하지 마세요(`/system` 파일은 1바이트도 수정하지 않습니다).
4. 큐가 끝나고 재부팅 카운트다운(또는 **`Restart Now`**)이 표시되면 재부팅하고 USB를 분리합니다.
   - 방법 A-1로 전환한 경우 기존 설정이 자동으로 이어집니다.
   - `Android Auto 화면 밀도(DPI)`는 `0.9.4-r1` 권장 기본값인 **`216`**으로 처음 1회 자동 전환되며, 이후 앱에서 직접 바꾼 값은 계속 유지됩니다.
   - 이전 버전에서 정리된 일부 연결 스위치 값은 오류 없이 자동 정리되어 기본 동작으로 적용됩니다.

---

### 경로 B: 단풍 미설치 순정 차량

1. **`NEMESIS 1.17.2` 이상 설치/업데이트 및 필수 1회 재부팅:**
   - 기존에 설치된 `/system` 수정 패키지(예: 구형 `jmk-autoplay-hud`)나 충돌 패키지가 있다면 `NEMESIS 1.17.2` 업데이트 전에 `NEMESIS Manager → My Packages`에서 먼저 제거하고 재부팅합니다(2.2절·2.5절 참조).
   - `NEMESIS 1.17.2` 이상을 설치 또는 업데이트한 뒤 **반드시 헤드유닛을 1회 재부팅**해 LivePatch 기반을 활성화합니다.
   - 내장 Wi-Fi가 없는 차량(아이오닉 5 · 캐스퍼 등)은 사용하려는 USB Wi-Fi 동글과 드라이버/핫스팟 패키지를 함께 준비합니다(2.4절 참조).
2. **`0.9.7-r6` 설치 ZIP(`Fast` 또는 `Universal`) 설치 및 재부팅:**
   - 빈 FAT32 USB 최상위에 압축 해제한 설치용 USB를 차량에 꽂고 자동 팝업(또는 `NEMESIS Manager → Package Store / USB`)에서 **`Danpung Wireless CarPlay/AA` (`0.9.7.6`)** 설치를 승인합니다.
   - 패치 적용(`Fast` 고속 델타 복원 또는 `Universal` `engine=dex` 포팅·최적화 — `Universal`은 **최대 15분 소요될 수 있음**, 완료 전 시동 끄기·USB 분리 금지)이 끝나면 재부팅 카운트다운(또는 **`Restart Now`**)으로 재부팅하고 USB를 분리합니다.

---

### 경로 C: 구형 Leafia 국내판 사용 차량

1. 기존에 사용하던 Leafia 국내판 버전의 Recovery ZIP(또는 `NEMESIS Manager` 제거)으로 순정 복원 및 재부팅을 완료합니다.
2. 재부팅 후 `NEMESIS Manager → My Packages`에서 구형 Leafia 관련 패키지가 모두 제거되었는지 확인합니다.
3. 이후 **[경로 B](#경로-b-단풍-미설치-순정-차량)**를 따라 `NEMESIS 1.17.2` 이상 확인·재부팅 및 `0.9.7-r6` 설치를 진행합니다.

---

### 경로 D: 기존 설치 패키지를 잘 모르거나 모두 정리하고 새로 설치할 때

내 차에 예전에 어떤 패키지가 깔려 있는지 기억나지 않거나, 여러 패키지를 섞어 쓰다가 깔끔하게 정리하고 단풍을 설치하고 싶다면 **`My Packages`에서 설치된 패키지만 모두 `Uninstall` (`NEMESIS` 본체는 반드시 유지)**한 뒤 진행하세요.

1. 정차(P단) 상태에서 **`NEMESIS Manager → My Packages`**를 엽니다.
2. 기본 시스템 잠금 항목(`usb-handler` 등 삭제 버튼이 비활성화된 NEMESIS 코어 항목)을 제외하고, 목록에 보이는 기존 패키지들을 하나씩 눌러 **`Uninstall(제거)`**합니다.
   - *USB Wi-Fi 패키지 참고:* 현재 잘 작동 중인 USB Wi-Fi 패키지를 확실히 알고 있다면 그것만 남겨 두어도 되며, 헷갈린다면 삭제 가능한 모든 패키지를 지운 뒤 나중에 USB Wi-Fi 패키지와 단풍만 다시 설치하세요.
   - *특정 옛 패키지가 `Uninstall`로 안 지워질 때:* NEMESIS가 살아 있는 상태에서 해당 패키지의 전용 Recovery USB를 실행해 먼저 순정 복원합니다.
3. 재부팅 후 **`NEMESIS Manager → My Packages`** 목록에 사용자 패키지가 모두 정리된 것을 확인한 뒤 아래 순서로 설치합니다.
   - **`NEMESIS 1.17.2` 이상 업데이트 + 필수 1회 재부팅** → **(내장 Wi-Fi 없는 차량은 USB Wi-Fi 패키지 설치)** → **`0.9.7-r6` 설치 ZIP(`Fast` 또는 `Universal`) 설치 및 재부팅**

> **주의 — `Settings → Wipe NEMESIS`는 절대 실행하지 마세요!**  
> `NEMESIS Manager → Settings → Wipe NEMESIS`는 패키지 정리 메뉴가 아니라 **NEMESIS 본체와 USB 자동 설치 기능(`usb-handler`)까지 영구 삭제**하는 탈옥 해제 기능입니다. 실행하면 일반 USB로 NEMESIS나 단풍을 다시 설치할 수 없으며(구형 패키지의 Recovery USB도 작동 불가), 특히 구버전 펌웨어에서 NEMESIS를 유지한 채 최신 펌웨어(`260902` 등)로 올라온 차량에서는 초기 설치 경로가 막혀 **다시는 NEMESIS와 단풍을 설치하지 못할 수 있습니다.** 단풍을 새로 설치할 때는 반드시 `My Packages`에서 개별 패키지만 `Uninstall`하세요.

---

## 5. 설치 후 확인 · 첫 무선 연결 · Android Auto 세로 공조 레일 · 주요 설정

### 5.1 설치 후 정상 동작 확인

1. 재부팅 후 **`NEMESIS Manager → My Packages → Danpung Wireless CarPlay/AA → Launch`**(또는 앱 목록의 **단풍**)를 실행합니다.
   - `NEMESIS Manager` 목록에는 **`0.9.7.6`**으로 표시되며, 단풍 앱 좌측 상단 머리글에는 **`danpung-0.9.7-r6`**이 표시됩니다.
2. 단풍 앱 **[진단]**에서 `정상 (마운트 13/13 · 팜 7/7)`과 좌측 탭 `정상 (20/20)`을 확인하세요. 기타 국내형 호환 차량에는 `미명시 한국 차량 호환 적용`이 함께 표시됩니다. `[file.1..7]`은 권한 XML 4개와 네이티브 라이브러리 3개입니다. `[service.0..3]`은 차례로 `dp-usbwifi-provider`, `dp-logd`, `dp-native-health`, `dp-climate`입니다.
3. 필요 시 같은 화면의 **`[연결]`**, **`[상태]`**, **`[무결성]`** 버튼을 눌러 패치 적용 상태, 코덱 공급자 검사 결과(`native.install=utils:0,opus:0`), `service.native`(`dp-native-health`), 무선 CarPlay 연결 요약(`cp.link.*` · `cp.link.prev.*`), 최근 `NEMESIS` 설치 이력(`nemesis.history`) 및 USB Wi-Fi 인식 상태를 바로 확인할 수 있습니다.

### 5.2 첫 무선 연결 (CarPlay / Android Auto)

1. 차량의 블루투스 설정에서 스마트폰(iPhone 또는 Android 폰)을 페어링하면 무선 CarPlay / 무선 Android Auto 연결이 자동으로 진행됩니다.
2. **기존 페어링 재등록 팁:** 이전에 유선 연결이나 구형 단풍/Leafia를 쓰던 폰에서 무선 연결이 지연되거나 CarPlay 테마가 여러 번 재연결해도 가로 배치에 머무를 때는 **차량 블루투스·프로젝션 기기 목록과 스마트폰 블루투스/CarPlay·AA 설정 양쪽에서 기존 등록을 삭제한 뒤 새로 페어링**해 보세요.
3. CarPlay 추천 차선 요청, 기기 전환 시 매끄러운 화면 정리, 연결 완료 시 프로젝션 화면 자동 진입(후진 카메라·통화·화면 꺼짐 보호 포함)은 별도 스위치 없이 기본 동작으로 상시 적용됩니다. **무선 CarPlay 중 블루투스 유지**(`cp_keepbt`)는 iPhone 통화 음성·마이크 보호를 위해 **기본 꺼짐**으로 복원되었으며(`0.9.4-r1` 업그레이드 시 1회 꺼짐으로 자동 전환), 두 대의 폰을 번갈아 쓸 때만 `[CarPlay]` 탭에서 선택적으로 켤 수 있습니다. 연결·전환 점검 절차는 [차량 연결 확인표](CONNECTION_CHECK_KO.md)를 참고하세요.

<a id="aa-hero-adb"></a>

### 5.3 Android Auto 좌·우 세로 공조 레일 (`Hero` UI) — 작동 화면 및 스마트폰 ADB 설정·원상 복구

**[스마트폰 ADB 명령 모음](ADB_KO.md)** · [켜기](ADB_KO.md#켜기) · [끄기와 복구](ADB_KO.md#끄기와-복구). 스마트폰만 USB로 연결해 `adb devices`로 한 대를 확인합니다. 복구 시 패키지 단위 초기화가 다른 Android Auto 실험 설정에도 영향을 줄 수 있습니다.

- **`Hero` 공조 UI란?** 구글이 와이드 차량 디스플레이용으로 개발 중인 세로형 공조 인터페이스([Android Authority의 Android Auto 신규 세로형 공조(HVAC) UI 분석 기사](https://www.androidauthority.com/android-auto-hvac-controls-new-ui-apk-teardown-3656944/))입니다. Android Auto 화면을 벗어나지 않고 좌·우 가장자리 레일에서 좌·우 독립 온도, `SYNC`, 열선·통풍 시트, 풍량, `A/C`, `FRONT`/`REAR` 성에 제거·열선을 바로 조작할 수 있으며, 단풍은 `DCore climate` 단일 서버와 독립 공조 브리지(`DClimateBinder`)를 통해 이 인터페이스를 차량의 순정 공조(`DATC`) 및 시트(`USM` · 비-USM 차량용 `BCM+VR`) 서비스와 직접 연동합니다.

![Android Auto 좌·우 세로 공조 레일(Hero UI) 실제 적용 화면](images/aa-climate-hero.png)

*적용 화면 예시(프리셋 7 계열): 좌측 운전석 레일(운전석 스마트 시트, 핸들 열선, 풍량+AUTO 스텝퍼, 내기순환, FRONT 성에 제거)과 우측 동승석 레일(동승석 스마트 시트, 송풍 방향, SYNC, 2열 좌·우 열선 시트, 우하단 `[⌄]` 및 상태바)이 Android Auto 화면 양옆에 표시됩니다(지도 영역 마스킹됨).*

- **미적용 일반 스마트폰에서도 문제없습니다:** 이 기능은 구글이 아직 일반 스마트폰에 정식 공개하지 않아 기본 상태에서는 숨겨져 있습니다. 별도 설정을 하지 않으면 좌·우 공조 레일만 숨겨질 뿐, **무선 Android Auto 연결, 계기판/HUD 길안내, 기본 `216` DPI 화면 밀도, 무선 오디오는 모두 정상 작동**합니다.
- 좌·우 세로 공조 레일을 사용하려면 PC에 스마트폰을 USB 디버깅(ADB)으로 연결한 뒤 아래 2줄 명령어를 실행하세요(**바깥 큰따옴표 `"..."`와 안쪽 작은따옴표 `'*'`를 그대로 유지**; Google Play 서비스 동기화로 풀리면 같은 명령을 다시 실행하면 됩니다):
  ```sh
  adb shell "am broadcast -a com.google.android.gms.phenotype.FLAG_OVERRIDE --es package com.google.android.projection.gearhead --es user '*' --esa flags HeroFeature__enabled,HeroFeature__car_controls_enabled,HeroFeature__force_hero_layout,HeroFeature__herosim_enabled,HeroFeature__herosim_hmg_temp_enabled,SystemUi__compat_mode_kill_switch --esa values true,true,true,false,false,false --esa types boolean,boolean,boolean,boolean,boolean,boolean com.google.android.gms"
  adb shell am force-stop com.google.android.projection.gearhead
  ```
- **세로 공조 레일 끄기 및 스마트폰 ADB 설정 되돌리기 (원상 복구):**
  1. **차량에서 바로 끄기 (PC·ADB 불필요):** 단풍 앱 **`[Android Auto]` 탭 → `Android Auto 공조` 스위치를 `끔`**으로 바꾸고 재연결하면 스마트폰 설정을 건드리지 않아도 세로 공조 레일 없이 일반 화면으로 연결됩니다.
  2. **스마트폰 ADB 플래그 강제 설정 되돌리기 (`FLAG_OVERRIDE false` + `CLEAR_FLAG_OVERRIDES`):** 앞서 입력한 스마트폰의 `Hero` 실험 플래그 설정을 끄고 오버라이드 기록을 지워 순정 기본 상태로 되돌리려면 PC에 스마트폰을 USB 디버깅(ADB)으로 연결한 뒤 아래 명령어를 순서대로 실행하세요(**바깥 큰따옴표 `"..."`와 안쪽 작은따옴표 `'*'` 유지 주의**):
     ```sh
     adb shell "am broadcast -a com.google.android.gms.phenotype.FLAG_OVERRIDE --es package com.google.android.projection.gearhead --es user '*' --esa flags HeroFeature__enabled,HeroFeature__car_controls_enabled,HeroFeature__force_hero_layout,HeroFeature__herosim_enabled,HeroFeature__herosim_hmg_temp_enabled,SystemUi__compat_mode_kill_switch --esa values false,false,false,false,false,false --esa types boolean,boolean,boolean,boolean,boolean,boolean com.google.android.gms"
     adb shell "am broadcast -a com.google.android.gms.phenotype.CLEAR_FLAG_OVERRIDES --es package com.google.android.projection.gearhead --es user '*' com.google.android.gms"
     adb shell am force-stop com.google.android.projection.gearhead
     ```
- **음성 공조 제어 팁:** Android Auto 프로젝션의 Google Gemini/어시스턴트는 차량 공조 음성 명령을 지원하지 않습니다. 주행 중 음성으로 온도·풍량·열선을 조절하려면 스티어링 휠 음성인식 버튼을 길게 누르지 말고 **짧게 눌러** 현대 순정 한국어 음성인식을 호출하세요.

### 5.4 주요 설정 요약

각 화면 사진과 세부 기능은 **[단풍 앱 사용 설명서](USER_GUIDE_KO.md)**를 참고하세요.

- **`[Android Auto]` 탭:**
  - **Android Auto 버전 요청:** **`[6.1]`** (기본·권장) / **`[1.6]`** — 소리나 화면이 깨지거나 연결 문제가 있으면 `1.6`으로 낮추세요. 단, `1.6` 선택 시 `Android Auto 공조`는 자동으로 꺼지고 비활성화됩니다.
  - **Android Auto 공조:** 기본 **켜짐** (`6.1` 선택 시에만 활성). 좌·우 온도, 풍량, 송풍 방향, A/C, AUTO, 내기순환, SYNC(싱글존 차량 자동 제외), 성에 제거, 좌석 열선·통풍(`USM` 및 비-USM 차량용 `BCM+VR` 백엔드 자동 선택)과 함께 **핸들 열선(`STEER_HEAT`, 1·2단 지원 · 미장착 차량 조작 비활성)**을 지원합니다. 8인치 캐스퍼(`1280×720` 패널)에서는 `SurfaceView`를 `1280×720`(`MATCH_PARENT`)으로 확장한 뒤 `1920×1080`(`16:9`, `1.5×`, `realDensity=276`) 풀스크린 슈퍼샘플링과 실측 `SurfaceView` 분모 터치 스케일링이 자동 적용됩니다.
  - **시트 열선·통풍 전환 외기 온도:** 기본 **`18 °C`** (`0~35 °C`). AA 연결 시작 시 해당 좌석에 통풍 또는 열선이 이미 켜져 있으면 켜진 기능을 우선 표시하고, 꺼져 있으면 차량의 실제 외기 온도가 기준 온도 이상일 때 통풍 시트·미만일 때 열선 시트를 자동 선택합니다.
  - **Android Auto 화면 밀도(DPI):** 기본 **`216`** (`240` / `216` / `200` / `180` / `160`, 공조 켜짐·꺼짐 무관 독립 적용). `216`은 가독성과 표시량의 균형이 좋은 권장값이며, 순정 화면 크기를 원하면 `240`을 선택하세요.
  - **공조 레일 배치 및 실시간 미리보기:** 배포판·개발 모드 공통 지원. 추천 배치 `1·6·7`, 내 프리셋 1~3 또는 사용자 맞춤 좌·우 레일 배치(`v2:` 형식)와 풍량 스타일(`풍량 기본 스텝퍼(172 dp)` / `풍량+AUTO 통합(별도 AUTO 1칸 절약)`)을 실시간 미리보기(와이드 `1920×722` / 8인치 `1920×1080`)로 확인·적용합니다. 전원 버튼이 기본 가시 첫 칸에 없을 때는 첫 칸 이동 안내·미리보기(`ccPowerFirst`)를 제공합니다.
  - **오디오 버퍼:** **`[기본]`** (기본값) / **`[크게]`** — 무선 연결에서 음악 끊김이나 전파 간섭이 느껴질 때 **`[크게]`**를 선택하세요(곡 넘김·일시정지 반응이 약간 느려질 수 있으며 다음 연결부터 적용됩니다).
- **`[CarPlay]` 탭:**
  - **CarPlay 공조 · 테마 (일반 모드 통합 스위치, 기본 꺼짐 S0):** 일반 모드에서는 단일 **`CarPlay 공조 · 테마`** 스위치가 기본 `S0`(순정 화면)과 `S2`(전체 VSPI 테마 + 공조)를 함께 전환합니다(`cp_climate=off`·`cp_theme=off` 출하). 개발 모드(`개발용` 노란 배지)에서만 **`CarPlay 공조`**와 **`CarPlay 세로 테마`**를 분리해 공조 전용 `S1`(표준 외관·배경화면 + 공조)을 시험할 수 있습니다. 유선 연결이나 공조 꺼짐 상태는 `S0` 순정 화면이며, 무선 공조·테마는 iOS 26 이상에서 다음 연결부터 적용됩니다. 기존 `cp_vehicle` 설정은 `0.9.7-r4`에서 은퇴해 `S1`/`S2` 활성 시 실시간 차량 상태가 자동으로 연동됩니다. [설정과 캐스퍼 화면 동작](USER_GUIDE_KO.md)
  - **화면 배율 · 내비 안내음 (일반 모드):** 화면 UI 배율(`cp_scale`: `85/92/100/108/115%`, 기본 `100%`)과 내비 안내음 dB 감쇄(`cp_nav_db`: `0/-3/-6/-9/-12 dB`, 기본 `0 dB`)를 다음 연결부터 적용할 수 있습니다.
  - **개발 모드 전용 화면·출력 설정 (`개발용` 노란 배지):** 화면 테마(주야간 표시 `cp_appearance`: `auto/light/dark`, 기본 `auto`), 독·상태바 위치(`cp_dock`: `auto/bottom/left`, 기본 `auto`), 최대 프레임레이트(`cp_fps`: `60/30 FPS`, 기본 `60 FPS`)는 개발 모드에서 설정할 수 있습니다.
  - **공조 요소 편집**에서 추천 구성 세 가지와 내 프리셋 1~3을 사용할 수 있습니다. 불러온 초안을 확인하고 **다음 연결에 적용**을 누르세요.
  - **무선 CarPlay 중 블루투스 유지:** 기본 **꺼짐** (iPhone 통화 음성·마이크 보호; 두 대의 폰을 번갈아 쓸 때만 선택적으로 켜고 통화 이상 시 꺼짐 유지).

![무선 CarPlay 공조·세로 테마 동시 적용 화면](images/cp-climate-theme.png)

*무선 CarPlay 공조·세로 테마 동시 적용 화면(아이오닉 5 와이드 기준): 좌측 운전석 온도(`23.0°`)·세로 앱 도크와 우측 동승석 온도(`23.0°`)가 함께 표시됩니다(지도 영역 마스킹됨).*
- **`[공통 설정]` 탭:**
  - **연결 시 음악 자동 재생:** 기본 **켜짐** (CarPlay·Android Auto 공통; 이미 재생 중이면 유지하며 후진 카메라·통화·화면 꺼짐 중에는 개입하지 않음).
  - **AA·CarPlay 자동 곡 전환 시 계기판/HUD 팝업:** 기본 **꺼짐** (물리 버튼·폰 직접 전환 및 이전 곡 키로 현재 곡을 실제 되감은 경우는 독립 표시하며, 곡 끝 자동 전환 시에도 곡명을 표시하려면 여기에서 켭니다).
  - **근접 안내 전환 거리:** 기본 고정 **`350 m`** (순정 내비와 동일; 필요 시 `속도 연동` 켜기 가능), **거리 표시 순정처럼:** 기본 **꺼짐**.

---

## 6. 자주 묻는 설치 오류 해결 표

설치 도중 오류가 나더라도 단풍 LivePatch는 `/system`을 수정하지 않으므로 차량 순정 상태는 안전하게 유지됩니다.

| 증상 또는 안내 메시지 | 원인 | 해결 방법 |
|---|---|---|
| LivePatch 래퍼가 활성화되지 않았다는 안내 | `NEMESIS`가 `1.17.2` 미만이거나 업데이트 뒤 재부팅을 안 함 | `NEMESIS 1.17.2` 이상으로 업데이트한 뒤 **헤드유닛을 1회 재부팅**하고 다시 설치 |
| `NEMESIS 1.17.2` 업데이트 자체가 거부됨 | 구버전 `HMG-API`(`1.1.0-rc.9` 이하)나 변조된 `app_process` 등 `/system` 직접 수정 패키지가 남아 있음 | 해당 패키지를 먼저 제거·순정 복원하고 재부팅한 뒤 `NEMESIS 1.17.2` 업데이트 진행 (잘 모르겠으면 **[경로 D](#경로-d-기존-설치-패키지를-잘-모르거나-모두-정리하고-새로-설치할-때)** 참조) |
| 구형 시스템 패치 또는 백업 잔여물이 남아 있다는 안내 | 기존 `0.8.0-r6c`, 구형 Leafia, 또는 구형 `jmk-autoplay-hud`의 `/system` 패치·백업이 남아 있음 | **[경로 A](#경로-a-기존-단풍-080-r6c-사용-차량)**, **[경로 C](#경로-c-구형-leafia-국내판-사용-차량)**, 또는 **[경로 D](#경로-d-기존-설치-패키지를-잘-모르거나-모두-정리하고-새로-설치할-때)**로 순정 복원·재부팅 후 재설치 |
| 네이티브 포터 또는 순정 파일 검증 실패로 설치 중단 | (1) 기존 `/system` 수정본이 남아 있거나, (2) `bin/lp-native-porter`의 레이아웃·함수·재배치 조건에 맞지 않는 미지원 펌웨어 | (1) 기존 패키지를 제거·순정 복원 후 재시도 (**[경로 D](#경로-d-기존-설치-패키지를-잘-모르거나-모두-정리하고-새로-설치할-때)** 참조) / (2) 순정 상태에서도 중단되면 현재 펌웨어 미지원(`/system` 변경 없이 안전 중단됨) |
| `CarPlay 오디오 공급자 검사 실패 (Utils=..., Opus=...)` | 차량의 `libCarPlayUtils.so` 또는 `libopus.so` ABI·필수 심볼·변환기 구성이 기본 패키지와 다르거나 구형 `libev6aac.so`가 남아 있음 | 구형 `/system/lib/libev6aac.so` 등 잔여 수정본을 순정 복원한 뒤 재시도; 순정 스텁 차종이라면 전용 어댑터 프로필 빌드 필요([오디오 공급 조건](technical/native-audio-porter.md)) |
| `"펌웨어 버전을 확인해주세요"` 안내 또는 `Fast` 전용 패키지 거절 | 해외형(`*.USA.*`, `*.EUR.*`, `*.CAN.*` 등) 또는 V039 미만 펌웨어이거나, 미명시 국내형 `>= V039`(`compat`)·모델 불일치(`ambiguous`) 차량에 `Fast` 패키지를 시도함 | 해외형·V039 미만은 지원 불가. 기타 국내형 `>= V039` 차량은 **`Danpung_0.9.7-r6_Universal_Install.zip`**을 사용 |
| 계기판 연동 API를 확인하지 못했다는 안내 | 차량 계기판 프레임워크 구조가 다름 | 지원 대상 아님 (설치 불가) |
| 의존성 충돌 (충돌 패키지 감지) | 타 무선 프로젝션·자동실행 패키지가 설치되어 있음 | `NEMESIS Manager → My Packages`에서 충돌 패키지(2.5절 참조)를 제거하고 재부팅 후 재설치 |
| 설치 USB를 꽂아도 자동 팝업이 뜨지 않음 | ZIP을 폴더째 넣었거나 exFAT/NTFS 포맷, 또는 안전 모드 USB 파일과 섞임 | 빈 **FAT32** USB 최상위에 선택한 `0.9.7-r6` 설치 ZIP만 단독 압축 해제(`NEMESIS.data`가 루트에 바로 위치) 후 `NEMESIS Manager → Package Store / USB` 확인 |
| `[진단] → [상태]`에서 네트워크 대역 충돌 경고 | 네트워크 ADB와 무선 Wi-Fi가 같은 IP 대역을 공유 | 단풍 설치 시 자동 보정되나, 타 도구가 다시 켠 경우 네트워크 ADB를 끄고 재부팅 |

---

## 7. 안전 모드 · 패치 복구 · 완전 제거(순정 복귀) 및 복구 한계

단풍은 NEMESIS LivePatch를 통해 패치를 적용합니다. 안전 모드는 다른 LivePatch 패키지까지 일시 정지합니다. 단풍만 제거하려면 [완전 제거 절차](#73-완전-제거-순정-복귀)를 따르세요.

### 7.1 안전 모드 전환 (순정 부팅) 및 복귀

1. **앱이 정상적으로 열릴 때 (수동 전환):**
   - 단풍 앱 **`[진단] → [안전 모드 전환 (순정 부팅)]`**을 누르면 확인 후 재부팅되어 단풍 패치 없이 순정 상태로 부팅됩니다.
   - 다시 단풍을 켜려면 **`[진단] → [안전 모드 해제 (단풍 복귀)]`**를 누르고 재부팅하세요. 안전 모드를 끈 뒤 정상 부팅하거나 설치하면 단풍이 비상 USB의 `D.off.safemode` 표식을 자동으로 지웁니다.
2. **NEMESIS 자동 안전 모드 (내장 보호):**
   - 부팅 실패가 **2회 연속** 또는 시스템 재시작이 **3회 연속** 감지되면 NEMESIS `1.17.2` 이상이 자동으로 안전 모드를 활성화해 순정 상태로 부팅합니다.
3. **앱을 열 수 없을 때 사용하는 안전 모드 ON USB**
   - [공용 안전 모드 USB](../README.md#공용-안전-모드-usb)에서 ON을 받아 빈 FAT32 USB 최상위에 단독으로 풉니다. 안전하게 정차한 상태에서 연결하세요.
   - NEMESIS가 비상 USB를 처리하면 안전 모드가 켜집니다. **재부팅이 시작되면 USB를 빼세요.** 이미 안전 모드로 부팅했고 활성 패치가 없다면 다시 재부팅하지 않습니다.
4. **수동 안전 모드를 끄는 OFF USB**
   - 먼저 부팅 반복이나 화면 이상을 일으킨 원인을 해결하세요. 앱이 열리면 1번의 앱 조작을 우선합니다. **OFF USB는 실차에서 확인되지 않았습니다.**
   - NEMESIS 1.17.2의 수동 안전 모드 명령과 USB 실행 확인 화면이 필요합니다. ON USB를 빼고, 별도의 빈 FAT32 USB 최상위에 OFF 파일을 단독으로 풉니다.
   - 헤드유닛 부팅이 끝나면 연결하고 NEMESIS 실행 창에서 승인하세요. 재부팅이 시작되면 USB를 뺍니다. 해제 후에는 다른 LivePatch 패키지도 다시 적용될 수 있습니다.
   - 이미 꺼져 있거나 해제 상태를 확인하지 못하면 자동으로 재부팅하지 않습니다. USB를 빼고 현재 상태부터 확인하세요. 자동 부팅 보호는 계속 작동합니다.

### 7.2 패치 다시 빌드 (복구)

- 일부 패치가 비정상 상태이거나 `[진단]`에 `점검 필요`가 보일 때는 단풍 앱 **`[진단] → [패치 다시 빌드 (복구)]`**를 실행해 오버레이를 새로 빌드한 뒤 재부팅하세요.

### 7.3 완전 제거 (순정 복귀)

1. 정차(P단) 상태에서 **`NEMESIS Manager → My Packages → Danpung Wireless CarPlay/AA → Uninstall`**을 실행하고 재부팅합니다.
2. LivePatch 바인드 마운트·무선 권한 오버레이·단풍 관련 시스템 설정이 모두 정리되어 순정 상태로 돌아옵니다(NEMESIS 본체와 USB Wi-Fi 등 다른 패키지는 그대로 유지됩니다).
3. 재설치 편의를 위해 사용자 설정(`settings.conf`), AA·CarPlay 공조 배치 및 `내 프리셋 1~3`, 미저장 진단 기록은 보존됩니다. 설정과 활성 배치를 초기값으로 되돌리거나 미저장 기록까지 모두 지우려면, 제거하기 전에 단풍 앱 **`[설정 관리] → [기본값 복원]`**(AA·CarPlay 활성 배치 초기화, `내 프리셋 1~3`은 보존) 및 **`[미저장 기록 삭제]`**를 먼저 실행한 뒤 **`Uninstall`**을 진행하세요.
4. **주의 — `Settings → Wipe NEMESIS` 사용 금지 (재설치 계획 시):** `NEMESIS Manager → Settings → Wipe NEMESIS`는 설치된 모든 패키지와 함께 **NEMESIS 본체 및 USB 자동 설치 기능(`usb-handler`)까지 영구 삭제**합니다. 한 번 실행하면 일반 USB로 NEMESIS나 패키지를 다시 설치할 수 없으며, 특히 최신 펌웨어(`260902` 등)로 올라온 차량에서는 초기 설치 경로가 막혀 **NEMESIS와 단풍 재설치 자체가 영구히 불가능해질 수 있습니다.** 차량 매각 등 NEMESIS 자체를 영구 제거할 목적이 아니라면 절대 실행하지 말고, 패키지를 정리하거나 다시 설치할 때는 반드시 `My Packages → Uninstall`로 개별 패키지만 제거하세요.

### 7.4 복구 한계 (필수 숙지)

- 단풍 앱과 NEMESIS Manager를 사용하거나 OFF USB 실행을 승인하려면 화면을 조작할 수 있어야 합니다. ON USB도 부트로더·커널·NEMESIS의 USB 처리 기능이 작동할 때만 실행됩니다.
- 안전 모드를 해제해도 삭제된 패키지는 복원되지 않습니다. 구형 패키지가 `/system`에 직접 쓴 파일이나 차량 펌웨어 버전은 안전 모드로 되돌릴 수 없습니다.

### 7.5 문제 보고서 저장 및 포팅용 순정 추출 USB 구분

- **일반 사용자 문제 보고서 저장 (`DANPUNG-LOG-N/`):** 별도 USB 보고서 키트를 준비할 필요 없이 단풍 앱 **`[기록] → [USB 저장]`**을 누르면 빈 FAT32 USB에 `REPORT.txt`(복사·검증 결과, `COLLECT_PHASE_MS`, `USB_BLOCK_IO`, `storage_tree=disabled`), `collect-trace.txt`(단계별·파일별 수집 계측), `sysinfo.txt`(LivePatch·네이티브 무결성 상태, `.odex`/`.apk` 동거 패키지 감지, 남은 공간, `log=off` 상태에서도 유지되는 CarPlay 단절 요약 `cp.link.*` 및 최근 `nemesis.history`), `seg/` 진단 기록이 한 번에 저장됩니다(개발 모드에서도 AA 원시 `.bin`은 USB 내보내기에서 제외). 기록 중에는 기본·상세 진단(`detail.txt`)과 `climprobe v=1`·`climbridge v=1`이 함께 저장되며(`detail_log` 은퇴), 상세 기록 파일에는 마스킹 규칙 밖의 경로·기기명 등 민감한 정보가 남을 수 있으므로 외부 공개 게시판 등에 공유하지 마세요.
- **개발자용 포팅 입력** — 공개 소스의 `packaging/stock-extract/`는 `/system`의 지정 파일만 읽기 전용으로 복사하는 독립 도구입니다. [비공개 보관소 구성 안내서](PRIVATE_VAULT_SETUP_KO.md)에서 범위를 확인하세요. 일반 진단에는 관리 앱의 USB 저장 기능을 사용합니다.
