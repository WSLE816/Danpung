# 무선 연결 장애 종합 포렌식 색인과 핵심 수정 분석

휴대전화가 헤드유닛 블루투스 목록에 나타나는 순간부터 무선 프로젝션 화면이 열리고 음악·공조가 장시간 유지되기까지 `Bluetooth`(BTCM/SPP), `PhoneProjection`(기기 슬롯·전환), `HKMC_GPM`(Android Auto), `HKMC_DiPO`와 `Iap2ServerApp`(CarPlay/iAP2), 그리고 `dp-usbwifi`(외부 USB AP 제공자) 등 다섯 개 이상의 프로세스가 비동기적으로 맞물린다. 사용자 눈에는 모두 동일한 **"연결 안 됨"** 또는 **"쓰다가 멈춤"**으로 보이지만, 국내형 아이오닉 5(`NEEV.KOR V039.001.260902`) 실차 로그 포렌식에서 확인된 실패 지점들은 완전히 서로 다른 계층에 존재했다.

이 문서는 기준 차량에서 실제로 포착·규명된 **8대 무선 연결 및 장시간 주행 장애 모드**의 마스터 색인을 제시하고, 그중 가장 치명적이었던 두 실차 포렌식 사례 — **사례 A: `0.9.1 → 0.9.2` 무선 CarPlay `WaitDetectTimeout` (`Bridge.sSession` `re-attach` 경합)**과 **사례 B: `0.9.0 → 0.9.1` 15.6분 연속 AA 주행 후 DiPO `EMFILE` 프로세스 마비(KitKat 4.4.2 `LocalSocketImpl.accept()` FD 누수)** — 를 타임라인·Mermaid 시퀀스·코드·로그 판독 기준으로 해부한다. 표에 인용된 실패·성공 횟수는 수정 계기가 된 기준 차량의 실차 관찰 표본이며, 동일 조건의 수정 후 반복 실차 통계로 환산하지 않는다. [최초 연결·프로토콜 14/15](connection-establishment.md) · [양방향 전환·0x11 수정](connection-handover.md) · [화면·오디오·네이티브 복구](connection-audio-recovery.md)

`0.9.7-r3`에서 `libDCarPlay.so`는 무선 화면 읽기를 기본 최대 `1,500 ms` 유예하고 `SETUP(offer) → /info` 및 `/info → SETUP` 양방향 승인을 모두 지원한다. ARM의 `cp.link v2`는 짧은 임계 구역에서 사건을 반영하고 별도 pthread가 100 ms 주기로 28필드 기록을 저장한다. 호스트 시험에서는 비차단 SPSC 큐 모델을 사용한다. 출고 검사는 `cp_history_binding.tsv`로 각 변형을 후보 ZIP의 실행 파일·DSO 또는 복원 코드에 연결하고 필수 회귀 전수를 대조한다. [화면 유예](../../src/d-native/crates/d-carplay/src/grace.rs) · [회귀 결속표](../../tests/core/cp_history_binding.tsv)
---

## 1. 8대 실차 무선·장시간 장애 모드 마스터 색인

