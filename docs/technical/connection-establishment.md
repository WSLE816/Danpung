# 최초 무선 연결 성립 — `HKMC_GPM` 프로토콜 14/15 역공학, 선택 백포트 및 USB·BT 경계

휴대전화가 헤드유닛 블루투스 목록에 등록되는 시점부터 무선 Android Auto(AA) 또는 CarPlay(CP)의 TCP/AirPlay 세션이 성립하는 시점 사이에는 **블루투스 페어링 → RFCOMM/SPP 제어 링크 개방 → Wi-Fi 버전·채널·자격정보 협상 → 오디오/비디오 싱크 채널 구성 → 물리 장치(USB/핸들 키) 경계 처리**라는 다섯 개의 독립 관문이 존재한다.

이 장은 `0.9.3-r2`의 핵심 공학 성과인 **국내형 V039 `HKMC_GPM` 프로토콜 14 vs 15 역공학 및 3대 영역 선택 백포트(특히 전역 `15` 활성화가 왜 모든 신규 블루투스 페어링을 30초 뒤 파괴하는지에 대한 JNI/ABI 경계 증명)**를 중심으로, USB 복합 장치 클래스 `0xE0` 필터 진리표, `startRfcommNego`의 `status <= 2` 단일화, HFP 정리 대기 SPP 재시도, 그리고 핸들 `CALL` 키 500 ms 쌍 게이트까지 최초 연결 성립의 전체 메커니즘을 기술한다. [기준 프로필](../../profiles/hyundai/neev/kor/260902/profile.json) · [관리 메서드 지문](../../profiles/hyundai/neev/kor/260902/managed-methods.json)

```mermaid
flowchart TD
    P1["1. 신규 BT 페어링: 전역 ro.protocol.version=14 유지 (BluetoothEndpoint 레거시 승인 보호)"] --> P2["2. BTCM SPP 제어 링크: hX.eQ() 보장 + HFP 정리 0xb8a 500ms×8 재시도"]
    P2 --> P3["3. RFCOMM 협상 시작: startRfcommNego status<=2 중복 initSession 생략"]
    P3 --> P4["4. Wi-Fi 버전 요청: 0x0f 선택 백포트 (5 GHz 149ch/36ch) + 외부 AP 시 aaVersion 동적 덮어쓰기"]
    P4 --> P5["5. 버전 응답 및 Wi-Fi 접속: handleVersionResponse status<2 중복 status=4 생략"]
    P5 --> P6["6. GAL 세션 및 미디어 싱크: aa_version 6.1/1.6 + 무선 전용 AAC-LC 7훅 (ch 20/21) + aa_buffer 24/36"]
```

---

## 1. 무선 AA `HKMC_GPM` 프로토콜 14 vs 15 역공학과 선택 백포트 (`0.9.3-r2`)

### 1.1 두 가지 "버전 숫자"의 엄격한 구분

단풍에서 다루는 Android Auto 관련 버전 숫자는 서로 다른 계층에 속하는 두 개의 독립 값이다. 이를 혼동하면 패치 범위를 잘못 설계하게 된다.

| 구분 | 설정/속성 위치 | 값 범위 | 실제 소비자 및 역할 |
|---|---|---|---|
| **휴대전화에 요청하는 AA 버전** (`aa_version`) | [공통 내부 플래그](climate-theme.md)와 `/data/nemesis/danpung-control/aa_version` | 1.0.2-r2는 `6.1` 고정 | `libautoreceiver_infobank.so`의 `danpung_aa_request`가 GAL `VERSION_REQUEST`에 실어 보낸다. `1.6`은 이전 버전의 선택값이자 순정 호환 경로다. 6.1을 요청해도 실제 공조 선언과 채널 13 활성화는 따로 확인한다. |
| **GPM 내부 플랫폼 프로토콜 분기** (`ro.protocol.version`) | 시스템 속성 / `HKMC_GPM` 내부 헬퍼(`d.bF()`) | V039 순정 `14` (`0x0e`) vs 신형 `15` (`0x0f`) | `HKMC_GPM` Java 코드 내부에서 Wi-Fi 버전 요청 포맷, `mAudioSinks_AAC` 활성화, `BluetoothEndpoint` 인증 콜백, `VideoSink` JNI 시그니처, `GalReceiver.doStop` 종료 훅, TLS 시계 보정 등을 일괄 분기하는 **OEM 내부 플랫폼 분기 값**. |

1.0.2-r2의 [AA 연결 어댑터](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java)는 Wi-Fi 주소와 BSSID를 `getWiFiInfo`에서 같은 임대 정보로 읽는다. 주소별 두 읽기 함수에 붙였던 훅은 제거했다. 연결된 스레드를 확인할 때 필드 위치만 재사용하고 현재 표와 소켓 객체를 새로 확인한다.

이전 휴대전화가 선택된 채 남아 있으면 GPM의 연결 모드와 상태를 [Rust](../../src/d-native/crates/d-wireless/src/wireless_ap.rs)에서 사용 중·유휴·미확인으로 나눈다. 음수나 읽기 실패는 미확인이다. 이전 휴대전화의 SPP 연결이 없고 선택이 바뀌지 않았으며 GPM이 유휴이고 DiPO 상태도 정확히 0일 때만 새 요청을 계속한다. 새 기기가 선택되면 과거 작업을 중단한다.

