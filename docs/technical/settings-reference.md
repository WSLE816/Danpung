# 단풍 설정과 런타임 속성 사전

<a id="101-r7-시험판의-안내-보정"></a>

## 1.0.1-r7의 안내 보정

[공통 설정 → 안내 보정 (알고리즘 기반)](guidance-filters.md)에서 도착과 터널을 따로 선택합니다. 두 설정은 AA와 CarPlay에 함께 적용합니다. 정식 새 설치는 둘 다 꺼짐, 시험 새 설치는 둘 다 켜짐입니다. AA 필터와 차선은 각각 독립적으로 동작합니다.

| 설정 키 | 영구 속성 | 허용값 | 기본값 복원 |
|---|---|---|---|
| `arrival_hold` | `persist.danpung.arrival` | `on`, `off` | `off` |
| `tunnel_guide` | `persist.danpung.tunnel` | `on`, `off` | `off` |
| `aa_stock_lanes` | `persist.danpung.aa.lanes` | `off`, `on`, `estimate` | `off` |
| `aa_roundabout` | `persist.danpung.aa.circle` | `auto`, `ccw`, `cw` | `auto` |
| `warn_guard` | `persist.danpung.warn.guard` | `on`, `off` | `on` |
| `boot_confirm` | `persist.danpung.boot.confirm` | `on`, `off` | `off` |

