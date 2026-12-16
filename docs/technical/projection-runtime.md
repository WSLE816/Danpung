# 프로젝션 런타임 아키텍처 — 서비스 간 계약, 내장 연결 정책 및 오디오 변환기

현재 Core(`danpung.cp_display_delivery`) 출력은 182,248 B, MD5 앞 8자리는 `1a61c511`입니다. `auto`·`light`·`dark` 모두 기본 `appearanceSetting=User(1)`을 사용하고 최상위 `/info["nightMode"]`를 동기화합니다. 중앙 지도는 순정 `setNightMode`가 담당합니다. 단풍은 중앙 UI와 클러스터 UI·지도(`target=0, 2, 3`)를 갱신합니다. 연결 전에 저장한 `light`·`dark`는 차량 조도 미수신(`car=-1`) 상태에서도 세션 시작 즉시 송신합니다.

개별 장애의 원인과 수정은 [종합 장애 색인](connection-fixes.md), [최초 연결·프로토콜 14/15](connection-establishment.md), [양방향 전환·0x11 복구](connection-handover.md), [화면·오디오·네이티브 복구](connection-audio-recovery.md)에 나누어 정리했다. 이 문서는 국내형 Gen5W의 6개 연결 시스템 앱과 5개 네이티브 라이브러리(`libCarPlayCore.so`·`libCarPlayUtils.so` 포함)가 공유하는 **런타임 소유권 구조, 기기 삭제 직렬화, `0.9.5-r5` 기준 연결 정책 내장화(`cp_keepbt` 공개 스위치 기본 `off`) 및 `38`개 속성 계약, CarPlay 전화·미디어·안내 서비스 구독, 그리고 한국형 순정 `libCarPlayUtils.so` vs 업스트림 참조 변환기 `src/ev6aac`의 아키텍처 차이**를 조망한다. 공식 V039 프로필 4종(`NEEV` `neev_kr` · `AX1` `ax1_kr` · `NX4` `nx4_kr` · `CEEV` `ceev_kr`, `14`개 `os` 선택자) 및 호환 한국형(`*.KOR.*`) 중 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`, `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기)에서만 수행했으며, 나머지 3개 차종 및 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계다. [기준 차량 프로필](../../profiles/hyundai/neev/kor/260902/profile.json) · [기능별 빌드 입력](../../toolchain/managed/차종별모듈.md)

---

## 1. 프로세스 경계와 순정 대비 변경 지점 지도

```mermaid
flowchart TB
    subgraph UI["설정 및 선택 UI (system UID 1000)"]
        BTS["BluetoothSettings (한국형 메뉴 포트 및 DanpungProjectionDelete)"]
        DPM["DanpungManager (dp-manager/settings.sh 및 control.sh)"]
    end
    subgraph CTRL["연결 제어 및 전환 조정 (system UID 1000)"]
        BT["Bluetooth BTCM/SPP (AA 중 자동연결 억제, 0x834 가드, 0xb8a 500ms×8)"]
        PP["PhoneProjection (SwitchCore, HolderTable, DanpungPendingSwitch, 250ms×3 장벽)"]
    end
    subgraph PROJ["프로젝션 엔진 및 네이티브"]
        GPM["HKMC_GPM Android Auto (버전15선택, AAC 7훅, AutoProjection, libautoreceiver_infobank.so)"]
        DIPO["HKMC_DiPO CarPlay (ProjectionOwner, AutoCarPlay, 0x11 폴백, libCarPlayCore/Utils/Audio.so)"]
        IAP2["Iap2ServerApp (iAP2 comp=4/5 및 외부 AP iap2Send)"]
    end
    subgraph ROOT["Root 백그라운드 (UID 0)"]
        WIFI["dp-usbwifi-provider (3계층 SystemProbe, BuiltinGate, ap_probe.c, ApLease IPC)"]
    end

    BTS -- "maybeDelete() / onWLDeviceDeleteDB()" --> PP
    DPM -- "settings.sh apply (37속성)" --> GPM
    DPM -- "settings.sh apply" --> DIPO
    WIFI -. "kr.danpung.grt.usbwifi.v1 (SO_PEERCRED)" .-> GPM
    WIFI -. "ApLease (메모리 전용)" .-> PP
    WIFI -. "ApLease" .-> IAP2
    WIFI -. "ApLease (테마 StartSession)" .-> DIPO
    PP <--> BT
    PP <--> GPM
    PP <--> DIPO
    DIPO <--> IAP2
    GPM -- "kr.danpung.climate.v1 (DCC4)" --> DIPO
```

### 구성 요소별 순정 경로와 단풍 변경 근거

