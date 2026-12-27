# 국내 아이오닉 5 V039 순정 바이너리와 단풍 변경 근거

이 문서는 기준 차량 **국내형 현대 아이오닉 5 Gen5W (`NEEV.KOR.S5W_M.V039.001.260902` / 공유 이미지 `ECOHMC.KOR.0000.V039.001.260902`)**(및 `NEMESIS 1.17.2+` `engine=dex` 지문 팩과 네이티브 구조 포터로 설치 지원하는 공식 국내형 V039 프로필 **캐스퍼 `ax1_kr` · 투싼 하이브리드 `nx4_kr` · 아이오닉 6 `ceev_kr`** — 실차 테스트 수준 ③·④는 국내형 아이오닉 5 `NEEV`에서만 수행했으며[당시 `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기], `AX1`·`NX4`·`CEEV`·구형 EV6 및 그 외 모든 차종은 설치 지원·호스트/순정 복원 검증 수준 ①·② 단계로 실차 테스트가 필요합니다)의 순정 시스템 파일과 단풍 **`0.9.5-r5`**(`package-version=0.9.5.5`) 최종 LivePatch 산출물 사이의 **모든 바이너리·클래스·메서드·오프셋·권한 XML·시스템 속성 변화**를 해부한 기술 기준서입니다. 당시 `0.9.5-r5` 패키지는 두 정적 ARMv7 Rust 실행기(`bin/lp-native-porter` 네이티브 5종 / `bin/lp-danpung` `featurexml`·감사·수동 저장공간)를 쓰며 통합 설치 ZIP에 네이티브 `.lpd`를 포함하지 않습니다(아래 `LPD1` 참조 기록은 호스트 복원 비교 근거이며, 현행 구조 매칭과 차종별 조각 검증 경로는 [Rust 실행기와 어셈블리 레시피](native-assembly-porter.md)에서 확인할 수 있습니다).

현행 `0.9.7-r3`은 `package-version=0.9.7.3`으로 출고합니다(`0.9.7-r2`부터 V039 포터의 신규 클래스 `N` 행은 앱별 바이트코드 폐포 적용으로 608개에서 466개로 축소). 직전 `0.9.7-r2` 기준 출력 지문과 아래 본문의 `0.9.5-r5` 실측표는 당시 비교 기준을 보존하며, 현행 `0.9.7-r3` 출력 지문은 각 프로필의 `porter-pins.json`과 `packaging/binary-pins.json`을 따릅니다. [앱별 클래스 수](../CHANGELOG_KO.md#앱별-포터-신규-클래스-수) · [V039 출력 지문](../../profiles/hyundai/neev/kor/260902/porter-pins.json) · [V040 출력 지문](../../profiles/hyundai/neev/kor/261103/porter-pins.json)

| 관리 앱 | NEEV V039 출력 | NEEV V040 출력 | 수정된 주요 동작 |
|---|---|---|---|
| `HKMC_GPM` | `2999930e78eb` | `a9b1c7b54d2f` | AA·차선 브리지의 앱 전용 `files/` 생성 |
| `HKMC_DiPO` | `8d3406d80b3d` | `2cc782582f1e` | CarPlay·차선 브리지 초기화, 공조 소켓 장기 불능 시 권한 전환 |
| `HKMC_Navi_ExSL` | `d64243f56e09` | `e4335a8c2c87` | 차선 브리지 초기화 |
| `Iap2ServerApp` | `f139896b1477` | `d25b9359419f` | iAP2·차선 브리지 초기화, 테마 요청 중 미바인딩 사유 게시 |

포터 팩의 `pack_sha256`은 V039 `98955799dc8128902c71923beb987a23f75c7b83e4967dc13f793d1e09ee9496`, NEEV V040 `269b7e9a07b9409bb100422cb60a97b582fc73c1469a86746dca98cfebeb0453`입니다. 네이티브 로거 수정은 단풍 실행기 `bin/DCore`에 들어갑니다. 이 파일의 SHA-256은 `37104dc7e77d644ca0d7c7583e5e84ca136457cfed6055ca56fb8def4e3a3819`입니다. [배포 바이너리 원장](../../packaging/binary-pins.json) · [기록 수명주기](manager-operations.md) · [브리지와 공조 권한](climate-theme.md)

- **바이너리 관찰**은 순정 시스템 루트와 현행 `bin/lp-native-porter`(네이티브 5종)·`bin/lp-danpung`(`featurexml.cfg`)·`NEMESIS 1.17.2` `engine=dex` 지문 팩(`files/porter/`) 및 참고 `.odex` `LPD1` 델타로 복원한 출력을 PC에서 정적 대조한 사실입니다.
- **정책**은 각 훅 지점이 호출하는 공개 단풍 소스(`src/`)의 판단 규칙입니다.
- **검증 한계:** 정적 호출 관계나 바이트 복원 일치만으로 특정 스마트폰 내비 앱의 차선 필드 송신 여부, 실차 계기판 표시 성공, 무선 간섭 환경에서의 끊김 감소를 증명할 수 없습니다. 실차 확인 절차는 [verification.md](verification.md)와 [../CONNECTION_CHECK_KO.md](../CONNECTION_CHECK_KO.md)를 참조하세요.
- **100% 1:1 항목별 변경 근거 원장:** 개별 smali 훅(`src/*/hooks/*.smali.inc` 193개, 별도 경로의 PR95·CarPlay 회전 조각 3개를 포함한 `src/` 전체는 196개), 네이티브 `.so` 단계·오프셋 사이트(**`30`단계[`6+14+6+4`] · `69`사이트[`9+35+16+9`]**), `profile.json` 22개 지문, `[patch.1..13]` `stop=` 목록, 권한 XML·속성, `packaging/files.json` `22`항목(9개 트램펄린 + `bin/DCore`; 구 `mksh` 5종 이력 포함), `src/*` 17모듈 각각의 개별 공학 근거는 [modifications/README.md](modifications/README.md) ([`gpm-and-dipo-hooks.md`](modifications/gpm-and-dipo-hooks.md) · [`navi-iap2-pp-bt-hooks.md`](modifications/navi-iap2-pp-bt-hooks.md) · [`native-config-and-runtime.md`](modifications/native-config-and-runtime.md))에서 확인할 수 있습니다.

---

## 1. 순정 Gen5W V039가 무선 프로젝션을 비활성화하는 4중 차단 구조

국내형 V039 헤드유닛의 시스템 앱(`HKMC_GPM`, `HKMC_DiPO`, `PhoneProjection`, `Iap2ServerApp`, `Bluetooth`, `HKMC_BtSettings`)에는 이미 해외형 무선 프로젝션 코드의 상당 부분이 컴파일되어 들어 있습니다. 순정 V039에서 무선 CarPlay·Android Auto가 잠겨 있는 이유는 다음 **4개 계층의 명시적 차단** 때문입니다.

| 차단 계층 | 순정 V039 상태 | 단풍 `0.9.5-r5` 하이브리드 LivePatch 해제 방식 |
|---|---|---|
| **1. 차종 기능 제외 목록** | `/system/onebin/{neev_kr,ax1_kr,nx4_kr,ceev_kr}/featurexml.cfg` (`neev_kr` `1,226 B` MD5 `6c739ea4…`, `ax1_kr` `1,524 B` MD5 `57a8e4c5…`, `nx4_kr` `1,269 B` MD5 `8970d999…`, `ceev_kr` `1,226 B` MD5 `6c739ea4…`)에 Android `PackageManager`가 부팅 시 권한 XML을 무시하도록 지시하는 **`-` 접두 제외 행 3개**가 기록됨 | `[patch.12]` (`engine=exec`, `optional=1`): `bin/lp-danpung cfg featurexml`이 아래 정확한 3행 앞에만 `#`을 붙여 주석 처리(다른 차종 행·줄바꿈 보존, 일치 행 없으면 `exit 10` 무출력) |
| **2. 무선 권한 XML 부재** | `/system/etc/permissions/`에는 순정 `com.hkmc.software.wifi.module.xml`(`83 B`)만 존재하고, Android Wi-Fi 하드웨어 및 HKMC 핫스팟·무선 AA·무선 CP 기능 선언 XML 4종이 아예 없음 | `[file.1..4]` (**`optional=1` 금지**): NEMESIS LivePatch `tmpfs` 심볼릭 링크 팜으로 `/system/etc/permissions/` 아래에 4종 XML을 읽기 전용 오버레이로 공급 |
| **3. 시스템 영속 속성 미설정** | `/system/build.prop` 기본값만으로는 CarPlay 무선 iAP2 식별(`persist.sys.iap2.wifi`, `persist.iap2.iden.wireless`)과 Wi-Fi 상태(`persist.wifi.state`)가 활성화되지 않음 | `[prop.1..4]`: `persist.ium.support=carplay`, `persist.sys.iap2.wifi=t`, `persist.iap2.iden.wireless=t`, `persist.wifi.state=3` 선언 |
| **4. 내장 `wlan0` 하드웨어 부재** | 국내형 아이오닉 5 Gen5W는 내장 Wi-Fi 칩이 빠져 있어 순정 `WifiManager` AP 기동 경로가 실패하거나 외부 USB Wi-Fi 동글의 AP를 인식하지 못함 | `dp-usbwifi-provider` + `src/kr-usbwifi-existing`이 3-Class(`builtin` / 순정 스택 `usb-wlan0` / 외부 `hostapd`)를 자동 판정하고, 외부 AP일 때만 `ApLease`로 실제 SSID·PSK·BSSID·IP·주파수를 4개 앱에 주입 |

### 1.1 `featurexml.cfg`에서 정확히 주석 처리되는 3개 제외 행

Rust 실행기의 `cfg()`는 행 앞뒤의 공백·탭과 끝의 `\r`을 제외하고 아래 3개 문자열을 대조합니다. 일치하는 행의 원래 공백과 줄바꿈을 보존하며 맨 앞에 `#`을 붙입니다. [설정 변환 구현](../../src/kr-livepatch/rust/src/main.rs)

```text
-/system/etc/permissions/com.hkmc.software.wifihotspot.xml
-/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml
-/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml
```

### 1.2 LivePatch `[file.1..4]` 무선 권한 XML 4종과 `[prop.1..4]` 속성 4종

| 인덱스 | 차량 대상 경로 / 속성 키 | 내용 / 값 | 고정 MD5 (`package_format.py`) |
|---|---|---|---|
| `[file.1]` | `/system/etc/permissions/android.hardware.wifi.xml` | `<feature name="android.hardware.wifi" />` | `81d3142ca5e8586c25d0b3cab196b9a7` |
| `[file.2]` | `/system/etc/permissions/com.hkmc.software.wifihotspot.xml` | `<feature name="com.hkmc.software.wifihotspot" />` | `bb0e653c4acd69a705893c861cc1ac9d` |
| `[file.3]` | `/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml` | `<feature name="com.hkmc.software.connectivity.androidauto_wireless" />` | `fa91812d3eeee415768018ab6ee6804a` |
| `[file.4]` | `/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml` | `<feature name="com.hkmc.software.connectivity.carplay_wireless" />` | `95ff801a064526de56059dba10960b05` |
| `[prop.1]` | `persist.ium.support` | `carplay` | — |
| `[prop.2]` | `persist.sys.iap2.wifi` | `t` | — |
| `[prop.3]` | `persist.iap2.iden.wireless` | `t` | — |
| `[prop.4]` | `persist.wifi.state` | `3` | — |

---

## 2. 3계층 귀속과 다단계 빌드 계보

순정 바이너리에서 최종 단풍 바이너리까지의 변환은 단일 단계가 아니라 **순정 → 상위 프로젝트 기반 → 단풍 모듈 체인**의 누적 결과입니다.

| 비교 층위 | 관찰 대상 | 해석 시 주의사항 |
|---|---|---|
| **차량 순정 (`stock`)** | [`profile.json`](../../profiles/hyundai/neev/kor/260902/profile.json)의 22개 파일(`size`, `md5`, `sha256`) | pure-odexed `.odex`는 `dey\n036\0` 40바이트 헤더 + 내부 `DEX035` + 의존성 표 컨테이너이므로 **`.odex` 전체 해시와 내부 `DEX035` 해시는 서로 다름** |
| **중간 단계 (`upstream` / `after lanes`)** | Leafia 계열 `projection_tbt` 등 상위 기반 출력, 혹은 차선(`kr-lanes`) 처리 직후 DEX 입력 | 예: [`src/kr-usbwifi-existing/hooks.json`](../../src/kr-usbwifi-existing/hooks.json)은 `base_stage = "after lanes"` 입력 DEX 지문을 고정함. 내부 DEX SHA-256 앞 12자리는 GPM `866996a39e02`(순정) → `bf788950ddab`(after lanes), DiPO `743f515df78d` → `09a35a40b951`, Iap2 `884e8e622998` → `066abea73e7a`, PhoneProjection `c82c2eec6d09` → `d7305bc05c2a`이며, 최종 `0.9.5-r5` `.odex` 출력 SHA-256(`porter-pins.json`)은 각각 `09ab733310af`, `8cb0fe6fa82f`, `5df84409c846`, `da9555417e0e`임. `Bluetooth`는 `framework/com.broadcom.bt.jar`(`989a1d37c63d…`) 클래스패스 지문을 추가 고정함 |
| **단풍 최종 출력 (`lp-native-porter` · `engine=dex` `porter`)** | `[patch.1..4, 13]` 네이티브 `.so` 5종은 `bin/lp-native-porter`(`engine=exec`, `args=fragment <feature>`, `.lpd` `0`개), `[patch.12]`는 `bin/lp-danpung`(`cfg featurexml`), `[patch.5..11]` 7개 앱은 현재 Native에서 [`bin/lp-dex-porter`](native-dex-porter.md)로 적용됩니다. 이 문서의 `engine=dex` 지문 팩(`files/porter/`)은 이전 Universal의 전달 방식이자 현재 결과의 대조 기준이며, 기준 `NEEV` 프로필의 `.odex` 참고 `.lpd` 7종도 `out_md5` 클린룸 결정론 영수증으로 함께 유지 | 아래 표의 클래스 수·크기 차이는 순정 대비 **전체 누적 차이**이며, 특정 작성자의 기여량이나 기능 수를 뜻하지 않음 |

---

## 3. V039 LivePatch 13개 대상 마스터 대조표

[`profiles/hyundai/neev/kor/260902/profile.json`](../../profiles/hyundai/neev/kor/260902/profile.json)에 고정된 `[patch.1..13]` 순서 그대로 정리합니다. `[patch.1..4]`(네이티브 `.so`, `bin/lp-native-porter`)를 `[patch.5..11]`(`.odex`, 현재 Native는 `engine=exec` `bin/lp-dex-porter`, 이전 Universal은 `engine=dex` `files/porter/`)보다 앞에 배치해 비호환 펌웨어에서 느린 DEX 변환과 `dexopt` 없이 `<0.5초` 만에 중단(Fail-Fast)하도록 설계했습니다(당시 `0.9.5-r5`에서는 `[patch.1..4, 13]` 5종 모두 `bin/lp-native-porter` `fragment` 방식이며 설치 패키지에 `.lpd` 파일이 `0`개).

아래 표는 `0.9.5-r5` 실차 기준본의 슬롯·지문을 보존합니다. `0.9.7-r2`의 `libCarPlayCore.so`는 동일한 128,952 B 순정 입력에서 Micro-ABI v2 트램펄린을 포함한 137,312 B로 복원되며, 출력 MD5는 `d6c3be0f5d57a9842b157d57f17a2990`입니다. [네이티브 단계별 변경 근거](modifications/native-config-and-runtime.md)

| 패치 슬롯 | 엔진 / 종류 | 대상 경로 (`target`) | 정지 프로세스 (`stop`, `repair` 전용) | 순정 크기 / MD5 (앞 8자리) | 단풍 출력 MD5 (앞 8자리) | 정적 구조 변화 (순정 → 최종) |
|---|---|---|---|---|---|---|
| `[patch.1]` | `exec` / `fragment aa-receiver` | `/system/lib/libautoreceiver_infobank.so` | `com.google.android.projection.sink,com.daudio.app.dipo` | `1,837,108 B` / `48ee793a` | `86b3c2e1` | `1,837,108 → 1,861,908 B` (`+24,800 B`), `PT_LOAD 2 → 3` (`NEEV`/`AX1`/`NX4`; `CEEV` 재링크 순정 `dbfe7bd2 → 5a88dd95`) |
| `[patch.2]` | `exec` / `fragment iap2-session` | `/system/lib/libiap2session.so` | `com.tcc.iap2server,com.daudio.app.dipo` | `214,252 B` / `fc7cb675` | `a2a52f9d` | `214,252 → 223,792 B` (`+9,540 B`), `PT_LOAD 2 → 3` (`danpung.iap2_theme_climate_pair_r5`, `bin/lp-native-porter` 배포; NEEV `0.9.4-r5` 실차 13/13 마운트·무선 CarPlay 2세션 테마/공조 승인·크래시 0건 확인 및 당시 `0.9.5-r5` NEEV 정차 확인, `0x5204` 차선 Parcel 단독 검증 및 타 차종 실차 대기; [modifications/native-config-and-runtime.md](modifications/native-config-and-runtime.md)) |
| `[patch.3]` | `exec` / `fragment carplay-core` | `/system/lib/libCarPlayCore.so` | `com.daudio.app.dipo` | `128,952 B` / `ef49c09b` | `c5872401` | `128,952 → 176,056 B` (`+47,104 B`), `PT_LOAD 2 → 3` (`danpung.cp_screen_link_095r5`, `output_sha256` `01419341d9e0…`, CarPlay 공조·테마 쌍 승인·요소 편집·앞좌석 통풍·안내음 보정·무선 화면 이어읽기 유예 `0.6초`·`cp.link.*` 진단 포함) |
| `[patch.4]` | `exec` / `fragment carplay-audio-formats` | `/system/lib/libCarPlayAudio.so` | `com.daudio.app.dipo` | `38,312 B` / `2b748bf8` | `7e71ad01` | `38,312 → 38,312 B` (`0 B`), `PT_LOAD 2 → 2`, 상이 바이트 위치 `178`개 (`danpung.cp_nav_audio_auto_095r5`) |
| `[patch.5]` | `dex` / `odex` | `/system/app/HKMC_GPM.odex` | `com.google.android.projection.sink` | `1,851,472 B` / `c38a7fd6` | `66d8386d` | DEX 클래스 `792 → 910` (`+118`) |
| `[patch.6]` | `dex` / `odex` | `/system/app/HKMC_DiPO.odex` | `com.daudio.app.dipo` | `919,848 B` / `3b26cdcb` | `e791b195` | DEX 클래스 `276 → 480` (`+204`) |
| `[patch.7]` | `dex` / `odex` | `/system/app/HKMC_Navi_ExSL.odex` | `com.mnsoft.navi` | `922,648 B` / `8d6fa29f` | `bc744244` | DEX 클래스 `184 → 253` (`+69`) |
| `[patch.8]` | `dex` / `odex` | `/system/app/Iap2ServerApp.odex` | `com.tcc.iap2server` | `331,904 B` / `a672fd0e` | `df21da34` | DEX 클래스 `137 → 184` (`+47`) |
| `[patch.9]` | `dex` / `odex` | `/system/app/PhoneProjection.odex` | `com.daudio.app.phoneprojection` | `958,152 B` / `14c41dbd` | `fbf44cd7` | DEX 클래스 `795 → 836` (`+41`) |
| `[patch.10]` | `dex` / `odex` | `/system/app/Bluetooth.odex` | `com.android.bluetooth` | `1,925,896 B` / `2a3b57b2` | `79bbf547` | DEX 클래스 `462 → 462` (`0`; 기존 메서드 인라인 훅 **11곳**, Stage 10 `dalvik-verify` 통과) |
| `[patch.11]` | `dex` / `odex` | `/system/app/HKMC_BtSettings.odex` | `com.android.btsettings` | `1,057,344 B` / `dc56bcfe` | `0bf232ca` | DEX 클래스 `759 → 765` (`+6`) |
| `[patch.12]` | `exec` / `cfg` | `/system/onebin/*/featurexml.cfg` (`optional=1`) | `com.daudio.app.phoneprojection,com.daudio.app.dipo` | `1,226 B` / `6c739ea4` | `ed17bb9c` | 3개 무선 제외 행 앞 `#` 추가 (`+3 B`, 델타 없이 `bin/lp-danpung` 내장 Rust 변환) |
| `[patch.13]` | `exec` / `fragment carplay-utils-converter` | `/system/lib/libCarPlayUtils.so` | `com.daudio.app.dipo` | `469,316 B` / `e85385d7` | `e85385d7` | 국내 V039의 내장 변환기 확인 후 바이트 보존 |

22개 순정 파일 목록에는 이 13개 대상과 7개 앱의 APK 원본, Wi-Fi 모듈 선언 XML, Broadcom 프레임워크 JAR가 포함됩니다.

### 3.1 `profile.json` 22개 순정 기준 파일 전체 인벤토리 (`stock`)

| 분류 | 시스템 상대 경로 (`stock_rel`) | 순정 크기 (B) | 순정 MD5 (앞 8자리) | 순정 SHA-256 (앞 12자리) | 패치 여부 |
|---|---|---:|---|---|---|
| **시스템 앱 APK (7)** | `app/HKMC_GPM.apk` | `116,864` | `5fe8335c` | `f960da156f0f` | 기준 확인 (무수정) |
| | `app/HKMC_DiPO.apk` | `1,087,987` | `011ca864` | `998445020521` | 기준 확인 (무수정) |
| | `app/HKMC_Navi_ExSL.apk` | `338,000` | `2d027541` | `cf71222acd0a` | 기준 확인 (무수정) |
| | `app/Iap2ServerApp.apk` | `26,624` | `fde20843` | `60c00072d453` | 기준 확인 (무수정) |
| | `app/PhoneProjection.apk` | `1,735,137` | `4ccafb07` | `493525d563aa` | 기준 확인 (무수정) |
| | `app/Bluetooth.apk` | `576,579` | `641b1109` | `dddfe5efdfed` | 기준 확인 (무수정) |
| | `app/HKMC_BtSettings.apk` | `5,621,169` | `a95744df` | `1c1b5f933e83` | 기준 확인 (무수정) |
| **시스템 앱 ODEX (7)** | `app/HKMC_GPM.odex` | `1,851,472` | `c38a7fd6` | `f40fb2650a98` | `[patch.5]` `engine=dex` (`porter`) |
| | `app/HKMC_DiPO.odex` | `919,848` | `3b26cdcb` | `a9e02a4c183e` | `[patch.6]` `engine=dex` (`porter`) |
| | `app/HKMC_Navi_ExSL.odex` | `922,648` | `8d6fa29f` | `e37a6683c415` | `[patch.7]` `engine=dex` (`porter`) |
| | `app/Iap2ServerApp.odex` | `331,904` | `a672fd0e` | `ce3eccf04da7` | `[patch.8]` `engine=dex` (`porter`) |
| | `app/PhoneProjection.odex` | `958,152` | `14c41dbd` | `6baa3223236d` | `[patch.9]` `engine=dex` (`porter`) |
| | `app/Bluetooth.odex` | `1,925,896` | `2a3b57b2` | `c7628c445d49` | `[patch.10]` `engine=dex` (`porter`) |
| | `app/HKMC_BtSettings.odex` | `1,057,344` | `dc56bcfe` | `2c2979c55c2d` | `[patch.11]` `engine=dex` (`porter`) |
| **네이티브 `.so` (5)** | `lib/libautoreceiver_infobank.so` | `1,837,108` | `48ee793a` | `eff8c509b053` | `[patch.1]` `bin/lp-native-porter` (`aa-receiver`) |
| | `lib/libiap2session.so` | `214,252` | `fc7cb675` | `910d59d4c1e8` | `[patch.2]` `bin/lp-native-porter` (`iap2-session`, `danpung.iap2_theme_climate_pair_r5`) |
| | `lib/libCarPlayCore.so` | `128,952` | `ef49c09b` | `3924bfb709e7` | `[patch.3]` `bin/lp-native-porter` (`carplay-core`, `danpung.cp_screen_link_095r5`) |
| | `lib/libCarPlayAudio.so` | `38,312` | `2b748bf8` | `46ccd778f5b1` | `[patch.4]` `bin/lp-native-porter` (`carplay-audio-formats`, `danpung.cp_nav_audio_auto_095r5`) |
| | `lib/libCarPlayUtils.so` | `469,316` | `e85385d7` | `8bbb98a85374` | `[patch.13]` `bin/lp-native-porter` (`carplay-utils-converter`, 내장 변환기 확인 후 보존) |
| **프레임워크 · 설정 (3)** | `framework/com.broadcom.bt.jar` | `284,841` | `dbf374aa` | `989a1d37c63d` | `Bluetooth` 빌드 클래스패스 기준 |
| | `etc/permissions/com.hkmc.software.wifi.module.xml` | `83` | `bdb0ddac` | `938994c52416` | 순정 Wi-Fi 모듈 선언 기준 |
| | `onebin/neev_kr/featurexml.cfg` | `1,226` | `6c739ea4` | `a556d6b7e1de` | `[patch.12]` `bin/lp-danpung` 내장 Rust 변환 (`optional=1`) |

---

## 4. 7개 Pure-Odexed 앱별 상세 훅 인벤토리

아래 진입점은 [`profiles/hyundai/neev/kor/260902/managed-methods.json`](../../profiles/hyundai/neev/kor/260902/managed-methods.json), [`src/kr-usbwifi-existing/hooks.json`](../../src/kr-usbwifi-existing/hooks.json), [`src/kr-bluetooth/hooks.json`](../../src/kr-bluetooth/hooks.json) 및 공개 스말리 조각(`src/*/hooks/*.smali.inc`)에 고정된 실제 계약을 기준으로 정리했습니다.

### 4.1 `HKMC_GPM` (`com.google.android.projection.sink`, `792 → 910` 클래스)

총 **50개 관리 훅 엔트리(`managed-methods.json`, 고유 프래그먼트 49개 — 수신기 초기화 3개 및 10.25"·캐스퍼 `MainActivity.az()V` `1280×720 SurfaceView → 1920×1080 (16:9)` 슈퍼샘플링·터치 보정 6개 포함) + 32개 무선/외부 AP 훅 엔트리(`kr-usbwifi-existing`, 고유 `.smali.inc` 31개 — `hooks/gpm-version.smali.inc` 2곳 앵커)**와 미디어 팝업(`DanpungMediaPopup`) 연계 단계가 결합됩니다.

| 기능 묶음 | 대상 클래스 · 메서드 | 주요 스말리 조각 / 호출 도우미 | 역할과 정책 |
|---|---|---|---|
| **AA 회전 · 거리 · 차선** | `GpmNaviTBTManager`: `onNextTurn`, `onNextTurnDistance`, `sendLanes`, `updateTBTInfo`, `releaseGuidance`, `sendHudBlank`, `clearHudExtras`, `sendHudDist`, `sendHudList`, `stop` (`GalConnectionSession$4` 동명 메서드에는 미삽입!) | `gpm-onNextTurn`, `gpm-onNextTurnDistance`, `gpm-main-valid`, `gpm-main-sent`, `gpm-canClear`, `gpm-hud-dist/turn` → `DanpungNavBridge`, `DanpungTurn`, `DanpungMainOwner`, `DanpungStandard` | `0x8006`/`0x8007` 원문과 기존 콜백의 스텝·거리 결합, `DanpungMainOwner.sent()` 영수증 기록, HUD 원문 거리 복원, 타 주체 표시 오삭제 방지. 레거시 `EV_LANES=0x22` 단일 화살표의 추천색 추정은 금지 ([DanpungLegacyLanes.java](../../src/kr-lanes/DanpungLegacyLanes.java)) |
| **AA 버전 · 내비 상태** | `GalReceiver.versionResponseCallback`, `startNavigationStatus`, `NavigationStatus.init`, `navigationStatusCallback` | `gpm-nav-version`, `gpm-nav-start`, `gpm-nav-init`, `gpm-nav-status` | AA 버전 요청(`6.1`/`1.6`) 및 내비게이션 상태 진입/종료 수명 추적 |
| **AA `CarControl` Hero · `216` DPI · 캐스퍼 `1920×1080`** | `GalConnectionSession.initGalReceiver`, `VideoSink.nearestVideoConfiguration`, `MainActivity.{az,onResume,onPause}`, `GalReceiverService.transformMotion`, `GalReceiver.{init,doStop,unrecoverableErrorCallback,<clinit>}`, `{Usb,Wifi}Transport.<clinit>` | `gpm-aa-side-{begin,config,res1080}`, `gpm-aa-compact-{surface,fallback,touch-reg,vcfg,touch-scale}`, `gpm-cc-{start,stop,error,resume,pause}`, `gpm-aa-clinit-{gal,usb,wifi}` → `DanpungAaSide`, `DanpungCarControl`, `DanpungCcGuard`, `DAaBridge` | 12.3"/10.25"(`realDensity=167/200`) `1920×722` Hero · 캐스퍼 8" `MainActivity.az()V` 풀스크린 `1280×720 SurfaceView → 1920×1080 (16:9)` 슈퍼샘플링·터치 보정, 독립 `216` DPI 광고, `serviceId=13` 양방향 공조(`STEER_HEAT=289408269`·싱글존 `SYNC` 가드·`DCL1` 단일 레일) 등록·안전 정지·크래시 가드 ([climate-theme.md](climate-theme.md)) |
| **선택적 프로토콜 15 & 무선 오디오** | `WirelessExplorer.sendVersionRequestMessage`, `GalReceiver.init`/`start`/`doStop`/`destroy`, `GalConnectionSession.initGalReceiver`, `AudioSink.init` | `gpm-wireless-version-req`, `gpm-wireless-aac-{alloc,init,reg,stop,destroy,cfg-media,cfg-guid}`, `gpm-aa-audio-buffer` → `DanpungAutoProjection.aaAudioFrames` | `ro.protocol.version=14` 유지한 채 `WirelessExplorer` 정방향 Major/Minor + 5 GHz 채널 교정, 무선 전용 `AAC-LC`(`ch 20/21`) 7-지점 수명 관리, 무선 미디어(`4`/`20`) `24`/`36` 프레임 버퍼 선택 (`BluetoothEndpoint >= 15`는 V039 `jni/1.4.1` 페어링 보호를 위해 의도적 제외) |
| **무선 연결 · 자동 진입/재생 · 미디어 팝업 · USB `0xE0`** | `WirelessExplorer.startRfcommNego`/`handleVersionResponse`, `StartReceiver.leafiaNotPhone`, `GalConnectionSession.setGpmStatus`/`setCurrentVideoFocusMode`, `GalReceiverService.cleanService`, `GalReceiverService$6.onKeyForService`, `GalConnectionManager.disconnectSession` | `gpm-wireless-single-nego`, `gpm-wireless-single-ver(-end)`, `gpm-usb-class-e0`, `gpm-auto-projection-{status,vfocus,destroy}`, `gpm-physical-phone(-end)` → `DanpungAutoProjection`, `DanpungMediaPopup` | `status <= 2` 중복 `initSession` 생략, USB 인터페이스 `0xE0` 비전화 동글 필터링, 연결 후 자동 화면 진입 및 비토글 자동 재생, 스티어링 물리 전화 키 `500 ms` 페어 게이트, `media_auto_popup` 기반 곡 전환·되감기 계기판 팝업 연동 |
| **외부 USB Wi-Fi AP 소비** | `GalReceiverService.onCreate`/`onDestroy`, `WirelessExplorer.{getWiFiInfo,handleRequestInfo,sendStartRequestMessage,sendStartResponse,isWifiApEnable,getWifiInfoInstance,sendVersionRequestMessage,handleStartRequest,sendMessage}`, `wireless/a.{dQ,dR}`, `CarWifiStub.{<init>,getCarWifiCredentials}`, `navigation/a.<init>` | `src/kr-usbwifi-existing/hooks/gpm-*.smali.inc` → `DanpungExistingAp` | 내장 Wi-Fi 미탑재 시 `ApLease` 세대·만료 검증을 거쳐 실제 SSID·PSK·BSSID·IP·5 GHz 채널만 메모리 주입(루퍼 부재 시 `Handler` 폴백 포함) |

### 4.2 `HKMC_DiPO` (`com.daudio.app.dipo`, `276 → 480` 클래스)

총 **37개 관리 훅 엔트리(`managed-methods.json`, 고유 프래그먼트 35개) + 3개 외부 AP 훅(`kr-usbwifi-existing`) + CarPlay 소유권/공조/테마/미디어 팝업 연결 지점**으로 구성됩니다.

| 기능 묶음 | 대상 클래스 · 메서드 | 주요 도우미 | 역할과 정책 |
|---|---|---|---|
| **CarPlay 거리 · 각도 · 차선** | `com/daudio/app/dipo/e/c.{a,ad}`, `e/v.{a,ad}`, `e/u.{applyLanes,laneOne,clearHudExtras,sendHudBlank,a,disconnected,leafiaSourceCheck,sendHudDist,sendHud}`, `e/e.handleMessage` | `DanpungCpStandard`, `DanpungCpLaneSet`, `DanpungMainOwner`, `DanpungStandard` | 이번 갱신에 실제 수신된 거리만 유효(`0 m` 허용, 미수신 `-1`), 일반 각도 + 강조 각도 합집합 계산, 회전 해제 후 늦은 경로 갱신 및 다음 회전 인덱스 배제, `DanpungMainOwner.sent(CP)` 영수증 발행 |
| **CarPlay 무선 소유권 · `resetUSB` · `0x11` 복구 · 미디어 팝업** | `DipoService.{bP,cv,cw}`, `Bridge.ensureHotspot`, `CarPlayService.{onCreate,onDestroy,onSessionFailed}`, `service/w.onReceive` | [`DanpungProjectionOwner`](../../src/kr-projection-owner/DanpungProjectionOwner.java), `AutoCarPlay`, `DanpungExistingAp`, `DanpungMediaPopup` | `bP`/`cv`/`cw` 3개 경로에서 무선 활성 중 `skipWirelessUsbReset()` 호출로 USB Wi-Fi 동글 VBUS 전원 차단 방지. `RET_NOT_INITIALIZED=0x11` 시 `DipoService.at.b(0x1c, 0L)`(`stopDipoFallback()`)로 실제 `TccCarPlay_Stop()` 유도. `onSessionFailed` 실패 세대 정리, `MainAudio` 선점 자동 재생, `comp=4` `re-attach` 5초 보호창 및 `media_auto_popup` 곡 전환·되감기 팝업 연동 |
| **단일 `DCore` 공조 브리지 & CarPlay 공조/테마** | `HKMC_DiPO` 내 `kr.danpung.cpc.*` 통합 클래스 | `ClimateAuthority`, `DCoreClimateClient`(`DCL1`/`DCB1` Fail-Closed), `CpClimateCatalog`, `DanpungClimate`, `VehicleState`, `VsChannel`, `DanpungTheme`, `ThemeChannels`, `CpLayoutDiag` | `DATC`/`USM`/`BCM`/`VR` OEM Binder 브리지(`USM` 및 캐스퍼 `BCM+VR` 이중 시트 백엔드) 및 단일 `DCore climate` 서버 결속(`LEGACY_JAVA` 제거 Fail-Closed), 외기 온도 캐시, 핸들 열선 연동, `iOS 26+` CarPlay 공조 요소 편집(`cpcc.layout`)·신규 5대 옵션(`cp_scale`·`cp_dock`·`cp_fps`·`cp_nav_db`·`cp_vehicle`) 및 테마 레이아웃 10초×2 진단 가드 |

### 4.3 `HKMC_Navi_ExSL` (`com.mnsoft.navi`, `184 → 253` 클래스)

총 **19개 관리 훅(`managed-methods.json`)**이 순정 내비와 프로젝션 안내 간 계기판·HUD 소유권 경계를 담당합니다.

- **`com/mnsoft/navi/e/a.sendClusterData(I[I[D[Ljava/lang/String;[B)V`** *(동명 `NativeCall.sendClusterData`에는 미삽입)*: `hudTurnStock`, `naviDataGate`, `hudPe03Stock`, `hudPe12Stock` 4개 게이트를 직접 호출해 프로젝션이 소유한 차선 띠나 HUD 출력을 늦은 순정 내비 갱신/종료가 덮어쓰지 못하게 차단합니다([navi-sendClusterData.smali.inc](../../src/kr-lanes/hooks/navi-sendClusterData.smali.inc)).
- **`NativeCall.sendClusterParser` · `e/a.{c,d}` · `message/a.{b,e,i}` · `NaviSpecialReceiver.onReceive` · `NAVIGATION.onCreate`**: 순정 TBT/단속 경고 상태 추적 및 `kr.danpung.action.TRAPBAR` 수신기 부착(`navi-trapbar-attach`). 순정 경고에 자체 막대(`bar != 0`)나 1km 이하의 거리가 있으면 옆 거리 막대를 양보하고, 그 밖에는 `NaviTbtTrapInfo` 인덱스 11에 프로젝션 근접 막대(`10..100`)를 합성합니다.

### 4.4 `Iap2ServerApp` (`com.tcc.iap2server`, `137 → 184` 클래스)

총 **5개 관리 훅 + 3개 외부 AP 훅**이 적용됩니다(이 ODEX는 `engine=dex` 배포 대상이며 `0x5204` 차선 Parcel 왕복 단독 검증 및 타 차종 실차 확인이 별도 대기 중인 네이티브 `libiap2session.so`와는 별개입니다).

- `Iap2InitInformationMsg.getSupportFeature` (`iap2-theme-features`): CarPlay 테마 지원 플래그 및 `DanpungThemeGate` 20초 보호 게이트 연동.
- `RouteGuidanceItem.getComponentInfo` (`iap2-getComponentInfo`), `Iap2HandleNoti.checkListenerType`, `Iap2DeviceManager.onStartMain`, `Iap2Service.updateRejectedParameter`: CarPlay 경로 안내 컴포넌트 선언 및 거부 파라미터 진단.
- `Iap2Service.{onCreate,onDestroy,OnSendWifiInformation}`: 외부 AP 리스(`ApLease`) 소비 및 OEM SSID 평문 로그 래퍼를 거치지 않는 원본 `Iap2NotiMsg`/Parcel 경로 송신.

### 4.5 `PhoneProjection` (`com.daudio.app.phoneprojection`, `795 → 836` 클래스)

[`src/kr-usbwifi-existing/hooks.json`](../../src/kr-usbwifi-existing/hooks.json)의 **32개 훅**(외부 AP 7 + 전환 상태기계 22 + SPP 관측 3)이 `WirelessPhoneProjectionService`, `wireless/service/a`, `wireless/service/l`, `wireless/a/f`, `c/b`에 배치됩니다.

- **외부 AP 소비 (`wireless/a/f.{i,j,k,l,m}`):** 내장 Wi-Fi 유무에 따라 외부 AP를 소비만 하고(시작·중지·재구성 금지) 영속 기기 DB에 외부 MAC을 삽입하지 않습니다.
- **양방향 전환 상태기계 (`SwitchCore`, `HolderTable`, `DanpungPendingSwitch`):** `g()`, `f()`, `requestWLDeviceConnectStatusUpdate`, `requestWLDeviceReadyStatusUpdate`, `l.handleMessage`, `a(Message, long)`, `a/b/k/do/dp/onDestroy`, `dg()`/`connectPP()` 및 `c/b.s()`(SPP 전제 조건 읽기 전용 관찰)에 걸쳐 세대 추적, `sys.danpung.cp.stopping` 250 ms × 3 장벽, 매칭되는 실제 `status=4` 이후의 유계 재시도를 수행합니다(가짜 종료 상태 합성 금지).

### 4.6 `Bluetooth` (`com.android.bluetooth`, `462 → 462` 클래스)

새 클래스를 추가하지 않고 기존 메서드 내부에 **11개 인라인 smali 훅**([`src/kr-bluetooth/hooks.json`](../../src/kr-bluetooth/hooks.json), 클래스패스 `com.broadcom.bt.jar` 고정, Stage 10 `dalvik-verify` 가시성 위반 0건 확인)만 삽입하므로 클래스 수가 `462 → 462`로 동일합니다. (구 `bt.relisten-publish-guard` 및 `bt.relisten-run-cleanup` 2개 훅은 타 클래스 `private` 필드 `J.lc` 접근으로 인한 KitKat Dalvik `0xed` `IllegalAccessError` 크래시를 유발해 `0.9.4-r1`에서 완전 제거되었습니다.)

| 훅 ID | 클래스 · 메서드 | 목적 |
|---|---|---|
| `bt.relisten-spp-connect`, `bt.relisten-spp-disconnect`, `bt.relisten-ended-listener` | `HfDeviceBTCMService.{btcmSppConnect,btcmSppDisconnect}`, `J.eQ()` | 은퇴 속성 게이트 2건(`spp-connect`/`spp-disconnect`) + 소유 클래스 내부 상시 리스너 위생 1건(`TERMINATED` `J.lc` 정리)으로 AA RFCOMM 복구 |
| `bt.android-af-before`, `bt.android-spp-prepare` | `HfDeviceBTCMService.btcmSppConnect` | Android 기기(비-Apple `0x4c`) 연결 시 `hX.eQ()` 재수신·`0xb8a` HFP 정리 준비 |
| `bt.cp-connect-guard`, `bt.spp-open-retry` | `t.handleMessage` (`:sswitch_4d8`, `:cond_1684`) | BTCM `0x834` 타이머 HFP 취소 가드 및 HFP 드레인 SPP 재시도 (`state ∈ {1, 3, 4}`, `arg1 >= 8 && state == 3` 시 중단) |
| `bt.aa-autoconn-possible`, `bt.aa-autoconn-ef` | `d.an()`, `HfDeviceBTCMService.ef()` | AA/CP 활성 중 반대편 기기의 백그라운드 자동 연결 차단(대칭 듀얼폰 보호) |
| `bt.acl-spp-guard-1`, `bt.acl-spp-guard-2` | `h.onReceive` | ACL 브로드캐스트 수신 시 활성 세션 간섭 SPP 오픈 억제 |

### 4.7 `HKMC_BtSettings` (`com.android.btsettings`, `759 → 765` 클래스)

- **한국형 폰 프로젝션 설정 메뉴 (`src/kr-btsettings-menu`):** HMG Leafia Plus의 `mkmenu.py` 기법을 한국형 V039 지역·사양 분기에 맞춰 적용해 무선 프로젝션 설정 진입점을 노출합니다([NOTICE.txt](../../src/kr-btsettings-menu/NOTICE.txt)).
- **활성 프로젝션 기기 삭제 보호 (`src/kr-projection-delete/DanpungProjectionDelete.java`):** 블루투스 설정에서 페어링 기기를 삭제할 때 활성 프로젝션 세션을 먼저 정리하는 안전한 삭제 순서를 보장합니다.

---

## 5. 네이티브 ARM ELF32 다섯 종과 EV6 어댑터 선택 근거

### 5.1 `libautoreceiver_infobank.so` (`1,837,108 → 1,861,908 B`, `PT_LOAD 2 → 3`)

[`native-interfaces/libautoreceiver_infobank.so.json`](../../profiles/hyundai/neev/kor/260902/native-interfaces/libautoreceiver_infobank.so.json)은 6단계 변환 계보와 9개 파일 오프셋 사이트를 기록합니다.

1. **6단계 크기·지문 계보 (`libautoreceiver_infobank.so.json`):**

| 단계 ID | 선행 단계 | 크기 (B) | MD5 (앞 8자리) | SHA-256 (앞 12자리) | 추가된 역할 |
|---|---|---:|---|---|---|
| `stock` | — | `1,837,108` | `48ee793a` | `eff8c509b053` | 순정 V039 Infobank 수신기 (`jni/1.4.1`) |
| `upstream.projection_tbt` | `stock` | `1,857,226` | `c08410a8` | `5888a25e832d` | 상위 길안내 브리지 (`PT_LOAD 2 → 3`, `EV_LANES=0x22`) |
| `danpung.kr_wired_utf8` | `upstream.projection_tbt` | `1,857,226` | `850cf53d` | `d02612a1bf22` | `.03-r8.2` STLport 생성자 크래시(`0xa6c38`) 수정 · UTF-8 96 B 경계 |
| `danpung.aa_transport` | `danpung.kr_wired_utf8` | `1,861,020` | `89fc2f0a` | `2f133e5e29fb` | `0x8006`/`0x8007` 원문 전달(`BEGIN/CHUNK/COMMIT/END`) |
| `danpung.aa_transport_cc` | `danpung.aa_transport` | `1,861,780` | `01d092b8` | `9c8c0c246c50` | AA `CarControl` 채널 13 수신 탭 |
| `danpung.aa_transport_cc_tx` | `danpung.aa_transport_cc` | `1,861,908` | `86b3c2e1` | `381c1a0bab03` | AA `CarControl` 채널 13 송신 탭 (`0x8002`/`0x8004`/`0x8005`/`0x8007`) |
2. **`EV_LANES=0x22`의 정확한 출처 (3자 ELF 대조 근거):**
   순정 ELF(`1,837,108 B`)의 어떤 파일 기반 실행 가능 `PT_LOAD` 구간에도 기존 길안내 브리지 진입점이 존재하지 않으며, 상위 `projection_tbt` 중간 파일(`1,857,226 B`)과 단풍 최종 파일(`1,861,908 B`) 양쪽의 추가 세그먼트에 동일한 진입부 32바이트가 존재합니다. 따라서 `0x22`는 순정 V039가 생성하는 전화 패킷 번호가 아니라 상위 프로젝트 네이티브 브리지에서 이어받은 콜백 식별자입니다.
3. **9개 패치 사이트:** `aa.version_request.{bl,body,priority}` (`0x1c414c`, `0xb1a2c`, `0xb1a56`), `aa.media_sink.default` (`0xb5340`), `aa.route.raw_tap` (`0xe150e`), `aa.tx.{unencrypted,encrypted}` (`0xe0f62`, `0xe0f72`), `aa.rx.control` (`0xe0fee`), 검증 전용 `aa.utf8_helper` (`0x1c429a`, 32 B). 국내 아이오닉 6(`CEEV`)의 재링크 순정(`stock_md5=dbfe7bd2` → `out_md5=5a88dd95`, `output_sha256=7762895eba15…`)에는 동일 `aa-receiver` 구조 포터를 적용합니다([native-assembly-porter.md](native-assembly-porter.md)).

### 5.2 `libCarPlayCore.so` (`128,952 → 177,760 B`, `PT_LOAD 2 → 3`)

[`native-interfaces/libCarPlayCore.so.json`](../../profiles/hyundai/neev/kor/260902/native-interfaces/libCarPlayCore.so.json)의 **12단계 계보**(`stock` `128,952 B` → `danpung.cp_climate` `187,716 B` → `danpung.cp_climate_theme` `194,204 B` → `danpung.cp_climate_theme_diag` `197,824 B` → `danpung.cp_climate_theme_latch` `196,632 B` → `0.9.4-r5` `danpung.cp_climate_theme_pair_r5` `195,584 B` [`md5: ac34c524`, `sha256: 148385d908a4…`, 테마·공조 쌍 승인·전 구간 `800×480` CarPlay 가드·`PHDR[3]` `+256 B` RW 폴백 클램프 도입] → `0.9.5-r1` `danpung.cp_climate_layout_095r1` `167,696 B` [`252325e8`, `9214abfc289d…`] → `0.9.5-r4` `danpung.cp_seat_fan_level_095r4` `167,612 B` [`22edb641`, `4d7ed70faf92…`] → `0.9.5-r5` `danpung.cp_nav_audio_095r5` `168,972 B` [`9aaa772b`, `d4498ee921fa…`] → `danpung.cp_nav_audio_auto_095r5` `168,664 B` [`8a173ab9`, `2b4c1a8dc80f…`] → r5 **`danpung.cp_screen_link_095r5` `176,056 B`** [`+47,104 B`, `out_md5: c5872401`, `output_sha256: 01419341d9e0…`, 독립 `climate.elf` 코드 바이트 **`40,888 B`** `f011e5b4…`] → r0 `danpung.cp_appearance_096r0` `177,760 B` [`014b1124`, `1e4a90d78676…`])와 **총 `31`개 패치 사이트**(핵심 AirPlay 훅 `3`개 + CarPlay 안내음 `10`개 + 무선 화면 유예·연결 진단 `17`개; 차량 주야간 1개 포함 전체 31개 오프셋은 [modifications/native-config-and-runtime.md](modifications/native-config-and-runtime.md) 참조)로 구성됩니다.

| 사이트 ID / 묶음 | 파일 오프셋 / 개수 | 치환 명령 및 역할 |
|---|---|---|
| `cpc.info.0x9c20` | `0x9c20` (`4 B`) | `bl AirPlayCopyServerInfo` → `b.w` (`4`-슬롯 `SESSION_VER=2` 공조·테마 동시 승인 [`(approved & 3u) == 3u`] 확인 후 `/info` 응답에 `cpcc.layout` 필터를 거친 `vspi.bplist`와 와이드 테마·하단 독 디스플레이 선언 주입; `< 1280` 소형 화면이나 미승인 시 공조·테마 동시 보류) |
| `cpc.setup.0x124b8` | `0x124b8` (`4 B`) | `eventPort` 응답 직후 `ldr.w r0,[pc,#imm]` → `b.w` (`SETUP` 시 `VehicleState`·테마 채널 엔드포인트 등록) |
| `cpc.stream.0x117a0` | `0x117a0` (`4 B`) | 미지원 스트림 분기 `ldr r0,[pc,#imm]+add r0,pc` → `b.w` (신규 `VehicleState`/테마 스트림 제어 처리) |
| `cpc.nav.*` (10개) | `0x11684` 등 10곳 (각 `4 B`) | 무선 `AltAudio 101` 안내음 할당·초기화·복사·부분 부족 1회 유예·조건 변수 도착 신호 보존(`alloc`, `initialized`, `begin`, `copy1`, `copy2`, `short`, `reset`, `free`, `signal`, `wait`) |
| `cpc.screen.*` · `cpc.link.*` (17개) | `0x81c8` 등 17곳 (각 `4 B`) | 무선 CarPlay 화면 헤더/본문 이어읽기 유예(`0.6초`, `screen.header`/`body`) 및 상시 연결·종료·KeepAlive·프레임 타임스탬프 진단 스냅샷(`cp.link.*`/`cp.link.prev.*`, 15곳) |
| `cpc.appearance` | `0x13d90` (4 B) | 순정 주야간 명령 전송 후 승인된 두 화면에 차량 모드를 알린다. |

### 5.3 `libCarPlayAudio.so` (`38,312 → 38,312 B`, `PT_LOAD 2 → 2`)

r5의 배포 오디오는 상류 `upstream.carplay_audio_formats`와 같은 `7e71ad01`이고 초기 시험 이력 `cpa.nav.compatibility`도 별도 보존한다. `0.9.6-r0`의 `danpung.cp_nav_pcm_096r0`은 101번 PCM 출력 관측을 6개 지점에 추가한다. 순정 대비 바뀐 바이트 위치가 693개이고 출력 MD5 앞 8자리는 `0d312c8c`다. 형식 협상 7개·이전 시험 1개와 합해 오디오 원장은 총 5단계·14개 지점을 기록한다. [오디오 지문과 지점](../../profiles/hyundai/neev/kor/260902/native-interfaces/libCarPlayAudio.so.json)

### 5.4 `libiap2session.so` (`214,252 → 223,792 B`, `PT_LOAD 2 → 3` — `iap2-session` · NEEV 확인 · `0x5204` 단독 검증 대기)

[`native-interfaces/libiap2session.so.json`](../../profiles/hyundai/neev/kor/260902/native-interfaces/libiap2session.so.json)의 3단계 계보(`stock` `214,252 B` → `danpung.iap2_theme_lane_span` `223,728 B` → 현행 `danpung.iap2_theme_climate_pair_r5` `223,792 B`) 기준 순정 지문(`md5: fc7cb675b46a44bd893a1edc054c5e71`, `sha256: 910d59d4c1e892f0955e6033bbb45f6caf1ea24aa404d2371ef4178d5c1617e2`)과 최종 출력 지문(`out_md5: a2a52f9d9a7cb5bc360e12564b8ccf3a`, `output_sha256: a404ab6ef048d145c590afdfda01cfad363b42279257021f2576a12801802402`, `pkg_delta: null`, `native_recipe: "iap2-session"`)이 4개 공식 차종 `profile.json`에 등록되어 있으며, `0.9.4-r5` 이후(당시 `0.9.5-r5` 포함) 설치 패키지에서는 `.lpd` 대신 `bin/lp-native-porter` (`files/native-porter/iap2-session/`)로 배포됩니다(구형 미수정 결함 델타 `HELD_DELTAS` `a3e880b0…`는 `vehicle_port.py`가 영구 차단). 현행 `danpung.iap2_theme_climate_pair_r5`는 상위/하위 TLV 경계 검사(`dp_validate_lane_guidance`)와 테마·공조 쌍 승인을 통합해 C99 ASan/UBSan + ARM 대조(수준 ①·②)를 마쳤으며, 당시 `0.9.5-r5`는 국내형 아이오닉 5(`NEEV`) 정차 설치·무결성·진단 확인을 완료했습니다(주행 시험 대기). 직전 기준 기록인 국내형 아이오닉 5(`NEEV`) `0.9.4-r5` 정차·주행 실차에서는 13/13 마운트와 무선 CarPlay 2세션 연결·테마/공조 승인·크래시 0건이 확인되었습니다(`0x5204` 차선 Parcel 왕복 단독 검증 및 `AX1`·`NX4`·`CEEV`·구형 EV6 등 그 외 모든 차종의 실차 테스트는 별도 대기). 상세 근거는 [modifications/native-config-and-runtime.md](modifications/native-config-and-runtime.md) 및 [verification.md](verification.md)에 정리되어 있습니다.

### 5.5 `libCarPlayUtils.so` 내장 코덱과 EV6 변환기 선택

국내 아이오닉 5(`NEEV`), 캐스퍼(`AX1`), 투싼 하이브리드(`NX4`), 아이오닉 6(`CEEV`) V039의 `libCarPlayUtils.so`(`e85385d7`)는 변환기 다섯 개와 FDK AAC 함수 여섯 개를 내장하고 있습니다. `[patch.13]`은 이 구현을 인식하면 순정의 모든 바이트를 그대로 보존하므로, 공식 4개 국내 V039 프로필의 패키지에는 별도 `libev6aac.so`가 필요하지 않습니다. [오디오 포터](../../src/kr-livepatch/native/ev6_codec.rs)

기존 상위 명세가 식별한 구형 EV6 계열의 다섯 변환기는 지원되지 않는 요청에 `-6735`를 반환하는 스텁입니다. 순정과 코덱 의존성이 확인된 포팅 프로필만 `native_codec_adapter`에 `ev6aac`를 지정합니다. 이 경우 다섯 조각을 재조립한 포터가 호출을 `libev6aac.so`로 연결하며, 실제 AAC 및 Opus 처리는 차량 코덱이 수행합니다. 관리 주체가 불명확한 기존 helper, vendor 경로 충돌, 백엔드 누락은 설치 전 검사에서 거절됩니다. [어셈블리](../../src/ev6aac/converter.S) · [설치·검증 절차](native-audio-porter.md)

---

## 6. 같은 결론을 독립적으로 재검사하는 절차

1. **순정 지문, `engine=dex` 팩 및 `0.9.5-r5` 네이티브 포터 복원 검사:** 로컬에 확보한 V039 순정 `system` 디렉터리에 대해 `python -B tools/vehicle_port.py check --stock "$REFERENCE_STOCK"`으로 22개 순정 파일을 대조한 뒤, 7개 `.odex` 참고 델타(`[patch.5..11]`)·`files/porter/` 28파일(`porter-pins.json`) 대조와 네이티브 5종(`[patch.1..4, 13]`)의 `bin/lp-native-porter` 복원 검증(`python3 -B tools/vehicle_port.py qualify-native` 및 `python3 -B tools/verify_native_assembly_package.py`)을 수행합니다.
2. **ODEX → DEX 호출 관계 검사:** 순정 `.odex` 내부의 `DEX035` 영역과 복원 출력 `DEX035`를 비교해 클래스 정의 수를 세고, 식별하려는 **(클래스, 메서드)** 쌍의 바이트코드에서 실제 `invoke-*` 명령이 단풍 도우미를 호출하는지 확인합니다. DEX 전체 문자열 표 검색만으로는 실제 호출 경로를 증명할 수 없습니다.
3. **ELF 적재 구간 및 다단계 귀속 검사:** ELF 길이, `PT_LOAD` 개수, `native-interfaces/*.json`의 오프셋 윈도 MD5(`md5_before`/`md5_after`/`md5_stock`)를 대조합니다. 상위 프로젝트 귀속을 검토할 때는 별도 확보한 상위 델타의 입·출력 지문까지 3자 비교해야 합니다.
4. **호스트 재생과 실차 확인의 분리:** `python -B tools/check.py`로 파서·소유권·공조·전환의 정상 및 거절 경계를 확인한 뒤, 실제 스마트폰 앱과 정차 차량에서의 동작은 [../CONNECTION_CHECK_KO.md](../CONNECTION_CHECK_KO.md)에 따라 독립적으로 검증합니다.
