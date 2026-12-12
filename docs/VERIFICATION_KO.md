# 공개본의 재현·검증 범위와 한계

## 출고본과 개발 체크아웃 구분

아래 수치는 [`0.9.7-r6` 정식 릴리스](CHANGELOG_KO.md)의 기록입니다. 패키지 `0.9.7.6`, 관리 앱 `versionCode=36`, DCore `097r6`, 차선 런타임 `danpung-0.9.7-r6 lanes-v35`에 해당합니다. 직전 정식판은 `0.9.7-r4`이고 `0.9.7-r5`는 NEEV V040 전용 시험판입니다.

작업 시작 시 `git rev-parse HEAD`와 [패키지 버전](../tools/package_format.py), [관리 앱 영수증](../toolchain/manager/release.json), [바이너리 핀](../packaging/binary-pins.json)을 확인합니다. 패스트 시험본은 [정식 프로필 참조](../packaging/reference.sha256)와 [포터 핀](../profiles/hyundai/neev/kor/260902/porter-pins.json)을 유지한 채 개발 버전이 앞설 수 있습니다. 새 후보의 회귀 범위는 [현재 필수 목록](../tests/core/cp_history_required.txt)과 해당 ZIP의 새 실행 결과로 판정합니다.

[OS별 실행 절차](BUILD_HOSTS_KO.md)에 따라 Windows에서는 JAR·DEX·패스트 조립부터 진행합니다. Windows 정적 검사에서 `qemu_arm_verified=false`이면 ARM 실행 결과가 없습니다. Linux x86-64 또는 WSL2에서 QEMU, `mksh -n`, 엄격 회귀와 정식 체인을 확인합니다. macOS에서 로컬로 실행한 검사는 호스트·아키텍처를 명시하고, Linux가 필요한 항목은 인계합니다.

**검증 결과는 따로 기록합니다.** [운영 점검](../tools/workflow_preflight.py)의 `PASS`와 `SKIP` 수, 변경 영역별 시험, 설치 ZIP별 엄격 회귀 및 실제 차량 확인은 각각 별도입니다. `--verify-receipt`는 저장된 영수증과 현재 입력의 일치를 검사합니다. 회귀를 새로 실행한 횟수에 포함하지 않습니다. 아래 개별 Android 도구 예시는 셸에서 `DANPUNG_ANDROID_JAR`를 API 18 JAR로, `work`를 쓰기 가능한 임시 작업 디렉터리로 지정한 상태를 가정합니다.

> 정식 `0.9.7-r6` 출고 패키지의 검증은 수준 ①(호스트·QEMU)과 수준 ②(7개 프로필 순정 지문·복원) 기준이며, 전 차종의 수준 ③ 정차 및 수준 ④ 주행 실차 시험(8시간 `tee --shadow` 포함)은 대기 중입니다.

관련 문서: [기능 변경 후 상세 검증 가이드](technical/verification.md) · [차량 연결 확인표](CONNECTION_CHECK_KO.md) · [호스트 빌드와 검사](../tools/호스트검사.md) · [개발 환경과 바이너리 재현](../toolchain/README.md) · [차종 포팅 실습](PORTING_KO.md) · [네이티브 변경 근거](technical/modifications/native-config-and-runtime.md)

---

## 1. 수준 ①·② 호스트 · 펌웨어 복원 검증 기준 (`0.9.7-r4` 계승 및 `0.9.7-r6` 확장)

### 1.1 핵심 소스 · 호스트 시험 · 연동 계약 (Android SDK 없음 / API 18 선택)

