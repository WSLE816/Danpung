# 네이티브 ELF · 시스템 설정 · 권한 · 패키징 · 런타임 스크립트 1:1 변경 근거

`1.0.5-r9`(`package-version=1.0.5.9`) 정식판은 [Native 범용 설치본](../native-dex-porter.md) 한 개입니다. 국내형 V039 네 차종과 [아이오닉 6](../../../profiles/hyundai/ceev/kor/261103/profile.json)·[기아 EV6](../../../profiles/kia/cvev/kor/261103/profile.json)를 포함한 V040 다섯 차종에서 복원을 확인합니다. 각 프로필은 순정 파일 22개와 `[patch.1..13]` 대상 지문을 기록합니다. [패키지 계약](../profiles-package.md)에서 등록 조합과 미등록 호환 후보를 구분하세요. 아래 순정 파일·오프셋 표는 아이오닉 5 V039가 기준이며 과거 실험 수치는 당시 버전의 결과입니다. [직전 공개판 기술 기록](../../changelogs/1.0.2-r7_DETAILS_KO.md) · [현재 변경 기록](../../CHANGELOG_KO.md)

> **3계층 귀속 및 저작권 경계**
> - **1층(차량 순정 V039):** OEM 순정 바이너리 지문과 계약만 참조하며 원본 바이트·역컴파일 본문은 일절 수록하지 않습니다. HDA 및 OEM 과속단속 카메라 안내음(`AudioType=3` vs `69`, 경로 안내 활성 중 `SOUND_OFF` vs 자유주행 중첩)과 계기판 하단 트랙 변경 팝업(`All_HU_CLU_PE_06`/`UHUD_202`/`UCLU_44/45`)은 차량 순정 V039 동작이며 `0.9.7-r3`도 이 순정 동작을 유지합니다.
> - **2층(상위 커뮤니티):** `upstream.projection_tbt`(`EV_LANES=0x22`), `upstream.carplay_audio_formats`(`libCarPlayAudio.so`), `HKMC_Navi_ExSL.wired.lpd`(HDA/ADAS20/V2/V23/STD/SLIF/ISLW/ISLA/단속카메라 보존), `NEMESIS 1.17.4+` LivePatch 및 `porter` (`engine=dex`, AGPL-3.0), `LIVI` 기반 CarPlay 공조·테마(`Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)`), `open-android-auto` 채널 13 정의를 단풍 독자 구현과 구분해 표기합니다.
> - **3층(단풍)**은 `bin/lp-native-porter`, `bin/lp-dex-porter`, `bin/lp-danpung`, 7앱 관리 코드 및 `src/d-native` 런타임을 구현합니다. `[patch.1]`의 Open-HMG/Leafia 조각과 별도 배포 파일 `libDAA.so`는 Micro-ABI v2로 통신합니다. xcertplay·DiPlay의 GPL-3.0-only 번역과 LIVI 파생부를 연결한 `libDCarPlay.so`, 이를 포함한 설치 USB ZIP의 실효 배포 조건은 GPL-3.0-only입니다. [고지와 출처](../../../NOTICE.md)
> - **7개 앱 ODEX/smali 훅 원장:** `HKMC_GPM`·`HKMC_DiPO` 훅은 [gpm-and-dipo-hooks.md](gpm-and-dipo-hooks.md), `HKMC_Navi_ExSL`·`Iap2ServerApp`·`PhoneProjection`·`Bluetooth`·`HKMC_BtSettings` 훅은 [navi-iap2-pp-bt-hooks.md](navi-iap2-pp-bt-hooks.md)를 참조하세요.

---

## 1.0.5-r9의 공통 설정