### 1.2 전역 `ro.protocol.version=15` 부작용 감사표 및 3대 영역 결정

순정 `HKMC_GPM`에서 전역 `ro.protocol.version`을 `15`로 올리면 V039 펌웨어의 `libautoreceiver_infobank.so`(`jni/1.4.1`)와 호환되지 않는 여러 하위 경로가 한꺼번에 열리며 치명적 오작동을 일으킨다. 따라서 `0.9.3-r2`는 **전역 `ro.protocol.version=14`를 100% 보존**하고, 바이너리 검증이 끝난 2개 영역만 호출 지점별로 선택 백포트했다.

| `HKMC_GPM` 내부 분기 지점 | `14` 순정 동작 | `>= 15` (`0x0f`) 동작 | V039 `libautoreceiver_infobank.so` 검증 결과 | 단풍(`0.9.5-r5`) 최종 처분 |
|---|---|---|---|---|
| **영역 1: `WirelessExplorer.sendVersionRequestMessage`** | **순정 Infobank 버그**: Major/Minor 상수가 뒤바뀌어 직렬화되고 5 GHz 채널 목록 누락 | 정방향 Major/Minor + `CHANNELS_5GHZ_ONLY` + `5745 MHz (149ch, 0x1671)` / `5180 MHz (36ch, 0x143c)` 명시 | 순수 Java RFCOMM 프로토부프 직렬화로 네이티브 JNI 의존성 없음; 두 5 GHz 상수 순정 존재 | **선택 백포트 적용** (`gpm-wireless-version-req.smali.inc`) |
| **영역 2: 무선 `mAudioSinks_AAC` (7개 게이트)** | 무선에서도 비압축 PCM(`ch=4`, ≈1,536 kbps)만 광고 | 무선 모드(`mode==2`)에서 `MEDIA_CODEC_AUDIO_AAC_LC` `serviceId=20`(미디어, ≈256 kbps = 1/6 에어타임)·`21`(안내) 추가 광고. 유선은 PCM 유지 | `AudioPlayer::onSetup` (`0xb0364`) `codecType==2` → `GalMediaCodec("audio/mp4a-latm")` + `AacPlayThread` (`0xafd71`) 완전 지원 확인 | **선택 백포트 적용** (`gpm-wireless-aac-*.smali.inc` 7개) |
| **영역 3: `BluetoothEndpoint` (`sink/e/d` & `sink/e/b`)** | 페어링 요청 수신 즉시 레거시 `setPairingConfirmation(true)` 승인 | 즉시 승인을 건너뛰고 `onAuthenticationResult` 대기 → 30초 타이머(`:pswitch_29`) 만료 시 `setPairingConfirmation(false)` 강제 취소 | **치명적 ABI 불일치**: `jni/1.4.1`에 `onAuthenticationResult` 전무, `BluetoothEndpoint::routeMessage`(`0xb1524`)가 `0x8004`를 `-253` 거부 | **안전 제외 (`< 15` 고정)** — 신규 페어링 보호 |
| **기타 `>= 15` 경로** (`VideoSink` 9인자 JNI·925 캡, `GalReceiver.doStop:707` `nativeClearShutdown`, TLS 시계 보정, `d.bX()` 더미 시리얼) | V039 네이티브 시그니처와 일치하는 안정 경로 | 신형 네이티브 전용 JNI 인자·종료 훅·더미 시리얼 활성화 | V039 바이너리와 시그니처/동작 불일치 위험 | **전역 `14` 유지로 전부 안전 보존** |

### 1.3 영역 1 상세: `WirelessExplorer.sendVersionRequestMessage`와 외부 AP 동적 덮어쓰기

`WirelessExplorer.sendVersionRequestMessage(String, boolean)`의 버전 분기 지점에 `const/16 v0, 0xf`를 주입하면([버전 요청 훅](../../src/kr-lanes/hooks/gpm-wireless-version-req.smali.inc)), 순정 `14` 경로의 Major/Minor 뒤바뀜 결함을 건너뛰고 `>= 15` 경로가 실행된다.

