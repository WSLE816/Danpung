# 클린룸 리빌드와 설치 ZIP 검증

소스 편집부터 Native 후보 조립까지 Windows에서 끝냅니다. ARM 실행과 설치 ZIP 확정은 Linux에서 합니다. [운영체제별 작업 절차](../../docs/BUILD_HOSTS_KO.md)에서 도구와 비공개 입력을 확인한 다음, 아래 표로 실행 방식을 고릅니다. Linux x86-64 호스트가 있으면 같은 소스에서 모든 단계를 직접 실행할 수 있습니다.

[정식 변경 기록](../../docs/CHANGELOG_KO.md)의 버전과 작업 중인 HEAD를 구분합니다. 현재 빌드의 버전은 [release.json](../../packaging/release.json), 관리 앱 버전은 [release.json](../manager/release.json), 제품 커밋은 `git rev-parse HEAD`로 확인합니다.

| `rebuild.py` 옵션 | 실행하는 단계 | 결과 |
|---|---|---|
| `--native-test` 또는 옵션 없음 | 17단계 | 실차 시험본(`tier=fast-test`) 한 개. 옵션을 빼면 시험본이라고 한 줄로 알립니다. |
| `--native-release` | 17단계 | 정식판(`tier=official-release`) 한 개 |
| `--refresh-pins DIR` | `package`를 뺀 16단계 | 새 기준 지문만 `DIR`에 씁니다. ZIP은 만들지 않습니다. |
| `--refreshed OUT` | `manager`와 `package` | `--refresh-pins`의 `--out` 폴더에서 나머지 단계의 결과를 가져와 조립합니다. 위 두 구성과 함께 씁니다. |
| `--stages 이름,…` | 고른 단계와 선행 단계 | 해당 단계의 산출물. `package`는 고를 수 없습니다. |

