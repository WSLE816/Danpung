# 무선 프로젝션 Wi-Fi 접속점 선정과 3계층 외부 AP 소비 구조

## 외부 어댑터의 tether 이름

국내 V039와 V040에서 순정 `libCarPlayCoreUtils.so`의 `SocketGetInterfaceInfo`는 `wlan0`과 `tether`를 Wi-Fi로 분류합니다. [상류 어댑터 연동 규약](https://github.com/xwtk/projection.carplay-aa/blob/af206c3c08ccc7fbf3aa7fa3b58a3c396d1026d2/README.md#L15-L53)에 맞춰 외부 어댑터가 이미 만든 `tether`라는 정확한 이름을 허용합니다. 단풍은 네트워크 장치의 이름을 바꾸거나 외부 패키지의 설정을 작성하지 않습니다.

단풍은 순정 내장 무선랜을 우선한다. 외부 화이트리스트에 든 이름도 단독으로 AP의 증거가 되지 않는다. 아래 두 경우 모두 물리 USB 무선 장치, 인터페이스 번호와 주소, AP 상태, 채널·주파수, BSSID·SSID 및 IPv4 호스트를 확인한다. [DCore](../../src/d-native/crates/d-core/src/usbwifi/access.rs)는 확인된 AP와 로컬 주소에 한해 임시 접근을 관리한다. IPv4는 해당 서브넷, IPv6는 링크 로컬 범위를 유지한다.

### 외장 무선랜 어댑터용 `external-ap`

- 기존 경로에서는 실행 중인 hostapd의 소유자·설정·보안과 실제 무선 인터페이스를 대조한다. AA와 CarPlay에서 외부 어댑터가 구성한 `tether`를 사용할 수 있다. 휴대전화 USB 테더링, `rndis0`·`ncm0`, `tether0`은 이 범위에 들어가지 않는다.
- 어댑터가 자체 AP와 DHCP를 운영한다면 [상류 어댑터 형식](https://github.com/xwtk/projection.carplay-aa/blob/af206c3c08ccc7fbf3aa7fa3b58a3c396d1026d2/README.md#L26-L59)도 읽는다. `wlan0`이 없는 차에서 `/data/nemesis/epp/external-ap`가 있으면, 단풍은 `connection=tether`·`hotspot`·`password`를 리터럴로 읽고 양끝의 같은 따옴표 한 쌍만 벗긴다. 어댑터의 루트 서비스가 AP 준비 후 0600 파일을 원자적으로 게시하고 중지·탈거·부팅·제거 때 회수해야 한다. 동글이나 앱을 사용자가 직접 개명할 필요는 없다.
- 일반 탐색으로 같은 AP가 확인되면 두 출처가 일치해야 한다. 별도 서비스가 AP를 운영해 hostapd 설정이 보이지 않으면 어댑터의 루트 서비스가 WPA2와 키를 책임진다. 이 경우 `nl80211`로 조회한 실제 AP 모드·인덱스·무선망 이름·하드웨어 주소·채널이 일치해야 한다. 커널의 인터페이스 조회로 WPA2 핸드셰이크나 DHCP 성공까지 검증할 수는 없다. 운영 중인 hostapd에서 잘못된 보안·모호한 설정이 확인되면 이 경로로 우회하지 않는다.
- [Rust 판정](../../src/d-native/crates/d-wireless/src/provider/tether.rs)은 소유자·파일 종류·권한·링크 수·부팅 시점, 실시간 정보와의 일치 여부, 두 번의 파일 판독 사이 교체 여부를 확인한다. 암호는 제공자 JVM에서만 비교하며 임대 경로 외에 순정 AP 설정·시스템 속성·진단 기록에 복사하지 않는다. 설치 시 인계 디렉터리가 없으면 0700으로 준비한다. 기존 디렉터리의 권한과 어댑터의 파일은 변경하지 않는다. 단풍이 만든 디렉터리는 제거 시 비어 있으면 회수한다.
- 관리 앱의 무선 진단과 `conn.txt`의 `wifiproj`에는 사용 중인 외장 인터페이스를 `wlan0`·`tether`·`other` 중 하나로만 기록한다. `other`에서 CP 소리가 휴대전화로 나면 어댑터가 순정에서 Wi-Fi로 인식하는 이름을 지원하는지 확인한다. 이 값은 실제 CarPlay 오디오 경로나 iPhone과의 연결 성공을 뜻하지 않는다. [어댑터 검증](../../tests/wifi/android/UsbProviderCompatibilityTest.java) · [임대와 진단 시험](../../src/d-native/crates/d-core/src/usbwifi/watch/tests.rs)

## NEMESIS 1.17.4의 앱 저장소 이전

단풍의 무선 감시기와 커널 AP 조회기는 [같은 경로 검사](../../src/dp-usbwifi/kr/danpung/grt/NemesisApps.java)를 거쳐 DCore를 실행합니다. 이전 전에는 `/data/nemesis/apps`를 사용합니다. 이전 후에는 링크 원문이 `/data/nemesis/storage/apps`와 정확히 일치하고 그 아래의 실제 파일도 지정한 위치에 있을 때만 이전된 경로로 실행합니다. 상대 링크와 중첩 링크는 거부합니다. DCore와 감시기가 확인하는 환경 변수 값은 기존 경로를 유지합니다.

외부 접속점의 데몬이 실행 인자에 이전 전 경로를 남겨도 같은 검사로 실제 파일과 대조합니다. 설정 파일의 소유권과 권한, 제어 소켓, 접속점의 동작 상태 검사는 그대로 적용합니다.

## 1.0.0-r4의 DHCP 및 무선 AA 시작 기록

[기본 로그 필터](../../src/d-native/crates/d-core/src/logd/basic/projection_net.rs)는 서버 설정을 관측하면 `apdhcp v=1 ev=pool seconds=…`로 임대 시간을 초 단위로 기록합니다. DHCP 검색, 제안, 요청, 승인, 거절과 해제는 사건 종류만 남깁니다. 임대는 주소를 받은 시점부터 계산하며 실제 갱신은 만료 전에 가능합니다. 단풍이 외부 AP 상태를 재확인하는 3초 유효기간은 DHCP와 별개입니다.

`aaopen`은 휴대전화 발신(`phone_request`)과 차량 발신(`car_request`), 시작 확인(`check`), 세션 미초기화(`uninitialized`), 준비와 연결을 구분합니다. `aatcp`로 수신 대기와 TCP 수락을 함께 확인하세요. 두 진단은 IP 주소, 기기 주소와 이름을 복사하지 않습니다. 서버 시작이 수집보다 빠르거나 관련 로그가 없으면 임대 시간이 보이지 않을 수 있습니다.

<a id="1-0-0-r3-aa-video"></a>

<a id="100-r3-개발판에서-aa-화면이-반복해서-꺼질-때"></a>

## 1.0.0-r4에서 AA 화면이 반복해서 꺼질 때

정차 후 관리 앱에서 기록을 수집한다. 화면이 꺼진 시각과 AA 연결 후 경과 시간을 함께 남기면 첫 연결 기록이 순환 저장 범위를 벗어난 경우에도 시점을 좁힐 수 있다. [영상 수신 필터](../../src/d-native/crates/d-core/src/logd/basic/aa_video.rs)는 순정 `GalReceiver`의 정해진 문구만 `events.txt`에 `aavideo v=1 ev=…`로 저장한다. 원문과 영상은 이 항목에 저장하지 않는다.

| 같은 시각에 보이는 기록 | 확인할 내용 |
|---|---|
| `aatcp`의 새 시도와 `setup`, `surface`, `decoder`, `config`, `play` | 무선 연결과 영상 수신이 새로 시작됐는지 살핀다. |
| `stop` 이후 `play` 또는 `shutdown` 이후 `setup` | 수신기 쪽 재생 중단과 재개, 수신기 종료 및 재설정을 구분한다. |
| `focus1`, `focus2` | 순정 영상 포커스 모드다. 화면 전환이나 통화 등 정상적인 변화도 포함한다. |
| [`aactl`의 공조 재구독 기록](climate-theme.md) | 같은 채널에서 공조를 다시 요청했는지, 다음 연결에서 공조를 잠시 쉬었는지 확인한다. |

수신기 기록으로 휴대전화가 보낸 프레임의 색상이나 앱 종료 여부까지 알 수는 없다. 해당 문구를 출력하지 않는 펌웨어와 기록이 잘린 구간에서는 사건이 누락될 수 있다.

<a id="100-r2-개발판의-ap-감시와-aacp-수신-예외"></a>

## 1.0.0-r4의 AP 감시와 AA·CP 수신 예외

[Wi-Fi 지원 패키지와 설치 조건](usb-wifi-packages.md)을 먼저 확인합니다. 관리 앱의 **진단 → 동글**에는 USB 사양과 AP 관리 방식, AA 및 CP의 수신 정책이 함께 표시됩니다. 개발 모드를 켜지 않아도 조회할 수 있습니다.

### 언제 적용되는가

단풍은 프로젝션용 AP를 확인한 동안 **휴대전화 연결을 기다리는 시점부터** 예외를 관리합니다. 특정 차종이나 실패 횟수에 의존하지 않습니다. 순정 AP는 `wlan0`과 순정 서비스의 AP 활성 상태(13), 프로젝션 모드(2)를 함께 확인합니다. 독립 USB AP는 아래 절차에서 유효한 `READY` 임대를 받은 경우에 한합니다. 휴대전화가 핫스팟에 접속한 뒤에만 규칙을 넣으면 첫 연결 요청을 놓칠 수 있습니다.

[Java 제공자](../../src/dp-usbwifi/kr/danpung/grt/ProjectionWatch.java)가 별도 작업 스레드에서 역할, 경과 시각, 인터페이스 이름·번호를 32바이트 `DPW1`으로 전달합니다. [DCore 감시기](../../src/d-native/crates/d-core/src/usbwifi/watch.rs)는 전용 파이프로 받은 자료의 유효 시간을 3초로 제한합니다. 주소를 조회하기 전후에 커널 인터페이스 번호를 다시 대조합니다. 다른 동글이 같은 이름을 받더라도 이전 임대로 예외를 유지하지 않습니다. SSID, 암호, 휴대전화 식별자는 이 파이프와 진단 요약에 들어가지 않습니다.

| 대상 | 예외가 적용되는 범위 |
|---|---|
| AA | AP의 사설 IPv4 주소로 오는 TCP 40515의 최초 연결 요청(SYN)입니다. 송신자는 AP에 직접 연결된 `/24`~`/30` 대역에 있어야 합니다. |
| CP | 테마 세션에서 광고하는 제어 주소 순서를 따릅니다. 링크 로컬 IPv6가 있으면 해당 주소로 오는 TCP 7000 SYN만 다룹니다. 송신자는 같은 인터페이스의 `fe80::/10`입니다. 해당 주소가 없으면 AA와 같은 IPv4 범위에서 TCP 7000을 사용합니다. |
| 공통 | 주소 체계별 `INPUT` 기본 정책이 `DROP`이고 현재 인터페이스와 주소가 확정된 경우에만 적용합니다. 미디어 UDP, 일반 인터넷 수신, 유선 연결, 다른 네트워크에는 예외를 추가하지 않습니다. |

[Korea Projection 1.8.1](https://github.com/StopDragon/korea-projection/blob/2376092ad300332065ce3e48b29dcd11abc7c403/nemesis-pkg/korea.projection/svc/hotspot.sh#L960-L1024)은 자체 AP가 켜졌을 때 고정 IPv4 대역의 AA 최초 요청을 처리합니다. 이 릴리스에서 CP 예외를 새로 추가하지는 않았습니다. 단풍은 [현재 주소 확인](../../src/d-native/crates/d-core/src/usbwifi/link.rs)과 [프로토콜별 규칙 관리](../../src/d-native/crates/d-core/src/usbwifi/access.rs)를 Rust로 구현했습니다. 동글과 AP를 관리하는 기존 프로그램은 계속 해당 역할을 맡습니다.

### 정책 유지와 회수

- 단풍 전용 체인 `DANPUNG_PROJ`에 필요한 규칙을 준비한 뒤 확인한 무선 인터페이스에서만 연결합니다. 이전에 다른 모양의 규칙이나 참조가 있으면 변경을 보류합니다. 기존 체인을 비우거나 기본 정책을 바꾸지 않습니다.
- AP가 유지되면 정상 상태에서 약 15초마다 정책을 확인합니다. 순정 정책 갱신 중에는 추가를 보류하고 종료 후 다시 대조합니다. 임대가 끝나거나 주소가 바뀌면 기존 예외를 회수합니다. 기본 허용 정책이 확인되면 추가 예외는 두지 않습니다.
- ACC 종료, 제공자 종료, 입력 만료, AP 종료 때 단풍이 만든 규칙을 지정해서 삭제합니다. 감시기가 강제 종료되면 재시작 때 남은 규칙을 대조합니다. 도구가 사라지거나 실행에 실패하면 즉시 회수를 보장할 수 없습니다. 재시작 후 상태를 확인해야 합니다. 부팅 스크립트나 영구 정책에는 쓰지 않습니다.
- 일반 AP 탐색에서 상대 설정 파일명은 신뢰할 수 있는 실행 경로와 비공개 작업 디렉터리, 단일 파일명, 소유자와 모드를 모두 확인한 경우에만 해석합니다. `GET_CONFIG`가 명시적으로 미지원이면 검증된 `STATUS` 또는 커널 응답과 설정 파일을 대조합니다. 시간 초과는 미지원으로 간주하지 않습니다.

### 로그 읽기

기본 수집의 `conn.txt`에서 `wifiproj v=1`을 찾습니다. 상태가 달라지면 다음 표본에 기록하고 유지되는 동안 약 1분마다 반복합니다. `ap=stock`은 순정 관리, `ap=usb`는 독립 USB AP입니다. 순정 관리 방식에서도 USB 동글을 사용할 수 있습니다. `cpip=6`과 `cpip=4`는 CP에 선택한 주소 체계이고 `0`은 대기 상태입니다.

| `aa`, `cp` 필드 | 해석 |
|---|---|
| `off` | 해당 프로토콜의 예외 적용 조건이 충족되지 않았습니다. |
| `pass` | 기본 정책이 허용입니다. 다른 개별 규칙의 영향이 남을 수 있습니다. |
| `active` | 규칙을 확인했지만 카운터를 읽을 수 없습니다. |
| `zero` / `hit` | 규칙이 만들어진 뒤 일치한 SYN 패킷 수가 각각 0이거나 1개 이상입니다. 누적값은 연결 시도마다 초기화하지 않습니다. 특정 휴대전화의 접속 성공을 뜻하지 않습니다. |
| `reload` | 순정 정책이 갱신 중이거나 갱신 상태를 확인할 수 없습니다. |
| `missing` / `conflict` / `error` | 실행 도구를 신뢰할 수 없거나 찾지 못한 경우, 충돌, 명령 실행 또는 확인 실패입니다. |

`ap=missing`이 확인된 동안에만 USB 장치에서 알려진 후보를 찾아 `wifipending v=1`에 `vid`, `usbpid`, `family`, `warn=no_wlan`을 기록합니다. 후보가 사라지면 `cleared=1`을 기록할 수 있습니다. 정상 WLAN을 찾으면 `wifiusb`의 바인딩 상태를 우선합니다. 후보는 최대 4개로 제한하며 일련번호와 제품 문자열은 읽지 않습니다. USB 저장 장치로 바꾼 시점의 상태와 연결 시도 당시의 상태를 구분하세요.

### 무선 Android Auto가 연결되지 않을 때

[문제 제보](../ISSUE_REPORT_KO.md#logs)에는 증상 발생 시각과 **진단 → 동글** 화면을 포함해 주세요. 같은 시각의 `events.txt`에서 `aaopen`·`aatcp`를, `conn.txt`에서 `wifiproj`를 대조합니다.

- **서비스 시작 단계**에서 `aaopen`의 `check` 뒤에 `uninitialized`가 나오면 무선 세션이 준비되지 않은 상태입니다. 수신 대기 전에 시작이 거절됐다면 세션 초기화와 서비스 시작 기록을 먼저 확인합니다.
- **Wi-Fi 연결 후** 같은 시도의 `aatcp`에 `wifi=1`, `listen=1`, `accept=0`이 보이면 차량이 TCP 연결을 수락하기 전까지 기록된 것입니다. `aa=hit`으로 바뀌었다면 접속 대상과 수신 소켓을, `aa=zero`가 계속되면 휴대전화의 송신 여부와 IP 할당·경로도 확인합니다.

방화벽은 수신 패킷을 거르고, SELinux는 앱이나 서비스가 파일·소켓 등에 접근할 권한을 제어합니다. `accept=0`이나 `error`만으로는 차단 여부를 알 수 없습니다. SELinux의 영향을 판단하려면 해당 프로세스에 강제 모드가 적용됐는지와 같은 시각에 관련 작업의 [SELinux 거부 기록](https://source.android.com/docs/security/features/selinux/validate)(`avc: denied`)이 있는지 함께 확인합니다.

<a id="100-r1-개발판의-usb-동글과-무선-aa-진단"></a>

## 1.0.0-r4의 USB 동글과 무선 AA 진단

연결을 시도할 때 동글을 꽂아 둔다. 정차 후 로그 저장용 USB로 바꿔 **기록 → USB 저장**을 실행한다. 같은 부팅 구간의 `seg/s*/conn.txt`와 `events.txt`, 그 회전본을 함께 확인한다. 경고는 접속점 선택과 연결 허용 여부에 영향을 주지 않는다.

### 외장 Wi-Fi 동글 확인

관리 앱 56의 동글 진단이 추가된 r1 시험본에서는 일반·개발 모드 모두 **진단 → 동글**을 누르면 현재 장치를 조회한다. [진단 명령](../../src/d-native/crates/d-core/src/ctl/mod.rs) `diag wifi`는 [연결 기록과 같은 판정 코드](../../src/d-native/crates/d-core/src/usbwifi/radio.rs)를 사용한다. 로그를 시작하거나 저장용 USB를 연결할 필요가 없다. 동글을 바꿨다면 **동글**을 다시 누른다.

장치마다 권장 사양 충족 여부와 근거, 식별 가능한 칩셋 계열, 인터페이스, USB 공급자·제품 ID와 드라이버가 표시된다. `사양 확인 필요`는 정보가 부족하다는 뜻이다. `AP 사용 불가`는 현재 드라이버에 AP 모드나 사용할 5 GHz 채널이 없다는 뜻이다. 내장 Wi-Fi만 있거나 외장 동글이 아직 인식되지 않았으면 USB 동글이 감지되지 않았다고 표시한다.

기본 수집의 [연결 상태 기록](../../src/d-native/crates/d-core/src/supervisor/sample.rs)은 약 5초 간격으로 네트워크 장치 변화를 검사한다. `wifiusb v=1` 행은 새 장치 또는 판정 변경 시점, 약 1분 간격의 재확인과 분리 시점에 남는다. `wlan0`도 실제 USB 경로를 확인한다. 순정 스택이 관리하는 외장 동글도 `bus=usb`로 기록된다. 무선 인터페이스가 생성되지 않은 장치와 두 번의 검사 사이에 꽂았다 뺀 장치는 식별하지 못할 수 있다.

| 필드 | 읽는 방법 |
|---|---|
| `if`, `bus`, `vid`, `usbpid`, `driver` | 인터페이스 분류, 연결 방식, USB 공급자·제품 ID와 커널 드라이버다. `wlx` 뒤의 주소, 일련번호와 제품 문자열은 기록하지 않는다. |
| `family`, `basis` | 일부 USB ID에서 확인되는 드라이버 계열과 판정 근거다. `phy`는 드라이버가 보고한 무선 기능, `id`는 확인된 단일 스트림 계열이다. 같은 ID를 사용하는 판매 제품은 구별할 수 없다. |
| `class=AC1200+`, `class=AX1800+` | 드라이버가 공개한 대역·스트림·변조 정보를 기준으로 권장 수준을 충족한다. USB 버스 속도나 현재 연결 속도만으로 판정하지 않는다. |
| `class=below` | `warn=dual_band_required`, `two_streams_required` 또는 `below_AC1200_AX1800`으로 부족한 조건을 알린다. |
| `class=unknown` | `warn=check_AC1200_AX1800`이면 정보가 부족하다. `warn=ap_unavailable`이면 AP 지원이 없거나 보고된 5 GHz 채널이 모두 비활성이다. |
| `class=na`, `removed=1` | 각각 USB 평가 대상이 아닌 인터페이스와 이전 장치의 분리를 뜻한다. |

[판정 코드](../../src/d-native/crates/d-core/src/usbwifi/radio.rs)는 2.4 GHz와 5 GHz를 함께 확인한다. AC 비교 기준은 2.4 GHz HT40 2스트림과 5 GHz VHT80 2스트림 MCS9·짧은 보호 간격, AX 비교 기준은 AP 모드의 HE40·HE80 2스트림 MCS11이다. 더 많은 스트림으로 같은 급의 전송률을 제공하는 경우도 고려한다. 표시된 등급은 드라이버에서 확인한 기능에 따른 추정이다. 순정 보드의 실제 활성 안테나 수나 차량에서의 처리량을 보증하지 않는다. 구형 커널의 단건 조회에서는 HE 정보가 빠져 AC 기준까지만 확인될 수 있다.

기능 조회에는 Linux [nl80211 속성](https://github.com/torvalds/linux/blob/v6.1/include/uapi/linux/nl80211.h)과 [분할 응답](https://github.com/torvalds/linux/blob/v6.1/net/wireless/nl80211.c)을 사용한다. USB ID 계열의 대조 출처는 Linux rtw88의 [8821CU](https://github.com/torvalds/linux/blob/master/drivers/net/wireless/realtek/rtw88/rtw8821cu.c), [8822BU](https://github.com/torvalds/linux/blob/master/drivers/net/wireless/realtek/rtw88/rtw8822bu.c), [8812AU](https://github.com/torvalds/linux/blob/master/drivers/net/wireless/realtek/rtw88/rtw8812au.c) 장치 표다.

### 무선 AA 연결 단계

[기본 필터](../../src/d-native/crates/d-core/src/logd/basic/aa_tcp.rs)의 `aatcp v=1` 행을 같은 기록 구간의 `try`별로 읽는다. `ms`는 Wi-Fi 결과부터 경과한 시간이며 결과를 보기 전에는 -1이다. `gpm`은 현재 단계, `peak`는 도달한 최고 단계다.

| 관측 | 해석 |
|---|---|
| `ev=wifi wifi=1` | 휴대전화가 Wi-Fi 성공을 통보했다. 0은 비성공, -1은 미확인이다. |
| `ev=listen`, `ev=accept`, `ev=callback` | 각각 차량 TCP 수신 대기, 접속 수락, 연결 콜백이다. `listen`, `accept`, `cb`는 해당 시도에서 각 신호를 보았는지 나타낸다. |
| `ev=createfail`, `bindfail`, `listenfail`, `acceptfail`, `reject` | 소켓 생성·바인딩·수신 대기·접속 수락 실패 및 수락 직후 거절을 구별한다. |
| `ev=start`, `gpm`, `bt`, `down`, `end` | 연결 시도와 단계 진행, 블루투스 제어 연결 종료, 데이터 연결 종료, 초기 상태 복귀를 나타낸다. `peak=6`은 세션 활성화 단계에 도달한 기록이다. |

`tables`와 `tcp`는 이벤트 시점에 해당 앱 UID의 로컬 TCP 40515 포트만 집계한다. `tables`의 1은 IPv4, 2는 IPv6, 3은 둘 다 읽었음을 뜻한다. 0이면 읽은 표가 없고 -1이면 표본을 수집하지 않았다. `tcp`는 수신 대기 1, 연결 요청 수신 2, 연결 성립 4, 종료 중 8을 더한 값이다. 0은 읽은 표에 해당 상태가 없다는 뜻이고 -1은 미확인이다. 주소, UID, 소켓 번호는 이 진단 행에 남기지 않는다.

예를 들어 `wifi=1 accept=0 cb=0 peak=3` 뒤에 종료됐다면 차량의 수락 기록이 나오기 전까지 조사 범위를 좁힐 수 있다. 커널의 순간 표본과 앱의 수락 신호는 구분한다. 수신 대기 소켓을 재사용하거나 표본 사이에 상태가 바뀌면 일부 기록이 없을 수 있다. 이 정보만으로 휴대전화의 미시도나 동글 불량을 확정할 수 없다.

휴대전화가 블루투스 기기 목록에 정상적으로 나타나더라도 Android Auto(AA)나 CarPlay(CP)의 무선 프로젝션 세션이 열리려면 전화가 헤드유닛의 Wi-Fi 접속점(AP)에 연결해 TCP/AirPlay 제어 및 미디어 포트(`40515` / `7000`)에 도달해야 한다. 공식 V039 프로필 4종(`NEEV`·`AX1`·`NX4`·`CEEV`, `14`개 `os` 선택자) 및 호환 한국형(`*.KOR.*`) Gen5W 헤드유닛은 내장 Wi-Fi 칩셋이 없는 사양과 있는 사양이 공존하며, 외장 USB Wi-Fi 동글을 장착한 차량에서도 **순정 Wi-Fi 스택이 동글을 통합 관리하는 구성**과 **독립 `hostapd`가 별도 핫스팟을 운영하는 구성**이 갈린다.

단풍(`0.9.2` 이후 범용 아키텍처, `0.9.3` `dp-usbwifi` 통일, `0.9.7-r3` `dp-usbwifi/service.sh` → `DCore usbwifi` 트램펄린 기동)은 **칩셋 이름과 외부 패키지 ID를 하드코딩하지 않는 3계층(3-Tier) Wi-Fi 소유권 판별기**를 통해 순정 관리 경로를 절대 훼손하지 않으면서, 독립 외부 USB AP가 이미 송출 중인 차량에서만 **읽기 전용**으로 실제 AP 자격정보·주파수·IPv4 주소를 관찰해 단기 메모리 임대(`ApLease`)로 프로젝션 앱에 전달한다. `[service.0]`의 [`packaging/runtime/dp-usbwifi/service.sh`](../../packaging/runtime/dp-usbwifi/service.sh)는 `exec /data/nemesis/apps/danpung/bin/DCore usbwifi "$@"` 3줄 트램펄린으로 [`DCore usbwifi`](../../src/d-native/crates/d-core/src/usbwifi.rs)에 진입해 `DANPUNG_GRT_NATIVE_HELPER` 환경변수와 `app_process` `ProviderMain` 수명을 감독한다. 드라이버 적재, 인터페이스 기동, `hostapd`/`dnsmasq` 실행과 채널 변경은 외부 동글·핫스팟 스택의 책임이며, 단풍 제공자는 이를 시작·정지·재설정하지 않는다. [제공자 코어](../../src/dp-usbwifi/kr/danpung/grt/ProviderCore.java) · [대상 환경 판별기](../../src/dp-usbwifi/kr/danpung/grt/SystemProbe.java) · [DCore usbwifi 감독자](../../src/d-native/crates/d-core/src/usbwifi.rs) · [프로젝션 소비자](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java)

---

## 1. 칩셋·패키지 비의존 3계층(3-Tier) Wi-Fi 분류 체계

`0.9.1` 이전에는 특정 드라이버 베이스명이나 특정 외부 패키지 경로에 의존하는 휴리스틱이 남아 있었다. `0.9.2`부터 `SystemProbe.builtin()`과 `resolveBuiltinClass()`는 장치 이름(`wlan0`)이나 특정 칩셋·패키지 ID에 의존하지 않고, **물리 버스 경로(`/sys/class/net/wlan0/device`)**, **순정 `IWifiManager` Binder 응답**, 그리고 **`/proc`의 독립 `hostapd` 실존 여부**만으로 전체 Wi-Fi 구성을 세 계층으로 엄격히 분류한다. [3계층 판별 로직](../../src/dp-usbwifi/kr/danpung/grt/SystemProbe.java)

```mermaid
flowchart TD
    START["SystemProbe.builtin() 1초 주기 호출"] --> C1A{"/sys/class/net/wlan0 비USB 물리 장치?"}
    C1A -- "예 (WLAN0_BUILTIN)" --> YES1["Class 1: BUILTIN_YES (/proc 스캔 0회, 순정 경로 유지)"]
    C1A -- "아니오" --> WIFI{"IWifiManager 조회: isWifiSupported / getModuleVersion"}
    WIFI -- "Binder 없음 또는 예외" --> UNK["BUILTIN_UNCERTAIN (판정 보류 및 외부 조회 차단)"]
    WIFI -- "isWifiSupported==true 또는 module==WIFI_*" --> YES1
    WIFI -- "module==NONE, supported==false, boot_completed==1" --> USB{"WLAN0_USB 존재?"}
    WIFI -- "그 외 (부팅 중 등)" --> UNK
    USB -- "예 (USB wlan0)" --> EXT{"/proc에 비순정 독립 hostapd 활성?"}
    EXT -- "아니오 (netd 및 순정 conf만)" --> YES2["Class 2: BUILTIN_YES (순정 통합 USB wlan0, 예: jmk-wifi류)"]
    EXT -- "예 (독립 hostapd 활성)" --> NO3["Class 3: BUILTIN_NO (BuiltinGate 3표본·5초 안정화 진입)"]
    USB -- "아니오 (wlan0 부재)" --> NO3
```

### 계층별 판별 조건과 프로젝션 동작 비교

| 계층 | 진단 표기 (`wifi.backend`) | 물리·서비스 관찰 조건 (`SystemProbe`) | 제공자 판정 (`ProviderCore`) | 프로젝션 연결 및 AP 정보 경로 |
|---|---|---|---|---|
| **Class 1 (내장 Wi-Fi)** | `builtin` | 비USB 물리 `wlan0`(`classifyWlan0 == WLAN0_BUILTIN`), 또는 `IWifiManager.isWifiSupported() == true`, 또는 `getModuleVersion()`이 `"WIFI_*"` 접두사 | `BUILTIN_YES` → `BUILTIN_PRESENT (1)` | **외부 조회 0회.** `/proc` 스캔조차 생략하고 순정 `WifiManager` AP 경로를 100% 그대로 사용한다. |
| **Class 2 (순정 통합 USB Wi-Fi)** | `usb-wlan0` | `sys.boot_completed == "1"`, `module == "NONE"`, `isWifiSupported() == false`, 물리 USB `wlan0`(`usbPath`에 `/usb` 포함, 가상 `/devices/virtual/` 배제), 그리고 독립 외부 `hostapd` 미관찰 (`isStockHostapd()`만 허용) | `BUILTIN_YES` → `BUILTIN_PRESENT (1)` | `jmk-wifi` 등 순정 `netd` / `/data/misc/wifi/hostapd.conf`에 통합되는 모든 USB 드라이버 패키지를 칩셋·패키지 ID 무관하게 순정 스택으로 존중한다. 외부 임대 IPC를 열지 않는다. |
| **Class 3 (독립 외부 USB SoftAP)** | `grt` 또는 `external-usb` | `sys.boot_completed == "1"`, `module == "NONE"`, `isWifiSupported() == false`, USB `wlan0` 부재 또는 비순정 독립 `hostapd` 활성 (`uid ∈ {0, 1010}`, `ppid != netd`, 설정 경로 `!= /data/misc/wifi/hostapd.conf`) | `BUILTIN_NO` → `BuiltinGate` 통과 후 `ap()` 2단계 탐색 | Stage 1(GRT 고속 경로) → Stage 2(범용 외부 `hostapd` 탐색)를 거쳐 안정화된 `ApLease`를 AA·CarPlay·테마 소비자에 공급한다. |
| **판정 보류** | `none` / `builtin-unknown` | 부팅 미완료, `wifi` Binder 미응답, `wlan0/device` 누락으로 정준 경로가 `/sys/class/net/` 내부나 `/devices/virtual/`에 머무는 경우 | `BUILTIN_UNCERTAIN` → `BUILTIN_UNKNOWN (2)` | 외부 AP 자격정보를 절대 읽거나 공급하지 않으며, 다음 1초 주기에서 재평가한다. |

### `classifyWlan0()`과 `isStockHostapd()`의 오탐 방지 경계

1. **가상 인터페이스 및 깨진 심볼릭 링크 차단**: `classifyWlan0()`은 `/sys/class/net/wlan0/device`의 정준 경로(`getCanonicalPath()`)에 `/sys/class/net/` 또는 `/devices/virtual/`이 포함되면 물리 장치로 인정하지 않고 `WLAN0_NONE`으로 내려 보낸다. `device` 심볼릭 링크가 없는 경우에도 인터페이스 자체의 정준 경로가 `/sys/class/net/` 밖의 실제 버스 장치인지 이중 확인한다.
2. **순정 `hostapd`와 외부 `hostapd` 분리**: `findExternalHostapds()`는 먼저 `/proc/<pid>/comm`이 `hostapd`로 시작하는 프로세스만 사전 필터링해 CPU 부하를 최소화하고(`MAX_EXTERNAL_HOSTAPDS = 8`), `hostapd_cli`/`hostapd-cli`는 제외한다. 그다음 `isStockHostapd()`가 부모 프로세스(`/proc/<ppid>/cmdline`)가 `/system/bin/netd`이거나 정준 설정 경로가 `/data/misc/wifi/hostapd.conf`이면 순정 관리 프로세스로 분류해 제외한다.
3. **공존 패키지 정책(`NEMESIS.data`)**: 단풍 LivePatch 패키지는 `usbwifi.hotspot`(GRT)이나 `jmk-wifi`를 필수 의존성으로 요구하지 않으며, 두 패키지 모두와 공존할 수 있다(차량당 둘 중 하나만 설치). 경쟁 프로젝션·TBT 패키지만 `DEPENDS` 총 23개(`usb-handler@>=1.17.4` 1개 + `!conflict` 22개: `!wireless.projection`, `!jmk-autoplay`, `!jmk-autoplay-hud` 등)로 차단하고, 내장/순정 타일 호환을 위해 공유 안전 속성 `persist.wifi.state=3`을 설정한다. [`package_format.py`](../../tools/package_format.py)

---

## 2. `BuiltinGate`와 제공자 상태 머신

콜드 부팅 직후에는 내장 Wi-Fi 드라이버 초기화가 아직 끝나지 않아 `wlan0`이나 `IWifiManager`가 일시적으로 부재로 보일 수 있다. `ProviderCore.BuiltinGate`는 단 한 번의 부재 관찰로 외부 경로를 열지 않도록 **시간과 표본 수 이중 장벽**을 강제한다. [BuiltinGate 구현](../../src/dp-usbwifi/kr/danpung/grt/ProviderCore.java)

- **외부 탐색 허용 조건**: `raw == BUILTIN_NO`가 **서로 다른 시각(`last != now`)에서 3표본 이상** 누적되고, 첫 부재 표본 이후 경과 시간이 **`>= 5,000 ms (5초)`**에 도달해야 비로소 `READY` 게이트를 연다.
- **내장 우선 즉시 승리(Positive Wins Immediately)**: 누적 도중이든 `READY` 이후든 단 한 번이라도 `BUILTIN_YES`가 관찰되면 즉시 카운터를 0으로 초기화하고 `BUILTIN_PRESENT`를 반환하며 모든 외부 후보와 대기 상태를 폐기한다.
- **단조 시계 역행 및 음수 시각 방어**: `now < 0`이거나 `now < last`인 시계 역행이 감지되면 누적된 부재 표본을 모두 폐기하고 `BUILTIN_UNKNOWN`으로 되돌려 처음부터 3표본·5초를 다시 수집한다.

```mermaid
stateDiagram-v2
    [*] --> BUILTIN_UNKNOWN: ProviderMain 시작 (epoch = SecureRandom)
    BUILTIN_UNKNOWN --> BUILTIN_PRESENT: BUILTIN_YES 1회 즉시 전환 (외부 후보 폐기)
    BUILTIN_UNKNOWN --> AP_PROBE: BUILTIN_NO 3표본 이상 및 경과 >= 5초
    BUILTIN_PRESENT --> BUILTIN_UNKNOWN: BUILTIN_NO 또는 UNCERTAIN (재수집 시작)
    AP_PROBE --> TRANSITION: 첫 유효 Candidate C1 관찰 (pending = C1)
    AP_PROBE --> NONREADY: ABSENT(3) / STOPPED(4) / STA(5) / NOT_READY(6) / INVALID(7)
    TRANSITION --> READY: 동일 C1 재관찰 및 now - pendingAt >= 1000ms (generation++, expires += 3s)
    TRANSITION --> TRANSITION: 후보 변경 또는 1초 미만 경과 (pending 갱신)
    READY --> READY: 동일 C1 유지 및 now <= expires (세대 유지, expires += 3s 연장)
    READY --> TRANSITION: 새 후보 C2 관찰 또는 TOCTOU 재시작 감지 (generation++)
    READY --> BUILTIN_PRESENT: BUILTIN_YES 감지 (즉시 순정 제어 반환)
    READY --> STOPPING: role=0 정지 요청 또는 ShutdownHook (status=10)
    NONREADY --> TRANSITION: 유효 Candidate 출현
    STOPPING --> [*]
```

---

## 3. 외부 AP 2단계 탐색, 보안 검증 및 `ap_probe.c` `nl80211` ACS 해석

`BuiltinGate`를 통과하면 `SystemProbe.ap()`가 두 단계의 읽기 전용 파이프라인으로 활성 외부 USB AP를 검증한다.

### 3.1 Stage 1 (GRT 고속 경로) → Stage 2 (범용 외부 `hostapd` 탐색)

1. **Stage 1 (`probeGrtFastPath`)**: `/data/nemesis/{apps,packages}/usbwifi.hotspot`이 정준 디렉터리로 존재하고 `persist.sys.usbwifi.hotspot == "1"`, `config/hotspot.conf`의 `WIFI_MODE == "ap"`일 때 동작한다. `daemon.pid` / `hostapd.pid` / `dnsmasq.pid`의 PID·UID(`0`)·부모-자식 계보(`host.parent == daemon.pid && dhcp.parent == daemon.pid`)·실행 인자(`--interface=<iface>`, `--dhcp-alternate-port=1067,68`, `--keep-in-foreground`)·설정 파일과 제어 소켓을 확인한다. `WIFI_MODE == "sta"`이면 `STA_MODE (5)`를 기록하고, 데몬이 중지되었거나 레이아웃이 변경된 경우에는 오류로 굳히지 않고 즉시 Stage 2로 폴백한다.
2. **Stage 2 (`probeGenericExternalAp`)**: 특정 패키지에 종속되지 않는 범용 경로다. `/proc`에서 찾은 비순정 `hostapd` 후보가 **정확히 1개(`found.size() == 1`)**여야 한다. 0개이면 `STA_MODE` 또는 `EXTERNAL_ABSENT (3)`/`EXTERNAL_STOPPED (4)`, **2개 이상이면 첫 번째를 추측하지 않고 즉시 `INVALID_SOURCE (7)`**로 거부한다.

### 3.2 `hostapd` 인자·설정·보안·네트워크 파싱 계약표

| 검사 영역 | 구현 메서드 (`SystemProbe` / `ProviderCore`) | 허용 계약 및 거부 조건 |
|---|---|---|
| **실행 인자 (`argv`)** | `parseHostapdArgs(argv)` | 위치 인자 `.conf`, `-c <conf>`, 선택적 `-i <iface>` 오버라이드, `-P/-e/-g/-G/-f/-u <val>`, `--` 지원. 설정 파일 2개 이상·빈 인자·중복 `-i`는 `invalid=true`로 거부 |
| **경로·소유권·권한** | `safeConfigPath()`, `safeConfigOwnership()` (`lstat`), `approvedRoot()` | 심볼릭 링크 금지(`abs == canonical`), `STOCK_HOSTAPD_CONF` 제외, 허용 루트 4곳(`/data/misc/wifi/`, `/data/local/tmp/`, `/data/nemesis/`, `/data/system/`) 하위만 허용, `uid ∈ {0, 1010}`, 정규 파일(`0100000`), r2에서 그룹·기타 사용자 쓰기(`0022`) 금지 |
| **설정 문법 및 WPA2 보안** | `ProviderCore.parse(text, 16384)`, `validHostapdSecurity()` | 최대 16 KiB 리터럴 `key=value`(셸 평가 0회, NUL·중복 키 거부). `driver=nl80211`(지정 시), `wpa=2`, `rsn_pairwise`/`wpa_pairwise`에 `CCMP`, `wpa_key_mgmt`에 `WPA-PSK`, UTF-8 `1..32 B` 제어문자 없는 SSID, `8..63` ASCII 인쇄 가능 PSK 필수 |
| **제어 소켓 (`ctrl_interface`)** | `parseCtrlInterfaceDir()`, `safeSocketOwnership()` | `"/path"` 또는 `"DIR=/path [GROUP=...]"` 양식 지원, 허용 루트 하위·심볼릭 링크 금지·UNIX 소켓(`0140000`)·`uid ∈ {0, 1010}`·`PING → PONG` 응답 필수 (소켓 교환 타임아웃 `350 ms`) |
| **무선 인터페이스·IPv4** | `validWirelessIface()`, `isUsbWirelessSysfs()`, `singleHostIpv4()` | `dl3ap0` 또는 정규식 **`(?:rtwlan\|wlan\|ap\|uap\|softap\|ra\|ath)[0-9]{1,3}`** (`eth0`/`lo`/`rmnet*`/`wlx*` 차단). `wireless` 또는 `phy80211` + 물리 USB 버스 경로 + `UP` 상태 + 루프백·`169.254/16` 제외 **단일 호스트 IPv4**(`prefix 1..30`, 네트워크/브로드캐스트 주소 거부) |
| **TOCTOU 재검증** | `probeGrtFastPath()` / `probeGenericExternalAp()` 말미 | 제어 소켓/커널 조회 직후 설정 파일 바이트, 프로세스 `pid:starttime`, `ifindex`가 조회 전과 100% 동일한지 재확인. 불일치 시 즉시 `TRANSITION (8)` 반환 |

### 3.3 ACS (`channel=0` / `acs_survey`)와 `DCore netlink-ap` `nl80211` 커널 조회

Android 4.4 계열의 구형 `hostapd` 바이너리는 제어 소켓의 `STATUS` 명령을 지원하지 않거나(`UNKNOWN COMMAND`), `ctrl_interface` 자체를 열지 않는 경우가 있다. 또한 자동 채널 선택(ACS)을 사용하는 핫스팟은 `hostapd.conf`에 `channel=0` 또는 `channel=acs_survey`를 기록하므로 설정 파일만 읽어서는 실제 송출 채널·주파수를 알 수 없다.

이를 해결하기 위해 단풍은 **쉘·쓰기 호출이 전혀 없는 정적 `bin/DCore netlink-ap` 커널 조회 서브커맨드**(원본 소스 [`src/d-native/crates/d-core/src/usbwifi/netlink_ap.rs`](../../src/d-native/crates/d-core/src/usbwifi/netlink_ap.rs), 구 단독 `danpung-netlink-ap` ELF를 `0.9.7-r3`에서 `DCore`로 통합)를 제공한다. [읽기 전용 Netlink 구현](../../src/d-native/crates/d-core/src/usbwifi/netlink_ap.rs) · [네이티브 빌더](../../tools/build-d-native.py) · [자바 디코더](../../src/dp-usbwifi/kr/danpung/grt/KernelApProbe.java)

1. **커널 교환 절차 (`netlink_ap.rs`)**:
   - `socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK, NETLINK_GENERIC)`(ARM EABI syscall `281`)을 열어 바인드하고 커널 할당 `pid`를 조회한다.
   - `GENL_ID_CTRL (16)`에 `CTRL_CMD_GETFAMILY (3)` + `CTRL_ATTR_FAMILY_NAME="nl80211"`을 전송해(`poll` 250 ms, `MSG_TRUNC|MSG_DONTWAIT`, 커널 피어 `pid=0, groups=0` 검증) 동적 `nl80211` 패밀리 ID를 획득한다.
   - 획득한 패밀리 ID에 **`NL80211_CMD_GET_INTERFACE (5)`** + `NL80211_ATTR_IFINDEX (3) = <wanted>`를 전송해 커널 응답에서 정확히 5개 속성(`IFINDEX=3`, `IFTYPE=5`, `MAC=6`, `WIPHY_FREQ=38`, `SSID=52`)이 중복·숨김 플래그(`NLA_F_*`) 없이 모두 존재하고, **`iftype == 3 (NL80211_IFTYPE_AP)`**이며 `freq ∈ 1..100000 MHz`이고 유니캐스트 비영(non-zero) MAC인지 검증한다.
2. **고정 64바이트 바이너리 응답 프레임 (`LNAP` v1)**:

| 바이트 오프셋 | 크기 | 엔디안 / 형식 | 필드 및 검증 규칙 (`KernelApProbe.decode`) |
|---|---:|---|---|
| `0..3` | 4 B | ASCII | 매직 `"LNAP"` |
| `4` | 1 B | uint8 | 프로토콜 버전 `1` |
| `5` | 1 B | uint8 | 상태 코드: `0=OK`, `1=UNSUPPORTED`, `2=NOT_READY`, `3=INVALID` |
| `6..7` | 2 B | uint8, uint8 | 예약 `0`, 전체 프레임 길이 `64` |
| `8..11` | 4 B | Big-Endian u32 | 커널 `ifindex` (요청한 `expectedIndex`와 일치 필수) |
| `12..15` | 4 B | Big-Endian u32 | `iftype` (`3 = NL80211_IFTYPE_AP` 필수) |
| `16..19` | 4 B | Big-Endian u32 | 실제 송출 주파수 `frequency` (MHz, 예: `5220`) |
| `20..21` | 2 B | uint8, uint8 | `ssidlen` (`1..32`), 패딩 `0` |
| `22..27` | 6 B | raw bytes | 실제 BSSID MAC 6바이트 (멀티캐스트·전부 0·브로드캐스트 거부) |
| `28..59` | 32 B | UTF-8 + zero pad | 활성 SSID (`28+ssidlen..63` 전 바이트 반드시 `0`) |
| `60..63` | 4 B | zero pad | 예약 패딩 (실패 상태 `!= OK`일 때는 `8..63` 전 바이트 `0` 필수) |

3. **ACS 채널 역산 (`ProviderCore.channelForFrequency`)**:
   - 설정 파일이 `channel=0` 또는 `channel=acs_survey`일 때, `fromLive()`/`fromKernel()`은 커널 또는 `hostapd STATUS`에서 받은 실제 `freq`(MHz)로 채널 번호를 역산한다: 2.4 GHz(`2412..2472 MHz` → `(freq - 2407) / 5`, `2484 MHz` → `14`), 5 GHz(`5180..5885 MHz` → `(freq - 5000) / 5`, 예: **`5220 MHz` → 채널 `44`**).
   - 역산된 채널과 주파수가 `ProviderCore.frequency(channel) == frequency`를 만족하고, 커널의 `bssid`/`ssid`가 `sysfs` MAC 및 `hostapd.conf` SSID와 정확히 일치해야만 `Candidate`가 승인된다.
   - `KernelApProbe.query()`는 환경변수 `DANPUNG_GRT_NATIVE_HELPER`가 정준 실행 파일(`bin/DCore`, `DCore netlink-ap <ifindex>`)인지 확인하고, 동시 실행 워커를 최대 1개·제한 시간 `1,000 ms`로 묶는다.

---

## 4. 2표본 안정화, 3초 세대 임대(`ApLease`) 및 무유출 IPC 프로토콜

외부 AP가 갓 올라왔거나 재시작되는 순간에 반쪽짜리 자격정보가 프로젝션으로 흘러드는 것을 막기 위해 `ProviderCore`와 `ProviderMain`, `ExistingApClient`는 **2표본 안정화 → 단기 임대(Lease) → 피어 커널 인증 IPC**의 3중 경계를 둔다.

```mermaid
sequenceDiagram
    participant Poll as ProviderMain (root, 1초 주기)
    participant Prop as SystemProperties (sys.danpung.grt.ap)
    participant Sock as LocalServerSocket (kr.danpung.grt.usbwifi.v1)
    participant Client as ExistingApClient (UID 1000 워커)
    participant App as GPM / PP / iAP2 / DiPO

    Note over Poll: BuiltinGate: BUILTIN_NO 3표본 및 >=5초 통과
    Poll->>Poll: t=0s 유효 Candidate C1 관찰 (pending=C1)
    Poll->>Prop: "1;8;epoch;gen1;0" (TRANSITION)
    Note over Client: status=8 -> 소켓 미오픈 (pendingHint=true만 노출)
    Poll->>Poll: t=1s 동일 Candidate C1 재관찰 (now - pendingAt >= 1000ms)
    Poll->>Poll: generation++ (gen2), expires = now + 3000ms
    Poll->>Prop: "1;0;epoch;gen2;expires" (READY, 비밀정보 0바이트)
    Client->>Prop: ApLease.gate(discovery, now) 확인
    Client->>Sock: connect(ABSTRACT) + setSoTimeout(600ms)
    Client->>Sock: getPeerCredentials().uid == 0 검증
    Client->>Sock: write(MAGIC=0x4c475731, VER=1, role=1..4)
    Sock->>Sock: SO_PEERCRED(uid=1000) + /proc/pid/cmdline == 허용 패키지 검증
    Sock-->>Client: Snapshot + Candidate (iface, ssid, psk, bssid, ipv4, freq, ch)
    Client->>Client: ApLease.parse + valid() + epoch/gen/fresh 재검증
    Client-->>App: volatile ApLease 발행 (메모리 전용, 로그/디스크 저장 금지)
    Note over Poll: 매 1초 동일 후보 유지 시 동일 generation으로 expires += 3초 연장
```

### 4.1 `kr.danpung.grt.usbwifi.v1` 추상 소켓 와이어 프레임 구조

| 방향 | 필드 순서 및 타입 (Java `DataOutputStream` Big-Endian) | 크기 / 상한 (`ApLease.parse`) | 비고 |
|---|---|---|---|
| **요청 (Client → Root)** | `int magic` (`0x4c475731` `"LGW1"`), `int version` (`1`), `int role` (`0..4`) | 고정 `12 B` | `role=0`은 root 전용 종료(`ProviderMain stop`), `1..4`는 시스템 앱 조회 |
| **응답 헤더 (Root → Client)** | `int magic`, `int version`, `int status` (`0..10`), `long epoch`, `long generation`, `long issued`, `long expires` | 고정 `44 B` | `status != 0`이면 여기서 스트림 종료(`null` 반환) |
| **응답 본문 (`status == 0` 전용)** | `writeUTF(iface)`, `writeUTF(ssid)`, `writeUTF(psk)`, `writeUTF(bssid)`, `writeUTF(ipv4)`, `int prefix`, `int frequency`, `int channel`, `int security` | 할당 전 상한 검사: `iface<=45`, `ssid<=96`, `psk<=64`, `bssid<=17`, `ipv4<=15` + 4개 `int` (`16 B`) | `expires - issued <= 3000 ms`, `security == 2` (WPA2), `frequency(channel) == frequency` 재검증 |

### 4.2 제로 비밀 유출과 상호 커널 피어 인증 (`SO_PEERCRED`)

- **시스템 속성(`sys.danpung.grt.ap`) 포맷**: 오직 `1;<status>;<epoch>;<generation>;<expires>` 5개 정수(최대 91자)만 기록한다. SSID, 암호(PSK), BSSID, IPv4, 인터페이스 이름은 시스템 속성·표준출력·logcat·파일 어디에도 기록되지 않는다.
- **서버 측 피어 인증 (`ProviderCore.authorized`)**: `LocalSocket.getPeerCredentials()`로 커널이 채운 `uid`와 `pid`를 읽고 `/proc/<pid>/cmdline`의 첫 NUL 이전 실행 이름을 대조한다. 호출자가 전달하는 문자열에 의존하지 않는다.

| `role` | 허용 UID | 허용 프로세스 (`/proc/<pid>/cmdline`) | 소비 지점 |
|---:|---:|---|---|
| `0` | `0` (root) | (프로세스명 생략) | 서비스 정지 요청 (`ProviderMain stop`) |
| `1` | `1000` (system) | `com.google.android.projection.sink` (`HKMC_GPM`) | 무선 AA `WirelessExplorer` / `CarWifiCredentials` |
| `2` | `1000` (system) | `com.daudio.app.phoneprojection` (`PhoneProjection`) | 무선 프로젝션 준비 상태·AP 활성화 확인 |
| `3` | `1000` (system) | `com.tcc.iap2server` (`Iap2ServerApp`) | CarPlay iAP2 `WiFiAccessoryConfigInformation` |
| `4` | `1000` (system) | `com.daudio.app.dipo` (`HKMC_DiPO`) | DiPO 외부 AP 소유권 및 CarPlay 테마 `StartSession` |

- **클라이언트 측 방어 (`ExistingApClient`)**: 연결 대상 서버의 `SO_PEERCRED` UID가 `0`(root)인지 확인하고, Android 4.4.2 KitKat에서 `connect()` 전 `setSoTimeout()`이 `IOException("socket not created")`를 던지고 `connect(addr, timeout)`이 미지원인 제약을 피하기 위해 **750 ms 워치독 타이머**로 `connect()`를 감싼 뒤 연결 직후 `setSoTimeout(600)`을 설정한다(`0.9.1` 수정). 또한 `ProviderMain.closeAccepted()`와 `ExistingApClient.closeSocket()` 모두 KitKat `LocalSocket` FD 누수 정리 경로를 포함한다. [클라이언트 런타임](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/ExistingApClient.java)

### 4.3 전체 상태 코드 (`0..10`)와 진단 매핑

| 코드 | 상태 이름 | 의미 및 개발자가 좁힐 점검 범위 |
|---:|---|---|
| `0` | `ready` | 2표본 안정화 완료 및 3초 임대 유효. 이후 실패는 소비자 세대/권한 또는 전화의 Wi-Fi 접속·라우팅 단계다. |
| `1`, `2` | `builtin-present`, `builtin-unknown` | Class 1/2 순정 관리 확정 또는 부팅·신호 보류 상태. 외부 AP 임대 IPC는 의도적으로 비활성이다. |
| `3`, `4`, `5` | `grt-absent`, `grt-stopped`, `sta-mode` | 외부 AP 부재, 서비스 정지, 또는 클라이언트(STA) 모드. 상태 문자열의 `grt-*`는 프로토콜 호환 이름이며 `EXTERNAL_ABSENT`/`EXTERNAL_STOPPED`와 동일 값이다. |
| `6`, `7` | `ap-not-ready`, `invalid-source` | 인터페이스 `DOWN`·IPv4 미할당·제어 소켓 미준비(`6`), 또는 다중 외부 `hostapd`·보안 미달·주파수/채널 불일치·다중 IPv4(`7`). |
| `8`, `9`, `10` | `transition`, `unsupported`, `stopping` | 1초 안정화 대기 또는 TOCTOU 재시작 감지(`8`), 커널 `nl80211` 미지원(`9`), 제공자 종료 중(`10`). |

---

## 5. `eth0` `/24` 서브넷 충돌 감지와 ADB 네트워크 완화

무선 AP가 `ready (0)` 상태이고 휴대전화가 Wi-Fi에 정상 연결되었더라도, 헤드유닛의 유선 이더넷 `eth0`에 핫스팟과 **같은 `/24` 대역의 IPv4 주소**가 살아 있으면 커널 라우팅 테이블에 동일 대역 경로가 둘 생겨 프로젝션 TCP 연결(`40515` / `7000`)이 유선 쪽으로 새거나 응답이 끊긴다.

기준 한국형 Gen5W 환경에서는 **`persist.service.adb.tcp.enable=1`**이 켜져 있을 때 순정 `init`이 `eth0`에 `192.168.0.123`을 부여하며, 이는 순정/외장 핫스팟의 `192.168.0.1/24` 대역과 정확히 충돌한다.

1. **설치 후처리 완화 (`packaging/runtime/scripts/post.sh` → `DCore hook post`)**: 설치 시 `persist.service.adb.tcp.enable`이 `1`로 켜져 있는 경우에만 `/data/nemesis/danpung-control/adb.saved`에 복구 표식을 보존하고(필요 시 `persist.adb.tcp.port=5555`도 기록), `persist.service.adb.tcp.enable`을 `0`으로 내려 `eth0` 충돌을 막는다. 이미 `0`인 차량은 건드리지 않는다. [후처리 ADB 완화](../../src/d-native/crates/d-core/src/hooks/install.rs)
2. **실시간 충돌 진단 (`DCore ctl diag health` 및 `wifi.eth_clash`)**: `DCore` 진단 수집기([`info.rs`](../../src/d-native/crates/d-core/src/ctl/collect/info.rs))가 네트워크 인터페이스 출력을 파싱할 때 허용 인터페이스(`eth0`, `wlan*`, `rtwlan*`, `ap*`, `uap*`, `softap*`, `ra*`, `ath*`, `p2p*`)의 상태와 엄격한 4옥텟 IPv4 주소만 추출하며 MAC 주소·`wlx*`·`rmnet*`는 수집하지 않는다. `UP` 상태의 `eth0` IPv4와 `UP` 상태의 무선 IPv4 중 하나라도 앞 24비트(`a.b.c`)가 일치하면 `clash=1` (`wifi.eth_clash=1`), 양쪽이 모두 관찰되고 겹치지 않으면 `0`, 한쪽이 없으면 `-1`로 보고한다. [네트워크 충돌 판정](../../src/d-native/crates/d-core/src/ctl/collect/info.rs)

---

## 6. 세 소비 경로의 외부 AP 임대 주입과 합성 종단 추적

유효한 Class 3 `ApLease`는 단풍의 세 프로젝션 소비 경로에 일관되게 주입되며, 외부 AP가 취소·만료된 뒤에는 이전에 외부 AP를 사용했던 세션이 오래된 자격정보로 되돌아가지 못하도록 `blockStaleExternal()`이 차단한다(단, `1;1;` 즉 `BUILTIN_PRESENT`가 명시 확인되면 순정 경로로 제어권을 즉시 복귀시킨다).

| 소비 대상 | 역할 ID | 주입 메서드 및 동작 | 전송 직전 / 실패 시 안전 장치 |
|---|---:|---|---|
| **Android Auto (`HKMC_GPM`)** | `1` | `aaWifiData()`가 `WifiData`(`ssid`, `psk`, `bssid`, `ipv4`, 포트 `40515`, `WPA2_PERSONAL`, `[freq]`), `aaCredentials()`가 `CarWifiCredentials`를 채운다. **`aaVersion()`**은 `WirelessExplorer.sendVersionRequestMessage`의 채널 목록을 비우고 실측 대역(`freq < 3000` → `CHANNELS_24GHZ_ONLY`, 그 외 `CHANNELS_5GHZ_ONLY`)과 단일 주파수로 교체한다. | `ThreadLocal<ApLease> MESSAGE_LEASE`로 작성 시점 임대를 묶고, 블루투스 `sendMessage` 직전 `aaMessageAllowed()`가 `ExistingApClient.current(used)`로 세대·만료를 재검증한다. AP 준비 중(`pendingHint`)에는 최대 8건·10초 `AA_PENDING`에 보류한 뒤 동일 peer·연결·세대 확인 후 원래 요청 메서드에서 재계산한다. |
| **CarPlay iAP2 (`Iap2ServerApp`)** | `3` | `iap2Send()`가 `OnSendWifiInformation`을 대체해 `Iap2NotiMsg`(`1=ssid`, `2=psk`, `3=WPA2(2)`, `4=channel`)를 `Parcel`로 직렬화하고 `Iap2WiFiAccessoryConfigInformation(handle, parcel)`을 직접 호출한다(순정 경로의 SSID 로그 출력 우회). | `getmLock()` 안에서 `handle != 0`과 `ExistingApClient.current(s)`를 직렬화 전후 두 번 확인한다. AP가 `transition` 중이면 `pendingIap`를 10초 기한으로 보류했다가 `ready` 전이 시 `mMsgQueue`에 `what=12`를 재투입한다. |
| **CarPlay 테마 (`HKMC_DiPO`)** | `4` | `0.9.2`부터 `StartSession.build()`가 리플렉션(`NEMESIS 1.17.2+` `engine=dex` 개명 `<name>$nms<pos>`에 대비한 `renameOk()` 규율 유지)으로 `ExistingApClient.current()`를 우선 조회해 활성 임대의 `ssid`/`psk`/`channel`·`iface` IPv6 링크로컬/IPv4로 `0x4301` 프레임을 생성한다. [테마 세션 빌더](../../src/kr-cptheme/java/kr/danpung/cpc/StartSession.java) | 임대가 없더라도 `DanpungExistingAp.dipoOwn()`이 참(외부 AP 준비 중·취소 상태)이면 순정 `WifiManager.getWifiApConfiguration()` 폴백 대신 `WHY_AP (24)`로 보류해 잘못된 내장 AP 정보 광고를 막는다. |

**합성 종단 추적 예 (ACS `channel=0` → 채널 44 → AP 도중 교체):**
1. 외부 `hostapd.conf`에 `channel=0`이 설정되어 있고, `danpung-netlink-ap`가 커널 `NL80211_CMD_GET_INTERFACE`로 `iftype=3 (AP)`, `freq=5220 MHz`, 활성 SSID·BSSID를 반환한다.
2. `ProviderCore.fromKernel()`이 `channelForFrequency(5220)`으로 **채널 `44`**를 역산해 `Candidate`를 구성하고, 1초 간격 2표본 일치 후 세대 `gen=2`·만료 `+3,000 ms`의 `ApLease`를 발급한다.
3. GPM의 `DanpungExistingAp.aaVersion(builder)`가 `CHANNELS_5GHZ_ONLY`와 `[5220]`을 채워 `MESSAGE_LEASE`에 세대 `gen=2`를 기록한다.
4. 만일 블루투스 전송 직전 외부 `hostapd`가 재시작되어 `sys.danpung.grt.ap`가 `gen=3 (transition)`으로 바뀌면, `aaMessageAllowed()`가 `ExistingApClient.current(used) == false`를 반환해 이전 세대로 만든 패킷의 송신을 즉시 취소한다.

---

## 7. 기기 전환 연계와 포팅 검증 경계

외부 AP가 `ready (0)` 상태라는 사실은 헤드유닛 핫스팟의 송출 안정성만을 의미한다. 두 휴대전화 간 전환에서는 `SwitchCore`·`HolderTable`이 이전 세션의 실제 종료 통지와 선택 세대를 별도로 추적하며, 통화·후방 카메라·USB 유선 세션은 AP 준비 상태와 독립적으로 우선순위를 갖는다. [전환 상태기계](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/SwitchCore.java) · [양방향 전환 분석](connection-handover.md)

저장소 루트에서 `python -B tools/check.py`를 실행하면 `ProviderCoreTest`(`0.9.5-r5` 검증 **`202/202`** 통과)가 내장/불명 상태에서의 외부 조회 0회, `BuiltinGate` 3표본·5초 경계, 단조 시계 역행, 2표본 안정화, 3초 임대 연장 및 세대 교체, ACS `channel=0` → 실측 주파수 역산, 다중 `hostapd`·비정상 IP/MAC/SSID 거부를 JVM에서 재현한다. 새 차량이나 새 USB 동글에 포팅할 때는 다음 5단계를 순서대로 분리해 확인해야 한다.

1. **소유권 판별**: `wifi.backend`와 `sys.danpung.grt.ap` 상태 코드가 Class 1/2/3 의도와 일치하는지.
2. **실측 주파수·주소 확인**: 제어 소켓 `STATUS` 또는 `danpung-netlink-ap`가 `OK` 및 실제 MHz·단일 IPv4를 반환하고 `wifi.eth_clash == 0`인지.
3. **제공자 전이**: 5초 게이트 + 1초 안정화 후 `sys.danpung.grt.ap`가 `1;0;<epoch>;<gen>;<expires>`로 전이하는지.
4. **소비자 수락**: GPM/iAP2/DiPO 워커가 `SO_PEERCRED` 인증을 통과해 메모리 임대를 수락하고, AP 재시작 시 이전 세대 메시지가 차단되는지.
5. **실차 전화 접속**: Android/iPhone이 광고된 채널·BSSID·SSID에 실제 결합해 포트 `40515`/`7000` 세션을 성립시키는지(공식 V039 프로필 4종 `NEEV`·`AX1`·`NX4`·`CEEV` 중 실차 테스트 수준 ③·④는 국내형 아이오닉 5 `NEEV`[`0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기]에서만 수행했으며, `AX1`·`NX4`·`CEEV` 및 그 외 모든 차종은 설치 지원·수준 ①·② 단계로 호스트 JVM 시험으로 대체할 수 없는 실차 확인 필요). [호스트 시험](../../tests/wifi/ProviderCoreTest.java) · [포팅 절차](../PORTING_KO.md)
