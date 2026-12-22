# 기능 변경 후 검증 및 재현 가이드

순정 Gen5W 대비 달라진 동작을 검증할 때는 항상 **입력(Input)**, **관찰 경계(Observation Boundary)**, **기대 출력(Expected Output)** 세 가지를 먼저 고정합니다. 예를 들어 “계기판에 작은 추천 차선 띠가 나타난다”는 현상은 ① 휴대전화 패킷 해석 → ② 계기판 표시 프레임 인코딩 → ③ 차종 프레임워크 서비스 호출 → ④ 실제 계기판 하드웨어 렌더링의 네 경계를 거칩니다. PC 호스트에서 ②까지 통과했다는 결과와 실제 차량 ④에서 확인했다는 결과는 성격이 완전히 다르므로 절대 하나의 통과율로 합산하지 않습니다.

관련 문서: [공개본 검증 결과 요약](../VERIFICATION_KO.md) · [차량 연결 확인표](../CONNECTION_CHECK_KO.md) · [순정·단풍 바이너리 대조](stock-changes-evidence.md) · [호스트 빌드와 검사](../../tools/호스트검사.md) · [개발 도구와 바이너리 재현](../../toolchain/README.md)

---

## 1. 검증 계층 한눈에 보기

| 계층 | 실행 환경 | 검증 대상과 관찰 경계 | 이 계층이 증명하지 못하는 것 |
|---|---|---|---|
| **L1. 순수 호스트 JVM 검사** | Windows / Linux / macOS 핵심 JAR (Python 3.11+, JDK 17; Android SDK 불필요) | 내비 패킷 파싱, 전화 키 정책, 레거시/CP 차선·TBT 변환, 외부 Wi-Fi 상태 머신, Bplist/OPACK/암호화, 기기 전환 세대 경쟁, DiPO `0x11` smali 구조, KitKat `LocalSocket` OS FD 회수 | Android API 18 IPC, Dalvik 검증기, 실제 헤드유닛 하드웨어 |
| **L2. Android API 18 검사** | 호스트 + Android SDK API 18 `android.jar` | `AaClimateRailTest`(공조 IPC·외기 온도 좌석 선택·2/3단 제한), `BarrierReplay`(PhoneProjection CP 종료 250 ms × 3 장벽) | 실제 DATC/USM 차량 액추에이터 및 물리 버튼 반응 |
| **L3. 포팅·연동 계약 검사** | Python 3.11+ (일부 사례에 별도 입력 필요) | `test_profile.py`(합성 펌웨어 프로필 생성·불일치 거절·델타 바인딩), HMG-API 훅 맵(6건), JMK 기능표(4건), 프로젝션 이벤트 관찰기(선택적 공식 SDK + API 35 컴파일) | 미확인 타 차종 펌웨어의 실제 메서드 서명·장비 유무 |
| **L4. 관리 DEX·포터** | Windows 패스트 조립 또는 Linux x86-64 · API 18 · D8 · smali | 7개 앱의 Dalvik·JNI 검사. [Native 정식 체인](native-dex-porter.md)에서 9개 순정 조합의 ARM 결과와 PC Java 기준 DEX 63개를 대조 | 실제 차량 `dexopt`와 화면 |
| **L5. ARM·APK·JAR** | Windows 로컬 빌드와 정적 검사, Linux ARM 실행 | 관리 앱 본문 8개, 도우미 JAR 4개, ELF·포터, 대상별 네이티브 5종 QEMU 결과 | 순정 프로세스 동적 심볼 바인딩과 실차 동작 |
| **L6. 패키징·트램펄린** | Python 및 `mksh` | 설치 ZIP 외부 3멤버, [설정 스키마](../../src/d-native/schema/danpung_contract.toml), 트램펄린 9개, 대상별 내부 멤버와 영수증 | 물리 설치 결과 |
| **L7. 정차·주행 실차 시험** | 대상 차량 헤드유닛 + 스마트폰 A(AA) / B(CP) | LivePatch `21/21` 적용(마운트 13개, 팜 8개), 코덱 검사 Utils/Opus `0/0`, 실제 무선 페어링·양방향 전환·오디오 출력, 계기판/HUD 렌더링, 물리 공조·시트 동기화, 안전 모드 복귀 | [정식 설정의 실차 검증](../VERIFICATION_KO.md)은 ③ 정차·④ 주행 모두 대기 |

