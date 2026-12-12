# 단풍 · Danpung

단풍은 국내형 현대·기아 Gen5W 내비게이션에서 **무선 Apple CarPlay와 Android Auto**를 사용할 수 있게 하는 오픈소스 패키지입니다. 지원 차량에서는 스마트폰의 길안내와 추천 차선을 계기판과 HUD에서 확인하고, 지도를 보면서 화면 양쪽의 공조 버튼으로 온도를 조절할 수 있습니다.

**[설치 파일 선택](#설치-파일-선택)** · **[설치·업데이트](docs/INSTALL_AND_SAFEMODE_KO.md)** · [관리 앱 사용법](docs/USER_GUIDE_KO.md) · [안전 모드·복구](docs/INSTALL_AND_SAFEMODE_KO.md#71-안전-모드-전환-순정-부팅-및-복귀) · [0.9.7-r6 변경 사항](docs/CHANGELOG_KO.md)

**[Android Auto 공조 ADB 명령](docs/ADB_KO.md)** · [켜기](docs/ADB_KO.md#켜기) · [끄기와 복구](docs/ADB_KO.md#끄기와-복구)

[개발자용 Stock Extractor 안내](#stock-extractor) · [차종 포팅](docs/PORTING_KO.md) · [개발과 기여](#개발과-기여)

## 단풍으로 달라지는 화면

### 무선 CarPlay · Ultra-Lite 기반 공조와 세로 테마

![아이오닉 5의 무선 CarPlay 화면. 왼쪽에 세로 앱 도크, 양쪽에 23도로 설정된 온도 조절 버튼, 오른쪽에 음악 재생 카드가 보입니다.](docs/images/cp-climate-theme.png)

운전석과 동승석 온도를 화면 양쪽에서 조절하고 왼쪽 도크에서 앱을 전환할 수 있습니다. 아이오닉 5 와이드 화면 예시이며 지도는 가렸습니다.

이 기능은 **iOS 26 이상**이 필요하며 새로 설치하면 꺼져 있습니다. [단풍 앱의 CarPlay 설정](docs/USER_GUIDE_KO.md#carplay)에서 **CarPlay 공조 · 테마**를 켠 뒤 무선으로 다시 연결하세요.

### Android Auto · 공조 레일

![Android Auto 화면 양쪽에 운전석과 동승석 공조 버튼이 표시된 예시](docs/images/aa-climate-hero.png)

차량 사양에 따라 온도, 시트 열선·통풍, 핸들 열선 등을 지도 옆에 배치할 수 있습니다. **무선 연결만 사용할 때는 ADB 설정이 필요 없습니다.** 공조 레일을 사용하려면 단풍 앱의 연결 버전을 **6.1**로 두고 [스마트폰 설정](docs/ADB_KO.md#켜기)을 확인하세요.

### 단풍 앱 · Android Auto 설정

![단풍 앱의 Android Auto 설정. 연결 버전 6.1, 오디오 버퍼 기본, 화면 밀도 216 DPI, 공조 켜짐과 스마트 시트 기준 18도가 표시됩니다.](docs/images/auto.png)

[Android Auto 설정](docs/USER_GUIDE_KO.md#android-auto)에서 화면 밀도와 오디오 버퍼를 조정하고 공조 버튼을 배치할 수 있습니다. **스마트 시트**는 바깥 기온에 따라 열선과 통풍 중 어느 버튼을 먼저 보여 줄지 정합니다. 사진은 `0.9.7-r4`의 설정 예시입니다.

## 지원 차량

정식판 **0.9.7-r6**에서 설치 파일을 검증한 국내형 Gen5W 조합입니다. 차량의 소프트웨어 버전에서 `V039` 또는 `V040`과 마지막 여섯 자리를 함께 확인하세요.

| 차종 | V039 · 260902 | V040 · 261103 |
|---|:---:|:---:|
| 아이오닉 5 | 지원 | 지원 |
| 캐스퍼 | 지원 | 지원 |
| 투싼 하이브리드 | 지원 | 지원 |
| 아이오닉 6 (2023) | 지원 | 미등록 |

> [!IMPORTANT]
> 위 표는 PC 검사와 순정 펌웨어 복원으로 확인한 설치 범위입니다. **0.9.7-r6의 정차·주행 시험은 전 차종에서 대기 중입니다.** 이전 버전의 실차 시험은 국내형 아이오닉 5에서만 진행했습니다. [상세 검증 범위](docs/VERIFICATION_KO.md)

## 설치 파일 선택

[**0.9.7-r6 릴리스**](https://github.com/WSLE816/Danpung/releases/tag/v0.9.7-r6)의 **Assets**에서 설치 ZIP 하나와 `SHA256SUMS`를 받으세요. Fast와 Universal 모두 무선 CarPlay, Android Auto와 단풍 관리 앱을 포함합니다. **Fast**는 해당 차종에 미리 준비한 패치를 적용합니다. **Universal**은 차량의 순정 파일을 확인한 뒤 호환되는 패치를 만듭니다.

| 차량과 펌웨어 | 릴리스에서 받을 파일 |
|---|---|
| 위 표의 지원 조합 7개 중 하나 | **Fast 권장** · `Danpung_0.9.7-r6_Fast_Install.zip` |
| 그 밖의 국내형 Gen5W V039 이상 | **Universal** · `Danpung_0.9.7-r6_Universal_Install.zip` |

**두 ZIP을 함께 설치하지 마세요.** 미등록 차량은 동작이 확인되지 않았으며 호환성 검사에서 설치가 중단될 수 있습니다. [차종별 펌웨어 표기](docs/INSTALL_AND_SAFEMODE_KO.md#23-지원-차량-안내)와 [파일 지문 확인 방법](docs/PUBLIC_RELEASE_KO.md)을 먼저 확인하세요.

1. **현재 설치 상태를 확인합니다.** 구형 단풍 `0.8.0` 계열이나 구형 Leafia 사용자는 [순정 복원이 필요한 경로](docs/INSTALL_AND_SAFEMODE_KO.md#1-내-차-상태에-맞는-설치-경로-찾기)를 먼저 따르세요.
2. **NEMESIS 1.17.2 이상**을 설치하거나 업데이트한 뒤 헤드유닛을 한 번 재부팅합니다. 내장 Wi-Fi가 없다면 [USB Wi-Fi 준비 사항](docs/INSTALL_AND_SAFEMODE_KO.md#24-무선-연결용-usb-wi-fi-준비-내장-wi-fi-미탑재-차량)을 확인하세요.
3. **빈 FAT32 USB 최상위에 설치 ZIP 하나만** 압축 해제합니다. GitHub의 `Source code` 압축 파일과 관리 앱 APK는 설치 USB로 사용할 수 없습니다.
4. 정차 상태에서 [설치 절차](docs/INSTALL_AND_SAFEMODE_KO.md)를 따릅니다. 설치가 끝날 때까지 전원을 끄거나 USB를 분리하지 마세요. 설치 후 NEMESIS에는 `0.9.7.6`으로 표시됩니다.

## 연결과 복구

- **첫 연결과 설정** — [무선 연결 확인표](docs/CONNECTION_CHECK_KO.md)와 [관리 앱 사용법](docs/USER_GUIDE_KO.md)을 참고하세요. 정식판을 새로 설치하면 CarPlay 공조·테마는 꺼져 있습니다.
- **진단 기록** — 관리 앱의 **기록 → USB 저장**을 사용하세요. 공개 이슈에는 원본 로그와 차량·기기 식별 정보를 올리지 마세요.

## 공용 안전 모드 USB

단풍 앱이 열리면 먼저 **진단 → 안전 모드 전환** 또는 **안전 모드 해제**를 사용하세요. USB가 필요할 때는 아래에서 한 파일만 골라 [공용 USB 체크섬](artifacts/usb/SHA256SUMS)을 확인한 뒤 별도의 빈 FAT32 USB에 풉니다.

| 다운로드 | 용도 |
|---|---|
| [안전 모드 ON](artifacts/usb/Danpung_SafeMode_On_USB.zip) | 앱에 들어가기 어려울 때 NEMESIS LivePatch 전체를 일시 정지하고 순정 상태로 부팅 |
| [안전 모드 OFF](artifacts/usb/Danpung_SafeMode_Off_USB.zip) | 문제 원인을 해결한 뒤 NEMESIS 확인 화면에서 수동 안전 모드를 해제하고 재부팅 요청 |

두 파일은 단풍 버전에 관계없이 NEMESIS의 USB 처리와 LivePatch 기능을 사용합니다. **OFF는 실차 미검증**이며, 다른 패치도 다시 적용될 수 있습니다. [복구 절차와 한계](docs/INSTALL_AND_SAFEMODE_KO.md#71-안전-모드-전환-순정-부팅-및-복귀)를 먼저 확인하세요.

## Stock Extractor

**[Stock Extractor](artifacts/usb/Danpung_StockExtractor_USB.zip)는 개발자용 도구입니다.** 수집 범위는 그대로입니다. 새 차종을 포팅하거나 펌웨어 버전 사이의 차이를 조사할 때 쓰며, 단풍 설치·업데이트·안전 모드 전환에는 필요하지 않습니다.

> [!WARNING]
> 기본 설정에서는 주요 순정 파일과 함께 **전체 `/system`, 펌웨어 해석용 비밀키, 진단 로그**를 수집합니다. 로그에 위치, 기기 식별자, 네트워크 연결 정보가 남을 수 있습니다.

### 개발에 필요한 자료

| 작업 | 확인할 자료와 한계 |
|---|---|
| 새 차종 포팅 | 차종·펌웨어별 순정 앱, 라이브러리, 설정 파일의 지문을 대조해 기존 패치를 적용할 수 있는지 판단합니다. [차종 포팅 가이드](docs/PORTING_KO.md) |
| 공식 업데이트와 차량 파일 비교 | 암호화된 업데이트 자료는 해석할 권한과 해당 자료에 맞는 키가 필요할 수 있습니다. 차량에서 읽은 파일만으로 공식 업데이트의 내용까지 동일하다고 판정할 수 없습니다. |
| 연결·화면 오류 제보 | 먼저 관리 앱의 **기록 → USB 저장**을 사용하세요. [문제 제보 안내](CONTRIBUTING.md#문제를-제보할-때)에 따라 재현 순서와 증상을 정리합니다. |

공개 소스의 [순정 파일 전용 도구](packaging/stock-extract/)는 별개입니다. 차종 포팅에 쓰는 `/system`의 지정 파일과 펌웨어 식별 정보를 복사하며, 펌웨어 비밀키와 진단 로그는 수집하지 않습니다. [순정 입력 준비와 검증](docs/PRIVATE_VAULT_SETUP_KO.md)에서 공개 도구의 범위를 확인할 수 있습니다.

### 자료 보관과 문제 제보

- 본인이 소유하거나 명시적으로 조사 권한을 받은 차량의 자료만 다루세요. 원본과 수집 결과는 Git 저장소와 자동 동기화 폴더 밖에 두고 접근 권한을 제한하세요.
- **이슈와 PR에는** 차종·연식, 소프트웨어 버전, 단풍 버전, 재현 순서, 기대한 동작과 실제 증상을 적으세요. 필요한 경우 식별 정보를 가린 오류 메시지만 인용하세요.
- **추출 결과 폴더나 ZIP, 펌웨어 원본, 키 파일·키 값, 원본 로그는 공유하지 마세요.** 화면 사진도 차량번호·VIN, 계정, 위치, 기기명과 주소가 보이지 않는지 확인하세요.

## 개발과 기여

[기여 방법](CONTRIBUTING.md) · [작업 시작 순서](AGENTS.md#새-작업-시작) · [Windows · Linux · macOS 빌드](docs/BUILD_HOSTS_KO.md) · [구현과 아키텍처](docs/technical/PROJECT_GUIDE_KO.md) · [다른 차종 포팅](docs/PORTING_KO.md)

공개 소스만으로 Python 3.11 이상과 JDK 17에서 핵심 모듈과 합성 예제를 검사할 수 있습니다. [첫 실행 명령](docs/BUILD_HOSTS_KO.md#2-공개-체크아웃-첫-실행)과 [관리 앱 빌드 정보](toolchain/manager/release.json)를 확인하세요.

## 저작권 및 라이선스

Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)

단풍은 Bryan C Lieberman(VysseCodes)의 **HMG Leafia Plus**를 기반으로 하며 xwtk의 **NEMESIS**, CarPlay Ultra-Lite/LIVI, open-android-auto/aasdk의 공개 자료를 사용하거나 참고했습니다. 차량 공조에는 순정 서비스를 사용하며 자체 CAN 프레임을 송신하지 않습니다.

단풍 자체 코드는 `GPL-3.0-or-later`입니다. DiPlay와 상류 xcertplay 파생 코드를 정적으로 연결한 `libDCarPlay.so`와 이를 포함한 설치 USB ZIP에는 `GPL-3.0-only`가 적용됩니다. 전체 대응 소스는 같은 버전·커밋의 공개 저장소에서 제공합니다.

[저작자 및 라이선스 상세](THIRD_PARTY.md) · [출처 고지](NOTICE.md) · [GNU GPL v3 전문](LICENSE) · [GNU AGPL v3 전문](LICENSES/AGPL-3.0.txt)
