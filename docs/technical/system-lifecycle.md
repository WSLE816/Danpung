# 시스템 생명주기 — 주 안내 소유권·잔류 차단·AR 근접 거리 막대

계기판 ECU는 마지막으로 수신한 프레임과 회전 값을 그대로 유지한다. 따라서 개별 패킷의 Protobuf/TLV 디코딩이 완벽하더라도 **① 언제 이전 회전을 폐기하고 새 거리를 수락하는지**, **② 어떤 프로세스가 공유 계기판 화면을 지울 권한이 있는지**, **③ 근접 안내(AR) 세로 거리 막대가 어느 척도로 줄어들고 순정 단속 경고와 어떻게 양보하는지**가 어긋나면 화면에는 엉뚱한 거리와 겹친 기호가 남는다.

`0.9.7-r3`의 네이티브 차선 인코더는 `libDLanes.so`이고 최종 출력 권한은 `DanpungMainOwner`와 순정 계기판 서비스의 게이트가 관리한다(CarPlay 경로에서는 세부 차선 거리 숫자 라벨 오표시를 막기 위해 `laneMeters(CP) = -1` 및 `DanpungResend` `K_BOX` 재전송을 상시 차단하며 `cpDistanceInvalidate` 은퇴 후 `exactMeters`만 사용한다). `loading`은 라이브러리 적재 중의 실패를, `starts`와 `sess_guard`는 등록 후 세션 시작 구간의 반복 실패를 다룬다. 관리 앱의 `d-set`·`d-reset`으로 사용 상태와 퓨즈를 관리한다. 이번 판의 정차·주행 및 물리 HUD 확인은 네 차종 모두 대기 중이다. [차선 인코더](../../src/d-native/crates/d-lanes/src/lanes.rs) · [관리 명령](manager-operations.md)
이 문서는 단풍 `0.9.5-r5`의 세 가지 핵심 상태 머신—**AA 스텝 세대 및 잔류 차단**, **프로세스 간 `DanpungMainOwner` + 순정 내비 게이트**, 그리고 **계기판 투시 AR 세로 거리 막대(`DanpungStandard` + `DanpungTrapBar`)**—의 불변식과 실제 차량 로그 포렌식 근거를 정리한다. 공식 V039 프로필 4종(`neev`·`ax1`·`nx4`·`ceev`) 중 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`, `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기)에서만 수행했으며, 나머지 3개 차종 및 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계다.

---

## 1. 연속 동일 회전(`right → right`)과 `primary=-1` 잔류 거리 포렌식

### 1.1 `.04` 차량 시험의 `11 m` / `951 m` 잔류 사건 분석

`.04`에서는 AA가 거리 패킷을 계속 보내는 동안에도 계기판이 이전 회전과 거리를 수 분간 유지했다. 화면이 멈춘 두 유형과 같은 경로에서 갱신된 대조 구간을 구분했다.

| 안내 구간 | 계기판 표시 | AA 센터 화면 | 수신 기록과 대조 |
|---|---|---|---|
| 좌회전 후 터널 | 좌회전 `11 m` 고정 | 터널 안내와 다음 좌회전 `1.2 km`, 차선 `33 m` | `dist m=11 act=pass` 이후 `primary=-1` 147건이 이어진다. `primary=0`으로 돌아오면 `1,100 m`로 바뀐다. |
| 우회전 거리 전환 | 우회전 `951 m`가 2분 넘게 고정 | 터널 진입 `1.7 km → 1.2 km`, 다음 우회전 `1.4 km` | `dist m=951 act=pass` 이후 `primary=-1` 260건이 이어진다. `primary=0`으로 돌아오면 `1,400 m`로 바뀐다. |
| 정상 갱신 | 우회전 `555 m` | 우회전 `555 m` | `primary=0`에서 직전에 보낸 거리와 일치한다. |

**근본 원인 두 가지:**
1. **비주력 구간(`primary=-1`)의 무정리 차단**: `.04`의 브리지는 차선이 0인 빈 프레임에도 `render()` 성공 뒤 스코프 억제를 활성화했고, `primaryIndex() != 0`이면 주 회전·거리 콜백을 차단(`return false`)하면서도 **이미 계기판에 남아 있던 직전 주 표시(`11 m` / `951 m`)를 지우지 않았다**. 이 경로는 별도 호스트 모델 시험(`23/23` 확인)으로 재현됐다.
2. **연속 동일 회전(`right → right`)의 거리 오염**: `0x8006`의 스텝 목록에는 와이어 스텝 ID가 없다. 첫 번째 우회전(`45 m`)과 두 번째 우회전이 같은 모양·같은 방향일 때 “앞 스텝의 외형 튜플이 같으면 기존 거리를 유지한다”는 규칙을 쓰면, 첫 우회전을 지나 스텝 목록이 `[우회전, 우회전] → [우회전]`으로 줄어든 직후에도 두 번째 우회전에 앞 교차로의 `45 m`가 그대로 남아 버린다.

### 1.2 세대 추적과 `allowMain()` / `blockMain()` 상태 머신 (`.04-r1` → `0.9.3`)

단풍은 **전체 `STATE` 의미 키(`semanticKey`) 일치 여부**로 스텝 세대를 관리하고, GPM 콜백 진입점(`in()`, `distance()`)뿐 아니라 예약된 OEM 핸들러 갱신(`gpm-main-valid.smali.inc` → `allowMain()`)까지 동일한 상태 머신으로 통제한다. [스텝 세대 관리](../../src/kr-lanes/DanpungNav.java) · [슬롯 유효성 및 정리](../../src/kr-lanes/DanpungNavBridge.java) · [GPM 갱신 게이트 훅](../../src/kr-lanes/hooks/gpm-main-valid.smali.inc)

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> PENDING_MAIN : 0x8006 STATE (mainIndex==0) · stepGeneration++ · mainBlocked=true
    IDLE --> BLOCKED : 0x8006 STATE (mainIndex<0) · blockMain() -> clearMain()

    PENDING_MAIN --> AWAIT_DIST : nativeMatches() 통과 -> turnPassed() · awaitAt=now (200ms)
    PENDING_MAIN --> BLOCKED : END 도달 전 미확인 · blockMain() -> clearMain()

    AWAIT_DIST --> ACTIVE_OWNED : 0x8007 거리 통과 (distance()==true) -> updateTBTInfo -> mainSent()
    AWAIT_DIST --> ACTIVE_OWNED : 200ms 경과 (allowMain 허용)

    ACTIVE_OWNED --> HOLDING : 15s 침묵 & mayKeep()==true -> DanpungNav.hold() (최대 600s, 정차 시간 제외)
    HOLDING --> ACTIVE_OWNED : 새 STATE 또는 POSITION 수신 (holding=false)
    HOLDING --> BLOCKED : 주행 감지 (>=10km/h, 2비트 연속, >5s 침묵) -> takeDown()
    HOLDING --> BLOCKED : 정차 시간을 뺀 600s (HOLD_MS) 만료 -> invalidate()

    ACTIVE_OWNED --> IDLE : navStatus(2) · stopped() · clear()
    BLOCKED --> PENDING_MAIN : 새 유효 0x8006 STATE (mainIndex==0)