| # | 사용자 관찰 증상 | 선행 실차 근거 및 실패 계층 | 근본 원인 | 단풍의 수정 및 적용 버전 | 상세 문서·코드 |
|---|---|---|---|---|---|
| **1** | **신규 Android 전화 페어링 실패 또는 등록 전화의 Wi-Fi 협상 정지** | `HKMC_GPM` `ro.protocol.version=14` 역공학 및 `libautoreceiver_infobank.so` (`jni/1.4.1`) ABI 분석 | 전역 `ro.protocol.version=15`를 켜면 V039 네이티브에 `onAuthenticationResult`가 없어 신규 BT 페어링이 30초 뒤 100% 취소됨. 반면 `14` 그대로는 `WirelessExplorer` Major/Minor 반전 및 5 GHz 채널 누락·비압축 PCM 강제 | 전역 `14` 유지(BT 인증 보호) + `WirelessExplorer` 버전 요청과 무선 `AAC-LC`(채널 `20`/`21`) 7개 지점만 선택 백포트(`0.9.3-r2`), `status <= 2` 중복 `initSession(2)` 제거(`0.9.3-r1`) | [최초 연결과 프로토콜 14/15](connection-establishment.md) |
| **2** | **USB Wi-Fi 동글 장착 시 유선 AA 오인식 또는 핫스팟 경로 충돌** | `HKMC_GPM` `StartReceiver`, `DipoService.resetUSB()`, `netcfg` `eth0` `192.168.0.123` | USB 무선 동글 클래스 `0xE0`를 유선 전화 후보로 오인식; 무선 CP 중 `resetUSB()` VBUS 차단; `persist.service.adb.tcp.enable=1`이 `eth0`에 핫스팟과 같은 `/24` 할당 | 3계층 범용 Wi-Fi 분류(`0.9.2`), USB `0xE0` 제외 필터(`0.9.3`), 무선 `skipWirelessUsbReset()`(`0.9.3`), 설치 후처리 ADB `eth0` 완화 및 `wifi.eth_clash` 진단 | [3계층 AP 선정](wireless-provider.md) · [USB/무선 경계](connection-establishment.md) |
| **3** | **등록된 iPhone이 BT SPP 연결 후 `WaitDetectTimeout`으로 3/3 실패** | `0.9.1` 실차 `detail.txt`: 핫스팟·SPP 3/3 정상 연결 후 매번 iAP2 Detect 타임아웃 | 이전 세션의 늦은 `comp=4` `disconnected(4)` 콜백이 새 SPP 부착 직후 도착해 `Bridge.sSession = false`로 덮어쓰며 영구 송신 차단 | `onSppDownDetach()` 선제 정리 + `onSppUpAttached()` **5초 보호 창** + `onIap2Connected(4)` BTCM 검증 `sSession` 자가 복구(`0.9.2`) + `comp=5` RG 재구독(`0.9.3` 도입 → `0.9.5-r5` `routeRequest`/`routeReply` 교체) | **아래 사례 A** · [DiPO 소유자](../../src/kr-projection-owner/DanpungProjectionOwner.java) |
| **4** | **`CP → AA` 첫 탭 전환 8/8 실패 또는 2회 연결(더블 사이클) 및 지연** | `0.8.1-r5`(`S1..S5`), `0.9.2` 2-패스 로그, `0.9.3` 실차 `AA→CP 2/2` vs `CP→AA 8/8` `0x11` 실패 | ① 5중 병목(`S1..S5`), ② `WirelessExplorer` 조기 `initSession`/중복 `status=4`, ③ AirPlay `:7000` 선행 연결로 컨트롤러 미등록 상태에서 `disconnectCarPlay()`가 `0x11 (NOT_INITIALIZED)` 반환 | `S1..S5`(`0.8.1-r5`), 단일 패스 연결 + `sys.danpung.cp.stopping` `250ms×3` 장벽(`0.9.3`), `0x11` 전용 `stopDipoFallback()`(`STOP_DIPO` `0x1c`, 가짜 `status=4` 미발행)(`0.9.3-r1`) | [양방향 전환 상태기계](connection-handover.md) |
| **5** | **활성 AA 중 근처 iPhone 자동 탈취 또는 `A→B→C` 재선택 경합** | `Bluetooth.apk` 자동 연결·ACL SPP·`BTCM` `0x834` 타이머 및 `PhoneProjection` 단일 슬롯 구조 | AA 활성 중 2차 기기 자동 HFP/A2DP·CP SPP 기동, `BTCM` `0x834`의 Android HFP 강제 취소, 이전 선택 세대의 지연 메시지 실행 | 대칭 BT 자동 연결·ACL SPP 억제, `0x834` 가드, `HolderTable`+`SwitchCore` 세대 검증, `DanpungProjectionOwner` 비요청 CP 자동 차단(`allowAuto`/`allowQueued`/`details`/`started`) | [양방향 전환](connection-handover.md) · [BT 훅](../../src/kr-bluetooth/hooks.json) |
| **6** | **AA 내비 경로 시작 직후 프로젝션 화면이 닫히고 홈으로 복귀** | `r8.1` 실차 2회 연속 크래시(`libautoreceiver_infobank.so` 주소 `0xa6c38` null 쓰기) | `danpung_emit`가 순정 STLport 문자열 생성자를 호출하지 않고 0으로만 채워 내부 short-string 버퍼 포인터가 `NULL`인 채로 범위 함수에 전달 | `danpung_init_string`으로 순정 생성자·소멸자 쌍 호출(`r8.2`), 별도 유선 계기판 96B UTF-8 경계(`danpung_utf8_prefix`), 무조건 `SOUND_ON` 기각(음성 소유권 보존) | [화면·오디오·네이티브 복구](connection-audio-recovery.md) |
| **7** | **전환 후 화면은 열렸으나 무음, 또는 무선 AA 음악 간헐적 끊김** | `0.9.3` 실차 CP `MainAudio=2(Accessory)` 잔류 무음; 무선 AA 전파 간섭 시 ACK 창 고갈 | CP에서 차량 `MainAudio=2`를 풀지 않은 채 HID Play 전송 시 iPhone이 무시; 무선 AA 미디어 `MAX_UNACKED_FRAMES=24` 고정; A2DP 단독 끊김과 혼동 | 비토글 `AutoCarPlay` `unborrowMainAudioAll`+`changeModeUntakeMainAudio` 선점(`0.9.3-r1`), AA 무선 미디어 `aa_buffer` `24↔36` 선택(`0.9.3-r2`), 안전 가드·기재생 NO-OP | [화면·오디오 복구](connection-audio-recovery.md) · [런타임 설정](projection-runtime.md) |
| **8** | **약 15.6분 연속 AA 주행 후 공조 `UNAVAILABLE` 및 DiPO 전반 마비** | `0.9.0` 실차 `DANPUNG-LOG-2`: ~936회 1Hz 공조 폴링 뒤 `EMFILE (Too many open files)` 발생 | Android 4.4.2 KitKat `LocalSocketImpl.accept()`가 `mFdCreatedInternally=true`를 누락해 `LocalSocket.close()`가 커널 FD를 닫지 않고 프로세스 한도 `1,024` 고갈 | `LocalClimate`, `DanpungAaClimateClient`, `ProviderMain`, `ExistingApClient`에서 `close()` 전 `getFileDescriptor()` 확보 + 잔여 유효 FD에 `IoUtils.closeQuietly(fd)` 강제 정리(`0.9.1`), `0.9.2` 15분 연속 주행 `EMFILE 0건` 확인 | **아래 사례 B** · [FD 재현 예제](examples/connection_fd_check.py) |

> **`0.9.5-r5` 무선 CarPlay 화면 이어읽기 유예 및 무로그 연결 진단 보강 (`[patch.3]` `libCarPlayCore.so`):** `0.9.5-r5`의 `libCarPlayCore.so`(`out_md5=c5872401`, `danpung.cp_screen_link_095r5`)는 무선 CarPlay 화면 프레임 수신 중 순간 멈춤이 생기면 헤더(`128 B`)와 본문을 합쳐 **최대 `0.6초` 1회 유예**로 이미 받은 부분에 이어 읽으며(사용자 종료·전환 요청이 항상 우선하며 공조 설정과 독립 동작; [현행 프레임 판정](../../src/d-native/crates/d-carplay/src/grace.rs) · [현행 수신 처리](../../src/d-native/crates/d-carplay/src/arm/screen.rs)), 일반 로그가 꺼진 상태에서도 최근 2세션의 화면 오류와 세션 종료를 구분하는 **`cp.link.*` / `cp.link.prev.*`**(`danpung-cpc.link{,.prev}`, `cplink.*`) 요약을 당시 `[진단] → [연결]`/`[상태]` 및 USB `sysinfo.txt`에 보관한다.

