# 국내형 V040(261103)의 순정 입력과 포팅

<a id="100-r2-개발판의-아이오닉-6"></a>

## 1.0.0-r4의 아이오닉 6 V040

등록 조합은 V039 4종과 V040 5종입니다. 초기 기록에 [기아 EV6](../../profiles/kia/cvev/kor/261103/profile.json)와 [현대 아이오닉 6](../../profiles/hyundai/ceev/kor/261103/profile.json)이 추가되었습니다. [현재 Native](native-dex-porter.md)는 국내형 Gen5W에서 모델과 앱별 규칙을 확인합니다. 아래 과거 비교에서는 당시의 제품명 조건을 따릅니다.

| V040 모델 | 제품명 머리 | 활성 모델 | 입력 |
|---|---|---|---:|
| 기아 EV6 | `CVEV` 또는 `ECOKMC` | `cvev_kr` | [66개](../../profiles/kia/cvev/kor/261103/inputs.json) |
| 현대 아이오닉 6 | `CEEV` 또는 `ECOHMCSE` | `ceev_kr` | [67개](../../profiles/hyundai/ceev/kor/261103/inputs.json) |

- 아이오닉 6은 `KOR`, `0000` 또는 `S5W_M`, `V040.001.261103` 조합을 확인합니다. 등록 판정에 활성 `ceev_kr`이 필요합니다. 공용 제품명의 다른 활성 모델을 아이오닉 6으로 간주하지 않습니다.
- 차량 추출 목록의 개별 제품명과 `build.prop`의 공용 제품명이 다를 수 있습니다. [프로필](../../profiles/hyundai/ceev/kor/261103/profile.json)의 등록 제품 쌍과 활성 모델을 [차량 판정](../../src/d-native/crates/d-core/src/ctl/platform.rs)이 함께 확인하고, 실제 파일 지문은 [순정 대조](../../tools/stock_map.py)로 비교합니다. 공통 지역의 빈 `featurexml.cfg`는 활성 모델 근거로 쓰지 않습니다.
- 차량에서 확보한 67개는 프로필 기준 22개, 프레임워크 ODEX 42개와 추가 입력 3개입니다. V040 아이오닉 5와 앱 7개의 ODEX 중 `Iap2ServerApp`만 같습니다. 나머지 6개는 각각 새 지문으로 대조합니다.
- 순정 9개 조합에서 7개 앱씩 ARM 출력과 Java 기준 DEX 63개를 대조합니다. 실제 장치에서 얻은 파일로 검증한 범위와 공식 펌웨어 매체의 전체 이미지 대조, 차량에서의 무선 연결 결과는 구분합니다. [USB Wi-Fi 선택 기준](usb-wifi-packages.md)

## 0.9.8-r11 당시 세 차종의 기준

단풍 `0.9.8-r11`은 아이오닉 5, 캐스퍼, 투싼 하이브리드의 V040 입력을 등록했습니다. 각 프로필의 `profile.json`에는 순정 22파일, `inputs.json`에는 이식에 사용할 전체 빌드 입력의 SHA-256이 있습니다. [검증 범위](../VERIFICATION_KO.md)

