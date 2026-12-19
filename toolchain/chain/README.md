# 클린룸 리빌드와 설치 ZIP 검증

소스 편집과 시험 패키지 조립은 Windows에서 먼저 수행할 수 있습니다. [운영체제별 작업 절차](../../docs/BUILD_HOSTS_KO.md)에서 도구와 비공개 입력을 확인한 다음, 아래 표로 빌드 범위를 결정합니다. Linux x86-64 호스트가 있으면 같은 소스에서 모든 단계를 직접 실행할 수 있습니다.

[정식 변경 기록](../../docs/CHANGELOG_KO.md)의 버전과 작업 중인 HEAD를 구분합니다. 현재 빌드의 버전·웨이브는 [패키지 정의](../../tools/package_format.py), 관리 앱 버전은 [release.json](../manager/release.json), 제품 커밋은 `git rev-parse HEAD`로 확인합니다. 정식 프로필과 핀이 아직 갱신되지 않은 시험용 HEAD에서 정식 체인이 성공한다고 가정하지 않습니다.

| 목적 | `rebuild.py` 옵션 | 설치 대상 | 설치 ZIP 구성 |
|---|---|---|---|
| `fast-test` | `--neev040-fast-test` | 아이오닉 5 V040 | 4선택자 · 7델타 |
| `fast-test` | `--neev-fast-test` | 아이오닉 5 V039·V040 | 8선택자 · 14델타 |
| `fast-test` | `--neev-ax1-fast-test` | 아이오닉 5·캐스퍼 V039·V040 | 16선택자 · 28델타 |
| `official-release` | 시험 옵션 없이 전체 실행 | 국내형 V039·V040 (복원 기준 7개 프로필) | Fast 24선택자 · 34델타, Universal 16선택자 · 2세대 56파일 |

시험 옵션은 서로 배타적입니다. 정식 Fast도 `official-release`입니다. `--official-fast-only`는 정식 Fast만 개별 검증합니다. 정식 두 ZIP 전체의 봉인에는 Universal까지 필요합니다. SafeMode ZIP은 정식 전체와 `--neev-fast-test`가 생성합니다.

## 1. 입력과 도구 준비

모든 명령은 공개 저장소 루트에서 실행합니다. [도구별 설치와 개별 빌드](../README.md) · [비공개 보관소 구성](../../docs/PRIVATE_VAULT_SETUP_KO.md) · [체인 명세](../../profiles/hyundai/neev/kor/260902/chain-specs)

1. `--private-dir` 또는 `DANPUNG_PRIVATE`로 비공개 보관소를 지정합니다. 순정 입력의 기본 경로는 `stock/hyundai/<차종>/kor/<펌웨어 날짜>/system/`입니다. V039는 `260902`, V040은 `261103`입니다. 프로필의 22개 파일에 더해 프레임워크 ODEX와 `build.prop` 등 빌드 입력을 갖춥니다.
2. **V040 단독 시험에도 NEEV V039 기준 순정이 필요합니다.** 모든 시험 모드는 NEEV 두 세대를 읽습니다. AX1 포함 시험은 캐스퍼 두 세대도 읽습니다. 정식 전체는 V039의 NEEV·AX1·NX4·CEEV와 V040의 NEEV·AX1·NX4를 사용합니다.
3. `DANPUNG_NATIVE_PLANS`는 승인된 `source_plan.json`·`feature.bin` 및 상류 TBT 입력의 루트입니다. [승인 명세](../../tools/projection_source_plans.py)를 대조합니다. `--key-dir`는 관리 앱 재서명용 디렉터리입니다. 기존 서명 APK와 핀이 일치하면 `manager` 단계는 검증만 합니다.
4. `--d-native-dir` 또는 `DANPUNG_D_NATIVE_DIR`로 동일 세대의 DSO 3개와 DCore를 재사용할 수 있습니다. [검증기](../../tools/build-d-native.py)가 현재 소스·웨이브와 배포 지문을 확인합니다. 새 D-native가 필요하면 Linux에서 재빌드합니다. 전체 검증용 KitKat 입력은 `runtime-fixtures/` 아래에 준비합니다.
5. 아래 준비 명령은 도구가 없는 경우에만 실행합니다. `fetch-tools`는 R8과 호스트별 AAPT2 JAR의 SHA-256을 확인하고 Zig 0.17.1을 준비합니다. Zig를 새로 받을 때 Linux는 아카이브 SHA-256을 검사하고 Windows는 ZIP 내부 실행 파일 경로를 확인합니다. 기존 Zig가 있으면 그대로 사용하므로 버전과 출처도 확인합니다. SDK, JDK, smali, ARM binutils, Rust 및 QEMU는 별도로 준비합니다.

