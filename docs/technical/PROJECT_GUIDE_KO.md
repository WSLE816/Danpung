# 단풍 1.0.5-r9 기능별 구현과 관련 문서

[프로젝트 소개](../../README.md) · [호스트별 개발 절차](../BUILD_HOSTS_KO.md) · [기술 문서 지도](README.md) · [릴리스 변경 기록](../CHANGELOG_KO.md)

단풍 `1.0.5-r9`는 국내형 Gen5W V039·V040에 [Native 범용 설치본](native-dex-porter.md) 하나를 배포합니다. 아이오닉 6 V040과 기아 EV6 V040을 포함해 9개 조합에서 순정 파일로 복원 결과를 대조합니다. `libDWireless.so`는 [무선 연결 정책](connection-establishment.md)과 [CarPlay 주 안내 판정](packet-analysis.md#개발판의-carplay-주-안내-판정)을 처리합니다.

[정식 설치본 조립](../BUILD_HOSTS_KO.md#d-정식-출고)에는 `--native-release`를 지정합니다. 현재 개발 소스에서는 Windows에서 조립하고 Linux에서 시험하며, 시험을 통과한 뒤 설치 ZIP이 생깁니다. 새로 설치하면 [공통 공조](climate-103.md)는 켜지고 개발 모드와 로그는 꺼집니다. 무선 CarPlay의 와이드 전체 화면에서 S2를 요청합니다. 업데이트 시 저장한 공통 공조 선택을 보존합니다. 이 옵션을 생략하거나 `--native-test`를 지정하면 [실차 시험본](profiles-package.md#native-정식판과-시험본)을 조립합니다.

## 차종별 기준

[차량과 펌웨어 선택 기준](../../README.md#지원-차량)은 국내형 Gen5W V039·V040입니다. 아래는 등록된 V039 프로필의 화면·공조 사양입니다. 아이오닉 5·캐스퍼·투싼 하이브리드·아이오닉 6의 [V040 프로필](neev-v040.md), [기아 EV6 V040 프로필](../../profiles/kia/cvev/kor/261103/profile.json)과 [미등록 조합의 호환성 검사](profiles-package.md)도 확인하세요.

- **현대 아이오닉 5 ([`hyundai/neev/kor/260902`](../../profiles/hyundai/neev/kor/260902/profile.json), `neev_kr`, 12.3" `1920×720`):** `NEEV.KOR.{0000,S5W_M}.V039.001.260902` 및 공용 `ECOHMC.KOR.{0000,S5W_M}.V039.001.260902`를 지원합니다. AA가 추천 차선을 보내지 않을 때 [순정 차선 구간과 남은 거리](guidance-rendering.md#stock-lanes)를 표시할 수 있습니다.
- **현대 캐스퍼 ([AX1 V039 프로필](../../profiles/hyundai/ax1/kor/260902/profile.json), `ax1_kr`):** 캐스퍼 AX1의 물리 패널은 `1280×720`(@240 dpi)이며, `HKMC_GPM` `MainActivity.az()V` 훅(`fixCompactSurfaceLayout`)으로 순정 `1200×720` `SurfaceView`를 물리 패널 전체인 `1280×720`(`MATCH_PARENT`)으로 확장합니다. 순정 AA 유효 영상 선언은 `800×465`(코덱 `VIDEO_800x480`)이며, `aa_climate=on`일 때는 `compactHeroDpi`(`realDensity=276`)를 적용해 `1920×1080`(`16:9`, 여백 `0`)으로 1.5배 무크롭 풀스크린 슈퍼샘플링합니다. 비와이드 터치는 실제 `SurfaceView`를 분모로 삼아 SDP에 등록된 터치 범위로 변환하며, 비-USM 차량용 `BCM+VR` 이중 시트 백엔드를 지원합니다. 정차·주행 화면 확인은 대기 중입니다.
- **현대 투싼 하이브리드 ([`hyundai/nx4/kor/260902`](../../profiles/hyundai/nx4/kor/260902/profile.json), `nx4_kr`):** `NX4.KOR.{0000,S5W_M}.V039.001.260902` 및 공용 `HYUNDAI.KOR.{0000,S5W_M}.V039.001.260902`(활성 모델 `nx4_kr` 확인, V036 미지원)를 지원합니다. V040에서는 투싼 하이브리드 전용 HEV 기능 설정까지 함께 검증하며, 정차·주행 확인은 대기 중입니다.
- **현대 아이오닉 6 2023 ([`hyundai/ceev/kor/260902`](../../profiles/hyundai/ceev/kor/260902/profile.json), `ceev_kr`):** `CEEV.KOR.{0000,S5W_M}.V039.001.260902`(활성 모델 비어 있거나 `ceev_kr`) 및 공용 `ECOHMCSE.KOR.{0000,S5W_M}.V039.001.260902`(활성 모델 `ceev_kr` 필수)를 차량 추출본과 독립 체크섬 대조 기준으로 지원합니다. [V040 프로필](../../profiles/hyundai/ceev/kor/261103/profile.json)은 두 제품명 모두 활성 모델 `ceev_kr`을 요구합니다. 차량 추출 자료와 공식 암호화 매체 평문 대조는 별도 검증입니다.
- **기타 국내형 Gen5W V039·V040** · Native는 펌웨어와 활성 모델을 확인한 뒤 해당 세대의 편집 규칙을 사용합니다. 호환 후보도 순정 DEX와 네이티브 패치 지점이 맞아야 설치할 수 있습니다. `DanpungAaSide`는 10.25인치 와이드(`1920×720`, `realDensity=200`)를 포함해 `real > 0` 조건에서 Android Auto 공조 화면을 처리합니다. 화면 크기만으로 설치 가능 여부를 판정할 수 없습니다.

## 순정과 상위 프로젝트, 단풍의 역할

표의 순정 열은 V039 기반 비교입니다. 각 구현의 출처와 패치 대상은 [변경 근거 원장](modifications/README.md)에서 추적할 수 있습니다. 등록된 프로필별 검증 결과와 실차에서 확인할 항목은 [검증 범위](../VERIFICATION_KO.md)를 참고하세요.

| 영역 | 국내형 순정 V039 | 상위 프로젝트의 기여 | 단풍 `1.0.5-r9` 변경 및 추가 구현 |
|---|---|---|---|
| **1. 설치·복구·호환** | 읽기 전용 순정 시스템, 무선 권한 XML과 차종별 설정 | NEMESIS 1.17.4 LivePatch의 `engine=exec`와 순정 KitKat 최적화기 | `lp-dex-porter`가 세대별 편집 규칙 7개를 적용해 앱 7개를 변환하고 `lp-native-porter`가 라이브러리 5개를 복원합니다. [패키지 계약](profiles-package.md) |
| **2. 무선 AP·USB Wi-Fi** | 내장 Wi-Fi 미탑재 트림은 유선 프로젝션 전용 | 내장 `wlan0` 또는 특정 외부 핫스팟 중심 | 칩셋·패키지 비종속 **3-Class 범용 USB Wi-Fi**(`builtin` / `usb-wlan0` / 외부 `hostapd`+`DCore netlink-ap` 커널 증명, ACS 채널 역산), [`ApLease`](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/ApLease.java) `3,000 ms` 연결 정보와 프로퍼티·소켓 분리, 콜드부트 `PENDING → READY/STOCK` 경합·서비스 교체 세대 격리·iAP2 100칸 큐 가득 참 유한 재시도·무선 AA 스테일 피어 fail-closed 유휴 확인(`DanpungExistingAp`), 외부 AP CarPlay 테마 확장 |
| **3. 듀얼폰 전환·통화·오디오** | 무선 전환·백그라운드 간섭 미고려, 무선 CP 중 `resetUSB()` VBUS 전원 리셋 발생, `J.a` `status=2` 선송출 레이스, `e/d` `CallStateUpdate` 루프 중 조기 송출 | 기본 무선 세션 및 `libCarPlayAudio.so` AAC/Opus 코덱 제안, 상류 `#16`/`#38` 검토 | 대칭 `AA ↔ CP` 듀얼폰 BT/SPP/공유 AP 보호(`SwitchCore.CP_AFTER_AA_END_MS=20 ms`·`J.b → J.p(2)` `bt.spp-thread-before-status`·SPP 쓰기 1회 재시도), **신규 페어링(`BOND_BONDING → BOND_BONDED`) iPhone 1회(90초) AA → CarPlay 자동 전환(`SwitchCore.freshTakeover`, 역순 도착 포함)**, `Bridge.sSession` `comp=4` `re-attach` 5초 보호, `0x11` → `0x1c` 안전한 정지, 무선 `resetUSB()` 건너뜀, `comp=5` 통화·곡명 서비스 재무장 및 `e/d` 루프 종료 후 **UUID별 통화 상태 격리·종료 후 대기 통화 보호**, `MainAudio` 비토글 자동 재생, 무선 CarPlay 화면 이어읽기 유예(`1,500 ms`), 디코더 오류 코드 `1..3` 필터(상류 `#16`), 콜드부트 첫 영상 `10.2초` 재시도·차량 개입 즉시 취소(`AutoCarPlay`), CarPlay 안내음 자동 보정·`cp_nav_db` 감쇄 및 `101`번 PCM 계측(`navpcm`) · 등록된 9개 프로필에서 일반 모드와 개발 모드 모두 **무선 연결 안정화** 설정을 제공합니다. 기본값은 켜짐이며 공조·테마와 독립적으로 다음 연결부터 반영합니다. |
| **4. 무선 AA 핸드셰이크·오디오** | `ro.protocol.version=14` 고정(Major/Minor 역전, 5 GHz 채널 미명시, PCM 전용) | 표준 GPM 수신 경로 (`jni/1.4.1` 네이티브) | `ro.protocol.version=14` 유지(V039 `onAuthenticationResult` 부재에 따른 BT 페어링 파괴 안전 회피) + `WirelessExplorer` 정방향/5 GHz 채널 교정 + 무선 전용 **`AAC-LC`**(`ch=20, 21`) 추가 광고 + 무선 미디어 오디오 버퍼 `[기본]`/`[크게]`(`24`/`36` 프레임) |
| **5. 계기판·HUD TBT·차선·AR** | 순정 내비 중심, GPM 회전·거리 분리 콜백, 457 m 고정 근접 구간 | `projection_tbt` 네이티브 브리지(`0x22` 레거시 차선) 및 상류 `#101` 지연 회전 검토 | `0x8006/0x8007` 원문 전송([`transport.S`](../../src/kr-aanav/transport.S) 16 KiB/CRC32), [`DanpungMainOwner`](../../src/kr-lanes/DanpungMainOwner.java) 쓰기 영수증, `350 m` 고정/속도 연동 AR 창 + `10..90` 주 막대 · `0..100` 옆 트랩 막대(인덱스 11), **CarPlay `item 10` 생략 구간 파생 TBT(`rawLeg`+`rawTrip`)·`0x5201`/`0x5202` 봉투 시각 직접 게이트·CP 상세차선 거리 라벨 원천 차단·잔류 회전 정리 강화(`clearOwnedTurnOutputs`+`250 ms` 유계 재시도) 및 양자화 반올림 보류 직후 정밀 거리 통과 소거(`DanpungCpStandard.finePassage()`, `cp39`)**, 상류 `#101` 정차 중 지연 `0x5202` 즉시 반영, CarPlay 곡 전환 빈 제목 `""`·일시 포커스 이탈 팝업 보존 및 자동 곡 전환 OFF 오탐 차단(`DanpungMediaPopup`), `comp=5` RG 재구독 · [AA 순정 차선 상태와 변경분 출력](guidance-rendering.md) · [추천 추정 ±50m와 저속 보정](guidance-filters.md) · [주 안내 판정과 근접 회전 방향 보정](packet-analysis.md#개발판의-carplay-주-안내-판정) |
| **6. Android Auto 공조(`Hero`)** | `CarControl`(서비스 13) 미지원, `1920×720 @ 240` / 캐스퍼 `800×465` AA 선언 고정 | `open-android-auto` 프로토콜 정의 참고 | **`DCore climate` + 독립 `DClimateBinder`(`dp-manager/DClimateBinder.jar`, 비공개 `socketpair` `DCB1`, `HKMC_DiPO` 및 `DCarPlay.off` 퓨즈 독립 · `WrapperInit` 계보 인증 · `WrapperMonitor` 타임아웃 내성 · 콜드부트 `backend=none` 재탐색 · `climbridge v=1`)** + **`USM` 및 비-USM 차량용 `BCM+VR` 이중 시트 백엔드(`climprobe v=1`)** + 표준 `CarControl`(`PRIMARY` 그룹·`STEERING_WHEEL_HEAT=289408269`·`IGNITION_STATE`·섭씨 `48`) + 20-슬롯 `0x8003` 증분 병합 + 직접 제어(`ops 23..32`) + **[스마트 시트·핸들(공통 기준 `18 °C`), AA 분할 공조와 자동 맞춤](climate-103.md)** + 와이드(12.3"/10.25") `216` DPI 독립 분리 + **캐스퍼 `SurfaceView` `1200×720 → 1280×720 MATCH_PARENT` 확장 & `1920×1080` (`16:9`, `1.5×`, `realDensity=276`) 풀스크린 슈퍼샘플링·싱글존 `SYNC` 가드** · [공조 전원과 자동 풍량 상태 구분](../../src/kr-lanes/DanpungCcProto.java) |
| **7. CarPlay 공조·테마·표시** | DATC·USM·BCM·VR 서비스, 순정 디스플레이 | LIVI 공조·차량 상태·테마, DiPlay/xcertplay 표시 자료 | 일반·개발 모드 모두 [공통 공조](climate-103.md)를 끄면 S0, 켜면 지원되는 무선 와이드 전체 화면에서 S2와 좌측 독을 요청합니다. S1은 테마 보호 시 가능한 상태입니다. [차량 앱](carplay-vehicle-demo.md)과 [음악 음량 팝업](carplay-music-panel.md)은 세션별 조건을 확인합니다. [차량 조명과 자동 전환](climate-theme.md#차량-조명에-따른-테마-전환) |
| **8. 관리 앱·진단·로그** | 헤드유닛 Android 속성·커널 로그 | NEMESIS Manager 서비스 관리 | 관리 앱 v80과 DCore `103r4`를 사용합니다. [화면 언어와 무선 진단](manager-operations.md), [설정 백업과 복원](manager-103.md#내-설정-백업)을 확인하세요. 기본값은 `log=off`입니다. USB 저장은 한 개의 ZIP으로 묶으며, 직접 기록할 때는 Android Auto 원본도 들어갈 수 있습니다. [자료별 제보 방법](../ISSUE_REPORT_KO.md) |

---

## 시스템 아키텍처 개요

`src/d-native`의 Tier A 라이브러리는 시스템 앱 안에서 차선(`libDLanes.so`), CarPlay(`libDCarPlay.so`), Android Auto(`libDAA.so`), 무선 전환과 CarPlay 주 안내 판정(`libDWireless.so`)을 처리합니다. Tier B 정적 musl 실행기 `bin/DCore`가 속성·관리 명령과 로그·상태 감시·공조 서비스를 담당합니다. [모듈과 프로세스 경계](../ARCHITECTURE_KO.md)

```mermaid
flowchart LR
    Phone["스마트폰 (Android Auto / CarPlay)"]

    subgraph HU["Gen5W 헤드유닛 (Android 4.4.2 KitKat · NEMESIS 1.17.4+ 하이브리드 LivePatch RO 오버레이)"]
        direction TB
        BT["Bluetooth / HKMC_BtSettings / PhoneProjection"]
        AP["dp-usbwifi-provider (3-Class AP 판별 · ApLease)"]
        GPM["HKMC_GPM + libautoreceiver_infobank.so (AA 수신 · CarControl ch 13 · AAC-LC)"]
        DIPO["HKMC_DiPO + Iap2ServerApp + libiap2session/CarPlayCore/Audio/Utils (CP 소유자 · 테마/공조 클라이언트)"]
        DCORE["DCore climate + DClimateBinder (독립 공조 단일 서버 · 비공개 DCB1 socketpair)"]
        NAVI["HKMC_Navi_ExSL (naviDataGate · DanpungTrapBar)"]
        MGR["DanpungManager.apk + dp-logd + dp-native-health (설정 31키와 내부 6키 · 진단 · 링 로그 · 여유 공간)"]
    end

    subgraph OEM["현대·기아 순정 차량 서비스 (OEM Binder · 자체 CAN 송신 없음)"]
        CLU["NavigationCluster (계기판 TBT · 차선 · AR 막대 · HUD)"]
        HVAC["DATCService / USMService / BCMService / VRService (공조 · 시트 · 외기 · 성에)"]
        SYS["ISystemService / IModeManager / IPgsService / AudioFocus (속도 · 기어 · 후방카메라 · 오디오)"]
    end

    Phone <-->|"BT SPP · 5 GHz Wi-Fi · AA/iAP2"| BT
    Phone <-->|"AA 0x8006/0x8007 · ch 13 · Audio"| GPM
    Phone <-->|"CP 0x5201..0x5204 · AirPlay · VS"| DIPO
    AP -.->|"kr.danpung.grt.usbwifi.v1 (ApLease)"| GPM
    AP -.->|"sys.danpung.grt.ap"| DIPO
    BT <-->|"SwitchCore · libDWireless.so · sys.danpung.cp.stopping"| DIPO
    GPM <-->|"DCL1"| DCORE
    DIPO <-->|"DCL1"| DCORE
    GPM -->|"sys.danpung.main · TRAPBAR"| NAVI
    DIPO -->|"sys.danpung.main · TRAPBAR"| NAVI
    GPM -->|"updateTBTInfo / updateLaneInfo"| CLU
    DIPO -->|"updateTBTInfo / updateLaneInfo"| CLU
    NAVI -->|"updateTBTTrapInfoNew / 게이트"| CLU
    DCORE <-->|"DClimateBinder 공조 읽기/직접 제어/외기 푸시"| HVAC
    GPM -.->|"속도 · 안전 가드 · 오디오 포커스"| SYS
    DIPO -.->|"후방카메라 · 통화 · MainAudio"| SYS
    MGR -.->|"settings.conf · persist/sys.danpung.*"| HU
```

## 주제별 문서 찾기

### 1. 핵심 안내 · 아키텍처 · 연구 · 포팅

| 문서 | 다루는 내용 |
|---|---|
| [시스템 아키텍처](../ARCHITECTURE_KO.md) | Gen5W LivePatch 토폴로지, 프로세스 맵, `DCL1`·`DCB1`·`ApLease`·프로퍼티 IPC, 무선·길안내·공조 종단 간 데이터플로우 |
| [연구 방법론 및 정량 실험](../RESEARCH_KO.md) | AA `0x8006` 차선 존재성(`0/416` vs `34/46` vs `0/18`), AR 막대 수식, 외기 시트 결정표, DPI 수학, `ro.protocol.version` 14 vs 15 매트릭스 |
| [엔지니어링 진화사와 20가지 핵심 통찰](../research/EVOLUTION_AND_INSIGHTS_KO.md) | 순정 V039 → Leafia KR → Danpung `0.8.0-r6c`..`0.9.4-r5` 진화 연대기 + 실차·적대적 리뷰에서 발굴한 플랫폼 함정과 기각된 가설 |
| [다른 차종 포팅 실습](../PORTING_KO.md) | 새 Gen5W 차종의 순정 지문 추출, `NEMESIS 1.17.2+` `engine=dex` 지문 팩·`overrides/` 및 네이티브 5종 어셈블리 포팅 절차, V039 기준 4개 프로필([아이오닉 5](../../profiles/hyundai/neev/kor/260902/profile.json) · [캐스퍼 `AX1`](../../profiles/hyundai/ax1/kor/260902/profile.json) · [투싼 하이브리드 `NX4`](../../profiles/hyundai/nx4/kor/260902/profile.json) · [아이오닉 6 `CEEV`](../../profiles/hyundai/ceev/kor/260902/profile.json)) |
| [비공개 보관소 구성 및 순정 `/system` 추출](../PRIVATE_VAULT_SETUP_KO.md) | 비공개 입력 구조, 읽기 전용 추출 USB(`--stock-extract-only`), API 17 v1 서명 키 발급, 클린룸 검증과 설치 ZIP 조립 |
| [단풍 앱 사용 안내](../USER_GUIDE_KO.md) | `Danpung Manager` 7개 탭 전체 기능, 설정 설명, 와이드/캐스퍼 `1280×720` DPI·공조 비교표, 외기 온도 시트 전환, 스크린샷 안내 |
| [설치 · 업데이트 · 안전 모드 · Hero UI 안내](../INSTALL_AND_SAFEMODE_KO.md) | `NEMESIS 1.17.4+` 하이브리드 LivePatch 원리, 기존 `/system` 패키지 제거 경로(`jmk-autoplay-hud` 선복원 포함), `Wipe NEMESIS` 경고, 비상 안전 모드 USB, AA `Hero` UI 활성화·원복 |
| [정식 릴리스 변경 기록](../CHANGELOG_KO.md) · [이전 변경 기록](../changelogs/README.md) | `1.0.0-r4`에서 `1.0.1-r7`까지의 변경 사항, Native 설치 ZIP 구성과 검증 범위 |
| [공개본 검증 결과](../VERIFICATION_KO.md) · [차량 연결 확인표](../CONNECTION_CHECK_KO.md) | 호스트/빌드/실차 검증 범위 분리, 정차·주행 차량 연결 체크리스트 |
| [문서·작업 이력 분류 정책](../DOCUMENTATION_POLICY_KO.md) | 공개 저장소(`docs/`)와 비공개 작업 이력(볼트 `history/`) 경계, 승격 절차, 절대 금지선 |
| [개발 에이전트 작업 안내](../../AGENTS.md) | 하위 디렉터리 지도, 도메인별 검증 명령, 3계층 귀속·클린룸·프라이버시 규칙 |

### 2. 세부 기술 설계 문서 (`docs/technical/`)

| 분야 | 기술 문서 |
|---|---|
| **총괄 · 근거** | [순정 대비 변경 설계 개요](README.md) · [기준 펌웨어 13개 패치 대상 근거](stock-changes-evidence.md) · [전체 변경 항목 1:1 공학 근거 원장](modifications/README.md) |
| **길안내 · 계기판** | [AA·CP 패킷 분석과 실제 출력 바이트](packet-analysis.md) · [차선 프레임·회전 렌더링](guidance-rendering.md) · [상태 전이·잔여거리·소유권·AR 막대](system-lifecycle.md) |
| **무선 연결 · 전환 · 오디오** | [3-Class 무선 AP 제공자](wireless-provider.md) · [증상별 무선 연결 수정 총괄](connection-fixes.md) · [최초 연결·협상·재접속](connection-establishment.md) · [양방향 기기 전환(`AA ↔ CP`)](connection-handover.md) · [화면·오디오 복구 및 `AAC-LC` 버퍼](connection-audio-recovery.md) · [프로젝션 런타임 정책](projection-runtime.md) |
| **공조 · 테마** | [AA `Hero` 공조(`CarControl`) · CarPlay 공조 · 테마 인터페이스](climate-theme.md) |
| **관리 앱 · 설정 · 운영** | [관리 앱 · DCore 브리지 · 진단 로그](manager-operations.md) · [설정 31키와 내부 6키 · 은퇴 24키 · 정리 대상 62개](settings-reference.md) · [내부 저장공간 조사·비교](storage-inventory.md) |
| **포팅 · 빌드 · 연동 · 검증** | [차종 프로필과 LivePatch 패키지 계약](profiles-package.md) · [네이티브 어셈블리 포터](native-assembly-porter.md) · [CarPlay 오디오 포터·코덱 감사](native-audio-porter.md) · [빌드 툴체인 · 바이너리 재현](build-toolchain.md) · [HMG-API · JMK 연동 경계](integration-interfaces.md) · [시험별 입력·기대값·검증 한계](verification.md) |

### 3. 툴체인 · 외부 연동 · 네이티브 변경 근거

- **관리 코드 · 네이티브 · 앱 · 종단 간 체인 재빌드:** [개발 도구 개요](../../toolchain/README.md) · [종단 간 클린룸 체인 리빌드](../../toolchain/chain/README.md) · [관리 코드 포팅 실습](../../toolchain/managed/README.md) · [차종별 모듈](../../toolchain/managed/차종별모듈.md) · [ARM 공조·테마 빌드](../../toolchain/native-features/README.md)
- **외부 생태계 연동:** [HMG-API 연동](../../integrations/hmg-api/README.md) · [HMG-API 훅 맵](../../integrations/hmg-api/HOOK_MAP_KO.md) · [JMK 방식 기능표](../../integrations/jmk-style/README.md)
- **iAP2 네이티브 경계 검사 (`[patch.2]` `libiap2session.so`):** [네이티브 변경 근거 및 TLV 경계 검사](modifications/native-config-and-runtime.md)