| 검증 대상 | 입력 및 실행 경로 | 검증 범위 및 기준 | 관찰 경계 |
|---|---|---|---|
| **핵심 호스트 JAR 결정론** | `python -B tools/build.py --jar-only` (동일 JDK에서 2회 생성) | `build/danpung-core.jar` 2회 바이트 단위 일치 (멤버 순서·타임스탬프·권한 고정) | PC JVM 컴파일·패키징 결정론 |
| **AA 내비 메시지 · 스티어링 키 · 레거시 차선** | `tools/check.py` → `NavigationMessageTest`, `HostPhoneKeyTest`, `HostLegacyLanesTest` | AA `0x8006/0x8007` 상태·위치·차선 조립 및 형식·크기 상한 거절, 동일 리스너 500 ms 전화 키 정책, 레거시 차선 프레임 변환 전 항목 통과 (`0.9.7-r3` 기준 각각 285/285 · 14/14 · 43/43 통과 계승) | 합성 AA 바이트·키 이벤트 → Java 스냅숏 |
| **CarPlay 표준 TBT·AR · `cp39` 양자화 잔류 정리** | `tools/check.py` → `HostCpStandardTest` · `tests/core/test_route_silence.py` | `DanpungLane.BUILD="danpung-0.9.7-r6 lanes-v35"`, CP 상세차선 거리 라벨 원천 차단·`item 10` 파생 TBT·`0x5201`/`0x5202` 봉투 시각 게이트·잔류 회전 정리 및 **`DanpungCpStandard.finePassage()` 3패킷 양자화 통과(`3154 → 3100 → 3090`, `cp39`)**, `#101` 지연 `0x5202`, `DanpungAaSide` 12.3"/10.25"/8" 캐스퍼 `1280×720` 확장·`1920×1080` 풀스크린 + 실측 `SurfaceView` 터치 스케일링 | 합성 CP 경로·회전 및 AA 화면 기하 |
| **미디어 곡 전환 · 외부 USB Wi-Fi · 신규 페어링 전환** | `tools/check.py` → `MediaPopupTest`, `ProviderCoreTest` · `tests/core/test_cp_lifecycle_history.py` | 자동 곡 전환 억제·빈 제목·되감기 팝업·`tp_*` 숫자 텔레메트리, 3-Class USB Wi-Fi 안정화·3초 리스·클라이언트 모드 거절, **AA 활성 중 신규 페어링(`BOND_BONDING → BOND_BONDED`) iPhone 1회(90초) 자동 전환(`SwitchCore.freshTakeover`, 본딩 예외·역순 도착 처리)** | 합성 미디어·대역·전환 이벤트 |
| **CarPlay 외관(`setting=1`) · 3채널 주/야간 · 무손실 계측** | `tools/check.py` · [`d-danpung-cp`](../src/d-native/crates/d-danpung-cp) / `third_party/diplay-derived` Rust 단위 시험 | 이진 plist·OPACK·인증 암호문 왕복, `cp_scale`·`cp_dock`·`cp_fps`·`cp_nav_db` 계약(`cp_vehicle` 은퇴), **`/info`(`nightMode`·`ui/mapAppearanceMode`) · `TccCarPlay_SetNightMode` · `UpdateUIAppearance(target=0..3)` 3채널 주/야간 동기화 및 `IVideoSetupService` 조도 초기 폴백**, `cpdim`·`cpinfo_appear`·`cpnight_tx`·`cpappear`·`cpuisync`/`cptheme_neg` 무손실(`tier0`) 진단 레코드 | 순수 직렬화·암호·표시 코어 및 호스트 재생 |
| **공조 Fail-Closed · 독립 `DClimateBinder` · 이중 시트 백엔드** | `tools/check.py --android-jar .../android-18/android.jar` · `tests/climate/{test_dcore_climate,test_cp_catalog,test_climate_detected_shell}.py` | **`DCore climate` + 독립 `DClimateBinder`(`dp-manager/DClimateBinder.jar`, 비공개 `socketpair` `DCB1`, `HKMC_DiPO` 및 `DCarPlay.off` 퓨즈 독립 · `WrapperInit` 계보 인증 · `WrapperMonitor` 타임아웃 내성 · JAR 루트 소유권/권한 검증 · 콜드부트 `backend=none` 디바운스 재탐색 · `climbridge v=1`)**, `USM`·`BCM+VR` 이중 시트 백엔드(`climprobe v=1`), `AaClimateRailTest`·`DipoBinderPortTest`·`CarPlayPolicyTest`·`WirelessSwitchRegressionTest` 통과 | API 18 선언 + `DCore` 공조 서버 + 합성 DATC/USM/BCM/VR/PP (차량 명령 미송신) |
| **누적 CarPlay 회귀 및 영수증 재결속** | [설치 ZIP·원장 지정](CONNECTION_CHECK_KO.md) 후 `--strict-all-engines --jobs auto` · `--verify-receipt` | 정식 Fast·Universal 설치 ZIP 각각 **필수 148/148 (`cp01..cp39`, `f01..f12`) · 전체 261/261** 통과, 누락·건너뜀·실패·산출물 결속 위반 0건, Fail-Closed `payload_sha256`·소스·백엔드·원장 재결속 검증 | 패키지별 호스트 재생 및 영수증 대조 |
| **차종 프로필·패키지·포터·Dalvik·프리/포스트플라이트** | `tools/workflow_preflight.py` · `tests/porting/*.py` | 8대 프리/포스트플라이트 점검(`git_clean`, `no_pyc`, `text_hygiene`, `commit_attribution`, `tier_scope_guard`, `pins_consistency`, `archive_contract`, `private_vault_hygiene`), `Fast`/`Universal`/`--neev040-fast-test`/`--neev-fast-test`/`--neev-ax1-fast-test` 및 `outer_sources=0`(3멤버)·`tier=official-release` vs `tier=fast-test` 기본값 분리, D-native·포터 생성기 소스 해시 기반 캐시 무효화, `dalvik_verify` `violations=0`, `porter` 순정 옵코드 0바이트 감사 | 합성 파일 + 7개 프로필 + `vehicle_port.py`/`porter`/Rust 포터 CLI |
| **관리 앱 KitKat Drawable · `DCore` 제어/수집/무결성** | `tests/climate/{test_aa_climate_manager,test_cp_climate_manager,test_manager_kitkat_drawables}.py` · `tests/core/{test_dpctl_parity,test_dlogd_parity}.py` | KitKat `LayerDrawable` 0건 및 6개 커스텀 `Drawable` `ConstantState`, `DCore ctl`·`DCore logd`(기본+상세 상시, `hostapd`/`wpa_supplicant` 버킷 분리, `_` 구분 MAC 마스킹), **USB 분리 수집(`flush()` 직후 쓰기 FD 닫기·냉간 재검증 `reverify=cold`·개발 모드에서도 AA 원시 `.bin` 제외·`COLLECT_PHASE_MS`/`USB_BLOCK_IO`/`collect-trace.txt`)**, `.odex`/`.apk` LivePatch 동거 패키지 감지(`integrity.rs`) | 관리 앱 순수 Java 정책 + KitKat Drawable 하니스 + `DCore` 제어/수집/무결성 계약 |
| **HMG-API · JMK 연동** | `integrations/hmg-api/tests/test_hook_map.py`, `integrations/jmk-style/test_capabilities.py`, `integrations/hmg-api/verify.py` | HMG-API 훅 맵 **`6/6`**, JMK 기능표 **`4/4`**, 관찰기 호스트 상태 시험 통과 | 차종별 계약 매핑·기능표·관찰기 선언 |