| 구성 요소 | 기준 V039 순정 경로와 제약 | 단풍의 런타임 변경 및 근거 |
|---|---|---|
| **기기 선택 메뉴 (`BluetoothSettings`)** | 지역·사양 단계(`stepofspec`)에 따라 폰 프로젝션 진입 메뉴가 달라 해외 메뉴 이름 이식 시 한국형 화면에 연결되지 않음 | 한국형 분기에서 해당 기기의 기존 런처를 선택(`kr-btsettings-menu`)하고, 활성 무선 기기 삭제는 `DanpungProjectionDelete`로 직렬화. [메뉴 포트 고지](../../src/kr-btsettings-menu/NOTICE.txt) · [프레임워크 지문](../../src/kr-btsettings-menu/stock-sha256.json) |
| **블루투스·SPP (`Bluetooth`)** | 비동기 SPP 요청과 `BTCM` `0x834` 타이머가 Android HFP와 경합하며, AA 활성 중 2차 iPhone의 자동 HFP/A2DP·CP SPP가 끼어듦 | `hooks.json` 기반 **11개 정밀 훅**(Stage 10 `dalvik-verify` 가시성 검증 통과)으로 AA 활성 중 자동 연결·ACL SPP 차단, `0x834` 가드, Android HFP 순환 및 `0xb8a` `500 ms × 8` 재시도 적용. [블루투스 훅 계약](../../src/kr-bluetooth/hooks.json) |
| **전환 조정자 (`PhoneProjection`)** | 단일 슬롯(`lP`/`lQ`)만 관리해 양립(`mask=3`)·빈 슬롯 뒤 실보유자·CP 정지 중 경쟁 AA 메시지를 구분하지 못함 | `HolderTable` + `SwitchCore` + `DanpungPendingSwitch`로 세대·실제 보유자·`250 ms × 3` 종료 장벽·`+3.5 s/+7.0 s` SPP 조기 재시도 관리. [전환 어댑터](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungPendingSwitch.java) |
| **Android Auto (`HKMC_GPM`)** | `ro.protocol.version=14`에서 버전 요청 Major/Minor 반전·비압축 PCM 고정·무선 ACK 창 `24` 고정·USB `0xE0` 오인식·STLport 미초기화 크래시 | 전역 `14` 보존(BT 페어링 보호) + 버전 요청·무선 `AAC-LC` 7개 지점 선택 백포트 + `aa_buffer` `24/36` + USB `0xE0` 필터 + `DanpungAutoProjection` + `DanpungPhoneKey` + `transport.S` STLport 생성자·소멸자. [관리 메서드](../../profiles/hyundai/neev/kor/260902/managed-methods.json) |
| **CarPlay (`HKMC_DiPO` · `Iap2ServerApp`)** | `comp=4` 지연 종료로 `sSession` 영구 소거, AirPlay `:7000` 선행 직결 시 `0x11` 종료 불가, 무선 중 `resetUSB()` VBUS 차단, `MainAudio=2` 고착 무음 | `DanpungProjectionOwner`에서 5초 부착 보호·`onIap2Connected(4)` 복구·`0x11` `stopDipoFallback()`·`skipWirelessUsbReset()`·`keepWirelessBt()`·`AutoCarPlay` `MainAudio` 선점·통화/NowPlaying 구독 및 경로 구독 실패 1회 재시도(`routeRequest`/`routeReply`)·테마 건강 가드 통합. [DiPO 소유자](../../src/kr-projection-owner/DanpungProjectionOwner.java) |
| **외부 USB AP (`dp-usbwifi`)** | 내장 Wi-Fi 없는 차량에서 독립 `hostapd` AP의 자격정보·ACS 실측 주파수가 프로젝션 앱에 전달되지 않음 | 3계층 판별(`SystemProbe`) + `BuiltinGate`(3표본·5초) + `ap_probe.c` `nl80211` + 2표본 안정화 3초 `ApLease` 무유출 IPC. [외부 AP 설계](wireless-provider.md) |

---

## 2. 전환 수명, DiPO 부가 서비스 재구독 및 활성 기기 삭제 직렬화

### 2.1 `SwitchCore` 전환 요청의 수명과 시간 상수

| 상수 (`SwitchCore` / `DanpungPendingSwitch`) | 값 | 적용 경계 (성공 보장 시간으로 합산 금지) |
|---|---:|---|
| `WAIT_END_MS` / `TICKET_MAX_MS` / `RETRY_WINDOW_MS` | `10,000 ms` | 일반 단일 선택의 종료 대기 및 전체 티켓·재시도 창 상한 |
| `RETRY_DELAY_MS` / `MAX_ATTEMPTS` | `500 ms` / `20회` | 순정 `busy()` 응답 시 마킹된 재시도 간격 및 상한 |
| `OTHER_END_MS` | `8,000 ms` | 동일 프로토콜에 대한 반복 종료 요청 억제 쿨다운 (`HolderTable` 보존) |
| `AA_AFTER_CP_END_MS` | `1,000 ms` | CP 실제 `END` 직후 무선 AA 연결 재예약 지연 |
| `CP_STOPPING_DEFER_MS` × `CP_STOPPING_MAX_DEFERS` | `250 ms × 3` (`750 ms`) | `sys.danpung.cp.stopping="1"` 동안 경쟁 AA `what=0` 유예 장벽 (fail-open) |
| `SPP_RETRY_DELAY_MS` × `MAX_SPP_RETRIES` / `SPP_RETRY_WINDOW_MS` | `3,500 ms × 2` / `12,000 ms` | CP 종료 후 `AA Ready == 0` 상태에서의 유한 조기 SPP 재시도 (`+3.5 s`, `+7.0 s`, HFP/BTCM 분주 시 `1,000 ms` 최대 4회 유예) |
| `SPP_WAIT_MS` | `130,000 ms` | 순정이 SPP 성립을 관찰하는 별도 대기 상태(`sppWait`) 상한 |

### 2.2 DiPO 세션 소유권과 무선 CarPlay 부가 서비스 재구독 (`armPhoneServices`)

