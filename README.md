# 단풍 · Danpung

단풍은 국내형 현대·기아 Gen5W 내비게이션에서 **무선 Apple CarPlay와 Android Auto**를 사용할 수 있게 하는 오픈소스 패키지입니다. 지원 차량에서는 스마트폰의 길안내와 추천 차선을 계기판과 HUD에서 확인하고, 지도를 보면서 화면 양쪽의 공조 버튼으로 온도를 조절할 수 있습니다.

**[설치 파일 선택](#설치-파일-선택)** · **[설치·업데이트](docs/INSTALL_AND_SAFEMODE_KO.md)** · [1.0.5-r9 사용법](docs/USER_GUIDE_KO.md) · [안전 모드·복구](docs/INSTALL_AND_SAFEMODE_KO.md#71-안전-모드-전환-순정-부팅-및-복귀) · [1.0.5-r9 변경 사항](docs/CHANGELOG_KO.md#release-105r9)

**[Android Auto 공조 ADB 명령](docs/ADB_KO.md)** · [켜기](docs/ADB_KO.md#켜기) · [끄기와 복구](docs/ADB_KO.md#끄기와-복구)

**[오류·차종 제보](docs/ISSUE_REPORT_KO.md)** · [이메일](mailto:interseb@naver.com) · [순정 파일 추출 도구](#stock-extractor) · [차종 포팅](docs/PORTING_KO.md) · [개발과 기여](#개발과-기여)

**[1.0.5-r9 정식판](https://github.com/WSLE816/Danpung/releases/tag/v1.0.5-r9)** · 국내형 Gen5W용 [Native 설치 ZIP과 SHA-256](#설치-파일-선택)을 받으세요. [순정 파일 대조 목록](#지원-차량)에는 V039·V040 아홉 조합이 있습니다. 다른 국내형 빌드도 같은 설치 파일로 호환성을 검사합니다.

### 1.0.4에서 1.0.5로 달라진 점

> [!IMPORTANT]
> **업데이트하면 차량에 남아 있던 기록이 지워집니다.** 정차 후 **기록 → USB 저장**에서 필요한 파일을 먼저 옮기세요. [설정 백업](docs/USER_GUIDE_KO.md#settings-backup)은 별도입니다.

- **[안내·경보 첫 소리 보정](docs/USER_GUIDE_KO.md#prompt-audio)**은 Android Auto와 CarPlay에서 짧은 버퍼를 자동으로 적용합니다. 이어지는 안내와 음악에 섞인 소리에는 적용하지 않습니다.
- **[지도 노브로 포커스 이동·선택](docs/USER_GUIDE_KO.md#map-knob)**은 기본으로 꺼져 있습니다. 공통 설정에서 켜고 다시 연결하면 Android Auto와 무선 CarPlay에서 순정 지도 조작부로 항목을 옮기고 선택할 수 있습니다.
- **[Android Auto 주차 중 영상 싱크](docs/USER_GUIDE_KO.md#parked-sync)**는 정차·P단에서 휴대전화가 요청할 때 소리보다 앞서는 영상을 늦춥니다. 휴대전화와 앱에 따라 지원 범위가 다릅니다.
- **무선 CarPlay 안내 음량**은 와이드 전체 화면의 차량 앱에서 마지막으로 조절한 값을 차량에 저장합니다. 계기판 추천 차선과 일부 니로의 회전교차로 출구, 공조 배치와 기기 전환도 보완했습니다.
- **[정보 → 새 기능과 수정 사항](docs/USER_GUIDE_KO.md#첫-실행과-새-기능)**에서 변경 내용을 다시 볼 수 있습니다. 메뉴의 빨간 N·NEW는 새 기능, 파란 M·MOD는 수정된 기능입니다.

**USB와 앱 설치 모두 NEMESIS 1.17.4 이상이 필요합니다.** 1.17.2·1.17.3은 먼저 NEMESIS를 업데이트하고 한 번 재부팅하세요. 처음 설치하거나 1.0.3-r4 이하, 미등록 차량 또는 같은 번호의 시험본에서 올릴 때는 [USB 설치](#설치-파일-선택)를 사용하세요. 1.0.4부터 등록 차량은 [정보 → 업데이트](docs/USER_GUIDE_KO.md#app-update)에서도 새 버전을 설치할 수 있습니다.

[전체 변경 기록](docs/CHANGELOG_KO.md) · [화면 크기별 안내](docs/USER_GUIDE_KO.md#화면-크기별-보기) · [정식판과 시험본](docs/USER_GUIDE_KO.md#native-trial)

## 단풍으로 달라지는 화면

### 무선 CarPlay · Ultra-Lite 기반 공조와 세로 테마

![아이오닉 5의 무선 CarPlay 화면. 왼쪽에 세로 앱 도크, 양쪽에 23도로 설정된 온도 조절 버튼, 오른쪽에 음악 재생 카드가 보입니다.](docs/images/cp-climate-theme.png)

운전석과 동승석 온도를 화면 양쪽에서 조절하고 왼쪽 도크에서 앱을 전환할 수 있습니다. 아이오닉 5 와이드 화면 예시이며 지도는 가렸습니다.

**CarPlay 공조와 Ultra 테마**는 공통 공조 켜짐, iOS 26 이상, 지원 차량, 무선 연결, 1920×720 전체 화면이 필요합니다. 유선·순정 분할·일반 화면에서는 순정 모드(S0)를 사용합니다. 공통 공조를 켜고 무선 전체 화면으로 다시 연결하면 저장한 배치를 사용할 수 있습니다. 실제 화면은 iPhone이 결정합니다.

[단풍 앱 → CarPlay](docs/USER_GUIDE_KO.md#carplay)에서 현재 모드와 화면 조건을 확인하세요. 화면 배율과 안내 음량을 조절하고 지원되는 화면에서는 공조 버튼을 편집할 수 있습니다.

### Android Auto · 공조 레일

![시엘로 라이트 화면. 왼쪽에 운전석 열선 1단, 핸들 열선과 풍량 5단 자동이 표시되고, 오른쪽에 동승석 열선과 풍향, 뒷유리 열선이 있습니다.](docs/images/aa-cielo-light.png)

**시엘로 레이아웃 · 라이트 테마**에서 지도와 음악을 보며 양쪽 공조 버튼을 사용할 수 있습니다. 왼쪽 위 빨간 버튼과 흰 점 하나는 운전석 열선 1단을 뜻합니다. [기존 공조 레일 화면도 보기](docs/images/aa-climate-hero.png)

차량 사양에 따라 온도, 시트 열선·통풍, 핸들 열선 등을 지도 옆에 배치할 수 있습니다. 단풍은 Android Auto 6.1을 요청하고 [공통 공조](docs/USER_GUIDE_KO.md#shared-climate)를 켜면 공조도 요청합니다. **무선 연결만 사용할 때는 ADB 설정이 필요 없습니다.** 공조 레일을 표시하려면 [스마트폰 설정](docs/ADB_KO.md#켜기)을 확인하세요.

### 단풍 앱 · Android Auto 설정

![관리 앱의 주간 Android Auto 설정. 순정 분할 화면 공조와 분할 화면 밀도를 선택하는 화면](docs/images/day-auto.png)

[Android Auto 설정](docs/USER_GUIDE_KO.md#android-auto)에서 화면 밀도와 오디오 버퍼를 조정하고 공조 버튼을 배치할 수 있습니다. **스마트 시트**는 바깥 기온에 따라 열선과 통풍 중 어느 버튼을 먼저 보여 줄지 정합니다. [같은 설정의 야간 화면](docs/images/auto.png)

## 지원 차량

차명보다 **내비게이션 종류와 소프트웨어 버전**을 먼저 확인하세요. 차량의 **설정 → 일반 → SW 정보/업데이트**에서 전체 버전을 확인합니다. 예를 들어 `NEEV.KOR.S5W_M.V040.001.261103`에서 `KOR`는 국내형, `V040`은 펌웨어 세대, `261103`은 빌드 날짜입니다.

- **국내형 현대·기아 표준형 5W**(Gen5W)가 대상입니다. 연식·트림에 따라 같은 차종도 내비게이션이 다를 수 있습니다.
- 해외형과 다른 내비게이션 플랫폼은 대상에서 제외됩니다. 국내형 미등록 빌드는 차량 모델과 원본 파일에 따라 설치가 중단될 수 있습니다. [호환성 문의](docs/ISSUE_REPORT_KO.md#stock)

## 설치 파일 선택

[**1.0.5-r9 릴리스의 Assets**](https://github.com/WSLE816/Danpung/releases/tag/v1.0.5-r9)에서 아래 두 파일을 받으세요.

| 다운로드 | 용도 |
|---|---|
| [`Danpung_1.0.5-r9_Native_Install.zip`](https://github.com/WSLE816/Danpung/releases/download/v1.0.5-r9/Danpung_1.0.5-r9_Native_Install.zip) | 모든 대상 차종에 공통으로 쓰는 설치·업데이트 파일 |
| [`SHA256SUMS`](https://github.com/WSLE816/Danpung/releases/download/v1.0.5-r9/SHA256SUMS) | 설치 ZIP을 USB에 풀기 전 PC에서 확인할 SHA-256 |

이전에 Native, Fast, Universal 중 어느 방식을 사용했어도 **새 Native 설치 ZIP 한 개**로 업데이트하세요. 단풍이 각 앱의 구조를 두 세대의 규칙과 대조합니다. 파일명에 `_Test_`가 들어가면 시험본입니다.

<details>
<summary><strong>순정 파일로 설치 과정을 검증한 9개 조합</strong></summary>

| 국내형 펌웨어 | 검증에 사용한 차종 |
|---|---|
| `V039.001.260902` | 현대 아이오닉 5, 캐스퍼, 투싼 하이브리드, 아이오닉 6 (2023) |
| `V040.001.261103` | 현대 아이오닉 5, 캐스퍼, 투싼 하이브리드, 아이오닉 6, 기아 EV6 |

같은 차종이라도 펌웨어 빌드와 활성 모델에 따라 판정이 달라집니다. 예를 들어 **EV6는 V040**에서 순정 파일을 대조했으며 V039는 미등록입니다. [펌웨어 표기와 판정 조건](docs/INSTALL_AND_SAFEMODE_KO.md#23-지원-차량-안내)을 참고하세요.

</details>

> [!IMPORTANT]
> 목록에 없는 국내형 Gen5W는 설치 시 호환성을 검사합니다. 설치를 중단한 경우 펌웨어 전체 표기와 오류 문구를 [제보](docs/ISSUE_REPORT_KO.md)해 주세요. 목록은 순정 파일로 복원을 확인한 범위입니다. [가상 환경과 실차의 확인 범위](docs/VERIFICATION_KO.md)

[파일 지문 확인](docs/PUBLIC_RELEASE_KO.md) 후 다음 순서로 설치합니다.

1. **먼저 기록을 USB로 옮기고 설치 상태를 확인합니다.** 구형 단풍 `0.8.0` 계열이나 구형 Leafia 사용자는 [순정 복원이 필요한 경로](docs/INSTALL_AND_SAFEMODE_KO.md#1-내-차-상태에-맞는-설치-경로-찾기)를 먼저 따르세요.
2. [충돌하는 패키지](docs/INSTALL_AND_SAFEMODE_KO.md#25-함께-쓸-수-있는-패키지와-사전-제거가-필요한-패키지)를 정리하고 **NEMESIS 1.17.4 이상**을 설치하거나 업데이트한 뒤 헤드유닛을 한 번 재부팅합니다. 내장 Wi-Fi가 없다면 [USB Wi-Fi 준비 사항](docs/INSTALL_AND_SAFEMODE_KO.md#24-무선-연결용-usb-wi-fi-준비-내장-wi-fi-미탑재-차량)을 확인하세요.
3. **빈 FAT32 USB 최상위에 설치 ZIP 하나만** 압축 해제합니다. GitHub의 `Source code` 압축 파일과 관리 앱 APK는 설치 USB로 사용할 수 없습니다.
4. 정차 상태에서 [설치 절차](docs/INSTALL_AND_SAFEMODE_KO.md)를 따릅니다. 설치가 끝날 때까지 전원을 끄거나 USB를 분리하지 마세요. 설치 후 NEMESIS에는 `1.0.5.9`로 표시됩니다. 같은 번호의 시험본에서 바꿨다면 [패치 다시 빌드 (복구)](docs/INSTALL_AND_SAFEMODE_KO.md#72-패치-다시-빌드-복구) 후 재부팅하세요.

## 연결과 복구

- **첫 연결과 설정** · [무선 연결 확인표](docs/CONNECTION_CHECK_KO.md)와 [관리 앱 사용법](docs/USER_GUIDE_KO.md)을 참고하세요. 공통 공조는 기본으로 켜집니다. 와이드 분할 화면의 AA 공조는 별도로 켜야 합니다. [업데이트 후 유지되는 설정](docs/USER_GUIDE_KO.md#native-trial)
- **진단 기록** — 관리 앱의 **기록 → USB 저장**을 사용하세요. 공개 이슈에는 원본 로그와 차량·기기 식별 정보를 올리지 마세요.

## 공용 안전 모드 USB

단풍 앱이 열리면 먼저 **진단 → 안전 모드 전환** 또는 **안전 모드 해제**를 사용하세요. USB가 필요할 때는 아래에서 한 파일만 골라 [공용 USB 체크섬](artifacts/usb/SHA256SUMS)을 확인한 뒤 별도의 빈 FAT32 USB에 풉니다.

| 다운로드 | 용도 |
|---|---|
| [안전 모드 ON](artifacts/usb/Danpung_SafeMode_On_USB.zip) | 앱에 들어가기 어려울 때 NEMESIS LivePatch 전체를 일시 정지하고 순정 상태로 부팅 |
| [안전 모드 OFF](artifacts/usb/Danpung_SafeMode_Off_USB.zip) | 문제 원인을 해결한 뒤 NEMESIS 확인 화면에서 수동 안전 모드를 해제하고 재부팅 요청 |

두 파일은 단풍 버전에 관계없이 NEMESIS의 USB 처리와 LivePatch 기능을 사용합니다. **OFF는 실차 미검증**이며, 다른 패치도 다시 적용될 수 있습니다. [복구 절차와 한계](docs/INSTALL_AND_SAFEMODE_KO.md#71-안전-모드-전환-순정-부팅-및-복귀)를 먼저 확인하세요.

## 오류·차종 제보

[**제보 방법과 복사용 양식**](docs/ISSUE_REPORT_KO.md) · [GitHub 이슈 작성](https://github.com/WSLE816/Danpung/issues/new?template=bug_report.md) · [interseb@naver.com](mailto:interseb@naver.com)

차종·연식, 내비게이션 소프트웨어 버전 전체, 단풍 버전과 설치 파일, 휴대전화 기종·OS, 재현 순서와 [**증상 전후의 로그**](docs/ISSUE_REPORT_KO.md#logs)를 함께 보내 주세요. 설치 전이거나 기록에 실패했다면 화면의 첫 오류 문구를 알려 주세요.

[확인 목록](#지원-차량)에 없는 차종·펌웨어 조합은 [순정 펌웨어 추출본](docs/ISSUE_REPORT_KO.md#stock)도 제공할 수 있습니다. GitHub에는 개인정보를 가린 짧은 발췌만 올려 주세요. 파일은 [**interseb@naver.com**](mailto:interseb@naver.com)으로 첨부하거나 해당 주소로만 열 수 있는 링크를 보내 주세요.

## Stock Extractor

[**순정 파일 추출 USB 다운로드**](artifacts/usb/Danpung_StockExtract_USB.zip) · [SHA-256](artifacts/usb/SHA256SUMS) · [구성 파일과 사용법](packaging/stock-extract/README_KO.txt) · [PC에서 순정 지문 대조](docs/PRIVATE_VAULT_SETUP_KO.md)

개발자가 호환성 확인을 위해 요청한 경우에만 사용하세요. 조사 권한이 있는 차량에서 지정된 앱·라이브러리·프레임워크·설정 파일과 펌웨어 정보, NEMESIS의 패키지 ID와 적용 상태를 읽습니다. /system 내용을 바꾸지 않습니다. 계정, 비밀키, 사용자 로그와 전체 펌웨어는 수집하지 않습니다.

`collected.txt`의 `patched`는 패치 적용 경로에서 읽은 파일, `stock_view`는 읽기 전용 원본 경로에서 읽은 파일입니다. 수집한 파일은 지문을 대조한 뒤에 순정 여부를 판단합니다.

**추출 범위**도 먼저 확인하세요. 내비 분석용 `libExSLNavi.so`와 `libExSLAndroidJNI.so`를 내비 앱의 `BIN` 폴더 등 [지정된 경로](packaging/stock-extract/README_KO.txt)에서 찾아 `stock-extras/`에 따로 복사합니다. 조사 권한이 있고 이 범위에 동의할 때만 실행하세요. 일반 오류 제보에는 이 도구가 필요하지 않습니다.

1. **다른 앱은 그대로 두세요.** 안전 모드를 켜거나 순정 여부를 확인할 필요가 없습니다.
2. 별도 빈 FAT32 USB 최상위에 추출용 ZIP을 풉니다. 정차 후 부팅이 끝나면 USB를 꽂고 NEMESIS 실행을 승인합니다. 분리 안내까지 기다리세요.
3. PC에서 `DANPUNG-STOCK` 폴더의 사본을 만드세요. **일반 호환성 제보에서는 사본에서 `stock-extras/`를 제외**한 뒤 압축해 [개발자에게 비공개로 전달](docs/ISSUE_REPORT_KO.md#stock)하세요. 일부 파일이 없거나 복사에 실패해도 다른 파일로 채우지 마세요.

## 개발과 기여

[Native 범용 설치본의 조립·검증](docs/technical/native-dex-porter.md) · [새 설치와 기본값 복원](docs/USER_GUIDE_KO.md#native-trial) · [변경 기록](docs/CHANGELOG_KO.md) · [검증 범위](docs/VERIFICATION_KO.md)

[기여 방법](CONTRIBUTING.md) · [작업 시작 순서](AGENTS.md#새-작업-시작) · [Windows · Linux · macOS 빌드](docs/BUILD_HOSTS_KO.md) · [구현과 아키텍처](docs/technical/PROJECT_GUIDE_KO.md) · [다른 차종 포팅](docs/PORTING_KO.md)

공개 소스만으로 Python 3.11 이상과 JDK 17에서 핵심 모듈과 합성 예제를 검사할 수 있습니다. [첫 실행 명령](docs/BUILD_HOSTS_KO.md#2-공개-체크아웃-첫-실행)과 [관리 앱 빌드 정보](toolchain/manager/release.json)를 확인하세요.

## 저작권 및 라이선스

Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)

단풍은 Bryan C Lieberman(VysseCodes)의 **HMG Leafia Plus**를 기반으로 하며 xwtk의 **NEMESIS**, CarPlay Ultra-Lite/LIVI, open-android-auto/aasdk의 공개 자료를 사용하거나 참고했습니다. 차량 공조에는 순정 서비스를 사용하며 자체 CAN 프레임을 송신하지 않습니다.

단풍 자체 코드는 `GPL-3.0-or-later`입니다. DiPlay와 상류 xcertplay 파생 코드를 정적으로 연결한 `libDCarPlay.so`와 이를 포함한 설치 USB ZIP에는 `GPL-3.0-only`가 적용됩니다. 전체 대응 소스는 같은 버전·커밋의 공개 저장소에서 제공합니다.

차량 앱 데모에 사용한 아이오닉 5 모델과 각도별 이미지의 [제작자·라이선스 및 원본](THIRD_PARTY.md)을 확인할 수 있습니다.

[저작자 및 라이선스 상세](THIRD_PARTY.md) · [출처 고지](NOTICE.md) · [GNU GPL v3 전문](LICENSE) · [GNU AGPL v3 전문](LICENSES/AGPL-3.0.txt)
