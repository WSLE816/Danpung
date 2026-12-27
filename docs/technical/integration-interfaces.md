# Gen5W 생태계 연동 인터페이스 — HMG-API, JMK 기능표, 상류 설계 채택·기각 경계

단풍(`0.9.5-r5`)은 자체 차종 프로필(`profile.json`)과 단일 **`NEMESIS 1.17.4+` (`version=1.3`) 하이브리드 LivePatch** 패키지로 완결 동작하므로 외부 생태계 프로젝트에 런타임으로 종속되지 않습니다. 그러나 다른 한국형 Gen5W 차량을 조사하거나, `HMG-API`·`JMK`·`NEMESIS`·`HMG Leafia Plus`·`Open-HMG`와 함께 개발·공존할 때는 **라이선스 경계, 펌웨어 기능표, 차종별 훅 맵, `engine=dex` 메서드 단위 체이닝 공존 규칙, 상류 설계의 클린룸 채택 vs 기각 기준, 읽기 전용 이벤트 구독 계약**을 명확히 분리해야 합니다.

새 차종을 조사할 때 사용하는 3단계 질문 구조는 다음과 같습니다.
1. **그 펌웨어에 비교할 기능이 등록돼 있는가?** → JMK 스타일 펌웨어 기능표 ([`integrations/jmk-style/`](../../integrations/jmk-style/README.md))
2. **그 기능을 담당하는 차량 클래스·메서드는 무엇인가?** → HMG-API 차종별 훅 맵 조회기 ([`integrations/hmg-api/HOOK_MAP_KO.md`](../../integrations/hmg-api/HOOK_MAP_KO.md))
3. **그 메서드에서 발생한 이벤트가 앱까지 어떻게 도달하는가?** → 읽기 전용 `projection-observer` 예제 ([`integrations/hmg-api/README.md`](../../integrations/hmg-api/README.md))

---

## 1. 생태계 라이선스 경계와 클린룸 재구현 원칙

```mermaid
flowchart LR
    subgraph OEM["1층 · OEM 독점 순정 (저장소 미수록)"]
        Stock["Gen5W V039 APK/ODEX · .so · Binder"]
    end

    subgraph AGPL["AGPL-3.0 상류 (직접 복사 금지 · 클린룸/외부 연동)"]
        Nem["NEMESIS 1.17.4+ (런타임 하이브리드 LivePatch 호스트)"]
        Hmg["Open-HMG / HMG-API & wireless-cp-aa (훅 맵 계약 · 동작 영감)"]
    end

    subgraph JmkGrp["JMK (링크 공유 · 런타임 공존)"]
        Jmk["jmk-gen5w (기능표 패턴 참고 · jmk-ambient-sound/wifi 공존)"]
    end

    subgraph GPL["GPL-3.0 / GPL-3.0-or-later (+ LIVI 7(b))"]
        Base["HMG Leafia Plus · LIVI · open-android-auto"]
        Dp["Danpung 0.9.5-r5 (독자 한국형 구현 · lp-native-porter 5종 + porter 지문 팩 + lp-danpung)"]
    end

    Stock -->|"읽기 전용 마운트"| Nem
    Nem -->|"engine=exec LivePatch"| Dp
    Base -->|"GPL 기반 계승"| Dp
    Hmg -.->|"클린룸 동작 재구현 · 훅 맵 조회"| Dp
    Jmk -.->|"패키지 공존 · 기능표 참고"| Dp
```