### 1.2 프로필 · 이중 패키지 · 지문 팩 · 델타 · 관리 코드 DEX · 바이너리 재현 (Linux x86-64 / WSL2 및 Windows 패스트빌드)

아래 표는 `0.9.7-r6` 정식 릴리스의 순정 입력과 고정 바이너리 검증 기준입니다. 직전 정식 `0.9.7-r4`와 `0.9.7-r3`의 봉인 지문은 각각 [r3 → r4 변경 기록](changelogs/0.9.7-r3_to_0.9.7-r4_KO.md)과 [r2 → r3 변경 기록](changelogs/0.9.7-r2_to_0.9.7-r3_KO.md)에 보존합니다.

| 검증 대상 | 입력 및 실행 경로 | 확인 기준 및 핀 위치 | 관찰 경계 |
|---|---|---|---|
| **공식 국내형 7개 프로필 (V039 4종 + V040 3종)** | `profiles/hyundai/{neev,ax1,nx4,ceev}/kor/260902/profile.json` 및 `{neev,ax1,nx4}/kor/261103/profile.json` | 각 프로필 순정 22파일 크기·MD5·SHA-256 일치(V040 빌드 입력 NEEV 66 · AX1 66 · NX4 67). 변조·타 파일 교체 시 즉시 거절 | 순정 파일 지문 대조 |
| **관리 코드·네이티브 복원** | 공식 7개 프로필 순정 입력 | **49개 관리 DEX** 복원(`dalvik_verify.py` `violations=0`, `porter serve` 세대별 28파일 대조) 및 **35개 네이티브 출력**(프로필별 5종) 확인 | ② 원본 지문과 패키지 복원 |
| **관리 앱 (`DanpungManager.apk`)** | `PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/manager/build.py verify --android-jar "$DANPUNG_ANDROID_JAR"` (API 18 + D8 + AAPT2) | 서명 제외 본문 7개 멤버 바이트 일치 + `dalvik_verify.py` `violations=0` (`versionCode=36`, `versionName=0.9.7-r6`). 고정 APK 지문은 [현행 APK 영수증](../toolchain/manager/release.json), [바이너리 핀](../packaging/binary-pins.json), [변경 기록](CHANGELOG_KO.md)에서 확인 | APK 출처·본문·KitKat Dalvik 접근성 재현 (차량 루트 호출 별도) |
| **런타임 DEX 도우미 3종** | `PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/components/build.py all --android-jar "$DANPUNG_ANDROID_JAR" --output "$work/components-check" --check-release` (새 출력 경로) | `dp-manager/DClimateBinder.jar`, `dp-usbwifi/provider.jar`, `dp-manager/pattern.jar`와 [바이너리 핀](../packaging/binary-pins.json) 대조 | 독립 빌드 바이트 재현 (무선·공조·계기판 실차 동작 별도) |
| **관리 코드 DEX035 포팅** | `toolchain/managed/example.py` (합성 계기판 + `DanpungLegacyLanes`/`DanpungPhoneFrame`) | `panel8.dex` / `panel4.dex` 빌드 후 Enjarify 실행 및 LPD1 델타 왕복 바이트 재현 | 관리 코드 조립·DEX 변환·델타 왕복 |
| **ARM 공조·테마** | 기준 프로필 `[patch.3]` `libCarPlayCore.so` 조립 출력 대조 | Micro-ABI v2 트램펄린 및 [기준 프로필 출력 지문](../profiles/hyundai/neev/kor/260902/profile.json) 일치 | OEM ELF의 패치 출력 |
| **D-네이티브 ELF 및 로그** | Linux x86-64·WSL2에서 `PYTHONDONTWRITEBYTECODE=1 python3 -I -B tools/build-d-native.py --verify` 및 ARMv7 QEMU `DCore selftest`. Windows `DANPUNG_NO_WSL=1`에서는 소스·웨이브·핀이 일치하는 기존 산출물만 재사용 | `DCore` `097r6` `G-ELF0..3,5,6` 통과, 기본·상세 상시 이중 필터(`DLogBasic`+`DLogDetail`) 및 `collect.rs` 분리 수집 단위 시험 통과 | ARM 실행 파일과 에뮬레이션 |
| **DEX와 JNI 일치** | 공식 7개 프로필 복원 49개 DEX | 49/49 DEX에서 DSO `DPJNI01`의 `RegisterNatives` 선언과 대상 앱의 클래스·메서드 1:1 대조 | 복원한 코드 및 네이티브 ABI |
| **정적 ARM 실행기** | [설정·감사 실행기](../src/kr-livepatch/prebuilt/lp-danpung-manifest.json) · [네이티브 포터](../src/kr-livepatch/prebuilt/native-porter/manifest.json) | 릴리스별 템플릿과 패키지에 각인한 `DANPUNG_LP_MANIFEST_V2` 매니페스트 확인 | 실행기와 조립 입력 |
| **출고·시험 설치 패키지** | `package_format.py`의 메타·설정·외부 아카이브 계약 | Fast(24선택자 `751 B`, 고유 LPD1 34델타), Universal(30선택자 `680 B`, V039·V040 두 세대 팩 56파일 중 해당 세대 28파일 원자 게시), 시험용 `--neev040-fast-test`(4선택자 · 7델타)·`--neev-fast-test`(8선택자 `251 B` · 14델타)·`--neev-ax1-fast-test`(16선택자 `503 B` · 28델타). 외부 멤버 3개(`outer_sources=0`). 공개/은퇴/정리 설정 계약 **23/19/43**, 정식 새 설치 기본값 S0(`dev=off`) vs 시험 빌드 개발 기본값 6종 분리 | ② 실제 설치 ZIP |

