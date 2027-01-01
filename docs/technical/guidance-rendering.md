# 길안내 렌더링 — 회전 매핑·분기 그림·계기판 능력 검증

## 1.0.3-r4의 차선 출력

순정 내비의 기존 콜백으로 받은 차선 원본과 구간 거리는 [Rust 차선 상태](../../src/d-native/crates/d-lanes/src/stock.rs)에 따로 보관한다. AA의 경로가 종료되면 화면의 추천은 해제한다. 이후 AA 안내가 다시 시작되어도 새 순정 거리 입력이 있고 같은 시동과 동일한 출력 대상에서 차선 구간이 이어짐을 확인할 때만 원본을 다시 사용한다. 이전 추천색은 물려주지 않는다. 명시적 해제와 유효 기간 만료는 빈 상태로 돌아간다.

- **끔**은 단풍이 순정 차선을 대신 출력하지 않는다. **순정 차선**은 원본과 구간 거리를 사용한다. **추천 추정**은 확정한 AA 주 안내를 받아 [거리 기준](guidance-filters.md#추천-추정의-거리-기준)으로 표시용 복사본만 바꾼다.
- 마지막으로 출력한 그림과 거리의 변경을 각각 검사한다. 같은 값을 다시 받으면 유효 시각만 갱신한다. 실패한 쓰기는 완료로 처리하지 않는다. 휴대전화가 직접 차선을 표시했다가 해제하면 출력 상태를 다시 맞춘다.
- 차선 구성이 바뀌면 `stockrow`에 차로 순번과 전체 수, 상태, 화살표 세 값, 보호 사유와 방향 비트를 기록한다. 특수 기호의 방향 가정은 오른쪽 끝이면 직진·우회전, 그 밖이면 직진이다. 이는 실차 로그 대조용이며, 기호를 확인하기 전에는 그 차로를 새로 강조하지 않는다.

## 1.0.1-r7의 차선과 거리 표시

[Android Auto → 계기판·HUD 차선 안내](../USER_GUIDE_KO.md#계기판-차선)의 **순정 차선**이 이전 정식판의 켜짐에 해당합니다. **추천 추정**은 AA 회전과 순정 차선 구간을 비교합니다. [거리 판정과 원래 강조 보존](guidance-filters.md#추천-추정의-거리-기준), [회전이 먼 경우와 가까운 경우의 그림](../images/auto-lanes.png)을 참고하세요.

[터널](guidance-filters.md#tunnel-guide)과 [도착 직전](guidance-filters.md#공통-도착-안내-유지)의 보정은 AA·CarPlay 공통입니다. 차선 구간 거리와 주 안내 거리는 서로 다른 값입니다.

<a id="stock-lanes"></a>

<a id="100-r1-개발판의-android-auto-순정-차선-안내"></a>

## Android Auto의 순정 차선 안내

관리 앱의 **Android Auto → 계기판·HUD 차선 안내 → 순정 차선**을 선택하면 AA에서 추천 차선이 비었을 때만 순정 내비의 차선 구성과 구간 잔여거리를 하단에 보낸다. 기본값은 꺼짐이다. 상단에서 AA가 310 m 뒤 좌회전을 안내해도 하단에는 현재 차선 구성이 바뀌기까지 280 m가 남았다고 표시할 수 있다. 순정 내비의 차로별 방향과 색상을 보존한다. AA가 추천을 보내거나 CarPlay가 안내를 시작하면 대체 출력을 중단한다.

[순정 차선 수신](../../src/kr-lanes/DanpungLane.java)과 [순정 메시지 처리](../../src/kr-lanes/DanpungStockCluster.java)에서 차선 그림 `0x17ef`와 구간 거리 `0x17e6`를 따로 받는다. [차선 처리](../../src/kr-lanes/DanpungStockLanes.java)는 같은 계기판 객체와 안내에서 1.5초 먼저 도착한 거리까지 결합한다. 거리만 있을 때 새 차선을 만들지 않는다. 요금소 요청과 잘못된 단위는 제외한다.

| 조건 | 하단 표시 처리 |
|---|---|
| 일반 주행 | 거리 갱신이 10초 넘게 없으면 거리를 지운다. 차선 구간 확인 후 60초가 지나면 그림도 해제한다. |
| 정차 | 최근 유효한 차속이 0 km/h이고 같은 AA 안내에 추천 차선이 없으면 기존 그림과 거리를 함께 유지한다. 재전송으로 수신 시각을 늘리지 않는다. 각 원본의 보존 상한은 10분이다. |
| 재출발 | 움직임을 감지한 뒤 최대 3초 동안 순정 거리 갱신을 기다린다. 거리가 줄어들면 같은 구간으로 확인해 새 차선 그림을 받기 전에도 카운트다운을 이어간다. |
| 그림 없이 거리만 늘어남 | 순정은 다음 교차로의 차선이 같으면 그림을 다시 보내지 않는다. 거리가 20 m 넘게 늘면 그림을 유지하고 새 거리를 표시한다. 직전 추천 색은 같은 처리에서 지운다. 순정이 다른 그림이나 빈 그림을 보내면 바로 따른다. 늦게 온 다른 그림에서는 앞 그림에서 고른 색을 쓰지 않고 새로 판단한다. 정차로 60초 넘게 확인되지 않은 그림은 거리가 늘면 전처럼 해제하고 다음 그림을 기다린다. |
| 가까운 두 교차로 | 교차로가 바뀔 때 안내까지 남은 거리가 지난 차선 지점과 새 거리 가운데 어느 쪽에 더 가까운지 비교한다. 새 거리에 가까우면 아직 지나지 않은 안내이므로 다음 그림에서 그 방향을 표시한다. 그림이 거리보다 먼저 오거나, 중간에 빈 거리가 오거나, 휴대전화가 다음 안내의 거리를 방향보다 먼저 보내도 같다. |
| 상태 변경 | 차속을 확인할 수 없으면 일반 만료 규칙을 적용한다. 해제값이나 새 구간을 받으면 직전 구간 유지를 끝낸다. |

r0의 무안내 차선 재전송 기능과 공통 설정을 제거했다. 경로 안내가 없으면 순정 나침반과 도로명을 그대로 둔다. [호스트 시험](../../tests/lanes/HostStockLanesTest.java)은 정차·재출발, 신호 만료, 구간 변경, 실제 추천과 다른 안내로의 전환을 검사한다. `stocklanes`의 `hold`와 `resume`은 정차 유지와 거리 감소 확인을 나타낸다. 실제 계기판과 HUD 화면은 각각 차량에서 확인해야 한다.

### 차선 표시 우선순위와 수신 경로

순정 내비는 계기판에 그림과 거리를 직접 보낸다. [차선 알림](../../src/kr-lanes/DanpungLaneOffer.java)은 AA에 순정 차선 사용 가능 여부와 해제만 전달한다. 특정 UID를 가정하지 않는다. 내비가 공유 속성에 쓴 값을 다시 읽어 확인하고 실패하면 GPM 패키지에 등록된 수신기로 전달한다. 이 수신기는 발신자에게 `WRITE_SECURE_SETTINGS` 권한을 요구한다. 내비는 차선이 유효한 동안 약 1초마다 갱신하고, 직접 쓰기에 실패하면 30초 뒤에 다시 시도한다.

GPM은 두 경로 중 현재 시동에 속하는 최신 알림을 따른다. 같은 밀리초에 교차로가 바뀌면 순번으로 구분한다. 발신 시각이 2.5초를 넘거나 현재 AA 안내가 시작되기 전이면 양보하지 않는다. AA가 실제 추천을 보내면 보조 화살표까지 확인해 우선한다.

기록을 켜면 `laneoffer v=1`에서 상태 변화를 확인할 수 있다. `side=0`은 순정 내비, `side=1`은 GPM이다. `via=1`은 직접 기록, `via=2`는 중계, `via=0`은 경로 미결정이다. `on=0`은 해제 또는 사용 가능한 알림이 없는 상태다.

| 이벤트 | 확인할 내용 |
|---|---|
| `ev=register` | GPM의 수신기 등록 결과다. `rc=0`은 성공, `1`은 실패다. |
| `ev=write` | `rc=0`은 기록 후 값 일치, `1`은 불일치, `2`는 속성 접근 예외다. |
| `ev=relay` / `ev=receive` | 송신 요청과 수신을 따로 기록한다. 각각 `rc=0`이 성공이다. 송신 실패는 `1`, 수신 형식·시동·시각 오류는 `3`, 만료는 `4`, 중복·역순은 `5`다. |
| `ev=gate` | `rc=0`이면 순정에 양보한다. `1`은 유효 알림 없음, `2`는 해제, `4`는 만료, `6`은 AA 추천 우선, `7`은 이전 AA 안내, `8`은 CarPlay 사용 중, `9`는 다른 안내의 상태 조회 실패다. |

큰 회전 화살표와 잔여거리, 작은 차선 띠, 고속도로 분기 그림, 근접 회전 막대는 각각 요구하는 증거가 다르다. “우회전까지 70 m”라는 사실만으로 어느 차선이 추천인지 정할 수 없고, 작은 차선 띠가 존재한다고 해서 곧바로 고속도로 분기 그림을 선택할 수도 없다. 단풍은 `HKMC_GPM`(Android Auto), `HKMC_DiPO`(Apple CarPlay), `HKMC_Navi_ExSL`(순정 내비게이션) 세 프로세스에 분산된 순정 훅 지점을 통해 **회전 기하·거리 존재성·분기 템플릿·차선 표현 가능성**을 분리해 계산한 뒤, 순정 `NavigationCluster` 바인더 계약으로 전달한다.

---

## 1. 3-프로세스 렌더링 아키텍처와 훅 지점

```mermaid
flowchart TD
    subgraph GPM["HKMC_GPM (Android Auto · android.uid.system)"]
        G1["onNextTurn · onNextTurnDistance (gpm-onNextTurn · gpm-onNextTurnDistance)"] --> G2["DanpungNavBridge + DanpungTurn"]
        G2 --> G3["updateTBTInfo (gpm-main-valid · gpm-updateTBTInfo · gpm-main-sent)"]
        G3 --> G4["DanpungStandard.formatHeld · DanpungGuide.aaTbt · DanpungMainOwner.sent(AA)"]
        G2 --> G5["sendLanes · clearHudExtras (gpm-sendLanes · gpm-canClear · gpm-clearHudExtras)"]
    end

    subgraph DIPO["HKMC_DiPO (Apple CarPlay · android.uid.system)"]
        D1["0x5201 · 0x5202 파서 (e.c · e.v · dipo-cp-route-* · dipo-cp-leg/trip-meters · dipo-cp-angle-*)"] --> D2["DanpungCpStandard (rawDistance · rawTrip/rawLeg · prepareDistance · rawAngle)"]
        D2 --> D3["e.u 주 회전 포맷 (dipo-standard-projection · dipo-updateTBTInfo · dipo-r1-main-sent)"]
        D3 --> D4["DanpungCpTurn (기하 재사용 · guidanceMeters) · leafiaSimpleManeuver 폴백"]
        D1 --> D5["0x5204 · 0x5201 차선·분기 (dipo-cp-lanes-* · dipo-applyLanes · dipo-r1-lane-types)"]
        D5 --> D6["DanpungCpLaneSet + DanpungJunction"]
    end

    subgraph NAVI["HKMC_Navi_ExSL (순정 내비게이션 · 자체 uid)"]
        N1["e.a.sendClusterData · NativeCall.sendClusterParser (navi-sendCluster*)"] --> N2["DanpungLane.naviDataGate · naviParserGate"]
        N3["message.a.b 0x17e4..0x17ec (navi-hud-msg)"] --> N4["DanpungStockJunction.keep(0x17e4)"]
        N5["TRAPBAR 브로드캐스트 수신 (navi-trapbar-attach · navi-hud-trap-*)"] --> N6["DanpungTrapBar (22-int 인덱스 11 임대 · 순정 경고 양보)"]
    end

    G4 --> NC["com.hkmc.cluster.NavigationCluster (updateTBTInfo · updateLaneInfo · updateRemainDis · updateCluDataNew_14 · updateTBTTrapInfoNew)"]
    G5 --> NC
    D4 --> NC
    D6 --> NC
    N2 --> NC
    N4 --> NC
    N6 --> NC
```

| 출력 채널 (`NavigationCluster`) | 호출 주체 | 단풍의 역할과 보호 경계 |
|---|---|---|
| `updateTBTInfo(9 args)` | GPM, DiPO, Navi | AA/CP의 근접 회전(AR) 타입·각도·막대는 원래 회전과 정확한 미터값으로 계산한다. 메트릭 거리 `1,000 m` 이상은 주 TBT와 HUD 모두 `dist_round`와 관계없이 `0.1 km` 단위(`unit=1`)로 표시해 HUD의 `4,095 m` 포화를 피한다. `1,000 m` 미만의 `dist_round=on` 반올림은 주 TBT에만 적용한다. HUD는 이 구간과 마일·피트 단위에서 순정 분할을 유지한다. [거리 변환 규칙](system-lifecycle.md#35-주-tbt와-hud의-거리-표시) |
| `updateLaneInfo(byte[81])` | GPM, DiPO, Navi | 81바이트 `0xF1` 차선 프레임 전달. 프로젝션 중 순정 내비 `0x17ef` 덮어쓰기를 `naviDataGate`/`naviParserGate`로 차단한다. [패킷·프레임 명세](packet-analysis.md) |
| `updateCluDataNew_14(5 ints)` | DiPO, Navi | CarPlay 고속도로 분기 그림 `(A, B, 65535, 0, 0)` 전송. 프로젝션 중 순정 내비의 `0x17e4` 분기 그림이 폰 안내 위에 끼어들지 않도록 `DanpungStockJunction.keep()`으로 차단한다. |
| `updateRemainDis(4 ints)` | GPM, DiPO, Navi | 차선 띠 옆 거리 라벨. CarPlay는 추천 차선 방향과 주 안내 방향이 일치하고 거리가 신선할 때만 표시하며, 끄기 시 순정 무효값 `(0xFFFF, 15, 15, 0)`을 쓴다. |
| `updateTBTTrapInfoNew(22 ints)` | Navi (`DanpungTrapBar`) | 근접 안내 세로 거리 막대를 22-int 레코드 인덱스 11에 임대 표시하되, 활성 순정 경고에 자체 막대가 있거나 1km 이하의 거리가 표시되면 양보한다. 카메라 거리만 있고 막대가 비어 있으면 1km 이하에서 막대를 계산한다. 거리가 없는 경고에서는 회전 막대를 유지한다. [AR 막대·양보 생명주기](system-lifecycle.md) |
| 유선 텍스트 96B 경계 | `libautoreceiver_infobank.so` | `danpung_utf8_prefix`가 유선 AA 도로명·안내 문자열을 최대 96바이트 안에서 UTF-8 문자 경계로 안전하게 절단한다. [UTF-8 경계 코드](../../src/kr-wired/utf8_prefix.S) |

---

## 2. Android Auto 회전 코드 매핑 (`DanpungNavBridge` · `DanpungStandard`)

개발판은 [Rust 표준 포맷터](../../src/d-native/crates/d-lanes/src/standard.rs)에서 AA와 CarPlay의 회전 기호, 주 안내와 HUD의 거리, 속도별 AR 범위, 같은 회전의 유지와 경고 막대 값을 함께 결정한다. [차속 판정기](../../src/d-native/crates/d-lanes/src/motion.rs)는 마지막 여섯 측정 시각과 속도·기어를 처리한다. [Java 브리지](../../src/kr-lanes/DanpungStandard.java)는 순정 서비스를 읽고 각 앱의 상태 배열과 화면 출력을 전달한다. 속도를 읽지 못한 구간은 도착을 입증하는 연속 정차 시간에서 제외한다.

AA `0x8006`의 네이티브 `Maneuver.type`(`0..50`)은 GPM의 기존 `NextTurnEnum`(`event`, `side`)과 다른 번호 체계다. `DanpungNavBridge.nativeMatches(type, event, side)`는 고정 검증표(`NATIVE_EVENT`, `NATIVE_SIDE`)로 네이티브 파서가 내려준 `(event, side)`가 현재 `0x8006` 스텝 0의 의미 타입과 일치하는지 확인한 뒤에만 주 안내 슬롯을 연다. [브리지 일관성 검증](../../src/kr-lanes/DanpungNavBridge.java) · [표준 포맷터](../../src/kr-lanes/DanpungStandard.java)

`DanpungTurn.standard()`는 반올림된 표시 거리가 아니라 원래 미터 콜백 값(`emittedMeters`)과 검증된 `0x8006` 스텝 타입(`emittedType`)을 `DanpungStandard.formatHeld()`에 전달한다. 거리가 AR 창 밖(`meters < 0 || meters > win`)이면 도착(`event=19`)을 제외한 모든 회전은 `(icon, iconDirection, bar=0, sideStreet=0xFFFF)`로 원거리 일반 프로젝션 아이콘을 유지한다.

### 2.1 AA 근접(AR) 표준 회전 매핑표 (`DanpungStandard.format()`)

| AA `event` | 대응 의미 | `side` 조건 (`1`=좌, `2`=우, `3`=미지정) | 계기판 `standardType` | 계기판 `direction` | `sideStreet` | 비고 및 `0.9.3` 변경점 |
|---:|---|---|---:|---:|---:|---|
| `19` | 목적지 도착 (`DESTINATION`) | `1`=좌 / `2`=우 / 그 외 | `114` / `113` / `112` | `0°` | `0xFFFF` | `0 <= meters < 20 m`이면 즉시 도착 확정(`type=3, dir=0, bar=0, side=0`). 1.0.4-r2부터 HUD 회전 목록에도 같은 번호를 보냄([설명](#목적지의-hud-기호)) |
| `14` | 직진 (`STRAIGHT` / `DEPART`) | 무관 | `13` (`TYPE_TURN`) | `0°` | `0` | `emittedType == 1` (`DEPART`) 또는 `meters == 0`이면 AR 미진입(출발 직후 0 m 고정 오표시 방지) |
| `10` | 합류 (`MERGE`) | 무관 | `13` | `0°` | `0` | 근접 직진 합류 표현 |
| `2` | 도로명 변경 (`NAME_CHANGE`) | `2`=우 / `1`=좌 / 그 외 | `13` | `90°` / `270°` / `0°` | `0` | 시각 TBT 호환 전용. 차선 추천 힌트 생성에는 절대 사용하지 않음 |
| `3` | 완만한 회전 (`SLIGHT`) | `2`=우 / `1`=좌 | `13` | `45°` / `315°` | `0` | 좌/우 미지정 시 원시 `icon` 유지 + `bar`. 휴대전화 유형 `21`·`22`는 `8`과 같은 그림([설명](#완만한-진출)) |
| `4` | 일반 회전 (`TURN`) | `2`=우 / `1`=좌 | `13` | `90°` / `270°` | `0` | 좌/우 미지정 시 원시 `icon` 유지 + `bar` |
| `5` | 급회전 (`SHARP`) | `2`=우 / `1`=좌 | `13` | `135°` / `225°` | `0` | 좌/우 미지정 시 원시 `icon` 유지 + `bar` |
| `6` | 유턴 (`U_TURN`) | `2`=우 / 그 외(좌) | `31` | `90°` / `270°` | `0` | 순정 유턴 좌/우 각도 계약 준수 |
| **`7`** | **진입 램프 (`ON_RAMP`)** | `2`=우 / `1`=좌 / 그 외 | **`13`** | **`45°` / `315°` / `0°`** | **`0`** | **`0.9.3` 신규 보강:** 고속도로 진입 램프를 근접 완만 회전 AR로 정합 |
| `8` | 진출 램프 (`OFF_RAMP`) | `2`=우 / `1`=좌 | `17` / `18` | `90°` / `270°` | `0` | 우측 진출(`17`), 좌측 진출(`18`) |
| `9` | 분기/포크 (`FORK`) | `2`=우 / `1`=좌 | `25` (`FORK_2`) | `90°` / `270°` | `0` | 2갈래 고속도로·간선 분기 |
| `12`, `13` | 회전교차로 진입·진출 | **큰 화살표 `icon` 기준 판별** | `32` (CCW) / `33` (CW) | `iconDirection` | `0` | 네이티브 파서가 우측통행 반시계 로터리(`androidx 34/35`)를 `TurnSide=LEFT`로 보고하는 함정을 회피하기 위해 `icon == 33 \|\| (0xC0 <= icon <= 0xCA)`일 때만 `33`(좌측통행 CW), 그 외 `32`(우측통행 CCW)를 선택 |

#### 완만한 진출

휴대전화는 고속도로 출구를 `23`(왼쪽)·`24`(오른쪽)나 완만한 진출 `21`·`22`로 보낸다. 순정 수신기는 `21`·`22`를 완만한 회전(`event=3`)으로 넘긴다. 그래서 1.0.4-r2까지는 같은 출구라도 완만한 회전 화살표가 나왔다. 1.0.4-r3부터 두 유형은 `23`·`24`와 같은 기호를 쓴다.

| 표시 | 1.0.4-r2까지 | 1.0.4-r3부터 |
|---|---|---|
| 먼 거리의 계기판과 HUD 목록 | 오른쪽 `66`, 왼쪽 `71` | 오른쪽 `81`, 왼쪽 `82` |
| 가까운 거리의 계기판 | `13`, 45° / 315° | `17`, 90° / `18`, 270° |

거리, 막대와 그 밖의 값은 그대로다. `NATIVE_EVENT`는 콜백이 같은 메시지의 것인지 확인하는 표이므로 바꾸지 않는다. 기호는 출력 직전에 `DanpungStandard.format()`과 `DanpungTurn.hudIcon()`이 바꾼다. 캐스퍼의 HUD 목록에는 `23`·`24`와 같이 `164`·`165`를 보낸다. 재탐색이나 안내 종료로 버린 진출은 GPM이 한 번 더 그려도 계기판과 HUD에 보내지 않는다. [출력 직전의 확인](system-lifecycle.md#12-세대-추적과-allowmain--blockmain-상태-머신-04-r1--093) 완만한 회전 `5`·`6`과 진입 램프 `13`·`14`, CarPlay는 바뀌지 않는다. HUD 목록에서 다음 안내를 미리 보여 주는 작은 기호는 이전과 같이 완만한 회전이다. 순정 선택기에 진출 기호가 없기 때문이다. 확인 수준은 ①(PC 시험)이다. [완만한 진출 시험](../../tests/lanes/HostDestinationHudTest.java)

#### 목적지의 HUD 기호

GPM은 목적지 아이콘을 `3`으로 저장한다. `3`은 도착 그림의 번호이고 `sendHudList()`는 `0x40`보다 작은 번호를 보내지 않는다. 그래서 1.0.4-r1까지는 목적지 단계가 와도 HUD에 새 기호를 보내지 않았고, 마지막으로 보낸 회전 화살표에 목적지 거리가 붙었다. 1.0.4-r2부터 `DanpungTurn.hudIcon()`이 `event=19`를 `112`(왼쪽 `114`, 오른쪽 `113`)로 바꾼다. CarPlay와 순정 내비가 HUD 목록에 쓰는 번호와 같다. 첫 목적지 거리와 함께 한 번 보내고, 안내 중에는 회전 화살표처럼 2초마다 다시 보낸다. 도착 그림 `3`은 도착으로 판단한 뒤에만 보낸다. 휴대전화가 안내를 끝낸 뒤 남은 거리를 줄이는 동안에는 회전 화살표와 마찬가지로 다시 보내지 않는다. 확인 수준은 ①(PC 시험)이다. 차량 HUD가 이 기호를 그리는 모습은 확인하지 않았다. [목적지 HUD 시험](../../tests/lanes/HostDestinationHudTest.java)

### 2.2 `DanpungGuide` 주 안내 방향 힌트 표 (`typeSide` / `typeClass`)

`GPM`/`DiPO`가 `updateTBTInfo` 직전에 게시하는 `displayType`에서 유도하는 방향 부류는 차선 거리 라벨 방향 대조(`DanpungGuide.cpWhy`)와 레거시 상태 기록에 쓰인다. [안내 주체 및 라벨](../../src/kr-lanes/DanpungGuide.java)

- **직진 (`class=1, side=0`)**: `0x41`
- **우측 (`class=2/3/4, side=2`)**: `0x42`(약간), `0x43`(우회전), `0x44`(급), `0x51`(우측 진출 램프, `class=2`), `0xAD`(우측 진입/분기, `class=2`)
- **좌측 (`class=6/7/8, side=1`)**: `0x45`(급, `6`), `0x46`(좌회전, `7`), `0x47`(약간, `8`), `0x52`(좌측 진출 램프, `class=8`), `0xAE`(좌측 진입/분기, `class=8`)
- **유턴 (`class=5`)**: `0x48`(좌측 유턴, `side=1`), `0x49`(우측 유턴, `side=2`)

---

## 3. CarPlay 회전 매핑, 각도 정규화 및 `0.9.3` 보강 (`DanpungCpStandard.java`)

CarPlay `HKMC_DiPO`의 `e/v` 회전 객체는 iAP2 `0x5202`의 원시 필드 4개를 보관한다: `DM`=`ManeuverType`, `DR`=`DrivingSide`(`0`=우측통행 RHT, `1`=좌측통행 LHT), `DS`=`JunctionType`(`0`=단일 교차로, `1`=회전교차로), `DU`=`ExitAngle`(부호 있는 각도). 순정 DiPO의 원시 아이콘 매핑 테이블은 `0°` 이외의 세부 각도나 일부 회전 유형에서 아이콘 `0`을 반환해 버려, 뒤따르는 **0-아이콘 가드**가 거리와 안내 문구 갱신까지 막는 문제를 일으켰다.

`DanpungCpStandard.projection()`은 **기존 유효 아이콘(`original != 0`)은 절대 덮어쓰지 않고**, `original == 0`인 경우에만 검증된 의미 유형에 맞는 프로젝션 아이콘을 공급한다. 이어서 `DanpungCpStandard.format()`이 원시 `nativeTurn()` 결과를 `DanpungStandard.stockHeld()`로 넘겨 근접 AR 화살표와 거리 막대를 산출한다. [CP 표준 포맷터](../../src/kr-lanes/DanpungCpStandard.java) · [CP 회전 합성 시험](../../tests/lanes/HostCpStandardTest.java)

### 3.1 CarPlay `ManeuverType` (`DM`) 전체 매핑표 (`0.9.3` 반영)

| `DM` / 조건 | iAP2 의미 | `projection()` 보완 아이콘 | `nativeTurn()` `(shape, deg)` | 각도 처리 및 `0.9.3` 개선점 |
|---|---|---|---|---|
| `state == 2` | `RouteGuidanceState.Arrived` | `3` | `(3, 0°)` | 거리 유무와 무관하게 도착 확정 |
| `12`, `24`, `25` | 목적지(중앙/좌/우) | `112` / `114` / `113` | `(112/114/113, 0°)` | `0 <= meters < 20 m`이면 `3`(도착) 전환; 거리 미수신(`-1`)을 0 m 도착으로 오인하지 않음 |
| `3`, `5` | 직진 / 도로 유지 | `65` / `172` | `(13, 0°)` | 각도가 존재하면서 `0°`가 아니면 모순으로 `null` 반환(OEM 폴백) |
| `1`, `20` | 좌회전 / 좌측 회전 | `70` | `(13, 270° 또는 raw)` | 음수 각도(`-1..-179°`)만 허용, `0..359°` 정규화 |
| `2`, `21` | 우회전 / 우측 회전 | `67` | `(13, 90° 또는 raw)` | 양수 각도(`+1..+179°`)만 허용 |
| `13`, `14` | 좌측 유지 / 우측 유지 | `174` / `173` | `(13, 315°/45° 또는 raw)` | 포크(`25`)가 아닌 일반 회전(`13`)으로 표현, 부호 일치 검사 |
| `49`, `50` | 완만한 좌/우회전 (`Slight`) | `71` / `66` | `(13, 315°/45° 또는 raw)` | **`0.9.3` 개선 (`family=1`):** `68..112°` 전이 구간 허용, `>= 113°`인 명백한 급회전 모순만 거절 |
| `47`, `48` | 급 좌/우회전 (`Sharp`) | `69` / `68` | `(13, 225°/135° 또는 raw)` | **`0.9.3` 개선 (`family=2`):** `68..112°` 전이 구간 허용, `<= 67°`인 명백한 완만 모순만 거절 |
| `22`, `23` | 좌/우측 고속도로 진출 램프 | `82` / `81` | `(18, 270°)` / `(17, 90°)` | 각도 존재 시 부호 일치 확인 후 원시 각도 사용 |
| **`8`** | **일반 진출 램프 (`OffRamp`)** | `81` (우) / `82` (좌) | `(17, deg)` / `(18, deg)` | **`0.9.3` 보강:** 각도 부재/`0°` 시 `DR==0(RHT) -> (17, 90°, 81)`, `DR==1(LHT) -> (18, 270°, 82)`. 각도 있으면 부호로 좌/우 결정 |
| **`52`, `53`** | **고속도로 변경 (`ChangeHighwayL/R`)** | **`174` / `173`** | **`(25, 270°)` / `(25, 90°)`** | **`0.9.3` 신규 보강:** 좌/우 고속도로 분기를 `FORK_2 (25)`로 매핑(각도 무관 일관 표시) |
| `4`, `18`, `26` | 유턴 (`U-Turn`) | `72` (RHT) / `73` (LHT) | `(31, 270°)` / `(31, 90°)` | 각도 없을 때 주행측 기준; 각도 있으면 `\|signed\| >= 158°`만 허용하고 순정 `270°/90°` 계약 유지 |
| `DS == 1` 또는 `DM ∈ {6, 7}` | 회전교차로 (`1,2,6,7,19,28..46`) | `roundProjection(deg)` (무각도 `6/7`은 `65`) | `(32, deg)` (RHT) / `(33, deg)` (LHT) | 아래 `3.2 로터리 각도 정규화 및 `65` vs `96` 규칙 참조 |
| `0, 9..11, 15..17, 27, 51, 99` | 미증명/페리/진입램프 등 | `original` 유지 | `null` (OEM 폴백) | 미확인 유형은 임의 추측 없이 순정 출력 보존 |

#### 다음 회전 목록과 HUD 미리보기

[상류의 회전표와 예시](https://github.com/xwtk/projection.turn-by-turn/blob/465fd88a3b675726f3af7b43ceba1ec389d87c4f/tests/check_turn_map.py#L96-L116)를 국내 DiPO와 대조했다. 단풍에 포함된 이전 단계의 `aheadIcon(IIII)I`는 1~4 외의 유형에 기본값 64를 반환한다. `sendHud`와 `sendAhead`가 이 함수를 부른 직후 [회전 객체와 구독 확인](../../src/kr-lanes/DanpungCpTurn.java)을 거쳐 [Rust 미리보기 판정](../../src/d-native/crates/d-wireless/src/tbt_turn.rs)을 적용한다.

| 입력 | 다음 회전의 표시 |
|---|---|
| 도로 유지(5), 진입(9), 방향 없는 고속도로 변경(51) | 65, 86, 86 |
| 방향 있는 고속도로 변경(52·53) | 71·66. 계기판 주 안내의 174·173과 HUD 현재 회전의 개발 설정은 별개다. |
| 진출(8·22·23), 유턴(4·18·26), 좌우·급·완만한 회전 | 현재 회전과 같은 각도·통행측 검사를 거쳐 투영 아이콘을 선택한다. |
| 회전교차로 | 명시한 진출 각도가 있으면 우측통행 96 계열, 좌측통행 192 계열을 사용한다. 회전교차로를 일반 좌우 회전으로 줄인 경우에도 적용한다. 19는 각도 누락 시 반회전으로 처리한다. |
| 승인되지 않은 회전, 종료된 구독, 각도 불일치, 미지원 조합 | 원래 결과를 보존한다. |

주 안내에서 원래 아이콘이 비어 있는 회전교차로에도 통행측에 맞는 계열을 적용한다. 아래 표는 우측통행 기준이다. 좌측통행인 경우 투영 아이콘에 96을 더하고 근접 형상은 33을 쓴다. 원래 진출 각도는 보존한다. AA의 회전교차로는 GPM 전용 번호 체계를 유지한다.

### 3.2 회전교차로 각도 정규화(`0..359°`), `roundProjection`, 그리고 `0°` vs 각도 누락 (`96` vs `65`)

회전교차로(`DS == 1` 또는 `DM == 6/7`)의 출구 각도는 `normalize(angle) = ((angle % 360) + 360) % 360`으로 `0..359°` 범위에 정규화한다. 예를 들어 `-45°`는 `315°`가 되어 우측통행(`DR=0`)에서 계기판 `(type=32, dir=315°)`로 전달된다. 프로젝션 아이콘은 한국 순정 `HKMC_DiPO` `e/u` 매핑과 대조·검증된 `0.9.3` 8방위 테이블 `roundProjection(deg)`를 사용한다.

```java
int[] icons = {96, 97, 99, 100, 102, 104, 105, 107};
return icons[((normalize(degrees) + 22) / 45) % 8];
```

| 정규화 출구 각도 구간 | 대표 방위 | `roundProjection` 아이콘 | 계기판 `nativeTurn` (RHT) | 비고 |
|---|---:|---:|---|---|
| `338° .. 22°` (`-22°..+22°`) | `0°` (직진 출구) | **`96`** | `(32, 0°)` | **실제 각도 `0°` 수신(`presence=1`)** 시에만 생성 |
| `23° .. 67°` | `45°` | `97` | `(32, deg)` | 우측 약간 출구 |
| `68° .. 112°` | `90°` | `99` | `(32, deg)` | 우측 3시 출구 |
| `113° .. 157°` | `135°` | `100` | `(32, deg)` | 우측 급 출구 |
| `158° .. 202°` | `180°` | `102` | `(32, 180°)` | `DM=19`(`UseTheRoundaboutToMakeAUturn`) 무각도 기본값 |
| `203° .. 247°` | `225°` | **`104`** | `(32, deg)` | `0.9.3` 한국 순정 대조 검증 (`225° -> 104`) |
| `248° .. 292°` | `270°` (`-90°`) | `105` | `(32, deg)` | 좌측 9시 출구 |
| `293° .. 337°` | `315°` (`-45°`) | **`107`** | `(32, deg)` | `0.9.3` 한국 순정 대조 검증 (`315° -> 107`) |

**니로 DEPEHEV 국내형 V040의 CarPlay 주 안내**에서 1.0.5-r5는 비스듬한 출구의 원 안에 방향이 빠지는 현상을 보정한다. 각도가 45°의 배수가 아니고 반시계 형상 32의 출구와 순정 또는 파생 아이콘이 일치할 때만, 근접 구간에서도 그 아이콘을 유지한다. 예를 들어 330°는 107, 120°는 100이다. 96으로 뭉개질 각도에는 적용하지 않는다. 차종 정보가 서로 다르거나 출구 각도를 받지 못했을 때, 시계 방향, 다른 펌웨어, AA, HUD는 기존 방식을 유지한다. 원각과 거리, 막대는 보존한다. 차량이 해당 아이콘을 실제로 어떻게 그리는지는 실차 확인이 필요하다.

**핵심 대조 — `0°` 명시 수신(`96`) vs 각도 누락(`65`):**
국내 일부 내비 앱(예: 카카오내비)은 회전교차로 진입(`6`)·진출(`7`)에서 `junction == 0` 또는 `1`로 보내면서 출구 각도 항목 11 자체를 생략한다(`presence == 0`).
- **각도 누락 (`presence == 0`, `DM ∈ {6, 7}`, `DS ∈ {0, 1}`)**: `nativeTurn()`은 출구 방향을 꾸며내지 않고 `null`을 반환한다. 대신 `projection()`이 기존 아이콘 `0`을 **중립 진행 아이콘 `65`**로 열어 주어, DiPO의 0-아이콘 가드가 남은 거리와 도로명 텍스트 갱신까지 멈춰 버리는 장애를 피한다.
- **실제 각도 `0°` 수신 (`presence == 1`, `angle == 0`)**: `angleReset()`/`rawAngle()` 존재 추적 덕분에 “값이 빠져서 `0`인 상태”와 “실제로 직진 출구 `0°`를 받은 상태”가 완전히 분리된다. 따라서 로터리 직진 기호 **`96`**과 계기판 `(32, 0°)`가 정확히 출력된다.

### 3.3 제한적 단순 회전 폴백 (`leafiaSimpleManeuver.smali.inc`)

순정 DiPO 매핑이 `0`을 반환하는 일부 단순 교차로에는 `leafiaSimpleManeuver(int icon, v maneuver)`가 최후의 제한 폴백을 제공한다. **이미 0이 아닌 아이콘이 있으면 즉시 반환**하며, 오직 `DrivingSide == 0 (Right)`, `JunctionType == 0 (SingleIntersection)`, `ExitAngle == 0` 세 조건이 모두 참일 때만 4개 기명 단순 회전(`0x01 Left → 0x46`, `0x02 Right → 0x43`, `0x31 SlightLeft → 0x47`, `0x32 SlightRight → 0x42`)을 매핑한다. 로터리나 가짜 각도 규칙은 전혀 넣지 않는다. [단순 회전 매핑 스말리](../../src/kr-carplay-maneuvers/leafiaSimpleManeuver.smali.inc)

---

## 4. 부분 갱신 기하 유지(`DanpungCpTurn`)와 거리 동결 방지(`exactMeters`)

CarPlay `0x5201`·`0x5202` 갱신은 모든 속성을 매 프레임 다시 보내지 않을 수 있다. 예컨대 첫 `0x5202`에는 출구 각도 `-45°`가 왔는데 뒤따르는 갱신에서 각도가 생략(`DU=0`, `presence=0`)되면, 무작정 `0°`로 그리면 교차로 앞에서 화살표가 갑자기 직진으로 튀어 버린다. 반대로 이전 출력 전체를 덮어쓰기 재사용하면 다음 교차로나 정체 구간에서 남은 거리가 예전 숫자에 멈춘다(stale frozen distance).

단풍은 **회전 기하(geometry)의 재사용 조건**, **주 회전·근접 AR 막대용 거리(`guidanceMeters`)**, 그리고 **별도 차선 거리 라벨용 직접 거리(`exactMeters`)**를 명확히 분리한다. `0.9.4-r5`에서 도입되어 현행 `0.9.5-r5`에서도 유지되는 제한적 복원 경로는 `0x5201` 항목 10 직접 거리가 생략된 경우에도 동일 세션·동일 회전의 `0x5202` 구간 거리와 `0x5201` 경로 잔여 거리 감소를 대조해 주 회전·AR 막대 거리를 복원한다(`prepareDistance()` → `guidanceMeters(route)`). [CP 회전 상태 관리자](../../src/kr-lanes/DanpungCpTurn.java) · [거리·각도 존재 추적](../../src/kr-lanes/DanpungCpStandard.java)

```mermaid
flowchart TD
    A["0x5201 · 0x5202 수신"] --> B["routeBegin: DISTANCE·trip/estimate 초기화 · routeReset: PROGRESS 제거 · angleReset: ANGLE 제거"]
    B --> C{"항목 10(직접 거리) · aX(경로 잔여) · 0x5202(구간 거리) · 항목 11(각도)"}
    C -->|"0x5201 항목 10 (0 m 포함)"| D["rawDistance(route, meters)"]
    C -->|"0x5201 aX · 0x5202 DO/DP/DQ==2"| D2["rawTrip(route, m) · rawLeg(maneuver, m)"]
    C -->|"0x5202 항목 11 (0° 포함)"| E["rawAngle(maneuver, degrees)"]
    D --> P["prepareDistance(): 직접 거리 우선, 누락 시 제한적 구간 복원(LEG_JOIN_MS=5000 ms)"]
    D2 --> P
    E --> F["DanpungCpTurn.projection()"]
    P --> F
    C -->|"생략됨"| F
    F --> G{"original==0 AND mayReuse()? (7중 same 일치 · presence==0 · angle==0 · MainOwner 유효)"}
    G -->|"예"| H["이전 성공 current.projection 복원"]
    G -->|"아니오"| I["DanpungCpStandard.projection() 계산 · 실패 시 자신의 슬롯만 clearSlots()"]
    H --> J["DanpungCpTurn.format()"]
    I --> J
    J --> K{"mayReuse() 성립 여부"}
    K -->|"예: 기하만 유지"| L["guidanceMeters(route) 새로 읽어 stockHeld / gaugeHeld로 막대 재계산"]
    K -->|"아니오"| M["DanpungCpStandard.format() 신규 계산 (guidanceMeters 사용)"]
    L --> N["updateTBTInfo() 실행 (별도 차선 거리 라벨 updateRemainDis는 exactMeters 전용)"]
    M --> N
    N -->|"성공 반환 직후"| O["DanpungCpTurn.sent() · DanpungMainOwner.sent(CP) · reusedFormat 참조 확정"]
```

### 4.1 `DanpungCpTurn.same()` 7중 동일성과 `mayReuse()` 가드

기하 재사용은 아래 조건이 **모두** 만족할 때만 허용된다. 필드 하나라도 어긋나거나 리플렉션 읽기에 실패하면(`anglePresence == -1`) 정상 각도 누락으로 취급하지 않고 재사용을 포기한다.

1. **동일 소유자(`sameOwner`)**: 직전 성공 출력과 같은 DiPO 핸들러 객체(`owner.get() == value`)이며 `current.main == true`일 것.
2. **7중 회전 동일성(`same(state, facts)`)**: `reusable == true`, **`maneuver` 객체 참조 동일**, `component`, `index`, `type(DM)`, `driving(DR)`, `junction(DS)`, `routeState(aR)` 7개 항목이 모두 일치할 것.
3. **정상적인 각도 생략 증명**: `facts.presence == 0`이고 `facts.angle == 0`일 것(다른 각도가 관찰됐거나 모순된 메타데이터면 거절).
4. **소유권 유효**: `DanpungMainOwner.canClear(CP)` 및 `laneClearAllowed(value)`가 참일 것(AA 등 새 소유자가 화면을 가져간 뒤에는 과거 CP 기하를 되살리지 않음).
5. **실제 전송 성공 확인(`reusedFormat == formatted`)**: `format()`이 재사용 배열을 돌려주더라도 그 배열 객체 참조가 실제 `updateTBTInfo` 성공 뒤 `sent()`까지 그대로 전달돼야만 재사용 기하가 계기판에 반영된 것으로 인정한다.

### 4.2 `exactMeters()`와 `0.9.4-r5` 제한적 구간 거리 복원(`prepareDistance()` · `guidanceMeters()`)의 역할 분리

- **직접 거리 추적 (`exactMeters(route)` — 별도 차선 거리 라벨 `updateRemainDis` 전용):**
  - 매 `0x5201` 처리 시작 시 `dipo-cp-route-begin.smali.inc`가 `routeBegin(route)`를 호출해 `WeakHashMap<Object, Integer> DISTANCE`와 진행 추정치(`trip`/`estimate`)를 초기화하고, 경로 초기화 시 `dipo-cp-route-reset.smali.inc`가 `routeReset(route)`로 `PROGRESS` 상태를 완전히 제거한다.
  - iAP2 파서가 실제 항목 10(거리)을 읽어 `route.ba`에 저장한 직후에만 `dipo-cp-route-distance.smali.inc`가 `rawDistance(route, meters)`를 기록한다. 이때 **`meters == 0`도 유효한 거리로 기록**되며, 음수(부호 없는 센티넬 오버플로 등)는 삭제되고 기존 구간 추정치는 즉시 차단(`blocked=true`)한다.
  - `exactMeters(route)`는 `DISTANCE.get(route)`가 존재하고 **현재 `route.ba` 필드 값과 정확히 일치할 때만** 그 미터값을 반환하며, 항목 10이 생략된 부분 업데이트에서는 `-1`을 반환한다. 별도 차선 거리 라벨(`updateRemainDis`)은 이 `exactMeters(route)`만을 사용해 추정 거리를 차선 라벨에 빌려 쓰지 않는다.
- **제한적 구간 거리 복원 (`rawTrip()` · `rawLeg()` · `prepareDistance()` · `guidanceMeters(route)` — 주 회전·근접 AR 막대 전용):**
  - `0.9.4-r5`에서 도입된(현행 `0.9.5-r5` 유지) `DanpungCpTurn.format()`과 `DanpungCpStandard.facts()`는 `exactMeters(route)` 대신 **`guidanceMeters(route)`**를 읽는다. `guidanceMeters()`는 직접 거리(`exactMeters >= 0`)가 있으면 항상 그 값을 우선 반환하고, 항목 10과 표시 문자열(`route.bb`)이 모두 누락된 경우에만 `prepareDistance()`가 산출한 제한적 구간 복원값(`p.estimate`)을 반환한다.
  - `dipo-cp-trip-meters.smali.inc`는 `0x5201` 경로 잔여 거리(`aX`)를 `rawTrip(route, meters)`에, `dipo-cp-leg-meters.smali.inc`는 `0x5202` 구간 거리(`DO`)를 `rawLeg(maneuver, meters)`에 기록한다. `prepareDistance()`는 다음 4가지 조건을 모두 만족할 때만 경로 잔여 거리 감소분(`initialTrip - trip`)을 구간 길이에서 빼서 현재 회전 표시 거리와 근접 AR 막대를 같은 값으로 갱신한다(`stage=14 derived=1`):
    1. 활성 경로(`aR == 1`)일 것.
    2. 동일 세션·동일 회전 인덱스(`DK == bd[0]`)의 `0x5202` 구간 값(`DO == leg.meters`, 미터 단위 `DQ == 2`, 표시 문자열 `DP` 일치)이 확인될 것.
    3. `LEG_JOIN_MS = 5,000 ms` 이내 수신 및 시작점 앵커가 확인될 것.
    4. **목적지 회전(`DM ∈ {12, 24, 25}`)이 아닐 것.**
  - **폐기 조건:** 도착·비활성(`aR != 1`), 재탐색으로 인한 잔여 거리 증가(`trip > lastTrip`), 구간 소진(`traveled >= initialMeters`), 또는 새로운 직접 거리(`rawDistance`) 수신 시 추정치를 즉시 폐기(`blocked=true`, `estimate=-1`)하므로 이전 업데이트의 `54 m`가 동결되거나 도착 직전 `0 m`가 누락으로 오인되지 않는다.
- **`0.9.5-r5` 회전 안내 해제 후 늦은 경로 갱신 차단 및 경계 관측 (`DanpungCpTurn` · `DanpungCpInput`):**
  - CarPlay 회전 안내가 해제(`DISABLE`)된 뒤 늦게 도착하는 경로 갱신이 계기판·HUD 표시를 되살리지 않도록 `DanpungCpTurn.guidanceMode()` / `guidanceAllowed()` / `sessionCreated()`가 출력 래퍼의 `guidanceDisabled` 상태를 추적하며, 경로 초기화 시 `DanpungCpStandard.routeReset()`과 [`DanpungCpRoute.reset()`](../../src/kr-lanes/DanpungCpRoute.java)이 이전 구간·서명 상태를 함께 정리한다([CP 해제 생명주기](system-lifecycle.md#42-carplay-danpungcpturnrelease-이중-소유권-검사)).
  - 단계별 입력·경계 관측은 의사결정에 개입하지 않는 [`DanpungCpInput`](../../src/kr-lanes/DanpungCpInput.java)(`cpdiag v=1`)이 숫자 전용 로그로 기록한다.

---

### 개발 모드의 HUD 갈림길 시험

관리 앱의 **시나리오 → HUD 갈림길**에서 연결 전에 단순 화살표를 선택한다. 기본값은 꺼짐이다. 개발 모드를 끄거나 다시 부팅하면 해제된다. 계기판의 주 안내와 후속 아이콘, 분기 그림, 차선, HUD 거리는 유지한다. 해당 HUD에 화살표가 실제로 나타나는지는 실차에서 확인해야 한다.

- AA는 현재 사건이 9이고 방향과 아이콘이 일치할 때만 HUD의 우측 173을 66으로, 좌측 174를 71로 바꾼다. 같은 아이콘을 쓰는 진입 램프에는 적용하지 않는다.
- CarPlay는 현재 세션에서 주 안내를 보낸 객체와 경로 단계가 일치하고 고속도로 분기 52·53의 모양이 25일 때만 변환한다. 좌우 유지 13·14와 불확실한 방향은 원래 아이콘을 사용한다. 같은 목록을 생략하는 순정 검사 전에 변환하며, 송신한 목록을 그대로 재전송한다.

## 5. 고속도로 분기 그림 선택기 (`DanpungJunction.java`)

작은 차선 띠(`0xF1`)는 각 차로가 갈 수 있는 방향을 나열할 뿐이지만, 고속도로 분기 그림(`updateCluDataNew_14`, PE14 메시지 `0x17e4`, 2-정수 쌍 `(A, B)`)은 도로 전체가 어느 쪽으로 갈라지고 본선과 진출로가 몇 차로인지까지 단정한다. 따라서 `DanpungJunction`은 차선 띠보다 훨씬 엄격한 구조·추천·거리·인덱스 증거가 모두 맞을 때만 그림을 띄운다. [분기 그림 선택기](../../src/kr-lanes/DanpungJunction.java)

### 5.1 차로 분류(`laneClass`)와 추천 판정(`recommended`)

1. **지원 회전 유형(`select`)**: iAP2 `ManeuverType` 중 `8`(OffRamp), `13`(KeepLeft), `14`(KeepRight), `22`(HighwayOffRampLeft), `23`(HighwayOffRampRight), `51`(ChangeHighway), `52`(ChangeHighwayLeft), `53`(ChangeHighwayRight) 8종만 대상이다. 일반 시내 좌·우회전 등은 즉시 `W_TYPE=10`으로 제외한다.
2. **순수 차로 분류(`laneClass`)**: 각 차로의 화살표가 순수 직진(`1` → `C_THROUGH`), 순수 우측(`2, 3` → `C_RIGHT`), 순수 좌측(`7, 8` → `C_LEFT`) 중 하나로만 구성되어야 한다. 직진+회전 혼합 차로, 급회전(`4, 6`), 유턴(`5`), 무효 차로는 모두 `C_OTHER`로 판정되어 분기 형상 검증(`W_SHAPE=14`)에서 탈락한다.
3. **명시적 추천 필수(`recommended`)**: iAP2 `status == 2`이면서 동시에 `ARROW_HIGHLIGHT` 비트가 켜진 차로만 추천으로 인정한다. 진출 모드(`MODE_EXIT`)에서는 추천 차로가 반드시 가장자리 진출 차로군(`e = 1..2`)에만 있어야 하고, 본선 통과 모드(`MODE_PAST`)에서는 진출 차로가 아닌 직진 본선 차로군에만 있어야 한다. 추천이 없거나 모순되면 `W_RECOMMEND=15`로 그림을 띄우지 않는다.

### 5.2 고속도로 분기 템플릿 10종 전체 매핑표

| 모드 | 분기 측 | 진출 차로 수 (`e`) | 전체 차로 수 (`n`) | 다음 회전 조건 | `(A, B)` 그림 쌍 | 적용 시나리오 |
|---|---|---:|---:|---|---|---|
| `MODE_EXIT` | 우측 (`23, 53, 14, 8, 51`) | `1` | `>= 3` | 일반 | **`10193 / 10194`** | 3차로 이상 도로의 우측 1차로 진출 |
| `MODE_EXIT` | 우측 | `1` | `>= 3` | 다음 회전도 우측 진출(`8, 23, 53`) | **`10168 / 10170`** | 첫 우측 진출 직후 다시 우측 분기가 이어지는 연속 진출 |
| `MODE_EXIT` | 우측 | `1` | `2` | 무관 | `10046 / 10047` | 2차로 도로의 우측 1차로 진출 |
| `MODE_EXIT` | 우측 | `2` | `>= 4` | 무관 | `10320 / 10322` | 4차로 이상 도로의 우측 2차로 동시 진출 |
| `MODE_EXIT` | 좌측 (`22, 52, 13, 8, 51`) | `1` | `>= 3` | 무관 | `10016 / 10018` | 3차로 이상 도로의 좌측 1차로 진출 |
| `MODE_PAST` | 우측 진출 옆 직진 (`13 KeepLeft`) | `1` | `>= 3` | 무관 | `10193 / 10195` | 3차로 이상에서 우측 1차로 진출로를 두고 본선 직진 |
| `MODE_PAST` | 우측 진출 옆 직진 (`13`) | `1` | `2` | 무관 | `10046 / 10048` | 2차로에서 우측 1차로 진출로를 두고 본선 직진 |
| `MODE_PAST` | 우측 진출 옆 직진 (`13`) | `2` | `>= 4` | 무관 | `10320 / 10323` | 4차로 이상에서 우측 2차로 진출로를 두고 본선 직진 |
| `MODE_PAST` | 좌측 진출 옆 직진 (`14 KeepRight`) | `1` | `>= 3` | 무관 | `10016 / 10017` | 3차로 이상에서 좌측 1차로 진출로를 두고 본선 직진 |
| `MODE_PAST` | 좌측 진출 옆 직진 (`14`) | `1` | `2` | 무관 | `10001 / 10002` | 2차로에서 좌측 1차로 진출로를 두고 본선 직진 |

### 5.3 거리·연결·수명 가드(`decide()`)와 미선택 사유 코드

[Rust 선택기](../../src/d-native/crates/d-lanes/src/lanes/cp_exits.rs)의 `junction`이 표시·유지·소거와 사유를 정하고 `receipt`가 같은 입력에서 다음 판정에 쓸 회전 정보와 기록할 차로 수·번호를 만든다. `DanpungJunction`은 순정 객체를 읽고 해당 결과로 바인더를 호출한다.

- **연결 교체와 소거** 시에는 직전 차로와 분기 그림을 새 경로에 쓰지 않는다. 같은 인덱스와 계기판 객체를 쓰더라도 현재 DiPO 안내 인스턴스가 받은 차로인지 확인한다. 먼저 그림을 지운 뒤 교체하는 도중에 다른 안내가 들어오면 앞선 그림 전송을 취소한다. 경로를 지운 뒤 도착한 `0x5204`만으로 그림을 다시 열 수 없다. [호스트 재현 시험](../../tests/lanes/HostCpStandardTest.java)
- **활성 경로·거리 창**: `state == 1`이어야 하며, 새 분기 그림은 **`MIN_START_M (30 m) <= meters <= DanpungStandard.window(false)`** 구간에서만 시작한다. 30 m 미만에서 새 그림을 열지 않는 이유는 교차로 통과 직전 휴대전화가 이미 다음 분기의 차선 세트를 연결할 수 있기 때문이다.
- **명시적 차선 링크 검증**: 현재 회전 객체의 `DV`(`LinkedLaneGuidanceInfoIndex`)가 `0`보다 크면 현재 표시 중인 차선 세트 인덱스(`setIndex`)와 반드시 일치해야 한다(`W_LINK=13`).
- **동일 회전 래치 및 `>= 30 m` 재평가·경합 정리**: 이미 같은 회전(`shownKey`)에 그림이 떠 있을 때 `shown && key == shownKey && !ownChanged && !setChanged && (!nextChanged || near)`이면 기존 그림을 유지하고 재전송하지 않는다. 반대로 **`meters >= 30 m`(`!near`) 구간에서 차선 기하·세트(`setChanged`)나 후속 분기(`nextChanged`)가 갱신되면 동일 `shownKey`에 대해서도 분기 그림을 재평가·갱신**한다. 다음 회전으로 넘어갔는데 같은 `(A, B)` 그림이면 `EV_KEEP`으로 유지한다. 바인더 호출 도중 `blank()`/`reset()`/`sessionEnd()`가 `clearEpoch`를 증가시키면 전송 직후 즉시 `(65535, 65535)`로 재정리해 잔류 그림을 남기지 않는다.
- **순정 내비 PE14 차단**: `HKMC_Navi_ExSL`의 `message/a.b` 진입 훅(`navi-hud-msg.smali.inc`)은 `DanpungStockJunction.keep(cluster, type, values)`를 호출해 프로젝션 안내 중 순정 `0x17e4` 그림이 폰 분기 그림을 덮어쓰는 것을 막고(`EV_STOCK_BLOCK=7`), 순정 지우기(`65535`)만 통과시킨다.

| 미선택 사유 (`why`) | 상수명 | 의미 |
|---:|---|---|
| `10` | `W_TYPE` | 분기 그림 대상 `ManeuverType`이 아님(일반 회전 등) |
| `11` | `W_DISTANCE` | 정확한 거리가 `30 m` 미만 또는 현재 AR 창 초과 |
| `12` | `W_NOLANES` | 현재 표시 중인 CarPlay 차선 세트가 없음 |
| `13` | `W_LINK` | 회전의 `LinkedLaneGuidanceInfoIndex(DV)`와 표시 중인 차선 세트 인덱스 불일치 |
| `14` | `W_SHAPE` | 혼합 차로·급회전·유턴 포함 또는 가장자리 진출 차로 `1..2`개 + 본선 직진 구조 불일치 |
| `15` | `W_RECOMMEND` | 추천(하늘색) 차로 없음, 또는 진출/통과 모드와 추천 차로 위치 모순 |
| `16` | `W_TEMPLATE` | 형상은 단순하나 대응하는 계기판 PE14 템플릿 쌍이 없음(예: 좌측 2차로 진출) |
| `17` | `W_BOTH` | 일반 `OffRamp(8)`/`ChangeHighway(51)`에서 좌·우 양쪽이 동시에 성립해 모호함 |

> **CarPlay 차선 띠 옆 거리 라벨(`DanpungGuide.cpWhy`)**: CarPlay 차선 띠가 떠 있을 때는 `updateRemainDis`에 주 안내 거리를 함께 표시하되, ① 주 안내가 직진이 아니고(`why=1`), ② 주 안내 방향 부류를 알 수 있으며(`why=2`), ③ 차선 띠에 추천(하늘색) 화살표가 존재하고(`why=3`), ④ 그 추천 화살표의 방향 부류(`FAM_L/R/U`)가 주 안내와 일치하며(`why=4`), ⑤ 회전 아이콘이 바뀌었는데 거리가 직전 아이콘과 똑같이 멈춰 있지 않으며(`staleGuard`, `why=5`), ⑥ 거리가 유효할 때(`why=6`)만 표시한다.

---

## 6. 정차 계기판 능력 프로브 (`src/kr-cluster-pattern-r2`)

계기판에 원하는 모양이 나오지 않을 때 **“계기판 하드웨어가 그 바이트를 못 그린다”**와 **“휴대전화가 그 바이트를 보내지 않았다”**를 혼동하면 디버깅이 완전히 어긋난다. `src/kr-cluster-pattern-r2`는 휴대전화 프로젝션을 완전히 배제한 상태에서 `app_process`가 순정 `NavigationCluster` 바인더에 검증된 패턴을 직접 전송해 **계기판 하드웨어의 표현 능력만 독립적으로 측정**하는 정차 진단 도구다. [패턴 수신부](../../src/kr-cluster-pattern-r2/kr/danpung/clupat2/Cases.java) · [사전 안전 게이트](../../src/kr-cluster-pattern-r2/kr/danpung/clupat2/Gate.java) · [실행기 본체](../../src/kr-cluster-pattern-r2/kr/danpung/clupat2/Main.java)

### 6.1 `Gate.java` 4중 Fail-Closed 사전 안전 검사

매 스텝 실행 직전 `Gate.read()`는 4개 시스템 서비스 바인더를 읽기 전용으로 조회하며, 단 하나라도 조건에 어긋나거나 읽기에 실패하면(`READ_ERROR=-2`) 즉시 종료 코드 `4`로 실행을 거부한다.

| 검사 항목 | 바인더 서비스 / 메서드 | 통과 조건 | 거부 코드 |
|---|---|---|---|
| 변속기 P단 | `com.hkmc.micom.system` · `ISystemService.getGearPStatus()` | 정확히 `1` (`ABSENT=-1` 포함 `1` 외 전부 거부) | `NOT_PARKED = 1` |
| Android Auto 비활성 | `gpm` · `IGpmInterfaces.getGpmStatus()` | `< 3` (`GPM_ATTACHED = 3` 이상 거부) | `AA_ACTIVE = 2` |
| CarPlay 비활성 | `dipo` · `IDiPOManager.getDiPOConnectStatus()` & `getCurrentDiPOStat()` | `dipo ∉ [2..4]` (`INITIALIZED..ACTIVATED`) AND `cps <= 0` | `CP_ACTIVE = 3` |
| 바인더 읽기 건전성 | 4개 호출 전체 | 예외·null 인터페이스 없음 | `UNREADABLE = 4` |

### 6.2 계기판 능력 검증 12개 패턴과 99단계

[순서와 전송 대상](../../src/d-native/crates/d-core/src/ctl/pattern/catalog.rs)과 [각 단계의 전송 인수](../../src/d-native/crates/d-core/src/ctl/pattern/program.rs)를 Rust에서 정의한다. `pattern.jar`는 내부 표 `cases.bin`만 읽는다. 외부에서 프레임을 입력받지 않는다. DCore가 원본과 임시 복사본 지문을 대조하고, Java는 각 단계와 재전송 직전에 P단과 프로젝션 상태를 읽는다. K는 2화살표 10개와 세 차로 색상 1개, 모두 11단계다. 종료 시 K가 사용하지 않은 분기 그림은 지우지 않는다.

표를 바꾸면 저장소 루트에서 다음을 실행한다. 시험은 Rust 인코더와 배포 표가 동일하고 모든 단계가 선언한 전송 대상과 일치하는지 확인한다. JAR를 다시 조립하고 `ctl/pattern.rs`의 실행 전 파일 검사 값도 확인한다.

```sh
rustc --edition=2021 tools/build-pattern-data.rs -o /tmp/build-pattern-data
/tmp/build-pattern-data src/d-native/crates/d-core/src/ctl/pattern/catalog.hex
cargo test --offline --locked --manifest-path src/d-native/Cargo.toml -p d-core closed_table
```

`Main.java`는 `ClusterService`가 10 ms 이내 동일 타입 호출을 병합하는 특성을 피해 호출 간 `GAP_MS = 25 ms`를 두고, 각 스텝 유지 시간(`stepMs = 3000 ms`) 동안 `REFRESH_MS = 2500 ms` 주기로 재전송한 뒤 최초 확보한 `IBinder`에 `pingBinder()`를 호출해 `ClusterService`가 죽지 않고 살아 있음을 확인한다. 실험적 성격의 `CluDataNew_14`(`e`)는 의도적으로 전체 순서 맨 마지막에 배치된다.

| 케이스 | 대상 API | 전송 패턴 내용 | 확인하려는 계기판 하드웨어 계약 |
|---|---|---|---|
| `a` | `updateTBTInfo` | `type=13, dir=90°, dist=30 m` 고정, `bar` `0..100` (10 단위 11단계) | 주 TBT 막대의 단계별 시각화 여부 |
| `b` | `updateTBTInfo` | `bar=30` 고정, 거리 `457, 400, 300, 200, 150, 100, 50, 30, 20 m` | 거리 수치 변화 자체가 막대 길이를 바꾸는지 분리 확인 |
| `c` | `updateTBTInfo` | 거리 `457..20 m`와 `gauge(m)=(m*100+228)/457` 동시 변화 | 거리·게이지 연동 표시 확인 |
| `d` | `updateTBTInfo` + `updateRemainDis` | `b`와 동일 거리 스윕에 `RemainDis` 동시 전달 | 보조 거리 칸 독립 동작 여부 |
| `f` | `updateTBTSubInfo2C` | `300 m`, `1.5 km`, `300 m + 800 m`, `0` | 2번째 보조 거리 슬롯 표현 여부 |
| `g` | `updateTBTInfo` | `sideStreet` `0 ↔ 0xFFFF` 교대 | `sideStreet` 인수가 AR 근접 전환/보조 도로 표시에 미치는 영향 |
| `h` | `updateTBTInfo` | `WIRE_BARS`: `10..90`, `0↔10` 교대, `100↔90` 교대 | 와이어 전송 0 vs 1, 9 vs 10 끝점 경계의 실제 픽셀 차이 |
| `i` | `updateLaneInfo` | 차로 수 `8, 9, 10, 12, 16` (마지막 차로 하늘색) | 계기판이 실제로 그릴 수 있는 최대 차로 수 |
| `j` | `updateLaneInfo` | 4차로 중 2차로 색/화살표 `{1,1}, {1,0}, {0,1}, {3,0}` | 빈 화살표 슬롯과 회색/숨김 상태의 경계 동작 |
| `k` | `updateLaneInfo` | 2화살표 조합 10종(`0e/0a`, `05/07`, `10/12`, `01/03`, `09/0c`, `09/0d`) × 색 바이트(`0x05, 0x06, 0x09, 0x0b, 0x0e`) | **주 회색+보조 하늘색(`0x0b`) 가림 현상** 및 CP 복합 쌍 코드 렌더링 검증 |
| `l` | `updateTBTTrapInfoNew` | 순정 유휴 22-int 레코드(`TRAP_IDLE`, `overSpeedAlarm=3`)의 인덱스 11을 `90, 70, 50, 30, 10, 0, 100`으로 스윕 | **계기판 AR 세로 거리 막대(`DanpungTrapBar`)**가 `updateTBTTrapInfoNew` 인덱스 11로 구동되는지 직접 증명 |
| `e` | `updateCluDataNew_14` | `(1, 0x43, 0, 0, 0)` 등 7스텝 (전체 실행 마지막) | 보조 방향·분기 그림 API의 계기판 반응 확인 |

실행이 끝나면 `Cases.clearSequence(mask)`가 **실제 호출했던 타입 비트(`T_LANE..T_TRAP`)에 대해서만** 순정 끄기 값(차선 `0xF1 00...`, `remainOff(0xFFFF,15,15,0)`, `trap(0)`, GPM `offGpm(2, 0xFFFF, ..., 0xFE, -2)` + 순정 `offNavi(1, 0...)`)을 순서대로 보내고 1초 뒤 차선 지우기를 한 번 더 확인한다.

---

## 7. 타 차종 이식 시 확인하는 소스 및 호스트 검증

`src/kr-lanes/*.java`가 편집 원본이며 `build/generated-smali/`는 Java 7 / D8 min-API 18로 조립된 표현, `src/kr-lanes/hooks/*.smali.inc`는 순정 메서드 앞뒤에 삽입되는 연결 코드다. 두 표현을 동일 DEX에 중복 포함하지 않는다. 다른 Gen5W 차종으로 이식할 때는 `NavigationCluster` 메서드 시그니처와 `updateTBTInfo` 성공 반환 지점이 동일한지 먼저 대조하고, `python -B tools/check.py`로 공개 호스트 테스트(`0.9.5-r5` 기준 `NavigationMessageTest` `279/279`, `HostLegacyLanesTest` `41/41`, `HostCpStandardTest` `591/591`, `MediaPopupTest` 통과)를 통과시킨 뒤 정차 계기판 패턴 프로브로 하드웨어 기호 계약을 확인한다. 공식 V039 프로필 4종(`neev`/`ax1`/`nx4`/`ceev`) 중 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`, `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기)에서만 수행했으며, 나머지 3개 차종(`AX1`·`NX4`·`CEEV`)과 기타 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계이므로 실차 테스트가 필요하다. [차선 훅 목록](../../src/kr-lanes/hooks) · [호스트 검사 안내](../../tools/호스트검사.md) · [합성 차량 DEX 검증](../../toolchain/managed/README.md) · [포팅 가이드](../PORTING_KO.md)
