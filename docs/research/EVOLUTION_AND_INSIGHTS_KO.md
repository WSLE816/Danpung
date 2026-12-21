# 순정 V039에서 단풍 `0.9.4-r5`까지 — 엔지니어링 진화사와 20가지 핵심 통찰

아래 연표의 캐스퍼 800×480·1280×768은 초기 개발 가정과 구현값입니다. `0.9.7-r1`에서 `1280×720` 패널과 순정 `1200×720` `SurfaceView`를 구분해 `1800×1080`을 적용한 데 이어, 현행 `0.9.7-r3`에서는 `HKMC_GPM` `MainActivity.az()V` 훅(`fixCompactSurfaceLayout`)으로 `SurfaceView`를 물리 패널 전체인 `1280×720`(`MATCH_PARENT`)으로 확장하고 공조 ON 영상을 `1920×1080`(`16:9`, `1.5×`, `realDensity=276`) 풀스크린으로 완성했습니다. [현재의 영상·터치 근거](../technical/modifications/gpm-and-dipo-hooks.md)

이 문서는 국내형 현대 아이오닉 5 Gen5W(`NEEV.KOR V039.001.260902`) 및 현대 캐스퍼 Gen5W(`AX1.KOR V039.001.260902`) 기준 프로필 위에서 **순정 V039 → Leafia KR → 단풍(Danpung) `0.8.0-r6c` → `0.8.1-r1..r7` → `0.8.2(-r1/-r2)` → `0.9.0` → `0.9.1` → `0.9.2` → `0.9.3(-r1/-r2)` → `0.9.4-r1` → `0.9.4-r2..r5`** 로 이어진 기반 개발 여정과 이후 `0.9.7-r3` D-네이티브(`DCore`·[`d-danpung-cp`](../../src/d-native/crates/d-danpung-cp)) 통합까지의 핵심 기술 연대기를 정리하고, 실차 로그 분석과 적대적 교차 리뷰에서 발굴한 **핵심 플랫폼·프로토콜 함정과 기각된 가설**을 상세히 기록한 엔지니어링 회고록입니다. **실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`, `0.9.5-r5`까지 및 `0.9.6-r2`/`r3` 주행 부검)만 수행했으며, 캐스퍼(`AX1`)·구형 EV6 및 그 외 모든 차종과 `0.9.7-r3` 후보는 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계이며 실차 테스트가 필요합니다.**

> **연관 문서 안내:** 최신 `0.9.7-r3` 변경 사항은 [변경 기록](../CHANGELOG_KO.md)을, 이전 공식 릴리스 구간별 기록은 [릴리스별 변경 기록 보관함](../changelogs/README.md)을, 현재 완성된 아키텍처와 정량 수식은 [시스템 아키텍처](../ARCHITECTURE_KO.md)와 [연구 방법론 및 정량 실험](../RESEARCH_KO.md)을 참조하세요. 이 문서는 *"왜 지금의 코드가 이 구조를 택했는가, 그리고 어떤 대안들을 어떤 근거로 버렸는가"* 에 답합니다.

---

## 제1부. 순정 V039 → Leafia KR → 단풍 `0.9.4-r5` 엔지니어링 진화 연대기

```mermaid
flowchart TD
    S0["순정 V039 (260902): 유선 전용 · pure-odexed KitKat 4.4.2"]
    S1["제1기 · Leafia KR (.02 ~ .04-r7): STLport 크래시 수정(r8.2) · remount 수정(r8.1) · MainOwner & AR 막대(.04-r1)"]
    S2["제2기 · Danpung 0.8.0-r6c ~ 0.8.1-r7: 공조/테마/관리앱 통합 · CP->AA 5대 병목 · am broadcast 글로빙 · 주행 중 공조"]
    S3["제3기 · Danpung 0.8.2 ~ 0.8.2-r2: Stock-Vault 무버전 설치 · 대칭 듀얼폰 보호 · toolbox mv -f & UI 잠김 핫픽스"]
    S4["제4기 · Danpung 0.9.0 ~ 0.9.2: NEMESIS 1.17.1+ 무수정 LivePatch · KitKat EMFILE 완치 · CP re-attach & AA Hero 와이어 완성 · 범용 USB Wi-Fi"]
    S5["제5기 · Danpung 0.9.3 ~ 0.9.3-r2: 0x8003 증분 병합 · 0x11->0x1c 정지 · 공조 10배 고속화 · 외기 시트 전환 · 단일 ELF lp-danpung · 선택적 무선 AA(AAC-LC)"]
    S6["제6기 · Danpung 0.9.4-r1: NEMESIS 1.17.2+ engine=dex 지문 팩 · 7-DEX dalvik-verify(CodeVerify 0xed 방지) · 캐스퍼 AX1 8인치 1280x768 · DCC4 핸들 열선/커스텀 배치 · 17단계 클린룸 체인"]
    S7["제7기 · Danpung 0.9.4-r2 ~ r5: 프리셋 7·160 DPI · dp-native-health · 저장공간 조사 · Rust lp-native-porter 네이티브 5종(.lpd 0개) · Utils/ev6aac · CP 공조/테마 동시 승인 · CP 구간 거리 복원"]

    S0 --> S1 --> S2 --> S3 --> S4 --> S5 --> S6 --> S7
