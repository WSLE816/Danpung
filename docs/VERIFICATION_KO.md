# 공개본의 재현·검증 범위와 한계

## 출고본과 개발 체크아웃 구분

[단풍 1.0.5-r9](CHANGELOG_KO.md)의 정식 설치 파일은 **`Danpung_1.0.5-r9_Native_Install.zip` 한 개**입니다. NEMESIS 표시는 `1.0.5.9`, 관리 앱 `versionCode`는 `99`입니다. DCore의 [고정 빌드 라벨](../tools/d_native/build.py) `104r0`은 제품 버전과 무관합니다. 차선 기록의 머리줄에는 부팅 식별자가 들어갑니다. 같은 버전의 시험본과 정식판은 [설치 ZIP의 지문](PUBLIC_RELEASE_KO.md), `build_tier`, 제품 커밋으로 구분합니다.

| 수준 | 확인할 수 있는 내용 | 판정할 때 필요한 정보 |
|---|---|---|
| ① 호스트·QEMU | 빌드, 코드 검사, 회귀 시험, ARM 실행 결과 | 운영체제·도구 버전과 실행 명령, 통과·실패·미실행 내역 |
| ② 순정 파일 복원 | 특정 프로필에서 설치할 파일을 구성할 수 있는지 | 차종·펌웨어, 순정 지문, 설치 ZIP별 복원 결과 |
| ③ 정차 | 차량에서 실제 설치·부팅·연결·기기 전환·공조가 동작하는지 | 설치한 ZIP, 차종, 펌웨어, 휴대전화·앱, 연결 방식과 관찰 결과 |
| ④ 주행 | 실제 길안내와 계기판·HUD 표시, 장시간 연결 안정성 | 시험본, 사용 환경, 주행 시간과 관찰하지 못한 항목 |