---

## 2. 직전 정식판과 `0.9.7-r6`의 검증 경계

직전 정식 출고본 `0.9.7-r4`의 봉인 기록은 [r3 → r4 변경 기록](changelogs/0.9.7-r3_to_0.9.7-r4_KO.md)에, 실차 기록을 보유한 마지막 공식 공개본 `0.9.6-r4`의 빌드·검증 수치는 [0.9.5-r5 → 0.9.6-r4 누적 기록](changelogs/0.9.5-r5_to_0.9.6-r4_KO.md)에 보존합니다. `0.9.7-r6`에서도 `auto`·`light`·`dark` 모두 기본 `appearanceSetting=User(1)`을 사용하고 `/info`(`nightMode`·`ui/mapAppearanceMode`)·`TccCarPlay_SetNightMode`·`UpdateUIAppearance(target=0..3)` 3채널 주/야간 동기화와 `IVideoSetupService` 조도 초기 폴백을 정렬하며, 연결 전에 저장한 `light`·`dark`는 차량 조도 미수신(`car=-1`) 상태에서도 세션 시작 즉시 송신합니다.

1. **실차 검증 범위 및 잔여 추적 항목:**
   - **정식 `0.9.7-r6` 출고 패키지(`Fast` · `Universal`):** 공식 7개 프로필(V039 4차종 + V040 `261103` 3차종) 및 기타 국내형 호환 차량 모두 수준 ③ 정차·수준 ④ 주행(8시간 `tee --shadow` 포함) 실차 시험이 대기 중입니다. (`0.9.7-r5`는 NEEV V040 단독 실차 패스트 시험본으로만 운용되었습니다.)
   - **과거 세대(`0.9.5-r5` · `0.9.4-r5`) 국내형 아이오닉 5(`NEEV`) 실차 기록(이력 보존, `0.9.7-r6` 실차 검증으로 대체 불가):** 이전 공식 세대인 `0.9.5-r5`에서는 `NEEV` 정차 설치·무결성·진단(수준 ③)을 확인했고, `2026-12-01` `0.9.4-r5`에서는 LivePatch `status=ok`, 마운트 `13/13`, 권한 팜 `4/4`, 코덱 검사 `Utils/Opus 0/0`, 무선 CarPlay 2세션 테마·공조 동시 승인 및 우회전 근접 막대를 관찰했습니다. 이후 `0.9.6-r2`/`r3` 주행 로그 부검 결과를 `0.9.6-r3`/`r4` 수정에 반영했습니다.
   - **그 외 모든 차종(캐스퍼 `AX1` · 투싼 하이브리드 `NX4` · 아이오닉 6 `CEEV` · 구형 EV6 · 기타 국내형 `>= V039` 및 V040 이상 미검증 펌웨어):** 정식 `0.9.7-r6` 실차 확인은 대기 중입니다. 공식 순정 입력은 V039 네 프로필과 V040 세 프로필입니다. 기타 국내형 차량은 추가 호환(`compat`) 조건을 검사합니다.
