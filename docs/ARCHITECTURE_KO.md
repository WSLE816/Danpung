# 단풍 시스템 아키텍처

국내형 Gen5W V039·V040 헤드유닛은 Android 4.4.2 KitKat(API 19), Dalvik, ARMv7을 사용합니다. 단풍은 순정 파일 위에 읽기 전용 오버레이를 마운트합니다. 아래 표에서 [직전 공개판](changelogs/0.9.9-r5_DETAILS_KO.md)과 [현재 Native 정식판](technical/native-dex-porter.md)의 설치 방식과 복원 검증 범위를 확인할 수 있습니다.

| 구분 | `package-version` | 관리 앱 `versionCode` · DCore | 등록 조합 | 설치 방식과 기본 설정 |
|---|---|---|---|---|
| 이전 `0.9.9-r5` | `0.9.9.5` | 54 · `099r5` | V039 4개 + V040 4개 | Native 범용 설치 ZIP 하나, `official-release` 새 설치 시 S2 |
| 정식 `1.0.0-r4` | `1.0.0.4` | 59 · `100r4` | V039 4개 + V040 5개 | Native 범용 설치 ZIP 하나, `official-release` 새 설치 시 S2, `dev=off`·`log=off` |

설치 ZIP의 `BUILD_RECEIPT.json`에서 `package_variant`는 앱 복원 방식, `build_tier`는 설치 설정을 구분합니다. S0은 CarPlay 공조와 테마가 모두 꺼진 상태이고 S2는 둘 다 켜진 상태입니다. `1.0.0-r4`의 정식판과 실차 시험본은 모두 새 설치 시 S2를 요청합니다. 시험본은 개발 모드도 켭니다. Native 정식판으로 업데이트하면 기존 공조·테마 선택을 유지합니다. 앱에서 기본값 복원을 선택하면 일반 기본값 S0으로 돌아갑니다. 실제 연결에서는 유선 여부와 세션 보호 조건도 확인합니다. [관리 앱 버전](../toolchain/manager/release.json) · [DCore 빌드 표지](../tools/d_native/build.py) · [패키지 계약](../tools/package_format.py)

두 버전 모두 앱마다 참조하는 바이트코드만 포함하며 공조는 `DCore climate` 단일 서버를 사용합니다. `LEGACY_JAVA` 공조 폴백은 `0.9.7-r3`에서 제거했습니다. 런타임 표기는 이전판 `danpung-0.9.9-r5 lanes-v35`, [현재판](../src/kr-lanes/DanpungLane.java) `danpung-1.0.0-r4 lanes-v35`입니다.

[기준 펌웨어 13개 패치 대상](technical/stock-changes-evidence.md) · [변경 기록](CHANGELOG_KO.md) · [0.9.4-r5 포터 전환 기록](changelogs/0.9.4-r4_to_0.9.4-r5_KO.md) · [연구 방법론](RESEARCH_KO.md) · [설계 이력](research/EVOLUTION_AND_INSIGHTS_KO.md)

---

## 1. 플랫폼 기반과 `NEMESIS 1.17.2+` 무수정 하이브리드 LivePatch 실행 계층