앞의 세 방식은 서로 함께 쓸 수 없습니다. 시험본과 정식판은 국내형 V039 4종과 V040 5종을 모두 지원하는 Native ZIP이며 [조립과 시험](#31-조립과-시험) 절차가 같습니다.

## 1. 입력과 도구 준비

모든 명령은 공개 저장소 루트에서 실행합니다. [도구별 설치와 개별 빌드](../README.md) · [비공개 보관소 구성](../../docs/PRIVATE_VAULT_SETUP_KO.md) · [체인 명세](../../profiles/hyundai/neev/kor/260902/chain-specs)

1. `--private-dir` 또는 `DANPUNG_PRIVATE`로 비공개 보관소를 지정합니다. 순정 입력의 기본 경로는 `stock/<제조사>/<차종>/kor/<펌웨어 날짜>/system/`입니다. V039는 `260902`, V040은 `261103`입니다. 프로필의 22개 파일에 더해 프레임워크 ODEX와 `build.prop` 등 빌드 입력을 갖춥니다.
2. **전체 실행에는 등록된 순정 9개 조합이 모두 필요합니다.** V039의 NEEV·AX1·NX4·CEEV와 V040의 NEEV·AX1·NX4·CEEV·CVEV입니다. 다른 위치에 있으면 `--stock-dir`(NEEV V039)와 `--<차종>-stock-dir`, `--<차종>040-stock-dir`로 지정합니다. Windows에서는 전체 실행을 시작하기 전에 모든 도구와 입력을 한 번에 확인합니다.
3. `DANPUNG_NATIVE_PLANS`는 승인된 `source_plan.json`·`feature.bin` 및 상류 TBT 입력의 루트입니다. [승인 명세](../../tools/projection_source_plans.py)를 대조합니다. `--key-dir`는 관리 앱 재서명용 디렉터리입니다. 기존 서명 APK와 핀이 일치하면 `manager` 단계는 검증만 합니다. 앱 소스를 고쳤으면 `--refresh-pins`가 재서명합니다.
4. `--d-native-dir` 또는 `DANPUNG_D_NATIVE_DIR`로 동일 세대의 DSO 4개와 DCore를 재사용할 수 있습니다. [검증기](../../tools/build-d-native.py)가 현재 소스·웨이브와 배포 지문을 확인합니다. `--refresh-pins`와 `--propagate`에서는 배포 지문만 대조하지 않습니다. 지정하지 않으면 핀과 일치하는 기존 산출물을 찾고, 없으면 실행한 호스트에서 컴파일합니다. 전체 검증용 KitKat 입력은 `runtime-fixtures/` 아래에 준비합니다.
5. 아래 준비 명령은 도구가 없는 경우에만 실행합니다. `fetch-tools`는 R8과 호스트별 AAPT2 JAR의 SHA-256을 확인하고 Zig 0.17.1을 준비합니다. Zig를 새로 받을 때 Linux는 아카이브 SHA-256을 검사하고 Windows는 ZIP 내부 실행 파일 경로를 확인합니다. 기존 Zig가 있으면 그대로 사용하므로 버전과 출처도 확인합니다. Windows에서는 고정한 Rust 1.98.1, KitKat sysroot와 시험 프로그램용 Linux x86-64 표준 라이브러리도 받습니다. SDK, JDK, smali, ARM binutils와 QEMU는 별도로 준비합니다. Linux의 Rust와 Windows의 MSVC 링커도 [따로 준비](../../docs/BUILD_HOSTS_KO.md#3-작업-기준과-도구-준비)합니다.

**Windows PowerShell** · Python 3.11 이상과 JDK 17을 준비합니다. `--cache` 기본값은 `DANPUNG_CACHE`, `XDG_CACHE_HOME/danpung`, `~/.cache/danpung` 순서입니다. [도구 탐색기](common.py)는 Windows에서 `jdk-17/*/bin/java.exe`, `java-jars/`의 smali·baksmali와 의존 JAR, `arm-binutils-win/bin/`의 `arm-none-eabi-` 또는 `arm-linux-gnueabi-` 도구를 탐색합니다. `--java`·`--smali-cp`·`--arm-prefix`로 지정할 수도 있습니다.

```powershell
python -B toolchain/chain/rebuild.py fetch-tools
python -B toolchain/chain/rebuild.py --help
```

**Linux x86-64 · WSL2 Ubuntu 24.04** · 아래는 최초 준비 예입니다. 기존 가상환경을 사용할 때는 `venv` 생성 명령을 생략하고 해당 환경을 활성화합니다. 승인된 캐시가 있으면 중복 설치하지 않습니다. `pip` 명령은 격리된 빌드용 가상환경에서 실행합니다. [requirements.txt](../../tools/requirements.txt)는 bsdiff4용입니다. 엄격한 CP 시험에는 [별도 시험 입력](../../docs/CONNECTION_CHECK_KO.md)도 필요합니다.

```bash
export PYTHONDONTWRITEBYTECODE=1
sudo apt install git python3-venv build-essential openjdk-17-jdk-headless libsmali-java \
  gcc-13-arm-linux-gnueabi binutils-arm-linux-gnueabi mksh qemu-user-static iproute2 util-linux bubblewrap
python3 -I -B -m venv "$HOME/.cache/danpung/venv"
source "$HOME/.cache/danpung/venv/bin/activate"
python3 -I -B -m pip install --require-hashes -r tools/requirements.txt
python3 -I -B toolchain/chain/rebuild.py fetch-tools
```

**macOS** · 체인의 `fetch-tools`는 Windows 이외에서 Linux x86-64 아카이브를 선택합니다. macOS에서는 [개별 도구](../README.md)의 지원 범위를 먼저 확인하고, 전체 체인을 Linux x86-64에서 실행합니다. Apple Silicon에서도 Linux 게스트의 `uname -m`을 확인합니다.

## 2. 17단계 실행 흐름

표의 산출물 경로는 `--out`에 지정한 디렉터리를 기준으로 합니다. 표는 의존성을 읽기 위한 순서입니다. 독립 단계는 병렬로 실행됩니다. 각 단계의 결과는 `chain-receipt.json`에 기록합니다.

| # | 스테이지 | 입력 | 산출물 |
|---:|---|---|---|
| 1 | `stubs` | `system/framework/*.odex` + `com.broadcom.bt.jar` + 복원된 `HKMC_DiPO.r2.dex`/`HKMC_BtSettings.menu.dex` | `stubs/oem-signatures.jar` (컴파일 전용, 최종 DEX 미포함) |
| 2 | `java-owner` | `src/kr-projection-owner` + `src/kr-cpclimate/java` + `src/kr-cptheme/java` | `java-owner/smali` |
| 3 | `owner` | `HKMC_DiPO.r2.dex` + `java-owner` | `owner/HKMC_DiPO.dex` + 중간 `.lpd` |
| 4 | `java-delete` | `src/kr-projection-delete/DanpungProjectionDelete.java` | `java-delete/smali` |
| 5 | `delete` | `HKMC_BtSettings.menu.dex` + `java-delete` | `HKMC_BtSettings.menu.dc56bcfe.lpd` |
| 6 | `java-lanes` | `src/kr-lanes/stubs` + `src/kr-lanes/*.java` (JNI 브리지·미디어 팝업 포함) | `java-lanes/compile/smali` |
| 7 | `lanes` | `HKMC_GPM.wired.dex`, `HKMC_Navi_ExSL.wired.dex`, `Iap2ServerApp.combined.dex`, `owner/HKMC_DiPO.dex` + `hooks/*.smali.inc` + `media_stages.py` (`apply_media()`) | `HKMC_Navi_ExSL.tbt.lpd` + 후속 3앱 DEX (`HKMC_GPM`·`HKMC_DiPO` 미디어 팝업 훅 결합 포함) |
| 8 | `usbwifi-existing` | `src/kr-usbwifi-existing` + `lanes` 3앱 DEX + 순정 `PhoneProjection.odex` | `HKMC_GPM.tbt.lpd`, `HKMC_DiPO.bridge.lpd`, `Iap2ServerApp.bridge.lpd`, `PhoneProjection.bridge.lpd` |
| 9 | `bluetooth` | 순정 `Bluetooth.odex` + `src/kr-bluetooth`의 훅 | `Bluetooth.bridge.lpd` |
| 10 | `dalvik-verify` | `system/framework/*.odex` + `com.broadcom.bt.jar` + 최종 7개 DEX | `dalvik-verify-receipt.json` (접근 제어·호출 종류·미해결 참조 검사, 위반 0건 및 `DPJNI01` JNI 대조) |
| 11 | `porter-fp` | 최종 7개 DEX와 NEEV V039·V040 순정 | `porter-fp/pack`과 `neev040-port/ref040/pack`에 세대별 규칙 팩 28파일씩, OEM 옵코드 유출 검사, V040 이식 DEX의 Dalvik 검증 결과. 9개 조합의 재생은 시험 단계가 맡음 |
| 12 | `aanav-native` | 순정에서 구성한 무선 베이스, `transport.S`, `utf8_prefix.S` | `libautoreceiver_infobank.so`, `plan/source_plan.json`, `plan/feature.bin` |
| 13 | `cpcore-native` | 순정 CarPlay Core, `seg.S`·`link_seg.inc`의 Micro-ABI v2 트램펄린 | `libCarPlayCore.so`와 동일 구성의 소스 명세·조립물 |
| 14 | `iap2-native` | 순정 iAP2, `seg.S`, `item_span.{rs,h}` | `libiap2session.so`와 동일 구성의 소스 명세·조립물 |
| 15 | `components` | [`toolchain/components/build.py`](../components/build.py) | `DClimateBinder.jar`, `DTbtBinder.jar`, `provider.jar`, `pattern.jar` |
| 16 | `manager` | [`toolchain/manager/build.py`](../manager/build.py) (`verify` + `packaging/binary-pins.json` 대조, `--refresh-pins`에서는 수정한 앱을 `sign`) | `DanpungManager.apk` 검증 또는 재서명 |
| 17 | `package` | 두 세대 규칙 팩·네이티브 5종·DSO 4개·DCore·도우미·관리 APK | DEX와 규칙 팩을 커밋된 지문과 대조하고 ARM 변환기를 담아 `package/candidate/`에 `_Verification.zip`과 SafeMode ZIP 생성 |

`DCore` 실행 파일 크기 상한은 1.5 MiB입니다. `DANPUNG_LP_MANIFEST_V2`는 `files/lp/manifest-dex.txt`와 `files/lp/manifest-native.txt`를 구분합니다. 관리 훅은 JNI·리플렉션을 포함해 앱별로 필요한 클래스만 남깁니다. `LEGACY_JAVA` 공조 경로는 제거됐습니다. [앱별 측정표](../../docs/CHANGELOG_KO.md#앱별-포터-신규-클래스-수)

## 3. 실행과 판정

`--out`은 두 저장소와 입력·사전 빌드 경로 밖의 비어 있는 새 디렉터리로 지정합니다. 각 실행에는 새 경로를 사용합니다. 시험본, 정식판과 지문 갱신은 커밋한 깨끗한 체크아웃에서만 시작합니다.

### 3.1 조립과 시험

명령과 준비할 입력은 [정식 출고 절차](../../docs/BUILD_HOSTS_KO.md#d-정식-출고) 한 곳에 있습니다.

- **조립**은 Windows와 Linux에서 할 수 있습니다. `--assemble-only`를 지정하거나 Windows에서 실행하면 `_Verification.zip`, 시험 묶음 `test-kit/`, `chain-receipt.json`(`test_state=pending`)과 `handover.json`까지만 만듭니다. Windows는 목록의 파일을 `handover.zip` 하나로도 묶습니다. 이때 `qemu_arm_verified`는 항상 `false`입니다.
- **시험**은 Linux의 [`qualify.py`](qualify.py)가 합니다. `handover.json`의 지문을 대조하며 체인을 복사하고 그 사본만 시험합니다. 넘겨받은 영수증에 적힌 시험 결과는 사용하지 않습니다.
- **컴파일은 모두 조립이 합니다.** 시험이 쓰는 프로그램과 Java 클래스는 [`tools/test_kit.py`](../../tools/test_kit.py)가 한 번 만들어 `test-kit/`에 둡니다. 시험 단계는 `cargo`, `rustc`, `javac`를 막고 지문을 확인한 묶음만 실행합니다. 빠지거나 바뀌거나 더해진 파일, 다른 커밋의 묶음은 실패입니다.
- 배포용 Rust 제품의 재컴파일 비교도 조립에서 합니다. [`rust_again.py`](rust_again.py)가 직전 정식 태그와 소스나 핀이 다른 제품을 새 폴더에서 다시 컴파일하고, 시험 단계가 그 조건과 지문을 ZIP으로 다시 확인합니다. 다른 운영체제에서도 같은 바이트가 나오는지는 더 이상 확인하지 않습니다.
- 두 번 조립해 비교하는 검사는 유지합니다. `delete`, `lanes`, `usbwifi-existing`의 smali 비교는 조립할 때 실행하고, ZIP 전체의 비교는 Linux에서 다시 조립해 실행합니다.
- 모든 시험을 통과하면 마지막 단계에서 ZIP의 이름을 `_Install.zip`으로 바꿉니다. 바이트는 바뀌지 않습니다. 합격 기록은 `qualification.json`입니다.
- Linux에서 `--assemble-only` 없이 실행하면 조립 결과를 `--out`의 `assembly/`에 두고 시험까지 이어서 합니다.
- 설치 ZIP의 외부 멤버는 `NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json`입니다. `outer_sources=0`이며 동일 버전과 커밋의 공개 저장소에서 대응 소스를 제공합니다.

Windows에서는 새 NTFS 출력 디렉터리에 `fsutil file setCaseSensitiveInfo`로 대소문자 구분을 켭니다. 켤 수 없으면 지원되는 출력 위치를 쓰거나 Linux 작업 사본에서 실행합니다. D-native의 QEMU 시험은 조립할 때 실행하지 않고 시험 단계에 맡깁니다. `--wsl`을 지정하면 Windows 진입점이 지정한 배포판(`--wsl-distro`, 기본 `Ubuntu`)의 `python3`로 체인을 다시 실행합니다. [경로 변환기](common.py)는 별도 Linux 가상환경을 활성화하지 않습니다.

### 3.2 일부 단계만 실행

`--stages`는 선행 의존성을 자동으로 포함하고 고른 단계까지만 결과를 남깁니다. 고친 소스를 빨리 확인할 때 씁니다. 바뀐 결과가 중간 핀에 막히면 `--propagate`를 더합니다. 이 옵션은 전체 실행에서는 쓸 수 없습니다.

```powershell
python -B toolchain/chain/rebuild.py --stages porter-fp --propagate --private-dir $env:DANPUNG_PRIVATE --out $out
```

[지문 대상](../../tools/cp_history_check.py)에는 `toolchain/chain/`과 `toolchain/native-features/`의 문서도 포함됩니다. 문서만 바꿔도 기존 회귀 영수증과 소스 지문이 달라집니다.

### 3.3 기준 지문 갱신

앱에 들어가는 소스, 훅, 포터나 버전을 바꾸면 조립이 커밋된 지문에서 멈춥니다. 소스를 커밋한 뒤 새 지문을 만듭니다. Windows와 Linux에서 명령이 같습니다.

```powershell
python -B toolchain/chain/rebuild.py --refresh-pins $pins --private-dir $env:DANPUNG_PRIVATE --out $out
python -B toolchain/chain/refresh_pins.py apply $pins
# 검토하고 지문만 커밋한 뒤
python -B toolchain/chain/rebuild.py --native-test --refreshed $out --private-dir $env:DANPUNG_PRIVATE --out $chain
```

- 순정 입력, D-native 소스 지문과 빌드 영수증, 반복 조립, Dalvik 검증은 그대로 대조합니다. 배포 핀과 중간 핀만 새 값으로 넘깁니다.
- 첫 명령은 저장소를 고치지 않습니다. 새 폴더 `$pins`에 저장소와 같은 구조의 지문 파일과 `refresh.json`을 씁니다. [`refresh_pins.py`](refresh_pins.py)의 `apply`는 작업 트리가 깨끗하고 HEAD와 이전 지문이 기록과 같을 때만 파일을 바꿉니다. 커밋은 직접 합니다.
- **네이티브 출력 지문은 여기서도 엄격하게 대조합니다.** `aanav-native`, `cpcore-native`, `iap2-native`의 결과가 바뀌었으면 기준 프로필의 `native-specs/`, `native-interfaces/`와 각 프로필의 네이티브 지문을 소스와 함께 먼저 커밋합니다.
- 버전 문자열, 훅 조각의 `fragment_sha256`, ARM 실행기 템플릿처럼 [소스 커밋에서 직접 고칠 항목](../../docs/BUILD_HOSTS_KO.md#소스를-고쳐-지문이-달라졌을-때)은 첫 명령이 단계를 시작하기 전에 확인합니다. 이미 배포한 버전에서 다른 규칙 팩이 나오면 `porter-fp`에서 멈춥니다.
- 관리 앱 검증이 실패하면 재서명을 시도합니다. 앱을 고치지 않았는데 `manager` 단계의 `mode`가 `rebuilt-and-signed`이면 `manager/verify.log`에서 원인을 확인합니다.
- 지문을 만들었다고 시험을 통과한 것은 아닙니다. 새 지문을 커밋한 뒤 3.1절의 조립과 시험을 실행합니다.
- 9개 순정 조합의 규칙 재실행, D-native와 `lp-dex-porter`는 첫 명령에서 한 번만 만듭니다. `--refreshed`는 HEAD가 그 지문만 더한 커밋인지, 갱신 폴더의 모든 파일과 도구, 순정이 그대로인지 확인하고 단계를 건너뜁니다. `chain-receipt.json`의 `stages_built`에 단계를 빌드한 커밋과 지문 파일을, `rule_port`에 재실행의 입력과 DEX 63개의 지문을 적습니다.

## 4. 모듈 구성

- [`rebuild.py`](rebuild.py) — 진입점 CLI(`fetch-tools`, 17단계 조립, `--refresh-pins`와 `chain-receipt.json` 기록)
- [`qualify.py`](qualify.py) — Linux 시험 단계. `handover.json`과 시험 묶음 대조, 모든 시험 실행, `qualification.json` 기록과 설치 이름 확정
- [`rust_again.py`](rust_again.py) — 배포용 Rust 제품의 두 번째 컴파일과 그 기록의 판정
- [`refresh_pins.py`](refresh_pins.py) — `--refresh-pins`가 만든 체인에서 새 기준 지문을 모으고 저장소에 적용
- [`fetch_tools.py`](fetch_tools.py) · [`rust_toolchain.py`](rust_toolchain.py) — 고정 Rust 1.98.1과 KitKat sysroot 설치·대조, Windows 빌드 입력 확인
- [`common.py`](common.py) — 명시적 `--wsl` 재실행, 시스템/캐시 도구 탐색(`ToolEnv`), `LPD1` 생성·복원, `DEX035`/Java 7/D8/`baksmali`/`smali` 래퍼
- [`stubs.py`](stubs.py) · [`JavaSignatureInventory.java`](JavaSignatureInventory.java) — `dexlib2` 시그니처 추출 및 컴파일 전용 `oem-signatures.jar` 동적 생성
- [`dex_stages.py`](dex_stages.py) — `java-owner`..`bluetooth` 8단계 DEX035 변환 및 무수정 클래스/메서드 전수 감사
- [`media_stages.py`](media_stages.py) — `HKMC_GPM`(`MediaPlaybackInfo`·`InputSource`) 및 `HKMC_DiPO`(`DipoService`·`CarPlayService`·`service/v`)의 `DanpungMediaPopup` 미디어 계기판 팝업 훅 결합
- [`dalvik_verify.py`](dalvik_verify.py) — 7개 최종 DEX의 AOSP `AccessCheck.cpp` 기반 접근 제어·호출 종류·미해결 참조 정적 검증기
- [`porter_stage.py`](porter_stage.py) · `porter/` — `NEMESIS 1.17.2` `porter`(AGPL-3.0) 기반 두 세대 규칙 팩 생성·순정 옵코드 유출 검사·V039 4개·V040 5개 프로필의 `porter serve` 재생
- [`native_stages.py`](native_stages.py) — AA·CarPlay Core·iAP2의 ELF32 결과, 기능별 소스 명세, 링크 결과를 생성합니다.
