# Windows · Linux · macOS에서 단풍 개발하기

[작업 규칙](../AGENTS.md) · [호스트 검사 목록](../tools/호스트검사.md) · [도구별 준비](../toolchain/README.md) · [체인 세부 단계](../toolchain/chain/README.md) · [비공개 입력 구성](PRIVATE_VAULT_SETUP_KO.md)

## 1. 작업할 호스트 선택

**Windows에서 시작했다면 가능한 빌드와 검사를 Windows에서 끝냅니다.** ARM 코드를 실행할 때 Linux의 `qemu-arm-static`을 사용합니다. QEMU는 대상 ARM 프로그램을 실행하는 도구입니다. Java나 DEX를 빌드하기 위해 QEMU를 켤 필요는 없습니다.

| 할 일 | Windows x64 | Linux x86-64 · WSL2 Ubuntu | macOS |
|---|---|---|---|
| 처음 읽기, 소스 편집, Git, Python 검사, 핵심 JAR, 합성 예제 | 로컬 | 로컬 | 로컬에서 먼저 확인 |
| 관리 앱 빌드·검증, Java 도우미, Smali/D8 | 로컬 JDK 17과 Windows AAPT2 | Linux 도구 | 관리 앱 빌더가 macOS를 거부합니다. JDK 전용 작업 외에는 지원 호스트 사용 |
| 시험용 Fast ZIP 반복 조립 | 검증된 D-native 재사용, ARM 정적 검사 | QEMU 실행 포함 가능 | Linux에서 조립 |
| D-native 소스 재컴파일, ARM 실행기 재현, 엄격 CarPlay 회귀, 전체 프로필 시험 및 정식 출고 | 해당 단계만 WSL2 또는 별도 Linux로 전달 | Ubuntu 24.04 x86-64 기준 | Linux x86-64 VM 또는 별도 Linux 사용 |