[설치 파일 복원과 실차 시험 결과](#r9-scope)를 구분하세요. 정식 Native 설치본의 실차 설치·재부팅·주행은 해당 ZIP의 지문을 확인한 차량에서 각각 기록합니다. [문제 제보](ISSUE_REPORT_KO.md) 시 휴대전화와 지도 앱의 버전, 차량 중앙 화면과 계기판·HUD에 각각 나타난 증상을 알려 주세요.

작업 시작 시 `git rev-parse HEAD`와 [패키지 버전](../packaging/release.json), [관리 앱 영수증](../toolchain/manager/release.json), [바이너리 핀](../packaging/binary-pins.json)을 확인합니다. 시험본과 정식판의 앱 변환 결과는 커밋된 [프로필 참조](../packaging/reference.sha256)와 [포터 핀](../profiles/hyundai/neev/kor/260902/porter-pins.json)에 맞아야 합니다. 소스 변경으로 달라지면 [지문을 갱신](BUILD_HOSTS_KO.md#소스를-고쳐-지문이-달라졌을-때)한 뒤 후보를 조립합니다. 새 후보의 회귀 범위는 [현재 필수 목록](../tests/core/cp_history_required.txt)과 해당 ZIP의 새 실행 결과로 판정합니다.

[OS별 실행 절차](BUILD_HOSTS_KO.md)에 따라 Windows에서는 D-native부터 Native `_Verification.zip`까지 조립합니다. 체인 영수증이 `test_state=pending`이면 ARM 실행 결과가 없습니다. Linux x86-64 또는 WSL2에서 QEMU, `mksh -n`, 엄격 회귀와 [Native 시험 단계](BUILD_HOSTS_KO.md#d-정식-출고)를 실행합니다. Native의 합격은 `qualification.json`으로 판정합니다. macOS에서 로컬로 실행한 검사는 호스트·아키텍처를 명시하고, Linux가 필요한 항목은 인계합니다.

**검증 결과는 따로 기록합니다.** [운영 점검](../tools/workflow_preflight.py)의 `PASS`와 `SKIP` 수, 변경 영역별 시험, 설치 ZIP별 엄격 회귀 및 실제 차량 확인은 각각 별도입니다. `--verify-receipt`는 저장된 영수증과 현재 입력의 일치를 검사합니다. 회귀를 새로 실행한 횟수에 포함하지 않습니다. 아래 개별 Android 도구 예시는 셸에서 `DANPUNG_ANDROID_JAR`를 API 18 JAR로, `work`를 쓰기 가능한 임시 작업 디렉터리로 지정한 상태를 가정합니다.

설치 ZIP의 `BUILD_RECEIPT.json`에서 `package_variant=native`, `build_tier=official-release`, `dex_engine=exec`, `native_rule_count=14`, `fast_delta_count=0`을 확인합니다. 정식 ZIP에는 `native_test`와 `test_build` 표식이 없어야 합니다. `profile`과 `target`은 조립 기준인 아이오닉 5 V039를 가리킵니다. 다른 차종의 복원 결과는 별도로 확인합니다. 새 ZIP의 `payload_sha256`은 해당 버전의 회귀 영수증과 대조합니다.

[기능 변경 후 상세 검증 가이드](technical/verification.md) · [차량 연결 확인표](CONNECTION_CHECK_KO.md) · [호스트 빌드와 검사](../tools/호스트검사.md) · [개발 환경과 바이너리 재현](../toolchain/README.md) · [차종 포팅 실습](PORTING_KO.md) · [네이티브 변경 근거](technical/modifications/native-config-and-runtime.md)

---

## 1. 수준 ①·② 호스트와 펌웨어 복원 검증 기준

<a id="r9-scope"></a>

### 1.0.5-r9 Native 설치본의 확인 범위

| 대상 | 검증 내용 | 차량에서 확인할 부분 |
|---|---|---|
| 설치 | [프로필 9개](../README.md#설치-파일-선택)에서 순정 입력을 복원하고 DEX 63개와 네이티브 산출물을 대조합니다. 정식 신규 설치는 일반 모드, 상시 기록 끔, 공통 공조 켬, 지도 노브 끔입니다. | 같은 번호의 시험본에서 정식판으로 바꿀 때 패치 재구성 후 앱 버전과 설치 상태를 봅니다. |
| 안내와 경보 | AA의 별도 안내·경보 트랙과 CarPlay 보조 스트림에서 버퍼가 비면 첫 소리를 한 번 보정합니다. 연속 재생, 재시작, 이전 시험 설정, 여유 공간이 적은 경우를 구분합니다. | 지도 앱과 차량별로 실제 첫 음절이 들리는지, 연속 안내 사이에 틈이 생기는지 확인합니다. |
| 연결과 화면 | 해당 ZIP에 대한 누적 CarPlay 회귀, ARM 실행과 양쪽 펌웨어의 훅을 검사합니다. 앱 화면은 예시 입력으로 한국어와 영어, 주야간, 세 크기를 대조합니다. | 휴대전화가 실제로 받은 명령, 음량, 포커스와 화면의 반응은 앱·차량 조합별로 확인합니다. |

같은 번호의 시험본에서 확인한 주행 결과와 정식 설치 ZIP의 확인 범위는 구분합니다. [정차 후 확인표](CONNECTION_CHECK_KO.md) · [구현과 제약](changelogs/1.0.5-r9_DETAILS_KO.md) · [정식판 지문과 영수증](PUBLIC_RELEASE_KO.md)

<a id="r3-scope"></a>
<a id="r6-scope"></a>

### 1.0.4-r6 Native 설치본의 확인 범위

| 구분 | 확인 대상 | 판정의 한계 |
|---|---|---|
| ① 호스트·ARM | Windows에서 관리 앱, Java·DEX와 ARM 산출물을 조립합니다. Linux x86-64의 JVM과 Rust, QEMU에서 실행하고 각 ZIP의 `qualification.json` 및 하위 영수증을 대조합니다. | 가상 시계, 모의 차량 서비스, 순정 라이브러리 실행은 서로 다른 근거입니다. |
| ② 복원 | V039 4개와 V040 5개에서 앱 7개씩 총 63개 DEX와 네이티브 5개씩 총 45개 파일을 대조합니다. NEMESIS 1.17.4와 1.18.0의 LivePatch 코드로 패키지 정보와 대상 21개를 확인합니다. 1.17.2·1.17.3에서는 USB와 앱 설치 거절을 확인합니다. | 베뉴용 순정 프로필과 실제 차량의 설치·부팅은 이 수에 포함되지 않습니다. |
| ③ 정차 | 첫 연결, AA와 CarPlay 재연결, 소형 화면 네 모서리 표시·터치, MAX A/C 해제 뒤 상태, 후석 모드와 음량을 확인합니다. | r6의 정차 결과는 설치 파일을 확인한 차량에서 따로 기록해야 합니다. |
| ④ 주행 | 기존 AA 원문 재생과 가까운 교차로·급감속 모의 입력을 구분합니다. | r6 장거리 연결, 계기판·HUD의 실제 색과 표시 시간은 주행 확인이 필요합니다. |

시험용 파일의 이름에는 `_Test_`가 들어갑니다. 검사 결과는 해당 ZIP의 SHA-256, `payload_sha256`, 커밋, 시험 환경을 함께 확인합니다. 엄격 CarPlay 회귀는 두 종류의 ZIP마다 독립적으로 실행합니다. 실패·누락·건너뜀·결속 위반과 트레이스 오류가 모두 0이어야 합니다. [기능별 검증 조건](changelogs/1.0.4-r6_DETAILS_KO.md)

<a id="r4-scope"></a>
<a id="r7-scope"></a>
<a id="r5-scope"></a>

### 1.0.3-r4 Native 설치본의 검증 범위

차량에 탑재하는 [단풍 ARM 포터](technical/native-dex-porter.md)는 두 세대의 편집 규칙 14개로 순정 앱 7개를 직접 변환합니다. 기존 Fast 델타와 Universal의 차량용 Java 지문 팩은 이 ZIP에 들어 있지 않습니다. [아이오닉 6 V040](../profiles/hyundai/ceev/kor/261103/profile.json)을 포함한 9개 조합을 복원 검증 기준으로 삼습니다.

**정식 새 설치**는 일반 모드이며 상시 기록·도착·터널·AA 차선은 꺼집니다. 시험 새 설치는 개발 모드와 도착·터널 보정이 켜집니다. [공통 공조](technical/climate-103.md)는 두 설치 방식 모두 기본 켜짐이며 AA 분할 공조와 CarPlay 차량 앱 데모는 기본 꺼짐입니다. [사용자 설정](USER_GUIDE_KO.md#native-trial)과 설치 ZIP의 `build_tier`를 구분하세요.

| 수준 | 검증 범위와 관찰 기록 | 결과를 해석할 때 주의할 점 |
|---|---|---|
| ① 호스트·ARM 가상 환경 | 정식 설정에서 17단계 조립 결과와 엄격한 CarPlay 회귀 결과를 확인합니다. 필수 변형 수와 전체 실행 결과는 해당 ZIP의 영수증에서 읽습니다. | 공개 커밋을 기록한 ZIP의 영수증 재대조는 새 회귀 실행과 구분합니다. |
| ② 순정 입력 9개 조합 | ARM 포터가 만든 DEX 63개와 PC Java 기준 출력을 비교하고 양쪽을 순정 `dexopt`로 최적화한 ODEX 63쌍을 대조합니다. 클래스 로드·해결과 네이티브 라이브러리 45개도 확인합니다. | 미등록 차종은 개별 순정 파일과 편집 위치가 맞아야 합니다. 가상 환경에서 사용하는 보조 파일의 출처를 따로 기록합니다. |
| ③ 실제 헤드유닛 | 아이오닉 5 V040에서 1.0.3-r4 시험본의 설치와 AA 분할 터치를 정차 상태로 확인했습니다. 정식 ZIP의 정차 시험은 남아 있습니다. | 순정 복원이나 설치 후크의 가상 실행만으로 차량에서의 설치·연결·공조 동작을 보장하지 않습니다. |
| ④ 주행·표시 | 정식판의 주행 결과는 확인이 남았습니다. | 차량 중앙 화면과 계기판·HUD의 차선과 거리, 지도 모드, 장시간 연결을 각각 확인합니다. |

[정식 설정 조립](technical/native-dex-porter.md#재현과-검증)에는 `--native-release`를 사용합니다. 실차 시험본은 `--native-test`로 따로 조립합니다. 각 ZIP에서 ARM·PC Java DEX 63쌍을 비교하고 엄격한 CarPlay 회귀를 수행합니다. `1.0.3-r4` 이후의 개발 소스에서는 두 검사를 [Linux 시험 단계](BUILD_HOSTS_KO.md#d-정식-출고)가 맡고, 모두 통과해야 `_Install.zip`이 생깁니다.

**1.0.3-r4 Native 시험본**에서 CarPlay 회귀 271건(필수 변형 148개 포함), 순정 앱 63개와 클래스 34,008개의 로드·참조를 확인했습니다. 가상 환경의 일부 보조 파일은 같은 세대에서 공유합니다. 정식 ZIP은 별도로 조립하고 확인합니다.

1.0.2-r7 아이오닉 5 V040 시험본의 정차 기록에서 AA 분할 표시 영역이 초기 1240px에서 1280px로 바뀌었습니다. 무선 CarPlay는 분할 S0에서 1280×720, 전체 S2에서 1920×720을 선택했습니다. 로그로 확인한 것은 차량 수신기의 상태입니다. 모든 iPhone의 실제 영상, 터치 정밀도나 다른 차량의 주행 결과까지 보장하지 않습니다.

1.0.3-r4는 앞선 1.0.3 시험판의 아이오닉 5 V040 기록에서 확인한 분할 터치 어긋남을 수정했습니다. 1920×1080 영상을 1280×720 영역에 표시하는 조건에서 좌표 변환과 등록 크기를 호스트 시험으로 확인했고, 9개 순정 조합에서 같은 코드가 만들어지는지 대조했습니다. 같은 차량의 1.0.3-r4 시험본 정차 기록에서 핸들 열선, 동승석 열선과 나가기가 누른 위치대로 반응했고 공조 명령 6번이 모두 성공했습니다. 이 기록의 분할 터치는 모두 순정 분할 패널을 접은 상태에서 이루어졌습니다. 패널을 펼친 상태, 네 모서리, 팝업을 닫은 뒤의 터치와 주행 중 조작, 다른 와이드 차량은 확인이 남았습니다.

길안내 시험에서는 아이오닉 5 V040에서 수집한 1.0.3 시험판의 AA 회전·거리 원문과 차선 수신 시각을 재생했습니다. 동일 차선 반복 전송과 도로명 변경 시의 거리 급증을 확인하고 수정했습니다. 사진만 남은 구간의 차선 도형과 입력이 끊긴 뒤의 차속·기어는 모의 값입니다. HUD의 실제 표시와 주차장 진입은 차량에서 다시 확인해야 합니다.

### 1.1 호스트 검사와 누적 회귀

| 검증 대상 | 검사 방법 | 판정 기준 |
|---|---|---|
| 핵심 JAR와 호스트 시험 | 같은 JDK에서 `python -B tools/build.py --jar-only`를 두 번 실행하고 [호스트 검사](../tools/호스트검사.md) 수행 | 반복 빌드 지문, 순수 JVM 시험 결과와 API 18 JAR가 필요한 시험의 실행 여부를 구분합니다. |
| 길안내·차로 | 휴대전화 메시지 재생 및 복원한 코드 대조 | Android Auto 원문에 차로 정보가 있는지, CarPlay에서 여러 추천 차로가 유지되는지, 회전 종료 후 안내가 지워지는지 각각 확인합니다. |
| 무선 연결·기기 전환 | [연결 사례별 대조](technical/connection-fixes.md)와 [접속 회귀](CONNECTION_CHECK_KO.md) | 신규 페어링, AA ↔ CarPlay 전환, 오디오 복귀와 무선 연결 안정화 설정을 분리해 검사합니다. |
| 관리 앱·공조·화면 | 관리 앱 호스트 시험, API 18 컴파일과 설정 계약 검사 | 일반·개발 모드별 항목, 공통 화면 테마, 공조 장착 여부와 현재 상태, 쓰기 가능 여부를 구분합니다. |
| 연결 요청 | [공통 내부 플래그](../src/d-native/schema/danpung_contract.toml)와 설치·정리 시 상태를 대조합니다. | 업데이트·기본값 복원 후 AA 6.1과 공조, 무선 CarPlay 공조·테마와 안정화, 블루투스 유지 꺼짐을 확인합니다. 실제 표시·연결은 별도로 검사합니다. |
| 설정 보존과 제거 | [설치](../src/d-native/crates/d-core/src/hooks/install.rs)와 [제거](../src/d-native/crates/d-core/src/hooks/uninstall.rs) 경로 | 공개 설정 24개, 내부 6개와 은퇴·별칭을 포함한 정리 대상 53개를 대조합니다. 업데이트와 단독 제거를 구분하고 제거 후 시스템 속성 정리, `settings.conf` 보존, 재설치 후 사용자 값 복원을 각각 확인합니다. |
| 기록·진단 | [DCore 수집기](../src/d-native/crates/d-core/src/ctl/collect.rs)와 ZIP 작성 시험 | 저장 지점, 중복 파일명, 복사·검증 실패 시 처리와 `RESULT=PARTIAL`을 확인합니다. 실제 USB 및 차량에서의 동작은 별도로 확인합니다. |
| 운영 점검 | [사전·사후 검사기](../tools/workflow_preflight.py)와 `tests/porting` | 패키지·프로필·핀·티어·작업 트리 상태를 확인합니다. 입력이 없어 생략한 항목을 따로 적습니다. |
| 누적 CarPlay 회귀 | [설치 ZIP과 원장 지정](CONNECTION_CHECK_KO.md) 후 `--strict-all-engines --jobs auto` 실행 | 필수·전체 시험 수를 해당 ZIP의 영수증에서 읽습니다. 실패·누락·건너뜀·결속 위반·트레이스 오류는 모두 0건이어야 합니다. |
| 외부 연동 | `python -B integrations/hmg-api/verify.py`와 `python -B integrations/jmk-style/test_capabilities.py` | 훅 맵과 기능 선언 예제의 일관성을 확인합니다. |

### 1.2 순정 파일 복원과 설치 ZIP 검사

[순정 복원 기준](../README.md#지원-차량)은 V039의 NEEV·AX1·NX4·CEEV와 V040의 NEEV·AX1·NX4·CEEV·CVEV입니다. [등록표](INSTALL_AND_SAFEMODE_KO.md#23-지원-차량-안내) 밖의 국내형 Gen5W와 같은 차종의 다른 소프트웨어 조합은 구분해서 기록합니다.

| 검증 대상 | 입력 및 실행 경로 | 확인 기준 및 핀 위치 | 관찰 경계 |
|---|---|---|---|
| 순정 파일과 복원 결과 | [차종별 프로필](../profiles)마다 순정 파일 지문을 확인 | 관리 DEX 7개와 네이티브 5개를 프로필별로 대조하고 Dalvik 검사 위반이 없는지 확인 | 등록된 순정 입력에 한정 |
| Native | [제품명과 패키지](../tools/package_format.py), [설치 전 검사](../src/d-native/crates/d-core/src/hooks/pre.rs), [두 규칙 비교](../src/kr-livepatch/dex-porter/src/device.rs) | 앱 7개에서 각각 두 규칙을 확인하고 하나의 유효한 결과만 사용합니다. 두 규칙이 같으면 한 번 변환합니다. | 실제 ODEX, 부팅 의존성, 모델과 네이티브 파일이 맞아야 합니다. 버전 표기만 바꾼 시험은 해당 버전의 실차 검증에 포함하지 않습니다. |
| 관리 앱 | `PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/manager/build.py verify --android-jar "$DANPUNG_ANDROID_JAR"` | [관리 앱 영수증](../toolchain/manager/release.json)과 [바이너리 핀](../packaging/binary-pins.json), APK 본문·Dalvik 검사 결과 | 앱 실행·조작은 정차 시험에서 확인 |
| **런타임 DEX 도우미 4종** | `PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/components/build.py all --android-jar "$DANPUNG_ANDROID_JAR" --output "$work/components-check" --check-release` (새 출력 경로) | `dp-manager/DClimateBinder.jar`, `dp-manager/DTbtBinder.jar`, `dp-usbwifi/provider.jar`, `dp-manager/pattern.jar`와 [바이너리 핀](../packaging/binary-pins.json) 대조 | 독립 빌드 바이트 재현 (무선·공조·계기판 실차 동작 별도) |
| D-네이티브 | Windows 또는 Linux에서 `tools/build-d-native.py --verify`로 빌드하고 Linux x86-64 또는 WSL2에서 ARM QEMU 실행 | [빌드 계약](../tools/d_native/contract.py)과 `DCore selftest` 결과를 대조 | 기존 산출물 재사용, 새 컴파일과 QEMU 실행을 구분 |
| DEX와 JNI | 복원한 관리 DEX와 네이티브 라이브러리 | `RegisterNatives` 선언과 앱 클래스·메서드의 대응 확인 | 복원 코드와 ABI |
| **정적 ARM 실행기** | [설정·감사 실행기](../src/kr-livepatch/prebuilt/lp-danpung-manifest.json) · [네이티브 포터](../src/kr-livepatch/prebuilt/native-porter/manifest.json) · [DEX 포터](../src/kr-livepatch/dex-porter) | 앞의 두 실행기에는 `DANPUNG_LP_MANIFEST_V2`를 대조하고 DEX 포터는 [실행 파일과 세대별 규칙](technical/native-dex-porter.md)을 확인 | 실행기와 조립 입력 |
| 설치 USB | `NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json` | 위 세 파일만 포함하는지, 티어와 [정식 설정 기본값](../packaging/runtime/files/settings-default.conf)이 일치하는지 확인 | 공용 안전 모드와 순정 추출 USB는 [별도 지문](../artifacts/usb/SHA256SUMS)으로 검증 |

### 1.3 저장소 이전과 차선 우선순위

- **저장소 이전**은 기존 디렉터리와 NEMESIS 1.17.4의 공식 이전 링크에서 설치 후크, 업데이트 시 설정 보존, 서비스 시작 경로를 대조합니다. [경로 검사](../src/d-native/crates/d-core/src/hooks/storage_tests.rs)에서 상대 경로, 잘못된 대상, 중첩 링크와 과도한 쓰기 권한이 있는 경로를 거부하는지 확인합니다. 격리된 파일 시스템에서 후크를 실행해도 실제 차량의 파티션 이전과 부팅은 여전히 확인해야 합니다.
- **AA 차선 안내**는 [호스트 시험](../tests/lanes/HostStockLanesTest.java)에서 직접 기록 성공, 기록 실패와 중계, 해제와 역순 수신, 만료와 시동 주기 변경을 구분합니다. 주 안내와 차선 구간 거리가 다를 때 각각 유지되는지, AA가 실제 추천 차선을 보내면 우선하는지 확인합니다. [진단 기록](technical/guidance-rendering.md#stock-lanes)에서 수신 확인과 계기판 표시를 구분합니다.

---

## 2. 이전 검증 기록을 읽을 때

<a id="r5-scope"></a>

[0.9.9-r5](changelogs/0.9.9-r5_DETAILS_KO.md)는 V039와 V040 각 4개 조합이 순정 복원 기준이었습니다. 아이오닉 5 V040에서 당시 시험 설정으로 설치와 Android Auto ↔ CarPlay 전환, 핸들 열선 응답 및 주행 중 CarPlay 안내 출력을 확인했습니다. 설치 방식과 ZIP 지문을 확인하지 못해 당시 정식판의 실차 결과에도 포함하지 않았습니다.

[이전 공개판 0.9.7-r6](changelogs/0.9.7-r6_DETAILS_KO.md)의 Fast·Universal은 각각 필수 148건, 전체 261건을 통과했습니다. [0.9.8-r11](changelogs/0.9.8-r11_DETAILS_KO.md)은 설치본별로 필수 148건, 전체 267건을 통과했습니다. 이 기록은 해당 버전의 호스트 검사와 순정 복원 결과입니다. 아이오닉 5 V040에서 이전 r11 시험본의 CarPlay 추천 차로는 네이버 지도 6.12.3과 일치했고 6.13.0·6.13.1에서는 다르게 표시된 사례가 있었습니다. [r11 당시 관찰](https://github.com/WSLE816/Danpung/releases/tag/v0.9.8-r11)과 이번 버전의 실차 결과는 구분합니다. 새 버전은 [현재 필수 목록](../tests/core/cp_history_required.txt)과 후보별 영수증을 대조합니다.

- 과거 국내형 아이오닉 5의 `0.9.5-r5` 정차 설치·무결성 기록과 `0.9.4-r5` 실차 기록은 해당 시험 버전에만 적용합니다. [이전 변경 기록](changelogs/README.md)에서 비교하세요.
- 과거 동종 기기 전환 세부 시험(`sametype33`)은 33건 중 31건이 통과했습니다. 당시 남은 제3의 Android Auto 휴대전화의 지연 종료 통지(`AA-3`)와 미식별 CarPlay 기기 등록 해제(`CP-12`)는 이번 버전의 결과와 구분합니다.
- 구형 미수정 결함 `libiap2session.so` 델타(`a3e880b0…`)는 `tools/vehicle_port.py`의 `HELD_DELTAS` 차단 목록으로 계속 거절됩니다.
- `[patch.2]`는 `bin/lp-native-porter`의 `iap2-session` 레시피로 조립하며(설치 ZIP의 네이티브 `.lpd` 0개), 차종별 `libiap2session.so` 출력 `out_md5`·`output_sha256` 지문은 각 프로필에서 고정·대조합니다. [프로필 출력 지문](../profiles/hyundai/neev/kor/260902/profile.json) · [TLV 경계 검사와 네이티브 변경 근거](technical/modifications/native-config-and-runtime.md)

---

## 3. 호스트 검증으로 대체할 수 없는 차량 확인 범위

아래 항목은 위 1절의 모든 PC 검사가 통과하더라도 **대상 차종·대상 펌웨어의 실제 헤드유닛에서 별도로 확인**해야만 실차 검증 판정을 내릴 수 있습니다.

- **설치와 복구**를 확인합니다. Native 설치·재부팅 후 LivePatch 마운트·팜·무결성, 안전 모드 전환과 복귀, 제거 후 상태를 확인합니다. NEMESIS가 USB를 처리할 수 없는 경우에는 [복구 한계](INSTALL_AND_SAFEMODE_KO.md#74-복구-한계-필수-숙지)를 적용합니다.
- **무선 연결과 오디오**를 확인합니다. 내장·USB Wi-Fi, 첫 페어링, 단독 재접속, AA ↔ CarPlay 기기 전환, 음악·통화·길안내, 장시간 연결과 재부팅 후 동작을 각각 기록합니다. 차량과 펌웨어를 인식한 등록 조합에서는 일반·개발 모드 모두 **무선 연결 안정화**의 기본 켜짐과 다음 무선 CarPlay 연결에서의 적용을 확인합니다. 공조·테마 설정을 따로 기록합니다.
- **길안내·화면·공조**를 확인합니다. 휴대전화에서 보낸 차로와 회전 정보, 지도 화면, 계기판, HUD를 구분합니다. 화면 크기별 표시·터치, 주야간 전환, 공조 장착 사양과 실제 조작 결과, 시트 열선·통풍과 물리 버튼 동기화도 별도로 확인합니다.
- **1.0.3-r4의 실차 확인**은 분할 공조와 터치, 재연결, 스마트 버튼, S2 음악 음량 표시와 차량 앱 복귀, HUD 추천 차선과 저속 회전, 도착 안내와 터널 진출입을 포함합니다. [연결 확인표](CONNECTION_CHECK_KO.md)로 유선과 무선을 나눠 기록합니다.

실제 차량 확인 절차와 결과 기록 형식은 [차량 연결 확인표](CONNECTION_CHECK_KO.md)와 [기능 변경 후 상세 검증 가이드 `6](technical/verification.md#6-정차-및-주행-실차-시험-프로토콜)을 따르세요.
