# 공개본의 재현·검증 범위와 한계

## 출고본과 개발 체크아웃 구분

[단풍 0.9.8-r11](CHANGELOG_KO.md)은 패키지 `0.9.8.11`, 관리 앱 `versionCode=48`, DCore `098r11`, 런타임 `danpung-0.9.8-r11 lanes-v35`로 구분합니다. [기술 변경 내역](changelogs/0.9.8-r11_DETAILS_KO.md)에서 이전 공개판과 비교할 수 있습니다.

| 수준 | 확인할 수 있는 내용 | 판정할 때 필요한 정보 |
|---|---|---|
| ① 호스트·QEMU | 빌드, 코드 검사, 회귀 시험, ARM 실행 결과 | 운영체제·도구 버전과 실행 명령, 통과·실패·미실행 내역 |
| ② 순정 파일 복원 | 특정 프로필에서 설치할 파일을 구성할 수 있는지 | 차종·펌웨어, 순정 지문, 설치 ZIP별 복원 결과 |
| ③ 정차 | 차량에서 실제 설치·부팅·연결·기기 전환·공조가 동작하는지 | 설치한 ZIP, 차종, 펌웨어, 휴대전화·앱, 연결 방식과 관찰 결과 |
| ④ 주행 | 실제 길안내와 계기판·HUD 표시, 장시간 연결 안정성 | 시험본, 사용 환경, 주행 시간과 관찰하지 못한 항목 |

**아이오닉 5 V040 시험본**(`0.9.8-r11`)으로 주행할 때 CarPlay에서 네이버 지도의 추천 차로가 계기판·HUD와 다르게 보이는 경우가 있었습니다. 정식 Fast와 Universal의 정차·주행 결과는 별도 확인이 필요합니다. 다른 차량에서 [같은 증상을 제보](ISSUE_REPORT_KO.md)할 때도 중앙 화면, 계기판, HUD를 구분해 주세요.

작업 시작 시 `git rev-parse HEAD`와 [패키지 버전](../tools/package_format.py), [관리 앱 영수증](../toolchain/manager/release.json), [바이너리 핀](../packaging/binary-pins.json)을 확인합니다. 패스트 시험본은 [정식 프로필 참조](../packaging/reference.sha256)와 [포터 핀](../profiles/hyundai/neev/kor/260902/porter-pins.json)을 유지한 채 개발 버전이 앞설 수 있습니다. 새 후보의 회귀 범위는 [현재 필수 목록](../tests/core/cp_history_required.txt)과 해당 ZIP의 새 실행 결과로 판정합니다.

[OS별 실행 절차](BUILD_HOSTS_KO.md)에 따라 Windows에서는 JAR·DEX·패스트 조립부터 진행합니다. Windows 정적 검사에서 `qemu_arm_verified=false`이면 ARM 실행 결과가 없습니다. Linux x86-64 또는 WSL2에서 QEMU, `mksh -n`, 엄격 회귀와 정식 체인을 확인합니다. macOS에서 로컬로 실행한 검사는 호스트·아키텍처를 명시하고, Linux가 필요한 항목은 인계합니다.

**검증 결과는 따로 기록합니다.** [운영 점검](../tools/workflow_preflight.py)의 `PASS`와 `SKIP` 수, 변경 영역별 시험, 설치 ZIP별 엄격 회귀 및 실제 차량 확인은 각각 별도입니다. `--verify-receipt`는 저장된 영수증과 현재 입력의 일치를 검사합니다. 회귀를 새로 실행한 횟수에 포함하지 않습니다. 아래 개별 Android 도구 예시는 셸에서 `DANPUNG_ANDROID_JAR`를 API 18 JAR로, `work`를 쓰기 가능한 임시 작업 디렉터리로 지정한 상태를 가정합니다.