현재 체인은 일부 검사를 빌드 단계와 함께 수행합니다. **기존 Windows ZIP을 그대로 재생할 수 있는 조건은 [5절](#5-linux에서-실행할-단계-선택)에서 확인합니다.** `--linux-verify`는 기존 ZIP을 입력받지 않습니다. 차량은 Android 4.4.2/API 19, Dalvik, ARMv7입니다. 컴파일·호스트 시험에 쓰는 Android SDK는 API 18입니다.

## 2. 공개 체크아웃 첫 실행

명령은 모두 공개 저장소 루트에서 시작합니다. Python 3.11 이상(`tomllib`), Git, `javac`를 포함한 JDK 17을 사용합니다. 저장소 밖의 임시 출력 경로를 예시로 씁니다. 각 명령의 종료 코드를 확인하고 실패한 단계의 출력을 다음 단계에 넘기지 않습니다.

### Windows PowerShell

```powershell
$base = git rev-parse HEAD
git status -sb
git worktree list
Get-Command git, python, java, javac
python -B -c "import platform,sys,tomllib; print(platform.platform(),sys.executable,sys.version)"
java -version
javac -version
$work = Join-Path ([IO.Path]::GetTempPath()) ("danpung-" + [guid]::NewGuid().ToString("N"))
python -B tools/build.py --jar-only --out "$work/core.jar"
python -B docs/technical/examples/run.py
```

`py -0p`로 여러 Python을 확인할 수 있습니다. 인터프리터를 바꾸면 이후 모든 명령에서 같은 인터프리터를 사용합니다. Windows 호스트 JAR 빌더와 체인은 `~/.cache/danpung/jdk-17/*/bin`도 탐색합니다. 별도 도구가 다른 JDK를 선택하면 `JAVA_HOME`과 현재 셸의 `PATH`를 JDK 17에 맞춥니다.

### Linux · macOS · WSL 셸

```sh
export PYTHONDONTWRITEBYTECODE=1
base=$(git rev-parse HEAD)
git status -sb
git worktree list
uname -sm
python3 -I -B -c 'import platform,sys,tomllib; print(platform.platform(),sys.executable,sys.version)'
java -version
javac -version
work=$(mktemp -d "${TMPDIR:-/tmp}/danpung.XXXXXXXX")
python3 -I -B tools/build.py --jar-only --out "$work/core.jar"
python3 -I -B docs/technical/examples/run.py
```

macOS에서 JDK 17이 설치돼 있으면 `export JAVA_HOME="$(/usr/libexec/java_home -v 17)"`, `export PATH="$JAVA_HOME/bin:$PATH"`로 선택합니다. Intel과 Apple Silicon 모두 이 호스트 시험부터 시작합니다. 네이티브 macOS의 전체 체인은 검증되지 않았습니다. [관리 앱 빌더](../toolchain/manager/build.py)는 Windows와 Linux를 지원하며, [fetch-tools](../toolchain/chain/rebuild.py)는 비 Windows에서 Linux x86-64용 Zig를 선택합니다. macOS에서 이 다운로드나 출고 체인을 실행하지 않습니다. Linux ARM64에서도 재현 기준인 x86-64 도구를 그대로 실행할 수 있다고 가정하지 않습니다.

**첫 성공 기준**은 핵심 JAR 생성과 `AA/explicit`·`CP/union` 등 합성 입력 결과입니다. `tools/build.py`에서 `--jar-only`를 빼면 검증된 OEM 스텁을 사용해 smali까지 생성합니다. `tools/check.py`는 JVM 시험 후 CP 회귀도 호출합니다. 설치 후보가 없을 때의 `INCOMPLETE`는 출고 합격으로 집계하지 않습니다.

## 3. 작업 기준과 도구 준비

- **기준 버전**은 [패키지 상수](../tools/package_format.py), [관리 앱 버전](../toolchain/manager/release.json), [D-native 계약](../tools/d_native/contract.py)에서 읽습니다. [변경 기록](CHANGELOG_KO.md)은 정식 출고 이력입니다. 실행 기록에는 시작 커밋, 테스트한 제품 커밋, 호스트와 실제 명령을 함께 남깁니다.
- **비공개 입력**은 [보관소 안내](PRIVATE_VAULT_SETUP_KO.md)를 따릅니다. `DANPUNG_PRIVATE`는 해당 OS에서 읽을 수 있는 절대 경로로 지정합니다. 미설정 시 일부 도구는 조건을 만족하는 인접 디렉터리 하나를 탐색합니다. 공개 자료만 있는 작업은 `--require-vault`를 빼고 미실행 범위를 밝힙니다. OEM 원본·키·개인 경로·실차 로그는 공개 트리에 넣지 않습니다.
- **범위**는 `fast-test`(개발 시험) 또는 `official-release`(정식 출고)로 고릅니다. `1.0.3-r4` 정식판에는 `--native-release`를 명시합니다. Fast와 Universal은 이전 배포본 및 별도 비교 조립에 사용합니다. 시험 작업은 정식 프로필·공식 사용자 문서·배포 체크섬을 바꾸지 않습니다. 관리 앱만 변경하거나 같은 버전을 재조립해도 후보마다 누적 CP 회귀를 수행합니다.

Windows에서는 볼트 경로를 설정한 뒤 다음과 같이 시작합니다. 다른 호스트에서도 해당 셸의 볼트 경로와 티어를 사용합니다.

```powershell
$tier = 'fast-test'
$vault = (Resolve-Path -LiteralPath $env:DANPUNG_PRIVATE -ErrorAction Stop).Path
python -B tools/workflow_preflight.py --phase preflight --tier $tier --private-dir "$vault" --require-vault
python -B tools/vehicle_port.py check --profile profiles/hyundai/neev/kor/261103/profile.json --stock "$vault/stock/hyundai/neev/kor/261103/system"
```

```sh
# Linux · macOS 셸. 볼트가 없는 공개 클론에서는 --private-dir과 --require-vault를 생략합니다.
tier=fast-test
python3 -I -B tools/workflow_preflight.py --phase preflight --tier "$tier" --private-dir "$DANPUNG_PRIVATE" --require-vault
python3 -I -B tools/vehicle_port.py check --profile profiles/hyundai/neev/kor/261103/profile.json --stock "$DANPUNG_PRIVATE/stock/hyundai/neev/kor/261103/system"
```

ZIP이 없는 사전 점검에서는 `archive_contract`가 SKIP일 수 있습니다. 순정 22개 일치는 해당 프로필의 입력 검사입니다. 볼트가 없으면 위 `vehicle_port.py check`도 생략합니다. `--neev040-fast-test`도 NEEV V039(`260902`) 기준 입력과 V040(`261103`) 입력이 모두 필요합니다. 다른 대상은 각 프로필의 `profile.json`과 같은 상대 경로의 `system`을 짝지어 확인합니다.

### 도구를 설치하기 전에

[ToolEnv](../toolchain/chain/common.py)는 시스템 PATH와 캐시를 함께 봅니다. Windows와 Linux에서 아래 명령으로 **실제로 선택된 경로**와 SDK·R8 지문을 확인합니다. Linux에서는 첫 `python -B`를 `python3 -I -B`로 바꿉니다.

```powershell
python -B -c "import sys; from pathlib import Path; sys.path.insert(0,str(Path('toolchain/chain').resolve())); from common import ToolEnv, default_cache_dir; t=ToolEnv(default_cache_dir()); print(t.summary()); t.require_java_dex_tools()"
```

| 필요 항목 | 준비와 판정 |
|---|---|
| 도구 캐시 | 기본 `~/.cache/danpung`. 체인에서 `DANPUNG_CACHE` 또는 `--cache`로 지정 가능. 독립 빌더가 같은 변수를 읽는지는 각 도구에서 확인 |
| Android SDK, D8, AAPT2, Zig | API 18 r03의 `android.jar`, R8 8.3.37, AAPT2 8.3.2, Zig 0.17.1. Windows 또는 Linux에서만 `rebuild.py fetch-tools` 사용. SDK와 JDK는 별도 |
| smali, baksmali, ARM binutils | Java 도구 2.5.2와 의존 JAR, ARM assembler·linker 등. Windows 캐시는 `java-jars/`와 `arm-binutils-win/bin/`. [체인 준비](../toolchain/chain/README.md) 참조 |
| LPD1 | `bsdiff4_1_3_1=OK` 확인. 네이티브 확장은 OS·CPU·Python 버전이 일치해야 합니다. 캐시의 `bsdiff-root`가 우선될 수 있으므로 인터프리터와 `--bsdiff-path`도 확인 |
| Linux 실행과 엄격 시험 | [고정 도구 목록](../toolchain/linux-inputs.json), Rust/Cargo 1.98.1, ARMv7 musl, GCC 13 ARM, `qemu-arm-static`, `mksh`, 전용 Python 환경의 Unicorn·Enjarify와 승인된 시험 자료. Windows 정적 작업에서 `mksh`·`arm_cc1` 미탐지와 Linux 검증 실패를 구분 |

필요한 항목이 없을 때만 별도 가상환경에서 [해시 고정 의존성](../tools/requirements.txt)을 설치합니다. 이 파일은 `bsdiff4` 전용입니다. CP 시험의 다른 모듈은 Linux 시험 환경에 따로 준비합니다.

```powershell
python -B -m pip install --require-hashes -r tools/requirements.txt
python -B toolchain/chain/rebuild.py fetch-tools
```

```sh
# Linux x86-64
python3 -I -B -m pip install --require-hashes -r tools/requirements.txt
python3 -I -B toolchain/chain/rebuild.py fetch-tools
```

## 4. Windows 우선 패스트 빌드

1. 2절의 JAR과 예제를 확인합니다. [영역별 검사](../AGENTS.md#3-변경-영역별-시작점-및-완료-검증-명령)에서 변경 전 실패를 기록하고 같은 조건으로 수정 후 비교합니다.
2. Windows NTFS의 **새 출력 디렉터리**를 씁니다. [체인](../toolchain/chain/common.py)이 `fsutil file setCaseSensitiveInfo`로 그 폴더에 대소문자 구분을 설정합니다. `A.smali`와 `a.smali`를 모두 보존해야 합니다. 실패하면 경로·권한을 확인하거나 Linux ext4에서 해당 단계를 실행합니다. 기존 저장소 전체의 속성을 바꾸지 않습니다.
3. `DANPUNG_D_NATIVE_DIR`에 같은 소스·웨이브·핀의 `bin/DCore`, DSO와 빌드 영수증이 있는 디렉터리를 지정합니다. 없거나 검증이 실패하면 5절에서 D-native만 새로 준비합니다. 개발 중 생성한 파일도 출고 핀을 자동으로 대체하지 않습니다.

```powershell
$env:DANPUNG_NO_WSL = '1'
$native = (Resolve-Path -LiteralPath $env:DANPUNG_D_NATIVE_DIR -ErrorAction Stop).Path
$out = Join-Path $work 'neev040'
python -B -m unittest tests/porting/test_windows_native_build.py -v
if ($LASTEXITCODE -ne 0) { throw 'Windows 빌드 도구 시험 실패' }
python -B toolchain/chain/rebuild.py --private-dir "$vault" --neev040-fast-test --d-native-dir "$native" --out "$out"
if ($LASTEXITCODE -ne 0) { throw '패스트 빌드 실패' }
Get-Content "$out/chain-receipt.json" -Raw | ConvertFrom-Json | Select-Object commit, host_os, qemu_arm_verified
Get-FileHash "$out/package/usb/*_Install.zip" -Algorithm SHA256
```

위 명령은 전용 PowerShell 세션에서 사용합니다. `DANPUNG_NO_WSL=1`은 D-native의 WSL 대체 실행 등을 막습니다. 성공한 Windows 체인의 기대값은 `host_os=windows-native`, `qemu_arm_verified=false`입니다. ARM 실행과 엄격 회귀는 남아 있습니다. 재시도할 때는 새 `--out`을 지정합니다. 순정·개발·비공개 디렉터리와 출력 디렉터리가 서로 포함되지 않게 합니다.

| 시험 옵션 | 설치 대상 | 고유 관리 델타 | Windows ZIP 단독 QEMU 재생 도구 |
|---|---|---:|---|
| `--neev040-fast-test` | NEEV V040 | 7 | 현재 미지원. 5절의 Linux 검증 체인 사용 |
| `--neev-fast-test` | NEEV V039·V040 | 14 | 지원 대상 프로필별 재생 |
| `--neev-ax1-fast-test` | NEEV·AX1 두 세대 | 28 | 지원 대상 프로필별 재생 |

**위임 방식**은 명령마다 다릅니다. `rebuild.py`는 Windows에서 기본적으로 로컬 실행하며 `--wsl`을 명시해야 체인을 위임합니다. `--wsl-distro` 기본값은 `Ubuntu`입니다. `--wsl`은 Linux 가상환경과 CP 입력을 설정하지 않습니다. WSL의 비로그인 셸에서 `javac`를 찾지 못하면 로그인 셸과 PATH를 비교하고 JDK를 명시합니다. `tools/build-d-native.py --verify`는 Windows에서 핀 일치 프리빌트를 먼저 찾습니다. 새 컴파일이 필요하면 `DANPUNG_NO_WSL`이 설정되지 않은 별도 셸에서 `--verify --force-wsl` 또는 아래 Linux 명령을 사용합니다. `--fast`는 반복 개발용으로 추가 검증 일부를 생략합니다.

## 5. Linux에서 실행할 단계 선택

Windows에서는 `wsl.exe --list --verbose`로 배포판을 확인한 뒤 `wsl.exe -d Ubuntu`로 들어갑니다. Linux에서는 현재 셸을 사용합니다. macOS에서 검증을 넘길 때도 같은 제품 커밋, 같은 입력 지문을 맞춥니다. 각 호스트에서 `git rev-parse HEAD`와 작업 트리를 확인합니다. 미커밋 변경이 있으면 커밋 ID만으로 동일 소스를 보장할 수 없습니다.

반복 빌드는 Linux 파일 시스템을 사용합니다. WSL의 `/mnt/c`는 자료 전달에 사용할 수 있습니다. [별도 작업 사본 준비](PRIVATE_VAULT_SETUP_KO.md)를 따르고 개발자가 승인한 입력만 로컬에서 사용합니다. Git 커밋이 필요한 검사는 `.git`이 없는 사본에서 진행하지 않습니다.

### A. D-native만 새로 만들 때

Linux에서 `DANPUNG_PRIVATE`를 설정하고 고정 Rust 도구, ARM 도구 및 `runtime-fixtures`를 준비합니다. `work`는 2절처럼 Linux에서 새로 만듭니다.

```sh
export PYTHONDONTWRITEBYTECODE=1
python3 -I -B tools/build-d-native.py --verify \
  --fixtures "$DANPUNG_PRIVATE/runtime-fixtures" --output "$work/d-native"
```

출력된 해시 하위 디렉터리에서 `bin/DCore`, DSO, `SHA256SUMS`, `build-receipt.json`을 함께 보존합니다. `1.0.3-r4`의 [DSO 4개](../tools/package_format.py)는 `libDLanes.so`, `libDCarPlay.so`, `libDAA.so`, `libDWireless.so`입니다. 정식 `0.9.8-r11`에는 앞의 세 개만 들어갑니다. Windows에서 읽을 수 있는 경로로 해당 디렉터리만 전달하고 `DANPUNG_D_NATIVE_DIR`로 지정해 4절로 돌아갑니다.

### B. 기존 Windows ZIP의 네이티브 5종만 검사할 때

[독립 재생기](../tools/verify_native_assembly_package.py)는 위 표의 14·28델타 시험 ZIP과 정식 Fast·Universal 설치본을 검사합니다. [Native의 DEX 대조](technical/native-dex-porter.md#재현과-검증)는 아래 C의 실차 시험용 또는 D의 정식 설정용 전체 체인에서 수행합니다. ZIP을 다시 압축하지 않습니다. `ZIP`에 **검사할 설치 ZIP의 Linux 절대 경로**를 지정합니다. 아래는 NEEV V039에 대한 예시입니다. 같은 ZIP의 다른 대상도 `profile`을 바꿔 각각 검사합니다.

```sh
profile=hyundai/neev/kor/260902
sha256sum "$ZIP"
python3 -I -B tools/verify_native_assembly_package.py \
  --package "$ZIP" --profile "profiles/$profile/profile.json" \
  --stock "$DANPUNG_PRIVATE/stock/$profile/system" \
  --receipt "$work/qemu-neev-260902.json"
```

Windows의 ZIP SHA-256과 재생 영수증의 `zip_sha256`이 같고 `features` 5종이 통과했는지 봅니다. 이 검사는 원본 영수증의 `qemu_arm_verified`를 바꾸지 않습니다. 재생기가 사용하는 임시 복원본은 종료 시 삭제됩니다. 엄격 CP 시험용 체인 복원본이 필요하면 C를 수행합니다.

### C. NEEV V040 단독 또는 전체 후보 검증이 필요할 때

Linux의 승인된 Python 가상환경에서 실행합니다. 아래 `python3`가 그 환경의 인터프리터인지 확인합니다. [체인 안내](../toolchain/chain/README.md)와 [연결 시험 입력](CONNECTION_CHECK_KO.md)을 따라 준비합니다.

| 입력 | 확인할 사항 |
|---|---|
| `DANPUNG_PRIVATE`, `DANPUNG_ANDROID_JAR` | Linux 경로의 볼트, API 18 SDK. SDK는 클래스 경로에 별도 전달 |
| `DANPUNG_NATIVE_PLANS` | [승인 명세](../tools/projection_source_plans.py)와 일치하는 세 기능의 명세·조각 및 필요한 상류 입력. 이전 빌드의 디렉터리명만으로 승인하지 않음 |
| `DANPUNG_CP_HISTORY_LEDGER` | 비공개 사건 원장 및 원장이 참조하는 인접 필수 목록. [공개 필수 목록](../tests/core/cp_history_required.txt)과 대조 |
| `DANPUNG_ENJARIFY_PATH`, `DANPUNG_F08_BASELINE_AUDIO` | Enjarify 패키지의 상위 디렉터리 및 [F08 기준 지문](../tests/core/cp_audio_transition_arm.py)에 맞는 과거 비교 파일. `-I` 작업자가 Unicorn과 Enjarify를 찾도록 venv에 준비 |
| `DANPUNG_DCORE_BIN` | 독립 ARM 시험이 요구할 때 지정하는 해당 빌드의 `bin/DCore`. 이전 버전 경로를 재사용하지 않음 |

```sh
export PYTHONDONTWRITEBYTECODE=1
export DANPUNG_CP_JOBS=auto
python3 -I -B -c 'import sys, unicorn; from enjarify import parsedex; print(sys.executable, unicorn.__version__)'
command -v qemu-arm-static
command -v mksh
out=$(mktemp -d /tmp/danpung-verify.XXXXXXXX)
python3 -I -B toolchain/chain/rebuild.py \
  --private-dir "$DANPUNG_PRIVATE" --neev040-fast-test --linux-verify \
  --out "$out"
```

같은 제품의 승인된 Linux 경로가 있으면 `--d-native-dir "$DANPUNG_D_NATIVE_DIR"`를 추가해 재컴파일을 줄입니다. 재조립 결과는 새 후보입니다. Linux의 `chain-receipt.json`에서 실제 단계별 성공, 대상과 QEMU 결과를 확인하고 **그 체인의 설치 ZIP**을 다음 단계에 사용합니다. Windows 후보와 지문이 다르면 양쪽 결과를 합치지 않습니다.

**전체 프로필 시험**은 위의 환경과 [순정 입력 9개 조합](PRIVATE_VAULT_SETUP_KO.md)을 준비하고 다음 중 하나를 선택합니다. 아래는 `1.0.3-r4` [Native 시험본](technical/native-dex-porter.md#재현과-검증)을 만드는 예입니다.

```sh
out=$(mktemp -d /tmp/danpung-native.XXXXXXXX)
PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/chain/rebuild.py \
  --private-dir "$DANPUNG_PRIVATE" --native-test --out "$out"
```

| `rebuild.py` 시험 옵션 | 설치 ZIP과 검사 범위 |
|---|---|
| `--universal-test` | [Universal](technical/profiles-package.md#universal-test) 한 개를 조립하고 두 세대의 지문 팩을 검증합니다. |
| `--universal-test --with-fast-test` | Universal과 Fast를 각각 조립하고 9개 조합에서 복원 결과를 대조합니다. |
| `--native-test` | Native 한 개를 조립합니다. ARM 포터가 순정 ODEX에서 만든 DEX를 Java 포터 결과와 대조합니다. `chain-receipt.json`의 `stages.package.dex_comparison`에서 9개 조합 × 7개 앱의 결과를 확인합니다. |

세 경우 모두 설치 기본값은 개발 시험용 S2(`tier=fast-test`, `dev=on`, `cp_climate=on`, `cp_theme=on`)입니다. 공조·테마 설정만으로는 정식 설치본과 구분할 수 없습니다. 체인이 ARM 실행과 설치 ZIP별 엄격 CP 회귀를 포함하므로 `stages.package.cp_history`가 `passed`인지 확인합니다. `--d-native-dir`은 공통 런타임을 재사용하는 옵션입니다. 설치 방식을 고를 때는 위 표의 옵션을 사용합니다.

### D. 정식 출고

**1.0.3-r4 정식 릴리스**는 `--native-release`로 [Native 범용 설치본](technical/native-dex-porter.md) 하나를 만듭니다. 위 C의 Linux 환경에서 V039 4개·V040 5개 조합의 순정 입력과 CP 원장을 준비합니다. 아래는 같은 소스로 검증한 D-native를 재사용하는 예입니다.

```sh
export PYTHONDONTWRITEBYTECODE=1 DANPUNG_VEHICLE_JOBS=auto DANPUNG_CP_JOBS=4 TMPDIR=/tmp
out=$(mktemp -d /tmp/danpung-native-release.XXXXXXXX)
python3 -I -B toolchain/chain/rebuild.py --native-release \
  --private-dir "$DANPUNG_PRIVATE" --d-native-dir "$DANPUNG_D_NATIVE_DIR" --out "$out"
```

- `$out/package/usb/Danpung_1.0.3-r4_Native_Install.zip`의 새 설치 기본값은 `projection_climate=on`, `dev=off`, `log=off`입니다. 공통 공조를 켜도 CarPlay S2는 무선 와이드 전체 화면에서만 요청합니다. 업데이트하면 기존 공조 선택과 배치를 유지합니다. 영수증에서 `package_variant=native`와 `build_tier=official-release`를 확인합니다. `native_test`와 `test_build`는 없어야 합니다.
- 전체 17단계를 실행합니다. `chain-receipt.json`에서 `native_release=true`, `stages.package.dex_comparison`의 ARM·Java 대조 63건, `stages.package.cp_history=passed`를 확인합니다. [ZIP별 회귀 영수증](#6-실제-후보와-결과를-연결하기)의 지문도 대조합니다.

위 예시는 회귀 검사 작업자 수를 4개로 지정합니다. 시험용 UNIX 소켓 경로가 너무 길어지는 것을 피하려면 `TMPDIR`에 짧은 경로를 사용합니다.

**기존 Fast·Universal 두 설치본**을 함께 만들 때는 별도 출력 경로에 다음 명령을 실행합니다.

```sh
export DANPUNG_VEHICLE_JOBS=auto DANPUNG_CP_JOBS=auto
out=$(mktemp -d /tmp/danpung-release.XXXXXXXX)
python3 -I -B toolchain/chain/rebuild.py --private-dir "$DANPUNG_PRIVATE" --out "$out"
```

설치 방식 옵션을 생략하면 Fast와 Universal 두 설치 ZIP을 만듭니다. 이 두 구성의 정식 새 설치에는 공통 기본값 S0(공조·테마 꺼짐)을 적용합니다. Native 정식판에서만 새 설치 시 두 설정을 켜는 프리셋을 적용합니다. 비교용 Fast·Universal을 조립할 때도 V039 4개·V040 5개 프로필의 핀과 버전을 먼저 맞추고 두 방식의 복원 결과를 대조합니다. `0.9.8-r11`은 새 설치 기본값이 S0(공조·테마 꺼짐)이었으며 EV6 V040이 추가되기 전의 7개 프로필을 기준으로 했습니다. [Universal의 호환성 검사](../README.md#지원-차량)는 등록되지 않은 국내형 Gen5W V039·V040 조합도 대상으로 합니다. [패키저](../tools/package_usb.py)는 정식 설치 후보별로 엄격 회귀를 실행합니다. 두 설치 ZIP의 개별 영수증, 안전 모드 USB와 체크섬을 확인합니다. `--verification-only` 중간 산출물은 출고본으로 사용할 수 없습니다.

## 6. 실제 후보와 결과를 연결하기

**일부 차종만 조립하는 Fast 시험본**은 엄격 회귀를 별도로 실행합니다. 아래는 5절 C의 `--neev040-fast-test` 단일 후보용입니다. 전체 프로필 시험이나 정식 체인에서 별도 재검증이 필요하면 설치 ZIP마다 서로 다른 영수증 파일을 사용합니다.

```sh
export DANPUNG_HISTORY_CHAIN_OUT="$out"
export DANPUNG_CP_CHAIN_RECEIPT="$out/chain-receipt.json"
(
  set -eu
  set -- "$out"/package/usb/*_Install.zip
  test "$#" -eq 1 && test -f "$1" || exit 1
  python3 -I -B tools/cp_history_check.py --strict-all-engines --jobs auto \
    --archive "$1" --ledger "$DANPUNG_CP_HISTORY_LEDGER" \
    --receipt "$out/cp-history-receipt.json"
)
```

기대 결과는 `status=PASS`, `strict_all_engines=true`, 전체 변형 통과, 실패·누락·건너뜀·결속 위반·트레이스 오류 0건입니다. 필수 변형과 전체 건수는 후보 영수증에서 읽습니다. [결속표](../tests/core/cp_history_binding.tsv)를 확인합니다. 기존 영수증에 대한 `--verify-receipt`는 신규 회귀와 구분해 기록합니다.

[커밋 귀속 검사](../tools/workflow_preflight.py)는 일반 기여자, GitHub 비공개 주소 및 봇의 이름과 이메일을 확인합니다. 작성자와 커미터는 서로 다를 수 있습니다. 역할별로 빈 값·예시 이름·잘못된 주소를 거부하며 이 결과는 서명 검증이 아닙니다. 잘못된 기준 커밋이나 명시적으로 지정한 빈 커밋 범위도 실패합니다.

**사후 점검**은 제품 변경 커밋 후 설치 ZIP마다 실행합니다. `base`는 최초 기준 커밋, `tier`는 사전 점검과 같은 값입니다. 아래 셸 예시는 해당 호스트에서 `ZIP`을 지정한 경우입니다.

```sh
python3 -I -B tools/workflow_preflight.py --phase postflight --tier "$tier" \
  --base-ref "$base" --commit-range "$base..HEAD" \
  --private-dir "$DANPUNG_PRIVATE" --require-vault --archive "$ZIP" --require-archive
```

```powershell
python -B tools/workflow_preflight.py --phase postflight --tier $tier --base-ref $base --commit-range "$base..HEAD" --private-dir "$vault" --require-vault --archive "$zip" --require-archive
```

- 사전·사후 검사는 `PASS`와 `SKIP` 개수를 함께 봅니다. 후보가 없으면 ZIP 옵션을 생략하고 그 이유를 기록합니다. 미커밋 수정은 `git_clean` 실패로 남습니다. 새 커밋이 없으면 빈 `--commit-range`를 전달하지 않습니다.
- `mksh`가 없는 호스트는 셸 문법 검사를 생략할 수 있습니다. Linux에서 `mksh -n`과 QEMU 실행 근거를 구분합니다. 8대 운영 검사, 기능 시험, ① PC·합성, ② 순정 복원, ③ 정차, ④ 주행의 통과 여부를 각각 기록합니다.
- [회귀 지문 범위](../tools/cp_history_check.py)의 `SOURCE_ROOTS`는 `tools/`와 `toolchain/`을 포함합니다. `toolchain/chain/` 등의 README와 도움말 문구도 `BACKEND_ROOTS`에 들어갑니다. 문서 수정 뒤에도 이전 ZIP 검증은 영수증의 **제품 커밋과 동일한 별도 깨끗한 체크아웃**에서 실행합니다. 새 지문이 생긴 작업 트리에 이전 합격을 이월하거나 검사를 통과시키려고 핀을 바꾸지 않습니다.
