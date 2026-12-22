# 순정 Gen5W에서 단풍으로 — 기술 문서 가이드

[1.0.3-r4 안내](manager-103.md) · [AA 분할과 스마트 공조](climate-103.md) · [CarPlay 음악 음량 팝업](carplay-music-panel.md) · [CarPlay 차량 데모](carplay-vehicle-demo.md) · [미디어와 길안내](audio-focus-resume-103.md)

단풍 `1.0.3-r4`는 국내형 Gen5W V039·V040에서 [Native 범용 설치 ZIP 하나](native-dex-porter.md)를 사용합니다. 복원 검증 기준은 V039 네 차종(아이오닉 5·캐스퍼·투싼 하이브리드·아이오닉 6)과 V040 다섯 차종([아이오닉 5·캐스퍼·투싼 하이브리드·아이오닉 6](neev-v040.md)와 [기아 EV6](../../profiles/kia/cvev/kor/261103/profile.json))입니다. 미등록 차량도 [펌웨어·활성 모델과 순정 파일](profiles-package.md)에 따라 호환 후보로 검사합니다.

순정 프레임워크는 회전·거리 콜백, 계기판·HUD 출력과 공조 서비스를 제공합니다. 단풍은 NEMESIS와 상위 프로젝트의 프로젝션 기반 위에서 한국형 계기판 안내·공조·연결을 구현합니다. [변경 근거 원장](modifications/README.md)에서 세 계층의 출처를 확인합니다.

개발을 시작할 때는 [OS별 빌드 가이드](../BUILD_HOSTS_KO.md)를 먼저 읽습니다. Windows에서 편집·호스트 빌드·패스트 조립을 진행하고 ARM QEMU와 엄격 회귀, 정식 출고 체인은 Linux x86-64 또는 WSL2에서 확인합니다. Linux에서는 같은 환경에서 이어서 진행할 수 있습니다. macOS의 로컬 검사 범위와 Linux 인계 조건도 가이드에 정리했습니다.

정식 출고본의 구성과 검증 범위는 [변경 기록](../CHANGELOG_KO.md)을 따릅니다. 개발 체크아웃의 [패키지 버전](../../tools/package_format.py), [관리 앱 버전](../../toolchain/manager/release.json)과 Git 커밋은 따로 확인합니다. 설치 ZIP에는 `NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json`이 들어갑니다. 대응 소스는 같은 버전·커밋의 공개 저장소에서 제공합니다.

---

## 1. 기준 플랫폼: 순정 Gen5W V039의 동작 구조와 제약

단풍의 모든 설계 선택은 기준 플랫폼의 물리적·소프트웨어적 제약에서 출발합니다.