설치 ZIP의 `BUILD_RECEIPT.json`에서 `build_tier`, `package_variant`, 대상 프로필과 `payload_sha256`을 확인하세요. 파일 전체의 SHA-256은 [릴리스 태그와 SHA256SUMS](PUBLIC_RELEASE_KO.md)로 대조합니다. 동일 버전의 실차 시험본(`fast-test`)과 정식 패키지(`official-release`)는 기본 설정과 설치 범위가 다를 수 있습니다.

[기능 변경 후 상세 검증 가이드](technical/verification.md) · [차량 연결 확인표](CONNECTION_CHECK_KO.md) · [호스트 빌드와 검사](../tools/호스트검사.md) · [개발 환경과 바이너리 재현](../toolchain/README.md) · [차종 포팅 실습](PORTING_KO.md) · [네이티브 변경 근거](technical/modifications/native-config-and-runtime.md)

---

## 1. 수준 ①·② 호스트와 펌웨어 복원 검증 기준

### 1.1 호스트 검사와 누적 회귀

| 검증 대상 | 검사 방법 | 판정 기준 |
|---|---|---|
| 핵심 JAR와 호스트 시험 | 같은 JDK에서 `python -B tools/build.py --jar-only`를 두 번 실행하고 [호스트 검사](../tools/호스트검사.md) 수행 | 반복 빌드 지문, 순수 JVM 시험 결과와 API 18 JAR가 필요한 시험의 실행 여부를 구분합니다. |
| 길안내·차로 | 휴대전화 메시지 재생 및 복원한 코드 대조 | Android Auto 원문에 차로 정보가 있는지, CarPlay에서 여러 추천 차로가 유지되는지, 회전 종료 후 안내가 지워지는지 각각 확인합니다. |
| 무선 연결·기기 전환 | [연결 사례별 대조](technical/connection-fixes.md)와 [접속 회귀](CONNECTION_CHECK_KO.md) | 신규 페어링, AA ↔ CarPlay 전환, 오디오 복귀와 무선 연결 안정화 설정을 분리해 검사합니다. |
| 관리 앱·공조·화면 | 관리 앱 호스트 시험, API 18 컴파일과 설정 계약 검사 | 일반·개발 모드별 항목, 공통 화면 테마, 공조 장착 여부와 현재 상태, 쓰기 가능 여부를 구분합니다. |
| 무선 연결 안정화 | `cp_stability`와 `persist.danpung.cp.stab`, [차량 식별 조건](../src/d-native/crates/d-common/src/lib.rs) 대조 | 기본값 `on`, `off` 선택 후 재부팅·개발 모드 해제·업데이트 시 유지, 기본값 복원·설정 삭제 시 초기화를 구분해 검사합니다. |
| 설정 보존과 제거 | [설치](../src/d-native/crates/d-core/src/hooks/install.rs)와 [제거](../src/d-native/crates/d-core/src/hooks/uninstall.rs) 경로 | 공개 설정 24개와 은퇴·별칭을 포함한 정리 대상 44개를 대조합니다. 업데이트와 단독 제거를 구분하고 제거 후 시스템 속성 정리, `settings.conf` 보존, 재설치 후 사용자 값 복원을 각각 확인합니다. |
| 기록·진단 | [DCore 수집기](../src/d-native/crates/d-core/src/ctl/collect.rs)와 ZIP 작성 시험 | 저장 지점, 중복 파일명, 복사·검증 실패 시 처리와 `RESULT=PARTIAL`을 확인합니다. 실제 USB 및 차량에서의 동작은 별도로 확인합니다. |
| 운영 점검 | [사전·사후 검사기](../tools/workflow_preflight.py)와 `tests/porting` | 패키지·프로필·핀·티어·작업 트리 상태를 확인합니다. 입력이 없어 생략한 항목을 따로 적습니다. |
| 누적 CarPlay 회귀 | [설치 ZIP과 원장 지정](CONNECTION_CHECK_KO.md) 후 `--strict-all-engines --jobs auto` 실행 | Fast와 Universal 각각 필수·전체 시험 수를 해당 실행의 영수증에서 읽습니다. 실패·누락·건너뜀·결속 위반·추적 오류는 모두 0건이어야 합니다. |
| 외부 연동 | `python -B integrations/hmg-api/verify.py`와 `python -B integrations/jmk-style/test_capabilities.py` | 훅 맵과 기능 선언 예제의 일관성을 확인합니다. |