**Windows PowerShell** · Python 3.11 이상과 JDK 17을 준비합니다. `--cache` 기본값은 `DANPUNG_CACHE`, `XDG_CACHE_HOME/danpung`, `~/.cache/danpung` 순서입니다. [도구 탐색기](common.py)는 Windows에서 `jdk-17/*/bin/java.exe`, `java-jars/`의 smali·baksmali와 의존 JAR, `arm-binutils-win/bin/`의 `arm-none-eabi-` 또는 `arm-linux-gnueabi-` 도구를 탐색합니다. `--java`·`--smali-cp`·`--arm-prefix`로 지정할 수도 있습니다.

```powershell
python -B toolchain/chain/rebuild.py fetch-tools
python -B toolchain/chain/rebuild.py --help
```

**Linux x86-64 · WSL2 Ubuntu 24.04** · 아래는 최초 준비 예입니다. 기존 가상환경을 사용할 때는 `venv` 생성 명령을 생략하고 해당 환경을 활성화합니다. 승인된 캐시가 있으면 중복 설치하지 않습니다. `pip` 명령은 격리된 빌드용 가상환경에서 실행합니다. [requirements.txt](../../tools/requirements.txt)는 bsdiff4용입니다. 엄격한 CP 시험에는 [별도 시험 입력](../../docs/CONNECTION_CHECK_KO.md)도 필요합니다.

```bash
export PYTHONDONTWRITEBYTECODE=1
sudo apt install git python3-venv build-essential openjdk-17-jdk-headless libsmali-java \
  gcc-13-arm-linux-gnueabi binutils-arm-linux-gnueabi mksh qemu-user-static iproute2 util-linux
python3 -I -B -m venv "$HOME/.cache/danpung/venv"
source "$HOME/.cache/danpung/venv/bin/activate"
python3 -I -B -m pip install --require-hashes -r tools/requirements.txt
python3 -I -B toolchain/chain/rebuild.py fetch-tools
```

**macOS** · 체인의 `fetch-tools`는 Windows 이외에서 Linux x86-64 아카이브를 선택합니다. macOS에서는 [개별 도구](../README.md)의 지원 범위를 먼저 확인하고, 전체 체인을 Linux x86-64에서 실행합니다. Apple Silicon에서도 Linux 게스트의 `uname -m`을 확인합니다.

## 2. 정식 17단계 실행 흐름