### 1.1 실차 로그에서 8대 장애를 즉시 구분하는 진단 줄 지문표

단풍의 기본 로그는 MAC 주소·전화 이름·목적지 등 개인 식별자를 배제하고 숫자 기반 진단 줄만 남긴다. 아래 지문으로 어느 계층에서 막혔는지 1분 안에 분리할 수 있다.

| 진단 태그 / 속성 | 정상 동작 시 관찰되는 지문 | 장애 시 포착되는 핵심 지문 |
|---|---|---|
| `sys.danpung.grt.ap` / `wifi.eth_clash` | `1;1;...` (내장/순정 USB) 또는 `1;0;...` (외부 AP 준비) 및 `clash=0` | `1;6;...`/`1;7;...` (외부 AP 미준비/모순) 또는 `clash=1` (`eth0` `/24` 충돌) |
| `DanpungPPOwner` (`comp=4` 부착) | `cp ignored stale comp4 disconnect...` 또는 `cp restored sSession...` 후 세션 성립 | `WaitDetectTimeout` 반복, `sSession` false 고착 |
| `DanpungPPOwner` (`cpstop v=1`) | `op=1 ret=0` → `op=5` (정상 종료), 또는 `op=1 ret=17` → `op=4 ret=0` → `op=5` (`0x11` 복구) | `op=1 ret=17` 후 `op=4` 부재(구버전), 또는 `op=6` (3초 시한 만료, 네이티브 종료 미도착) |
| `DanpungPPSwitch` (`switchdiag` / `connattach`) | `event=2 status=4` → `connattach op=1 (GO)` → `op=2 result=1 (ATTACHED)` | `result=4 (CP_BACK)`, `result=5 (NO_DISPATCH)`, `result=7 (OLD)` |
| `DanpungBt` | `skip 2nd bt auto-connect during aa`, `skip cp 0x834 during wpp/android connect` | `CANCELED_DEVICE_BY_CARPLAY` 발생 또는 2차 기기 자동 탈취 |
| `DanpungLane` (`aaaudio v=1`) | `ch=20 mode=2 frames=24/36 aac=1 buf=0/1` | `ch=4`만 등장(AAC 미협상) 또는 `mode=1` 오인식 |
| `DanpungClimate` (`aaclim` / `sys.danpung.aaclimate`) | `code=0`, 6개 핵심 프로세스 PID 변동 0 | `kind=1 code=5 a=3 (END_ACCEPT)` + `dipo=11 (FAIL_CONNECT)` + `EMFILE` |
| `cp.link.*` / `cp.link.prev.*` · `cplink.*` | 일반 로그 OFF 상태에서도 최근 2세션 화면 오류 0·정상 종료 구분 기록 (`[진단] → [연결]`/`[상태]`) | 화면 프레임 타임아웃·소켓 오류(`danpung-cpc.link{,.prev}`)와 세션 종료 원인 분리 포착 |
| `navaudio=...` (`diag health` / `sysinfo.txt`) | `navaudio=gen=...`로 `0.9.5-r5` CarPlay 안내음 자동 보정(`101` 스트림·Opus 1회 유예) 관측 | `navaudio=unobserved`(세션 미관측) 또는 안내음 버퍼 재충전 반복 |

---

## 2. 사례 연구 A: 무선 CarPlay `WaitDetectTimeout` (`0.9.1 → 0.9.2`)

### 2.1 실차 로그 증상과 오진 함정

`0.9.1` 실차 시험에서 LivePatch `16/16` 무결성(당시 `0.9.1` 기준이며 후속 `0.9.5-r5` 당시에는 `13/13` 패치 + `4/4` 권한)과 KitKat FD 누수 해소(`EMFILE 0건`), 핫스팟 송출은 모두 정상이었다. 그러나 이미 등록된 iPhone의 무선 CarPlay 연결 시도 **3회 중 3회 모두** 블루투스 SPP(직렬 포트 프로파일)가 정상 연결된 직후 iAP2 Detect 단계에서 응답 없이 **`WaitDetectTimeout`**으로 실패했다.

겉으로 보면 Wi-Fi AP나 iPhone 측 응답 문제처럼 보이지만, AP를 재기동하거나 재부팅 전까지 재시도해도 같은 타임아웃이 반복되었다. 핵심 단서는 `Iap2ServerApp`과 `HKMC_DiPO` 사이의 컴포넌트 상태 비트(`comp=4` Bluetooth iAP2, `comp=5` Wi-Fi iAP2)와 DiPO 내부 브리지 플래그 **`Bridge.sSession`**이었다.

### 2.2 근본 원인: 지연된 `comp=4` 종료가 새 부착의 `Bridge.sSession`을 덮어쓰는 경합

`HKMC_DiPO`의 무선 CarPlay 브리지는 `Bridge.sSession == true`일 때만 iAP2 Detect 및 식별 패킷을 `Iap2ServerApp`으로 송신한다. 이전 세션이 종료될 때 SPP가 먼저 내려가더라도 `Iap2ServerApp` 내부의 `comp=4` 정리(`re-attach` 도중 지연 종료)가 완료되지 않은 상태가 남을 수 있다. 이때 새 SPP가 올라오면 다음 치명적 레이스가 발생한다.

