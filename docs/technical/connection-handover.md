# 양방향 기기 전환 (`AA ↔ CP`) 상태기계, `0x11` 종료 복구와 보호 가드

CarPlay(CP)를 사용하다가 Android Auto(AA) 휴대전화를 선택하거나 그 반대로 전환할 때, **다음 전화가 준비되었다는 사실과 이전 전화의 네이티브 세션이 실제로 끝났다는 사실은 완전히 별개**다. 국내형 아이오닉 5(`NEEV.KOR V039.001.260902`)의 `0.9.3` 실차 시험에서 `AA → CP`는 2회 모두 성공했지만 **`CP → AA`는 8회 모두 첫 탭 전환이 막혔고**, 실패한 여덟 번 모두 DiPO의 `disconnectCarPlay()`가 동일하게 **`0x11 (NOT_INITIALIZED)`**을 반환했다.

이 문서는 `0.8.1-r5`의 `CP → AA` 5중 병목(`S1..S5`) 분석에서 출발해 `0.9.2`의 2-패스 원인 규명, `0.9.3`의 단일 패스 및 종료 장벽, 그리고 `0.9.3-r1`의 `0x11 (NOT_INITIALIZED)` 근본 수정에 이르는 **양방향 `AA ↔ CP` 및 동일 프로토콜 2대 기기 전환 상태기계의 전체 설계**를 정리한다. 또한 무선 CarPlay 중 USB Wi-Fi 동글을 보호하는 `skipWirelessUsbReset()`과 단명 반복 시 부팅 단위 폴백을 수행하는 `CpLayoutDiag` `10초 × 2회` 테마 건강 가드를 코드 근거와 진단 스키마(`cpstop` · `connattach` · `cpsess`)와 함께 다룬다. [전환 상태기계](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/SwitchCore.java) · [보유자 표](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/HolderTable.java) · [PhoneProjection 어댑터](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungPendingSwitch.java) · [DiPO 소유자](../../src/kr-projection-owner/DanpungProjectionOwner.java)

---

## 1. 세 계층의 상태 모델과 전환 진화사 (`0.8.1-r5` → `0.9.3-r1`)

### 1.1 단풍이 대조하는 세 가지 독립 상태

| 상태 소유 계층 | 저장하는 진실(Source of Truth) | 방지하는 결함 |
|---|---|---|
| **PhoneProjection 순정 슬롯 (`lP` / `lQ`)** | UI에서 현재 표시 중인 장치(`lP`)와 다음으로 요청한 대상(`lQ`). 슬롯이 비어(`type=0`) 있어도 GPM이나 DiPO 안에는 실제 활성 세션이 살아 있을 수 있다. | "슬롯이 비었으니 바로 새 전화를 붙여도 된다"고 오판해 두 세션을 충돌시키는 오류 |
| **`HolderTable` (프로토콜별 실보유자 표)** | 무선 전화의 실제 콜백 `status=2/3`으로 `cp`/`aa` 항목을 갱신. 같은 전화의 재통보(`Connect Status re-update`)는 **동일 `epoch`를 유지**. 해당 보유자 본인의 `0/1/4`가 올 때만 해제(`CLEARED`). | 제삼자 전화의 종료 통지로 현재 보유자를 지우거나, 같은 전화의 상태 재통보를 새 연결로 오인하는 오류 |
| **`SwitchCore` 선택 세대 & `DanpungProjectionOwner` CP 세대** | `SwitchCore.generation`은 사용자 탭·예약 메시지(`MARKER=0x4c535704`)·기한을, `DanpungProjectionOwner.generation`은 DiPO 네이티브 세션·명시적 연결/해제 작업(`Work`)의 수명을 각각 격리한다. | `A → B` 전환 도중 사용자가 `C`를 다시 탭했을 때 큐에 늦게 남아 있던 `B` 작업이 `C`를 덮어쓰는 오류 |

> **콜백 규칙의 엄격한 차이**: 일반 단일 슬롯 전환의 `SwitchCore.confirmScheduled()`는 반드시 **`status == 4`, 직전 전화(`previous`) 일치, 순정 요청 슬롯(`lQ`)의 목표 전화(`target`) 일치**를 모두 요구한다. 반면 `HolderTable.report()`와 이중 보유자 경로의 `DanpungPendingSwitch.status()`는 실제 보유자의 종료를 `0`, `1`, `4` 중 하나로 관찰한다.

### 1.2 `SwitchCore` 7단계(`phase 0..6`) 상태 전이도

```mermaid
stateDiagram-v2
    [*] --> Idle: phase 0 (target == null)
    Idle --> Selected: phase 1 (select / selectDual)
    Idle --> Confirmed: phase 2 (selectEmpty / selectWiredCp)
    Selected --> Confirmed: phase 2 (confirmScheduled: status==4, previous & lQ 일치)
    Confirmed --> Queued: phase 3 (busy() -> markQueued 500ms, max 20)
    Confirmed --> OtherEnding: phase 4 (dual: endOther() -> endProtocol 요청)
    Queued --> OtherEnding: phase 4 (busy() 중 상대 보유자 종료 요청)
    OtherEnding --> ConnectingAfterEnd: phase 5 (otherEnd(): 상대 0/1/4 수신 -> +1000ms/+500ms 재예약)
    ConnectingAfterEnd --> SppWait: phase 6 (sppRequest(): AA SPP 성립 관찰, 130초 상한)
    Queued --> SppWait: phase 6 (sppRequest())
    Selected --> Idle: cancel() / selectionStart() / 10초 만료
    Confirmed --> Idle: idleDispatch() 완료(12) / targetRemoved(7) / 재선택(4)
    Queued --> Idle: takeQueued() 통과 또는 만료(6)
    OtherEnding --> Idle: 8초(OTHER_END_MS) 초과(13) 또는 재선택
    ConnectingAfterEnd --> Idle: idleDispatch() 완료(12) 또는 대상 연결(8)
    SppWait --> Idle: 대상 status=2/3 또는 130초 만료
```