> 아래 표는 당시의 세 프로필 기준입니다. 당시 Universal은 등록되지 않은 국내 V040 조합도 검사했습니다. 실제 설치에는 펌웨어·활성 모델, 패치 지점, 순정 파일 검사가 필요했습니다. V041 이상은 전용 팩이 없어 설치를 거부했습니다. 현재 Native의 판정은 [다른 세대의 확인 방법](native-dex-porter.md#102-r7의-앱별-세대-판정)을 따릅니다.

| 프로필 | 활성 모델 | 제품명 머리 | 입력 |
|---|---|---|---:|
| [아이오닉 5](../../profiles/hyundai/neev/kor/261103/profile.json) | `neev_kr` | `NEEV`, `ECOHMC` | 66 |
| [캐스퍼](../../profiles/hyundai/ax1/kor/261103/profile.json) | `ax1_kr` | `AX1`, `HYUNDAI` | 66 |
| [투싼 하이브리드](../../profiles/hyundai/nx4/kor/261103/profile.json) | `nx4_kr` | `NX4`, `HYUNDAI` | 67 |

세 차종 모두 `<제품명>.KOR.{0000,S5W_M}.V040.001.261103` 형식과 활성 모델의 조합을 확인합니다. 입력에 `lib/libc.so`가 포함되며 투싼은 `onebin/nx4hev_kr/featurexml.cfg`도 검사합니다. AX1과 NX4의 관리 ODEX 7개와 대상 네이티브 5개는 각각 서로 바이트가 같습니다. 빌드 체인은 각 차종의 프레임워크와 순정 이미지를 개별 검사합니다.

## 7개 앱의 펌웨어별 이식

단풍은 NEEV V039의 검증된 관리 DEX를 기준으로 V040의 iAP2·DiPO·GPM·Bluetooth 변경을 순정 메서드에 옮기고, 문자열로 찾는 대상까지 확인합니다. 변경된 메서드와 추가 클래스에는 대상 펌웨어의 Dalvik 검증을 적용합니다. [iAP2 이식](../../tools/port_neev040_iap2.py) · [관리 앱 이식](../../tools/port_neev040_apps.py) · [이식 및 검증 진입점](../../tools/build_neev040.py)

당시 Universal ZIP에는 NEEV V039 기준 팩 28파일과 NEEV V040 기준 팩 28파일(합계 56파일)이 있었습니다. `DCore hook pre`가 두 팩의 목록·내용을 대조하고 설치가 허용된 V039·V040에 각각 해당 세대 팩을 `files/porter`로 원자 게시했습니다. `compat` 차량도 같은 규칙을 따랐습니다. NEMESIS 1.17.2는 설치 전 훅이 성공한 후 `lp_prepare`에서 동일한 7개 `engine=dex` 슬롯을 실행합니다. 포터 앵커가 대상 순정 파일과 일치하지 않으면 `lp_commit` 전에 설치 전체가 중단되어 `/system`을 변경하지 않습니다(Fail-Closed). 차량 펌웨어가 V039에서 등록된 V040으로 바뀌면 설치 ZIP을 다시 적용해야 했습니다. 이 세대별 기준 팩은 지금도 [Native 결과](native-dex-porter.md#재현과-검증)를 대조하는 데 씁니다. [NEMESIS 설치 순서](https://github.com/xwtk/hmg_nemesis/blob/96fb4fd8d65a7fa3fd25c4a3ce8b670da5450456/NEMESIS%20Source/native/pkg.c#L701-L726)

당시 조립한 구성은 다음과 같습니다. 현재 소스는 이 설치본을 만들지 않습니다.

| 구성 | 펌웨어 범위 | 선택자 수 · `os` 바이트 | 관리 앱 데이터 |
|---|---|---:|---|
| Fast | V039 4종, V040 3종 | 24 · 751 | 순정 지문별 관리 델타 34개 |
| Universal | 국내 V039·V040 등록 프로필 및 호환 후보 | 16 · 470 | 두 세대 팩 총 56파일 중 해당 세대 28파일 게시 |
| NEEV V040 Fast 시험 | NEEV V040 단일 | 4 | 고유 LPD1 7개 |
| NEEV Fast 시험 | NEEV V039·V040 | 8 · 251 | 관리 델타 14개 |
| NEEV+AX1 Fast 시험 | NEEV·AX1 V039·V040 | 16 · 503 | 관리 델타 28개 |

## WSL 및 Windows 네이티브 재현하기

당시 ZIP을 재현할 때는 [`v0.9.8-r11`](https://github.com/WSLE816/Danpung/releases/tag/v0.9.8-r11) 태그의 소스와 안내를 사용합니다. 현재 소스에서 V040을 포함한 9개 조합을 조립하고 시험할 때는 [호스트별 빌드 절차](../BUILD_HOSTS_KO.md)를 따릅니다. [빌드 준비](../PRIVATE_VAULT_SETUP_KO.md)

출고 전에는 설치 ZIP의 [필수 CarPlay 회귀 목록](../../tests/core/cp_history_required.txt)과 누적 회귀 결과를 `--verify-receipt`로 확인하고 [사전·사후 검사](../../tools/workflow_preflight.py)를 실행합니다. 정차 시험에서는 신규 페어링과 재접속, 무선 연결 안정화의 다음 연결 적용, S0·S2 전환, 테마 보호 시 S1, 센터 지도의 주야간 전환과 핫스팟 유지 여부를 확인합니다. 주행·물리 버튼과 계기판·HUD, 장시간 로그 비교는 별도 시험입니다.