2. **동종 프로토콜 듀얼폰 전환 세부 시험 (`sametype33` `31/33`):**
   - 33개 세부 전환 사례 중 **31개 통과**, **`AA-3`**(제3의 Android Auto 전화에서 지연 도착한 종료 통지) 및 **`CP-12`**(현재 CarPlay 기기 미식별 상태의 등록 해제) **2건 잔여**.
3. **`[patch.2]` (`libiap2session.so`) 네이티브 경계 및 차단 목록:**
   - 구형 미수정 결함 `libiap2session.so` 델타(`a3e880b0…`)는 `tools/vehicle_port.py`의 `HELD_DELTAS` 차단 목록으로 계속 거절됩니다.
   - `[patch.2]`는 `bin/lp-native-porter`의 `iap2-session` 레시피로 조립하며(설치 ZIP의 네이티브 `.lpd` 0개), 차종별 `libiap2session.so` 출력 `out_md5`·`output_sha256` 지문은 각 프로필에서 고정·대조합니다. [프로필 출력 지문](../profiles/hyundai/neev/kor/260902/profile.json) · [TLV 경계 검사와 네이티브 변경 근거](technical/modifications/native-config-and-runtime.md)

---

## 3. 호스트 검증으로 대체할 수 없는 차량 확인 범위

