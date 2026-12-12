# 무선 프로젝션 Wi-Fi 접속점 선정과 3계층 외부 AP 소비 구조

휴대전화가 블루투스 기기 목록에 정상적으로 나타나더라도 Android Auto(AA)나 CarPlay(CP)의 무선 프로젝션 세션이 열리려면 전화가 헤드유닛의 Wi-Fi 접속점(AP)에 연결해 TCP/AirPlay 제어 및 미디어 포트(`40515` / `7000`)에 도달해야 한다. 공식 V039 프로필 4종(`NEEV`·`AX1`·`NX4`·`CEEV`, `14`개 `os` 선택자) 및 호환 한국형(`*.KOR.*`) Gen5W 헤드유닛은 내장 Wi-Fi 칩셋이 없는 사양과 있는 사양이 공존하며, 외장 USB Wi-Fi 동글을 장착한 차량에서도 **순정 Wi-Fi 스택이 동글을 통합 관리하는 구성**과 **독립 `hostapd`가 별도 핫스팟을 운영하는 구성**이 갈린다.

단풍(`0.9.2` 이후 범용 아키텍처, `0.9.3` `dp-usbwifi` 통일, `0.9.7-r3` `dp-usbwifi/service.sh` → `DCore usbwifi` 트램펄린 기동)은 **칩셋 이름과 외부 패키지 ID를 하드코딩하지 않는 3계층(3-Tier) Wi-Fi 소유권 판별기**를 통해 순정 관리 경로를 절대 훼손하지 않으면서, 독립 외부 USB AP가 이미 송출 중인 차량에서만 **읽기 전용**으로 실제 AP 자격정보·주파수·IPv4 주소를 관찰해 단기 메모리 임대(`ApLease`)로 프로젝션 앱에 전달한다. `[service.0]`의 [`packaging/runtime/dp-usbwifi/service.sh`](../../packaging/runtime/dp-usbwifi/service.sh)는 `exec /data/nemesis/apps/danpung/bin/DCore usbwifi "$@"` 3줄 트램펄린으로 [`DCore usbwifi`](../../src/d-native/crates/d-core/src/usbwifi.rs)에 진입해 `DANPUNG_GRT_NATIVE_HELPER` 환경변수와 `app_process` `ProviderMain` 수명을 감독한다. 드라이버 적재, 인터페이스 기동, `hostapd`/`dnsmasq` 실행과 채널 변경은 외부 동글·핫스팟 스택의 책임이며, 단풍 제공자는 이를 시작·정지·재설정하지 않는다. [제공자 코어](../../src/dp-usbwifi/kr/danpung/grt/ProviderCore.java) · [대상 환경 판별기](../../src/dp-usbwifi/kr/danpung/grt/SystemProbe.java) · [DCore usbwifi 감독자](../../src/d-native/crates/d-core/src/usbwifi.rs) · [프로젝션 소비자](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java)

---

## 1. 칩셋·패키지 비의존 3계층(3-Tier) Wi-Fi 분류 체계