`DanpungProjectionOwner`는 `created()` → `handshake()`/`details()` → `started()` → `finalized()` 순으로 세대를 관리하며, `finalized()`에서 가장 먼저 `DanpungTheme.finishCurrent(transport, ownerDisconnect)`로 종료된 세션이 현재 테마 세션인지 판별한 뒤에만 `DanpungClimate.finalized()`를 호출해 공유 공조 자원이 잘못 닫히는 레이스를 막는다. (CarPlay 안내 소스 전환 시 선행 안내의 회전·차로 소유권을 정리하는 도우미는 오디오 세션 재시작과 독립적이다. [안내 소스 전환](../../src/kr-pr95/NOTICE.txt) · [렌더링 경로](guidance-rendering.md))

| 라이프사이클 진입점 (`DanpungProjectionOwner`) | 호출 주체 | 소유권·세대 처리 핵심 |
|---|---|---|
| `attach(cp)` / `destroyed(cp)` | `CarPlayService.onCreate` / `onDestroy` | `DanpungClimate`/`DanpungTheme` 부착·해제, 단일 `Actions` Binder 등록·정리 |
| `created(cp)` / `handshake(addr)` | 네이티브 세션 생성 / RFCOMM·iAP2 협상 | `generation++`, `btAttachPending` 해제, 이전 미전송 종료 `carryEndLocked()` 이월 |
| `details(cp, ...)` / `started(cp, tr)` | 네이티브 식별 / 전송 시작 (`tr=1` 무선) | `Held` 재시도(최대 6회), 학습/차단/비요청 AA 활성 검증(`abortUnsolicitedAa`) |
| `finalized(cp, tr)` | 네이티브 세션 종료 | `DanpungTheme.finishCurrent` 우선 판정 → `nativeFinalized=true` → `stopClearLocked()` → 실제 `status=4` 게시 |
| `sessionFailed(cp)` | `CarPlayService.onSessionFailed` | `onSessionCreated()` 이후 `onSessionFinalized` 없이 실패한 세대 정리, `Bridge.onCpSessionFinalized(2)` 호출, 미게시 `explicitConnect` 해제 및 퇴역 슬롯 소진 후 `deferredAttempt` 승격 |