[설정 정의](../../../src/d-native/schema/danpung_contract.toml)와 [업데이트 처리](../../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs)는 공개 31키와 내부 6키, 은퇴 24키, 호환 별칭을 포함한 정리 62키를 관리합니다. [터널 안내](../guidance-filters.md#aacarplay-터널-안내)에서 AA와 CarPlay가 읽는 설정은 `tunnel_guide`에 대응하는 `persist.danpung.tunnel` 하나입니다. 두 시간 설정과 속성은 정리하며, 공통 스위치가 없던 이전 적용본에서 사용 여부만 가져옵니다.

## CarPlay 네이티브 경계

Stage 13의 `danpung.cp_carplay_micro_abi_v2`와 Stage 14의 `danpung.iap2_micro_abi_v2`는 각각 Core와 iAP2에 32바이트 앵커를 둔다. 각 프로세스는 자기 서비스 라이브러리 적재 후 트램펄린의 `-32 B` 위치에서 `DTrampolineFooter`를 확인하고 `32 B` `DAnchorV2`를 바인딩한다. ARM 공개 순서는 `dmb ish`로 보장한다. `1.0.5-r9`의 [`libDCarPlay.so` 등록표](../../../tools/d_native/elf.py)는 DiPO의 JNI 메서드 25개와 Iap2ServerApp의 3개를 포함한다. [Core 세션 구현](../../../src/d-native/crates/d-carplay/src/arm/session.rs) · [iAP2 구현](../../../src/d-native/crates/d-carplay/src/arm/iap2.rs)

`cpcc.layout`의 사용자 선택과 차량 장비 마스크를 결합해 세션이 승인될 때 고정한다. 두 VS 채널은 `VsKeySlot[2]`에 64바이트 키와 해당 세션의 마스크를 보관하며 세대가 끝나면 키를 지운다. 이미 승인한 세션에서 SETUP을 반복해도 마스크는 유지되며 다음 세션에는 바뀐 선택이 적용된다. [Java 정책](../../../src/kr-cpclimate/java/kr/danpung/cpc/CarPlayPolicy.java) · [키 슬롯](../../../src/d-native/crates/d-carplay/src/stream_keys.rs)

`danpung-cpc.link`는 연결 시작만으로 생성하지 않는다. 화면 오류나 종료처럼 기록할 첫 사건이 발생하면 28필드를 게시한다. 진단 사건이 없는 세션이 끝나도 마지막 실제 기록을 보존한다. [ARM 연결 기록](../../../src/d-native/crates/d-carplay/src/arm/link.rs)

유선과 공조 능력 미확인 세션은 S0을 유지한다. 준비된 무선 세션은 공조만 켜면 S1, 테마도 켜면 S2를 승인한다. 캐스퍼에서도 메인 화면의 순정 픽셀과 화면 영역을 유지한다. 이하 구버전의 C 링크는 당시 구현을 보존한 원본을 가리킨다. [승인 조건](../../../src/d-native/crates/d-carplay/src/policy.rs) · [화면 사전](../../../src/d-native/crates/d-carplay/src/display.rs)

## 1. `profile.json` 순정 기준 파일 22종, `[patch.1..13]` 순서 및 `stop=` 정지 근거

[`profiles/hyundai/neev/kor/260902/profile.json`](../../../profiles/hyundai/neev/kor/260902/profile.json)은 13개 LivePatch 대상뿐 아니라 **9개의 무수정 순정 기준 파일**까지 포함한 **총 22개 파일**의 크기·MD5·SHA-256 지문을 고정합니다.

### 1.1 `profile.json` 전체 22개 순정 기준 파일 (`stock`) 1:1 지문 고정 근거

| # | `stock` 키 (`stock_rel`) | 순정 크기 (B) | 순정 MD5 (앞 8자리) | 패치 슬롯 | 지문을 고정하는 1:1 공학 근거 (어떤 불일치를 잡는가) |
|---:|---|---:|---|---|---|
| 1 | `app/HKMC_DiPO.apk` | `1,087,987` | `011ca864` | 무수정 기준 | pure-odexed APK는 `AndroidManifest.xml`·권한·리소스 ID 테이블(`R.*`)·OEM 서명을 담고 있어, `.odex`의 `CarPlayService`/`DipoService` 훅이 참조하는 리소스·서비스 선언·APK↔ODEX 짝 불일치를 조기 탐지함 |
| 2 | `app/HKMC_DiPO.odex` | `919,848` | `3b26cdcb` | `[patch.6]` | CarPlay 회전·차선·무선 소유권·`0x11` 복구·`resetUSB` 보호·단일 `DCore` 공조(`DCL1`/`DCB1`)/테마 훅이 들어가는 핵심 ODEX 입력 지문 |
| 3 | `app/HKMC_GPM.apk` | `116,864` | `5fe8335c` | 무수정 기준 | GPM의 `GalReceiverService`·`MainActivity`·권한 선언·리소스 ID가 V039 기준과 동일한지 검증해 `216` DPI·`Hero`·자동 진입 훅의 매니페스트 불일치를 탐지함 |
| 4 | `app/HKMC_GPM.odex` | `1,851,472` | `c38a7fd6` | `[patch.5]` | AA TBT/차선·`CarControl`·선택적 프로토콜 15(5 GHz·무선 `AAC-LC`·버퍼)·외부 AP 소비 훅의 정확한 순정 ODEX 입력 지문 |
| 5 | `app/HKMC_Navi_ExSL.apk` | `338,000` | `2d027541` | 무수정 기준 | `NaviSpecialReceiver`·`NAVIGATION` 액티비티 선언과 패키지 권한/서명 일치를 검증해 `TRAPBAR` 수신기 부착 대상 APK의 변종을 차단함 |
| 6 | `app/HKMC_Navi_ExSL.odex` | `922,648` | `8d6fa29f` | `[patch.7]` | `e/a.sendClusterData` 4대 게이트(`naviDataGate` 등)와 `DanpungTrapBar` 인덱스 11 합성이 삽입되는 순정 내비 ODEX 입력 지문 |
| 7 | `app/Iap2ServerApp.apk` | `26,624` | `fde20843` | 무수정 기준 | `com.tcc.iap2server` 서비스 선언·공유 UID·매니페스트 구성을 고정해 iAP2 바인더/권한 모델이 다른 펌웨어 혼입을 방지함 |
| 8 | `app/Iap2ServerApp.odex` | `331,904` | `a672fd0e` | `[patch.8]` | CarPlay 경로 안내 컴포넌트(`getComponentInfo`)·테마 기능 플래그(`getSupportFeature`)·외부 AP Wi-Fi 송신 훅의 순정 ODEX 입력 지문 |
| 9 | `lib/libautoreceiver_infobank.so` | `1,837,108` | `48ee793a` | `[patch.1]` | AA 네이티브 수신기(`jni/1.4.1`)의 9개 ELF 오프셋(`0xb1a2c`, `0xe0f72` 등)과 STLport ABI가 일치하는지 검증하는 최우선 Fail-Fast 입력 지문 |
| 10 | `app/PhoneProjection.apk` | `1,735,137` | `4ccafb07` | 무수정 기준 | 프로젝션 매니저 UI 리소스·인텐트 필터·매니페스트 권한을 고정해 `SwitchCore`·외부 AP 훅이 타 펌웨어 리소스/액션과 어긋나지 않게 함 |
| 11 | `app/PhoneProjection.odex` | `958,152` | `14c41dbd` | `[patch.9]` | `SwitchCore`/`HolderTable` 양방향 전환 상태기계와 외부 AP 5개 소비자(`wireless/a/f`)가 삽입되는 순정 ODEX 입력 지문 |
| 12 | `lib/libiap2session.so` | `214,252` | `fc7cb675` | `[patch.2]` | 순정 iAP2 지문. `0.9.4-r5` 이후에서는 `iap2-session` 소스로 TLV 경계 검사와 공조·테마 준비 조건을 적용함 |
| 13 | `lib/libCarPlayAudio.so` | `38,312` | `2b748bf8` | `[patch.4]` | 무선 CarPlay `AAC-LC`/`Opus` 형식 협상 178바이트 패치 대상의 순정 ELF 지문 |
| 14 | `lib/libCarPlayCore.so` | `128,952` | `ef49c09b` | `[patch.3]` | CarPlay AirPlay 서버 `/info`·`SETUP`·스트림 3개 Thumb `b.w` 오프셋(`0x9c20`, `0x124b8`, `0x117a0`) 및 `0.9.5-r5` 안내음·무선 화면 유예·연결 진단 27개 사이트의 순정 ELF 지문 |
| 15 | `lib/libCarPlayUtils.so` | `469,316` | `e85385d7` | `[patch.13]` | **변환기 기준 지문:** V039 Utils 안에 FDK AAC 정의가 있고 Opus는 별도 공급자를 동적으로 조회함. 설치기는 두 파일을 정적 점검(`audit-audio`)하며 기본 프로필에서는 순정 바이트를 그대로 검증·출력함([오디오 의존성](../native-audio-porter.md)). `-6735` 스텁 빌드(일부 구형 EV6 계열)와 구분해 `src/ev6aac` 선택 여부를 기계적으로 판별함 |
| 16 | `onebin/neev_kr/featurexml.cfg` | `1,226` | `6c739ea4` | `[patch.12]` | 국내 아이오닉 5(`neev_kr`)의 무선 프로젝션 3개 제외 행이 포함된 순정 기준 파일 지문(내장 Rust 변환 검증용) |
| 17 | `etc/permissions/com.hkmc.software.wifi.module.xml` | `83` | `bdb0ddac` | 무수정 기준 | **권한 기준선 증명:** 순정 `/system/etc/permissions/`에 기본 Wi-Fi 모듈 선언만 존재하고 `[file.1..4]` 무선 4종 XML이 부재함을 확인. 제조사가 일부 무선 권한 XML을 달리 배포한 파생 펌웨어를 탐지함 |
| 18 | `app/HKMC_BtSettings.apk` | `5,621,169` | `a95744df` | 무수정 기준 | 블루투스 설정 화면 XML/문자열/아이콘 리소스가 V039와 동일한지 고정해 `kr-btsettings-menu` 메뉴 노출 및 기기 삭제 UI 리소스 ID 불일치를 차단함 |
| 19 | `app/HKMC_BtSettings.odex` | `1,057,344` | `dc56bcfe` | `[patch.11]` | 한국형 무선 프로젝션 설정 메뉴 노출과 활성 세션 선종료 삭제 보호(`DanpungProjectionDelete`)가 삽입되는 순정 ODEX 입력 지문 |
| 20 | `framework/com.broadcom.bt.jar` | `284,841` | `dbf374aa` | 무수정 기준 | **클래스패스 ABI 고정:** `Bluetooth.odex`(`src/kr-bluetooth` 11개 훅)가 링크하는 Broadcom BTCM 프레임워크 JAR의 바이트코드를 고정해 타 펌웨어의 BTCM 시그니처/메서드 테이블 변경을 컴파일·검증 단계에서 즉시 검출함 |
| 21 | `app/Bluetooth.apk` | `576,579` | `641b1109` | 무수정 기준 | `com.android.bluetooth` 서비스·권한·브로드캐스트 리시버 선언을 고정해 `Bluetooth.odex` 11개 인라인 훅의 시스템 권한·인텐트 계약 일치를 확인함 |
| 22 | `app/Bluetooth.odex` | `1,925,896` | `2a3b57b2` | `[patch.10]` | 대칭 듀얼폰 간섭 차단·SPP 리스너 재수신·`0x834` HFP 취소 가드 인라인 훅의 순정 ODEX 입력 지문 |

> **무수정 기준 파일 9종 요약:** 7개 `.apk`는 pure-odexed 앱의 매니페스트·권한·리소스 ID(`R.*`, `files/porter/ref/<App>.res` 생성 기준)·서명과 형제 `.odex`의 짝 일치를 검증하고, `framework/com.broadcom.bt.jar`는 `Bluetooth` 빌드 클래스패스 ABI를, `etc/permissions/com.hkmc.software.wifi.module.xml`은 순정 Wi-Fi 권한 기준선을 각각 보장합니다(`lib/libCarPlayUtils.so`는 `0.9.4-r5` 이상에서 `[patch.13]` 대상으로 승격되어 순정 오디오 변환기·어댑터 경로를 검증·적용합니다).

### 1.2 `[patch.1..13]` 실행 엔진 · 순서 설계 근거와 `stop=` 프로세스 정지 이유

1. **1-기반 번호 규율 (`[patch.1..13]`):** `NEMESIS 1.17.4+`의 `NEMESIS.data`(`version=1.3`, 내부 `meta.c` INI) 파서는 `[patch.0]`·`[file.0]`·`[prop.0]`을 무시하므로 [`tools/package_format.py`](../../../tools/package_format.py)가 0-기반 섹션을 하드 에러로 거부하고 `[patch.1..13]`, `[prop.1..4]` 및 연속된 파일 번호를 검사합니다. Native 기본 구성은 `[file.1..8]`을 사용합니다.
2. **Native 정식판의 `engine=exec` 패치 13개와 실행기 선택**
   - 관리 앱과 시스템 앱의 설치 경로는 다릅니다. `[app.0]`은 관리 APK를 설치합니다. 시스템 파일은 패치별로 세 개의 ARM 실행기 중 하나를 호출합니다. `[patch.1..4]`와 `[patch.13]`은 `bin/lp-native-porter`의 `fragment` 명령으로 실행하며, 프로필에 등록된 기능과 순정 ELF 검증에 성공하면 승인된 조립 결과를 적용합니다(아래 2절의 C 함수·오프셋은 기준 프로필 NEEV V039에서의 비교 근거이며, 현재 Rust 구현과 차종별 조각 검증 경로는 [Rust 실행기와 어셈블리 레시피](../native-assembly-porter.md) 및 [CarPlay 오디오 네이티브 포팅](../native-audio-porter.md)에서 확인할 수 있습니다).
   - **`[patch.5..11]`**은 [`bin/lp-dex-porter`](../../../src/kr-livepatch/dex-porter/src/device.rs)가 시스템 앱 7개의 순정 ODEX를 읽고 펌웨어 세대에 대응하는 편집 규칙을 적용합니다. 각 DEX를 순정 KitKat `dexopt`로 최적화하고 ODEX를 다시 읽어 확인합니다. 조건이 맞지 않거나 편집 대상이 모호하면 중단합니다.
   - **Java 포터와의 대조**에는 `fp/<App>.{zip,ids}`, `delta/<App>.delta`, `ref/<App>.res`로 이루어진 기준 지문 팩을 사용합니다. 등록하지 않은 프로필의 검증용 ZIP은 이 팩을 `engine=dex`로 NEMESIS의 `porter`에 전달합니다. Native의 차량용 파일에는 지문 팩을 넣지 않습니다. `profiles/hyundai/neev/kor/260902/patches/*.lpd`는 클린룸 체인의 기준 델타 검증에 사용합니다.
3. **왜 `[patch.12]`(`featurexml`, `engine=exec`, `optional=1`)가 선택적으로 실행되는가:** `/system/onebin/*/featurexml.cfg`는 `.lpd` 바이너리 델타가 아닌 내장 텍스트 변환(`lp-danpung cfg featurexml`)이며, `neev_kr`·`ax1_kr`·`nx4_kr`·`ceev_kr`·`cvev_kr` 이외의 국내형 `*.KOR.*` 차종은 서로 다른 디렉터리명과 제외 행 구성을 가질 수 있습니다. 일치하는 제외 행이 `0`건이면 `exit 10`(NEMESIS pass-through)을 반환해 설치를 중단하지 않고 자연스럽게 통과시키며, 이 용도에 한해 `optional=1`을 부여합니다.
4. **왜 `stop=` 프로세스를 명시해야 하는가 (`NEMESIS 1.17.2` 설치 큐 vs `repair` 실시간 정지):**
   - `NEMESIS 1.17.2`에서는 Android 실행 중 일반 설치·제거 시 앱을 즉시 강제 종료하지 않고 패치 큐 완료 후 **단일 재부팅 카운트다운**으로 새 오버레이를 활성화하며, **`stop=` 목록은 `nemesis livepatch repair` 등 온라인 재적용 시** 대상 프로세스를 정확히 재기동하는 데 사용됩니다.
   - **네이티브 `.so` (`[patch.1..4, 13]`):** 실행 중인 프로세스가 `dlopen()`으로 적재한 `.so`는 커널이 기존 inode의 페이지 매핑(`mmap`)을 유지하므로, 프로세스를 정지하지 않은 채 새 파일을 바인드 마운트하면 구 코드 페이지 잔류·신구 ABI 혼재 및 `SIGBUS`/크래시가 발생합니다.
   - **Dalvik `.odex` (`[patch.5..11]`):** Android 4.4.2 Dalvik VM은 앱 기동 시 형제 `.odex` inode를 `mmap()`해 클래스·가상 테이블을 메모리에 캐시하므로, 온라인 재빌드 시 정확히 해당 소유 프로세스를 정지해 새 inode로 깨끗하게 재적재되도록 강제합니다.

| 슬롯 | `key` | `target` | 엔진 / 패키지 페이로드 / `optional` | `stop=` 프로세스 목록 | 각 프로세스를 반드시 정지해야 하는 1:1 이유 |
|---|---|---|---|---|---|
| `[patch.1]` | `libautoreceiver_infobank.so` | `/system/lib/libautoreceiver_infobank.so` | `exec` / `fragment aa-receiver` / `false` | `com.google.android.projection.sink,com.daudio.app.dipo` | `com.google.android.projection.sink`(GPM)가 `System.loadLibrary()`로 직접 `dlopen`/`mmap`하므로 즉시 해제 필요. `com.daudio.app.dipo`(DiPO)는 AA↔CP 프로젝션 세션·`DCore` 공조 레일(`DCL1`/`DCB1`)·`DanpungMainOwner`를 GPM과 공유하므로 라이브 교체 중 반쪽 상태(혼재 IPC)를 막기 위해 함께 정지함 |
| `[patch.2]` | `libiap2session.so` | `/system/lib/libiap2session.so` | `exec` / `fragment iap2-session` / `false` | `com.tcc.iap2server,com.daudio.app.dipo` | `com.tcc.iap2server`(`Iap2ServerApp`)가 `libiap2session.so`를 직접 `dlopen`/`mmap`함. `com.daudio.app.dipo`는 `danpung-theme.ready`/`reply`·iAP2 Binder 세션을 통해 이 라이브러리와 직접 협상하므로 동시 정지로 stale iAP2 세션 및 테마 프로토콜 불일치를 차단함 |
| `[patch.3]` | `libCarPlayCore.so` | `/system/lib/libCarPlayCore.so` | `exec` / `fragment carplay-core` / `false` | `com.daudio.app.dipo` | `com.daudio.app.dipo`의 CarPlay AirPlay 네이티브 스택이 직접 `mmap`함. `/info`·`SETUP`·스트림 훅과 4-슬롯 `SESSION_VER=2` 세션 래치·스트림 키(`cpc-vs-*.key`)가 DiPO 프로세스 수명과 1:1 결합되어 있어 재적재 전 종료 필수 |
| `[patch.4]` | `libCarPlayAudio.so` | `/system/lib/libCarPlayAudio.so` | `exec` / `fragment carplay-audio-formats` / `false` | `com.daudio.app.dipo` | `com.daudio.app.dipo`가 무선 CarPlay 오디오 스트림 초기화 시 `dlopen`함. 순정 오디오 테이블을 `mmap`한 기존 프로세스를 정지해야 178바이트 수정본(`AAC-LC`/`Opus`)이 즉시 적용됨 |
| `[patch.5]` | `HKMC_GPM` | `/system/app/HKMC_GPM.odex` | `exec` / `odex HKMC_GPM` / `false` | `com.google.android.projection.sink` | Dalvik이 `HKMC_GPM.odex`를 `mmap`해 보유하는 유일한 소유 프로세스. 정지 없이 바인드 마운트하면 구 순정 바이트코드가 메모리에 잔류함 |
| `[patch.6]` | `HKMC_DiPO` | `/system/app/HKMC_DiPO.odex` | `exec` / `odex HKMC_DiPO` / `false` | `com.daudio.app.dipo` | `HKMC_DiPO.odex`의 Dalvik 소유 프로세스. 공조 `DCoreClimateClient`/`ClimateAuthority`(`DCL1`)·CarPlay 소유자·차선 소비자를 새 `.odex`로 완전히 재적재하기 위해 정지 필수 |
| `[patch.7]` | `HKMC_Navi_ExSL` | `/system/app/HKMC_Navi_ExSL.odex` | `exec` / `odex HKMC_Navi_ExSL` / `false` | `com.mnsoft.navi` | `HKMC_Navi_ExSL.odex`의 Dalvik 소유 프로세스. `sendClusterData` 4대 게이트와 `TRAPBAR` 리시버가 로드된 새 `.odex`로 계기판 소유권 경계를 일관되게 전환하기 위해 정지 필수 |
| `[patch.8]` | `Iap2ServerApp` | `/system/app/Iap2ServerApp.odex` | `exec` / `odex Iap2ServerApp` / `false` | `com.tcc.iap2server` | `Iap2ServerApp.odex`의 Dalvik 소유 프로세스. iAP2 부트스트랩 시 `Iap2Service`와 `RouteGuidanceItem` 새 바이트코드를 적용하려면 기존 프로세스 종료 필수 |
| `[patch.9]` | `PhoneProjection` | `/system/app/PhoneProjection.odex` | `exec` / `odex PhoneProjection` / `false` | `com.daudio.app.phoneprojection` | `PhoneProjection.odex`의 Dalvik 소유 프로세스. `SwitchCore`·`HolderTable`·외부 AP 소비자 32개 훅을 메모리 캐시 충돌 없이 활성화하기 위해 정지 필수 |
| `[patch.10]` | `Bluetooth` | `/system/app/Bluetooth.odex` | `exec` / `odex Bluetooth` / `false` | `com.android.bluetooth` | `Bluetooth.odex`의 Dalvik 소유 프로세스. 11개 BTCM/SPP 인라인 훅은 기존 메서드 본문 치환이므로 `com.android.bluetooth` 재기동 없이는 구 BTCM 상태기계가 계속 실행됨 |
| `[patch.11]` | `HKMC_BtSettings` | `/system/app/HKMC_BtSettings.odex` | `exec` / `odex HKMC_BtSettings` / `false` | `com.android.btsettings` | `HKMC_BtSettings.odex`의 Dalvik 소유 프로세스. 무선 프로젝션 설정 메뉴 및 `DanpungProjectionDelete` 삭제 보호 훅을 즉시 반영하기 위해 정지 필수 |
| `[patch.12]` | `featurexml` | `/system/onebin/*/featurexml.cfg` | `exec` (`cfg`) / `null` (내장 Rust 변환) / `true` | `com.daudio.app.phoneprojection,com.daudio.app.dipo` | 무선 기능 제외 행 주석 처리 이후 프로젝션 UI/서비스가 이전 기능 가용성 캐시를 유지하지 않도록 `PhoneProjection`과 `DiPO`를 재시작하게 함(전체 `PackageManager` 기능 목록 갱신은 다음 부팅 시 `wrapper=1`에서 완료) |
| `[patch.13]` | `libCarPlayUtils.so` | `/system/lib/libCarPlayUtils.so` | `exec` / `fragment carplay-utils-converter` / `false` | `com.daudio.app.dipo` | 순정의 오디오 변환기 제공 여부를 검사하고 등록된 차종의 선택형 어댑터 경로를 처리함 |

---

## 2. 네이티브 ARM ELF32 (`.so`) 단계별 · 오프셋별 1:1 공학 근거

### 2.1 `libautoreceiver_infobank.so` (`1,837,108 → 1,861,908 B`, `PT_LOAD 2 → 3`)

[`profiles/hyundai/neev/kor/260902/native-interfaces/libautoreceiver_infobank.so.json`](../../../profiles/hyundai/neev/kor/260902/native-interfaces/libautoreceiver_infobank.so.json)은 총 **6개 누적 단계**와 **9개 파일 오프셋 패치/검증 사이트**를 정의합니다.

#### 2.1.1 6단계 ELF 진화 계보 1:1 근거

| 단계 순서 | 단계 ID (`stages[].id`) | 선행 단계 | 크기 (B) | MD5 (앞 8자리) | 귀속 계층 | 이 단계를 분리·적용한 공학 근거 |
|---:|---|---|---:|---|---|---|
| 1 | `stock` | — | `1,837,108` | `48ee793a` | 순정 V039 | 공장 출고 Infobank AA 수신기(`jni/1.4.1`). GAL `1.6` 고정, `0x8006`/`0x8007` 원문 미전달, `CarControl` 미지원 |
| 2 | `upstream.projection_tbt` | `stock` | `1,857,226` | `c08410a8` | 상위 기반 | `PT_LOAD` 3번째 세그먼트(`+20,118 B`)를 추가해 상위 길안내 브리지와 레거시 `EV_LANES=0x22` 콜백 경로를 구축. 순정 `1,837,108 B`(`0x1c0834`) 바깥에 추가 세그먼트가 생기므로 이후 `0x1c414c`/`0x1c429a`는 `md5_stock="outside"`가 됨 |
| 3 | `danpung.kr_wired_utf8` | `upstream.projection_tbt` | `1,857,226` | `850cf53d` | 단풍 | 크기 변화 없이 기존 세그먼트 슬롯 내에서 `.03-r8.2` STLport 인라인 버퍼 미초기화 크래시(`0xa6c38`) 수정과 한국어 3바이트 UTF-8 절단 방지 도우미([`src/kr-wired/utf8_prefix.S`](../../../src/kr-wired/utf8_prefix.S), 32 B 슬롯)를 반영 |
| 4 | `danpung.aa_transport` | `danpung.kr_wired_utf8` | `1,861,020` | `89fc2f0a` | 단풍 | [`src/kr-aanav/transport.S`](../../../src/kr-aanav/transport.S)의 핵심 원문 전달 계층(`+3,794 B`): `0x8006`/`0x8007` `BEGIN`/`CHUNK`/`COMMIT`(CRC32)/`END`, 동적 `VERSION_REQUEST`(`danpung_aa_request`), `MediaSink` `-253` 방어(`danpung_sink_default`), `LAR1` 원문 수신 탭(`danpung_route_tap`) |
| 5 | `danpung.aa_transport_cc` | `danpung.aa_transport` | `1,861,780` | `01d092b8` | 단풍 | `+760 B`: AA `CarControl`(`serviceId=13`)을 위해 ch-0 `ServiceDiscoveryResponse`(`type=6`)에서 `dpcc1:<hex>` 벤더 확장 선언을 실제 `CarControl` Protobuf 디스크립터로 인플레이스 치환(`danpung_sdp_rewrite`)하고 채널 13 수신 탭을 확장 |
| 6 | `danpung.aa_transport_cc_tx` | `danpung.aa_transport_cc` | `1,861,908` | `86b3c2e1` | 단풍 | `+128 B`: 최종 공개 `LPD1` 대상. `DANPUNG_RAW_TAP` 활성 시 채널 13 송신 제어 메시지(`0x8002`, `0x8004`, `0x8005`, `0x8007`)까지 `LAR2` 링에 기록(`transport.S:1805-1839`)해 양방향 공조 진단을 완결 |

#### 2.1.2 9개 파일 오프셋 사이트 1:1 공학 근거 (`libautoreceiver_infobank.so.json`)

| # | 사이트 ID (`sites[].id`) | 파일 오프셋 (`len`) | 유형 (`kind`) | 순정/선행 동작 (`before_stage`) | 패치 후 동작 (`after_stage`) | 생략 시 발생하는 구체적 장애 |
|---:|---|---|---|---|---|---|
| 1 | `aa.version_request.bl` | `0x1c414c` (`4 B`) | `bl-retarget` (`md5_stock="outside"`) | `upstream.projection_tbt`의 `PT_LOAD #3` 브리지 내부 `BL` 호출(`danpung.kr_wired_utf8` 단계)로 기존 레거시 길안내 처리기만 호출 | 단풍 추가 세그먼트의 [`transport.S`](../../../src/kr-aanav/transport.S) 진입점(`danpung_nav_transport`)으로 `BL` 재지정. `0x8006`/`0x8007`이면 16 KiB/256 B 청크 + CRC32로 `BEGIN/CHUNK/COMMIT/END` 발행 후 레거시 브리지를 체인 호출하고, `>= 5.1` 세션의 `0x8008` `-253` 반환을 `0`으로 흡수 | `0x8006`/`0x8007` 원문 Protobuf가 `DanpungNavBridge`에 전혀 전달되지 않아 AA 방향별 추천 차선 보존과 `0x8008` `-253` 방어가 모두 무력화됨 |
| 2 | `aa.version_request.body` | `0xb1a2c` (`20 B`) | `insn-replace` | 순정 GAL `VERSION_REQUEST` 버퍼에 고정 `1.6`(`00 01 00 01 00 06`) 바이트를 직접 작성(선행 단계에서 인접 윈도 1차 수정됨) | `danpung_aa_request`(`transport.S:392-488`)를 호출해 `/data/nemesis/danpung-control/aa_version`을 읽고 허용표(`.Laa_table`: `1.6`..`6.1`) 검증 후 버퍼를 채우며 `>= 5.1` 시 `danpung_session_high=1` 설정, `aaversion v=1` 로그 출력 및 `RAW_EPOCH` 증가 | 사용자가 `aa_version`을 바꿔도 GAL `1.6`만 고정 송신되어 AA 상위 프로토콜 협상(`5.1`/`6.1`) 및 `danpung_session_high` 연동 방어가 작동하지 않음 |
| 3 | `aa.version_request.priority` | `0xb1a56` (`2 B`) | `insn-replace` | 순정 `VERSION_REQUEST` 직후 송신 경로의 2바이트 Thumb 명령(고정 `1.6` 기준 레지스터/우선순위 플래그) | 동적 `danpung_aa_request` 반환값과 호환되도록 `VERSION_REQUEST` 송신 우선순위/플래그 인자를 2바이트 Thumb 명령으로 보정 | `aa.version_request.body`에서 동적 버전을 채운 뒤 직후 송신 호출의 인자/플래그가 어긋나 핸드셰이크 프레임이 잘못 송신되거나 레지스터 손상 발생 |
| 4 | `aa.media_sink.default` | `0xb5340` (`4 B`) | `bl-retarget` | `MediaSink` 메시지 스위치의 `default:` 분기에서 미인식 메시지 타입에 대해 즉시 오류 `-253` 반환 | `danpung_sink_default`(`transport.S:490-521`)로 분기해 `aakind` 통계 기록 후 `0x8015`는 항상 `0`으로 흡수, `0x8014`는 `danpung_session_high != 0`(`>= 5.1`)일 때만 `0`으로 흡수하고 그 외 미지 메시지만 `-253`(`mvn r7, #252`) 유지 | AA `5.1`/`6.1` 연결 시 스마트폰이 보내는 신규 미디어 싱크 메시지(`0x8014`/`0x8015`)에 순정 수신기가 `-253`을 응답해 폰이 프로젝션 세션을 즉시 강제 종료함 |
| 5 | `aa.route.raw_tap` | `0xe150e` (`4 B`) | `bl-retarget` | `MessageRouter::routeMessage`가 수신 프레임을 직접 엔드포인트로 디스패치 | `danpung_route_tap`(`transport.S:525-694`)을 경유. 채널 `!= 0`의 미디어(`type < 2`)는 즉시 바이패스하고, `aaraw.on`이 있을 때만 비-미디어 프레임을 `LAR1` 64슬롯 링 버퍼(8 MiB × 2)에 비동기 기록. `PhoneStatus` 엔드포인트와 ch-0 TLS(`type=3`)는 `RAW_F_WITHHELD`로 본문 0 B 차단, MAC·9자리 숫자 마스킹(`danpung_raw_mask`) | 실차 패킷 진단 시 수신 원문 프레임(`0x8006`/`0x8007`/채널 13 제어 등)을 프라이버시 안전 경계(`RAW_F_WITHHELD`·마스킹) 하에 수집할 수 없음 |
| 6 | `aa.tx.unencrypted` | `0xe0f62` (`4 B`) | `bl-retarget` | 암호화 전(평문) 송신 경로에서 `danpung_queue_outgoing` 직접 호출 | `danpung_tx_tap_unenc` 경유. `aaraw.on` 활성 시 허용 목록에 든 평문 제어·초기 핸드셰이크 송신 프레임을 `LAR2`(`RAW_F_TX | RAW_F_STAGE_TX`)로 기록 | TLS 수립 이전 핸드셰이크(버전 요청 등)의 실제 헤드유닛 송신 바이트를 진단 로그에서 추적할 수 없음 |
| 7 | `aa.tx.encrypted` | `0xe0f72` (`4 B`) | `bl-retarget` | TLS 암호화 송신 경로에서 `danpung_queue_outgoing` 직접 호출 | `danpung_tx_tap_enc` → `danpung_tx_enc_entry` 경유. **항상** ch-0 `type=6`(`ServiceDiscoveryResponse`)을 검사해 `danpung_sdp_rewrite`로 `dpcc1:<hex>` 벤더 확장 엔트리를 표준 `CarControl`(`serviceId=13`) Protobuf 디스크립터로 인플레이스 치환(`aasdp v=1`). 또한 `aaraw.on` 활성 시 ch-13 TX(`0x8002`/`0x8004`/`0x8005`/`0x8007`)와 내비 TX(`0x8001`/`0x8002`)를 `LAR2`(`RAW_F_ENC`)로 기록 | **치명적:** 순정 `jni/1.4.1` Java 계층에는 `CarControl` 서비스 직렬화 코드가 없어 벤더 확장(`dpcc1:`) 우회 치환이 필수임. 이 사이트가 빠지면 스마트폰이 채널 13 `CarControl`을 전혀 인식하지 못해 AA `Hero` 공조 레일이 영구 비활성화됨 |
| 8 | `aa.rx.control` | `0xe0fee` (`4 B`) | `bl-retarget` | `ChannelManager` 수신 채널 제어 경로에서 `danpung_route_channel_control` 직접 호출 | `danpung_ctrl_tap` 경유. `aaraw.on` 활성 시 채널 열기(`type=7` `OpenRequest`)·닫기(`type=9` `CloseNotification`) 제어 프레임을 `LAR2`(`RAW_F_STAGE_CTRL`)로 기록 | AA 채널 13(`CarControl`)·내비 채널의 Open/Close 수명 전이와 프로토콜 오류 시점을 진단 링에서 관측할 수 없음 |
| 9 | `aa.utf8_helper` | `0x1c429a` (`32 B`) | `verify-only` (`md5_stock="outside"`) | `danpung.kr_wired_utf8` 단계에서 `PT_LOAD #3`의 정확히 32바이트 슬롯에 배치된 [`danpung_utf8_prefix`](../../../src/kr-wired/utf8_prefix.S) | 후속 `aa_transport*` 단계들(`md5_before == md5_after == 317eb1c9...`)에서 단 1바이트도 덮어쓰이지 않았음을 무결성 검증 | 한국어 3바이트 UTF-8 도로명/안내문이 `96 B` 고정 버퍼 끝에서 코드포인트 중간에 절단되어 계기판 문자열 깨짐·JNI UTF-8 변환 크래시 유발 |

#### 2.1.3 `transport.S` STLport 인라인 버퍼 크래시(`0xa6c38`) 수정 및 `utf8_prefix.S` 근거

- **`.03-r8.2` `0xa6c38` STLport 생성자 크래시 수정 (`transport.S:285-344`):** 과거 실차 AA 길안내 시작 즉시 크래시(`0xa6c38` 널 포인터 쓰기, 호출자 `0x18b5`)의 원인은 `danpung_emit`이 스택의 32바이트 `std::string` 객체(`sp+16`, `sp+48`)를 `0`으로만 채운 채 OEM 범위 복사 도우미(`[r4, #24]`)에 넘겼기 때문입니다. Android 4.4.2 STLport `basic_string`은 SSO(Short String Optimization) 내부 버퍼의 시작/끝 포인터가 자기 자신의 인라인 버퍼를 가리키도록 생성자 초기화를 전제합니다. 따라서 `danpung_emit`은 두 스택 문자열 모두에 순정 생성자(`danpung_original_string_init`)를 `danpung_init_string`으로 꼬리 호출한 뒤 콜백 완료 후 소멸자(`[r4, #28]`)로 해제합니다.
- **`src/kr-wired/utf8_prefix.S` (`danpung_utf8_prefix`):** 입력 길이 `r1 <= 96`이면 원본 길이를 그대로 반환하고, `r1 > 96`일 때만 `input[96]`에서 시작해 UTF-8 연속 바이트(`(b & 0xC0) == 0x80`)인 동안 `r0`를 1씩 감소시킵니다. 끝의 `.fill 2, 2, 0xbf00`(Thumb `nop` 2개)으로 원본 32바이트 슬롯 크기를 정확히 보존해 `aa.utf8_helper` 검증 해시(`317eb1c9...`)를 유지합니다.

---

#### 2.1.4 `0.9.5-r3` 이후의 AA 수신기 구조 포팅

앞 표의 오프셋과 SHA-256은 NEEV V039 순정에서 재현하는 기준값입니다. 차량의 설치기는 ELF의 SONAME, 세그먼트, 동적 심볼과 재배치를 읽어 명세의 9개 수정 지점과 각 진입점의 레지스터·명령 문맥을 찾습니다. 각 지점은 정확히 한 번 매칭되어야 하며, 기존 호출의 변위가 달라지면 명령의 종류와 실제 목적 함수를 확인합니다. 예를 들어 버전 요청에서 배열 할당·해제를 호출하는 BLX는 해당 PLT 엔트리에 도달해야 하고, 상위 문자열 소멸자의 두 간접 분기는 Thumb에서 ARM으로 전환하는 짧은 코드와 최종 동적 심볼까지 확인합니다. [검색 명세](../../../toolchain/native-recipes/aa-receiver/recipe.json) · [Rust 포터](../../../src/kr-livepatch/native-porter/src/aa_receiver.rs)

호스트 체인은 `transport.S`를 주소 0에 링크하고 외부 `R_ARM_REL32` 45개를 추출합니다. 설치기는 23개 역할의 상대 주소표 `aanav_table`을 구성해 각 참조를 다시 바인딩하며, 상위 TBT 조각의 외부 상대 주소 5개와 단풍 전송기로 들어가는 호출도 대상에 맞춥니다. 두 조각과 프로그램 헤더를 배치한 뒤 RW 꼬리의 300바이트, 코드/데이터 범위, 분기를 검사하며, 같은 파일에 재적용할 때는 이미 설치된 조각 및 각 분기가 계산된 결과와 같아야 승인합니다. [소스 단계](../../../toolchain/chain/native_stages.py) · [ARM 링크와 독립 PLT·PHDR 이동 회귀](../../../tests/porting/test_structural_aa.py)

### 2.2 `libCarPlayCore.so` (`128,952 → 177,760 B`, `PT_LOAD 2 → 3`)

기준 V039에서 `0.9.6-r0`의 `danpung.cp_appearance_096r0`까지 12단계와 31개 수정 지점을 기록한다. `0.9.6-r0`의 출력은 177,760바이트(MD5 앞 8자리 `014b1124`)다. `0.9.6-r4`의 `danpung.cp_display_delivery`는 아래 네 지점을 더한 `181,276`바이트(MD5 앞 8자리 `d953a734`, `0.9.6-r4`에서 `hooks.c`/네이티브 코드 변경 `0`건으로 불변)다. 순정 오디오·화면·테마 처리별 지문은 [Core 변경 명세](../../../profiles/hyundai/neev/kor/260902/native-interfaces/libCarPlayCore.so.json)에서 확인할 수 있다.

#### 2.2.1 12단계 ELF 진화 계보 1:1 근거

| 단계 순서 | 단계 ID (`stages[].id`) | 선행 단계 | 크기 (B) | MD5 (앞 8자리) | 이 단계에서 추가된 공학 근거 |
|---:|---|---|---:|---|---|
| 1 | `stock` | — | `128,952` | `ef49c09b` | 순정 V039 CarPlay AirPlay 코어. `vehicleStateProtocolInfo`·하단 독 `viewAreas`·`type=130/111` 스트림 미지원 |
| 2 | `danpung.cp_climate` | `stock` | `187,716` | `cf947ecc` | `PT_LOAD #3` 추가: `hooks.c` + `vspi.bplist`(`44,348 B`) 삽입. `/info`·`SETUP`·`type=130` 레인 0/1(포트 `7130`/`7131`) 공조 프로토콜(C1) 활성화 |
| 3 | `danpung.cp_climate_theme` | `danpung.cp_climate` | `194,204` | `d381e6b4` | `+6,488 B`: `vspi-theme.bplist`(`506 B`), 테마 전용 `Center_Display`/`Cluster_Display`·`move_hid`·`enhancedRequestCarUI`·`uiSyncInfo`, 레인 3(포트 `7135`) 및 `type=111`(포트 `7132`) 추가(C2) |
| 4 | `danpung.cp_climate_theme_diag` | `danpung.cp_climate_theme` | `197,824` | `16d79e14` | `+3,620 B`: `CpLayoutDiag`용 숫자 전용 요약 파일(`danpung-cpc.info`, `.setup`, `.streams`)과 `cpc-airplay`(`0600`) 기록 추가(자격증명·키·식별자는 로그 출력 금지) |
| 5 | `danpung.cp_climate_theme_latch` | `danpung.cp_climate_theme_diag` | `196,632` | `21328c34` | `0.9.4-r5` 이전 기준. `flock` 직렬화 4-슬롯 `SESSION_VER=2` `AirPlayReceiverSessionRef` 스코프 `cpc-session.latch` 테이블(`+0s/+5s/+6s+` 일관 유지, `why=7` info-first 추적, `OFFER_THEME_MASK=0xA`), 20초 `danpung-theme.gate`, `cpc_setup_hook()` `"features"` 4상태(`NULL`·잘못된 타입·빈 `[]`·유효 재제안) 구분, `SETUP`/`stream`/`/info` 전 구간 소형 화면(`< 1280 px`, `danpung-cpc.screen`·`ax1_kr/featurexml.cfg`) 와이드 테마 차단 가드, 및 `session_table_write()` 실패 시 `PHDR[3]` RW 세그먼트 말단(`0x20348`, `256 B`, `T_RW_LATCH=31`) 프로세스 내 단조 폴백 클램프를 적용 |
| 6 | `danpung.cp_climate_theme_pair_r5` | `stock` *(비교 기준: `danpung.cp_climate_theme_latch`)* | `195,584` | `ac34c524` | 현재 세션이 VSP와 보조 화면을 제안하고 두 기능이 준비된 경우에만 테마와 공조를 함께 광고하며, 나머지 세션은 순정 화면과 스트림을 사용함 |
| 7 | `danpung.cp_climate_layout_095r1` | `stock` | `167,696` | `252325e8` | `SETUP` 시점의 요소 선택과 장비별 단계를 고정해 `/info`와 두 VS 채널에 적용함(복원 지문 검증 완료, 차내 표시·조작 실차 확인 대상) |
| 8 | `danpung.cp_seat_fan_level_095r4` | `stock` | `167,612` | `22edb641` | 앞좌석 통풍을 실측 단계 하나로 OFF와 활성 상태로 표현함(4차종 V039 복원 출력 일치) |
| 9 | `danpung.cp_nav_audio_095r5` | `stock` | `168,972` | `9aaa772b` | `0.9.5-r5` CarPlay 안내음 1차 시험 단계: 101번 보조음 스트림 선행 도착 기억 및 48 kHz 모노 Opus 부분 부족 1블록 유예 도입(`libCarPlayAudio.so` 시험본과 병행 식별용) |
| 10 | `danpung.cp_nav_audio_auto_095r5` | `stock` | `168,664` | `8a173ab9` | `0.9.5-r5` CarPlay 안내음 자동 보정 단계: `cp_nav_audio` 별도 공개 스위치를 은퇴하고 101번 스트림 협상 형식(유선 LPCM 직접 전달 / 무선 Opus 디코딩 후 전달)에 따라 자동 처리함 |
| 11 | `danpung.cp_screen_link_095r5` | `stock` | `176,056` | `c5872401` | `0.9.5-r5` 배포 기준(SHA-256 `01419341d9e0…`, 4차종 V039 복원 출력 일치): 공조·테마·안내음 위에 공조 설정과 독립된 무선 화면 1.5초 이어읽기 유예(`screen_grace.h`, `screen_io.inc`)와 제어 TCP·종료·활동 시점 숫자 요약 진단(`link_diag.inc`, `link_seg.inc`, 기존 세션 소유자 256 B와 분리 영역)을 통합함 |
| 12 | `danpung.cp_appearance_096r0` | `stock` | `177,760` | `014b1124` | 테마 `/info`와 승인된 두 화면의 차량 조명 연동 |

#### 2.2.2 31개 파일 오프셋 사이트 1:1 공학 근거 (`libCarPlayCore.so.json`)

**A. 공조 · 테마 3개 Thumb `b.w` 사이트 (`cpc.info`, `cpc.setup`, `cpc.stream`)**

| # | 사이트 ID (`sites[].id`) | 파일 오프셋 (`len`) | 순정 명령 (`stock`) | 패치 후 동작 (`hooks.c` / `seg.S`) | 생략 시 발생하는 구체적 장애 |
|---:|---|---|---|---|---|
| 1 | `cpc.info.0x9c20` | `0x9c20` (`4 B`, `bl-retarget`) | `bl AirPlayCopyServerInfo` | `b.w cpc_stub_info` → `cpc_info_hook`: 공조(`cpclimate.on`+`danpung-cpc.ready` PID 일치)·테마(`cptheme.on`+`danpung-theme.ready`+`danpung-theme.reply`) 양쪽 게이트와 동일 세션 동시 승인(`active_theme && (approved & 3u) == 3u`)을 모두 충족한 와이드 화면(`displays[0].widthPixels >= 1280`)에서만 `cpcc_group()`(`cpcc.layout` ∩ `danpung-cpc.caps`)으로 필터링한 `vspi.bplist`를 `vehicleStateProtocolInfo`에 주입(`vspi-theme.bplist`는 `/info`에 미주입)하고 `sourceVersion="950.7.1"`, `displayPanels`, 하단 독 `viewAreas`(`viewAreaStatusBarEdge=1`), `Center_Display`/`Cluster_Display`·`uiSyncInfo`·`enhancedRequestCarUI`·`cpc-airplay`(`0600`)를 함께 활성화. `< 1280` 소형 CarPlay 화면(캐스퍼 등)이거나 어느 한쪽 게이트·세션 승인이 충족되지 않거나 가드가 발동된 경우에는 **CarPlay 공조와 테마를 모두 보류**해 순정 CarPlay `/info` 레이아웃을 보존 | iOS가 차량을 일반 구형 CarPlay 수신기로 인식해 `vehicleStateProtocol`과 하단 공조 독, CarPlay 테마 UI 자체를 제안하지 않음 |
| 2 | `cpc.setup.0x124b8` | `0x124b8` (`4 B`, `insn-replace`) | `eventPort` 응답 직후 `ldr.w r0, [pc, #imm]` | `b.w cpc_stub_setup` → `cpc_setup_hook`: `flock` 보호 4-슬롯 `SESSION_VER=2` `cpc-session.latch`와 20초 `danpung-theme.gate`를 평가하며, 요청 `"features"`를 4상태(① 키 생략 `NULL` / ② 비-`CFArray` 타입 → 래치·응답 무변경으로 최초 `why=4` 오염 차단, ③ 명시적 빈 배열 `[]` / ④ 유효 배열 → `enabledFeatures` 응답과 `session_table_write()` 래치 동시 교집합 반영)로 구분 처리 | `/info`에서 능력을 광고해도 AirPlay `SETUP` 응답의 `enabledFeatures`가 비거나 재협상 불일치로 차량 상태 및 테마 채널 개설이 실패함 |
| 3 | `cpc.stream.0x117a0` | `0x117a0` (`4 B`, `insn-replace`) | 미지원 스트림 분기의 `ldr r0, [pc, #imm] + add r0, pc` | `b.w cpc_stub_stream` → `cpc_stream_hook`: 순정이 거절하는 `type=130`(VehicleState 레인 0/1/3)에 로컬 포트 `7130`/`7131`/`7135`를 할당하고 `T_DERIVE_STREAM_KEYS`로 파생한 72바이트 스트림 키를 `0600` 권한 `cpc-vs-<lane>.key`에 기록. 테마 `type=111` 스트림은 포트 `7132`로 수락 | iOS가 차량 상태(`type=130`) 또는 테마(`type=111`) 데이터 스트림 `SETUP`을 요청할 때 순정 `libCarPlayCore.so`가 미지원 오류로 거절해 공조/테마 실시간 동기화가 성립하지 않음 |

**B. `0.9.5-r5` CarPlay 101번 안내음 자동 보정 10개 사이트 (`cpc.nav.*`)**

현행 `danpung.cp_nav_audio_auto_095r5` / `danpung.cp_screen_link_095r5`의 Core는 101번 보조음 스트림의 패킷이 재생 작업자의 대기 직전에 도착하면 그 도착을 한 번 기억합니다. 유선 LPCM은 같은 작업자가 패킷을 재생 준비 큐로 직접 옮기고, 무선 Opus는 디코딩 후 옮깁니다.

| # | 사이트 ID (`sites[].id`) | V039 파일 오프셋 (`len`, `kind`) | 호출 이유 및 동작 |
|---:|---|---|---|
| 4 | `cpc.nav.alloc` | `0x15fd2` (`4 B`, `bl-retarget`) | 순정 패킷 풀 뒤에 스트림별 상태를 할당함 |
| 5 | `cpc.nav.initialized` | `0x11684` (`4 B`, `bl-retarget`) | 성공한 101번 스트림에서 작업자·조건 변수·뮤텍스 핸들과 실제 협상 형식을 확인함 |
| 6 | `cpc.nav.signal` | `0x1631a` (`4 B`, `bl-retarget`) | 생산자가 순정 뮤텍스를 잡고 있는 동안 도착 상태를 기록하고 조건 변수에 신호를 보냄 |
| 7 | `cpc.nav.wait` | `0x150f6` (`4 B`, `bl-retarget`) | 소비자가 같은 뮤텍스 안에서 도착 상태를 확인하며 대기 전에 온 패킷이 있으면 즉시 처리함 |
| 8 | `cpc.nav.begin` | `0x163e8` (`4 B`, `bl-retarget`) | 읽기 시작 시 이전 커서와 정상 블록을 대조함 |
| 9 | `cpc.nav.copy1` | `0x164e8` (`4 B`, `bl-retarget`) | 첫 번째 PCM 복사 분기에서 디코딩을 끝낸 프레임을 셈 |
| 10 | `cpc.nav.copy2` | `0x16560` (`4 B`, `bl-retarget`) | 두 번째 PCM 복사 분기에서 디코딩을 끝낸 프레임을 셈 |
| 11 | `cpc.nav.short` | `0x166b4` (`4 B`, `bl-retarget`) | 48 kHz 모노 Opus에서 직전 128프레임이 모두 재생되고 다음 패킷이 연속이면 부분 부족 한 블록만 유예하며, 전체 부족은 순정 재버퍼링을 따름(0.9.7-r0의 128프레임 예외는 아래 F4-2 참조) |
| 12 | `cpc.nav.reset` | `0x16202` (`4 B`, `bl-retarget`) | 커서를 재설정하면 이전 읽기 이력을 지우되 순정 큐에 이미 들어간 패킷의 도착 상태는 보존함 |
| 13 | `cpc.nav.free` | `0x15f02` (`4 B`, `bl-retarget`) | 숫자 요약을 출력한 뒤 원래 풀과 상태를 함께 해제함 |

**C. `0.9.5-r5` 무선 화면 이어읽기 유예(2개) · 연결 진단(15개) 구조 앵커 (`danpung.cp_screen_link_095r5`)**

네 차종 V039에서 `danpung.cp_screen_link_095r5`를 순정 입력으로부터 재구성하며, 차량 포터는 각 소유 함수의 명령 문맥으로 아래 17개 위치를 찾습니다(표의 오프셋은 기준 프로필 NEEV 비교 위치). 무선 화면 수신 변경은 V039 소켓 공급자가 시간 초과와 함께 반환한 실제 진행량을 받아 같은 프레임의 남은 바이트를 읽으며, 헤더 128바이트와 본문에 하나의 마감을 적용하고 취소나 화면 제어 요청이 준비되면 순정 정리 경로로 돌려줍니다(공조 설정과 독립 동작, 정상 프레임은 순정 디코딩 경로 유지; [프레임 판정](../../../src/d-native/crates/d-carplay/src/grace.rs) · [수신 어댑터](../../../src/d-native/crates/d-carplay/src/arm/screen.rs)). 같은 Core에서 제어 TCP 설정 반환값, 종료 진입점, RTSP·일반 오디오·완성 화면의 활동 시점을 관측해 프레임 수신 중에는 메모리만 갱신하고 오류·종료 경계에서 숫자 요약을 저장하며, 세션 소유자용 기존 256바이트와 새 관측 상태는 별도 영역을 사용합니다([전이 기록](../../../src/d-native/crates/d-carplay/src/link_v2.rs) · [관리 앱·USB 진단](../manager-operations.md)).

| # | 사이트 ID (`sites[].id`) | V039 파일 오프셋 (`len`, `kind`) | 동작 |
|---:|---|---|---|
| 14 | `cpc.screen.header` | `0x14856` (`4 B`, `thumb-bl`) | 같은 프레임의 헤더 진행량과 추가 마감을 보관함 |
| 15 | `cpc.screen.body` | `0x148a0` (`4 B`, `thumb-bl`) | 이미 받은 헤더와 본문 진행량을 합쳐 남은 본문을 읽음 |
| 16 | `cpc.link.begin` | `0xf4c2` (`4 B`, `thumb-bl`) | 무선 세션에 새 세대를 부여하고 직전 파일을 회전함 |
| 17 | `cpc.link.bind` | `0xc1f4` (`4 B`, `thumb-bl`) | 화면 수신 객체와 세션을 연결함 |
| 18 | `cpc.link.final` | `0xf13e` (`4 B`, `thumb-bl`) | 종료한 세대의 요약을 저장함 |
| 19 | `cpc.link.ka.init` | `0x8728` (`4 B`, `thumb-bl`) | 초기 제어 TCP 설정의 순정 반환값을 읽음 |
| 20 | `cpc.link.ka.active` | `0xda58` (`4 B`, `thumb-bl`) | 활성 제어 TCP 프로필 적용 결과를 읽음 |
| 21 | `cpc.link.ka.idle` | `0xda14` (`4 B`, `thumb-bl`) | 저전력 대기 프로필 적용 결과를 읽음 |
| 22 | `cpc.link.lp` | `0x1225e` (`4 B`, `thumb-bl`) | 저전력 유지 협상 결과를 기록함 |
| 23 | `cpc.link.disconnect` | `0x81c8` (`4 B`, `thumb-bl`) | 제어 연결 종료 콜백의 진입 시점과 상태를 기록함 |
| 24 | `cpc.link.died` | `0xa072` (`4 B`, `thumb-bl`) | 세션 종료 통지의 진입 시점을 기록함 |
| 25 | `cpc.link.teardown.in` | `0xaaf8` (`4 B`, `thumb-bl`) | RTSP 종료 요청에 진입할 때 활동 시각을 보존함 |
| 26 | `cpc.link.teardown.out` | `0xab02` (`4 B`, `thumb-bl`) | 순정 결과에서 전체 세션 종료와 일부 스트림 정리를 구분함 |
| 27 | `cpc.link.rtsp` | `0xa2c8` (`4 B`, `thumb-bl`) | 제어 활동의 마지막 관측 시각을 기록함 |
| 28 | `cpc.link.audio` | `0xe6d4` (`4 B`, `thumb-bl`) | 102번 일반 오디오 활동의 마지막 관측 시각을 기록함 |
| 29 | `cpc.link.frame` | `0x14976` (`4 B`, `thumb-bl`) | 완성된 화면 프레임의 마지막 관측 시각을 기록함 |
| 30 | `cpc.link.inactive` | `0x1481e` (`4 B`, `thumb-bl`) | 기존 송신자 무활동 종료 분기를 관측함 |

차량 주야간 전환 지점 `cpc.appearance`의 기준 위치는 `0x13d90`이다. 포터는 `AirPlayReceiverSessionSetNightMode`의 함수 지문과 호출 위치를 확인한다. 순정 명령의 성공을 확인한 다음 현재 테마 세션의 주 화면 UI(`target=0`), 보조 화면 UI·지도(`target=2`·`3`)에만 변경을 전달한다. 주 지도(`target=1`)에는 기존 순정 `setNightMode` 명령만 도달한다. [조각 소스](../../../src/kr-cpclimate/native/seg.S) · [화면 설정과 실제 송신](../../../src/d-native/crates/d-carplay/src/arm/session.rs)

#### 2.2.3 `src/kr-cpclimate/native/` 및 `src/kr-cptheme/` 보조 데이터·네이티브 훅 근거

- **libc 없는 순수 시스템콜 설계 (`src/kr-cpclimate/native/{hooks.c, cpc.h, seg.S, screen_grace.h, screen_io.inc, link_diag.inc, link_seg.inc}`):** 추가 `PT_LOAD` 세그먼트는 PLT/libc에 의존하지 않고 `cpc_table`(`T_COUNT = 43`) 상대 오프셋으로만 `CFLite`(`CFDictionary*`/`CFArray*`)·`T_DERIVE_STREAM_KEYS`·`T_LogPrintF`를 호출하며 파일 I/O와 `flock`은 Linux ARM EABI `svc #0` 시스템콜로 직접 수행합니다. 이는 V039 `libCarPlayCore.so`의 동적 심볼 테이블을 변조하지 않고도 안전한 PIC(Position-Independent Code) 적재를 보장하기 위함입니다.
- **2종 바이너리 plist 분리 이유 (`vspi.bplist` vs `vspi-theme.bplist`):**
  - [`src/kr-cpclimate/data/vspi.bplist`](../../../src/kr-cpclimate/data/vspi.bplist) (`44,348 B`): 공조·좌석·성에·차량 상태 전체 컨트롤 디스크립터(LIVI 기반). `cp_climate=on`일 때 사용합니다.
  - [`src/kr-cptheme/data/vspi-theme.bplist`](../../../src/kr-cptheme/data/vspi-theme.bplist) (`506 B`): 공조 컨트롤 없이 불변 테마 스타일 특성 3개(ID `770`, `771`, `772`, `"DBX"`)만 담은 최소 디스크립터. `0.9.4-r5` 이후에서는 `cp_theme`이 독립 공개 설정에서 은퇴(`LS_RETIRED_KEYS`)되어 `cp_climate`과 1:1 연동·동시 활성화(`pair_selected`)되므로 공개 설정으로 `cp_climate=off` 테마 단독 모드를 열 수 없으며, 이 파일은 내부 방어·호환용 자산으로 유지됩니다.
- **iAP2 테마 네이티브 훅 (`src/kr-cptheme/native/{theme.c, theme.h, seg.S}`):** `libiap2session.so` 측에서 실행되는 C2 테마 모듈로, ① `theme_features`가 iAP2 기능 80번(테마 세션)을 광고하고, ② `theme_group`/`theme_value`가 Group 24의 6개 무선 파라미터 행과 테마 에셋 문자열 `"44C9FA31EC:985:19.0"`을 공급하며, ③ `theme_notify`가 순정 차선 행을 건드리지 않고 **미사용 OEM 디스패처 행 44번**에 부착되어 `0x4300` 요청 수신 시 DiPO가 준비한 `danpung-theme.reply`(`0x4301`, `valid_reply()` TLV 검증 + `live_owner()` PID=`com.daudio.app.dipo` 확인)를 링크로 송신하고 숫자 카운터만 `danpung-theme.req`에 남깁니다.

---

### 2.3 `libCarPlayAudio.so` (`38,312 → 38,312 B`, `PT_LOAD 2 → 2`)

`0.9.6-r0` 원장은 5단계와 14개 지점을 기록한다. `0.9.5-r5`의 최종 오디오 파일은 상류 형식 협상 결과(`7e71ad01`)와 같았으며, 같은 버전의 이전 시험 파일은 `cpa.nav.compatibility`에 보관한다. `danpung.cp_nav_pcm_096r0` 출력은 `0d312c8c`이며, 현행 `danpung.cp_nav_pcm_supply` 출력은 `42,200`바이트(`out_md5` 앞 8자리 `4ad0faab`, `0.9.6-r4`에서 `pcm_write.S` 네이티브 오디오 변경 `0`건으로 불변)이다. [오디오 변경 원장](../../../profiles/hyundai/neev/kor/260902/native-interfaces/libCarPlayAudio.so.json) · [PCM 관측값과 포팅 조건](../native-audio-porter.md)

| 단풍 변경 지점 | NEEV 참조 위치 | 기능 |
|---|---|---|
| `cpa.pcm.rx_file` · `cpa.pcm.rx_mem` | `0x0084` · `0x0088` | RX 파일·메모리 길이에 560바이트 관측 조각을 포함한다. |
| `cpa.pcm.rw_mem` | `0x00a8` | 로더가 0으로 초기화하는 12바이트에 작업자 세대와 동시 게시 상태를 보관한다. |
| `cpa.pcm.worker` | `0x5800` | 작업자별 진단 기록을 호출 스택에 분리하고 순정 인자와 반환값을 전달한다. |
| `cpa.pcm.write` | `0x5a4a` | 순정 `pcm_write`에 같은 버퍼·길이를 보내고 재시도 전후의 반환값을 관측한다. |
| `cpa.pcm.observer` | `0x8a90` | 101번 실패 블록의 숫자 요약과 게시 한도 이후 누계를 기록한다. |


- **변경 근거 (상위 커뮤니티 계층 `upstream.carplay_audio_formats`):** 국내형 V039 순정 `libCarPlayAudio.so`는 유선 USB CarPlay 중심의 비압축 PCM 협상만 광고하도록 오디오 형식 능력 플래그/테이블이 고정되어 있습니다. 무선 CarPlay(5 GHz Wi-Fi)에서는 iPhone이 대역폭·지연 제약을 맞추기 위해 **`MainAudio`(`100`) / `AltAudio`(`101`) / `MainHigh`(`102`) 스트림에 `AAC-LC` 및 `Opus`** 코덱 협상을 요구합니다.
- **실측 `LPD1` 델타(`profiles/hyundai/neev/kor/260902/patches/libCarPlayAudio.wireless.lpd`, `354 B`) 7개 사이트 · 178바이트 수정 오프셋 표 (`libCarPlayAudio.so.json`):**
  `libCarPlayAudio.wireless.lpd`의 단일 `bsdiff4` 제어 블록(`38,312 B` 전구간 `diff`, `extra=0`)에서 `diff != 0`인 바이트는 총 **21개 연속 스팬 · 178바이트**이며, [`libCarPlayAudio.so.json`](../../../profiles/hyundai/neev/kor/260902/native-interfaces/libCarPlayAudio.so.json)의 7개 사이트(`2 + 2 + 4 + 3 + 4 + 4 + 159 = 178 B`)에 1:1 대응합니다.

| # | 사이트 ID (`sites[].id`) | `file_off` | 수정 범위 / 유형 / 변경 바이트 수 | 1:1 공학 역할 (무선 CarPlay `AAC-LC` / `Opus` 협상 — 실제 ARM 역어셈블 대조) |
|---:|---|---|---|---|
| 1 | `cpa.phdr.filesz` | `0x0084` | `0x0084..0x0085` · `data-patch` (`2 B`) | ELF `PHDR[2]`(첫 번째 `PT_LOAD`)의 `p_filesz`를 `0x89e0 → 0x8a90`(**`+0xb0` = `+176 B`**, `35,296 → 35,472 B`)로 페이지 내 후미 패딩(`0x89e0..0x8a8d`)까지 확장해 파일 전체 크기(`38,312 B`)와 `PT_LOAD` 개수(`2`) 증가 없이 확장 코드 영역을 포함 |
| 2 | `cpa.phdr.memsz` | `0x0088` | `0x0088..0x0089` · `data-patch` (`2 B`) | ELF `PHDR[2]`(첫 번째 `PT_LOAD`)의 `p_memsz`를 `0x89e0 → 0x8a90`(**`+0xb0` = `+176 B`**)로 맞춰 동적 링커가 `0x89e0..0x8a8d` 코드 케이브를 실행 가능 매핑에 적재하도록 보장 |
| 3 | `cpa.hook.0x3c32` | `0x3c32` | `0x3c32..0x3c35` · `insn-replace` (`4 B`) | 순정 `GetSupportedOutputFormats+0xbe`의 `movs r2, #0; movs r1, #0` (`2200 2100`)을 `b.w 0x89e0`으로 치환해 `CFEqual` 참(`r0 != 0`)일 때 `r2 = 0x00c08800` 포맷 비트를 설정한 뒤 `0x3b98`로 복귀 |
| 4 | `cpa.hook.0x3d00` | `0x3d00` | `0x3d00..0x3d02` · `bl-retarget` (`3 B` / 4 B Thumb-2) | 순정 `bl 0x3aac` (`GetSupportedInputFormats`)를 `bl 0x8a6a`로 리타깃: 무선(`r6 == 1`)이고 `r4 == 100` (`MainAudio`)일 때 입력 포맷에 `0x70000000` (`Opus`)을 OR 주입 |
| 5 | `cpa.hook.0x3d0e` | `0x3d0e` | `0x3d0e..0x3d11` · `bl-retarget` (`4 B`) | 순정 `bl 0x3b74` (`GetSupportedOutputFormats`)를 `bl 0x8a32`로 리타깃: 무선(`r6 == 1`)에서 `r4 == 100` (`MainAudio`: 순정 `0x800` 시 `0x808000` `AAC-LC`, 그 외 `0x70000000` `Opus`)과 `r4 == 101` (`AltAudio`: `0x40000000` `AAC-LC`) 양쪽 출력 포맷을 모두 주입 |
| 6 | `cpa.hook.0x3f52` | `0x3f52` | `0x3f52..0x3f55` · `insn-replace` (`4 B`) | 순정 `TccCarPlayAudioFeatures_GetFormats+0x136`의 `ldr r1, [pc, #160]; mov r2, r4` (`4928 4622`)를 `bl 0x89f4`로 치환: 무선(`r4 == 1`)일 때 `CreateAudioFormatDictionary(102, ...)` (`0x66 = MainHigh` 고음질 미디어 스트림 사전)을 생성해 `CFArrayAppendValue`로 추가한 뒤 덮어쓴 `ldr r1; mov r2, r4`를 복원 |
| 7 | `cpa.cave.0x89e0` | `0x89e0` | `0x89e0..0x8a8d` · `cave-insert` (`159 B` / 174 B cave, 15개 연속 스팬) | `PT_LOAD #0` 말미 패딩에 삽입된 `174 B` 무선 CarPlay 오디오 포맷 협상 보조 코드(`0x89e0` `CFEqual` 비트 설정, `0x89f4` `MainHigh(102)` 사전 생성, `0x8a32` `MainAudio`/`AltAudio` 출력 포맷 주입, `0x8a6a` `MainAudio` 입력 `Opus` 주입) |
| **상류 형식 변경 합계(r5 배포본)** | **7개 사이트** | — | **`178 B`** (`2+2+4+3+4+4+159`) | `out_md5 = 7e71ad01...` (파일 크기 `38,312 B` · `PT_LOAD 2` 유지) |

- **생략 시 장애:** 무선 CarPlay 연결 직후 음악·Siri 오디오 스트림 `SETUP`이 코덱 불일치로 실패하거나 무음·세션 강제 종료가 발생합니다. (디코더 본체는 아래 2.5절의 순정 `libCarPlayUtils.so`에 이미 내장되어 있으므로 `libCarPlayAudio.so`의 협상 허용만으로 즉시 동작합니다.)

> Rust의 구형 LPD 호환 모드는 출력 크기를 12 MiB로 제한합니다. `0.9.4-r5` 이후의 네이티브 5종은 별도 Rust 어셈블리 포터가 처리합니다. [Rust 델타 판독기](../../../src/kr-livepatch/rust/src/delta.rs) · [차종별 ELF 검증](../../PORTING_KO.md#축-2-네이티브-arm-elf32-5종과-iap2-tlv-경계-검사)

---

### 2.4 `libiap2session.so` (`214,252 → 223,792 B`, `PT_LOAD 2 → 3`, `[patch.2]` TLV 경계 검사)

[`profiles/hyundai/neev/kor/260902/native-interfaces/libiap2session.so.json`](../../../profiles/hyundai/neev/kor/260902/native-interfaces/libiap2session.so.json)은 총 **3개 단계**(`stock` → `danpung.iap2_theme_lane_span` → `danpung.iap2_theme_climate_pair_r5`)와 **9개 파일 오프셋 패치 사이트**를 정의하며(추가 `PT_LOAD #3`을 위해 `PHDR[5]` @ `0x00d4..0x00f1` `26 B` 전환 동반), [`toolchain/chain/native_stages.py`](../../../toolchain/chain/native_stages.py)의 `iap2-native` 스테이지가 [`src/kr-cptheme/native/`](../../../src/kr-cptheme/native/)(`seg.S`, `item_span.rs`, `item_span.h`)를 사용합니다. 현행 테마 처리는 [iAP2 테마 구현](../../../src/d-native/crates/d-carplay/src/iap2_theme.rs)에서 확인할 수 있습니다.

- `0.9.6-r4` 후보의 공식 4개 프로필(`NEEV`·`AX1`·`NX4`·`CEEV`)은 모두 `[patch.2]`의 순정 MD5 `fc7cb675b46a44bd893a1edc054c5e71`과 출력 MD5 `a2a52f9d9a7cb5bc360e12564b8ccf3a`(SHA-256 `a404ab6ef048…`)를 고정합니다. 설치 시 `iap2-session` 조각을 사용하고 `pkg_delta`와 `delta_sha256`은 비워 두며, 입력 TLV 경계 검사도 동일하게 적용합니다. 국내형 아이오닉 5(`NEEV`)에서는 `0.9.5-r5` 정차 설치·무결성·진단 확인이 완료되었고(주행 시험 대기), 직전 `0.9.4-r5` 실차 로그 기준선에서 LivePatch `status=ok`, 마운트 13/13, 무선 CarPlay 2세션 테마·공조 승인, 우회전 근접 막대 출력 및 계기판 서비스 읽기가 확인되었습니다(일시적 0 m 출력 후 복귀·물리 HUD 매 프레임·통화 음질 단독 판정 불가 등 후속 추적 및 수준 ④ 주행 확인 필요). `0.9.6-r4` 및 캐스퍼(`AX1`)·투싼 하이브리드(`NX4`)·아이오닉 6(`CEEV`)을 포함한 공식 4차종은 모두 수준 ①·②(호스트·순정 복원 검증) 단계로 별도 실차 테스트가 필요합니다.
- **왜 Java 소비자만으로 부족하며 네이티브 상위 TLV 경계 검증이 필수인가:** CarPlay 경로 안내(`0x5201`..`0x5204`)의 iAP2 TLV 페이로드는 네이티브 `libiap2session.so`가 먼저 파싱해 Java/Parcel 객체로 직렬화합니다. 네이티브 생산자가 상위 TLV 항목의 4바이트 빅엔디언 헤더(`[2B len][2B id]`)와 중첩 `id=2 (LaneInformation)` 하위 TLV를 검증하기 전에 부분 항목을 할당·발행하면, 하류 Java 소비자(`DanpungCpLaneSet`)가 아무리 방어해도 네이티브 계층의 버퍼 초과 읽기·손상된 차선 배열 생성을 막을 수 없습니다.

#### 2.4.1 3단계 ELF 계보 1:1 근거 (`libiap2session.so.json`)

| 단계 순서 | 단계 ID (`stages[].id`) | 선행 단계 | 크기 (B) | MD5 (앞 8자리) | 귀속 계층 | 이 단계의 공학 근거 |
|---:|---|---|---:|---|---|---|
| 1 | `stock` | — | `214,252` | `fc7cb675` | 순정 V039 | 공장 출고 Telechips iAP2 세션 라이브러리. Feature `80` 테마 세션(`0x4300`/`0x4301`) 미지원, `0x5204` 차선 안내 파라미터가 구조화 타입이라 iOS 무손실 원문 블롭 전달 불가 |
| 2 | `danpung.iap2_theme_lane_span` | `stock` | `223,728` | `61a1071f` | 단풍 *(`0.9.4-r5` 통합 이전 비교 기준)* | `PT_LOAD #3`(`+9,476 B`) 추가: CarPlay 테마(`theme.c`) + `0x5204` 무손실 BLOB 전달 + 최초 객체 할당·통지 전 `lane_guidance_notify` 단일 패스 상위/하위 TLV 경계 검사(`item_span.c`: `dp_check_item_span`, `dp_validate_lane_guidance`; `len <= 0`도 `DP_SPAN_LENGTH`로 거절해 순정 `ParseParamListNew`의 8 B `NotifyPacket` 힙 누수를 차단하며, 정상 차선 지움은 `0x5201` 경로가 담당) |
| 3 | `danpung.iap2_theme_climate_pair_r5` | `stock` *(비교 기준: `danpung.iap2_theme_lane_span`)* | `223,792` | `a2a52f9d` | 단풍 *(`NEEV` `0.9.4-r5` 실차 · `0.9.5-r5` 정차 확인 / 타 차종 수준 ①·②)* | `item_span.c` TLV 경계 검사를 유지한 채 iAP2 테마 준비 상태를 공조와 함께(`pair_selected`) 확인하며, 세션 시작 요청에 필요한 기기 식별 응답 수신 경로를 유지함 |

#### 2.4.2 9개 파일 오프셋 사이트 1:1 공학 근거 (`libiap2session.so.json`)

| # | 사이트 ID (`sites[].id`) | 파일 오프셋 (`len`) | 유형 (`kind`) | 패치 동작 (`theme.c` / `item_span.c` / `seg.S` / 테이블) | 생략 시 발생하는 구체적 장애 |
|---:|---|---|---|---|---|
| 1 | `iap2.value.0x11678` | `0x11678` (`4 B`) | `insn-replace` | `iAP2ControlIden_WirelessGetPointer`에 `b.w theme_value` 삽입: Group 24의 무선 파라미터 값 및 테마 에셋 문자열(`"44C9FA31EC:985:19.0"`) 공급 | iAP2 식별 응답에 CarPlay 테마 에셋 식별자·무선 파라미터가 빠져 테마 협상 실패 |
| 2 | `iap2.group.0x11940` | `0x11940` (`4 B`) | `insn-replace` | `iAP2ControlIden_GetGroupCbPointer`에 `b.w theme_group` 삽입: Group 24의 6개 무선 파라미터 행 콜백을 단풍 세그먼트로 연결 | Group 24 항목 조회가 순정 미지원 경로로 빠져 테마 파라미터 직렬화 누락 |
| 3 | `iap2.features.0x1d9e0` | `0x1d9e0` (`4 B`) | `insn-replace` | `_Z31iAP2ControlInfo_FeaturesSetDonettPv`에 `b.w theme_features` 삽입: DiPO 게이트 통과 시 iAP2 기능 80번(테마 세션) 완료 상태 재검증·광고 | iAP2 기능 목록에 Feature `80`이 등록되지 않아 iPhone이 `0x4300` 테마 세션 요청을 보내지 않음 |
| 4 | `iap2.lane_getptr.0x23690` | `0x23690` (`2 B`) | `insn-replace` | `0x5204` 차선 안내 처리기의 `GetPointer` 조회를 `movs r0, #0`으로 치환해 원문 BLOB 패스스루 활성화 | 순정 구조체 포인터 조회가 커스텀 `0x5204` BLOB 파라미터를 거부해 차선 데이터 유실 |
| 5 | `iap2.feat80_cnt.0x2f5a4` | `0x2f5a4` (`1 B`) | `data-patch` | `iAP2CtlMsgList`의 Feature 80 메시지 개수 항목을 `3 → 2`로 조정(`CarPlayStartSession` `0x4300`/`0x4301` 쌍에 정렬) | Feature 80 메시지 테이블 길이 불일치로 잘못된 미등록 메시지 ID까지 스캔·거부됨 |
| 6 | `iap2.appdisc.0x2fe24` | `0x2fe24` (`17 B`) | `data-patch` | 미사용 Feature 80 `AppDiscovery` 메시지 행을 `CarPlayStartSession` `0x4301` TX / `0x4300` RX 정의로 재매핑 | iAP2 제어 프로토콜이 `0x4300` 수신과 `0x4301` 응답 메시지 ID를 인식하지 못해 즉시 드롭 |
| 7 | `iap2.dispatch_5204.0x30c80` | `0x30c80` (`16 B`) | `data-patch` | `iAP2CtlHandleMsgFuncList`의 `0x5204` 메시지 ID와 `R_ARM_RELATIVE` 핸들러 슬롯을 단풍 생산자 경계 방어 래퍼 `lane_guidance_notify`로 재배치(`dp_validate_lane_guidance` 통과 시에만 순정 파서 호출, `len <= 0` 거절로 `ParseParamListNew` 힙 누수 차단, 차선 지움은 `0x5201` 처리) | `0x5204` 차선 메시지가 상위/하위 TLV 경계 검사 없이 순정 파서로 직행해 잘린·후행 바이트 페이로드에서 버퍼 초과 읽기·부분 객체 발행 위험 잔존 |
| 8 | `iap2.dispatch_4300.0x30d88` | `0x30d88` (`16 B`) | `data-patch` | `iAP2CtlHandleMsgFuncList` 미사용 OEM 행 44번을 `0x4300` 및 `R_ARM_RELATIVE` 재배치 `theme_notify` 핸들러로 연결(순정 차선 행 무침범) | iPhone이 보낸 `0x4300` 테마 세션 요청을 처리할 디스패처가 없어 `danpung-theme.reply`(`0x4301`) 응답 불가 |
| 9 | `iap2.lane_params.0x33b7c` | `0x33b7c` (`73 B`) | `data-patch` | `iAP2LaneGuidanceInformationList` 행 `0..3`의 파라미터 타입을 `BLOB (0x0b)`로 전환해 `0x5204` 차선 항목 무손실 전달 보장 | 순정 고정 타입 파서가 iOS `0x5204` 가변 TLV 바이트열을 손실·절단해 `DanpungCpLaneSet` 복원 불가 |

---

### 2.5 `libCarPlayUtils.so`의 내장 변환기와 EV6 선택형 어댑터

국내 아이오닉 5 V039 순정 Utils는 `469,316`바이트이며 변환기 5개와 FDK AAC 함수 6개를 내보냅니다. 설치기는 변환기 본문과 내보낸 함수 정의를 확인합니다. `[patch.13]`은 `/system/lib/libCarPlayUtils.so`를 바이트 단위로 그대로 내보내며, 기본 패키지는 별도 코덱 파일을 설치하지 않습니다. [포터 판정](../../../src/kr-livepatch/native/ev6_codec.rs)

구형 EV6용 상위 명세에는 변환기 다섯 개가 `-6735`를 반환하는 펌웨어가 등록되어 있습니다. 포팅 프로필에서 `native_codec_adapter`를 `ev6aac`로 지정하면 Utils의 다섯 함수 주변 지문·상대 배치·호출 대상이 모두 일치하는지 확인합니다. 재조립한 다섯 조각이 호출을 `libev6aac.so`로 연결하며, 이 helper는 헤드유닛의 FDK AAC 디코더와 Opus 인코더·디코더를 사용합니다. 패키지를 만들 때는 해당 펌웨어 순정 파일과 코덱이 필요합니다. [어셈블리와 링커 스크립트](../../../src/ev6aac/converter.S) · [포팅·검증 절차](../native-audio-porter.md)

선택 프로필의 재설치는 기존 helper의 NEMESIS 소유권과 ELF 지문을 확인합니다. 검증할 수 없는 기존 파일, vendor 경로 충돌, 필수 코덱 부재는 설치 거부 사유입니다. [설치 전 검사](../../../packaging/runtime/scripts/pre.sh)

---

## 3. 시스템 설정(`featurexml.cfg`), 권한 XML(`[file.1..4]`), 영속 속성(`[prop.1..4]`) 1:1 근거

국내형 V039 순정 시스템 앱 내부에는 해외형 무선 프로젝션 코드가 이미 컴파일되어 있으나, **제외 목록 + 권한 XML 부재 + 영속 속성 미설정**의 3개 OS 설정 계층으로 잠겨 있습니다.

### 3.1 `/system/onebin/neev_kr/featurexml.cfg` 주석 처리 3개 행

Rust의 `cfg()`는 앞뒤 공백·탭과 끝의 `\r`을 제외한 내용이 아래 세 행 중 하나와 같으면 줄 맨 앞에 `#`을 붙입니다. 원래 들여쓰기와 CRLF/LF를 보존하며, 해당 행이 없으면 출력 파일을 정리하고 종료 코드 `10`을 반환합니다. [Rust 설정 변환](../../../src/kr-livepatch/rust/src/main.rs)

| # | `featurexml.cfg`에서 주석 처리되는 정확한 제외 행 | 이 XML/기능을 읽는 OEM 서비스 · 패키지 | 주석 처리하지 않을 경우 발생하는 장애 |
|---:|---|---|---|
| 1 | `-/system/etc/permissions/com.hkmc.software.wifihotspot.xml` | Android `SystemConfig` / `PackageManager` → `PhoneProjection`, `HKMC_DiPO`, `WifiService` | `-` 제외 지시가 `PackageManager` 부팅 스캔 단계에서 `[file.2]` 핫스팟 기능 선언을 강제 무효화해 무선 AP 기반 프로젝션 경로가 비활성 상태로 고정됨 |
| 2 | `-/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml` | Android `SystemConfig` / `PackageManager` → `HKMC_GPM`, `PhoneProjection`, `HKMC_BtSettings` | `hasSystemFeature("com.hkmc.software.connectivity.androidauto_wireless")`가 `false`를 반환해 무선 Android Auto 메뉴·`WirelessExplorer` 기동 경로가 차단됨 |
| 3 | `-/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml` | Android `SystemConfig` / `PackageManager` → `HKMC_DiPO`, `PhoneProjection`, `Iap2ServerApp`, `HKMC_BtSettings` | `hasSystemFeature("com.hkmc.software.connectivity.carplay_wireless")`가 `false`를 반환해 무선 CarPlay 진입점과 iAP2 무선 핸드오버가 비활성화됨 |

### 3.2 권한 XML 4종 (`[file.1..4]`) 개별 근거 및 `optional=1` 금지 이유

`NEMESIS 1.17.4+` LivePatch는 `/system/etc/permissions/` 디렉터리를 `tmpfs` 심볼릭 링크 팜으로 구성해 순정 XML들을 보존하면서 아래 4개 XML을 읽기 전용 오버레이로 공급합니다.

| 슬롯 | 패키지 소스 (`packaging/files.json`) | 차량 대상 경로 / `<feature name="..."/>` | 고정 MD5 | 소비하는 OEM 컴포넌트 | 누락 시 발생하는 구체적 장애 |
|---|---|---|---|---|---|
| `[file.1]` | `files/permissions/android.hardware.wifi.xml` | `/system/etc/permissions/android.hardware.wifi.xml`<br>`android.hardware.wifi` | `81d3142ca5e8586c25d0b3cab196b9a7` | `PackageManager`, `WifiService`, `PhoneProjection`, `HKMC_GPM`, `HKMC_DiPO` | Android 프레임워크가 헤드유닛을 "Wi-Fi 하드웨어 미탑재 기기"로 판정해 `WifiManager` 조회·무선 프로젝션 초기화 조건이 전부 실패함 |
| `[file.2]` | `files/permissions/com.hkmc.software.wifihotspot.xml` | `/system/etc/permissions/com.hkmc.software.wifihotspot.xml`<br>`com.hkmc.software.wifihotspot` | `bb0e653c4acd69a705893c861cc1ac9d` | `PhoneProjection`, `HKMC_DiPO`, `HKMC_GPM` | HKMC 무선 핫스팟 지원 여부 판정이 `false`가 되어 AP 기반 CarPlay/AA 무선 세션 개설 및 외부 AP 리스 소비 분기에 진입하지 못함 |
| `[file.3]` | `files/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml` | `/system/etc/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml`<br>`com.hkmc.software.connectivity.androidauto_wireless` | `fa91812d3eeee415768018ab6ee6804a` | `HKMC_GPM`, `PhoneProjection`, `HKMC_BtSettings` | 무선 Android Auto 기능 게이트가 닫혀 RFCOMM/5 GHz 무선 AA 협상과 설정 UI 항목이 비활성화됨 |
| `[file.4]` | `files/permissions/com.hkmc.software.connectivity.carplay_wireless.xml` | `/system/etc/permissions/com.hkmc.software.connectivity.carplay_wireless.xml`<br>`com.hkmc.software.connectivity.carplay_wireless` | `95ff801a064526de56059dba10960b05` | `HKMC_DiPO`, `PhoneProjection`, `Iap2ServerApp`, `HKMC_BtSettings` | 무선 CarPlay 기능 게이트가 닫혀 Bluetooth 페어링 후 무선 CarPlay 전환 제안 및 Wi-Fi 정보 교환이 일어나지 않음 |

> **왜 `[file.1..4]`에 `optional=1`이 절대 금지되는가 ([`tools/package_format.py`](../../../tools/package_format.py)):**
> `NEMESIS 1.17.4+` LivePatch는 `[file.N]`에 `optional=1`이 지정되어 있고 순정 `/system/etc/permissions/`에 해당 대상 파일이 존재하지 않으면 **오류 없이 생성 자체를 조용히 건너뜁니다.** 국내형 V039 순정에는 위 4개 XML이 아예 없으므로 `optional=1`을 붙이면 설치는 성공한 것처럼 보이지만 부팅 후 4개 무선 기능이 전부 누락되는 침묵 장애가 발생합니다. 따라서 `package_format.py`는 `[file.1..4]`에서 `optional`, `create`, `prebuilt`, `src` 키를 모두 금지하고 `source=`만 강제합니다.

### 3.3 영속 시스템 속성 4종 (`[prop.1..4]`) 개별 근거

| 슬롯 | 속성 키 | 값 | 이 속성을 읽는 OEM 클래스 · 라이브러리 | 미설정 시 발생하는 구체적 장애 |
|---|---|---|---|---|
| `[prop.1]` | `persist.ium.support` | `carplay` | `PhoneProjection`·`HKMC_DiPO`·`HKMC_BtSettings`의 IUM/프로젝션 지원 판별 로직 | 헤드유닛의 IUM(iPod/Apple USB·무선 매니저) 프로파일이 CarPlay 지원을 인식하지 못해 CarPlay 연결 진입점 및 세션 활성화가 차단됨 |
| `[prop.2]` | `persist.sys.iap2.wifi` | `t` | `Iap2ServerApp` (`Iap2Service`, `Iap2DeviceManager`) 및 `libiap2session.so` | iAP2 전송 계층이 유선 USB 전송만 허용하고 Wi-Fi 전송 파라미터 및 무선 세션 경로를 열지 않아 Bluetooth 기반 CarPlay 무선 전환이 중단됨 |
| `[prop.3]` | `persist.iap2.iden.wireless` | `t` | `Iap2ServerApp` (`Iap2InitInformationMsg`) 및 `libiap2session.so` 식별 정보 빌더 | iAP2 `IdentificationInformation`에 무선 CarPlay 식별 항목과 `WiFiInformation` 교환 지원 선언이 빠지므로 iPhone이 무선 CarPlay 핸드오버를 시도하지 않음 |
| `[prop.4]` | `persist.wifi.state` | `3` | `PhoneProjection` (`wireless/a/f`), `HKMC_DiPO`, OEM Wi-Fi 상태 확인 경로 | 내장 Wi-Fi 설정 UI가 없는 국내형 헤드유닛에서 기본값(`0`/미설정)을 "Wi-Fi 꺼짐"으로 해석해 무선 프로젝션 상태기계가 AP 준비 단계를 즉시 포기함(`3` = 활성화 완료 상태) |

> **런타임 설정 · 상태 · 진단 속성 1:1 사전 및 iAP2 평문 유출 금지 경계:**
> 위 LivePatch `[prop.1..4]` 외에 `bin/DCore`(`ctl settings` · `hook preun` · `supervisor`)가 단일 관리하는 **62개 `persist.danpung.*` 영속 속성**(공개 31·내부 6·은퇴 24·별칭 1), **36개 `sys.danpung.*` 휘발성 상태 속성(`SYSTEM_PROPS`, `sys.danpung.cc.pause`·`sys.danpung.hub` 및 `sys.danpung.themegate` 포함)** + `DCore hook post`가 기록하는 **`sys.danpung.native.gen`**, 구형 진단 잔여 파일 정리 대상 **`persist.danpung.cp.skip_usb_reset`**(`0.9.7-r2` 런타임 읽기 제거, 제거 정리만 유지), 그리고 기록 활성(`log=on`) 시 상시 `t`로 전환되는 **4개 `LL_IAP2_PROPS`**(`persist.iap2.debug.dbg`, `persist.iap2.debug.data`, `persist.iap2.dbg.control`, `persist.iap2.data.control`; `0.9.7-r3`에서 `detail_log` 은퇴)의 1:1 상세 사전은 [`settings-reference.md`](../settings-reference.md)를 참조하세요.
> 특히 [`uninstall.rs`](../../../src/d-native/crates/d-core/src/hooks/uninstall.rs) 및 [`supervisor/mod.rs`](../../../src/d-native/crates/d-core/src/supervisor/mod.rs)는 **`persist.iap2.debug.log`**와 **`persist.iap2.dump.*`**를 **의도적으로 절대 활성화하지 않습니다**: 이 두 OEM 속성은 iAP2 링크의 모든 원문 바이트(Wi-Fi 암호 PSK 및 링크 암호화 키 포함)를 평문으로 `logcat`에 쏟아내므로 보안·프라이버시 원칙상 영구 금지합니다.

---

## 4. 패키징 정적 파일 22종과 생성 멤버, `DEPENDS` 21항목, 복구·추출 도구 및 `src/*` 18모듈

### 4.1 내부 설치 패키지와 대응 소스 제공 계약

내부 `packages/danpung.zip`은 `packaging/files.json`의 **24개 런타임 파일**과 생성 멤버, `bin/DCore`, DSO 4개, 네이티브 조립 입력, ARM 포터와 세대별 규칙을 포함해 Native 설치본 기준 68개 파일을 담습니다. 외부 설치 ZIP의 세 파일은 `NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json`입니다. GPL/AGPL 대응 소스는 동일 버전·커밋의 공개 저장소에서 제공합니다. 호스트 검증기 [`tools/outer_sources.py`](../../../tools/outer_sources.py)와 [`tests/porting/test_outer_source_rebuild.py`](../../../tests/porting/test_outer_source_rebuild.py)는 여전히 아래 포터 소스 18파일과 [`toolchain/native-source/BUILD.json`](../../../toolchain/native-source/BUILD.json) 대응 소스 재현 계약을 검증합니다.

| 기능 디렉터리 | 개수 | 대응 소스 |
|---|---|---|
| `aa-receiver/` | 2 | `transport.S`, `utf8_prefix.S` |
| `iap2-session/` | 5 | `seg.S`, `d_micro_abi_v2.h`, `item_span.rs`, `item_span.h`, `theme.h` |
| `carplay-core/` | 4 | `seg.S`, `cpc.h`, `link_seg.inc`, `d_micro_abi_v2.h` |
| `carplay-audio-formats/` | 2 | `formats.S`, `pcm_write.S` |
| `carplay-utils-converter/` | 2 | `converter.S`, `utils.ld` (EV6 어댑터를 싣는 변형에 Rust 파일 3개와 시험용 C 호출자 추가) |
| 최상위 | 3 | 독립 빌드 명세 `BUILD.json`, 표준 라이브러리 전용 구동기 `build.py`, `LICENSE` |

개수는 고정값이 아니라 대응표에서 나옵니다. 시험과 검증기는 표에서 계산한 값과 실제 멤버를 대조합니다.

LIVI의 카탈로그·`DiPlay` 파생 번역과 해당 고지는 D 런타임 소스 경계(`src/d-native/crates/d-danpung-cp` 및 `third_party/diplay-derived/`)에서 확인합니다. Core·iAP2 포터 소스에는 각각 공통 `d_micro_abi_v2.h`가 들어갑니다. [CarPlay DSO 크레이트](../../../src/d-native/crates/d-carplay/src/lib.rs) · [DiPlay 파생 고지](../../../third_party/diplay-derived/NOTICE.md) · [결합 저작물 고지](../../../THIRD_PARTY.md)

컴파일 플래그(`-target`, `-mcpu`, `-DVSPI_FILE=…`, `--defsym`, 링커 스크립트)의 기준은 `BUILD.json`입니다. `toolchain/chain/native_stages.py`는 이 파일을 직접 읽습니다. 같은 값을 따로 적어 둔 `toolchain/native-features/build.py`, `tools/native_asm.py`, `toolchain/native-features/build_ev6aac.py`는 `BUILD.json`을 읽지 않으며, 시험이 세 빌더의 플래그를 `BUILD.json`과 대조해 어긋남을 막습니다. `build_ev6aac.py`는 자기 해시가 고정 산출물 영수증(`src/ev6aac/prebuilt/manifest.json`)에 들어 있으므로 `BUILD.json`을 읽도록 바꾸지 않습니다. `source/native-porter/build.py`는 저장소 밖에서 `source/`만으로 iap2-session·carplay-core를 컴파일하고 링크(`check_base=0x10000`)하며, 어셈블리 조각 `formats.bin`·`pcm_write.bin`·`converter.bin`을 다시 조립합니다. 조립된 세 조각은 내부 패키지의 같은 이름 멤버와 바이트 단위로 같아야 합니다. EV6 어댑터를 싣는 변형은 `BUILD.json`의 `adapter` 명세로 `libev6aac.so`도 다시 링크하며, 결과는 출고 멤버와 바이트 단위로 같아야 합니다. 차량 주소 결합에는 순정 ELF가 필요하므로 `feature.bin` 자체는 이 구동기의 대조 대상이 아닙니다. `source/d-native/`는 추출 트리 안의 빌드 전용 공개 진입점으로 `libDLanes.so`, `libDCarPlay.so`, `libDAA.so`, `bin/DCore`를 빌드합니다. 명령은 `python3 -I -B toolchain/native-source/build_d_native.py --out <새 폴더>`이고, 비공개 픽스처는 필요 없습니다. 진입점은 추출 트리의 빌드 모듈을 불러오며, 도구 캐시 `~/.cache/danpung`만 저장소 밖에서 읽습니다. 차량 KitKat 픽스처 실행 검증(G-ELF)은 여전히 `tools/build-d-native.py --verify`가 맡습니다. clippy lint(`--lint`)는 산출물 바이트에 영향이 없고, WSL의 고정 Rust 설치에는 clippy가 없어 독립 재빌드 시험에서는 돌리지 않습니다. 이 검증은 [`tests/porting/test_outer_source_rebuild.py`](../../../tests/porting/test_outer_source_rebuild.py)가 수행합니다. 시험은 컴파일러 의존 파일(C의 `.d`, rustc의 `.d`)에 저장소 경로가 0건인지도 확인하며, 수준 ①(PC 호스트) 검증에 해당합니다.

#### 4.1.1 생성 멤버와 D 런타임, 앱·서비스 선언 근거

체인의 패키지 단계는 같은 호스트에서 실행한 `tools/build-d-native.py --verify`의 출력을 사용합니다. 이미 빌드한 산출물은 체인에서 `DANPUNG_D_NATIVE_DIR`, 패키저에서 `--d-native-dir`로 지정할 수 있습니다. 패키저는 `bin/DCore`와 활성 라이브러리를 합친 뒤 `packaging/binary-pins.json`의 제품 핀으로 바이트를 검증합니다. 저장소 파일을 그대로 복사하는 `packaging/files.json`의 24개 항목(및 `bin/DCore`로 흡수되어 은퇴한 구 `mksh` 스크립트 5종)은 4.2에서 설명합니다.

관리 앱 v99은 `Bridge.java`에서 `bin/DCore ctl`을 직접 `exec`하여 `ui-state`의 `d_off`, `d_fused`, `job`, `job_kind`를 읽습니다. 앞의 두 값은 `none` 또는 쉼표로 구분한 정식 모듈명입니다. `d-set`과 `d-reset`은 `settings.lock`으로 직렬화하며 전체 복구는 삭제할 경로의 형식을 먼저 확인합니다. `d_state`는 `DLanes,DClimate,DCarPlay,DAA` 네 모듈의 상태를 순서대로 표시합니다.

설치 후 사용하는 8개 셸 스크립트는 [일반 디렉터리와 NEMESIS 1.17.4의 공식 저장소 이전](../native-dex-porter.md)을 구분해 `$BIN`을 결정합니다. `control.sh`는 외부 진입용 `exec "$BIN" ctl "$@"` 트램펄린으로 동작하며 셸 폴백 본문을 두지 않습니다. `DCore ctl`이 시그널로 종료하면 부분 응답을 버리고 현재 부팅의 `dcrash.ctl`에 기록합니다. 이미 기록했을 수 있는 `mark`와 `pattern-note`는 같은 요청을 반복하면 진단 기록이 중복되므로 완료 여부를 알 수 없다는 메시지와 종료 코드를 반환합니다. Git 체크아웃에서 빌드한 후보의 `BUILD_RECEIPT.json`에는 `label`, `wave`, `commit`이 들어갑니다. 체인과 누적 회귀 영수증의 `commit`으로 같은 소스에서 수행했는지 확인할 수 있습니다.

| 동적 멤버 / 섹션 | 생성·검증 주체 | 1:1 공학 근거 |
|---|---|---|
| `NEMESIS.data` | `tools/package_usb.py` / `tools/package_format.py:validate_nemesis_meta()` | Native에서 V039 명시값 14개, 와일드카드 패턴 `*.KOR.*.V039.*`와 `*.KOR.*.V040.*`를 선언합니다. 모델·패치·권한 파일·속성·서비스·설치 훅을 같은 파일에 기록합니다. 파일 크기는 8,192 B 미만이어야 합니다. |
| `BUILD` | `tools/package_usb.py` | 첫 단어 `danpung-1.0.5-r9`, `wave=1.0.5-r9`를 외부 `BUILD_RECEIPT.json`과 대조합니다. `bin/DCore` Rust 컴파일 메타데이터는 `danpung_dcore_104r0`입니다. |
| `bin/DCore` | `tools/build-d-native.py` | 모든 설치 ZIP에 모드 `0755`로 담는 정적 musl Thumb-2 멀티콜 실행 파일입니다. `--gc-sections`와 `--icf=safe`로 링크합니다. 패키저가 `d-native/bin/DCore` 핀을 검사하고 메타데이터 검증기가 패치의 `tool=` 참조를 거부합니다. |
| `files/lib/<build8>/libDLanes.so` | `tools/package_usb.py` | Native 설치본은 `d-native/libDLanes.so` 핀을 검사하고 모드 `0644`로 싣습니다. 빌드 라벨과 라이브러리 바이트로 생성한 경로를 `[file.5]`의 소스로 선언하고, `/system/lib/libDLanes.so`를 대상으로 `farmed` 행에 MD5를 기록합니다. `DLanesBridge`가 등록하는 JNI 메서드 7개는 ELF의 `DPJNI01` 표와 대조합니다. |
| `bin/lp-danpung` | `tools/build-lp-danpung.py` | 정적 ARMv7 실행기로 `[patch.12]`의 `featurexml.cfg` 변환과 `audit-audio`·`storage-tree` 진단을 수행합니다. 4 KiB `DANPUNG_LP_MANIFEST_V2` 슬롯에 빌드와 역할, 외부 표의 경로와 SHA-256을 기록합니다. |
| `bin/lp-native-porter` | `tools/build-native-porter.py` | `[patch.1..4, 13]`의 네이티브 라이브러리 5종을 조립합니다. 실행기의 V2 슬롯은 네이티브 역할과 조각 표의 지문을 고정합니다. |
| `bin/lp-dex-porter` | [단풍 ARM 포터](../../../src/kr-livepatch/dex-porter/src/main.rs) | `[patch.5..11]`에서 앱별로 `odex <App>` 인자를 받습니다. |
| `files/dex-native/SHA256SUMS` | [Native 조립기](../../../toolchain/dex_porter/native_dex.py) | ARM 실행 파일과 `files/dex-native/{V039,V040}/<App>.dnp`의 편집 규칙 14개를 검증합니다. [설치 전 검사](../../../src/d-native/crates/d-core/src/hooks/porter.rs) |
| `files/lp/manifest-dex.txt` | `tools/package_usb.py` | `danpung` 역할이 읽는 표입니다. Native는 `rows=0`이며 `porter-pack`에 `files/dex-native/SHA256SUMS`의 SHA-256을 기록합니다. 외부 프로필의 검증용 ZIP은 7앱 포터 팩의 지문을 헤더에 기록합니다. |
| `files/lp/manifest-native.txt` | `tools/package_usb.py` | `native-porter` 역할이 읽는 표입니다. `asmfrag` 행이 대상별 `fragment.fp` 지문을 고정합니다. |
| `dp-manager/livepatch-targets.txt` | `tools/package_usb.py` | Native 기본 구성은 `mounted` 13행과 `farmed` 8행입니다. `farmed_file_bindings`는 권한 XML 4개와 D 라이브러리 4개에 연속 슬롯을 할당합니다. 선택형 코덱 어댑터를 별도로 포함할 경우에만 9번째 파일을 추가합니다. |
| `[app.0]` (`kr.danpung.manager`) | `NEMESIS.data` → `dp-manager/DanpungManager.apk` | NEMESIS가 설치 시 `pm install -r`로 설치하고 `--update`/제거 시 선행 `pm uninstall`하는 관리 앱 패키지 ID 선언(일반 사용자 7개 탭; 내부 시나리오 탭 별도) |
| `[service.0]` (`dp-usbwifi` / `dp-usbwifi-provider`) | `NEMESIS.data` → `dp-usbwifi/service.sh` | 부팅 시 `NEMESIS` 서비스 관리자가 등록·감독하는 범용 3-Class USB Wi-Fi 제공자 루트 서비스 선언 |
| `[service.1]` (`dp-logd`) | `NEMESIS.data` → `dp-manager/logd.sh` | 부팅·설정 연동으로 `NEMESIS`가 수명을 관리하는 3분할 유계 순환 로그 수집 루트 서비스 선언 |
| `[service.2]` (`dp-native-health`) | `NEMESIS.data` → `dp-manager/native-health.sh` | 일반 로그를 껐을 때도 허용한 네이티브 로드·심볼·JNI·저널 오류의 최초 관측을 부팅·기능별로 분류함 |
| `[service.3]` (`dp-climate`) | `NEMESIS.data` → `dp-manager/climate.sh` | 루트 권한의 재시작 서비스가 `DCore climate`를 감시합니다. |

#### 4.1.2 `NEMESIS.data` `DEPENDS` (`usb-handler@>=1.17.4` + 22개 `!conflict` 충돌 차단 및 `!jmk-ambient-sound` 의도적 제외 근거)

[`tools/package_format.py`](../../../tools/package_format.py)의 `DEPENDS`는 정확히 **23개 항목**(`1`개 필수 의존성 + `22`개 `!conflict` 차단)을 선언하며 `META_DEPENDS_MAX = 511 B`와 자기 참조 금지를 강제합니다.

| 항목 (`DEPENDS`) | 분류 | 1:1 공학 근거 (왜 필수이거나 차단해야 하는가) |
|---|---|---|
| `usb-handler@>=1.17.4` | 필수 의존성 | USB와 관리 앱에서 업데이트 실패 시 이전 패키지 복구를 시도하는 NEMESIS 1.17.4 이상을 요구합니다. Native는 LivePatch 1.3의 `engine=exec`를 씁니다. |
| `!danpung.manager` | 구형 단풍 단독 관리 앱 | 구버전 단독 관리 앱 패키지 ID와 통합 패키지 `[app.0]`(`kr.danpung.manager`) 간 중복 설치·스크립트 경로 충돌 차단 |
| `!wireless.projection`, `!enhanced.projection`, `!wireless.carplay.aa`, `!wireless.cp.aa.neev.kor`, `!korea.projection` | 타 무선 프로젝션 통합 패키지 (5종) | `HKMC_GPM`/`HKMC_DiPO`/`PhoneProjection`/`Iap2ServerApp`/`libCarPlayAudio.so`·권한 XML·`featurexml.cfg`를 중복 패치·덮어쓰기해 순정 MD5 붕괴 및 프로젝션 상태기계 충돌 유발 |
| `!carplay.session`, `!carplay.ultra.lite`, `!wireless.carplay.bt`, `!carplay.wifi.audio`, `!carplay.debuglog` | CarPlay 세션·공조·BT·오디오·디버그 패키지 (5종) | `libCarPlayCore.so`/`libCarPlayAudio.so`/`Bluetooth.odex`/`HKMC_DiPO.odex`·iAP2 디버그 속성을 단풍과 동시에 변조해 공조 소켓·코덱·BTCM 경합 및 크래시 유발 |
| `!projection.carplay-aa`, `!projection.turn-by-turn` | NEMESIS 분리형 프로젝션 패키지 | GPM·DiPO와 안내 경로를 함께 점유합니다. 두 패키지를 직접 차단하며 이들에 의존하는 Wi-Fi 복구·EV 경로·CarPlay Ultra도 함께 설치할 수 없습니다. |
| `!projection.tbt`, `!projection.cardata`, `!leafia.kr.capture`, `!leafia.ioniq5.kr.combined.tbt`, `!leafia.ioniq5.kr.wired.tbt` | 구형 TBT·차선·Leafia 진단 패키지 (5종) | `libautoreceiver_infobank.so`·`HKMC_Navi_ExSL.odex`·`HKMC_GPM.odex`·`HKMC_DiPO.odex`를 중복 수정하거나 `/system` 직패치 백업을 남겨 계기판 소유권과 `LPD1` 델타 기준을 파괴 |
| `!hmgapi.wireless-carplay-aa`, `!hmgapi.wireless-carplay-aa-neev-kor` | HMG-API 무선 프로젝션 모드 (2종) | 동일 프로젝션 앱 7종에 HMG-API 런타임 훅을 중복 주입해 이중 가로채기·세션 경합 및 부팅 실패 유발 |
| `!jmk-autoplay`, `!jmk-autoplay-hud` | JMK 자동재생·HUD 패키지 (2종) | 단풍의 `DanpungAutoProjection`/`AutoCarPlay` 비토글 자동 재생 및 `DanpungStandard`/`DanpungTrapBar` HUD·계기판 소유권 게이트와 직접 충돌 |
| *(의도적 미포함)* `!jmk-ambient-sound` | **공존 허용 (`0.9.3-r1` 해제)** | 초기 LivePatch 이행 시 보수적으로 차단했으나, `jmk-ambient-sound`는 단풍의 13개 패치 대상(`.so`/`.odex`/`featurexml.cfg`)·4개 권한 XML·4개 속성과 파일·IPC 충돌이 전혀 없고 실차 동시 사용 수요가 검증되어 `0.9.3-r1`에서 `DEPENDS` 차단 목록에서 의도적으로 제외함(`jmk-wifi`, `jmk-map-menu`, `usbwifi.hotspot`과 함께 공존 허용, [`profiles-package.md`](../profiles-package.md#52-공존-패키지-vs-충돌-차단-depends과-enginedex-체이닝)) |

### 4.2 `packaging/files.json` 전체 24개 활성 멤버 및 은퇴 런타임 6종 1:1 근거

[`packaging/files.json`](../../../packaging/files.json)에 등록된 **24개 활성 파일**(트램펄린 9개 포함)의 개별 근거입니다. 아래 표의 **2열은 설치 ZIP(`packages/danpung.zip`) 내부 경로(`packaging/files.json` 키)**이며, **3열이 저장소 루트 기준 상대 경로**입니다.

| # | 패키지 내부 경로 (`packaging/files.json` 키) | 저장소 원본 경로 | 1:1 공학 근거 (역할 및 누락 시 영향) |
|---:|---|---|---|
| 1 | `LICENSE` | `LICENSE` | GNU GPL v3 전문 동봉. GPL-3.0-only / GPL-3.0-or-later 배포 의무 준수 |
| 2 | `LICENSES/AGPL-3.0.txt` | `LICENSES/AGPL-3.0.txt` | GNU AGPL v3 전문 동봉. NEMESIS 연동 경계 및 상위 라이선스 고지 의무 준수 |
| 3 | `UPSTREAM_NOTICE.md` | `NOTICE.md` | HMG Leafia Plus · NEMESIS · LIVI(제7조 (b) 표기) · DiPlay/xcertplay · open-android-auto 출처 고지를 설치 패키지 내부에도 보존 |
| 4 | `assets/icon.png` | `toolchain/manager/app/res/drawable-xxhdpi/ic_launcher.png` | `NEMESIS Manager` 패키지 목록의 `favicon` 아이콘(`package_format.py` 크기·경로 검증 대상) |
| 5 | `dp-manager/DanpungManager.apk` | `artifacts/DanpungManager.apk` | `[app.0]` 관리 앱. [릴리스 메타데이터](../../../toolchain/manager/release.json)의 버전·인증서와 본문 지문을 대조합니다. |
| 6 | `dp-manager/climate.sh` | `packaging/runtime/dp-manager/climate.sh` | `[service.3]`(`dp-climate`) 트램펄린(`exec "$BIN" climate supervise "$@"`) — [`service.rs`](../../../src/d-native/crates/d-core/src/service.rs)가 공조 워커 부팅별 크래시를 계수하고 2회 비정상 종료 시 Fail-Closed(`sys.danpung.d.climate=off`)를 적용합니다. |
| 7 | `dp-manager/control.sh` | `packaging/runtime/dp-manager/control.sh` | 외부 제어 브리지 트램펄린(`exec "$BIN" ctl "$@"`) — [`ctl/mod.rs`](../../../src/d-native/crates/d-core/src/ctl/mod.rs)가 `settings.lock` 직렬화 설정 조회/저장, USB 진단 번들 내보내기, LivePatch 무결성 검사, 데몬 제어, `stop-for-uninstall`을 원자적으로 수행합니다. |
| 8 | `dp-manager/logd.sh` | `packaging/runtime/dp-manager/logd.sh` | `[service.1]`(`dp-logd`) 트램펄린(`exec "$BIN" logd supervise "$@"`) — [`logd/mod.rs`](../../../src/d-native/crates/d-core/src/logd/mod.rs)가 `sys.boot_completed=1` 직후 1회 자동 설정 저널 복구를 실행하고 `navlog`(16 MiB) · `events`(4 MiB) · `events-first`(512 KiB) 순환 링과 상시 마스킹 상세 필터(`DetailFilter`)를 유지합니다. |
| 9 | `dp-manager/native-health.sh` | `packaging/runtime/dp-manager/native-health.sh` | `[service.2]`(`dp-native-health`) 트램펄린(`exec "$BIN" health supervise "$@"`) — 지정 태그의 실패를 사유 코드로 분류하며 부팅·범주별 최초 시각을 전용 디렉터리에 남깁니다. |
| 10 | `dp-manager/pattern.jar` | `packaging/runtime/dp-manager/pattern.jar` | `src/kr-cluster-pattern-r2` 컴파일 산출물(`DEX035`). 실차 계기판의 회전·차선·근접 막대 표현 능력을 프로젝션 없이 독립 테스트하는 진단 도구(`DCore ctl pattern`이 직접 구동) |
| 11 | `dp-usbwifi/provider.jar` | `packaging/runtime/dp-usbwifi/provider.jar` | `src/dp-usbwifi` API 18 DEX. 3-Class(`builtin` / 순정 `usb-wlan0` / 외부 `hostapd`) 자동 판별(`bin/DCore netlink-ap` 호출 포함)과 `SO_PEERCRED` 검증 기반 `ApLease`(`3,000 ms` TTL) 소켓 서버(`kr.danpung.grt.usbwifi.v1`) 및 KitKat FD 누수 회수(`ProviderMain.closeAccepted()`) 수행 |
| 12 | `dp-usbwifi/service.sh` | `packaging/runtime/dp-usbwifi/service.sh` | `[service.0]`(`dp-usbwifi-provider`) 트램펄린(`exec "$BIN" usbwifi "$@"`) — [`usbwifi.rs`](../../../src/d-native/crates/d-core/src/usbwifi.rs)가 `uid=0`·저장소 공식 링크 확인·`BUILD` 검증·`sys.boot_completed=1` 대기·`HKMC_DiPO.odex mounted` 확인 및 `DANPUNG_GRT_NATIVE_HELPER=.../bin/DCore` 설정 후 `exec app_process --nice-name=dp-usbwifi-provider`로 프로세스 이미지를 교체합니다. |
| 13 | `files/permissions/android.hardware.wifi.xml` | `packaging/runtime/files/permissions/android.hardware.wifi.xml` | `[file.1]` Android Wi-Fi 하드웨어 기능 선언 XML 원본 (3.2절 참조) |
| 14 | `files/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml` | `packaging/runtime/files/permissions/com.hkmc.software.connectivity.androidauto_wireless.xml` | `[file.3]` HKMC 무선 Android Auto 기능 선언 XML 원본 (3.2절 참조) |
| 15 | `files/permissions/com.hkmc.software.connectivity.carplay_wireless.xml` | `packaging/runtime/files/permissions/com.hkmc.software.connectivity.carplay_wireless.xml` | `[file.4]` HKMC 무선 CarPlay 기능 선언 XML 원본 (3.2절 참조) |
| 16 | `files/permissions/com.hkmc.software.wifihotspot.xml` | `packaging/runtime/files/permissions/com.hkmc.software.wifihotspot.xml` | `[file.2]` HKMC Wi-Fi 핫스팟 기능 선언 XML 원본 (3.2절 참조) |
| 17 | `files/settings-default.conf` | `packaging/runtime/files/settings-default.conf` | 최초 설치 기본값. [설정 스키마](../../../src/d-native/schema/danpung_contract.toml)의 공개 31키와 내부 6키와 일치해야 합니다. |
| 18 | `scripts/post.sh` | `packaging/runtime/scripts/post.sh` | 설치 후 훅 트램펄린(`exec "$BIN" hook post "$@"`) — [`hooks/install.rs`](../../../src/d-native/crates/d-core/src/hooks/install.rs)가 보전된 설정 복원·`settings apply`·`cc.layout` 보존·TCP ADB `192.168.0.123` `/24` 충돌 보정(`adb.saved`)·구형 디렉터리 정리·`sys.danpung.native.gen` 세대 기록을 수행합니다. |
| 19 | `scripts/postun.sh` | `packaging/runtime/scripts/postun.sh` | 제거 후 훅 트램펄린(`exec "$BIN" hook postun "$@"`) — 실제 제거(`--update` 제외) 후 `/data/local/tmp/danpung-*` 임시 파일, `provider.jar` `dalvik-cache`, 구형 PID 파일을 정리합니다. |
| 20 | `scripts/pre.sh` | `packaging/runtime/scripts/pre.sh` | 설치 전 훅 트램펄린(`exec ./bin/DCore hook pre "$@"`) — [`hooks/pre.rs`](../../../src/d-native/crates/d-core/src/hooks/pre.rs)가 `nemesis >= 1.17.4`·`wrapper=1`, 국내형 `(펌웨어, 활성 모델)` 엄격 허용 쌍(`ambiguous` 거부), `automotive.{odex,jar}` 계기판 심볼 11개, `lp-danpung audit-audio` 정적 오디오 공급자·구형 백업 부재를 검증하고 7개 앱 `dalvik-cache`를 정리합니다. |
| 21 | `scripts/preun.sh` | `packaging/runtime/scripts/preun.sh` | 제거/업데이트 전 훅 트램펄린(`exec "$BIN" hook preun "$@"`) — [`hooks/uninstall.rs`](../../../src/d-native/crates/d-core/src/hooks/uninstall.rs)가 `--update`와 실제 제거를 구분해 데몬·패턴 도구를 안전 정지합니다. 업데이트에서는 이전 공조 서버(`dp-climate`)를 다시 띄워 차량을 다시 시작할 때까지 유지합니다([조건과 예외](../climate-theme.md#라이브-업데이트-직후의-공조-서비스와-fail-closed-단일-레일-legacy_java-제거)). 실제 제거 시 `adb.saved` 원복, **62개 `persist.danpung.*`**(+`persist.danpung.cp.skip_usb_reset`·`persist.leafia.*`) `/data/property/*` 삭제, 36개 `sys.danpung.*` 초기화, 4개 `LL_IAP2_PROPS` 복원(`f`), 런타임 마커 정리를 수행합니다. |
| 22 | `dp-manager/DClimateBinder.jar` | `packaging/runtime/dp-manager/DClimateBinder.jar` | `DCore climate`가 감독하는 전용 OEM 바인더 브리지입니다. 누락 시 공조 명령을 허용하지 않습니다. |
| 23 | `dp-manager/DTbtBinder.jar` | `packaging/runtime/dp-manager/DTbtBinder.jar` | 확인된 프로필에서 AA·CP 주 안내를 전송하며, 수동 기록의 검증 전용 경로와 분리합니다. |
| 24 | `dp-manager/DEvBinder.jar` | `packaging/runtime/dp-manager/DEvBinder.jar` | [지원 전기차를 확인한 경우](../../../src/d-native/crates/d-core/src/ctl/ev.rs)에 사용하는 별도 서비스 브리지입니다. 공통 설치 파일에 포함됩니다. |

> **`0.9.7-r3`에서 `bin/DCore`로 완전 흡수되어 `packaging/files.json`에서 은퇴한 구 `mksh` 스크립트 5종 및 단독 도우미 ELF 1종:**
> - `dp-manager/common.sh` → [`supervisor/mod.rs`](../../../src/d-native/crates/d-core/src/supervisor/mod.rs) · [`ctl/platform.rs`](../../../src/d-native/crates/d-core/src/ctl/platform.rs) (잠금·경로·심볼릭 링크 거부·플랫폼 판정)
> - `dp-manager/settings.sh` → [`ctl/settings.rs`](../../../src/d-native/crates/d-core/src/ctl/settings.rs) · [`ctl/settings/transaction.rs`](../../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs) (공개 31·내부 6·은퇴 24·제거 62개 원자적 트랜잭션)
> - `dp-manager/logfilter.sh` → [`logd/basic.rs`](../../../src/d-native/crates/d-core/src/logd/basic.rs) (기본 이벤트·내비 정형 필터 및 마스킹)
> - `dp-manager/detailfilter.sh` → [`logd/detail.rs`](../../../src/d-native/crates/d-core/src/logd/detail.rs) (기록 중 상시 활성 마스킹 상세 진단 스트림)
> - `dp-manager/pattern.sh` → [`ctl/pattern.rs`](../../../src/d-native/crates/d-core/src/ctl/pattern.rs) (`pattern.jar` 정차 게이트·PID 수명 제어)
> - `dp-usbwifi/danpung-netlink-ap` → [`usbwifi/netlink_ap.rs`](../../../src/d-native/crates/d-core/src/usbwifi/netlink_ap.rs) (`DCore netlink-ap <ifindex>` `nl80211` `LNAP` v1 64바이트 커널 조회)

### 4.3 비상 안전 모드 USB (`packaging/safemode/`) 4개 파일 1:1 근거

`artifacts/usb/Danpung_SafeMode_On_USB.zip`을 구성하는 [`packaging/safemode/`](../../../packaging/safemode) 4개 파일은 `/system`에 단 1바이트도 쓰지 않고 순정 부팅을 복구하도록 설계되었습니다.

| 파일 | 1:1 공학 근거 |
|---|---|
| [`packaging/safemode/NEMESIS.sh`](../../../packaging/safemode/NEMESIS.sh) | **무한 재부팅 방지 멱등 스크립트:** 먼저 `nemesis livepatch status`를 파싱해 1행이 `safe=1`이고 `mounted`/`farmed` 대상이 `0`개면 이미 순정 안전 모드 상태이므로 **재부팅을 생략하고 `exit 0`**(USB를 꽂아 둔 채 부팅해도 재부팅 루프에 빠지지 않음). 그렇지 않을 때만 `nemesis livepatch safe on` → `sync` → `nemesis reboot`(실패 시 `/system/bin/reboot`)를 실행하고 `/data/nemesis/danpung-safemode.log`에 기록함 |
| [`packaging/safemode/NEMESIS.emergency`](../../../packaging/safemode/NEMESIS.emergency) | `NEMESIS` USB 핸들러가 사용자 메뉴 조작 없이도 부팅/삽입 시 비상 복구 페이로드로 즉시 인식·실행하게 만드는 트리거 마커 파일 |
| [`packaging/safemode/NEMESIS.data`](../../../packaging/safemode/NEMESIS.data) | `version=1.0`, `type=execute`, `path=NEMESIS.sh` 메타데이터 선언. NEMESIS USB 실행기에 비상 스크립트 진입점을 지정 |
| [`packaging/safemode/README_KO.txt`](../../../packaging/safemode/README_KO.txt) | USB 사용 절차, 안전 모드 해제 방법, 다른 LivePatch 패키지에도 영향을 미친다는 주의사항, 그리고 "화면이 뜨지 않는 차는 단풍 USB로 복구 불가"라는 정직한 복구 한계 안내 |

### 4.4 전체 20개 `src/*` 소스 모듈 1:1 근거

각 모듈의 소스와 산출물 및 차량에서 담당하는 기능을 정리합니다.

| # | 모듈 (`src/*`) | 언어 / 구성 | 대상 산출물 / 적용 앱 | 이 모듈을 독립 분리·구현한 1:1 공학 근거 | 상세 원장 / 문서 |
|---:|---|---|---|---|---|
| 1 | `dp-usbwifi` | Java (`ProviderCore`, `SystemProbe`, `ProviderMain`, `KernelApProbe`) | `provider.jar` (`[service.0]`, `DCore netlink-ap` 연동) | 칩셋·앱 비종속 3-Class USB Wi-Fi 판별(`builtin`/`usb-wlan0`/외부 `hostapd`), `DCore netlink-ap` 커널 `nl80211` AP 실재 증명, `SO_PEERCRED` 인증 `ApLease` 소켓 서버 및 KitKat `LocalSocket` FD 누수 회수 | [wireless-provider.md](../wireless-provider.md) |
| 2 | `ev6aac` | Rust + ARM ASM + LD (`ev6aac.rs`, `converter.S`, `utils.ld`) | 명시적 선택 프로필에만 helper 추가 | `libCarPlayUtils.so`가 `-6735` 스텁인 타 Gen5W 차종(구형 EV6 등)에서 `AudioConverter` 5함수를 내장 FDK AAC/`libopus.so`로 중계하는 어댑터 (2.5절) | 본 문서 2.5절 |
| 3 | `kr-aanav` | ARMv7 Thumb ASM (`transport.S`) | `libautoreceiver_infobank.so` (`[patch.1]`) | AA `0x8006`/`0x8007` 원문 청크 전송(16 KiB/256 B, CRC32), STLport `0xa6c38` 생성자 수정, 동적 GAL 버전 요청, `0x8008`/`0x8014`/`0x8015` `-253` 방어, `CarControl` ch 13 SDP 치환 및 `LAR1`/`LAR2` 마스킹 원문 탭 (2.1절) | 본 문서 2.1절 |
| 4 | `kr-bluetooth` | `hooks.json` + 10 `.smali.inc` | `Bluetooth.odex` (`[patch.10]`) | 클래스 수 변화 없이(`462 → 462`) Broadcom BTCM/SPP 10곳에 인라인 훅을 배치해 대칭 듀얼폰 간섭 차단, `0x834` HFP 취소 가드, 종료 리스너 정리 및 `J.b → J.p(2)` `ConnectedThread` 선기동을 구현(타 클래스 `private` 접근 0건; 구 `bt.relisten-spp-{connect,disconnect}` 2건은 `0.9.7-r2` 은퇴) | [navi-iap2-pp-bt-hooks.md](navi-iap2-pp-bt-hooks.md) |
| 5 | `kr-btsettings-menu` | `NOTICE.txt` + `stock-sha256.json` | `HKMC_BtSettings.odex` (`[patch.11]`) | HMG Leafia Plus의 `mkmenu` 기법을 국내형 V039 `HKMC_BtSettings` 지역·사양 분기에 적용해 숨겨진 무선 프로젝션 설정 메뉴 진입점을 노출하고 입력 지문을 고정 | [navi-iap2-pp-bt-hooks.md](navi-iap2-pp-bt-hooks.md) |
| 6 | `kr-carplay-maneuvers` | `leafiaSimpleManeuver.smali.inc` + `NOTICE.txt` | `HKMC_DiPO.odex` (`[patch.6]`) | CarPlay iAP2 회전 지시 유형을 한국형 Gen5W 계기판이 정상 렌더링할 수 있는 단순/표준 회전 기호로 정규화 | [gpm-and-dipo-hooks.md](gpm-and-dipo-hooks.md) |
| 7 | `kr-cluster-pattern-r2` | Java (`stubs 1개 + 본체 3개`: `Main.java`, `Cases.java`, `Gate.java`) | `dp-manager/pattern.jar` | 스마트폰·내비 앱의 패킷 송신 여부와 무관하게 차량 계기판 자체가 어떤 회전·차선·근접 막대 프레임을 그릴 수 있는지 정차 상태에서 독립 검증 | [guidance-rendering.md](../guidance-rendering.md) |
| 8 | `kr-cpclimate` | Java + ARM ASM (`seg.S`, `cpc.h`, `link_seg.inc`) + `vspi.bplist` | `libCarPlayCore.so` (`[patch.3]`) + `HKMC_DiPO.odex` (`[patch.6]`) | CarPlay `iOS 26+` `vehicleStateProtocol` 공조 연동(LIVI 기반, `CpClimateCatalog` 요소 편집·앞좌석 통풍 실측 단계·101번 안내음 자동 보정·무선 화면 1.5초 이어읽기 유예·`cp.link.*` 진단), 한국형 V039 `DATC`/`USM`/`BCM`(`IBCMListener` `0x25`/`0x27` 안전 응답)/`VR` 독립 OEM 바인더(`DClimateBinder`), 단일 `DCore` 공조 브리지(`ClimateAuthority`/`DCoreClimateClient`, `LEGACY_JAVA` 제거 Fail-Closed) | 본 문서 2.2절 · [gpm-and-dipo-hooks.md](gpm-and-dipo-hooks.md) |
| 9 | `kr-cptheme` | Java + Rust + ARM ASM (`theme.h`, `item_span.rs`, `item_span.h`, `seg.S`) + `vspi-theme.bplist` | `libCarPlayCore.so` (`[patch.3]`) + `libiap2session.so` (`[patch.2]`) + `HKMC_DiPO.odex` (`[patch.6]`) | CarPlay 테마 세션(`0x4300`/`0x4301`, 외부 AP 폴백, 20초 `DanpungThemeGate`, `0x5204` 생산자 TLV 경계 검사, `ThemeChannels` 7132/7135, `CpLayoutDiag` 10초×2회 건강 가드) | 본 문서 2.2절 · 2.4절 · [gpm-and-dipo-hooks.md](gpm-and-dipo-hooks.md) |
| 10 | `kr-lanes` | Java (`stubs 4개 + 본체 52개`) + 114 `.smali.inc` | `HKMC_GPM`, `HKMC_DiPO`, `HKMC_Navi_ExSL`, `Iap2ServerApp` | AA `0x8006`/`0x8007` 파서(`DanpungNav`), 레거시 보수 정책(`DanpungLegacyLanes`), CP 거리·회전·차선 소비자(`DanpungCpStandard`/`DanpungCpTurn`/`DanpungCpRoute`/`DanpungCpLaneSet`, CP 세부 차선 거리 숫자 차단 `laneMeters(CP)=-1`), 주 안내 소유권(`DanpungMainOwner`), 근접 AR·트랩 막대(`DanpungStandard`/`DanpungTrapBar`), AA/CP 미디어 계기판 팝업(`DanpungMediaPopup`), AA `CarControl` Hero(`STEER_HEAT=289408269`)·`216` DPI·캐스퍼 `MainActivity.az()V` `1280×720` 풀스크린 확장 및 `1920×1080 (16:9)` 슈퍼샘플링(`SurfaceView` `1280×720` 기준 `1.5×` 터치)·무선 `AAC-LC` 버퍼(`DanpungCarControl`/`DanpungAaSide`/`DanpungAutoProjection`; 구 `gpm-sendLanes.smali.inc` 1건은 `0.9.7-r2` 은퇴) | [gpm-and-dipo-hooks.md](gpm-and-dipo-hooks.md) · [navi-iap2-pp-bt-hooks.md](navi-iap2-pp-bt-hooks.md) |
| 11 | `kr-livepatch` | Rust와 ARMv7 실행기 | `bin/lp-danpung`, `bin/lp-native-porter`, `bin/lp-dex-porter` | 각각 `featurexml.cfg`·오디오 의존성 검사·저장공간 조사, 라이브러리 5종 조립, 시스템 앱 7개 변환을 담당합니다. 앞의 두 실행기는 읽기 전용 4 KiB 슬롯에 명세를 고정합니다. | [패키지 구조](../profiles-package.md) |
| 12 | `kr-pr95` | `LeafiaRgRestart.smali` + 2 `.smali.inc` + `NOTICE.txt` | `HKMC_DiPO.odex` (`[patch.6]`) | HMG Leafia Plus PR #95 기반 프로젝션 소스 전환 확인(`leafiaSourceCheck`) 및 CarPlay `comp=5` 경로 안내 재구독(`leafiaRestartRouteGuidance`) | [gpm-and-dipo-hooks.md](gpm-and-dipo-hooks.md) |
| 13 | `kr-projection-delete` | Java (`DanpungProjectionDelete.java`) + smali | `HKMC_BtSettings.odex` (`[patch.11]`) | 블루투스 설정에서 현재 프로젝션 중인 페어링 기기를 삭제할 때 활성 세션을 먼저 정상 정리해 유령 연결·상태 교착을 방지 | [navi-iap2-pp-bt-hooks.md](navi-iap2-pp-bt-hooks.md) |
| 14 | `kr-projection-owner` | Java (`DanpungProjectionOwner.java`) + smali | `HKMC_DiPO.odex` (`[patch.6]`) | 무선 CarPlay 활성 중 `DipoService` `bP`/`cv`/`cw`의 `resetUSB()` VBUS 전원 차단 우회, `0x11 NOT_INITIALIZED` 시 `0x1c` `stopDipoFallback()`, `Bridge.sSession` `comp=4` 5초 보호, `getDiPOConnectStatus()` 4상태 3회 제한 재확인, `0x5201`/`0x5202` 봉투 시각 직접 게이트(`routeInput`/`maneuverInput`/`maneuverApproved`), `AutoCarPlay` `MainAudio` 비토글 자동 재생 | [gpm-and-dipo-hooks.md](gpm-and-dipo-hooks.md) |
| 15 | `kr-usbwifi-existing` | Java + `hooks.json` (70엔트리) + 69 `.smali.inc` | `PhoneProjection`, `HKMC_GPM`, `HKMC_DiPO`, `Iap2ServerApp` | 외부 USB Wi-Fi AP 리스(`ApLease`) 읽기 전용 소비(순정 담당 AP 미침범, 동적 큐·`requestSeq` 경합 차단, 영속 DB 미오염), 무선 AA SPP 쓰기 실패 재시도 및 스테일 피어 fail-closed 유휴 확인(`connectionForVersion`/`isConfirmedIdleForStaleBypass`), `SwitchCore`/`HolderTable`/`DanpungPendingSwitch` 양방향 `AA ↔ CP` 전환 상태기계 | [gpm-and-dipo-hooks.md](gpm-and-dipo-hooks.md) · [navi-iap2-pp-bt-hooks.md](navi-iap2-pp-bt-hooks.md) |
| 16 | `kr-wired` | ARMv7 Thumb ASM (`utf8_prefix.S`) | `libautoreceiver_infobank.so` (`[patch.1]`) | 유선/무선 AA 문자열 `96 B` 고정 버퍼 절단 시 한국어 UTF-8 멀티바이트 문자 경계 파손을 방지하는 32바이트 정밀 슬롯 도우미 (2.1.3절) | 본 문서 2.1.3절 |
| 17 | `d-native` | Rust 워크스페이스(`src/d-native/crates/d-danpung-cp` 포함), ABI 스키마와 게스트 시험 | `DCore`, `libDLanes.so`, `libDCarPlay.so`, `libDAA.so` | Tier A DSO는 KitKat Bionic과, Tier B `bin/DCore`(9개 트램펄린 제어·`DCore climate` 이중 시트 백엔드·`logd`)는 정적 musl과 결합합니다. 대응 소스는 동일 버전·커밋 공개 저장소로 제공합니다. | [워크스페이스](../../../src/d-native/Cargo.toml) · [검증 도구](../../../tools/build-d-native.py) |
| 18 | `dp-climate-binder` | Java · 독립 공조 바인더 | `dp-manager/DClimateBinder.jar` | AA·CarPlay의 공조 요청을 비공개 `DCB1` 채널에서 받아 OEM 서비스 호출과 상태 수신을 담당합니다. | [진입점](../../../src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java) |
| 19 | `dp-tbt-binder` | Java · 독립 TBT 바인더 | `dp-manager/DTbtBinder.jar` | Rust가 검증한 프로젝션 호출만 전용 바인더로 전달합니다. 수동 기록의 AA 요약과 진단 인수는 별도 프로세스에서 검증하며 차량에 쓰지 않습니다. | [진입점](../../../src/dp-tbt-binder/kr/danpung/dtbt/DTbtBinderMain.java) |
| 20 | `dp-ev-binder` | Java · 전기차 바인더 | `dp-manager/DEvBinder.jar` | 전기차 전용 상태 조회와 개발용 시나리오의 OEM 서비스 호출을 분리합니다. | [진입점](../../../src/dp-ev-binder/kr/danpung/dclimate/DEvBinderMain.java) |

### 4.5 2층 베이스 델타 6종 (`base-deltas/`) 및 클린룸 체인 명세 3종 (`chain-specs/`) 근거

종단 간 클린룸 리빌드 파이프라인([`toolchain/chain/rebuild.py`](../../../toolchain/chain/rebuild.py))이 별도 2층 바이너리 사본이나 과거 작업공간 없이 공개 저장소와 최소 비공개 순정 `/system`만으로 전체 **17단계**(`dalvik-verify` 7-DEX 정적 검증 및 `porter-fp` 지문 팩 생성 포함)를 재현할 수 있도록, 공개 가능한 `LPD1` 베이스 델타 6종(순정 입력 없이는 복원 불가)과 OEM 바이트 0건의 메타데이터 명세 3종을 기준 프로필 아래에 수록합니다.

| 경로 (`profiles/hyundai/neev/kor/260902/...`) | 성격 / 귀속 계층 | 1:1 공학 근거 |
|---|---|---|
| `base-deltas/HKMC_GPM.wired.lpd` | 2층 `LPD1` 델타 | `stock app/HKMC_GPM.odex`에서 상위 유선/TBT 기반 `HKMC_GPM.wired.dex`를 메모리 복원해 `lanes` 스테이지 입력으로 공급 |
| `base-deltas/HKMC_Navi_ExSL.wired.lpd` | 2층 `LPD1` 델타 | `stock app/HKMC_Navi_ExSL.odex`에서 상위 유선/TBT 기반 `HKMC_Navi_ExSL.wired.dex`를 복원해 `lanes` 스테이지 입력으로 공급(HDA/ADAS20/V2/V23/STD/SLIF/ISLW/ISLA 및 OEM 과속단속 카메라 경로를 무수정 보존; `0.9.6-r4` 코드 변경 `0`건) |
| `base-deltas/Iap2ServerApp.combined.lpd` | 2층 `LPD1` 델타 | `stock app/Iap2ServerApp.odex`에서 상위 무선 브리지 기반 `Iap2ServerApp.combined.dex`를 복원해 `lanes` 스테이지 입력으로 공급 |
| `base-deltas/HKMC_DiPO.r2.lpd` | 2층 `LPD1` 델타 | `stock app/HKMC_DiPO.odex`에서 CarPlay 회전 단순화 기반 `HKMC_DiPO.r2.dex`를 복원해 `stubs` 및 `owner` 스테이지 입력으로 공급 |
| `base-deltas/HKMC_BtSettings.menu.lpd` | 2층 `LPD1` 델타 | `stock app/HKMC_BtSettings.odex`에서 한국형 무선 메뉴 노출 기반 `HKMC_BtSettings.menu.dex`를 복원해 `stubs` 및 `delete` 스테이지 입력으로 공급 |
| `base-deltas/libautoreceiver_infobank.wired.lpd` | 2층 `LPD1` 델타 *(이력/참조 보존)* | `stock lib/libautoreceiver_infobank.so`에서 `danpung.kr_wired_utf8` 단계를 복원하는 이력·참조용 델타(`0.9.4-r5` 이상 클린룸 체인은 이 파일 대신 `build_wired_aa_base()`로 순정+공개 소스에서 중간 베이스를 직접 조립해 `aanav-native` 입력으로 공급) |
| `chain-specs/chain.json` | 클린룸 메타데이터 | `bootclasspath` 16개 모듈명, `stubs`/`base_deltas`/`owner`/`delete` SHA-256 핀, 최종 DiPO 필수 클래스 목록 정의(OEM 바이트 0건) |
| `chain-specs/lanes-anchors.json` | 클린룸 메타데이터 | `managed-methods.json` 109개 중 기본 `anchors` 103개(`42+37+19+5`, 캐스퍼 6개 비와이드 훅은 별도 처리)의 최소 1~3행 앵커(`anchor`/`at`), `GpmNaviTBTManager.updateTBTInfo` 모니터 래퍼 핀, `e/u` CP r1 보완 5개 메서드 핀 정의 |
| `chain-specs/native-specs.json` | 클린룸 메타데이터 | `libautoreceiver_infobank.so` 및 `libCarPlayCore.so`의 ELF 16진수 오프셋·PLT 이름·분기 사이트 주소 정의(`native-interfaces/*.json`과 결합해 사용) |

### 4.6 순정 `/system` 추출 USB (`packaging/stock-extract/`) 4개 파일 1:1 근거

`python -B tools/package_usb.py --stock-extract-only --output build/extract-usb`로 결정적 재현되는 `Danpung_StockExtract_USB.zip`을 구성하는 [`packaging/stock-extract/`](../../../packaging/stock-extract) 4개 파일은 개발자가 공개 저장소만 보고 차량의 순정 `/system`을 안전하게 추출해 비공개 보관소( `stock/<profile_id>/system/`)를 구축할 수 있도록 설계되었습니다([`PRIVATE_VAULT_SETUP_KO.md`](../../PRIVATE_VAULT_SETUP_KO.md)).

| 파일 | 1:1 공학 근거 |
|---|---|
| [`packaging/stock-extract/NEMESIS.sh`](../../../packaging/stock-extract/NEMESIS.sh) | KitKat `mksh`와 `toolbox`로 USB 마커, 부팅 완료, `nemesis livepatch status`와 `/proc/mounts`를 검사한다. r7 수집 도구는 활성 패치가 있거나 상태 조회가 실패해도 복사한다. 기존 결과 폴더는 덮어쓰지 않는다. 순정 프로필 22종, 전체 프레임워크 ODEX, `libc.so`와 `build.prop`은 USB의 `DANPUNG-STOCK/system/`에 보관하고 `cp`와 `cmp`로 복사를 검증한다. 개발판의 두 내비 라이브러리는 아래 절차로 별도 검증한다. `FIRMWARE_INFO.txt`, `collected.txt`, `RESULT_KO.txt`를 기록하고 `sync` 후 완료를 알린다. |
| [`packaging/stock-extract/NEMESIS.data`](../../../packaging/stock-extract/NEMESIS.data) | `version=1.0`, `type=execute`, `path=NEMESIS.sh` 메타데이터 선언. NEMESIS USB 실행기에 순정 추출 스크립트 진입점을 지정 |
| [`packaging/stock-extract/DANPUNG-STOCK-EXTRACT`](../../../packaging/stock-extract/DANPUNG-STOCK-EXTRACT) | `danpung-stock-extract-v1` 고정 마커 파일. 다중 USB 포트 환경에서 `NEMESIS.sh`가 추출 대상 USB를 오인해 다른 USB에 쓰지 않도록 정확히 식별하는 안전 앵커 |
| [`packaging/stock-extract/README_KO.txt`](../../../packaging/stock-extract/README_KO.txt) | 정차 후 FAT32 USB 사용법, 결과 폴더 전달 방법, 내비 라이브러리의 수집 경로와 개인정보 보호, 비공개 보관 및 공개 업로드 금지 안내 |

**1.0.2-r7 수집 도구**를 정차 상태에서 실행한 뒤 `DANPUNG-STOCK` 폴더를 압축해 비공개로 전달합니다. 다른 패키지가 설치됐거나 상태를 조회할 수 없어도 지정된 파일을 수집합니다. `FIRMWARE_INFO.txt`의 `inventory=observed-v2`로 구별할 수 있습니다. [사용법](../../../packaging/stock-extract/README_KO.txt)

개발자는 `collected.txt`의 `nemesis_id`, `packages`, `mounts`와 `livepatch`를 함께 확인한다. `noncore`는 NEMESIS 기본 두 패키지를 제외한 등록 행 수다. `unknown`은 확인하지 못했다는 뜻이다. 등록 정보와 마운트만으로 개별 파일의 순정 여부를 확정하지 않는다. PC에서 프로필 지문과 대조하고, 섞인 결과는 기존 순정 입력과 분리해 보관한다.

[공식 NEMESIS 패키지 목록 명령](https://github.com/xwtk/hmg_nemesis/blob/ce60530efca9932f4474a25fb742fce80cfedd1d/NEMESIS%20Source/native/pkg.c#L1428-L1436)은 기본 패키지를 다시 등록할 수 있다. 추출기는 `/data/nemesis/packages.db`에서 형식을 확인한 ID만 읽고 원본을 복사하지 않는다. [LivePatch가 제공하는 읽기 전용 경로](https://github.com/xwtk/hmg_nemesis/blob/ce60530efca9932f4474a25fb742fce80cfedd1d/NEMESIS%20Source/native/livepatch.c#L327-L350)가 확인될 때만 링크 대신 `/data/nemesis/livepatch/stock/system` 아래 같은 상대 경로의 일반 파일을 읽고 `stock_view`로 표시한다. 해당 위치에 별도 마운트가 있을 수도 있어 지문 검사를 유지한다. 임의의 링크를 따라가지 않는다.

개발판은 [순정 내비 로더가 지정하는 경로와 시스템 라이브러리 경로](../../../packaging/stock-extract/README_KO.txt)에서 `libExSLNavi.so`와 `libExSLAndroidJNI.so`만 확인한다. 내비 앱 데이터에서 파일 접근은 `/data/data/com.mnsoft.navi/BIN/`에 있는 두 이름으로 한정된다. 디렉터리 구성 요소 및 파일의 심볼릭 링크, 일반 파일이 아닌 항목, 크기가 52바이트 미만이거나 128MiB를 넘는 파일을 거부한다. ELF 식별자, 32비트 리틀 엔디언, ARM 공유 라이브러리와 버전 필드를 확인한다. 허용된 파일을 USB 임시 파일로 복사하고 크기·헤더·원본 바이트를 대조한 뒤 출처별 `DANPUNG-STOCK/stock-extras/`에 확정한다. 이 검사는 형식과 복사 일치 여부를 확인한다. 제조사 서명과 실행 중인 슬롯은 별도로 확인해야 한다. [KitKat 모의 시험](../../../tests/porting/test_stock_extractor_navigation.py)

---

## 5. 자동 검증 게이트

이 원장과 자매 원장 2편이 저장소의 모든 순정 지문·패치 슬롯·네이티브 단계/사이트·ODEX 훅·`.smali.inc`·권한 XML·속성·패키징 파일·`src/*` 모듈을 **100% 1:1 커버**하는지는 아래 표준 라이브러리 기반 자동 테스트로 상시 검증합니다.

```sh
python -B -m unittest tests/porting/test_modification_rationale_coverage.py -v
```

### 5.1 `libD*.so` `DPJNI01\0` `.rodata` 서명 테이블과 `dalvik_verify.py` JNI 전단사 검증

`libD*.so` 네이티브 공유 객체가 `JNI_OnLoad`에서 `RegisterNatives`로 등록하는 JNI 메서드 목록은 [`toolchain/chain/dalvik_verify.py`](../../../toolchain/chain/dalvik_verify.py)(`build_dpjni_table` · `read_dpjni_table` · `verify_jni_bindings`)가 정적으로 판독·검증할 수 있도록 ELF `.rodata`에 고정 바이너리 서명 테이블(`DPJNI01\0`)로 수록합니다. 포인터와 동적 재배치가 전혀 없는 리틀엔디언 고정 헤더 + NUL 종료 UTF-8 문자열 나열 형식입니다.

| 오프셋 | 크기 / 타입 | 필드 | 규격 및 불변식 |
|---|---|---|---|
| `+0` | `8 B` | `magic` | `b"DPJNI01\0"` (`44 50 4a 4e 49 30 31 00`) 고정 매직 |
| `+8` | `4 B` (`u32` LE) | `count` | 등록 행(`RegisterNatives` 항목) 수 |
| `+12` | `4 B` (`u32` LE) | `size` | `+16` 이후 행 페이로드 영역 바이트 수 (`(size == 0) == (count == 0)`) |
| `+16` | `size B` | `rows` | `count × (class_desc\0, method_name\0, jni_proto\0)` 연속 NUL 종료 UTF-8 문자열(비어 있지 않으면 끝 바이트 `0x00` 필수, 정확히 `3 × count`개 문자열) |

- **행 문법 제약 (`_check_jni_row`):** 각 행의 `class_desc`는 `L[^;\[.()<>]+;` 형식의 DEX 클래스 디스크립터(예: `Lkr/danpung/dnative/Bridge;`), `method_name`은 공백·구분자(`/ ; [ ] ( ) . < >`)가 없는 비공백 문자열, `jni_proto`는 `(<params>)<ret>` 형식의 JNI 메서드 원형이어야 합니다.
- **ELF 컨테이너·배치 제약 (`_elf32_sections` · `_read_dpjni`):**
  1. 대상 파일은 `ELF32` 리틀엔디언(`EI_CLASS=1`, `EI_DATA=1`), `ET_DYN`(`e_type=3`), `EM_ARM`(`e_machine=40`) 공유 객체여야 하며 유효한 섹션 헤더(`e_shoff != 0`, `e_shentsize == 40`)를 가져야 합니다. DSO 이름은 `libD[\w-]+\.so` 규약을 따라야 합니다.
  2. 모든 `SHF_ALLOC` 비-`SHT_NOBITS` 섹션을 스캔했을 때 `b"DPJNI01\0"` 매직은 **정확히 한 번**만 존재해야 합니다(`0`개 또는 `2`개 이상이면 거부). 비할당 섹션(`.comment` 등)은 스캔에서 제외합니다.
  3. 테이블 소속 섹션은 반드시 `SHT_PROGBITS` + `SHF_ALLOC`이면서 `SHF_WRITE`와 `SHF_EXECINSTR` 비트가 모두 꺼진 읽기 전용 `.rodata` 또는 `.rodata.*`여야 합니다(`.data` 등 타 `SHF_ALLOC` 섹션에 나타나면 거부).
  4. 테이블 시작 가상 주소는 `(sh_addr + offset_in_section) % 4 == 0` 4바이트 정렬이어야 합니다.
- **`.dynsym` 암묵 `Java_*` 심볼 금지 (`_implicit_jni_exports`):** `NEMESIS` `porter`가 클래스 충돌을 피하기 위해 클래스명을 `$nms<N>`으로 개명하면 `Java_<pkg>_<cls>_<method>` 암묵 바인딩은 런타임 `UnsatisfiedLinkError`로 실패합니다. 따라서 `.dynsym`(`SHT_DYNSYM`, `entsize == 16`)에 `STB_GLOBAL`(`1`) 또는 `STB_WEAK`(`2`)로 정의(`st_shndx != 0`) 공개된 `Java_*` 심볼은 `implicit JNI export` 위반으로 즉시 거부하며(`STB_LOCAL`과 `st_shndx == 0` 미정의 가져오기는 제외), `JNI_OnLoad` + 명시적 `RegisterNatives`만 허용합니다.
- **`dalvik_verify.py` 전단사 검증 규칙 (`verify_jni_bindings`, `--jni libDX.so=PATH`):**
  - 모든 단풍·`dnative` 클래스의 `ACC_NATIVE` 선언과 순정 대비 새로 추가되거나 native로 전환된 메서드는 해당 앱에 배정된 DSO 등록표에 있어야 합니다. DEX에 존재하는 등록 소유자는 포터 개명 `$nms1..$nms8`을 포함해 하나의 실제 클래스로 해석되어야 합니다. 그 클래스의 모든 native 선언과 등록 행은 이름·원형이 1:1로 일치해야 하며, 기존 순정 native 인수는 `stock_native_overrides`에 기록합니다.
  - 각 앱에 배정된 DSO는 적어도 한 소유자가 해당 DEX에 있어야 합니다. 다른 프로세스 전용 소유자의 행은 `unmatched_absent_owners`에 기록합니다. 두 브리지를 등록한 `libDCarPlay.so`는 `HKMC_DiPO`와 `Iap2ServerApp`에 함께 배정합니다.
  - V040 부분 포터는 `verify_app_subset`으로 각 앱을 검사합니다. 최종 `verify_all_apps`는 7앱에서 매칭한 행을 DSO별로 합산해 `unclaimed_registrations`가 비어 있는지 검사합니다. 중복 등록, 불완전한 소유 클래스, 미소비 행, 같은 이름에 배정된 서로 다른 ELF는 실패합니다. [JNI 범위 및 공유 DSO 회귀 시험](../../../tests/porting/test_dalvik_verify.py)

### 개발 소스의 공급 여유와 화면별 주야간 확인

| 단풍 단계 | V039 기준 호출 지점 | 확인할 동작 |
|---|---|---|
| `danpung.cp_nav_pcm_supply` | `cpa.nav.open` · `0x5980` | 101번만 4기간과 640프레임 시작 임계값을 요청하고, 거부하면 순정 구성으로 되돌린다. |
| `danpung.cp_nav_pcm_supply` | `cpa.nav.transfer` · `0x59dc` | 링의 협상 크기가 변해도 디코더에서 받는 양과 장치 쓰기 단위는 유지한다. |
| `danpung.cp_display_delivery` | `cpc.appearance.tick` · `0xc360` | RECORD의 250ms 점검기가 이벤트 큐에 작업 하나만 예약한다. 승인된 동일 세션에서 중앙 UI 및 클러스터 UI·지도(0·2·3)의 최신 모드를 전송한다. |
| `danpung.cp_display_delivery` | `cpc.screen.offer` · `0xf494` | OEM 세션 시작 통지 직전에 동일 연결의 화면 상태를 구분할 공유 페이지를 준비한다. |
| `danpung.cp_display_delivery` | `cpc.timer.end` · `0xf80c` | 유선·무선 전체 TEARDOWN에서 순정 점검기를 취소하기 전에 대기 슬롯의 세션 참조를 회수한다. 부분 종료에는 적용하지 않는다. |
| `danpung.cp_display_delivery` | `cpc.screen.result` · `0xc240` | OEM 화면 작업자의 반환 뒤 결과와 스트림 세대를 기록해 영상만 종료된 경우를 구분한다. |

오프셋은 기준 펌웨어의 식별 자료다. 실제 포터는 ARM 호출의 구조와 입력 지문을 다시 확인한다. 자세한 설계는 [PCM 출력](../native-audio-porter.md)과 [화면 주야간](../climate-theme.md)에 있다.

NEEV V039·V040의 순정 CarPlay Core(MD5 `ef49c09b7ab5eb72298f9973443b66b3`)에 `0.9.7-r2`의 Micro-ABI v2 트램펄린을 적용한 당시 출력은 137,312바이트(MD5 `d6c3be0f5d57a9842b157d57f17a2990`, SHA-256 `136e99929e847d5ddd74fd73e6cbd77eccd33b304246621354d092488a2945e6`)입니다. `0.9.9-r5`부터 [V039](../../../profiles/hyundai/neev/kor/260902/profile.json)와 [V040](../../../profiles/hyundai/neev/kor/261103/profile.json) 프로필이 고정한 `[patch.3]`의 출력은 137,336바이트(MD5 `a6da4c45aa6f581b06ab00c54b9ec611`, SHA-256 `04e652dee7c2343e495fe7fccc3f59a1c57e715f544c6e93df997955ca2b6c6b`)입니다. [출력 크기와 단계별 지문](../../../profiles/hyundai/neev/kor/260902/native-interfaces/libCarPlayCore.so.json) · [NEEV V040 이식 절차](../neev-v040.md)

이전 `0.9.7-r1`의 출력은 182,248바이트로 MD5 `1a61c511667c5b6be42bccb07d727074`, SHA-256 `556c34adcb028e8ee1a127d58deec6001b301bdf1b5beeb95c98aa2670527132`였습니다. `0.9.7-r0`부터 세션 안에서 지연 도착한 이전 티켓의 `-6735` 응답을 해당 대상의 미지원 상태로 기록해 다음 화면 동기화 후 재전송을 막습니다.

### `0.9.7-r1` CarPlay 외관과 `0.9.7-r0` 101번 안내음

`0.9.7-r1`부터 `cp_appearance`는 `auto`·`light`·`dark` 모두 LIVI `appearanceSetting`을 기본 `User=1`로 전달합니다. `auto`는 차량 주야간을 따르고 `light`·`dark`는 모드만 고정합니다. 같은 모드를 `/info` 최상위 `nightMode`에 동기화하고, 중앙 지도(`target=1`)는 순정 `setNightMode`만 사용하며 단풍은 `target=0`·`2`·`3` 세 대상만 갱신합니다. 연결 전 저장한 `light`·`dark`는 `car=-1`이어도 세션 시작 즉시 송신합니다. `sys.danpung.cpappear`는 적용 진단값이고 `sys.danpung.cpappear.set`은 벤치용 설정값 재정의입니다. [설정 사전](../settings-reference.md) · [정책 변환 소스](../../../src/kr-cpclimate/java/kr/danpung/cpc/CpAppearance.java)

| 정책 | 적용 조건과 관측 근거 |
|---|---|
| F4-1 초기 예약 | `cpc_nav_initialized`가 101번 48 kHz 모노 Opus(`policy=2`)에서 순정 목표를 저장하고 `max(순정 목표, 180 ms)`로 시작합니다. `cpc_nav_begin`이 첫 예약 상태를 확인할 때 순정 목표를 한 번 복구합니다. |
| F4-2 단일 부족 유예 | 직전 128프레임이 완전히 복사되고 다음 대기 패킷의 시작점이 첫 누락 프레임과 맞으면, 현재 128프레임 전체가 빈 경우에도 재버퍼링을 한 번 유예합니다. 유예 직후에는 연속성 표식을 해제하므로 다음 블록도 비면 순정 재버퍼링으로 돌아갑니다. |
| 세션 관측 | `cpc_nav_free`의 `danpung-nav-audio v=3` 한 줄에 `init_ms`, 부분·전체 부족 횟수 `part`·`full`, 유예 `grace`, 재버퍼링 `rebuf` 및 보존한 깨움 `wake`를 기록합니다. |

[Core 구현](../../../src/d-native/crates/d-carplay/src/arm/session.rs) · [ARM 초기 목표 복구·단일 유예·로그 회귀](../../../tests/core/cp_control_arm.py)

### 공조 서비스와 JNI 라이브러리

`DanpungManager.apk`는 `versionName=1.0.5-r9`, `versionCode=99`이고, `d-native/bin/DCore`와 관리 앱 SHA-256은 [바이너리 핀](../../../packaging/binary-pins.json)에 기록합니다.

`[service.3]`의 `dp-climate`는 `dp-manager/climate.sh` 트램펄린에서 `bin/DCore climate supervise`를 시작한다. 같은 부팅에서 워커가 두 차례 실패하면 `dcrash.climate` 및 `sys.danpung.d.climate=off`가 남아 구 Java(`LEGACY_JAVA`) 폴백 없이 **Fail-Closed**로 공조 레일을 안전 차단하고 순정 세션을 보호한다. 정상 경로에서는 `DCore`가 `DCL1`·`DCB1` 요청과 응답을 중재하고, 독립 `DClimateBinder`가 OEM Binder 읽기·쓰기(`USM` 및 `BCM+VR` 이중 시트 백엔드 포함)를 담당한다. 공식 패키지는 `farmed_file_bindings`가 1부터 할당한 네 권한 XML 다음에 네 DSO를 배치한다.

| 슬롯 | 설치 파일 | 사용 이유 |
|---|---|---|
| `[file.5]` | `files/lib/<build8>/libDLanes.so` | 차선 처리를 맡은 앱의 JNI 메서드를 등록합니다. iAP2 수신 앱은 전용 세션 JNI를 사용합니다. |
| `[file.6]` | `files/lib/<build8>/libDCarPlay.so` | DiPO에 JNI 25개, iAP2에 3개를 등록하며 `DCL1`·`DCB1`과 각 프로세스의 CarPlay Micro-ABI v2를 연결합니다. |
| `[file.7]` | `files/lib/<build8>/libDAA.so` | GPM에서 JNI 메서드 26개를 등록한다. 순정 AA 수신기의 적재를 확인한 뒤 Micro-ABI v2 트램펄린에 결속한다. |
| `[file.8]` | `files/lib/<build8>/libDWireless.so` | `1.0.5-r9`의 무선 정책 브리지에 JNI 4개, 기기 삭제와 공조 프로토콜 브리지에 각각 1개를 등록한다. [Rust 무선 정책](../../../src/d-native/crates/d-wireless/src/lib.rs) |
| `[file.9]` | `libev6aac.so` | 별도 EV6 코덱 어댑터를 선택한 패키지에 추가한다. |

AA 수신기 포터는 V039 공통형·CEEV·V040의 앵커를 식별해 `DPTRMP02`와 상대 오프셋을 구성한다. 기존 32바이트 UTF-8 접두부의 원본 바이트를 유지한다. 검증 게스트는 V039 순정 링커와 Bionic으로 후보 DSO를 적재하고, JavaVM 모의 표로 등록 함수와 JNI 호출을 실행한다. AA 수신기 결속은 같은 ARM ABI의 합성 수신기에서 재생한다. [게스트 검사](../../../tools/d_native/guest.py) · [펌웨어별 구조 검사](../../../tests/porting/test_structural_aa.py)