```

| 상태 전이 조건 | 단풍의 동작 | 차단되는 장애 |
|---|---|---|
| `STATE`의 `semanticKey` 변경 (`[R, R] → [R]` 포함) | `stepGeneration++`, `position = null`, `currentDistance = -1`, `pendingMain = (mainIndex == 0)`, `mainBlocked = true` | 연속 동일 회전에서 앞 교차로의 `45 m`가 다음 교차로에 이어지는 오염을 차단(`NavigationMessageTest`: `45 m` 폐기 후 새 `80 m` 대기). |
| `mainIndex(snapshot)` 판정 | `primaryIndex()` 우선. 없을 때만 단일 스텝의 `type 1(DEPART)` / `type 2(NAME_CHANGE)`에 한해 스텝 `0` 허용. 그 외 `-1` 시 즉시 `blockMain()` | `.04`의 `primary=-1` 구간에서 `11 m` / `951 m` 구 표시가 수 분간 방치되는 현상 제거. |
| `turnPassed()` 직후 `AWAIT_MS (200 ms)` | 회전 콜백 통과 후 200 ms 동안 `allowMain()`이 거리 없는 조기 화면 갱신을 보류하고, `distance()` 통과 시 즉시 `awaitAt = 0` 해제 | 회전 화살표만 먼저 바뀌고 옛 거리가 한 프레임 깜박이는 현상 방지. |
| `END` 시점 미확인(`pendingMain && !semanticReady`) | `blockMain()` 호출해 예약된 OEM 갱신 차단 및 자신의 주 표시만 정리 | `0x8006` 직후 네이티브 회전 콜백이 일치하지 않았을 때 옛 슬롯 노출 차단. |
| 출력 직전의 확인 `mayDraw()` | GPM은 안내 종료(`navStatus(2)`)나 재탐색(`navStatus(3)`) 뒤에 새 회전을 받아야 주 안내, HUD 화살표 목록·거리와 대기열의 도로명을 보낸다. `STATE`가 없는 구형 휴대전화는 거리만 와도 새 안내로 본다. 수신기가 바뀌면 이전 수신기의 늦은 상태·거리·회전 입력은 새 수신기의 그리기 권한을 바꾸지 못한다. 새 AA 입력 뒤에 CarPlay가 주 안내를 새로 맡으면 AA 대기열은 양보한다. 다만 AA 입력 당시 이미 표시 중이던 같은 CarPlay 안내의 연속 갱신은 AA의 첫 출력을 막지 않는다. | 대기열의 `updateTPCrossroadName`과 `updateTPFlexibleDestinationName(String)`은 모두 `mRoad`를 사용한다. 별도로 `onNextTurn`의 이벤트 `0x20`은 `mDestName`과 `sendDestName()`을 통해 첫 회전 전에도 목적지를 직접 보낸다. [GPM DEX 확인](../../tests/porting/test_gpm_name_guard.py) · [입력 순서 시험](../../tests/lanes/HostDestinationHudTest.java) |
| 침묵 유지 vs 주행 회수(`beat()`) | 마지막 안내에서 `HOLD_MS(600 s)`까지 유지한다. 차가 서 있던 시간(`DanpungStandard.stood`)은 여기서 뺀다. 5초 하트비트가 두 번 연속 유효한 0 km/h를 읽은 사이만 정차로 센다. 화면의 회전이 휴대전화의 현재 단계일 때만 뺀다. 재탐색이나 종료로 버린 회전, 새 회전의 거리가 오지 않아 남아 있는 이전 회전은 서 있어도 10분에 지운다. 차속을 모르는 동안은 정차로 세지 않고, 그 전까지 뺀 시간은 그대로 둔다. 뺀 시간은 시동이 꺼지거나 새 안내가 올 때만 지운다. 그래서 정차로 확인하지 못한 시간은 모두 합쳐 10분을 넘지 않는다. 휴대전화가 안내를 끝내거나 연결이 끊기면 바로 지운다. 침묵 `QUIET_MS(5 s)` 초과 + 차량 속도 `MOVE_KMH(10 km/h)` 이상이 `MOVE_BEATS(2)`회 연속 관측되고 조립 중이 아니면 `takeDown()`으로 회수 | 긴 빨간불이나 10분 넘는 정차에서 안내가 꺼지는 불편을 막으면서도, 폰 앱 종료 후 주행 중에 멈춘 안내가 영구히 남는 현상 차단. |
| **`0.9.3` `navStatus(2)` (`INACTIVE`)** | 상세 기록 스위치 꺼짐 여부와 무관하게 `DanpungLane.class` 락 아래에서 `DanpungTurn.reset("navstatus-2")`, `DanpungResend.session(AA)`, `DanpungNav.endAll()`, 모든 `Output`의 보류·대기·유지 상태 초기화 및 `AA.richHeld=false` 실행(**`Output.mainOwned`는 보존**) | 경로 종료 직후 재시작이나 다음 안내 때 이전 회전·거리·AR 유지·F2 재전송이 되살아나는 잔류 차단; `mainOwned`를 남겨 두어 뒤따르는 `clearMain()`/`stopped()`가 소유권 게이트를 통해 정상 지우기를 완료할 수 있게 보장. |

---

## 2. 프로세스 간 소유권(`DanpungMainOwner`)과 순정 내비 게이트

안드로이드 오토(`HKMC_GPM`), 카플레이(`HKMC_DiPO`), 순정 내비게이션(`HKMC_Navi_ExSL`)은 모두 서로 다른 리눅스 프로세스에서 실행되면서 **하나의 공유 `NavigationCluster` 바인더**에 주 안내(`updateTBTInfo`), 차선(`updateLaneInfo`), 거리 라벨(`updateRemainDis`), 분기 그림(`updateCluDataNew_14`)을 쓴다. 기기 전환 직후 이전 프로젝션의 늦은 종료 콜백이나 백그라운드 순정 내비의 유휴 프레임이 도착하면 방금 열린 새 안내가 통째로 지워질 수 있다.

### 2.1 `sys.danpung.main` 커밋 영수증 계약 (`DanpungMainOwner.java`)

`DanpungMainOwner`는 “누가 마지막으로 연결되었는가”가 아니라 **“어느 프로세스가 실제로 `updateTBTInfo`를 성공적으로 마쳤는가”**만 기록한다. [주 안내 소유권 구현](../../src/kr-lanes/DanpungMainOwner.java) · [AA 쓰기 직후 훅](../../src/kr-lanes/hooks/gpm-main-sent.smali.inc) · [CP 쓰기 직후 훅](../../src/kr-lanes/hooks/dipo-r1-main-sent.smali.inc)

- **토큰 포맷 (6개 10진 필드, 최대 90바이트 — Android 91바이트 시스템 속성 상한 준수)**:
  ```text
  1;<role>;<pid>;<serial>;<elapsedRealtime_ms>;<active>
  ```
  - `role`: `1` = AA(`HKMC_GPM`), `2` = CP(`HKMC_DiPO`)
  - `pid`: `Process.myPid()` (동일 앱 재시작 프로세스 구별)
  - `serial`: 프로세스 내 단조 증가 일련번호 (`1..Long.MAX_VALUE`). CP는 같은 주 안내를 연속해서 쓸 때 하위 32비트를 증가시킨다. 안내가 끝나거나 세션·수신기·소유자가 바뀌면 다음 쓰기부터 상위 구간을 바꾼다. AA가 입력을 받고 첫 출력을 기다리는 동안에만 CP의 PID와 일련번호 상위 구간이 같은 연속 갱신을 허용한다. 지우기와 갱신의 권한 검사는 계속 전체 토큰을 비교한다.
  - `elapsedRealtime_ms`: 단조 시계 타임스탬프(`<= now` 검증)
  - `active`: `1` = `sent()` (주 안내 쓰기 성공), `0` = `cleared()` (승인된 지우기 완료)
- **호출 시점 불변식**: 오직 순정 `updateTBTInfo`가 예외 없이 반환한 **직후**에만 `sent()`를 호출한다. 포맷 계산, 차선 수신, 5초 하트비트, 연결 통지만으로는 소유권이 생기지 않는다.
- **단방향 은퇴(`RETIRED[role]`)와 `UNPUBLISHED` 방어**:
  - `canClear(role)`이 `sys.danpung.main`에서 자신의 마지막 `OWN[role]`과 다른 유효 토큰(동일 밀리초의 타 프로세스 쓰기나 승인된 지우기 포함)을 한 번이라도 확인하면 **`RETIRED[role] = true`를 영구 래치**하고 `false`를 반환한다. 이후 속성 읽기가 일시 실패하더라도 은퇴한 옛 소유자는 새 주 안내를 지울 수 없다.
  - 반대로 `SystemProperties.set()`이 권한/초기화 지연으로 거부된 경우(`UNPUBLISHED[role] == true`), 직전 값 `BEFORE[role]`이 그대로 남아 있는 상태만은 타 프로세스의 신규 개입으로 오인하지 않도록 구분한다.
  - `canClear()`는 **추가 거부(veto) 조건**일 뿐이다. 실제 지우기를 실행하려면 호출 측이 자기 자신의 성공 기록(`Output.mainOwned` / `DanpungCpTurn.State.main`)을 별도로 확인해야 하며, `clearMain()`은 주 안내 전용 초기값만 써서 차선 띠·경로 목록·연결 상태를 건드리지 않는다.

### 2.2 AA 늦은 종료 및 순정 내비 유휴 프레임 차단 시퀀스

```mermaid
sequenceDiagram
    participant GPM as HKMC_GPM (AA)
    participant PROP as sys.danpung.main / sys.danpung.{aa,cp}
    participant DIPO as HKMC_DiPO (CarPlay)
    participant NAVI as HKMC_Navi_ExSL (순정 내비)
    participant CLU as NavigationCluster (계기판)

    GPM->>CLU: updateTBTInfo(AA 회전)
    GPM->>PROP: DanpungMainOwner.sent(AA) -> "1;1;pidA;12;10000;1"
    Note over GPM,DIPO: 사용자가 CarPlay로 전환
    DIPO->>CLU: updateTBTInfo(CP 회전)
    DIPO->>PROP: DanpungMainOwner.sent(CP) -> "1;2;pidC;1;10500;1"
    DIPO->>CLU: updateLaneInfo(CP 0xF1 차선)
    DIPO->>PROP: sys.danpung.cp (n>0, lt=10510)

    GPM->>PROP: 늦은 AA clearHudExtras / stopped() -> canClear(AA) 조회
    PROP-->>GPM: "1;2;pidC;1;10500;1" != OWN[AA] -> RETIRED[AA]=true, false 반환
    Note over GPM: AA의 clearMain() · updateLaneInfo(빈 프레임) 모두 거부 (CP 화면 보존)

    NAVI->>NAVI: e.a.sendClusterData / NativeCall.sendClusterParser (0x17ef)
    NAVI->>NAVI: projectionRoute()==true & src()==SRC_PHONE
    Note over NAVI,CLU: naviDataGate · naviParserGate가 순정 0x17ef 차단, DanpungStockJunction.keep()이 0x17e4 차단
