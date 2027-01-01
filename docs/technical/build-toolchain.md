# 결정적 빌드 파이프라인, 툴체인 규격 및 KitKat Dalvik·ARM 바이트코드 주의사항

> 이 문서의 버전·지문 표는 당시의 설계 기록입니다. 작업을 시작할 때는 [현행 호스트별 빌드 절차](../BUILD_HOSTS_KO.md)에서 Windows 우선 경로, Linux QEMU와 macOS의 실행 범위를 확인합니다.

## 1.0.2-r1 개발판의 DEX와 네이티브 크기 확인

Native 시험 ZIP에는 차종별 완성 ODEX가 들어 있지 않다. 설치 때 [네이티브 포터](native-dex-porter.md)가 순정 ODEX와 세대별 편집 규칙으로 DEX를 만들고, Dalvik이 차량의 부트 클래스 경로에 맞춰 최적화한다. 크기를 비교할 때는 같은 순정 입력, 같은 7개 앱, 같은 KitKat 환경으로 맞춘다. ZIP 크기, DEX 길이, 최적화한 ODEX의 길이, Java 소스 줄 수를 각각 기록한다.

- [앱별 참조 검사](../../toolchain/chain/dex_closure.py)는 감사한 단풍 클래스에 한해 컴파일된 코드에 이미 들어간 비공개 정수·불리언 상수의 중복 선언을 제거한다. 바이트코드, 주석 또는 이름 문자열로 참조된 필드와 공조 버전 지문은 유지한다. `INLINE_ONLY`는 필드에만 적용한다. 순정 클래스, JNI 진입점, 생성자와 가상 호출 대상은 그대로 둔다. 마지막에 남은 필드·메서드 참조를 다시 검사한다.
- AA 공조의 초기 표시·제어 마스크는 [Rust 공조 코드](../../src/d-native/crates/d-aa/src/control/output.rs)에서 한 번에 계산한다. CarPlay의 공조 목록·초깃값·쓰기 권한표·개발용 차량 목록은 [생성기](../../toolchain/native-features/cp_catalog.py)와 [개발용 데이터 생성기](../../toolchain/native-features/cp_demo.py)가 만든다. [Rust](../../src/d-native/crates/d-carplay/src/vehicle/catalog.rs)가 libDCarPlay에 내장한 4 KiB 단위 LZ4 블록의 길이와 CRC를 확인하고 OPACK을 복원한다. [VsData](../../src/kr-cpclimate/java/kr/danpung/cpc/VsData.java)는 JNI용 배열만 할당한다. [호스트 시험](../../tests/climate/test_cp_catalog.py)에서 원문 지문과 대조하고 [ARM 시험](../../src/d-native/guest/carplay.c)에서 네 목록의 복원 길이·지문과 짧은 출력 거절을 검사한다. 쓰기 권한표는 단풍 내부에서만 쓴다.
- [네이티브 크기 비교](../../tools/native_sizes.py)는 두 설치 ZIP의 내부 패키지와 영수증을 대조하고 DCore와 JNI 라이브러리 4개의 파일·코드·적재 구간을 바이트 단위로 출력한다. 앱 수는 소스의 JNI 등록 대상 수다. 실행 중의 메모리 비용은 [관리 앱에서 직접 측정](manager-operations.md)한다.

```powershell
python -B tools/native_sizes.py previous.zip current.zip --table native-sizes.md
```

## 1.0.2-r1 개발판의 네이티브 로드 전 검사

[NativeFiles](../../src/kr-lanes/NativeFiles.java)는 라이브러리를 불러오기 전에 필요한 파일 처리만 제공한다. 부팅 식별자와 세션 기록은 256바이트까지 읽고, 잠금과 임시 파일은 각 호출자가 지정한 위치에 둔다. 단풍 라이브러리의 실행을 막아 둔 상태에서도 이 검사가 먼저 동작해야 한다. 어떤 앱에서 어떤 모듈을 허용하는지, 실패 횟수와 대기 시간을 어떻게 적용하는지는 네 브리지에서 각각 판단한다. 네 앱에서 공통으로 쓰는 파일 연산과 각 인스턴스의 경로를 분리하고, 늦게 도착한 정리 콜백은 처음 잠근 디렉터리의 기록이 해당 세션과 일치할 때만 지운다.

- DiPO는 `java-owner`, GPM·순정 내비·iAP2는 `java-lanes`에서 같은 소스를 받는다. [체인](../../toolchain/chain/rebuild.py)에서 두 컴파일 결과의 해당 클래스 지문을 비교하고 DiPO 내 중복 삽입을 금지한다.
- [호스트 생성물](../../tools/build.py)의 두 컴파일 영수증 모두 공용 파일에 의존한다. 이 파일이 바뀌면 두 결과를 다시 만들고, Bluetooth 설정 삭제용 생성물은 유지한다.
- [파일 동작 검사](../../tests/lanes/HostNativeFilesTest.java)에서 읽기 한도, 손상된 카운터, 이전 부팅, 잠금 해제와 경로 변경을 검증한다. [최종 DEX 검사](../../tests/porting/test_dex_closure.py)는 네 앱의 클래스 정의를 확인하고 PhoneProjection과 Bluetooth 두 앱에 이 클래스 참조가 들어오면 실패한다.