---

## 2. L1 · L2 · L3: 즉시 실행 가능한 호스트 검사 명령

먼저 [OS별 첫 실행](../BUILD_HOSTS_KO.md#2-공개-체크아웃-첫-실행)에서 `--jar-only`로 공개 JAR과 합성 입력을 검사합니다. [호스트 검사](../../tools/호스트검사.md)에서 API 18, 스텁, 실제 설치 ZIP을 요구하는 단계를 구분합니다. `tools/check.py`가 누적 회귀를 실행해도 ZIP과 연결하지 않은 시험만으로 출고를 판정할 수 없습니다.

영역별 명령은 [작업 안내](../../AGENTS.md#3-변경-영역별-시작점-및-완료-검증-명령), [포팅 안내](../PORTING_KO.md), [연동 예제](integration-interfaces.md)에서 확인합니다.

### 2.1 호스트 시험별 관찰 경계와 확인 항목

| 시험 모듈 | 관찰 경계 | 검증하는 정상·경계·거절 사례 | 공개 소스 기준 확인 결과 |
|---|---|---|---|
| [NavigationMessageTest](../../tests/lanes/NavigationMessageTest.java) | 합성 AA STATE/POSITION 바이트 → Java 스냅숏 | 상태/위치 역할 구분, 스텝별 거리·차선 조립, 완료·종료 정리, 잘못된 형식·크기 상한 거절 | `279/279` 통과 |
| [HostPhoneKeyTest](../../tests/lanes/HostPhoneKeyTest.java) | 스티어링 전화 키 정책 | 동일 리스너의 500 ms 짝 누름/해제만 단축 동작 인정, 통화 중·타 리스너·시간 경계 차단 | `14/14` 통과 |
| [HostLegacyLanesTest](../../tests/lanes/HostLegacyLanesTest.java) | AA 레거시 차선 콜백 → 프레임 | 차선 수, 방향 순서·추천 색, 명시적 빈 프레임(`00`)과 비정상 인코딩(`INVALID`) 분리, 추천 소실 시 중립색 유지 | `41/41` (실패 `0`) |
| [HostCpStandardTest](../../tests/lanes/HostCpStandardTest.java) | 합성 CarPlay 경로·회전 → 표시 값 | 현재 갱신 거리 유무, 명시적 `0 m`, `0.9.4-r5` 제한적 구간 거리 복원(`prepareDistance`/`guidanceMeters`), `0.9.5-r5` 회전 해제 후 늦은 경로 갱신 차단, 회전각·회전교차로(RHT/LHT)·출구/분기 램프, AR 거리 창 경계 및 종료 정리 | `591/591` (실패 `0`) |
| [MediaPopupTest](../../tests/lanes/MediaPopupTest.java) | `DanpungMediaPopup` 곡 전환·되감기 정책 | 물리 이전·다음 곡 5초 결합, 이전 곡 실제 되감기 1회 팝업, 자동 곡 전환(`media_auto_popup`) 판정 및 상세 로그 마스킹 | 통과 (`0.9.5-r5` 추가) |
| [ProviderCoreTest](../../tests/wifi/ProviderCoreTest.java) | 외부 USB Wi-Fi AP 정책 | 내장 Wi-Fi 유무·지연 도착, 1초 안정화·3초 리스·세대 갱신, 시간 역행·클라이언트 모드 거절, 응답 포맷 | `202/202` 통과 |
| [WirelessSwitchRegressionTest](../../tests/wifi/android/WirelessSwitchRegressionTest.java) · [SystemProbeExternalTest](../../tests/wifi/android/SystemProbeExternalTest.java) · [IapNativeHealthTest](../../tests/wifi/android/IapNativeHealthTest.java) | `SwitchCore`/`HolderTable` 기기 전환 상태기계 · 외부 AP 탐색 · iAP2 네이티브 장애 기록 (`--android-jar`) | `AA ↔ CP` 양방향 전환, 동종 전환 경계, 세대 경합, `0x11` 복구 타이밍(`471/471`), 외부 `hostapd`/네트워크 탐색(`12/12`), iAP2 호출 전후 `pending`/`fault`/`interrupted` 경계 | 모두 통과 (`--android-jar`) |
| [CoreFormatsTest](../../tests/core/CoreFormatsTest.java) | CarPlay 공조·테마 직렬화/암호화 | Bplist 왕복, OPACK 왕복, 암호문 왕복, 변조 암호문 거절 | `4/4` 통과 |
| [AaClimateRailTest](../../tests/climate/AaClimateRailTest.java) | API 18 선언 + 합성 DATC/USM 상태 | 공조 꺼짐 시 요청 억제, 한국형 온도·풍량·외기 유입(`vr(11,0,0)`), 핸들 열선(`289408269`), 외기 온도 `18 °C` 기준 열선/통풍 선택, 2단/3단 좌석 상한, 싱글존 `SYNC` 가드 및 교차 모드 물리 버튼 우선 | 종료 코드 `0` (정상 통과) |
| [ClimateLayoutSpec](../../toolchain/manager/app/src/kr/danpung/manager/ClimateLayoutSpec.java) · [StatusModel](../../toolchain/manager/app/src/kr/danpung/manager/StatusModel.java) · [Bridge](../../toolchain/manager/app/src/kr/danpung/manager/Bridge.java) | `DanpungManager` 상태 모델·브리지·레이아웃 규격 | `StatusModel` 파싱·`job_unread`/`lost` 판정, `Bridge.allowedAction()` 화이트리스트(`DCore ctl` 직접 `exec`), `ClimateLayoutSpec` 20토큰·캐스퍼 `1920×1080 (16:9)` 콤팩트 시뮬레이터 검증(`build.py verify` 7-멤버 일치 포함) | 호스트 검증 상태 모델·레이아웃 재생 및 APK 본문 대조 |
| [connection_replay.py](examples/connection_replay.py) | `SwitchCore`/`HolderTable` + API 18 `DanpungPendingSwitch` | `AA ↔ CP` 양방향 전환에서 세대·대상·실제 종료 일치 시 1회 재시도; `--android-jar` 시 CP 종료 장벽 `250 ms × 3` + 4회차 통과 + 예약 실패 시 즉시 진행 | 통과 |
| [connection_stop_check.py](examples/connection_stop_check.py) | 공개 `DanpungProjectionOwner.smali` 바이트코드 구조 | `disconnectCarPlay() == 0x11` 시 `stopDipoFallback()` 선택 + 3000 ms 시한 작업 13 예약, 비요청 무선 접속의 `0x11` 한정, `status=4`/`finalized` 합성 금지 검증 | 통과 |
| [connection_fd_check.py](examples/connection_fd_check.py) | 실제 `ProviderMain.closeAccepted()` / `closeRawFd()` + OS FD + KitKat 대역 | 정상 닫기, 참조 소실(`DETACH`), 예외(`THROW`), 1차/2차 대체 닫기, 이중 닫기 방지, **참조가 끊긴 OS FD 256/256개 무효화** | `256/256` 회수 통과 |
| [test_dipo_owner.py](../../tests/core/test_dipo_owner.py) | `DanpungProjectionOwner` 소유권·세션·`0x11` 회귀 | `Bridge.sSession` `comp=4` 5초 보호, `resetUSB()` 무선 차단, `AutoCarPlay` 자동 재생, `cp_keepbt` 기본 `false`/명시 `"1"` 정책, `routeRequest()`/`routeReply()` 재구독 및 듀얼 iPhone `+0x30` 비귀속 `status(5)` 경계 | `31`개 회귀 스위트 + smali 옵코드 게이트 통과 |
| [test_profile.py](../../tests/porting/test_profile.py) · [test_dalvik_verify.py](../../tests/porting/test_dalvik_verify.py) · [test_modification_rationale_coverage.py](../../tests/porting/test_modification_rationale_coverage.py) | 포팅 CLI · Dalvik 가시성 · 근거 원장 커버리지 | 순정 불일치·구형 결함 델타 거절·단독 `package_usb` 조립 및 `porter-pins.json`/`PACKAGE_VERSION` 잠금 검증(`17/17`), `0xed` 가시성 위반 탐지(`5/5`), 1:1 근거 원장 누락 0건(`10/10`), 당시 `kr-projection-owner` `cpc` 조립본 대조(`4/4`) | 당시 `36/36` 통과 |
| [test_native_health.py](../../tests/core/test_native_health.py) · [test_native_integrity.py](../../tests/core/test_native_integrity.py) · [test_storage_tree.py](../../tests/core/test_storage_tree.py) · [test_storage_export.py](../../tests/core/test_storage_export.py) · [test_compare_storage.py](../../tests/core/test_compare_storage.py) | `0.9.4-r3 ~ 0.9.5-r5` 네이티브 장애·공동 적용 무결성·저장공간 조사 | `pre.sh` 코덱 공급자 검사·`dp-native-health` 장애 분류, 다중 패키지 공유 대상 `shared`/`chain_only`/`mismatch` 판정, 수동 파일 트리 수집·익명화·과거 트리 PC 비교, USB 기록 자동 수집 시 트리 생략 | 통과 (`unittest`) |
| [test_carplay_audio_porter.py](../../tests/porting/test_carplay_audio_porter.py) · [test_native_fragment_package.py](../../tests/porting/test_native_fragment_package.py) · [test_structural_aa.py](../../tests/porting/test_structural_aa.py) · [test_ev6_codec.py](../../tests/porting/test_ev6_codec.py) · [test_ev6_package_integration.py](../../tests/porting/test_ev6_package_integration.py) · [test_rust_exec.py](../../tests/porting/test_rust_exec.py) | `0.9.4-r3 ~ 0.9.5-r5` 네이티브 어셈블리 포터·구조 매칭·조각 팩·EV6 어댑터·Rust 실행기 | 위치 이동 합성 ELF 오디오 포터 종단 간 검증, 독립 조각 USB(`--native-fragment`) 조립·매칭, 아이오닉 6(`CEEV`) 포함 AA 수신기 구조 포팅·거부 회귀, EV6 스텁 어댑터(`[file.5]` `libev6aac.so`) 조건부 포함, Rust `lp-danpung`/`lp-native-porter` 실행기 회귀 | 통과 (`unittest`) |
| [test_hook_map.py](../../integrations/hmg-api/tests/test_hook_map.py) · [test_capabilities.py](../../integrations/jmk-style/test_capabilities.py) · [verify.py](../../integrations/hmg-api/verify.py) | HMG-API 계약 · JMK 기능표 · 프로젝션 관찰기 | 클래스/메서드명 변화 시 계약 일치 vs 미확인/중복/불일치 판별(`6/6`), 펌웨어 식별자·와일드카드·오류 카탈로그(`4/4`), 관찰기 상태 시험 및 선택적 공식 SDK + API 35 컴파일 | 모두 통과 |

---

## 3. L4 · L5 · L6: 바이너리 재현성, 정적 ARM/C 감사 및 패키징 결정론

Windows에서는 [관리 앱·도우미](../../toolchain/README.md)와 [패스트 조립](../BUILD_HOSTS_KO.md#4-windows-우선-패스트-빌드)을 먼저 수행합니다. [네이티브 5종 QEMU 재생](../BUILD_HOSTS_KO.md#5-linux에서-실행할-단계-선택), 새 D-native 컴파일과 실제 복원본이 필요한 회귀는 Linux x86-64에서 진행합니다. 정식 출고는 [전체 체인](../../toolchain/chain/README.md)의 두 설치 ZIP별 결과를 확인합니다. 다음 표의 구버전 수치는 당시 영수증의 비교 기준이며 현재 지문은 [바이너리 핀](../../packaging/binary-pins.json)을 참조합니다.

### 3.1 산출물별 바이트 비교 범위와 정적 감사 규칙

| 산출물 | 검증 항목 | 이 검사가 확인하는 범위 (및 한계) |
|---|---|---|
| **관리 앱 (`DanpungManager.apk`)** | 서명본 전체 SHA-256([release.json](../../toolchain/manager/release.json), `versionCode=80`, `versionName=1.0.3-r4`) + 신규 서명 전 빌드의 본문 8개(`AndroidManifest.xml`, `classes.dex`, `resources.arsc`, 아이콘 4종, `res/raw/ioniq5.glb`) | 배포 APK 출처와 소스-본문 1:1 재현을 확인합니다. 개인 서명키 재현이나 차량 루트 브리지 실행은 범위 밖입니다. |
| **독립 도우미 4종** | `dp-usbwifi/provider.jar`, `dp-manager/pattern.jar`, `dp-manager/DClimateBinder.jar`, `dp-manager/DTbtBinder.jar` | [구성요소 전체 검사](../../toolchain/README.md)로 [배포 핀](../../packaging/binary-pins.json)과 대조합니다. |
| **ARM 공조·테마 ELF** | Zig 0.17.1 Cortex-A8 freestanding PIC 2회 링크 결과 및 `.text.entry`+`.text`+`.rodata` 섹션 지문 | 미해결 기호·실행 시 재배치·동적 섹션·쓰기 가능 데이터 영역 0건을 강제합니다. 순정 프로세스의 동적 심볼과 실제 공조 체감은 대상 차량에서 확인합니다. |
| **Rust LivePatch 실행기 두 종** | 고정한 Rust 1.98.1로 각각 두 번 빌드해 ARMv7 EABI5 템플릿(`lp-native-porter.tpl` `565,236 B`, `lp-danpung.tpl` `530,864 B`)과 지문 파일을 대조합니다. 호스트와 ARM QEMU에서 미각인 입력·정상 요청·잘못된 요청의 종료와 출력을 확인합니다. | 릴리스 실행기 재현과 시험 입력의 처리 결과를 기록합니다. 실제 헤드유닛의 바인드 마운트와 무선 세션은 별도 실차 확인 대상입니다. |
| **패키지 메타·셸·ZIP** | `validate_nemesis_meta`, `check_livepatch_scripts`, `settings_contract` | [필수 목록](../../tests/core/cp_history_required.txt)과 해당 ZIP의 엄격 실행 영수증을 대조합니다. 총 건수와 결과는 후보별로 기록합니다. |

---

## 4. 포팅 작업 회귀 절차 (새 한국형 Gen5W 차종)

1. **대조 입력 2종 고정:** 수정할 정책의 기존 경로를 타는 입력 1개와 반대 분기를 타는 입력 1개를 먼저 선택합니다(예: 레거시 차선 추천 소실 입력 vs 방향별 추천 명시 입력). 변경 전후 결과를 기록합니다.
2. **정책 수정 및 DEX 왕복 확인:** 공통 Java 정책을 수정하고 L1/L2 호스트 시험을 통과시킨 뒤, 차종 어댑터까지 수정했다면 `toolchain/managed/build.py`로 DEX035를 빌드해 단위 검증합니다.
3. **순정 22개 지문 대조 및 네이티브 등록.** [차종 포팅 절차](../PORTING_KO.md)에 따라 대상별 순정 입력을 대조합니다. 새로운 프로필에서 네이티브 5종의 출력은 `vehicle_port.py qualify-native`로 확인합니다. 호환되지 않는 슬롯을 임의 승인하지 않습니다.
4. **패키지 멤버와 셸 감사.** 동일 조건의 두 출력 지문을 대조합니다. 외부 설치 ZIP은 3멤버이고 내부 멤버는 대상과 조립 방식에 따라 다릅니다. `BUILD_RECEIPT.json`과 실제 멤버 지문을 대조하고 트램펄린 9개를 검사합니다.
5. **정차 → 주행 순차 실차 확인:** 로컬 펌웨어에서 서비스 서명·단위·좌석 사양을 확인한 뒤 아래 6절의 실차 시험 프로토콜을 수행합니다.

---

## 5. 정직한 검증 경계와 알려진 잔여 한계

공개 저장소와 기준 릴리스(`0.9.5-r5`)의 검증 결과에는 다음 명확한 경계가 남아 있으며, 이를 숨기거나 통과로 합산하지 않습니다.

1. **동종 프로토콜 듀얼폰 전환 세부 시험 (`sametype33`: `31/33` 일치):**
   - 기준 릴리스의 전체 전환 호스트 회귀 중 같은 프로토콜 휴대전화 2대(AA↔AA 또는 CP↔CP)를 다루는 33개 세부 사례에서 **31개가 기대 결과와 일치**했고, 다음 **2개 경계 사례**가 잔여 항목으로 기록되어 있습니다.
     - **`AA-3`:** 제3의 Android Auto 휴대전화에서 뒤늦게 도착한 종료 통지가 전환 직후 경로에 개입하는 경계 사례.
     - **`CP-12`:** 현재 활성 CarPlay 기기를 식별할 수 없는 상태에서 기기 등록 해제(forget/unpair)가 발생하는 경계 사례.
   - 새 차종이나 전환 로직을 수정할 때는 [차량 연결 확인표](../CONNECTION_CHECK_KO.md)에 해당 조합의 시험 여부(또는 `미시험`)를 명시합니다.
2. **차종별 실차 확인 범위 분리 및 네이티브 잔여 추적 항목:**
   - 구형 미수정 결함 CarPlay 차선 네이티브 델타(SHA-256 `a3e880b064627b9b31656a9a0daa8829c80e3be04880103ce8adc50bf60eb5b3`)는 `tools/vehicle_port.py:require_reviewed_delta()`가 재바인딩을 코드 차원에서 영구 차단합니다.
   - 당시 `0.9.5-r5`에서 `[patch.2]` `libiap2session.so`는 `danpung.iap2_theme_climate_pair_r5`(`out_md5=a2a52f9d`, `pkg_delta=null`, `native_recipe="iap2-session"`, 상위/하위 TLV 경계 검증 `dp_validate_lane_guidance` 및 테마·공조 쌍 승인 통합)를 유지하고, `[patch.3]` `libCarPlayCore.so`는 **`danpung.cp_screen_link_095r5`**(`out_md5=c5872401`, 무선 CarPlay 화면 이어읽기 유예 `0.6초`·`cp.link.*` 진단·안내음 보정·CarPlay 공조 요소 편집 통합)로 갱신되어 `bin/lp-native-porter`로 배포됩니다. 당시 설치본의 검증 이력은 [변경 기록 보관함](../changelogs/README.md)에 있습니다.
   - **국내형 아이오닉 5(`NEEV`) 실차 현황 — `0.9.5-r5` 정차 확인·주행 대기 및 `2026-12-01` `0.9.4-r5` 기준 기록:** 당시 **`0.9.5-r5`**는 국내형 아이오닉 5(`NEEV`) 정차 상태에서 설치·무결성·진단 확인을 완료했으며 주행 시험(무선 CarPlay 화면 이어읽기 유예·`cp.link.*`·안내음 자동 보정·`media_auto_popup` 포함)이 대기 중입니다. 직전 기준 기록인 **2026-12-01 국내형 아이오닉 5(`NEEV`) `0.9.4-r5`** 정차·주행 실차에서는 LivePatch `status=ok`, `13/13` 마운트, 권한 팜 `4/4`, 코덱 검사 Utils/Opus `0/0`, 프로세스 크래시·FD 소진 `0`건, 무선 CarPlay 2세션 연결·테마/공조 승인, 우회전 근접 막대 출력 및 계기판 서비스 읽기가 확인되었습니다(후속 추적 항목: 상세 로그 AP명 마스킹 보강, 일시적 `0 m` 출력 후 복귀, 물리 HUD 매 프레임·통화 음질 단독 판정, `0x5204` 차선 Parcel 왕복 단독 검증 및 수준 ④ 추가 확인).
   - **그 외 모든 차종 실차 미검증(수준 ①·② 완료, ③·④ 대기):** 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`)만 수행했으며, 현대 캐스퍼(`AX1`), 투싼 하이브리드(`NX4`), 아이오닉 6(`CEEV`), 구형 EV6 스텁 타깃 및 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계이며 실차 테스트가 필요합니다([네이티브 변경 근거](modifications/native-config-and-runtime.md)).

---

## 6. 정차 및 주행 실차 시험 프로토콜

새 포팅 빌드 또는 기능 수정본을 차량에 적용할 때는 반드시 **정차(P단) 검증을 먼저 완료한 뒤** 안전한 주행 시험으로 넘어갑니다. 상세 기록 양식은 [차량 연결 확인표](../CONNECTION_CHECK_KO.md)를 사용합니다.

### 6.1 정차(P단) 필수 점검 (1단계)

1. **LivePatch 무결성** · r5 Native의 기본 구성에서 [단풍 앱의 진단 화면](../USER_GUIDE_KO.md)을 열고 `status=ok`, `wrapper=1`, `safe=0`, `mounted=13/13`, `farmed=8/8`과 전체 `21/21` 적용을 확인합니다. `nemesis.history`에서 최근 설치 결과도 확인합니다. 호환 모드 등 구성이 다른 경우 해당 설치본의 전체 대상 수를 함께 기록합니다.
2. **무선 백엔드 · 네트워크 충돌 · 상시 진단:** `[진단] → [상태]`에서 `wifi.backend`(`builtin`/`usb-wlan0`/`grt`/`external-usb`), `wifi.eth_clash=0`, `service.logd`·`service.grt`·`service.native` 정상 여부, `native.install`(`utils:0`, `opus:0`), `cp.link.*`/`cp.link.prev.*`, 최근 2세션 CarPlay 좌석 통지(`cp.seats.*`), `navaudio` 협상·버퍼 요약 확인.
3. **단일 기기 연결 & 양방향 전환:** A(AA) 최초 페어링·재접속, B(CP) 최초 연결·재접속, `AA → CP` 및 `CP → AA` 첫 탭 성공률, 전환 도중 취소, 음악 자동 재생 및 통화 후 오디오 복귀 확인.
4. **공조·시트·프리셋·물리 버튼 대조:** `6.1` + AA 공조 ON/OFF, `240`/`216`/`200`/`180`/`160` DPI 변화, 외기 온도 기준 좌석 열선/통풍 표시(2단/3단 좌석별 상한), AA·CarPlay 공조 요소 편집(`cc.layout`/`cpcc.layout`) 및 내 프리셋 `1..3` 저장·적용·CarPlay 앞좌석 통풍 실측 단계 표시, 물리 버튼과 프로젝션 화면 간 동시 조작 동기화, 내기순환 해제(외기 유입) 실제 동작 확인.
5. **안전 모드 & 복구 검증:** `[진단] → [안전 모드 전환 (순정 부팅)]` 후 순정 부팅 확인 → `[안전 모드 해제 (단풍 복귀)]`로 정상 복귀 확인. (비상 USB 검증이 필요한 경우 별도 FAT32 USB에 `Danpung_SafeMode_On_USB.zip` 단독 실행 후, 이미 안전 모드일 때 무한 재부팅하지 않고 종료되는지 확인.)

### 6.2 주행 시험 점검 (2단계 — 정차 통과 후)

1. **계기판/HUD 길안내 · 근접 AR · 미디어 팝업:** 주 회전 화살표·실제 거리·`거리 표시 순정처럼` 반올림 분리, `350 m` 고정 및 속도 연동 AR 진입 시점, 근접 안내 세로 막대(`100..0`) 감소, 순정 과속/단속 경고 시 순정 막대 우선, 경로 종료·CarPlay 회전 해제 후 늦은 경로 갱신 미출현 및 잔여 회전·차선 깨끗한 지움, `media_auto_popup`(물리 버튼·직접 전환·이전 곡 실제 되감기 1회 팝업 vs 자동 곡 전환) 확인.
2. **무선 화면·오디오 및 장시간 안정성:** 같은 곡에서 AA 오디오 버퍼 `[기본]` vs `[크게]` 끊김·반응성 비교, 무선 CarPlay 화면 끊김 시 `cp.link.*` 유예(`grace_try`/`grace_ok`) 및 안내음(`navaudio`) 끊김·음량 노브 종류 확인, 30분 이상 연속 운행 후 공조 조회 응답과 기기 전환 생존 여부 확인.
3. **증상 기록 및 USB 저장** — 정차 후 **기록 → USB 저장**을 실행해 `DANPUNG-LOG-<번호>.zip`의 `REPORT.txt`에서 `RESULT`와 `recording_result`를 확인합니다. `PARTIAL`이면 빠진 구간을 구분합니다. 저장 후 ZIP 전체의 확인 결과와 ZIP 안의 보고서를 구분하세요. [수집·확인 방법](manager-operations.md#34-usb-로그-zip-만들기와-검증) · [이슈 제보 방법](../ISSUE_REPORT_KO.md)