| 프로젝트 / 저장소 | 라이선스 | 단풍(`GPL-3.0-or-later`)과의 코드·문서 경계 |
|---|---|---|
| **HMG Leafia Plus** (VysseCodes) | `GPL-3.0` | 단풍의 직접 기반 프로젝트. 합친 저작물에 GPL-3.0 적용, 단풍 신규 작성 코드는 `GPL-3.0-or-later` |
| **LIVI** (Lasse Heitgres) / **CarPlay Ultra-Lite** | `GPL-3.0-or-later` + 제7조 (b) | CarPlay 공조·테마·차량 상태의 기반. 문서와 관리 앱 정보 화면에 `Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)` 표시 유지 |
| **open-android-auto** (mrmees / aasdk) | `GPL-3.0-or-later` | Android Auto `CarControl`(채널 13) 프로토콜 필드 정의 참고 |
| **NEMESIS** (`xwtk/hmg_nemesis`) | `AGPL-3.0` | 헤드유닛 실행 환경 및 커뮤니티 패키지(`Enable Wireless Features`, `Turn-by-Turn Guidance`). AGPL 전문([`LICENSES/AGPL-3.0.txt`](../../LICENSES/AGPL-3.0.txt)) 동봉, 신규 단풍 코드에 AGPL 소스 직접 복사 금지 |
| **Open-HMG / HMG-API** & **`hmgapi-wireless-cp-aa`** | `AGPL-3.0` | **절대 원문 Java/smali 복사 금지.** 훅 맵 조회 예제에는 길안내 1개 지점에 필요한 최소 선언 발췌본만 출처·커밋 명시로 동봉하고, 채택한 동작 패턴은 전량 단풍 고유 `GPL-3.0-or-later` 코드로 클린룸 재구현 후 [`NOTICE.md`](../../NOTICE.md)에 영감 출처 표기 |
| **JMK (`jmk-gen5w`)** | 저장소 링크 공유 허용, 배포 바이너리 재게시 제한 | 배포 파일 재포장 금지. 기능표 개념만 참고해 단풍 자체 스키마와 CLI를 독립 구현하고, 런타임 패키지는 공존 허용(`jmk-ambient-sound`, `jmk-wifi`, `jmk-map-menu`) |

---

## 2. JMK 스타일 펌웨어 기능표 (`integrations/jmk-style/`)

JMK 공개 `update/car-features.json`은 펌웨어 문자열에 기능 이름 배열을 연결합니다. 단풍 예제([`integrations/jmk-style/firmware-features.json`](../../integrations/jmk-style/firmware-features.json), [`capabilities.py`](../../integrations/jmk-style/capabilities.py))는 이 패턴을 한국형 Gen5W 포팅 조사 용도에 맞게 보수적으로 재설계했습니다.

```json
{
  "NEEV.KOR.0000.V039.001.260902": ["phone_projection", "cluster_guidance", "climate_display"],
  "NEEV.KOR.S5W_M.V039.001.260902": ["phone_projection", "cluster_guidance", "climate_display"]
}
```

### 2.1 엄격한 조회 계약과 종료 코드

| 입력 조건 | 동작 및 반환 | 종료 코드 | 설계 이유 |
|---|---|---:|---|
| 등록된 전체 펌웨어 문자열과 **정확히 일치** | 등록된 기능 이름을 한 줄씩 출력 | `0` | 검증된 펌웨어 행만 근거로 채택 |
| 등록 행은 있으나 빈 배열 `[]` | `확인된 기능이 없습니다.` 출력 | `0` | 새 펌웨어를 보수적 초기 상태로 등록 가능 |
| 다른 지역·차종·빌드 또는 와일드카드 **`*`** | `일치하는 펌웨어 항목이 없습니다.` 출력 | `1` | JMK의 공통 `*` 행과 달리 유사 펌웨어의 기능을 함부로 상속하지 않음 |
| 중복 펌웨어 키, 중복 기능명, 비문자열/비배열 형식 | 파싱 오류 메시지 출력 (`object_pairs_hook` 중복 차단) | `2` | JSON 사일런트 덮어쓰기 버그 방지 |

> **공유 제품 문자열 주의 (`ECOHMC.KOR.*` · `HYUNDAI.KOR.*` · `ECOHMCSE.KOR.*`):** 현대·기아 Gen5W는 하나의 제품 문자열을 여러 차종이 공유하는 경우가 많습니다. `ECOHMC.KOR.*`뿐 아니라 `HYUNDAI.KOR.*`(`ax1_kr`·`nx4_kr`) 및 `ECOHMCSE.KOR.*`(`ceev_kr`) 공유 제품 문자열에서도 기능표 행만으로 차종·트림·좌석 통풍 유무·HUD 유무를 단정할 수 없으며, 반드시 `profile.json`의 활성 모델(`ro.mobis.targetdir` → `ro.mobis.onebindir`)·22개 순정 파일 지문·실차 Binder/장비 시험으로 범위를 좁혀야 합니다.

---

## 3. HMG-API 차종별 훅 맵 조회 (`integrations/hmg-api/hook_map.py`)