### 1.3 `0.8.1-r5` (`S1..S5`) → `0.9.3-r1` 4단계 병목 해소 연대기

| 단계 / 버전 | 포착된 실차 병목 | 적용된 외과적 해결 |
|---|---|---|
| **`0.8.1-r5` (`S1..S5` 5중 병목)** | **S1**: 명시적 CP 종료 뒤 좀비 `comp=4`·5초 꼬리·비요청 iPhone 재연결 / **S2**: `BTCM` `0x834` 타이머가 Android HFP 강제 취소 및 Busy·기연결 HFP 드롭 / **S3**: CP 종료 직후 `AA Ready == 0` 30초 방치 / **S4**: 양립(`mask=3`) 중 `CP → AA` 지연 및 화면 역탈취 / **S5**: 유선 CP → 무선 AA(`reason=24`) 65초 먹통 | **S1**: `detachExplicit()` 즉시 `BT_DETACHED`·비요청 CP 차단 / **S2**: `bt-cp-connect-guard`(`0x834`) + `bt-android-spp-prepare` + `0xb8a` `500 ms × 8` / **S3**: `armSppRetry()` `+3.5초`/`+7.0초` 유한 조기 재시도 / **S4**: `mask=3` 양립 시 `AA → CP`는 `reason=22` 즉시 화면 전환(`switch_keep=1`), `CP → AA`는 **`reason=23` AA 화면 `0 ms` 즉시 복귀 + 백그라운드 CP 종료** / **S5**: `selectWiredCp()`(`reason=24`) |
| **`0.9.2` 관찰 → `0.9.3` 단일 패스** | ① `CP → AA` 전환 시 AA가 연결 → 끊김 → 재연결처럼 **2회 사이클(더블 사이클)** 동작; ② `TccCarPlay_Stop()`의 `1,000 ms` 정지 작업이 `PhoneProjection`의 `1,000 ms` AA 연결 타이머(`AA_AFTER_CP_END_MS`)와 겹쳐 `dipo.close`가 `connectPP(AA)`보다 늦게 도착 | ① `WirelessExplorer` 유휴 상태(`gpmStatus <= 1`)에서 조기 `initSession(2)` 및 중복 `status=4` 생략; ② `HKMC_DiPO` 종료 시 `sys.danpung.cp.stopping="1"` 게시 + `PhoneProjection` `beforeMessage()`가 **`250 ms × 3회 (상한 750 ms)`** 동안 AA `what=0` 연결을 유예(fail-open) |
| **`0.9.3` 실차 → `0.9.3-r1` `0x11` 복구** | `AA → CP` 2/2 성공 반면 **`CP → AA` 8/8 실패**: 핫스팟이 켜진 상태에서 `AA → CP` 전환 시 iPhone이 Bonjour 제어 채널(`_carplay-ctrl._tcp.`)보다 먼저 **~60 ms 만에 AirPlay `:7000`**에 직결되면서 네이티브 컨트롤러 포인터가 미등록(`ctl=-1 cev=0`) 상태로 남고, 이후 `disconnectCarPlay()`가 매번 **`0x11 (NOT_INITIALIZED)`** 반환 | `RET_NOT_INITIALIZED = 17 (0x11)` 전용 **`stopDipoFallback()`** 도입: 순정 `DipoService.at.b(0x1c, 0L)`(`HANDLER_MESSAGE_STOP_DIPO`)을 1회 요청 → `synchronized bQ()` → `sys.danpung.cp.stopping="1"` → `TccCarPlay_Stop()` → 실제 `onSessionFinalized(1)` → `status=4` (절대 가짜 `status=4` 합성 안 함). `startRfcommNego` `status <= 2` 확장 |

---

## 2. `CP → AA` 종료 API의 두 실패(`NOT_FOUND` vs `0x11`)와 장벽 시퀀스

