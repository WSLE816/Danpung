# 단풍 연구 방법론 및 정량 실험

이 문서는 공식 국내형 V039 프로필 4종 — 현대 아이오닉 5(`NEEV.KOR V039.001.260902`), 현대 캐스퍼(`AX1.KOR V039.001.260902`), 현대 투싼 하이브리드(`NX4.KOR V039.001.260902`), 현대 아이오닉 6 2023(`CEEV.KOR V039.001.260902`) — 구현에서 수행한 **6가지 핵심 정량 연구, 수학적 모델 도출, 프로토콜 대조 실험, 그리고 새 차종 포팅 시 재현할 합성 검증 행렬**을 정리합니다. `0.9.5-r5`까지의 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`, `0.9.5-r5` 정차 설치·무결성·진단 확인 완료 및 주행 대기)에서만 수행했으며, 현대 캐스퍼(`AX1`)·투싼 하이브리드(`NX4`)·아이오닉 6(`CEEV`)·구형 EV6 및 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계이며 실차 테스트가 필요합니다. 모든 표의 합성 입력과 수치는 차량 개인 자료를 복제하지 않고 구성했으며, 호스트 테스트와 공개 대조군으로 독립 재계산할 수 있습니다.

기존 측정표에는 각 실험에 사용한 빌드를 표시합니다. r1에서는 직진→분기 안내와 캐스퍼의 화면 좌표계를 재생했으며, `0.9.7-r3`에서는 캐스퍼 `SurfaceView` `1280×720` 풀스크린 확장(`1920×1080` `16:9` 슈퍼샘플링)과 비-USM 차량용 `BCM+VR` 이중 시트 백엔드(`climprobe v=1`), CarPlay 상세차선 거리 라벨 원천 차단을 추가 검증했습니다. [후보 검증 범위](VERIFICATION_KO.md)
---

## 1. 구조화 차선 와이어 존재성 연구 (`0x8006` STATE & 레거시 `0x22`)

### 1.1 관측 배경과 3자 비교 실험

센터 화면에는 스마트폰 지도 앱이 렌더링한 차선 띠가 보이는데, 계기판의 작은 차선 띠는 비어 있는 현상이 반복 보고되었습니다. 원인이 **(a) 헤드유닛 수신/변환 결함**인지, **(b) 스마트폰이 와이어에 차선 필드를 싣지 않는 것**인지 가르기 위해, 동일한 단풍 Java 수신기([`DanpungNav.java`](../src/kr-lanes/DanpungNav.java))와 인코더([`DanpungPhoneFrame.java`](../src/kr-lanes/DanpungPhoneFrame.java))로 국내 분석 표본과 공개 대조군 두 종(`open-android-auto` 커밋 `61eab61c5f9968154ff1a80faa8c0a427b208479`)을 대조했습니다.

| 표본 / 대조군 | 구성 (비디오 채널) | 차선 필드(`Step.3`) 포함 STATE / 전체 | 파서 수락 | 비어 있지 않은 차선 프레임 | 최대 차선 수 / 최대 추천 방향 | 핵심 결론 |
|---|---|---:|---:|---:|---|---|
| **국내 Gen5W 분석 표본** (3자 내비) | `MAIN` | **0 / 416** | 416 / 416 | 0 | 0 / 0 | 수신된 `Step` 필드 합집합은 `{1, 2, 4}`뿐이며 알려진 차선 필드 `3`이 0건(누적 확장 관측 612+ 프레임에서도 동일) |
| **공개 VW MIB3** (`oem-vw-mib3oi`) | `MAIN` 단독 | **34 / 46** | 46 / 46 | **34 / 34** | 4차선 / 1개 | `CLUSTER` 비디오 채널이 없는데도 34/46개 STATE에 구조화 차선이 실렸고 단풍이 100% 프레임으로 변환 |
| **공개 DHU** (`active-navigation`) | `MAIN` + `CLUSTER` | **0 / 18** | 18 / 18 | 0 | 0 / 0 | 별도 `CLUSTER` 비디오 채널이 선언되어 있었음에도 구조화 차선 필드 0건 |

> **실험이 반증한 두 가지 통념**
> 1. *"별도 `CLUSTER` 비디오 채널을 SDP에 추가해야 스마트폰이 구조화 차선을 보낸다"* → **VW MIB3 (`MAIN` 단독, `34/46`)와 DHU (`CLUSTER` 포함, `0/18`) 대조로 반증.**
> 2. *"헤드유닛이나 비루팅 ADB 설정으로 한국 3자 AA 내비(네이버지도·티맵·카카오내비)의 계기판 추천 차선을 강제로 켤 수 있다"* → **AndroidX `NavigationManager.updateTrip()` 분석 결과**, 검토한 Android Auto Car App Library 호스트 경로가 `Step.getLanes()`를 센터 화면 카드 렌더링에는 사용하지만 계기판용 회전 이벤트 직렬화 입력으로 복사하지 않는 경로가 확인되어 헤드유닛 측 SDP 변경만으로는 해결할 수 없습니다(반면 CarPlay 티맵 차선은 정상 전달).
>
> *주:* 표의 분모는 개별 `STATE` 메시지 수이며 차량 수·교차로 수·특정 지도 앱의 보편 지원율을 뜻하지 않습니다. 재현 명령: `python -B docs/technical/examples/run.py --public-samples /path/to/open-android-auto/captures`.

### 1.2 레거시 `EV_LANES = 0x22` 출처 증명과 추천 손실 보수 정책

상위 프로젝트의 네이티브 브리지에서 이어받은 레거시 차선 콜백(`EV_LANES = 0x22`)의 출처를 규명하기 위해 순정 → 상위 `projection_tbt` → 단풍 최종 `libautoreceiver_infobank.so` 3단계 ELF를 대조했습니다.

| 단계 | 파일 크기 (B) | `PT_LOAD` 수 | `0x22` 네이티브 브리지 진입점 | 귀속 |
|---|---:|---:|---|---|
| 순정 V039 | `1,837,108` | 2 | 파일 기반 실행 적재 구간에 **부재** | 공장 출고 순정 |
| 상위 `projection_tbt` 중간 산출물 | `1,857,226` | 3 | 존재 (진입부 32B 일치) | 상위 프로젝트 |
| 단풍 최종 출력 (`0.9.4..0.9.5-r5`) | `1,861,908` | 3 | 존재 (`BEGIN/CHUNK/COMMIT` 결합) | 상위 + 단풍 결합 |

레거시 `0x22` 콜백은 **차선 전체의 선호 플래그**와 **남은 화살표 슬롯**만 전달하고 **어느 방향이 추천되었는지(방향별 추천 비트)**를 소실합니다. 따라서 다방향 차선에서 추천 방향이 먼저 생략되고 비추천 방향 1개만 남았을 가능성을 배제할 수 없으므로, [`DanpungLegacyLanes.parse()`](../src/kr-lanes/DanpungLegacyLanes.java)는 남은 화살표가 1개뿐이어도 임의로 추천색으로 승격하지 않습니다.

### 1.3 AA · CarPlay 합성 패킷 검증 행렬

| 합성 입력 (AA `0x8006` / 레거시 `0x22` / CP TLV / 각도) | 단풍 출력 (`DanpungPhoneFrame` / `DanpungCpStandard`) | 검증할 결함 |
|---|---|---|
| AA `0x8006`: 직진 `10 00`(명시 비추천) + 좌회전 `10 01`(추천) | `n=1, status=0e, arrows=07 01 00` (`2 + (3<<2) = 14`) | 명시 비추천(`3`)과 미지정(`1`)을 같은 색 필드로 뭉개는지 |
| AA `0x8006`: 직진 추천 필드 생략 + 좌회전 `10 01`(추천) | `n=1, status=06, arrows=07 01 00` (`2 + (1<<2) = 6`) | 필드 부재를 `false`로 단정하는지 |
| AA 레거시 `0x22`: `0102010000` (1차선, 선호=2, 직진 1개) | `n=1, status=01, arrows=01 00 00` (방향 추천 `0`) | 손실된 추천 방향을 남은 직진 화살표로 추론 승격하는지 |
| AA 레거시 `0x22`: `00` vs `0102010003` | `00` → 유효 빈 프레임 / `0102010003` → `INVALID` | 명시적 지움과 파싱 오류를 혼동해 정상 차선을 덮는지 |
| CP TLV: `00 05 00 01 02` + `00 06 00 02 00 00` + `00 06 00 03 ff a6` | `n=1, status=09, arrows=09 0c 00` (직진+좌회전 합집합) | 일반 각도 목록만 순회해 강조 각도(`-90°`)를 유실하는지 |
| CP 우측통행 로터리 진출(`type 7`), 실제 각도 `-45°` | 프로젝션 아이콘 `107`, 계기판 유형 `32` · 방향 `315°` | 부호 있는 각도 정규화 오류 |
| CP 우측통행 로터리(`type 7`), 첫 안내부터 각도 미수신 vs 실제 `0°` | 각도 미수신 → 중립 `65` (기하 보류) / 실제 `0°` → 로터리 `96` | 수신된 `0°`와 각도 누락을 혼동하는지 |
| CP 다음 회전의 차선 세트가 현재 회전보다 먼저 도착 | 저장만 수행(`collect()` 음수), 현재 회전 표시 보류 | 앞 교차로 차선을 현재 회전에 잘못 결합하는지 |

---

## 2. 계기판 근접 안내(AR) 거리 막대 수식 도출

국내형 Gen5W 계기판의 투시 근접 안내 화면은 **주 회전 레코드(`updateTBTInfo`)의 `bar` 필드**와 **단속/경고 레코드(`NaviTbtTrapInfo`, 22개 정수 중 인덱스 11 `barGraphLevel`)의 옆 막대** 두 필드를 별도로 사용합니다([`DanpungStandard.java`](../src/kr-lanes/DanpungStandard.java), [`DanpungTrapBar.java`](../src/kr-lanes/DanpungTrapBar.java)).

### 2.1 근접 전환 거리 창($W$)과 속도 연동 선형 보간

- **고정 모드(`ar_speed=off`, 기본값):** `persist.danpung.ar.dist` = **`350 m`** (`50..1000 m`, `10 m` 단위). 초기 Leafia `.04-r1`의 `457 m` 창을 국내 순정 내비와 동일한 `350 m`로 정합했습니다.
- **속도 연동 모드(`ar_speed=on`):** `danpung-arspeed` 데몬 스레드가 `2,000 ms`마다 `ISystemService.getVehicleSpeed()`(`0..510 km/h`, `511=0x1ff` 무효)를 읽어 저속·고속 두 점 $(v_L, d_L)$과 $(v_H, d_H)$ 사이를 정수 연산만으로 선형 보간해 `10 m` 단위로 반올림합니다(기본값 $(30\text{ km/h}, 300\text{ m}) \sim (80\text{ km/h}, 1000\text{ m})$, `STALE_MS = 5,000 ms`, 유휴 종료 `IDLE_MS = 30,000 ms`).

$$W(v) = \begin{cases} d_L & (v \le v_L) \\ d_H & (v \ge v_H) \\ \operatorname{clamp}_{[50,1000]}\!\left(\left\lfloor \dfrac{2\bigl(d_L(v_H - v_L) + (d_H - d_L)(v - v_L)\bigr) + 10(v_H - v_L)}{20(v_H - v_L)} \right\rfloor \times 10\right) & (v_L < v < v_H) \end{cases}$$

| 속도 표본 상태 | 입력 값 | 계산된 근접 창 $W$ | 상태 모드 (`sys.danpung.ar.*`) |
|---|---|---:|---|
| 저속 하한 이하 | `20 km/h` | `300 m` | `MODE_SPEED (1)` |
| 구간 중간 선형 보간 | `55 km/h` | `650 m` | `MODE_SPEED (1)` |
| 고속 상한 이상 | `90 km/h` | `1000 m` | `MODE_SPEED (1)` |
| 유효 표본 미수신 | 없음 / `511` | `300 m` (`lowM`) | `MODE_STALE (2)` |
| 마지막 유효 `55 km/h` 후 `> 5 s` 경과 | 오래됨 | `650 m` 유지 | `MODE_STALE (2)` |

### 2.2 주 막대(`10..90`) vs 옆 트랩 막대(`0..100`) 수식 및 거리 행렬

정확한 미터 거리 $d$와 활성 척도 $W$에 대해 두 막대의 공식은 마지막 구간(`0..1 m`)에서 의도적으로 다르게 설계됩니다.

$$\text{level}(d, W) = \begin{cases} 9 & (d \ge W) \\ \lfloor 10d / W \rfloor & (0 \le d < W) \end{cases}$$

$$\text{bar}(d, W) = 10 \times \operatorname{clamp}_{[1, 9]}(\text{level}(d, W)) \quad (0 \le d \le W), \qquad \text{trapBar}(d, W) = \begin{cases} 0 & (d \le 0) \\ 10 \times (\min(9, \text{level}(d, W)) + 1) & (d > 0) \end{cases}$$

| 실제 거리 $d$ (`W = 350 m`) | 근접 창 판정 | 주 TBT 거리 라벨 (`dist_round=on`) | 주 회전 `bar()` | 옆 트랩 `trapBar()` (인덱스 11) |
|---:|---|---:|---:|---:|
| `950 m` | 창 밖 | `1.0 km` (`>= 950 m` → `0.1 km`) | `0` | `0` |
| `351 m` | 창 밖 | `400 m` (`300..949.9 m` → `100 m`) | `0` | `0` |
| `350 m` | 창 진입 | `400 m` | `90` | `100` |
| `349 m` | 창 안 | `300 m` | `90` | `100` |
| `175 m` | 창 안 | `180 m` (`< 300 m` → `10 m`) | `50` | `60` |
| `1 m` | 창 안 | `0 m` | `10` | `10` |
| `0 m` | 끝점 | 원문 유지 | `10` | `0` |

- **진입 척도 래치(`HOLD`):** 속도 연동 중 정체로 속도가 급감해도 같은 회전(`step`, `type`, `direction`, `icon` 동일, 거리 증가 `<= HOLD_RISE_M 50 m`, 경과 `<= HOLD_MAX_MS 600 s`)에 머무르는 동안 진입 시점의 `heldSpeedWindow`를 유지해 막대가 갑자기 길어지거나 AR이 끊기는 진동을 방지합니다.
- **주 TBT와 HUD 거리 라벨.** 메트릭 거리가 `1,000 m` 이상이면 두 화면 모두 `dist_round`와 관계없이 `0.1 km` 단위로 표시합니다. HUD는 원시 거리로 km 필드(`unit=1`)를 계산해 `4,095 m` 포화를 피합니다. 위 표의 단거리 반올림은 `1,000 m` 미만 주 TBT에만 적용하며, 이 구간과 마일·피트 단위에서 HUD는 순정 분할을 유지합니다. [거리 변환 규칙](technical/system-lifecycle.md#35-주-tbt와-hud의-거리-표시)
- **순정 단속 경고 최우선(`DanpungTrapBar`):** `ZONE` 필드(`{0,1,3,4,5,6,7,9,10,13,17,18,21}` 또는 `warningZone4` 인덱스 `19`)가 활성이면서 순정 `barGraphLevel != 0`이면 즉시 `EV_YIELD`로 양보하며, 단속 구간이지만 순정 막대가 `0`이면 최신 순정 레코드를 복제해 인덱스 11에만 `trapBar`를 합성합니다(`1,000 ms` 갱신 · `3,500 ms` 만료 · 종료 시 최신 순정 레코드 복원).

---

## 3. 좌석 열선·통풍 2단계 결정표 및 AA 공조 고속화 모델

### 3.1 이중 시트 백엔드(`USM` + `BCM+VR`) 통합 상태 코드와 `DCL1` 16비트 `SEAT_CAPS`

현대 V039 `IUSMService`는 4개 좌석 각각에 **옵션 코드(`get*SeatHeat_*Option`)**와 **단일 통합 상태 코드(`get*SeatHeat_*State`)**를 제공합니다([`seats.rs`](../src/d-native/crates/d-core/src/climate/domain/seats.rs), [`ClimateMap.java`](../src/kr-cpclimate/java/kr/danpung/cpc/ClimateMap.java), [`AaClimateMap.java`](../src/kr-cpclimate/java/kr/danpung/cpc/AaClimateMap.java)). `0.9.7-r3`의 `DCore climate`는 `USM` 사양이 하나라도 유효(또는 미판독)하면 `USM` 백엔드를 유지하고, 캐스퍼(`ax1_kr`)처럼 `USM` 사양이 모두 `0` 이하인 차량에서는 `BCM` 시트 사양·상태 및 `VR` 사양을 결합한 **`BCM+VR` 백엔드**(1열 `VR` 단수 명령 주 경로 + 되읽기 불일치 시 `BCM` 4좌석 요청 1회 폴백, 2열 `BCM` 요청)를 선택하며 `climprobe v=1`로 원시 사양과 백엔드를 기록합니다.

| `IUSMService` `option` 값 | 하드웨어 사양 | 열선 raw (`2`=끄기) | 통풍 raw (`2`=끄기) | `SEAT_CAPS` 비트 (`idx=0..3`) |
|---:|---|---|---|---|
| `1` | 2단 열선 전용 | `2, 6(1단), 8(2단)` (`7` 미사용) | 미지원 | `bit (8+idx)` |
| `2` | 3단 열선 전용 | `2, 6(1단), 7(2단), 8(3단)` | 미지원 | `bit (8+idx)`, `bit (12+idx)` |
| `5` | 2단 열선 + 2단 통풍 | `2, 6(1단), 8(2단)` | `2, 3(1단), 5(2단)` (`4` 미사용, `3`단 요청 거부) | `bit idx`, `bit (8+idx)` |
| `6` | 3단 열선 + 3단 통풍 | `2, 6(1단), 7(2단), 8(3단)` | `2, 3(1단), 4(2단), 5(3단)` | `bit idx`, `(4+idx)`, `(8+idx)`, `(12+idx)` |

### 3.2 Android Auto 세션 시작 2단계 시트 결정표

AA 세션 시작 시 `DanpungCarControl.start()`가 `350 ms` 제한 시간으로 `DCore climate`(`DCL1` READ, `LEGACY_JAVA` 폴백 없는 Fail-Closed 단일 서버)를 조회해 좌석별 `ventMask`와 `STEER_MAX`를 결정합니다(`persist.danpung.aa.seat_c`, `0..35 °C`, 기본 **`18 °C`**). 외기 온도는 `IDATCListener.onTemperatureInformation`(`0x1`, `TEMP_NORMAL=0xffff`, `-50..+70 °C`, `100000.0f` 센티넬 거부)에서 수집되어 `AMBIENT_HALF_C` (`0.5 °C` 단위, 미수신 `-9999`)로 전달됩니다.

| 우선순위 | 좌석 통풍 사양 (`SEAT_CAPS`) | 세션 시작 시 활성 상태 | 외기 온도 / 기준 (`aa_seat_c=18 °C`) | AA Hero 선언 속성 (`DanpungCcProto`) | 근거 |
|---|---|---|---|---|---|
| 1단계 (하드웨어) | 통풍 미지원 (`option 1/2`) | 무관 | `28 °C / 18 °C` | **`SEAT_HEAT`** (`356517131`, 2단/3단 동적) | 물리 통풍기 부재 |
| 2단계 (활성 우선) | 통풍 지원 (`option 5/6`) | **열선 1단 활성** | `25 °C / 18 °C` | **`SEAT_HEAT`** (현재 1단 유지) | 켜진 기능 제어권 최우선 |
| 2단계 (활성 우선) | 통풍 지원 (`option 5/6`) | **통풍 2단 활성** | `5 °C / 18 °C` | **`SEAT_VENT`** (`356517139`, 현재 2단 유지) | 켜진 기능 제어권 최우선 |
| 3단계 (외기 비교) | 통풍 지원 (`option 5/6`) | 모두 꺼짐 (`raw=2`) | `17.5 °C / 18 °C` (`35 < 36`) | **`SEAT_HEAT`** (꺼짐) | 외기 `<` 기준 온도 |
| 3단계 (외기 비교) | 통풍 지원 (`option 5/6`) | 모두 꺼짐 (`raw=2`) | `18.0 °C / 18 °C` (`36 >= 36`) | **`SEAT_VENT`** (꺼짐) | 외기 `>=` 기준 온도 |
| 3단계 (보수 폴백) | 통풍 지원 (`option 5/6`) | 모두 꺼짐 (`raw=2`) | 미수신 (`-9999`) / `18 °C` | **`SEAT_HEAT`** (꺼짐) | 외기 불명 시 안전한 열선 기본 |

- **물리 버튼 교차 모드 정합 (`seatStillAllowed` / `ventStillAllowed`):** AA 세션이 열선으로 시작된 뒤 운전자가 물리 버튼으로 통풍(`raw 3..5`)을 켰을 때, AA에서 열선을 누르면 `cur=0`으로 정합해 순정 `HKMC_Climate`처럼 단일 `set*SeatHeat*Step` 호출로 즉시 교차 전환을 허용합니다. 반대로 사용자가 보낸 `expected > 0`이 실제 차량 상태와 어긋나는 stale 경합은 여전히 차단합니다.
- **한국형 V039 공조 경계값:** `isNewTempRange()==true`에서 설정 온도는 `16.5..27.5 °C`(raw `LO=0x01`, `17.0..27.0 °C=6..26`, `HI=0xfe`, 동승석 `getVRClimateStatus(29)`의 부호 확장 `-2.0f → 254f` 보정)이며, 내기순환 해제는 읽기 `0/2`와 달리 쓰기 **`vr(11, 0, 0)`** (`INTAKE_REC_OFF=0`)을 사용합니다.

### 3.3 AA 공조 응답 지연 비교 (순환식 vs 직접 제어 + 병합 모델)

| 조작 시나리오 | 구형 순환식 (`0.9.3` 실측 기준) | `0.9.3-r1 / r2` 직접 제어 모델 (PC 모델 기준) | 핵심 개선 기제 |
|---|---|---|---|
| 앞좌석 열선 3단계 변경 | `~1,440 ms` (최대 3회 순환) | `~100 ~ 150 ms` (~10배 단축) | 순정 직접 제어(`ops 23..26`, 통풍 `28..31`), `AA_HOLD_MS=80`, `WRITE_GAP_MS=100` |
| 일반 공조 단일 탭 (온도/풍량/송풍) | `~510 ms` (고정 400 ms 폴링) | `~100 ~ 150 ms` (~4배 단축) | 직접 송풍(`op 27`), 적응형 확인 폴링(`60/60/80/120/200 ms`), 신선 스냅숏 재사용 |
| 동일 항목 4연속 탭 | `~1,498 ms` + 중간 바운스 | 마지막 탭 뒤 `~120 ~ 200 ms`, 바운스 0회 | 동일 pair 대기 병합(`R_SUPERSEDED=16`), `hasPendingSet` 중간 `0x8005` 억제 후 최종 확정 플러시 |

---

## 4. 화면 기하 · DPI 수학 및 Hero 공조 레이아웃 대조

기준 Gen5W 와이드스크린의 순정 선언은 `1920 × 720 px`, `240 DPI`, `real_density = 167`, `60 fps`, `depth = 3`입니다([`DanpungAaSide.java`](../src/kr-lanes/DanpungAaSide.java)). Android의 논리 밀도 공식 $\text{dp} = \text{px} \times \frac{160}{\text{DPI}}$에 따라 `aa_climate`와 `aa_dpi` 조합별 논리 해상도는 다음과 같이 결정됩니다.

| 설정 조합 (`aa_climate`, `aa_dpi`) | 선언 해상도 (`px`) | `height_margin` | `aaside why` | 논리 크기 (`dp`) | 좌·우 레일 공간 특성 |
|---|---|---:|---:|---|---|
| `off`, `240` (순정 패스스루) | `1920 × 720` | `360` | `1` (`WHY_SETTING`) | `1280.0 × 480.0 dp` | 순정 SDP 100% 바이트 동일 |
| `off`, **`216`** (공조 꺼짐 기본) | `1920 × 720` | `360` | `3` (`WHY_DPI_ONLY`) | `1422.2 × 533.3 dp` | 서비스 13 미선언, 지도·정보량 확장 |
| `on`, `240` | `1920 × 722` | `358` | `4` (`WHY_PHONE_DRAWN`) | `1280.0 × 481.3 dp` | Hero 세로 레일 활성화, 큰 글자·적은 슬롯 |
| `on`, **`216`** (`0.9.5-r5` 기본값, `0.9.3-r2` 도입) | `1920 × 722` | `358` | `4` (`WHY_PHONE_DRAWN`) | **`1422.2 × 534.8 dp`** | **실차 검증 균형점(아이오닉 5 NEEV 기준)**: 가독성 유지 + Hero 공조 레일 여유 확보 |
| `on`, `200` | `1920 × 722` | `358` | `4` (`WHY_PHONE_DRAWN`) | `1536.0 × 577.6 dp` | 더 넓은 지도 + 세로 슬롯 확대 |
| `on`, `180` | `1920 × 722` | `358` | `4` (`WHY_PHONE_DRAWN`) | `1706.7 × 641.8 dp` | 넓은 정보량·슬롯, 작은 글자 |
| `on`, `160` (`0.9.4-r2` 추가) | `1920 × 722` | `358` | `4` (`WHY_PHONE_DRAWN`) | `1920.0 × 722.0 dp` | 1:1 화소 밀도, 최대 슬롯·최소 글자 |

- **왜 `722 px`인가:** `1920×720`에서는 스마트폰 AA의 `compatMode`가 Hero 세로 공조 레일을 숨길 수 있어, `aa_climate=on && aa_version=6.1 && !guarded` 조건에서만 세로 높이를 `722 px`(`height_margin=358`)로 선언합니다. `aa_version=1.6`을 선택하면 `aa_climate`가 강제 비활성화(`serviceId=13` 미등록)되지만 `aa_dpi` 단독 적용(`why=3`)은 유지됩니다. `0.9.4-r1`부터 `realDensity` 조건을 `167` 고정에서 `real > 0`으로 일반화해 **10.25인치 와이드(`1920×720`, `realDensity=200`)**까지 자동 지원합니다.
- **캐스퍼 AX1의 영상 선언과 터치 좌표.** 물리 패널은 `1280×720`(@240 dpi), 순정 GPM `SurfaceView`는 `1200×720`이고 순정 AA 영상 선언은 `800×465`입니다. `0.9.7-r1..r2`에서는 `1200×720` `SurfaceView` 위에 가로 여백 `120`을 둔 `1800×1080`을 협상했으나, **`0.9.7-r3`**에서는 `HKMC_GPM` `MainActivity.az()V` 훅(`DanpungAaSide.fixCompactSurfaceLayout`)으로 `SurfaceView`를 물리 패널 전체인 **`1280×720`(`MATCH_PARENT`)**으로 확장하고, 공조 Hero 활성화 시 여백 `0`의 **`1920×1080` (`16:9`, `1.5×`, `realDensity=276`)** 무크롭 풀스크린 영상을 협상합니다. 논리 레일 크기는 `compactHeroDpi(aa_dpi)`(`1080 / 768` 비례)로 맞추며, 터치 변환은 SDP 등록 좌표 범위와 실측 `SurfaceView` 크기를 분모로 사용합니다. 공조 비활성·협상 실패 때에는 순정 영상 구성을 사용합니다. [구현](../src/kr-lanes/DanpungAaSide.java)
- **통제된 A/B 비교 절차:** 새 차량·스마트폰에서 ① `6.1` 공조 ON vs OFF, ② 공조 OFF에서 `216` vs `240` DPI, ③ 동일 DPI에서 `1.6` vs `6.1`을 **한 변수씩** 변경하고 매번 재연결해 지도 영역·글자 크기·레일 항목 수를 분리 측정합니다.

---

## 5. 무선 AA `ro.protocol.version` 14 vs 15 실험 매트릭스 및 USB Wi-Fi 분류

### 5.1 `HKMC_GPM` `ro.protocol.version` 14 vs 15 전수 대조

국내형 V039 `HKMC_GPM`은 전역적으로 `ro.protocol.version = 14`로 동작하지만, 내부 코드에는 `>= 15` 분기가 혼재되어 있습니다. 모든 `d.bF()I` 분기 지점과 V039 네이티브 라이브러리(`libautoreceiver_infobank.so`, `jni/1.4.1`)의 심볼·가상 함수 테이블을 전수 대조한 결과는 다음과 같습니다.

| `HKMC_GPM` 분기 지점 | 전역 `14` 동작 | 전역 `15`로 올릴 때의 결과 | V039 네이티브(`jni/1.4.1`) 근거 | 단풍 `0.9.5-r5` 결정 |
|---|---|---|---|---|
| **`WirelessExplorer.sendVersionRequestMessage`** | Major/Minor 역전, 5 GHz 채널 목록 누락 | 정방향 Major/Minor + `CHANNELS_5GHZ_ONLY` (`5745`/`5180 MHz`) | 순수 Java/Protobuf RFCOMM 협상 (외부 AP 시 `DanpungExistingAp`가 실제 채널 덮어쓰기) | **선택 채택 (승격)** |
| **`GalReceiver` / `GalConnectionSession` `mAudioSinks_AAC`** (7개 게이트) | PCM 전용 (`ch=4, 5`) | 무선 `AAC-LC` 추가 광고 (`ch=20` 48 kHz 스테레오 미디어, `ch=21` 16 kHz 모노 안내) | `AudioPlayer::onSetup` `codecType==2` → `GalMediaCodec("audio/mp4a-latm")` + `AacPlayThread` **지원 확인** | **선택 채택 (무선 `mode==2` 한정; 유선 PCM 유지)** |
| **`BluetoothEndpoint` / `sink/e/d` BT 인증** | `setPairingConfirmation(true)` 즉시 승인 | `0x8004` 인증 콜백 대기 + 30초 타이머(`0x7530`) 만료 시 `setPairingConfirmation(false)` | `BluetoothEndpoint::routeMessage`가 `0x8004`를 **`-253` 거부**, `_ZTV18BluetoothCallbacks`에 `onAuthenticationResult` **부재**, `nativeSendAuthData` 1인자뿐 → **신규 BT 페어링 100% 실패** | **안전 제외 (`14` 경로 보존)** |
| **`VideoSink` / `GalReceiver.doStop` / TLS·더미 시리얼** | V039 9인자 JNI·925 캡 정상 일치 | JNI 시그니처 불일치, `nativeClearShutdown` 부재, 시계 보정·더미 시리얼 부작용 | V039 `jni/1.4.1` ABI 고정 | **안전 제외 (`ro.protocol.version=14` 전역 유지)** |

- **무선 미디어 크레딧 윈도우([`DanpungAutoProjection.selectAudioFrames`](../src/kr-lanes/DanpungAutoProjection.java)):** `AudioSink.init(IJ)Z`에서 무선 모드(`startMode == 2`)의 미디어 채널(`serviceId == 4` PCM 및 `serviceId == 20` `AAC-LC`, 순정 예산 `>= 24`)에 한해 `[기본]` **`24` 프레임** / `[크게]` **`36` 프레임**을 선택합니다. 음성 안내 채널(`serviceId 5, 21`)은 저지연 `24` 프레임 고정, 유선 AA(`mode == 1`)는 순정 예산을 그대로 유지합니다.

### 5.2 3-Class 범용 USB Wi-Fi 판별 매트릭스

| 분류 | 하드웨어 / 드라이버 조건 | `SystemProbe` 판정 | AP 자격증명 경로 |
|---|---|---|---|
| **Class 1 (`builtin`)** | 비-USB `/sys/class/net/wlan0` 존재 또는 순정 Wi-Fi 모듈 보고 | `BUILTIN_YES` → `BUILTIN_PRESENT` | 순정 Wi-Fi 스택 그대로 사용 |
| **Class 2 (`usb-wlan0`)** | USB `wlan0` 존재 + 외부 `hostapd` 미활성 (예: `jmk-wifi` 등) | `BUILTIN_YES` → `BUILTIN_PRESENT` | 순정 Wi-Fi 스택 그대로 사용 (1초 외부 폴링 중단) |
| **Class 3 (`grt` / `external-usb`)** | `BUILTIN_NO` 3표본·5초 유지 + 독립 `hostapd` 활성 (`uid 0/1010`, `WPA2-PSK CCMP`, USB 무선 sysfs + IPv4 + `STATUS=ENABLED` 또는 `danpung-netlink-ap` `OK`, ACS `channel=0` 주파수 역산) | `TRANSITION (1s)` → `READY` (`3s` 리스) | `ApLease` 메모리 소켓으로 `GPM`/`DiPO`/`Iap2ServerApp`/`PhoneProjection` 및 CarPlay 테마 `StartSession`에 공급 |

---

## 6. 기준 릴리스 검증 지표 및 공개본의 해석 경계

- **재현성 (A/B 독립 빌드 및 17단계 클린룸 엄격 재빌드):** 기준 `0.9.3-r2` 독립 20단계 빌드 2회에서 비교 대상 **55/55 산출물**과 `SHA256SUMS`가 바이트 단위로 일치했으며, 당시 `0.9.5-r5` 역시 **17단계 클린룸 체인(`rebuild.py`)** 엄격 재빌드에서 관리 DEX 호스트 참고 델타 7종 + `files/porter/` 28파일 + `files/native-porter/` 30파일 + 4차종(`NEEV`/`AX1`/`NX4`/`CEEV`) 네이티브 5종 ARM 출력 **`20`개** + 네이티브 3종 소스 플랜 전 산출물 `0 DIFF`(설치 ZIP 내 `.lpd` 0개), 7-DEX `dalvik-verify` `violations=0`, `porter serve` **4차종 `7/7 × 4`** 일치를 달성했습니다.
- **0.9.5-r5 당시 자동 시험 범위:** 공개 호스트·API 18·포팅·네이티브·저장공간 회귀 스위트(`HostCpStandardTest 444/444`, `MediaPopupTest`[`0.9.5-r5` 추가, 통과], `ProviderCoreTest 202/202`, `WirelessSwitchRegressionTest 169/169`, `NavigationMessageTest 254/254`, `HostLegacyLanesTest 41/41`, `HostPhoneKeyTest 14/14`, `SystemProbeExternalTest 12/12`, `IapNativeHealthTest`, `CoreFormatsTest 4/4`, `AaClimateRailTest`, `test_dipo_owner`[31개 스위트], `test_profile 17/17`, `test_dalvik_verify`, `test_modification_rationale_coverage`, `test_smali_mirror_parity`, `test_aa_climate_manager`, `test_native_health`, `test_native_integrity`, `test_cp_bootstrap_guard`, `test_storage_tree`, `test_storage_export`, `test_compare_storage`, `test_carplay_audio_porter`, `test_ev6_codec`, `test_ev6_package_integration`, `test_native_fragment_package`, `test_package_native_asm`, `test_native_asm`, `test_asm_companion`, `test_asm_extensions`, `test_rust_exec`)가 모두 기준 조건을 충족합니다(상세 수치: [`VERIFICATION_KO.md`](VERIFICATION_KO.md)).
- **명시된 잔여 한계 (`sametype33` `31/33` & `0.9.5-r5` 실차 확인 경계):**
  1. 동일 프로토콜 스마트폰 2대 교차 시험 33건 중 **31/33 통과**; 제3의 Android 기기에서 뒤늦은 종료가 도착하는 `AA-3`과 활성 CarPlay 기기를 식별할 수 없는 상태에서 등록을 해제하는 `CP-12` 두 사례는 의도적으로 알려진 한계로 유지합니다.
  2. `[patch.2]` `libiap2session.so`는 `0.9.4-r5`부터 `bin/lp-native-porter` 기반 `iap2-session` (`danpung.iap2_theme_climate_pair_r5`, 설치 ZIP `.lpd` 0개)으로 적용되며, `2026-12-01` 국내형 아이오닉 5(`NEEV`) **`0.9.4-r5`** 실차 로그에서 LivePatch `status=ok`, 마운트 13/13, 권한 팜 4/4, 코덱 검사 Utils/Opus 0/0, 프로세스 크래시·FD 소진 0건, 무선 CarPlay 2세션 테마·공조 승인, 우회전 근접 막대 출력 및 계기판 서비스 읽기가 확인되었습니다(후속 추적: 상세 로그 AP명 마스킹 보강, 일시적 `0 m` 출력 후 복귀 현상, 물리 HUD 매 프레임·통화 음질 단독 판정 불가). 당시 **`0.9.5-r5`**는 국내형 아이오닉 5(`NEEV`)에서 정차 설치·무결성·진단 확인을 마쳤으며, 무선 CarPlay `0.6 s` 화면 이어읽기 유예·`cp.link.*` 단절 요약·CarPlay 안내음 자동 보정·`media_auto_popup`은 실차 주행(수준 ④) 확인이 대기 중입니다([바이너리 근거 대조](technical/stock-changes-evidence.md)).
  3. **`0.9.5-r5`까지의 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`)에서만 수행했으며, 현대 캐스퍼(`AX1`)·투싼 하이브리드(`NX4`)·아이오닉 6(`CEEV`)·구형 EV6 및 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계이며 실차 테스트가 필요합니다.** 아이오닉 5 실차 확인 결과를 다른 차종이나 미명시 Tier 2 차량으로 자동 일반화할 수 없으며, 포팅 시에는 [차량 연결 확인표](CONNECTION_CHECK_KO.md)와 [공개본 검증 결과](VERIFICATION_KO.md)에 따라 단계별 근거를 분리 기록합니다.