표의 산출물 경로는 `--out`에 지정한 디렉터리를 기준으로 합니다. 표는 의존성을 읽기 위한 순서입니다. 독립 단계는 병렬로 실행됩니다. 시험 체인은 11단계 `porter-fp`를 `neev040-port`로 대체합니다. AX1 포함 시 `ax1-port`와 `ax1040-port`가 추가됩니다. 단계 수 대신 `chain-receipt.json`의 대상과 각 단계 결과를 확인합니다.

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
| 11 | `porter-fp` | 최종 7개 DEX와 7프로필 순정 `.odex`·`.apk`·프레임워크 | `files/porter/{fp,delta,ref}`의 세대별 지문 팩 28파일씩, OEM 옵코드 유출 검사, 프로필별 `porter serve` 및 Dalvik 검증 결과 |
| 12 | `aanav-native` | 순정에서 구성한 무선 베이스, `transport.S`, `utf8_prefix.S` | `libautoreceiver_infobank.so`, `plan/source_plan.json`, `plan/feature.bin` |
| 13 | `cpcore-native` | 순정 CarPlay Core, `seg.S`·`link_seg.inc`의 Micro-ABI v2 트램펄린 | `libCarPlayCore.so`와 동일 구성의 소스 명세·조립물 |
| 14 | `iap2-native` | 순정 iAP2, `seg.S`, `item_span.{rs,h}` | `libiap2session.so`와 동일 구성의 소스 명세·조립물 |
| 15 | `components` | [`toolchain/components/build.py`](../components/build.py) | `DClimateBinder.jar`, `provider.jar`, `pattern.jar` (`netlink-ap`는 `bin/DCore`로 통합) |
| 16 | `manager` | [`toolchain/manager/build.py`](../manager/build.py) (`verify` + `packaging/binary-pins.json` 대조, 수정 시 `--propagate`로 `sign`) | `DanpungManager.apk` 검증 또는 재서명 |
| 17 | `package` | 관리 DEX·지문 팩·네이티브 5종·DSO 3개·DCore·도우미·관리 APK | `package/usb/`에 설치 ZIP과 보조 ZIP. 정식 전체는 두 변형의 네이티브 복원·재적용, Universal 설치 전 검사, 설치 ZIP별 엄격 CP 회귀 결과를 확인 |