`DanpungProjectionOwner.disconnect()`는 `service.disconnectCarPlay()` 호출 결과를 **세 개의 배타적 경로**로 분리한다. 두 오류(`NOT_FOUND=15`와 `NOT_INITIALIZED=17`)를 하나로 합치거나 재귀 호출하지 않는 것이 핵심 불변식이다. [종료 분기 구현](../../src/kr-projection-owner/DanpungProjectionOwner.java#L3065-L3189)

```mermaid
sequenceDiagram
    autonumber
    participant User as 사용자 (CP 화면에서 AA 폰 탭)
    participant PP as PhoneProjection (DanpungPendingSwitch)
    participant Owner as HKMC_DiPO (DanpungProjectionOwner)
    participant DipoSvc as 순정 DipoService (bQ / TccCarPlay_Stop)
    participant Native as libCarPlay.so

    User->>PP: AA 폰 선택 (selectionStart -> selected)
    PP->>Owner: disconnectPP(CP) -> disconnect(gen, peer)
    Owner->>Owner: AutoCarPlay.onFinalized() (종료 중 자동진입/재생 차단)
    Owner->>Native: service.disconnectCarPlay()
    alt 반환값 == OK (0)
        Native-->>Owner: 정상 종료 진행 -> onSessionFinalized(1)
    else 반환값 == NOT_FOUND (15) [Bonjour 탐색 유실]
        Owner->>Owner: stopArmed=true (최대 3회 / 3초 시한)
        Note over Owner: +0.5s 재시도 -> +1.0s reregisterBonjourRecord() -> +2.0s 마지막 재시도
    else 반환값 == 0x11 (NOT_INITIALIZED=17) [AirPlay :7000 선행 직결]
        Owner->>Owner: stopArmed=false, stopLine(op=1, ret=17)
        Owner->>DipoSvc: stopDipoFallback(): DipoService.at.b(0x1c, 0L) 1회 호출
        Note over Owner: Bonjour 재등록·컨트롤러 재시도 예약 안 함, 성공(0) 시 3초 시한(op=13) 예약
        DipoSvc->>DipoSvc: synchronized bQ() -> sys.danpung.cp.stopping = "1"
        par AA 경쟁 메시지 유예 장벽
            PP->>PP: beforeMessage(what=0): cpStopping()==true -> 250ms × 최대 3회 (750ms) 유예
        and 실제 네이티브 세션 정지
            DipoSvc->>Native: TccCarPlay_Stop()
            Native-->>Owner: 실제 onSessionFinalized(transport=1)
            DipoSvc->>DipoSvc: sys.danpung.cp.stopping = "0"
        end
    end
    Owner->>Owner: finalized(): nativeFinalized=true -> stopClearLocked()
    Owner->>PP: publish(): !activated() 확인 후 실제 status=4 송신
    PP->>PP: status(CP, 4) -> +1000ms (AA_AFTER_CP_END_MS) AA 연결 개시
```

### 2.1 `disconnectCarPlay()` 반환값별 처리 계약표

| 반환값 (`code(result)`) | 발동 전제 조건 | 후속 실행 동작 | 시한 및 실패/완료 처리 |
|---|---|---|---|
| **`OK (0)`** | 활성 무선 CP 또는 명시적 대상 | 별도 사다리나 대체 정지를 시작하지 않고 통상 종료 흐름 유지 | 실제 `finalized(1)` 후 `!activated()` 장벽 통과 시 `status=4` 게시 |
| **`NOT_FOUND (15)`** | `stopPeer == null && active == peer && nativeStarted && !nativeFinalized && !sUsb && !nativeWired` | 동일 상대·세대에 한해 **Bonjour 재등록 사다리** 가동: `+500 ms` 재시도(`op=11`) → `+1,000 ms` `reregisterBonjourRecord()`(`op=14`) → `controllerAdded` 수신 시 남은 회차 조기 재시도 → `+2,000 ms` 최종 재시도(최초 포함 총 `STOP_TRIES = 3회`) | 중간에 `NOT_FOUND` 이외의 결과를 받으면 `stopArmed = false`로 추가 재시도 중단. `STOP_DEADLINE_MS = 3,000 ms` 초과 시 `stopDeadline()`이 `disconnectRequested = false` 및 `stopClearLocked()`로 해제(가짜 `status=4` 미발행) |
| **`NOT_INITIALIZED (17 / 0x11)`** | 위와 동일한 활성 무선 세션 조건 (`abortUnsolicitedAa()`에도 동일 적용) | **`stopDipoFallback()`**이 리플렉션으로 `DipoService.at.b(0x1c, 0L)` (`STOP_DIPO_MSG`)을 **정확히 1회** 요청(`cpstop op=4`). `stopArmed = false`이므로 Bonjour 재등록이나 `controllerAdded` 재시도를 예약하지 않음 | `sret == 0`이면 `3,000 ms` 시한(`op=13`)만 예약하고 실제 `onSessionFinalized(1)`을 대기. 서비스 부재/예외(`sret == -1`) 시 즉시 `disconnectRequested = false` + `stopClearLocked()`. 어느 경로에서도 가짜 `status=4`를 합성하지 않음 |
| **기타 오류 / 유선 / 세대 불일치** | 활성 무선 조건 미충족 | 대체 정지 및 사다리 생략, `disconnectRequested = false` 복원 | 정상 콜백 또는 사용자의 다음 선택 대기 |

### 2.2 `cpstop v=1` 및 `connattach v=1` 숫자 진단 스키마

실차 로그에서 `CP → AA` 전환 실패 지점을 추적할 때는 두 개의 숫자 전용 진단 줄을 함께 읽는다.

| 진단 줄 | `op` / `result` 코드 정의 | 핵심 판독 필드 |
|---|---|---|
| **`cpstop v=1`** (`DanpungPPOwner`) | `op`: `1`=최초 `disconnectCarPlay()`, `2`=Bonjour 재등록, `3`=재시도, **`4`=`0x11` 전용 `STOP_DIPO` 호출**, `5`=실제 `finalized`, `6`=3초 시한 만료, `7`=세대 변경으로 폐기, `8`=중복 요청 무시 | `ret`(`0=OK`, `15=NOT_FOUND`, **`17=NOT_INITIALIZED`**), `ctl`(컨트롤러 수, `-1`이면 미등록), `cev`(`1` 추가/`2` 제거/`3` 비활성), `comp`(`4`=BT, `5`=Wi-Fi, `9`=둘 다), `live`, `age`, `stop` |
| **`connattach v=1`** (`DanpungPPSwitch` `AttachWatch`) | `op`: `1=GO`(순정 busy 통과 후 실제 연결 착수), `2=CLOSED` / `result`: `1=ATTACHED`(목표 `status=3`), `2=REMOVED`, `3=SUPERSEDED`, `4=CP_BACK`, `5=NO_DISPATCH`, `6=GONE`, `7=OLD`(130초 초과), `8=ENDED`(`status=2` 뒤 종료) | `ms`(탭 이후 총 경과), `end`(CP 실제 종료 시점), `go`(디스패치 시점), `spp`(SPP 요청 시점), `s2`(목표 `status=2` 시점) |

> **두 타이머의 독립성 및 `0.9.5-r5` 무선 CarPlay 화면 유예 우선순위**: `PhoneProjection`의 `beforeMessage()` 유예(`CP_STOPPING_DEFER_MS = 250 ms × CP_STOPPING_MAX_DEFERS = 3회 = 최대 750 ms`)는 `sys.danpung.cp.stopping == "1"` 동안 일반·표시된 `what=0` AA 연결 메시지가 `TccCarPlay_Stop()`과 정면 충돌하지 않게 지연시키는 **fail-open 장벽**이며, DiPO의 `STOP_DEADLINE_MS = 3,000 ms` 종료 시한과는 완전히 독립적이다. 또한 `0.9.5-r5`에서 추가된 무선 CarPlay 화면 이어읽기 유예(`danpung.cp_screen_link_095r5`, 프레임 헤더·본문 합산 최대 `0.6초` 1회 유예) 도중에도 **사용자의 종료·전환 요청이 항상 우선**하여 순정 정리 경로로 즉시 반환하며, 화면 오류와 세션 종료 구분은 일반 로그 OFF 상태에서도 `cp.link.*` / `cp.link.prev.*`(`danpung-cpc.link{,.prev}`) 요약으로 남긴다([연결 장애 색인](connection-fixes.md)).

---

## 3. 대칭 간섭 차단 (`Bluetooth.apk` · `DanpungProjectionOwner`)과 전환 분기표

### 3.1 활성 AA 중 2차 기기·비요청 CarPlay 차단 3중 방어선

두 대의 전화(AA 폰 + iPhone)가 차 안에 함께 있을 때 AA가 활성화된 상태에서 iPhone이 백그라운드로 자동 연결을 시도하면 화면과 오디오가 강제로 탈취되거나 HFP가 깨진다. 단풍은 **Bluetooth 계층 → BTCM 타이머 계층 → DiPO 소유자 계층**의 3중 방어선으로 자동 끼어들기만 정밀 차단하고, 사용자가 기기 목록에서 명시적으로 탭한 수동 전환과 유선 케이블 연결은 100% 허용한다.

| 방어 계층 | 훅 / 메서드 | 차단 조건 | 통과되는 정상 경로 |
|---|---|---|---|
| **1. `Bluetooth.apk` 자동 연결 억제** | `bt-aa-autoconn-ef` · `bt-aa-autoconn-possible` (`HfDeviceBTCMService.dM() == true`) | AA 활성 중 이미 BT 기기가 1대 이상 연결되어 있으면 2차 기기의 자동 HFP/A2DP 연결을 `-1 (AUTO_CONNECTION_NOT_AVAILABLE_AND_HIDDEN)`로 반환 | 사용자의 수동 연결 및 AA 1차 전화 |
| **2. `Bluetooth.apk` ACL/Bond 자동 CP SPP 억제** | `bt-acl-spp-guard-1` · `bt-acl-spp-guard-2` (`dM() == true`) | AA 활성 중 ACL 연결 또는 페어링 이벤트에 의해 자동으로 CarPlay SPP를 여는 백그라운드 경로를 건너뜀 (`skip auto cp spp open during aa`) | 수동 `btcmSppConnect()` (사용자 명시적 CP 전환 탭) |
| **3. `Bluetooth.apk` `0x834` 타이머 HFP 취소 가드** | `bt-cp-connect-guard` (`t.handleMessage` `:sswitch_4d8`) | `dK() == false`(CP 비활성)이면서 ① AA 활성(`dM()`), ② WPP 주도권 활성(`btcmGetWirelessPhoneProjectionInitiative()`), ③ `0xb8a` SPP 재시도 대기 중, ④ 연결 중인 기기가 비-Apple(Android, `vendor != 0x4c`) 중 하나라도 해당하면 `0x834` 타이머의 Android HFP 강제 취소(`CANCELED_DEVICE_BY_CARPLAY`)를 건너뜀 | 정상적인 CarPlay 연결 흐름 |
| **4. `HKMC_DiPO` 비요청 무선 CP 차단** | `allowAuto()`, `allowQueued()`, `details()`, `started()`, `abortUnsolicitedAa()` | `isAaProjectionActive()`(`IGpmInterfaces.getGpmStatus() >= 6`)가 참이고, 해당 iPhone에 대한 `explicitConnect`나 `connectRequest`가 없으며 유선 USB(`sUsb`/`nativeWired`)가 아닌 경우 부착을 거부하거나 이미 올라온 네이티브 세션을 `op=18` (`abortUnsolicitedAa`, `0x11` 폴백 포함)으로 즉시 종료 | 사용자가 메뉴에서 CP를 명시적으로 선택한 경우(`explicitConnect`/`connectRequest` 설정), 유선 USB CarPlay |

### 3.2 `SwitchCore` / `DanpungPendingSwitch` 방향별·상황별 전환 시나리오 표

| 전환 시나리오 | `selected()` 판정 `reason` | 핵심 상태 및 처리 순서 | 적용 시간 상수 (`SwitchCore`) |
|---|---:|---|---|
| **일반 단일 슬롯 전환** (`AA → CP`, `CP → AA`) | `0` | `select()` 추적 시작 → 직전 보유자 종료 확인(`confirmScheduled`, `status=4`) → 순정 busy 시 `500 ms` 재시도(`MAX_ATTEMPTS=20`) | `WAIT_END_MS = 10,000 ms`, `TICKET_MAX_MS = 10,000 ms`, `RETRY_DELAY_MS = 500 ms` |
| **양립(`mask=3`) 중 `AA → CP` (`switch_keep=1`)** | `22` | `dualWhy() == 0` 검증 → 순정 65초 타임아웃(`what=4`) 제거 → **AA 백그라운드 유지한 채 `showActiveCp()` 즉시 화면 전환** | `0 ms` 즉시 전환 |
| **양립(`mask=3`) 중 `CP → AA` (`S4`)** | `23` | `dualWhy() == 0` 검증 → 순정 65초 타임아웃 제거 → **백그라운드 `endProtocol(CP)` 1회 요청 + `showActiveAa()` `0 ms` 즉시 화면 전환** | `0 ms` 화면 복귀 + `OTHER_END_MS = 8,000 ms` 중복 종료 억제 |
| **빈 슬롯 뒤 상대 프로토콜 보유 (`AA → CP`)** | `18` | `selectEmpty()` → `endOther()`가 **목표 CP의 순정 `ready == 1` 확인** 후에만 AA 종료 요청(준비 안 된 CP 때문에 멀쩡한 AA를 먼저 끊지 않음) | `OTHER_END_MS = 8,000 ms` (프로토콜별 쿨다운, 재탭 후에도 `HolderTable`에 유지) |
| **빈 슬롯 뒤 CP 단독 보유 (`CP → AA`, `endFirst`)** | `20` | `selectEmpty()` + `endFirst = true` + `AttachWatch` 기동 → CP를 먼저 종료 요청(`endOther`, CP가 살아 있는 동안 AA는 `ready=0`일 수 있으므로 준비 조건 예외) → CP `END` 후 `+1,000 ms` AA 예약 + SPP 조기 재시도(`+3.5 s`, `+7.0 s`) | `AA_AFTER_CP_END_MS = 1,000 ms`, `SPP_RETRY_DELAY_MS = 3,500 ms` (`×2`), `SPP_WAIT_MS = 130,000 ms` |
| **유선 CP → 무선 AA (`S5`)** | `24` | `mask == 1 && wiredCp == 1` 확인 → `selectWiredCp()` → `DanpungProjectionOwner.endWired()`로 유선 CP 종료 후 무선 AA 진입 | `AA_AFTER_CP_END_MS = 1,000 ms` |
| **이미 활성인 단일 AA 재탭 / CP 종료 후 AA 복귀** | `21` / `resumeActiveAa()` | `HolderTable`의 AA `epoch`·`gpm == 6`·`mask == 2` 검증 → 65초 타임아웃 제거 후 새 연결 대신 `showActiveAa()`로 기존 화면 즉시 복귀 | 즉시 복귀 |

### 3.3 동일 프로토콜 전환 (`AA A → AA B`, `CP A → CP B`)과 재연결 차단 수명

- **`AA A → AA B`**: 정상 경로는 A의 실제 `status=4` 뒤 요청 슬롯 B를 1회 디스패치한다. 단, 단풍의 `SwitchCore`가 제삼자 C의 종료를 거절하는 것과 별개로, OEM 외곽 콜백이 무관한 C의 `status=4`로 자신의 대기 슬롯을 소비할 수 있는 순서가 회귀 대조 `sametype33`의 **AA-3**으로 남아 있다.
- **`CP A → CP B` 및 명시적 부트스트랩**: 이미 학습된 B(`learned == true`)는 `service.connectCarPlay(deviceId)`를 먼저 시도하고, `EXPLICIT_NATIVE_WAIT_MS = 5,000 ms` 안에 네이티브 세션 생성(`created()`)이 없거나 즉시 오류가 나면 `bootstrapOnce()`로 SPP 부트스트랩(`onSppUp`/`scheduleSppConnect`)을 1회 대체 시도한다(총 감시 상한 `EXPLICIT_WATCHDOG_MS = 10,000 ms`). 다른 전화의 BT iAP2 부착(`Bridge.sSession`)이 살아 있을 때는 F6 경로로 먼저 `sendDetach()`를 보내고 `DETACH_WAIT_MS = 1,000 ms` 단위로 최대 3회 확인한 뒤 B를 붙인다.
- **세 가지 차단 상태의 역할 구분 (`DanpungProjectionOwner`)**:
  - `blocked` (영구 맵): 사용자가 명시적으로 해제한 상대(`user:address`). 사용자가 그 전화를 다시 명시 선택(`connect()`)하거나 재페어링(`BOND_BONDED`)할 때까지 자동 재연결을 차단한다.
  - `blockedEnded` & `cancelTarget` (**`CANCEL_TARGET_MS = 40,000 ms`** 시한): 직전에 종료·취소된 대상의 지연 `details()` 콜백을 잡아 즉시 네이티브 종료(`op=3`)시키기 위한 40초 한정 추적 표식이다. 이 40초를 전체 재연결 차단의 유효 시간으로 오해해서는 안 된다.
- **회귀 대조 `CP-12`의 정확한 의미**: `sametype33`의 `31/33` 중 `CP-12`는 `CP A → CP B` 연결 실패가 아니다. CP A가 활성인 동안 설정 화면에서 **무관한 AA 기기를 삭제**하려 할 때 `PhoneProjection` Binder가 없어 소유권을 확인할 수 없으므로 `DanpungProjectionDelete`가 안전상 삭제를 보류하는 설계 경계 사례다. [기기 삭제 정책](../../src/kr-projection-delete/DanpungProjectionDelete.java#L126-L135)

### 3.4 22개 실차 양방향 전환 시험 시나리오 체계 (`0.9.3-r2` 정비)

단풍 개발 모드 시나리오 체계는 두 대의 무선 전화(AA 폰 + iPhone) 사이의 전환 경로를 3개 묶음 **22개 시나리오(필수 20개 + 선택 2개)**로 체계화했다(`0.9.3-r2`에서 구 21번 `cp_keepbt off` 시나리오를 제외하고 22·23번을 21·22번으로 정비). `0.9.4-r1`부터는 iPhone 통화 음성·마이크 보호를 위해 `cp_keepbt` 스위치를 기본 `off`로 복원했으므로, 듀얼폰 전환 시나리오를 시험할 때는 `[CarPlay] → 무선 CarPlay 중 블루투스 유지` 설정 상태도 함께 기록한다.

| 시나리오 묶음 | 번호 범위 | 검증하는 전환 경계 | USB 로그 저장 경계 |
|---|---|---|---|
| **첫째 묶음: 부팅·메뉴·빠른 왕복** | `1 ~ 6` | 냉간 부팅 직후 양립(`mask=3`) 전환, 기본 `CP → AA` / `AA → CP`(동일 부팅 2차 CP), 연결 중 마음 바꾸기(`A → B → C`), 즉시 되돌리기, CP 대체 시도 중 50초 재탭 | `7번` 시작 전 **저장 1** |
| **둘째 묶음: BT 목록·오디오·팝업** | `7 ~ 14` | BT 설정 목록에서 비화면 폰 탭 / 화면 폰 끊기 후 전환, 길안내 음성+음악 재생 중 양방향 전환, AA 폰 BT 토글 팝업 전환, 차가 끊은 iPhone BT 토글 후 30초 무자동복귀 확인 | `15번` 시작 전 **저장 2** |
| **셋째 묶음: 폰 측 종료·자발 복귀·재부팅** | `15 ~ 20` (+ 선택 `21 ~ 22`) | iPhone/AA 폰 Wi-Fi 끄기 후 전환, AA 중 iPhone 자발 복귀(`mask=3`), 양립 상태 iPhone 탭, 복귀 직후 15초 규칙 탭, 재부팅 후 동일 부팅 2차 CP 재현 | `21번` 시작 전 **저장 3** |

---

## 4. 끊김을 막는 보호 동작: USB 전원 리셋 차단 · BT 유지 · 테마 건강 가드

### 4.1 무선 CarPlay 중 USB VBUS 전원 리셋 우회 (`skipWirelessUsbReset`, `0.9.3`)

순정 `HKMC_DiPO`의 `DipoService.resetUSB()`(세 호출 지점 `bP`/`cv`/`cw`)는 유선 CarPlay 시작·오류 복구 때 USB 포트의 VBUS 전원을 강제로 껐다 켠다. 외장 USB Wi-Fi 동글로 무선 CarPlay를 쓰는 차량에서 이 함수가 호출되면 **시작 ~6초 뒤 동글 전원이 내려가며 무선 CarPlay 세션 자체가 끊어진다.**

`DanpungProjectionOwner.skipWirelessUsbReset()`은 다음 순서로 유선 안전을 최우선 보존하며 무선 리셋만 정확히 건너뛴다. [USB 리셋 판정](../../src/kr-projection-owner/DanpungProjectionOwner.java#L279-L295)

1. **`Bridge.sUsb == true`(유선 CarPlay)이면 즉시 `false`** (유선 USB 복구는 100% 순정 유지).
2. `Bridge.sSession || Bridge.sCpClient || Bridge.sCpWireless || ownerWireless` (`!closing && !nativeWired && (active != null || explicitConnect != null || nativeStarted)`) 중 하나가 참이면 `true`를 반환해 `DipoService.resetUSB()`를 `return-void`로 생략한다.
3. 예외나 판정 불가 시 `false`로 fail-open하여 순정 처리를 따른다.

*(참고: 구형 진단 오버라이드 `persist.danpung.cp.skip_usb_reset`의 런타임 읽기는 `0.9.7-r2`에서 제거되었으며, 실제 제거 시 `preun.sh`의 `/data/property/persist.danpung.cp.skip_usb_reset` 잔여 파일 정리만 유지한다.)*

### 4.2 두 개의 서로 다른 "5초 창" 구분 (`keepWirelessBt` vs `keepSessionOnComp4Disconnect`)

| 보호 메커니즘 | 5초 상수 | 목적과 동작 지점 | 동작하지 않는 경우 |
|---|---|---|---|
| **무선 BT 유지 (`keepWirelessBt`)** | `KEEP_BT_TAIL_NS = 5,000 ms` | **`persist.danpung.cp.keepbt == "1"`이 명시적으로 켜진 경우에 한해**, 무선 CarPlay가 살아 있거나(`sCpWireless`) 비명시적 무선 종료 후 **5초 이내**에 순정 `f/c.g(true)`의 블루투스 비활성화 호출을 생략해 2차 전화 BT/SPP 링크를 보존한다(`0.9.4-r1` 기본값 `off`, 업그레이드 시 `keepbt0.migrated` 1회 강제 `off` 전환; 명시적 `ownerDisconnect == 1` 시 `wirelessEndNs = -1`로 5초 꼬리 생략). | 기본 상태(미설정·`"0"`·속성 판독 불가 시 순정 `f/c.g(true)` 실행하여 iPhone 통화 음성·마이크 보호), 유선 CP(`Bridge.sUsb`) |
| **새 SPP 부착 보호 (`keepSessionOnComp4Disconnect`)** | `BT_ATTACH_PENDING_NS = 5,000 ms` | `onSppUpAttached()` 직후 아직 CP 세션이 올라오지 않은 초기 **5초 미만** 구간에 도착한 이전 세션의 지연 `comp=4` `disconnected(4)`로부터 `Bridge.sSession`을 보호한다. | `sUsb`/`sCpClient`/`sCpWireless` 활성, `sAddr == null`, `sendDetach()`/`onIap2Connected(1/4/5)`/`created()` 후 |

### 4.3 무선 CarPlay 테마 건강 가드 (`CpLayoutDiag.evaluateHealthGuard`, `10초 × 2회`)

통합 설정 `cp_climate=on`(기본값 `on`, CarPlay 공조·테마 동시 구동; 구 단독 `cp_theme`는 은퇴)이 켜진 차량에서 특정 iOS 버전이나 테마 자산 불일치로 무선 CarPlay가 반복적으로 즉시 끊기는 무한 루프를 방지하기 위해, `CpLayoutDiag.evaluateHealthGuard()`는 **세션 종료 시점(`ev=3`)마다** 부팅 단위 건강 상태를 평가한다(`SETUP`에서 `uiSync` 비트 `0x8`이 실제 활성화된 테마 세션에 한해 `sy != 1` 단명 스트라이크를 계수). [테마 건강 가드 구현](../../src/kr-cptheme/java/kr/danpung/cpc/CpLayoutDiag.java#L434-L451)

```mermaid
stateDiagram-v2
    [*] --> Healthy: 부팅 시작 (guardStrikes=0, guardTripped=false)
    Healthy --> Healthy: 비테마/유선(1) 또는 dur>10s(2) 또는 소유자/전환 종료(3/4)
    Healthy --> Strike1: 무선 테마 세션이 sy!=1, 0<=dur<=10s, ow==0, sw==0 (GE_STRIKE=0, strikes=1)
    Strike1 --> Healthy: 다음 테마 세션이 sy==1 또는 wasLive && dur>=60s (GE_HEALTHY_RESET=6, strikes=0)
    Strike1 --> Tripped: 두 번째 비정상 단명 종료 (GE_TRIPPED=5, strikes=2 -> sys.danpung.cptheme.guard)
    Tripped --> Tripped: 이번 시동 동안 CarPlay 테마·공조 함께 보류 및 기본 CarPlay 연결 (GE_ALREADY_GUARDED=8, cp-theme-retry로 해제 가능)
```

| `cpsess` `ge` 코드 | 상수 이름 (`CpLayoutDiag`) | 판정 조건 | `guardStrikes` 변화 |
|---:|---|---|---|
| `-1` | `GE_NONE` | 세션 시작(`ev=1`) 또는 3초 재검사(`ev=2`) | 변화 없음 |
| `1` | `GE_NOT_THEMED` | 유선(`transport != 1`) 또는 테마 미적용(`guardThemed != 1`) | 변화 없음 |
| `8` | `GE_ALREADY_GUARDED` | 이번 부팅에서 이미 `guardTripped == true` | `2` 유지 |
| `6` | `GE_HEALTHY_RESET` | UI 동기화 완료(`sy == 1`) 또는 활성 세션 `dur >= 60초` | **`0`으로 초기화** |
| `2` | `GE_DURATION` | 세션 길이 `dur < 0` 또는 `dur > 10초` | 변화 없음 |
| `3` / `4` | `GE_OWNER_DISC` / `GE_PP_SWITCH` | 소유자 명시 해제(`ow == 1`) 또는 PhoneProjection 전환(`sw == 1`) | 변화 없음 (초기화 안 함) |
| `7` | `GE_UNKNOWN_INPUT` | `ow < 0` 또는 `sw < 0` (종료 원인 미관측) | 변화 없음 |
| `0` | `GE_STRIKE` | 위 배제 조건 모두 통과, 1회차 비정상 단명(`0..10초`) | `0 → 1` |
| `5` | `GE_TRIPPED` | 위 배제 조건 모두 통과, **2회차 비정상 단명 누적** | `1 → 2` (`guardTripped=true`, `sys.danpung.cptheme.guard` 발행) |

> **안전한 부팅 단위 복구 계약**: `sys.danpung.cptheme.guard`는 이번 시동 동안 CarPlay 테마와 공조 광고를 함께 보류해 기본 CarPlay 연결을 확보하는 국소 가드이며, 관리 앱의 `cp-theme-retry`로 재부팅 없이 재시도 해제가 가능하다(AA 공조는 독립 유지). 자동차의 USB·BT 서브시스템을 강제 재시작하거나 헤드유닛을 재부팅하지 않으며, 사용자가 직접 안전 모드를 요청할 때만 관리 앱(`control.sh`)이 별도 재부팅 절차를 수행한다. [관리 앱 상태·안전 모드](../../packaging/runtime/dp-manager/control.sh)

### 4.4 `DanpungProjectionOwner` 비동기 작업(`Work`) 오퍼레이션 코드표

`DanpungProjectionOwner.run(generation, operation, peer)`는 모든 비동기 작업을 단일 브리지 워커 핸들러에 직렬화하고, `valid(token)` 세대 검증으로 구세대 작업을 자동 폐기한다.

| `operation` 코드 | 실행 메서드 | 목적 |
|---:|---|---|
| `0` / `6` | `retryDetails()` + `publish(token, refresh)` | 네이티브 `details`/`started`/`finalized`/`runningPP` 상태 게시 |
| `1` / `7` / `8..10` | `connect()` / `expire()` / `resume()` | 명시적 CP 연결, 5초/10초 감시 만료, F6 `sendDetach()` 후 재개 |
| `2` / `3` / `16` / `17` | `disconnect()` / `endWired()` / `detachExplicit()` | 결합 해제·명시 종료(`0x11` 폴백 포함), 유선 CP 종료, 즉시 `BT_DETACHED` |
| `4` / `5` | `register()` / `unregister()` | 브리지·프로젝션 소유권 리스너 등록 및 해제 |
| `11` / `13` / `14` | `stopRetry()` / `stopDeadline()` / `stopReregister()` | `NOT_FOUND` 재시도·Bonjour 재등록 및 3초 시한 만료 해제 |
| `15` / `18` | `cancelExpire()` / `abortUnsolicitedAa()` | 40초 `cancelTarget`/`blockedEnded` 만료, 활성 AA 중 비요청 CP 즉시 종료 |

---

## 5. 검증 범위와 실행 가능한 호스트 대조

| 검증 묶음 | 결과 | 확인 범위 및 한계 |
|---|---|---|
| **수정 전 기준 차량 실차 표본 (`0.9.3`)** | `AA → CP` 2/2 성공, `CP → AA` 8/8 실패 (`0x11`) | 방향별 실패 위치를 특정한 수정 전 표본. 수정 후 성공률 통계가 아니다. |
| **CP 종료·`0x11`·자동재생·부착 호스트 JVM 시험** | `tests/core/test_dipo_owner.py` **31개 회귀 스위트** (종료 사다리 52/52 · 보완 62/62 [`0x11` 전용 10건 포함] · 부착/재선택 142/142 · `keepbt` 통합 588건+ 통과) | Android API 18 스텁과 모형 서비스로 분기·세대·타이머·불변식을 검증. 실제 `libCarPlay.so` 및 차량 RF 환경은 별도 실차 확인 필요. |
| **테마 건강 가드 14단계 합성 시퀀스** | 14/14 일치 | 유선/테마 꺼짐/11초/소유자 종료/전환/원인 미상 배제, 10초 경계, 60초·`sy=1` 초기화, 2회 발동 및 이미 보류 상태 확인. |
| **동일 프로토콜 2대 기기 회귀 (`sametype33`)** | 31/33 일치 (설계 경계 2건: `AA-3`, `CP-12`) | 실제 DEX 대조 기반 회귀 확인. |
| **저장소 공개 재현 스크립트** | `connection_replay.py` (기본 + `--android-jar`) & `connection_stop_check.py` | 누구나 `SwitchCore`/`HolderTable`/`250 ms × 3` 장벽 및 `0x11` smali 구조를 즉시 재검증 가능. [전환 재생기](examples/connection_replay.py) · [정지 검사기](examples/connection_stop_check.py) |

공식 V039 프로필 4종(`neev`/`ax1`/`nx4`/`ceev`) 중 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`, `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기)에서만 수행했으며, `AX1`·`NX4`·`CEEV` 및 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계로 실차 테스트가 필요하다. 새 차종에 이식할 때는 ① `AA → CP` 1회, ② `CP → AA` 1회(준비 → 종료 요청 → 실제 `status=4` → 다음 세션 `status=3` 각 단계 분리 기록), ③ `AA A → AA B` 및 `CP A → CP B`, ④ 도중 `A → B → C` 재선택 순으로 실차 확인해야 한다. [검증 방법](verification.md) · [포팅 절차](../PORTING_KO.md)