| 계층 | 국내형 V039 공식 4차종(`neev_kr` · `ax1_kr` · `nx4_kr` · `ceev_kr`) 순정 구성 | 단풍 설계에 미치는 결정적 제약 |
|---|---|---|
| **하드웨어 / OS** | Telechips TCC803x (ARMv7-A, 32비트 리틀엔디언), Linux 3.10, **Android 4.4.2 KitKat (API 19)** | `DEX035` 바이트코드만 허용, `dexopt` 프리검증 스킵 vs 런타임 `0xed` 함정(`dalvik-verify` 필수), `mksh` + 최소 `toolbox`(히어독·GNU 유틸리티·`mv -f` 부재), `LocalSocketImpl.accept()` FD 누수 버그 존재 |
| **시스템 앱 형식** | **pure-odexed Dalvik** (`/system/app/*.apk` 내부에 `classes.dex` 없음, 형제 `.odex` 직접 로드) | `.apk` 교체만으로 코드를 바꿀 수 없고 `/system/app/<App>.odex` 자체를 Native의 `engine=exec` 포터와 순정 `dexopt`가 만든 출력으로 바인드 마운트해야 함 |
| **무선 프로젝션 차단** | `onebin/{neev_kr,ax1_kr,nx4_kr,ceev_kr}/featurexml.cfg`에 3개 무선 권한 제외 행 존재, `/system/etc/permissions/` XML 4종 부재, 무선 `persist.*` 미설정, 내장 Wi-Fi 칩 부재 | 제외 행 선택 주석 + `tmpfs` 심볼릭 링크 팜으로 4종 XML 주입 + 4개 무선 속성 + 내장/USB `wlan0`/외부 AP 3계층 판별 필요 |
| **OEM Binder 서비스** | `NavigationCluster`, `DATCService`, `USMService`, `BCMService`, `VRService`, `BTCM`, `ISystemService` | 비공개 Binder ABI(예: `IBCMListener` `0x25`/`0x27` `out byte[]` 미응답 시 부트루프, 한국형 신형 공조 `16.5..27.5 °C`, 싱글존 `SYNC` 유무)를 지문으로 사전 검증 후 호출 |
| **런타임 패치** | `NEMESIS 1.17.2+` LivePatch 1.3, `engine=exec` 및 `engine=dex` | 두 패치 실행기는 `DANPUNG_LP_MANIFEST_V2` 슬롯으로 역할별 외부 표를 검증합니다. 1.17.4의 [캐시 키](profiles-package.md#21-nemesis-livepatchc의-chain_key-캐시-함정과-4-kib-rodata-각인)는 `engine=dex`에 앱별 팩 지문을, `engine=exec`에 패키지 버전과 실행 파일 및 인자를 반영합니다. |

---

## 2. 3계층 소유권 분리: 순정 · 상위 커뮤니티 · 단풍

기술 문서를 읽거나 다른 차종으로 포팅할 때는 **"무엇이 순정이고, 무엇이 상위 프로젝트에서 이어받았으며, 무엇이 단풍의 고유 판단인가"**를 혼동하지 않아야 합니다. 최종 복원 파일과 순정 파일의 바이트 차이는 2층과 3층을 모두 포함합니다.

| 층 | 소속 주체 | 포함 구성요소 및 근거 | 라이선스 / 경계 |
|---|---|---|---|
| **1층 · 차량 순정** | 현대모비스 / OEM (`1.0.3-r4` 기준 `V039.001.260902` 4차종 · `V040.001.261103` 5차종, 공용 이미지의 경우 활성 모델 확인) | 22개 기준 파일(`HKMC_GPM`, `HKMC_DiPO`, `HKMC_Navi_ExSL`, `Iap2ServerApp`, `PhoneProjection`, `Bluetooth`, `HKMC_BtSettings` 각 APK·ODEX, 5개 `.so`, `com.broadcom.bt.jar`, `com.hkmc.software.wifi.module.xml`, `onebin/<model>/featurexml.cfg`) | 독점 OEM 자산. 저장소에는 파일 지문·계약만 수록하며 원본 바이너리·역어셈블 본문은 일절 포함하지 않음 |
| **2층 · 상류** | HMG Leafia Plus, NEMESIS, Open-HMG, LIVI, xcertplay·DiPlay, open-android-auto / aasdk | 무선 프로젝션·`EV_LANES=0x22` 콜백, 설치 엔진, CarPlay 차량 상태·테마, 표시 기하·plist·TLV, AA CarControl 정의 | `[patch.1]`의 Open-HMG 부분은 AGPL-3.0입니다. DiPlay·xcertplay 번역 코드와 LIVI 고지의 실제 파일 경계는 [출처 원장](../../THIRD_PARTY.md)을 따릅니다. |
| **3층 · 단풍** | `src/d-native/`, `src/kr-*` | Rust 런타임, 한국형 차선·공조·소유권·미디어 정책, 무선 전환, 조립 포터와 관리 앱 | 독자 소스는 GPL-3.0-or-later입니다. `libDCarPlay.so`와 이를 포함한 설치 USB ZIP의 실효 배포 조건은 GPL-3.0-only입니다. [배포 고지](../../NOTICE.md) |

Tier A의 `#![no_std]` ARMv7 DSO 네 개는 `/system/lib/`에 마운트합니다. Rust `alloc` 크레이트와 `realloc`을 사용하지 않고 크기가 변하는 컨테이너는 `Fallible*` 할당 실패를 호출자에게 반환합니다. `libDLanes.so`는 차선, `libDCarPlay.so`는 Core·iAP2 세션 정책과 `d-danpung-cp`·`DiPlay` 기반 표시/차량 상태 확장, `libDAA.so`는 AA 수신기·공조 클라이언트를 담당합니다. `libDWireless.so`는 [무선 연결 정책](connection-establishment.md)과 [CarPlay 주 안내 판정](packet-analysis.md#개발판의-carplay-주-안내-판정)을 맡습니다. Tier B의 `bin/DCore`는 정적 musl 멀티콜로 `prop`, `ctl`, `hook`, `usbwifi`, `health`, `climate`, `logd`를 제공합니다. [공유 런타임](../../src/d-native/crates/d-kitkat-rt/src/containers.rs) · [운영 명령](manager-operations.md)

---

## 3. 핵심 아키텍처 다이어그램 3종

### 3.1 길안내 · 차선 · 계기판/HUD 출력 파이프라인

[1.0.1-r7 안내 보정과 AA 필터](guidance-filters.md)에서 공통 도착·터널 보정, AA 프리셋과 TOML, 독립적인 차선·회전교차로·경고 막대 설정을 설명합니다. [관리 앱 화면과 실제 메뉴](../USER_GUIDE_KO.md) · [자동 오류 기록과 보관 조건](incident-logs.md)

```mermaid
flowchart LR
    Phone["스마트폰 내비 앱"] --> Vid["센터 디스플레이 영상"]
    Phone -->|"AA 0x8006 STATE / 0x8007 POSITION"| NativeAA["libautoreceiver_infobank.so (transport.S)"]
    Phone -->|"CP 0x5201 경로 · 0x5202 회전 · 0x5204 차선"| NativeCP["libiap2session.so (iap2-session · r2 실차 확인 대기)"]

    NativeAA -->|"BEGIN/CHUNK/COMMIT(CRC32)/END"| GPM["HKMC_GPM (DanpungNav · Bridge · Standard)"]
    NativeCP -->|"Iap2NotiMsg"| DiPO["HKMC_DiPO (CpStandard · CpLaneSet)"]

    GPM --> MainOwn["DanpungMainOwner (sys.danpung.main 영수증)"]
    DiPO --> MainOwn
    GPM -->|"81B 차선 프레임"| LaneGate["HKMC_Navi_ExSL (naviDataGate)"]
    DiPO -->|"81B 차선 프레임"| LaneGate
    GPM -->|"TRAPBAR (10..100)"| TrapBar["HKMC_Navi_ExSL (DanpungTrapBar idx 11)"]
    DiPO -->|"TRAPBAR (10..100)"| TrapBar

    MainOwn -->|"updateTBTInfo (주 회전 · 근접 막대)"| Clu["NavigationCluster (계기판 · HUD)"]
    LaneGate -->|"updateLaneInfo (작은 차선 띠)"| Clu
    TrapBar -->|"updateTBTTrapInfoNew (순정 단속 경고 우선)"| Clu
```

### 3.2 `NEMESIS 1.17.2+` 무수정 하이브리드 LivePatch 설치·부팅 마운트 파이프라인

```mermaid
flowchart TD
    Install["USB / Manager 설치 (packages/danpung.zip, version=1.3)"] --> Pre["scripts/pre.sh: wrapper=1 · KOR V039·V040 · 프로필 판정 · automotive 11심볼 · 구형 잔여물 차단"]
    Pre --> Prepare["lp_prepare() · [patch.1..4, 13] 네이티브 5종 · bin/lp-native-porter"]
    Prepare --> Apps{"[patch.5..11] 앱 7개 · 설치 ZIP의 방식"}
    Apps -->|Fast 비교용| Fast["bin/lp-danpung · 순정 지문별 LPD1"]
    Apps -->|Universal 비교용| Universal["engine=dex · 세대별 Java 포터"]
    Apps -->|Native 정식판| Native["bin/lp-dex-porter · 순정 ODEX와 DNP1 규칙"]
    Fast --> Config["[patch.12] featurexml.cfg · bin/lp-danpung"]
    Universal --> Config
    Native --> Config
    Config --> Commit["lp_commit(): /data/nemesis/livepatch/{out,table} 커밋 + scripts/post.sh (settings · ADB 보정 · 구형 정리)"]

    Boot["헤드유닛 부팅 (init -> /system/bin/app_process --zygote)"] --> Wrapper["NEMESIS 래퍼: nemesis boot-apply 동기 실행"]
    Wrapper --> Counter{"부팅 실패 카운터 (tries>2 / zy>3 / safe=1)?"}
    Counter -->|"예 (안전 모드)"| StockBoot["lp_unmount_all() -> 100% 순정 /system 부팅"]
    Counter -->|"아니오 (정상)"| Verify["LP_LOWER 비재귀 순정 바인드로 stock_md5 & out_md5 전수 검증"]
    Verify --> Bind["[patch.1..13]: MS_BIND | MS_REMOUNT | MS_RDONLY 단일 파일 마운트"]
    Verify --> Farm["[file.1..8] 권한 XML 4개와 DSO 4개, 선택형 어댑터는 다음 슬롯"]
    Verify --> Props["[prop.1..4]: persist.ium.support · iap2.wifi · iden.wireless · wifi.state"]
    Bind --> Zygote["exec /system/bin/app_process.real -> boot_completed 5초 후 lp_boot_ok() (tries=0)"]
    Farm --> Zygote
    Props --> Zygote
```

### 3.3 무선 AP · `AA ↔ CP` 전환 · 공조/테마 IPC 파이프라인

1.0.0-r4의 [USB Wi-Fi 지원 패키지와 동글 판정](usb-wifi-packages.md), [AP에서 AA·CP 수신 예외를 유지하는 조건](wireless-provider.md), [아이오닉 6 V040 등록 기준](neev-v040.md)을 함께 확인하세요.

```mermaid
flowchart LR
    subgraph RootDaemons["루트 서비스 (uid=0, 9개 트램펄린 -> DCore)"]
        WifiSvc["dp-usbwifi-provider ([service.0] DCore usbwifi · ApLease · nl80211)"]
        LogSvc["dp-logd ([service.1] DCore logd · 상시 상세 필터)"]
        HealthSvc["dp-native-health ([service.2] DCore health)"]
        ClimateSvc["dp-climate ([service.3] DCore climate 단일 서버)"]
        Ctrl["DCore ctl (control.sh 트램펄린 · hook pre/post/preun/postun)"]
    end

    Mgr["DanpungManager.apk (무권한 7탭)"] -->|"NEMESIS 루트 브리지"| Ctrl
    Ctrl <-->|"settings.conf · persist/sys.danpung.*"| LogSvc

    subgraph SysApps["시스템 앱 (uid=1000)"]
        PP["PhoneProjection (SwitchCore · HolderTable)"]
        BT["Bluetooth (BTCM 대칭 보호 · RFCOMM 재수신)"]
        GPM["HKMC_GPM (AA · CarControl ch 13 · AAC-LC)"]
        DiPO["HKMC_DiPO (CP Owner · DCoreClimateClient · Theme)"]
        IAP2["Iap2ServerApp (ThemeGate 20s · getComponentInfo)"]
    end

    WifiSvc -->|"sys.danpung.grt.ap + ApLease 소켓"| PP
    WifiSvc -->|"ApLease (SO_PEERCRED)"| GPM
    WifiSvc -->|"ApLease (SO_PEERCRED)"| DiPO
    WifiSvc -->|"ApLease (SO_PEERCRED)"| IAP2

    PP <-->|"SwitchCore · sys.danpung.cp.stopping"| DiPO
    PP <-->|"SPP 준비 · 0x834 가드"| BT
    GPM <-->|"DCL1"| ClimateSvc
    DiPO <-->|"DCL1"| ClimateSvc
    ClimateSvc <-->|"DCB1 · socketpair"| BinderBridge["DClimateBinder"]
    BinderBridge <-->|"Binder (CarApi 지문 검증)"| OEM["DATCService · USMService · BCMService · VRService"]
```

---

## 4. 사용자가 보는 변화와 개발자가 바꾼 지점

| 영역 | 순정 또는 기존 경로의 한계 | 단풍의 동작과 근거 | 심화 문서 |
|---|---|---|---|
| **무선 프로젝션 활성화** | `featurexml.cfg` 제외 3행, 권한 XML 4종 부재, 무선 속성 미설정, 내장 Wi-Fi 미탑재 | 일치하는 3행만 선택 주석 처리하고 4종 XML·4개 속성을 LivePatch로 제공. 내장/USB `wlan0`/외부 AP를 3계층 자동 판정하며 순정 담당 AP는 절대 덮어쓰지 않음 | [stock-changes-evidence.md](stock-changes-evidence.md) · [wireless-provider.md](wireless-provider.md) |
| **무선 성립 · 전환 · 화면 · 오디오** | BT 재접속 지연(`IllegalAccessError` 포함), `ro.protocol.version=14` 5 GHz 누락, `CP → AA` `0x11` 실패, CarPlay `resetUSB()` VBUS 차단, `MainAudio` 무음, 무선 CarPlay 화면 일시 정지·안내음 끊김 | `Bluetooth` 10개 훅 정합 및 7-DEX `dalvik-verify`, `WirelessExplorer` 5 GHz 교정·무선 전용 `AAC-LC`(`ch 20/21`)·버퍼 `24/36` 선택 백포트(`BluetoothEndpoint >= 15`는 ABI 보호 위해 제외), `stopDipoFallback(0x1c)`, `skipWirelessUsbReset`, `MainAudio` 비토글 자동 재생, 무선 CarPlay 화면 이어읽기 유예(기본 상한 `1,500 ms`) 및 상시 `cp.link.*` 진단, CarPlay 안내음(`AltAudio 101`) 도착 신호 보존·Opus 1회 부분 부족 유예, `[patch.13]` `libCarPlayUtils.so` 내장 변환기 보존(스텁 차종 한정 선택형 `libev6aac.so`) | [connection-fixes.md](connection-fixes.md) · [connection-establishment.md](connection-establishment.md) · [connection-handover.md](connection-handover.md) · [connection-audio-recovery.md](connection-audio-recovery.md) · [native-audio-porter.md](native-audio-porter.md) |
| **AA 추천 차선 · 회전 · 거리** | 레거시 `0x22` 콜백의 방향별 추천 소실, 서로 다른 콜백 간 스텝·거리 어긋남, 잔류 화살표(`primary=-1`) | `0x8006/0x8007` 원문 전달(`BEGIN/CHUNK/COMMIT/END`)과 `DanpungNav`로 방향별 추천 보존. 레거시 `0x22`는 중립 유지(추정 금지). `DanpungMainOwner` 영수증으로 잔류·오삭제 차단 | [packet-analysis.md](packet-analysis.md) · [guidance-rendering.md](guidance-rendering.md) · [system-lifecycle.md](system-lifecycle.md) |
| **CarPlay 회전 · 차선 · 미디어** | 회전 기하·실제 거리·차선 세트가 분리된 iAP2 메시지로 도착, 강조 각도가 일반 목록에 빠질 수 있음, 회전 해제 후 늦은 경로 갱신·곡 전환 팝업 부재 | `DanpungCpStandard`로 이번 갱신의 직접 거리를 우선 사용하고 누락 시 제한적 구간 거리 복원(`guidanceMeters()`)·회전 해제 후 늦은 경로 갱신 차단을 적용하며, `DanpungCpLaneSet`에서 일반·강조 각도 합집합 계산 및 다음 회전 차선 배제(네이티브 생산자 `iap2-session`은 2026-12-01 NEEV `0.9.4-r5` 실차 확인 및 당시 `0.9.5-r5` NEEV 정차 확인, 타 차종 수준 ①·②). `DanpungMediaPopup`(`media_auto_popup`)으로 곡 전환·되감기 계기판 팝업 연동 | [guidance-rendering.md](guidance-rendering.md) · [modifications/native-config-and-runtime.md](modifications/native-config-and-runtime.md) |
| **계기판 근접 AR 막대 · HUD** | 큰 회전, 작은 차선 띠, 옆 거리 막대, 단속 경고가 서로 다른 자원과 단위를 사용 | 실제 거리로 근접 창(`350 m` 또는 속도 연동)을 판정하고 표시 라벨만 반올림. `TRAPBAR`로 인덱스 11 옆 막대를 임대하되 순정 단속 경고가 활성화되면 즉시 양보 | [system-lifecycle.md](system-lifecycle.md) |
| **AA Hero·CarPlay 공조와 테마** | 공조 버튼 표시와 OEM 쓰기 승인은 서로 다른 단계 | AA는 `CarControl` 채널 13, CarPlay는 S0/S1/S2 세션 정책과 화면·오디오 설정(`cp_scale`·`cp_dock`·`cp_fps`·`cp_nav_db`)을 사용합니다. `LEGACY_JAVA`(`DCC4`) 폴백을 제거하고 `DCore climate`와 독립 `DClimateBinder` 단일 경로(Fail-Closed)로 `USM` 및 캐스퍼 `BCM+VR` 이중 시트 백엔드(`climprobe v=1`)를 통합합니다. 캐스퍼 AA는 `MainActivity.az()V` `1280×720` 풀스크린 확장과 `1920×1080 (16:9)` `1.5×` 무크롭 슈퍼샘플링을 적용합니다. | [공조와 화면 정책](climate-theme.md) |
| **설치·설정·진단** | 단일 로그나 설정 파일만으로는 어느 프로세스가 요청을 처리했는지 확인하기 어렵습니다. | 공개 설정·은퇴 키·정리 대상은 [설정 스키마](../../src/d-native/schema/danpung_contract.toml)에서 확인합니다. 런타임 `mksh` 본문을 제거하고 9개 트램펄린과 `bin/DCore`로 완전 이관했으며, 관리 앱은 모듈별 퓨즈와 실제 설정을 표시합니다. | [설정 사전](settings-reference.md) · [관리와 진단](manager-operations.md) · [자동 오류 기록](incident-logs.md) |
| **빌드 · 타 프로젝트 연동 · 포팅** | 펌웨어마다 클래스명·오프셋·ABI가 달라 수동 패치 재현과 타 차종 이식이 어려움 | 결정적 17단계 클린룸 파이프라인(JDK 17/API 18/D8/AAPT2/smali 2.5.2/GCC-13/Zig `0.17.1` + `dalvik-verify` + `porter-fp`), `LPD1` 델타 및 `vehicle_port.py`, HMG-API 훅 맵·JMK 기능표 연동 예제 | [build-toolchain.md](build-toolchain.md) · [integration-interfaces.md](integration-interfaces.md) · [../PORTING_KO.md](../PORTING_KO.md) |

---

## 5. 차선이 비었을 때 먼저 확인할 3대 진단 게이트

실차나 로그에서 작은 차선 띠가 비어 보일 때는 코드를 고치기 전에 아래 세 질문을 순서대로 확인해야 합니다.

1. **원본 패킷에 차선 필드가 실제로 들어 있었는가?** 국내 기준 환경에서 수집·분석한 AA `STATE` `416`건에는 알려진 차선 필드가 없었던 반면, 공개 VW 표본은 `46`건 중 `34`건에 필드가 존재했습니다. 비교 단위는 개별 메시지이며 지도 앱·도로·차종 전체의 지원율을 뜻하지 않습니다([packet-analysis.md](packet-analysis.md)).
2. **어느 방향을 추천했는가가 보존되었는가?** 합성 예에서 `'직진 비추천, 좌회전 추천'`은 `status=0e`, `'직진 미지정, 좌회전 추천'`은 `status=06`이지만 두 경우 모두 화살표 슬롯은 `07 01 00`으로 동일합니다. 화살표 개수만 보면 이 차이를 놓칩니다. 실행 가능한 예제는 [`examples/PacketWalkthrough.java`](examples/PacketWalkthrough.java)에서 직접 확인할 수 있습니다.
3. **그 회전이 아직 현재 표시 소유 대상인가?** 표시 가능한 차선이어도 앞당겨 온 다음 회전 소속이면 현재 거리와 결합할 수 없으며, 다른 프로젝션(`AA ↔ CP`)이나 순정 내비가 이미 주 표시를 가져간 뒤에는 이전 세션의 늦은 종료 콜백이 새 표시를 지울 수 없습니다([system-lifecycle.md](system-lifecycle.md) · [`examples/connection_replay.py`](examples/connection_replay.py)).

---

## 6. 문제·질문 중심 읽기 지도 및 전체 문서 링크 맵

### 6.1 질문별 빠른 진입점

- **"순정 V039 13개 패치 대상에서 정확히 어느 클래스·메서드·오프셋이 바뀌었는가?"** → [stock-changes-evidence.md](stock-changes-evidence.md) · 100% 1:1 개별 훅/오프셋/스크립트 원장: [modifications/README.md](modifications/README.md)
- **"무선 연결이 왜 안 붙거나 기기 전환·오디오에서 멈췄는가?"** → [connection-fixes.md](connection-fixes.md) → [connection-establishment.md](connection-establishment.md) → [connection-handover.md](connection-handover.md) → [connection-audio-recovery.md](connection-audio-recovery.md) → [wireless-provider.md](wireless-provider.md)
- **"휴대전화 바이트가 왜 계기판에서 그 화살표·추천색·거리 막대로 그려지는가?"** → [packet-analysis.md](packet-analysis.md) → [guidance-rendering.md](guidance-rendering.md) → [system-lifecycle.md](system-lifecycle.md)
- **"AA Hero 공조 레일, 외기 시트 자동 선택, 216 DPI, CarPlay 공조·테마가 어떻게 동작하는가?"** → [climate-theme.md](climate-theme.md)
- **"NEMESIS 1.17.2+ 하이브리드 LivePatch(`lp-native-porter` 5종 0-LPD + `lp-danpung` + `engine=dex` `porter`), 2-Tier 호환과 안전 모드, 설치 거부 코드 및 일반 기록 OFF 장애 진단의 내부 원리는?"** → [profiles-package.md](profiles-package.md) · [native-assembly-porter.md](native-assembly-porter.md) · [native-audio-porter.md](native-audio-porter.md)
- **"공개 설정과 내장 정책, 무권한 관리 앱, `DCore logd` 순환 로그, USB 진단 보고서의 전체 규격은?"** → [settings-reference.md](settings-reference.md) · [manager-operations.md](manager-operations.md) · [storage-inventory.md](storage-inventory.md)
- **"소스에서 직접 빌드하고 Dalvik/ARM 함정을 피해 다른 한국형 Gen5W 차종으로 포팅하려면?"** → [build-toolchain.md](build-toolchain.md) → [integration-interfaces.md](integration-interfaces.md) → [../PORTING_KO.md](../PORTING_KO.md) → [verification.md](verification.md)
- **"왜 지금의 구조가 되었으며 어떤 가설·함정들을 기각했는가?"** → [../research/EVOLUTION_AND_INSIGHTS_KO.md](../research/EVOLUTION_AND_INSIGHTS_KO.md)

### 6.2 `docs/technical/` 기술 문서 색인

| 분류 | 문서 | 핵심 범위 |
|---|---|---|
| **순정 대조 · 패키징** | [stock-changes-evidence.md](stock-changes-evidence.md) | 13개 LivePatch 대상 + 4개 권한 XML(및 스텁 선택형 `libev6aac.so`) + 4개 속성 해부, 순정 무선 차단 기전, `libCarPlayUtils.so` vs `ev6aac` 선택 근거 |
| **순정 대조 · 패키징** | [modifications/README.md](modifications/README.md) | 전체 변경 항목 100% 1:1 공학 근거 원장 3부작(`gpm-and-dipo-hooks.md`, `navi-iap2-pp-bt-hooks.md`, `native-config-and-runtime.md`) 및 자동 커버리지 검증 게이트 |
| **순정 대조 · 패키징** | [profiles-package.md](profiles-package.md) | `NEMESIS 1.17.2+` LivePatch, 국내형 V039·V040의 Native 설치 조건과 이전 Fast·Universal 방식, 안전 모드·`Wipe NEMESIS` 경고 |
| **순정 대조 · 패키징** | [native-assembly-porter.md](native-assembly-porter.md) | 네이티브 5종 어셈블리 포터(`bin/lp-native-porter`), `files/native-porter/` 조각 지문, `qualify-native` 승인 및 0-LPD 패키지 조립 |
| **순정 대조 · 패키징** | [native-dex-porter.md](native-dex-porter.md) | Native 정식판과 시험본의 S2 설정 및 개발 모드 차이, `bin/lp-dex-porter`, 두 세대의 DNP1 규칙 14개와 순정 ODEX 변환, ARM·Java 결과 대조 |
| **순정 대조 · 패키징** | [native-audio-porter.md](native-audio-porter.md) | `libCarPlayAudio.so`·`libCarPlayUtils.so` 구조 포팅, CarPlay 안내음(`AltAudio 101`) 수신·유예 처리, 설치 전 코덱 감사(`audit-audio`)·거부 코드, 일반 기록 OFF 장애 항목, 스텁 차종 선택형 `libev6aac.so` 조건 |
| **무선 연결 · 런타임** | [wireless-provider.md](wireless-provider.md) | 3-Class USB Wi-Fi(`builtin` / `usb-wlan0` / 외부 AP), `dp-usbwifi-provider`, `ApLease` 및 `nl80211` 증명 |
| **무선 연결 · 런타임** | [connection-fixes.md](connection-fixes.md) | 무선 연결 장애 종합 포렌식 색인, KitKat `EMFILE` 15.6분 누수 완치 및 서비스 수명 |
| **무선 연결 · 런타임** | [connection-establishment.md](connection-establishment.md) | `HKMC_GPM` 프로토콜 14 vs 15 역공학, 5 GHz·무선 `AAC-LC` 선택 백포트, `BluetoothEndpoint` ABI 경계, USB `0xE0` 필터 |
| **무선 연결 · 런타임** | [connection-handover.md](connection-handover.md) | `AA ↔ CP` 양방향 전환 상태기계, `0x11 → 0x1c` `stopDipoFallback()`, 대칭 BT 보호, `resetUSB()` VBUS 차단 |
| **무선 연결 · 런타임** | [connection-audio-recovery.md](connection-audio-recovery.md) | `.03-r8.2` STLport 크래시(`0xa6c38`), `MainAudio` 비토글 자동 재생, 무선 AA 오디오 버퍼(`24`/`36`), 무조건 `SOUND_ON` 기각 |
| **무선 연결 · 런타임** | [projection-runtime.md](projection-runtime.md) | 서비스 간 런타임 계약, 내장 연결 정책 3종 및 `cp_keepbt` 기본 꺼짐 복원, `libCarPlayUtils.so` vs `src/ev6aac` 비교 |
| **길안내 · 계기판** | [packet-analysis.md](packet-analysis.md) | AA `0x8006`/`0x8007` 패킷 전개, `BEGIN/CHUNK/COMMIT/END`, 81바이트 계기판 차선 프레임, 표본 비교(416 vs VW 46) |
| **길안내 · 계기판** | [guidance-rendering.md](guidance-rendering.md) | 회전·분기 기호 매핑, CarPlay 구간 거리 복원·일반/강조 각도 합집합, `kr-cluster-pattern-r2` 계기판 능력 검증 |
| **길안내 · 계기판** | [system-lifecycle.md](system-lifecycle.md) | `DanpungMainOwner` 영수증, `naviDataGate` 잔류 차단, `DanpungTrapBar` 근접 AR 옆 막대 및 단속 경고 우선순위 |
| **공조 · 테마** | [climate-theme.md](climate-theme.md) | `DCL1`/`DCB1` 단일 권한(Fail-Closed), `USM`/`BCM+VR` 이중 시트 백엔드(`climprobe v=1`), CarPlay S0/S1/S2·화면·오디오 설정과 캐스퍼 `1920×1080` AA Hero |
| **운영 · 설정** | [settings-reference.md](settings-reference.md) | 공개 설정, 은퇴 키(`detail_log`·`cp_vehicle` 등), 정리 속성, 테마 이주 |
| **운영 · 설정** | [manager-operations.md](manager-operations.md) | 관리 앱, 9개 트램펄린 + `bin/DCore` 단일 제어·감시·공조·상시 상세 로그, 모듈 퓨즈와 안전 모드 |
| **운영 · 설정** | [storage-inventory.md](storage-inventory.md) | 수동 내부 파티션·파일 용량 조사와 과거 `storage-tree.tsv` 보관본의 설치 전후 비교 기준 |
| **툴체인 · 연동 · 검증** | [build-toolchain.md](build-toolchain.md) | 9개 결정적 빌드 파이프라인(`lp-native-porter`·`lp-danpung` 포함), 고정 도구 SHA-256, KitKat Dalvik `DEX035`/`xor-int`/레지스터·`CodeVerify` 함정 |
| **툴체인 · 연동 · 검증** | [integration-interfaces.md](integration-interfaces.md) | HMG-API 훅 맵·`projection-observer`, PR100/`hmgapi-wireless-cp-aa` 채택 vs 기각 경계, JMK 기능표, 라이선스 정책 |
| **툴체인 · 연동 · 검증** | [verification.md](verification.md) | 호스트 합성 시험, 실행 가능한 예제([examples/](examples/run.py)), 바이트 복원 vs 파서 재생 vs 실차 장치 확인의 검증 층위 |

### 6.3 상위 연계 문서

- **엔지니어링 연대기 및 20대 함정·기각 가설:** [docs/research/EVOLUTION_AND_INSIGHTS_KO.md](../research/EVOLUTION_AND_INSIGHTS_KO.md)
- **전체 시스템 아키텍처 요약:** [docs/ARCHITECTURE_KO.md](../ARCHITECTURE_KO.md)
- **연구 방법론 및 정량 실험:** [docs/RESEARCH_KO.md](../RESEARCH_KO.md)
- **정식 변경 기록 및 릴리스별 보관함:** [docs/CHANGELOG_KO.md](../CHANGELOG_KO.md) · [docs/changelogs/README.md](../changelogs/README.md)
- **설치 · 업그레이드 및 안전 모드 안내서:** [docs/INSTALL_AND_SAFEMODE_KO.md](../INSTALL_AND_SAFEMODE_KO.md)
- **앱 사용 설명서:** [docs/USER_GUIDE_KO.md](../USER_GUIDE_KO.md)
- **타 한국형 Gen5W 차종 포팅 실전 안내서:** [docs/PORTING_KO.md](../PORTING_KO.md)
- **공개본 검증 범위와 한계 / 정차 차량 확인표:** [docs/VERIFICATION_KO.md](../VERIFICATION_KO.md) · [docs/CONNECTION_CHECK_KO.md](../CONNECTION_CHECK_KO.md)
- **CarPlay 차선 네이티브 생산자 (`[patch.2]` `libiap2session.so`) 입력 경계 근거:** [modifications/native-config-and-runtime.md](modifications/native-config-and-runtime.md)

---

## 7. 검증 층위의 구분 원칙과 빠른 실행 명령

단풍 문서는 **바이트 복원**, **호스트 파서·상태기계 재생**, **실차 서비스·화면·오디오 확인**을 엄격히 분리해 기록합니다.

| 검증 수준 | 대상과 방법 | 판정 범위 |
|---|---|---|
| ① PC 호스트·ARM QEMU | [JVM·회귀](../../tools/호스트검사.md), Linux ARM QEMU, 후보별 `--strict-all-engines` | Windows 정적 검사와 QEMU 실행을 구분합니다. 각 설치 ZIP에서 [필수 목록](../../tests/core/cp_history_required.txt)과 전체 시험의 통과·누락·실패·건너뜀·결속 위반을 확인합니다. |
| ② 대상 펌웨어 복원 | Native 정식 체인은 9개 프로필, 차종 한정 Fast 시험은 지정한 프로필만 검증 | 7개 앱 DEX, JNI `DPJNI01`·`RegisterNatives`, 네이티브 5종의 설치 출력을 해당 순정과 대조합니다. Native는 두 설정 모두 ARM과 Java가 만든 DEX 63쌍을 바이트 단위로 비교합니다. |
| ③ 정차 실차 | 시동·연결·첫 JNI 호출, 공조 응답·장비 상태 확인 | [차량 확인표](../CONNECTION_CHECK_KO.md)에 실제 확인한 차종·펌웨어·설치본을 기록합니다. |
| ④ 주행 실차 | 실제 버튼·계기판·앞유리 HUD, 오디오 및 8시간 `tee --shadow` | [출고본 검증 범위](../VERIFICATION_KO.md)와 새 후보의 주행 결과를 구분합니다. |

새로운 차종이나 수정 사항을 기록할 때 이 4개 층위의 결과를 분리해 두면, 회귀가 발생했을 때 원인이 바이트·파서·ABI·실차 장비 중 어디에 있는지 다음 개발자가 즉시 추적할 수 있습니다.