아래 항목은 위 1절의 모든 PC 검사가 통과하더라도 **대상 차종·대상 펌웨어의 실제 헤드유닛에서 별도로 확인**해야만 실차 검증 판정을 내릴 수 있습니다.

- **`NEMESIS 1.17.2+` 이중 하이브리드 LivePatch 실장 (`Fast` · `Universal` 각각):** `[patch.1..4, 13]`(`bin/lp-native-porter`), `[patch.12]`(`bin/lp-danpung`), `[patch.5..11]`(`Fast` `engine=exec` 델타 `dexopt --preopt` 또는 `Universal` `engine=dex` 기기 내 `porter`+`dexopt`) 적용을 완료하고 **13개 바인드 마운트와 팜 파일 7개(권한 XML 4개와 네이티브 라이브러리 3개, `20/20`)**, `[service.1]` `dp-logd`(`DCore logd` 기본+상세 상시 이중 필터), `[service.2]` `dp-native-health`, `[service.3]` `dp-climate`(`DCore climate` + 독립 `DClimateBinder` 비공개 `socketpair` `DCB1` · `climbridge v=1` · `DAaBridge` `DCarPlay.off` 독립), `native.install=utils:0,opus:0` 및 `.odex`/`.apk` LivePatch 동거 패키지 감지를 확인해야 합니다. 또한 `DanpungManager.apk`(`versionCode=36`)의 KitKat 실기동·7탭 전환·공조 편집기·전원 첫 칸 안내(`ccPowerFirst`)·일반/개발 모드 분리(정식 출하 S0 기본값, 일반 모드 `CarPlay 공조 · 테마` 통합 스위치 및 `cp_scale`·`cp_nav_db`, 개발 모드 `개발용` 배지 아래 공조/테마 분리 S1 및 `cp_appearance`·`cp_dock`·`cp_fps`)·USB 분리 로그 수집(`REPORT.txt` `COLLECT_PHASE_MS`/`USB_BLOCK_IO`·`collect-trace.txt`·`reverify=cold`·AA 원시 `.bin` 제외)과 안전 모드 전환·복귀 및 비상 안전 모드 USB 실행을 검증해야 합니다.
- **무선 연결·전환·신규 페어링·외관 3채널·오디오·콜드부트:** 대상 차량의 내장 Wi-Fi 또는 USB Wi-Fi 동글과의 실제 5 GHz AP 협상과 **4차종 `Bluetooth` 정차 합격 기준**(Android 단독 · iPhone 단독 · `AA ↔ CP` 전환/재연결 전 구간 `com.android.bluetooth` 생존, `IllegalAccessError`/`VFY` `0`건, `J.b → J.p(2)` `CP → AA` 지연 해소, 스테일 AA 피어 fail-closed 유휴 확인, **AA 활성 중 신규 페어링 iPhone 1회 90초 자동 진입·인계 `SwitchCore.freshTakeover`**)을 확인해야 합니다. `#16` 오류 코드 `1..3` 필터와 `AutoCarPlay` 초기 무선 진입 `10.2 s` 첫 영상 대기·개입 취소, **CarPlay 외관 `setting=1` · `/info`/`TccCarPlay_SetNightMode`/`UpdateUIAppearance(target=0..3)` 3채널 주/야간 동기화 및 `IVideoSetupService` 조도 초기 폴백·`tier0` 계측(`cpdim`·`cpinfo_appear`·`cpnight_tx`·`cpappear`·`cpuisync`/`cptheme_neg`)**, U1 2통화 UUID 격리·`comp=5` 재구독도 실차 확인 대상입니다. 아울러 무선 CarPlay `1.5 s`(`1,500 ms`) 화면 이어읽기 유예와 `cp.link.*` 단절 요약, CarPlay 안내음 자동 보정·`cp_nav_db` 감쇄와 `navpcm` 계측, 통화·후진 카메라·화면 꺼짐 보호 하의 자동 진입·음악 재생 및 장시간 운행 생존을 검증해야 합니다.
- **계기판·HUD·독립 `DClimateBinder`·2상태 공조 탐지·소형 화면 및 타 차종(`AX1`/`NX4`/`CEEV`) 실차 연동:** 실제 계기판과 앞유리 HUD에서 회전 아이콘·차선 화살표·근접 AR 세로 막대 렌더링, **CarPlay `item 10` 생략 구간 첫 회전·근접 파생 TBT · `0x5201`/`0x5202` 봉투 시각 게이트 · CP 상세차선 거리 라벨 원천 차단 · 잔류 회전 정리(`clearOwnedTurnOutputs`) 및 `cp39` 양자화 반올림 보류 직후 정밀 거리 통과 소거(`finePassage()`)**, `#101` 정차 중 지연 `0x5202` 즉시 표출, U2 다음 트랙 빈 제목·일시 포커스 복귀 팝업 보존 및 `tp_hud_begin`/`tp_clu_begin` 기록을 확인해야 합니다. 공조 영역에서는 `DClimateBinder` 독립 기동·`WrapperInit` 계보 인증·콜드부트 `backend=none` 디바운스 재탐색·`탐지됨`/`미탐지` 2상태 탐지와 `danpung-cpc.detected` `v=2` 영속 캐시·`USM`/`BCM+VR` 이중 시트 백엔드(`climprobe v=1`, `climbridge v=1`), 물리 공조·좌석 열선/통풍·핸들 열선(`STEER_HEAT`) 실시간 동기화를 점검합니다. 또한 8인치 캐스퍼(`AX1`)의 `SurfaceView` `1280×720` 풀스크린 확장·`1920×1080`(`16:9`) 터치 좌표·`BCM+VR` 시트 제어·싱글존 `SYNC` 가드와 무선 CarPlay S1/S2 `5 mm` 물리 치수 보정(전체·분할 화면의 픽셀 수와 `viewArea` 보존) 및 투싼 하이브리드(`NX4`)·아이오닉 6(`CEEV`)의 정차·주행 실차 검증이 필요합니다.

실제 차량 확인 절차와 결과 기록 형식은 [차량 연결 확인표](CONNECTION_CHECK_KO.md)와 [기능 변경 후 상세 검증 가이드 §6](technical/verification.md#6-정차-및-주행-실차-시험-프로토콜)을 따르세요.