### ARM 실행 파일의 크기 검사

[파일별 한도](../../tools/d_native/elf.py)는 단풍의 빌드 검사에서 사용하는 수치다. 차량 또는 NEMESIS가 같은 크기에서 로드를 중단한다는 의미는 없다. 1 KiB는 1,024바이트로 계산한다.

| 파일 | 한도 | 판단 근거 |
| --- | ---: | --- |
| `libDCarPlay.so` | 244 KiB | CarPlay 화면·오디오·세션, 공조 메시지 |
| `libDLanes.so` | 96 KiB | 차선 기하·소유권, 거리 표시와 재전송 |
| `libDAA.so` | 120 KiB | AA 메시지 큐, 채널 상태, 쓰기 전 화면 확인 |
| `libDWireless.so` | 160 KiB | 기기 선택·전환, 무선 세션, 공조·주 안내 브리지, 개발용 지도 입력 |
| `bin/DCore` | 1,504 KiB | 정적 실행 파일, 진단과 USB 저장 |

1.0.5-r4에서는 DCore가 저장공간 수치를 고정소수점으로 읽는다. DCore에 할당하던 32 KiB를 무선 모듈로 옮겼다. 개별 한도의 합은 2,124 KiB이며 실제 설치하는 다섯 파일의 합은 2,096 KiB 이하다. 파일마다 허용량 안에 들어도 합계가 1바이트만 초과하면 빌드를 중단한다.

[일반 빌드](../../tools/build-d-native.py)와 [재현 빌드](../../toolchain/native-source/build_d_native.py)는 같은 크기 기준을 쓴다. 압축된 ZIP 크기와 ELF 파일 크기, 로더의 메모리 매핑, 실제 공유·상주 메모리 사용량은 각각 따로 비교해야 한다. [한도 회귀 시험](../../tests/porting/test_d_native_elf.py)

### 순정 ODEX와 설치용 DEX의 명령 길이

[Native 조립 절차](native-dex-porter.md)는 V039 네 조합과 V040 다섯 조합에서 순정 ODEX를 읽고 앱별 DEX를 대조한다. 차량에서 `dexopt`로 다시 최적화한 ODEX에는 원본 DEX와 길이가 다른 명령이 나타날 수 있다. 따라서 두 형식에서 다음 명령의 시작 위치를 각각 검사한다.

