# 단풍 · Danpung

단풍은 국내형 현대·기아 Gen5W 내비게이션에서 **무선 Apple CarPlay와 Android Auto**를 사용할 수 있게 하는 오픈소스 패키지입니다. 지원 차량에서는 스마트폰의 길안내와 추천 차선을 계기판과 HUD에서 확인하고, 지도를 보면서 화면 양쪽의 공조 버튼으로 온도를 조절할 수 있습니다.

**[설치 파일 선택](#설치-파일-선택)** · **[설치·업데이트](docs/INSTALL_AND_SAFEMODE_KO.md)** · [1.0.1-r7 사용법](docs/USER_GUIDE_KO.md) · [안전 모드·복구](docs/INSTALL_AND_SAFEMODE_KO.md#71-안전-모드-전환-순정-부팅-및-복귀) · [1.0.1-r7 변경 사항](docs/CHANGELOG_KO.md#release-101r7)

**[Android Auto 공조 ADB 명령](docs/ADB_KO.md)** · [켜기](docs/ADB_KO.md#켜기) · [끄기와 복구](docs/ADB_KO.md#끄기와-복구)

**[오류·차종 제보](docs/ISSUE_REPORT_KO.md)** · [이메일](mailto:interseb@naver.com) · [순정 파일 추출 도구](#stock-extractor) · [차종 포팅](docs/PORTING_KO.md) · [개발과 기여](#개발과-기여)

**[1.0.1-r7 릴리스](https://github.com/WSLE816/Danpung/releases/tag/v1.0.1-r7)** · 국내형 Gen5W **V039·V040**은 같은 **Native 설치 ZIP**을 사용합니다. [내비게이션 버전 확인](#지원-차량) 후 [설치 파일과 체크섬](#설치-파일-선택)을 받으세요. 목록에 없는 차종도 설치 시 호환성을 검사합니다.

### 1.0.0에서 1.0.1로 달라진 점

- [**계기판·HUD 차선 안내**](docs/USER_GUIDE_KO.md#계기판-차선)에서 Android Auto의 **추천 추정**을 선택할 수 있습니다. 앞 교차로를 통과하면 직진 화살표를 흰색으로, 회전할 교차로에서는 해당 방향을 파란색으로 표시합니다. 교차로를 구분하기 어려우면 순정 차선과 구간 거리를 유지합니다.
- [**공통 설정 → 안내 보정**](docs/USER_GUIDE_KO.md#안내-보정-알고리즘-기반)에서 AA와 CarPlay의 터널 보정과 도착 안내 유지를 켤 수 있습니다. 터널에서는 순정 내비의 진입·출구 신호와 차속을 사용합니다. 두 기능은 처음에 꺼져 있습니다.
- [**AA 길안내 필터**](docs/USER_GUIDE_KO.md#aa-길안내-필터)는 기본 프리셋 2로 시작합니다. 회전 안내를 더 오래 유지하려면 프리셋 1을 선택하세요. [사용자 프리셋](docs/technical/guidance-filters.md#작성하고-적용하기)을 USB로 옮길 수도 있습니다.
- **차량별 공조 온도 범위**를 AA와 CarPlay에 적용합니다. 관리 앱은 시스템의 주야간 모드를 따릅니다. [새 기능 창과 안내 그림](docs/USER_GUIDE_KO.md#첫-실행과-새-기능)에서 현재 설정에 따른 예시를 볼 수 있습니다.
- [**자동 오류 기록**](docs/USER_GUIDE_KO.md#기록)은 일반 기록이 꺼져 있어도 이상 징후를 감지하면 직전 1분을 차량에 최대 10건까지 보관합니다. 정차 후 USB에 저장하세요. 외부로 자동 전송하지 않습니다.

[시동 안내 자동 확인과 순정 경고 막대 등 전체 변경점](docs/CHANGELOG_KO.md) · [화면 크기별 안내](docs/USER_GUIDE_KO.md#화면-크기별-보기) · [정식 설치와 시험 설정의 차이](docs/USER_GUIDE_KO.md#native-trial)

## 단풍으로 달라지는 화면

### 무선 CarPlay · Ultra-Lite 기반 공조와 세로 테마

![아이오닉 5의 무선 CarPlay 화면. 왼쪽에 세로 앱 도크, 양쪽에 23도로 설정된 온도 조절 버튼, 오른쪽에 음악 재생 카드가 보입니다.](docs/images/cp-climate-theme.png)

운전석과 동승석 온도를 화면 양쪽에서 조절하고 왼쪽 도크에서 앱을 전환할 수 있습니다. 아이오닉 5 와이드 화면 예시이며 지도는 가렸습니다.

**저장한 설정 없이 1.0.1-r7를 처음 설치하면 CarPlay 공조·테마가 켜져 있습니다.** 이 기능은 iOS 26 이상에서 무선으로 연결할 때 사용할 수 있습니다. [단풍 앱의 CarPlay 설정](docs/USER_GUIDE_KO.md#carplay)에서 **CarPlay 공조 · 테마**를 바꾼 뒤 다시 연결하세요.

**무선 연결 안정화**는 공조·테마와 별개입니다. 등록된 차량·펌웨어 조합에서는 기본으로 켜져 있습니다. 일반 모드에서도 **단풍 앱 → CarPlay → 무선 연결 안정화**에서 바꿀 수 있습니다. 변경은 다음 무선 연결부터 적용되고 재부팅과 업데이트 후에도 유지됩니다.

### Android Auto · 공조 레일

![시엘로 라이트 화면. 왼쪽에 운전석 열선 1단, 핸들 열선과 풍량 5단 자동이 표시되고, 오른쪽에 동승석 열선과 풍향, 뒷유리 열선이 있습니다.](docs/images/aa-cielo-light.png)

**시엘로 레이아웃 · 라이트 테마**에서 지도와 음악을 보며 양쪽 공조 버튼을 사용할 수 있습니다. 왼쪽 위 빨간 버튼과 흰 점 하나는 운전석 열선 1단을 뜻합니다. [기존 공조 레일 화면도 보기](docs/images/aa-climate-hero.png)

차량 사양에 따라 온도, 시트 열선·통풍, 핸들 열선 등을 지도 옆에 배치할 수 있습니다. **무선 연결만 사용할 때는 ADB 설정이 필요 없습니다.** 공조 레일을 사용하려면 단풍 앱의 연결 버전을 **6.1**로 두고 [스마트폰 설정](docs/ADB_KO.md#켜기)을 확인하세요.

### 단풍 앱 · Android Auto 설정

![단풍 관리 앱의 주간 화면. Android Auto 연결 버전 6.1, 화면 밀도 216 DPI와 추천 차선 추정 예시](docs/images/day-auto.png)

[Android Auto 설정](docs/USER_GUIDE_KO.md#android-auto)에서 화면 밀도와 오디오 버퍼를 조정하고 공조 버튼을 배치할 수 있습니다. **스마트 시트**는 바깥 기온에 따라 열선과 통풍 중 어느 버튼을 먼저 보여 줄지 정합니다. [같은 설정의 야간 화면](docs/images/auto.png)

## 지원 차량

차명보다 **내비게이션 종류와 소프트웨어 버전**을 먼저 확인하세요. 차량의 **설정 → 일반 → SW 정보/업데이트**에서 전체 버전을 확인합니다. 예를 들어 `NEEV.KOR.S5W_M.V040.001.261103`에서 `KOR`는 국내형, `V040`은 펌웨어 세대, `261103`은 빌드 날짜입니다.

- **국내형 현대·기아 표준형 5W(Gen5W), V039 또는 V040**이면 아래의 공용 설치 파일을 사용하세요. 같은 차종이라도 연식·트림에 따라 내비게이션이 다릅니다.
- 다른 내비게이션이나 해외형, V038 이하와 V041 이상은 이번 버전의 설치 대상에서 제외됩니다. 구분이 어려우면 설치 전에 [호환성을 문의](docs/ISSUE_REPORT_KO.md)하세요.

## 설치 파일 선택

[**1.0.1-r7 릴리스의 Assets**](https://github.com/WSLE816/Danpung/releases/tag/v1.0.1-r7)에서 아래 두 파일을 받으세요.

| 다운로드 | 용도 |
|---|---|
| [`Danpung_1.0.1-r7_Native_Install.zip`](https://github.com/WSLE816/Danpung/releases/download/v1.0.1-r7/Danpung_1.0.1-r7_Native_Install.zip) | 모든 대상 차종에 공통으로 쓰는 설치·업데이트 파일 |
| [`SHA256SUMS`](https://github.com/WSLE816/Danpung/releases/download/v1.0.1-r7/SHA256SUMS) | 설치 ZIP을 USB에 풀기 전 PC에서 확인할 SHA-256 |

이전에 Native, Fast, Universal 중 어느 방식을 사용했어도 **새 Native 설치 ZIP 한 개**로 업데이트하세요. 단풍에 포함된 변환 도구가 차량의 순정 파일을 읽고 펌웨어 세대에 맞게 앱 7개를 처리합니다. 이름에 `_Test_`가 들어가는 시험본은 같은 버전이라도 초기 설정과 지문이 다릅니다. [설치 방식 자세히 보기](docs/technical/native-dex-porter.md)

<details>
<summary><strong>순정 파일로 설치 과정을 검증한 9개 조합</strong></summary>

| 국내형 펌웨어 | 검증에 사용한 차종 |
|---|---|
| `V039.001.260902` | 현대 아이오닉 5, 캐스퍼, 투싼 하이브리드, 아이오닉 6 (2023) |
| `V040.001.261103` | 현대 아이오닉 5, 캐스퍼, 투싼 하이브리드, 아이오닉 6, 기아 EV6 |

같은 차종이라도 펌웨어 빌드와 활성 모델에 따라 판정이 달라집니다. 예를 들어 **EV6는 V040**에서 순정 파일을 대조했으며 V039는 미등록입니다. [펌웨어 표기와 판정 조건](docs/INSTALL_AND_SAFEMODE_KO.md#23-지원-차량-안내)을 참고하세요.

</details>

> [!IMPORTANT]
> 목록에 없는 국내형 V039·V040도 같은 ZIP으로 검사합니다. 순정 파일과 변환 조건이 맞지 않아 설치가 중단되면 오류 문구를 기록해 [제보](docs/ISSUE_REPORT_KO.md)해 주세요. 정식 설정으로 설치한 차량에서의 정차·주행 시험은 남아 있습니다. [검증 범위](docs/VERIFICATION_KO.md)

[파일 지문 확인](docs/PUBLIC_RELEASE_KO.md) 후 다음 순서로 설치합니다.

1. **현재 설치 상태를 확인합니다.** 구형 단풍 `0.8.0` 계열이나 구형 Leafia 사용자는 [순정 복원이 필요한 경로](docs/INSTALL_AND_SAFEMODE_KO.md#1-내-차-상태에-맞는-설치-경로-찾기)를 먼저 따르세요.
2. **NEMESIS 1.17.2 이상**을 설치하거나 업데이트한 뒤 헤드유닛을 한 번 재부팅합니다. 내장 Wi-Fi가 없다면 [USB Wi-Fi 준비 사항](docs/INSTALL_AND_SAFEMODE_KO.md#24-무선-연결용-usb-wi-fi-준비-내장-wi-fi-미탑재-차량)을 확인하세요.
3. **빈 FAT32 USB 최상위에 설치 ZIP 하나만** 압축 해제합니다. GitHub의 `Source code` 압축 파일과 관리 앱 APK는 설치 USB로 사용할 수 없습니다.
4. 정차 상태에서 [설치 절차](docs/INSTALL_AND_SAFEMODE_KO.md)를 따릅니다. 설치가 끝날 때까지 전원을 끄거나 USB를 분리하지 마세요. 설치 후 NEMESIS에는 `1.0.1.7`로 표시됩니다.

## 연결과 복구

- **첫 연결과 설정** — [무선 연결 확인표](docs/CONNECTION_CHECK_KO.md)와 [관리 앱 사용법](docs/USER_GUIDE_KO.md)을 참고하세요. 업데이트하거나 저장된 설정이 있는 상태에서 재설치하면 기존 공조·테마 선택을 유지합니다. 앱에서 **기본값 복원**을 누르면 CarPlay 공조·테마와 AA 순정 차선 안내는 꺼지고 AA 공조는 켜집니다.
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

미확인 차종의 호환성을 확인하거나 다른 펌웨어를 비교할 때 사용합니다. 조사 권한이 있는 차량에서 지정된 순정 앱·라이브러리·프레임워크·설정 파일과 펌웨어 정보를 USB에 복사합니다. `/system`은 읽기 전용으로 접근하며 전체 펌웨어, 비밀키, 사용자 로그를 수집하지 않습니다.

**추출 범위**도 먼저 확인하세요. 내비 분석용 `libExSLNavi.so`와 `libExSLAndroidJNI.so`를 내비 앱의 `BIN` 폴더 등 [지정된 경로](packaging/stock-extract/README_KO.txt)에서 찾아 `stock-extras/`에 따로 복사합니다. 조사 권한이 있고 이 범위에 동의할 때만 실행하세요. 일반 오류 제보에는 이 도구가 필요하지 않습니다.

1. 패치가 적용된 상태라면 [순정 상태로 부팅](docs/INSTALL_AND_SAFEMODE_KO.md#71-안전-모드-전환-순정-부팅-및-복귀)합니다. LivePatch가 활성화되어 있으면 추출이 중단됩니다.
2. 별도의 빈 FAT32 USB 최상위에 추출 ZIP만 풉니다. 정차 후 NEMESIS에서 실행을 승인하고 완료 안내가 나올 때까지 기다립니다.
3. PC에서 `DANPUNG-STOCK/RESULT_KO.txt`와 `collected.txt`를 확인합니다. ‘일부 없음’ 또는 `FAIL`이면 빌드 전에 필수 파일과 지문을 확인하세요. 원본은 비공개로 보관하세요. [미확인 차종 제보 방법](docs/ISSUE_REPORT_KO.md#stock)에 따라 제공 가능한 파일을 골라 별도 ZIP으로 묶어 주세요.

## 개발과 기여

[Native 범용 설치본의 조립·검증](docs/technical/native-dex-porter.md) · [새 설치와 기본값 복원](docs/USER_GUIDE_KO.md#native-trial) · [변경 기록](docs/CHANGELOG_KO.md) · [검증 범위](docs/VERIFICATION_KO.md#r7-scope)

[기여 방법](CONTRIBUTING.md) · [작업 시작 순서](AGENTS.md#새-작업-시작) · [Windows · Linux · macOS 빌드](docs/BUILD_HOSTS_KO.md) · [구현과 아키텍처](docs/technical/PROJECT_GUIDE_KO.md) · [다른 차종 포팅](docs/PORTING_KO.md)

공개 소스만으로 Python 3.11 이상과 JDK 17에서 핵심 모듈과 합성 예제를 검사할 수 있습니다. [첫 실행 명령](docs/BUILD_HOSTS_KO.md#2-공개-체크아웃-첫-실행)과 [관리 앱 빌드 정보](toolchain/manager/release.json)를 확인하세요.

## 저작권 및 라이선스

Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)

단풍은 Bryan C Lieberman(VysseCodes)의 **HMG Leafia Plus**를 기반으로 하며 xwtk의 **NEMESIS**, CarPlay Ultra-Lite/LIVI, open-android-auto/aasdk의 공개 자료를 사용하거나 참고했습니다. 차량 공조에는 순정 서비스를 사용하며 자체 CAN 프레임을 송신하지 않습니다.

단풍 자체 코드는 `GPL-3.0-or-later`입니다. DiPlay와 상류 xcertplay 파생 코드를 정적으로 연결한 `libDCarPlay.so`와 이를 포함한 설치 USB ZIP에는 `GPL-3.0-only`가 적용됩니다. 전체 대응 소스는 같은 버전·커밋의 공개 저장소에서 제공합니다.

[저작자 및 라이선스 상세](THIRD_PARTY.md) · [출처 고지](NOTICE.md) · [GNU GPL v3 전문](LICENSE) · [GNU AGPL v3 전문](LICENSES/AGPL-3.0.txt)