- **내장 / 순정 통합 Wi-Fi (Class 1 / Class 2)**: 빌더가 정방향 Major/Minor, `CHANNELS_5GHZ_ONLY`, 지원 주파수 `[5745, 5180]`(149ch / 36ch)을 광고한다. 이는 무선 협상 시 전화가 시도할 5 GHz 채널 후보의 광고이며, AP의 실제 송출 채널을 변경하는 명령이 아니다.
- **독립 외부 USB AP (Class 3)**: 동일한 메서드의 후속 지점에 `kr-usbwifi-existing` 훅(`DanpungExistingAp.aaVersion(builder)`)이 유지되어 있다. 유효한 `ApLease`가 있으면 `aaVersion()`이 위 `[5745, 5180]` 후보 목록을 `clearSupportedWifiChannels()`로 지운 뒤, 커널 `nl80211`/제어 소켓에서 실측한 **단일 주파수(`s.frequency`)**와 해당 대역(`CHANNELS_24GHZ_ONLY` 또는 `CHANNELS_5GHZ_ONLY`)으로 교체한다. 또한 실제 송신 직전의 `aaMessageAllowed()`가 준비 당시 임대 세대가 여전히 유효한지 재검사한다. [외부 AP 훅 핀](../../src/kr-usbwifi-existing/hooks.json) · [버전·송신 가드](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java#L377-L398)

### 1.4 영역 2 상세: 무선 전용 `AAC-LC` (`serviceId=20, 21`) 7개 라이프사이클 훅

오디오 싱크는 생성 지점 하나만 열어서는 세션 종료 시 자원 누수나 안내 채널 불일치가 발생한다. 단풍은 `GalReceiver`와 `GalConnectionSession`의 `mAudioSinks_AAC` 배열이 참조되는 **전체 7개 게이트**를 빠짐없이 `0xf` 비교로 일치시켰다. [관리 메서드 목록](../../profiles/hyundai/neev/kor/260902/managed-methods.json#L242-L289)

| # | 훅 ID | 대상 클래스·메서드 | 담당 라이프사이클 단계 | 채널·형식 사양 |
|---:|---|---|---|---|
| 1 | `gpm-wireless-aac-alloc` | `GalReceiver.init(...)` | 무선 모드(`mGpmStartMode == 2`)에서 `mAudioSinks_AAC` 배열 할당 | 크기 2 (`[0]` 미디어, `[1]` 안내) |
| 2 | `gpm-wireless-aac-init` | `GalReceiver.init(...)` | 두 AAC `AudioSink` 인스턴스 생성 및 초기화 | `serviceId=20 (0x14)`, `serviceId=21 (0x15)` |
| 3 | `gpm-wireless-aac-reg` | `GalReceiver.start()` | 프로젝션 시작 시 GAL 리시버에 AAC 싱크 등록 | 무선 세션에서만 서비스 디스크립터 광고 |
| 4 | `gpm-wireless-aac-stop` | `GalReceiver.doStop(boolean)` | 세션 종료 시 두 AAC 싱크 정상 정지 | (`doStop:707` `nativeClearShutdown` `< 15` 유지) |
| 5 | `gpm-wireless-aac-destroy` | `GalReceiver.destroy()` | 서비스 파괴 시 AAC 네이티브 핸들 해제 | 메모리·코덱 스레드 누수 방지 |
| 6 | `gpm-wireless-aac-cfg-media` | `GalConnectionSession.initGalReceiver()` | 미디어 스트림 구성 (`mAudioSinks_AAC[0]`) | `serviceId=20`, `AUDIO_STREAM_MEDIA`, `MEDIA_CODEC_AUDIO_AAC_LC`, 48 kHz · 16-bit · 스테레오 (~256 kbps vs PCM 1,536 kbps) |
| 7 | `gpm-wireless-aac-cfg-guid` | `GalConnectionSession.initGalReceiver()` | 안내 음성 스트림 구성 (`mAudioSinks_AAC[1]`) | `serviceId=21`, `AUDIO_STREAM_GUIDANCE`, `MEDIA_CODEC_AUDIO_AAC_LC`, 16 kHz · 16-bit · 모노 |

- **유선 AA 보존**: 유선 연결(`mGpmStartMode == 1`)은 7개 지점의 무선 모드 선행 조건에 걸리지 않으므로 순정 비압축 PCM 경로가 100% 그대로 유지된다.

### 1.5 영역 3 상세: 왜 `BluetoothEndpoint >= 15`가 신규 페어링을 100% 파괴하는가 (ABI 경계 교훈)

이 사례는 이미 등록된 전화의 재접속 성공만으로 프로토콜 버전 변경을 검증하면 안 된다는 결정적 교훈을 남겼다.

```mermaid
sequenceDiagram
    participant Phone as 신규 Android 전화
    participant BT as Android BT Stack (BluetoothDevice)
    participant Java as HKMC_GPM BluetoothEndpoint / sink.e.d
    participant Native as V039 libautoreceiver_infobank.so (jni/1.4.1)

    Note over Phone,Native: [전역 >= 15 활성화 시 100% 실패 경로 (단풍에서 안전 제외)]
    Phone->>Java: AA 초기 BT 페어링 요청 (0x8001)
    Java->>Native: BluetoothEndpoint_nativeSendAuthData(String) (1인자 JNI만 존재)
    Note over Java: >= 15 분기: 즉시 setPairingConfirmation(true) 생략, 30초 타이머(:pswitch_29) 기동
    Phone->>Native: BluetoothAuthenticationResult (0x8004)
    Native--xJava: routeMessage(0xb1524) -> -253 거부 (_ZTV18BluetoothCallbacks에 onAuthenticationResult 부재)
    Note over Java: 30초 경과 -> :pswitch_29 타임아웃 발동
    Java->>BT: setPairingConfirmation(false) -> 신규 페어링 강제 취소

    Note over Phone,Native: [단풍 0.9.5-r5 실제 동작 (전역 ro.protocol.version=14 유지)]
    Phone->>Java: AA 초기 BT 페어링 요청
    Java->>BT: < 15 레거시 분기 -> 즉시 setPairingConfirmation(true)
    BT-->>Phone: 페어링 정상 완료 -> RFCOMM 제어 링크 수립
```

- V039 순정 `libautoreceiver_infobank.so` 및 단풍 적용 최종본(`aa-receiver`) 모두 `jni/1.4.1` 인터페이스이며, `_ZTV18BluetoothCallbacks`(`0x1b0a58`)에는 `onPairingRequest`만 존재하고 `onAuthenticationResult` 가상 함수나 JNI 콜백이 없다.
- `Java_..._BluetoothEndpoint_nativeSendAuthData`(`0xa9f4c`) 역시 `(Ljava/lang/String;)V` 1인자 시그니처뿐이며, `BluetoothEndpoint::routeMessage`(`0xb1524`)는 `0x8004`(`BluetoothAuthenticationResult`) 메시지를 미지원(`-253`)으로 거부한다.
- 따라서 **기존 페어링이 저장된 전화에서는 재진입이 통과해 문제가 숨겨지지만, 신규 Android 전화를 처음 등록할 때마다 30초 뒤 100% 실패**한다. 단풍은 이 ABI 경계를 코드와 프로필에 고정해 신규 페어링을 영구 보호한다.

### 1.6 외부 AP 준비 중 AA 협상 보류 대기열 (`AA_PENDING`)과 재계산 계약

독립 외부 USB AP가 안정화 중일 때 먼저 도착한 무선 AA 요청은 `DanpungExistingAp.deferAa()`가 최대 8건, 10초까지 보류한다. 준비 상태가 바뀌면 `GpmWake`가 같은 서비스에 대기 중인 요청을 골라낸다. 실행 직전에도 선택 대상과 연결 객체를 다시 확인한다. [AA 지연·재검사 구현](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java)

### 1.7 개발판의 AP 구독과 재개

`0.9.9-r0`에서 [SystemProbe](../../src/dp-usbwifi/kr/danpung/grt/SystemProbe.java)와 [ProviderCore](../../src/dp-usbwifi/kr/danpung/grt/ProviderCore.java)가 AP 경로를 확인한다. 내장 Wi-Fi와 순정 스택이 관리하는 USB `wlan0`는 순정에 맡긴다. 외부 서비스가 관리하는 GRT와 기타 호환 USB SoftAP는 유효한 임대를 받은 뒤 사용한다. 패키지 설치 여부만으로 AP 준비를 판정하지 않는다.

[ExistingApClient](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/ExistingApClient.java)는 공지와 임대를 읽고 [Rust의 AP 정책](../../src/d-native/crates/d-wireless/src/wireless_ap.rs)은 재사용 여부와 대기 작업의 재개 조건을 판정한다. 공급자·세대·만료 시각이 모두 같고 기존 임대도 유효한 동안은 같은 공지를 다시 읽어도 추가 IPC를 생략한다. 만료 시각이 바뀌면 공급자에게 다시 확인한다. 만료 시각과 현재 시각이 같으면 임대를 사용할 수 없다. 뒤늦게 돌아온 이전 조회는 새 표본을 덮어쓸 수 없다.

각 앱은 서비스 인스턴스별로 자신의 재개 작업을 관리한다. 같은 서비스가 재등록해도 예약은 유지한다. 서비스 교체나 해제 뒤의 콜백은 새 요청을 실행할 수 없다.

| 역할 | AP가 준비되거나 순정으로 복귀할 때 확인하는 대상 |
|---|---|
| GPM | 선택한 폰과 RFCOMM 연결 객체, 요청 종류, 취소 여부와 원래 기한 |
| PhoneProjection | 요청한 서비스와 선택 세대, 현재 사용자, 대기 중인 기기 |
| iAP2 | 현재 소유 서비스와 송신 요청, 메시지 12의 대기열 여유 |
| DiPO | 외부 AP가 유효하면 순정 핫스팟 기동을 생략하고, 순정으로 돌아오면 남아 있는 요청만 재검사 |

[AP 경합 시험](../../tests/wifi/android/ExistingApReadyRaceTest.java)은 중복 등록, 서비스 교체, 조회 응답의 순서 역전, 임대 갱신·만료를 합성한다. AP 준비와 휴대전화 세션 성립, 첫 화면과 오디오 출력은 각각 따로 확인한다.

| 보류 진입점 | `kind` | AP 준비 후 재호출되는 `WirelessExplorer` 메서드 | 실행 직전 재검증 조건 |
|---|---:|---|---|
| `aaDeferInfo(explorer, peer)` | `1` | `handleRequestInfo(String)` | `mEnabledWireless == true`, `!mDoCancelProcess`, `peer.equals(getStartRequestDevice())`, `mALConnectedThread.get(peer) == p.connection`, 서비스 `attached` 세대 및 `deadline` 유효 |
| `aaDeferStart(explorer, peer)` | `2` | `sendStartRequestMessage(String)` | 위와 동일 (초기 시작 요청이므로 빈 선택 `""` 허용) |
| `aaDeferVersion(explorer, peer, compat)` | `4` | `sendVersionRequestMessage(String, boolean)` | 위와 동일 (`compatibility` 인자 보존, 최신 `ApLease`로 주파수·대역 재작성) |
| `aaDeferResponse` / `aaDeferRequest` | `5` | `handleStartRequest(String)` | 위와 동일 (미준비 시 계산한 응답 상태 대신 원래 시작 요청에서 재계산) |

---

## 2. USB 복합 장치 클래스 `0xE0` 필터 진리표 (`StartReceiver.leafiaNotPhone`)

USB 포트에 무선 Wi-Fi/블루투스 복합 동글을 꽂았을 때 `HKMC_GPM`의 `StartReceiver`가 이를 유선 Android Auto 전화로 오인식해 유선 세션을 시작하려 하면 무선 연결과 충돌한다. `StartReceiver.leafiaNotPhone(Intent)`는 연결된 `UsbDevice`의 모든 `UsbInterface` 클래스를 순회해 비전화 주변기기를 걸러내는 분류기다. `0.9.3`에서 단풍은 기존 저장장치(`0x08`)·허브(`0x09`) 목록에 **무선 컨트롤러 클래스 `0xE0` (Wireless Controller)**를 추가했다. [USB `0xE0` 훅](../../src/kr-lanes/hooks/gpm-usb-class-e0.smali.inc)

### 최종 GPM DEX 분기 대조 10개 합성 진리표

| # | USB 장치가 노출하는 인터페이스 클래스 목록 | `leafiaNotPhone()` 판정 | 유선 AA 전화 후보 처리 결과 | 설계 근거 |
|---:|---|---|---|---|
| 1 | `[0x08]` (Mass Storage) | `true` (비전화) | **제외** | USB 메모리 스틱 |
| 2 | `[0x09]` (Hub) | `true` (비전화) | **제외** | USB 허브 |
| 3 | `[0xE0]` (Wireless Controller) | `true` (비전화) | **제외** | 단독 USB 무선/BT 동글 |
| 4 | `[0xE0, 0xE0, 0x08]` (무선 + 내장 드라이버 저장소) | `true` (비전화) | **제외** | 가상 CD/저장소를 함께 노출하는 복합 USB Wi-Fi 동글 |
| 5 | `[0xFF]` (Vendor Specific) | `false` | **후보 유지** | AOA/ADB/벤더 전용 유선 전화 |
| 6 | `[0x00]` (Per-Interface) | `false` | **후보 유지** | 장치 수준 분류 유선 전화 |
| 7 | `[0x08, 0xFF]` (저장소 + 벤더 전용) | `false` | **후보 유지** | MTP/저장소와 AOA/ADB를 함께 여는 복합 스마트폰 |
| 8 | `[0x06]` (Still Imaging / PTP·MTP) | `false` | **후보 유지** | MTP/PTP 모드의 스마트폰 |
| 9 | `[0xE0, 0xFF]` (무선 + 벤더 전용) | `false` | **후보 유지** | 벤더 인터페이스를 포함한 복합 단말을 일괄 차단하지 않음 |
| 10 | `[]` (인터페이스 0개) | `false` (제외 미단정) | **후보 유지** | 빈 목록에서 섣불리 전화를 배제하지 않음 |

> **경계 구분**: 이 분류기는 오직 "USB에 새로 꽂힌 장치가 유선 AA 전화 후보인가"만 가른다. 이미 활성화된 무선 CarPlay 세션 종료 도중 `DipoService.resetUSB()`가 USB VBUS 전원을 내려 같은 버스의 Wi-Fi 동글을 끊어 버리는 문제는 별도 경로(`skipWirelessUsbReset()`)에서 처리한다. [무선 USB 리셋 보호](connection-handover.md#4-끊김을-막는-보호-동작-usb-전원-리셋-차단--bt-유지--테마-건강-가드)

---

## 3. RFCOMM 협상 단일화 (`status <= 2` vs 버전 응답)와 BTCM SPP 재시도

### 3.1 `startRfcommNego`와 `handleVersionResponse`의 상태별 비대칭 분기 (`0.9.3` · `0.9.3-r1`)

`0.9.2` 실차 로그에서 무선 AA가 처음 붙을 때 연결 → 끊김 → 재연결처럼 두 번 사이클이 도는 현상과, `0.9.3` 실차 로그에서 `CONNECTING (status == 2)` 도중 `initSession(2)`가 중복 호출되는 부수 경합이 확인되었다. 단풍은 두 메서드의 역할을 엄격히 구분해 분기한다. [협상 시작 훅](../../src/kr-lanes/hooks/gpm-wireless-single-nego.smali.inc) · [버전 응답 훅](../../src/kr-lanes/hooks/gpm-wireless-single-ver.smali.inc)

| `getGpmStatus(false)` 값 | 의미 | `startRfcommNego()` (`0.9.3-r1` `status <= 2`) | `handleVersionResponse()` (`0.9.3` `status >= 2`) |
|---:|---|---|---|
| `0` / `1` | 미연결 / 종료 | 선행 `initSession(2)` **생략** (단일 패스 진입) | 중복 `requestDeviceConnectStatusUpdate(info, 4)` **생략**, 준비 통지만 유지 |
| `2` | **연결 진행 중 (`CONNECTING`)** | 선행 중복 `initSession(2)` **생략** (`0.9.3-r1` 수정: 이미 연결 중인 세션을 덮어쓰지 않음) | 기존 종료 요청 후 준비 통지 순서 **유지** (유효 세션 복구 경계 보존) |
| `3` / `6` | 협상 후반 / 프로젝션 활성 | `> 2` 조건에 따라 기존 세션 정리·초기화 경로 실행 | 기존 종료 요청 후 준비 통지 순서 **유지** |

<a id="100-r4-개발판의-휴대전화-발신-재연결"></a>

#### 1.0.0-r4의 휴대전화 발신 재연결

휴대전화 알림에서 AA를 끊었다가 다시 연결할 때, 순정 서비스는 무선 세션 객체가 없으면 시작 응답 전송에 성공하고도 화면 연결을 시작하지 못합니다. [기존 송신 완료 처리](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java)는 휴대전화의 시작 요청 안에서 실제 SPP 성공이 확인된 응답에 한해 순정 서비스 시작 직전의 준비 여부를 확인합니다.

- 서비스 생성 스레드와 서비스·탐색기 쌍, 전원 세대, 취소 순번, 대상 전화와 SPP 객체가 같아야 합니다. 상대가 아직 선택되지 않았다면 SPP가 하나여야 합니다.
- 차량과 휴대전화 연결이 유휴 상태이고 CarPlay, 기존 전송 객체, 시작 대기, 재설정, 무선 세션이 없을 때만 순정 `isEnableWirelessConnect`에 준비를 맡깁니다. 이 메서드의 반환값으로 연결 성공을 판단하지 않습니다.
- 기존 순정 시작 검사, 차량에서 시작하는 경로와 RFCOMM 선행 중복 방지를 유지합니다. 별도 재시도나 상태 강제 변경을 하지 않습니다. [무선 회귀 시험](../../tests/wifi/android/WirelessSwitchRegressionTest.java)은 취소와 단말 교체, 경합, 중복 응답을 포함합니다.

### 3.2 `Bluetooth.apk` HFP 정리 대기와 PhoneProjection의 SPP 재시도

안드로이드 전화가 이미 일반 통화 프로필(HFP)로 헤드유닛에 연결되어 있거나, 직전 iPhone의 HFP 정리가 큐(`HfDeviceBTCMService.iS`)에 걸려 있는 동안에는 순정 `btcmSppConnect`가 Android RFCOMM SPP 링크를 즉시 열지 못하고 조용히 실패할 수 있다. [Android SPP 준비 훅](../../src/kr-bluetooth/hooks/bt-android-spp-prepare.smali.inc) · [HFP 큐 크기 측정](../../src/kr-bluetooth/hooks/bt-android-af-before.smali.inc) · [0xb8a 재예약 훅](../../src/kr-bluetooth/hooks/bt-spp-open-retry.smali.inc)

1. **선행 준비 (`bt-android-af-before` + `bt-android-spp-prepare`)**:
   - 대상 기기가 Apple(`vendor == 0x4c`)이 아닌 Android 전화일 때, 먼저 `hX.eQ()`로 AA RFCOMM 리스너 소켓 생존을 보장한다.
   - 순정 `af(device)` 호출 전후의 `iS.size()`를 비교해 실제 HFP 연결 해제 작업이 큐에 추가되었다면 `0xb8a` 지연 메시지 경로를 무장한다.
   - 대상 Android 전화 자체가 이미 HFP에 연결되어 있고 통화 중이 아니며(`!dQ()`), SPP가 아직 열리지 않았다면(`!btcmIsSppConnectedDevice(addr)`), `btcmOnlyHfpDisconnect(addr)`로 HFP를 한 차례 순환시키고 `500 ms (0x1f4)` 뒤 재개 메시지(`o(device, 500)`)를 예약한다.
2. **유한 HFP 드레인 재시도 (`bt-spp-open-retry`, 메시지 `0xb8a`)**:
   - `0xb8a` 핸들러 실행 시 `arg1 < 8`인 동안 ① `btcmGetCurrentState() ∈ {1(연결 중), 3(HFP/연결 해제 중, DISCONNECTING), 4(해제 중)}`, ② `btcmIsBusy() == true`, ③ `!iS.isEmpty()`, ④ `btcmGetHfpConnectedDevice() != null` 중 하나라도 참이면 **`500 ms` 뒤로 `arg1 + 1` 재예약(최대 8회 = 4초)**한다. 재시도 상한(`arg1 >= 8`)에 도달했을 때 여전히 `state == 3 (DISCONNECTING)`이면 순정 `arg1=0` 재시도 루프로 흘리지 않고 `"stop 0xb8a retry cap while btcm disconnecting"`을 남긴 뒤 `:goto_9`로 종료하며, 그 외 상태(`state != 3`)에서만 순정 경로로 진행한다.
3. **PhoneProjection의 SPP 요청**은 [단풍의 요청 훅](../../src/kr-usbwifi-existing/hooks/pp-spp-request.smali.inc)에서 받는다. 무선 AA의 재시도 간격은 3.5초이고 12초 이내 최대 두 번이다. 사용자가 기기를 바꾸거나 대상이 연결되면 해당 재시도를 정리한다. [전환 정책](../../src/d-native/crates/d-wireless/src/switch.rs)이 판정하는 이 예산과 위 BTCM의 `0xb8a` 재예약 예산은 별개다.

개발판은 `IbtcmSppConnect` 호출 전후의 관측 전용 훅 두 개와 `SppPreconditionModel` 예측기를 제거했다. 이전 로그의 `sppin`, `sppstate`, `sppcheck`가 새 로그에 없어도 SPP 호출 실패로 해석하지 않는다. [전환 상태](connection-handover.md)의 `ppstate` 이벤트 7은 SPP 요청 지점을 나타낸다. 실제 연결은 대상 기기의 상태 통지와 대조한다.

### 3.3 Bluetooth 리스너 정리와 은퇴한 관측 훅

현재 `Bluetooth.apk` 인라인 훅 10개 중 `bt-relisten-ended-listener`는 `J.eQ()`에서 종료된 `J.lc` 참조를 비운다. `bt-android-spp-prepare`에서 리스너를 준비할 때 이전 스레드를 재사용하지 않도록 한다. `bt_relisten`은 은퇴 설정이며 리스너 정리는 이 속성에 의존하지 않는다.

`0.9.4-r1`에서는 `u`가 다른 클래스의 비공개 필드에 접근하던 `bt-relisten-publish-guard`와 `bt-relisten-run-cleanup`을 제거했다. `0.9.7-r2`에서는 `bt-relisten-spp-connect`와 `bt-relisten-spp-disconnect`도 은퇴했다. 개발판에서 제거한 SPP 관측 두 건은 PhoneProjection 소속이다. [리스너 정리 훅](../../src/kr-bluetooth/hooks/bt-relisten-ended-listener.smali.inc) · [현재 훅 명세](../../src/kr-bluetooth/hooks.json) · [정적 Dalvik 검사](../../toolchain/chain/dalvik_verify.py)

---

## 4. 스티어링 휠 `CALL` 키 500 ms 쌍 게이트와 단독 Bluetooth 음악 경계

### 4.1 AA 핸들 통화 키 소유권 (`DanpungPhoneKey`, 14건 검증 경계)

AA 세션 중 헤드유닛 핸들의 물리 `CALL` 키는 누름(`action=0`)과 놓음(`action=1`)이 별도 이벤트로 `GalReceiverService$6.onKeyForService`에 전달된다. 순정 경로에서는 통화 상태를 읽을 HFP 프록시가 없어도 유휴(`idle`)로 오판하거나, 길게 누름·취소·중복 해제 시 전화 화면 단축키(`0x10004`)가 의도치 않게 두 번 발사되는 문제가 있었다. [핸들 키 상태기계](../../src/kr-lanes/DanpungPhoneKey.java) · [GPM 키 훅](../../src/kr-lanes/hooks/gpm-physical-phone.smali.inc)

| 입력 시나리오 (`HostPhoneKeyTest` 14건) | `hasCallMonitor` / `idle` / `flags` / 경과 시간 | 단축키(`0x10004`) 송신 |
|---|---|---:|
| **정상 짧은 탭 (`150 ms`, `499 ms`)** | `mBluetoothExplorer.gy != null`, `idle == true`, `flags == 0`, 동일 리스너 `DOWN → UP`, `0 <= elapsed < 500 ms` | **1회** |
| **정확한 상한 경계 (`500 ms`) 또는 초과** | `elapsed >= 500,000,000 ns` | **0회** (무효화) |
| **단독 `UP` / 중복 `UP` / 서로 다른 리스너** | `pressedBy == null` 또는 `previous != listener` | **0회** |
| **취소·길게 누름 (`flags != 0`)** | `flags != 0` (`DOWN`/`UP` 모두 상태 초기화 후 순정 경로 반환) | **0회** |
| **통화 중(`!idle`) 또는 HFP 프록시 부재(`gy == null`)** | 통화 상태를 안전하게 확인할 수 없거나 통화 진행 중 | **0회** |
| **도중 세션 종료 (`GalConnectionManager.disconnectSession`)** | `DanpungPhoneKey.clear()`로 대기 중인 `pressedBy` 즉시 폐기 | **0회** |

(CarPlay 측의 물리 `CALL` 키 역시 `DanpungProjectionOwner.openIdlePhone()`에서 동일하게 `500 ms` 미만 쌍 게이트와 `DiPOMode` 통화·음성·TMU 통화·후방 카메라·BT 통화 비활성 조건을 대조한다.) [CarPlay 유휴 통화 키](../../src/kr-projection-owner/DanpungProjectionOwner.java#L1920-L1951)

### 4.2 단독 Bluetooth 음악(A2DP) 증상과의 경계

프로젝션이 꺼진 상태에서도 순정 Bluetooth 음악(A2DP)이 멎거나 끊기는 현상은 무선 AA 버전 요청·`AAC-LC`·ACK 버퍼(`aa_buffer`)나 CarPlay 자동재생과 **완전히 별개인 오디오 스택 영역**이다. 정차 상태에서 동일 전화·동일 음원으로 ① 순정 Bluetooth 음악 단독, ② 무선 프로젝션 음악, ③ 프로젝션 정상 종료 후 순정 Bluetooth 복귀의 세 조건을 분리 관찰해야 하며, 현재 검증 범위에는 단독 A2DP 스트림 정지의 직접 재현·수정이 포함되지 않는다.

---

## 5. 최초 연결 장애 단계별 분리 진단표와 검증 범위

실차에서 "무선 Android Auto가 처음 연결되지 않는다"는 현상이 보고될 때, 아래 6단계의 마지막 통과 지점을 확인하면 페어링·BTCM·RFCOMM·AP·GAL 중 정확한 실패 계층을 즉시 좁힐 수 있다.

| 확인 단계 | 관찰 대상 (로그·속성) | 실패 시 대표 원인 |
|---|---|---|
| **1. 신규 BT 페어링 완료** | Android 설정 페어링 완료 여부 (`BOND_BONDED`) | 전역 `ro.protocol.version >= 15` 오적용 시 30초 뒤 `setPairingConfirmation(false)` 취소 (단풍은 `14` 고정으로 방지) |
| **2. USB 주변기기 오분류 배제** | `StartReceiver.leafiaNotPhone` (`08`/`09`/`E0`) | USB Wi-Fi 동글 장착 시 유선 AA로 오인식되는 경합 |
| **3. BTCM SPP/RFCOMM 링크 수립** | `DanpungBt` 로그 (`0xb8a`, `hX.eQ()`, `0x834`) | 기연결 HFP 점유, BTCM Busy 상태, 2차 기기 자동 연결 충돌 |
| **4. Wi-Fi 버전·채널·AP 자격정보** | `sys.danpung.grt.ap`, `wifi.eth_clash`, `aaVersion`/`aaMessageAllowed` | 외부 AP `transition`/`invalid-source`, `eth0` `/24` 서브넷 충돌, 임대 세대 만료 |
| **5. RFCOMM 단일 패스 완료** | `startRfcommNego` (`status <= 2`), `handleVersionResponse` (`status >= 2`) | 연결 진행 중 중복 `initSession(2)` 또는 유휴 상태 중복 `status=4` 발행 |
| **6. GAL 세션 및 무선 오디오 싱크** | `aaversion v=1`, `aaaudio v=1` (`ch=20/21`, `aac=1`, `frames=24/36`) | `aa_version` 파일 권한/값 오류, 무선 `AAC-LC` 7개 게이트 불일치 |

### 5.1 근거 및 검증 범위 요약

| 검증 계층 | 확인된 근거 (PC 호스트 · 정적 바이너리 대조) | 실차에서 추가로 확인할 항목 |
|---|---|---|
| **네이티브 ABI / DEX 대조** | V039 `libautoreceiver_infobank.so` (`jni/1.4.1`)에서 `AudioPlayer::onSetup` `AAC-LC` 지원(`0xb0364`)과 `BluetoothEndpoint` `onAuthenticationResult` 부재(`0xb1524`/`0x1b0a58`)를 바이너리 대조 완료. `HKMC_GPM` 7개 AAC 훅 + 1개 버전 훅 + 3개 외부 AP 훅 핀 일치. | 신규 Android 전화 최초 페어링 완료율, `AAC-LC`(ch 20/21) 실제 협상 및 음질·안정성 |
| **USB 클래스 `0xE0` 분기** | 최종 GPM DEX의 실제 명령어에서 합성 인터페이스 목록 **10개** 전수 일치 확인. | 특정 USB Wi-Fi 동글의 실제 USB 디스크립터 구성 및 유선 스마트폰 연결 완료 |
| **RFCOMM·BTCM·키 정책** | `python -B tools/check.py --android-jar <android.jar>`로 공급자·전환·핸들 키 시험을 실행한다. Bluetooth 인라인 훅 10건은 [훅 명세](../../src/kr-bluetooth/hooks.json)와 대조한다. 설치본은 7개 DEX와 JNI 결속을 별도 검증한다. | 페어링, AP 준비, RFCOMM 협상, 세션 성립, 화면과 미디어의 단계별 소요 시간 및 반복 성공률 |

### 5.2 핵심 `HKMC_GPM` 무선 연결 훅 대조표 (`managed-methods.json`)

| 훅 ID | 대상 메서드 | 핵심 변경 요약 |
|---|---|---|
| `lanes.gpm-wireless-version-req` | `WirelessExplorer.sendVersionRequestMessage(String, boolean)` | 버전 비교 `0x0f` 선택 백포트 (5 GHz 149ch/36ch) + 외부 AP `aaVersion` 3개 앵커 보존 |
| `lanes.gpm-wireless-aac-*` (7건) | `GalReceiver.{init,start,doStop,destroy}` · `GalConnectionSession.initGalReceiver` | 무선 모드(`mode==2`) 한정 `mAudioSinks_AAC` (`ch=20`/`21`) 7개 라이프사이클 정합 |
| `lanes.gpm-wireless-single-nego` | `WirelessExplorer.startRfcommNego(BluetoothDevice)` | `getGpmStatus(false) <= 2`에서 중복 `initSession(2)` 생략 (`0.9.3-r1`) |
| `lanes.gpm-wireless-single-ver` | `WirelessExplorer.handleVersionResponse(BluetoothDevice, ByteBuffer)` | `status < 2` 또는 서비스 부재 시 중복 `status=4` 생략, `>= 2` 유지 |
| `lanes.gpm-usb-class-e0` | `StartReceiver.leafiaNotPhone(Intent)` | USB 무선 컨트롤러 클래스 `0xE0` 비전화 제외 목록 추가 |
| `lanes.gpm-aa-audio-buffer` | `AudioSink.init(int, long)` | `DanpungAutoProjection.aaAudioFrames()`로 무선 미디어 `24 ↔ 36` 프레임 선택 |
| `gpm.physical-phone` / `-end` | `GalReceiverService$6.onKeyForService` / `GalConnectionManager.disconnectSession` | `DanpungPhoneKey` 500 ms 쌍 게이트 + HFP 프록시 확인 + 종료 시 상태 초기화 |

[시험 진입점](../../tools/check.py) · [14개 키 시험](../../tests/lanes/HostPhoneKeyTest.java) · [검증 증거 수준](verification.md)