```

### 2.3 차선 소유권(`sys.danpung.{aa,cp}`), `HKMC_Navi_ExSL` 게이트, `DanpungResend`

- **교차 프로세스 차선 상태 게시(`DanpungGuide`)**: GPM과 DiPO는 각각 `sys.danpung.aa`와 `sys.danpung.cp`에 12필드 문자열 `"1;<up>;<live>;<n>;<lt>;<bt>;<bd>;<ls>;<lc>;<ld>;<sp>;<seq>"`를 게시한다(`THROTTLE_MS=250 ms`, `HEART_MS=5 s`, `STALE_MS=15 s`, `LOST_MS=60 s`). `phoneSuperseded()`/`clearSuperseded()`는 5초 하트비트 시각 `up`이 아니라 **실제 비어 있지 않은 차선 프레임 송신 시각 `lt`**를 기준(`ownedLt`, `claimAt`, `peerLtAtClaim`)으로 삼아, 하트비트만으로는 다른 프로세스의 차선 소유권을 빼앗지 못하게 막는다. [안내 게시·대조](../../src/kr-lanes/DanpungGuide.java)
- **`HKMC_Navi_ExSL` 이중 게이트**: 순정 내비게이션은 `e.a.sendClusterData/0x17ef`(`naviDataGate`)와 `NativeCall.sendClusterParser/0x17ef`(`naviParserGate`) 두 경로로 차선 프레임을 보낸다. 단풍의 런타임 출처 정책은 `SRC_PHONE`으로 고정되어 있어 프로젝션 경로 활성(`com.mnsoft.navi.b.i.projectionRoute() == true`) 중 순정 내비의 `0x17ef` 차선 프레임은 차단되며, 이전에 떠 있던 순정 띠가 있고 폰 차선이 아직 없을 때만 1회 빈 프레임을 내보내 정리한다. [내비 게이트 구현](../../src/kr-lanes/DanpungLane.java) · [내비 훅 1](../../src/kr-lanes/hooks/navi-sendClusterData.smali.inc) · [내비 훅 2](../../src/kr-lanes/hooks/navi-sendClusterParser.smali.inc)
- **정체 구간 2초 재전송과 유령 방지(`DanpungResend`)**: 계기판이 정체 구간에서 일정 시간 갱신이 없는 턴리스트(`0xF2`), 차선(`0xF1`), 거리 라벨(`updateRemainDis`)을 스스로 숨기지 않도록 `DanpungResend`가 `TICK_MS=1 s` 주기로 검사해 `RESEND_MS=2 s`마다 재전송한다. 단, `veto()`가 `WHY_END(2)`, `WHY_SILENT(3, 60 s)`, `WHY_PEER(4)`, `WHY_OWNER(5)`, `WHY_CLUSTER(6)`, `WHY_OFF(8)`, `WHY_SESSION(9)` 등 9종 중단 사유를 매 틱 검사해 소유권을 잃은 프로세스가 과거 화면을 다시 띄우는 유령 재전송을 원천 차단한다. [재전송 관리자](../../src/kr-lanes/DanpungResend.java) 1.0.4부터 AA가 **같은 회전의 상태 메시지를 처리하는 도중**(회전 콜백이 오기 전)에 1초 주기 확인이 끼면 그 회에는 보내지 않고 턴리스트를 보관한다. 1.0.3-r4까지는 이 순간에 `why=6`으로 목록을 버려 정체 중 HUD 화살표가 다음 갱신까지 사라질 수 있었다. 새 회전, 안내 종료, 재탐색, 바뀐 계기판 서비스 객체, 회전 콜백 없이 끝난 상태 메시지에는 지금처럼 바로 버린다. GPM은 화살표와 도로 이름이 그대로면 턴리스트를 다시 보내지 않는다. 그래서 보관한 목록을 버린 뒤 화살표가 그대로면 재전송도 멈춘다. 1.0.4-r3부터는 보관한 목록이 없으면 다음 주 안내를 보낸 직후에 GPM의 `mHudType`을 `-1`로 되돌려 목록을 한 번 다시 받고 재전송을 잇는다. 휴대전화가 안내 문구만 바꿔 단계 번호가 올라간 때, 주 안내의 응답을 확인하지 못한 때, 계기판 서비스 객체나 필터가 바뀐 때, 휴대전화가 오래 조용했던 때가 해당한다. 1.0.4-r2는 [같은 회전을 유지](guidance-filters.md)한 경우에만 되돌렸다. 새로 받은 목록은 바로 보관하므로 메시지마다 되풀이하지 않으며, 그 사이에 빈 목록을 보내지 않는다. 다른 휴대전화가 표시를 맡으면 되돌리지 않는다. 안내가 끝났거나 재탐색으로 버린 회전도 마찬가지다. GPM이 그 회전을 한 번 더 그려도 새 회전이 올 때까지 턴리스트를 보내지 않는다. 확인 수준은 ①(PC 시험)이다. [HUD 목록 시험](../../tests/lanes/HostDestinationHudTest.java)

---

## 3. 계기판 근접 안내(AR) 세로 거리 막대 (`DanpungStandard` + `DanpungTrapBar`)

### 3.1 계기판·앞유리 HUD의 근접 AR 안내와 순정 `updateTBTInfo` 계약

국내형 아이오닉 5(NEEV)에서는 **계기판 중앙의 근접 AR 안내와 앞유리 HUD의 길안내가 함께 동작한다.** 아래 표는 순정 V039의 `NavigationCluster.updateTBTInfo(IIFFIIIII)V`가 보낸 값을 `ClusterService$NaviCluster.updateTBTInfo`가 어떻게 인코딩하는지 보여 준다. 전송 로그에서는 안내 종류와 막대 값을 확인할 수 있다. 곡명 팝업이 뜨는 동안 안내가 유지되는지, 가려졌다 돌아오는지는 같은 시점에 계기판과 앞유리 HUD를 함께 관찰해 확인한다. `0.9.5-r5` 당시의 곡명 팝업 제어는 [`DanpungMediaPopup`](../../src/kr-lanes/DanpungMediaPopup.java)이 담당하며, 물리 이전·다음 곡 5초 결합과 이전 곡 키로 현재 곡을 실제 되감은 경우의 1회 팝업·폰 직접 전환은 기본 상태에서도 항상 표시하고, 곡 끝 자동 전환 시 팝업 여부는 `[공통 설정] → 미디어 · 오디오`의 `media_auto_popup` 설정으로 선택한다([설정 사전](settings-reference.md)).

| 매개변수 순서 | 이름 | 순정 계약 및 전송 인코딩 |
|---:|---|---|
| 1..3 | `displayType`, `sideStreet`, `direction` | 근접 AR 유형(`13, 17, 18, 25, 31, 32, 33`) 및 각도(`0..359°`), `sideStreet=0` (원거리 일반 아이콘은 `0xFFFF`) |
| 4..5 | `distance`, `distanceErr` | 표시 거리 실수값 및 오류 플래그. 표시 반올림(`dist_round`)은 별도 적용하며 AR 임계값 계산에 쓰지 않음 |
| 6 | `combiSideStreet` | 조합 보조 도로 비트 |
| 7 | `scale` | **거리 단위**(`0`=m, `1`=km, `2`=mi, `3`=ft, `4`=yd). 바이트 6 상위 4비트에 인코딩되며 **AR 확대·축소 배율이 아니다**. |
| 8 | `barGraphLevel` | **`0..100` 백분율**. 범위 이탈 시 클라이언트가 오류 `-2` 설정. 서버는 정상(`err=0`)일 때 **`round(barGraphLevel / 10f)`**를 전송 바이트 7 상위 4비트에 넣어 **0..10의 11단계**로 전달한다. |
| 9 | `barGraphLevelErr` | `0`=정상, `-1`=전송 `0xF`(무효), `-2`=전송 `0xE`(숨김). 오류가 `0`이 아니면 `barGraphLevel` 값이 무시된다. |

### 3.2 왜 `.04`에서 회색 막대가 줄지 않았는가: `.04` → `.04-r1` → 단풍 이중 막대 진화

1. **`.04` 이전의 고착 문제**: 기존 식은 고정 `457 m` 구간에서 `max(1, min(9, floor(m * 10 / 457))) * 10`을 계산했다. 약 `91 m` 미만의 모든 거리가 전부 `API 10`(전송 1)에 묶였고 `457 m`에서도 `90`(전송 9)에 그쳐 근거리에서 막대가 줄지 않는 것처럼 보였다.
2. **`.04-r1` 1차 교정 (`457 m` 백분율)**: 기존 `457 m` 창에서 정수 반올림 `round(m * 100 / 457)`을 적용해 `0..100`(전송 `0..10` 11단계, 시작 경계 `21, 67, 112, ..., 432 m`)으로 단조 감소를 확보했다.
3. **현행 단풍(`0.9.5-r5`) 순정 정합 이중 막대 체계 (`DanpungStandard` + `DanpungTrapBar`)**:
   정차 계기판 패턴 시험(`Cases.java` 케이스 `a`, `h`, `l`)과 순정 내비 주행 기록 대조를 통해, 국내 Gen5W 계기판의 근접 화면은 **주 TBT 레코드의 `barGraphLevel`(`10..90`)**과 **22-int 단속·경고 레코드(`NaviTbtTrapInfo`) 인덱스 11의 세로 막대(`100..0`)** 두 채널이 맞물려 동작함이 확인됐다. 단풍은 순정 내비와 동일한 기본 AR 창 **`W = 350 m`**(`50..1000 m`, `10 m` 단위 설정 가능)를 기준으로 두 수식을 분리 산출한다. [거리 막대 계산식](../../src/kr-lanes/DanpungStandard.java)

- **주 회전 막대 `bar(m, W)`** (`updateTBTInfo` 8번째 인수):
  $$\text{bar}(m, W) = 10 \times \operatorname{clamp}\!\left(\left\lfloor \frac{m \times 10}{W} \right\rfloor,\ 1,\ 9\right) \quad (0 \le m \le W,\ \text{창 밖 } 0)$$
- **세로 보조 막대 `trapBar(m, W)`** (`DanpungTrapBar` → `NaviTbtTrapInfo[11]`):
  $$\text{trapBar}(m, W) = \begin{cases} 0 & (m \le 0) \\ 10 \times \left(\min\!\left(9,\ \left\lfloor \frac{m \times 10}{W} \right\rfloor\right) + 1\right) & (0 < m \le W) \end{cases}$$

| 실제 잔여거리 (`W = 350 m` 기준) | AR 창 판정 | 주 TBT `bar()` (`updateTBTInfo`) | 세로 막대 `trapBar()` (`NaviTbtTrapInfo[11]`) | 해석 |
|---:|---|---:|---:|---|
| `351 m` | 밖 | `0` | `0` | 일반 원거리 아이콘, 세로 막대 임대 종료 |
| `350 m` | 안 (진입) | `90` | **`100`** | 진입 시 세로 막대 10칸(100%) 점등 |
| `315 m` | 안 | `90` | `100` | `floor(3150/350) = 9` |
| `280 m` | 안 | `80` | `90` | `floor(2800/350) = 8` |
| `175 m` | 안 (중간) | `50` | `60` | `35 m`마다 1단계씩 균일 감소 |
| `35 m` | 안 | `10` | `20` | `floor(350/350) = 1` |
| `1 m` | 안 | `10` | `10` | 최소 1칸 유지 |
| `0 m` | 안 (끝점) | `10` | **`0`** | 주 TBT는 10 유지, 세로 막대는 `0`으로 완전 소등 |

### 3.3 속도 연동 AR 창 보간과 회전별 진입 창 래치(`hold()`)

`persist.danpung.ar.speed=1`을 켜면 `DanpungStandard`의 데몬 스레드 `danpung-arspeed`가 `SAMPLE_MS = 2 s` 주기로 `ISystemService.getVehicleSpeed()`를 읽기 전용 조회한다(`0..510 km/h` 유효, `511(0x1FF)` 이상 무효, `STALE_MS = 5 s`, 안내 종료 후 `IDLE_MS = 30 s` 무사용 시 자동 종료).

- **정수 선형 보간 (`interpolate`)**: 기본 2점 **`(30 km/h, 300 m) .. (80 km/h, 1,000 m)`** 사이를 정수 연산으로 선형 보간한 뒤 `10 m` 단위로 반올림한다. 예를 들어 `30 km/h` 이하 `300 m`, `55 km/h`는 `650 m`, `80 km/h` 이상 `1,000 m`다. 속도 샘플이 5초 이상 오래되면(`MODE_STALE`) 직전 유효 속도의 창을 유지하고, 한 번도 읽지 못했으면 저속 창(`300 m`)을 쓴다.
- **회전별 진입 창 래치(`heldSpeedWindow`)와 히스테리시스 유지(`HOLD_RISE_M = 50 m`)**:
  고속도로에서 `80 km/h`로 달리다 `900 m` 전방에서 AR 화면에 진입했는데, 직후 정체로 `30 km/h`까지 감속하면 현재 속도 기준 창 `win`이 `1,000 m → 300 m`로 급축소된다. 이때 현재 `win`을 그대로 쓰면 AR 화면이 갑자기 원거리 화면으로 튕겨 나가거나 세로 막대가 50%에서 100%로 다시 치솟는 현상(bar jumpiness)이 생긴다.
  `DanpungStandard.hold()`는 같은 회전(`step`, `type`, `direction`, `icon`, `meters <= heldMin + 50 m`, 정차 시간을 뺀 `HOLD_MAX_MS = 600 s`) 안에서 AR에 한 번 진입하면 **진입 당시의 창 `heldSpeedWindow`를 그 회전이 끝날 때까지 래치**한다. 덕분에 감속·정차 중에도 AR 모드가 풀리지 않고, 세로 막대와 주 막대 모두 진입 시점의 단일 척도 위에서 부드럽게 줄어든다.

### 3.4 순정 단속 경고 즉시 양보와 3.5초 임대 만료 복원 (`DanpungTrapBar.java`)

순정 계기판 서비스는 주 안내, 단속 정보, 경고 거리를 서로 다른 명령으로 보낸다. 순정 지도가 나침반을 표시할 때도 경고 거리를 받는다. 아래는 NEEV V039·V040에서 확인한 전송 경로다.

| 정보 | 순정 API | MICOM 명령과 값 |
|---|---|---|
| 다음 회전 | `updateTBTInfo` | `0x04`의 7번 바이트 상위 4비트에 주 안내 막대 단계 |
| 단속·경고 레코드 | `updateTBTTrapInfoNew` | `0x01`의 8번 바이트에 `barGraphLevel`. 순정 정수 배열 19번 또는 패킷 `0x4b`의 8번 바이트에 해당 |
| 카메라 경고 거리 등 | `updateNaviWarnDist2` | `0x17e9`의 정수 10개를 순정 서비스가 `0x15`의 8바이트에 인코딩 |

단풍은 `0x17e9`의 원본 호출을 한 번 유지한다. 반환 뒤 `DanpungTrapBar.warningDistance`로 거리를 전달하고 필요할 때 진단 로그를 남긴다. 거리 0m나 거리 해제 값 65535를 받으면 그 거리는 끝난 것으로 본다. 경고 레코드가 남아 있어도 거리가 없으면 회전 막대를 비우지 않는다. 새 값이 오지 않았다는 이유만으로는 거리가 끝났다고 판단하지 않는다. 3.5초는 휴대전화의 회전 막대에만 적용한다. 카메라보다 먼저 들어온 거리는 최대 1.2초 동안 한 번만 연결한다. 연결한 거리는 그 카메라의 첫 거리로 본다. 그래서 두 정보가 어느 순서로 와도 눈금이 같다. 15초간 새 거리나 정차 증거가 없으면 계산한 막대를 숨긴다. 순정은 1km에서 300m까지 100m마다 거리를 보내므로, 시속 24km보다 느리게 움직이면 막대가 다음 거리까지 빌 수 있다. 같은 카메라가 계속 활성 상태이고 유효한 소유자와 시동이 유지된 경우, 더 작은 거리 표본으로만 갱신을 재개한다.

카메라 막대는 다음 규칙으로 계산한다. 종류 코드(`cameraSafetyAlert`)와 제한속도는 가리지 않는다.

- **대상:** `overSpeedAlarm`이 0 또는 1이고 단위가 km/h이며 종류 코드가 있고 순정 막대가 빈 레코드다. 속도 표지와 카메라가 없는 보호구역은 `overSpeedAlarm`이 3이라서 계산하지 않는다.
- **시작:** 카메라 레코드가 순정의 최신 레코드인 동안 1km 이하의 첫 거리가 오면 시작한다. 레코드가 온 뒤 얼마나 지났는지는 보지 않는다. 주행 기록에서 코드 2는 거리 없이 먼저 오고, 순정은 136초 뒤에 200m부터 셌다. 같은 레코드에서 순정이 1km보다 먼 거리를 세다가 1km에 들어오거나, 거리를 끝낸 뒤 다시 세거나, 30m 이하에서 앞 카메라를 지난 뒤 다음 거리를 보내도 시작한다. 구간 단속의 끝이 첫 번째 경우다. 순정은 1000m를 1.0km로 보낸다. 휴대전화의 주 안내가 없을 때 온 거리로는 막대를 만들지 않는다. 그 카메라의 막대가 아직 나온 적이 없으면 주 안내가 들어온 뒤의 첫 거리부터 시작한다. 이미 나왔던 막대는 다음 카메라 레코드를 기다린다.
- **눈금:** 첫 거리와 200m 중 큰 값이 막대 전체다. 접근 중에 종류 코드, 제한속도, 과속 상태가 바뀌어도 그대로 둔다.
- **잠깐 사라짐:** 30m보다 먼 곳에서 카메라 레코드나 거리가 사라지면 눈금을 1.5초 동안 보관한다. 이때 카메라 막대와 회전 막대를 모두 비운다. 카메라가 돌아왔을 때 주 안내를 쓴 프로세스와 시동 주기가 같고 거리가 전보다 멀지 않으면 이전 눈금을 이어 간다. 그 외에는 새 카메라의 첫 거리로 눈금을 다시 정한다. 거리와 카메라 레코드가 어느 순서로 돌아오든 같은 규칙을 적용한다. 주행 기록에서 카메라는 530~1,100ms 뒤에 돌아왔다.
- **끝:** 30m 이하에서 레코드나 거리가 끝나면 바로 끝낸다. 새 레코드 없이 중간에 거리가 늘면 막대를 비우고 다음 카메라 레코드를 기다린다. 접근 중에 휴대전화의 주 안내가 끝나면 막대도 1초 안에 끝낸다. 순정 지도는 길안내를 넘겨받을 때 이 막대를 다시 그리지 않는다. 그래서 단풍이 최신 순정 레코드를 한 번 되돌려 보낸다.

`DanpungTrapBar`는 GPM/DiPO(송신자)와 `HKMC_Navi_ExSL`(수신자) 사이에 **단기 임대(lease) 프로토콜**을 두어, 순정 내비게이션이 관리하는 22-int 단속·경고 레코드(`NaviTbtTrapInfo`)의 인덱스 11(`barGraphLevel`)을 안전하게 빌려 쓴다. [세로 막대 임대 엔진](../../src/kr-lanes/DanpungTrapBar.java)

```mermaid
sequenceDiagram
    participant P as GPM · DiPO (danpung-trapbar)
    participant N as HKMC_Navi_ExSL (DanpungTrapBar)
    participant S as 순정 내비 엔진 (단속·경고)
    participant C as NavigationCluster

    P->>N: Broadcast kr.danpung.action.TRAPBAR (bar=80, WRITE_SECURE_SETTINGS)
    N->>N: lease(): projecting()==true & !yields(latest) · leaseUntil=+3500ms
    N->>C: updateTBTTrapInfoNew(latest 복사본, [11]=80)

    loop 1.0초마다 갱신 (RENEW_MS)
        P->>P: renewal(): live==1 & MainOwner 유효 & runKey 동일
        P->>N: TRAPBAR (bar=70)
        N->>C: updateTBTTrapInfoNew(latest 복사본, [11]=70)
    end

    S->>N: 순정 단속 카메라 레코드 도착 (overSpeedAlarm=0, [11]=0)
    N->>C: 거리 수신 전에는 카메라 레코드에도 [11]=70 유지
    S->>C: 별도 경고 거리 updateNaviWarnDist2(300m 등)
    N->>N: yields(latest)==true, applied=false
    N->>C: 확인된 카메라에 한해 경고 레코드의 빈 막대를 계산해 전송
    N->>P: 권한을 확인한 수신기로 막대 단계 전달
    P->>P: 원거리 회전의 빈 막대에만 반영

    S->>N: 카메라 통과 후 유휴 레코드 도착 (zone==false, [11]=0)
    N->>N: stock(): 임대 활성 중 -> 제자리에 [11]=70 주입 (EV_STOCK)
    N->>C: updateTBTTrapInfoNew(유휴 레코드, [11]=70)

    Note over P,N: 회전 종료(bar=0) 또는 3.5초 무갱신 만료(LEASE_MS)
    N->>N: expire() · end(): applied==true 확인
    N->>C: updateTBTTrapInfoNew(최신 순정 latest 원문 복원, 없으면 neutral [2]=3 [11]=0)