[PC 판독기](../../toolchain/chain/dalvik_verify.py)는 [Android 4.4.2의 명령 형식](https://android.googlesource.com/platform/dalvik/+/refs/tags/android-4.4.2_r1/opcode-gen/bytecode.txt)을 기준으로 16비트 단위로 읽는다. 예를 들어 `0xf0`은 세 단위, `0xf1`은 한 단위다. 두 명령을 모두 두 단위로 읽으면 총길이가 우연히 같아도 중간 피연산자를 별도 명령으로 오인할 수 있다. [회귀 검사](../../tests/porting/test_dalvik_verify.py)의 `KitKatInstructionBoundaryTest`는 각 명령 뒤의 참조 위치와 잘린 입력을 확인한다.

디버거가 원래 명령을 임시로 대체한 `0xec`는 독립 파일에서 길이를 결정할 수 없어 거부한다. PC 도구는 진단을 위해 `0xed`의 길이를 읽을 수 있다. [차량용 Rust 포터](../../src/kr-livepatch/dex-porter/src/model.rs)는 이 검증 오류 명령이 포함된 메서드의 변환을 거부한다. 명령의 길이를 읽는 것만으로 해당 앱의 실행 가능 여부나 LivePatch 적용을 확인할 수는 없다.

## 이전 빌드 체인

단풍 `0.9.7-r3`(`package-version=0.9.7.3`)의 빌드 시스템은 **차량 순정 파일 없이 PC에서 독립 검증되는 계층**과 **차종별 로컬 순정 입력 및 비공개 네이티브 소스 플랜을 결합하는 포트·패키징 계층**을 엄격히 분리합니다. 특히 [`tools/package_usb.py`](../../tools/package_usb.py)는 소스를 직접 컴파일하지 않고, 사전 검증·지문 고정된 산출물([`packaging/binary-pins.json`](../../packaging/binary-pins.json)), `files/native-porter/` 네이티브 5종 조각 지문(네이티브 `.lpd` 0개), `files/porter/` 7앱 지문 팩, 정적 ARM 실행기 2종(`lp-native-porter.tpl`·`lp-danpung.tpl`), 차종 프로필(`profile.json`)을 읽어 **`NEMESIS 1.17.4+` (`version=1.3`) 하이브리드 LivePatch** 패키지를 외부 `source/` 트리 없이 3멤버(`NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json`)로 결정적으로 조립합니다(대응 소스는 동일 버전·커밋의 공개 저장소에서 제공). 모든 명령의 작업 디렉터리는 저장소 최상위입니다.

---

## 1. 전체 9개 빌드 파이프라인과 입·출력 매트릭스

```mermaid
flowchart LR
    subgraph HostOnly["차량 순정 불필요 (PC 독립 빌드 · 검증)"]
        JCore["순수 Java 18개 -> tools/build.py -> danpung-core.jar"]
        MgrApp["kr.danpung.manager -> toolchain/manager/build.py -> unsigned/signed APK"]
        Comp["provider / pattern / climate-binder -> toolchain/components/build.py"]
        NatFeat["kr-cpclimate & kr-cptheme -> toolchain/native-features/build.py -> climate/theme.elf"]
        LpBin["Rust crates -> build-lp-danpung.py & build-native-porter.py -> lp-danpung.tpl / lp-native-porter.tpl"]
        SafeUsb["packaging/safemode/* -> tools/package_usb.py --safemode-only"]
    end

    subgraph VehiclePort["차종별 로컬 순정 입력 결합"]
        Chain["stock (V039 4종 + V040 5종) + base-deltas + 승인된 네이티브 소스 플랜 -> toolchain/chain/rebuild.py (17단계: Stage 10 dalvik-verify + Stage 11 porter-fp 포함)"]
        Managed["단풍 Java + 검토한 smali + API JAR -> toolchain/managed/build.py -> DEX035"]
        Delta["stock + DEX035/ELF32 -> tools/mkdelta.py (호스트 참고) / vehicle_port.py qualify-native"]
        UsbPkg["profile.json + files/porter/ + files/native-porter/ + binary-pins + lp-{danpung,native-porter}.tpl -> tools/package_usb.py -> Install.zip (.lpd 0개)"]
    end

    Chain --> UsbPkg
    Managed --> Delta
    NatFeat -.->|"독립 섹션·ABI 기준 대조"| Delta
    Comp --> UsbPkg
    MgrApp --> UsbPkg
    LpBin --> UsbPkg
    Delta --> UsbPkg
```

| 빌드 대상 | 빌더 스크립트 | 핵심 입력 및 도구 | 산출물 및 검증 계약 |
|---|---|---|---|
| **1. PC 핵심 정책 JAR** | [`tools/build.py`](../../tools/build.py) | 순수 Java 18개 (`kr-lanes` 4, `kr-cpclimate` 7 [`CpClimateCatalog` 포함], `kr-cptheme` 1, `kr-usbwifi-existing` 4, `dp-usbwifi` 2), JDK (`--release 8 -g:none`) | `danpung-core.jar` (정렬·고정 시각 `1980-01-01`). [`tools/check.py`](../../tools/check.py) 호스트 시험의 기반 |
| **2. 단풍 관리 앱 APK** | [`toolchain/manager/build.py`](../../toolchain/manager/build.py) | `kr.danpung.manager` Java·리소스·매니페스트, JDK 17, API 18 `android.jar`, R8/D8 `8.3.37` (`--min-api 17`), Linux AAPT2 `8.3.2-10880808` | 서명 전/후 APK (`minSdk 17`, `targetSdk 18`, `versionCode=34`, `versionName=0.9.7-r3`). `verify` 7-멤버 일치, `sign` API 17 v1 `SHA1withRSA`/`SHA1` 서명·배징·허용 권한 검사 |
| **3. USB Wi-Fi 제공자 JAR** | [`toolchain/components/build.py`](../../toolchain/components/build.py) (`provider`) | `src/dp-usbwifi/kr/**` (`kr.danpung.grt.*`), JDK 17 (`-source 7 -target 7 -g:none`), D8 `--min-api 18 --no-desugaring` | `dp-usbwifi/provider.jar` (고정 시각 `2026-11-05`, `binary-pins.json` SHA-256 `86117a44…`) |
| **4. 주차 클러스터 패턴 JAR** | [`toolchain/components/build.py`](../../toolchain/components/build.py) (`pattern`) | `src/kr-cluster-pattern-r2/kr` + 컴파일 전용 `stubs` (`--classpath` 전용, DEX 미포함), JDK 17, D8 `--min-api 18` | `dp-manager/pattern.jar` (고정 시각 `2026-11-07`, `binary-pins.json` SHA-256 `0fe98625…`) |
| **5. 공조 바인더 JAR** | [구성요소 빌더](../../toolchain/components/build.py) (`climate-binder`) | [독립 공조 브리지](../../src/dp-climate-binder) · JDK 17 · Android API 18 · D8 | `dp-manager/DClimateBinder.jar`. AP 확인은 [DCore netlink-ap](../../src/d-native/crates/d-core/src/usbwifi/netlink_ap.rs)가 담당합니다. |
| **6. 차종별 관리 DEX035** | [`toolchain/managed/build.py`](../../toolchain/managed/build.py) + [`feature.py`](../../toolchain/managed/feature.py) | 선택 Java (`lanes`/`carplay`/`peer-removal`/`wifi-client`), 검토한 smali 트리, 컴파일 전용 `--api-jar`, `smali 2.5.2 --api 18`, JDK 17, D8 `--min-api 18 --no-desugaring` | 단일 `DEX035`(`dex\n035\0`). 중복 클래스·멀티덱스·비-DEX035 시 빌드 즉시 거절 |
| **7. ARM 공조·테마 독립 ELF** | [`toolchain/native-features/build.py`](../../toolchain/native-features/build.py) | `kr-cpclimate/native/seg.S`, `kr-cptheme/native/{seg.S,item_span.rs}`, Rust `1.98.1` · `armv7a-none-eabi`, Zig `0.17.1` (`-target thumb-freestanding-eabi -mcpu=cortex_a8 -Os -fPIC`) | `climate.elf` (`.feature` `2,168 B`, `98cb3b21…`), `theme.elf` (`680 B`, `19e5ce33…`), [`reference.json`](../../toolchain/native-features/reference.json) (`0x10000` 고정 링크 비교 좌표, 직접 설치 불가) |
| **8. LivePatch 실행기 2종 & USB** | [어셈블리 포터 빌더](../../tools/build-native-porter.py) · [설정 실행기 빌더](../../tools/build-lp-danpung.py) · [USB 패키저](../../tools/package_usb.py) | [네이티브 포터 크레이트](../../src/kr-livepatch/native-porter/Cargo.toml), [설정·감사 크레이트](../../src/kr-livepatch/rust/Cargo.toml), Rust 1.98.1 및 `Cargo.lock`, armv7/i686 Linux musl, QEMU ARM | `bin/lp-native-porter`(`lp-native-porter.tpl`, `565,236 B`)는 `files/lp/manifest-native.txt`로 네이티브 5종의 조각을 검증합니다. `bin/lp-danpung`(`lp-danpung.tpl`, `530,864 B`)은 `files/lp/manifest-dex.txt`를 확인하고 `cfg featurexml`·`audit-audio`·`storage-tree`를 처리합니다. |
| **9. 종단 간 클린룸 체인** | [체인 실행기](../../toolchain/chain/rebuild.py) | V039 4종·V040 5종의 순정 입력, 관리 코드 기준 델타, 승인 네이티브 플랜, 빌드 도구와 소스 | 스텁 → 관리 DEX·[클래스 폐포](../../toolchain/chain/dex_closure.py) → Dalvik·JNI → 대상별 포터 → 네이티브 5종 → 구성요소와 관리 앱 → 패키징. [17단계와 옵션](../../toolchain/chain/README.md)에서 단계별 입력을 확인합니다. |

---

## 2. 고정 툴체인 버전과 SHA-256 지문

기준 재현 환경은 **Ubuntu 24.04 x86-64 (또는 WSL2 Ubuntu 24.04)**이며, 도구 해시는 [`toolchain/manager/release.json`](../../toolchain/manager/release.json)과 [`toolchain/linux-inputs.json`](../../toolchain/linux-inputs.json)에 고정되어 있습니다.

| 도구 / 아카이브 | 고정 버전 | 검증 SHA-256 (앞 16자리) | 용도 |
|---|---|---|---|
| **OpenJDK 17** | `17.0.20.1+1-1~24.04` | `3b84d1e08916b8dd` | Java 7 바이트코드 컴파일(`-source 7 -target 7`) 및 D8/smali 실행 |
| **Android API 18 `android.jar`** | `android-18_r03` | `81b6071e701c383c` (ZIP `166ae9cf299747a5`) | KitKat 이전 기준 SDK 부트클래스패스 |
| **R8 / D8 (`r8.jar`)** | `8.3.37` | `59753e70a74f9183` | `--min-api 17/18 --no-desugaring` 단일 `DEX035` 생성 |
| **Linux AAPT2** | `8.3.2-10880808` | `11ceee7c4306c1fa` | `DanpungManager.apk` 리소스·매니페스트 패키징 |
| **smali / baksmali / dexlib2** | `2.5.2` (`libsmali-java`) | `786c6dde` / `44f430d8` / `0c09465b` | `--api 18` smali 조립 및 클래스 단위 차분 감사 |
| **GCC 13 ARM + binutils** | `13.3.0` / `2.42` | `cc1` `5130e53f`, `as` `7e089297`, `ld.bfd` `433af8ba` | ARM 어셈블리 조립과 ELF 검사. 현행 AP 검사는 DCore에 포함 |
| **Zig** | `0.17.1` | `3581863e3cbcfd0f` | `climate.elf`, `theme.elf`, 32비트 호스트 UBSan |
| **QEMU user / Enjarify / bsdiff4 / mksh** | `8.2.2` / `1.0.3` / `1.3.1` / `59c` | Enjarify `bb3ab410` · `tools/requirements.txt` 해시 고정 | ARM 실행기 스모크, 합성 DEX JVM 실행, `LPD1` 델타, 셸 구문 검사 |

> `0.9.4-r5` 이후(당시 `0.9.5-r5` 포함)의 EV6 어댑터와 다섯 조각은 `build_ev6aac.py --verify`로 재조립합니다. 국내 V039 기본 패키지는 `libCarPlayUtils.so`의 내장 변환기를 사용하며, 승인된 스텁 프로필에서만 `libev6aac.so` 도우미를 포함합니다. [빌드 도구](../../toolchain/native-features/build_ev6aac.py) · [펌웨어별 선택 근거](stock-changes-evidence.md#55-libcarplayutilsso-내장-코덱과-ev6-변환기-선택)

### 2.1 패키지 고정 지문과 관리 앱 검증

[현행 핀](../../packaging/binary-pins.json)은 관리 앱과 Java 도우미 3종, `DCore`와 DSO 3종, D-native 소스, 실행기 템플릿 2종과 두 세대 포터 지문표를 관리합니다. [D-native 빌더](../../tools/build-d-native.py)는 Windows에서 승인된 사전 빌드를 재사용하거나 고정한 Rust 1.98.1로 새로 컴파일합니다. QEMU 시험은 Linux에서 실행합니다. 상세 실행 명령은 [OS별 절차](../BUILD_HOSTS_KO.md)에서 확인합니다.

| 고정 항목 (`packaging/binary-pins.json`) | 빌드 출처 및 재현 검증 방법 |
|---|---|
| `dp-manager/DanpungManager.apk` | [관리 앱 빌더](../../toolchain/manager/build.py)의 `verify`로 [릴리스 메타데이터](../../toolchain/manager/release.json)와 APK 지문·공개 인증서·본문 8개를 대조 |
| `dp-manager/pattern.jar` | `pattern` 구성요소. 컴파일용 스텁은 DEX에 포함하지 않음 |
| `dp-usbwifi/provider.jar` | `provider` 구성요소. `kr/danpung/grt/` 네임스페이스 확인 |
| `dp-manager/DClimateBinder.jar` | `climate-binder` 구성요소. [도우미 검증 명령](../../toolchain/README.md)으로 세 JAR의 SHA-256 대조 |
| `profiles/hyundai/neev/kor/{260902,261103}/porter-pins.json` | 각각 V039와 V040의 포터 입력과 출력 잠금 |
| `d-native/bin/DCore` · `d_native_source_sha256` | Tier B 정적 musl 멀티콜 실행기(상한 `1.5 MiB`)와 현재 D-native 빌드 입력의 지문 |
| `d-native/libDLanes.so` | Tier A `#![no_std]` 차선 처리 DSO |
| `d-native/libDCarPlay.so` | Tier A `#![no_std]` CarPlay(`d-carplay` + `d-danpung-cp` + `diplay-derived`) DSO |
| `d-native/libDAA.so` | Tier A `#![no_std]` Android Auto 수신기·`DCL1` 공조 클라이언트 DSO |
| `src/kr-livepatch/prebuilt/lp-danpung.tpl` | `tools/build-lp-danpung.py --verify`로 재현하는 설정·DEX 실행기 템플릿(`8fa9abdc8e02604e…`) |
| `src/kr-livepatch/prebuilt/native-porter/lp-native-porter.tpl` | `tools/build-native-porter.py --verify`로 재현하는 네이티브 포터 템플릿 |

---

## 3. 결정적(Deterministic) 빌드 보장 장치

단풍은 서로 다른 작업 디렉터리와 실행 시각에서도 바이트 단위로 동일한 출력을 얻기 위해 다음 5가지 규칙을 강제합니다.

1. **독립 2회 빌드 비교:** [`build-lp-danpung.py`](../../tools/build-lp-danpung.py)와 [`build-native-porter.py`](../../tools/build-native-porter.py)가 고정 Rust 도구와 `Cargo.lock`으로 서로 다른 작업 디렉터리에서 두 번 빌드해, 두 ARM ELF의 바이트가 완전히 일치해야 템플릿(`lp-danpung.tpl`·`lp-native-porter.tpl`)으로 채택합니다.
2. **ZIP 멤버 정렬 · 고정 타임스탬프 · 고정 Unix 권한:** 모든 JAR/ZIP 작성기(`build.py`, `components/build.py`, `package_format.py`)는 멤버를 사전순 정렬하고, `create_system = 3`, 권한 `0o100644`/`0o100755`, 고정 DOS 타임스탬프(`1980-01-01` / `2026-11-05` / `2026-11-07` / `2026-11-30`)를 적용합니다. `package_format.make_zip()`은 작성 직후 `read_zip()`으로 왕복 CRC 및 바이트 일치까지 검증합니다.
3. **디버그 심볼·빌드 ID 제거:** Java 컴파일은 `-g:none`, 네이티브 링크는 `--build-id=none`, `-fno-ident`, `-fno-unwind-tables`, `-fno-asynchronous-unwind-tables`, `/DISCARD/ : { *(.comment) *(.note*) }`를 적용해 호스트 경로·타임스탬프·임의 빌드 ID가 바이너리에 스며들지 않게 합니다.
4. **네이티브 ELF 섹션 위생 검사:** `native-features/build.py`의 `linked_text()`는 `.bss`/`.data`/`.got`, 동적 섹션, 미해결 기호가 하나라도 있으면 즉시 거절하고 `.feature`(RX 권한, 기준 주소 `0x10000`)만 해싱합니다. `build-lp-danpung.py`와 `build-native-porter.py`의 ELF 감사는 ELF32 리틀엔디언 ARM EABI5, `PT_DYNAMIC`/`PT_INTERP` 부재, 비실행 `PT_GNU_STACK`, 읽기 전용 `PT_LOAD` 안의 4 KiB `DANPUNG_LP_MANIFEST_V2` 슬롯 한 개를 검증합니다. 패키징 때 헤더에 역할별 외부 명세의 경로·SHA-256과 릴리스 빌드·버전을 기록합니다. 실행기는 해당 명세의 해시를 확인한 뒤 입력을 처리합니다.
5. **KitKat 셸 스크립트 정적 감사 (`package_format.check_livepatch_scripts`):** 패키지에 들어가는 모든 `.sh` 파일에 대해 LF 전용·BOM 없음, 19개 금지 명령(`printf`, `awk`, `sed`, `head`, `tail`, `wc`, `od`, `find`, `xargs`, `cut`, `tr`, `sort`, `uniq`, `expr`, `basename`, `dirname`, `busybox`, `toybox`, `md5sum`) 미사용, 히어독(`<<`/`<<<`) 0건, `/system` 쓰기 패턴 0건, `mksh -n` 문법 통과를 강제합니다.

---

## 4. KitKat Dalvik (`DEX035`) 바이트코드 및 Smali 훅 함정 (개발자 필독)

Gen5W 헤드유닛은 **Android 4.4.2 KitKat(API 19) Dalvik VM**을 실행하며, 설치 시 기기 내부의 `/system/bin/dexopt --preopt ... "v=a o=v m=y u=n"`이 전체 클래스를 검증·최적화합니다. 최신 Android(ART) 기준으로 작성한 코드나 smali 조각은 PC D8 빌드를 통과하더라도 헤드유닛 `dexopt` 단계에서 `VerifyError`로 거부되거나 체인 감사에 걸릴 수 있습니다.

### 4.1 `DEX035` 버전 35 및 Java 7 제약

- **필수 매직:** 모든 시스템 앱·도우미 DEX는 반드시 **`dex\n035\0`**(버전 35)이어야 합니다. `DEX037` 이상(default interface methods, `invoke-polymorphic`, `invoke-custom`)은 KitKat Dalvik이 로드 자체를 거부합니다.
- **빌드 강제 플래그:** `javac -source 7 -target 7 -g:none`과 `D8 --release --min-api 18 --no-desugaring`을 조합합니다. 람다 표현식, 메서드 참조, `java.util.Optional`/`Stream`, try-with-resources의 API 19+ 합성 예외(`Throwable.addSuppressed` 호환 주의)를 피하고 순수 Java 7 구문만 사용합니다.
- **컴파일 전용 스텁 분리:** `--api-jar`(예: `pattern`의 `stubs`, 차종별 `VEHICLE_API`)는 `javac -classpath`와 `D8 --classpath`에만 전달하고 프로그램 입력에 넣지 않습니다. 스텁 클래스가 최종 DEX에 섞여 들어가면 런타임에서 차량 순정 구현을 가리거나 검증 오류가 발생합니다.

### 4.2 `xor-int` · `div-long` · `rem-long` 검증기/체인 회피 규칙

실제 단풍 개발과 `0.9.3-r1`/`0.9.3-r2` 적대적 리뷰에서, API 19 Dalvik 검증기 및 체인 DEX 검증(`kr-switch-dex`, `HKMC_DiPO` 소유권 핀 감사) 환경에서 다음 옵코드들이 회귀 위험을 일으키는 패턴으로 확인되었습니다.
- **회피 대상 옵코드:** `xor-int` / `xor-int/lit8` / `xor-int/2addr`, `div-long`, `rem-long`.
- **발생 원인 예시:**
  - `boolean` 부정이나 복합 조건에서 컴파일러가 `xor-int/lit8 vX, vY, 0x1`을 방출하는 경우(예: `return !flag;` 또는 삼항 연산, `a ^ b`).
  - `long` 단조 시각 차이 계산에 나눗셈/나머지(`/ 1000L`, `% 60L`)를 넣는 경우.
- **안전 작성 패턴 (권장 vs 회피 대조):**

```java
// 회피: 컴파일러가 boolean 반전에 xor-int/lit8을 방출하거나 long 나눗셈(div-long/rem-long)을 생성
boolean unsafeCheck(boolean a, boolean b) {
    return !(a ^ b);
}

// 권장: 명시적 분기와 시프트/마스크만 사용해 KitKat Dalvik DEX035 옵코드 안전성 보장
boolean safeIsTearingDown(boolean stopping, boolean finalized) {
    if (stopping) {
        return true;
    }
    if (finalized) {
        return true;
    }
    return false;
}
```

- `SEAT_CAPS` 16비트 마스크 등 비트 필드는 `xor` 대신 시프트(`<<`, `>>>`)와 비트 AND/OR(`&`, `|`)로만 연산합니다.
- 빌드 후 `baksmali` 차분과 옵코드 스캔으로 수정 대상 클래스에 `xor-int`/`div-long`/`rem-long`이 0건인지 확인합니다.

### 4.3 Smali 훅 삽입 시 레지스터 폭(Width) 및 타입 병합(Type Merge) 함정

기존 순정 메서드 본문에 `.smali.inc` 조각을 삽입할 때 가장 빈번한 `dexopt --preopt` 실패 원인은 다음 4가지입니다.

| 함정 유형 | 실패 증상 (`dexopt --preopt`) | 안전 대응 규칙 |
|---|---|---|
| **1. 64비트(`wide`) 레지스터 쌍 오염** | `long`/`double`이 점유한 `(vN, vN+1)` 중 상위 `vN+1`을 임시 `int`/객체로 덮어써 후속 `wide` 연산에서 `VerifyError` | 삽입 전 `baksmali`에서 메서드 전체의 `wide` 생존 구간을 추적하고 `vN+1`을 절대 임시 레지스터로 재사용하지 않음 |
| **2. `.registers` 예산 및 `v0..v15` 35c 경계** | `.registers` 확장으로 매개변수 `pN`이 `v16` 이상으로 밀려 기존 4비트 `invoke-*`가 조립 실패 | `hooks.json`의 `"registers": [before, after]`로 최소한만 확장하고, 16레지스터 초과 시 낮은 레지스터 복사 또는 `invoke-*/range` 사용 |
| **3. 분기 합류점 타입 병합(`conflict`)** | 합류 라벨에서 한 경로는 `const/4 v0, 0x1`(`int`), 다른 경로는 `Object` 참조를 가져 Dalvik 검증기 실패 | `const/4 v0, 0x0`(정수 `0`/참조 `null` 겸용) 외의 값은 기존 참조 레지스터와 합류시키지 않고 비생존 레지스터만 사용 |
| **4. 순정 `body_sha256` 앵커 불일치** | 다른 펌웨어에서 메서드 본문이 달라져 잘못된 라인에 삽입 | [`managed-methods.json`](../../profiles/hyundai/neev/kor/260902/managed-methods.json) 및 `hooks.json`의 `body_sha256`·`anchor`/`split`을 100% 고정해 불일치 시 즉시 중단 |

### 4.4 `CodeVerify.cpp` `dexopt` 프리검증 통과 vs 런타임 `0xed` (`IllegalAccessError`) 함정 & `porter` 상수 규칙

실차 `Bluetooth` 크래시 부검에서 밝혀진 KitKat Dalvik의 결정적 함정은 **`dexopt --preopt`가 타 클래스의 `private` 필드 접근이나 `private` 메서드 호출을 거부하지 않고 그대로 통과시킨다**는 점입니다.

1. **원인 (`CodeVerify.cpp`):** Android 4.4.2 KitKat `CodeVerify.cpp`에서 `dexopt --preopt`(`gDvm.optimizing == true`)는 `iget`/`iput`/`sget`/`sput` 및 `invoke-direct`·`invoke-virtual`의 접근성 오류를 발견해도 디스크에 `0xed`를 기록하거나 실패하지 않고 단순히 `CLASS_ISPREVERIFIED`를 건너뛴 채 **`rc=0`으로 성공 종료**합니다. 그 결과 설치·부팅에는 전혀 이상이 없다가 실제 기기 런타임 검증(`gDvm.optimizing == false`) 시 메모리에서 해당 옵코드가 **`0xed` (`OP_THROW_VERIFICATION_ERROR`)**로 치환되어 블루투스/프로젝션 분기가 실행되는 즉시 `IllegalAccessError`로 크래시합니다.
2. **예방 게이트 (`toolchain/chain/dalvik_verify.py`, Stage 10 `dalvik-verify`):** 7개 패치 DEX의 모든 `iget`/`iput`/`sget`/`sput`/`invoke-*` 명령을 전수 스캔해 `private` / package-private / `protected` 가시성 규칙 위반(호출자 != 소유자 클래스의 `private` 접근, `invoke-direct`의 타 클래스 호출 등)이 1건이라도 발견되면 빌드를 즉시 실패시킵니다([`tests/porting/test_dalvik_verify.py`](../../tests/porting/test_dalvik_verify.py)).
3. **`NEMESIS 1.17.2` `engine=dex` (`porter`) 상수 매핑 규칙:** `porter`의 정적 지문 패칭(`files/porter/`)은 순정 메서드 내부의 참조·리소스 ID를 시그니처와 주변 명령 문맥으로 매칭합니다. 특히 `porter`는 `0x7f[0-9a-f]{6}` 형태의 32비트 상수를 Android 리소스 ID로 취급해 재매핑하므로 단풍 추가 코드에 우연한 `0x7f......` 비리소스 매직 상수를 혼입해서는 안 되며, 이 규칙과 `renameOk()`(신규 클래스 충돌 시 `<name>$nms<pos>` 자동 개명, 특히 리플렉션 대상인 `StartSession` 보호)는 등록된 순정 9개 조합에서 실제 호스트 `porter`로 규칙 팩을 다시 실행해 검증합니다. 이 검증은 `rebuild.py --refresh-pins`와 시험 단계(`qualify.py`)가 맡습니다. Stage 11 `porter-fp`는 NEEV 순정으로 두 세대의 팩만 만듭니다.

---

## 5. 단계별 실행

| 작업 | 시작 문서 |
|---|---|
| 공개 체크아웃의 첫 호스트 시험 | [OS별 JAR·합성 입력 절차](../BUILD_HOSTS_KO.md#2-공개-체크아웃-첫-실행) · [API 18과 스텁](../../tools/호스트검사.md) |
| APK 및 Java 도우미 3종 | [개발 도구와 바이너리 재현](../../toolchain/README.md) · [관리 앱 빌더](../../toolchain/manager/build.py) |
| DEX·네이티브 기능 재현 | [관리 코드 예제](../../toolchain/managed/README.md) · [네이티브 기능](../../toolchain/native-features/README.md) |
| Windows 조립 및 Linux 검증 | [호스트 간 전달과 영수증](../BUILD_HOSTS_KO.md#5-linux에서-실행할-단계-선택) · [체인 단계](../../toolchain/chain/README.md) |
| 기능별 회귀 및 실차 확인 | [검증 경계](verification.md) · [연결 확인표](../CONNECTION_CHECK_KO.md) |

> **당시 `0.9.5-r5` 네이티브 5종 조립 및 실차 검증 경계:** `0.9.5-r5` 설치 패키지는 `.lpd` `0`개 원칙으로 네이티브 5종을 모두 `bin/lp-native-porter`가 처리하며, `[patch.2]` `libiap2session.so`(`iap2-session` / `danpung.iap2_theme_climate_pair_r5`)와 `[patch.3]` `libCarPlayCore.so`(`carplay-core` / `danpung.cp_screen_link_095r5`, `out_md5=c5872401`) 등을 조각 지문으로 조립합니다. 당시 `0.9.5-r5`는 국내형 아이오닉 5(`NEEV`) 정차 상태에서 설치·무결성·진단 확인을 완료했으며 주행 시험이 대기 중입니다. 직전 기준 기록인 국내형 아이오닉 5(`NEEV`) `0.9.4-r5` 실차 로그에서는 LivePatch 마운트 13/13, 무선 CarPlay 2세션 테마·공조 승인, 우회전 근접 막대 출력 및 계기판 서비스 읽기가 확인되었습니다(후속 추적: 상세 로그 AP명 마스킹 보강, 일시적 `0 m` 출력 후 복귀, 물리 HUD 매 프레임·통화 음질 단독 판정 불가 및 수준 ④ 추가 확인 필요). 반면 현대 캐스퍼(`AX1`)·투싼 하이브리드(`NX4`)·아이오닉 6(`CEEV`)·구형 EV6 및 그 외 모든 차종은 수준 ①·②(호스트·순정 복원 검증)만 완료되어 실차 테스트가 필요합니다. [네이티브 변경 근거](modifications/native-config-and-runtime.md) · [조각과 패키지 검증](native-assembly-porter.md)