### 1.2 순정 파일 복원과 설치 ZIP 검사

국내형 [Gen5W V039·V040](../README.md#지원-차량)의 **복원 기준**은 V039의 NEEV·AX1·NX4·CEEV와 V040의 NEEV·AX1·NX4입니다. 이 7개 조합을 [Fast 등록표](INSTALL_AND_SAFEMODE_KO.md#23-지원-차량-안내)와 대조합니다. 등록되지 않은 Universal 호환 후보의 설치 결과는 따로 기록합니다.

| 검증 대상 | 입력 및 실행 경로 | 확인 기준 및 핀 위치 | 관찰 경계 |
|---|---|---|---|
| 순정 파일과 복원 결과 | [차종별 프로필](../profiles/hyundai)마다 순정 파일 지문을 확인 | 관리 DEX 7개와 네이티브 5개를 프로필별로 대조하고 Dalvik 검사 위반이 없는지 확인 | 등록된 순정 입력에 한정 |
| Fast와 Universal | [선택자와 패키지 계약](../tools/package_format.py), [설치 전 검사](../src/d-native/crates/d-core/src/hooks/pre.rs), [세대별 팩 선택](../src/d-native/crates/d-core/src/hooks/porter.rs) | Fast는 정확한 24개 펌웨어 표기와 활성 모델을 확인합니다. Universal은 V039 명시값 14개와 두 세대 패턴으로 후보를 선별하고 해당 세대의 28파일을 선택합니다. | V040 호환 후보도 V040 팩을 사용합니다. V041 이상과 해외형은 제외합니다. |
| 관리 앱 | `PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/manager/build.py verify --android-jar "$DANPUNG_ANDROID_JAR"` | [관리 앱 영수증](../toolchain/manager/release.json)과 [바이너리 핀](../packaging/binary-pins.json), APK 본문·Dalvik 검사 결과 | 앱 실행·조작은 정차 시험에서 확인 |
| **런타임 DEX 도우미 3종** | `PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/components/build.py all --android-jar "$DANPUNG_ANDROID_JAR" --output "$work/components-check" --check-release` (새 출력 경로) | `dp-manager/DClimateBinder.jar`, `dp-usbwifi/provider.jar`, `dp-manager/pattern.jar`와 [바이너리 핀](../packaging/binary-pins.json) 대조 | 독립 빌드 바이트 재현 (무선·공조·계기판 실차 동작 별도) |
| D-네이티브 | Linux x86-64 또는 WSL2에서 `PYTHONDONTWRITEBYTECODE=1 python3 -I -B tools/build-d-native.py --verify`와 ARM QEMU 실행 | [빌드 계약](../tools/d_native/contract.py)과 `DCore selftest` 결과를 대조 | Windows의 기존 산출물 재사용과 구분 |
| DEX와 JNI | 복원한 관리 DEX와 네이티브 라이브러리 | `RegisterNatives` 선언과 앱 클래스·메서드의 대응 확인 | 복원 코드와 ABI |
| **정적 ARM 실행기** | [설정·감사 실행기](../src/kr-livepatch/prebuilt/lp-danpung-manifest.json) · [네이티브 포터](../src/kr-livepatch/prebuilt/native-porter/manifest.json) | 릴리스별 템플릿과 패키지에 각인한 `DANPUNG_LP_MANIFEST_V2` 매니페스트 확인 | 실행기와 조립 입력 |
| 설치 USB | `NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json` | 위 세 파일만 포함하는지, 티어와 [정식 설정 기본값](../packaging/runtime/files/settings-default.conf)이 일치하는지 확인 | 공용 안전 모드와 순정 추출 USB는 [별도 지문](../artifacts/usb/SHA256SUMS)으로 검증 |

---

## 2. 이전 검증 기록을 읽을 때

[이전 공개판 0.9.7-r6](changelogs/0.9.7-r6_DETAILS_KO.md)의 Fast·Universal은 각각 필수 148건, 전체 261건을 통과했습니다. 이 수치는 해당 버전의 호스트 검사와 순정 복원 기록에 속합니다. `0.9.8-r11`을 검증할 때는 [현재 필수 목록](../tests/core/cp_history_required.txt)과 ZIP별 새 영수증을 사용합니다.

- 과거 국내형 아이오닉 5의 `0.9.5-r5` 정차 설치·무결성 기록과 `0.9.4-r5` 실차 기록은 해당 시험 버전에만 적용합니다. [이전 변경 기록](changelogs/README.md)에서 비교하세요.
- 과거 동종 기기 전환 세부 시험(`sametype33`)은 33건 중 31건이 통과했습니다. 당시 남은 제3의 Android Auto 휴대전화의 지연 종료 통지(`AA-3`)와 미식별 CarPlay 기기 등록 해제(`CP-12`)는 이번 버전의 결과와 구분합니다.
- 구형 미수정 결함 `libiap2session.so` 델타(`a3e880b0…`)는 `tools/vehicle_port.py`의 `HELD_DELTAS` 차단 목록으로 계속 거절됩니다.
- `[patch.2]`는 `bin/lp-native-porter`의 `iap2-session` 레시피로 조립하며(설치 ZIP의 네이티브 `.lpd` 0개), 차종별 `libiap2session.so` 출력 `out_md5`·`output_sha256` 지문은 각 프로필에서 고정·대조합니다. [프로필 출력 지문](../profiles/hyundai/neev/kor/260902/profile.json) · [TLV 경계 검사와 네이티브 변경 근거](technical/modifications/native-config-and-runtime.md)

---

## 3. 호스트 검증으로 대체할 수 없는 차량 확인 범위

아래 항목은 위 1절의 모든 PC 검사가 통과하더라도 **대상 차종·대상 펌웨어의 실제 헤드유닛에서 별도로 확인**해야만 실차 검증 판정을 내릴 수 있습니다.

- **설치와 복구**를 확인합니다. Fast와 Universal 각각 설치·재부팅 후 LivePatch 마운트·팜·무결성, 안전 모드 전환과 복귀, 제거 후 상태를 확인합니다. NEMESIS가 USB를 처리할 수 없는 경우에는 [복구 한계](INSTALL_AND_SAFEMODE_KO.md#74-복구-한계-필수-숙지)를 적용합니다.
- **무선 연결과 오디오**를 확인합니다. 내장·USB Wi-Fi, 첫 페어링, 단독 재접속, AA ↔ CarPlay 기기 전환, 음악·통화·길안내, 장시간 연결과 재부팅 후 동작을 각각 기록합니다. 차량과 펌웨어를 인식한 등록 조합에서는 일반·개발 모드 모두 **무선 연결 안정화**의 기본 켜짐과 다음 무선 CarPlay 연결에서의 적용을 확인합니다. 공조·테마 설정을 따로 기록합니다.
- **길안내·화면·공조**를 확인합니다. 휴대전화에서 보낸 차로와 회전 정보, 지도 화면, 계기판, HUD를 구분합니다. 화면 크기별 표시·터치, 주야간 전환, 공조 장착 사양과 실제 조작 결과, 시트 열선·통풍과 물리 버튼 동기화도 별도로 확인합니다.

실제 차량 확인 절차와 결과 기록 형식은 [차량 연결 확인표](CONNECTION_CHECK_KO.md)와 [기능 변경 후 상세 검증 가이드 §6](technical/verification.md#6-정차-및-주행-실차-시험-프로토콜)을 따르세요.
