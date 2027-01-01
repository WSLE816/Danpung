# 양방향 기기 전환 (`AA ↔ CP`) 상태기계, `0x11` 종료 복구와 보호 가드

CarPlay(CP)를 사용하다가 Android Auto(AA) 휴대전화를 선택하거나 그 반대로 전환할 때, **다음 전화가 준비되었다는 사실과 이전 전화의 네이티브 세션이 실제로 끝났다는 사실은 완전히 별개**다. 국내형 아이오닉 5(`NEEV.KOR V039.001.260902`)의 `0.9.3` 실차 시험에서 `AA → CP`는 2회 모두 성공했지만 **`CP → AA`는 8회 모두 첫 탭 전환이 막혔고**, 실패한 여덟 번 모두 DiPO의 `disconnectCarPlay()`가 동일하게 **`0x11 (NOT_INITIALIZED)`**을 반환했다.

이 문서는 `0.8.1-r5`의 `CP → AA` 5중 병목(`S1..S5`) 분석에서 출발해 `0.9.2`의 2-패스 원인 규명, `0.9.3`의 단일 패스 및 종료 장벽, 그리고 `0.9.3-r1`의 `0x11 (NOT_INITIALIZED)` 근본 수정에 이르는 **양방향 `AA ↔ CP` 및 동일 프로토콜 2대 기기 전환 상태기계의 전체 설계**를 정리한다. 또한 무선 CarPlay 중 USB Wi-Fi 동글을 보호하는 `skipWirelessUsbReset()`과 단명 반복 시 부팅 단위 폴백을 수행하는 `CpLayoutDiag` `10초 × 2회` 테마 건강 가드를 코드 근거와 진단 스키마(`cpstop` · `connattach` · `cpsess`)와 함께 다룬다. [전환 상태기계](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/SwitchCore.java) · [보유자 표](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/HolderTable.java) · [PhoneProjection 어댑터](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungPendingSwitch.java) · [DiPO 소유자](../../src/kr-projection-owner/DanpungProjectionOwner.java)

---

## 개발판의 무선 전환 정책

`0.9.9-r1` 개발판의 네 앱은 같은 [Rust 라이브러리](../../src/d-native/crates/d-wireless/src/lib.rs) `libDWireless.so`를 사용한다. 각 프로세스의 [WirelessPolicy](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java)는 기기 동일성, 상태와 경과 시간 등 숫자만 JNI에 넘긴다. Android의 서비스 객체·메시지·연결 예약과 실행 권한은 각 앱에 남는다. 앱 사이에 같은 번호의 세대가 관측돼도 동일한 세션으로 간주하지 않는다.

| 처리 주체 | Rust가 판정하는 조건 | 앱이 실행하는 동작 |
|---|---|---|
| [PhoneProjection](../../src/d-native/crates/d-wireless/src/switch.rs) | 이전 기기와 새 선택의 관계, 보유자 변경, 명시 전환·신규 페어링, 재시도 기한 | 서비스·사용자·예약 객체를 확인하고 해당 기기의 종료와 다음 연결을 위임한다. |
| [GPM](../../src/d-native/crates/d-wireless/src/wireless_aa.rs) | AA 활성 세대와 영상·음원 준비, 자동 진입·재생 가능 여부 | 기존 핸들러에서 활성 세션의 작업을 예약하고 서비스가 바뀌면 이전 작업을 정리한다. |
| [DiPO](../../src/d-native/crates/d-wireless/src/wireless_cp.rs) | CarPlay 중복 활성화와 복귀, 첫 화면과 음원 소유 상태 | 현재 연결의 화면을 열고 필요한 경우에만 음원 포커스와 재생을 요청한다. |
| [네 앱의 AP 소비자](../../src/d-native/crates/d-wireless/src/wireless_ap.rs) | 순정·외부 대기·준비·사용 불가 상태, 임대 재사용과 재개 조건 | 각자 등록한 요청만 재개한다. iAP2는 송신 직전 임대와 서비스 상태를 다시 확인한다. |

`WirelessPolicy`는 라이브러리 적재 실패나 비활성화 상태에서 `-1`을 반환한다. 이때 외부 AP 사용이나 추가 연결을 승인하지 않는다. [순정 Wi-Fi 위임과 임대 갱신](connection-establishment.md)은 AP 처리 단계에서 확인한다. 연결 요청이 실제로 위임됐는지, 첫 화면과 음원이 준비됐는지는 서로 다른 사건이다.