`DCore` 실행 파일 크기 상한은 1.5 MiB입니다. `DANPUNG_LP_MANIFEST_V2`는 `files/lp/manifest-dex.txt`와 `files/lp/manifest-native.txt`를 구분합니다. 관리 훅은 JNI·리플렉션을 포함해 앱별로 필요한 클래스만 남깁니다. `LEGACY_JAVA` 공조 경로는 제거됐습니다. [앱별 측정표](../../docs/CHANGELOG_KO.md#앱별-포터-신규-클래스-수)

## 3. 실행과 판정

`--out`은 두 저장소와 입력·사전 빌드 경로 밖의 비어 있는 새 디렉터리로 지정합니다. 각 실행에는 새 경로를 사용합니다. `--stages`는 선행 의존성을 자동으로 포함합니다. 일부 단계만 성공했을 때는 해당 단계만 기록합니다.

### 3.1 Windows에서 시험 후보 조립

다음 예는 `DANPUNG_PRIVATE`와 `DANPUNG_D_NATIVE_DIR`가 준비된 PowerShell 세션용입니다. 체인은 새 NTFS 출력 디렉터리에서 `fsutil file setCaseSensitiveInfo`로 대소문자 구분을 켭니다. 활성화할 수 없으면 지원되는 출력 위치를 쓰거나 Linux 작업 사본에서 실행합니다.

```powershell
if (!$env:DANPUNG_PRIVATE -or !$env:DANPUNG_D_NATIVE_DIR) { throw '보관소와 D-native 경로를 먼저 지정하세요.' }
$out = Join-Path ([IO.Path]::GetTempPath()) ("danpung-" + [guid]::NewGuid())
python -B toolchain/chain/rebuild.py --neev040-fast-test `
    --private-dir $env:DANPUNG_PRIVATE --d-native-dir $env:DANPUNG_D_NATIVE_DIR --out $out
if ($LASTEXITCODE -ne 0) { throw '시험 후보 조립 실패' }
Get-Content "$out/chain-receipt.json" -Raw | ConvertFrom-Json |
    Select-Object commit, host_os, qemu_arm_verified
```

- [체인](rebuild.py)의 기본 Windows 경로는 네이티브 실행입니다. `DANPUNG_NO_WSL=1`은 D-native 사전 빌드 재사용에 실패했을 때 WSL 폴백을 차단합니다. ARM 크로스 컴파일 환경을 설치하는 설정은 아닙니다.
- Windows에서 `host_os=windows-native`와 `qemu_arm_verified=false`를 확인합니다. 정적 ELF·레시피·핀·델타 검사 범위만 기록합니다. `--linux-verify`는 Windows 프로세스에서 거부됩니다.
- `--wsl`을 명시하면 Windows 진입점이 지정한 배포판(`--wsl-distro`, 기본 `Ubuntu`)의 `python3`로 체인을 다시 실행합니다. [경로 변환기](common.py)는 별도 Linux 가상환경을 활성화하지 않습니다. 회귀 환경이 필요하면 WSL 셸에서 직접 실행합니다.

### 3.2 Linux에서 QEMU 실행과 시험 ZIP 회귀

지원 범위에 맞춰 아래 두 경로를 구분합니다.

1. **동일 ZIP의 네이티브 재생**에 사용하는 [독립 검사기](../../tools/verify_native_assembly_package.py)는 `--package`·`--profile`·`--stock`·`--receipt`로 해당 프로필의 네이티브 5종을 QEMU에서 검사합니다. 현재 Fast 시험 ZIP은 14·28델타만 인식합니다. 7델타 NEEV V040 단독은 지원하지 않습니다. 임시 복원 파일이 폐기되므로 이 검사로는 전체 체인 복원물이나 CP 회귀 영수증을 만들 수 없습니다.
2. **전체 검증 후보**가 필요하면 `--linux-verify`를 지정합니다. 체인은 현재 소스와 입력에서 새 ZIP을 조립합니다. 기존 Windows ZIP을 입력받아 검증하는 옵션이 아닙니다. 같은 제품 커밋과 승인 지문을 사용하고, 이후 검사는 실제 Linux 산출 ZIP에 결속합니다. 다른 ZIP에서 얻은 결과로 Windows 영수증을 덮어쓰지 않습니다.

[호스트별 실행 명령 5절](../../docs/BUILD_HOSTS_KO.md)에서 같은 ZIP의 네이티브 재생은 B, 새 후보 생성은 C를 따릅니다. `DANPUNG_CP_HISTORY_LEDGER`에는 비공개 사건 원장을 지정합니다. `DANPUNG_D_NATIVE_DIR`를 설정했으면 해당 산출물을 검증해 재사용하고, 비어 있으면 D-native 빌드 단계를 호출합니다.

[시험 패키저](../../tools/package_usb.py)는 엄격 회귀를 자동 실행하지 않습니다. [6절 회귀 명령](../../docs/BUILD_HOSTS_KO.md)을 같은 출력 디렉터리에서 실행합니다. `DANPUNG_HISTORY_CHAIN_OUT`은 `--out`에 넘긴 디렉터리이고 `DANPUNG_CP_CHAIN_RECEIPT`는 그 안의 `chain-receipt.json`입니다. 관리 앱 변경이나 같은 버전 재빌드도 새 후보마다 검사합니다. `qemu_arm_verified=true`와 대상별 복원 결과, [필수 시험](../../tests/core/cp_history_required.txt)의 전수 포함, 실패·누락·건너뜀·[결속](../../tests/core/cp_history_binding.tsv) 위반·추적 오류 0건을 확인합니다. 호스트·복원 검증과 정차·주행 결과는 별도로 기록합니다.

### 3.3 Linux에서 정식 체인 실행

`DANPUNG_CP_HISTORY_LEDGER`를 하위 프로세스에 내보냅니다. `DANPUNG_PRIVATE` 등 다른 시험 환경변수도 같은 Linux 셸에서 준비합니다.

```bash
(
set -eu
export PYTHONDONTWRITEBYTECODE=1
test -d "$DANPUNG_PRIVATE"
test -f "$DANPUNG_CP_HISTORY_LEDGER"
export DANPUNG_PRIVATE DANPUNG_CP_HISTORY_LEDGER
export DANPUNG_VEHICLE_JOBS=auto DANPUNG_CP_JOBS=auto
out="$(mktemp -d /tmp/danpung-release.XXXXXXXX)"
python3 -I -B toolchain/chain/rebuild.py --private-dir "$DANPUNG_PRIVATE" --out "$out"
printf '%s\n' "$out"
)
```

- [패키저](../../tools/package_usb.py)는 정식 후보의 ZIP별 엄격 회귀를 실행합니다. `chain-receipt.json`의 `stages.package.cp_history`가 `passed`인지, `package/usb/`의 `cp-history-receipt-fast.json`과 `cp-history-receipt-universal.json`이 각 설치 ZIP에 대응하는지 확인합니다. `pending`이나 단일 기본 영수증으로 두 ZIP을 승인하지 않습니다.
- 설치 ZIP의 외부 멤버는 `NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json`입니다. `outer_sources=0`이며 동일 버전과 커밋의 공개 저장소에서 대응 소스를 제공합니다. `--verification-only`의 `_Verification.zip`은 중간 검증용입니다.
- [회귀 도구](../../tools/cp_history_check.py)의 `--verify-receipt`는 기존 결과의 재검증입니다. 엄격 모드에는 `--archive`·`--ledger`·`--strict-all-engines`가 필요합니다. 해당 ZIP의 제품 커밋에서 실행하고, 재검증과 전체 시험 실행을 구분합니다. [지문 대상](../../tools/cp_history_check.py)에는 `toolchain/chain/`과 `toolchain/native-features/`의 문서도 포함됩니다. 문서만 바꿔도 기존 영수증과 소스 지문이 달라질 수 있습니다.

### 3.4 코드 변경과 핀 전파

- 시험 모드는 기본적으로 변경을 전파합니다. `--strict-neev-pins`는 해당 전파를 끄고 커밋된 핀을 대조합니다. 시험 모드와 `--export-profile`은 함께 사용할 수 없습니다.
- 정식 핀을 새로 산출할 때는 별도 Linux 작업 사본에서 `--propagate --verification-only`와 필요시 `--export-profile`을 사용합니다. 도우미와 관리 앱도 함께 대조합니다. 관리 앱 검증에 실패하면 전파 모드가 재서명을 시도하므로 먼저 `manager/verify.log`로 원인을 확인합니다.
- 승인할 프로필·델타·포터 팩·참조 지문을 검토합니다. 정식 봉인 전에는 갱신된 소스와 핀으로 전파 옵션을 뺀 3.3절 전체 절차를 다시 실행합니다.

## 4. 모듈 구성

- [`rebuild.py`](rebuild.py) — 진입점 CLI(`fetch-tools` + 17단계 실행, `chain-receipt.json` 기록)
- [`common.py`](common.py) — 명시적 `--wsl` 재실행, 시스템/캐시 도구 탐색(`ToolEnv`), `LPD1` 생성·복원, `DEX035`/Java 7/D8/`baksmali`/`smali` 래퍼
- [`stubs.py`](stubs.py) · [`JavaSignatureInventory.java`](JavaSignatureInventory.java) — `dexlib2` 시그니처 추출 및 컴파일 전용 `oem-signatures.jar` 동적 생성
- [`dex_stages.py`](dex_stages.py) — `java-owner`..`bluetooth` 8단계 DEX035 변환 및 무수정 클래스/메서드 전수 감사
- [`media_stages.py`](media_stages.py) — `HKMC_GPM`(`MediaPlaybackInfo`·`InputSource`) 및 `HKMC_DiPO`(`DipoService`·`CarPlayService`·`service/v`)의 `DanpungMediaPopup` 미디어 계기판 팝업 훅 결합
- [`dalvik_verify.py`](dalvik_verify.py) — 7개 최종 DEX의 AOSP `AccessCheck.cpp` 기반 접근 제어·호출 종류·미해결 참조 정적 검증기
- [`porter_stage.py`](porter_stage.py) · `porter/` — `NEMESIS 1.17.2` `porter` (`version=1.3` `engine=dex`, AGPL-3.0) 기반 `files/porter/` 지문 팩 생성·순정 옵코드 유출 검사·V039 4개·V040 3개 프로필 `porter serve` 검증
- [`native_stages.py`](native_stages.py) — AA·CarPlay Core·iAP2의 ELF32 결과, 기능별 소스 명세, 링크 결과를 생성합니다.