순정 시스템 앱의 클래스명과 메서드명은 난독화·리팩터링으로 펌웨어마다 달라질 수 있습니다. HMG-API는 구현 이름 대신 **`gpm.navigation_status.status`** 같은 안정된 **의미 ID(semantic hook point)**에 계약을 묶고, 각 차종의 `car.json`에서 실제 클래스·메서드 이름을 해석합니다.

[`integrations/hmg-api/hook_map.py`](../../integrations/hmg-api/hook_map.py)는 기준 리비전 `daa083717f07565ba16dc8a4d26291b7d68d3bf4`의 4개 발췌 파일(`navigation-maps/`)만으로 오프라인 검증을 수행합니다.

### 3.1 해석 알고리즘 (`resolve(catalog, base, car)`)

1. **카탈로그 계약 확인 (`core/hookpoints/gpm.json`):** `app == "gpm"`, `package == "com.google.android.projection.sink"`이고, `gpm.navigation_status.status`(`kind="method"`, `of="gpm.navigation_status"`, `find.params=["int"]`, `find.ret="void"`)와 소유 클래스 항목 `gpm.navigation_status`(`kind="class"`)가 각각 정확히 1개씩 존재하는지 검사합니다.
2. **차량 선언 및 미결 항목 차단 (`maps/<vehicle>/car.json`):** `apps` 배열에 `"gpm"`이 정확히 1회 선언되고 `app_files.gpm.package`가 일치해야 합니다. `gpm.navigation_status` 또는 `gpm.navigation_status.status` 중 하나라도 `missing`이나 `unconfirmed`에 들어 있으면 `base/gpm.json`에 기본값이 있더라도 무조건 **`UNBOUND`**로 판정합니다.
3. **개별 병합과 시그니처 검증:** 클래스 항목과 메서드 항목 각각에 대해 `car.names` 덮어쓰기를 `maps/base/gpm.json`보다 우선 적용하되, Java 식별자 문법, 단일 대상 종류(메서드 항목에 `class`/`field` 혼입 금지), `params == ["int"]`, `ret == "void"`, `static is False`(인스턴스 메서드)를 모두 통과할 때만 `BOUND`와 JVM 표기(`L...;->...(I)V`)를 출력합니다.

### 3.2 국내 아이오닉 5 vs 아이오닉 6 오프라인 대조 결과

| 공개 맵 (`navigation-maps/`) | 순정 `HKMC_GPM.odex` MD5 | 해석 결과 | 판정 |
|---|---|---|---|
| 국내 아이오닉 5 (`hyundai/neev/kor/260902`) | `c38a7fd61f90973625401501215375db` | `Lcom/google/android/projection/protocol/NavigationStatus;->navigationStatusCallback(I)V` | `BOUND` |
| 국내 아이오닉 6 (`hyundai/ceev/kor/260902`) | `24889def8c0cd3a081140ca44b0eec73` | `Lcom/google/android/projection/protocol/NavigationStatus;->navigationStatusCallback(I)V` | `BOUND` |

**핵심 교훈:** 두 차종의 GPM 바이너리 해시는 완전히 다르지만 길안내 상태 진입점의 의미 계약은 동일합니다. 따라서 아이오닉 5의 호스트 검증용 `LPD1` 델타를 아이오닉 6에 그대로 적용할 수 없으며, 현행 `0.9.5-r5` `engine=dex`(`porter`) 적용 시에도 대상 순정 DEX에 대한 호스트 `porter`·`dalvik-verify`·네이티브 `qualify-native`·실차 테스트가 필수입니다. 국내 아이오닉 6(`hyundai/ceev/kor/260902`)은 차량 추출본과 독립 체크섬 대조를 기준으로 공식 V039 프로필 4종(`neev`·`ax1`·`nx4`·`ceev`)에 편입되었으며, 공식 암호화 매체의 평문 대조와 실차 테스트(수준 ③·④, 현재 국내형 아이오닉 5 `NEEV`만 수행)는 대기 상태입니다. 여러 차종을 한 번에 조회할 때 단 1개 차종이라도 `UNBOUND`이면 종료 코드 `1`을 반환합니다.

### 3.3 `hook_map.py`의 `BOUND` / `UNBOUND` 판정 경계 6종 (`test_hook_map.py`)