```

### 제1기. 순정 V039 해부와 Leafia KR 초기 이식 (`.02` → `.03-r8.2` → `.04` → `.04-r7`)

국내형 Gen5W(`NEEV.KOR V039.001.260902`)는 해외형과 달리 `featurexml.cfg`에 무선 프로젝션 제외 행이 존재하고, 순정 `HKMC_GPM`·`HKMC_DiPO`·`HKMC_Navi_ExSL`의 계기판 API와 한국어 인코딩·네이티브 문자열 ABI가 독자적으로 구성되어 있었습니다. 초기 Leafia KR 계보는 이 기반 위에서 세 가지 결정적 벽을 넘었습니다.

1. **`.03-r8.1` — 최종 `ro,remount` `EBUSY` 오판 교정:** `/system` 직접 패치 시 파일 쓰기가 모두 성공했음에도 마지막 `mount -o ro,remount /system`이 열린 파일 때문에 `EBUSY`를 반환할 때, 설치기와 롤백이 전체 파일 작업을 실패로 오인하던 결함을 수정했습니다.
2. **`.03-r8.2` — 무선 AA 경로 시작 즉시 크래시(`0xa6c38`) 규명:** 무선 Android Auto에서 길안내를 시작하자마자 홈 화면으로 튕기던 실차 크래시를 덤프로 추적한 결과, 주입된 네이티브 코드(`caller 0x18b5`)가 한국형 `libautoreceiver_infobank.so`의 **STLport 인라인 문자열 버퍼**를 초기화하지 않고 넘겨 `0xa6c38`에서 널 포인터 쓰기가 발생한 것이 원인이었습니다. 순정 초기화 함수를 직접 호출하도록 복구해 문자열 ABI 32건 회귀 테스트를 확립했습니다.
3. **`.04` → `.04-r1` — 주 안내 소유권(`DanpungMainOwner`), 보수적 차선 정책, 계기판 원근 AR 막대:**
   - 실차에서 연속 AA 입력 도중 `primary=-1`과 함께 `11m`/`951m` 잔류 화살표가 굳어 있던 원인을 추적해, 실제 `updateTBTInfo()` 성공 영수증을 기록하는 [`DanpungMainOwner`](../../src/kr-lanes/DanpungMainOwner.java)와 스텝 세대 검증을 도입했습니다.
   - 레거시 `EV_LANES=0x22` 콜백에서 소실된 방향별 추천을 임의로 복원하지 않는 보수 정책을 확정했고, 계기판 원근 AR 거리 막대(초기 `457 m` → 후속 순정 일치 `350 m`)와 유계 분리 순환 로그(`navlog` / `events` / `events-first`)의 초석을 놓았습니다.

### 제2기. 단풍 리브랜딩과 `/system` 직패치 성숙기 (`0.8.0-r6c` → `0.8.1-r1..r7`)

- **`0.8.0-r6c`:** 첫 외부 배포 기준판으로 `Danpung Manager` 앱, CarPlay 공조·테마(`LIVI` 기반), 초기 Android Auto 공조(`CarControl` ch 13), 계기판 AR 속도 연동 및 순정식 거리 반올림을 통합했습니다.
- **`0.8.1-r3`:** `danpung.manager`(무`/system` 앱)와 `danpung`(코어) 2패키지 구조로 분리하고, 재부팅 후 30초 자동 재개, 6-site 라이브 파일 게이트(`before-live` 보존), CarPlay 테마 5초 `/info` 세션 래치(`libCarPlayCore.so`) + 20초 게이트(`Iap2ServerApp`)를 구축했습니다.
- **`0.8.1-r4`:** 3-Way 스테이징(압축 해제 USB / `NEMESIS Manager` ZIP / 앱 내 `ZipUnpack`)과 `DanpungCcGuard`(정상 `stop()` 면제 + 20초 정착 가드), 그리고 `libautoreceiver_infobank.so` 채널 13 송신 원문 탭(`0x8002/0x8004/0x8005/0x8007`)을 추가했습니다.
- **`0.8.1-r5` — `CP → AA` 5대 병목(`Fix S1..S5`)과 스마트폰 `am broadcast` 글로빙 규명:**
  - 실차에서 CarPlay → Android Auto 전환이 멈추던 원인을 5개 계층으로 해부해 일괄 수정했습니다: (`S1`) 명시적 무선 CP 종료 시 즉시 `BT_DETACHED` 송신 및 차단 피어 공유 AP 무단 진입 차단, (`S2`) `Bluetooth.apk` BTCM `0x834` 취소 가드 + 무조건 `hX.eQ()` AA RFCOMM 재수신 + `0xb8a` HFP 리사이클, (`S3`) `endNotReady` 1000ms 유예 및 `+3.5s/+7.0s` SPP 재시도, (`S4`) 듀얼 라이브 `mask=3` `reason=23` 즉시 화면 전환, (`S5`) 유선 CP → 무선 AA `reason=24`.
  - 동시에 스마트폰에서 AA `Hero` 공조 플래그가 안 먹히던 원인이 AOSP `adb shell am broadcast --es user "*"`의 원격 셸 글로빙(`*`가 루트 `/` 파일 목록으로 확장됨)임을 밝혀냈습니다.
- **`0.8.1-r6` & `0.8.1-r7`:** 한국형 `IDATCService.isNewTempRange()` (`16.5..27.5 °C`, `LO=0x01`, `HI=0xfe`), `SYNC=1` 동승석 온도 동기화, `0x8003` 빈 구역 확장(`lRef=15 → lOk=15`), 직접 온도·풍량 제어(`ops 20..22`), `[USB 저장]` 완료 후 UI 상태 자동 복귀를 land했고, `r7`에서 국내 주행 중 `MOVING_OPS`를 `0x7007fe → 0x7ffffe`로 열어 전 공조 항목 주행 조작을 허용했습니다(후방카메라·통화·백그라운드 잠금 유지).

### 제3기. Stock-Vault 무버전 단일 패스와 대칭 듀얼폰 보호 (`0.8.2` → `0.8.2-r1` → `0.8.2-r2`)

- **`0.8.2`:** 매 릴리스마다 누적되던 16-prior `previous.md5` 체인을 폐기하고, 21개 순정 파일을 하베스트·봉인하는 `Stock-Vault`와 `NEMESIS.data` 사전 삭제(`have_ini == 0`) 기반의 무버전 단일 패스 설치기를 도입했습니다. 또한 `Bluetooth.apk`와 `DanpungProjectionOwner.isAaProjectionActive()`에 **대칭 듀얼폰 간섭 차단**을 적용하고, AA `1920×722`(`height_margin=358`) `compatMode` 우회를 완성했습니다.
- **`0.8.2-r1` & `0.8.2-r2` 긴급 핫픽스:** `0.8.2` 첫 실차 설치가 `owned-restore-failed`로 중단된 로그를 분석해 **Android 4.2/4.4 `toolbox mv`가 `-f` 플래그를 거부**함을 확인해 즉시 제거했고(`r1`), 실패 직후 `provider-inhibited` + 죽은 `active/` 조합에서 `lifecycle=stuck`이 방출되어 `InstallerModel.status()`가 `null`이 되며 모든 UI 버튼이 잠기던 상태 파서 버그를 해결했습니다(`r2`).

### 제4기. `NEMESIS 1.17.1+` 순정 `/system` 무수정 LivePatch 전환 (`0.9.0` → `0.9.1` → `0.9.2`)

- **`0.9.0` — LivePatch 혁명과 AA `CarControl` 크래시 폭주 박멸:**
  - `/system` 직접 수정·`Stock-Vault`·2패키지 구조를 전면 폐지하고, **`/system` 쓰기 `0`건의 `NEMESIS 1.17.1+` 단일 LivePatch 패키지(`id=danpung`)**로 이전했습니다. 12개 `[patch]` + 4개 `[file]` + 3개 `[prop]`, 히어독 0건 순수 `mksh` 훅, 그리고 비상 안전 모드 ON USB를 완성했습니다.
  - `0.8.2-r2` 스마트폰 크래시 로그에서 `IllegalArgumentException: Unknown area type: 1 / 6291456` 480회 폭주의 원인이 `CarPropertyConfig` 필드 5(`property_type` 대신 `CarAreaType area_type` 전달 필요)와 AOSP `VehicleUnit`(`CELSIUS=48`) 불일치임을 확정해 크래시를 **480회 → 0회**로 제거했습니다.
- **`0.9.1` — KitKat 15.6분 `EMFILE` 완치:**
  - `0.9.0` 15분 이상 주행 실차 로그에서 약 15.6분(`936`회 1초 폴링) 뒤 `HKMC_DiPO`가 `EMFILE (Too many open files)`로 멈추는 중대 결함이 드러났습니다. 순정 `framework.odex`/`core.odex` 역분석으로 **Android 4.4.2 KitKat `LocalSocketImpl.accept()`의 `mFdCreatedInternally` 누락 버그**를 100% 입증하고, 전 소켓 종료 경로에 `IoUtils.closeQuietly(FileDescriptor)`를 적용했으며(1,300회 실OS 회귀 통과), `ExistingApClient`의 `connect()`-전-`setSoTimeout()` 순서 오류와 `0x8007` 재개 1초 깜빡임(`lockStreak` 2회 디바운스)을 함께 해결했습니다.
  - `[prop.4] persist.wifi.state=3`과 `jmk-wifi` 인식, `diag health` Wi-Fi 백엔드 진단(`wifi.eth_clash` 포함)을 추가했습니다.
- **`0.9.2` — 무선 CarPlay `re-attach` 완치 · AA `Hero` 와이어 최종 정합 · 범용 3-Class USB Wi-Fi:**
  - `0.9.1` 실차에서 `EMFILE`은 0건이었으나 무선 CarPlay가 3/3 `WaitDetectTimeout`으로 실패했습니다. 로그 대조로 이전 `comp=4`의 지연 `disconnected(4)` 콜백이 새 `Bridge.onSppUp()`의 `sSession=true` 직후 도착해 이를 `false`로 덮어쓰던 레이스를 규명해 3단계 수정(하강 시 멱등 detach, 상승 후 5초 `btAttachPending` 보호, `connected(4)` 시 라이브 SPP 자가 복구)으로 완치했습니다.
  - `0.9.1` 실시간 스마트폰 로그(`Hero` `ComposeInternal: ClassCastException` 10회)에서 실제 AA 파싱 덤프를 최초 확보해 `CarPropertyConfig` 5대 불일치(`f2=valueType`, `f3=access`, `f7 f2=max/f3=min`, 비범위 `{f1=area}`, 읽기 전용 `IGNITION_STATE=289408009`)를 전부 교정했습니다.
  - GRT·`jmk-wifi` 하드코딩을 제거한 **3-Class 범용 USB Wi-Fi**(ACS 채널 역산·외부 AP CarPlay 테마 포함)와 **2-Tier `*.KOR.*` Fail-Fast LivePatch**(`.so` 선배치 + 와일드카드 `featurexml.cfg`)를 구현하고, 퇴역 파일 282개를 정리했습니다.

### 제5기. 완성형 통합 · 초고속 공조 · 외기 시트 전환 · 선택적 무선 AA (`0.9.3` → `0.9.3-r1` → `0.9.3-r2`)

- **`0.9.3` — 15분 무결함 검증 위에서 AA Hero 실사용 완성 · 단일 ELF `bin/lp-danpung`:**
  - `0.9.2` 실차 15분 연속 주행 로그(`906초`, 6개 핵심 프로세스 PID 100% 유지, `EMFILE`/`FATAL`/`ANR` `0`건, `ring_lost=0`, TBT 296건/게이지 264행 이상 `0`건)로 장기 안정성을 확인한 뒤, 실제 조작에서 드러난 3대 Hero 결함을 완치했습니다: ① 후속 `0x8003`(`UNITS`/`IGNITION`)이 기존 15개 구독을 덮어써 2초 뒤 되돌아가던 버그 → **증분 병합(upsert)**, ② `SIDE_DRIVER=2`/`SIDE_PASSENGER=1` 좌·우 레일 반전 교정, ③ V039 `DATCService` 내기순환 해제 `vr(11, 0, 0)` 교정.
  - `CP → AA` 단일 패스(`WirelessExplorer` 조기 `initSession` 생략 + `sys.danpung.cp.stopping` 장벽), 자동 화면 진입(`switch_autoenter`)·비토글 자동 재생(`switch_autoplay`), 상류 `resetUSB()` 무선 VBUS 건너뜀·`comp=5` RG 재구독·USB `0xE0` 필터를 반영했습니다.
  - `bin/lp-danpung` + `bin/lpatch` + `files/empty.zip` 3파일을 **단일 정적 ARMv7 Thumb ELF `bin/lp-danpung`**(Zig 0.17.1 결정적 빌드 + 4 KiB `.rodata` 매니페스트 스탬프) 1개로 통합해 `danpung.zip`을 **42 → 40 멤버**로 경량화했습니다.
- **`0.9.3-r1` — `CP → AA` `0x11` 완치 · AA 공조 ~10배 고속화 · `aa_dpi` 독립 분리:**
  - `0.9.3` 실차에서 `AA → CP`는 2/2 성공했으나 `CP → AA`가 8/8 실패(`TccCarPlay_DisconnectCarPlay` `0x11 NOT_INITIALIZED`, `ctl=-1`)했습니다. 원인은 핫스팟 선기동 상태에서 iPhone이 Bonjour 제어 채널 해석 전 `60 ms` 만에 AirPlay `:7000`에 먼저 붙어 제어 ID가 `NULL`인 상태였기 때문입니다. `RET_NOT_INITIALIZED=17`에 한해 `DipoService.at.b(0x1c, 0L)`(`HANDLER_MESSAGE_STOP_DIPO`) → `synchronized bQ()` → `TccCarPlay_Stop()` → 실제 `onSessionFinalized(1)`을 호출하는 `stopDipoFallback()`으로 근본 해결했습니다.
  - CarPlay `switch_autoplay` 시 `MainAudio: 2(Accessory)`로 무음이던 문제를 `unborrowMainAudioAll()` + `changeModeUntakeMainAudio()` 선점으로 해결하고, `status <= 2` 중복 `initSession`을 제거했습니다.
  - AA 공조의 순환식 열선(~1.44초)·고정 400ms 폴링·중간 바운스를 **직접 열선/송풍(`ops 23..27`) + `AA_HOLD_MS=80`/`WRITE_GAP_MS=100` + 적응형 `60/60/80/120/200 ms` 폴링 + 동일 항목 연속 탭 병합(`R_SUPERSEDED=16`) + 중간 `0x8005` 바운스 억제**로 전면 교체해 응답 지연을 ~10배 단축했고, `aa_dpi`를 공조 켜짐/꺼짐에서 완전 분리(`WHY_DPI_ONLY=3`)하고 `!jmk-ambient-sound` 차단을 해제했습니다.
- **`0.9.3-r2` — 사용자 경험 단순화 · `DCC3` 외기 시트 자동 전환 · 선택적 무선 AA 보강:**
  - AA 버전 `1.6`/`6.1` 단순화(`1.6` 시 공조 자동 비활성), 기본 `216` DPI 1회 자동 마이그레이션(`dpi216.migrated`), 연결 배관 스위치 4종 상시 내장화 및 은퇴 키 정리의 기반을 확립했습니다.
  - `IDATCListener.onTemperatureInformation` 실차 외기 온도와 `DCC3`(16비트 `SEAT_CAPS`, 직접 통풍 `ops 28..31`, 교차 모드 물리 버튼 정합)를 구축해 AA 세션 시작 시 외기 온도 기반 시트 열선·통풍 자동 배치(`aa_seat_c=18 °C`)를 완성했습니다.
  - `ro.protocol.version=14`를 유지한 채 `WirelessExplorer` 정방향/5 GHz 채널 교정, 무선 전용 `AAC-LC`(`ch 20/21`), 무선 미디어 오디오 버퍼 `[기본]`/`[크게]`(`24`/`36` 프레임)를 선택 적용하고, V039 `jni/1.4.1`에서 페어링을 파괴하는 `BluetoothEndpoint >= 15`는 안전 제외했습니다. 독립 2회 A/B 빌드(`55/55` 바이트 일치)와 아이오닉 5 V039 실차 확인을 완료했습니다.

### 제6기. `NEMESIS 1.17.2+` `engine=dex` 다중 차종 전환 · Dalvik `CodeVerify` 정적 게이트 · 캐스퍼 `AX1` (`0.9.4-r1`)

- **`0.9.4-r1` — `Bluetooth.odex` `IllegalAccessError` 교훈에서 출발한 전수 정적 Dalvik 검증 · `engine=dex` 지문 팩 · 캐스퍼 8인치 `1280×768` · `DCC4` 핸들 열선/커스텀 배치:**
  - `Bluetooth.odex`의 형제 내부 클래스에서 `private` 필드를 직접 읽는 인라인 smali 훅이 KitKat `dexopt --preopt`에서는 `rc=0`으로 통과하고 실제 런타임 JIT 검증 시 `OP_THROW_VERIFICATION_ERROR (0xed)`로 크래시하는 치명 함정을 규명해 제거(`Bluetooth` 13 → 11훅)하고, 7개 시스템 DEX 전체의 접근성·심볼·레지스터를 사전에 차단하는 **`dalvik-verify`** 스테이지를 17단계 체인에 영구 편입했습니다.
  - `[patch.5..11]` 7개 시스템 앱을 단일 빌드 고정 `.odex` `LPD1`에서 **`NEMESIS 1.17.2+` (`version=1.3`) `engine=dex` 지문 팩(`files/porter/`)**으로 전환해 순정 옵코드 0바이트 배포, 타 LivePatch 패키지와의 비충돌 메서드 체이닝, 그리고 **현대 캐스퍼(`AX1`, 8인치 `800×480` WVGA → `1280×768` `5:3` 슈퍼샘플링 + 싱글존 `SYNC` 가드 + 8인치 CarPlay 가드 — 이후 `r5`에서 공조·테마 동시 보류로 확장)** 및 10.25인치 와이드(`realDensity=200`) 자동 지원을 단일 패키지(`models=neev_kr,ax1_kr`, `r1` 당시 내부 `61`멤버)로 통합했습니다. *(단, 캐스퍼 `AX1` 및 아이오닉 5 외 모든 차종은 수준 ①·② 호스트·복원 검증만 완료된 상태이며 실차 테스트가 필요합니다.)*
  - `cp_theme`을 `cp_climate=on` 단일 스위치로 통합(이후 `0.9.7` 세대에서 S1/S2 별도 스위치로 재분리)하고, 핸들 열선(`STEER_HEAT`, VHAL `289408269` `0x1140050d` `AREA_GLOBAL`, `op=32`), 앱 내 공조 레일 배치 편집기(`v2:` + `1920×722`/`1280×768` 실시간 미리보기, `r1` 당시 `DanpungManager` `versionCode=9`), Stage 14 `iap2-native` TLV 경계 검증(`item_span.c`) 통합, 2단계 설정 트랜잭션 직렬화(`LL_SETTINGS_LOCK`) 및 상세 로그 필터(현행 `DCore logd` `detail.rs`)의 `BTCMService` 기기명 마스킹까지 17단계 클린룸 듀얼 모드(`0 DIFF`)로 확립했습니다.

### 제7기. Rust 어셈블리 포터 5종(`.lpd` 0개) · 코덱 감사 · CarPlay 공조·테마 동시 승인 (`0.9.4-r2` → `0.9.4-r5`)

- **`0.9.4-r2` ~ `0.9.4-r4` — 프리셋 `7` · `160` DPI · 상시 네이티브 감시 · 저장공간 조사 · Rust 실행기 전환:**
  - AA 공조 프리셋에 **`7`번**(물리 온도 제외 · 열선·스마트시트·풍량+AUTO 집중)을, `aa_dpi`에 **`160` DPI**(5단계: `240/216/200/180/160`)를 추가했습니다.
  - 일반 로그 OFF와 독립적으로 JNI/로더/iAP2 장애를 기록하는 **`[service.2]` `dp-native-health`**(`native-health.sh`), 설치 전 코덱 감사(`audit-audio`)와 `[USB 저장]` 내부 파티션·파일 용량 조사(`storage-tree.tsv`)를 수행하는 Rust **`bin/lp-danpung`**, 그리고 적응형 `libCarPlayAudio.so` 포터를 단계적으로 도입했습니다.
- **`0.9.4-r5` (`package-version=0.9.4.5`, `DanpungManager` `versionCode=13`) — 네이티브 5종 0-LPD 포터 완성 · CarPlay 공조·테마 동시 승인 · 구간 거리 복원:**
  - 네이티브 5종(`[patch.1..4, 13]` — AA 수신기·iAP2·CarPlay Core·CarPlay Audio·CarPlay Utils)을 모두 정적 ARMv7 Rust 실행기 **`bin/lp-native-porter`** + `files/native-porter/<feature>/fragment.fp`로 통합해 설치 ZIP 내 네이티브 `.lpd`를 **0개**로 전환했습니다. `[patch.13]` `libCarPlayUtils.so`는 국내 V039 내장 변환기를 보존하되, `qualify-native`로 검증된 구형 EV6 스텁 프로필에서는 선택형 `[file.5]` `libev6aac.so`를 자동 구성합니다.
  - CarPlay 공조·테마를 동일 세션에서 함께 승인·보류(`approved & 3 == 3`)하도록 정합해 가드 발동·한쪽 비활성·8인치(`<1280`, 캐스퍼 `AX1` 등) 화면에서는 두 기능을 함께 보류하고 기본 CarPlay 레이아웃으로 연결합니다(AA 공조는 독립 동작). 또한 내장 AP 무선 CarPlay `0x4301` 응답의 자동 채널 필드 복원, CarPlay 직접 거리 누락 시 동일 세션·회전 구간 거리 기반 제한 복원(`DanpungCpStandard`), 관리 앱 AA 공조 배치 넘침 시 왼쪽 끝 자동 이동 제안과 `cp-theme-retry` 가드 해제를 추가했습니다.
  - 2026-12-01 국내형 아이오닉 5(`NEEV`) `0.9.4-r5` 실차 로그에서 LivePatch `status=ok`, 마운트 13/13, 권한 팜 4/4, 코덱 검사 Utils/Opus 0/0, 프로세스 크래시·FD 소진 0건, 무선 CarPlay 2세션 테마·공조 승인, 우회전 근접 막대 출력 및 계기판 서비스 읽기가 확인되었습니다(후속 추적: 상세 로그 AP명 마스킹 보강, 일시적 `0 m` 출력 후 복귀 현상, 물리 HUD 매 프레임·통화 음질 단독 판정 불가 및 수준 ④ 추가 확인 필요; 캐스퍼 `AX1`·구형 EV6 및 그 외 모든 차종은 수준 ①·② 완료 및 실차 테스트 필요).

---

## 제2부. 플랫폼·프로토콜 함정과 기각된 가설 20선

아래 20개 항목은 개발과 실차 테스트, 4-렌즈 적대적 리뷰 과정에서 실제로 맞닥뜨려 원인 규명·수정 또는 명시적 기각을 완료한 핵심 교훈입니다.

### 1. KitKat `mksh` + 읽기 전용 `/` 환경의 히어독(`<<EOF`) 전면 실패 및 `DCore` 완전 이관
- **현상:** PC 리눅스 `bash`/`mksh`에서는 정상 통과하던 셸 스크립트가 실제 헤드유닛 부팅 훅이나 루트 서비스에서 일제히 실패.
- **근본 원인:** MirBSD Korn Shell(`mksh R43`)은 히어독(`<<EOF`) 실행 시 임시 파일을 생성하는데, 헤드유닛에서 `TMPDIR`이 비어 있고 루트(`/`)가 읽기 전용이면 `/tmp/shXXXXXX.tmp: Read-only file system` 오류가 발생합니다.
- **채택 해법:** 초기에는 모든 셸 스크립트에서 히어독을 `0`건으로 제거하고 순수 파라미터 확장과 `while IFS= read -r`만 사용했으며, **`0.9.7-r3`에서는 런타임 관리·기록기·설치/제거 훅 본체를 정적 Rust 멀티콜 실행기 `bin/DCore`([`src/d-native/crates/d-core/src/ctl/settings.rs`](../../src/d-native/crates/d-core/src/ctl/settings.rs))로 완전 이관**했습니다. 이에 따라 구형 보조 셸 5종을 삭제하고 런타임 9개 `.sh`([`packaging/runtime/dp-manager/control.sh`](../../packaging/runtime/dp-manager/control.sh) 등)는 3~4줄 `DCore` 위임 트램펄린으로 축소했으며, 순수 `mksh` 본체로 남는 비상 안전모드 USB([`packaging/safemode/NEMESIS.sh`](../../packaging/safemode/NEMESIS.sh))와 추출 USB는 히어독 `0`건 규칙을 그대로 유지합니다.

### 2. Android 4.2/4.4 `toolbox mv -f` 거부 및 GNU coreutils 부재
- **현상:** `0.8.2` 첫 실차 설치가 첫 `/system` 파일 리네임 직전에 `owned-restore-failed`로 중단.
- **근본 원인:** Android 4.2/4.4 `/system/bin/toolbox`의 `mv`는 `-f` 플래그 자체를 문법 오류로 거부하며, `sed`/`awk`/`tr`/`wc`/`head`/`tail`/`cut`/`sort`/`find`/`xargs`/`printf`/`busybox`도 존재하지 않습니다.
- **채택 해법:** `mv "$_tmp" "$_dst"`와 순수 `mksh` 문자열 처리 함수(`ls_lower`, `ls_trim` 등)만 사용하며, 호스트 샌드박스 테스트에서 `mv -*` 및 금지 외부 명령 호출을 강제 실패시킵니다.

### 3. Android 4.4.2 KitKat `LocalSocketImpl.accept()`의 커널 FD 누수 (`15.6분 / 936회` 뒤 `EMFILE`)
- **현상:** `0.9.0` 실차에서 약 15.6분 연속 Android Auto 연결 직후 `HKMC_DiPO`가 `EMFILE (Too many open files)`를 내며 AA 공조 `UNAVAILABLE` 및 자체 상태 파일 저장 실패.
- **근본 원인:** 순정 `framework.odex` 역분석으로 확인된 AOSP KitKat 4.4.2 프레임워크 버그입니다. `LocalSocketImpl.accept()`가 수락된 소켓에 `mFdCreatedInternally = true`를 설정하지 않아 `LocalSocket.close()`가 자바 참조만 비우고 커널 FD를 닫지 않습니다. 1초 폴링 약 936회 만에 프로세스 FD 상한(1,024개)을 소진합니다.
- **채택 해법:** Java `LocalSocket` 서버인 [`ProviderMain.java`](../../src/dp-usbwifi/kr/danpung/grt/ProviderMain.java)에서는 `close()` 직전 `FileDescriptor`를 확보하고 닫은 뒤에도 `fd.valid()`가 참이면 순정 `core.odex`의 `libcore.io.IoUtils.closeQuietly(FileDescriptor)`로 커널 FD를 회수합니다([재현 예제](../technical/examples/connection_fd_check.py)). 공조 레일([`DanpungAaClimateClient.java`](../../src/kr-lanes/DanpungAaClimateClient.java)·[`DCoreClimateClient.java`](../../src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java))은 `0.9.7-r3`에서 구형 Java `LocalSocket` 폴백을 완전히 제거하고 네이티브 DSO(`libDAA.so`·`libDCarPlay.so` ↔ `DCore climate` `DCL1`) 소켓으로 일원화해 프레임워크 FD 누수 경로 자체를 원천 배제했습니다.

### 4. KitKat `LocalSocket.connect()` 전 `setSoTimeout()` 호출 실패
- **현상:** 호스트 Java 소켓 관례대로 `connect()` 전에 `setSoTimeout(600)`을 설정한 `ExistingApClient`가 KitKat에서 `IOException("socket not created")`를 발생.
- **근본 원인:** Android 4.4.2 `LocalSocket`은 `connect()`가 호출되기 전에는 내부 파일 디스크립터를 생성하지 않습니다.
- **채택 해법:** Java `LocalSocket` 클라이언트([`ExistingApClient.java`](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/ExistingApClient.java))에서 반드시 `s.connect(...)` 직후에 `s.setSoTimeout(...)`을 호출하며, 네이티브 소켓으로 전환된 공조 클라이언트([`DanpungAaClimateClient.java`](../../src/kr-lanes/DanpungAaClimateClient.java))는 JNI 브리지(`DAaBridge`)의 `poll` 마감으로 시간을 제어합니다.

### 5. Dalvik API 19 `CodeVerify.cpp` 프리검증 스킵(`0xed` 런타임 크래시) 및 바이트코드 제약
- **현상:** 표준 `javac`/`dx`·`smali`·기기 `dexopt --preopt`까지 에러 없이 `rc=0`으로 통과한 인라인 smali 훅이 실제 기기 실행 시 `IllegalAccessError`로 즉시 크래시(`Bluetooth.odex` 형제 내부 클래스에서 다른 클래스의 `private` 필드 접근 사례).
- **근본 원인:** Android 4.4.2 KitKat Dalvik `CodeVerify.cpp`에서 `dexopt --preopt`(`gDvm.optimizing == true`)는 접근 위반을 발견해도 디스크에 `0xed`를 쓰거나 실패하지 않고 단순히 `CLASS_ISPREVERIFIED`를 건너뛴 채 `rc=0`을 반환합니다. 이후 실제 프로세스 기동(`gDvm.optimizing == false`) 시 JIT 검증기가 `W dalvikvm: VFY:` 경고를 남기고 해당 명령을 메모리에서 **`OP_THROW_VERIFICATION_ERROR (0xed)`**로 치환합니다. 또한 `HKMC_DiPO`·`HKMC_GPM`에 주입되는 헬퍼 클래스는 체인의 오너 DEX 인터프리터 제약(`div-long`, `rem-long`, 불필요한 `xor-int` 회피)도 함께 지켜야 합니다.
- **채택 해법:** `0.9.4-r1`에서 7개 시스템 DEX 전체의 클래스/필드/메서드 접근 제어·심볼 해소·레지스터 폭을 정적으로 감사하는 **`dalvik-verify`**([`toolchain/chain/dalvik_verify.py`](../../toolchain/chain/dalvik_verify.py), `violations=0`)를 17단계 체인 필수 관문으로 편입하고, `Bluetooth.odex` 위반 훅 2종을 영구 제거(`13 → 11`훅)했습니다.

### 6. `NEMESIS 1.17.2+` LivePatch `engine=exec` vs `engine=dex`의 `chain_key()` 캐시 무효화
- **현상:** 새 버전에서 네이티브 조각(`fragment.fp`)·델타 파일이나 지문 팩만 바뀌고 `engine=exec` 실행기나 `package-version`이 같으면 NEMESIS가 구형 빌드 캐시를 재사용할 위험.
- **근본 원인:** `NEMESIS` `livepatch.c`의 `chain_key()`는 `engine=exec`에서는 `id@package-version`과 `md5(tool)`만 해시하고(`args`·입력 파일 내용 미해시), `engine=dex`에서는 `id@package-version`을 기준으로 캐시를 식별합니다.
- **채택 해법:** 당시 C 실행기는 4 KiB 읽기 전용 슬롯에 빌드 라벨과 입력 지문을 각인했습니다. `0.9.4-r5`(설치 ZIP 내 `.lpd` 0개)의 두 Rust 실행기에도 이 원칙을 적용합니다: `bin/lp-native-porter`는 4 KiB 슬롯에 네이티브 5종 조각 지문(`asmfrag|...|fragment.fp` 해시)을 각인하고, `bin/lp-danpung` 역시 빌드 라벨과 `files/porter/` 7앱 지문을 자체 4 KiB 슬롯에 유지해 `md5(tool)` 기반 `chain_key()` 캐시 무효화를 보장합니다. `engine=dex` 지문 팩을 동일 버전에서 다시 적용할 때는 `nemesis livepatch repair`가 필요합니다. [설정 실행기](../../src/kr-livepatch/rust/src/main.rs#L22) · [어셈블리 포터](../../src/kr-livepatch/native-porter/src/main.rs#L21)

### 7. `NEMESIS` `[file.N]`의 `optional=1` 함정 및 파일 삭제(whiteout) 부재
- **현상:** 신규 권한 XML에 안전을 위해 `optional=1`을 붙이면 파일이 설치되지 않고, `.apk`만 교체하면 구형 순정 `.odex`가 그대로 실행됨.
- **근본 원인:** NEMESIS `livepatch.c`는 `[file.N]`에 `optional=1`이 있으면 대상 경로가 `/system`에 **이미 존재할 때만** 적용하고 부재 시 조용히 건너뜁니다. 또한 LivePatch는 whiteout(삭제)을 지원하지 않아 pure-odexed 앱의 순정 `.odex`를 숨길 수 없습니다.
- **채택 해법:** 신규 권한 XML `[file.1..4]`와 스텁 차종용 조건부 `[file.5]` `/system/lib/libev6aac.so`에는 `optional=1`을 절대 넣지 않고 `tmpfs` 심볼릭 링크 팜으로 공급하며, 앱 패치(`[patch.5..11]`)는 `/system/app/<App>.odex` 자체를 바인드 마운트하고, 전체 13개 패치(`[patch.1..13]`, `[patch.13]` `libCarPlayUtils.so` 포함) 중 `optional=1`은 차종별 선택 경로인 `[patch.12] /system/onebin/*/featurexml.cfg`에만 제한합니다.

### 8. `Settings → Wipe NEMESIS`의 `260902` OTA 차량 영구 잠금 위험 (기각)
- **현상:** 기존 패키지 일괄 초기화 방법으로 `Settings → Wipe NEMESIS`를 안내하려던 초기 초안 검토.
- **근본 원인:** `nemesis wipe --confirm`은 타 패키지뿐 아니라 **NEMESIS 본체와 `usb-handler`** 까지 삭제합니다. 초기 펌웨어에서 설치해 OTA를 거쳐 `260902`에 올라온 차량은 초기 공학모드 진입 경로가 막혀 있어 `Wipe NEMESIS` 실행 즉시 **영구 재설치 불가** 상태가 됩니다.
- **채택 해법:** `Wipe NEMESIS`를 초기화 수단에서 전면 삭제하고 경고 문구로 대체했습니다. 제거는 항상 NEMESIS 본체를 보존하는 `My Packages → Uninstall`과 비상용 [`Danpung_SafeMode_On_USB.zip`](../../artifacts/usb/Danpung_SafeMode_On_USB.zip)을 사용합니다.

### 9. `BCMService` `IBCMListener` `0x25`/`0x27` `out byte[]` 미응답 부트루프
- **현상:** 후열 성에 상태를 읽기 위해 `BCMService` 리스너를 등록할 때 단순 빈 `onTransact`를 쓰면 헤드유닛이 부트루프에 빠짐(2026-11-07 교훈).
- **근본 원인:** 순정 `IBCMListener.Stub`(55개 호출 `1..0x37`) 중 `onDigitalKeyDataChanged`(`0x25`)와 `onModemInfoChanged`(`0x27`)는 `out byte[]` 매개변수를 가지며, 수신한 길이 `n`과 동일한 배열을 돌려주지 않으면 `system_server` 프록시가 `bad array lengths` 예외를 던지며 재부팅됩니다.
- **채택 해법:** [`DClimateListeners.java`](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateListeners.java)(`replyOutArray`) 및 [`DClimateBinderMain.java`](../../src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java)에서 `0x25`/`0x27`에 대해 요청 길이 범위 내의 `new byte[n]`을 반드시 반환하고, 등록 전 `DClimateCarApi.fingerprint()`로 리스너 ABI를 검증합니다.

### 10. Android 4.2/4.4 `setprop persist.<k> ""`의 `/data/property/` 잔류 함정
- **현상:** 패키지 제거 시 `setprop persist.<k> ""`만 호출하면 재부팅 후 `/system/build.prop` 기본값이 복원되지 않고 빈 문자열이 유지됨.
- **근본 원인:** Android 4.2/4.4 `init`의 `property_service`는 빈 문자열을 `/data/property/persist.<k>` 파일에 그대로 기록해 이후 부팅에서도 `/system/build.prop`을 덮어씁니다.
- **채택 해법:** [`packaging/runtime/scripts/preun.sh`](../../packaging/runtime/scripts/preun.sh) 트램펄린이 위임하는 `DCore hook preun`([`src/d-native/crates/d-core/src/hooks/uninstall.rs`](../../src/d-native/crates/d-core/src/hooks/uninstall.rs))에서 43개 `persist.danpung.*` 정리 대상에 대해(31바이트 이하 유효 속성명은 빈 값 설정 직후) `/data/property/<name>` 저장 파일을 반드시 함께 삭제합니다.

### 11. 스마트폰 AOSP `am broadcast --es user "*"`의 원격 셸 글로빙 함정
- **현상:** `adb shell am broadcast ... --es user "*"`가 `result=0`을 반환하는데도 스마트폰 Android Auto `Hero` 공조 UI가 켜지지 않음.
- **근본 원인:** `adb shell`이 원격 셸에 인자를 넘길 때 바깥 따옴표가 벗겨진 `*`가 안드로이드 루트 디렉터리(`/`)의 파일 목록으로 글로빙(globbing) 확장되어, GMS Phenotype에 잘못된 `user` 문자열이 전달되었습니다.
- **채택 해법:** 원격 셸 단일 인용(`adb shell "am broadcast ... --es user '*' ..."`) 및 원상 복구(`FLAG_OVERRIDE false` + `CLEAR_FLAG_OVERRIDES`) 명령을 [설치·안전 모드 안내](../INSTALL_AND_SAFEMODE_KO.md)에 표준화했습니다.

### 12. Android Auto `CarControl`(채널 13) 와이어 5연쇄 불일치
- **현상:** `0.8.2-r2` 480회 크래시 폭주 → `0.9.1` `ClassCastException` 10회 → `0.9.2` 2초 되돌림 및 좌·우 레일 반전까지 3단계에 걸친 실차 장애.
- **근본 원인:** ① `CarPropertyConfig` 필드 5는 `property_type`이 아닌 `area_type`, ② 필드 2·3은 `valueType`·`access`, ③ 필드 7 `areaIdConfigs`는 `f2=max/f3=min` 순서 및 비범위 무경계 `{f1=area}` 필수 + `IGNITION_STATE=289408009`, ④ 후속 `0x8003`(`UNITS`/`IGNITION`) 수신 시 기존 15개 구독 덮어쓰기, ⑤ Hero 좌측 운전석=`2`·우측 동승석=`1` 반전.
- **채택 해법:** [`DanpungCcProto.java`](../../src/kr-lanes/DanpungCcProto.java)와 [`DanpungCarControl.java`](../../src/kr-lanes/DanpungCarControl.java)에서 5개 불일치를 모두 정합하고 20-슬롯(`17` + 외기 시트·핸들 열선 등 확장) `0x8003` 증분 병합(upsert)을 확립해 `protoc 25.3` 왕복 및 실차 동작을 검증했습니다.

### 13. 한국형 V039 `DATCService` 내기/외기 비대칭 & 동승석 `0xfe` 부호 확장
- **현상:** 내기순환 해제(외기 유입) 버튼이 무반응이고, 동승석 `HI` 온도가 비정상 음수로 읽힘.
- **근본 원인:** V039 순정 `DATCService`는 읽기에 `1=내기 / 2=외기`를 반환하지만 실제 제어 `setVRClimateStatus(11, ...)`에서는 **`INTAKE_REC_OFF = 0`, `INTAKE_REC_ON = 1`**을 사용합니다(`2`는 별도 USM 자동 외기 플래그). 또한 `getVRClimateStatus(29)`는 섭씨 `HI (0xfe)` 바이트를 부호 확장해 `-2.0f`로 반환합니다.
- **채택 해법:** [`ClimateMap.java`](../../src/kr-cpclimate/java/kr/danpung/cpc/ClimateMap.java)와 [`AaClimateMap.java`](../../src/kr-cpclimate/java/kr/danpung/cpc/AaClimateMap.java)에서 외기 유입 쓰기를 `vr(11, 0, 0)`으로, 읽기를 `0/1/2`로 정합하고 `-2f → 254f` 보정을 적용했습니다.

### 14. [기각된 가설] 전역 `ro.protocol.version=15` 승격 및 `BluetoothEndpoint >= 15` 개방
- **유혹:** `ro.protocol.version`을 `14`에서 `15`로 한 번에 올리면 무선 AA 5 GHz 협상, `AAC-LC`, 30초 BT 인증 가드를 일괄 얻을 수 있을 것이라는 가설.
- **기각 근거:** V039 `libautoreceiver_infobank.so`(`jni/1.4.1`) 바이너리 분석 결과, `BluetoothEndpoint::routeMessage`가 `0x8004`(`BluetoothAuthenticationResult`)를 `-253`으로 거부하고 `_ZTV18BluetoothCallbacks`에 `onAuthenticationResult` JNI 콜백이 전혀 없으며 `nativeSendAuthData`도 1인자뿐이었습니다. `>=15`를 열면 30초 타이머(`sink/e/b :pswitch_29`)가 매번 `setPairingConfirmation(false)`를 호출해 **신규 AA 블루투스 페어링이 100% 실패**하며 `VideoSink`/TLS 부작용도 동반됩니다.
- **채택 해법:** `ro.protocol.version=14` 전역 유지 + `BluetoothEndpoint >= 15` 영구 제외; V039 네이티브 지원이 입증된 `WirelessExplorer` 5 GHz와 무선 전용 `mAudioSinks_AAC`(`ch 20/21`) 2종만 선택 패치했습니다.

### 15. [기각된 가설] GPM 재시작·부팅 시 무조건 `SOUND_ON` 오디오 복구 훅
- **유혹:** `.03-r8.2`에서 AA 크래시 뒤 순정 음성이 음소거된 채 남을 수 있다는 분석에 따라 시작 시 무조건 `SOUND_ON`을 호출하자는 제안.
- **기각 근거:** 무조건 `SOUND_ON`은 운전자가 의도적으로 음소거해 둔 상태, 통화, 또는 다른 오디오 소유자(라디오·순정 미디어)의 상태를 무단으로 덮어쓰는 부작용이 발생합니다.
- **채택 해법:** 무조건 `SOUND_ON` 훅을 철회하고, 근본 크래시(STLport) 수정 및 안전 가드(후방카메라·통화·사운드설정·이미 재생 중 NO-OP)를 갖춘 [`DanpungAutoProjection.java`](../../src/kr-lanes/DanpungAutoProjection.java)로 해결했습니다.

### 16. [기각된 가설] 주기적 키프레임 워커 및 SDP `CLUSTER` 비디오 채널로 3자 AA 차선 유도
- **유혹:** 상위 PR100의 주기적 키프레임 워커를 이식하거나 SDP에 `CLUSTER` 비디오 채널을 선언하면 네이버지도·티맵·카카오내비 AA 추천 차선이 전송될 것이라는 가설.
- **기각 근거:** [연구 방법론 §1](../RESEARCH_KO.md#1-구조화-차선-와이어-존재성-연구-0x8006-state--레거시-0x22)의 3자 대조에서 VW MIB3(`MAIN` 단독)가 `34/46` 차선을 수신한 반면 DHU(`CLUSTER` 포함)는 `0/18`이었고, AndroidX `updateTrip` 경로가 애초에 3자 앱 차선을 계기판 이벤트에 복사하지 않음이 확인되었습니다. 주기적 키프레임 워커 역시 고정 한국형 순정 구조에 불필요한 부하만 유발합니다.
- **채택 해법:** 두 아이디어를 모두 기각하고 이벤트 기반 무손실 `0x8006/0x8007` 파이프라인을 유지합니다.

### 17. [기각된 가설] 레거시 `0x22` 단일 생존 화살표의 추천색 승격 및 순정 차선 폴백
- **유혹:** 레거시 `0x22` 콜백에서 차선 선호 플래그가 켜져 있고 화살표가 1개만 남았을 때 이를 추천색으로 칠하거나, 차선이 비었을 때 순정 내비 차선을 대신 표시하자는 제안.
- **기각 근거:** 네이티브 레거시 변환 단계에서 이미 방향별 추천 비트가 유실되어, 사라진 화살표에 원래 추천이 붙어 있었을 가능성을 배제할 수 없습니다. 순정 내비 차선 폴백은 스마트폰 경로와 모순되는 위험한 안내를 표시합니다.
- **채택 해법:** [`DanpungLegacyLanes.java`](../../src/kr-lanes/DanpungLegacyLanes.java)에서 중립(`status=01`) 보수 정책을 고수하고 순정 차선 폴백을 영구 배제합니다.

### 18. [기각된 가설] 스마트폰 Android Auto Google Gemini 음성 공조 제어
- **유혹:** `CarControl`(채널 13)이 활성화되면 Android Auto의 Google Gemini/어시스턴트로 음성 공조 제어도 가능할 것이라는 기대.
- **기각 근거:** `0.9.2` 실차 `42.8초` Gemini 음성 세션 로그에서 확인된 대로, 스마트폰 프로젝션 AA의 Gemini는 차량 공조 음성 명령을 지원하지 않습니다(Google 측 AAOS 전용 제한).
- **채택 해법:** 헤드유닛 측 무의미한 프로토콜 우회를 중단하고, [사용 안내](../USER_GUIDE_KO.md)에 *"스티어링 휠 음성인식 버튼을 짧게 눌러 현대 순정 한국어 음성인식을 호출"* 하는 실용 가이드를 명시했습니다.

### 19. [기각된 가설] `TccCarPlay_DisconnectCarPlay` `0x11` 실패 시 가짜 `status=4` 합성
- **유혹:** `0.9.3` 실차 `CP → AA` 8/8 실패(`0x11 NOT_INITIALIZED`)를 빠르게 넘기기 위해 `0x11` 반환 시 `PhoneProjection`에 가짜 종료(`status=4`)를 보내 AA를 바로 시작하자는 제안.
- **기각 근거:** 네이티브 CarPlay AirPlay 세션이 실제로 닫히지 않은 상태에서 가짜 `status=4`를 보내면 CarPlay와 Android Auto가 핫스팟·화면·오디오 소유권을 동시에 점유해 세션이 붕괴합니다.
- **채택 해법:** 가짜 종료 합성을 영구 금지하고, [`DanpungProjectionOwner.java`](../../src/kr-projection-owner/DanpungProjectionOwner.java)에서 순정 `DipoService.at.b(0x1c, 0L)`(`STOP_DIPO`) → `synchronized bQ()`(`sys.danpung.cp.stopping="1"`) → `TccCarPlay_Stop()` → 실제 `onSessionFinalized(1)` 완료를 기다리는 `stopDipoFallback()`을 채택했습니다.

### 20. `libiap2session.so` 네이티브 CarPlay 차선 생산자 경계 검사 (NEEV `r5` 실차 확인 · 타 차종 실차 필요)
- **현상:** Java 쪽 [`DanpungCpLaneSet.java`](../../src/kr-lanes/DanpungCpLaneSet.java)가 차선 항목을 엄격히 검증하더라도, 네이티브 `[patch.2]`(`libiap2session.so`) 생산자 단계에서 상위 TLV 항목 경계를 선제 검증해야 했던 이유.
- **근본 원인:** 초기 구형 델타(`HELD_DELTA = a3e880b0…`)에서는 `libiap2session.so` 네이티브 생산자가 상위 TLV 항목의 길이와 남은 버퍼 범위를 끝까지 확인하기 전에 항목 내용을 읽어 Android 객체·Parcel로 넘길 수 있어, 후단 Java 검증만으로는 선행 네이티브 버퍼 경계 초과를 막을 수 없었습니다.
- **채택 해법 및 `0.9.4-r5` 검증 현황:** [`tools/vehicle_port.py`](../../tools/vehicle_port.py)의 `HELD_DELTAS`에서 구형 미수정 결함 델타(`a3e880b0…`)의 유통을 영구 차단하는 한편, `0.9.4-r5`에서는 `bin/lp-native-porter` 기반 `iap2-session` (`danpung.iap2_theme_climate_pair_r5`, `out_md5=a2a52f9d…`, `pkg_delta=null`, 설치 ZIP `.lpd` 0개)에 상위/하위 TLV 경계 검사(`item_span.{c,h}`, `len <= 0` 거절 포함)를 통합해 C99 ASan/UBSan + ARM ELF32 ABI 검증(수준 ①·②)을 마쳤습니다. 2026-12-01 국내형 아이오닉 5(`NEEV`) `0.9.4-r5` 실차 로그에서 LivePatch 마운트 13/13, 무선 CarPlay 2세션 테마·공조 승인, 우회전 근접 막대 출력 및 계기판 서비스 읽기가 확인되었으나, 상세 로그 AP명 마스킹 보강·일시적 `0 m` 출력 후 복귀·물리 HUD 매 프레임 및 통화 음질 단독 판정 불가(수준 ④ 추가 확인 필요)가 후속 추적 항목으로 남아 있습니다. 캐스퍼(`AX1`)·구형 EV6 및 그 외 모든 차종은 수준 ①·②만 완료되어 별도 실차 테스트가 필요합니다([네이티브 변경 근거](../technical/modifications/native-config-and-runtime.md) · [공개본 검증 결과](../VERIFICATION_KO.md)).

---

## 맺음말 — 차기 포팅과 기여를 위한 원칙

단풍 `0.9.4-r5`가 남긴 가장 중요한 공학적 유산은 **"실차 로그로 증명되지 않은 추측은 코드에 넣지 않고, OS·바이너리 경계에서 확인된 사실만 최소 침습으로 고친다"** 는 규율입니다. 새로운 Gen5W 차종으로 단풍을 포팅하거나 국내형 아이오닉 5(`NEEV`) 외 차종의 실차 테스트(수준 ③·④) 및 잔여 추적 항목을 검증할 때도 이 20가지 교훈과 [시스템 아키텍처](../ARCHITECTURE_KO.md)·[연구 방법론 및 정량 실험](../RESEARCH_KO.md)의 재현 가능한 검증 기준을 그대로 출발점으로 삼으시기 바랍니다.
