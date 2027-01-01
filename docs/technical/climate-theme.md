# 차량 공조·테마 통합 아키텍처 — Android Auto `CarControl`, 외기 연동 시트 자동 선택, `216` DPI, CarPlay 공조·테마

## 1.0.3-r4의 CarPlay 화면별 적용

[공통 공조](climate-103.md)를 켜고 와이드 차량의 순정 분할을 끈 뒤 iPhone을 무선으로 다시 연결한다. 지원되는 전체 화면으로 돌아오면 저장해 둔 공조 배치를 사용한다. S2에서는 하단 공조와 독의 겹침을 줄이기 위해 [좌측 독](climate-103.md#carplay-하단-공조와-독)을 요청한다. 차에서 요청한 위치와 iPhone이 그린 결과는 별도로 확인한다.

| 연결 또는 화면 | 공조와 Ultra 테마 | 관리 앱 |
|---|---|---|
| 무선, 전체 화면 1920×720 | 공통 공조가 켜지고 준비 상태와 보호 조건이 허용하면 S2와 좌측 독 요청 | 공조 배치와 [차량 앱 데모](carplay-vehicle-demo.md) 선택 가능 |
| 무선, 순정 분할 | 이 연결은 S0. 공조·테마 응답과 가상 계기판을 추가하지 않음 | 배치와 사용자 프리셋을 보존하고 편집은 숨김 |
| 1280·800 등 비와이드 패널 | S0 | 공조 배치와 테마 재시도는 숨김 |
| 유선 CarPlay | 기존 S0 유지 | 와이드에서는 다음 무선 연결에 쓸 배치 편집 가능 |

공조·테마는 [순정 화면 선택](modifications/gpm-and-dipo-hooks.md)이 전체 화면일 때만 준비한다. [DiPO의 작업자](../../src/kr-cptheme/java/kr/danpung/cpc/DanpungTheme.java)가 분할 전환 시 직전 전체 화면의 준비 표시와 응답을 즉시 회수한다. [네이티브 세션](../../src/d-native/crates/d-carplay/src/arm/session.rs)은 `/info`에서 화면 크기와 선택된 `viewArea`를 다시 확인한다. 전체 영상 안의 작은 표시 영역도 분할로 취급한다. 단순 여백인 `safeArea`와 선택 전의 대안 목록 `viewAreas`는 그 판정에 쓰지 않는다. 이미 시작한 S0 세션을 중간에 S2로 올리지 않는다.

### 시동 후 첫 연결의 준비

iAP2 서버는 폰이 붙은 직후 한 번만 테마 지원 여부를 묻는다. 순정 수신기는 그 뒤에 생기므로, 수신기 폭만 기다리면 시동 직후 첫 연결은 기본 화면으로 시작한다. `1.0.4-r0`부터 다음 순서를 따르고 `1.0.4-r2`에서 기다리는 조건을 넓혔다.

1. DiPO 서비스가 시작할 때 순정이 읽어 둔 분할 설정을 확인한다. 1920 패널에서 분할이 꺼져 있으면 준비를 시작한다. 순정이 앞서 채운 LCD 폭이 아직 분할 폭이어도 같다. 수신기를 만들기 직전에 단풍이 그 폭을 설정에 맞게 다시 채우기 때문이다. 설정을 읽을 수 없으면 수신기 생성을 기다린다.
2. 폰의 블루투스 연결 신호를 iAP2 서버에 넘기기 직전에 패널 폭과 분할 설정을 다시 읽는다. 그사이 분할로 바뀌었으면 준비 표시와 응답을 먼저 회수한다. 시작할 때 읽지 못한 값도 이때 채운다.
3. 테마 응답이 아직 준비되는 중이면 그 신호를 0.1초 간격으로 다시 확인하고, 폰이 도착한 때부터 1초 안에 넘긴다. 작업 스레드는 잠들지 않는다. 기다리는 이유는 화면 폭을 아직 읽지 못했을 때, 공조와 테마의 수신 준비가 끝나지 않았을 때, 핫스팟 주소나 외부 AP가 아직 없을 때다. 첫 확인에서 `Bridge.ensureHotspot()`을 먼저 불러 핫스팟이 순정보다 늦게 켜지지 않게 한다. 테마나 공조가 꺼져 있거나, 보호 상태이거나, 분할 또는 비와이드 화면이거나, 수신기 식별값이 없으면 기다리지 않는다. 1초를 다 기다리고도 준비되지 않았다면 준비 상태가 바뀔 때까지 그다음 연결은 기다리지 않는다. 핫스팟이 켜지는 데 1초보다 오래 걸리면 그 연결은 순정 화면으로 시작한다.
4. 기다리는 동안 폰이 떠났거나, 유선 또는 다른 세션이 자리를 차지했거나, 사용자가 다른 폰을 골랐으면 그 신호는 보내지 않는다.
5. 순정이 수신기를 만들면 실제 영상 폭이 앞선 판단을 대신한다. 분할이면 그 자리에서 S0로 바꾸고 공조·테마 응답을 지운다. 네이티브 세션도 `/info`에서 화면을 다시 확인한다.

첫 연결 전에 전체 화면으로 판단한 기록은 `cpview v=1 panel=1920 video=0 view=wide`다. `video`는 순정 수신기가 정한 폭이며 0은 아직 만들지 않았다는 뜻이다.

### 기록 없이 남는 마지막 연결

저장 기록을 켜지 않은 차에서도 순정 화면으로 시작한 까닭을 찾을 수 있게 한다. DiPO는 마지막 12번의 연결에서 화면을 정한 값을 숫자로만 `danpung-cpc.starts`에 남긴다. USB로 저장하면 `sysinfo.txt`에 `cp.start.1`부터 오래된 순서로 나온다. 주소, 기기 이름, 핫스팟 이름과 암호는 적지 않는다.

한 줄은 정수 25개다. `-1`은 모른다는 뜻이다. 시각은 부팅한 뒤의 밀리초다.

| 번호 | 값 |
|---:|---|
| 1 | 형식. 항상 `1` |
| 2 | 이 서비스 시작 뒤의 줄 번호 |
| 3 | 부팅 번호의 앞 네 자리(16진수)를 십진수로 적은 값. 같은 부팅인지 가린다 |
| 4 | 쓴 때의 차량 시계. 1970년부터의 분 |
| 5 | 실행 중인 단풍 버전. `1.0.4-r2`는 `10402`. 서비스가 시작할 때 설치되어 있던 버전을 읽는다. 업데이트한 뒤 차를 다시 시작하기 전에 CarPlay 서비스가 다시 시작하면 새로 설치한 버전이 적힌다. 부팅 번호(3번)가 같은데 버전이 바뀌었으면 앞줄의 버전이 실행 중이던 것이다 |
| 6 | CarPlay 서비스가 시작한 시각 |
| 7 | 폰의 블루투스 연결이 도착한 시각. 단풍이 넘긴 연결이 아니면 `-1` |
| 8 | 세션 없이 다시 온 앞선 도착의 수 |
| 9 | 도착부터 iAP2 서버에 넘길 때까지의 밀리초 |
| 10 | 기다림. `0` 하지 않음(첫 확인이 늦어 남은 시간이 없던 때 포함), `1` 준비되어 끝남, `2` 기다리다 1초를 다 씀, `3` 폰이 떠나 버림, `4` 다시 게시하지 못함 |
| 11 | 화면. `0` 아직 모름, `1` 전체, `2` 분할, `3` 비와이드 |
| 12 | 화면을 그렇게 본 까닭. `0` 전체 설정, `1` 수신기의 실제 폭, `2` 패널 폭을 못 읽음, `3` 다른 패널, `4` 순정 설정을 못 읽음, `5`·`6` 분할 설정, `7` 전체 설정이지만 LCD 폭은 아직 분할 |
| 13, 14 | 테마 준비 상태와 그 까닭. `sys.danpung.cptheme`의 번호와 같다 |
| 15, 16 | 핫스팟. 처음 확인할 때와 넘길 때. `0` 주소 없음, `1` 내장, `2` 외부 AP, `3` 외부 AP 준비 전 |
| 17 | 공조 연결. `0` 꺼짐, `1` DCore와 연결 전, `2` 차량 기능을 모름, `3` 준비됨 |
| 18 | 보호 상태의 합. `1` 충돌 보호, `2` 테마 보호, `4` 기본 배치 보호 |
| 19 | 충돌 보호가 세는 기동의 수 |
| 20 | 시동. `0` 켜짐, `1` 꺼짐 |
| 21, 22, 23 | iAP2 서버가 테마 지원을 답한 시각, 지원 여부, 거절한 까닭. 도착한 뒤의 첫 답이며, 앞선 연결의 답이거나 도착 시각(7번)을 모르면 `-1` |
| 24 | 무선 세션이 시작한 시각 |
| 25 | 협상한 기능. 제안한 비트 합×100＋합의한 비트 합. `1515`면 공조와 테마를 모두 합의했다 |

[`CpLayoutDiag.startsTick()`](../../src/kr-cptheme/java/kr/danpung/cpc/CpLayoutDiag.java)이 줄을 모으고 속성을 쓰는 스레드가 파일에 적는다. 세션이 시작하면 2초 뒤나 끝났을 때 쓴다. 세션이 없으면 도착한 지 12초 뒤에 쓰고, 그 뒤에 세션이 시작하면 같은 줄을 한 번 더 쓴다. 한 연결에 두 번보다 많이 쓰지 않는다. 폰을 넘기는 블루투스 작업에서는 숫자만 전달하고 파일은 건드리지 않는다.

유선 연결은 적지 않는다. 쓰기 전에 전원이 끊긴 연결도 남지 않는다. 파일은 업데이트해도 남고 단풍을 제거하면 지운다. [기록 시험](../../tests/climate/CpStartsRecordTest.java) · [USB 저장 왕복 시험](../../tests/core/test_roundtrip_cp_starts.py)

### 화면 판정의 표시

기록의 `sys.danpung.cpview`와 관리 앱 응답의 `cp_view`는 화면 선택이며 값은 `pending`, `wide`, `split`, `compact` 중 하나다. `cp_mode_live`는 차량이 관측한 협상 결과로 따로 기록한다. 화면만으로 폰이 실제 렌더링한 결과를 확정할 수 없다.

`cp_climate_state`의 `active`, `setup_only`, `no_offer`는 지금 이어지는 연결에서만 나온다. 협상 파일 `danpung-cpc.setup`과 `danpung-cpc.streams`에는 부팅이나 연결 번호가 없고 재부팅 뒤에도 남는다. [상태 판정](../../src/d-native/crates/d-core/src/ctl/settings/state.rs)은 다음을 모두 만족할 때만 이 파일을 쓴다.

- `sys.danpung.cpsess`가 시작(`1`)이나 재확인(`2`)이다. 재부팅하면 이 속성은 사라진다.
- 연결 시작 시각이 `sys.danpung.cptheme`의 DiPO 시작 시각보다 앞서지 않는다. DiPO가 다시 시작하면 옛 속성이 남기 때문이다.
- 무선이면 네이티브 연결 이력 `danpung-cpc.link.history`의 마지막 연결이 `cpsess`의 시작 시각 뒤에 끝나거나 새로 시작하지 않았다. 공조와 테마를 모두 끄면 그 뒤의 시작과 종료를 `cpsess`에 쓰지 않지만 이력에는 남는다. 네이티브는 DiPO보다 0.1~0.7초 먼저 시작 시각을 적는다. 연결 번호는 유선도 세는 DiPO와 무선만 세는 네이티브가 달라 비교하지 않는다.

하나라도 어긋나면 `cp_mode_live`는 `unknown`이고 공조 상태는 보통 `idle`이다. 공조와 테마를 끈 채 무선으로 연결했다가 그 연결이 이어지는 동안 켜면 `not_ready`(다음 연결부터 적용)다. 이력의 마지막 연결이 끝나지 않았고 S0 협상 파일이 이번 부팅의 것일 때 그렇게 본다. 앞선 연결의 `cpsess`가 남아 있어도 같다. 유선 연결을 설정을 끈 채 시작했다면 끝났는지 알 기록이 없어, 앞선 무선 이력이 있으면 `idle`로 보인다. DiPO의 준비 파일이 없을 때의 `not_ready`는 그대로다.

USB 기록의 `cpclimsrc=v1 offer=15 en=15 mode=2 streams=3 old=1`은 두 파일의 숫자다. `mode`는 S0부터 S2까지를 `0`부터 `2`로 적고 스트림 기록이 없으면 `streams=-1`이다. `old=1`은 협상 파일의 수정 시각이 이번 부팅보다 앞선다는 뜻이다. 차량 시계로 계산하므로 연결한 뒤 시계가 크게 바뀌면 이번 부팅의 파일도 `1`이 될 수 있다. 그때는 위의 `not_ready`도 `idle`로 보인다. `active` 판정에는 이 값을 쓰지 않는다.

`offer`와 `en`은 네 기능의 비트 합이라 모두 합의하면 `15`다. `7`이면 테마 동기화(`8`)가 빠진 연결이다. 이때도 `mode=2`이고 `cp_climate_state=active`, `cp_mode_live=S2`, `cp_theme_state=ready`로 보인다. 관리 앱 화면으로는 구분되지 않으므로 이 숫자로 확인한다.

<a id="102-r2의-공통-내부-플래그"></a>

## 1.0.3-r4의 공통 공조 설정과 내부 플래그

설치 등급과 관리 앱의 일반·개발 모드에 관계없이 [같은 내부 플래그](../../src/d-native/schema/danpung_contract.toml)를 사용한다. `1.0.2-r7`에서 고정했던 `aa_climate`·`cp_climate`·`cp_theme`는 `projection_climate` 값을 함께 따른다. 관리 앱에서 세 값은 개별 선택할 수 없다. 기존 공조 배치와 별도로 공통 공조를 저장하고 재연결할 때 적용한다.

| 플랫폼 | 내부 요청 | 실제 세션에서 확인할 점 |
|---|---|---|
| Android Auto | `aa_version=6.1`, `aa_climate`는 공통 공조 따름 | 공조를 꺼도 6.1을 요청한다. 표시는 채널 13과 배치, [순정 분할 공조](climate-103.md#순정-분할), 보호 상태에 따라 결정된다. |
| 무선 CarPlay | `cp_climate`와 `cp_theme`는 공통 공조 따름 | 꺼짐은 S0, 켜짐은 무선 와이드 전체 화면에서 S2를 요청한다. 테마 보호에 따라 S1이 될 수 있다. 유선·분할·비와이드는 S0이다. |
| CarPlay 블루투스 | `cp_keepbt=off` | 블루투스를 강제로 유지하는 훅을 조립하지 않는다. 연결 해제 여부를 차량이 결정한다. |
| 무선 CarPlay 연결 안정화 | `cp_stability=on` | [확인된 차량과 무선 세션](../../src/d-native/crates/d-carplay/src/policy.rs)에서만 초기 TCP 정책을 적용한다. 이전 속성이 0이어도 같은 정책을 적용한다. |

[설정 처리](../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs)는 설치와 기본값 복원 때 내부값을 게시한다. 시동 시 DCore의 상태 감시 서비스가 속성과 파일을 한 번 확인하고 어긋난 값이 있을 때만 복구한다. 상태 복구로 현재 시동의 오류 보호를 해제하지 않는다. 사용자 설정 30개와 내부 플래그 6개, 은퇴한 24개, 정리 별칭 하나를 합쳐 제거 시 정리 범위는 61개 속성이다.

공통 화면 테마의 자동·라이트·다크, AA 화면 밀도와 CarPlay 배율·안내음, 양쪽 공조 배치는 별도로 저장한다. [스마트 시트와 스마트 핸들](climate-103.md)은 두 플랫폼에서 같은 외기 온도 기준을 사용한다. 고정 버튼과 스마트 버튼은 각각 배치할 수 있다. 일반 모드에서는 독 설정을 `auto`로 표시해도 S2의 좌측 독 요청을 유지한다.

진단 → 연결 → 진단 원문 보기와 USB 기록의 `sysinfo.txt`에서 `projection.*`는 내부 통신 속성의 관측값이다. `?`는 확인할 수 없는 값이다. `projection.gates=6.1,1,1`은 차례로 AA 버전 파일, CarPlay 공조 및 테마 허용 파일을 뜻한다. `cp_stability_next`는 차량 확인을 거친 연결 정책이다. 휴대전화가 실제로 협상을 수락했는지는 앱의 현재 연결 모드와 채널 상태에서 확인한다.

## 1.0.2-r1 개발판의 좌석과 버튼 상태

**진단 → 공조**에서 운전석·동승석·뒷좌석 왼쪽·오른쪽을 따로 확인한다. 좌석을 누르면 마지막으로 받은 차량 응답의 출처와 코드, 각 프로젝션에서 허용하는 제어 조건을 볼 수 있다. `꺼짐`은 단계 0을 실제로 확인한 경우다. 응답이 없거나 사양과 맞지 않으면 미확인으로 둔다. 뒷좌석 잠금도 별도로 표시한다.

| 버튼별 상태 | 처음 → 최근의 의미 | 해석할 때 주의할 점 |
| --- | --- | --- |
| Android Auto | 단풍이 선언한 버튼의 활성 상태 → 성공적으로 전송한 최신 활성 상태 | 처음에 차량 응답을 받기 전이었다면 초기값 사용을 표시한다. AA가 실제로 그린 화면은 확인할 수 없다. |
| CarPlay | 차량에서 처음 받은 버튼별 상태 → 마지막으로 받은 상태 | `수신`은 값이 도착했다는 뜻이다. iPhone이 버튼을 활성화했는지는 별도로 확인한다. |

[버튼별 판정](../../src/d-native/crates/d-core/src/climate/domain/buttons.rs)은 저장한 배치, 실제 선언, 장착 정보와 명령 허용 조건을 대조한다. 응답 대기, 미장착, 오래된 상태, 제어 제한 등 확인할 항목을 먼저 표시한다. 스마트 시트는 선택한 열선·통풍 방향을 구분한다. 이 조회는 현재 명령 허용 여부를 바꾸지 않는다.

[연결 관리 서비스](../../src/d-native/crates/d-core/src/hub.rs)는 해당 프로세스가 전달한 표시·수신 여부만 연결에 묶는다. 종료나 시동 전환 시 초기화하고, 종료를 놓쳐도 새 연결에 이전의 버튼 상태를 붙이지 않는다. 상태가 바뀌지 않아도 다음 관측에서 전송 실패를 복구할 수 있다. 이를 위해 별도 주기 작업을 만들지 않는다.

### 앞좌석 공조 경로

[좌석별 경로 선택](../../src/d-native/crates/d-core/src/climate/domain/seat_routes.rs)은 AA와 CarPlay에서 함께 쓴다. 차량에서 뒷좌석 사양을 USM으로 읽을 수 있어도 앞좌석은 다른 경로로 들어올 수 있다. 좌우를 개별적으로 확인한다.

- 앞좌석 USM 사양이 유효하면 그 경로를 유지한다. 다른 좌석에서 받은 응답이나 저장한 사양으로 현재 단계를 대체하지 않는다.
- 앞좌석의 USM 사양·상태가 확인되지 않고 해당 좌석의 BCM 상태 조회와 BCM 또는 VR 장착 사양이 확인되면 앞좌석만 BCM·VR 경로를 사용할 수 있다. 초기 USM 조회가 대기 중이면 응답을 기다린다.
- 장착 사양이 있어도 실제 단계를 받기 전에는 조작을 승인하지 않는다. 명령을 보내기 직전에 같은 좌석의 경로와 사양을 재확인한다. 대기 중 경로가 바뀌면 이전 명령을 다른 경로로 넘기지 않는다.
- **진단 → 공조**에서 좌우의 장착 단계, 관측 상태, 응답 경과 시간, 제어 가능 여부, 저장한 AA 배치를 비교한다. `seat.backend=mixed`일 때 각 좌석의 `source`를 함께 표시한다. 5초를 넘긴 관측은 오래된 값으로 취급한다. 이 화면은 상태만 읽는다.

[공조 수신부](../../src/d-native/crates/d-core/src/climate/server/input.rs)는 한 연결에서 한 번에 최대 4,096바이트를 읽고, 읽은 묶음의 헤더들을 먼저 확인한다. 본문 상한은 메시지당 2,048바이트다. 다음 차례까지 필요한 불완전한 메시지만 연결별로 보관한다. 화면을 갱신할 때 관측값을 한 번 계산하고, 권한은 각 구독자에 대해 따로 확인한다. 이 처리는 쓰기 직전의 차량 확인을 생략하지 않는다.

[혼합 시트 판정 시험](../../src/d-native/crates/d-core/src/climate/domain/tests/split_seats.rs) · [ARM 공조 서비스 시험](../../tests/climate/test_dcore_climate.py) · [관리 앱의 표시 조건](../../toolchain/manager/app/src/kr/danpung/manager/SeatDiagnostics.java)

## 1.0.1-r7의 차량별 온도 범위

AA와 CarPlay는 공통 공조 서버에서 순정 전체 응답과 단위, 온도 표시 유형, 새 온도 범위 여부를 확인합니다. 구형은 같은 조건을 두 차례 확인합니다. 초기 미수신과 구형이 같은 값으로 나타날 수 있으므로 첫 응답만으로 범위를 넓히지 않습니다.

| 순정 판정 | 화면에 알리는 섭씨 범위 | 제어 |
|---|---|---|
| 신형 | 16.5~27.5°C | 양 끝에 순정 LO·HI 매핑 적용 |
| 구형 | 17~32°C | 재확인한 구형 범위 적용 |
| 히터 미지원 | 제어 불가 | 온도 쓰기 거부 |
| 확장형 또는 미확인 | 17~27°C | 확인 전에는 공통 숫자 구간으로 제한 |

연결 후에 형식이 확인되면 다음 연결에서 표시 범위를 다시 협상합니다. 현재 연결에서는 처음에 공지한 범위를 유지합니다. 장치에 보내기 직전의 판정과 제어 권한도 확인합니다.

- `climrange v=1`의 `range`는 판정 대기 0, 신형 1, 구형 2, 히터 미지원 3, 확장형 4입니다. `unit`, `all`, `type`, `new`, `ext`, `evhi`로 판정 근거를 확인합니다.
- AA의 `aactl v=1 ev=19`는 연결 때 공지한 범위와 현재 범위를 비교합니다. 여기서는 구버전 호환이 0, 미확인이 5입니다. `ev=18`은 풍향 제어 상태를 나타냅니다. `a`는 활성 0, 쓰기 모드 불가 1, 제상 2, 풍향 미상 3, 자동 모드 미상 4, 직접 제어 권한 없음 5, 응답 없음 6입니다.
- 관리 앱은 [차량 시스템 UI의 주야간 모드](manager-operations.md)를 따릅니다. 지도 테마는 공통 설정에서 별도로 지정합니다. [단풍 새 기능 · 1.0.3 → 1.0.4](../USER_GUIDE_KO.md#첫-실행과-새-기능)에서 달라진 기능을 확인하세요.

## 정식판 공조 구조

`1.0.3-r4`는 Android Auto와 CarPlay의 공조 요청을 `[service.3]`의 `DCore climate` 단일 서버에 모으고(`0.9.7-r3`에서 구 `LEGACY_JAVA`·`DCC4` 폴백 완전 제거), **OEM Binder 중계를 독립 프로세스 `DClimateBinder`(`src/dp-climate-binder` → `dp-manager/DClimateBinder.jar`)로 분리**한 **Fail-Closed** 단일 경로로 고정합니다. GPM(`DAaBridge`, CarPlay 퓨즈 `DCarPlay.off` 독립)·DiPO(`DCoreClimateClient`)의 클라이언트는 `DCL1`을 사용하고(`WrapperInit` 계보 인증 포함), `DCore climate`는 `dp-manager/DClimateBinder.jar`의 루트 소유권·권한을 검증한 뒤 비공개 `socketpair`(`DCB1`, 24 B `HELLO` `abi_ok_mask: u64`, 46개 `MethodId`)로 `DClimateBinder`를 직접 기동·감독합니다(OEM Binder 호출과 리스너 등록은 이 프로세스 한 곳에서 담당). `WrapperMonitor` 일시 타임아웃 내성·콜드부트 `backend=none` 디바운스 재탐색·`climbridge v=1` 진단을 지원하며, 킬스위치·안전 모드 감지 시 `DClimateBinder`를 퇴역시키고 `sys.danpung.d.climate=off`로 닫습니다. 시트 열선·통풍은 기존 **`USM`**(`IUSMService` 사양 `1..=6`, 아이오닉 5/6·투싼)에 더해 캐스퍼(`ax1_kr`)용 B-CAN **`BCM+VR`**(1열 `IVRService` 쓰기 + 되읽기 미달 시 `IBCMService` 4좌석 1회 폴백, 2열 `IBCMService`, 원시 진단 `climprobe v=1`) 이중 시트 백엔드를 자동 판별합니다. [공조 서버](../../src/d-native/crates/d-core/src/climate/server.rs) · [공조 도메인](../../src/d-native/crates/d-core/src/climate/domain.rs) · [이중 시트 백엔드](../../src/d-native/crates/d-core/src/climate/domain/seats.rs) · [독립 OEM 브리지](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java) · [권한 판정](../../src/kr-cpclimate/java/kr/danpung/cpc/ClimateAuthority.java) · [호스트 호환 포트](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java)

`DrivingSafetyGate`는 OEM 쓰기 직전에 후방 화면·후진·기어·속도·주행 규제와 오디오 서비스·모드·SCO를 동기 판정합니다. AA에는 공조 활성과 프로젝션 전경 여부까지 10개 입력을 적용합니다. 재연결 전의 P단 표본으로 현재 쓰기를 승인할 수 없습니다. 장착 사양, 실제 관측값, 허용된 쓰기와 쓰기 후 확인값은 별도로 기록합니다. [공조 포트 시험](../../tests/climate/DipoBinderPortTest.java)

[설정 계약](settings-reference.md)은 공개 30개와 내부 6개, 은퇴 24개와 호환 별칭 1개를 구분합니다. AA 6.1과 무선 CarPlay 연결 안정화는 내부에서 요청하고 블루투스 유지는 끕니다. 같은 공조 설정이라도 [화면과 연결 조건](../USER_GUIDE_KO.md#factory-split), 차량 사양에 따라 적용 결과가 다를 수 있습니다.

**공통 설정 → 화면 테마**(`cp_appearance`)는 Android Auto와 CarPlay에 함께 적용합니다. `auto`는 차량의 주야간 상태를 따르고 `light`·`dark`는 주간·야간으로 고정합니다. Android Auto는 화면 복귀 또는 재연결 때 반영합니다. S2는 연결 초기에 센터 화면과 클러스터의 자동 외관을 선언합니다. 연결 후 주야간 전환은 센터 지도에 적용합니다. 휴대전화의 지도 다크 모드 고정 여부도 확인하세요. [Android Auto 처리](../../src/kr-lanes/DanpungAaNight.java) · [CarPlay 초기 선언](../../src/d-native/crates/d-carplay/src/display.rs) · [센터 신호](../../src/d-native/crates/d-carplay/src/ddp.rs)

무선 S0에서 독을 자동으로 두고 배율을 85·92·108·115% 중 하나로 바꾸면 가상 물리 치수와 함께 측면 독을 둔 표시 영역을 협상합니다. [상류의 배율 변경](https://github.com/xwtk/projection.carplay-aa/blob/af206c3c08ccc7fbf3aa7fa3b58a3c396d1026d2/README.md#L105-L121)을 단풍의 SETUP과 표시 처리에 반영했습니다. 순정이 제공한 표시 영역 목록, 현재 분할 위치와 안전 여백은 유지합니다. 배율 기본값 100%에서 독이 자동이면 이 변경으로 추가되는 영역이 없습니다. 무선 S0에서 공조와 테마용 포트를 열지 않습니다.

동일 표시 협상에서 기능 SETUP의 `VIEW_AREAS` 비트와 `/info`의 `viewAreas` 유무는 같은 판정을 따릅니다. 양쪽이 어긋나면 화면 스트림을 열기 전에 연결이 끊어질 수 있습니다. [표시 판정](../../src/d-native/crates/d-carplay/src/policy.rs) · [테마 워커](../../src/kr-cptheme/java/kr/danpung/cpc/DanpungTheme.java)

| CarPlay 실효 모드 | 선택 조건 | 표시 동작 |
|---|---|---|
| S0 | 유선 연결, 미바인딩, 공조 끔, 미준비 또는 표준 가드 | 유선과 표준 가드는 순정 유지. 정책이 준비된 무선은 사용자가 선택한 배율·독·FPS·주야간 옵션만 반영 |
| S1 | 공통 공조를 켠 무선 세션에서 테마 보호 등으로 공조만 승인 | 표준 외관·배경화면과 공조 카탈로그 |
| S2 | 표준·테마 보호를 통과한 무선 세션에서 공조와 테마 모두 켬 | 전체 VSPI 테마와 공조 카탈로그 |

이전 버전의 캐스퍼 `ax1_kr` 무선 S1/S2 기하 계산에서는 광고할 기준 물리 치수를 `100..400 mm`에서 `5 mm` 단위로 정규화합니다. 높이가 그대로인 분할 화면은 `Basis::Height`를 사용하고 순정 픽셀 수와 `viewArea`를 보존합니다. `1920×720` 와이드 패널의 현재 폭만 `1280×720`으로 줄어든 경우도 전체 패널 폭을 함께 확인합니다. 현행 비와이드 CarPlay는 S0이며 이 계산으로 S2를 요청하지 않습니다. `0.9.7-r3`에서는 단풍 내부 크레이트 `src/d-native/crates/d-danpung-cp`와 [`third_party/diplay-derived`](../../third_party/diplay-derived/NOTICE.md)(`dcp-geometry`, `dcp-bplist`, `dcp-info`, `dcp-diag`)를 결합해 CarPlay 5대 신규 설정(`cp_scale` `85~115%` 짝수 픽셀 배율, `cp_dock` `auto|bottom|left`, `cp_fps` `60|30`, `cp_nav_db` `0~12 dB` 안내음 감쇄, `cp_vehicle` 실시간 차량 상태·CarPlay Ultra 연동 — 이후 `0.9.7-r4`에서 `cp_vehicle`은 은퇴해 S1/S2 활성 시 실시간 차량 상태를 자동 연동하고 나머지 4종을 유지)을 도입했으며, `SETUP(offer) → /info`와 `/info → SETUP` 양방향 승인 순서(`danpung-cpc.admit`)를 모두 복원했습니다. 캐스퍼의 AA 경로는 `MainActivity.az()V`에서 `SurfaceView`를 `1200×720 → 1280×720 MATCH_PARENT` 풀스크린으로 확장하고 `1920×1080 (16:9)` `1.5×` 무크롭 슈퍼샘플링을 적용합니다. [모드·기하 조건](../../src/d-native/crates/d-carplay/src/policy.rs) · [양방향 승인](../../src/d-native/crates/d-carplay/src/admit.rs) · [화면 사전 병합](../../src/d-native/crates/d-carplay/src/display.rs)

### KitKat 앱 디렉터리와 iAP2 테마 진단

`0.9.7-r2` 핫픽스의 `DIap2Bridge`, `DLanesBridge`, `DAaBridge`, `DCarPlayBridge`는 자신이 담당하는 프로세스와 비활성 조건을 확인한 뒤 앱의 `files/`를 준비합니다. KitKat에서 첫 `getFilesDir()` 호출 전에는 패키지 디렉터리만 있을 수 있습니다. 이때 실제 부모 디렉터리 아래에 `mkdir()`로 `files/` 한 단계만 만들고 새 디렉터리에 소유자 읽기·쓰기·실행 권한(`0700`)을 설정합니다. 기존 디렉터리는 경로와 쓰기 가능 여부를 검사합니다. 부모 부재, 일반 파일, 부모 또는 `files/`의 심볼릭 링크는 바인딩을 거부합니다. [iAP2](../../src/kr-lanes/DIap2Bridge.java) · [차선](../../src/kr-lanes/DLanesBridge.java) · [AA](../../src/kr-lanes/DAaBridge.java) · [CarPlay](../../src/kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java)

iAP2 브리지가 바인딩되지 않았을 때, `persist.danpung.cp.theme=1`이고 `sys.danpung.d.carplay`가 명시적 S0(`0`) 이외의 값이면 `sys.danpung.themegate`에 `ok=0`, `why=1`이 기록됩니다. 이 거부는 DiPO의 테마 게이트 파일을 만들지 않습니다. 새 iAP2 프로세스에서 테마를 끈 경우 또는 명시적 S0인 경우 첫 거부는 속성을 게시하지 않습니다. [테마 게이트 판정과 진단](../../src/kr-lanes/DanpungThemeGate.java)

### 라이브 업데이트 직후의 공조 서비스와 Fail-Closed 단일 레일 (`LEGACY_JAVA` 제거)

업데이트 후 `post.sh` 트램펄린(`DCore hook post`, [`install.rs`](../../src/d-native/crates/d-core/src/hooks/install.rs))은 세대 기록과 동기화를 마친 뒤 `danpung/dp-climate`의 시작을 요청합니다. 안전 모드이거나 `D.off`·`D.off.safemode`·`DCore.off`·`DClimate.off`가 있으면 요청을 생략합니다. 시작 명령의 표준 입출력은 닫고, 시작 실패는 설치 결과와 별도로 처리합니다. [설치 후 훅](../../packaging/runtime/scripts/post.sh)

<a id="update-climate"></a>

업데이트한 뒤 차량을 다시 시작할 때까지 실행 중인 앱은 이전 버전입니다. 공조 서버는 빌드 번호가 다른 앱을 거절하므로 그동안은 이전 버전의 서버가 계속 맡습니다. 빌드 번호와 권한 확인은 느슨하게 하지 않습니다.

1. NEMESIS는 훅보다 먼저 단풍의 서비스를 모두 멈춥니다. 이때 공조가 잠깐 끊깁니다.
2. 설치되어 있던 버전의 [`preun`](../../src/d-native/crates/d-core/src/hooks/uninstall.rs)이 자기 버전의 `dp-climate`를 다시 띄웁니다.
3. NEMESIS가 파일을 바꿉니다. 새 `post`와 NEMESIS의 서비스 시작은 이미 실행 중인 서버를 그대로 둡니다. 서버가 둘이 되는 순간은 없습니다.
4. 다시 시작하면 새 서버와 새 앱이 함께 시작합니다.

- **이전 서버와 새 도우미를 섞지 않습니다.** 파일이 바뀐 뒤 `DClimateBinder`를 다시 띄워야 하면 이전 서버가 스스로 끝나고 감독자가 새 버전의 서버를 시작합니다. 주 안내 도우미만 필요하면 그 요청만 거절합니다. 새 서버의 빌드 번호가 다르면 실행 중인 앱은 다시 시작할 때까지 기본 화면을 씁니다. [감독자](../../src/d-native/crates/d-core/src/service.rs) · [도우미 시작 전 확인](../../src/d-native/crates/d-core/src/sys/child.rs)
- **설치 중에 끝난 이전 서버는 충돌로 세지 않습니다.** 파일이 없는 동안과 NEMESIS 1.17.4가 이전 폴더 `apps/.danpung.old`를 보관하는 동안 기다렸다가 새 버전으로 시작합니다. NEMESIS 1.17.2와 1.17.3은 이 폴더를 남기지 않아 복사가 끝났는지 알 수 없습니다.
- **두 번 충돌해 퓨즈를 다 쓴 감독자는 남기지 않습니다.** 이 감독자는 서버 없이 기다리기만 하고 퓨즈를 다시 읽지 않습니다. `post`가 새 버전의 설치에서 퓨즈를 지울 때 함께 끝내고 새 버전의 서버를 시작합니다. 업데이트하기 전에 충돌했든 설치하는 동안 충돌했든 같습니다. 같은 버전을 다시 설치하면 퓨즈를 지우지 않으므로 다시 시작할 때까지 멈춰 있습니다. [퓨즈를 지우는 곳](../../src/d-native/crates/d-core/src/hooks/install.rs)
- **그대로 멈추는 경우**가 있습니다. 제거, 안전 모드, 위의 네 가지 비활성 파일, Android가 켜지기 전의 설치입니다. 마지막 경우에는 NEMESIS가 앱을 바로 새 버전으로 바꿉니다.
- 다시 시작하지 않고 한 번 더 업데이트하면 가운데 버전의 서버가 시작됩니다. 실행 중인 앱과 빌드 번호가 다르면 기본 화면입니다.
- `preun`은 설치되어 있던 버전의 것이 실행됩니다. 그래서 **1.0.4-r2 이상에서 업데이트할 때부터** 이렇게 동작합니다. 1.0.4-r1을 r2로 바꿀 때에는 설치하는 동안 공조가 끊깁니다.

[훅 시험](../../src/d-native/crates/d-core/src/hooks/update_tests.rs)과 감독자 시험은 PC에서 NEMESIS와 같은 순서를 흉내 냅니다. 차량에서는 확인하지 않았습니다.

`0.9.7-r3`에서 `LEGACY_JAVA` 폴백을 완전히 제거한 데 이어, `0.9.7-r6`에서는 OEM Binder 브리지를 `DCore climate` 직속 자식 프로세스 `DClimateBinder`로 분리했습니다.
- **권한 판정 및 프로세스 독립 (`BinderRuntime` · `DAaBridge` · `ClimateAuthority`):** `DCore climate`가 `D.off`, `D.off.safemode`, `DCore.off`, `DClimate.off`와 LivePatch 래퍼 상태(`WrapperMonitor`)를 감시해 `DClimateBinder`를 기동·감독하고 `sys.danpung.d.climate`(`dcore`/`off`)를 게시합니다. Android Auto 공조(`DAaBridge`)는 `DCarPlay.off` 퓨즈에서 독립되어 CarPlay 퓨즈와 무관하게 `DCL1`로 동작하며, CarPlay 쪽 `ClimateAuthority`는 CarPlay 퓨즈(`DCarPlay.off`, `dcrash.carplay`)·`libDCarPlay.so` 미결속 시 순정 CarPlay만 유지합니다.
- **`dp-climate` 데몬 재연결:** 권한이 유효한 동안 `DCoreClimateClient`(DiPO `DCL1`)와 GPM의 `DanpungAaClimateClient`(`DAaBridge` `libDAA.so ↔ DCore DCL1`)는 데몬이 일시 중단되더라도 Java 공조로 강등하지 않고 재연결만 계속합니다(미연결 시 아무것도 보내지 않는 `FAIL_CONNECT`). [DCL1 클라이언트](../../src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java) · [독립 OEM 브리지](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java) · [권한 판정](../../src/kr-cpclimate/java/kr/danpung/cpc/ClimateAuthority.java) · [공조 수명주기](../../src/kr-cpclimate/java/kr/danpung/cpc/DanpungClimate.java) · [서비스 감독자](../../src/d-native/crates/d-core/src/service.rs)

아래 `1~`4의 프로토콜 규격과 타이밍 설계는 `0.9.0`~`0.9.7-r1`에서 확립되어 현행 `DCore` 단일 공조 서버(`server.rs`, `domain.rs`, `seats.rs`, `commands.rs`)와 `DClimateBinder`로 그대로 계승·확장된 계약입니다. 정식 설치본과 차량 시험 후보의 [검증 범위](../VERIFICATION_KO.md)를 구분합니다.

---

## 공조 상태 처리와 네이티브 경계

CarPlay에서 [Rust 차량 상태 처리](../../src/d-native/crates/d-carplay/src/vehicle.rs)와 [명령 변환](../../src/d-native/crates/d-carplay/src/vehicle/commands.rs)이 26워드 응답을 속성으로 바꾸고, 운전석·조수석의 중복된 전원 요청, 명시적 끄기 우선, 온도 범위, 열선·통풍 단계와 송풍 조합을 판정한다. /info와 같은 Rust 함수로 액세서리 버전도 정한다. [DCoreCpMap](../../src/kr-cpclimate/java/kr/danpung/cpc/DCoreCpMap.java)은 속성 번호와 자료형, 숫자 값을 요청 순서대로 전달하고 결과를 Java 객체에 연결한다. 두 작업자가 같은 버퍼를 공유하지 않는다.

작업자는 전송 직전 새 응답으로 쓰기 조건을 재확인한다. [DCore](../../src/d-native/crates/d-core/src/climate)는 최종 허용 여부와 차량 실행을 맡는다. KitKat의 DATC·BCM 리스너는 로컬 조회와 원격 호출에서 동일한 Binder 식별자를 제공한다. 반환 배열은 순정 BCM의 해당 코드에서만 작성한다. 무관한 콜백의 마지막 정수를 길이로 쓰지 않는다.

AA 공조 채널 13의 [Rust 구현](../../src/d-native/crates/d-aa/src/control/mod.rs)이 레이아웃과 기능 선언, 요청 검증, 구독 갱신 시점, 속성값 변환, 쓰기·확인 순서와 응답 인코딩을 맡는다. [Java 수신기](../../src/kr-lanes/DanpungCarControl.java)는 Android 세션, 원문 메시지 큐, 시계와 입출력을 관리한다. 매 쓰기 직전에 화면과 채널을 확인하고 공조 브리지와 차량 서비스에서 권한 및 주행 규제를 다시 검사한다.

개발판의 [채널 13 브리지](../../src/kr-lanes/DanpungCcProto.java)는 GPM 콜백에서 쓰는 필드와 패킷만 다룬다. AA의 속성 번호와 좌석 영역, 변경 기록은 [libDAA의 속성 표](../../src/d-native/crates/d-aa/src/control/catalog.rs)를 공유한다. [독립 시험 어댑터](../../tests/climate/AaCodecProbe.java)는 같은 JNI를 사용하며 설치 DEX에서 제외한다.

카메라 상태를 질의하는 동안 같은 화면에서 통화가 시작되거나 창이 가려질 수 있다. [전송 조건](../../src/d-native/crates/d-aa/src/control/receipts.rs)은 조회 전후에 수집한 두 번의 창·통화 관측이 모두 유효해야 통과한다. EV 목적지 전송은 대기를 마친 뒤에도 같은 화면, 같은 채널, 유효한 개발 모드와 요청 번호를 확인한다. [최종 전달 기한](../../src/d-native/crates/d-wireless/src/map_actions.rs) 1,200ms는 사용자가 선택한 10초 대기 후 전송을 시작하는 시점부터 계산한다.

일반 기록을 꺼도 [오류 기록기](incident-logs.md)가 동작할 때에는 반복 구독과 처리 실패를 알리는 숫자 신호가 남는다. 사용자가 설정한 공조 배치와 기존의 일시 중지 조건은 유지한다. 공조 신호 외에 영상 재시작도 별도로 감지한다.

### 물리 패널과 휴대전화의 상태 일치

[공조 리스너](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateListeners.java)는 순정 `DatcStatus`의 공개 메서드로 상태 여덟 개를 읽는다. 국내 V039·V040에서 운전석 풍향은 `getModeDrive()`이고, `getVentMode()`는 별도의 한 비트 옵션이다. 한 번의 상태 알림에서 풍량·풍향·나머지 공조 상태 세 묶음을 함께 갱신한다. [DCore](../../src/d-native/crates/d-core/src/climate/domain.rs)는 패널과 표시용 캐시의 갱신 시점 차이를 고려해 풍량과 풍향도 순정 서비스에서 다시 읽는다.

| 상황 | 처리 |
|---|---|
| 패널 조작 직후 표시가 되돌아갈 때 | [풍량·풍향 표시](../../src/d-native/crates/d-core/src/climate/server/panel.rs)는 일반 조회가 직전 값으로 되돌아갈 때만 새 패널 값을 유지한다. 700ms 이후 첫 조회로 확정하고 조회가 끊겨도 최대 1.5초까지만 보정한다. 다른 값, 미확인 값, 명령 전후 판독은 즉시 반영한다. 단풍은 차량 제어 시 항상 실제 판독값을 사용한다. |
| 단일존 확정 | CarPlay가 협상하는 동승석 공조, 동승석 전원, SYNC 그룹을 제외한다. 좌석 열선과 통풍은 별도로 판단한다. 공조가 꺼져 있거나 첫 응답이 늦는 것만으로는 단일존으로 확정하지 않는다. |
| AA 연결 시 열선·통풍 단수 미확인 | 초기 화면에는 보수적인 범위를 사용한다. 나중에 높은 단계가 확인되면 표시만 협상 범위로 제한한다. 끄기 요청은 실제 차량 값을 기준으로 비교한다. 전체 단수 표시는 사양이 확인된 뒤 다시 연결해야 할 수 있다. |
| CarPlay의 운전석 전원 | 519와 564를 같은 전원 요청으로 처리한다. 한 묶음의 중복 명령을 합치며 명시적인 끄기를 우선한다. |
| CarPlay의 동승석 켜기 | 533 또는 567 요청에서 공조가 꺼져 있고 운전석 전용도 꺼진 상태라면, 풍량 0과 사용 권한까지 확인한 뒤 1단으로 시작한다. 운전석 전용이 켜져 있으면 기존 해제 절차를 쓴다. 대기 중 상태가 바뀌면 송신 직전에 다시 판정한다. |

국내 V039·V040에서 `IVRService`는 선택 조회 `getVRStatus`를 제공하지 않는다. 이때 DCB1의 해당 메서드 비트는 0이다. 시트의 사양과 상태는 USM 또는 BCM 및 실제로 지원되는 VR 경로에서 읽는다. 서비스 인터페이스가 같아도 차량 트림과 개별 시트의 장착 사양, 제어 허용 상태는 다를 수 있다.

## 1. 전체 아키텍처 (End-to-End Architecture)

다음 그림은 `0.9.7-r1`의 Java 공조와 네이티브 C 훅이 순정 Binder에 연결되는 과정을 보존합니다. r2에서 Java 공조의 실행 여부는 `ClimateAuthority`가 결정합니다.

- **Android Auto 경로 (`HKMC_GPM` ↔ `HKMC_DiPO`):** `HKMC_GPM` 안의 `DanpungCarControl`(서비스 ID `13`)이 스마트폰과 Protobuf 기반 `0x8001..0x8007` 메시지를 교환하고, 헤드유닛 내부 UNIX 추상 소켓 `kr.danpung.climate.v1`(`DCC4` 바이너리 프레임)을 통해 `HKMC_DiPO`의 `LocalClimate`에 상태 조회·조작을 위임한다.
- **CarPlay 공조·테마 경로 (`HKMC_DiPO` + `libCarPlayCore.so` + `libiap2session.so`):** 네이티브 ARM 훅(`hooks.c`, `theme.c`)이 AirPlay `/info`, `SETUP`, 데이터 스트림 및 iAP2 `0x4300`/`0x4301` 세션 시작을 협상하고, `HKMC_DiPO` Java 계층(`VsChannel`, `ThemeChannels`, `UiSync`, `VehicleState`)이 `ChaCha20-Poly1305` + `OPACK`(+ `bplist`) 채널을 통해 `CarClimate`와 양방향 동기화한다.

```mermaid
flowchart TB
    subgraph PHONE["스마트폰 프로젝션 클라이언트"]
        AA_UI["Android Auto Hero UI\n(CarControl Service 13)"]
        CP_UI["Apple CarPlay iOS 26+\n(Climate & Theme UI)"]
    end

    subgraph GPM["HKMC_GPM 프로세스 (Android Auto)"]
        AASIDE["DanpungAaSide\n1920x722 Hero / 독립 aa_dpi"]
        CCGUARD["DanpungCcGuard\n부팅 한정 2회/20s 가드"]
        CC["DanpungCarControl + libDAA\n0x8001..0x8007 · 22개 구독 슬롯\n연속 탭 병합 · 차량 응답 확인"]
        PROTO["DanpungCcProto\nProtobuf 직렬화 · packDirect"]
        CLNT["DanpungAaClimateClient\nSO_PEERCRED + 서명 검증"]
    end

    subgraph DIPO["HKMC_DiPO 프로세스 (CarPlay 및 공조 브리지)"]
        LC["LocalClimate\nUNIX 소켓 kr.danpung.climate.v1\nDCC4 12B/108B · writeMode"]
        AAMAP["AaClimateMap\nops 1..32 · seatStillAllowed\nventStillAllowed · confirmSteer"]
        CARCLIM["CarClimate\n1s 폴링 · AA_HOLD 80ms\n단일 직렬 명령 큐"]
        CMAP["ClimateMap\nV039 16.5..27.5 C · 외기 유입 0"]
        CARAPI["CarApi\nAIDL 서명 조회 · 리스너 지문"]
        VS["VehicleState\n2,500ms 쓰기 에코 보호"]
        VSC["VsChannel 7130/7131\nChaChaPoly + OPACK"]
        THEME["DanpungTheme · StartSession\nThemeChannels 7132/7135 · UiSync\nCpLayoutDiag 0..10s x 2 가드"]
        CORE["libCarPlayCore.so (hooks.c)\n/info · SETUP · stream 130/111"]
    end

    subgraph IAP2["Iap2ServerApp 프로세스"]
        TNAV["libiap2session.so (theme.c)\nFeature 80 · Group 24 · 0x4300->0x4301"]
    end

    subgraph OEM["차량 순정 Binder 서비스 (automotive.jar)"]
        DATC["IDATCService + IDATCListener\n온도 · 풍량 · 외기온 · 내기순환"]
        USM["IUSMService\n좌석 열선/통풍 사양 · 직접 단계"]
        BCM["IBCMService + IBCMListener\n뒷유리·핸들 열선 상태 및 사양"]
        VR["IVRService\n뒷유리·핸들 열선 명령"]
    end

    AA_UI <-->|"Service 13 Protobuf"| CC
    AA_UI -.->|"SDP VideoConfig"| AASIDE
    CC <--> PROTO
    CC --- CCGUARD
    CC <--> CLNT
    CLNT <-->|"DCC4 LocalSocket\n(KitKat FD 명시 회수)"| LC
    LC <--> AAMAP
    AAMAP <--> CARCLIM

    CP_UI <-->|"AirPlay /info & SETUP"| CORE
    CP_UI <-->|"TCP 7130/7131 ChaChaPoly"| VSC
    CP_UI <-->|"TCP 7132/7135 Display/uiSync"| THEME
    CP_UI <-->|"iAP2 0x4300 / 0x4301"| TNAV
    THEME -.->|"0600 danpung-theme.reply"| TNAV
    CORE -.->|"0600 cpc-vs-*.key & latch"| VSC
    CORE -.->|"cpc-airplay & latch"| THEME
    VSC <--> VS
    VS <--> CARCLIM

    CARCLIM <--> CMAP
    CARCLIM --- CARAPI
    CARCLIM <--> DATC
    CARCLIM <--> USM
    CARCLIM <--> BCM
    CARCLIM --> VR
```

| 계층 | 주요 구성 요소 | 소유 프로세스 | 기본값 및 독립 게이트 |
|---|---|---|---|
| AA 영상 기하·밀도 | [DanpungAaSide.java](../../src/kr-lanes/DanpungAaSide.java) | `HKMC_GPM` | `aa_dpi=216`, `aa_climate=on`(와이드 `1920×722` / 캐스퍼 `1920×1080`), `aa_version=6.1` |
| AA `CarControl` 제어 | [DanpungCarControl.java](../../src/kr-lanes/DanpungCarControl.java) · [DanpungCcProto.java](../../src/kr-lanes/DanpungCcProto.java) · [DanpungCcGuard.java](../../src/kr-lanes/DanpungCcGuard.java) | `HKMC_GPM` | `persist.danpung.aa.climate=1`, `aa_version!=1.6`, `sys.danpung.cc.guard!=1` |
| AA/CP ↔ `DCore` 공조 IPC | [DanpungAaClimateClient.java](../../src/kr-lanes/DanpungAaClimateClient.java) · [DCoreClimateClient.java](../../src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java) · [server.rs](../../src/d-native/crates/d-core/src/climate/server.rs) · [AaClimateMap.java](../../src/kr-cpclimate/java/kr/danpung/cpc/AaClimateMap.java) | `GPM` / `DiPO` ↔ `DCore` | `DCL1` 단일 네이티브 레일 (`DCC4` 26워드 페이로드 운반, Fail-Closed) |
| 단일 공조 서버 & 독립 OEM 바인더 | [domain.rs](../../src/d-native/crates/d-core/src/climate/domain.rs) · [seats.rs](../../src/d-native/crates/d-core/src/climate/domain/seats.rs) · [commands.rs](../../src/d-native/crates/d-core/src/climate/domain/commands.rs) · [DClimateBinderMain.java](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java) · [DClimateOem.java](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateOem.java) · [DClimateCarApi.java](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateCarApi.java) · [ClimateMap.java](../../src/kr-cpclimate/java/kr/danpung/cpc/ClimateMap.java) | `DCore` ↔ `DClimateBinder` | 비공개 `DCB1` `socketpair` 46개 `MethodId` (`abi_ok_mask: u64`), `DATC`/`BCM` 리스너 SHA-256 지문, `USM` + `BCM+VR` 시트 백엔드, `climbridge v=1` |
| CarPlay 공조 | [DanpungClimate.java](../../src/kr-cpclimate/java/kr/danpung/cpc/DanpungClimate.java) · [ClimateAuthority.java](../../src/kr-cpclimate/java/kr/danpung/cpc/ClimateAuthority.java) · [VsChannel.java](../../src/kr-cpclimate/java/kr/danpung/cpc/VsChannel.java) · [VehicleState.java](../../src/kr-cpclimate/java/kr/danpung/cpc/VehicleState.java) · [ARM 훅 진입점](../../src/d-native/crates/d-carplay/src/arm/mod.rs) | `HKMC_DiPO` | `cp_climate=on`, `cpclimate.on` 플래그 + PID 일치 `danpung-cpc.ready` |
| CarPlay 테마 · 표시 확장 | [DanpungTheme.java](../../src/kr-cptheme/java/kr/danpung/cpc/DanpungTheme.java) · [StartSession.java](../../src/kr-cptheme/java/kr/danpung/cpc/StartSession.java) · [ThemeChannels.java](../../src/kr-cptheme/java/kr/danpung/cpc/ThemeChannels.java) · [d-carplay](../../src/d-native/crates/d-carplay/src/lib.rs) · [diplay-derived](../../third_party/diplay-derived/NOTICE.md) · [iAP2 테마 처리](../../src/d-native/crates/d-carplay/src/iap2_theme.rs) | `DiPO` + `Iap2ServerApp` | `cp_theme=on`(S2) / `off`(S1), `d-danpung-cp` + 4종 설정(`cp_scale`·`cp_dock`·`cp_fps`·`cp_nav_db`) |

---

## 2. Android Auto `CarControl` (`serviceId=13`) 와이어 프로토콜과 스키마 돌파

구글은 와이드 차량 디스플레이의 좌·우 가장자리에 세로 공조 레일을 배치하는 `Hero` HVAC 레이아웃을 Android Auto에 통합하고 있다([Android Authority의 Android Auto 신규 세로형 공조 UI 분석 기사](https://www.androidauthority.com/android-auto-hvac-controls-new-ui-apk-teardown-3656944/)). 단풍은 헤드유닛이 직접 공조 오버레이를 그리지 않고, 표준 Android Auto `CarControl`(서비스 ID `13`) 엔드포인트를 선언해 스마트폰이 직접 좌·우 세로 공조 레일을 그리게 한다.

![Android Auto Hero 공조 레일 — 프리셋 7 계열(좌 5·우 5) 적용 화면](../images/aa-climate-hero.png)

*Android Auto Hero 세로 공조 레일 적용 화면 예시(프리셋 7 / 물리 온도 제외 사용자 배치 계열 — 좌측 5개: 운전석 스마트 시트·핸들 열선·풍량+AUTO 스텝퍼·내기·FRONT / 우측 5개: 동승석 스마트 시트·풍향·SYNC·2열 좌·우 열선 + 우하단 더보기 `[⌄]` 및 시계·신호·배터리 상태바; 아래 `5.2의 기본 `배치 1`[`1S+4B` / `2S+2B`] 예시와는 별도의 배치 구성이다).*

### 2.1 메시지 번호 충돌 주의와 전체 와이어 메시지 표

Android Auto의 각 서비스 채널은 독립된 메시지 타입 네임스페이스를 가진다. 특히 **`0x8007`**은 서비스에 따라 완전히 다른 의미를 가진다.

- **내비게이션 서비스의 `0x8007` (`POSITION`):** 현재 주행 스텝의 남은 거리·시간을 전달하는 길안내 메시지다([패킷 분석](packet-analysis.md) · [DanpungNav.java](../../src/kr-lanes/DanpungNav.java)).
- **`CarControl`(`serviceId=13`)의 `0x8007` (`GROUP_UPDATE`):** 헤드유닛이 스마트폰에 현재 조작 가능한 `PRIMARY` `CarControlGroup`의 활성화 상태를 갱신하는 메시지다.

따라서 프로토콜 로거와 파서는 메시지 번호만으로 패킷을 분류해서는 안 되며, 반드시 `(serviceId, messageType)` 쌍으로 구분해야 한다. `DanpungCcProto`가 구현한 `serviceId=13`의 전체 메시지 교환 규격은 다음과 같다([DanpungCcProto.java](../../src/kr-lanes/DanpungCcProto.java)).

| 메시지 번호 | 이름 | 방향 | 페이로드 구조 (Protobuf 필드) | 상태 코드 · 처리 계약 |
|---|---|---|---|---|
| `0x8001` | `SET_REQUEST` | Phone → HU | `{1: CarProperty, 2: CarPropertyValue, 3: request_id(opt)}` | 영역·타입·범위·전면 여부·4중 큐 검사 후 `LocalClimate`로 전달 |
| `0x8002` | `SET_RESPONSE` | HU → Phone | `{1: CarProperty(원본 에코), 2: status, 3: request_id(opt)}` | `0` (`OK`), `-26` (`SET_FAILED`). 에러 세부 코드는 생략 |
| `0x8003` | `LISTEN_REQUEST` | Phone → HU | `{1: repeated CarProperty}` (래퍼 `{1: CarProperty}` 허용) | 최대 `64`건 파싱, 풍향 목록과 MAX A/C를 포함한 22개 슬롯 중 선언된 항목에 병합 |
| `0x8004` | `LISTEN_RESPONSE` | HU → Phone | `{1: repeated {1: CarProperty(원본 에코), 2: status}}` | `0` (`OK`), `-27` (`LISTENER_FAILED`)을 항목별로 응답 |
| `0x8005` | `CHANGE_EVENT` | HU → Phone | `{1: CarProperty, 2: CarPropertyValue(opt), 3: status}` | `1` (`AVAILABLE`, 값 포함), `2` (`UNAVAILABLE`, 값 필드 `2` 생략 가능) |
| `0x8006` | `ACTION` | Phone → HU | `{1: {1: action_id}}` | 숫자 진단 로그(`aactl ev=10`)에만 기록 |
| `0x8007` | `GROUP_UPDATE` | HU → Phone | `{1: CarControlGroup(PRIMARY)}` | 주행/잠금 쓰기 모드 변화 시 전송(`front()` 참일 때만, `enabled=0`은 2회 연속 디바운스). 다시 쓸 수 있는 버튼은 [변경 알림](#aa-climate-notice)에서 바로 켠다 |

> **네이티브 SDP 재작성 경로:** 순정 `GalReceiver`는 `VendorExtensionBase` 등록 시 서비스 이름을 그대로 내보낸다. `DanpungCarControl`은 서비스 이름을 `dpcc1:<hex>`(최대 60,000 hex 글자, 내부는 `0a L {08 0d, 7a L <CarControlServiceDescriptor>}`) 형식으로 선언하고, 네이티브 TX 탭이 Service Discovery 응답에서 `dpcc1:` 표식을 감지해 표준 서비스 ID `13` 엔트리로 치환한다([DanpungCcProto.java](../../src/kr-lanes/DanpungCcProto.java)).

<a id="100-r4-개발판의-풍향-표시와-직접-선택"></a>

#### 1.0.0-r4의 풍향 표시와 직접 선택

[AA의 공조 속성](../../src/kr-lanes/DanpungCcProto.java)에서 풍향은 같은 앞좌석 영역의 현재값(`356517121`)과 선택 목록(`356582673`)을 함께 사용합니다. 풍향을 배치한 경우만 목록을 선언합니다. 목록의 형식은 정수 배열(설정 유형 7, 값 필드 6)이며 얼굴 1, 발 2, 얼굴과 발 3을 전달합니다. [구독 처리](../../src/kr-lanes/DanpungCarControl.java)는 목록을 별도 슬롯 20에 보관합니다. 읽기 전용이므로 목록에 대한 SET은 거부하고 레일 버튼 수와 저장된 배치는 유지합니다.

순정의 방향 1·2·3은 각각 AA의 1·3·2에 대응합니다. 물리 패널로 바꾸면 현재값의 변화를 보고합니다. [DCore의 직접 조작](../../src/d-native/crates/d-core/src/climate/domain/commands.rs)은 일반 방향에서 AUTO가 켜져 있어도 현재값과 쓰기 권한을 확인하고 명령 27을 허용합니다. AA는 제상 중이거나 풍향이 불명확할 때 직접 쓰기를 막습니다. 기존 순환 명령 15의 권한과 CarPlay 경로는 유지합니다. [채널 회귀](../../tests/climate/AaListenRefreshTest.java)와 [공조 통신 검사](../../tests/climate/test_dcore_climate.py)가 이 구분을 확인합니다.

<a id="100-r3-개발판의-aa-공조-재구독과-일시-중지"></a>

#### 1.0.0-r4의 AA 공조 재구독과 일시 중지

[공조 채널](../../src/kr-lanes/DanpungCarControl.java)은 수신한 구독 요청마다 항목별 결과를 원래 순서로 응답한다. 같은 채널에서 화면에 보이는 제어 항목을 세 개 이상 포함한 같은 묶음을 매번 4초 이내에 다시 요청하면, 세 번째부터 동일한 값의 일괄 재전송을 합친다. 마지막 요청 후 3초가 지나거나 최초 보류 후 8초가 지나면 다음 정상 판독 때 한 번 전송한다. 실제 값의 변화는 [변경 알림](#aa-climate-notice)이나 정기 판독이 있을 때마다 계속 전달한다. 알림은 재구독 횟수와 보류 시간에 영향을 주지 않는다. 채널을 닫으면 보류한 전송은 폐기하고 새 채널의 첫 구독에는 전체 상태를 보낸다.

추가 구독 시 차량 판독이 일시적으로 실패해도 기존 항목은 마지막 정상 판독 후 2.5초까지 표시를 유지한다. 유효 시간이 지난 뒤 첫 실패 확인 시 해당 항목의 사용 불가 상태를 알린다. 판독 실패 뒤 저장된 표시값만으로 차량 쓰기를 허가하지 않는다. 화면의 전체 버튼을 비활성화하는 그룹 갱신은 1초 이상 떨어진 판독으로 확인한다.

한 수신기 세션에서 표시 항목이 세 개 이상이고 전체 항목의 구독을 10초 이내에 네 번 수락하면, [화면 협상](../../src/kr-lanes/DanpungAaSide.java)에서 다음 한 번의 연결만 공조 없이 시작할 수 있도록 예약한다. 기존 연결은 유지한다. 예약은 3분 뒤 만료되고, 사용자가 공조 설정을 바꾸거나 기본값을 복원하면 취소된다. 새 연결에서 예약을 소비할 때 공조 서비스와 공조용 화면 확장을 함께 생략한다. 다음 연결에서는 저장한 공조 설정과 배치를 다시 사용한다. 화면 밀도와 CarPlay 설정은 그대로다. 단일 속성 요청, 로그 기록을 켤 때 남기는 구독 내역, 주행 시간만으로 예약하지 않는다.

**공통 → 공조**에서 공조 요청을 제어한다. 스마트 버튼은 두 플랫폼의 공조 배치에서 각각 선택한다. **진단 → 이번 연결의 적용 결과**에서 현재 협상 상태를 확인한다. 시작 오류를 감시하는 `DanpungCcGuard`가 독립적으로 동작한다.

| 기록 | 해석 |
|---|---|
| `aactl ev=13 a=4` 또는 `a=5` | 중복 묶음 보류 시작 또는 갱신 시점 도달. `d`는 수신기 시작 후 경과한 초다. |
| `aactl ev=13 a=6` 또는 `a=7` | 일시 중지 예약 성공 또는 저장 실패. `b`는 묶음 수, `c`는 경과 밀리초, `d`는 수신기 시작 후 경과한 초다. |
| `aactl ev=2 a=9` | 이번 연결의 공조 등록을 생략했다. |

[공조 재구독 회귀 시험](../../tests/climate/AaListenRefreshTest.java)은 요청 순서, 단일 항목 추가, 판독 실패와 복구, 중복 요청과 채널 재개, 다음 연결의 공조 복원을 검사한다. [영상 상태와 연결 기록](wireless-provider.md#1-0-0-r3-aa-video)을 함께 확인한다.

### 2.2 왜 `0.9.2` 이전에는 Hero UI가 나타나지 않거나 크래시했는가

초기 실험(`0.8.1-r5` ~ `0.9.1`)에서 Hero 공조 레일이 비어 있거나 스마트폰 프로젝션 프로세스가 반복 종료되던 원인은 단계적 실차 와이어·폰 로그 분석으로 모두 수학적으로 규명되었다.

1. **`1920×722` Hero 트리거 기하 (`DanpungAaSide`):** 순정 Gen5W 전폭 영상 구성은 `1920×720` (`codec=1920×1080`, `height_margin=360`)이다. `DanpungAaSide`가 공조 활성 시 높이를 **`722`**(`height_margin=358`)로 선언하면 스마트폰의 `compatMode`가 해제되고 `isHeroLayout=true`, `hasVerticalRail=true`로 진입한다(`720` 표준 구성에서는 양옆 레일이 생성되지 않는다).
2. **메타데이터 탐색에서 최종 `PRIMARY` `CarControlGroup` 구조 확정:** `0.8.1-r5` 단계에서는 공개 프로토콜 사양의 `metadata = [METADATA_COMPACT_UI(1), METADATA_PREFER_STATUS_BAR(2)]`를 포함한 5종 배치 실험으로 호환 범위를 좁혔고, 최종 `CarControlService` 디스크립터는 최상위 `{f1: repeated CarPropertyConfig, f2: {f3: CarControlGroup(type=1 PRIMARY, repeated CarControl), f4: 1}}` 구조로 정착했다.
3. **`CarPropertyConfig` 필드 5 오해 해소 (`0.9.0` 돌파):** 초기 커뮤니티 프로토콜 추정치는 `CarPropertyConfig` 필드 `5`(와이어 태그 `0x28`)를 `property_type`으로 오기했으나, 실제 스마트폰 크래시 로그(`IllegalArgumentException: Unknown area type: 1` 및 `Unknown area type: 6291456`)에서 **필드 5가 `CarAreaType area_type`(`0=GLOBAL`, `2=WINDOW`, `3=SEAT`)**임이 입증되었다. `BOOL(1)`은 유효한 `VehicleAreaType` 값이 아니어서 즉각 크래시했고, `FLOAT(4)`/`INT(2)`는 우연히 유효한 영역 타입(`DOOR`/`WINDOW`)으로 오독되어 크래시는 피했지만 위젯 바인딩이 전부 실패해 빈 검은 레일만 그려졌다.
4. **실시간 스마트폰 파싱 덤프로 `CarPropertyConfig`·`CarAreaIdConfig` 최종 정합 (`0.9.2` 돌파):** `0.9.1` 실차 폰 로그에서 스마트폰이 파싱한 `CarPropertyConfig` 객체와 UI 컴포저(Compose)의 `ClassCastException` 10건의 원인이 전부 드러났다.

| `CarPropertyConfig` / `CarAreaIdConfig` 필드 | 잘못 보냈던 추정값 (`0.9.1` 이전) | 스마트폰 실제 파싱 규격 (`0.9.2+` 확정) | 수정하지 않았을 때의 결과 |
|---|---|---|---|
| `CarPropertyConfig.f1` (`0x08`) | VHAL `propertyId` | `propertyId` (`int32`) | 일치 |
| `CarPropertyConfig.f2` (`0x10`) | `access` (`3` / `1`) | **`valueType`**: `1=INT`, **`2=BOOL`**, `3=FLOAT` | `FAN`/`SEAT`가 `FLOAT(3)`으로 해석되어 `0x8005` `INT` 수신 시 `ClassCastException` |
| `CarPropertyConfig.f3` (`0x18`) | `change_mode` (`1` / `0`) | **`access`**: `0=NONE`, `1=READ`, `2=WRITE`, **`3=READ_WRITE`** | 제어 항목이 `READ(1)`로, 단위가 `NONE(0)`으로 오인됨 |
| `CarPropertyConfig.f4` (`0x22`) | `repeated CarAreaId` | `areaIds`: `GLOBAL={1:0}`, `SEAT={2:[bits]}`, `WINDOW={3:[bits]}` | 비-글로벌 영역에서 `f1` 생략 필수(기재 시 `GLOBAL`로 강제 치환됨) |
| `CarPropertyConfig.f5` (`0x28`) | `property_type` | **`areaType`**: `0=GLOBAL`, `2=WINDOW`, `3=SEAT` | `Unknown area type` 예외 또는 위젯 바인딩 실패 |
| `CarPropertyConfig.f6` (`0x32`) | `configArray` | 온도 `[165, 275, 5, 610, 830, 10]`, 단위 `[48]` | 일치 |
| `CarPropertyConfig.f7` (`0x3a`) | 범위 항목만 `{f1=area, f2=min, f3=max}` | **`areaIdConfigs`**: **`f2=maxValue`, `f3=minValue`** 및 **비범위 항목도 무경계 `{f1=area}` 필수** | `min > max`(`27.5/16.5`, `49/48`) 역전 및 비범위 8개 항목이 미지원 폴백으로 탈락해 Compose 크래시 |

5. **필수 동반 읽기 전용 속성 2종 추가:**
   - **`HVAC_TEMPERATURE_DISPLAY_UNITS` (`289408270`, `PAIR_UNITS = 18`):** `AREA_GLOBAL`, `valueType=1 (INT)`, `access=1 (READ)`, `configArray=[48]`, `areaIdConfigs=[{f1:{1:0}, f2:49, f3:48}]`, 값 **`48` (`UNIT_CELSIUS`)**. 각 `TEMPERATURE` 컨트롤의 `associated_property`(`f3`)에 연결된다.
   - **`IGNITION_STATE` (`289408009`, `PAIR_IGNITION = 19`):** `AREA_GLOBAL`, `valueType=1 (INT)`, `access=1 (READ)`, `areaIdConfigs=[{f1:{1:0}, f2:5(START), f3:0(UNDEFINED)}]`, 값 **`4` (`IGNITION_ON`)**. 미선언 시 스마트폰 공조 매니저가 시동 의존 속성을 준비 불능 상태로 보류했다. 두 읽기 전용 속성은 `away()`(DiPO 일시 단절) 중에도 `AVAILABLE`로 유지되며, `0x8001` 쓰기는 `R_UNDECLARED`로 거부한다.

### 2.3 왜 `0.9.2`에서는 아이콘이 떴는데 터치가 되돌아갔는가 (`0.9.3` 4대 해결)

`0.9.2`에서 Hero 좌·우 공조 레일이 마침내 크래시 없이 렌더링되었지만, 실차에서 버튼을 누르면 약 2초 뒤 화면이 원래 값으로 되돌아가고 운전석 온도가 숨겨지며 내기순환 해제가 동작하지 않았다. 실차 로그와 V039 시스템 분석으로 4가지 원인을 모두 해결했다.

1. **순차적 `0x8003` 구독 덮어쓰기 → 증분 병합 (`upsertHeard`):**
   - 스마트폰 Android Auto는 구독을 한 번에 보내지 않는다. 채널 13이 열리면 먼저 공조 항목들을 한 묶음으로 `0x8003` 구독하고, 약 `1.1~1.4초` 뒤 화면이 올라오면서 `UNITS (289408270)`와 `IGNITION_STATE (289408009)`를 각각 별도의 `0x8003`으로 추가 구독한다.
   - `0.9.2`의 `DanpungCarControl.listen()`은 새 `0x8003`을 받을 때마다 `heardPair` 배열을 통째로 교체했다. 그 결과 공조 15개 구독이 증발해 `diagLOk=1`(`IGNITION_STATE`만 남음)이 되었고, 차량 공조는 실제로 23건 중 22건 움직였음에도 스마트폰으로 회신되는 `0x8005`가 0건이 되어 AA의 낙관적 UI가 ~2.0~2.5초 뒤 초기값으로 되돌아갔다.
   - `0.9.3`부터 도입되어 `DCC4`에서 확장된 `upsertHeard()`가 최대 **21슬롯**(기본 속성 18개, 단위, 시동, 풍향 목록)에 신규·재구독 항목을 병합하며, 새로 들어온 항목만 `toldStatus=0`으로 초기화해 즉시 `0x8005`를 확인 송신하고 기존 구독은 그대로 보존한다([DanpungCarControl.java](../../src/kr-lanes/DanpungCarControl.java)).
2. **좌석 영역 비트마스크 vs Hero 레일 `side` 열거값 교정:**
   - 좌석 영역(`CarAreaId.f2`)은 실제 제어할 대상을 지정한다. 운전석은 `1`, 동승석은 `4`, 앞좌석 전체는 `5`, 뒷좌석 왼쪽과 오른쪽은 `16`, `64`다.
   - AA의 `CarControl` 필드 6은 레일 배치 선호도다. `1`은 자동 배치, `2`는 운전석, `3`은 동승석이다. 좌핸들 차량에서 왼쪽을 `2`, 오른쪽을 `3`으로 지정한다. 서비스 탐색과 연결 중 그룹 갱신이 [같은 인코더](../../src/d-native/crates/d-aa/src/control/discovery.rs)를 사용한다. 실제 시트의 제어 대상은 레일을 옮겨도 바뀌지 않는다.
   - 예전의 오른쪽 지정값 `1`은 버튼이 적은 레일로 첫 항목이 넘어갈 수 있었다. 예를 들어 1칸짜리 버튼을 좌 2개·우 3개로 저장하면 폰이 좌 3개·우 2개로 균형을 맞춘다. 저장된 배치 파일을 다시 만들 필요는 없다. 새 선언은 AA를 다시 연결할 때 적용된다.
3. **한국형 Gen5W 신형 온도 범위(`16.5..27.5 °C`) 및 V039 내기순환 해제(외기 유입) 정합:**
   - `IDATCService.isNewTempRange()`가 참인 한국형 Gen5W(`OPERABLE` 비트 30 `NEW_TEMP_BIT`)는 `LO=16.5 °C`(`33`, 원시 `0x01`/`14.5`), `HI=27.5 °C`(`55`, 원시 `0xfe`/`141.0`, 동승석 부호 확장 바이트 `-2.0`), 중간 `17.0..27.0 °C`(`0.5 °C` 단위, 원시 `6..26`)를 사용한다. `ClimateMap.celsiusRaw()`와 `DanpungCcProto.TEMPERATURE_CONFIG`를 이에 맞췄으며, 화씨 설정 스마트폰의 변환 오차를 흡수하기 위해 `16.0..28.5 °C` 입력을 허용 후 `16.5..27.5 °C`로 클램프한다.
   - 한국형 V039 순정 `DATCService`는 상태 읽기(`getVRClimateStatus(11)`)에서는 `1=내기 / 2=외기(또는 0)`를 돌려주지만, 쓰기(`setVRClimateStatus(11, val, 0)`)에서는 **`0 = 외기 유입(INTAKE_REC_OFF)`**, **`1 = 내기 순환(INTAKE_REC_ON)`**을 사용한다(`2`는 별도 USM 자동 외기 플래그). `ClimateMap`의 `RECIRCULATION = false` 명령을 `vr(11, 2, 0)`에서 `vr(11, 0, 0)`으로 교정해 AA와 CarPlay 공조 모두에서 외기 전환을 정합했다([ClimateMap.java](../../src/kr-cpclimate/java/kr/danpung/cpc/ClimateMap.java)).
4. **한국형 주행 중 전 항목 허용(`MOVING_OPS`)과 안전 잠금 유지:**
   - `LocalClimate.writeMode()`는 전면 앱(`com.google.android.projection.sink/.ui.MainActivity`), 통화/SCO 부재(`AudioManager.MODE_NORMAL && !isBluetoothScoOn()`), 후방카메라·후진 기어 부재(`isRearViewOn()==0 && isReverseStatus()==0`)를 먼저 검증한다. 하나라도 위반하면 즉시 `LOCKED (0)`이다.
   - 정차(`getGearPStatus()==1 && getVehicleSpeed()==0 && IRegulationManager.getStatus()==0`)이면 `ALL_CONTROLS (1)`, 주행 중이고 `ro.product.locale.region == "KR"`이면 `COMFORT_ONLY (2)`를 반환한다.
   - 주행 중 허용 마스크 `MOVING_OPS`는 `0.9.3`에서 22개 전 공조 연산(`0x7ffffe`)을 열었고, 직접 제어 연산이 확장되면서 `0.9.3-r1` `0x0ffffffe`(연산 `1..27`), `0.9.3-r2` `DCC3` `0xfffffffe`(연산 `1..31`), **`DCC4` `0x1fffffffeL`(64비트 `long`, 연산 `1..32` 핸들 열선 `SET_STEER_HEAT=32` 포함 전체)**로 확장되었다. 동시에 `DanpungCarControl.gate()`는 `Activity` 생존, 윈도우 포커스, 비디오 뷰 `VISIBLE`, 순정 `isCalling()` 및 카메라 뷰를 매 쓰기 직전 독립 검증해 안전 잠금을 유지한다.

### 2.4 선언 속성 전체 표 (`PAIRS 0..17` + 동반 읽기 전용 2종) 및 프리셋 `1..7` · `v2:` 커스텀 배치

[AA 제어 목록](../../src/d-native/crates/d-aa/src/control/catalog.rs)에는 기본 조작 18개와 세션에 따라 선택하는 MAX A/C가 있다. 온도 단위, 시동 상태와 선택 가능한 풍향 목록은 읽기 전용이다. 표의 온도는 신형 예시이며 [차량 판정](#101-r7의-차량별-온도-범위)에 따라 달라진다. 좌석별 표시 범위는 아래의 세션 시작 규칙을 따른다.

| `pair` | VHAL 속성 ID (10진 / 16진) | 속성 이름 | 영역 (`areaType` / `bits`) | 와이어 타입 · 접근 | 선언 범위 (`f3=min .. f2=max`) | 기본 레일 (`배치 1`) |
|---:|---|---|---|---|---|---|
| `0` | `358614275` (`0x15600503`) | `HVAC_TEMPERATURE_SET` (운전석) | `SEAT (3)` / `1` | `FLOAT (3)` · `RW (3)` | `16.5 .. 27.5 °C` (`configArray`: `0.5 °C` / `1 °F`) | 좌 (`SIDE_DRIVER=2`) |
| `1` | `358614275` (`0x15600503`) | `HVAC_TEMPERATURE_SET` (동승석) | `SEAT (3)` / `4` | `FLOAT (3)` · `RW (3)` | `16.5 .. 27.5 °C` (`associated_property = UNITS`) | 우 (`SIDE_PASSENGER=3`) |
| `2` | `356517120` (`0x15400500`) | `HVAC_FAN_SPEED` | `SEAT (3)` / `5` (`1\|4`) | `INT (1)` · `RW (3)` | `0 .. 8` (`compact` 시 `associated_property = AUTO`) | 우 (`1`) |
| `3` | `356517121` (`0x15400501`) | `HVAC_FAN_DIRECTION` | `SEAT (3)` / `5` | `INT (1)` · `RW (3)` | 무경계 `{f1=area}` (제어 `1/2/3`, 읽기 `1/2/3/4/6`) | 우 (`1`) |
| `4` | `354419973` (`0x15200505`) | `HVAC_AC_ON` | `SEAT (3)` / `5` | `BOOL (2)` · `RW (3)` | 무경계 `{f1=area}` | 우 (`1`) |
| `5` | `354419978` (`0x1520050A`) | `HVAC_AUTO_ON` | `SEAT (3)` / `5` | `BOOL (2)` · `RW (3)` | 무경계 `{f1=area}` | 좌 (`2`) |
| `6` | `354419976` (`0x15200508`) | `HVAC_RECIRC_ON` | `SEAT (3)` / `5` | `BOOL (2)` · `RW (3)` | 무경계 `{f1=area}` | 우 (`1`) |
| `7` | `354419977` (`0x15200509`) | `HVAC_DUAL_ON` (`SYNC`) | `SEAT (3)` / `5` | `BOOL (2)` · `RW (3)` | 무경계 `{f1=area}` | 좌 (`2`) |
| `8` | `320865540` (`0x13200504`) | `HVAC_DEFROSTER` (앞유리) | `WINDOW (2)` / `1` | `BOOL (2)` · `RW (3)` | 무경계 `{f1=area}` | 좌 (`2`) |
| `9` | `320865540` (`0x13200504`) | `HVAC_DEFROSTER` (뒷유리) | `WINDOW (2)` / `2` | `BOOL (2)` · `RW (3)` | 무경계 `{f1=area}` | 좌 (`2`) |
| `10` | `356517131` | 운전석 스마트/고정 열선 (`HEAT_DRV` / `SMART_SEAT_DRV`) | `SEAT (3)` / `1` | `INT (1)` · `RW (3)` | 열선은 `0~2` 또는 `0~3`, 통풍은 `−2~0` 또는 `−3~0`. 두 기능을 함께 고정하면 양방향 | 좌 (`2`) |
| `11` | `356517131` | 동승석 스마트/고정 열선 (`HEAT_PASS` / `SMART_SEAT_PASS`) | `SEAT (3)` / `4` | `INT (1)` · `RW (3)` | 열선은 `0~2` 또는 `0~3`, 통풍은 `−2~0` 또는 `−3~0`. 두 기능을 함께 고정하면 양방향 | 우 (`1`) |
| `12` | `356517131` | 뒷좌석 좌 열선 / 통풍 (`HEAT_RL`) | `SEAT (3)` / `16` | `INT (1)` · `RW (3)` | 사양과 잠금 확인 후 허용하는 좌석별 범위 | 좌 (`2`) |
| `13` | `356517131` | 뒷좌석 우 열선 / 통풍 (`HEAT_RR`) | `SEAT (3)` / `64` | `INT (1)` · `RW (3)` | 사양과 잠금 확인 후 허용하는 좌석별 범위 | 우 (`1`) |
| `14` | `354419984` (`0x15200510`) | `HVAC_POWER_ON` | `SEAT (3)` / `5` | `BOOL (2)` · `RW (3)` | 무경계 `{f1=area}` | 좌 (`2`) |
| `15` | `356517131` | 운전석 고정 통풍 (`VENT_DRV`, `v2:` 전용) | `SEAT (3)` / `1` | `INT (1)` · `RW (3)` | `−2~0` 또는 `−3~0`. 같은 좌석 열선과 함께 쓰면 양방향 | 커스텀 |
| `16` | `356517131` | 동승석 고정 통풍 (`VENT_PASS`, `v2:` 전용) | `SEAT (3)` / `4` | `INT (1)` · `RW (3)` | `−2~0` 또는 `−3~0`. 같은 좌석 열선과 함께 쓰면 양방향 | 커스텀 |
| `17` | `289408269` (`0x1140050D`) | `HVAC_STEERING_WHEEL_HEAT` (`STEER_HEAT`) | `GLOBAL (0)` / `0` | `INT (1)` · `RW (3)` | `0 .. 1` (2단 사양 시 `0 .. 2`, `STEER_MAX==0` 미장착 시 비선언/비활성) | 좌 (`2`) |
| `18` | `289408270` (`0x1140050E`) | `HVAC_TEMPERATURE_DISPLAY_UNITS` (`PAIR_UNITS`) | `GLOBAL (0)` / `0` | `INT (1)` · `R (1)` | `48 .. 49` (값 `48` 섭씨 고정) | 읽기 전용 |
| `19` | `289408009` (`0x11400409`) | `IGNITION_STATE` (`PAIR_IGNITION`) | `GLOBAL (0)` / `0` | `INT (1)` · `R (1)` | `0 .. 5` (값 `4` `ON` 고정) | 읽기 전용 |

- **7종 실용 프리셋 (`cc-layout 1..7`, 기본 `1`):** `1`(기본·좌 온도/우 풍량, `15`항목), `2`(운전석 공조 집중, `15`항목), `3`(열선·핸들 열선·성에 우선, `16`항목), `4`(핵심 `11`항목·시트 제외), `5`(최소 `3`항목 진단: 좌·우 온도 + 풍량), **`6`(`★추천 실속형`, `13`항목 + `FLAG_FAN_COMPACT` 컴팩트 풍량/암묵 `AUTO` 결합 + 앞좌석 스마트 시트 + `STEER_HEAT`)**, **`7`(`물리온도 제외 · 열선·스마트시트·풍량+AUTO 집중`, `13`항목, `FLAG_FAN_COMPACT` — 운전석·동승석 스마트 시트·핸들 열선·컴팩트 풍량+AUTO·내기·앞/뒷유리 성에·풍향·A/C·SYNC·2열 좌/우 열선·전원)**. 모든 프리셋이 동일한 검증 스키마(`BOOL=2`, `IGNITION_STATE`, 섭씨 단위, `1920×722` Hero)를 공유한다.
- **`v2:` 커스텀 배치 명세 (`cc-layout v2:<stepper|compact>:<leftCsv|->:<rightCsv|->`):**
  - 최대 길이 `200`자(`MAX_SPEC_LENGTH`), 최대 `20`개 컨트롤(`MAX_LAYOUT_CONTROLS`), 허용 ASCII 문자 `[A-Za-z0-9_,:-]`.
  - 20개 허용 토큰: `TEMP_DRV`, `TEMP_PASS`, `FAN_SPEED`, `FAN_DIR`, `AC`, `AUTO`, `RECIRC`, `DUAL`, `FRONT_DEF`, `REAR_DEF`, `SMART_SEAT_DRV`, `SMART_SEAT_PASS`, `HEAT_DRV`, `HEAT_PASS`, `VENT_DRV`, `VENT_PASS`, `HEAT_RL`, `HEAT_RR`, `STEER_HEAT`, `POWER`.
  - 동일 `pair` 중복 배치 및 같은 좌석의 `SMART_SEAT_*`와 `HEAT_*`/`VENT_*` 혼용은 [Rust 배치 파서](../../src/d-native/crates/d-climate-wire/src/aa_layout.rs), 관리 앱 `ClimateLayoutSpec.isValidSpec()`, `control.sh` 3계층에서 모두 거부한다. `compact` 모드에서 `FAN_SPEED`만 두고 `AUTO`를 생략하면 `hasImplicitAuto()`가 `AUTO`를 읽기/연관 속성으로 자동 선언한다. `STEER_MAX == 0`(핸들 열선 미장착 차량)일 때는 `STEER_HEAT`(pair `17`, VHAL **`289408269` `0x1140050d` `AREA_GLOBAL`**)를 SDP/그룹에서 비선언·비활성(`UNAVAILABLE`)으로 처리한다. 또한 현대 캐스퍼(`AX1`) 같은 **싱글존(단일 온도존) 차량**에서는 `DUAL/SYNC` 토글 및 동승석 독립 온도(`TEMP_PASS`)가 오동작하지 않도록 싱글존 `SYNC` 가드로 자동 비선언·비활성화한다.

---

## 3. `~10배` 고속화·무바운스 직접 액추에이터 제어 (`0.9.3` → `0.9.3-r1`)

`0.9.3`에서 17슬롯 구독 병합으로 실시간 `0x8005` 동기화가 살아나자, 이전에는 가려져 있던 **응답 지연과 중간 상태 바운스(아이콘 튐)**가 표면에 드러났다. 실차 타이밍 분석에서 확인된 6가지 병목과 `0.9.3-r1`의 구조적 해법은 다음과 같다.

### 3.1 병목 원인과 실측 지연

1. **순환 토글(`ops 5..8`, `op 15`)과 AA 고단계 우선 순환의 충돌:** Android Auto의 시트 열선 버튼은 `0 → 3 → 2 → 1 → 0` 순서로 목표값을 요청하지만, 기존 `AaClimateMap`은 `0 → 1 → 2 → 3 → 0` 순환 명령만 사용했다. 그 결과 앞좌석 열선 탭 4번 중 3번(`0→3`, `3→2`, `2→1`)이 **3회 순차 명령(`~1,413~1,440 ms`)**을 실행하며 중간에 꺼짐이나 엉뚱한 단계를 거쳤고, 뒷좌석도 2회 순차 명령(`~936~1,006 ms`)이 소요되었다. 반면 V039 순정 `IUSMService`와 `DATCService`는 처음부터 목표 단계를 1회에 직접 설정하는 API였다.
2. **진행 중 `0x8005` 중간 상태 송출(바운스):** 3단계 순환 도중 매 `CONFIRM` 폴링마다 `read()`가 `tell(reply)`를 무조건 호출해 `1`(+475 ms), `2`(+930 ms), `3`(+1,413 ms)을 그대로 스마트폰에 쏘아 버튼 표시가 뒤로 튀어 보였다.
3. **과도한 고정 확인 대기(`400 ms`) 및 쓰기 간격(`250/300 ms`):** 실제 V039 공조 하드웨어 반영은 **`75~115 ms` 이내**에 끝났는데도 첫 확인을 `400 ms`나 기다렸고, 연속 탭(`~150~170 ms` 간격)마다 `AA_HOLD_MS=250 ms`와 `WRITE_GAP_MS=300 ms`가 누적되었다.
4. **매 연결 서명 해시 재계산과 중복 사전 읽기:** 쓰기 직전에 별도 읽기 소켓을 항상 열었고, 매 `LocalSocket` 연결마다 `PackageManager.getPackageInfo(GET_SIGNATURES)` + SHA-256을 반복했다.

### 3.2 `0.9.3-r1` 직접 제어 파이프라인

```mermaid
sequenceDiagram
    participant Phone as Android Auto Hero UI
    participant CC as GPM DanpungCarControl
    participant LC as DiPO LocalClimate
    participant Car as CarClimate (DATC/USM)

    Phone->>CC: 0x8001 SET_REQUEST (예: 운전석 열선 0 -> 3)
    Note over CC: 동일 pair 대기 요청 있으면 이전 요청 OK(R_SUPERSEDED=16) 병합
    Note over CC: 신선 스냅숏(<=1,000ms) 재사용 후 packDirect(0, 3) 생성
    CC->>LC: DCC4 op=23, expected=0x0003 (12 B)
    Note over LC: 캐시 UID + 라이브 SO_PEERCRED 및 ActivityManager 검증
    LC->>Car: 단일 큐 전달 (AA_HOLD_MS=80ms 확인)
    Note over Car: 라이브 writeMode() · confirmSeat()/confirmSteer() 확인
    Car->>Car: IUSMService.setFrontSeatHeatDrvStep(8) 1회 호출
    Car-->>LC: status=1 (수락)
    LC-->>CC: DCC4 108 B 응답 (status=1)
    loop 변경 알림 또는 POLL_MS (상한 3,000 ms)
        CC->>LC: DCC4 op=0 (READ)
        LC-->>CC: 현재 스냅숏 (중간값은 hasPendingSet으로 0x8005 억제)
    end
    Note over CC: seen == expectLevel(3) 확정 및 큐 pop 직후 최종 0x8005 송신
    CC->>Phone: 0x8005 CHANGE_EVENT (level=3, AVAILABLE)
    CC->>Phone: 0x8002 SET_RESPONSE (status=0 OK)
```

| 최적화 축 | 변경 전 (`0.9.3`) | 변경 후 (`0.9.3-r1` / `0.9.3-r2`) | 구현 위치 |
|---|---|---|---|
| **직접 제어 연산** | 온도·풍량만 직접(`20..22`), 열선(`5..8`)·송풍방향(`15`) 순환 | 열선(`23..26`), 송풍방향(`27`), 통풍(`28..31`), 핸들 열선(`32`) 전부 현재값과 목표값을 한 단어에 담아 전송 | [plan.rs](../../src/d-native/crates/d-aa/src/control/plan.rs) · [AaClimateMap.java](../../src/kr-cpclimate/java/kr/danpung/cpc/AaClimateMap.java) · [commands.rs](../../src/d-native/crates/d-core/src/climate/domain/commands.rs) |
| **확인 폴링 주기** | 고정 `400 ms` | 적응형 `POLL_MS`. 1.0.4부터 변경 알림이 오면 바로 읽음 ([확인 기준](#aa-climate-confirm)). `CONFIRM_MS = 3,000 ms` | [work.rs](../../src/d-native/crates/d-aa/src/control/work.rs) |
| **쓰기 유지·최소 간격** | `AA_HOLD_MS = 250 ms` / `WRITE_GAP_MS = 300 ms` | `HOLD = 80 ms` / `WRITE_GAP_MS = 100 ms` (CarPlay `HOLD_MS = 2,500 ms` 불변) | [server.rs](../../src/d-native/crates/d-core/src/climate/server.rs) · [work.rs](../../src/d-native/crates/d-aa/src/control/work.rs) |
| **연속 탭 병합** | FIFO 4슬롯 순차 실행 | 같은 항목의 대기 요청은 최신 목표값으로 교체하고 기존 요청에 `0x8002 OK`와 `R_SUPERSEDED=16`을 기록한다. 이미 전송한 명령은 확인을 마친다. | [selection.rs](../../src/d-native/crates/d-aa/src/control/selection.rs) |
| **중간값 전송 억제** | `read()`마다 `tell()` 호출 | 처리가 끝나지 않은 항목은 보류한다. 큐에서 해당 항목의 마지막 요청을 빼면 `0x8002` 응답 전에 확정된 값이 바뀐 경우 `0x8005`를 보낸다. | [changes.rs](../../src/d-native/crates/d-aa/src/control/changes.rs) · [DanpungCarControl.java](../../src/kr-lanes/DanpungCarControl.java) |
| **사전 읽기와 전송 경로** | 매 쓰기마다 사전 읽기와 소켓별 SHA-256 검증 | 1초 이내 측정값으로 계획한 요청이 미전송(`status=2`)이고 값이나 명령이 바뀐 경우에만 한 번 다시 계산한다. `0.9.7-r3`부터 `libDAA.so`와 `DCore` 사이의 DCL1 경로를 쓰며 `DCore`에서 `SO_PEERCRED`를 검사한다. | [work.rs](../../src/d-native/crates/d-aa/src/control/work.rs) · [DanpungAaClimateClient.java](../../src/kr-lanes/DanpungAaClimateClient.java) |
| **지연 비교 (PC 모델)** | 앞열선 `~1,440 ms`, 단일 탭 `~510 ms`, 4연타 `~1,498 ms` | 앞열선 `~100~150 ms` (**~10배**), 단일 탭 `~100~150 ms` (**~4배**), 4연타 마지막 탭 뒤 `~120~200 ms` *(차량 실측 대기)* | [AaClimateRailTest.java](../../tests/climate/AaClimateRailTest.java) |

<a id="aa-climate-confirm"></a>

### 3.3 1.0.4의 AA 확인 기준과 연속 탭

1.0.3까지 `DCore`는 쓰기 후 `80 ms` 동안 차량의 응답과 관계없이 요청한 값을 보여 주었다. AA는 쓰기 `60 ms` 뒤에 처음 읽었으므로 이 값을 차량의 응답으로 받아들였다. 차가 명령을 따르지 않아도 휴대전화에 완료를 알렸고, 확인이 끝나기 전에 보낸 다음 탭은 `DCore`가 `BUSY`로 거절했다.

1.0.4의 `DCore`는 차량이 보고한 값만 돌려준다. 공조 채널은 [변경 알림](#aa-climate-notice)이 오면 바로 읽어 [완료 여부를 판정](../../src/d-native/crates/d-aa/src/control/work.rs)한다. 알림이 없을 때를 위해 쓰기 `62 ms` 뒤부터 다시 읽는다. 읽는 시점은 `DCore`가 차량을 확인하는 때(`60`, `120`, `200`, `320`, `520 ms`) 직후와 그 사이에 둔다. 이 읽기는 `DCore`가 기억하는 값을 가져오며 차량 조회를 늘리지 않는다.

수신기마다 명령 상태와 구독 타이머를 따로 둔다. [구독 갱신](../../src/d-native/crates/d-aa/src/control/refresh.rs)은 같은 항목 3개 이상의 반복 요청이 4초 이내 간격으로 들어올 때 세 번째부터 값의 재전송만 늦춘다. 마지막 요청 뒤 3초 또는 처음 보류한 뒤 8초 중 먼저 도달한 시점 이후 첫 정상 읽기에서 값을 보낸다. 구독 응답과 실제 변경은 즉시 처리한다. 채널을 다시 열면 지연 상태는 지우고 동일 수신기의 전체 재구독 이력은 유지한다.

- 값과 완료 응답은 차량이 보고한 뒤에 보낸다. 차량이 따르지 않은 명령은 `3초` 뒤 실패로 답하고 다시 보내지 않는다.
- 같은 버튼을 빠르게 다시 누르면 앞 명령이 확인될 때까지 기다린 뒤 보낸다. 쓰기 간격 `100 ms`와 한 번에 한 명령만 보내는 규칙은 그대로다.
- 쓰기 후 `500 ms`까지는 이전 값도 요청값도 아닌 값을 실패로 보지 않는다. `DCore`의 확인이 끝나지 않은 시간이다.
- 차량이 이미 답했어도 `DCore`의 되읽기가 늦으면 앞 명령의 확인이 열려 있어 다음 요청에 `BUSY`로 답한다. 이때 `DCore`는 차량에 아무것도 보내지 않는다. 채널은 그 요청을 실패로 답하지 않고 `40 ms`마다 다시 묻는다. 확인은 쓰기 후 `2,500 ms`면 끝나므로 `2,600 ms`까지만 기다린다. 요청마다 화면 검사와 `DCore`의 안전 검사를 새로 거친다.

[응답 시간 시험](../../tests/climate/AaClimateResponseTest.java)은 시간을 직접 조절하는 모의 차량으로 단일 탭, 연속 탭, 온도 여러 단계, 응답하지 않는 차량과 차에서 바꾼 값을 검사한다. 시험이 출력하는 시간은 모의 결과이며 실차 측정값이 아니다. AA의 완료 판정은 `DCore`가 요청한 값을 먼저 보여 주지 않아야 맞는다. [실제 `DCore` 시험](../../tests/climate/test_aa_climate_record.py)이 이 조건을 확인한다.

<a id="aa-climate-notice"></a>

### 3.4 차에서 바꾼 값의 AA 표시

1.0.3까지 AA는 `1초`마다 읽어서 버튼이나 다이얼로 바꾼 값이 최대 `1초` 늦게 보였다. 1.0.4는 `DCore`가 이미 제공하던 `DCL1 SUB/EVT`를 AA에서도 사용한다.

- [libDAA](../../src/d-native/crates/d-aa/src/climate.rs)가 요청 연결과 별도로 읽기 전용 알림 연결을 연다. 요청 연결에는 알림이 섞이지 않으므로 쓰기 응답을 놓치지 않는다.
- `danpung-cc-evt` 스레드는 알림을 기다렸다가 기존 작업 스레드를 깨우기만 한다. 값 읽기와 전송, 쓰기는 계속 작업 스레드 하나가 맡는다. 읽지 않은 알림이 있으면 더 받지 않는다.
- 알림은 `DCore`의 제한에 따라 `100 ms`에 한 번까지 온다.
- 버튼 묶음의 사용 가능 상태(`0x8007`)는 켤 때와 끌 때가 다르다. 카메라를 닫거나 전원을 켜서 다시 쓸 수 있게 된 버튼은 알림을 받은 판독에서 바로 켠다. 끄기는 이전처럼 `1초` 판독에서만 보낸다. 버튼 전체는 `1초` 이상 떨어진 두 판독이 모두 금지일 때 끈다. 그 사이에 허용이 돌아오면 처음부터 다시 센다. 그래서 짧게 끊긴 허용은 화면에 나타나지 않는다.
- `1초` 판독은 그대로 둔다. 알림을 놓쳤을 때의 대비이며 `DCore`가 차량 조회를 계속할 조건이기도 하다. 알림 연결만으로는 차량 조회가 이어지지 않는다.
- 휴대전화가 공조를 구독하고 AA 화면이 앞에 있으며 판독이 성공하는 동안에만 연결을 유지한다. 화면이 뒤로 가거나 전원이 꺼지는 중이거나 채널이 닫히면 연결도 닫는다. 연결이 끊기면 다음 정상 판독 뒤에 다시 연결한다.

`libDAA`가 알림을 지원하지 않는 이전 판이면 알림 스레드가 끝나고 `1초` 판독만 사용한다.

> **KitKat 4.4.2 `LocalSocket` FD 누수(`EMFILE`) 근본 해결 및 `DCL1` 이관:** `0.9.0` 장시간 주행에서 Android 4.4.2(API 19) `LocalSocketImpl.accept()`가 내부 `mFdCreatedInternally = true` 설정을 누락해 `s.close()`가 커널 FD를 닫지 않고 ~15.6분(약 936회 폴링) 만에 `RLIMIT_NOFILE=1024` `EMFILE`로 DiPO 전체가 마비되는 플랫폼 결함이 발견되었다. `0.9.1`부터 Java `LocalServerSocket`을 수용하는 `ProviderMain.closeAccepted()` 등이 `close()` 직전 `FileDescriptor`를 확보해 여전히 유효(`fd.valid()`)하면 `libcore.io.IoUtils.closeQuietly(FileDescriptor)`(폴백 `Libcore.os.close` → `android.system.Os.close`)로 커널 FD를 직접 회수하며, `0.9.7-r3` 공조 경로는 Java `LocalSocket` 자체를 제거하고 `libDAA.so`/`libDCarPlay.so` ↔ `DCore climate` 네이티브 `UnixStream` `DCL1` 레일로 완전 이관했다([ProviderMain.java](../../src/dp-usbwifi/kr/danpung/grt/ProviderMain.java) · [DanpungAaClimateClient.java](../../src/kr-lanes/DanpungAaClimateClient.java) · [연결 수정 사례](connection-fixes.md)).

---

## 4. 외기 온도·실시간 좌석 상태 기반 세션 시작 열선/통풍 자동 선택 및 `USM` + `BCM+VR` 이중 시트 백엔드

AA의 스마트 시트는 연결할 때 좌석별로 열선 또는 통풍을 고른다. 앞좌석은 고정 열선과 고정 통풍을 함께 지정할 수도 있다. 같은 좌석에 두 기능을 고정하면 한 속성에 음수와 양수 범위를 모두 선언한다. 음수는 통풍, 0은 꺼짐, 양수는 열선이다. 차량에 보내는 실제 명령은 별도로 검사한다.

### 4.1 `DCL1` / `DCC4` 26워드 공조 상태 프레임 규격

`0.9.7-r3`에서 `HKMC_GPM`(`DanpungAaClimateClient` → `DAaBridge`)과 `HKMC_DiPO`(`DCoreClimateClient` → `DCarPlayBridge`)는 모두 `DCore climate` 서버([`server.rs`](../../src/d-native/crates/d-core/src/climate/server.rs))와 `DCL1` 바이너리 프레임(8바이트 리틀엔디언 헤더 `DCL1` + `ver=2` + `op` + `len16`)으로 통신하며, 구 Java 추상 소켓(`kr.danpung.climate.v1`)은 완전히 제거되었다([DanpungAaClimateClient.java](../../src/kr-lanes/DanpungAaClimateClient.java) · [DCoreClimateClient.java](../../src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java) · [commands.rs](../../src/d-native/crates/d-core/src/climate/domain/commands.rs)).

- **요청 프레임 (12바이트 = `int32 × 3`):** `[0] MAGIC (0x44434334)`, `[1] op (0..32)`, `[2] expected` (`op == 0` 읽기는 반드시 `expected == -1`; `op >= 20` 직접 설정은 `packDirect(current, goal) = ((current & 0xff) << 8) | (goal & 0xff)`).
- **응답 프레임 (108바이트 = `int32 × 27`):** `MAGIC (0x44434334)` 뒤에 아래 **26개 워드(`0..25`)**가 뒤따른다.

| 응답 워드 인덱스 | 상수 이름 | 값의 범위 및 의미 | 비고 · 경계 조건 |
|---:|---|---|---|
| `0` | `STATUS` | `0`=읽기 성공, `1`=명령 수락, `2`=미전송(스테일/홀드/거부), `3`=실패 | `STATUS == 3`이면 워드 `1`이 실패 사유(`WHY_*` `1..11`)를 담고 나머지 값은 미확인 |
| `1` | `TEMP_HALF_C` | 운전석 목표 온도 (`0.5 °C` 단위 정수) 또는 `STATUS==3` 사유(`WHY`) | V039 신형 범위 `33..55`(`16.5..27.5 °C`), 구형 `34..64`(`17.0..32.0 °C`), 미상 `-1` |
| `2` | `FAN` | 송풍 단계 `0..8` (`0`=공조 꺼짐/정지) | 미상 `-1` |
| `3..6` | `DRIVER_HEAT` .. `REAR_RIGHT_HEAT` | 좌석별 열선 단계 (`0..3`, 2단 좌석은 `0/1/3`, 미지원·미상 `-1`) | 통풍 작동 중(`raw 3..5`)에는 열선 `0`으로 보고 |
| `7` | `CAN_WRITE` | 쓰기 정책 모드: `0=LOCKED`, `1=ALL_CONTROLS`, `2=COMFORT_ONLY` | `LocalClimate.writeMode()` 라이브 판정 |
| `8` | `PASSENGER_TEMP_HALF_C` | 동승석 목표 온도 (`0.5 °C` 단위) | `SYNC=1`이면 운전석 값 미러링; `DRIVER_ONLY=1`이면 `-1` |
| `9` | `AC` | A/C 컴프레서 (`0`/`1`/`-1`) | — |
| `10` | `AUTO` | AUTO 모드 (`0`/`1`/`-1`) | — |
| `11` | `FRONT_DEFROST` | 앞유리 성에 제거 (`0`/`1`/`-1`) | — |
| `12` | `RECIRCULATION` | 내기 순환 (`1`=내기, `0`=외기 유입, `-1`=미상) | 원시 `intake 0`/`2` 모두 `0`(외기), `1`은 `1`(내기) |
| `13` | `VENT_MODE` | 차량 송풍 방향 원시값 (`0`=AUTO, `1`=상단, `2`=상·하단, `3`=하단, `4`=하단·앞유리, `10`=앞유리) | `DanpungCcProto`가 AOSP 방향(`1/3/2/6/4`)으로 변환 |
| `14` | `SYNC` | 좌·우 온도 동기화 (`0`/`1`/`-1`) | — |
| `15` | `DRIVER_ONLY` | 운전석 단독 공조 (`0`/`1`/`-1`) | — |
| `16` | `REAR_DEFROST` | 뒷유리 열선 (`0`/`1`/`-1`, `IBCMListener` 수신) | — |
| `17` | `OPERABLE` | 추가 토글(`13..19`) 가능 비트 + 비트 `30` `NEW_TEMP_BIT` | `MOVING_OPS = 0x1fffffffeL`(64비트 `long`)과 함께 연산 `31`/`32` 판정에 부호 없는 시프트 `>>>` 사용 |
| `18..21` | `DRIVER_VENT` .. `REAR_RIGHT_VENT` | 좌석별 통풍 단계 (3단 `0..3`, 2단 `0..2`, 미지원·미상 `-1`) | 열선 작동 중(`raw 6..8`)에는 통풍 `0`으로 보고 |
| `22` | `AMBIENT_HALF_C` | 외기 온도 (`0.5 °C` 단위 정수, `-100..+140`) | **`AMBIENT_UNKNOWN = -9999`** (실제 `-0.5 °C`인 `-1`과 명확히 구분!) |
| `23` | `SEAT_CAPS` | **16비트 좌석 사양 마스크** (좌석 인덱스 `0=운전, 1=동승, 2=뒤좌, 3=뒤우`) | 비트 `0..3` 통풍 지원, `4..7` 통풍 3단, `8..11` 열선 지원, `12..15` 열선 3단 |
| `24` | `STEER_HEAT` | 핸들 열선 단계 (`0..STEER_MAX`, 미장착·미상 `-1`) | `BCMService` 핸들 열선 상태 조회 (`txSteer < 0`이면 `-1`) |
| `25` | `STEER_MAX` | 핸들 열선 최대 단계 (`0`=미장착/세터 없음, `1`=1단, `2`=2단) | `0`이면 `DanpungCarControl`이 `STEER_HEAT`(pair `17`)를 비선언·비활성 처리 (`STEP_STEER2_SHIFT = 12`) |

#### `DCC4` 연산 코드 (`op 0..32`) 및 `SEAT_CAPS` 비트 배치

| 연산 번호 (`op`) | 상수 | 동작 방식 | `expected` 인코딩 | 대응 OEM Binder 호출 |
|---|---|---|---|---|
| `0` | `READ` | 스냅숏 조회 | `-1` | `IDATCService` + `IUSMService` + `IBCMService` 캐시 읽기 |
| `1..4`, `9..10` | `TEMP_DOWN/UP`, `FAN_DOWN/UP`, `PASS_TEMP_*` | 레거시 1단계 증감 | 현재 워드 값 | `setFrontClimateControl` / `setVRClimateStatus` |
| `5..8`, `15` | `*_HEAT_NEXT`, `VENT_NEXT` | 레거시 순환(하위 호환 유지) | 현재 워드 값 | `set*SeatHeat*Step` / `vr(6, next, 0)` |
| `11..14`, `16..19` | `AC`, `AUTO`, `FRONT_DEFROST`, `RECIRC`, `SYNC`, `DRIVER_ONLY`, `REAR_DEFROST`, `POWER` | 토글 (`OPERABLE` 비트 검사) | 현재 워드 값 (`0`/`1`, 전원은 `FAN`) | `vr(9/8/10/11/22/5, ...)` / `front(24, ...)` / `rear(0/1)` |
| `20..22` | `SET_DRIVER_TEMP`, `SET_PASS_TEMP`, `SET_FAN` | **직접 목표 설정** | `packDirect(cur, goal)` | `front(28/29, raw)` / `vr(2, F, 2)` / `vr(5, step+1\|0, 0)` |
| `23..26` | `SET_DRIVER_HEAT` .. `SET_REAR_RIGHT_HEAT` | **직접 열선 설정** | `packDirect(cur, goal)` (`2단 high=3`) | `IUSMService.set*SeatHeat*Step(2\|6\|7\|8)` |
| `27` | `SET_VENT_MODE` | **직접 송풍 방향 설정** | `packDirect(curMode, carGoal)` | `vr(6, 1\|2\|3, 0)` (AA는 일반 풍향에서 AUTO 값이 알려진 경우) |
| `28..31` | `SET_DRIVER_VENT` .. `SET_REAR_RIGHT_VENT` | **직접 통풍 설정** (`op 31` `>>>` 필수) | `packDirect(curVent, goalVent)` | `IUSMService.set*SeatHeat*Step(2\|3\|4\|5)` |
| `32` | `SET_STEER_HEAT` | **직접 핸들 열선 설정** (`confirmSteer`) | `packDirect(curSteer, goalSteer)` (`0..STEER_MAX`) | `IVRService.set_StrgWhlHeated_Cmd_AVN(goalSteer)` |

`SEAT_CAPS`(워드 `23`)의 16비트 구성은 다음과 같다(`CarClimate.answer()`에서 해당 좌석의 `txSet*Seat < 0`이면 4개 니블의 해당 비트를 모두 마스킹해 쓰기 불가 좌석이 선언되지 않게 한다):

- **Bits `0..3` (`CAPS_VENT_SHIFT = 0`):** 통풍 지원 (`option == 5 || option == 6` && setter 존재)
- **Bits `4..7` (`CAPS_VENT3_SHIFT = 4`):** 3단 통풍 (`option == 6`)
- **Bits `8..11` (`CAPS_HEAT_SHIFT = 8`):** 열선 지원 (`option ∈ {1, 2, 5, 6}` && setter 존재)
- **Bits `12..15` (`CAPS_HEAT3_SHIFT = 12`):** 3단 열선 (`option == 2 || option == 6`)
- 예시: `{운전=6(3단열선+통풍), 동승=2(3단열선), 뒤좌=1(2단열선), 뒤우=2(3단열선)}` → `SEAT_CAPS = 0xbf11`; `{5, 6, 5, 6}` → `0xafaf`; `{1, 2, 5, 6}` → `0xaf8c`([AaClimateRailTest.java](../../tests/climate/AaClimateRailTest.java)).

### 4.2 외기 온도 획득 경로와 `USM` + `BCM+VR`(캐스퍼 `ax1_kr`, `climprobe v=1`) 이중 시트 백엔드

`IDATCService`에는 외기 온도를 돌려주는 동기 게터가 없다. 대신 `DClimateBinderMain`과 `DClimateListeners`가 등록하는 **`IDATCListener.onTemperatureInformation` (`code=0x1`)** 콜백이 등록 직후 `DATCService` 내부 캐시로 즉시 1회 동기 호출되고, 이후 외기 온도가 바뀔 때마다 `DCB1 LSN` 이벤트로 `DCore climate`에 실시간 전달된다. `DClimateListeners`는 `dataAvail() >= 20`일 때 뒤쪽 외기 온도 4필드(`ambientTempC`, `ambientStateC`, `ambientTempF`, `ambientStateF`)를 추출하고, `DCore` [`domain.rs`](../../src/d-native/crates/d-core/src/climate/domain.rs)의 `ambient_half()`가 다음 규칙으로 정합한다([DClimateListeners.java](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateListeners.java) · [domain.rs](../../src/d-native/crates/d-core/src/climate/domain.rs)):

- 상태 값이 **`0xffff` (`TEMP_NORMAL`)**이고 섭씨 환산값이 **`-50.0 .. +70.0 °C`** 범위일 때만 유효(`100000.0f` 센티널, `NaN`, `0xfe`/`0xff` 거부).
- 차량 단위가 화씨(`unit == 2`)이면 `(af - 32.0f) / 1.8f`를 우선 사용하고, 무효할 때 다른 단위로 폴백한다.

`0.9.7-r3`의 `DCore` 시트 정책([`seats.rs`](../../src/d-native/crates/d-core/src/climate/domain/seats.rs) · [`commands.rs`](../../src/d-native/crates/d-core/src/climate/domain/commands.rs))은 동일한 좌석 사양(`1..=6`)·상태(`2..=8`) 인코딩 위에서 차량에 따라 두 시트 백엔드 중 하나를 자동 선택한다:

1. **`USM` 백엔드 (`Backend::Usm` — 아이오닉 5/6 · 투싼 하이브리드):** `IUSMService` 4좌석 사양(`getFrontSeatHeat_*Option` / `getRearSeatHeat_*Option`) 중 하나라도 `1..=6`이거나 아직 미판독(`UNREAD`)이면 기존 `IUSMService` 상태 읽기(`get*SeatHeat*State`)와 직접 단계 쓰기(`set*SeatHeat*Step`)를 그대로 사용한다.
2. **`BCM+VR` 백엔드 (`Backend::BcmVr` — 현대 캐스퍼 `ax1_kr`):** `IUSMService` 4좌석 사양이 모두 판독되었고 전부 `0` 이하일 때, B-CAN `IBCMService` 좌석 사양·상태 또는 `IVRService.get_VR_SeatDrv_Option`이 유효하면 활성화된다(`DCB1 HELLO` 24바이트(헤더 8, 본문 16) `abi_ok_mask: u64`로 46개 `MethodId` 지원 비트 확인).
   - **사양 판정 및 보수적 추론:** 좌석별 `IBCMService` 사양(`1..=6`) → 운전석 `IVRService.get_VR_SeatDrv_Option` → 관측 상태(`2..=8`) 누적 추론(앞좌석은 유효 상태만 관측돼도 기본 2단 열선 `1`, 뒷좌석은 열선 상태 `6..=8` 직접 관측 시에만 개방, 3단은 중간 단계 `7` 열선/`4` 통풍 관측 시에만 승격) 순으로 결정한다.
   - **1열 `VR` + `BCM` 1회 폴백, 2열 `BCM` 쓰기:** 앞좌석(운전석·동승석)은 먼저 `IVRService`(`set_FLSeatHeatVRcmd_Cmd_AVN` / `set_FRSeatHeatVRcmd_Cmd_AVN`) 단수 명령을 보내고, 확인(Confirm) 되읽기가 목표에 도달하지 않은 유효한 다른 값일 때만 `IBCMService.requestSeatHeaterVentInfo` 4좌석 요청을 **정확히 1회(`fallback`)** 대체 전송한다. 뒷좌석은 `IBCMService` 요청만 사용한다.
   - **`climprobe v=1` 원시 진단:** `DCore climate`는 `/data/nemesis/danpung-control/d_climate.probe`(`0600`, 원자 교체)와 `DanpungClimate` 로그에 원시 `USM`/`BCM`/`VR` 사양·상태, 선택된 시트 백엔드, `caps`, 마지막 시트 쓰기 결과(`last_wr=seat,goal,method,rc,rb,ms fb=0|1`)를 숫자 전용으로 기록한다([server.rs](../../src/d-native/crates/d-core/src/climate/server.rs) · [seats.rs](../../src/d-native/crates/d-core/src/climate/domain/seats.rs)).
   - **상태와 기록 파일 저장:** `d_climate.detected`(장착·단수 판정)는 다음 부팅의 첫 화면에 쓰고 `d_climate.probe`·`d_climate.bridge`·`d_climate.txring`은 진단에 쓰므로 전원이 끊겨도 온전하도록 `fdatasync`를 마친 뒤 이름을 바꾼다. 저장 장치가 밀리면 이 동기화 한 번이 1초를 넘기도 한다. 앱에 답하고 도우미의 500 ms 응답 기한을 재는 스레드는 내용을 맡기기만 하고 `climate-disk` 스레드 하나가 차례로 쓴다. 파일마다 아직 쓰지 않은 가장 새 내용만 두므로 옛 상태가 새 상태를 덮지 않는다. 종료할 때는 맡긴 내용을 모두 쓰고 끝낸다. 그 전에 강제로 끝나면 앞 내용이 그대로 남는다([storage.rs](../../src/d-native/crates/d-core/src/climate/storage.rs)).

| 원시 값 (`raw`) | 의미 | 3단 열선+통풍 (`option=6`) | 2단 열선+통풍 (`option=5`) | 3단 열선 전용 (`option=2`) | 2단 열선 전용 (`option=1`) |
|---:|---|---|---|---|---|
| `2` | **OFF** | 열선 `0` / 통풍 `0` | 열선 `0` / 통풍 `0` | 열선 `0` | 열선 `0` |
| `3` | **통풍 1단 (LOW)** | 통풍 `1` (열선 `0`) | 통풍 `1` (열선 `0`) | 무효 (`-1`) | 무효 (`-1`) |
| `4` | **통풍 2단 (MID)** | 통풍 `2` (열선 `0`) | **미지원 — 무효 (`-1`)** | 무효 (`-1`) | 무효 (`-1`) |
| `5` | **통풍 3단 (HIGH)** | 통풍 `3` (열선 `0`) | **통풍 `2` (HIGH)** | 무효 (`-1`) | 무효 (`-1`) |
| `6` | **열선 1단 (LOW)** | 열선 `1` (통풍 `0`) | 열선 `1` (통풍 `0`) | 열선 `1` | 열선 `1` |
| `7` | **열선 2단 (MID)** | 열선 `2` (통풍 `0`) | **미지원 — 무효 (`-1`)** | 열선 `2` | **미지원 — 무효 (`-1`)** |
| `8` | **열선 3단 (HIGH)** | 열선 `3` (통풍 `0`) | 열선 `3`→AA `2` (HIGH) | 열선 `3` | 열선 `3`→AA `2` (HIGH) |

- **교차 모드 물리 버튼 정합 (`SeatAndSteerPolicy::snapshot()` / `raw_goal()`):** AA 세션이 열선으로 시작된 뒤 운전자가 물리 통풍 버튼(`raw 3..5`)을 켜거나, 통풍으로 시작된 뒤 물리 열선(`raw 6..8`)을 켠 경우에도 유효 사양 범위 내 반대 모드 원시값은 현재 보고값 `cur = 0`으로 정합된다. 이때 AA에서 해당 좌석을 켜면(`expected == 0`) `DCore` `plan()`과 `raw_goal()`이 단일 시트 단계 명령으로 즉시 전환할 수 있게 하면서도, `expected > 0` 스테일 경합이나 2단 좌석에 대한 불법 중간값(`raw 4`/`7`) 전송은 엄격히 차단한다([seats.rs](../../src/d-native/crates/d-core/src/climate/domain/seats.rs) · [seats.rs 스냅숏](../../src/d-native/crates/d-core/src/climate/domain/seats.rs) · [commands.rs](../../src/d-native/crates/d-core/src/climate/domain/commands.rs)).
- **뒷좌석 잠금 기능 안전 보류:** `IDATCService.supportARearLockSettings()`가 참(`rear_lock != 0`)인 차량에서는 동기 잠금 상태 게터가 검증되지 않았으므로 뒷좌석 열선·통풍을 노출하지 않는다([seats.rs](../../src/d-native/crates/d-core/src/climate/domain/seats.rs) · [commands.rs](../../src/d-native/crates/d-core/src/climate/domain/commands.rs)).

### 4.3 세션을 시작할 때의 시트와 온도 선언

[AA 제어 서비스](../../src/kr-lanes/DanpungCarControl.java)는 배치에 시트, 핸들 열선, 뒷유리 열선, 온도 또는 동기화가 필요하면 등록 전에 공조 자료를 한 번 요청한다. 초기 대기 상한은 350 ms다. [Rust 세션 계산](../../src/d-native/crates/d-aa/src/control/session.rs)은 이 응답과 저장 배치를 받아 통풍 선택, 단계·온도 범위, 최초 활성 항목, 실제 표시 항목을 한 번에 반환한다. 휴대전화로 보낸 그룹과 이후 변경 감지의 기준이 같은 결과를 사용한다.

| 조건 | AA의 첫 화면 |
| --- | --- |
| 앞좌석 사양 미수신 | 아직 정해지지 않은 축에 2단 범위를 예약한다. 장착이나 현재 상태를 추정해 버튼을 켜지 않는다. |
| 열선 또는 통풍 한 종류만 지원 | 해당 사양과 유효한 상태를 확인한다. 통풍 전용 좌석에는 양수 열선 범위를 만들지 않는다. |
| 열선과 통풍을 모두 지원하는 스마트 시트 | 실제 켜진 모드를 우선한다. 꺼져 있고 외기 온도가 기준 이상이면 통풍을 고른다. 기준은 `aa_seat_c`이며 초기값은 18°C다. |
| 같은 앞좌석에 두 버튼을 고정 | 한 속성에 실제 열선과 통풍의 단계 수를 각각 지정한다. 예를 들어 통풍 2단과 열선 3단이면 `−2~3`이다. |
| 온도 제어 미지원 | 최초 선언과 이후 갱신에서 운전석과 동승석의 온도 조작을 모두 비활성화한다. |

[공통 판정](../../src/d-native/crates/d-climate-wire/src/dcc4.rs)은 외기 온도를 0.5°C 단위로 비교하고 미수신 값 `-9999`를 제외한다. 표시에 쓰는 모드를 고르는 것만으로 시트를 작동시키지 않는다. 한쪽 모드만 표시하는 동안 차량 버튼으로 반대쪽을 켜면 표시 중인 모드는 0으로 보일 수 있다. 다음 연결에서 현재 상태를 다시 읽는다.

세션 도중에는 이미 선언한 범위 안에서 값과 활성 상태를 갱신한다. 늦게 도착한 3단 사양을 2단 표시 범위에 맞출 때에도 명령 직전 비교에는 실제 상태를 쓴다. [스마트 시트와 초기 선언 시험](../../tests/climate/SmartSeatSessionTest.java) · [구독과 재조회 시험](../../tests/climate/AaListenRefreshTest.java)

### 4.4 공조 반응 시간 기록

[DCore](../../src/d-native/crates/d-core/src/climate/server.rs)는 차량에 쓴 공조 명령이 끝날 때마다 `ccbind v=1 seq= role= op= target= goal= m= rc= rb= ms= fb= pre= car=`를 남긴다(1.0.4-r0). 전에는 좌석과 핸들 열선만 남겼다. 숫자만 적으며 로그를 켠 동안 `events.txt`와 `detail.txt`에 들어간다. 로그를 꺼도 USB에 남는 `climtx`에는 전처럼 좌석과 핸들 열선의 최근 8건만 있다.

쓰기 전에 거절된 명령은 이 줄이 없다. 거절은 폰 쪽 기록에만 있다. CarPlay는 `ccbind v=1 role=2 op= goal= why= wait=`의 `why`, Android Auto는 `aactl ev=9`의 `d`가 이유다. CarPlay의 `BUSY`는 곧 다시 요청하므로 남기지 않는다. Android Auto는 한 단계에서 처음 받은 `BUSY`만 `aactl ev=16`에 `d=104`로 남긴다.

| 필드 | 뜻 |
|---|---|
| `role` | `1`은 Android Auto, `2`는 CarPlay |
| `op` | [명령 번호](../../src/d-native/crates/d-climate-wire/src/dcc4.rs) |
| `target` | 좌석 `0`~`3`, 핸들 열선 `4`, 그 밖의 공조 `-1` |
| `pre` | 요청을 받은 때부터 OEM 쓰기까지의 밀리초. 안전 확인과 사전 조회 시간이다 |
| `car` | OEM 쓰기부터 목표가 차량 값에 처음 보인 때까지의 밀리초. 보이지 않았으면 `-1` |
| `rc` | OEM 쓰기의 결과. `0` 성공, `1` 잠김, 음수는 브리지 오류. `5`는 요청을 받고 최대 `500 ms` 안에 차량이 답하지 않았다는 뜻이다. 그 밖의 양수는 확인까지 가지 못한 [이유](../../src/d-native/crates/d-climate-wire/src/dcc4.rs)다 |
| `ms` | OEM 쓰기부터 다음 명령을 받을 수 있게 된 때까지의 밀리초 |
| `goal`, `rb` | 목표와 끝났을 때의 차량 값. 좌석은 OEM 원시값 |

DCore가 폰에 새 값을 알릴 때는 `ccbind v=1 evt= ev= ms= word= val= n= own=`을 남긴다. 폰이 둘이어도 한 줄이다.

| 필드 | 뜻 |
|---|---|
| `evt` | 알림 번호. CarPlay의 `role=2 evt=` 줄과 같은 번호로 잇는다 |
| `ev` | 바로 앞 1초 안에 받은 OEM 알림의 번호. `0`이면 알림 없이 정기 조회나 명령 확인으로 알았다 |
| `ms` | 그 OEM 알림을 받은 때부터 폰에 보낼 때까지의 밀리초. 없으면 `-1` |
| `word`, `val` | 바뀐 첫 [응답 워드](#41-dcl1--dcc4-26워드-공조-상태-프레임-규격)와 새 값 |
| `n` | 함께 바뀐 워드 수. 권한과 외기 온도만 바뀌면 이 줄을 남기지 않는다 |
| `own` | `1`이면 폰의 명령을 확인하는 중이었다 |

차량 버튼을 누른 때는 기록에 없다. OEM 알림이 브리지에서 DCore까지 오는 시간도 들어 있지 않다.

---

<a id="5-독립-화면-밀도aa_dpi와-aa-버전16--61-연동"></a>

## 5. Android Auto 화면 밀도와 공조

`1.0.3-r4`는 AA 6.1을 요청한다. 공통 공조를 끄면 AA 공조를 요청하지 않는다. 아래 표의 1.6은 이전 빌드와 호환 입력 시험을 위한 조건이다. 와이드 분할 공조를 켠 경우의 [영상·밀도·터치 조건](climate-103.md#순정-분할)을 함께 참고한다.

### 5.1 `DanpungAaSide` 판정 모델, 10.25" `realDensity=200` 호환, 캐스퍼 `MainActivity.az()V` 풀스크린 확장 · `1920×1080 (16:9)` 슈퍼샘플링 및 `216` DPI 마이그레이션

`DanpungAaSide`는 `GalConnectionSession.initGalReceiver()` 초입의 `begin()`에서 `persist.danpung.aa.climate`, `persist.danpung.aa.version`, `sys.danpung.cc.guard`, `persist.danpung.aa.dpi`를 1회 읽고, 순정 전폭 디스플레이 구성에 맞춰 `density()`와 `height()`(및 캐스퍼 비와이드 화면의 경우 `SurfaceView` 풀스크린 확장과 `1920×1080` 가상 슈퍼샘플링 해상도·터치 좌표계)를 조정한다([DanpungAaSide.java](../../src/kr-lanes/DanpungAaSide.java)).

- **12.3" 및 10.25" 와이드 (`1920×720@240`):** `12.3"`(`realDensity=167`)뿐 아니라 `10.25"`(`realDensity=200`) 와이드 화면도 순정 전폭으로 수용하여, `aa_climate=on`이면 `1920×722`(`height_margin=358`, `why=4`)로 Hero를 활성화하고 `aa_climate=off`여도 `aa_dpi`를 독립 적용(`why=3`)한다.
- **현대 캐스퍼(`AX1`) `1280×720` 패널(@240dpi, `MainActivity.az()V`에서 `SurfaceView` `1200×720 → 1280×720 MATCH_PARENT` 풀스크린 확장, 순정 AA 선언 `800×465` → `aa_climate=on` 시 `1920×1080 (16:9)` `1.5×` 무크롭 슈퍼샘플링):** 물리 패널은 `1280×720`(@240dpi)이지만 순정 GPM `activity_main.xml`은 `SurfaceView`(`iS`) 폭을 `800dp`(`1200×720`)로 고정하고 AA에 `800×465 @ 160 DPI`만 선언해 우측 80 px 여백이 남고 Hero 공조 레일이 열리지 않는다. `0.9.7-r3`에서는 5개 펌웨어 실물 대조를 거쳐 `MainActivity.az()V` 말미 훅(`fixCompactSurfaceLayout`)이 비와이드(`!bO()`)에서 `SurfaceView`와 고정 폭 부모 컨테이너의 `LayoutParams`를 **`MATCH_PARENT × MATCH_PARENT` (`1280×720` 풀스크린)**으로 확장하고 `OnLayoutChangeListener`로 실제 배치 크기와 화면 오프셋을 확정한다. 이어 `aa_climate=on`일 때는 **`1920×1080` (`16:9`, `realDensity=276`, `VIDEO_1920x1080` 안에서 `wMargin=0`, `hMargin=0`)** 무여백으로 선언한다. 이는 풀스크린 `SurfaceView` `1280×720`의 정확히 **`1.5×`**이므로 크롭·여백 없이 전체 화면을 채운다. 선언 밀도는 **`compactHeroDpi(aa_dpi) = round(aa_dpi × 1080 / 768)`**(`240→338`, `216→304`, `200→281`, `180→253`, `160→225`)로 높여 스마트폰이 보는 논리 Hero 높이를 `768 dp` 기준(오차 `1 dp` 이내)으로 유지한다. 터치는 SDP에 등록한 `1920×1080` 좌표계를 분자로, `MainActivity.az()V` 및 레이아웃 리스너가 확정한 실제 `SurfaceView` 크기(`1280×720`; 우측 레일 도달 불능을 유발하던 `DisplayMetrics` 폴백 완전 배제)를 분모로 삼아 정확히 `1.5×` 변환한다. 코덱 협상이 순정 Config 1(`800×465 160 DPI 30 fps`)로 떨어져도 SDP 터치 상한 `1920×1080`을 유지하며, 숫자 전용 원시 진단 `aadisp v=1`·`aacompact v=2`·`aatouch v=1`을 세션 상한 내에서 기록한다. 관리 앱 콤팩트 시뮬레이터(`ClimateLayoutSpec`)도 `ax1_kr` `1280×720` 패널을 같은 `1920×1080 (16:9)` 및 선언 밀도로 계산한다. 반면 `aa_climate=off`일 때는 순정 `800×465`/`800×480` 해상도를 유지하면서 `aa_version=1.6`이면 순정 `160` DPI를, 그 외에는 **`compactScaledDpi(dpi) = max(120, round(dpi * 160 / 240))`** 비례 축소 DPI를 선언한다. *(참고: 캐스퍼 AX1을 포함한 모든 차종의 `0.9.7-r3` 실차 테스트 수준 ③·④는 대기 중이다.)*

| `aaside` `why` 코드 | 조건 | 선언 해상도 (`height_margin`) | 선언 DPI (`realDensity` 유지) | `serviceId=13` 선언 |
|---:|---|---|---|---|
| `1` (`WHY_SETTING`) | 전폭 일치 · 공조 꺼짐(또는 `1.6`/가드) · `aa_dpi=240` | `1920×720` (`360`) / `800×465`(`800×480`) | `240`(와이드) / `160`(캐스퍼 컴팩트, 순정 SDP와 동일) | 미선언 |
| `2` (`WHY_SCREEN`) | 지원 전폭(`1920×720@240` 또는 `800×465`/`800×480`) 구성이 아님 | 원본 유지 | 원본 유지 | `DanpungCarControl` 별도 판정 |
| `3` (`WHY_DPI_ONLY`) | 전폭 일치 · 공조 꺼짐(또는 `1.6`/가드) · `aa_dpi ∈ {216, 200, 180, 160}` | `1920×720` (`360`) / `800×465`(`800×480`) | 와이드: 선택한 `aa_dpi` 단독 적용 / 캐스퍼 컴팩트: `aa_version=1.6`이면 `160` 유지, 그 외 `compactScaledDpi(dpi)` | 미선언 |
| `4` (`WHY_PHONE_DRAWN`) | 전폭 일치 · `aa_climate=on` · `aa_version!=1.6` · `!guarded` | **`1920×722`** (`358`) / **`1920×1080`** (`VIDEO_1920x1080` 여백 `0×0`, 캐스퍼 `16:9`) | 와이드: 선택한 `aa_dpi` (`240/216/200/180/160`) / 캐스퍼: `compactHeroDpi(aa_dpi)` (`338/304/281/253/225`, `real=276`) | 선언 |

- **독립성 보장:** `0.9.3-r1`에서 `WHY_DPI_ONLY = 3`이 분리되면서 `aa_dpi`는 `aa_climate=on`(`1920×722` Hero)과 `aa_climate=off`(`1920×720` 표준), 그리고 `aa_version=1.6` 폴백 모드 모두에서 완전히 독립적으로 적용된다(단, 캐스퍼 컴팩트 화면의 `aa_version=1.6`에서는 순정 `160` DPI 유지).
- **기존 입력의 해석** · 1.6 입력으로 실행하는 호환 시험은 서비스 13을 요청하지 않는 경로를 확인한다. 현재 [내부 정책](settings-reference.md)은 6.1을 요청한다.
- **`216` DPI 1회 자동 마이그레이션:** 기본값은 `DPI_DEFAULT = 216`이다. 구버전에서 업그레이드할 때 `settings.sh`(`ls_apply`)가 `/data/nemesis/danpung-control/dpi216.migrated` 표식이 없는 경우에만 기존 `aa_dpi`를 원자적으로 `216`으로 1회 변환하고 표식을 남긴다. 이 표식은 `settings.conf`와 함께 일반 `Uninstall`에서도 보존되므로, 사용자가 이후 직접 `240`/`200`/`180`/`160`으로 바꾼 선택은 재부팅·업데이트·재설치 뒤에도 덮어쓰이지 않는다([설정 상세](settings-reference.md)).

### 5.2 DPI별 `dp` 계산과 좌·우 Hero 공조 레일 수용량

공조 `PRIMARY` 그룹은 차량이 요청한 항목 순서와 좌우 선호를 보낸다. 최종 위치와 더보기 구성은 폰이 정한다. 관리 앱은 `0.9.4-r5`부터 오른쪽의 예상 여유가 부족하면 저장된 해상도·DPI로 오른쪽 마지막 항목부터 왼쪽 마지막에 옮겨 양쪽에 모두 들어가는지 먼저 계산한다. 왼쪽에도 공간이 없으면 이동을 제안하지 않는다. 사용자가 제안을 선택한 경우에만 결과를 저장하고, 다음 AA 세션이 같은 배치 파일을 읽는다. 좌석 동작의 대상과 위젯의 좌우 표시는 별개다.

영상 설정의 시계·배터리·신호·헤드유닛 복귀 항목은 헤드유닛이 해당 기능을 제공하는지 알리는 수단이다. 폰이 제공하는 이 네 항목 전체를 지정한 모서리로 옮기는 필드는 현재 단풍의 송신 경로와 대조한 공개 프로토콜에서 확인되지 않았다. [영상 채널의 UI 설정](https://github.com/mrmees/open-android-auto/blob/main/docs/channels/video.md)

기준 차량 디스플레이의 물리 밀도는 `167 ppi`이며, `scale = dpi / 160`이다. 실차 측정 기준 Hero 좌·우 공조 레일과 중앙 앱 독 폭은 각각 `92 dp`, 단일 토글 버튼 피치는 약 `76~80 dp`, 세로 `+ / 값 / -` 스테퍼 높이는 약 `186~190 dp`다.

| `aa_dpi` | 스케일 (`dpi/160`) | 공조 켜짐 `1920×722` (`dp`) | 공조 꺼짐 `1920×720` (`dp`) | `48 dp` 물리 터치 크기 (`167 ppi`) | 레일 폭 (`92 dp`, `px`) | 중앙 콘텐츠 폭 (`px / dp`) | Hero 조건 (`w ≥ 1280 dp`) | 좌측 레일 (`1S+kB` 예상) | 우측 레일 (`2S+kB` 예상) | 비고 |
|---:|---:|---:|---:|---:|---:|---:|---|---|---|---|
| *(260 비제공)* | `1.625` | `1181.5 × 444.3` | `1181.5 × 443.1` | `11.9 mm` | `150 px` | `1470 / 905` | **불충족 (`< 1280 dp`)** | `1S+3B` (4) | `2S+0..1B` (2~3) | `1280 dp` 기준 미달로 미제공 |
| **`240`** (순정) | `1.500` | `1280.0 × 481.3` | `1280.0 × 480.0` | `11.0 mm` | `138 px` | `1506 / 1004` | 충족 (`1280.0 dp`) | `1S+3..4B` (4~5) | `2S+1B` (3, A/C 축소) | 글자·버튼 최대, 순정 화면 크기 |
| **`216`** (**기본**) | `1.350` | `1422.2 × 534.8` | `1422.2 × 533.3` | `9.9 mm` | `124 px` | `1548 / 1147` | **실차 검증 완료** *(국내형 아이오닉 5 NEEV 기준)* | **`1S+4B` (5)** *(실차 확인)* | **`2S+2B` (4)** *(실차 확인)* | 가독성·표시량 최적 균형 (기본값) |
| **`200`** | `1.250` | `1536.0 × 577.6` | `1536.0 × 576.0` | `9.1 mm` | `115 px` | `1575 / 1260` | 충족 (`1536.0 dp`) | `1S+4..5B` (5~6) | `2S+2B` (4, 여유) | 넓은 지도·목록 표시 |
| **`180`** | `1.125` | `1706.7 × 641.8` | `1706.7 × 640.0` | `8.2 mm` | `104 px` | `1608 / 1429` | 충족 (`1706.7 dp`) | `1S+5..6B` (6~7) | `2S+3B` (5, 송풍방향 포함) | 고밀도 항목 표시, 작은 터치 크기 |
| **`160`** (최대 밀도) | `1.000` | `1920.0 × 722.0` | `1920.0 × 720.0` | `7.3 mm` | `92 px` | `1644 / 1644` | 충족 (`1920.0 dp`) | `1S+6..7B` (7~8) | `2S+4B` (6) | 1:1 화소 밀도, 최대 항목·최소 터치 크기 (`0.9.4-r2` 추가) |

앞좌석의 고정 열선과 통풍을 둘 다 선택하면 AA는 같은 좌석의 온도 속성 하나를 버튼 두 개로 펼칩니다. 운전석은 열선 다음 통풍, 조수석은 통풍 다음 열선입니다. 두 항목은 편집기에서 함께 이동하고 하나씩 제거할 수 있습니다. 저장된 배치에서 두 항목이 떨어져 있으면 왼쪽 레일부터 읽어 처음 나온 위치에 표시합니다. 편집기를 여는 것만으로 저장값을 바꾸지 않습니다.

*(위 표의 좌·우 레일 수용량은 기본 `배치 1` 순서 기준이며, `2 상단 스크린샷 `aa-climate-hero.png`의 프리셋 7 계열[물리 온도 제외, 좌 5·우 5] 예시와는 별개다. 배치 1에서 좌측 `SIDE_DRIVER=2`는 운전석 온도, 운전석 시트, `SYNC`, 앞유리 성에, 뒷유리 열선, 뒤좌 시트, 전원, `AUTO`; 우측 `SIDE_PASSENGER=3`은 동승석 온도, 동승석 시트, 풍량, `A/C`, 송풍 방향, 내기순환, 뒤우 시트 순으로 배치된다.)*

---

## 6. 스마트폰 GMS Phenotype 활성화·원상 복구와 음성 공조 경계

### 6.1 왜 따옴표 없는 `--es user *` ADB 명령이 조용히 실패했는가

구글 Android Auto `Hero` 세로 공조 레일은 일반 스마트폰에 기본 비활성화되어 있어, 테스트 시 Google Play 서비스(GMS)의 Phenotype `FLAG_OVERRIDE` 브로드캐스트로 활성화해야 한다. 초기 시험에서 다음 형태로 실행한 명령이 아무 오류 없이 무시되는 현상이 발생했다:

```sh
# 잘못된 예 (쉘 글로빙 버그!)
adb shell am broadcast -a com.google.android.gms.phenotype.FLAG_OVERRIDE ... --es user "*" ... com.google.android.gms
```

**원인:** PC 셸이 큰따옴표 `"`를 벗긴 뒤 원격 안드로이드 셸(`/system/bin/sh -c`)에 그대로 `user *`를 전달한다. `adb shell`의 기본 작업 디렉터리는 안드로이드 루트 **`/`**이므로, 안드로이드 셸이 따옴표 없는 `*`를 `/` 아래의 최상위 디렉터리 이름(`acct apex bin ...`)으로 글로빙(globbing)한다. 그 결과 `--es user acct`가 되고, 다음 토큰 **`apex`**가 `am broadcast`의 대상 패키지로 해석되어(`pkg=apex`) `com.google.android.gms` 브로드캐스트가 통째로 폐기되었다.

### 6.2 정확한 활성화 및 원상 복구 명령 (바깥 `"..."` + 안쪽 `'*'` 필수)

로컬 PC 셸과 원격 안드로이드 셸(`/system/bin/sh -c`) 양쪽의 글로빙을 막기 위해 원격 명령 전체를 바깥 큰따옴표 **`"..."`**로 감싸고 `--es user` 값을 안쪽 작은따옴표 **`'*'`**로 보호해야 하며, 모의 공조 시뮬레이터(`herosim_enabled`, `herosim_hmg_temp_enabled`)와 호환 모드 킬스위치(`SystemUi__compat_mode_kill_switch`)를 `false`로 명시해야 실제 차량 `serviceId=13` 데이터와 연결된다.

- **활성화 명령:**

```sh
adb shell "am broadcast -a com.google.android.gms.phenotype.FLAG_OVERRIDE --es package com.google.android.projection.gearhead --es user '*' --esa flags HeroFeature__enabled,HeroFeature__car_controls_enabled,HeroFeature__force_hero_layout,HeroFeature__herosim_enabled,HeroFeature__herosim_hmg_temp_enabled,SystemUi__compat_mode_kill_switch --esa values true,true,true,false,false,false --esa types boolean,boolean,boolean,boolean,boolean,boolean com.google.android.gms"
adb shell am force-stop com.google.android.projection.gearhead
```

- **원상 복구 명령 (`FLAG_OVERRIDE false` + `CLEAR_FLAG_OVERRIDES`):**

```sh
adb shell "am broadcast -a com.google.android.gms.phenotype.FLAG_OVERRIDE --es package com.google.android.projection.gearhead --es user '*' --esa flags HeroFeature__enabled,HeroFeature__car_controls_enabled,HeroFeature__force_hero_layout,HeroFeature__herosim_enabled,HeroFeature__herosim_hmg_temp_enabled,SystemUi__compat_mode_kill_switch --esa values false,false,false,false,false,false --esa types boolean,boolean,boolean,boolean,boolean,boolean com.google.android.gms"
adb shell "am broadcast -a com.google.android.gms.phenotype.CLEAR_FLAG_OVERRIDES --es package com.google.android.projection.gearhead --es user '*' com.google.android.gms"
adb shell am force-stop com.google.android.projection.gearhead
```

공통 공조를 켜 두면 단풍이 화면 양쪽에 공조를 요청합니다. 순정 와이드 분할은 분할 공조 요청도 켜야 합니다. 무선 AA 연결만 사용한다면 휴대전화의 추가 공조 설정은 필요하지 않습니다. 공조 레일 표시와 원복은 [스마트폰 공조 설정](../ADB_KO.md)에서 확인하세요.

### 6.3 음성 공조 제어 경계 (Google Gemini vs 현대 순정 음성인식)

실차에서 42.8초 분량의 Android Auto Google Gemini 음성 세션을 분석한 결과, **스마트폰 프로젝션 기반 Android Auto의 Google Gemini / Assistant는 차량 공조(HVAC) 제어 명령을 지원하지 않는다**(구글 측 제한으로 차량 내장 AAOS 전용). 따라서 Android Auto 연결 상태에서 음성으로 온도·풍량·열선·성에 제거를 조작하려면 스티어링 휠 음성인식 버튼을 길게 누르지 말고 **짧게 눌러** 현대 순정 한국어 음성인식을 호출해야 한다. 순정 음성인식은 Android Auto 연결을 끊지 않고 차량 `DATC`/`USM`을 직접 제어하며, 변경된 상태는 `0x8005`로 Hero 공조 레일에도 자동 반영된다.

---

## 7. CarPlay 공조 (`iOS 26+`), CarPlay 테마 및 `d-danpung-cp` · `DiPlay` 기반 5대 확장

<a id="heating-startup"></a>

### 개발판 0.9.9-r3의 열선 초기 상태와 운전석 팝업

핸들·뒷유리 열선은 Android Auto와 CarPlay가 같은 순정 BCM 상태를 사용합니다. 부팅 중에는 첫 리스너 등록 시 두 값이 모두 미상(`-1`)이고, 이후 일괄 응답으로 순정 캐시만 채워질 수 있습니다. 물리 버튼을 누르면 두 값을 함께 알리는 경로가 있어 한쪽 조작 뒤 두 버튼이 동시에 살아날 수 있습니다.

- **공통 브리지**의 [DClimateListeners](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateListeners.java)는 누락된 값이 있으면 시작 후 2·5·12·25·60·120초가 지난 뒤 유휴 시점에 별도 리스너로 순정 캐시를 읽고 해제합니다. 두 값이 확인되면 종료합니다. 원래 리스너의 최신 응답이 우선하며, 순정 서비스가 바뀌면 이전 값을 버립니다. 상태 확인을 위해 장치를 조작하지 않습니다.
- **Android Auto**에서 핸들 열선과 뒷유리 열선은 현재 값을 읽기 전까지 사용 불가입니다. 실제 값이 들어오면 꺼짐도 유효한 값으로 보내고(`0x8005`), 전면에서 조작이 허용된 버튼을 활성화합니다(`0x8007`). 핸들 단계는 연결할 때 선언한 범위와 차의 사양을 모두 따릅니다.
- **CarPlay**에서 뒷유리(`545`)와 핸들(`571`)은 초기값이 없으면 `NO_VALUE`로 응답합니다. 구독 중 실제 값이 도착하면 `updateNotify`로 보냅니다.

운전석 팝업에 모이는 버튼을 줄이기 위해 [공조 목록](../../toolchain/native-features/cp_catalog.py)에서 AUTO와 상체·하체 송풍을 앞좌석 공용(`seat_front`)으로 지정했습니다. 풍량과 운전석 온도·시트는 기존 위치를 유지합니다. 세 항목 중 하나라도 사용하면 HVAC 액세서리 버전을 `2.<code>`로 구분합니다. 표준·테마 모드 모두 전체 22개 항목의 선택과 제어를 유지하며 사용자 프리셋은 변경하지 않습니다. 실제 배치와 터치 영역은 iPhone이 결정하므로 전체 화면과 운전석 팝업을 함께 확인해야 합니다.

다음 `7.1~`7.3은 r1까지의 LIVI 기반 통합 스위치와 C 훅 설계 기록을 보존합니다. `0.9.7-r2`에서 `cp_climate`는 공조를, `cp_theme`는 준비된 무선 세션의 S1/S2 선택을 분리 제어하도록 재편되었으며, **`0.9.7-r3`에서는 `[patch.2]`·`[patch.3]` Micro-ABI v2 앵커에 결합하는 `libDCarPlay.so`(`d-carplay` + 내부 크레이트 `src/d-native/crates/d-danpung-cp` + [`third_party/diplay-derived`](../../third_party/diplay-derived/NOTICE.md))가 `SETUP(offer) → /info` 및 `/info → SETUP` 양순서 승인을 복원하고 아래 5대 CarPlay 기능을 추가 제공**합니다. [네이티브 세션](../../src/d-native/crates/d-carplay/src/arm/session.rs) · [양방향 승인](../../src/d-native/crates/d-carplay/src/admit.rs) · [DiPlay 파생 크레이트](../../third_party/diplay-derived/NOTICE.md)

| `0.9.7-r3` 신규 CarPlay 기능 | 설정 키 (기본값 · 허용값) | 구현 계층 및 동작 요약 |
|---|---|---|
| **1. 화면 UI 배율 조정** | `cp_scale` (`100` · `85\|92\|100\|108\|115`) | `dcp-geometry`(`CarPlayDisplayScale`) 및 `d-danpung-cp`가 무선 CarPlay `/info` 표시 해상도·배율을 짝수 픽셀 정렬로 스케일링해 지도 표시 면적(`85/92%`) 또는 글자 가독성(`108/115%`)을 조절 |
| **2. 독 · 상태바 위치 선택** | `cp_dock` (`auto` · `auto\|bottom\|left`) | `d-danpung-cp`가 `viewAreaStatusBarEdge`를 제어해 모드 기본(`auto`), 하단 독(`bottom`, 좌·우 공조 온도 바 노출), 좌측 세로 독(`left`, 세로 지도 영역 확장)을 선택 |
| **3. 최대 프레임레이트 제한** | `cp_fps` (`60` · `60\|30`) | `dcp-info`(`AirPlayInfoPlist`)가 `/info` `maxFPS`를 `60 FPS`(기본 부드러움) 또는 `30 FPS`(발열·무선 전파 혼잡 구간 안정성 우선)로 선언 |
| **4. 내비 안내음 볼륨 감쇄** | `cp_nav_db` (`0` · `0\|3\|6\|9\|12`) | CarPlay 101번(`AltAudio`) 내비 안내음 PCM 출력에 `0 dB`(무보정) 또는 `-3/-6/-9/-12 dB` 디지털 감쇄를 적용해 음악 대비 과도한 안내음 음량 편차를 완화 |
| **5. 실시간 차량 상태 · CarPlay Ultra 연동 (r3 기록)** | `cp_vehicle` (`on` · `on\|off`) | `d-danpung-cp`와 `VehicleState`가 실시간 차량 상태 피드 및 CarPlay Ultra 차량 앱 연동을 개방(`on`)하거나 차량 상태 데이터 송신을 차단(`off`) |

![무선 CarPlay 공조·세로 테마 동시 적용 화면](../images/cp-climate-theme.png)

*무선 CarPlay 공조·세로 테마 동시 적용 화면(좌측 운전석 온도 `23.0°`·세로 도크, 우측 동승석 온도 `23.0°`, 지도 마스킹됨 — 국내형 아이오닉 5 NEEV 기준).*

### 7.1 네이티브 `libCarPlayCore.so` 훅 (`cpc.h` · `seg.S` · `hooks.c`)

네이티브 공조·테마 세그먼트([cpc.h](../../src/kr-cpclimate/native/cpc.h) · [seg.S](../../src/kr-cpclimate/native/seg.S) · [ARM 훅 진입점](../../src/d-native/crates/d-carplay/src/arm/mod.rs))는 `libCarPlayCore.so` 옆에 매핑되는 독립 ARMv7 Thumb 코드이며, **전역 변수와 `libc` 의존이 전혀 없다**. 모든 라이브러리 함수·GOT 심볼은 위치 독립 상대 오프셋 테이블 `cpc_table`(`T_COUNT = 43`)로 참조하고, 파일 I/O·`flock`·`clock_gettime`·`getpid`는 `seg.S`의 직접 ARM EABI 시스템 콜 래퍼 `cpc_sys3`(`svc #0`)로 수행한다.

1. **동시 승인 게이트 (`gate_state` / `cpc_gate` / `cpc_theme_gate`):**
   - `0.9.5-r5`에서는 `gate_state()`가 루트 소유 설정 플래그 **`/data/nemesis/danpung-control/cpclimate.on`과 `cptheme.on`이 둘 다 존재**하고 DiPO 내부 `files/danpung-cpc.ready` 파일의 PID가 `sys_getpid()`와 일치할 때만 통과한다(테마 게이트는 추가로 PID 일치 `danpung-theme.ready`와 유효한 `0x4301` 프레임 `danpung-theme.reply`를 요구한다).
   - 어느 한쪽이 비활성이거나 `sys.danpung.cptheme.guard`가 발동했거나 CarPlay 화면 폭이 `1280` 미만(캐스퍼 등)인 경우, **CarPlay 공조와 테마를 함께 보류**하고 순정 CarPlay 레이아웃으로 연결한다(Android Auto 공조는 독립 유지).
2. **3개 네이티브 접점 (`seg.S` → `hooks.c`):**
   - **`cpc_stub_info` (`/info` 응답):** `active_theme && (approved & 3u) == 3u` 조건으로 **테마와 공조가 같은 세션에서 함께 승인된 경우에만** 바이너리 plist([vspi.bplist](../../src/kr-cpclimate/data/vspi.bplist), `themeonly=0`)를 `vehicleStateProtocolInfo`에 주입하고 `sourceVersion="950.7.1"`을 설정한다(`vspi-theme.bplist` 단독 경로는 `0.9.4-r5`에서 제거되어 당시 `0.9.5-r5`에서도 사용하지 않는다). 이때 `0.9.5-r1`부터 도입된 **CarPlay 공조 커스텀 배치**(`/data/nemesis/danpung-control/cpcc.layout`, `v1:<decimal>`, 기본 `v1:131071`, 상한 `4194303`)를 차량 실측 장비 마스크(`danpung-cpc.caps`)와 교집합으로 결합해 네이티브 `cpcc_group()`과 Java [`CpClimateCatalog.filter()`](../../src/kr-cpclimate/java/kr/danpung/cpc/CpClimateCatalog.java)가 선택한 공조 서비스만 광고한다. 와이드 메인 디스플레이에는 하단 독(`viewAreaStatusBarEdge = 1`, `STATUS_BAR_BOTTOM`)과 노브 기능 비트(`0x02`)가 포함된 전폭 `viewArea` 및 `displayPanels`를 구성하고, 메인 디스플레이 UUID를 `Center_Display`(`type=110`)로 지정하며 가상 클러스터 디스플레이(`Cluster_Display`, `type=111`, `1920×720@30fps`)·HID 재배치(`move_hid`)·`enhancedRequestCarUI`·`uiSyncInfo`를 선언한다. 캐스퍼 등 8인치(`<1280`) 화면이나 한쪽 비활성·가드 발동 시에는 `/info` 주입 자체를 생략해 공조·테마를 동시 보류하고 순정 CarPlay 화면 구성을 유지하며, 수신기 `pi`·`deviceID`·`sourceVersion`은 `0600` 권한의 `cpc-airplay` 파일로 원자적 저장한다(로그에는 절대 출력하지 않음).
   - **`cpc_stub_setup` (`SETUP` 협상):** 디렉터리 inode `flock(LOCK_EX)` 아래 4-슬롯 `SESSION_VER=2` `AirPlayReceiverSessionRef` 스코프 세션 래치(`cpc-session.latch`; `+0s/+5s/+6s+` 일관 유지, `why=7` info-first 추적, `OFFER_THEME_MASK=0xA` [`altScreen | uiSync`])와 20초 `danpung-theme.gate`를 평가·기록하고, 스마트폰이 제안한 `"features"`(4-way 배열·딕셔너리·비트마스크 형식 호환 처리)에서 공조(`vehicleStateProtocol`)와 테마(`altScreen`, `viewAreas`, `uiSync`)가 **함께 승인(`active_theme && (approved & 3u) == 3u`)될 때만** `enabledFeatures`로 응답한다(불충족 시 두 기능 동시 보류).
   - **`cpc_stub_stream` (`SETUP` 데이터·디스플레이 스트림):** 동일하게 `active_theme && (approved & 3u) == 3u`가 성립한 세션에서만 아래 스트림을 개방한다.
     - `type = 130` (`STREAM_DATA`): `clientTypeUUID`가 Vehicle State 일반(`3E2F3C61-...`, lane `0` → TCP **`7130`**), 고속(`FF4A6720-...`, lane `1` → TCP **`7131`**), 또는 `uiSync`(`07D9F906-...`, lane `3` → TCP **`7135`**)이면 `T_DERIVE_STREAM_KEYS`로 32B 읽기·32B 쓰기 키를 유도해 **`72`바이트**(`8 B` 리틀엔디언 `seed` + `32 B` `rd` + `32 B` `wr`, `0600`) 키 파일 `cpc-vs-<lane>.key`에 기록한 뒤 스택 키 버퍼를 즉시 0으로 지운다.
     - `type = 111` (가상 클러스터 디스플레이): TCP **`7132`**를 응답한다(Java `ThemeChannels`가 드레인하며 물리 계기판 API에는 절대 넘기지 않음).

#### 차량 조명에 따른 테마 전환

1.0.1-r7의 [AA와 CarPlay 공통 판정](../../src/kr-lanes/DanpungProjectionNight.java)은 순정 내비가 지도 엔진에 전달한 모드를 `com.mnsoft.navi.action.DAYNIGHT_CHANGED`에서 읽습니다. 불리언 `daynight_status`가 참이면 야간입니다. 지도 화면과 위젯이 모두 숨겨져 있어도 순정 내비는 변경을 알릴 수 있습니다. 이 알림만으로 실제 화면의 색을 확인할 수는 없습니다.

1.0.1-r7은 [기존 내비 초기화 지점](../../src/kr-lanes/DanpungTrapBar.java)에서 [수신기](../../src/kr-lanes/DanpungMapTheme.java)를 등록합니다. 내비와 GPM·DiPO 모두 `WRITE_SECURE_SETTINGS` 권한이 있는 발신자만 허용하고 누락되거나 잘못된 값은 버립니다. 내비는 기록 설정과 관계없이 이번 시동의 마지막 모드, 수신 시각, 횟수와 화면 입력을 휘발성 속성 `sys.danpung.maptheme` 하나에 함께 저장합니다. 내비 프로세스가 다시 시작하면 새 알림을 기다립니다. ACC 종료 시 상태를 지우고 읽는 쪽에서도 시동 주기를 대조합니다.

차종에 따라 내비 프로세스에 공유 속성 쓰기 권한이 없을 수 있습니다. 저장을 확인하지 못한 경우 내비는 마지막 값을 메모리에 두고 지정한 [PhoneProjection 수신기](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungPendingSwitch.java)에 전달합니다. 수신기가 늦게 등록되면 다시 요청합니다. 양쪽은 발신 권한과 대상 패키지를 제한합니다. PhoneProjection은 시동 주기, 수신 시각과 숫자 필드를 대조한 뒤 지정된 지도 관측 속성만 갱신합니다. `maptheme`에서 직접 저장 실패(`rc=7`) 뒤 `ev=relay side=3 rc=0`이 기록되면 중계로 저장한 경우입니다.

수동 선택과 개발용 교대 시험이 우선합니다. 자동 모드에서는 차량의 고정 설정을 따릅니다. 차량 설정이 0 또는 3이면 AA·CP 각각의 첫 판정에 한해 저장된 순정 지도 모드를 확인합니다. 수신 이후 확인된 화면 입력이 달라졌거나 시동 주기·시각·형식이 맞지 않으면 사용하지 않습니다. 판정 도중 새 알림을 받으면 그 값을 우선합니다. 저장값을 쓸 수 없을 때의 초기 판정은 다음과 같습니다.

| 차량 설정 `getDim()` | 자동 테마의 현재 판정 |
|---|---|
| 1 또는 2 | 각각 주간 또는 야간으로 고정합니다. |
| 0 또는 3 | `getIlluminateStatus()`가 true면 주간, false면 야간입니다. |
| 서비스 미응답, 준비 전 또는 알 수 없는 값 | 기존 차량 알림값을 유지합니다. 알림값도 없으면 판정을 보류합니다. |

지도 알림이 없을 때 단풍은 차량 설정이 자동이고 야간 조광과 주간 UI가 충돌하면 밝은 센서 또는 유효한 시계와 예약 주간 상태를 확인합니다. 종전에는 한 번 주간 조광을 받으면 이후 이 보정을 중단했습니다. r4는 충돌이 반복되어도 같은 규칙을 유지합니다. `projlight`의 `why=5/6`은 각각 순정 지도 주간·야간 채택, `1/2`는 각각 센서·예약 주간 보정입니다. 전조등 상태나 경과 시간만으로 지도 색을 결정하지 않습니다.

AA는 지도 알림과 화면 복귀 시 기존 센서 경로로 다시 판정합니다. CP는 [기존 변경 감시](../../src/kr-projection-owner/DanpungProjectionOwner.java)로 반영합니다. 화면 설정·조광·UI나 세션이 달라지면 앞선 지도 결과를 폐기합니다. CP는 세션 생성 시 초기 판정을 다시 시작합니다. 세션 생성을 확인하기 전에는 기존 진단 세션 번호와 60초 초과의 관측 공백을 보조 기준으로 사용합니다.

기록 중에는 `navlog.txt`의 `maptheme v=1`에서 등록(`register`), 수신(`receive`), 첫 판정(`initial`), 시동 종료(`clear`)를 구분합니다. `side`는 내비 0, AA 1, DiPO 2, PhoneProjection 3입니다. `mode`는 미확인 -1, 주간 0, 야간 1입니다. 첫 판정에서 `rc=0`은 저장값 채택, 1은 판정 중 직접 수신, 2는 미수신, 3은 입력·시동 불일치, 4는 고정·시험 설정, 5는 형식·시각 오류, 6은 사용 불가입니다. 7은 속성 저장을 확인하지 못한 경우입니다. `age`는 참조한 방송이 얼마나 오래됐는지 밀리초로 표시하며 -1은 미확인입니다.

**1.0.1의 첫 야간 신호 처리**

자동 모드에서 시동 후 첫 순정 야간 신호가 저장되어 있고 새 지도 알림은 아직 없을 때, 주간 UI와 밝은 차량 센서(`rc=8`) 또는 센서 미수신 중 유효한 예약 주간 판정(`rc=9`)이 확인되면 연결 시 그 야간값을 보류합니다. 시동 최초 관측과 시각까지 일치하는 저장값에만 적용합니다. AA와 CarPlay가 직접 받은 새 지도 신호는 바로 사용합니다. 수동 고정 설정, 차량의 어두운 센서값, 이후 야간 신호는 그대로 유지합니다.

시동마다 최초 유효 관측을 `sys.danpung.mtfirst`에 보존합니다. 내비가 직접 저장할 수 없을 때는 기존 PhoneProjection 중계를 이용합니다. 늦게 등록된 중계기에 첫 값과 최신 값이 함께 전달돼도 첫 값이 최신 값을 덮지 않습니다. `sysinfo.txt`의 `maptheme_first`에서 `mode`와 최초 관측 시각 `elapsed_ms`(부팅 후 밀리초), 수집 시점까지의 `age_ms`를 확인합니다. `unobserved`는 관측 없음, `stale`은 이전 시동, `invalid`는 형식·시각 오류, `unavailable`은 시동 전환 중이거나 읽을 수 없는 상태입니다. 수신기 등록 전 놓친 알림은 복원할 수 없습니다.

USB 수집 시 `sysinfo.txt`의 `maptheme`, `maptheme_aa`, `maptheme_cp`에는 기록을 켜기 전이라도 보존된 마지막 수신과 각 쪽 첫 판정이 포함됩니다. `age_ms`는 수집 시점에서 해당 수신 또는 판정까지의 경과 시간입니다. 이 요약으로 전체 이력을 복원할 수는 없습니다. [서비스 모의 시험](../../tests/porting/test_projection_night.py)과 [호스트 재현](../../tests/lanes/HostProjectionNightTest.java)으로 수신과 입력 변화를 확인합니다. 실제 지도 표시는 앱의 외관 설정에 따라 달라질 수 있습니다.

`0.9.6-r0`은 순정 비디오 설정 서비스에서 낮·밤을 읽고 테마가 승인된 주 화면(110)과 보조 화면(111)의 UI·지도 초기값에 반영한다. 고정 주간·야간은 설정값을 그대로 따르고, 자동에서는 V039 조명 통지와 동일하게 밝은 상태를 주간으로 취급한다. 서비스 응답이 없으면 기존 표시값과 다크 폴백을 유지한다. 연결 중에는 순정 야간 모드 명령으로 주 지도를 갱신한 뒤 두 화면 UI와 보조 지도에 각 화면 UUID를 지정해 변경을 알린다. 화면 정책은 자동을 유지하며, iPhone의 ‘항상 다크’ 및 지도 앱별 설정에 따른 실제 색상은 정차 확인 대상이다. [주야간 상태 공급](../../src/kr-cptheme/java/kr/danpung/cpc/DanpungTheme.java) · [상류의 화면별 명령](https://github.com/f-io/LIVI/blob/45e76225e273dd1328b8bdd64903d5076b1a7fd7/native/crates/livi-cp/src/stack/events.rs)

아래 설명은 과거 `0.9.6-r1`의 4대상 정책이다. 현재 화면 테마 동작은 이 문서 첫머리의 `cp_appearance` 설명을 참조한다. 당시 구현은 순정 `setNightMode`의 기존 완료 함수·컨텍스트·반환값을 보존하고, 차량에서 받은 희망 모드를 기억한다. `/info`에서 두 화면과 테마가 함께 승인된 세션에는 중앙·보조 화면의 UI와 지도에 각각 명령을 보낸다. V039이 RECORD 뒤 세션별로 시작하는 250ms 점검기는 추가 표시 명령을 이벤트 큐에 한 건씩 예약한다. 큐가 바쁘면 후속 입력은 희망 모드만 갱신한다. 작업이 시작될 때 정수 티켓으로 세션과 승인을 확인하고 최신 모드를 전송한다. 대기 슬롯의 참조는 종료·교체 또는 180회 점검 뒤에 회수한다. 작업이 이미 시작됐으면 그 작업이 반환하면서 회수한다. 완료 판정에는 단풍 전용 명령의 HTTP 2xx와 순정 상태 코드 0이 둘 다 필요하다. 빈 본문의 500 응답도 실패로 남긴다. 원래의 OEM 호출과 완료 함수는 유지한다. [제어 지연 재생](../../tests/core/test_cp_queue_history.py) 수신 완료 상태와 제출 결과를 따로 확인하므로, 한 대상이 응답하지 않아도 나머지 세 대상은 다시 보내지 않는다. 같은 모드·대상에는 최대 세 번 제출하고, 미응답은 네 번의 점검 후에 재시도한다. 영구 미지원(`-6735`)은 같은 세션에서 재시도하지 않는다. 8인치 순정 화면과 테마 미승인 세션에는 이 추가 명령을 보내지 않는다. [현행 주야간 상태 처리](../../src/d-native/crates/d-carplay/src/appearance.rs) · [대상별 수신 시험](../../tests/climate/cp_appearance_native.c)

`uiSync`는 별개의 채널이다. 현재 `/info`가 디스플레이 플러그인을 제공하는 대상은 `Cluster_Display` 한 곳이다. 세션의 `RESET`과 `COMMAND`는 이 UUID가 일치할 때만 처리한다. 다른 패널이나 UUID가 없는 입력은 클러스터 순번·포커스·응답 수신처를 바꾸지 않는다. 이 검사는 중앙 화면의 주야간 명령에 영향을 주지 않는다. [테마 채널 구현](../../src/kr-cptheme/java/kr/danpung/cpc/ThemeChannels.java) · [ui_sync.rs](../../src/d-native/crates/d-danpung-cp/src/ui_sync.rs)

### 7.2 Java 전송·암호·상태 계층 (`VsChannel` · `ChaChaPoly` · `OpackCodec` · `VehicleState` · `CarClimate`)

- **`VsChannel` ([VsChannel.java](../../src/kr-cpclimate/java/kr/danpung/cpc/VsChannel.java)):** TCP `7130`(lane 0)과 `7131`(lane 1)에서 리슨하며 `localPeer()`로 로컬 핫스팟 링크(사이트 로컬 IPv4 또는 링크 로컬 IPv6)만 허용하고 루프백·라우팅 주소는 거부한다. 두 레인은 **`SESSION_PAIRING_MS = 5,000 ms`** 이내에 접속하면 하나의 `VehicleState` 인스턴스를 공유한다. 복호화된 각 패키지는 **32바이트 빅엔디언 헤더**(`[0..3] size` [`32 B .. 4 MiB MAX_PACKAGE`], `[4..7] kind` [`sync`/`asyn`/`rply`], `[8..15] 0`, `[16..19] type` [`cmnd`], `[20..27] 64-bit token`, `[28..31] 0`) + OPACK 페이로드로 구성된다. `sync` 프레임에는 빈 `rply`를 즉시 돌려보낸다.
- **네이티브 스트림 AEAD ([chacha_poly.rs](../../src/d-native/crates/d-danpung-cp/src/chacha_poly.rs) · [DCarPlayBridge.java](../../src/kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java)):** Android 4.4에 없는 RFC 8439 ChaCha20-Poly1305 AEAD를 `d-danpung-cp`(`libDCarPlay.so` `nativeStreamCipherInit`·`nativeStreamSeal`·`nativeStreamOpen`) 무할당 Rust로 처리한다(구 Java `ChaChaPoly.java`는 `0.9.7-r3`에서 제거). AirPlay 데이터 스트림 프레이밍에 따라 `[2바이트 리틀엔디언 길이(최대 0x4000 = 16 KiB, AAD로 인증)] + [암호문] + [16바이트 Poly1305 태그]`를 처리하며, 송·수신 각각 독립 64비트 프레임 카운터 논스(`{0, lo32, hi32}`)를 증가시키고 태그 불일치 시 출력 버퍼를 0으로 소거한 뒤 연결을 닫는다.
- **`OpackCodec` ([OpackCodec.java](../../src/kr-cpclimate/java/kr/danpung/cpc/OpackCodec.java)):** Apple OPACK 바이너리 인코더·디코더(`null`, `Boolean`, `Long`, `Double`, `UTF-8 String`, `byte[]`, `UUID`, `List`, `Map`, 디코드 시 역참조 지원, 인코드 시 재귀 깊이 `64` 제한 및 미리 인코딩된 `Raw` 블록 무복사 삽입 지원).
- **`VehicleState` ([VehicleState.java](../../src/kr-cpclimate/java/kr/danpung/cpc/VehicleState.java)):** `configRequest`, `registerRequest`, `readRequest`, `writeRequest`, `controlRequest`를 처리하고, 변경분은 고속 레인(`HIGH = 1`)으로 `updateNotify`를 푸시한다.
  - **`2,500 ms` 쓰기 에코 보호 (`HOLD_MS = 2500`):** 스마트폰이 값을 쓴 직후 `CarClimate`의 1초 폴링이 아직 반영 전인 구형 차량 값을 읽어 `fromCar()`로 밀어 넣으면 화면 슬라이더가 되튀는 에코가 생긴다. `VehicleState`는 쓰기 시각을 `heldSince`에 기록해 **`2,500 ms`** 동안 목표값과 다른 구형 차량 보고를 무시한다.
  - **CarPlay 조작의 반응(1.0.4-r0):** 휴대폰이 값을 쓰면 VS 스레드가 `DCL1 PING`으로 작업자를 바로 깨운다. 전에는 작업자의 `100 ms` 대기가 끝나야 요청이 나갔다. `PING`은 작업자가 기다리는 동안에만 보내므로 두 스레드가 한 소켓에 동시에 쓰지 않는다.
    - 이어 누르면 아직 보내지 않은 같은 항목은 마지막 값만 남긴다. 이미 보낸 명령과 구역 전원은 그대로 둔다. 쓰기 간격 `80 ms`와 한 번에 한 명령을 확인하는 규칙도 같다.
    - 받아들여진 명령이 차량 값에 아직 보이지 않으면 그 옛 값을 새 목표와 같다고 보지 않는다. 켜고 바로 끌 때 끄기를 빠뜨리지 않기 위해서다. 그 사이에 다른 요청이 `BUSY`로 밀려도 이 판단을 유지한다. 다 보내기 전에는 우연히 맞는 중간 값으로 `HOLD_MS` 보류를 끝내지 않는다.
    - 기대값이 낡아 OEM 호출 전에 거절되면(`WHY_REQUEST`) 새 값을 읽어 한 번만 다시 요청한다. `BUSY`는 차량 값의 알림이 오거나 `20 ms`에서 `80 ms`까지 늘려 기다린 뒤 다시 요청한다.
    - `DCore`는 쓴 목표를 차량이 보고한 값처럼 돌려주지 않는다. 전에는 쓰기 뒤 `80 ms` 동안 목표를 상태로 알려 보류가 일찍 끝났고 곧 옛 값으로 되튀었다. 차량이 명령을 따르지 않으면 휴대폰의 값은 보류가 끝나는 `2,500 ms` 뒤 차량 값으로 돌아간다.
    - 기록 `ccbind v=1 role=2 op= goal= why= wait=`의 `wait`는 휴대폰이 누른 때부터 DCore가 답한 때까지의 밀리초다. `ccbind v=1 role=2 evt= tx=`는 그 번호의 DCore 알림이 휴대폰 화면 갱신으로 이어졌음을 뜻한다. `tx`는 받은 때부터 공조 값을 보낼 때까지의 밀리초다. 같은 자리에서 나간 음량이나 주행 가능 거리는 세지 않는다.
  - **앞좌석 통풍 단일 `fanLevel` 실측 통지 (`0.9.5-r3` → `0.9.5-r4+`):** CarPlay 앞좌석 통풍은 별도 켜짐 값이 OFF로 남아 양의 통풍 단계를 가리던 조건을 제거하고, 왼쪽 `1042`와 오른쪽 `1046`의 실측 단계(`fanLevel`, 0~2단 또는 0~3단)를 단일 기준으로 iPhone에 광고한다(iOS 17.5 통풍 화면은 선택형 전원 특성이 있으면 전원 ON과 양의 단계를 모두 요구하지만 전원 특성이 없으면 양의 단계만으로 활성 색을 표시한다). 이에 맞춰 구독·읽기·쓰기 모든 진입점에서 구형 전원 IID `1043`·`1047`은 미지원으로 숨긴다([좌석 카탈로그 생성기](../../toolchain/native-features/cp_catalog.py)). 열선과 캐빈 송풍은 각자의 기존 서비스에서 처리하고 열선과 통풍은 별도의 차량 기능으로 읽으며, 좌석 명령 직전에 읽은 OFF 표본으로 요청에 대한 실측 통지를 끝내지 않도록 명령 전송 뒤 **`200 ms`**에 차량 상태를 다시 확인한다. 또한 구독한 좌석과 특성에 맞춰 실측 단계를 같은 프레임으로 갱신하며 쓰기 응답과 차량이 실제로 반영한 단계를 구분한다(운전석·동승석 아이콘의 단계는 정차 상태에서 실측과 대조한다).
  - **`themeOnly` Java 내부 잔존 경로:** `0.9.4-r5`부터 당시 `0.9.5-r5` 운영에서는 네이티브 `hooks.c`가 공조·테마 동시 승인(`(approved & 3u) == 3u`, `themeonly=0`)만 허용하고 `vspi-theme.bplist` 단독 경로를 사용하지 않으므로 실차에서는 이 분기에 진입하지 않는다. Java 계층 내부 호환용으로 남아 있는 `variantOnly()`는 `exteriorStyle`/`interiorStyle`/`vehicleLayout` = `"DBX"`(공개 테마 에셋 변형 식별자) 서비스만 노출하고 모든 공조 쓰기를 차단한다.
- **`DClimateCarApi` 지문 검증과 뒷유리 열선 (`DClimateCarApi.java` · `DClimateBinderMain.java` · `DClimateListeners.java`):**
  - `DClimateCarApi.code()`는 `automotive.jar`에서 AIDL 메서드 이름과 정확한 JVM 서명을 대조해 트랜잭션 번호를 동적으로 조회한다(서명 불일치 시 `-1`로 안전 비활성화). `DClimateOem`과 `DClimateBinderMain`은 `DCB1 HELLO` 24바이트(헤더 8, 본문 16) `abi_ok_mask`로 46개 메서드 가용성을 `DCore climate`에 보고하며 서비스 교체 시 재연결해 불일치 상태를 남기지 않는다.
  - [Rust의 OEM 쓰기 허용표](../../src/d-native/crates/d-climate-wire/src/permission.rs)가 DCB1 메서드·인수와 DCC4 명령 집합을 연결한다. DCore는 기본·대체·후속 쓰기마다 대조한다. 1.0.5-r2의 독립 Android Binder는 [전용 JNI 진입점](../../src/d-native/crates/d-wireless/src/climate_binder.rs) 하나로 같은 표를 다시 적용한다. 미등록 선택자, 변경할 좌석이 없는 요청과 잘못된 프로필 머리·꼬리는 AA와 CP 모두 거절한다. AA는 전경과 주행 조건을 추가로 확인한다. 두 경로 모두 카메라·후진·오디오 상태를 읽고, 명령을 쓰기 직전에 카메라와 후진 상태를 한 번 더 확인한다.
  - `DClimateBinder.jar`는 앱 클래스에 의존하지 않는다. 기동할 때 `/system/lib/libDWireless.so`의 `nativeExchange`를 등록하고 [계약 생성기](../../tools/d_native/contract.py)가 계산한 `BUILD_HASH`를 대조한다. 라이브러리 적재나 지문 대조가 실패하면 `HELLO`를 보내기 전에 종료한다. Java는 서비스·Parcel·리스너 및 스트림 입출력을 담당하고 Rust는 DCB1 프레임 해석과 생성, 명령·인수 및 쓰기 권한 판정을 담당한다. 독립 Binder의 호출 경로에는 기기 주소나 무선 전환 명령을 전달하는 인자가 없다.
  - 수동 `Binder.onTransact`로 응답하는 `IDATCListener`(7개 호출)와 `IBCMListener`(55개 호출)는 인터페이스 전체 호출 목록의 SHA-256 지문(`DATC_LISTENER_PRINT`, `BCM_LISTENER_PRINT`)이 기준 펌웨어와 일치할 때만 등록한다. 특히 `IBCMListener`의 `onDigitalKeyDataChanged (0x25)`와 `onModemInfoChanged (0x27)`는 `byte[]` `out` 파라미터 배열 길이를 정확히 회신해야 `system_server` 크래시/부트루프를 방지할 수 있다([DClimateListeners.java](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateListeners.java) · [DClimateBinderMain.java](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java)).
  - **뒷유리 열선(`REAR_WINDOW_HEATING = 545`):** `cp_climate` 설정을 따르며, 상태는 `IBCMListener.onRemoteTeleHeatingStatusChanged (0x14)`에서 수신하고 제어는 `IVRService.set_RrDefogger_Cmd_AVN(int)`(`1`/`0`)로 전송한다.
  - **차량 버튼을 눌렀을 때의 전달(1.0.4-r0):** OEM 알림이 오면 브리지가 바로 깨어나 `DCB1 LSN`을 보낸다. 전에는 최대 `100 ms` 간격으로만 확인했다. 노브를 돌리는 동안에는 `40 ms`(`EVENT_GAP_MS`)마다 마지막 값 하나만 보낸다. 깨우는 동작은 OEM 스레드를 기다리게 하지 않으며 `100 ms` 확인은 안전망으로 남는다.
  - **알림과 게터가 다를 때:** `DCore`는 풍량·송풍 방향·전원·AUTO·A/C·내외기·SYNC처럼 알림에 실려 온 값을 바로 다시 읽지 않는다. 게터 캐시가 늦으면 방금 받은 값이 옛 값으로 돌아가기 때문이다. 온도와 좌석처럼 게터로 읽는 값은 첫 알림에 바로 읽는다. 알림이 이어지면 같은 게터는 `100 ms`(`RECHECK`)마다 한 번만 읽는다. 폰에 보내는 알림도 `100 ms`에 한 번이므로 더 읽어도 보여 줄 수 없다. 알림이 멈추고 `100 ms` 뒤에는 두 종류 모두 한 번 더 읽어 맞춘다. 그 전에 쓰기 검사, 명령 확인이나 정기 조회로 같은 게터를 읽으면 알림의 값을 그대로 두고 읽은 값은 쓰지 않는다. 검사 자체는 줄이지 않으며 조회가 실패하면 전과 같이 명령을 거절한다. 그래서 A/C를 끄고 바로 다시 켜도 두 번째 명령이 옛 값과 비교돼 빠지지 않는다. 공조를 보고 있는 폰이 없으면 이 재확인은 하지 않는다. 폰이 둘이어도 차량은 한 번만 읽는다.
  - **안전 값을 읽는 순서(1.0.4-r3):** 카메라·후진·P단·속도·주행 규제 값은 읽은 뒤 `1초`만 유효하다. 전에는 `0.9초`마다 다른 공조 조회 뒤에 세워 읽었다. 조회 하나가 `0.1초`쯤 늦으면 값이 만료되어 조작 허용이 잠깐 끊겼다. 이제 `450 ms`(`GATE_GAP`)마다 기다리는 다른 조회보다 먼저 읽는다. OEM 호출은 `500 ms`에 끊으므로, 이미 공조를 보고 있는 폰이 쓰는 값은 호출 하나가 늦어도 만료 전에 새로 온다(모의 시험에서 조회마다 `20 ms`까지). 조회가 모두 그보다 느린 차와 방금 들어온 폰에서는 잠깐 막힐 수 있다. 늦은 호출이 잇달아 나오면 전처럼 조작을 막는다. 유효 시간 `1초`, 쓰기 직전 검사, 쓰기 간격과 되읽기는 그대로다.
    - 차량 조회는 AA가 공조를 볼 때 초당 약 `5.6`번 늘어난다. 안전 값은 `5.6`번에서 `11.1`번, 전체는 약 `23`번에서 `28`번이 된다. 전체 수는 온도 범위를 확인한 뒤의 값이며, 확인하는 동안에는 `3`번쯤 더 많다. CarPlay만 볼 때는 `2.2`번 늘어난다. CarPlay는 카메라와 후진만 쓰므로 나머지 셋은 `0.9초` 간격으로 읽는다. 늦은 조회나 길어진 첫 한 벌이 차례를 미뤄, 다음 차례가 지난번 셋을 읽은 차례에서 `1초`를 넘기게 되면 이번 차례에 다섯을 모두 읽는다. 평소에는 `0.9초`이므로 정기 조회 수는 그대로다. 공조를 보는 폰이 없으면 정기 조회를 하지 않는다.
    - CarPlay만 볼 때 나머지 셋은 카메라와 후진 바로 뒤에 세운다. 셋 가운데 하나가 늦어도 다음 차례의 카메라와 후진은 미루지 않고, 차례가 오면 카메라와 후진을 먼저 읽는다. 그래서 주행 규제 값이 늘 `0.42초` 걸리고 다른 조회는 `10 ms`씩 걸리는 모의 차량에서, 카메라가 켜진 뒤 CarPlay에 잠금이 가기까지의 최댓값이 `0.69초`에서 `0.45초`로 줄었다. AA가 공조를 보면 다섯을 모두 먼저 읽는 것은 그대로다.
    - 셋 가운데 하나가 늘 늦어 차례를 늦췄으면 다음 차례는 늦어진 때가 아니라 원래 시각부터 센다. 그래야 셋을 `1초` 안에 다시 읽는다. 조회마다 `20 ms`까지 걸리는 모의 차량에서 다섯 가운데 하나가 늘 `0.3~0.5초` 걸려도, CarPlay를 보던 중 들어온 AA는 막히지 않았다. 셋 때문에 늦어진 차례에는 셋을 다른 조회 뒤에 세운다. 그래서 온도·풍량·좌석 같은 값도 계속 새로 읽는다. 늦은 조회가 값 대신 오류로 끝나도 시간은 똑같이 썼으므로 같은 규칙을 쓴다. 셋을 앞에 세운 뒤로 그때 기다리던 조회가 남아 있고 다른 조회가 `0.11초`도 쓰지 못했으면 다음번에도 셋을 뒤에 세운다. 그래서 셋 가운데 둘이 함께 늘 늦어도 다른 값을 읽는 간격은 조회마다 `20 ms`까지 걸리는 모의 차량에서 `3.7초`를 넘지 않았다.
    - 조회가 모두 느린 차에서는 대가가 있다. 두 폰이 무작위로 드나드는 모의 시험에서 AA의 첫 답이 막힌 일은 조회마다 `45 ms`이면 `1,760`번 가운데 `59`번에서 `39`번으로 줄었지만, `70 ms`이면 `53`번에서 `88`번으로 늘었다. CarPlay만 볼 때 온도·풍량·좌석 같은 값을 읽는 간격도 조회마다 `60 ms`이면 `2.0초`에서 `2.9초`로 길어진다.
    - 폰이 `1.5초` 넘게 쉬었고 공조 값을 읽은 지 `1초`가 지났으면, 다시 볼 때 안전 값을 지우고 안전 값과 공조 값 한 벌을 새로 읽은 뒤 답한다. 이 한 벌의 답이 모두 오면 바로 답하고, 그 사이에 들어온 다음 정기 조회는 기다리지 않는다. 그래서 조회마다 `34 ms`가 넘게 걸리는 차에서도 답이 막히지 않는다.
    - 그보다 일찍 돌아온 폰에는 한 벌을 새로 읽지 않는다. 그 폰이 쓰는 안전 값이 `0.9초` 넘게 묵었으면 안전 값만 한 차례 읽고 답하고, 아니면 바로 답한다. 기다리는 시간은 한 벌을 읽을 때와 같이 최대 `0.2초`다. 그때까지 읽지 못하면 거절하지 않고, 조작을 막은 채 공조 값을 보낸다. 조회마다 `25 ms`까지 걸리는 모의 차량에서는 이렇게 돌아온 폰의 첫 답이 막히지 않았다. AA의 첫 요청은 `0.35초`만 기다리므로 `DCore`가 기다리는 시간은 그 절반인 `0.17초`쯤이다.
    - CarPlay가 돌아와 첫 한 벌을 읽는 동안이나 그 뒤 `2초` 안에 AA가 들어와도, 첫 한 벌이 오래 걸렸다고 해서 AA가 막힌 상태로 답을 받지는 않는다. 다만 CarPlay가 첫 답을 받은 뒤 조회 하나가 늦으면, 그 무렵 들어온 AA는 다음 안전 값 차례까지 막힌 상태로 답을 받을 수 있다(모의 시험에서 최대 `0.5초`). 조회마다 `20 ms`가 넘게 걸리는 차에서는 첫 한 벌의 마지막 조회가 늦어도 잠깐 막힐 수 있다(보통 `0.15초`까지).
    - 한 벌을 읽는 동안에는 공조를 보는 폰이 쓰는 안전 값 하나가 `0.9초` 묵을 때까지 다음 안전 값 차례를 미룬다. 답하기 전에 하나라도 만료되면 안전 값을 다시 읽고 답한다. 다른 폰이 버튼을 눌러 카메라와 후진만 새로 읽은 때도 같다. 한 벌을 다 읽은 뒤에는 한 번만 다시 읽는다. 그래서 조회마다 `250 ms`가 넘게 걸리는 차에서도 답은 나가며, 그때는 조작을 막은 상태일 수 있다.
    - 차에 없는 서비스의 안전 값은 읽지도 기다리지도 않는다. 그 값이 필요한 조작은 막고 나머지 공조 값은 보낸다.
    - [대기열 시험](../../src/d-native/crates/d-core/src/climate/server/react_tests.rs)은 늦은 조회, 답이 없는 조회, 쉬었다가 돌아온 폰과 그 사이에 켜진 카메라를 모의 차량으로 확인한다. 실차 측정값이 아니다.

### 7.3 CarPlay 테마 라이프사이클 (`StartSession` · `ThemeChannels` · `UiSync` · `theme.c` · 외부 USB AP 리스)

CarPlay 테마는 AirPlay `/info`·`SETUP`뿐 아니라 Bluetooth/USB iAP2 세션 시작 응답(`0x4301`)과 두 개의 전용 TCP 채널(`7132`, `7135`)이 모두 맞물려야 동작한다.

1. **`StartSession`과 외부 USB AP 리스 지원 ([StartSession.java](../../src/kr-cptheme/java/kr/danpung/cpc/StartSession.java)):**
   - DiPO가 `cpc-airplay`에서 읽어 온 `deviceID`, `pi`, `sourceVersion`과 현재 활성 핫스팟의 `ssid`, `psk`, `channel`, IP 주소(IPv6 링크로컬 우선, 없으면 IPv4)를 조합해 최대 `512 B` 크기의 iAP2 **`0x4301` (`CarPlayStartSession`)** 프레임(`0x40 0x40 <len16> 0x43 0x01`, 파라미터 `1..7`, 포트 `7000`, SDK `19.0`, 테마 에셋 `44C9FA31EC` 버전 `985`)을 조립한다.
   - **범용 외부 USB AP 지원 및 내장 AP 자격정보·채널 복원:** 먼저 리플렉션으로 `ExistingApClient.current()`(Class 3 외부 USB `hostapd`/GRT AP 리스)를 확인해 외부 AP가 활성이면 그 `ssid`/`psk`/`iface`/`ipv4`/`channel`로 프레임을 생성한다([무선 제공자 아키텍처](wireless-provider.md)). 외부 AP 소유권(`DanpungExistingAp.dipoOwn()`)이 선언된 상태에서 리스가 아직 준비되지 않았으면 순정 `wlan0` 폴백 대신 대기(`WHY_AP`)해 잘못된 자격증명 송출을 방지한다. 순정 내장 Wi-Fi / Class 2 `usb-wlan0` 환경에서는 `WifiManager.getWifiApConfiguration()`과 `wlan0` 주소를 사용하되, `builtInCredentials()`가 V039 `NetworkManagementService.startAccessPoint()`의 자격정보 우선순위(`wifi.info.auth` → `factory_ssid`/`factory_pw` → `ConnectivitySSID`/`ConnectivityPSK` → 일반 `SSID`/`preSharedKey`)를 그대로 따른다. 또한 `0.9.4-r5`에서는 내장 AP 무선 CarPlay `0x4301` 응답에서 자동 채널(`channel == 0`)이더라도 Wi-Fi 채널 필드(파라미터 `2`)를 포함하는 정상 `0.9.3` V039 방식을 복원했다(단, 이 차이가 이전 테마 연결 실패의 단독 원인인지는 추가 확인 대기).
2. **네이티브 `libiap2session.so` 훅 ([theme.h](../../src/kr-cptheme/native/theme.h) · [iAP2 테마 처리](../../src/d-native/crates/d-carplay/src/iap2_theme.rs) · [seg.S](../../src/kr-cptheme/native/seg.S)):**
   - Feature `80` 준비 재검증(`theme_features`), 무선 파라미터 그룹 `24`의 4행을 테마 에셋 문자열 `"44C9FA31EC:985:19.0"`이 포함된 6행으로 확장(`theme_group`/`theme_value`), 그리고 미사용 OEM 디스패처 행 `44`에 `0x4300` 수신기(`theme_notify`)를 연결한다.
   - `theme_notify`는 `cptheme.on` 플래그와 `/proc/<pid>/cmdline == "com.daudio.app.dipo"` 라이브 소유자 검증을 통과한 뒤 `danpung-theme.reply`의 모든 파라미터 ID(`1..7`, `seen == 0xfe`) 구조를 검사하고 전송하며, 결과 카운터(`1 rx tx last`)만 `danpung-theme.req`에 숫자로 기록하고 임시 버퍼를 즉시 0으로 소거한다.
3. **이중 `ThemeChannels` + `uiSync` ([ThemeChannels.java](../../src/kr-cptheme/java/kr/danpung/cpc/ThemeChannels.java) · [ui_sync.rs](../../src/d-native/crates/d-danpung-cp/src/ui_sync.rs) · [dcp-bplist](../../third_party/diplay-derived/crates/dcp-bplist/src/lib.rs)):**
   - `ThemeChannels`는 TCP **`7132`**(가상 클러스터 영상 드레인, 64 KiB 버퍼)와 TCP **`7135`**(`uiSync` 제어 채널, `cpc-vs-3.key` 기반 `ChaChaPoly` 복호화 및 `DCarPlayBridge` / `d-danpung-cp` `bplist00` 처리)를 연다. `ready()`는 두 `ServerSocket` 바인딩 완료를, `alive()`는 두 리스너 스레드 생존을 각각 확인한다.
   - `uiSync`는 OPACK 딕셔너리 안의 `"data"`(바이너리 plist 헤더 `{type, ssn, psn, asn, ...}` 및 내부 명령 바이너리 plist)를 처리한다. `RESET (0)` → `RESET_COMPLETE (1)` 핸드셰이크가 끝나면 즉시 `ALLOW_LAYOUT_CHANGE (0x11, allow=true)`와 `GIVE_FOCUS (0x07, tokenID=4711)`를 송신하고, 이후 `COMMAND (2)`에 `COMMAND_ACK (3)`(및 `REQUEST_FOCUS (0x08)` 시 포커스 부여)으로 응답해 iPhone이 사용자 테마 레이아웃과 색상 팔레트를 유지하게 한다.
4. **`DanpungTheme.Worker` 생명주기 ([DanpungTheme.java](../../src/kr-cptheme/java/kr/danpung/cpc/DanpungTheme.java)):**
   - `WIFI_AP_STATE_CHANGED`, `CONNECTIVITY_CHANGE`, `TETHER_STATE_CHANGED` 브로드캐스트 수신 시 `90초` 동안 `250 ms` 빠른 주기(`FAST_MS`), 이후 `1,000 ms` 느린 주기(`SLOW_MS`)로 `refresh()`를 수행한다.
   - `created()..finalized()` 세션 진행 중에는 `holdFrame()`으로 게시된 `0x4301` 프레임을 안정적으로 유지하며, JNI 콜백 역전(`OVERLAP_HOLD_MS = 2,000 ms`)과 미종료 고아 세션(`ORPHAN_HOLD_MS = 30,000 ms`)에 대한 안전 해제 타이머를 둔다.

### 7.4 4중 회로 차단기 및 자기 보호 가드 요약

단풍은 공조·테마 이상이 프로젝션 본체나 헤드유닛 부팅을 해치지 않도록 계층별로 독립된 4개의 보호 가드를 운영한다.

개발판 `0.9.9-r1`은 짧게 사용한 정상 세션의 서비스 해제를 구분한다. 같은 서비스의 무선 S2 협상과 UI 동기화, 명시적인 종료, 공조 준비와 해제가 모두 확인된 경우에만 해당 기동이 마지막으로 남긴 한 줄을 정리한다. [기동 이력](../../src/kr-cpclimate/java/kr/danpung/cpc/CrashGuard.java)의 전체 내용과 잠금 파일의 세대가 일치해야 한다. 다른 서비스의 뒤늦은 종료, 해제 증거 누락, 시각 역행·중복, 파일 손상 또는 잠금 충돌 때에는 그 한 줄을 보존한다. 기존 10분 내 2회 제한과 60초 건강 확인을 유지한다. 이미 협상한 세션을 다시 시작하지 않는다. [공조 보호 회귀](../../tests/climate/AaClimateRailTest.java)

기동 이력의 한 줄은 그 기동이 CarPlay를 쓰다 죽었을 수 있다는 표시다. `1.0.4-r2`부터는 정상으로 끝난 기동을 세지 않도록, 살아 있는 기동이 자기 줄을 잠시 빼고 되돌린다. 테마 작업 스레드가 돌 때마다 [`guardTick()`](../../src/kr-cpclimate/java/kr/danpung/cpc/DanpungClimate.java)이 확인한다.

| 때 | 한 줄의 처리 | 기록 |
|---|---|---|
| 켜져 있던 시동이 꺼졌다(`sys.danpung.accstop=1`) | 뺀다. 시동을 다시 켜면 되돌린다 | `cpcguard … ev=3 why=1`, `ev=4` |
| 공조를 시작했거나 CarPlay를 마지막으로 쓴 뒤 5분 동안 수신기도 세션도 없었다 | 뺀다. 다음 수신기나 세션이 시작되기 전에 되돌린다 | `cpcguard … ev=3 why=2`, `ev=4` |
| 시동이 켜진 채 세션이 이어진다 | 빼지 않는다. 60초 건강 확인이 이력을 지운다 | 없음 |
| 잠금 충돌, 손상된 파일, 거꾸로 간 시계 | 빼지 않는다 | 없음 |

되돌리는 줄에는 처음 시각을 그대로 쓴다. 그래서 10분 제한이 늘어나지 않고, 앞선 기동의 줄도 바뀌지 않는다. CarPlay를 쓰지 않아도 5분 안에 되풀이해 죽는 기동은 종전처럼 세 번째에서 막는다. 5분 넘게 조용했던 기동이 사이에 끼면 막는 시점이 최대 한 번 늦어진다. CarPlay를 쓴 지 5분 안에 NEMESIS가 DiPO를 다시 시작하면 알 신호가 없어 여전히 한 번으로 센다.

| 보호 가드 | 위치 및 상태 파일 / 속성 | 발동 조건 | 동작 및 해제 조건 |
|---|---|---|---|
| **CarPlay 공조 `CrashGuard`** | [CrashGuard.java](../../src/kr-cpclimate/java/kr/danpung/cpc/CrashGuard.java) · [DanpungClimate.java](../../src/kr-cpclimate/java/kr/danpung/cpc/DanpungClimate.java) (`danpung-cpc.guard`, `sys.danpung.cpc.guard`) | **`10분` 내 `2회`** DiPO 공조 시작(부팅 시계 역행·손상 파일 시 안전 차단; 상태 변화 시에만 1회 기록하는 로그 스팸 중복 억제 적용) | CarPlay 공조 레인 시작 차단. 무선 CarPlay **`60초`** 정상 유지(`HEALTHY_MS`) 시 자동 해제. 시동을 껐거나 5분 동안 CarPlay를 쓰지 않은 기동은 세지 않음 |
| **`DCore climate` 감독자 & Fail-Closed 퓨즈** | [service.rs](../../src/d-native/crates/d-core/src/service.rs) · [ClimateAuthority.java](../../src/kr-cpclimate/java/kr/danpung/cpc/ClimateAuthority.java) (`dcrash.climate`, `sys.danpung.d.climate=off`) | 현 부팅에서 `DCore climate` 워커 비정상 종료 **`2회`** 누적 또는 `D*.off` 킬스위치 감지 | 구 `AaStarter`(`LEGACY_JAVA`) 폴백 없이 즉시 **Fail-Closed**(`DClimateBinderMain` OEM 리스너 해제, 순정 CarPlay 유지, AA 공조 미전송). 관리 앱 `d-reset` 또는 다음 부팅에서 초기화 |
| **GPM AA `CarControl` 가드** | [DanpungCcGuard.java](../../src/kr-lanes/DanpungCcGuard.java) (`danpung-cc-guard`, `sys.danpung.cc.guard`) | **현 시동 한정**(재부팅 시 자동 초기화), 선언 후 `20초`(`SETTLE_MS`) 내 치명 오류·미종료 **`2회`** | 현 시동 동안 `serviceId=13` 선언 및 `1920×722` Hero 차단(`aa_dpi`는 `WHY_DPI_ONLY=3`으로 독립 유지). `20초` 정상 유지 또는 `aa_climate=off` 시 해제 |
| **CarPlay 테마 부팅 한정 건강 가드** | [CpLayoutDiag.java](../../src/kr-cptheme/java/kr/danpung/cpc/CpLayoutDiag.java) · [DanpungTheme.java](../../src/kr-cptheme/java/kr/danpung/cpc/DanpungTheme.java) (`sys.danpung.cptheme.guard`) | `SETUP`에서 `uiSync` 비트(`0x8`)까지 승인된 무선 테마 세션(`transport=1 && guardThemed=1`)이 `uiSync` 미준비(`sy!=1`) 상태로 **`0..10초` 내 2회 연속** 비의도 종료(`ow=0 && sw=0`) | 현 시동 동안 CarPlay **공조와 테마를 함께 보류**하고 마커·채널 철회 및 한국어 토스트 안내 후 기본 CarPlay 레이아웃으로 폴백(AA 공조는 독립 유지). `sy=1` 또는 `>= 60초` 유지 시 스트라이크 `0` 초기화되며, 가드 발동 후 재부팅 없이 해제하려면 관리 앱(`Bridge` → `control.sh`)의 **`cp-theme-retry`** 명령을 사용한다 |

무선 CarPlay의 공조 단독(S1)과 공조·테마(S2)에서는 시작 시점과 종료 시점의 [전원 세대](connection-handover.md#정지-직후-재승차)를 대조한다. 시작한 뒤 정지가 확인되거나 전원 세대가 바뀌면 연결 실패를 더하지 않고, 정차 중 흘러간 시간으로 직전 실패 횟수를 지우지도 않는다. S2의 `cpsess`에는 이때 `ge=-1`로 평가 생략을 표시한다. 전원 정보가 단순히 사라진 경우에는 기존 판정을 따른다.

SETUP 이전에 대기하던 재시도는 처음 관찰한 전원 세대를 유지한다. 복귀한 뒤 새로 받은 요청은 이전 대기 시간과 관계없이 자체 10초 기한으로 판정한다. [S1 회귀](../../tests/climate/CarPlayPolicyTest.java) · [SETUP 전후와 겹친 요청 시험](../../tests/core/test_cp_bootstrap_guard.py)

### 7.5 숫자 전용 진단 텔레메트리 요약

모든 공조·테마 진단은 개인 정보(MAC, SSID, PSK, 페어링 ID, 주소)를 일절 배제한 숫자 전용 레코드와 시스템 속성으로 발행된다([DanpungCarControl.java](../../src/kr-lanes/DanpungCarControl.java) · [AaDiag.java](../../src/kr-cpclimate/java/kr/danpung/cpc/AaDiag.java) · [CpLayoutDiag.java](../../src/kr-cptheme/java/kr/danpung/cpc/CpLayoutDiag.java)).

| 로그/속성 접두사 | 발행 주체 | 핵심 필드 및 해석 |
|---|---|---|
| `aaside v=2` | `DanpungAaSide` | `why=1..4` (`3`=독립 DPI, `4`=Hero `1920×722`), `clim=0\|1`, `dpi=160\|180\|200\|216\|240` |
| `aactl v=1` | `DanpungCarControl` | `ev=1` 선언(`b`=바이트, `c`=설정 수, `d`=배치), `ev=5/6` `0x8003` 구독, `ev=7` `0x8005` 송신, `ev=8/9/16` `0x8001` 수신·결과(`d=16` `R_SUPERSEDED`)·DiPO 전송, `ev=15` 판독 상태(`a=1` 정상, `a=0` 실패, `a=2` 탭 없이 바뀐 값 전송: `b`=알림 뒤 경과 ms, 알림 없이 1초 판독에서 찾았으면 `-1`, `c`=바뀐 기능의 비트, `d`=개수), `ev=17` 세션 시작 시트 선택(`a=ventMask b=seatCaps c=ambientHalfC d=threshC`) |
| `sys.danpung.aaset` | `DanpungCarControl` · Rust `receipts` | `v1;시작ms;해석;완료;거절;대체;형식오류;마지막사유;시도수`. 가장 최근에 등록한 채널 13의 SET 요청과 0x8002 응답을 구분한다. 일반 기록을 꺼도 `sysinfo.txt`에 남는다. 채널 재등록 시 초기화된다. 완료는 응답 전송까지이며 차량의 물리 동작은 별도로 확인한다. |
| `sys.danpung.aaclimate` | `DanpungCarControl` | `v2;<state>;<fails>;<lastState>;<lOk>;<lRef>;<tx5>;<rx1>;<dipo>;<layout>` (유효한 커스텀 배치 지문 `specFp`가 있을 때는 `;<leftCount>;<rightCount>;<compact>;<specFp>` 4개 확장 필드가 붙은 14필드 형식으로 출력·파싱) — 연결 해제 후에도 `lastState`와 카운터를 보존해 관리 앱 `[Android Auto]` 상태 줄에 표시 |
| `climprobe v=1` | `DCore climate` (`d_climate.probe`) | 원시 `USM`/`BCM`/`VR` 좌석 사양·상태, 선택된 시트 백엔드(`usm` / `bcm_vr`), `caps`, 마지막 시트 쓰기(`last_wr=seat,goal,method,rc,rb,ms fb=0\|1`) |
| `climbridge v=1 side=dcore stage=exit` | `DCore climate` (`d_climate.exit`) | 공조 도우미(`DClimateBinder`)가 끝날 때마다 한 줄. [아래 표](#공조-도우미가-끝난-이유)로 읽으며 최근 4건은 USB `sysinfo.txt`의 `climbexit`에도 남는다 |
| `aadisp v=1` · `aacompact v=2` · `aatouch v=1` | `DanpungAaSide` (`GPM`) | 캐스퍼 비와이드 패널(`dm`), 풀스크린 확장된 `SurfaceView` 크기·오프셋(`sv`, `fix`), 협상 영상·여백·등록 터치(`vid`, `margin`, `reg`, `den`), 양자화 터치 좌표(`raw → out`, `clamp`) |
| `cptheme` / `cpsess` / `cplayout` / `cpreq` | `CpLayoutDiag` (`DiPO`) | `cptheme` 워커 상태(`0..5`)·웨이크 소스(`1..3`), `cpsess` 세션 시작·3초 재확인·종료(`gd`/`ge`/`ow`/`sw` 건강 가드 판정), `cplayout` 네이티브 `/info`·`SETUP`·`streams` 래치 결과, `cpreq` iAP2 `0x4300`/`0x4301` 카운터 |
| `ccbind v=1` | `DCore climate` | 명령마다 한 줄과 폰에 알린 변화마다 한 줄. [아래 설명](#44-공조-반응-시간-기록)으로 읽는다 |
| `cp.seats.*` / `cp.seats.prev.*` | `VehicleState` (`danpung-cpc.seats{,.prev}`) | `diag health`와 USB `sysinfo.txt`에서 최근 두 세션의 앞좌석 광고 단계·구독(`sub0`/`sub1`)·마지막 iPhone 쓰기·OEM 원시 상태·실제 송신 결과를 대조 (`0.9.5-r4` 추가) |
| `cp.link.*` / `cp.link.prev.*` · `cplink.*` | `libCarPlayCore.so` / `DiPO` (`danpung-cpc.link{,.prev}`) | `0.9.5-r5` 일반 로그 OFF 상태에서도 최근 두 세션의 무선 CarPlay 화면 오류와 세션 종료를 구분 보관 (`[진단] → [연결]`/`[상태]`·USB `sysinfo.txt`, [연결 장애 색인](connection-fixes.md)) |
| `cp.start.*` | `DiPO` (`danpung-cpc.starts`) | 저장 기록이 꺼져 있어도 최근 12번의 연결이 전체 화면·분할·순정 화면으로 시작한 까닭을 보관한다. [25개 숫자의 뜻](#기록-없이-남는-마지막-연결) |

#### 공조 도우미가 끝난 이유

`climbridge v=1 side=dcore stage=exit why=2 code=0 sig=0 killed=0 life=182340 up=209 n=1`은 [DCore](../../src/d-native/crates/d-core/src/climate/server.rs)가 도우미 프로세스를 거둔 뒤 남긴다. 파일은 디스크에 내려쓰기를 기다리지 않고 바꾼다. 저장 장치가 느려도 이 기록 때문에 새 도우미가 늦게 뜨지 않는다. 다시 시작하는 시점과 기한은 바꾸지 않았다.

| `why` | DCore가 먼저 본 것 |
|---|---|
| `1` | 시작 후 10초 안에 HELLO가 오지 않음 |
| `2` | OEM 호출의 응답이 500 ms를 넘김 |
| `3` | 형식이 틀린 프레임 |
| `4` | 도우미 쪽에서 연결이 닫힘 |
| `5` | 도우미로 보내지 못함 |
| `6` | 연결은 남아 있는데 프로세스가 끝남 |
| `7` | 설정, 안전 모드 또는 차량 전원 정지로 DCore가 멈춤 |

`code`는 종료 코드이고 신호로 끝나면 `-1`이다. `sig`는 그 신호다. `killed=1`은 350 ms 안에 스스로 끝나지 않아 DCore가 SIGTERM이나 SIGKILL을 보냈다는 뜻이다. `life`는 시작부터 끊을 때까지의 밀리초, `up`은 끝난 때의 부팅 후 초, `n`은 몇 번째 도우미였는지다. OEM 서비스가 바뀌어 도우미가 스스로 물러나면 `why=4 code=0`으로 보인다.

`climbexit`는 로그를 꺼도 최근 4건을 보여 준다. `up`을 저장 시각과 비교하면 USB 저장과 겹쳤는지 알 수 있다. 저장 도중 `sysinfo.txt`를 쓴 뒤에 끝난 것은 다음 저장에 나온다. DCore의 공조 프로세스가 다시 시작하면 지운다. DCore 자신이 멈추는 동안 끝난 도우미는 `stage=off`만 남긴다.

---

## 8. 호스트 검증, 독립 네이티브 빌드 및 차종 포팅 체크리스트

### 8.1 호스트 시험과 실차 검증의 경계

단풍 공개 저장소는 차량 없이도 공조·테마 프로토콜의 수학적 정합성을 검증할 수 있는 두 계층의 호스트 시험을 제공한다([호스트 검사](../../tools/호스트검사.md) · [검증 문서](verification.md)).

1. **기본 코덱·암호 시험 (`python -B tools/check.py`):** [CoreFormatsTest.java](../../tests/core/CoreFormatsTest.java)가 `Bplist`, `OpackCodec`, `ChaChaPoly` 왕복 및 1비트 변조 암호문 거부를 검증한다.
2. **단일 `DCore` 공조 레일(`DCL1`/`DCB1`)·`CarControl`·외기온·좌석 통풍·핸들 열선·커스텀 배치·Fail-Closed 합동 회귀 (`python -B tools/check.py --android-jar /path/to/android-18/android.jar`):** [AaClimateRailTest.java](../../tests/climate/AaClimateRailTest.java)가 AA·CarPlay 공조 클라이언트를 검사한다. [바인더 호환 시험](../../tests/climate/dcb/BinderCompatibilityTest.java)은 독립 서비스의 실제 구현으로 다음을 대조한다.
   - `DCL1` 26워드 스냅숏 ↔ CarPlay 값(`DCoreCpMap`), `DCB1`(`DClimateBinderMain`·`DClimateOem`·`DClimateListeners`) 프레임, 레일 폐쇄 시 요청을 보내지 않는 **Fail-Closed**(`LEGACY_JAVA`/`DCC4` 폴백 제거) 검증.
   - `MOVING_OPS = 0x1fffffffeL`의 전 연산 `1..32`(연산 `31`/`32` 64비트 `>>>` 포함) 정책 일치.
   - 2단·3단 열선/통풍(`option 1/2/5/6`) 및 1/2단 핸들 열선(`STEER_MAX=0/1/2`)의 직접 제어(`ops 23..32`), 교차 모드 물리 버튼 정합, 불법 중간값(`raw 4`/`7`) 거부, 프리셋 `1..7` 및 `v2:` 커스텀 배치 검증.
   - `AMBIENT_HALF_C`(`-0.5 °C → -1` vs `AMBIENT_UNKNOWN = -9999`), 단위 변환·센티널 거부, 한국형 `16.5..27.5 °C`(`0x01`/`0xfe`) 매핑, 캐스퍼 싱글존(`AX1`) `SYNC` 가드 검증.
3. **이전 구현의 독립 ARM 빌드와 실차 확인 범위**에서 다룬 공조 `seg.S`/`hooks.c`와 테마 `seg.S`/`theme.c`/`item_span.c`는 고정 기준 주소(`0x10000`)로 독립 링크해 `.text`/`.rodata` 해시(`climate.elf` **`40,888 B`** `f011e5b4a81eb8babb04c42a47d1a21d695ff8534dc5634d2285af8f75205623`, `theme.elf` `2,608 B` `157db4b3…`)를 재현 검증할 수 있다([독립 네이티브 빌드](../../toolchain/native-features/README.md)). 당시 **`0.9.5-r5` (`package-version=0.9.5.5`)**에서는 `[patch.3]` `libCarPlayCore.so`(`out_md5=c5872401`, `danpung.cp_screen_link_095r5`)와 `[patch.2]` `libiap2session.so`(`iap2-session` / `danpung.iap2_theme_climate_pair_r5`, `out_md5=a2a52f9d`, 상위/하위 TLV 경계 검사 `dp_validate_lane_guidance` 포함)를 모두 `bin/lp-native-porter`(설치 ZIP `.lpd` 0개)로 배포하며, 국내형 아이오닉 5(`NEEV`) 정차 설치·무결성·진단 확인까지 완료했다(주행 시험 대기). 직전 `0.9.4-r5` 기준 이력인 국내형 아이오닉 5(`NEEV`) 실차 시험에서는 LivePatch `status=ok`, 마운트 13/13, 권한 팜 4/4, 코덱 검사 Utils/Opus 0/0, 크래시·FD 소진 0건, 무선 CarPlay 2세션의 테마·공조 승인, 우회전 근접 막대 출력 및 계기판 서비스 읽기가 확인되었다(후속 추적: 상세 로그 AP명 마스킹 보강, 일시적 `0 m` 출력 후 복귀 현상, 물리 HUD 매 프레임·통화 음질 단독 판정 불가 및 수준 ④ 추가 확인 필요). 반면 **캐스퍼(`AX1`) `1280×720` 패널의 `MainActivity.az()V` 풀스크린 확장·`1920×1080 (16:9)` 슈퍼샘플링 표시·`1.5×` 터치 및 `BCM+VR` 시트 백엔드, 투싼 하이브리드(`NX4`), 아이오닉 6(`CEEV`), 구형 EV6 및 그 외 모든 차종**은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계이며 실제 차량의 AIDL ABI, 물리 공조기 반영 시간, 스마트폰 Hero 렌더링과 함께 별도 실차 테스트(수준 ③·④)가 필요하다([보류 범위](modifications/native-config-and-runtime.md)).

### 8.2 새 차종 포팅 시 공조·테마 확인 절차

1. **차량 사양 매핑:** 대상 펌웨어의 `IDATCService`/`IUSMService`/`IBCMService`/`IVRService` 메서드 서명, `IDATCListener`/`IBCMListener` SHA-256 지문, `isNewTempRange()` 온도 하한·상한, 좌석 옵션 코드(`1/2/5/6`), 핸들 열선 옵션·명령(`IBCMService.getStrgWhlHeatingOpt` · `IVRService.set_StrgWhlHeated_Cmd_AVN`) 및 `supportARearLockSettings()` 여부를 조사한다([공조 포팅 안내](../PORTING_KO.md)).
2. **예외 경계 시험:** 미장착 좌석/핸들 열선(`STEER_MAX==0`), 2단 좌석에 대한 3단 요청, 외기 온도 미상(`-9999`) 및 영하 `-0.5 °C`(`-1`), 물리 버튼과의 동시 조작, 후방카메라·통화 중 잠금 전환, `DCC4` 워드 수·연산 상한 일치를 모두 회귀 시험에 추가한다.
3. **실차 분리 기록:** 호스트 시험 통과 여부, 차량 순정 Binder 서비스 수락 여부, 스마트폰 화면(Hero 레일 및 CarPlay 공조/테마)의 최종 표시와 반응 지연을 서로 다른 항목으로 기록한다.

---

Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)

## `0.9.7-r1` CarPlay 주야간 정책 (이전 버전 기록)

관리앱의 `cp_appearance`는 `auto`·`light`·`dark` 세 정책 모두 LIVI `appearanceSetting`을 기본 `User=1`로 전달합니다. `auto`는 차량 조도 신호로 주야간을 결정하고, `light`와 `dark`는 각각 주간과 야간으로 고정합니다. 결정된 모드는 테마 `/info` 최상위 `nightMode`에도 같은 값으로 반영합니다. 중앙 지도(`target=1`)는 순정 `setNightMode` 명령만 바꾸며, 단풍은 승인된 같은 세션에서 `target=0`(중앙 UI)과 `target=2`·`3`(보조 화면 UI·지도) 세 대상만 갱신합니다. DiPO는 메인 루퍼에서 적용할 때 최신 차량 신호를 읽습니다. 연결 전에 저장한 `light`·`dark`는 차량 조도가 미수신(`car=-1`)이어도 세션 시작 즉시 송신합니다. 이전 연결의 종료 통지는 새 연결의 감시를 중단하지 않습니다. [정책 변환](../../src/kr-cpclimate/java/kr/danpung/cpc/CpAppearance.java) · [서비스 수명주기](../../src/kr-projection-owner/DanpungProjectionOwner.java)

`sys.danpung.cpappear`에서 정책과 실효 모드를 확인할 수 있습니다. 벤치 속성 `sys.danpung.cpappear.set`(`0`/`1`/`2`)만 LIVI 설정값을 `User=1` 밖으로 바꿉니다. 같은 Core의 101번 안내음 버퍼 정책(F4-1·F4-2)과 `danpung-nav-audio v=3` 계수는 [네이티브 변경 근거](modifications/native-config-and-runtime.md)에서 설명합니다.

## AA 공조의 세션과 조작 판정

GPM은 세션마다 전용 배치 사본을 준비합니다. [Rust의 세션 처리](../../src/d-native/crates/d-aa/src/control/session.rs)가 첫 응답의 유효한 설정에 따라 스마트 버튼을 한 번 선택합니다. 고정 배치와 저장된 사용자 설정은 유지합니다. 같은 배치로 서비스 이름과 속성 목록을 만들고 구독과 조작을 처리합니다. 서비스 이름의 소문자 16진수 인코딩과 길이·서비스 번호 확인도 `libDAA.so`에서 수행합니다. 온도 범위와 송풍 방향의 제한 사유는 표시값 및 허용 마스크와 같은 응답으로 판정합니다.

[MAX A/C 조작](../../src/d-native/crates/d-aa/src/control/plan.rs)은 압축기, 내기 순환, 풍량 순으로 한 번에 한 항목만 바꿉니다. 켤 때 기억한 세 값을 끌 때 복원합니다. 다음 조작 전에 세 값 전체와 앞유리 성에 제거 상태, 조작 권한을 다시 확인합니다. 기존 3칸·5칸 명령과 구분해 MAX A/C는 8칸 버퍼의 마지막 세 칸에 원래 상태, 예상 상태, 확인할 항목을 넣습니다. Java는 대기열과 재확인 간격, 응답 송수신을 맡고 DCore의 실제 쓰기 직전 확인은 그대로 적용합니다.

## AA 공조 전원의 선언과 쓰기 권한

단풍 GPM은 설정에서 전원을 선택한 위치에 채널 13의 HVAC_POWER_ON과 앞좌석 영역 5를 선언한다. DCC4에서 확인된 풍량 0은 유효한 OFF이며, 상태가 미확인이면 값 없는 UNAVAILABLE을 보낸다. 차량 VR 쓰기 경로가 제공되지 않을 때는 현재 상태를 읽을 수 있어도 전원 조작은 비활성으로 알린다. 다음 유효한 응답으로 같은 AA 세션의 그룹을 갱신한다. 사용자 배치에서 제외한 전원은 새로 추가하지 않는다.

호스트 시험은 서비스 선언, 0x8005·0x8007 및 op 19의 왕복을 검사한다. 실제 폰에서 더보기로 이동하는 위치와 첫 화면의 아이콘은 같은 세션의 정차 화면·송신 기록으로 대조해야 한다.
