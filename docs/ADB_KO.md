# Android Auto 공조 레일 ADB 명령

[켜기](#켜기) · [끄기와 복구](#끄기와-복구) · [설치 안내와 적용 화면](INSTALL_AND_SAFEMODE_KO.md#aa-hero-adb) · [관리 앱 사용법](USER_GUIDE_KO.md)

**대상은 차량에 연결할 Android 스마트폰입니다.** PC에서 실행합니다. Android Auto 화면 양쪽에 공조 레일(Hero)을 표시하려는 경우에만 사용하는 선택 설정입니다. 일반 무선 연결과 CarPlay, [AA의 순정 차선과 추천 추정](USER_GUIDE_KO.md#계기판-차선), [도착·터널 보정](USER_GUIDE_KO.md#안내-보정-알고리즘-기반)에는 필요하지 않습니다. 휴대전화·Google Play 서비스 버전에 따라 적용되지 않거나 동기화 후 풀릴 수 있습니다.

## 준비

1. 정차 상태에서 Android Auto 연결을 종료합니다. 스마트폰의 USB 디버깅을 켜고 PC와 데이터 케이블로 연결합니다.
2. PC에 Android SDK Platform-Tools를 준비합니다. `adb`가 명령 검색 경로에 없으면 실행 파일이 있는 폴더에서 Windows PowerShell은 `.\adb.exe`, macOS·Linux는 `./adb`로 아래 명령의 첫 단어를 바꿉니다.
3. 다음 명령을 실행하고 본인 스마트폰에서 이 PC의 디버깅을 허용합니다. 대상 한 대가 `device` 상태일 때만 진행합니다. `unauthorized`라면 승인 후 다시 확인합니다. 여러 대가 보이면 다른 기기를 분리합니다. 기기 식별자가 있는 출력을 공개하지 마세요.

```sh
adb devices
```

## 켜기

두 줄을 순서대로 실행합니다. 첫 명령은 한 줄이며, 바깥 큰따옴표와 `--es user '*'`의 작은따옴표를 그대로 유지하세요. 두 번째 명령은 실행 중인 Android Auto를 종료합니다.

```sh
adb shell "am broadcast -a com.google.android.gms.phenotype.FLAG_OVERRIDE --es package com.google.android.projection.gearhead --es user '*' --esa flags HeroFeature__enabled,HeroFeature__car_controls_enabled,HeroFeature__force_hero_layout,HeroFeature__herosim_enabled,HeroFeature__herosim_hmg_temp_enabled,SystemUi__compat_mode_kill_switch --esa values true,true,true,false,false,false --esa types boolean,boolean,boolean,boolean,boolean,boolean com.google.android.gms"
adb shell am force-stop com.google.android.projection.gearhead
```

차량의 단풍 앱에서 <strong>공통 설정 → 공조 → AA 공조 · CarPlay 공조 및 테마(S2)</strong>가 켜져 있는지 확인하세요. 기본값은 켜짐입니다. [와이드 순정 분할](USER_GUIDE_KO.md#factory-split)에서는 **Android Auto → 분할 화면 공조 강제 요청**도 켭니다. 휴대전화를 다시 연결한 뒤 화면 양쪽의 레일을 확인하세요. 특정 버튼만 사용할 수 없으면 정차 후 [진단 → 공조](USER_GUIDE_KO.md#seat-check)에서 해당 항목을 확인합니다.

## 끄기와 복구

차량에서 <strong>[공통 설정 → 공조](USER_GUIDE_KO.md#shared-climate)</strong>를 끄고 다시 연결하면 AA 6.1은 유지하고 AA 공조 레일과 CarPlay 공조·테마를 함께 끕니다. 저장한 배치는 남습니다. AA 순정 분할에서만 레일을 숨기려면 **분할 화면 공조 강제 요청**만 끄세요. 차량 설정을 변경할 때는 PC가 필요 없습니다.

**스마트폰의 강제 설정까지 해제**하려면 아래 세 줄을 순서대로 실행합니다. `CLEAR_FLAG_OVERRIDES`는 Android Auto 패키지 단위이므로 같은 패키지에 별도로 설정한 다른 실험값도 지워질 수 있습니다.

```sh
adb shell "am broadcast -a com.google.android.gms.phenotype.FLAG_OVERRIDE --es package com.google.android.projection.gearhead --es user '*' --esa flags HeroFeature__enabled,HeroFeature__car_controls_enabled,HeroFeature__force_hero_layout,HeroFeature__herosim_enabled,HeroFeature__herosim_hmg_temp_enabled,SystemUi__compat_mode_kill_switch --esa values false,false,false,false,false,false --esa types boolean,boolean,boolean,boolean,boolean,boolean com.google.android.gms"
adb shell "am broadcast -a com.google.android.gms.phenotype.CLEAR_FLAG_OVERRIDES --es package com.google.android.projection.gearhead --es user '*' com.google.android.gms"
adb shell am force-stop com.google.android.projection.gearhead
```

다시 연결해 상태를 확인합니다. 디버깅이 더 필요하지 않으면 스마트폰의 USB 디버깅을 끕니다. 따옴표 관련 원리는 [기술 설명](technical/climate-theme.md)에서 확인할 수 있습니다.

## 공조 레일이 보이지 않을 때

**단풍 → 진단 → 이번 연결의 적용 결과**에서 영상 크기와 공조 채널 상태를 확인하세요. 와이드 분할 중 휴대전화가 낮은 해상도를 선택하면 공조 요청을 켜도 레일이 보이지 않을 수 있습니다. **Android Auto → 공조 상태**에서 현재 연결을 확인하세요. 왼쪽 메뉴에 **공조 꺼짐**이 표시되면 공통 공조 설정을 확인하고, **공조 일시 중지**가 표시되면 보호 상태와 안내 문구를 확인하세요. 정차한 상태에서 다시 연결해 보세요. 스마트폰 ADB 명령을 반복할 필요는 없습니다.

[설치 조건](../README.md#지원-차량)과 [앱의 Android Auto 설정](USER_GUIDE_KO.md#android-auto)을 다시 확인하세요. 연결 자체가 안 되는 경우와 연결 후 공조 레일만 보이지 않는 경우를 구분해 [문제 제보 안내](ISSUE_REPORT_KO.md)를 따라 주세요. 휴대전화 기종, Android·Android Auto 버전, 차량의 펌웨어, 단풍 버전과 설치 파일명(예시 `Danpung_1.0.3-r4_Native_Install.zip`), Android Auto 공조 설정을 적으면 도움이 됩니다. [문제가 발생한 구간의 로그](ISSUE_REPORT_KO.md#logs)를 함께 보내 주세요. `adb devices`에 나온 기기 식별자 등은 가려 주세요.