```

| 보호 메커니즘 | 구현 파라미터 및 규칙 | 설계 근거 |
|---|---|---|
| 권한·대상 한정 브로드캐스트 | `ACTION="kr.danpung.action.TRAPBAR"`, `setPackage("com.mnsoft.navi")`, `PERMISSION="android.permission.WRITE_SECURE_SETTINGS"`, `FLAG_RECEIVER_REGISTERED_ONLY` | `android.uid.system`인 GPM·DiPO만 송신 가능하며 외부 일반 앱이 계기판 경고 레코드를 조작할 수 없다. |
| AR 회전 유형 한정 | `arType`: `13, 17, 18, 25, 31, 32, 33` 및 `0 < bar <= 100` | 원거리 아이콘·도착·미지원 타입에서는 세로 막대 임대를 열지 않는다. |
| 송신 측 1초 생존·동일 회전 검증 | `RENEW_MS=1,000 ms`, `SETTLE_MS=250 ms`, `renewal()` | 250 ms 안정화 이후 매 1초 갱신마다 `Pub.live`, `DanpungMainOwner.canClear()`, 회전 정체성(`runKey`: AA `holdIdentity` / CP `DanpungCpTurn.renewal`)을 재검증해 안내가 끊기거나 소유자가 바뀌면 즉시 `bar=0` 종료를 송신한다. 오래 유지했다는 이유로 막대를 끝내지 않는다. 차가 10분 넘게 서 있어도 주 안내가 유지되면 회전 막대와 카메라 막대도 유지한다. |
| 거리가 있는 순정 경고에 양보(`yields()`) | `warn_guard=on`이고 다음 중 하나일 때 양보한다. ① 활성 경고 레코드에 순정 막대가 있다. ② 활성 경고 레코드의 거리가 1km 이하로 표시되고 있다. ③ 카메라가 1.5초 안에 돌아올 수 있다. 활성 경고는 `ZONE` 13개 필드(`fixedSpeed`, `mobileSpeed`, `redlineSpeed`, `nonSpeed`, `warningZone`, `curveWarning`, `mergeWarning`, `tollGate`, `displayTG`, `busSpeed`, `warningZone2`, `warningZone3`, `cameraSafetyAlert`) 또는 `warningZone4(∉{0,-1,255})`로 판정한다. | 기존 막대는 보존한다. 막대가 비어 있고 카메라와 거리가 확인되면 단풍이 막대를 계산한다. 카메라가 아닌 경고(코드 53 등)가 거리를 세면 막대를 비운다. 그 자리에 회전 막대를 넣으면 경고까지의 거리로 읽히기 때문이다. 1.0.1-r2가 고친 오류가 이것이다. 거리가 없는 경고(보호구역, 구간 단속 예고)와 1km보다 먼 구간 단속은 회전 막대를 비우지 않는다. 카메라가 다른 경고로 바뀌면 앞 카메라의 거리를 새 경고의 거리로 보지 않는다. 바뀌기 전 1.2초 안에 30m보다 먼 곳에서 새로 세기 시작한 거리는 새 경고의 거리로 본다. 방금 나타난 카메라가 바뀔 때도 같다. 첫 거리, 앞의 값보다 먼 거리, 한 번에 100m보다 많이 줄어든 거리에서 새로 세기 시작한다. 그 뒤에 조금씩 줄거나 같은 값이 와도 시작한 시각은 바뀌지 않는다. 경고가 유휴 레코드로 끝날 때도 1.2초 기준을 쓴다. 그 안에 시작한 거리는 유휴 레코드가 얼마나 이어지든 다음 경고의 것이다. 카메라가 아닌 경고가 세던 거리는 카메라가 사이에 끼어 이어서 세더라도 그 경고의 것이다. 다음 세 경우에만 그 경고의 것이 아니다. 순정이 거리를 새로 세기 시작한 경우, 경고가 유휴 레코드로 1.5초 이상 사라진 경우, 그 카메라가 2초 넘게 직접 센 뒤 30m에 이른 경우다. 마지막 경우에는 카메라를 지나간 것으로 본다. 유휴 레코드 뒤에 카메라가 끼어들면 카메라가 떠 있는 시간은 1.5초에 넣지 않는다. 카메라가 사라졌다가 1.5초 안에 돌아오면 자기 거리를 되찾는다. 다만 30m 이하에서 사라진 카메라는 지나간 것으로 본다. 순정이 막대를 직접 그린 카메라가 다른 경고로 바뀌면 순정이 거리를 끝낼 때까지 막대를 비운다. 카메라가 아닌 경고의 거리가 시작되거나 끝나면 1초 이내의 다음 갱신에서 바꾼다. 옵션을 끄면 유효한 근접 회전 값이 있을 때만 막대 필드를 사용한다. |
| 3.5초 임대 만료 및 원상 복원 | `LEASE_MS=3,500 ms` (타이머 `3,550 ms`), `expire()`, `end()` | GPM/DiPO가 크래시하거나 갱신이 끊겨도 3.5초 안에 자동 만료되며, 단풍이 실제로 막대를 적용했던(`applied==true`) 경우에만 기억해 둔 최신 순정 레코드(`latest`, 없으면 중립 레코드 `overSpeedAlarm=3, bar=0`)를 복원한다. |
| 바인더 호출 중 경합 보정 | `stockCount != decidedCount` 시 최대 3회 `correction()` 재전송 | `DanpungTrapBar`의 비동기 `updateTBTTrapInfoNew` 바인더 호출 도중 순정 내비가 새 경고 레코드를 보냈다면, 최신 `latest` 상태를 기준으로 즉시 재보정해 순정 카메라 경고가 덮어쓰이는 경합을 제거한다. |

### 3.5 주 TBT와 HUD의 거리 표시

메트릭 거리가 `1,000 m` 이상이면 주 TBT와 HUD 모두 `dist_round` 설정과 관계없이 가장 가까운 `0.1 km`로 표시한다(`1,000 m → 1.0 km`, `unit=1`). HUD 훅은 휴대전화의 원시 거리에서 `(unit, decimal, whole)`을 다시 계산한다. 예를 들어 `4,900 m`는 `(1, 9, 4)`가 되어 순정 미터 필드의 `4,095 m` 포화를 피한다. `1,000 m` 미만이거나 마일·피트 단위이면 HUD는 순정 분할을 유지한다. [거리 변환 구현](../../src/kr-lanes/DanpungStandard.java) · [GPM HUD 훅](../../src/kr-lanes/hooks/gpm-hud-dist.smali.inc) · [DiPO HUD 훅](../../src/kr-lanes/hooks/dipo-hud-dist.smali.inc)

`dist_round=on`("거리 표시 순정처럼")의 단거리 반올림은 `1,000 m` 미만의 메트릭 주 TBT에만 적용한다.

| 원시 거리 (`dm = round(m × 10)`) | 출력 단위 (`shownUnit`) | 반올림 규칙 (`shown()`) | 예시 |
|---|---:|---|---|
| `1 .. 299.9 m` (`dm < 3000`) | `0` (`m`) | `10 m` 단위 반올림 `(dm + 50) / 100 * 10` | `264 m → 260 m` |
| `300.0 .. 949.9 m` (`3000 <= dm < 9500`) | `0` (`m`) | `100 m` 단위 반올림 `(dm + 500) / 1000 * 100` | `540 m → 500 m`, `550 m → 600 m` |
| `950.0 .. 999.9 m` (`dm >= 9500`) | `1` (`km`) | `0.1 km` 단위 반올림 | `960 m → 1.0 km` |

`shownUnit()`은 직전 `shownDistance()`가 확정한 `lastShownUnit`을 반환하므로 두 호출 사이에 설정 캐시가 만료되어도 값과 단위가 일치한다. DiPO는 주 `updateTBTInfo` 호출 직후 `rawDistance()`와 `rawUnit()`으로 레지스터를 복원한다. 이어지는 HUD 훅은 이 원시 입력으로 위 표의 단거리 반올림과 독립적으로 단위를 판정한다. [CP 주 전송 직후 복원 훅](../../src/kr-lanes/hooks/dipo-r1-main-sent.smali.inc)

---

## 4. 레거시 A/B 회전 분리(`DanpungTurn`)와 CarPlay 종료 해제(`DanpungCpTurn`)

### 4.1 `DanpungTurn`의 A/B 교대 억제와 `DanpungNavBridge` 우선권

구형 또는 독립 레거시 콜백 경로에서 스마트폰이 가까운 회전(A)과 먼 회전(B)을 수 초 간격으로 번갈아 보내면 계기판 큰 화살표가 깜박인다. `DanpungTurn`은 최대 4개 슬롯(`SLOTS=4`, `sig = 0x7e000000 | (ev << 8) | side`)을 유지하며 다음 규칙으로 A/B 흔들림을 분리한다. [A/B 회전 분리 엔진](../../src/kr-lanes/DanpungTurn.java)

- **거리 귀속**: 직전 `onNextTurn` 후 `PAIR_MS = 200 ms` 이내에 도착한 `onNextTurnDistance`는 그 회전 소속(`attr=pair`, 기존 거리보다 `+50 m` 초과 증가 시 `pair-new`)으로 묶는다. 그 밖의 거리는 `ATTR_MS = 5,000 ms` 이내 엔트리 중 속도 한계(`allow = 30 + 50 × dt_s`, 역방향 허용 `-30 m`) 안에서 가장 가까운 엔트리에 연속 귀속(`attr=cont`)한다.
- **무장·해제**: `FLIP_WINDOW_MS = 10,000 ms` 안에 서로 다른 두 시그니처 간 교대(`flip`)가 2회 이상 발생하면 `armed=true`가 되어 `choose()`가 비보조(`UNKNOWN 0`, `NAME_CHANGE 2`, `STRAIGHT 14` 제외) 중 먼 회전(B)을 주 슬롯에 고정한다. `DISARM_MS = 30,000 ms` 동안 교대가 없거나 `STARVE_MS = 5,000 ms` 동안 통과가 없으면 자동 해제(`noflip` / `starve` / `nofresh`)한다.
- **검증된 `0x8006`/`0x8007` 우선**: 검증된 rich 스코프 안에서는 `DanpungNavBridge.currentMain()`과 `currentDistance()`가 `DanpungTurn`의 휴리스틱보다 항상 우선하며, `DanpungTurn.richDistance()`가 `0x8007`을 현재 스텝 0 시그니처에 직접 결합한다.

### 4.2 CarPlay `DanpungCpTurn.release()` 이중 소유권 검사

CarPlay 종료·경로 해제·연결 전환 시 `dipo-r1-release.smali.inc`가 순정 `sendHudBlank` 진입 앞에서 `DanpungCpTurn.release(owner)`를 호출한다.
1. `DanpungJunction.blank()`와 `DanpungResend.blank(CP)`를 먼저 실행해 CarPlay 분기 그림과 2초 재전송을 정지한다.
2. 현재 등록된 DiPO 소유자와 다르거나, `DanpungMainOwner.canClear(CP)`가 거짓(AA가 이미 새 주 안내를 씀)이거나, `DanpungLane.cpCanClear()`가 거짓(AA가 새 차선을 씀)이면 `retire()`로 로컬 영수증만 접고 `false`를 반환해 **순정 `sendHudBlank` 전체를 건너뛴다**.
3. 두 게이트를 모두 통과한 경우에만 `clearSlots()`가 실제로 성공 송신했던 슬롯(`current.main` → `updateTBTInfo(0,0,0,0,-1,0,0,0,-1)` + `DanpungMainOwner.cleared(CP)`, `current.trip` → `updateTBTSubInfo` 초기화)만 정리하고 `DanpungStandard.releaseHold()`로 AR 유지를 해제한다. [CP 종료 해제 훅](../../src/kr-lanes/hooks/dipo-r1-release.smali.inc) · [CP 회전 상태](../../src/kr-lanes/DanpungCpTurn.java)
4. **`0.9.5-r5` 회전 안내 해제 후 늦은 경로 갱신 차단**: CarPlay 회전 안내가 해제(`DISABLE`)된 뒤 늦게 도착한 경로 갱신이 계기판·HUD 표시를 되살리지 않도록 `DanpungCpTurn.guidanceMode()` / `guidanceAllowed()` / `sessionCreated()`가 출력 래퍼의 `guidanceDisabled` 상태를 추적하며, 경로 초기화 시 `DanpungCpStandard.routeReset()`과 [`DanpungCpRoute.reset()`](../../src/kr-lanes/DanpungCpRoute.java)이 직전 구간·경로 상태를 함께 비운다.

---

## 5. 상태 머신 진단 마커 해독표 (차량 로그 분석용)

상세 기록이 켜진 상태에서 계기판 잔류·막대 양보·재전송 중단 원인을 추적할 때는 원시 도로명이나 개인 식별자 없이 숫자 열거값만 기록하는 아래 5개 마커를 대조한다.

| 로그 마커 | 기록 위치 | 핵심 상태 코드와 해석 |
|---|---|---|
| `navmain v=1` | `DanpungNavBridge.traceMain` (`aa`) | `decision`: `1`=주 회전 통과, `2`=불일치 차단, `3`=소유 주 표시 `clearMain` 성공, `4`=지우기 실패, `5`=거리 통과, `6`=거리 차단, `7`=`allowMain` 차단, `8`=침묵 `HOLD` 시작, `9`=`HOLD` 해제(재개), `10`=`stopped()` 정리, `11`=주행 중 `takeDown`, `12`=`AWAIT_MS(200 ms)` 조기 갱신 보류 |
| `navhold v=1` | `DanpungNavBridge.traceHold` (`aa`) | `act=1` 침묵 유지 진입, `act=2` 주행 감지 회수(`kmh` 마지막 속도, `quiet` 침묵 초) |
| `trapbar v=1` | `DanpungTrapBar` (`aa`/`cp`/`stocknavi`) | `ev`: `1`=`EV_ON` 임대 개시, `2`=`EV_BAR` 막대 변경, `3`=`EV_YIELD` 순정 경고 양보, `4`=`EV_STOCK` 순정 레코드 제자리 주입, `5`=`EV_END` 종료 복원, `6`=`EV_EXPIRE` 3.5초 만료 복원, `13`=`EV_NOPROJ` 프로젝션 해제, `14..16`=송신자 중단(`GUIDE/MAIN/STEP`). `17`은 1.0.4-r2까지 있던 10분 제한, `18`=`EV_HELD` 양보 당시 순정 경고 15필드, `19`=`EV_ZONE` 막대가 빈 순정 경고 레코드에 회전 막대를 적용한 기록 |
| `arwin v=1` | `DanpungStandard` (`aa`/`cp`) | `mode`: `0`=고정 창(`MODE_FIXED`), `1`=속도 연동(`MODE_SPEED`), `2`=속도 만료 유지(`MODE_STALE`); `kmh` 현재 속도, `win` 적용 창(m) |
| `refresh v=1` | `DanpungResend` (`aa`/`cp`) | `k`: `1`=F2 턴리스트, `2`=0xF1 차선, `3`=RemainDis 라벨; `ev`: `1`=시작, `2`=중단, `3`=실패; `why`: `1`=지우기, `2`=비활성, `3`=60초 무갱신, `4`=타 폰 교체, `5`=주 소유권 상실, `6`=클러스터 변경, `7`=호출 실패, `8`=CP 차선 끔, `9`=AA 세션 종료 |

---

## 6. 전환 중 ‘종료 요청’과 ‘종료 완료’의 분리

길안내 화면 소유권과 마찬가지로, 무선 CarPlay ↔ Android Auto 기기 전환에서도 **종료 요청을 보낸 시점**과 **네이티브 세션이 실제로 종료된 시점**은 다르다. 예를 들어 DiPO의 `disconnectCarPlay()`가 `0x11`(`NOT_INITIALIZED`)을 반환했다고 해서 연결 종료 완료(`status=4`)를 임의로 합성해 다음 휴대전화를 바로 시작하면 두 연결 소유자가 충돌한다. 단풍은 `DipoService`의 안전 정지 폴백과 `sys.danpung.cp.stopping` 종료 장벽으로 실제 종료를 확인한 뒤 다음 세션을 개시하며, 오디오 자동재생 역시 포커스와 `MainAudio` 소유권을 확인한 뒤 비토글 재생만 수행한다. `0.9.7-r2`에서도 무선 CarPlay 화면 이어읽기의 기본 유예 한도(`1,500 ms`) 안에서 사용자의 종료·전환 요청이 항상 우선하며, 일반 로그가 꺼진 상태에서도 `cp.link.*` 진단에 화면 오류와 세션 종료를 구분 기록한다. 전환 상태 머신과 오디오 선점 정책의 상세 분석은 아래 전용 문서를 따른다. [양방향 전환과 종료 장벽](connection-handover.md) · [오디오 복구 및 자동재생](connection-audio-recovery.md) · [세션·오디오 런타임 정책](projection-runtime.md) · [설정별 적용 지점](settings-reference.md)

## 무선 CarPlay 안내 입력이 멎은 경우

유효한 안내를 구독했고 같은 무선 세션이 계기판에 주 안내를 실제로 쓴 경우에만 감시를 시작한다. `0x5201`의 대상 컴포넌트, 필드형과 값을 검사한다. 거리 값이 같아도 유효한 안내 메시지를 받으면 입력 시계를 갱신한다. 다른 컴포넌트, `0x5202` 회전 상세만 온 경우, 차선 재전송, 상태 발행, 블루투스 읽기로는 시계를 갱신하지 않는다.

| 관측한 사건 | 단풍의 동작 |
|---|---|
| 안내를 켠 채 새 입력이 50초 동안 없음 | 이전에 승인받은 컴포넌트와 인자로 Start를 한 번 요청한다. 10초 더 기다린다. |
| 같은 구독의 Stop IPC가 성공했고, 최근 10초 안에 입력이 있었으며 현재 주 안내의 소유권과 쓰기 영수증이 유효함 | 해당 Stop에서만 순정 화면 정리를 유예한다. 250ms 뒤 Start만 요청하고 Stop 시점부터 최대 5초 동안 새 입력을 기다린다. 같은 세션의 복구 요청은 10초 이내 반복하지 않는다. |
| 안내 상태 0, 모드 DISABLE, 소유권 반납, 전화 변경, 연결 종료 | 재등록하지 않는다. 전화를 바꾸거나 모드를 다시 켜도 구세대 예약은 새 화면을 지울 수 없다. |

Stop 직후의 시간 조건과 Start만 요청하는 정책은 [HMG Phone Projection TBT의 구독 복구](https://github.com/ch0iiih/HMG_Phone_Projection_TBT/blob/daeaf32a6fa3c3540c74c93611dad7dedb6d417e/src/CpSubscriptionRecovery.java) 및 [호출부](https://github.com/ch0iiih/HMG_Phone_Projection_TBT/blob/daeaf32a6fa3c3540c74c93611dad7dedb6d417e/src/Dipo.java#L169-L175)를 참고했다. 단풍은 이를 V039에서 순정 `turnByTurn=Controller`, 바인더, 전화·안내 세대 및 실제 출력 영수증을 확인하는 별도 구현으로 적용한다. 일반 V039 모드 종료에서는 DISABLE이 먼저 전달되므로 원래 종료 절차가 유지된다. 소스 변경 시 상위 프로젝트에서 의도한 Stop/Start 쌍을 추가 복구 요청으로 중복하지 않는다.

유예가 끝나면 기존 경로 처리 Handler에서 각 쓰기 직전에 소유권과 동일한 클러스터를 재확인한다. 주 안내, 잔여거리, HUD 거리, `0xf1` 차선과 `0xf2` 회전 목록은 각 Binder 호출이 실제로 반환된 슬롯만 중립화한다. 먼저 성공한 슬롯은 실패한 다음 슬롯을 한 번 재시도할 때 반복하지 않는다. 다른 앱이 선점하면 남은 정리를 멈춘다. 전화가 같은 거리를 회신하면 표시를 유지한다. 변경분만 전송하는 앱이 재요청에도 응답하지 않으면 정상 정차 중에도 표시가 지워질 수 있다. 물리 계기판과 HUD의 반응은 차량에서 별도로 확인한다. [구독·클러스터 결합 시험](../../tests/core/RouteSilence.java)