`0.9.1` 이전에는 특정 드라이버 베이스명이나 특정 외부 패키지 경로에 의존하는 휴리스틱이 남아 있었다. `0.9.2`부터 `SystemProbe.builtin()`과 `resolveBuiltinClass()`는 장치 이름(`wlan0`)이나 특정 칩셋·패키지 ID에 의존하지 않고, **물리 버스 경로(`/sys/class/net/wlan0/device`)**, **순정 `IWifiManager` Binder 응답**, 그리고 **`/proc`의 독립 `hostapd` 실존 여부**만으로 전체 Wi-Fi 구성을 세 계층으로 엄격히 분류한다. [3계층 판별 로직](../../src/dp-usbwifi/kr/danpung/grt/SystemProbe.java#L59-L160)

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
3. **공존 패키지 정책(`NEMESIS.data`)**: 단풍 LivePatch 패키지는 `usbwifi.hotspot`(GRT)이나 `jmk-wifi`를 필수 의존성으로 요구하지 않으며, 두 패키지 모두와 공존할 수 있다(차량당 둘 중 하나만 설치). 경쟁 프로젝션·TBT 패키지만 `DEPENDS` 총 21개(`usb-handler@>=1.17.2` 1개 + `!conflict` 20개: `!wireless.projection`, `!jmk-autoplay`, `!jmk-autoplay-hud` 등)로 차단하고, 내장/순정 타일 호환을 위해 공유 안전 속성 `persist.wifi.state=3`을 설정한다. [`package_format.py`](../../tools/package_format.py#L73-L95)

---

## 2. `BuiltinGate`와 제공자 상태 머신

콜드 부팅 직후에는 내장 Wi-Fi 드라이버 초기화가 아직 끝나지 않아 `wlan0`이나 `IWifiManager`가 일시적으로 부재로 보일 수 있다. `ProviderCore.BuiltinGate`는 단 한 번의 부재 관찰로 외부 경로를 열지 않도록 **시간과 표본 수 이중 장벽**을 강제한다. [BuiltinGate 구현](../../src/dp-usbwifi/kr/danpung/grt/ProviderCore.java#L69-L82)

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
| **경로·소유권·권한** | `safeConfigPath()`, `safeConfigOwnership()` (`lstat`), `approvedRoot()` | 심볼릭 링크 금지(`abs == canonical`), `STOCK_HOSTAPD_CONF` 제외, 허용 루트 4곳(`/data/misc/wifi/`, `/data/local/tmp/`, `/data/nemesis/`, `/data/system/`) 하위만 허용, `uid ∈ {0, 1010}`, 정규 파일(`0100000`), world-writable(`0002`) 금지 |
| **설정 문법 및 WPA2 보안** | `ProviderCore.parse(text, 16384)`, `validHostapdSecurity()` | 최대 16 KiB 리터럴 `key=value`(셸 평가 0회, NUL·중복 키 거부). `driver=nl80211`(지정 시), `wpa=2`, `rsn_pairwise`/`wpa_pairwise`에 `CCMP`, `wpa_key_mgmt`에 `WPA-PSK`, UTF-8 `1..32 B` 제어문자 없는 SSID, `8..63` ASCII 인쇄 가능 PSK 필수 |
| **제어 소켓 (`ctrl_interface`)** | `parseCtrlInterfaceDir()`, `safeSocketOwnership()` | `"/path"` 또는 `"DIR=/path [GROUP=...]"` 양식 지원, 허용 루트 하위·심볼릭 링크 금지·UNIX 소켓(`0140000`)·`uid ∈ {0, 1010}`·`PING → PONG` 응답 필수 (소켓 교환 타임아웃 `350 ms`) |
| **무선 인터페이스·IPv4** | `validWirelessIface()`, `isUsbWirelessSysfs()`, `singleHostIpv4()` | 정규식 **`(?:rtwlan\|wlan\|ap\|uap\|softap\|ra\|ath)[0-9]{1,3}`** (`eth0`/`lo`/`rmnet*`/`wlx*` 차단). `wireless` 또는 `phy80211` + 물리 USB 버스 경로 + `UP` 상태 + 루프백·`169.254/16` 제외 **단일 호스트 IPv4**(`prefix 1..30`, 네트워크/브로드캐스트 주소 거부) |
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

- **클라이언트 측 방어 (`ExistingApClient`)**: 연결 대상 서버의 `SO_PEERCRED` UID가 `0`(root)인지 확인하고, Android 4.4.2 KitKat에서 `connect()` 전 `setSoTimeout()`이 `IOException("socket not created")`를 던지고 `connect(addr, timeout)`이 미지원인 제약을 피하기 위해 **750 ms 워치독 타이머**로 `connect()`를 감싼 뒤 연결 직후 `setSoTimeout(600)`을 설정한다(`0.9.1` 수정). 또한 `ProviderMain.closeAccepted()`와 `ExistingApClient.closeSocket()` 모두 KitKat `LocalSocket` FD 누수 정리 경로를 포함한다. [클라이언트 런타임](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/ExistingApClient.java#L269-L335)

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
| **CarPlay 테마 (`HKMC_DiPO`)** | `4` | `0.9.2`부터 `StartSession.build()`가 리플렉션(`NEMESIS 1.17.2+` `engine=dex` 개명 `<name>$nms<pos>`에 대비한 `renameOk()` 규율 유지)으로 `ExistingApClient.current()`를 우선 조회해 활성 임대의 `ssid`/`psk`/`channel`·`iface` IPv6 링크로컬/IPv4로 `0x4301` 프레임을 생성한다. [테마 세션 빌더](../../src/kr-cptheme/java/kr/danpung/cpc/StartSession.java#L133-L198) | 임대가 없더라도 `DanpungExistingAp.dipoOwn()`이 참(외부 AP 준비 중·취소 상태)이면 순정 `WifiManager.getWifiApConfiguration()` 폴백 대신 `WHY_AP (24)`로 보류해 잘못된 내장 AP 정보 광고를 막는다. |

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