DiPO는 같은 JNI 진입점에서 [CarPlay 주 안내의 회전과 거리](packet-analysis.md#개발판의-carplay-주-안내-판정)도 판정한다. 이 계산은 DiPO 프로세스에서 끝난다. 아래 조정기의 `tbt`는 주 안내 송신 결과를 조회한 값이며 개별 회전을 승인하는 데 쓰지 않는다.

### 상주 Rust 조정기와 실행 권한

`dp-native-health`의 [기존 감독 프로세스](../../src/d-native/crates/d-core/src/service.rs)가 [DHub](../../src/d-native/crates/d-core/src/hub.rs) 스레드를 한 개 실행한다. 감독 대상인 상태 감시 작업이 재시작돼도 같은 프로세스의 조정기는 유지된다. 별도의 NEMESIS 서비스 등록이나 관리 앱의 상시 실행은 필요 없다. 로그, 공조와 USB Wi-Fi는 기존 작업자와 장애 격리를 유지한다.

1. 각 앱은 바뀐 상태를 [32바이트 숫자 스냅샷](../../src/d-native/crates/d-common/src/hub.rs)으로 보낸다. [송신부](../../src/d-native/crates/d-wireless/src/hub.rs)는 비차단 로컬 소켓에서 한 번만 전송하고 닫는다. 발행자는 응답을 기다리지 않는다. 전화 주소, 일련번호, AP 인증 정보와 공조 제어값은 싣지 않는다.
2. 조정기는 송신 프로세스와 역할을 대조한다. 같은 발행자의 역순·중복 순번, 교체된 프로세스와 2초를 넘긴 표본을 거절한다. 순번이 빠지면 누락 수를 더하고 그 출처의 최신 전체 상태를 사용한다. 허브 재기동과 전원 전환 때 세대를 바꾼다. 각 앱은 다음 유효한 사건에서 다시 발행한다. 구독이 끊긴 사이의 명령을 재생하지 않는다.
3. PP가 전환을 확정해 대기하는 동안 다른 프로토콜의 무선 자동 진입·재생은 선택 세대 기준 최대 10초간 보류할 수 있다. 시간 만료와 대상 해제 후 기존 판정으로 돌아간다. 같은 프로토콜 내 기기 교체는 PP가 현행 사용자, GPM·DiPO의 활성 상태, 슬롯과 실행 객체를 대조한다. 원래 토큰이 없는 통지를 주소만으로 특정 과거 시도에 매칭하지 않는다.
4. [공조 서버](../../src/d-native/crates/d-core/src/climate/server.rs)는 명령 접수 때 전원 세대를 저장한다. 조정기가 있으면 허브·기기 선택·호출 프로토콜의 세대도 저장한다. 최초 쓰기, 후속·대체 쓰기, 소켓 전송 대기 해제 때 다시 대조한다. 세대가 달라지면 아직 발송하지 않은 쓰기를 만료 처리한다. 일부라도 전송한 호출은 중간에 자르거나 다시 보내지 않는다. AP 교체와 화면·음원 상태 변화만으로 공조 세대를 바꾸지 않는다. 기존 주행 조건·지원 사양과 호출자 검증은 계속 적용한다.
5. 조정기가 없으면 기존 소유자 판정이 유지된다. 이미 발행한 자동 동작 제한은 자체 기한까지만 유효하다. 조정기는 연결·종료·공조 명령을 새로 만들지 않는다. 전원 정지 때 관리 상태를 비우고, [로그 감독자](../../src/d-native/crates/d-core/src/supervisor/mod.rs)는 요청을 보존하며 필터와 수집을 정지한다. 전원 복귀, 수동 종료, 안전 모드, USB 저장 결과를 대조해 재개한다. 대기전류는 별도의 차량 측정이 필요하다.

### 지연된 발행자와 전원 전환

PhoneProjection은 게시 순서를 확정한 뒤 같은 잠금 안에서 현재 선택과 Android 경과 시각을 함께 읽는다. 잠금을 기다리기 전에 읽은 시각을 새 선택에 적용하면 경과 시간이 음수가 되어 유효한 선택을 지울 수 있다. 만료된 요청을 이전 시각으로 다시 활성화할 수도 있다. [경합 재생](../../tests/porting/PendingObservation.java)은 CP 선택·만료, AA 선택·만료, CP 재선택을 늦은 콜백과 교차한다. [호스트 및 설치본 검사](../../tests/porting/test_acc_power.py)는 발행 순번과 대상을 확인한다. 소켓으로 보내는 동안에는 선택 상태 잠금을 놓는다.

발행 앱과 조정기는 절전 시간을 포함하는 같은 밀리초 시계(`CLOCK_BOOTTIME`)를 사용한다. 조정기가 이 시계를 읽지 못하면 기존 `/proc/uptime`을 읽는다. 두 시계의 정밀도 차이로 수신 시각보다 최대 20ms 앞서 보이는 상태는 수신 시각부터 적용한다. 그보다 앞서면 거절한다. 늦게 도착한 상태와 반복 통지는 선택 기한을 연장하지 않는다.

조정기는 덜 도착한 메시지를 최대 16개까지 같은 스레드에서 기다린다. 각 연결의 기한은 수락 후 15ms이며, 특정 발행자의 나머지 바이트를 기다리는 동안에도 다른 앱의 완성된 상태와 관리 조회를 처리한다. 한도에 이르면 새 미완성 메시지만 버린다. 접속을 읽을 때마다 기한을 갱신하지 않는다. 기한이 끝나면 해당 연결만 닫고 PP의 전환 기한은 그대로 유지한다. [분할 수신과 프로세스 교체 시험](../../tests/core/test_wireless_hub.py)

[USB Wi-Fi 공급자](../../src/dp-usbwifi/kr/danpung/grt/ProviderMain.java)는 외부 AP를 조사한 뒤 전원을 다시 확인한다. 조사 도중 정지가 확인되거나 조사와 게시 사이에 전원 세대가 바뀌면 기존 임대와 준비 중인 후보를 폐기한다. 인증된 조회가 전원 복귀를 먼저 감지하면 기존 대기 스레드를 깨운다. 복귀 후에는 내장 Wi-Fi 부재와 외부 AP의 안정을 다시 확인하며, 호출이 없을 때도 복귀를 놓치지 않도록 기존 1초 전원 확인을 유지한다. 공개 상태 속성은 실제 값이 같으면 다시 쓰지 않는다. 만료 시각이 바뀐 임대는 갱신하며, 쓰기 뒤 값이 일치하지 않으면 다음 조사에서 다시 확인한다. [정지 및 복귀 시험](../../tests/porting/test_acc_power.py)

### 정지 직후 재승차

PhoneProjection은 같은 프로세스에서 서비스가 교체돼도 수신기를 새 서비스의 Context에 등록한다. 이전 서비스의 등록이 늦게 끝나면 그 등록만 해제한다. 기기 조회와 Bluetooth·전원 수신기 중 하나만 등록된 경우 다음 부착에서 빠진 수신기만 등록한다. 두 수신기는 기존 처리 스레드를 공유한다.

전원 상태는 기존 OEM 서비스의 현재값으로 확인한다. 7과 255에서 정지하고 0에서 복귀한다. 과도기 상태와 조회 실패 시에는 직전 판정을 유지한다. EV6는 국내형 V040 `001.261103`의 `CVEV` 또는 `ECOKMC` 제품명에 `0000`과 활성 모델 `cvev_kr`가 모두 확인될 때만 이 전원 표를 사용한다.

정지에 들어갈 때 PhoneProjection은 휘발성 속성 `sys.danpung.accstop`에 1을 쓰고 `sys.danpung.accgen`을 한 번 증가시킨다. 후자는 두 콜백 사이에 정지와 복귀가 모두 끝난 상황을 구별한다. 이 값에는 휴대전화 정보가 없다. 정지 중에는 단풍이 보류한 연결과 SPP 재시도만 취소하며, 순정의 활성 연결을 끊지 않는다.

조정기가 정지 알림을 받지 못하고 다음 전원 세대에서 켜진 상태만 관찰해도 이전 기기 선택과 세션을 비운다. 기기 선택 변경이 속성에 반영되지 않으면 50ms 뒤에 확인하고 다시 실패하면 200ms 뒤에 한 번 더 시도한다. 새 선택은 대기 중인 값을 즉시 대체한다. 이후에는 다음 이벤트까지 별도 타이머를 예약하지 않는다. [조정기 시험](../../tests/core/test_wireless_hub.py) · [공조 발송 전 만료 시험](../../tests/climate/test_dcore_climate.py)

네 앱은 기존 AP 요청을 재개하기 전에 서비스와 전원 세대를 확인한다. 정지 중에는 기존 AP 스레드가 복귀 여부만 확인한다. 복귀 후 이전 임대는 재사용하지 않는다. 무선 AA와 CP는 같은 서비스가 살아 있어도 이전 전원 세대의 화면과 재생 예약을 실행하지 않는다. 새 자동 동작은 원래의 세션 활성 조건을 충족해야 한다. [AP 전환 시험](../../tests/wifi/android/PowerCycleTest.java) · [자동 화면·음원 시험](../../tests/core/test_session_power.py)

기기 선택 속성 `sys.danpung.ppswitch`의 기록이 지연될 때는 발송 중인 한 건과 대기 중인 최신 상태만 유지한다. 재시도·종료가 이어져도 마지막 명시 선택의 순번과 방향을 보존한다. 기록 실패 시 새 선택을 우선하며 추가 시도는 최대 두 번이다. 정지가 확인되면 이전 방향을 지우고 대기 중인 기록이 끝나는 대로 작업 스레드를 종료한다. [지연·누락·정지 회귀](../../tests/porting/SwitchPublication.java)

### 상태 판독과 시험

`DCore hub status`와 USB 저장의 시스템 정보에서 `hub v=1`을 확인한다. `epoch`는 허브 세대, `selection`은 PP의 선택 교체, `target`은 확정된 전환 목표(1 CP, 2 AA), `aa`와 `cp`는 독립된 세션 변경 횟수다. `s번호`에는 해당 발행자 내부의 세대, 순번, 상태 비트, 마지막 관측 이후 경과 시간(ms)을 담는다. 누락된 항목은 미확인이다. 오래된 표본만으로 현재 성공을 선언하지 않는다.

| 항목 | 의미 |
|---|---|
| `s1` | PP 목표 하위 2비트, CP 보유 4, AA 보유 8, 확정 16, SPP 대기 32, 대상 SPP 확인 64 |
| `s2`, `s3` | GPM과 DiPO 각각 활성 1, 화면 2, 음원 포커스 4, 재생 확인 8, 무선 16, 유선 32, 재생 요청 64 |
| `s4`~`s7` | GPM·PP·iAP2·DiPO 각각 AP 상태. 0 미확인, 1 순정, 2 대기, 3 준비, 4 사용 불가 |
| `off` | PP 전원 사건과 현재 전원 속성으로 판단한 정지 상태. 명시적 복귀 후 새 표본을 기다린다. |
| `s9` | 공조 클라이언트 접속 AA 1, CP 2, 바인더 연결 4, 구독 AA 8, CP 16 |
| `tbt`, `theme` | 조회 시점에 읽은 주 안내 송신 영수증(1 AA, 2 CP)과 테마 상태·사유·시각. 세션에 대한 실행 권한으로 사용하지 않는다. |

[Linux 통합 시험](../../tests/core/test_wireless_hub.py)은 `DANPUNG_DCORE_BIN`에 Linux 또는 ARM DCore를 지정하고 `PYTHONDONTWRITEBYTECODE=1 python3 -I -B tests/core/test_wireless_hub.py -v`로 실행한다. ARM 실행에는 QEMU가 필요하다. 독립된 JVM과 모의 패키지·프로세스 자료로 역할, 순번, 기기 교체, 전원 전환과 재기동을 검증한다. 같은 로컬 소켓을 쓰는 시험은 동시에 실행하지 않는다.

## 1. 세 계층의 상태 모델과 전환 진화사 (`0.8.1-r5` → `0.9.3-r1`)

### 1.1 단풍이 대조하는 세 가지 독립 상태

| 상태 소유 계층 | 저장하는 진실(Source of Truth) | 방지하는 결함 |
|---|---|---|
| **PhoneProjection 순정 슬롯 (`lP` / `lQ`)** | UI에서 현재 표시 중인 장치(`lP`)와 다음으로 요청한 대상(`lQ`). 슬롯이 비어(`type=0`) 있어도 GPM이나 DiPO 안에는 실제 활성 세션이 살아 있을 수 있다. | "슬롯이 비었으니 바로 새 전화를 붙여도 된다"고 오판해 두 세션을 충돌시키는 오류 |
| **`HolderTable` (프로토콜별 실보유자 표)** | 무선 전화의 실제 콜백 `status=2/3`으로 `cp`/`aa` 항목을 갱신. 같은 전화의 재통보(`Connect Status re-update`)는 **동일 `epoch`를 유지**. 해당 보유자 본인의 `0/1/4`가 올 때만 해제(`CLEARED`). | 제삼자 전화의 종료 통지로 현재 보유자를 지우거나, 같은 전화의 상태 재통보를 새 연결로 오인하는 오류 |
| **`SwitchCore` 선택 세대 & `DanpungProjectionOwner` CP 세대** | `SwitchCore.generation`은 사용자 탭·예약 메시지(`MARKER=0x4c535704`)·기한을, `DanpungProjectionOwner.generation`은 DiPO 네이티브 세션·명시적 연결/해제 작업(`Work`)의 수명을 각각 격리한다. | `A → B` 전환 도중 사용자가 `C`를 다시 탭했을 때 큐에 늦게 남아 있던 `B` 작업이 `C`를 덮어쓰는 오류 |

> **콜백 규칙의 엄격한 차이**: 일반 단일 슬롯 전환의 `SwitchCore.reserveEnd()`는 반드시 **`status == 4`, 직전 전화(`previous`) 일치, 순정 요청 슬롯(`lQ`)의 목표 전화(`target`) 일치**를 모두 요구한다. 반면 `HolderTable.report()`와 이중 보유자 경로의 `DanpungPendingSwitch.status()`는 실제 보유자의 종료를 `0`, `1`, `4` 중 하나로 관찰한다.

> **통지를 판정하는 시점**: `status()`는 순정 상태 메서드의 진입부에서, 종료 예약 훅은 같은 메서드의 중간에서 실행된다. 그때 기기 기록은 통지 전의 값이고 슬롯도 연결 통지에서는 이전 값이다. 두 번 이상 선택한 뒤의 통지는 GPM·DiPO의 현재 상태로 판정한다. 연결(`3`)은 그 프로토콜이 활성이고 순정 슬롯과 진행 중인 선택이 같은 프로토콜의 다른 전화를 가리키지 않을 때 받는다. 선택 처리가 끝나고 슬롯도 비어 있을 때 온 늦은 연결 통지는 가려낼 수 없으며, 새 전화의 연결 통지가 오면 보유 기록을 그 전화로 고친다. 종료(`0`, `1`, `4`)는 그 프로토콜이 활성이 아닐 때 받는다. AA의 연결 중(`2`)은 GPM 활성 전에 오므로 증명할 수 없어 받지 않는다. SPP 재시도는 이 메서드 밖에서 실행되므로 저장된 슬롯과 기록까지 대조한다. 근거는 실차 기록의 순서를 재생한 PC 시험이다.

### 1.2 `SwitchCore` 7단계(`phase 0..6`) 상태 전이도

```mermaid
stateDiagram-v2
    [*] --> Idle: phase 0 (target == null)
    Idle --> Selected: phase 1 (select / selectDual)
    Idle --> Confirmed: phase 2 (selectEmpty / selectWiredCp)
    Selected --> Confirmed: phase 2 (reserveEnd: status==4, previous & lQ 일치)
    Confirmed --> Queued: phase 3 (busy() -> markQueued 500ms, max 20)
    Confirmed --> OtherEnding: phase 4 (dual: endOther() -> endProtocol 요청)
    Queued --> OtherEnding: phase 4 (busy() 중 상대 보유자 종료 요청)
    OtherEnding --> ConnectingAfterEnd: phase 5 (otherEnd(): 상대 0/1/4 수신 -> AA 1초 또는 CP 20ms, 일반 재시도 500ms 재예약)
    ConnectingAfterEnd --> SppWait: phase 6 (sppRequest(): SPP 요청 관찰, 130초 상한)
    Queued --> SppWait: phase 6 (sppRequest())
    Selected --> Idle: cancel() / selectionStart() / 10초 만료
    Confirmed --> Idle: idleDispatch() 완료(12) / targetRemoved(7) / 재선택(4)
    Queued --> Confirmed: takeQueued()로 현재 재예약 한 번 소비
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

`DanpungProjectionOwner.disconnect()`는 `service.disconnectCarPlay()` 호출 결과를 **세 개의 배타적 경로**로 분리한다. 두 오류(`NOT_FOUND=15`와 `NOT_INITIALIZED=17`)를 하나로 합치거나 재귀 호출하지 않는 것이 핵심 불변식이다. [종료 분기 구현](../../src/kr-projection-owner/DanpungProjectionOwner.java)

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
        Owner->>Owner: 종료 시한부터 예약 (최초 포함 3회, 3초)
        Note over Owner: +0.5s 재시도 -> +1.0s reregisterBonjourRecord() -> +2.0s 마지막 재시도
    else 반환값 == 0x11 (NOT_INITIALIZED=17) [AirPlay :7000 선행 직결]
        Owner->>Owner: 재시도 해제, stopLine(op=1, ret=17)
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
| **`NOT_FOUND (15)`** | `stopPeer == null && active == peer && nativeStarted && !nativeFinalized && !sUsb && !nativeWired` | 동일 상대·세대에 한해 **Bonjour 재등록 사다리** 가동: `+500 ms` 재시도(`op=11`) → `+1,000 ms` `reregisterBonjourRecord()`(`op=14`) → `controllerAdded` 수신 시 남은 회차 조기 재시도 → `+2,000 ms` 최종 재시도(최초 포함 총 `LIMIT = 3`회) | 중간에 `NOT_FOUND` 이외의 결과를 받으면 추가 재시도 중단. 3,000 ms 초과 시 `stopDeadline()`이 `disconnectRequested = false` 및 `stopClearLocked()`로 해제(가짜 `status=4` 미발행) |
| **`NOT_INITIALIZED (17 / 0x11)`** | 위와 동일한 활성 무선 세션 조건 (`abortUnsolicitedAa()`에도 동일 적용) | **`stopDipoFallback()`**이 리플렉션으로 `DipoService.at.b(0x1c, 0L)` (`STOP_DIPO_MSG`)을 **정확히 1회** 요청(`cpstop op=4`). Bonjour 재등록이나 `controllerAdded` 재시도를 예약하지 않음 | `sret == 0`이면 `3,000 ms` 시한(`op=13`)만 예약하고 실제 `onSessionFinalized(1)`을 대기. 서비스 부재/예외(`sret == -1`) 시 즉시 `disconnectRequested = false` + `stopClearLocked()`. 어느 경로에서도 가짜 `status=4`를 합성하지 않음 |
| **기타 오류 / 유선 / 세대 불일치** | 활성 무선 조건 미충족 | 대체 정지 및 사다리 생략, `disconnectRequested = false` 복원 | 정상 콜백 또는 사용자의 다음 선택 대기 |

1.0.5-r1의 무선 CarPlay 선택·취소·재시도는 [연결 확인](../../src/d-native/crates/d-wireless/src/cp_bootstrap.rs)과 [종료 처리](../../src/d-native/crates/d-wireless/src/cp_stop.rs)에서 결정합니다. 순정 조회 도중 프로필·서비스·선택·USB 상태가 바뀔 수 있으므로 Android가 조회 직후 다시 비교합니다. 분리 대기는 같은 블루투스 연결의 상태만 해제합니다. 종료 요청은 기한부터 예약합니다. 기한 예약이 거절되거나 서비스가 사라져도 기존 예약은 이후 사용자 조작을 막지 않습니다. 실제 종료 콜백을 받기 전에는 완료로 알리지 않습니다.

### 2.2 `cpstop v=2` 및 `connattach v=1` 숫자 진단 스키마

실차 로그에서 `CP → AA` 전환 실패 지점을 추적할 때는 두 개의 숫자 전용 진단 줄을 함께 읽는다.

| 진단 줄 | `op` / `result` 코드 정의 | 핵심 판독 필드 |
|---|---|---|
| **`cpstop v=2`** (`DanpungPPOwner`) | `op`: `1`=최초 `disconnectCarPlay()`, `2`=Bonjour 재등록, `3`=재시도, **`4`=`0x11` 전용 `STOP_DIPO` 호출**, `5`=실제 `finalized`, `6`=3초 시한 만료, `7`=세대 변경으로 폐기, `8`=중복 요청 무시 | `ret`(`0=OK`, `15=NOT_FOUND`, **`17=NOT_INITIALIZED`**), `ctl`(컨트롤러 수, `-1`이면 미등록), `cev`(`1` 추가/`2` 제거/`3` 비활성), `comp`(`4`=BT, `5`=Wi-Fi, `9`=둘 다), `live`, `age`, `stop` |
| **`connattach v=1`** (`DanpungPPSwitch` `AttachWatch`) | `op`: `1=GO`(순정 busy 통과 후 실제 연결 착수), `2=CLOSED` / `result`: `1=ATTACHED`(목표 `status=3`), `2=REMOVED`, `3=SUPERSEDED`, `4=CP_BACK`, `5=NO_DISPATCH`, `6=GONE`, `7=OLD`(130초 초과), `8=ENDED`(`status=2` 뒤 종료) | `ms`(탭 이후 총 경과), `end`(CP 실제 종료 시점), `go`(디스패치 시점), `spp`(SPP 요청 시점), `s2`(목표 `status=2` 시점) |

#### 끝낸 쪽과 이유

`cpstop v=2`의 마지막 값 `why`는 단풍이 네이티브 종료를 요청한 이유입니다. 재시도와 대체 정지, 실제 종료까지 같은 요청에 속한 행에는 처음 정한 값이 그대로 남습니다. 1.0.3까지의 `cpstop v=1`에는 `why`가 없으며 기록기는 두 형식을 모두 읽습니다.

| `why` | 종료를 요청한 이유 |
|---:|---|
| 1 | PhoneProjection의 해제 요청. 사용자의 선택과 PhoneProjection의 자동 전환이 모두 여기에 속합니다. |
| 2 | 블루투스 등록 삭제 |
| 3 | 이미 해제했거나 등록을 삭제한 기기의 새 세션 |
| 4 | 취소한 연결 대상이 늦게 시작한 세션 |
| 5 | 해제한 기기가 선택 없이 다시 연결한 세션 |
| 6 | 기기 정보가 도착했을 때 Android Auto가 사용 중 |
| 7 | 세션이 시작될 때 Android Auto가 사용 중 |
| 8 | 다른 기기로 전환하기 위한 유선 CarPlay 종료 |

- `3`부터 `7`까지는 사용자가 고르지 않았거나 이미 취소한 연결을 단풍이 막은 경우입니다. 고른 연결이 실패한 경우와 구분할 수 있습니다.
- 같은 연결에 종료 행(`cpsess`의 `ev=3`)만 있고 `cpstop`이 없으면 단풍이 요청한 종료가 아닙니다. 아이폰, 무선 링크, 순정 중 어느 쪽이 끝냈는지는 이 행만으로 정할 수 없습니다.
- 연결 전에 블루투스 부착만 떼는 처리는 네이티브 종료가 아니므로 `cpstop`을 남기지 않습니다. `ppowner`의 사건 번호로 확인합니다.
- `why=1`에서 PhoneProjection이 전환을 시작한 이유는 같은 시각의 `switchdiag`와 `conncancel`에서 찾습니다.
- 연결할 때 협상한 공조·테마 기능은 `cptheme_neg`의 `setup_of`(제안)와 `setup_en`(승인)에서 확인합니다. 아이폰에 테마 지원을 알렸는지는 `themegate`의 `ok`와 `why`에 있습니다. `why0`은 시동 후 첫 판정입니다. 두 행은 기록 중인 연결에만 남으며 연결 이력에는 저장하지 않습니다.

DiPO 소유자의 고정 문장은 `ppowner v=1 event=N`으로 저장합니다. 95번부터는 이전 버전에서 `<WITHHELD>`로 가려지던 문장입니다. 95는 해제한 기기의 재연결 차단, 96과 97은 Android Auto 사용 중의 차단, 98은 유선 종료 요청입니다. 99는 기기 정보 처리, 100은 연결 게시가 중단된 내부 분기입니다. 125는 이전 버전의 무선 종료 재시도 예약 문구에 해당합니다. 142는 무선 종료 요청에 실패했다는 뜻입니다. 이 번호만으로 재시도가 예약됐는지 알 수 없습니다. 전체 순서는 [DCore 기본 필터](../../src/d-native/crates/d-core/src/logd/basic.rs)의 `owner_line`에 있습니다. 새 문장은 끝에만 추가합니다. 문장에 붙은 세대 번호는 저장하지 않습니다.

> **두 타이머의 독립성 및 `0.9.5-r5` 무선 CarPlay 화면 유예 우선순위**: `PhoneProjection`의 `beforeMessage()` 유예(`CP_STOPPING_DEFER_MS = 250 ms × CP_STOPPING_MAX_DEFERS = 3회 = 최대 750 ms`)는 `sys.danpung.cp.stopping == "1"` 동안 일반·표시된 `what=0` AA 연결 메시지가 `TccCarPlay_Stop()`과 정면 충돌하지 않게 지연시키는 **fail-open 장벽**이며, DiPO의 3,000 ms 종료 시한과는 완전히 독립적이다. 또한 `0.9.5-r5`에서 추가된 무선 CarPlay 화면 이어읽기 유예(`danpung.cp_screen_link_095r5`, 프레임 헤더·본문 합산 최대 `0.6초` 1회 유예) 도중에도 **사용자의 종료·전환 요청이 항상 우선**하여 순정 정리 경로로 즉시 반환하며, 화면 오류와 세션 종료 구분은 일반 로그 OFF 상태에서도 `cp.link.*` / `cp.link.prev.*`(`danpung-cpc.link{,.prev}`) 요약으로 남긴다([연결 장애 색인](connection-fixes.md)).

---

### 2.3 전환 상태와 실제 보유 기기 판독

단풍의 [PhoneProjection 관측기](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungPendingSwitch.java)는 서비스 등록과 전환 처리 뒤에 현재 상태를 복사합니다. 연결을 요청하거나 타이머를 바꾸지 않습니다. 기존 백그라운드 핸들러가 기록 설정을 확인한 뒤 `ppstate v=1`을 출력합니다. 발행 시점의 전체 상태를 한 행에 담고, 기기 주소·일련번호·사용자 번호·AP 접속 정보는 담지 않습니다. [DCore 기본 필터](../../src/d-native/crates/d-core/src/logd/basic.rs)는 정해진 순서와 숫자 범위를 확인합니다.

| 항목 | 해석 |
|---|---|
| `src`, `seq`, `lost` | 프로세스 내 구독 세대, 세대별 판본, 직전 출력 뒤 전달하지 못한 판본 수입니다. 최초 상태 뒤에는 대기 중인 최신 상태 하나만 유지합니다. 병합·기록 중지·전달 실패가 포함될 수 있어 연결 명령 수로 환산할 수 없습니다. |
| `sec`, `ms` | 상태 복사 시점의 단조 시각을 초와 밀리초로 나눕니다. 같은 발행자의 간격을 구할 때 씁니다. 로그 출력 시각이나 AP 표본의 시계와 따로 봅니다. |
| `ev` | 관측 위치입니다. 0은 최초·복귀, 1~5는 선택 시작·선택 처리·종료 예약·상태 통지·사용 중 처리, 6은 메시지 예약·처리, 7은 SPP 요청입니다. 8·9는 CP·AA 무선 연결 위임 지점, 10~14는 초기화·삭제·시간 초과·연결 해제·유휴 분기입니다. 호출 위치만으로 성공을 판정할 수 없습니다. |
| `sel`, `gen`, `target`, `phase`, `confirmed`, `queued`, `other`, `spp` | 관측 시점의 선택 세대, 작업 세대, 대상(0 없음, 1 CP, 2 AA), 단계, 종료 확인·예약 여부, 상대 보유 세대, SPP 대기 여부입니다. 이전 콜백의 발신 세대를 추정하는 데 쓰지 않습니다. |
| `cp`, `cps`, `aa`, `aas`, `same` | CP와 AA 각각의 보유 세대와 상태입니다. −1은 보유표 미확인, 0은 해당 칸이 비어 있음을 뜻합니다. `same`은 선택 대상과 같은 프로토콜의 보유 기기를 비교한 값입니다. 1이면 동일, 0이면 다름, −1이면 비교할 수 없습니다. |

예를 들어 CP에서 다른 iPhone을 선택하면 `target=1 same=0`인 채 이전 CP 보유 세대가 남을 수 있습니다. 새 iPhone의 상태 2·3이 오면 보유 세대가 바뀝니다. 작업이 끝나 `phase=0`이 돼도 CP 세션은 유지될 수 있습니다. AP 세대 변경과 첫 화면·오디오 준비도 별도로 확인합니다.

개발판은 선택·사용 중·상태 통지 때 별도 조회하던 `connmask`, `connfront`, `connhold`와 SPP 전제 예측 로그를 제거했다. 기기별로 확인한 전환 상태는 `ppstate`에서, 이전 기기의 종료와 연결 위임 이후 경과는 `connend`와 `connattach`에서 대조한다. 관측을 꺼도 같은 대상과 순서로 명령이 실행돼야 한다.

**같은 전화의 재선택**에서는 첫 A의 대기 작업과 B를 거쳐 다시 선택한 A의 작업을 분리한다. 단풍의 재예약은 기기 주소가 같아도 세대와 메시지 객체가 맞아야 실행된다. AP 준비 대기는 소유 서비스·선택 세대·사용자가 일치할 때 한 번만 소비한다. 선행 사용자 조회가 늦게 돌아와도 새 요청을 교체할 수 없다.

순정의 65초 연결 만료 메시지 `what=4`와 실제 종료 상태 `status=4`는 별개다. 같은 핸들러의 새 예약은 같은 번호의 대기 메시지를 제거한다. 이미 큐에서 꺼낸 이벤트나 시도 번호가 없는 동일 기기의 상태 통지에는 현재 선택 세대를 임의로 부여하지 않는다.

PC에서 `python -B tools/wireless_replay.py <로그.zip>`을 실행하면 [판독기](../../tools/wireless_replay.py)가 구간별 관측과 AP 변화를 JSON으로 보여 줍니다. `gap`은 수집본의 순번 공백, `stale`은 같은 발행자의 중복·역순입니다. 이전 버전의 로그에 없는 열은 보완하지 않습니다. [합성 전환 시험](../../tests/wifi/android/WirelessSwitchRegressionTest.java)과 [구독 대조 시험](../../tests/wifi/android/SwitchStateTest.java)은 네 Wi-Fi 조건에서 같은 폰 재선택과 동종·교차 전환을 다룹니다. 동글 인식과 실제 폰의 연결 성공은 별도 차량 시험 대상입니다.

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
| **일반 단일 슬롯 전환** (`AA → CP`, `CP → AA`) | `0` | `select()` 추적 시작 → 직전 보유자 종료 확인(`reserveEnd`, `status=4`) → 순정 busy 시 `500 ms` 재시도(`MAX_ATTEMPTS=20`) | `WAIT_END_MS = 10,000 ms`, `TICKET_MAX_MS = 10,000 ms`, `RETRY_DELAY_MS = 500 ms` |
| **양립(`mask=3`) 중 `AA → CP` (`switch_keep=1`)** | `22` | `dualWhy() == 0` 검증 → 순정 65초 타임아웃(`what=4`) 제거 → **AA 백그라운드 유지한 채 `showActiveCp()` 즉시 화면 전환** | `0 ms` 즉시 전환 |
| **양립(`mask=3`) 중 `CP → AA` (`S4`)** | `23` | `dualWhy() == 0` 검증 → 순정 65초 타임아웃 제거 → **백그라운드 `endProtocol(CP)` 1회 요청 + `showActiveAa()` `0 ms` 즉시 화면 전환** | `0 ms` 화면 복귀 + `OTHER_END_MS = 8,000 ms` 중복 종료 억제 |
| **빈 슬롯 뒤 상대 프로토콜 보유 (`AA → CP`)** | `18` | `selectEmpty()` → `endOther()`가 **목표 CP의 순정 `ready == 1` 확인** 후에만 AA 종료 요청(준비 안 된 CP 때문에 멀쩡한 AA를 먼저 끊지 않음) | `OTHER_END_MS = 8,000 ms` (프로토콜별 쿨다운, 재탭 후에도 `HolderTable`에 유지) |
| **빈 슬롯 뒤 CP 단독 보유 (`CP → AA`, `endFirst`)** | `20` | `selectEmpty()` + `endFirst = true` + `AttachWatch` 기동 → CP를 먼저 종료 요청(`endOther`, CP가 살아 있는 동안 AA는 `ready=0`일 수 있으므로 준비 조건 예외) → CP `END` 후 `+1,000 ms` AA 예약 + SPP 조기 재시도(`+3.5 s`, `+7.0 s`) | `AA_AFTER_CP_END_MS = 1,000 ms`, `SPP_RETRY_DELAY_MS = 3,500 ms` (`×2`), `SPP_WAIT_MS = 130,000 ms` |
| **유선 CP → 무선 AA (`S5`)** | `24` | `mask == 1 && wiredCp == 1` 확인 → `selectWiredCp()` → `DanpungProjectionOwner.endWired()`로 유선 CP 종료 후 무선 AA 진입 | `AA_AFTER_CP_END_MS = 1,000 ms` |
| **이미 연결된 iPhone 재탭** | `19` | `HolderTable`의 CP 보유자·순정 기록 `3`·`mask == 1` 검증 → 65초 타임아웃 제거 후 새 연결 대신 `showActiveCp()`로 기존 화면 복귀 | 즉시 복귀 |
| **이미 활성인 단일 AA 재탭 / CP 종료 후 AA 복귀** | `21` / `resumeActiveAa()` | `HolderTable`의 AA `epoch`·`gpm == 6`·`mask == 2` 검증 → 65초 타임아웃 제거 후 새 연결 대신 `showActiveAa()`로 기존 화면 즉시 복귀 | 즉시 복귀 |

> **재탭과 순정 요청 기록(`lQ`)**: `lQ`가 다른 전화를 가리키면 순정이 지금 세션을 끝내고 그 전화로 넘어가는 중일 수 있으므로 `19`와 `21`로 유지하지 않고 순정 전환을 따른다. 다만 순정은 그 전환이 실패해도 `lQ`를 지우지 않으며, 아무것도 연결되지 않은 상태의 선택은 `lQ`에 적지 않는다. 순정이 마지막 선택을 실행한 뒤에 시작된 세션은 그 선택 때문에 끝나는 세션이 아니므로 `lQ`와 관계없이 유지한다. 근거는 순정 코드의 순서를 재현한 PC 시험이다.

### 3.3 동일 프로토콜 전환 (`AA A → AA B`, `CP A → CP B`)과 재연결 차단 수명

- **`AA A → AA B`**: 정상 경로는 A의 실제 `status=4` 뒤 요청 슬롯 B를 1회 디스패치한다. 단, 단풍의 `SwitchCore`가 제삼자 C의 종료를 거절하는 것과 별개로, OEM 외곽 콜백이 무관한 C의 `status=4`로 자신의 대기 슬롯을 소비할 수 있는 순서가 회귀 대조 `sametype33`의 **AA-3**으로 남아 있다.
- **`CP A → CP B` 및 명시적 부트스트랩**: 이미 학습된 B(`learned == true`)는 `service.connectCarPlay(deviceId)`를 먼저 시도하고, `EXPLICIT_NATIVE_WAIT_MS = 5,000 ms` 안에 네이티브 세션 생성(`created()`)이 없거나 즉시 오류가 나면 `bootstrapOnce()`로 SPP 부트스트랩(`onSppUp`/`scheduleSppConnect`)을 1회 대체 시도한다(총 감시 상한 `EXPLICIT_WATCHDOG_MS = 10,000 ms`). 다른 전화의 BT iAP2 부착(`Bridge.sSession`)이 살아 있을 때는 F6 경로로 먼저 `sendDetach()`를 보내고 `DETACH_WAIT_MS = 1,000 ms` 단위로 최대 3회 확인한 뒤 B를 붙인다.
- **세 가지 차단 상태의 역할 구분 (`DanpungProjectionOwner`)**:
  - `blocked` (영구 맵): 사용자가 명시적으로 해제한 상대(`user:address`). 사용자가 그 전화를 다시 명시 선택(`connect()`)하거나 재페어링(`BOND_BONDED`)할 때까지 자동 재연결을 차단한다.
  - `blockedEnded` & `cancelTarget` (**`CANCEL_TARGET_MS = 40,000 ms`** 시한): 직전에 종료·취소된 대상의 지연 `details()` 콜백을 잡아 즉시 네이티브 종료(`op=3`)시키기 위한 40초 한정 추적 표식이다. 이 40초를 전체 재연결 차단의 유효 시간으로 오해해서는 안 된다.
- **회귀 대조 `CP-12`의 정확한 의미**: `sametype33`의 `31/33` 중 `CP-12`는 `CP A → CP B` 연결 실패가 아니다. CP A가 활성인 동안 설정 화면에서 **무관한 AA 기기를 삭제**하려 할 때 `PhoneProjection` Binder가 없어 소유권을 확인할 수 없으므로 `DanpungProjectionDelete`가 안전상 삭제를 보류하는 설계 경계 사례다. [기기 삭제 정책](../../src/kr-projection-delete/DanpungProjectionDelete.java)

#### 같은 휴대전화가 무선 범위로 돌아오는 경우

시동을 유지하고 이전 휴대전화가 잠깐 멀어졌다 돌아왔을 때는 무선 전송과 화면 표시를 구분한다. 블루투스 프로필만 붙은 시점에는 프로젝션 성공을 기록하지 않는다. Wi-Fi로 영상이 계속 나오면 블루투스 링크만 다시 붙었다는 이유로 기존 세션을 재시작하지 않는다. 실제 영상 세션이 종료된 경우에는 순정 연결 절차를 거쳐 새 세션에서 표시를 복원한다.

| 지점 | 추가 동작과 중단 조건 |
|---|---|
| AA 종료 | 순정 ConnectionHandler가 화면을 벗어나기 전에 확인한 전경 여부를 사용한다. 이전 AA가 전경이고 무선 상대가 확인됐을 때만 서비스 메모리에 복귀 비교값을 둔다. 기기 식별값은 로그나 네이티브 호출 인수로 전달하지 않는다. |
| AA 재연결 | 순정 GPM의 영상 준비와 상태 6을 기다린다. 같은 서비스·같은 기기·같은 시동 주기이고 이탈 후 16분 이내인 경우에만 추가 확인을 허용한다. 일반 진입은 350ms에 시도한다. 활성화 또는 확인 신호가 늦거나 시작 호출이 실패한 경우에만 500ms 뒤 한 번 재검사한다. 정상 화면, 사용자의 순정 화면 복귀, 유선 연결, 종료·교체된 세션과 안전 조건에 의해 취소된다. 16분은 추가 시도에만 적용하는 시험값이다. |
| CarPlay 연결 | 무선 세션이 정상적으로 사용 중이었다가 의도치 않게 끝나면 해당 기기의 다음 연결을 구분한다. 지연된 HFP 검사에서 이미 SPP가 열려 있거나, 무선 종료 뒤 이전 iAP2 블루투스 연결의 종료가 늦게 도착하면 기존 연결 절차가 놓친 시작 요청을 보완한다. 후자는 3초 후 한 번 확인한다. 이미 시작한 기기, 사용자 전환, 수동 해제, 삭제, 새 연결 요청, AA·USB 사용 중, 시동 주기 변경은 제외한다. |
| CarPlay 화면 | 같은 프로필과 기기의 무선 재연결에서 끊기기 직전에 CarPlay가 전면에 있었다면 대기 중 표시된 순정 홈·지도·기타 앱에서 복귀한다. 새 세션이 활성화된 뒤 사용자가 화면을 바꾸면 지연 요청을 중단한다. 첫 프레임 확인, 카메라·통화와 전원 보호, 다른 전화의 우선권을 유지한다. |
| 오디오 | 화면 복원으로 음악 재생을 강제하지 않는다. CarPlay 재생 여부와 차량 음원 선택, 기존 자동 재생 정책은 별도로 판단한다. |

단풍은 휴대전화가 없는 동안 블루투스 검색을 반복하지 않는다. 실제 전화의 무선 연결 허용과 순정 준비 콜백이 필요하다. 정차 상태에서 1분·5분·15분 이탈 후 각각 동일 기기 복귀, 수동 해제 후 복귀, 다른 기기 사용 중 복귀를 확인한다. 연결 승인, 영상 진입, 실제 소리 출력을 별도로 기록한다.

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

`DanpungProjectionOwner.skipWirelessUsbReset()`은 다음 순서로 유선 안전을 최우선 보존하며 무선 리셋만 정확히 건너뛴다. [USB 리셋 판정](../../src/kr-projection-owner/DanpungProjectionOwner.java)

1. **`Bridge.sUsb == true`(유선 CarPlay)이면 즉시 `false`** (유선 USB 복구는 100% 순정 유지).
2. `Bridge.sSession || Bridge.sCpClient || Bridge.sCpWireless || ownerWireless` (`!closing && !nativeWired && (active != null || explicitConnect != null || nativeStarted)`) 중 하나가 참이면 `true`를 반환해 `DipoService.resetUSB()`를 `return-void`로 생략한다.
3. 예외나 판정 불가 시 `false`로 fail-open하여 순정 처리를 따른다.

*(참고: 구형 진단 오버라이드 `persist.danpung.cp.skip_usb_reset`의 런타임 읽기는 `0.9.7-r2`에서 제거되었으며, 실제 제거 시 `preun.sh`의 `/data/property/persist.danpung.cp.skip_usb_reset` 잔여 파일 정리만 유지한다.)*

### 4.2 새 SPP 부착 직후 5초 보호

| 보호 메커니즘 | 5초 상수 | 목적과 동작 지점 | 동작하지 않는 경우 |
|---|---|---|---|
| **이전 무선 BT 유지 훅** | 은퇴 | `cp_keepbt`는 내부 정책으로 꺼져 있습니다. | `g(true)` 처리를 건너뛰는 예전 조건은 적용하지 않습니다. |
| **새 SPP 부착 보호 (`keepSessionOnComp4Disconnect`)** | `BT_ATTACH_PENDING_NS = 5,000 ms` | `onSppUpAttached()` 직후 아직 CP 세션이 올라오지 않은 초기 **5초 미만** 구간에 도착한 이전 세션의 지연 `comp=4` `disconnected(4)`로부터 `Bridge.sSession`을 보호한다. | `sUsb`/`sCpClient`/`sCpWireless` 활성, `sAddr == null`, `sendDetach()`/`onIap2Connected(1/4/5)`/`created()` 후 |

### 4.3 무선 CarPlay 테마 건강 가드 (`CpLayoutDiag.evaluateHealthGuard`, `10초 × 2회`)

통합 설정 `cp_climate=on`(기본값 `on`, CarPlay 공조·테마 동시 구동; 구 단독 `cp_theme`는 은퇴)이 켜진 차량에서 특정 iOS 버전이나 테마 자산 불일치로 무선 CarPlay가 반복적으로 즉시 끊기는 무한 루프를 방지하기 위해, `CpLayoutDiag.evaluateHealthGuard()`는 **세션 종료 시점(`ev=3`)마다** 부팅 단위 건강 상태를 평가한다(`SETUP`에서 `uiSync` 비트 `0x8`이 실제 활성화된 테마 세션에 한해 `sy != 1` 단명 스트라이크를 계수). [테마 건강 가드 구현](../../src/kr-cptheme/java/kr/danpung/cpc/CpLayoutDiag.java)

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

[호스트 빌드 도구](../../tools/build.py)는 `connection_replay.py`와 `tools/check.py`에서 Cargo로 이 호스트용 `d-wireless`를 빌드한다. Java·Rust 대조는 Android 서비스와 무선 통지를 모의한다. 네 Wi-Fi 경로와 CP 두 대·AA 두 대의 출발·선택 조합 64건에는 동일 기기 재선택 16건, 같은 플랫폼에서 기기 교체 16건, 플랫폼 간 전환 32건이 포함된다. 같은 기기의 빠른 재선택과 AP 교체는 별도 경합 시험으로 판정한다.

| 검증 묶음 | 결과 | 확인 범위 및 한계 |
|---|---|---|
| **수정 전 기준 차량 실차 표본 (`0.9.3`)** | `AA → CP` 2/2 성공, `CP → AA` 8/8 실패 (`0x11`) | 방향별 실패 위치를 특정한 수정 전 표본. 수정 후 성공률 통계가 아니다. |
| **CP 종료·`0x11`·자동재생·부착 호스트 JVM 시험** | `tests/core/test_dipo_owner.py` **31개 회귀 스위트** (종료 사다리 52/52 · 보완 62/62 [`0x11` 전용 10건 포함] · 부착/재선택 142/142 · `keepbt` 통합 588건+ 통과) | Android API 18 스텁과 모형 서비스로 분기·세대·타이머·불변식을 검증. 실제 `libCarPlay.so` 및 차량 RF 환경은 별도 실차 확인 필요. |
| **테마 건강 가드 14단계 합성 시퀀스** | 14/14 일치 | 유선/테마 꺼짐/11초/소유자 종료/전환/원인 미상 배제, 10초 경계, 60초·`sy=1` 초기화, 2회 발동 및 이미 보류 상태 확인. |
| **동일 프로토콜 2대 기기 회귀 (`sametype33`)** | 31/33 일치 (설계 경계 2건: `AA-3`, `CP-12`) | 실제 DEX 대조 기반 회귀 확인. |
| **저장소 공개 재현 스크립트** | `connection_replay.py` (기본 + `--android-jar`) & `connection_stop_check.py` | 누구나 `SwitchCore`/`HolderTable`/`250 ms × 3` 장벽 및 `0x11` smali 구조를 즉시 재검증 가능. [전환 재생기](examples/connection_replay.py) · [정지 검사기](examples/connection_stop_check.py) |

공식 V039 프로필 4종(`neev`/`ax1`/`nx4`/`ceev`) 중 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`, `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기)에서만 수행했으며, `AX1`·`NX4`·`CEEV` 및 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계로 실차 테스트가 필요하다. 새 차종에 이식할 때는 ① `AA → CP` 1회, ② `CP → AA` 1회(준비 → 종료 요청 → 실제 `status=4` → 다음 세션 `status=3` 각 단계 분리 기록), ③ `AA A → AA B` 및 `CP A → CP B`, ④ 도중 `A → B → C` 재선택 순으로 실차 확인해야 한다. [검증 방법](verification.md) · [포팅 절차](../PORTING_KO.md)