또한 무선 CarPlay가 성립한 뒤 계기판·미디어·통화 상태 동기화가 빠지지 않도록 `armPhoneServices()`와 `routeRequest()`/`routeReply()`가 세대별로 3개 iAP2 부가 구독을 독립 관리한다. [부가 구독·경로 재시도 구현](../../src/kr-projection-owner/DanpungProjectionOwner.java#L1596-L1792)

| 부가 구독 | 트리거 지점 | 호출 메서드 / 지연·재시도 | 진단 줄 |
|---|---|---|---|
| **통화 상태 구독** (`callGen`) | `callIdentified(0)` (comp=5) 또는 `publish()` 완료(comp=4 유지 세션) | `Iap2SvcTelephonyStartCallState` + `Iap2SvcTelephonyStartUpdates`, `500 ms` 간격 최대 3회 | `callsub v=1` (`op`, `cs`, `cu`) |
| **재생 정보 구독** (`nowGen`) | 위와 동일 (`DipoService.jo` 완료 플래그 0 확인) | `Iap2SvcNowPlayingStart`, `nowTitleGen` 미도착 확인 후 Binder 성공(`np=1`) 시 `+5.0 s`, `+12.0 s` 최대 2회 추가 시작(`NOW_TRIES=3`); Binder 미준비 실패 시 comp=5 `500 ms`, comp=4 `+2.5 s` / `+9.0 s` 백오프 | `nowsub v=1` (`op`, `np`, `fin`) |
| **경로 안내 재시도** (`routeRetryGeneration`) | OEM `Iap2SvcStartRouteGuidanceUpdate`가 `false`를 반환한 경우에 한정 | `routeRequest()` / `routeReply()`가 동일 세대당 1회에 한해 재시도(화면 타임아웃이 활성 안내를 끊지 않으며, 앱 소스 전환 시 재구독은 `LeafiaRgRestart`가 별도 처리; [`DanpungProjectionOwner.java`](../../src/kr-projection-owner/DanpungProjectionOwner.java#L1618-L1659)) | `routesub v=1` (`gen`, `op`, `ok`) |

### 2.3 활성 무선 기기 삭제 직렬화 (`DanpungProjectionDelete.java`)

설정 화면에서 현재 무선 연결 중인 기기를 삭제할 때 DB 행을 즉시 지워 버리면 DiPO/GPM의 종료 통지가 소유자를 잃고 고착된다. `maybeDelete()`는 `IWLDeviceListener`와 순정 `PPService` 락 정렬을 이용해 삭제를 안전하게 직렬화한다. [삭제 직렬화 구현](../../src/kr-projection-delete/DanpungProjectionDelete.java)

```mermaid
sequenceDiagram
    participant UI as BluetoothSettings (사용자 삭제 탭)
    participant Del as DanpungProjectionDelete (IWLDeviceListener)
    participant PP as PhoneProjection (PPService)
    participant Proj as HKMC_DiPO / HKMC_GPM

    UI->>Del: maybeDelete(ctx, owner, address)
    alt CP 활성 && PP Binder == null
        Del-->>UI: return true (삭제 보류 -> CP-12 안전 경계)
    else 활성 무선 CP (또는 delete_aa==1 활성 무선 AA)
        Del->>PP: addWLDeviceInfoListener(this) + Pending 등록
        opt AA 경로 (delete_aa==1)
            Del->>Del: +10,000ms Timeout 폴백 예약
        end
        Del->>UI: owner.ch() (정상 프로젝션 연결 해제 요청)
        Del-->>UI: return true (즉시 DB 삭제 보류)
        Proj-->>PP: 연결 종료 -> requestWLDeviceConnectStatusUpdate(info, 4)
        PP-->>Del: status==4 수신 -> worker.post(Finish)
        Del->>PP: isCPAutoConnectionAvailableDevice("") (mWLDeviceListeners 팬아웃 완료 정렬)
        Del->>PP: user / busy(0) / getWLDeviceInfo 레코드 일치 재검증
        Del->>PP: onWLDeviceDeleteDB(address, serial, user) 실행
    end
```

`DanpungProjectionDelete.Pending`은 삭제 대상의 `address`, `serial`, `mac`, `user`, `type`과 `ended`/`cancelled`/`queued`/`disconnectInitiated` 상태 플래그를 보관한다. 구형 등록 행에 시리얼이 비어 있더라도 `eventMatch()`가 BT 주소·프로필·종류 일치를 요구하고 서로 충돌하는 비공백 시리얼은 거부하며, 삭제 대기 중 `PhoneProjection` Binder가 재시작되면 `DanpungProjectionDelete$Recover`가 최대 8회(`250 ms` 간격) 리스너를 재부착하고 이미 종료된 세션의 `Finish`를 마감한다. 또한 CP 대기 항목은 `15,000 ms` fail-closed 타임아웃(강제 DB 삭제 없이 대기 취소)으로 상한이 제한되며, `disconnectInitiated` 이후 `status=2/3`이 재도착하거나 종료 후 삭제 완료 전 같은 전화가 재연결되면 대기 중이던 삭제 요청을 즉시 취소해 활성 세션을 보호한다.

---

## 3. 연결 정책 내장화, 공개 설정 **24개** 및 **`43`개** 속성 계약 (`0.9.7-r3`)

`0.9.4-r1`에서는 사용자가 일일이 조합할 필요가 없는 연결·전환 배관 옵션 5종을 앱 UI에서 정리해 검증된 최적 연결 정책 **3종(`cp_lanes`, `switch_keep`, `switch_autoenter`)을 소프트웨어 상시 내장 기본 동작으로 고정**하고, **`cp_keepbt`(무선 CarPlay 중 블루투스 유지)**는 iPhone 통화 음성·마이크 보호를 위해 **공개 스위치(기본 `off`, 1회 강제 꺼짐 마이그레이션 `keepbt0.migrated`)로 복원**했다. 이후 `0.9.5-r5`에서 `media_auto_popup` 추가 및 `cp_nav_audio` 은퇴, `0.9.7-r1`에서 `cp_appearance` 추가, `0.9.7-r2`에서 `cp_theme` 분리 복원을 거쳐, **`0.9.7-r3`에서는 `detail_log`를 은퇴(기록 중 상세 진단 상시 ON)시키고 신규 CarPlay 5종(`cp_scale`, `cp_dock`, `cp_fps`, `cp_nav_db`, `cp_vehicle`)을 추가**했다. `DCore` 설정 엔진([`settings.rs`](../../src/d-native/crates/d-core/src/ctl/settings.rs))과 계약 스키마([`danpung_contract.toml`](../../src/d-native/schema/danpung_contract.toml))는 매 설치·적용 시 **정확히 `43`개 영구 속성(`24` 공개 + `1` 별칭 `persist.danpung.lane.log` + `18` 은퇴)**을 원자적 저널(`settings.txn`)로 검증·적용한다. [설정 스키마 계약](../../src/d-native/schema/danpung_contract.toml) · [DCore 설정 적용기](../../src/d-native/crates/d-core/src/ctl/settings.rs) · [기본 설정 파일](../../packaging/runtime/files/settings-default.conf)

### 3.1 은퇴된 연결 스위치 5종의 최종 처리 계약 (`0.9.4-r1` 도입 · `0.9.5-r5` 유지)

| 설정 키 | 시스템 속성 | `ls_apply` 고정값 | 런타임 미설정(`""`) 기본값 | 내장화 / 은퇴 이유 |
|---|---|---|---|---|
| **`cp_lanes`** | `persist.danpung.cp.lanes` | **`1` (상시 켜짐)** | `true` | CarPlay 차선 안내 요청을 별도 스위치 없이 기본 내장 |
| **`switch_keep`** | `persist.danpung.switch.keep` | **`1` (상시 켜짐)** | `true` | 양립(`mask=3`) 중 `AA → CP` 즉시 화면 전환(`reason=22`) 및 `CP → AA` 즉시 복귀(`reason=23`)의 핵심 동작 |
| **`switch_autoenter`** | `persist.danpung.switch.autoenter` | **`1` (상시 켜짐)** | `true` (`"0"`만 끄기) | 안전 가드 아래 무선 AA/CP 연결 완료 시 프로젝션 화면 자동 진입을 기본 체험으로 통일 |
| `delete_aa` | `persist.danpung.delete.aa` | **`""` (비움 · 꺼짐)** | `false` (`"1"`만 켜기) | 구형 AA 기기 삭제 지연 실험 스위치 은퇴 (활성 CP 삭제 직렬화는 상시 유지) |
| `bt_relisten` | `persist.danpung.bt.relisten` | **`""` (비움 · 꺼짐)** | `false` | `bt-android-spp-prepare`의 `hX.eQ()` 직접 보장으로 대체되어 강제 리스너 재개 실험 스위치 은퇴 |

### 3.2 통신 버전 · 영상 밀도 · 오디오 · 미디어 · 블루투스 공개 설정의 상호작용 (`0.9.5-r5`)

| 공개 설정 키 | 허용값 (기본값) | 저장 위치 | 런타임 소비 및 상호작용 규칙 |
|---|---|---|---|
| **`aa_version`** | `1.6` \| **`6.1`** | `persist.danpung.aa.version` + `/data/nemesis/danpung-control/aa_version` (`1.6` 시 파일 삭제) | 구형 중간 버전(`1.7..6.0`)은 업그레이드 시 `6.1`로 자동 변환. **`1.6` 선택 시 `aa_climate`가 자동으로 `off`로 잠기며** `DanpungAaSide`와 `DanpungCarControl` 모두 공조(채널 13) 선언을 중단한다(단, `aa_dpi`는 계속 적용: `why=3`). |
| **`aa_dpi`** | `240` \| **`216`** \| `200` \| `180` \| `160` | `persist.danpung.aa.dpi` + `/data/nemesis/danpung-control/dpi216.migrated` | `0.9.3-r1`부터 `aa_climate` 켜짐(`1920×722` 와이드 / `1920×1080` 캐스퍼 풀스크린 `16:9`, `why=4`)과 꺼짐(`1920×720` / `800×465 유효 영상`, `why=3`) 양쪽에서 독립 적용. 최초 업그레이드 시 `dpi216.migrated` 표식이 없으면 기존 설정을 `216`으로 1회 자동 변환하고, 이후 사용자의 수동 변경은 재설치·업데이트에서도 보존. [세션별 영상 선언](../../src/kr-lanes/DanpungAaSide.java) |
| **`aa_buffer`** | **`normal`** \| `large` | `persist.danpung.aa.buffer` (`0` \| `1`) | `AudioSink.init(IJ)Z`에서 무선 AA 미디어 채널(`4`/`20`, `stockFrames >= 24`)의 `nativeSetMaxUnackedFrames`를 `24` 또는 `36`으로 선택. 안내 채널(`5`/`21`)과 유선은 불변. |
| **`switch_autoplay`** | **`on`** \| `off` | `persist.danpung.switch.autoplay` (`1` \| `0`) | `[공통 설정] → 미디어 · 오디오`에 배치되어 **CarPlay와 Android Auto 양쪽의 비토글 음악 자동 재생**을 공통 제어. |
| **`media_auto_popup`** | **`off`** \| `on` | `persist.danpung.media.autopopup` (`0` \| `1`) | `[공통 설정] → 미디어 · 오디오`에서 **곡 끝 자동 전환 시 계기판/HUD 곡명 팝업** 표시 여부를 선택(`DanpungMediaPopup`). 물리 이전·다음 곡(5초 결합)·이전 곡 실제 되감기 1회 팝업·폰 직접 전환은 기본 상태에서도 항상 표시. |
| **`aa_seat_c`** | `0..35` (**`18`**) | `persist.danpung.aa.seat_c` | `aa_version == 6.1 && aa_climate == on`일 때만 활성. 세션 시작 시 켜진 시트 우선 → 꺼진 시트는 차량 실외기온과 비교해 열선/통풍 자동 배치. [공조·테마 문서](climate-theme.md) |
| **`cp_keepbt`** | `on` \| **`off`** | `persist.danpung.cp.keepbt` (`1` \| `0`) + `/data/nemesis/danpung-control/keepbt0.migrated` | `DanpungProjectionOwner.keepBtOn()`은 **명시적 `"1"`일 때만 `true`**(미설정·`"0"`·오류 시 `false`로 순정 `f/c.g(true)` 블루투스 정리 실행). iPhone 통화 음성·마이크 보호를 위해 기본 `off`이며 업그레이드 시 `keepbt0.migrated` 표식이 없으면 1회 `off`로 강제 전환. |
| **`cp_appearance`** | `auto`(기본) · `light` · `dark` | `persist.danpung.cp.appearance` | 자동은 차량 입력을 따르고 고정 정책은 세션 시작 때부터 적용합니다. |

다음 3.3절은 `0.9.7-r3` 당시의 설정 목록이다. `0.9.9-r5`는 [현행 설정 사전](settings-reference.md)의 공개 24개와 은퇴 19개, 별칭 1개를 관리한다. Native 정식판 새 설치는 S2를 요청하며 기본값 복원은 S0을 적용한다.

### 3.3 `DCore` 설정 트랜잭션 `43`개 영구 속성 원자 정합 총람

`DCore` [`transaction.rs`](../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs)는 설정 적용 시 24개 공개 속성(+ `persist.danpung.lane.log` 별칭)의 쓰기·재읽기 일치와 은퇴 속성(`/data/property/*` 잔여 파일 부재 포함) 정리를 원자적으로 검증한다.

| 분류 | 개수 | 키 목록 (`danpung_contract.toml`) | 적용 규칙 (`0.9.7-r3`) |
|---|---:|---|---|
| **공개 AR·거리 설정** | 7 | `ar_dist_m`(350), `ar_speed`(off), `ar_low_kmh`(30), `ar_low_m`(300), `ar_high_kmh`(80), `ar_high_m`(1000), `dist_round`(off) | `persist.danpung.ar.*`, `persist.danpung.dist.round` |
| **공개 진단 로그 (+ 별칭)** | 1 (+1) | `log`(off), 호환 별칭 `persist.danpung.lane.log` | `log` 변경 시 `persist.danpung.log`와 레거시 `persist.danpung.lane.log` 동기 기록 (`detail_log`는 은퇴·기록 중 상세 진단 상시 ON) |
| **공개 Android Auto** | 5 | `aa_version`(6.1), `aa_climate`(on), `aa_seat_c`(18), `aa_dpi`(216), `aa_buffer`(normal) | `aa_version=1.6` 시 `aa_climate=off` 강제 + `aa_version` 파일 삭제; `dpi216.migrated` 없을 때 1회 `216` 변환 |
| **공개 CarPlay·오디오·미디어·BT** | 11 | `switch_autoplay`(on), `media_auto_popup`(off), `cp_climate`(on), `cp_theme`(off), `cp_appearance`(auto), `cp_keepbt`(off), **`cp_scale`(100), `cp_dock`(auto), `cp_fps`(60), `cp_nav_db`(0), `cp_vehicle`(on)** | `cp_climate`(`cpclimate.on`)와 `cp_theme`(`cptheme.on`) 분리 제어(S0/S1/S2) + `d-danpung-cp` 5종 표시·프레임·안내음 감쇄·차량 상태 연동 |
| **은퇴 · 상시 내장** | 3 | `cp_lanes`, `switch_keep`, `switch_autoenter` | 상시 내장 활성 (`persist.danpung.switch.autoenter` 32바이트 구 속성명은 파일 부재 정리 전용) |
| **은퇴 · 빈 값 정리(`=""`)** | 15 | **`detail_log`**, `lane_source`, `lane_highlight`, `lane_mode`, `lane_distance`, `lane_gauge`, `lane_dim`, `lane_gate_m`, `turn_split`, `owner_r4bridge`, `tbt_standard`, `cp_rear_defrost`, `delete_aa`, `bt_relisten`, `cp_nav_audio` | 매 적용·제거 시 빈 문자열(`""`) 및 `/data/property/*` 파일 삭제 |

---

## 4. CarPlay 오디오 변환기 아키텍처: 한국형 순정 `libCarPlayUtils.so` vs 업스트림 `src/ev6aac`

무선 CarPlay는 음악 스트림(`MainHigh`)에 **AAC-LC**, Siri·통화·마이크에 **Opus** 코덱을 사용한다. 타깃 펌웨어의 순정 CarPlay 스택이 이 코덱 변환기를 내장하고 있는지 여부는 차종·펌웨어 세대에 따라 극명하게 갈린다.

### 4.1 한국형 V039 공식 4개 프로필의 실제 구성 (`libev6aac.so` 미포함)

- 국내형 공식 V039 프로필 4종(`NEEV`·`AX1`·`NX4`·`CEEV`)은 모두 **순정 `/system/lib/libCarPlayUtils.so`(`469,316 B`, MD5 `e85385d7`) 안에 실제 네이티브 오디오 변환기 구현을 이미 내장**하고 있다.
- 이전 빌드의 오디오 경로를 비교하면, 한국형 단풍 `0.9.5-r5` 빌드에는 별도 변환기 라이브러리(`libev6aac.so`)를 배포하지 않으며([패키지 파일 목록](../../packaging/files.json)), `/system/lib/libCarPlayCore.so`(`danpung.cp_screen_link_095r5`, `[patch.3]` `carplay-core`, `176,056 B`, `out_md5=c5872401` — 안내음 `101` 스트림 선행 도착 처리·무선 48 kHz 모노 Opus 1회 유예·무선 화면 `0.6초` 유예·`cp.link.*` 진단 포함), `/system/lib/libCarPlayAudio.so`(`danpung.cp_nav_audio_auto_095r5`, `[patch.4]` `carplay-audio-formats`, `38,312 B`, 상류 178 B와 바이트 동일 `out_md5=7e71ad01`, SHA-256 `2c8ef415ea9329bdd8fe090ff23fd68f02ae7936cecb072eb34dd7e61b447abb`), `/system/lib/libCarPlayUtils.so`(`469,316 B`, `[patch.13]` `carplay-utils-converter`, 내장 변환기 확인 후 바이트 보존) 모두 `.lpd` 델타 없이 `bin/lp-native-porter` 어셈블리 포터로 프로필 추적·검증한다. [CarPlay 오디오 지문](../../profiles/hyundai/neev/kor/260902/native-interfaces/libCarPlayAudio.so.json) · [오디오 네이티브 포터](native-audio-porter.md)

### 4.2 스텁 타깃용 업스트림 참조 변환기 (`src/ev6aac/ev6aac.c`)

해외·타 세대 Gen5W 펌웨어 중에는 `libCarPlayUtils.so`의 `AudioConverterNew` / `SetProperty` / `FillComplexBuffer` / `Reset` / `Dispose` 5개 심볼이 모두 `-6735 (kUnsupportedErr)`만 반환하는 스텁으로 출하되어 무선 CarPlay 음악이 시작되자마자 세션이 끊기는 경우가 있다. 저장소의 [`src/ev6aac/ev6aac.c`](../../src/ev6aac/ev6aac.c)와 [`build.sh`](../../src/ev6aac/build.sh)는 그러한 스텁 타깃에 포팅할 때 `libCarPlayUtils.so` 트램펄린이 `dlopen` + `dlsym("ev6_<name>")`으로 위임하는 참조 구현이다(`CONV_MAGIC = 0x45563641`, 플랫폼 ASBD 크기 `0x24` = 36 B, `MAX_FRAMES = 5760`, 오류 코드 `-6735 kUnsupportedErr` / `-6728 kNoMemoryErr` / `-6705 kParamErr`).

| 변환 방향 (`in.formatID → out.formatID`) | 용도 | 헤드유닛 기존 시스템 라이브러리 (`dlopen`, 번들 0) | 핵심 구현 세부 (`src/ev6aac/ev6aac.c`) |
|---|---|---|---|
| **`'aac '` (`0x61616320`) → `'lpcm'` (`0x6c70636d`)** | 무선 CarPlay 음악 (`MainHigh`) | `libstagefright_soft_aacdec.so` (폴백 `libbt-codec_aac_dec.so`) Fraunhofer FDK | ASBD에서 2바이트 `AudioSpecificConfig`(AAC-LC=2, 샘플레이트 인덱스, 채널 수) 생성 후 `TT_MP4_RAW`로 `aacDecoder_Open`·`ConfigRaw` 초기화. 디코딩 오류 시 세션을 죽이지 않고 1패킷 분량 무음(`memset 0`) 삽입으로 복구 (`16-bit LPCM`) |
| **`'opus'` (`0x6f707573`) → `'lpcm'`** | Siri · 통화 수신 | `libopus.so` (`opus_decoder_create`/`decode`/`destroy`/`ctl`) | 허용 샘플레이트 `8/12/16/24/48 kHz` 검증. 디코딩 실패 시 `framesPerPacket`(또는 20 ms) 무음 대체 |
| **`'lpcm'` → `'opus'`** | 마이크 음성 송신 | `libopus.so` (`opus_encoder_create` `OPUS_APPLICATION_VOIP`, `opus_encode`) | 콜백(`InputProc`)에서 한 Opus 프레임(`2.5/5/10/20/40/60 ms` 중 ASBD 일치값, 기본 20 ms)이 찰 때까지 PCM을 버퍼링(`fill_encode`)한 뒤 인코딩하고 `ASPD` 오프셋·바이트 길이를 채워 반환 |
| **그 외 모든 형식 쌍 / 불일치 샘플레이트·채널** | 미지원 경로 | — | 순정 스텁과 동일하게 **`-6735 (kUnsupportedErr)`** 반환 |

> **포팅 진단 팁**: 스텁 타깃에서 `ev6aac`를 활성화했을 때 음악은 나오는데 Siri/통화 마이크만 먹통이라면, 음악 재생은 FDK **디코더** 경로를 증명했을 뿐이므로 `libopus.so`의 `opus_encoder_create`/`opus_encode` 심볼과 `fill_encode()` 인코더 경로를 독립적으로 점검해야 한다.

### 4.3 `src/ev6aac` 5개 진입점과 36바이트(`0x24`) 플랫폼 ASBD 계약

| 내보내기 심볼 (`dlsym`) | 역할 및 반환 규약 (`src/ev6aac/ev6aac.c`) |
|---|---|
| `ev6_AudioConverterNew(in, out, outConv)` | `in`/`out`의 36바이트 ASBD(`u32`: `sampleRate`, `formatID`, `formatFlags`, `bytesPerPacket`, `framesPerPacket`, `bytesPerFrame`, `channelsPerFrame`, `bitsPerChannel`, `reserved`)를 검증해 `K_AAC_DEC`/`K_OPUS_DEC`/`K_OPUS_ENC` 생성 (`0` 성공, `-6705` 인자 오류, `-6728` 메모리 부족, `-6735` 미지원) |
| `ev6_AudioConverterSetProperty(conv, prop, size, data)` | `CONV_MAGIC (0x45563641)` 검증 후 `0` 반환 (ASC는 ASBD에서 파생) |
| `ev6_AudioConverterFillComplexBuffer(conv, proc, ud, ioPkts, outData, outDesc)` | 디코딩(`AAC`/`Opus` → `LPCM`)은 `c->pcm` 잔여분과 `decode_packet()` 출력으로 요청 프레임 수를 채움; 인코딩(`LPCM` → `Opus`)은 `fill_encode()`에서 1 Opus 프레임이 모일 때까지 콜백 호출 후 인코딩 |
| `ev6_AudioConverterReset(conv)` | 내부 PCM 잔여 카운터 초기화 + FDK `AAC_TPDEC_CLEAR_BUFFER (0x0603)` 또는 `OPUS_RESET_STATE (4028)` 수행 |
| `ev6_AudioConverterDispose(conv)` | 처리 패킷/오류 수 로그 후 코덱 핸들·PCM 버퍼·컨텍스트 해제 및 `magic = 0` 소거 |

### 4.4 한국형 순정 vs 스텁 타깃 CarPlay 오디오 구성 대조표

| 구성 항목 | 한국형 공식 4개 프로필 (`NEEV`·`AX1`·`NX4`·`CEEV` V039) | 스텁 타깃 포팅 (`src/ev6aac` 적용) |
|---|---|---|
| **`libCarPlayUtils.so`** | `[patch.13]` `carplay-utils-converter` 어셈블리 포터가 순정 내장 변환기 확인 후 바이트 보존 (별도 `libev6aac.so` 불필요) | `[patch.13]` `carplay-utils-converter` 어셈블리 포터가 5개 스텁 심볼(`-6735`)을 `libev6aac.so` `ev6_*`로 위임 |
| **`libCarPlayAudio.so`** | `[patch.4]` `carplay-audio-formats` 어셈블리 포터 적용 (`38,312 B`, `.lpd` 미사용) | 동일하게 `carplay-audio-formats` 어셈블리 포터로 AAC-LC / Opus 형식 광고 활성화 |
| **실제 디코더/인코더** | 순정 `libCarPlayUtils.so` 내부 구현 사용 | 헤드유닛 내 `libstagefright_soft_aacdec.so` (FDK) + `libopus.so` `dlopen` |
| **패키지 산출물 포함 여부** | `packaging/files.json`에 `libev6aac.so` 미포함 | 프로필에 `native_codec_adapter: "ev6aac"` 지정 시 패키저가 `[file.5]` `/system/lib/libev6aac.so` 자동 포함 |

---

## 5. 타 차종·펌웨어 포팅 시 단계별 검증 순서

새 헤드유닛 펌웨어로 단풍 프로젝션 런타임을 이식할 때는 모든 기능을 한꺼번에 켜지 말고 아래 6개 경계를 순차적으로 통과시켜야 원인을 즉시 격리할 수 있다.

1. **메뉴·지문 정합**: 대상 펌웨어의 순정 SHA-256과 `managed-methods.json` 디스크립터를 대조하고 메뉴 진입 경로만 먼저 확인한다.
2. **신규 페어링과 네이티브 ABI**: `libautoreceiver_infobank.so`의 `BluetoothEndpoint` 심볼을 확인해 전역 `ro.protocol.version=14` 보호가 유효한지 점검하고, 미등록 Android 전화의 **최초 페어링**을 반드시 시험한다.
3. **Wi-Fi 소유권과 라우팅**: `wifi.backend`, `sys.danpung.grt.ap`, `wifi.eth_clash == 0`을 확인해 Class 1/2/3 판별이 정확한지 검증한다.
4. **세션 성립·단일 패스·양방향 전환**: `AA → CP`, `CP → AA`, `AA A → AA B`, `CP A → CP B`, 도중 재선택(`A → B → C`)에서 종료 통지(`status=4`)와 다음 세션(`status=3`)을 분리 기록한다.
5. **화면 진입·오디오 소유권·코덱**: 안전 가드(후방 카메라·통화) 차단, CarPlay `MainAudio=1` 인계 후 재생, AA 무선 `AAC-LC`(ch 20/21) 및 `aa_buffer` `[기본]`/`[크게]`, 스텁 타깃이라면 `libCarPlayUtils.so` 변환기 유무를 각각 확인한다.
6. **장시간 지속성**: 20분 이상 연속 운행으로 KitKat `LocalSocket` FD 누수(`EMFILE`) 0건, 프로세스 PID 유지, 공조 응답, 재전환 가능 여부를 확인한다.

### 5.1 호스트 자동 검증과 실차 검증의 경계

| 검증 계층 | PC 호스트에서 확정할 수 있는 범위 (도구별 실행) | 실제 차량·단말에서만 확정되는 범위 |
|---|---|---|
| **정책·상태기계·직렬화** | `tools/check.py`(`ProviderCore` 3계층 판별, 내비·코덱·`MediaPopupTest` 핵심 테스트; `--android-jar` 시 `AaClimateRailTest`·`SystemProbeExternalTest`·`WirelessSwitchRegressionTest`·`IapNativeHealthTest`), `tests/core/test_dipo_owner.py`(`DanpungProjectionOwner` `keepbt`/`AutoCarPlay`/`0x11`/무선 재생·경로 구독 **31개 회귀 스위트** + smali 옵코드 게이트), `docs/technical/examples/connection_replay.py`(`SwitchCore`/`HolderTable` 전환 세대, `--android-jar` 시 `DanpungPendingSwitch` `250 ms × 3` 장벽), `connection_fd_check.py`(`ProviderMain` KitKat FD 정리). *(참고: `DanpungAutoProjection` 안전 가드·ACK 창 일부는 내부/빌드 시점 DEX·JVM 검증 스위트 범위)* | 블루투스 칩셋 RF 타이밍, iPhone/Android 실제 Wi-Fi 결합 및 TCP/AirPlay 핸드셰이크 (공식 4개 프로필 중 실차 테스트 수준 ③·④는 국내형 아이오닉 5 `NEEV`에서만 이전 버전 이력이 있으며, `0.9.7-r3`의 공식 4차종 전체는 수준 ①·② 설치 지원 단계로 실차 시험 대기) |
| **패키징·설정·지문** | `tools/package_usb.py`(`package_format.py` `danpung_contract.toml` 공개 24·은퇴 19·제거 44개 속성 계약 및 9개 트램펄린 `mksh` 정적 검사), `tools/vehicle_port.py` · `tests/porting/test_profile.py`(22개 순정 파일 및 `managed-methods.json` 지문), `docs/technical/examples/connection_stop_check.py`(DiPO `0x11` smali 구조 검증) | 헤드유닛 Dalvik `dexopt` 실행, 차량 MICOM/오디오 포커스·실제 스피커 출력, 20분 이상 주행 안정성 |

[호스트 검사 가이드](../../tools/호스트검사.md) · [포팅 절차](../PORTING_KO.md) · [검증 범위](verification.md) · [공개본 검증 결과](../VERIFICATION_KO.md)
