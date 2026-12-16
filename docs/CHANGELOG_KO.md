# 단풍 0.9.9-r5 변경 기록

<a id="r5-preview"></a>
<a id="release-099r5"></a>

국내형 현대·기아 표준형 5W(Gen5W) V039·V040은 **Native 설치 ZIP 하나**를 사용합니다. NEMESIS에는 `0.9.9.5`로 표시되며 단풍 관리 앱은 v54입니다. [이전 버전 0.9.8-r11](#release-098r11)에서 업데이트할 때도 같은 ZIP을 사용하세요.

## 설치 파일 선택

[0.9.9-r5 릴리스](https://github.com/WSLE816/Danpung/releases/tag/v0.9.9-r5)에서 `Danpung_0.9.9-r5_Native_Install.zip`과 `SHA256SUMS`를 받으세요. [파일 지문](PUBLIC_RELEASE_KO.md)을 확인한 뒤 빈 FAT32 USB의 최상위에 설치 ZIP만 풉니다. NEMESIS 1.17.2 이상이 필요합니다.

이제 Fast와 Universal 중 하나를 고를 필요가 없습니다. 단풍의 [ARM 포터](technical/native-dex-porter.md)가 차량의 순정 파일을 읽고 펌웨어 세대에 맞는 규칙으로 앱 7개를 변환합니다. 기아 EV6 국내형 V040을 포함해 [8개 조합](VERIFICATION_KO.md#r5-scope)에서 순정 파일로 복원 결과를 확인했습니다. 목록에 없는 국내형 V039·V040도 검사하며, 조건이 맞지 않으면 설치를 중단합니다. V041 이상은 설치할 수 없습니다.

[차량과 펌웨어 확인](../README.md#지원-차량) · [설치와 업데이트](INSTALL_AND_SAFEMODE_KO.md) · [관리 앱 사용법](USER_GUIDE_KO.md) · [Android Auto 공조 ADB 명령](ADB_KO.md)

## 달라진 점

| 영역 | 달라진 점 |
|---|---|
| 무선 전환 | [기기를 전환할 때](technical/connection-handover.md) 선택한 기기와 현재 연결 상태를 함께 확인합니다. 전원 상태가 바뀌면 이전 연결의 대기 요청과 공조 명령이 다음 세션으로 넘어가지 않도록 처리합니다. |
| 주야간 테마 | [자동 모드](technical/climate-theme.md#차량-조명에-따른-테마-전환)는 Android Auto와 CarPlay에서 순정 화면 설정과 현재 조명 상태를 먼저 읽습니다. 순정 지도를 따로 열 필요가 없습니다. |
| 공조 | 연결 직후 핸들·뒷유리 열선의 현재 값이 비어 있으면 Android Auto와 CarPlay에서 차량에 다시 조회합니다. CarPlay의 전체 공조 화면에서 선택 가능한 항목과 사용자 프리셋은 유지합니다. |
| 길 안내 | CarPlay에서 회전 종류가 명확하지 않을 때 [근접 안내 방향](technical/packet-analysis.md#개발판의-carplay-주-안내-판정)을 원래 각도에 가까운 45° 단위로 보정합니다. |
| USB 로그 저장 | 이전 기록을 정리하는 중에 수집을 요청하면 잠금이 풀릴 때까지 최대 1초 재시도합니다. 정리를 마친 뒤 기록 준비를 알립니다. |

## 설치 후 확인할 점

- 새로 설치하면 **CarPlay 공조·테마와 무선 연결 안정화**가 켜집니다. 개발 모드와 로그는 꺼져 있습니다. 업데이트하면 기존 공조·테마 선택을 유지합니다. [단풍 앱](USER_GUIDE_KO.md#native-trial)에서 **기본값 복원**을 누르면 공조·테마는 꺼집니다.
- 정식 설정의 실차 설치·재부팅·주행 시험은 남아 있습니다. [검증 범위](VERIFICATION_KO.md)에서 호스트 검사와 차량 관찰을 구분해 확인할 수 있습니다.

[기술 변경 내역과 검증 기준](changelogs/0.9.9-r5_DETAILS_KO.md) · [공용 안전 모드 USB](../README.md#공용-안전-모드-usb) · [포팅용 순정 파일 추출 도구](../README.md#stock-extractor)

<a id="release-098r11"></a>

## 정식판 0.9.8-r11

[이전 버전의 변경 기록](changelogs/0.9.7-r6_to_0.9.8-r11_KO.md) · [Fast·Universal 설치 파일](https://github.com/WSLE816/Danpung/releases/tag/v0.9.8-r11) · [버전별 보관함](changelogs/README.md)

<details>
<summary>개발자용 비교 자료</summary>

### 앱별 포터 신규 클래스 수

두 세대의 포터 명세에서 신규 클래스는 각각 `0.9.8-r11`의 369개에서 `0.9.9-r5`의 372개로 늘었습니다. [앱별 집계와 확인 방법](changelogs/0.9.9-r5_DETAILS_KO.md#앱별-포터-신규-클래스-수)

### 정식 출고 ZIP

`v0.9.9-r5` 주석 태그와 릴리스의 `SHA256SUMS`에 Native 설치 ZIP의 지문 한 줄을 기록합니다. [버전과 파일 확인 방법](PUBLIC_RELEASE_KO.md)

</details>