| 입력 시나리오 | 판정 결과 | 종료 코드 | 검증 규칙 (`hook_map.py`) |
|---|---|---:|---|
| 정상 난독화 이름 치환 (`sample.b.N` + 메서드 `x`, `(I)V`, `static=false`) | `BOUND` (`Lsample/b/N;->x(I)V`) | `0` | 클래스·메서드 이름이 바뀌어도 의미 ID와 계약이 일치하면 수용 |
| `car.json`의 `missing` 또는 `unconfirmed` 목록에 포함 | `UNBOUND` | `1` | `base/gpm.json`에 기본 선언이 남아 있어도 미확인 지점은 차단 |
| 인수형 변조 (`["int"]` → `["long"]`) 또는 `static: true` | `UNBOUND` | `1` | 인스턴스 메서드 `(I)V` 계약 위반 시 즉시 거부 |
| 한 항목에 `class`와 `method`/`field`/`constructor` 혼합 선언 | `UNBOUND` | `1` | 소유 클래스 항목과 메서드 항목의 단일 종류 원칙 위반 차단 |
| 카탈로그에 동일 기능 ID 중복 선언 또는 JSON 중복 키 존재 | `UNBOUND` | `1` | `unique_fields` `object_pairs_hook`으로 중복 키 원천 차단 |
| `car.json`의 `apps`에 `"gpm"` 누락·중복 또는 패키지명 불일치 | `UNBOUND` | `1` | `com.google.android.projection.sink` 단일 식별 실패 |

---

## 4. 상류 설계(`PR100` · `hmgapi-wireless-cp-aa` · `HMG-API`) 클린룸 채택 vs 기각 매트릭스

단풍은 상류 커뮤니티(HMG-API, `hmgapi-wireless-cp-aa`, HMG Leafia Plus)의 최신 연구와 PR을 체계적으로 감사한 뒤, **국내형 Gen5W V039 실차 근거에 부합하는 동작만 클린룸 재구현으로 채택**하고, **V039 순정 ABI와 충돌하거나 실익이 없는 항목은 명시적으로 기각**했습니다.

| 상류 아이디어 / 출처 | 단풍 판정 | 단풍의 클린룸 구현 또는 기각 사유 |
|---|---|---|
| **HMG-API `PR100` 길안내 상태 분리 · 잔류 슬롯 보호** | **부분 채택 (클린룸 적응)** | 고정 한국형 순정 구조에 맞춰 `DanpungMainOwner`(`sys.danpung.main` 실제 쓰기 영수증), `DanpungNav`/`DanpungTurn` 스텝 세대 분리, `naviDataGate` 출력 경계로 재설계 |
| **HMG-API `PR100` 주기적 키프레임 워커** | **기각** | 고정 한국형 V039 순정 계기판·HUD는 이벤트 기반 무손실 `0x8006`/`0x8007` 파이프라인으로 충분하며, 주기적 키프레임 워커는 불필요한 CPU·Binder 부하와 상태 경쟁을 유발 |
| **GPM 재시작·부팅 시 무조건 `SOUND_ON` 오디오 복구 훅** | **기각** | `.03-r8.2`에서 STLport 크래시 후 음소거 잔류 가능성을 분석했으나, 시작 시 무조건 `SOUND_ON`을 보내면 운전자의 의도적 음소거·통화·타 오디오 소유자를 강제 덮어씀. 근본 크래시 수정 + 안전 가드 내장 `DanpungAutoProjection`으로 대체 |
| **`hmgapi-wireless-cp-aa` `PR #122` / `HMG-API #372/#392` 무선 `DipoService.resetUSB()` 차단** | **채택 (클린룸 구현)** | V039 순정 `HKMC_DiPO.odex`에서 무선 CarPlay 시작 ~6초 뒤 `resetUSB()` → `requestVBusOffOn()`이 USB 포트를 전원 리셋해 USB Wi-Fi 동글을 끊는 현상을 직접 확인. `DipoService.{bP,cv,cw}`에 `DanpungProjectionOwner.skipWirelessUsbReset()`을 배치(유선 USB CarPlay는 100% 유지) |
| **`hmgapi-wireless-cp-aa` `73c8365e` `comp=5` 핸드오버 뒤 Route Guidance 재구독 & `comp=4` 레이스 보호** | **채택 (클린룸 구현)** | `comp=4` 지연 `disconnected(4)`로부터 `Bridge.sSession=true`를 보호하는 5초 `btAttachPending` 창·자가 복구와 `comp=5` 식별 후 RG 재구독 감시를 `DanpungProjectionOwner`에 통합 |
| **`hmgapi-wireless-cp-aa` `PR #69` (상류 `PR #94`에서 되돌려진 `CP ↔ AA` 전환)** | **기각 (독자 설계)** | 상류 PR #69는 Issue #91로 iPhone 무선 CarPlay를 깨뜨려 되돌려짐. 단풍은 `SwitchCore` 세대 관리 + `RET_NOT_INITIALIZED(0x11)` 시 `DipoService.at.b(0x1c, 0L)`(`stopDipoFallback()`) + `sys.danpung.cp.stopping` 250 ms × 3 장벽으로 가짜 `status=4` 없이 완치 |
| **전역 `ro.protocol.version=15` 승격 (`BluetoothEndpoint >= 15`)** | **기각 (선택적 백포트만 채택)** | V039 `libautoreceiver_infobank.so`(`jni/1.4.1`)에 `onAuthenticationResult` JNI 콜백이 없어 `BluetoothEndpoint >= 15`를 열면 30초 타임아웃으로 신규 AA 페어링이 100% 실패. 전역 `14` 유지 + `WirelessExplorer` 5 GHz 및 무선 `AAC-LC`(`ch 20/21`)만 선택 백포트 |
| **SDP `CLUSTER` 비디오 채널 추가를 통한 3자 AA 차선 유도** | **기각** | VW MIB3(`MAIN` 단독 `34/46`) vs DHU(`CLUSTER` 포함 `0/18`) 대조로 `CLUSTER` 비디오 채널과 구조화 차선 송신이 무관함을 입증 |