[관리 앱의 안내 보정](../USER_GUIDE_KO.md#안내-보정-알고리즘-기반)에는 터널 보정 스위치가 있으며 이동 시간과 출구 대기 시간은 설정하지 않습니다. 기존 `tunnel_guide`를 유지하며 이전 시험 설정의 시간 두 개는 정리합니다. 공통 스위치가 없던 적용본에서는 마지막 프리셋의 터널 사용 여부만 가져옵니다. 일반 도로에서의 AA 수신 공백은 [길안내 필터](guidance-filters.md)에서 다룹니다.

[길안내 필터](guidance-filters.md#작성하고-적용하기)는 별도의 프리셋 파일에 저장합니다. 새 설치와 기본값 복원은 기본 프리셋 2입니다. 업데이트 시 현재 선택을 유지하고 제거 후 재설치하면 사용자가 저장한 프리셋은 남되 필터는 꺼집니다.

관리 앱은 새 기능 창의 **다시 열지 않기**를 누르면 앱 내부 `releases.xml`에 확인한 버전 이름과 코드를 저장합니다. **닫기**는 값을 쓰지 않습니다. 시험판과 정식판을 확인할 수 있으면 구분해서 기록합니다. 서비스 응답을 기다려도 구분할 수 없으면 설치된 관리 앱 버전을 기준으로 동작합니다.

<a id="100-r1-개발판의-차선-설정"></a>

## Android Auto의 차선 설정

순정 차선 안내는 일반·개발 모드에서 제어한다. 공조 설정과 AA 연결 버전에 종속되지 않는다. [차선 표시와 거리의 기준](guidance-rendering.md#stock-lanes)을 참고한다.

| 관리 앱 | 설정 키 | 영구 속성 | 기본값 |
|---|---|---|---|
| Android Auto → 계기판·HUD 차선 안내 | `aa_stock_lanes` | `persist.danpung.aa.lanes` | `off` |

이전 `on`은 순정 차선과 구간 거리만 표시합니다. `estimate`를 선택하면 AA가 추천하지 않는 구간에 회전과 차선 정보를 대조합니다. 판단이 어려우면 순정 색을 유지합니다. 안내가 없으면 기존 나침반과 도로명을 유지합니다.

관리 앱의 `off`, `on`, `estimate`는 각각 속성값 `0`, `1`, `2`에 대응한다. `sys.danpung.lane.stock`은 순정 차선 사용 여부를 GPM에 알린다. 버전, 시동 주기, 경과 시각, 같은 시각 내 순번, 사용 여부를 담는다. 지명과 경로는 포함하지 않으며 2.5초가 지나면 무효다. 기록을 확인할 수 없을 때의 [중계와 진단](guidance-rendering.md#stock-lanes)은 같은 설정을 따른다.

<a id="정식-099-r5-기준"></a>

<a id="정식-100-r4-기준"></a>

## 정식 1.0.1-r7 기준

`1.0.1-r7`의 공개 설정은 30개, 은퇴 키는 22개입니다. `persist.danpung.lane.log` 별칭을 포함해 제거 시 정리하는 영구 속성은 53개입니다. Native 정식판은 새 설치 시 S2(`cp_climate=on`, `cp_theme=on`)를 요청하며 `cp_stability=on`, `dev=off`, `log=off`입니다. 업데이트하면 저장한 공조·테마 선택을 유지합니다. **기본값 복원**을 실행하면 `cp_climate=off`, `cp_theme=off`(S0)가 적용됩니다. [정식판과 시험본 구분](native-dex-porter.md) · [기본값 복원](../../packaging/runtime/files/settings-default.conf) · [설정 계약](../../src/d-native/schema/danpung_contract.toml)

관련 문서 · [정식 설치 설정 적용](../../src/d-native/crates/d-core/src/hooks/install.rs) · [DCore 설정 파서·검증기](../../src/d-native/crates/d-core/src/ctl/settings.rs) · [트랜잭션 저널·이주](../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs) · [제어 트램펄린](../../packaging/runtime/dp-manager/control.sh) · [제거 훅](../../src/d-native/crates/d-core/src/hooks/uninstall.rs) · [패키지 설정 계약](../../tools/package_format.py) · [관리 앱 요청 흐름](manager-operations.md)

---

일반 모드의 **CarPlay 공조 · 테마** 스위치는 `set cp_climate_theme on|off`로 두 값을 한 트랜잭션에서 기록합니다. 개발 모드에서는 두 설정을 따로 바꿀 수 있습니다.

<a id="1-영구-저장되는-24개-공개-설정-키-settingsconf"></a>

<a id="1-영구-저장되는-25개-공개-설정-키-settingsconf"></a>

## 1. 영구 저장되는 30개 공개 설정 키 (`settings.conf`)

저장 파일 위치는 `/data/nemesis/danpung-control/settings.conf`입니다. 표의 기본값은 [일반 설정과 기본값 복원](../../packaging/runtime/files/settings-default.conf) 기준입니다. Native 정식판의 [설정 적용 코드](../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs)는 중단된 저장 작업을 복구한 뒤 `settings.conf`가 없을 때만 공조·테마를 함께 켭니다. 패키지를 제거했다가 다시 설치해도 이 파일이 남아 있으면 저장한 선택을 읽습니다. `DCore ctl`([`settings.rs`](../../src/d-native/crates/d-core/src/ctl/settings.rs))의 `load()`는 가져오기 호환을 위해 `default`, `1`/`0` 불리언·버퍼 별칭도 정규화하지만, 직접 편집하거나 관리 앱(`DCore ctl` / `Bridge.java`)을 통해 설정할 때는 아래 표의 정규 표기(`on`/`off`, `normal`/`large`, 정수/열거/버전 문자열)만 사용합니다.

| # | 설정 키 (`settings.conf`) | 기본값 | 허용 범위 / 값 | 대응 Android 속성 (`persist.danpung.*`) | 속성 저장값 | 보조 파일 / 연동 동작 | 주요 소비자 및 적용 시점 |
|---:|---|---|---|---|---|---|---|
| 1 | `ar_dist_m` | `350` | `50..1000` (10 m 단위) | `persist.danpung.ar.dist` | 숫자 그대로 | — | `DanpungStandard` (`HKMC_GPM`, `HKMC_DiPO`). 고정 근접 안내(AR) 진입 거리(순정 내비 동일). 2초 이내 반영 |
| 2 | `ar_speed` | `off` | `on`, `off` | `persist.danpung.ar.speed` | `1` / `0` | — | `DanpungStandard`. 켜면 2초마다 차속을 읽어 저·고속 두 점 사이를 선형 보간해 AR 진입 거리 계산 |
| 3 | `ar_low_kmh` | `30` | `0..200` (5 km/h 단위) | `persist.danpung.ar.low.kmh` | 숫자 그대로 | — | `DanpungStandard`. 저속 기준점 속도(`ar_low_kmh < ar_high_kmh`여야 보간 활성) |
| 4 | `ar_low_m` | `300` | `50..1000` (10 m 단위) | `persist.danpung.ar.low.m` | 숫자 그대로 | — | `DanpungStandard`. 저속 이하 거리 및 유효 속도를 아직 한 번도 읽지 못했을 때의 폴백 거리 |
| 5 | `ar_high_kmh` | `80` | `0..200` (5 km/h 단위) | `persist.danpung.ar.high.kmh` | 숫자 그대로 | — | `DanpungStandard`. 고속 기준점 속도(이상 구간은 `ar_high_m` 고정) |
| 6 | `ar_high_m` | `1000` | `50..1000` (10 m 단위) | `persist.danpung.ar.high.m` | 숫자 그대로 | — | `DanpungStandard`. 고속 기준점 거리(보간 후 10 m 단위 반올림) |
| 7 | `dist_round` | `off` | `on`, `off` | `persist.danpung.dist.round` | `1` / `0` | — | `DanpungStandard`. 큰 회전 안내의 표시 거리만 순정 내비처럼 반올림(1 km↑ 0.1 km, 300~900 m 100 m, 300 m↓ 10 m). AR 진입·막대 계산용 실제 거리는 보존 |
| 8 | `log` | `off` | `on`, `off` | `persist.danpung.log` + `persist.danpung.lane.log` | `1` / `0` | `reconcile`로 `dp-logd` 시작/중지 + 기록 중 `LL_IAP2_PROPS=t`, 수동 기록 또는 개발 모드에서 `aaraw.on` | `dp-logd` (`DCore logd supervise`), 런타임 진단 훅. 기록이 켜진 동안 기본 필터(`BasicFilter`)와 상세 진단(`DetailFilter`, 마스킹 적용)이 항상 함께 작동. 구형 `persist.danpung.lane.log` 별칭 허용 |
| 9 | `aa_version` | `6.1` | `1.6`, `6.1` | `persist.danpung.aa.version` | `1.6` / `6.1` | `/data/nemesis/danpung-control/aa_version` (`6.1` 기록, `1.6` 시 삭제; 0644) | `libautoreceiver_infobank.so` 및 `HKMC_GPM`. 다음 AA 연결부터 적용. `1.6` 선택 시 `aa_climate`를 자동으로 `off`로 강제 전환 |
| 10 | `switch_autoplay` | `on` | `on`, `off` | `persist.danpung.switch.autoplay` | `1` / `0` | — | `DanpungAutoProjection` (`HKMC_GPM`), `DanpungProjectionOwner` (`HKMC_DiPO`). 즉시 적용. 연결·전환 완료 후 미재생 상태에서만 비토글 재생 명령 송신(후진·통화·화면 꺼짐·종료 중 보호) |
| 11 | `aa_climate` | `on` | `on`, `off` | `persist.danpung.aa.climate` | `1` / `0` | 변경 시 `danpung-cc-guard` 및 `sys.danpung.cc.guard` 초기화 | `DanpungCarControl`, `DCore climate`, `DipoBinderPort`. `aa_version=6.1` 전용(1.6에서 활성화 거부). 다음 AA 연결에서 `serviceId=13` 선언 |
| 12 | `aa_seat_c` | `18` | `0..35` (°C, 정수) | `persist.danpung.aa.seat_c` | 숫자 그대로 | — | `DanpungCarControl.start()` (`HKMC_GPM`). 다음 AA 세션 시작 시 꺼진 통풍 지원 좌석의 표시 항목 결정 기준(외기 ≥ `aa_seat_c` 통풍, < `aa_seat_c` 열선). 시트를 직접 켜지 않음 |
| 13 | `aa_dpi` | `216` | `240`, `216`, `200`, `180`, `160` | `persist.danpung.aa.dpi` | 숫자 그대로 | 1회 마이그레이션 마커 `dpi216.migrated` | `DanpungAaSide` (`HKMC_GPM`). 와이드(`1920×722` 공조 ON / `1920×720` 공조 OFF) 및 캐스퍼 컴팩트(`1920×1080` 공조 ON / `800×465` 공조 OFF) 구성에서 다음 AA 연결부터 독립 적용 |
| 14 | `aa_buffer` | `normal` | `normal`, `large` | `persist.danpung.aa.buffer` | `0` / `1` | — | `DanpungAutoProjection` (`HKMC_GPM`). 무선 AA 미디어 채널(`serviceId=4` PCM / `serviceId=20` AAC-LC)의 `nativeSetMaxUnackedFrames` 상한 선택(`normal`=순정값 24 유지, `large`=36). 유선 AA 및 음성 안내(`21`)는 항상 순정 유지 |
| 15 | `cp_climate` | `off` | `on`, `off` | `persist.danpung.cp.climate` | `1` / `0` | `cpclimate.on` | 무선 CarPlay 표준 공조를 허용합니다. `off`는 다음 연결에서 순정 모드 S0을 선택합니다. |
| 16 | `cp_keepbt` | `off` | `on`, `off` | `persist.danpung.cp.keepbt` | `1` / `0` | `keepbt0.migrated` | `DanpungProjectionOwner`가 다음 무선 CarPlay 연결 시 순정 블루투스 정리 여부를 결정합니다. |
| 17 | `media_auto_popup` | `off` | `off`, `on` | `persist.danpung.media.autopopup` | `0` / `1` | — | `DanpungMediaPopup` (`HKMC_GPM`, `HKMC_DiPO`). 즉시 적용. 현재 곡의 종료와 제목 변경·이전 곡 실제 되감기를 판정해 계기판/HUD 곡명 팝업 요청 |
| 18 | `cp_appearance` | `auto` | `auto`, `light`, `dark` | `persist.danpung.cp.appearance` | 문자열 그대로 | 공통 설정 → 화면 테마 | 자동 모드는 [순정 화면 설정과 조명 상태](climate-theme.md#차량-조명에-따른-테마-전환)를 확인합니다. 휴대전화 지도 앱의 별도 테마 설정도 확인하세요. |
| 19 | `cp_theme` | `off` | `on`, `off` | `persist.danpung.cp.theme` | `1` / `0` | `cptheme.on` | 공조가 승인된 무선 세션에서 `off`는 표준 외관·배경화면(S1), `on`은 전체 VSPI 테마(S2)를 선택합니다. 유선·미준비·표준 가드에서는 S0, 테마 가드에서는 최대 S1입니다. |
| 20 | `cp_scale` | `100` | `85`, `92`, `100`, `108`, `115` | `persist.danpung.cp.scale` | 숫자 그대로 | `dcp-geometry` 짝수 픽셀 배율 | `libDCarPlay.so` (`d-danpung-cp` / `dcp-geometry`). 다음 무선 CarPlay 연결 시 `/info` 화면 UI 배율(%) 조정(`100` 순정 배율, `<100` 더 넓은 지도·UI 축소, `>100` 큰 글자·UI 확대) |
| 21 | `cp_dock` | `auto` | `auto`, `bottom`, `left` | `persist.danpung.cp.dock` | 문자열 그대로 | `viewAreaStatusBarEdge` 선택 | `libDCarPlay.so` (`d-danpung-cp`). 다음 무선 CarPlay 연결 시 독·상태바 가장자리 선택(`auto` 모드별 기본값, `bottom` 하단 독·공조 온도 바 표시, `left` 좌측 세로 독·세로 지도 확장) |
| 22 | `cp_fps` | `60` | `60`, `30` | `persist.danpung.cp.fps` | 숫자 그대로 | `/info` `maxFPS` 상한 | `libDCarPlay.so` (`d-danpung-cp` / `dcp-info`). 다음 무선 CarPlay 연결 시 최대 영상 프레임레이트(`60` 부드러움 기본, `30` 발열·무선 대역폭 안정성 우선) |
| 23 | `cp_nav_db` | `0` | `0`, `3`, `6`, `9`, `12` | `persist.danpung.cp.nav.db` | 숫자 그대로 | 101번 안내음 PCM 감쇄(dB) | `libDCarPlay.so` / CarPlay 101번 보조 안내음 경로(`d-danpung-cp`). 내비 안내음 볼륨을 `0 dB`(보정 없음) 또는 `-3/-6/-9/-12 dB` 감쇄 |
| 24 | `cp_stability` | `on` | `on`, `off` | `persist.danpung.cp.stab` | `1` / `0` | CarPlay → 무선 연결 안정화 | [확인된 9개 펌웨어·활성 모델 조합](../../src/d-native/crates/d-common/src/lib.rs)에서 다음 무선 CarPlay 연결부터 적용 |
| 25 | `aa_stock_lanes` | `off` | `off`, `on`, `estimate` | `persist.danpung.aa.lanes` | `0` / `1` / `2` | Android Auto → 계기판·HUD 차선 안내 | [순정 차선과 거리 또는 추천 추정](guidance-rendering.md#stock-lanes) |
| 26 | `aa_roundabout` | `auto` | `auto`, `cw`, `ccw` | `persist.danpung.aa.circle` | 설정값 그대로 | Android Auto → 회전교차로 | 자동은 AA의 방향을 우선하고 누락 시 차량 기준을 사용 |
| 27 | `warn_guard` | `on` | `on`, `off` | `persist.danpung.warn.guard` | `1` / `0` | 공통 설정 | 순정 단속 경고 거리 막대 우선 |
| 28 | `arrival_hold` | `off` | `on`, `off` | `persist.danpung.arrival` | `1` / `0` | 공통 설정 → 안내 보정 | AA·CarPlay 목적지 부근 안내 종료 처리 |
| 29 | `tunnel_guide` | `off` | `on`, `off` | `persist.danpung.tunnel` | `1` / `0` | 공통 설정 → 안내 보정 | AA·CarPlay 순정 터널 진입·이탈과 차속 |
| 30 | `boot_confirm` | `off` | `on`, `off` | `persist.danpung.boot.confirm` | `1` / `0` | 공통 설정 | 주차·정차와 순정 창이 확인된 때만 시동 안내 자동 확인 |

**무선 연결 안정화**는 일반 모드와 개발 모드에서 모두 설정할 수 있습니다. 공조·테마와 독립적이며, `off`로 바꾸면 재부팅·개발 모드 종료·업데이트 후에도 유지됩니다. 기본값을 복원하거나 이전 버전에 설정 키가 없으면 `on`으로 시작합니다. [패키지를 일반 제거](../../src/d-native/crates/d-core/src/hooks/uninstall.rs)할 때는 Android 속성을 정리하고 `settings.conf`와 정상 프리셋은 보존합니다. 재설치 시 저장된 `off` 값도 복원합니다. [네이티브 연결 처리](../../src/d-native/crates/d-carplay/src/arm/link.rs)는 차량과 무선 세션을 확인한 뒤 [`initial_tcp`](../../src/d-native/crates/d-carplay/src/policy.rs)에서 속성 값이 정확히 `0`일 때만 해당 동작을 끕니다. [관리 앱 설정](../USER_GUIDE_KO.md) · [차량과 펌웨어 확인](../../README.md#지원-차량)

---

<a id="2-상시-내장-정책-3개와-정리-대상-16개-은퇴-키-총-19개"></a>

## 2. 상시 내장 정책 3개와 정리 대상 19개 (은퇴 키 총 22개)

`[settings.retired]` 계약은 **22개**의 이전 설정 이름을 받아들입니다. 이 가운데 상시 동작 3개는 속성 `1`(32바이트 이름 `persist.danpung.switch.autoenter`는 런타임 기본 `1` 내장 및 파일 부재 정리 전용)을 유지하고 나머지 **19개**(`0.9.7-r3`에서 은퇴한 `detail_log` 포함)의 속성은 비우고 `/data/property/*` 잔여 파일을 제거합니다. `cp_theme`와 `cp_keepbt`는 현행 공개 설정입니다.

### 2.1 상시 내장 ON 정책 (3개 — 항상 활성)

`DCore` 설정 트랜잭션([`transaction.rs`](../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs))과 런타임 소비자는 아래 3개 정책을 항상 활성 경로로 고정합니다.

| 은퇴 키 | Android 속성 | 강제 값 | 내장된 동작 |
|---|---|---|---|
| `cp_lanes` | `persist.danpung.cp.lanes` | `1` | CarPlay 내비게이션 추천 차선(iAP2 Route Guidance Lane Guidance) 요청 항상 활성 |
| `switch_keep` | `persist.danpung.switch.keep` | `1` | 듀얼폰 기기 전환 시 기존 세션 간섭 억제·매끄러운 화면 정리 항상 활성 |
| `switch_autoenter` | `persist.danpung.switch.autoenter` | 내장 `true` (파일 정리) | 무선 CarPlay/AA 연결·전환 완료 후 프로젝션 화면 자동 진입(후진·통화·화면 꺼짐 보호 포함) 항상 활성 (32바이트 구 속성명은 파일 부재 확인·정리 전용) |

<a id="22-완전-은퇴-키-16개--빈-값--및-속성-파일-정리"></a>

### 2.2 완전 은퇴 키 (19개 — 빈 값 `""` 및 속성 파일 정리)

설치·적용 시 `DCore` 설정 트랜잭션이 아래 19개 속성을 비우고 `/data/property/persist.danpung.*` 파일을 삭제하며, 제거 시 `DCore hook preun`([`uninstall.rs`](../../src/d-native/crates/d-core/src/hooks/uninstall.rs))이 전체 영구 속성을 정리합니다.

| 은퇴 키 | Android 속성 | 은퇴 사유 / 대체 경로 |
|---|---|---|
| `detail_log` | `persist.danpung.detail.log` | `0.9.7-r3`부터 기록 중 상세 필터와 iAP2 진단을 함께 사용합니다. Android Auto 원본 수집은 수동 기록 또는 개발 모드에서만 요청합니다. |
| `lane_source` | `persist.danpung.lane.src` | 기존 소스 선택 기능을 제거했습니다. Android Auto의 순정 차선 대체 표시는 별도 설정 `aa_stock_lanes`로 제어합니다. |
| `lane_highlight` | `persist.danpung.lane.hl` | 명시적 방향 추천만 강조하는 표준 정책 고정 |
| `lane_mode` | `persist.danpung.lane.mode` | 통합 표준 차선 프레임 인코더로 일원화 |
| `lane_distance` | `persist.danpung.lane.dist` | `dist_round` + `ar_dist_m`로 대체 |
| `lane_gauge` | `persist.danpung.lane.gauge` | 투시 AR 세로 막대 표준 로직 고정 |
| `lane_dim` | `persist.danpung.lane.dim` | 순정 계기판 표시 정책으로 정리 |
| `lane_gate_m` | `persist.danpung.lane.gate` | `ar_dist_m` 및 속도 연동(`ar_speed`)으로 대체 |
| `turn_split` | `persist.danpung.turn.split` | `DanpungNavBridge` 표준 회전 분리 로직 고정 |
| `owner_r4bridge` | `persist.danpung.owner.r4bridge` | 소유권 기반 단일 브리지 아키텍처 고정 |
| `tbt_standard` | `persist.danpung.tbt.standard` | 표준 AA/CP TBT 변환 고정 |
| `cp_vehicle` | `persist.danpung.cp.vehicle` | 설정을 정리하고 활성 CarPlay 모드의 정책을 따릅니다. |
| `cp_rear_defrost` | `persist.danpung.cp.reardefrost` | `cp_climate`에 통합(구형 파일에 존재 시 `LS_PRE_R6` 감지 → `cp_climate=on` 1회 승격) |
| `delete_aa` | `persist.danpung.delete.aa` | AA 프로젝션 삭제 우회 옵션 폐지 |
| `bt_relisten` | `persist.danpung.bt.relisten` | `Bluetooth.apk` 대칭 연결 제어 및 SPP 리스너 안정화로 통합 |
| `cp_nav_audio` | `persist.danpung.cp.navaudio` | 시험용 안내음 모드 은퇴(`0.9.5-r5`). 업데이트·제거 시 속성과 구형 `cp_nav_audio` 모드 파일을 정리하며 네이티브 재생기는 이를 읽지 않음 |
| `always_lanes` | `persist.danpung.lanes.always` | 1.0.0-r0 시험 설정을 제거했습니다. 안내가 없으면 나침반의 순정 표시를 유지합니다. |
| `tunnel_max_s` | `persist.danpung.tunnel.max` | 이동 시간 상한 폐지. 순정 터널 진입과 출구 상태 사용 |
| `tunnel_exit_s` | `persist.danpung.tunnel.exit` | 출구 대기 시간 폐지. 유효한 출구 신호에서 차속 계산 종료 |

<a id="23-업그레이드-시-테마-선택과-44개-정리-속성"></a>

### 2.3 업그레이드 시 테마 선택과 53개 정리 속성

`settings.conf`에 유효한 `cp_theme` 행이 있으면 그 값을 우선합니다. 이전 버전에서 이 키가 없고 기존 설정이 남아 있으면 `DCore` 설정 로더([`settings.rs`](../../src/d-native/crates/d-core/src/ctl/settings.rs))와 트랜잭션 커밋([`transaction.rs`](../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs))이 이전 `cp_climate` 선택을 이어받습니다. 설치가 성공하면 `cptheme1.migrated`를 기록합니다. `1.0.1-r7` Native 정식판의 새 설치 프리셋은 `cp_theme=on`이며 일반 기본값은 `off`입니다. [이주 및 커밋 처리](../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs)

공개 속성 **30개**, 숨김 별칭용 `persist.danpung.lane.log` **1개**, 은퇴 속성 **22개**(`detail_log` 포함)를 합해 정리 대상 영구 속성은 **53개**입니다. `package_format.py`와 `DCore` 계약 테스트가 정리 목록의 집합과 개수를 고정 검증합니다.

---

## 3. 업그레이드 마이그레이션 규칙 및 1회 전환 마커

`0.8.0-r6c` 또는 `0.9.3-r2` 등 이전 버전에서 `0.9.4-r1` 이후로 올라올 때 기존 사용자의 설정 파일(`settings.conf`)이 깨지지 않도록 `settings.sh`와 `control.sh`가 다음 6가지 자동 마이그레이션을 수행합니다.

1. **`216` DPI 1회 자동 전환 마커 (`/data/nemesis/danpung-control/dpi216.migrated`):**
   - `settings.sh`는 `LS_DPI216_FLAG=/data/nemesis/danpung-control/dpi216.migrated` 파일이 존재하지 않으면 **최초 1회 마이그레이션**(`_dpi_migrate=1`)을 수행합니다.
   - 이 경우 기존 `settings.conf`에 `aa_dpi=240`이 들어 있더라도 `persist.danpung.aa.dpi=216`을 적용하고, `ls_rewrite_dpi216()`로 `settings.conf`의 `aa_dpi` 줄을 `aa_dpi=216`으로 원자적 재작성(기존 파일에 없으면 끝에 추가)한 뒤, 속성과 파일 갱신이 모두 성공했을 때만 마커 파일(`v=1`, 권한 `0644`)을 생성합니다.
   - **제거 후 재설치 보존:** `preun.sh`는 실제 `Uninstall` 시에도 `settings.conf`와 함께 **`dpi216.migrated`를 의도적으로 보존**합니다. 덕분에 업그레이드 이후 사용자가 일부러 `240`이나 `180`으로 다시 바꾼 값은 재부팅·차기 업데이트·제거 후 재설치 뒤에도 덮어쓰이지 않습니다.
2. **`cp_keepbt=off` 1회 강제 전환 마커 (`/data/nemesis/danpung-control/keepbt0.migrated`):**
   - `0.9.3-r2`에서 `persist.danpung.cp.keepbt=1`이 강제되어 있었거나 구형 `settings.conf`에 `cp_keepbt=on`이 남아 있던 환경에서 업그레이드할 때 iPhone 통화 음성·마이크가 무음·먹통이 되는 문제를 원천 차단하기 위해, `LS_KEEPBT0_FLAG=/data/nemesis/danpung-control/keepbt0.migrated`가 존재하지 않으면 `settings.sh:ls_apply()`가 **최초 1회 강제 `off` 마이그레이션**(`_keepbt_migrate=1`)을 수행합니다.
   - 이 경우 기존 `settings.conf`에 `cp_keepbt=on`이 있거나 `persist.danpung.cp.keepbt=1`이 설정되어 있더라도 `persist.danpung.cp.keepbt=0`을 적용하고 `ls_rewrite_keepbt0()`로 `settings.conf`를 `cp_keepbt=off`로 원자적 재작성(없으면 끝에 추가)한 뒤, 속성과 파일 갱신이 모두 성공했을 때만 마커 파일(`v=1`, 권한 `0644`)을 생성합니다. `control.sh:conf_load()`도 마커 부재 시 구형 `cp_keepbt=on`을 `off`로 로드하고, 사용자가 관리 앱에서 `set cp_keepbt on|off` 또는 `defaults`를 성공적으로 완료하면 `keepbt0_flag_mark()`가 마커를 남겨 이후 재부팅·업데이트에서 사용자의 명시적 선택을 보존합니다.
   - **제거 후 재설치 보존:** `preun.sh`는 실제 `Uninstall` 시에도 `settings.conf`, `dpi216.migrated`와 함께 **`keepbt0.migrated`를 의도적으로 보존**합니다.
3. **구형 `aa_version` 중간 값 자동 승격:** `settings.conf`에 과거 테스트용 중간 값(`1.7`, `2.0`, `3.0`, `4.3`, `4.5`, `5.0`, `5.1`, `6.0`)이 있으면 `settings.sh` (`install` 모드)와 `control.sh` (`conf_load`)가 자동으로 `6.1`로 마이그레이션합니다(`MIGRATED_VERSION`). `1.6`은 순정 폴백으로 그대로 존중하며, 이 경우 `aa_climate`를 `off`로 맞춥니다.
4. **구형 `cp_rear_defrost` 승격 (`LS_PRE_R6`):** `0.8.0-r6` 이전 설정 파일에 `cp_rear_defrost`가 포함되어 있었다면 뒷유리 열선 통합에 맞춰 `cp_climate=on`으로 1회 승격합니다.
5. **`lane_log` 숨김 별칭:** 과거 `lane_log` 키만 있고 `log`가 없는 설정 파일은 `lane_log` 값을 `log`로 이어받습니다(`MIGRATED_ALIAS`). 두 키가 모두 있으면 `log`가 우선합니다.
6. **설치 시 개발 상태·구형 시험 파일 정리 및 공조 배치·프리셋 보존:** [설치 후크](../../src/d-native/crates/d-core/src/hooks/install.rs)는 유효한 사용자 `cc.layout`(프리셋 `1..7` 또는 `v2:<fanMode>:<leftCsv>:<rightCsv>`), `cpcc.layout`(`v1:<mask>`), 사용자 프리셋 `cc.preset.[1-3]`·`cpcc.preset.[1-3]`을 업데이트 시 보존하며(심볼릭 링크만 제거; `[기본값 복원]`은 활성 배치 `cc.layout`·`cpcc.layout`만 기본값으로 초기화하고 사용자 프리셋 `1..3`은 유지), 구형 시험 파일 `cp_nav_audio`와 현재 설치된 `BUILD`와 일치하지 않는 이전 빌드의 `dev.mode` 파일은 자동 삭제합니다.

### 3.1 `/data/nemesis/danpung-control/` 파일 배치와 `DCore` 설정 파서 제약

`DCore`의 [`settings.rs`](../../src/d-native/crates/d-core/src/ctl/settings.rs) `load()`는 설정 파일을 셸로 실행하지 않고 순수 데이터로 파싱하며, **최대 300줄 · 총 16,384바이트 · 행당 200자 · UTF-8/ASCII 정규화** 상한을 강제합니다. 1행의 UTF-8 BOM, `\r`(CRLF), 주석은 안전하게 무시하고, 같은 키가 중복되면 뒤에 나온 유효 값이 앞 값을 덮어씁니다. 파일이 정규 파일이 아니거나 상한을 넘기면 오류를 반환합니다. 설치 시(`install_settings`)에는 기본값 30개로 안전 폴백하지만, 관리 앱 편집(`DCore ctl set`)에서는 기존 파일이 존재하는 한 읽기·파싱 실패 시 어떠한 속성 변경이나 파일 덮어쓰기 없이 즉시 거부합니다.

| 파일 (`/data/nemesis/danpung-control/`) | 권한 | 기록 주체 | 소비 주체 | 실제 `Uninstall` 시 처리 |
|---|---:|---|---|---|
| `settings.conf` | `0644` | `DCore ctl` / `DCore hook post` | `DCore ctl` / `DCore logd` | **보존** (재설치 시 사용자 설정 유지) |
| `dpi216.migrated` | `0644` | `DCore` `transaction::install` | `DCore` `transaction::install` | **보존** (재설치 시 사용자 DPI 선택 유지) |
| `keepbt0.migrated` | `0644` | `DCore` `transaction` | `DCore` `settings::load` / `transaction` | **보존** (재설치 시 사용자의 `cp_keepbt` 선택 유지) |
| `cptheme1.migrated` | `0644` | `DCore` `transaction` | `DCore` `settings::load` / `transaction` | **보존** (재설치 시 공조와 분리한 `cp_theme` 선택의 이주 상태 유지) |
| `aa_version` | `0644` | `DCore` `settings` / `transaction` | `libautoreceiver_infobank.so` (`6.1` 시 존재, `1.6` 시 부재) | 삭제 (`DCore hook preun`) |
| `cpclimate.on` / `cptheme.on` | `0644` | `DCore` `transaction` | `HKMC_DiPO` (`cp_climate`와 `cp_theme` 각각의 선택) | 삭제 후 DiPO 런타임 파일 정리 |
| `aaraw.on` | `0644` | `DCore logd supervise` (기록 실행 중 수동 세션 또는 개발 모드) | 네이티브 AA 원시 탭 | 삭제 |
| `cp_nav_audio` | — | 구형 시험 빌드 잔여 파일 | 없음(`0.9.5-r5` 은퇴) | 삭제 (`DCore` `transaction` / `hook preun`) |
| `cc.layout` | `0644` | `DCore ctl cc-layout` | `DanpungCarControl` (`HKMC_GPM`, 배포판·개발 공통 `1..7` 또는 `v2:...`) | **보존** (재설치 시 사용자 AA 공조 배치 유지; 심볼릭 링크만 제거) |
| `cpcc.layout` | `0644` | `DCore ctl cpcc-layout` | `libDCarPlay.so` / `CarPlayPolicy` (`HKMC_DiPO`, `v1:<decimal>`) | **보존** (재설치 시 사용자 CarPlay 공조 배치 유지; 심볼릭 링크만 제거) |
| `cc.preset.[1-3]` / `cpcc.preset.[1-3]` | `0644` | `DCore ctl *-preset-*` | `MainActivity` / `DCore ctl` (AA·CarPlay 내 프리셋 `1..3`) | **보존** (재설치 및 `[기본값 복원]` 시 유지; 심볼릭 링크만 제거) |
| `d_climate.probe` | `0600` | `DCore climate` (`climprobe v=1`) | `DCore ctl` (`diag health` / `sysinfo.txt`) | 삭제 |
| `dev.mode` / `settings.txn*` | `0600` | `DCore ctl` / `DCore hook post` | 개발 모드 · 설정 트랜잭션 복구 | 삭제 |
| `adb.saved` | `0600` | `DCore hook post` (속성 변경 전 원자 기록) | `DCore hook preun` (`port` → `enable` 순 복원 확인 후 삭제) | 복원 확인 후 삭제 (실패 시 보존) |

---

## 4. 런타임 상태 속성과 LivePatch 시스템 속성

일반 제거 시 [`DCore hook preun`](../../src/d-native/crates/d-core/src/hooks/uninstall.rs)은 `SYSTEM_PROPS`의 휘발성 속성 31개를 비우고 `DCore hook postun`은 세대 표식 `sys.danpung.native.gen`을 정리합니다. `sys.danpung.cpstd.guard`는 표준 모드 가드, `sys.danpung.d.carplay`는 바인딩 상태, `sys.danpung.d.climate`는 공조 권한자, `sys.danpung.doff_cleared`는 안전 모드 공통 차단의 해제를 나타냅니다. [제거 전 훅](../../packaging/runtime/scripts/preun.sh) · [제거 후 훅](../../packaging/runtime/scripts/postun.sh)

| 속성 (`sys.danpung.*`) | 기록 주체 | 주요 소비자 | 값 형식 및 역할 |
|---|---|---|---|
| `sys.danpung.aa` | `HKMC_GPM` | `PhoneProjection` / 진단 | 현재 Android Auto 프로젝션 활성·상태 요약 |
| `sys.danpung.cp` | `HKMC_DiPO` | `PhoneProjection` / 진단 | 현재 CarPlay 프로젝션 활성·상태 요약 |
| `sys.danpung.main` | `HKMC_GPM` / `HKMC_DiPO` | 계기판 주 안내 소유자 게이트 | 현재 계기판 주 회전 안내(TBT) 소유 세션 표식 |
| `sys.danpung.ar.aa` | `DanpungStandard` (`HKMC_GPM`) | `control.sh:ar_live()` | `v1;<uptime>;<mode 1\|2>;<kmh>;<win_m>` (최근 6초 이내 유효, 관리 앱에 실시간 속도·전환 거리 표시) |
| `sys.danpung.ar.cp` | `DanpungStandard` (`HKMC_DiPO`) | `control.sh:ar_live()` | CarPlay 측 속도 연동 AR 상태(`sys.danpung.ar.aa`와 동일 형식) |
| `sys.danpung.aaclimate` | `DanpungCarControl` (`HKMC_GPM`) | `control.sh:aa_climate_state()` → `StatusModel` | `v2;<state 0..4>;<fails>;<last 0..3>;<lOk>;<lRef>;<tx5>;<rx1>;<dipo>;<layout>` (채널 13 선언·구독·송신·차량연동 실시간 상태) |
| `sys.danpung.cc.guard` | `DanpungCarControl` (`HKMC_GPM`) | `control.sh` | `1`이면 이번 시동 AA 공조 보호 중지 상태(`set aa_climate` 또는 `defaults` 시 초기화) |
| `sys.danpung.cc.pause` | `DCore ctl` | `DanpungAaSide` | 최대 180초 안에 다음 AA 연결에서 공조를 일시 중지할 수 있는 기한입니다. 저장한 배치를 유지합니다. |
| `sys.danpung.lane.stock` | 순정 내비 프로세스의 단풍 코드 | GPM | [순정 차선 사용 여부](guidance-rendering.md#stock-lanes). 기록 실패 시 GPM 수신기로 중계합니다. |
| `sys.danpung.maptheme` | 순정 내비 프로세스의 단풍 코드 또는 PhoneProjection | GPM·DiPO | [지도 주야간 상태](climate-theme.md#차량-조명에-따른-테마-전환). 이번 시동의 유효한 관측값만 첫 자동 판정에 사용합니다. |
| `sys.danpung.cp.stopping` | `DanpungProjectionOwner` (`HKMC_DiPO`) | `DanpungPendingSwitch` (`PhoneProjection`) | `1`이면 `DipoService` 대체 정지(`0x1c` `STOP_DIPO`) 진행 중 장벽(250 ms × 3회 대기) |
| `sys.danpung.cpc.guard` | `HKMC_DiPO` | `control.sh:cp_climate_state()` | `1`이면 10분 내 DiPO 2회 재시작 감지로 CarPlay 공조 보호 중지 |
| `sys.danpung.cptheme` | `HKMC_DiPO` | `control.sh:cp_theme_state()` | `v1;<att>;<st>;<why>;...` (CarPlay 테마 5단계 상태: `off`, `wait_first`, `preparing`, `ready`, `guarded`) |
| `sys.danpung.cptheme.guard` | `HKMC_DiPO` | `CarPlayPolicy` 및 관리 진단 | 테마를 보류해 준비된 무선 세션의 상한을 S1으로 낮춥니다. 별도 `sys.danpung.cpstd.guard`는 S0으로 낮춥니다. |
| `sys.danpung.cpretry` | `control.sh:do_cp_theme_retry()` / `HKMC_DiPO` | `HKMC_DiPO` / `control.sh` | `q<uptime>` 요청 → `done` 완료 응답 (`cp-theme-retry`로 재부팅 없이 CarPlay 테마·공조 보호 가드 재시도 해제) |
| `sys.danpung.themegate` | `HKMC_DiPO` | `write_sysinfo` / 진단 | CarPlay 테마 게이트 통과·거절 사유 스냅숏 |
| `sys.danpung.cpsess` / `sys.danpung.cpsess0` | `HKMC_DiPO` | `write_sysinfo` / 진단 | 현재(및 직전 `0`) CarPlay 세션 생명주기·연결 지속 시간·가드 진단 요약 |
| `sys.danpung.cplayout` / `sys.danpung.cplayout0` | `HKMC_DiPO` | `write_sysinfo` / 진단 | 현재(및 직전 `0`) CarPlay 테마 패널·화면 해상도·SETUP 오퍼·스트림 비트맵 진단 |
| `sys.danpung.cpreq` / `sys.danpung.cpreq0` | `HKMC_DiPO` | `write_sysinfo` / 진단 | 현재(및 직전 `0`) CarPlay 공조 요청 송수신 카운터 요약 |
| `sys.danpung.grt.ap` | `dp-usbwifi-provider` | `DanpungExistingAp` (`GPM`/`PhoneProjection`/`Iap2ServerApp`/`DiPO`), `control.sh:wifi_backend()` | `1;<status>;<epoch>;<generation>;<expires>` (최대 91자 외부 USB AP 발견·만료 표식; 채널·주파수·SSID·PSK·BSSID는 속성에 기록하지 않고 `kr.danpung.grt.usbwifi.v1` 로컬 소켓으로만 전달) |
| `sys.danpung.ppswitch` | `DanpungPendingSwitch` (`PhoneProjection`) | `write_sysinfo` / 진단 | `v2;활동번호;활동시각;선택번호;선택시각;선택대상` (부팅 후 밀리초, 대상 0=없음·1=CarPlay·2=AA; 재시도는 선택 시각·방향 보존) |
| `sys.danpung.cpappear` | DiPO 외관 워커 | 관리 앱 진단 | `v1;policy;carNight;eff;setting;pushes` 형식의 현재 정책, 차량 신호, 실효 모드, LIVI 설정 및 적용 횟수 |
| `sys.danpung.cpappear.set` | 벤치 시험 | 외관 워커 | 빈 값은 정책 기본 매핑. `0`, `1`, `2`는 전송할 LIVI 설정값만 재정의 |
| `sys.danpung.navpcm` | CarPlay 오디오 출력 관측 | `control.sh` | 안내 PCM 출력의 협상·재시도 상태. Core의 `danpung-nav-audio v=3` 로그에는 101번 스트림의 초기 목표와 부족·유예 횟수를 별도로 기록 |
| `sys.danpung.hub` | [`DCore` 무선 상태 조정](../../src/d-native/crates/d-core/src/hub.rs) | [`libDWireless.so`](../../src/d-native/crates/d-wireless/src/hub.rs) | 앱별 연결 상태와 세대를 대조한 결과 |
| `sys.danpung.cplayout.prev` | 이전 CarPlay 배치 기록 | [USB 수집기](../../src/d-native/crates/d-core/src/ctl/collect/info.rs) | 이전 배치 파일을 읽지 못했을 때 확인하는 속성 |
| `sys.danpung.native.gen` | `post.sh` / `dp-native-health` | `control.sh` / `postun.sh` | 네이티브 장애 감시 세대 UUID(`current` vs `previous` 부팅 구분용; `postun.sh`가 실제 제거 시 초기화) |

101번 안내음의 F4-1·F4-2는 Core가 스트림 조건에 따라 자동 적용합니다. 48 kHz 모노 Opus에서 초기 목표는 최소 180 ms이며 첫 예약 후 순정값으로 복구합니다. 연속 재생 직후 다음 패킷이 첫 누락 프레임에 대기하면 128프레임 전체 부족을 한 번 유예합니다. 세션 종료 시 `danpung-nav-audio v=3`의 `init_ms`, `full`, `grace`, `rebuf`로 동작을 확인합니다. [판정 조건과 ARM 검증](modifications/native-config-and-runtime.md)

- **NEMESIS LivePatch `[prop.1..4]` 무선 활성화 속성 (4개):** `NEMESIS.data`가 직접 관리하며 제거 시 NEMESIS가 원복합니다 — `persist.ium.support=carplay`, `persist.sys.iap2.wifi=t`, `persist.iap2.iden.wireless=t`, `persist.wifi.state=3`.
- **은퇴된 구형 진단 속성 정리 (`persist.danpung.cp.skip_usb_reset`, 1개):** 과거 [`DanpungProjectionOwner.skipWirelessUsbReset()`](../../src/kr-projection-owner/DanpungProjectionOwner.java#L279-L295)가 읽던 비공개 진단용 오버라이드였으나 **`0.9.7-r2`에서 런타임 읽기를 제거**해 무선 CarPlay 중 `DipoService.resetUSB()` VBUS 전원 차단 우회가 항상 활성됩니다(유선 `Bridge.sUsb == true`는 100% 순정 유지). 실제 `Uninstall` 시 `preun.sh`의 `/data/property/persist.danpung.cp.skip_usb_reset` 잔여 파일 정리와 구형 r1 저널 복구 정리만 유지합니다.
- **상세 진단 전용 iAP2 속성 (`LL_IAP2_PROPS`, 4개):** `persist.iap2.debug.dbg`, `persist.iap2.debug.data`, `persist.iap2.dbg.control`, `persist.iap2.data.control` (`0.9.7-r3`부터 `detail_log` 은퇴에 따라 로거가 기록 실행 중일 때 상시 `t`로 켜고, 기록 중단·제거 시 항상 `f`로 복원). 보안상 `persist.iap2.debug.log` 및 `persist.iap2.dump.*`는 평문 Wi-Fi 암호·링크 키를 `logcat`에 기록하므로 절대 설정하지 않습니다([`supervisor/mod.rs`](../../src/d-native/crates/d-core/src/supervisor/mod.rs)).

---

## 5. 저장값과 실제 적용 동작이 달라지는 대표 경계 사례

설정 파일의 값이 올바르더라도 다음 런타임 조건에 따라 최종 동작이 달라질 수 있으므로, 포팅·디버깅 시에는 **저장값(`settings.conf`)**, **실효 속성(`ui-state`)**, **실제 화면·동작** 세 층을 분리해 기록합니다.

1. **속도 연동 역전 및 5초 만료 (`DanpungStandard`):** `ar_speed=on`이어도 `ar_low_kmh >= ar_high_kmh`이면 보간을 끄고 고정 거리(`ar_dist_m`)로 폴백합니다. 기본값 `(30 km/h, 300 m) ~ (80 km/h, 1000 m)`에서 `55 km/h`는 `650 m`로 보간되며, 마지막 유효 표본 이후 5초가 지나면 `ar_mode=2`(오래됨)로 분류해 직전 속도 기준 창을 유지합니다(표본을 한 번도 못 읽었으면 `ar_low_m`). [DanpungStandard.java](../../src/kr-lanes/DanpungStandard.java)
2. **AA 버전 `1.6`과 공조 강제 비활성:** `aa_version=1.6`이면 `settings.conf`에 과거 `aa_climate=on`이 남아 있더라도 `settings.sh`, `control.sh:do_ui_state()`, `MainActivity` 모두가 공조를 `off`로 강제하고 `serviceId=13`을 선언하지 않습니다.
3. **디스플레이 해상도별 AA 영상 구성 게이트 (`DanpungAaSide`):** 와이드 `1920×720`(12.3" `realDensity=167` 및 10.25" `realDensity=200` 등 `real > 0`)에서는 `1920×722` Hero + 선택 `aa_dpi`를 적용하고, 캐스퍼 `AX1`(패널 `1280×720`, `MainActivity.az()V`에서 `SurfaceView` `1200×720 → 1280×720 MATCH_PARENT` 풀스크린 확장)에서는 `aa_climate=on` 시 <strong>`1920×1080` (`16:9` 무여백 `1.5×` 슈퍼샘플링과 `compactHeroDpi(aa_dpi)`)</strong>과 실측 `SurfaceView` 분모 기반 터치 역스케일링(`gpm-aa-compact-*`)을, `aa_climate=off` 시 `800×465/480` + `compactScaledDpi()`(단 `aa_version=1.6`은 순정 `160` 유지)를 자동 적용합니다. 이 두 프로파일에 해당하지 않는 기타 비표준 영상 구성에서는 Hero 선언이나 DPI 치환을 강제로 적용하지 않습니다. [DanpungAaSide.java](../../src/kr-lanes/DanpungAaSide.java)
4. **세션 시작 시점 좌석 평가 (`aa_seat_c`):** `aa_seat_c`는 연결 직후 1회만 평가됩니다. 세션 도중 주행하면서 외기 온도가 `18 °C` 경계를 넘거나 차량 실내 설정온도를 바꾸더라도 현재 AA 세션의 좌석 슬롯(열선 vs 통풍)은 재연결 전까지 유지됩니다.
5. **보호 가드 래치 (`guarded`):** CarPlay 공조(10분 내 DiPO 2회 재시작), CarPlay 테마(단기 끊김 2회 연속), AA 공조(반복 실패)는 설정이 `on`이어도 보호 가드가 걸리면 해당 시동 동안 비활성 상태를 유지합니다.

---

## 6. 새 설정을 추가할 때의 체크리스트

단풍에 새 영구 설정을 추가하려면 아래 지점을 하나의 원자적 변경으로 함께 수정해야 합니다. 어느 한 곳이라도 누락되면 Java 거부 vs 셸 거부 불일치, 업데이트 시 값 초기화, 제거 시 속성 잔류, 또는 `package_format.py` 계약 실패가 발생합니다.

1. **공유 계약 및 출하 기본 설정:** [`src/d-native/schema/danpung_contract.toml`](../../src/d-native/schema/danpung_contract.toml)(`[settings.public]`, `[settings.defaults]`) 및 생성 계약(`contract_generated.rs`)을 동기화하고 [`packaging/runtime/files/settings-default.conf`](../../packaging/runtime/files/settings-default.conf)에 `key=default` 추가.
2. **`DCore` 설정 파서 및 트랜잭션 (`src/d-native/crates/d-core/src/ctl/settings.rs` · `transaction.rs`):**
   - `valid()`에 허용 범위/열거값 검증 추가, `stored()`에 속성 저장 변환 규칙(필요 시) 추가, `state.rs`의 `ui()`/`write_sysinfo()` 출력 반영.
   - `settings.rs` 단위 시험의 활성·은퇴·별칭 속성 합계(공개 30개와 은퇴 22개, 별칭 1개를 더한 **53개**) 검증을 갱신(보조 파일이 있으면 `transaction.rs` 커밋·롤백에 반영).
3. **제거 훅 (`src/d-native/crates/d-core/src/hooks/uninstall.rs`):**
   - 계약 테이블을 통해 새 `persist.danpung.<prop>` 정리가 포함되는지 확인하고, 새 `sys.danpung.*`나 보조 플래그 파일이 있다면 `uninstall.rs` 정리 목록에 추가.
4. **관리 앱 Java (`toolchain/manager/app/src/kr/danpung/manager/`):**
   - `Bridge.java`의 `CONTROL_ACTION` 정규식 갱신(80자 제한 내 유지 확인).
   - `StatusModel.java`에 표시 포맷/클램프 헬퍼 추가.
   - `MainActivity.java`에 컨트롤 UI 추가 및 `render()`/`enable()`에서 `statusValid`와 연계.
5. **패키징 계약 테스트 (`tools/package_format.py`):**
   - `settings_contract()`가 `danpung_contract.toml` 및 `settings-default.conf`와 일치하는지 확인.
6. **런타임 소비자 및 문서:**
   - Java/네이티브 소비자의 캐시 주기(즉시 vs 다음 연결), 미설정/잘못된 값 폴백, 호스트 단위 시험을 추가하고 본 문서와 `USER_GUIDE_KO.md`를 동기화합니다.