```mermaid
sequenceDiagram
    autonumber
    participant Phone as iPhone (BT SPP)
    participant BTCM as Bluetooth (BTCM)
    participant DiPO as HKMC_DiPO Bridge 및 Owner
    participant iAP2 as Iap2ServerApp (comp=4 BT / comp=5 Wi-Fi)

    Note over DiPO,iAP2: [수정 전 0.9.1 장애 순서]
    Phone--xBTCM: 직전 세션 SPP 끊김 (sSession 이미 false -> detach 미전송)
    Note right of iAP2: 이전 comp=4 좀비 세션 잔류
    Phone->>BTCM: 새 SPP 연결 수립
    BTCM->>DiPO: onSppUp(addr) -> Bridge.sSession = true, BT_ATTACHED 전송
    DiPO->>iAP2: 새 comp=4 연결 요청
    iAP2-->>DiPO: 지연 도착: 이전 세션 TxListener.disconnected(comp=4)
    Note over DiPO: Bridge.sSession = false 로 덮어씀 (치명적 결함)
    iAP2-->>DiPO: 새 세션 TxListener.connected(comp=4) (sSession 미복구)
    Note over DiPO: sSession==false 이므로 모든 Detect 송신 조용히 폐기
    DiPO--xPhone: WaitDetectTimeout (3/3 실패)

    Note over DiPO,iAP2: [수정 후 0.9.2 방어 순서]
    Phone--xBTCM: 직전 세션 SPP 끊김
    DiPO->>DiPO: onSppDownDetach(addr) -> sSession 무관 멱등 BT_DETACHED 송신
    Phone->>BTCM: 새 SPP 연결 수립
    DiPO->>DiPO: onSppUpAttached() -> btAttachPending=true, 시각 기록 (5초 창 시작)
    iAP2-->>DiPO: 지연된 이전 disconnected(comp=4) 도착
    DiPO->>DiPO: keepSessionOnComp4Disconnect() -> age < 5s & 미활성 -> sSession 유지
    iAP2-->>DiPO: 새 connected(comp=4) 도착
    DiPO->>DiPO: onIap2Connected(4) -> btAttachPending=false, BTCM 확인 후 sSession=true 복구
    DiPO->>Phone: iAP2 Detect 및 Wi-Fi 자격정보 송신 -> comp=5 전환
    iAP2-->>DiPO: callIdentified(5) -> armPhoneServices() (통화·재생 구독) · 경로 구독 false 시 routeRequest/routeReply 1회 재시도
```

### 2.3 3중 외과적 수정, 경계 조건 진리표 및 부가 서비스·경로 재시도 (`DanpungProjectionOwner.java`)