---

## 5. 읽기 전용 `projection-observer` 모드 예제 (`integrations/hmg-api/projection-observer/`)

`projection-observer`는 순정 앱을 패치하지 않고 HMG-API의 표준 브로드캐스트(`ACTION_PROJECTION`)를 구독해 화면에 연결·길안내 상태를 표시하는 독립 Android 앱 예제입니다([`integrations/hmg-api/README.md`](../../integrations/hmg-api/README.md)).

| 수신 이벤트 (`event`, `value`) | `ProjectionState` 화면 상태 전이 | 의미적 경계 |
|---|---|---|
| `aa_guidance(1)` 단독 도착 (선행 연결 통지 없음) | 초기 **`통지 대기`** 유지 | 화면이 열린 뒤의 `aa_connected` 없이 선행 상태 추정 금지 |
| `aa_connected(0)` → `aa_guidance(1)` → `aa_guidance(3)` | AA 연결됨 → 안내 중 → 경로 재탐색 | 상태 코드만 전달되며 회전 방향·거리·차선 바이트는 포함되지 않음 |
| `cp_connected(1)` → `aa_disconnected(0)` | CarPlay 무선 연결 유지, AA 안내만 비움 | 프로토콜별 독립 상태 유지 |
| 액티비티 종료 후 재실행 | 초기 **`통지 대기`** | 과거 상태 비저장, 시작 시 차량 질의 미수행 |

> **보안 경계:** `ACTION_PROJECTION` 브로드캐스트에는 송신자 서명 권한이 선언되어 있지 않으므로, 이 예제는 수신값을 제어 명령에 쓰지 않고 단순 화면 표시로만 사용합니다. 또한 `aa_guidance(1)` 신호만으로 단풍의 계기판 차선 띠를 추정할 수 없으며, 실제 차선 표시는 반드시 현재 회전에 속한 방향·추천 바이트가 별도로 도착해야 합니다.

---

## 6. 패키지 공존 정책 요약 및 독립 검증 실행

### 6.1 런타임 패키지 공존 매트릭스 및 `NEMESIS 1.17.4+` `engine=dex` 메서드 단위 체이닝