[Native 복원 검증 대상](INSTALL_AND_SAFEMODE_KO.md#23-지원-차량-안내)은 V039 `001.260902` 4개(아이오닉 5·캐스퍼·투싼 하이브리드·아이오닉 6)와 V040 `001.261103` 4개(아이오닉 5·캐스퍼·투싼 하이브리드·[기아 EV6](../profiles/kia/cvev/kor/261103/profile.json))입니다. EV6는 `CVEV`·`ECOKMC` 제품명과 활성 모델 `cvev_kr`를 함께 확인합니다. EV6 V039는 미등록입니다. 각 조합의 시스템 앱은 `.apk` 안에 `classes.dex`가 없고 순정 `.odex`를 따로 쓰는 **pure-odexed Dalvik** 구조입니다. [실차 확인 범위](VERIFICATION_KO.md)

`NEMESIS 1.17.2+`의 LivePatch는 파일 삭제(whiteout)를 지원하지 않으며 기존 `/system` 파일에 대한 읽기 전용 바인드 마운트(`MS_BIND | MS_REMOUNT | MS_RDONLY`)와 신규 디렉터리 엔트리용 읽기 전용 `tmpfs` 심볼릭 링크 팜(symlink farm)으로 동작합니다.

### 시스템 앱 7개의 복원 방식

`1.0.0-r4`는 Native 한 종류로 배포합니다. [빌드 옵션](BUILD_HOSTS_KO.md#d-정식-출고)에 따라 이전 Fast·Universal 방식도 대조용으로 조립할 수 있습니다. 세 방식 모두 `id=danpung`과 LivePatch 1.3을 사용합니다. NEMESIS가 `[patch.5..11]`에 지정된 실행기로 앱을 처리합니다. 한 앱의 대조가 실패하면 다른 방식으로 재시도하지 않습니다.

| 설치 방식 | 엔진과 실행기 | 순정 입력에 적용하는 자료 |
|---|---|---|
| Fast | `engine=exec` · `bin/lp-danpung` | 등록 조합별 이진 델타 `LPD1`을 적용합니다. 중복 본문은 `LPA1`으로 참조합니다. `0.9.9-r5`의 전체 Fast는 선택자 28개·델타 41개, `1.0.0-r4`는 선택자 32개·델타 47개입니다. |
| Universal | `engine=dex` · NEMESIS Java 포터 | V039·V040 지문 팩 56파일 중 해당 세대 28파일을 `files/porter/`에서 읽습니다. 클래스·메서드 지문과 리소스 ID로 편집 대상을 찾습니다. 다른 패키지와 메서드가 겹칠 때는 NEMESIS의 체이닝 조건을 따릅니다. |
| [Native](technical/native-dex-porter.md) | `engine=exec` · `bin/lp-dex-porter` | 단풍 ARMv7 Rust 실행기가 `files/dex-native/{V039,V040}/<app>.dnp`의 세대별 `DNP1` 규칙으로 순정 ODEX를 직접 변환합니다. |

Universal과 Native는 V039 명시값 14개와 국내형 V039·V040 패턴 2개를 사용합니다. 미등록 후보는 기기에서 펌웨어·활성 모델과 순정 파일의 호환성을 검사합니다. V041 이상은 제외합니다. 차종을 한정한 기존 Fast 시험본은 NEEV V040용 7델타, NEEV 두 세대용 14델타, NEEV·AX1 두 세대용 28델타입니다. [선택자와 설치 형식](technical/profiles-package.md)

**Native 정식 설치본**은 [빌드 체인](../toolchain/chain/rebuild.py)의 `--native-release`로 조립합니다. `build_tier=official-release`이고 시험 표식이 없습니다. `--native-test`를 선택하면 `build_tier=fast-test`, `native_test=true`인 시험본을 만듭니다. 두 영수증 모두 `package_variant=native`, `dex_engine=exec`, `native_rule_count=14`, `fast_delta_count=0`입니다. [호스트 비교기](../toolchain/dex_porter/native_dex.py)는 QEMU에서 실행한 ARM 포터의 DEX를 기존 Java 포터 결과와 바이트 단위로 대조합니다. 9개 조합 × 7개 앱의 결과 63건은 `chain-receipt.json`의 `stages.package.dex_comparison`에서 확인합니다. 이 검사는 차량에서의 설치 시간이나 정차·주행 동작을 측정하지 않습니다.

[NEMESIS 1.17.4 저장소 이전](technical/native-dex-porter.md) 뒤에는 설치 후크와 서비스가 `/data/nemesis/apps`의 공식 링크를 확인합니다. 기존 디렉터리를 사용하는 차량과 같은 패키지를 사용합니다. 부팅 의존 파일의 순서와 서명, `dexopt` 출력과 입력의 대응도 확인합니다.

### 설치와 부팅 순서

1. **부팅 시 0-쓰기 활성화:** `NEMESIS 1.17.2+` 업데이트 후 1회 재부팅으로 설치된 `/system/bin/app_process` 래퍼(`wrapper=1`, `app_process.real` 선기록 보호 포함)가 Zygote 기동 직전에 `/data/nemesis/livepatch/`의 빌드 산출물을 마운트합니다. 부팅 실패 2회 연속(또는 시스템 재시작 3회 연속) 시 자동 안전 모드(`safe=1`)로 전환되어 순정 상태로 복귀합니다.
2. **공통 ARMv7 Rust 실행기와 Native의 앱 포터**
   - `bin/lp-native-porter`는 `files/native-porter/`의 기능별 지문과 조립 결과를 검사하고 현재 체인의 라이브러리 입력으로부터 별도 출력 파일을 만듭니다. `bin/lp-danpung`은 설치 전 코덱 감사(`audit-audio`), `featurexml.cfg` 처리, 수동 진단용 내부 파티션·파일 용량 조사(`storage-tree`)를 담당합니다. 각 실행기의 4 KiB `DANPUNG_LP_MANIFEST_V2` 헤더에 빌드·버전·역할과 외부 표의 경로·SHA-256을 고정합니다. `lp-danpung`은 `files/lp/manifest-dex.txt`, `lp-native-porter`는 `files/lp/manifest-native.txt`를 검증합니다. [조립 포터](../src/kr-livepatch/native-porter/src/main.rs) · [설정·감사 실행기](../src/kr-livepatch/rust/src/main.rs)
   - Native의 [`bin/lp-dex-porter`](../src/kr-livepatch/dex-porter/src/device.rs)는 `ro.build.product`에 맞는 세대의 규칙을 읽습니다. 순정 부팅 의존 파일 16개를 대조해 ODEX036에 든 DEX035의 최적화 명령을 복원합니다. 편집 대상이 모호하면 중단합니다. 변경한 DEX를 순정 KitKat `dexopt`로 최적화하고 출력 파일을 다시 읽어 검증합니다.
3. **기본 프로필의 패치 13개, 권한 XML 4개, 무선 속성 4개**
   - **`[patch.1..4]`**는 `libautoreceiver_infobank.so`, `libiap2session.so`, `libCarPlayCore.so`, `libCarPlayAudio.so` 순서입니다. 처음 세 기능은 소스에서 만든 V039 레이아웃과 코드 구간을 확인합니다. 오디오는 네 함수·호출 대상·재배치·저장 공간을 확인합니다. 검사 조건을 충족하는 입력에만 조립 결과를 적용합니다. [기능별 적용 조건](technical/native-assembly-porter.md)
   - **`[patch.5..11]`** 대상은 `HKMC_GPM`, `HKMC_DiPO`, `HKMC_Navi_ExSL`, `Iap2ServerApp`, `PhoneProjection`, `Bluetooth`, `HKMC_BtSettings`입니다. 세 방식 모두 최종 `.odex`를 `/system/app/<App>.odex`에 바인드 마운트하며 `/data/dalvik-cache`는 보존합니다.
   - **`[patch.12]` (`engine=exec`, `/system/onebin/*/featurexml.cfg`, `optional=1`):** 차종 폴더(`neev_kr`, `ax1_kr`, `nx4_kr`, `ceev_kr` 등)에 존재하는 `featurexml.cfg`에서 한국형 무선 권한 제외 3행(`wifihotspot.xml`, `androidauto_wireless.xml`, `carplay_wireless.xml`)만 `#` 주석 처리하며, 대상 행이 없거나 0바이트 파일이면 `exit 10`으로 건너뜁니다.
   - **`[patch.13]`**은 `libCarPlayUtils.so`의 내장 변환기를 확인합니다. 기아 EV6 V040을 포함한 이번 등록 조합에서는 `libev6aac.so`를 추가하지 않습니다. 별도 어댑터가 필요한 구형 스텁 프로필만 FDK·Opus 의존성을 검사하고 다섯 함수의 호출을 별도 helper로 연결하며, 이때 동적 파일 목록의 마지막 항목이 `libev6aac.so`를 추가합니다. [코덱과 포팅 조건](technical/native-audio-porter.md)
   - **`[file.1..4]` (`optional=1` 금지):** `/system/etc/permissions/`에 4개 신규 무선 권한 XML(`android.hardware.wifi.xml`, `com.hkmc.software.wifihotspot.xml`, `com.hkmc.software.connectivity.androidauto_wireless.xml`, `com.hkmc.software.connectivity.carplay_wireless.xml`)을 `tmpfs` 심볼릭 링크 팜으로 제공합니다.
   - [파일 목록](../tools/package_format.py)은 권한 XML 4개 뒤에 `0.9.9-r5`부터 DSO 4개(총 `[file.1..8]`)를 붙입니다. `0.9.8-r11`에서는 DSO 3개(총 `[file.1..7]`)였습니다. 선택형 `libev6aac.so`를 포함하면 맨 끝에 추가합니다. DSO는 `/system/lib/`의 파일명으로 식별합니다.
   - 설치 USB ZIP은 `NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json` 세 멤버만 담습니다(`outer_sources=0`). 전체 GPL/AGPL 대응 소스는 동일 버전·커밋의 단풍 공개 저장소에서 제공합니다([`NOTICE.md`](../NOTICE.md)).
   - **`[prop.1..4]`:** `persist.ium.support=carplay`, `persist.sys.iap2.wifi=t`, `persist.iap2.iden.wireless=t`, `persist.wifi.state=3`.
4. **수명주기 훅 트램펄린(`DCore hook`)과 `--update` vs `uninstall` 분리 ([`packaging/runtime/scripts/`](../packaging/runtime/scripts/preun.sh) · [`src/d-native/crates/d-core/src/hooks/`](../src/d-native/crates/d-core/src/hooks/mod.rs)):**
   - [설치·제거 스크립트](../packaging/runtime/scripts)는 `DCore hook <단계>`로 검증과 정리를 위임합니다. `pre.sh`는 조립 중인 패키지에서 `./bin/DCore`를 실행하고 `post.sh`·`preun.sh`·`postun.sh`는 설치 경로의 실행 파일을 사용합니다. [안전 모드 USB](../packaging/safemode/NEMESIS.sh)와 [순정 추출 USB](../packaging/stock-extract/NEMESIS.sh)는 `mksh`에서 실행합니다.
   - [`DCore hook pre`](../src/d-native/crates/d-core/src/hooks/pre.rs)는 펌웨어와 활성 모델 조합을 검사합니다. [포터 검사](../src/d-native/crates/d-core/src/hooks/porter.rs)는 Universal의 `files/porter-v039`·`files/porter-v040`에 있는 56파일의 SHA-256을 대조한 뒤 선택한 디렉터리를 `files/porter`로 바꿉니다. Native는 `files/dex-native/SHA256SUMS`로 실행 파일과 두 세대의 규칙 14개를 모두 확인합니다. 앱 7개 중 하나라도 다른 포터를 지정하거나 다른 방식의 자료가 섞이면 중단합니다. [펌웨어별 포터 선택](technical/neev-v040.md)
   - NEMESIS는 `post.sh` 실행 전에 `register_services()`로 `[service.0]`부터 `[service.3]`까지 차례로 `dp-usbwifi-provider`, `dp-logd`, `dp-native-health`, `dp-climate`를 등록합니다.
   - `post.sh`(`DCore hook post`): `settings.conf` 적용(Native 정식판의 새 설치 프리셋 `dev=off`·`cp_climate=on`·`cp_theme=on`·`cp_stability=on`·`log=off`, 시험 `tier=fast-test` 설치 시 개발 시험 기본값 6종 적용), 1회 `dpi216.migrated`·`keepbt0.migrated`·`cptheme1.migrated` 변환, `danpung-native/generation` 갱신, `eth0` 서브넷 충돌 조건부 조정, 구형 서비스 PID/캐시 정리 및 `dp-climate` 기동 요청.
   - `preun.sh`(`DCore hook preun`)는 업데이트와 단독 제거를 구분합니다. 업데이트 중에는 설정·로그·가드·`danpung-cpc.link{,.prev}`를 보존합니다. 단독 제거 시에는 영속 속성의 정리 목록 **46개**(공개 25개 + 은퇴 20개 + 별칭 `persist.danpung.lane.log`), 이전 버전의 별도 정리 항목 및 시스템 속성을 처리합니다. `settings.conf`, 마이그레이션 표식과 사용자 배치·프리셋은 보존하므로 다시 설치하면 저장한 설정을 읽습니다. [제거 처리](../src/d-native/crates/d-core/src/hooks/uninstall.rs)
   - `postun.sh`(`DCore hook postun`): 실제 제거 시 `sys.danpung.native.gen`과 `/data/nemesis/danpung-native/`, `danpung-storage.key`, `danpung-iap-native.*` 잔여 네이티브 상태·저장소 조사 키를 정리합니다.

---

## 2. 프로세스 토폴로지와 컴포넌트 책임

### D-네이티브 모듈

Tier A는 ARMv7 앱 프로세스 안에서 실행하는 `#![no_std]` 공유 라이브러리입니다. 동적 저장공간이 필요한 코드는 `memalign`·`free` 기반 `Fallible*` 컨테이너를 써서 실패를 반환합니다. Rust `alloc` 크레이트 의존성과 `realloc` 참조는 0건이며, 링크 검사는 도달 가능한 Rust 패닉 경로를 거부합니다. [Rust 워크스페이스](../src/d-native/Cargo.toml) · [빌드·검사기](../tools/d_native/build.py)

| 모듈 | 런타임 계약 |
|---|---|
| `libDLanes.so` | 힙·파일 디스크립터를 쓰지 않는 차선 표시 연산. 단일 차로(`lane_count==1`)까지 포함한 345,600개 조합을 검사합니다. |
| `libDCarPlay.so` | 단풍 CarPlay 내부 라이브러리([`src/d-native/crates/d-danpung-cp`](../src/d-native/crates/d-danpung-cp))와 `third_party/diplay-derived` GPL-3.0-only 표시·배경화면 번역을 결합합니다. Micro-ABI v2의 32 B `DAnchorV2`와 코드 끝 32 B 앞에 있는 `DTrampolineFooter`가 `dmb ish`로 게시 순서를 보장하며, S0/S1/S2 표시·공조·차량 상태·오디오·화면 설정(`cp_scale`·`cp_dock`·`cp_fps`·`cp_nav_db`)과 외관 설정(`setting=1`) 일관화·3채널 주/야간 동기화(`/info`, `TccCarPlay_SetNightMode`, `UpdateUIAppearance(target=0..3)`)·무손실(`tier0`) 계측(`cpdim`·`cpinfo_appear`·`cpnight_tx`·`cpappear`·`cpuisync`/`cptheme_neg`)을 수행합니다. CFLite는 `dlsym`으로 찾고 실시간 콜백은 `SeqLock` 캐시를 비차단 방식으로 읽습니다. 세션 키는 레인별 2슬롯(`KeyRing`)에 세대와 함께 보관하고 인수·세션 정리 시 0으로 덮습니다. 무선 화면 이어읽기 유예 상한은 기본 1,500 ms이며, `cp.link v2`는 28필드입니다. [ARM 진단](../src/d-native/crates/d-carplay/src/arm/link.rs) · [호스트 워커](../src/d-native/crates/d-carplay/src/link_worker.rs) |
| `libDAA.so` | `JniLocalFrameGuard`로 JNI 로컬 참조를 회수하며 `0x70..0x74` 전송과 `0x8008`·`0x8014`·`0x8015` 메시지를 처리합니다. 공조 클라이언트는 CarPlay 퓨즈(`DCarPlay.off`)와 독립적으로 `SOCK_NONBLOCK` `DCL1`에 연결합니다. |
| `libDWireless.so` (`0.9.9-r5`) | [`WirelessPolicy.java`](../src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java)를 통해 PhoneProjection·GPM·DiPO·iAP2가 [Rust 무선 정책](../src/d-native/crates/d-wireless/src/lib.rs)을 호출합니다. Android 서비스와 기기 객체는 각 앱에 두고 상태·세대·시각을 숫자로 전달합니다. DiPO는 [CarPlay 주 안내의 회전·거리·구간 진행](technical/packet-analysis.md#개발판의-carplay-주-안내-판정)도 이 라이브러리에서 판정합니다. |

Tier B `bin/DCore`는 Linux x86-64 또는 WSL2에서 빌드하는 정적 musl 멀티콜 실행 파일(`0755`, `MAX_DCORE_BYTES` `1.5 MiB`)입니다. Windows 패스트 조립에서는 검증된 기존 산출물을 재사용합니다. ARMv7 Thumb-2, `--gc-sections`, `--icf=safe`로 링크하며, `0.9.7-r3`에서 구형 런타임 `mksh` 본체 5종을 완전히 제거하고 9개 셸 트램펄린(`control.sh`·`climate.sh`·`logd.sh`·`native-health.sh`·`service.sh`·`pre/post/preun/postun.sh`)을 통해 `ctl`·`climate`·`logd`·`health`·`usbwifi`·`hook` 전 경로를 담당합니다. `0.9.7-r6`부터 `DCore climate`가 비공개 `socketpair`(`DCB1`)로 독립 `DClimateBinder`(`dp-manager/DClimateBinder.jar`)를 직접 기동·감독합니다. `prop`·`ctl`은 KitKat Bionic의 속성 트리를 읽고 길이 31자 이하인 속성명을 사용하며, 영속 속성은 값과 저장 파일을 함께 정리합니다. [DCore](../src/d-native/crates/d-core/src/main.rs)

로드 중 중단은 `loading`, 초기화 뒤 반복 종료는 `starts`·`sess_guard`로 구분합니다. 운영자는 `d-set`으로 모듈 사용 여부를 바꾸고 `d-reset`으로 퓨즈를 초기화합니다. 안전 모드 표식은 `D.off.safemode`입니다. [관리 앱과 복구](technical/manager-operations.md)

7앱 DEX에는 각 앱의 진입점에서 전이적으로 참조하는 관리 코드만 포함합니다. `dalvik_verify.py`는 DEX 네이티브 선언과 ELF의 `DPJNI01` 등록표(`RegisterNatives`)를 1:1로 대조합니다. `C-25` 회귀는 `cp_history_binding.tsv`에 지정된 ZIP 멤버나 복원 결과를 검사기에 공급합니다. [필수 변형](../tests/core/cp_history_required.txt)과 전체 실행 수는 해당 설치 ZIP의 회귀 영수증에서 확인합니다. [검증기](../toolchain/chain/dalvik_verify.py) · [결속 원장](../tests/core/cp_history_binding.tsv)

Native 정식판은 9개 프로필의 순정 복원과 설치 ZIP의 엄격 CarPlay 회귀를 검증합니다. `0.9.8-r11`은 Fast·Universal 각각 7개 프로필을 검증했습니다. 시험과 출고 모두 해당 ZIP의 `BUILD_RECEIPT.json`에서 `payload_sha256`과 커밋을 확인합니다. 커밋만 바뀌면 [영수증 검증 절차](PUBLIC_RELEASE_KO.md)를 따릅니다. 정차·주행 관찰은 시험한 설치본에 한해 기록합니다. [검증 범위](VERIFICATION_KO.md)

아래 그림은 두 버전의 공통 통신 경로입니다. NEMESIS에 등록하는 서비스는 4개입니다. `dp-climate`는 공조와 주 안내 브리지를 각각 별도 자식 프로세스로 감독합니다. `0.9.9-r5`부터 기존 `dp-native-health`에서 무선 상태 조정도 맡습니다.

```mermaid
flowchart TD
    subgraph UserApp["사용자 공간 · 무권한 앱"]
        MGR["DanpungManager.apk (kr.danpung.manager, 권한 0개)"]
    end

    subgraph RootSvc["NEMESIS 관리 루트 데몬 (uid=0)"]
        WIFI["dp-usbwifi-provider (DCore usbwifi -> provider.jar + danpung-netlink-ap)"]
        LOGD["dp-logd (DCore logd: DLogBasic + DLogDetail 상시)"]
        CLC["dp-climate (DCore climate: Fail-Closed 단일 서버)"]
        BINDER["DClimateBinder (DCore 자식 app_process · DClimateBinder.jar · 비공개 DCB1 socketpair)"]
        TBT["DTbtPrimary (DCore 자식 app_process · DTbtBinder.jar)"]
        NHEALTH["dp-native-health (DCore health)"]
        CTRL["dp-manager/control.sh -> DCore ctl (루트 브리지)"]
    end

    subgraph SysApps["시스템 UID (uid=1000) · LivePatch 오버레이 적용 앱 7종"]
        GPM["HKMC_GPM (com.google.android.projection.sink) + libautoreceiver_infobank.so"]
        DIPO["HKMC_DiPO (com.daudio.app.dipo) + libCarPlayCore.so + libCarPlayAudio.so + libCarPlayUtils.so (+ 선택 libev6aac.so)"]
        IAP2["Iap2ServerApp (com.tcc.iap2server) + libiap2session.so"]
        PP["PhoneProjection (com.daudio.app.phoneprojection)"]
        NAVI["HKMC_Navi_ExSL (com.mnsoft.navi)"]
        BT["Bluetooth (com.android.bluetooth)"]
        BTS["HKMC_BtSettings (com.android.btsettings)"]
    end

    subgraph OEMBinder["순정 OEM Binder 서비스 (system_server / automotive-service / micom)"]
        DATC["DATCService (com.hkmc.micom.datc)"]
        USM["USMService (com.hkmc.micom.usm)"]
        BCM["BCMService (com.hkmc.micom.bcm)"]
        VR["VRService (com.hkmc.vr)"]
        SYSSVC["ISystemService / IModeManager / IPgsService / IRegulationManager"]
        CLU["NavigationCluster (계기판 · HUD)"]
        AUD["AudioManager / AudioFocusManager / BTCM"]
    end

    MGR -->|"NEMESIS 루트 브리지"| CTRL
    CTRL <-->|"settings.conf · persist/sys.danpung.*"| LOGD
    WIFI <-->|"ApLease 소켓 · sys.danpung.grt.ap"| GPM
    WIFI <-->|"ApLease 소켓"| DIPO
    WIFI <-->|"ApLease 소켓"| IAP2
    WIFI <-->|"ApLease 소켓"| PP
    PP <-->|"SwitchCore · sys.danpung.cp.stopping"| DIPO
    PP <-->|"연결 선택 · SPP 재시도"| BT
    BTS -->|"DanpungProjectionDelete"| PP
    GPM <-->|"DCL1"| CLC
    DIPO <-->|"DCL1"| CLC
    CLC <-->|"비공개 DCB1 socketpair"| BINDER
    GPM <-->|"주 안내 요청과 응답"| CLC
    DIPO <-->|"주 안내 요청과 응답"| CLC
    CLC <-->|"주 안내 전용 socketpair"| TBT
    TBT -->|"updateTBTInfo"| CLU
    GPM -->|"TRAPBAR"| NAVI
    DIPO -->|"TRAPBAR"| NAVI
    GPM -->|"차선과 로컬 주 안내"| CLU
    DIPO -->|"차선과 로컬 주 안내"| CLU
    NAVI -->|"naviDataGate · updateTBTTrapInfoNew"| CLU
    BINDER <-->|"공조 읽기/쓰기 · 외기 콜백"| DATC
    BINDER <-->|"좌석 옵션/열선/통풍 직접 제어"| USM
    BINDER <-->|"뒷유리·핸들 열선·비-USM 시트 상태/사양"| BCM
    BINDER -->|"뒷유리·핸들 열선·1열 시트 명령"| VR
    BINDER -.->|"쓰기 직전 안전 입력 동기 조회"| SYSSVC
    DIPO -.->|"후방카메라 · 통화 · 조도 폴백"| SYSSVC
    GPM -.->|"속도 샘플러 · 안전 가드 · 오디오 포커스"| SYSSVC
    GPM -.->|"오디오 포커스"| AUD
    DIPO -.->|"MainAudio · BTCM SPP"| AUD
```

### 프로세스별 핵심 역할 요약

| 프로세스 / 서비스 | 실행 주체 | 단풍 오버레이 모듈 | 주요 책임 |
|---|---|---|---|
| **`HKMC_GPM`** | `uid=1000` | `kr-lanes` (AA), `kr-aanav`, `kr-usbwifi-existing`, `libDAA.so` | Android Auto 세션, `0x8006/0x8007` 원문 해석·주 안내 출력, `CarControl` 채널 13(`DanpungCarControl`/`DanpungCcProto`/`DanpungAaClimateClient` → `DAaBridge` `DCL1`, `DCarPlay.off` 퓨즈 독립), `DanpungAaSide`(DPI/Hero·캐스퍼 `SurfaceView` `1280×720` 확장 및 `1920×1080` `1.5×` 풀스크린), `DanpungAutoProjection`(자동 진입·재생·버퍼), `DanpungMediaPopup`(`media_auto_popup`), 무선 `AAC-LC` 및 `WirelessExplorer` 5 GHz 교정 |
| **`HKMC_DiPO`** | `uid=1000` | `kr-projection-owner`, `kr-cpclimate`, `kr-cptheme`, `kr-lanes`, `kr-usbwifi-existing`, `libDCarPlay.so` | CarPlay 세션 소유권과 MainAudio, TBT·차선 소비(`DanpungCpStandard.finePassage()` 양자화 잔류 회전 정리 포함), CarPlay 테마·공조(`DCoreClimateClient` `DCL1`)·표시/오디오 4종 설정(`cp_scale`·`cp_dock`·`cp_fps`·`cp_nav_db`)·외관(`setting=1`) 3채널 주/야간 동기화·S1/S2 실시간 차량 상태 자동 연동·화면 유예. 실기 OEM Binder 중계는 독립 `DClimateBinder`로 이관되었고 `DipoBinderPort`는 호스트 회귀 호환 클래스로 유지합니다. |
| **`HKMC_Navi_ExSL`** | `uid=1000` | `kr-lanes` (`DanpungLane`, `DanpungTrapBar`, `DanpungStandard`) | 순정 내비와 프로젝션 안내 간 출력 게이트(`naviDataGate`), `kr.danpung.action.TRAPBAR` 수신 및 `NaviTbtTrapInfo` 인덱스 11 옆 막대 임대·순정 경고 양보·복원 |
| **`Iap2ServerApp`** | `uid=1000` | `kr-lanes` (훅), `kr-usbwifi-existing`, `libiap2session.so` 어셈블리 기능 | iAP2 컴포넌트 정보(`getComponentInfo`), CarPlay 테마 게이트(`DanpungThemeGate` 20초 보호), 외부 AP 리스 소비 |
| **`PhoneProjection`** | `uid=1000` | `kr-usbwifi-existing` (`SwitchCore`, `HolderTable`, `DanpungPendingSwitch`) | 유·무선 프로젝션 기기 선택 세대 관리, `AA ↔ CP` 전환 중 `sys.danpung.cp.stopping` 장벽 유예, 신규 페어링 iPhone 1회(90초) AA → CarPlay 자동 전환(`SwitchCore.freshTakeover`), SPP 재시도 스케줄링, 외부 AP 모드/키 공급 |
| **`Bluetooth`** | `uid=1000` | `kr-bluetooth` (smali 훅) | 대칭 듀얼폰 간섭 차단(`AA`/`CP` 활성 중 타 기기 자동 연결·`0x834` 취소 방지, 신규 본딩 예외, `hX.eQ()` AA RFCOMM 재수신, `0xb8a` HFP 정리) |
| **`HKMC_BtSettings`** | `uid=1000` | `kr-btsettings-menu`, `kr-projection-delete` | 한국형 무선 프로젝션 설정 메뉴 진입점, 페어링 기기 삭제 시 활성 프로젝션 선종료 순서 보장 |
| **`dp-usbwifi-provider`** | `uid=0` (`DCore usbwifi` → `app_process`) | `[service.0]`, `service.sh` → `src/dp-usbwifi` + `danpung-netlink-ap` | 3-Class USB Wi-Fi 판별(`builtin` / `usb-wlan0` / 외부 `hostapd` + nl80211 커널 증명), `sys.danpung.grt.ap` 발견 게시, `ApLease` 소켓 서버 |
| **`dp-logd`** | `uid=0` | `[service.1]`, `logd.sh` → `DCore logd` | M8 커널 로그 수집, 기록 중 기본(`DLogBasic`)·상세(`DLogDetail`, `hostapd`/`wpa_supplicant` 버킷 분리·`_` 구분 MAC 마스킹) 이중 필터와 `climprobe v=1`·`climbridge v=1` 상시 순환 저장 |
| **`dp-native-health`** | `uid=0` | `[service.2]`, `native-health.sh` → `DCore health` | 일반 기록 설정과 독립적으로 JNI·로더·iAP2 상태와 크래시 퓨즈 감시 |
| **`dp-climate`** | `uid=0` | `[service.3]`, `climate.sh` → `DCore climate` | AA·CarPlay 공유 Fail-Closed 단일 공조 서버. `DCL1` 요청(`WrapperInit` 계보 인증 포함), `DClimateBinder` 비공개 `socketpair`(`DCB1`) 직접 기동·감독, `WrapperMonitor` 일시 타임아웃 내성, 콜드부트 `backend=none` 디바운스 재탐색, `USM`·`BCM+VR` 이중 시트 백엔드 관리 |
| **`DClimateBinder`** | `uid=0` (`DCore` 자식 `app_process`) | `src/dp-climate-binder` → `dp-manager/DClimateBinder.jar` | `DCore climate`가 루트 소유권·권한 검증 후 상속 FD(비공개 `DCB1` `socketpair`)로 기동하는 독립 AA+CP 공용 OEM Binder 브리지(`MethodId` 46개, `DATC`/`USM`/`BCM`/`VR`/안전 입력 중계, `climbridge v=1`, `HKMC_DiPO` 프로세스 의존성 제거) |
| **`DanpungManager`** | 일반 앱(무권한) | `toolchain/manager/app` + `dp-manager/control.sh` → `DCore ctl` | 일반 사용자 7개 탭 UI(내부 시나리오 탭 별도), `control.sh` 트램펄린을 통한 `DCore ctl` 루트 브리지 호출, LivePatch 무결성(`.odex`/`.apk` 동거 패키지 감지 포함)·안전 모드 전환·USB 분리 로그 내보내기 |

---

## 3. 프로세스 간 통신(IPC) 채널과 보안 경계

단풍은 프로세스 간 결합을 최소화하고, 모든 크로스-프로세스 경계에서 **커널 신원 증명(`SO_PEERCRED`)**, **비공개 상속 `socketpair`**, 또는 **단조 시각·PID·세대 기반 영수증**을 검증합니다.

### 3.1 `DCore` 단일 공조 서버 + 독립 `DClimateBinder` (`DCL1` · `DCB1` · Fail-Closed & 이중 시트 백엔드)

`0.9.7-r3`에서 `LEGACY_JAVA`(`DCC4` Java 로컬 소켓 폴백)를 완전히 제거해 **`DCore climate`([`src/d-native/crates/d-core/src/climate/server.rs`](../src/d-native/crates/d-core/src/climate/server.rs)) 단일 공조 서버 Fail-Closed 구조**로 일원화한 데 이어, **`0.9.7-r6`에서는 OEM Binder 중계를 독립 프로세스 `DClimateBinder`([`src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java`](../src/dp-climate-binder/kr/danpung/dclimate/DClimateBinderMain.java) → `dp-manager/DClimateBinder.jar`)로 분리**해 `HKMC_DiPO` 프로세스 의존성과 중복 `DipoBinderPort` 기동을 제거하고 Android Auto 공조(`DAaBridge`)를 CarPlay 퓨즈(`DCarPlay.off`)에서 독립시켰습니다. [와이어 규약](../src/d-native/crates/d-climate-wire/src/codec.rs) · [피어 계보 인증](../src/d-native/crates/d-core/src/climate/identity.rs) · [권한 판정](../src/kr-cpclimate/java/kr/danpung/cpc/ClimateAuthority.java)

- **IPC 채널 및 구성 요소:**
  - **`DCL1` (`\0kr.danpung.d.climate.v2`):** GPM의 Android Auto 공조 클라이언트([`DanpungAaClimateClient.java`](../src/kr-lanes/DanpungAaClimateClient.java) → `DAaBridge` JNI ↔ `libDAA.so`, `DCarPlay.off` 퓨즈 독립)와 DiPO의 CarPlay 공조 클라이언트([`DCoreClimateClient.java`](../src/kr-cpclimate/java/kr/danpung/cpc/DCoreClimateClient.java) → `DCarPlayBridge` JNI ↔ `libDCarPlay.so`)가 비차단(`SOCK_NONBLOCK`) 프레임으로 공조 스냅숏 구독·조작 요청을 교환합니다.
  - **비공개 `DCB1` `socketpair` (`DCore climate` ↔ `DClimateBinder`):** `DCore climate`가 `dp-manager/` 디렉터리와 `DClimateBinder.jar`의 루트 소유권·비그룹/타인쓰기 권한(`uid==0`, `mode & 0o022 == 0`)을 검증한 뒤 비공개 `UnixStream::pair()`를 FD 0/1로 상속해 `app_process --nice-name=DClimateBinder kr.danpung.dclimate.DClimateBinderMain`을 직접 기동·감독합니다(`PR_SET_PDEATHSIG=SIGKILL` 적용). `DClimateBinder`가 `MethodId` 46개의 OEM Binder 호출과 `DATC`/`BCM` 리스너 이벤트를 중계하며(`DCB1 HELLO` `abi_ok_mask u64` 16 B 본문으로 지원 메서드 비트 보고), 브리지 수명주기를 `climbridge v=1`로 기록합니다. 기존 [`DipoBinderPort.java`](../src/kr-cpclimate/java/kr/danpung/cpc/DipoBinderPort.java)는 호스트 회귀 시험 호환 클래스로 유지됩니다.
- **상호 신원 검증, `WrapperInit` 계보 인증 및 Fail-Closed 경계:**
  - `DCore climate`는 `DCL1` 피어에 대해 커널 `SO_PEERCRED`로 `uid`/`pid`와 `/proc/<pid>/cmdline`·`packages.list` 소유권을 검증하고, 일반 `zygote` 부모 외에도 Android `WrapperInit`(`wrap.com.daudio.app.dipo` 등 외부 오디오 래퍼 동거) 계보를 인증한 뒤 역할별(`CallerRole`) `HELLO` 핸드셰이크를 완료한 피어만 허용합니다.
  - `WrapperMonitor`는 `nemesis livepatch status`의 일시 타임아웃·불완전 출력 시 직전 판정을 유지하는 내성을 갖추며, 명시적 비활성(`wrapper=0` 또는 `safe=1`)이나 킬스위치(`D.off`, `D.off.safemode`, `DCore.off`, `DClimate.off`) 감지 시 `DClimateBinder`를 퇴역시키고 `sys.danpung.d.climate=off`로 **Fail-Closed**합니다.
  - 쓰기 직전 `DrivingSafetyGate`와 `DClimateBinder`가 후방카메라·기어·속도·통화·포그라운드 등 안전 입력을 동기 확인하며, 미수신·오류 시 쓰기를 차단합니다.
- **이중 시트 백엔드(`USM` + `BCM+VR`), 콜드부트 재탐색 및 `climprobe v=1`:**
  - `USMService` 좌석 옵션이 하나라도 유효(또는 미판독)하면 기존 **`USM` 시트 백엔드**를 사용합니다.
  - 캐스퍼(`ax1_kr`) 등 `USM` 좌석 사양이 모두 `0` 이하인 차량에서는 `BCM` 사양·상태 및 `VR` 사양을 근거로 **`BCM+VR` 백엔드**를 선택합니다(1열은 `VR` 단수 명령을 먼저 보낸 뒤 되읽기가 유효한 다른 값이면 `BCM` 4좌석 요청을 1회만 폴백 송신하고, 2열은 `BCM` 요청을 사용).
  - 콜드부트 시점에 OEM 서비스 미기동으로 `backend=none`이 관측되면 디바운스 재탐색으로 시트 백엔드를 복구합니다.
  - **`climprobe v=1`**은 `d_climate.probe`(`0600` 원자 교체)와 `DanpungClimate` 로그에 원시 `USM`/`BCM`/`VR` 값, 선택된 백엔드, `caps`, 마지막 시트 쓰기(`last_wr`, `fb`)를 남기며, **`climbridge v=1`**은 `DCore`·`DClimateBinder` 양측의 기동·핸드셰이크·재시도 상태를 기록합니다.
- **`DCL1` 공조 상태·능력 26워드 스냅숏 (`d_climate_wire::dcc4::word`, Little-Endian 8B 헤더 + 페이로드):**
  - 요청 오퍼레이션(`op: 0..32`, 직접 제어 `ops 20..32`은 `(cur << 8) | goal` 패킹)에 대해 `DCore climate`가 유지·전달하는 26워드(`i32[26]`) 공조 스냅숏 의미는 다음과 같습니다.

| 워드 인덱스 | 상수명 | 의미 및 값 범위 |
|---:|---|---|
| `0` | `STATUS` | `0=OK`, `1=일부/대기`, `2=상태 변동(stale)`, `3=불가(word 1에 WHY_* 1..11 기록)` |
| `1`, `8` | `TEMP_HALF_C`, `PASSENGER_TEMP_HALF_C` | 운전석·동승석 설정 온도 × 2 (`0.5 °C` 단위; 한국형 신형 `33..55` = `16.5..27.5 °C`, 미수신 `-1`) |
| `2` | `FAN` | 풍량 단계 `0..8` (`0`=꺼짐) |
| `3..6` | `DRIVER_HEAT`..`REAR_RIGHT_HEAT` | 4좌석 열선 단계 `0..3` (통풍 활성 시 `0`, 미지원 `-1`) |
| `7` | `CAN_WRITE` | 쓰기 모드: `0=LOCKED`(후방카메라·통화·백그라운드·해외 주행), `1=ALL_CONTROLS`(P단·정차), `2=COMFORT_ONLY`(국내 주행, `MOVING_OPS=0x1fffffffeL`) |
| `9..16` | `AC`, `AUTO`, `FRONT_DEFROST`, `RECIRCULATION`, `VENT_MODE`, `SYNC`, `DRIVER_ONLY`, `REAR_DEFROST` | 공조 토글·모드 스냅숏 (`RECIRCULATION`: `1=내기 / 0=외기`, `VENT_MODE`: `0/1/2/3/4/10`) |
| `17` | `OPERABLE` | 비트마스크: `bit 13..19` 현재 상태에서 조작 가능한 추가 항목, `bit 30` (`NEW_TEMP_BIT`) 한국형 `16.5..27.5 °C` 플래그 |
| `18..21` | `DRIVER_VENT`..`REAR_RIGHT_VENT` | 4좌석 통풍 단계 `0..3` (2단 좌석 `0..2`, 열선 활성 시 `0`, 미지원 `-1`) |
| `22` | `AMBIENT_HALF_C` | 차량 외기 온도 × 2 (`0.5 °C` 단위; 미수신/오류 `-9999`) |
| `23` | `SEAT_CAPS` | 16비트 좌석 능력 마스크 (`bits 0..3` 통풍 지원, `4..7` 3단 통풍, `8..11` 열선 지원, `12..15` 3단 열선) |
| `24`, `25` | `STEER_HEAT`, `STEER_MAX` | 핸들 열선 단계 (`0..STEER_MAX`, 미장착/미상 `-1`) 및 차량 지원 최대 단계 (`0`=미장착, `1`=1단, `2`=2단) |

- **마감 시간 및 소켓 수명:** `DCB1` 브리지 호출 마감 `500 ms`(호출자 `600 ms`), 연속 쓰기 병합 보류 `80 ms`, 적응형 확인 폴링 `60/60/80/120/200 ms`를 적용하며, 네이티브 `UnixStream`/FD가 프로세스 수명과 함께 안전하게 회수되어 KitKat Java `LocalSocketImpl.accept()` FD 누수 경로를 원천 배제합니다.

### 3.2 `ApLease` 외부 USB Wi-Fi 리스 (`dp-usbwifi-provider` → 4개 시스템 앱)

- **발견 프로퍼티 (`sys.danpung.grt.ap`):** `"1;<status>;<epoch>;<generation>;<expires>"` (`<= 91 B`). **SSID·PSK·BSSID·IP·기기 식별자를 절대 담지 않습니다.**
- **소켓 (`kr.danpung.grt.usbwifi.v1`, `MAGIC=0x4c475731`, `VERSION=1`):** 클라이언트가 `[MAGIC][VERSION][role: 0..4]`를 보내면 서버가 `SO_PEERCRED`로 `role=0 → uid==0`, `role=1..4 → uid==1000` 및 정확한 프로세스명(`GPM`, `PhoneProjection`, `Iap2ServerApp`, `DiPO`)을 검증한 뒤에만 메모리 내 `ApLease`(인터페이스·SSID·PSK·BSSID·IPv4/prefix·주파수·채널·`security=2`)를 반환합니다.
- **안정화·수명 규칙 ([`ProviderCore.java`](../src/dp-usbwifi/kr/danpung/grt/ProviderCore.java)):**
  - `BuiltinGate`: 내장 Wi-Fi 또는 순정 관리 USB `wlan0`(`BUILTIN_YES`)이 1회라도 감지되면 즉시 `BUILTIN_PRESENT`로 양보하며, 외부 AP 탐색은 `BUILTIN_NO`가 **최소 3표본 · 5,000 ms 이상** 연속 유지된 뒤에만 시작됩니다.
  - 후보 안정화: 동일 후보(`iface`, `ssid`, `psk`, `bssid`, `ipv4`, `channel`, `identity`)가 `1,000 ms` 이상 유지되어야 `TRANSITION → READY`로 승격되며, 리스 유효 기간은 **`3,000 ms`** (`MAX_LEASE_MS`)로 갱신되지 않으면 자동 만료됩니다.
  - 인터페이스 허용목록: `(?:rtwlan|wlan|ap|uap|softap|ra|ath)[0-9]{1,3}`만 허용해 `eth0`/`rmnet*` 및 MAC이 포함된 `wlx*`를 원천 거부합니다.

### 3.3 프로퍼티 버스 · 브로드캐스트 · 영속 설정

| 채널 | 소유자 / 소비자 | 역할 및 설계 규칙 |
|---|---|---|
| **`sys.danpung.main`** | `GPM`, `DiPO` ([`DanpungMainOwner.java`](../src/kr-lanes/DanpungMainOwner.java)) | 주 TBT 실제 쓰기 영수증 `1;<role>;<pid>;<serial>;<now>;<active>` (`<= 90 B`). `updateTBTInfo()` 성공 직후에만 기록하며, 타 프로세스의 유효 영수증을 확인한 이전 소유자는 로컬 `RETIRED[role]=true`로 영구 은퇴해 뒤늦은 종료가 새 세션을 지우지 못하게 함 |
| **`kr.danpung.action.TRAPBAR`** | `GPM`/`DiPO` → `HKMC_Navi_ExSL` ([`DanpungTrapBar.java`](../src/kr-lanes/DanpungTrapBar.java)) | `android.permission.WRITE_SECURE_SETTINGS` + `FLAG_RECEIVER_REGISTERED_ONLY` 명시적 패키지 브로드캐스트(`v=1`, `path=1` 또는 `path=2`, `bar=0..100`). `1,000 ms` 갱신 · `3,500 ms` 임대 만료 · `600,000 ms` 상한 |
| **`sys.danpung.cp.stopping`** | `DiPO` → `PhoneProjection` | `DipoService.bQ()`(`TccCarPlay_Stop()`) 실행 구간 `"1"` 게시 → `DanpungPendingSwitch`가 무선 AA `what=0`을 `250 ms × 최대 3회(750 ms)` 유예 |
| **`sys.danpung.hub`** (`0.9.9-r5`) | [`dp-native-health` 감독자](../src/d-native/crates/d-core/src/service.rs)와 무선 앱 4개 | 앱은 [`danpung.hub.v1` 소켓](../src/d-native/crates/d-common/src/hub.rs)으로 역할별 상태를 32바이트로 보냅니다. [DCore](../src/d-native/crates/d-core/src/hub.rs)가 발신 프로세스와 세대·시각을 검증해 선택 상태를 게시합니다. 기기 연결과 차량 명령 실행은 각 앱이 담당합니다. |
| **시스템 속성** | 런타임 앱·서비스 → 관리 앱 | `sys.danpung.main`·`sys.danpung.cp.stopping` 등을 [제거 처리 목록](../src/d-native/crates/d-core/src/hooks/uninstall.rs)에 따라 정리합니다. `cp.link.*`·`cp.link.prev.*` 단절 요약은 DiPO 파일에 저장하며 단풍을 제거할 때 삭제합니다. |
| **`settings.conf` 및 영속 속성** | `DCore ctl` ↔ 시스템 앱 | 공개 설정 25개(`aa_stock_lanes`·`cp_stability`·`cp_scale`·`cp_dock`·`cp_fps`·`cp_nav_db` 포함), 은퇴 20개(`always_lanes`, `cp_vehicle`, `detail_log` 포함), 호환 별칭 `persist.danpung.lane.log` 포함 정리 대상 46개입니다. `log=off`·`cp_climate=on`·`cp_theme=on`·`cp_stability=on`이 Native 정식판의 새 설치 설정입니다. 기본값 복원 시에는 공조와 테마를 모두 끕니다. Bionic 속성명은 31자 이하만 허용하며 길이를 초과하는 옛 이름은 저장 파일만 정리합니다. [설정 사전](technical/settings-reference.md) |

---

## 4. 종단 간 핵심 데이터플로우 파이프라인

### 4.1 파이프라인 A: 무선 발견 → `AA ↔ CP` 단일 패스 전환 → `MainAudio` 자동 재생

`1.0.0-r4`에서는 [무선 AP 구독과 연결](technical/connection-establishment.md), [전환과 재선택](technical/connection-handover.md) 조건을 `libDWireless.so`가 판정합니다. PhoneProjection이 선택과 전환을 진행하고 GPM·DiPO는 각 세션과 화면·오디오를, iAP2는 Wi-Fi 정보 송신을 담당합니다.

```mermaid
sequenceDiagram
    participant User as 운전자 / PhoneProjection
    participant BT as Bluetooth (BTCM)
    participant DiPO as HKMC_DiPO (ProjectionOwner)
    participant GPM as HKMC_GPM (WirelessExplorer/AutoProj)
    participant AP as dp-usbwifi-provider

    User->>DiPO: 무선 CP 활성 중 AA 기기 선택 (SwitchCore 세대 갱신)
    DiPO->>DiPO: TccCarPlay_DisconnectCarPlay() 호출
    alt Bonjour 제어 ID 미초기화 (0x11 NOT_INITIALIZED)
        DiPO->>DiPO: stopDipoFallback() -> DipoService.b(0x1c, 0L)
        DiPO->>DiPO: synchronized bQ(): sys.danpung.cp.stopping="1"
        DiPO->>DiPO: TccCarPlay_Stop() 실행
        User->>User: beforeMessage(): stopping=="1" -> AA what=0 250ms 유예 (최대 3회)
        DiPO-->>User: 실제 onSessionFinalized(1) -> status=4, stopping="0"
    end
    User->>BT: bt.android-spp-prepare (hX.eQ 재수신 · 0xb8a HFP 정리)
    User->>GPM: connectPP(AA) (status<=2 중복 initSession 생략)
    AP-->>GPM: (외부 AP 시) ApLease 실제 주파수/채널/SSID/PSK 주입
    GPM->>GPM: WirelessExplorer 정방향 Major/Minor + 5GHz 채널 응답
    GPM->>GPM: setGpmStatus(6 CONNECTED) + 무선 AAC-LC (ch 20,21) & 버퍼(24/36)
    GPM->>GPM: +350ms 안전 가드 통과 -> startMainActivity()
    GPM->>GPM: +1600ms isMediaPlaying()==false & (requestAudioFocus==1 || hasAudioFocus) -> 0x7e Play
```

- **무선 CarPlay `re-attach` 보호:** 직전 세션이 남은 상태에서 iPhone SPP가 올라오면 `Bridge.onSppUp()`이 5초 보호창(`btAttachPending`)을 설정해 이전 `comp=4`의 늦은 `disconnected(4)`가 새 `Bridge.sSession=true`를 지우지 못하게 막고, `TxListener.connected(4)` 시 라이브 SPP가 확인되면 `sSession=true`를 자가 복구합니다.
- **신규 페어링 AA → CarPlay 자동 전환 (`SwitchCore.freshTakeover`):** 무선 Android Auto가 활성인 상태에서 새로 페어링(`BOND_BONDING → BOND_BONDED`)된 iPhone이 연결 상태 `3`에 도달하면 1회(90초, `FRESH_BOND_MS=90,000 ms`) 자동 인계로 기존 AA를 정상 종료하고 CarPlay로 전환합니다. Bluetooth 본딩 예외 처리와 `DiPO` 상태 통지가 `ACTION_BOND_STATE_CHANGED`보다 먼저 도착하는 역순 경합(`FRESH_ORDER_MS=10,000 ms` 보류·매칭)도 함께 처리합니다.
- **CarPlay 자동 재생 (`AutoCarPlay`):** 안전 가드(후방카메라·통화·화면 꺼짐·종료 중 `isTearingDown()`)를 통과하고 이미 재생 중이 아닐 때, 오디오 소유권(`getMainAudio()`)이 차량(`2`)에 머물러 있으면 `unborrowMainAudioAll()` + `changeModeUntakeMainAudio()`로 CarPlay `MainAudio(1)`을 선점한 뒤 명시적 HID `CarPlayConsumer.Play`(`k(true)`)를 1회 송신합니다(최대 1회 재시도).

### 4.2 파이프라인 B: AA/CP 길안내 → `DanpungMainOwner` → 계기판 · HUD · AR 옆 막대

등록 조합의 주 안내는 두 버전 모두 [`DCore climate`의 주 안내 작업자](../src/d-native/crates/d-core/src/climate/primary.rs)를 거쳐 [`DTbtPrimary`](../src/dp-tbt-binder/kr/danpung/dtbt/PrimaryOutput.java)가 출력합니다. 그림에는 정상 응답을 받은 흐름을 표시합니다. 요청을 보내기 전에 브리지가 준비되지 않으면 앱이 로컬 경로를 쓸 수 있습니다. 전송 뒤 응답이 불명확하면 같은 안내를 반복 전송하지 않습니다. `0.9.9-r5`부터 대기 중 전원 세대가 바뀌면 브리지에 넘기기 전의 이전 요청을 거부합니다. [주 안내 브리지 준비와 응답 처리](technical/packet-analysis.md#개발판의-주-안내-브리지-준비와-지연-판독)

**AA 순정 차선 안내**(`aa_stock_lanes`, 기본 꺼짐)는 [순정 차선과 구간 거리](technical/guidance-rendering.md#stock-lanes)를 하단에 표시합니다. 순정 내비가 계기판에 직접 전송하고, GPM은 표시 가능 여부만 받아 실제 AA 추천이 없을 때 양보합니다. [공유 속성 기록과 중계](../src/kr-lanes/DanpungLaneOffer.java)는 UID를 고정하지 않고 직접 기록 후 재조회 결과와 제한된 방송을 사용합니다. 안내가 없을 때는 순정 나침반을 유지합니다.

```mermaid
sequenceDiagram
    participant Phone as 스마트폰 내비 앱
    participant Native as libautoreceiver_infobank.so (transport.S)
    participant GPM as HKMC_GPM (DanpungNav/Bridge/Standard)
    participant Iap2 as Iap2ServerApp (libiap2session.so)
    participant DiPO as HKMC_DiPO (CpStandard/CpLaneSet)
    participant Navi as HKMC_Navi_ExSL (naviDataGate/TrapBar)
    participant Tbt as DCore climate / DTbtPrimary
    participant Clu as NavigationCluster (계기판 · HUD)

    Phone->>Native: AA 0x8006 STATE / 0x8007 POSITION
    Native->>GPM: BEGIN -> CHUNK(<=256B) -> COMMIT(CRC32, <=16KiB) -> END
    GPM->>GPM: DanpungNav 스텝·차선·방향별 추천 및 거리 귀속 판정
    GPM->>GPM: DanpungStandard 근접 창(350m / 속도 연동) + 주 막대(10..90) + 라벨 반올림
    GPM->>Tbt: AA 주 안내
    Tbt->>Clu: updateTBTInfo()
    Tbt-->>GPM: 성공 응답
    GPM->>Clu: updateLaneInfo(81B 프레임)
    GPM->>GPM: DanpungMainOwner.sent(AA) -> sys.danpung.main 기록
    GPM->>Navi: TRAPBAR 브로드캐스트 (trapBar 10..100, 1s 갱신)
    Navi->>Navi: 순정 단속 경고(bar!=0) 여부 검사 -> 양보 또는 인덱스 11 합성
    Navi->>Clu: updateTBTTrapInfoNew(22 int 레코드)

    Note over Phone,DiPO: CarPlay 경로 (0x5201 경로 · 0x5202 회전 · 0x5204 차선 세트)
    Phone->>Iap2: iAP2 RouteGuidance (libiap2session.so iap2-session / danpung.iap2_theme_climate_pair_r5 TLV 검사)
    Iap2->>DiPO: Iap2NotiMsg 전달
    DiPO->>DiPO: 현재 회전 직접 거리 또는 동일 세션·회전 구간 기반 거리 계산
    DiPO->>DiPO: 현재 회전 거리와 근접 막대에 동일 값 적용 · 차선 각도 합집합
    DiPO->>Tbt: CarPlay 주 안내
    Tbt->>Clu: updateTBTInfo()
    Tbt-->>DiPO: 성공 응답
    DiPO->>Clu: updateLaneInfo()
    DiPO->>DiPO: DanpungMainOwner.sent(CP) (이전 AA 소유자 자동 은퇴)
```

- **표시 소유권 분리 및 양자화 잔류 회전 정리 (`cp39`):** 주 회전 화살표(`sys.danpung.main`), 작은 차선 띠(`DanpungGuide`/`naviDataGate`), 옆 AR 거리 막대(`DanpungTrapBar`), 앞유리 HUD 거리(`DanpungStandard.rawDistance()`/`rawUnit()` 원문 복원)는 서로 다른 생명주기를 갖습니다. 한 경로의 늦은 종료 콜백이 다른 활성 프로젝션의 주 화살표나 차선 띠를 지우지 못하도록 각 경계에서 소유권을 별도로 확인하며, CarPlay 경로 총거리 반올림 보류 직후 정밀 거리가 도착하는 3패킷 시퀀스(`3154 → 3100 → 3090` 등)에서는 `DanpungCpStandard.finePassage()`가 지난 회전 안내를 즉시 소거합니다.

### 4.3 파이프라인 C: AA `CarControl` (`Hero`) & CarPlay 공조 양방향 왕복

```mermaid
sequenceDiagram
    participant Client as AA CarControl 또는 CarPlay
    participant Core as DCore climate
    participant Binder as DClimateBinder (DCB1 socketpair)
    participant OEM as OEM Binder
    Client->>Core: DCL1 공조 상태·능력 요청
    Binder-->>Core: DCB1 상태 및 외기·좌석 콜백
    Core-->>Client: 확인된 상태·능력
    Client->>Core: DCL1 조작 요청
    Core->>Binder: DCB1 안전 입력 조회 및 조건부 쓰기
    Binder->>OEM: 쓰기 직전 안전 입력 동기 확인
    alt 확인 성공 및 조작 허용
        Binder->>OEM: 해당 순정 서비스 호출
        Binder-->>Core: 호출 결과
    else 잠금 또는 조회 실패
        Binder-->>Core: 거부
    end
    Core-->>Client: 결과·갱신 상태
```

---

## 5. `DanpungManager` · `dp-logd` 운영 및 진단 서브시스템

- **공조 배치와 화면 소유권.** AA의 실제 위젯 위치는 휴대전화가 결정하며, 캐스퍼(`ax1_kr`)는 `MainActivity.az()V` 훅(`fixCompactSurfaceLayout`)으로 `SurfaceView`를 `1280×720`(`MATCH_PARENT`)으로 확장한 뒤 `aa_climate=on`에서 `1920×1080`(`16:9`, `1.5×`, `realDensity=276`) 풀스크린으로 협상합니다. 일반 모드에서는 단일 `CarPlay 공조 · 테마` 스위치가 S0(꺼짐)과 S2(켜짐)를 함께 전환하며, 개발 모드에서만 `cp_theme=off`와 `cp_climate=on`을 분리해 준비된 무선 세션의 S1 표준 외관·배경화면을 선택할 수 있습니다. 유선 연결·공조 끔·보호 조건에서는 S0(순정)으로 동작합니다. 또한 [`d-danpung-cp`](../src/d-native/crates/d-danpung-cp)와 `third_party/diplay-derived`를 통해 UI 배율(`cp_scale`), 독·상태바 위치(`cp_dock`), 최대 프레임레이트(`cp_fps`), 내비 안내음 dB 감쇄(`cp_nav_db`)와 외관 설정(`setting=1`) 일관화·차량 주/야간 3채널 동기화(`/info`, `TccCarPlay_SetNightMode`, `UpdateUIAppearance(target=0..3)`) 및 `0.9.8-r11`의 조도 초기 폴백(`IVideoSetupService`)·무손실(`tier0`) 계측(`cpdim`·`cpinfo_appear`·`cpnight_tx`·`cpappear`·`cpuisync`/`cptheme_neg`)을 지원하며, 기존 `cp_vehicle` 설정은 `0.9.7-r4`에서 은퇴해 S1/S2 활성 시 실시간 차량 상태가 자동으로 연동됩니다. AX1에서 S1/S2는 100..400 mm 범위의 물리 치수를 5 mm 단위로 조정하며 픽셀 크기와 `viewArea`는 보존합니다. 분할 화면은 `Basis::Height`를 사용하고, 전체 1920×720 패널이 1280×720으로 분할되어도 AX1로 분류하지 않습니다. [공조·테마](technical/climate-theme.md)
- **자동 테마**는 [순정 내비의 지도 모드](technical/climate-theme.md#차량-조명에-따른-테마-전환)를 사용합니다. 내비 초기화 때 `DAYNIGHT_CHANGED` 수신기를 등록하고 같은 시동에서 받은 관측값을 보관합니다. 고정 설정과 개발용 시험이 우선하며 자동 전환 시 GPM과 DiPO는 [초기 판정](../src/kr-lanes/DanpungMapTheme.java)에서 유효한 값을 사용합니다. 기록을 직접 저장할 수 없으면 PhoneProjection에 중계합니다. 수신값을 쓸 수 없으면 [공통 판정](../src/kr-lanes/DanpungProjectionNight.java)의 차량 표시 설정과 알림을 따릅니다.
- **무선 연결 안정화**(`cp_stability`, `persist.danpung.cp.stab`)는 [펌웨어·활성 모델](../src/d-native/crates/d-common/src/lib.rs)이 등록 조합(`1.0.0-r4` 9개, `0.9.9-r5` 8개)에 해당할 때 일반 모드와 개발 모드에 모두 표시됩니다. 기본은 켜짐이며 공조·테마와 독립적으로 다음 무선 CarPlay 연결부터 적용합니다. 꺼짐을 선택하면 재부팅·개발 모드 해제·업데이트 후에도 유지됩니다. 기본값 복원이나 저장한 설정 삭제 시 초기화합니다. [관리 앱 설정](USER_GUIDE_KO.md#carplay) · [설정 처리](../src/d-native/crates/d-core/src/ctl/settings/transaction.rs)
- **무권한 앱 + 검증된 루트 브리지:** [`DanpungManager.apk`](../artifacts/DanpungManager.apk)는 Android 위험 권한을 일절 선언하지 않으며, 허용된 명령 집합만 NEMESIS 루트 브리지를 통해 `bin/DCore ctl`로 전달합니다. [`dp-manager/control.sh`](../packaging/runtime/dp-manager/control.sh)도 이 실행 파일로 위임합니다.
- **M8 진단 로그.** `DCore logd`의 커널 리더가 `main`·`system` 두 링의 선두 레코드 중 `(sec, nsec)`가 가장 작은 것을 꺼내 시간순으로 병합합니다. 두 링의 `DanpungLogEpoch`를 따로 추적하고 Android `tzdata`로 현지 시각을 계산합니다. `detail_log` 설정은 `0.9.7-r3`에서 은퇴하여, 기록(`log=on` 또는 수동 기록) 중에는 `DCore logd supervise`가 기본·상세 이중 필터(`DLogBasic` + `DLogDetail`, `hostapd`/`wpa_supplicant` 속도 제한 버킷 분리 및 `_` 구분 MAC 마스킹 포함)와 `climprobe v=1`·`climbridge v=1` 등 숫자 진단을 프로세스 내에서 상시 함께 수집합니다. PCM XRUN 표본은 `/apps`, `nice 0`에서 별도로 수집합니다. [수집기](../src/d-native/crates/d-core/src/supervisor) · [필터](../src/d-native/crates/d-core/src/logd)
  - **내비게이션 링 (`navlog.txt` .. `.7`):** 세그먼트당 `16,384`행 / `2 MiB` × 8 = 최대 `16 MiB`. TBT·차선·AR·HUD 숫자 진단 줄 전용.
  - **이벤트 링 (`events.txt` .. `.3`):** 세그먼트당 `2,048`행 / `1 MiB` × 4 = 최대 `4 MiB`. 연결·전환·공조(`climprobe v=1`·`climbridge v=1` 포함)·오디오(`aaaudio`)·LivePatch 이벤트 전용.
  - **초기 이벤트 보존 (`events-first.txt`):** 부팅·세션 초반 핵심 이벤트를 최대 `256줄 · 512 KiB`까지 별도 보존해 1~2시간 연속 주행 뒤에도 초기 핸드셰이크와 전환 실패 기록이 밀려나지 않게 합니다.
  - **`1.0.0-r4` 기록 준비와 수집**은 `collect.pin` 잠금으로 조정합니다. [기록 감독자](../src/d-native/crates/d-core/src/supervisor/mod.rs)는 디스크 공간 점검과 이전 기록 정리를 마친 뒤 상태 갱신 신호(심박)를 게시합니다. [USB 수집기](../src/d-native/crates/d-core/src/ctl/collect.rs)는 같은 잠금을 얻은 뒤에만 수집 상태를 바꾸고 스냅샷을 만듭니다. 일시적 경합이나 시스템 호출 중단 시 최대 1초 동안 20 ms 간격으로 재시도합니다.
  - **USB 진단 저장**은 `DANPUNG-LOG-<번호>.zip`에 `REPORT.txt`, `sysinfo.txt`와 수집 가능한 로그를 기록하고 저장 결과를 검증합니다. 수동 기록 시 Android Auto 원본과 이동 경로·기기 정보가 포함될 수 있습니다. 원본은 외부에 공유하지 말고 [제보 방법](ISSUE_REPORT_KO.md)을 확인하세요. [USB 수집기](../src/d-native/crates/d-core/src/ctl/collect.rs) · [ZIP 작성과 검증](../src/d-native/crates/d-core/src/ctl/collect/zip.rs) · [기존 파일 트리 보관본 비교](technical/storage-inventory.md)
  - **프라이버시 & 저장 안전:** 기본 숫자 진단 로그(`DLogBasic`)는 숫자 코드·카운터 위주로 기록하며, 기록 중 상시 함께 수집되는 상세 로그(`DLogDetail`, `detail.txt`)는 알려진 MAC 주소(`:`·`-`·`_` 구분 포함)·전화번호·VIN·기기명·비밀값 패턴을 마스킹합니다. 다만 상세 로그(`detail.txt`)에는 패턴 밖의 비정형 기기명이나 AP 이름 등이 일부 평문으로 남을 수 있으므로 외부 공유 전 반드시 확인하거나 공개 공유하지 않아야 합니다. `/data` 여유 공간 `64 MiB` 미만에서는 추가 기록을 중단하고, `[USB 저장]` 시 바이트 단위 읽기 대조 검증을 통과해야만 기록을 완료 처리합니다.
- **비상 안전 모드 ([공용 안전 모드 ON](../README.md#공용-안전-모드-usb)):** 앱을 열기 어려울 때 FAT32 USB 최상위에 압축을 풀어 삽입하면 `NEMESIS.emergency`가 안전 모드를 활성화하고 재부팅합니다(이미 `safe=1`이면 무한 재부팅 방지를 위해 즉시 종료). *복구 한계:* 화면이 뜨지 않는 차는 단풍으로 되돌릴 수 없습니다.

---

## 6. 새 차종 이식 시 우선 점검 경계

1. **펌웨어·바이너리 계층**에서 [등록된 V039·V040 프로필](PORTING_KO.md)의 해당 세대 순정 파일 22개와 지문, `onebin/*/featurexml.cfg` 경로 및 제외 행을 대조합니다. 미등록 후보의 경우 [설치 전 검사](../src/d-native/crates/d-core/src/hooks/pre.rs)와 [펌웨어별 포터 검증](../src/d-native/crates/d-core/src/hooks/porter.rs)을 각각 확인합니다.
2. **OEM Binder ABI 계층:** `IDATCListener` / `IBCMListener` 지문(`CarApi.fingerprint()`), `isNewTempRange()` 유무, 좌석별 `get*SeatHeat_*Option()` 반환값(`1/2/5/6`), 우핸들(RHD) 시 `SIDE_DRIVER`/`SIDE_PASSENGER` 배치를 대조합니다.
3. **계기판·HUD 출력 계층:** [`src/kr-cluster-pattern-r2`](../src/kr-cluster-pattern-r2/kr/danpung/clupat2/Cases.java)로 대상 계기판의 화살표·추천색·`barGraphLevel` 렌더링 능력을 먼저 확인한 뒤, [연구 방법론 및 정량 실험](RESEARCH_KO.md)의 합성 입력으로 변환 결과를 비교합니다.