`HKMC_DiPO` 단독 최소 패치로 구현된 4개 지점은 각각 명확한 안전 불변식을 지킨다. [부착·종료·연결 구현](../../src/kr-projection-owner/DanpungProjectionOwner.java#L545-L628) · [부가 서비스·경로 재시도](../../src/kr-projection-owner/DanpungProjectionOwner.java#L1596-L1659)

| 수정 지점 | 실행 조건 (불변식) | 수행 동작 | 배제/보호되는 기존 경로 |
|---|---|---|---|
| **1. `onSppDownDetach(addr)`** | `!sSession && !sCpWireless && !sCpClient && !sUsb`이고, `addr == sAddr`이거나 `sAddr == null` | `sSession`이 이미 꺼져 있어도 `btAttachPending`을 정리하고 `true`를 반환해 브리지가 멱등 `BT_DETACHED`를 `com.tcc.iap2server`에 전송해 좀비 `comp=4`를 사전 제거한다. | 유선 CP(`sUsb`)나 이미 활성인 무선 CP(`sCpWireless`/`sCpClient`)에는 절대 개입하지 않는다. |
| **2. `onSppUpAttached()` & `keepSessionOnComp4Disconnect()`** | `btAttachPending == true`, `sAddr != null`, `!sUsb && !sCpClient && !sCpWireless`, 부착 후 경과 시간 **`0 <= age < 5,000 ms` (`BT_ATTACH_PENDING_NS`)** | 이 5초 보호 창 안에 도착한 지연 `TxListener.disconnected(4)`는 `Bridge.sSession = false` 덮어쓰기를 건너뛴다. 창이 만료되거나 다른 플래그가 올라오면 즉시 `btAttachPending = false`로 해제한다. | 기존 F6 명시적 `sendDetach()` 대기 경로는 `sendDetach()` 내부에서 `clearBtAttachPending()`을 호출하므로 정상적으로 `sSession = false` 전환이 그대로 동작한다. |
| **3. `onIap2Connected(comp)`** | `comp ∈ {1, 4, 5}`에서 먼저 `clearBtAttachPending()` 수행; `comp == 4`이고 `sAddr != null`, `!sUsb && !sCpClient && !sCpWireless`, 그리고 **`Bridge.sBtcm.IbtcmIsSppConnectedDevice(sAddr) == true`** | 실제 BTCM이 현재 주소의 활성 SPP 연결을 보증하는 경우에만 꺼져 있던 `Bridge.sSession`을 `true`로 자가 복구한다(`cp restored sSession on iap2 comp4 connected`). | 끊어진 전화나 유선 세션에서 맹목적으로 `sSession`을 세우지 않는다. |
| **4. `armPhoneServices()` · `routeRequest()` / `routeReply()` (`0.9.5-r5`)** | `callIdentified(0)`(컴포넌트 5 Wi-Fi 식별 완료) 또는 `publish()` 완료 시 무선 활성 세션(`!sUsb`, `!closing`); 경로 재시도는 OEM `Iap2SvcStartRouteGuidanceUpdate`가 `false`를 반환한 경우에 한정 | `armPhoneServices()`는 통화 상태(`callGen`, `CALL_DELAY_MS=500 ms` 최대 3회)와 재생 정보(`nowGen`, `nowTitleGen` 미도착 시 Binder 성공 후 `+5.0 s`/`+12.0 s` 최대 2회 추가 시작)만 세대별로 예약한다. 경로 안내 재구독은 OEM 구독이 `false`를 반환할 때만 `routeRequest()`/`routeReply()`(`routeRetryGeneration`)가 세대당 1회 재시도하며 진단 줄은 `routesub v=1`로 기록한다(화면 타임아웃이 활성 안내를 끊지 않으며, 앱 소스 전환 시 재구독은 `LeafiaRgRestart`가 별도 처리). | 통화(`callGen`)·재생(`nowGen`)·경로 재시도(`routeRetryGeneration`)가 서로의 세대 상태를 덮어쓰지 않는다. |

> **중요한 경계 구분**: 5초 보호 창(`BT_ATTACH_PENDING_NS`)은 새 iPhone을 탐색해 기다리는 타임아웃이 아니다. 직전 세션의 늦은 `comp=4` 종료 패킷이 새 부착의 준비 비트를 지우지 못하게 막는 **단일 경합 보호 창**이다. `created()`나 `cpClientAddress()` 진입 시점, 또는 `age >= 5,000 ms` 경과 시 즉시 해제된다.

### 2.4 `Bridge.sSession` 경계 조건 검증 진리표

| 경합 시나리오 | 진입 시점 상태 | 호출되는 가드 | 기대 결과 및 안전 근거 |
|---|---|---|---|
| **1. 직전 `comp=4` 지연 종료 (부착 `< 5 s`)** | `btAttachPending=true`, `sAddr!=null`, `!sUsb && !sCpClient && !sCpWireless`, `age < 5000 ms` | `keepSessionOnComp4Disconnect()` → `true` | `Bridge.sSession = true` 보존, iAP2 Detect 정상 송신 |
| **2. 부착 5초 경과 뒤 종료 (`>= 5 s`)** | `btAttachPending=true`, `age >= 5000 ms` | `keepSessionOnComp4Disconnect()` → `false` | `btAttachPending=false` 해제, 정상 종료 반영 |
| **3. F6 명시적 타 기기 `sendDetach()` 대기** | `sendDetach()`가 `clearBtAttachPending()` 선행 호출 | `keepSessionOnComp4Disconnect()` → `false` | 이전 전화의 `sSession=false` 해제를 방해하지 않음 |
| **4. 유선 CarPlay (`sUsb=true`)** | `Bridge.sUsb == true` | `onSppDownDetach` / `keepSession*` / `onIap2Connected` 전부 `false`/무동작 | 유선 세션에는 일절 개입하지 않음 |
| **5. `connected(4)` 수신 + BTCM SPP 활성** | `sSession=false`, `IbtcmIsSppConnectedDevice(sAddr)==true` | `onIap2Connected(4)` | `btAttachPending=false`, `Bridge.sSession=true` 자가 복구 |
| **6. `connected(4)` 수신 + BTCM SPP 비활성** | `IbtcmIsSppConnectedDevice(sAddr)==false` | `onIap2Connected(4)` | `sSession` 미변경 (끊어진 전화 오복구 차단) |

---

## 3. 사례 연구 B: 15.6분 연속 AA 주행 후 DiPO `EMFILE` 마비 (`0.9.0 → 0.9.1`)

### 3.1 실차 로그 타임라인과 정량 모델 (`0.9.0` `DANPUNG-LOG-2`)

`0.9.0` LivePatch의 첫 장시간 실차 주행에서 무선 AA 자체는 10분 이상 끊기지 않았지만, 누적 AA 연결 **약 15.6분** 시점에 DiPO 프로세스가 갑자기 추가 파일을 열지 못하는 연쇄 붕괴가 발생했다.

| 경과 시점 | 프로세스 / 스레드 | 로그 관찰 이벤트 | 커널 FD 추정치 (`RLIMIT_NOFILE = 1024`) |
|---|---|---|---|
| **부팅 완료** | `HKMC_DiPO` 본체 | 정상 부팅, Binder/소켓/오디오/파일 핸들 확보 | 기본 **~88 FD** |
| **AA 누적 0..15.5분** | `LocalClimate` (`tid` 수락 루프) | GPM `DanpungCarControl` 1 Hz 폴링(`READ_MS = 1000 ms`), 5구간 누적 `83 + 33 + 151 + 95 + 574 ≈ 936`회 수락·닫기 | 매 초 `+1 FD` 누수 → **~1,024 FD 도달** |
| **`t ≈ 15.6분`** | `LocalClimate` | `server.accept()`에서 `IOException` (`aaclim kind=1 code=5 a=3[END_ACCEPT]`) | `1,024` 포화 → `accept()` `EMFILE` |
| **`+1초`** | `HKMC_GPM` | `DanpungAaClimateClient` `dipo=11 (FAIL_CONNECT)` → `15× 0x8005 UNAVAILABLE` 송신 | 공조 UI 전체 비활성 |
| **`+8초 / +20초`** | `AaStarter` | `LocalClimate` 2회 재시작: 이전 서버 닫기로 반납된 1 FD로 `new LocalServerSocket()`은 성공하나 첫 `accept()`에서 즉시 재실패 → `CrashGuard` 발동 | `1,023 → 1,024` 재포화 |
| **`+111초`** | `LastModeFileManager` | `/data/data/com.daudio.app.dipo/files/{Audio,Screen}` 열기 실패: **`open failed: EMFILE (Too many open files)`** 반복 | 재부팅 전까지 DiPO 프로세스 전반 마비 |

### 3.2 근본 원인: Android 4.4.2 KitKat `LocalSocketImpl.accept()` 프레임워크 결함

순정 Gen5W `framework.odex` / `core.odex` 대조로 확정된 원인은 단풍 앱 로직이 아닌 **Android 4.4.2 (API 19) AOSP 프레임워크 자체의 버그**였다.

```mermaid
flowchart LR
    A["server.accept() 호출"] --> B["KitKat LocalSocketImpl.accept(s): mFdCreatedInternally = true 누락"]
    B --> C["요청 처리 완료 후 s.close() 호출"]
    C --> D{"LocalSocketImpl.close(): fd == null 또는 !mFdCreatedInternally?"}
    D -- "KitKat 버그: false이므로 참" --> E["this.fd = null 대입 후 조기 반환 (커널 FD 영구 누수 +1/초)"]
    E --> F["약 936회 누적 + 기본 88 FD = 1,024 (RLIMIT_NOFILE) -> EMFILE"]
    C -. "단풍 0.9.1 수정" .-> G["close() 전 getFileDescriptor() 확보, close() 후 fd.valid()면 IoUtils.closeQuietly(fd)"]
    G -.-> H["커널 FD 즉시 반환 (누수 0, 이중 닫기 0)"]
```

- AOSP KitKat의 `LocalSocketImpl.accept(LocalSocketImpl s)`는 커널에서 수락한 새 FD를 `s.fd`에 대입하면서 **`s.mFdCreatedInternally = true` 설정을 빠뜨렸다.**
- 이어서 호출되는 `LocalSocketImpl.close()`는 `if (fd == null || !mFdCreatedInternally) { fd = null; return; }`으로 조기 반환해 자바 참조만 끊어 버리고 커널 파일 디스크립터를 영구히 열어 둔다.
- 같은 버그는 `LocalServerSocket.accept()`를 사용하는 모든 KitKat 프로세스(DiPO 공조 서버뿐 아니라 `ProviderMain` 외부 USB Wi-Fi 제공자까지)에 잠재해 있었다.

### 3.3 전 프로세스 일괄 수정과 이중 닫기 0건 보장

`0.9.1`에서는 `LocalSocket`을 다루는 4개 핵심 클래스 전부에 동일한 3단계 방어 패턴을 적용했으며, `0.9.7-r3`에서는 공조 경로의 Java `LocalSocket`(`LocalClimate`)을 제거하고 `DCore climate` 네이티브 `UnixStream` `DCL1` 레일로 완전 이관하면서 외부 AP 제공자·소비자(`ProviderMain`, `ExistingApClient`)에 해당 3단계 FD 회수 패턴을 유지하고 있다. [외부 AP 제공자 FD 회수](../../src/dp-usbwifi/kr/danpung/grt/ProviderMain.java#L104-L174) · [외부 AP 클라이언트](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/ExistingApClient.java#L269-L287) · [GPM 공조 클라이언트(`DCL1`)](../../src/kr-lanes/DanpungAaClimateClient.java) · [DCore 공조 서버](../../src/d-native/crates/d-core/src/climate/server.rs)

| 적용 파일 및 메서드 | 대상 소켓 | 정리 절차 및 추가 안전 조치 |
|---|---|---|
| `LocalClimate.closeAccepted()` & `run()` `finally` | DiPO `kr.danpung.climate.v1` 수락 소켓 및 서버 소켓(`server.getFileDescriptor()`) | `s.close()` **직전**에 `FileDescriptor fd = s.getFileDescriptor()` 확보 → `s.close()` 실행 → `fd != null && fd.valid()`가 여전히 참일 때만 `<clinit>`에 캐시된 `libcore.io.IoUtils.closeQuietly(fd)`(1순위, 순정 KitKat `core.odex` 존재 확인) → `android.system.Os.close(fd)` → `libcore.io.Libcore.os.close(fd)`(3단 폴백) 호출. |
| `DanpungAaClimateClient.closeSocket()` | GPM 클라이언트 `LocalSocket` | 동일한 전-확보/후-정리 패턴 적용. 클라이언트 소켓도 예외 경로에서 FD가 잔류하지 않도록 차단. |
| `ProviderMain.closeAccepted()` | `dp-usbwifi-provider` `kr.danpung.grt.usbwifi.v1` 수락 소켓 | 1초 주기로 GPM/PP/iAP2/DiPO 워커가 조회할 때마다 수락되는 소켓의 KitKat 누수를 근본 차단(`IoUtils.closeQuietly` → `Libcore.os.close` → `android.system.Os.close` 3단 폴백). |
| `ExistingApClient.closeSocket()` & `fetch()` | 소비자 측 `LocalSocket` | `CLOSE_LOCK` 동기화 아래 워치독 타이머와 메인 스레드의 동시 닫기 경합 방지 + `connect()` **직후** `setSoTimeout(600)` 순서 교정(KitKat `"socket not created"` 예외 제거). |

- **이중 닫기(Double-Close) 방지 불변식**: 정상적인 Android 런타임이나 정상 `close()` 경로에서는 `s.close()` 직후 `fd.valid()`가 이미 `false`가 되므로 `closeRawFd()`가 커널 `close()`를 호출하지 않는다(FD 번호 재사용 직후 남의 FD를 닫는 치명적 결함 0건).
- **요청당 단기 소켓 유지 vs 영구 연결(Persistent Socket) 설계 판단**: `LocalClimate`와 `DanpungAaClimateClient`는 1회 요청·응답 후 즉시 소켓을 닫는 단기 교환 모델을 유지하면서 KitKat FD 누수를 0으로 막고 `0.9.3-r1`에서 `peerCheck()` 정적 UID 캐시(매 연결 `SO_PEERCRED` PID/UID + `ActivityManager` `ownsProcess()`는 실시간 유지)로 인증 비용을 줄였다. 덕분에 GPM이나 DiPO 중 한쪽이 재시작되더라도 반쪽 열림(half-open) 파이프 교착 없이 다음 요청에서 즉시 자가 복구된다.
- **실차 후속 확인 (`0.9.2` `DANPUNG-LOG-2`)**: `0.9.2`의 15분 연속 주행(`906초`, 총 부팅 가동 약 24분, 구형 15.6분 한계 돌파)에서 6개 핵심 프로세스 PID가 100% 유지되었으며 `EMFILE`, `FATAL`, `ANR`가 모두 `0건`임을 확인했다.

### 3.4 4개 소켓 경계의 KitKat 정리 감사 표 및 `LocalClimate` 종료 코드

| 구성 요소 | 파일 및 메서드 | 1차 FD 닫기 API | 폴백 체인 | 추가 KitKat 보정 |
|---|---|---|---|---|
| **DiPO 공조 서버** | `LocalClimate.closeAccepted()` & `finally` | `IoUtils.closeQuietly(fd)` | `android.system.Os.close` → `Libcore.os.close` | 수락 소켓과 `LocalServerSocket` 종료 시 모두 적용 |
| **GPM 공조 클라이언트** | `DanpungAaClimateClient.closeSocket()` | `IoUtils.closeQuietly(fd)` | `android.system.Os.close` → `Libcore.os.close` | 유한 타임아웃(`1,200 ms`, `start()` 사전 조회 `350 ms`) |
| **외부 AP 제공자** | `ProviderMain.closeAccepted()` | `IoUtils.closeQuietly(fd)` | `Libcore.os.close` → `android.system.Os.close` | 워커 큐 포화(`ArrayBlockingQueue(8)`) 거부 경로에서도 정리 |
| **외부 AP 클라이언트** | `ExistingApClient.closeSocket()` | `IoUtils.closeQuietly(fd)` | `Libcore.os.close` → `android.system.Os.close` | `CLOSE_LOCK` 동기화 + `connect()` 직후 `setSoTimeout(600)` |

`LocalClimate.run()`이 비정상 종료하면 `aaclim kind=1 code=5 a=<ended>`에 종료 단계 코드(`END_HELPER = 1` 리플렉션 검증기 조회 실패, `END_BIND = 2` `LocalServerSocket` 바인딩 실패, `END_ACCEPT = 3` 수락 루프 예외 — KitKat `EMFILE`의 전형적 위치, `END_OTHER = 9` 기타 예외)를 기록하고 `AaStarter`의 제한된 재기동·`CrashGuard`로 연쇄 오류를 봉쇄한다. GPM 클라이언트 측 `DanpungAaClimateClient.exchange()`는 반대로 `FAIL_SETTING=10`, `FAIL_CONNECT=11`, `FAIL_PEER=12`, `FAIL_IO=13`, `FAIL_MAGIC=14`와 피어 검증 결과 `PEER_OK=0..PEER_THREW=7`을 분리해 어느 쪽이 끊겼는지 즉시 식별할 수 있게 한다.

---

## 4. 네트워크 대역 충돌 (`eth0` vs 핫스팟) 경계

AP 상태가 `ready (0)`이고 `EMFILE`·`WaitDetectTimeout`이 없어도, 유선 `eth0`와 무선 핫스팟(`wlan0`/`rtwlan0` 등)이 같은 IPv4 `/24` 대역을 동시에 점유하면 프로젝션 포트가 응답하지 않는다.

- **발생 조건**: 순정 환경에서 `persist.service.adb.tcp.enable=1`이 활성화되어 `eth0`에 `192.168.0.123`이 부여되고, 핫스팟도 `192.168.0.1/24`를 쓰는 경우.
- **조치 및 확인**: `post.sh` 트램펄린(`DCore hook post`, [`install.rs`](../../src/d-native/crates/d-core/src/hooks/install.rs))이 설치 시 `persist.service.adb.tcp.enable=1`이던 차량만 `adb.saved`에 복구 표식을 남기고 `0`으로 전환한다. 관리 앱의 `[진단] → [상태]`(`DCore ctl diag health`, [`info.rs`](../../src/d-native/crates/d-core/src/ctl/collect/info.rs))가 출력하는 `wifi.eth_clash`가 `1`이면 충돌 단서이고, `0`이면 `/24` 중복은 없지만 전화의 실제 AP 결합과 포트 도달은 별도로 확인해야 한다. [설치 후처리 훅](../../src/d-native/crates/d-core/src/hooks/install.rs) · [`diag health` 수집기](../../src/d-native/crates/d-core/src/ctl/collect/info.rs)

---

## 5. 저장소에서 직접 재현·검증하는 실행 예제

공개 저장소에는 사례 B의 FD 정리, 기기 전환 상태기계와 `250 ms × 3` CP 종료 장벽, 그리고 `0x11` 대체 정지 분기를 호스트에서 즉시 검증할 수 있는 세 스크립트가 포함되어 있다.

### 5.1 KitKat `LocalSocket` FD 누수 정리 재현 (`connection_fd_check.py`)

실제 제품 소스 [`ProviderMain.java`](../../src/dp-usbwifi/kr/danpung/grt/ProviderMain.java)의 `AcceptedSocket`..`closeRawFd()` 및 `closeAccepted()` 구간을 그대로 추출해 호스트 JDK에서 컴파일하고, 실제 OS 파일 디스크립터와 KitKat 누수 모사 소켓(`DETACH`·`THROW`·`NORMAL`)을 256회 반복 검증한다. 정상 닫기 시 `IoUtils` 호출 0회, `DETACH`/`THROW` 시 1회로 FD 무효화, 1차 API 무동작 시 `Libcore.os.close` 폴백, 두 API 모두 무동작인 대조군에서의 잔류 및 이중 닫기 방지(`closeRawFd`)까지 대조한다(공조 경로는 `0.9.7-r3`에서 Java `LocalSocket`을 제거하고 [`DanpungAaClimateClient.java`](../../src/kr-lanes/DanpungAaClimateClient.java) ↔ `DCore` `DCL1` 단일 레일로 이관했다). [FD 재현 예제](examples/connection_fd_check.py)

```sh
python -B docs/technical/examples/connection_fd_check.py
```

### 5.2 전환 상태기계와 `250 ms × 3` 장벽 재현 (`connection_replay.py`)

- **기본 실행(JDK + Python)**: 실제 [`SwitchCore.java`](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/SwitchCore.java)와 [`HolderTable.java`](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/HolderTable.java)로 `AA → CP`, `CP → AA`, `A → B → C` 세대 무효화, 제삼자 종료 거부, `10,000 ms` 유효 / `10,001 ms` 만료 경계를 검증한다. [입력·기대값](examples/connection/ConnectionReplay.java)
- **Android API 18 실행**: 실제 어댑터 [`DanpungPendingSwitch.beforeMessage()`](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungPendingSwitch.java#L950-L1060)를 호출해 `cpStopping() == true` 동안 일반 연결 메시지가 `250 ms`씩 최대 3회 복사·유예되고 4회째에 fail-open으로 순정 처리에 넘어가는지와 원본 객체·인자 보존을 검증한다. [장벽 어댑터 시험](examples/connection/BarrierReplay.java) · [실행기](examples/connection_replay.py)

```sh
python -B docs/technical/examples/connection_replay.py
python -B docs/technical/examples/connection_replay.py --android-jar "/path/to/android-18/android.jar"
```

### 5.3 DiPO `0x11` 대체 정지 및 가짜 `status=4` 미발행 검사 (`connection_stop_check.py`)

공개 `DanpungProjectionOwner.smali`에서 명시적 해제(`disconnect`)와 비요청 차단(`abortUnsolicitedAa`)의 `0x11` 분기, `stopDipoFallback()` 성공 시 `3,000 ms` 시한 작업(`op=13`) 예약, 실패 시 `stopClearLocked()`, 그리고 요청·시한 경로 어디에도 `nativeFinalized`나 `finalized()` 합성이 없고 실제 `finalized()`에서만 상태 기록 후 대기를 해제하는 구조를 Python 표준 라이브러리만으로 대조한다. [정지 분기 검사기](examples/connection_stop_check.py)

```sh
python -B docs/technical/examples/connection_stop_check.py
```

### 5.4 개발판의 시계 보정과 무선 기한

`0.9.9-r1`에서는 [AA 버전 요청 재시도와 iAP2 큐 재시도](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java)를 각각 100ms와 75ms 뒤로 예약한다. [AP 공급자 소켓](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/ExistingApClient.java)의 접속·읽기 작업은 별도 작업자가 750ms 뒤에 중단한다. 세 예약 모두 시스템의 현재 날짜와 시각을 보정해도 기한이 바뀌지 않도록 `ScheduledThreadPoolExecutor`의 경과 시간을 쓴다. 이 시간은 예약 기준이며 실행 시각을 보장하지 않는다.

서비스가 바뀌면 실행을 기다리는 재시도를 취소한다. 이미 시작한 동작은 기존 서비스·기기·소켓·전원 세대와 만료 조건을 다시 확인한다. 재시도 콜백이 막혀도 소켓 종료를 요청할 수 있다. 작업이 없는 실행 스레드는 2초 뒤에 종료할 수 있고 새 작업이 들어오면 다시 시작한다. [동시 실행·예약 취소·유휴 종료 시험](../../tests/wifi/android/ApDeadlineTest.java)에서 이 경계를 확인한다.

---

## 6. 실차 분리 확인 원칙

공식 V039 프로필 4종(`NEEV`·`AX1`·`NX4`·`CEEV`) 중 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`, `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기)에서만 수행했으며, `AX1`·`NX4`·`CEEV`를 포함한 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계이므로 실차 테스트가 필요하다. 새 차종이나 새 펌웨어에 이식할 때는 "연결이 안 된다"를 단일 결과로 묶지 않고 아래 5개 관측 지점을 분리해 기록해야 정확한 실패 계층을 좁힐 수 있다.

1. **블루투스·페어링**: 신규 페어링 완료 여부 vs 저장 기기 SPP/RFCOMM 제어 링크 성립 여부.
2. **Wi-Fi AP·라우팅**: `wifi.backend`, `sys.danpung.grt.ap` 준비 코드, `wifi.eth_clash == 0`, 전화의 실제 AP 결합 여부.
3. **세션 성립·전환**: 첫 탭에서 이전 소유자의 실제 종료(`status=4` / `onSessionFinalized`)가 도착했는지, 다음 세션의 `status=3` / `gpmStatus=6`에 도달했는지.
4. **화면·오디오**: 센터 화면 진입, 차량 오디오 포커스 획득, CarPlay `MainAudio=1 (Controller)` 소유권, AA 미디어 버퍼.
5. **장시간 지속**: 20분 이상 연속 운행 후 AA 화면, 공조 응답, DiPO 상태 저장, 그리고 CP ↔ AA 재전환 가능 여부를 각각 기록한다. [정차 차량 확인표](../CONNECTION_CHECK_KO.md) · [포팅 절차](../PORTING_KO.md)