- **함께 설치 가능 (공존 허용):** `jmk-ambient-sound` (`0.9.3-r1`에서 차단 해제), `jmk-wifi`, `jmk-map-menu`, `usbwifi.hotspot`.
- **동시 설치 차단 (`NEMESIS.data` `depends=` 총 23개 = `usb-handler@>=1.17.4` 1개 + `!conflict` 22개):** `hmgapi.wireless-carplay-aa`, `hmgapi.wireless-carplay-aa-neev-kor`, `jmk-autoplay`, `jmk-autoplay-hud`, 구형 Leafia/단풍·커뮤니티 프로젝션 패키지 18종을 차단합니다([`package_format.py`](../../tools/package_format.py)). 특히 기존 `/system`을 직접 덮어쓴 `jmk-autoplay-hud`가 설치된 차량은 순정 복원(`관찰 E` 사전 절차) 뒤 단풍을 설치해야 합니다([../INSTALL_AND_SAFEMODE_KO.md](../INSTALL_AND_SAFEMODE_KO.md)).
- **`NEMESIS 1.17.4+` (`version=1.3`) `engine=dex` 다중 패키지 체이닝 및 네이티브 `.so` 공존 규칙.** 아래 1~3은 두 패키지 모두 `engine=dex`일 때의 NEMESIS 동작입니다. 단풍 Native의 `[patch.5..11]`은 `engine=exec`이므로 적용되지 않습니다. 같은 앱을 여러 패키지가 연속으로 수정하는 구성은 [Native 검증 범위](profiles-package.md#52-공존-패키지-vs-충돌-차단-depends과-enginedex-체이닝) 밖입니다.
  1. **비충돌 메서드 공존:** 두 패키지가 `engine=dex` 지문 팩으로 같은 시스템 앱(`.odex`)의 **서로 다른 메서드**를 수정하는 경우 NEMESIS가 앞선 패키지의 출력 DEX 위에 후속 패키지의 지문 패치를 순차 합성합니다.
  2. **동일 메서드 충돌 감지:** 두 패키지가 같은 `<class>.<method>`를 동시에 변경하면 `porter`가 `Conflicts with <pkg>: <class>.<method>` 오류로 즉시 설치를 중단해 반쪽 병합을 방지합니다.
  3. **신규 클래스 이름 충돌 자동 개명 (`<name>$nms<pos>`):** 두 패키지가 동일한 이름의 새 클래스를 주입하면 NEMESIS가 `<name>$nms<pos>`로 자동 개명합니다. 따라서 리플렉션(`Class.forName`)으로 단풍 내부 클래스를 동적 조회하는 경로(예: `StartSession`)는 개명 안전성(`renameOk()`) 계약을 전제로 설계되었습니다.
  4. **네이티브 `.so` 다중 패키지 공존(`shared` / `chain_only`):** 복수 패키지가 동일한 네이티브 `.so`를 수정할 때의 무결성·체이닝 처리 조건은 [오디오 포터와 공급 조건](native-audio-porter.md) 및 [네이티브 어셈블리 포터](native-assembly-porter.md)에 정의되어 있습니다.

### 6.2 오프라인 통합 검증 명령

```sh
# 1. JMK 스타일 펌웨어 기능표 CLI 및 경계/오류 시험
python -B integrations/jmk-style/capabilities.py NEEV.KOR.0000.V039.001.260902
python -B integrations/jmk-style/test_capabilities.py

# 2. HMG-API 훅 맵 조회기 (아이오닉 5 vs 아이오닉 6 + 합성 오매핑 시험)
python -B integrations/hmg-api/hook_map.py integrations/hmg-api/navigation-maps \
  hyundai/neev/kor/260902 hyundai/ceev/kor/260902
python -B integrations/hmg-api/tests/test_hook_map.py

# 3. projection-observer 모드 선언·상태 전이 검증 (SDK 지정 시 실제 컴파일까지 확인)
python -B integrations/hmg-api/verify.py
# 선택: 공식 HMG-API SDK 1.1.0-rc.10 (SHA-256 48e362e3…)로 컴파일 검증
# python -B integrations/hmg-api/verify.py --sdk-zip hmgapi-mod-sdk-1.1.0-rc.10.zip \
#   --android-jar "$ANDROID_HOME/platforms/android-35/android.jar"
```

새 차종 포팅 보고서에는 반드시 **`기능표 등록`**, **`훅 맵 계약 일치(BOUND)`**, **`호스트 상태 전이`**, **`대상 차량 실제 이벤트 수신`** 4개 항목을 분리해 기록하세요([../VERIFICATION_KO.md](../VERIFICATION_KO.md)).
