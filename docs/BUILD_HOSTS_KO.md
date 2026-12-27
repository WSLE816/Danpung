# Windows · Linux · macOS에서 단풍 개발하기

[작업 규칙](../AGENTS.md) · [호스트 검사 목록](../tools/호스트검사.md) · [도구별 준비](../toolchain/README.md) · [체인 세부 단계](../toolchain/chain/README.md) · [비공개 입력 구성](PRIVATE_VAULT_SETUP_KO.md)

## 1. 작업할 호스트 선택

**Windows에서 시작했다면 가능한 빌드와 검사를 Windows에서 끝냅니다.** ARM 코드를 실행할 때 Linux의 `qemu-arm-static`을 사용합니다. QEMU는 대상 ARM 프로그램을 실행하는 도구입니다. Java나 DEX를 빌드하기 위해 QEMU를 켤 필요는 없습니다.

| 할 일 | Windows x64 | Linux x86-64 · WSL2 Ubuntu | macOS |
|---|---|---|---|
| 처음 읽기, 소스 편집, Git, Python 검사, 핵심 JAR, 합성 예제 | 로컬 | 로컬 | 로컬에서 먼저 확인 |
| 관리 앱 빌드·검증, Java 도우미, Smali/D8 | 로컬 JDK 17과 Windows AAPT2 | Linux 도구 | 관리 앱 빌더가 macOS를 거부합니다. JDK 전용 작업 외에는 지원 호스트 사용 |
| D-native와 Native 시험본·정식판 조립, [지문 갱신](#소스를-고쳐-지문이-달라졌을-때) | 소스에서 `_Verification.zip`까지 로컬 | 로컬 | Linux에서 조립 |
| Native의 시험 단계와 설치 ZIP 확정 | WSL2 또는 별도 Linux로 전달 | Ubuntu 24.04 x86-64 기준 | Linux x86-64 VM 또는 별도 Linux 사용 |
| ARM 실행, 엄격 CarPlay 회귀 | WSL2 또는 별도 Linux로 전달 | Ubuntu 24.04 x86-64 기준 | Linux x86-64 VM 또는 별도 Linux 사용 |

Native는 [조립과 시험을 나눕니다](#d-정식-출고). Windows는 소스에서 ZIP까지 만들고 Linux는 그 ZIP을 시험합니다. 차량은 Android 4.4.2/API 19, Dalvik, ARMv7입니다. 컴파일·호스트 시험에 쓰는 Android SDK는 API 18입니다.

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

- **기준 버전**은 [패키지 버전](../packaging/release.json)과 [관리 앱 버전](../toolchain/manager/release.json)에서 읽습니다. 규칙, D-native와 기준 지문에는 제품 버전이 없습니다. [변경 기록](CHANGELOG_KO.md)은 정식 출고 이력입니다. 실행 기록에는 시작 커밋, 테스트한 제품 커밋, 호스트와 실제 명령을 함께 남깁니다.
- **비공개 입력**은 [보관소 안내](PRIVATE_VAULT_SETUP_KO.md)를 따릅니다. `DANPUNG_PRIVATE`는 해당 OS에서 읽을 수 있는 절대 경로로 지정합니다. 미설정 시 일부 도구는 조건을 만족하는 인접 디렉터리 하나를 탐색합니다. 공개 자료만 있는 작업은 `--require-vault`를 빼고 미실행 범위를 밝힙니다. OEM 원본·키·개인 경로·실차 로그는 공개 트리에 넣지 않습니다.
- **범위**는 `fast-test`(실차 시험) 또는 `official-release`(정식 출고)로 고릅니다. [체인](../toolchain/chain/rebuild.py)은 Native 설치본만 만듭니다. 옵션 없이 전체를 실행하면 `--native-test`와 같은 시험본을 조립합니다. 정식판은 `--native-release`를 직접 지정해야 합니다. 시험 작업은 정식 프로필·공식 사용자 문서·배포 체크섬을 바꾸지 않습니다. 기준 지문을 바꿔야 하면 [갱신 커밋](#소스를-고쳐-지문이-달라졌을-때)을 따로 만듭니다. 관리 앱만 변경하거나 같은 버전을 재조립해도 후보마다 누적 CP 회귀를 수행합니다.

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

ZIP이 없는 사전 점검에서는 `archive_contract`가 SKIP일 수 있습니다. 순정 22개 일치는 해당 프로필의 입력 검사입니다. 볼트가 없으면 위 `vehicle_port.py check`도 생략합니다. 체인으로 ZIP을 조립하려면 V039 4개와 V040 5개 조합의 순정 입력이 모두 필요합니다. 다른 대상은 각 프로필의 `profile.json`과 같은 상대 경로의 `system`을 짝지어 확인합니다.

### 도구를 설치하기 전에

[ToolEnv](../toolchain/chain/common.py)는 시스템 PATH와 캐시를 함께 봅니다. Windows와 Linux에서 아래 명령으로 **실제로 선택된 경로**와 SDK·R8 지문을 확인합니다. Linux에서는 첫 `python -B`를 `python3 -I -B`로 바꿉니다.

```powershell
python -B -c "import sys; from pathlib import Path; sys.path.insert(0,str(Path('toolchain/chain').resolve())); from common import ToolEnv, default_cache_dir; t=ToolEnv(default_cache_dir()); print(t.summary()); t.require_java_dex_tools()"
```

| 필요 항목 | 준비와 판정 |
|---|---|
| 도구 캐시 | 기본 `~/.cache/danpung`. 체인에서 `DANPUNG_CACHE` 또는 `--cache`로 지정 가능. 독립 빌더가 같은 변수를 읽는지는 각 도구에서 확인 |
| Android SDK, D8, AAPT2, Zig | API 18 r03의 `android.jar`, R8 8.3.37, AAPT2 8.3.2, Zig 0.17.1. Windows 또는 Linux에서만 `rebuild.py fetch-tools` 사용. SDK와 JDK는 별도 |
| Rust 1.98.1 | Windows에서는 `rebuild.py fetch-tools`가 공식 배포본의 지문을 확인하고 캐시의 `rust-1.98.1/`에 설치합니다. KitKat용 sysroot와 시험 프로그램에 쓸 Linux x86-64·i686 표준 라이브러리도 함께 받습니다. Linux에서는 `python3 -I -B toolchain/chain/fetch_tools.py --rust --download`로 같은 버전을 설치할 수 있습니다. 시험 단계는 이 배포본의 링커(`rust-lld`)만 씁니다. Windows 빌드는 설치한 파일이 하나라도 다르거나 `rust-src`가 들어 있으면 거절합니다. 전역 `rustup`과 `PATH`는 바꾸지 않습니다 |
| Windows 링커 | Rust 보조 도구를 컴파일할 때 씁니다. Visual Studio Build Tools의 C++ x64 도구와 Windows SDK를 설치합니다 |
| smali, baksmali, ARM binutils | Java 도구 2.5.2와 의존 JAR, ARM assembler·linker 등. Windows 캐시는 `java-jars/`와 `arm-binutils-win/bin/`. [체인 준비](../toolchain/chain/README.md) 참조 |
| LPD1 | `bsdiff4_1_3_1=OK` 확인. 네이티브 확장은 OS·CPU·Python 버전이 일치해야 합니다. 캐시의 `bsdiff-root`가 우선될 수 있으므로 인터프리터와 `--bsdiff-path`도 확인 |
| Linux 실행과 엄격 시험 | [고정 도구 목록](../toolchain/linux-inputs.json), Rust 1.98.1 배포본, GCC 13 ARM, `qemu-arm-static`, `mksh`, 전용 Python 환경의 Unicorn·Enjarify와 승인된 시험 자료. Windows 정적 작업에서 `mksh`·`arm_cc1` 미탐지와 Linux 검증 실패를 구분 |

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

Windows에서 Native를 조립하기 전에는 빠진 입력을 한 번에 확인합니다. 이 검사는 Rust와 링커, JDK, Android 도구, 승인된 네이티브 플랜, 순정 9개 조합과 임시 경로를 대조합니다. `rebuild.py`도 Windows의 Native 조립을 시작할 때 같은 검사를 실행합니다. `TEMP`는 110자 이하의 경로여야 합니다. 보관소의 기본 플랜(`withheld/096r1-native-source-plans/`)이 현재 소스가 승인한 지문과 다르다고 나오면 승인본이 있는 폴더를 `DANPUNG_NATIVE_PLANS`로 지정합니다. 4절의 조립에도 같은 값을 씁니다. [승인본 확인](PRIVATE_VAULT_SETUP_KO.md#항목별-필수-여부와-소비-도구)

```powershell
# 기본 플랜을 거절할 때만: $env:DANPUNG_NATIVE_PLANS = '<승인된 플랜 폴더>'
python -B toolchain/chain/rust_toolchain.py --private-dir "$vault"
```

## 4. Windows에서 시험본 조립

1. 2절의 JAR과 예제를 확인합니다. [영역별 검사](../AGENTS.md#3-변경-영역별-시작점-및-완료-검증-명령)에서 변경 전 실패를 기록하고 같은 조건으로 수정 후 비교합니다.
2. 변경을 먼저 커밋합니다. 커밋하지 않은 변경이나 추적하지 않는 파일이 있으면 조립을 시작하지 않습니다.
3. Windows NTFS의 **새 출력 디렉터리**를 씁니다. [체인](../toolchain/chain/common.py)이 `fsutil file setCaseSensitiveInfo`로 그 폴더에 대소문자 구분을 설정합니다. `A.smali`와 `a.smali`를 모두 보존해야 합니다. 실패하면 경로·권한을 확인하거나 Linux ext4에서 해당 단계를 실행합니다. 기존 저장소 전체의 속성을 바꾸지 않습니다.

```powershell
$out = Join-Path $work 'native-test'
python -B -m unittest tests/porting/test_windows_native_build.py -v
if ($LASTEXITCODE -ne 0) { throw 'Windows 빌드 도구 시험 실패' }
python -B toolchain/chain/rebuild.py --private-dir "$vault" --out "$out"
if ($LASTEXITCODE -ne 0) { throw '시험본 조립 실패' }
Get-Content "$out/chain-receipt.json" -Raw | ConvertFrom-Json | Select-Object commit, host_os, native_test, test_state
Get-FileHash "$out/package/candidate/*_Verification.zip" -Algorithm SHA256
```

성공하면 `host_os=windows-native`, `native_test=true`, `test_state=pending`입니다. Windows에서는 여기까지가 조립입니다. ARM 실행과 엄격 회귀는 [시험 단계](#d-정식-출고)에 남아 있습니다. 재시도할 때는 새 `--out`을 지정합니다. 순정·개발·비공개 디렉터리와 출력 디렉터리가 서로 포함되지 않게 합니다.

D-native는 핀과 일치하는 기존 산출물이 있으면 재사용하고 없으면 컴파일합니다. 직접 고르려면 같은 소스·웨이브·핀의 `bin/DCore`, DSO와 빌드 영수증이 있는 디렉터리를 `--d-native-dir` 또는 `DANPUNG_D_NATIVE_DIR`로 지정합니다. 개발 중 생성한 파일은 출고 핀을 대체하지 않습니다.

| `rebuild.py`에 지정하는 옵션 | 하는 일 |
|---|---|
| 없음 또는 `--native-test` | 전체 17단계로 실차 시험본을 조립합니다. 옵션을 생략하면 시험본을 골랐다는 안내를 출력합니다. |
| `--native-release` | 정식 구성을 조립합니다. |
| `--assemble-only` | Linux에서도 조립까지만 합니다. 두 구성에 모두 쓸 수 있습니다. |
| `--stages <단계,…>` | 고른 단계와 그 선행 단계만 실행합니다. ZIP은 만들지 않으며 `package`는 고를 수 없습니다. `--propagate`를 더하면 수정한 소스의 결과를 중간 핀 대조 없이 다음 단계로 넘깁니다. |
| `--refresh-pins <새 폴더>` | 새 기준 지문만 기록합니다. ZIP은 만들지 않으며 위 옵션과 함께 쓸 수 없습니다. |
| `--refreshed <폴더>` | `--refresh-pins`를 실행한 `--out` 폴더의 결과로 조립합니다. 단계를 다시 빌드하지 않습니다. [지문 갱신](#소스를-고쳐-지문이-달라졌을-때) 뒤에 씁니다. |

### 소스를 고쳐 지문이 달라졌을 때

앱에 들어가는 소스, 훅이나 포터를 바꾸면 결과가 커밋된 기준 지문과 달라져 조립이 멈춥니다. 시험본도 마찬가지입니다. 버전만 올리면 관리 앱의 지문만 달라집니다. 빌드 코드만 고쳐 `porter-pins.json`의 `backend_sources_sha256`만 달라졌다면 시험본은 조립할 수 있지만 정식판은 거절합니다. 포터를 실행하는 `toolchain/chain/porter_stage.py`나 `toolchain/chain/porter/`를 고치면 `porter_sources_sha256`도 달라지므로 시험본에도 갱신이 필요합니다. 이때 지문을 다음 순서로 갱신합니다. Linux에서도 명령은 같습니다.

```powershell
$pins = Join-Path $work 'pins'
$refresh = Join-Path $work 'refresh'
$chain = Join-Path $work 'chain'
python -B toolchain/chain/rebuild.py --refresh-pins "$pins" --private-dir "$vault" --out "$refresh"
if ($LASTEXITCODE -ne 0) { throw '지문 생성 실패' }
python -B toolchain/chain/refresh_pins.py apply "$pins"
git diff --stat
# 바뀐 파일을 검토하고 지문만 담아 커밋한 뒤
python -B toolchain/chain/rebuild.py --native-test --refreshed "$refresh" --private-dir "$vault" --out "$chain"
```

1. 소스 변경을 커밋한 뒤 `--refresh-pins`를 실행합니다. 순정 9개 조합의 입력이 모두 필요합니다. `package`를 뺀 모든 단계를 실행하고 9개 조합의 포터 결과를 검사합니다. 새 지문 파일과 `refresh.json`은 지정한 폴더에만 씁니다. 아직 없는 폴더를 두 저장소와 `--out` 밖에 지정합니다. 관리 앱 소스를 고쳤다면 보관소의 서명 키도 필요합니다. 끝에는 차종별로 바뀐 앱, 바뀐 배포 핀과 관리 앱의 처리 방식을 출력하고 `refresh.json`의 `review`에도 적습니다. `확인 필요`로 표시한 변경은 고친 소스로 설명할 수 있는지 확인합니다.
2. `apply`는 작업 트리가 깨끗하고 HEAD와 각 파일의 이전 SHA-256이 `refresh.json`의 기록과 같을 때만 파일을 바꿉니다. 도중에 실패하거나 옮긴 결과의 지문이 기록과 다르면 원래대로 되돌립니다. 커밋은 하지 않습니다.
3. 바뀐 파일을 검토해 지문 갱신만 담은 커밋을 만듭니다. `profiles/`와 `packaging/reference.sha256`은 `fast-test`의 수정 금지 경로이므로 이 커밋의 사전·사후 점검에는 `--tier official-release`를 씁니다.
4. 그 커밋에서 `--refreshed`로 시험본이나 정식판을 조립합니다. 갱신 때 만든 DEX, D-native, 규칙, `lp-dex-porter`와 9개 조합의 재실행 기록을 그대로 쓰고 관리 앱 대조와 ZIP 조립만 다시 합니다. HEAD가 갱신 커밋 하나만 더한 커밋이고 바뀐 파일이 `refresh.json`의 기록과 같으며 갱신 폴더의 모든 파일, 도구와 순정이 그대로일 때만 조립합니다. 하나라도 다르면 거절하므로 옵션을 빼고 처음부터 조립합니다. 바뀐 지문이 없으면 `apply`와 커밋 없이 바로 `--refreshed`로 조립합니다. 이어서 Linux의 [시험 단계](#d-정식-출고)를 실행합니다. 지문 갱신은 시험 통과를 뜻하지 않습니다. 갱신 커밋에서 만든 시험 ZIP의 [사후 점검](#6-실제-후보와-결과를-연결하기)에서는 `--base-ref`만 갱신 커밋으로 바꿉니다. 커밋 범위는 최초 기준 커밋에서 시작하는 `--commit-range "$base..HEAD"`를 그대로 씁니다.

다음 항목은 [갱신 도구](../toolchain/chain/refresh_pins.py)가 대신 고치지 않습니다. 소스 커밋에서 먼저 맞춥니다. 버전 문자열, `fragment_sha256`, ARM 실행기 템플릿과 소스 폴더에 남은 Git 무시 파일은 시작할 때 한꺼번에 확인합니다. 이미 배포한 버전이면 `porter-fp` 직후에 규칙을 태그와 대조합니다. 나머지는 해당 단계에서 어긋나면 중단합니다.

- 제품 버전. [`packaging/release.json`](../packaging/release.json)과 관리 앱의 네 파일 `toolchain/manager/release.json`, `AndroidManifest.xml`, `strings.xml`, `About.java`를 함께 바꿉니다. 관리 앱의 `versionCode`도 올립니다. 그 밖의 소스, 시험과 지문 파일에는 버전을 적지 않습니다. 버전만 올리면 바뀌는 지문이 없으므로 전체 조립과 사전·사후 점검도 다섯 파일을 대조해 하나라도 다르면 거절합니다. `packaging/release.json`은 백엔드와 D-native의 소스 지문에 들어가지 않습니다.
- [설정 계약](../src/d-native/schema/danpung_contract.toml)이나 공조 서버 쪽 소스를 바꾼 뒤의 생성 파일. `python -B tools/d_native/contract.py`를 실행하면 Rust 계약과 `DCoreClimateClient.java`의 `BUILD_HASH`를 함께 다시 씁니다. 이 값은 [`CLIMATE_SOURCES`](../tools/d_native/contract.py)에 적은 폴더 전체의 지문이며 제품 버전은 들어가지 않습니다.
- `src/kr-usbwifi-existing/hooks.json`과 `src/kr-bluetooth/hooks.json`의 `fragment_sha256`. 훅을 넣을 메서드가 앞 단계에서 달라졌으면 `body_sha256`도 고칩니다.
- `src/kr-livepatch/`의 Rust 소스를 바꿨을 때의 ARM 실행기 템플릿. `tools/build-lp-danpung.py`와 `tools/build-native-porter.py`로 다시 만들고 `packaging/binary-pins.json`에 두 템플릿의 지문을 적습니다.
- 네이티브 라이브러리의 출력이 바뀌었을 때 기준 프로필의 `native-specs/`·`native-interfaces/`와 9개 프로필의 네이티브 지문. iAP2의 출력이면 `tests/fixtures/iap2_outputs.json`도 고칩니다.
- 배포한 버전과 규칙이 달라졌을 때의 버전. `v<버전>` 태그가 있으면 두 `porter-pins.json`의 `pack_sha256`이 그 태그와 같아야 합니다. 다르면 갱신과 조립이 멈추므로 [패키지 버전](../packaging/release.json)을 올립니다. 배포하지 않은 버전은 그대로 다시 만들 수 있습니다.

### WSL에 맡기는 방식

위임 방식은 명령마다 다릅니다. `rebuild.py`는 Windows에서 기본적으로 로컬 실행하며 `--wsl`을 명시해야 체인을 위임합니다. `--wsl-distro` 기본값은 `Ubuntu`입니다. `--wsl`은 Linux 가상환경과 CP 입력을 설정하지 않습니다. WSL의 비로그인 셸에서 `javac`를 찾지 못하면 로그인 셸과 PATH를 비교하고 JDK를 명시합니다. `tools/build-d-native.py --verify`는 Windows에서 핀 일치 프리빌트를 먼저 찾습니다. 없으면 Windows에서 컴파일하고 QEMU 시험만 WSL에 맡깁니다. `DANPUNG_NO_WSL=1`을 지정하면 QEMU 시험도 맡기지 않습니다. Windows의 Native 조립은 이 값을 스스로 지정합니다. `--force-wsl`은 컴파일까지 WSL에서 실행하며 `DANPUNG_NO_WSL=1`과 함께 쓸 수 없습니다. `--fast`는 반복 개발용으로 추가 검증 일부를 생략합니다.

## 5. Linux에서 실행할 단계 선택

Windows에서는 `wsl.exe --list --verbose`로 배포판을 확인한 뒤 `wsl.exe -d Ubuntu`로 들어갑니다. Linux에서는 현재 셸을 사용합니다. macOS에서 검증을 넘길 때도 같은 제품 커밋, 같은 입력 지문을 맞춥니다. 각 호스트에서 `git rev-parse HEAD`와 작업 트리를 확인합니다. 미커밋 변경이 있으면 커밋 ID만으로 동일 소스를 보장할 수 없습니다.

반복 빌드는 Linux 파일 시스템을 사용합니다. WSL의 `/mnt/c`는 자료 전달에 사용할 수 있습니다. [별도 작업 사본 준비](PRIVATE_VAULT_SETUP_KO.md)를 따르고 개발자가 승인한 입력만 로컬에서 사용합니다. Git 커밋이 필요한 검사는 `.git`이 없는 사본에서 진행하지 않습니다.

### A. D-native만 새로 만들 때

Windows와 Linux에서 모두 빌드할 수 있습니다. 고정 Rust 도구, ARM 도구와 `runtime-fixtures`를 준비합니다. `work`는 2절처럼 해당 호스트에서 새로 만듭니다.

```sh
export PYTHONDONTWRITEBYTECODE=1
python3 -I -B tools/build-d-native.py --verify \
  --fixtures "$DANPUNG_PRIVATE/runtime-fixtures" --output "$work/d-native"
```

```powershell
python -B tools/build-d-native.py --verify --fixtures "$vault/runtime-fixtures" --output "$work/d-native"
```

QEMU로 하는 링커 시험(G-ELF5)과 `DCore selftest`는 Linux에서만 실행합니다. `build-receipt.json`의 `host_os`는 빌드한 호스트이고 `qemu_tests`는 그 호스트가 직접 실행한 시험입니다. Native의 [시험 단계](#d-정식-출고)는 이 기록과 관계없이 두 시험을 다시 실행합니다.

출력된 해시 하위 디렉터리에서 `bin/DCore`, DSO, `SHA256SUMS`, `build-receipt.json`을 함께 보존합니다. `1.0.4-r6`의 [DSO 4개](../tools/package_format.py)는 `libDLanes.so`, `libDCarPlay.so`, `libDAA.so`, `libDWireless.so`입니다. 정식 `0.9.8-r11`에는 앞의 세 개만 들어갑니다. 조립에 다시 쓸 때는 해당 디렉터리를 `DANPUNG_D_NATIVE_DIR`로 지정합니다.

### B. 기존 ZIP의 네이티브 5종만 검사할 때

[독립 재생기](../tools/verify_native_assembly_package.py)는 이미 만든 Native ZIP에서 네이티브 5종의 ARM 결과를 다시 확인합니다. ZIP을 다시 압축하지 않습니다. [DEX 대조](technical/native-dex-porter.md#재현과-검증)와 전체 시험은 아래 D의 시험 단계가 맡습니다. ZIP을 만든 커밋의 깨끗한 체크아웃에서 실행합니다. `ZIP`에 **검사할 ZIP의 Linux 절대 경로**를 지정합니다. 아래는 NEEV V039에 대한 예시입니다. 같은 ZIP의 다른 대상도 `profile`을 바꿔 각각 검사합니다.

```sh
profile=hyundai/neev/kor/260902
sha256sum "$ZIP"
python3 -I -B tools/verify_native_assembly_package.py \
  --package "$ZIP" --profile "profiles/$profile/profile.json" \
  --stock "$DANPUNG_PRIVATE/stock/$profile/system" \
  --receipt "$work/qemu-neev-260902.json"
```

ZIP의 SHA-256과 재생 영수증의 `zip_sha256`이 같고 `features` 5종이 통과했는지 봅니다. 재생기가 사용하는 임시 복원본은 종료 시 삭제됩니다. 이 결과는 `qualification.json`을 대신하지 않습니다.

### C. 시험 단계의 입력을 준비할 때

시험 단계는 Linux의 승인된 Python 가상환경에서 실행합니다. 아래 `python3`가 그 환경의 인터프리터인지 확인합니다. [체인 안내](../toolchain/chain/README.md)와 [연결 시험 입력](CONNECTION_CHECK_KO.md)을 따라 준비합니다.

| 입력 | 확인할 사항 |
|---|---|
| `DANPUNG_PRIVATE`, `DANPUNG_ANDROID_JAR` | Linux 경로의 볼트, API 18 SDK. SDK는 클래스 경로에 별도 전달 |
| `DANPUNG_NATIVE_PLANS` | [승인 명세](../tools/projection_source_plans.py)와 일치하는 세 기능의 명세·조각 및 필요한 상류 입력. 이전 빌드의 디렉터리명만으로 승인하지 않음 |
| `DANPUNG_CP_HISTORY_LEDGER` | 비공개 사건 원장 및 원장이 참조하는 인접 필수 목록. [공개 필수 목록](../tests/core/cp_history_required.txt)과 대조 |
| `DANPUNG_ENJARIFY_PATH`, `DANPUNG_F08_BASELINE_AUDIO` | Enjarify 패키지의 상위 디렉터리 및 [F08 기준 지문](../tests/core/cp_audio_transition_arm.py)에 맞는 과거 비교 파일. `-I` 작업자가 Unicorn과 Enjarify를 찾도록 venv에 준비 |
| `DANPUNG_DCORE_BIN` | 독립 ARM 시험이 요구할 때 지정하는 해당 빌드의 `bin/DCore`. 이전 버전 경로를 재사용하지 않음 |

```sh
export PYTHONDONTWRITEBYTECODE=1
python3 -I -B -c 'import sys, unicorn; from enjarify import parsedex; print(sys.executable, unicorn.__version__)'
command -v qemu-arm-static
command -v mksh
```

시험본과 정식판의 입력과 시험은 같습니다. 시험본은 새로 설치할 때 개발 시험용 S2(`tier=fast-test`, `dev=on`, `cp_climate=on`, `cp_theme=on`)를 적용합니다. 공조·테마 설정만으로는 정식 설치본과 구분할 수 없으므로 `BUILD_RECEIPT.json`을 확인합니다.

### D. 정식 출고

정식판은 `--native-release`로 [Native 범용 설치본](technical/native-dex-porter.md) 하나를 만듭니다. 실차 시험본은 이 옵션을 빼거나 `--native-test`를 쓰며 절차가 같습니다. 공개한 `1.0.3-r4`는 Linux에서 조립과 시험을 한 번에 실행해 만들었습니다. 현재 소스는 두 과정을 나눕니다. 시험을 모두 통과하기 전에는 설치 ZIP이 생기지 않습니다.

| 순서 | 호스트 | 하는 일 | 결과 |
|---|---|---|---|
| 1. 조립 | Windows (Linux도 가능) | 입력을 확인하고 D-native, 변환기, DEX, JAR과 ZIP을 만듭니다. 시험이 쓸 프로그램과 Java 클래스도 여기서 컴파일합니다. | `package/candidate/`의 `_Verification.zip`, `test-kit/`, `chain-receipt.json`(`test_state=pending`), `handover.json`, `handover.zip` |
| 2. 시험 | WSL2 또는 Linux | 넘겨받은 파일의 지문을 확인하고 사본에서 모든 시험을 실행합니다. 컴파일은 하지 않습니다. | `qualification.json`과 근거 영수증, 마지막에 `_Install.zip` |
| 3. 출고 점검 | Windows (Linux도 가능) | ZIP과 시험 영수증, 근거 영수증을 대조합니다. | `archive_contract`의 `PASS` 또는 거절 |

**1. Windows에서 조립합니다.** 변경을 먼저 커밋합니다. 커밋하지 않은 변경이나 추적하지 않는 파일이 있으면 조립을 시작하지 않습니다. V039 4개·V040 5개 조합의 순정 입력이 필요합니다.

```powershell
$out = Join-Path $work 'native-release'
python -B toolchain/chain/rebuild.py --native-release --assemble-only --private-dir "$vault" --out "$out"
if ($LASTEXITCODE -ne 0) { throw 'Native 조립 실패' }
Get-Item "$out/package/candidate/*_Verification.zip", "$out/handover.json"
```

Windows에서는 `--assemble-only`를 빼도 조립까지만 합니다. 끝나면 WSL에서 실행할 명령과 변환한 체인 경로를 출력합니다. `handover.json`에는 체인 폴더에 있는 모든 파일의 상대 경로, 크기와 SHA-256이 들어갑니다. `handover.zip`은 그 파일을 압축하지 않고 하나로 묶은 것입니다. 시험 단계는 이 파일 하나만 Linux 디스크로 복사하므로 Windows 폴더의 작은 파일을 하나씩 읽지 않습니다. 조립한 뒤에는 이 폴더의 파일을 고치지 않습니다.

조립은 컴파일을 두 가지 더 합니다.

- **시험 묶음(`test-kit/`)** · 시험이 실행할 Linux x86-64 프로그램, ARM 시험 라이브러리와 Java 클래스입니다. `test-kit/index.json`에 커밋, 도구 버전과 파일별 SHA-256이 있습니다. 시험 단계는 파일이 빠지거나 바뀌거나 더해졌을 때, 다른 커밋에서 만든 묶음일 때 실패합니다. 대신 컴파일하거나 건너뛰지 않습니다.
- **배포용 Rust 제품의 두 번째 컴파일** · 소스나 핀이 직전 정식 태그와 다른 제품을 새 폴더에서 처음부터 다시 컴파일하고 두 결과의 SHA-256을 `chain-receipt.json`의 `rust_rebuild`에 적습니다. 검사하는 버전 자신의 태그는 기준으로 쓰지 않습니다. 기준 태그를 찾지 못하면 모두 컴파일합니다. 같은 PC에서 두 번 컴파일하므로 **다른 운영체제에서도 같은 바이트가 나오는지는 더 이상 확인하지 않습니다.**

이미 조립한 폴더의 묶음만 다시 만들 때는 같은 커밋에서 아래 명령을 실행합니다. 이 폴더로 시험 단계를 실행하려면 처음부터 다시 조립합니다.

```powershell
py -3.13 -X utf8 -I -B tools/test_kit.py make --chain "$out" --device-tests "$vault/history/sop/device_tests"
```

새 시험이 안에서 `javac`를 부르면 `tests` 코드에서 [`test_kit.javac`](../tools/test_kit.py)를 쓰고 `RECORDED`에 그 시험을 더합니다. C 시험 프로그램은 `compile_c`와 `harnesses`, Rust 프로그램은 `program`과 `PROGRAMS`에 더합니다.

**2. Linux에서 시험합니다.** 위 C의 표에 있는 입력과 다음 항목을 준비합니다.

- 조립한 커밋과 같은 깨끗한 Git 체크아웃. 정식 버전 태그도 함께 받습니다.
- `java`, `mksh`, `bwrap`, `unshare`, `ip`, `setpriv`, `git`, `qemu-arm-static`. `cargo`, `rustc`, `javac`는 필요하지 않습니다. 시험이 이 셋을 부르면 그 시험과 시험 단계가 실패하고 부른 명령이 `$out/tests/compiler-calls.log`에 남습니다.
- 비공개 보관소의 기기 시험 도구(`--device-tests`)와 순정 Opus 라이브러리. 도구는 폴더 전체의 지문이 [`DEVICE_TOOL_SHA256`](../tools/run_tests.py)과 같을 때만 실행합니다. 파일을 더하거나 고치면 새 지문도 함께 커밋해야 합니다. 공개 소스만으로는 이 단계를 끝낼 수 없습니다.
- 저장소와 보관소 밖에 있는 Linux 자체 디스크의 새 출력 폴더. `/mnt/c` 같은 Windows 경로는 거절합니다. 출력 폴더와 `/tmp`에 각각 8 GiB 이상의 여유가 필요합니다.

```sh
export PYTHONDONTWRITEBYTECODE=1
# chain에는 조립이 끝날 때 출력된 --chain 경로를 지정합니다.
out=$(mktemp -d "$HOME/danpung-qualify.XXXXXXXX")
python3 -I -B toolchain/chain/qualify.py --chain "$chain" --out "$out" \
  --private-dir "$DANPUNG_PRIVATE" --cp-history-ledger "$DANPUNG_CP_HISTORY_LEDGER"
```

보관소가 `/mnt/c` 같은 Windows 폴더에 있으면 순정 파일과 KitKat 게스트 파일을 `~/.cache/danpung/stock-mirror`에 복사해 두고 실행할 때마다 지문을 대조합니다. 다른 폴더를 쓰려면 `--stock-mirror`로 지정합니다. 원본이 바뀌어 거절되면 새 폴더를 지정하거나 이전 사본을 지웁니다. 체크아웃도 Linux 디스크에 있어야 합니다. `nice`로 우선순위를 바꿔 실행하면 거절합니다.

관리 앱 상태 조회의 속도는 바로 이전 정식 버전과 번갈아 재서 비교합니다. PC가 바쁜 정도를 따로 보정하지 않아도 됩니다. 이전 정식 태그와 보관소의 `dist/danpung-<이전 버전>-ready/assets/`에 있는 Native 설치 ZIP이 필요합니다. 없거나 태그의 배포 핀과 다르면 시험을 시작하지 않습니다.

[시험 단계](../toolchain/chain/qualify.py)는 다음을 확인합니다. 요구하는 시험과 건수는 [`CHAIN_TESTS`](../tools/package_format.py)에 있습니다.

- ZIP에서 꺼낸 D-native 제품 5개의 KitKat 링커 시험과 `DCore selftest`
- 순정 9개 조합의 입력 지문, 프로필 핀, 네이티브 5종 복원, 설치 전 검사와 DEX 63개 대조
- 조립이 9개 조합에서 규칙 변환을 실행한 기록. 규칙 팩, 포터 소스, 순정, 넘겨받은 DEX 63개의 지문을 Linux에서 다시 계산해 기록과 비교합니다. 변환을 다시 실행하지는 않습니다. 기록이 없거나 하나라도 다르면 실패합니다.
- 넘겨받은 부품으로 Linux에서 다시 조립한 ZIP이 Windows의 ZIP과 바이트까지 같은지 여부
- 조립이 남긴 Rust 제품의 두 번째 컴파일 기록. 다시 컴파일해야 하는 제품인지는 이 체크아웃의 소스와 태그로 직접 판정하고, 적힌 지문은 ZIP에 든 파일과 대조합니다. 기록이 없거나 다르면 실패합니다. Java로 만든 앱 DEX, JAR 4개와 관리 앱 APK는 Linux에서 다시 컴파일하지 않습니다. 조립한 호스트에서 커밋된 지문과 대조한 파일을 그대로 시험합니다.
- ZIP에 든 `lp-danpung`과 `lp-native-porter`가 손상되거나 빠지거나 역할이 다른 표를 거절하는지 여부. 소스가 그대로여도 ARM과 i686 프로그램으로 매번 실행합니다. i686 프로그램은 Windows에서 만들어 시험 묶음에 넣습니다.
- 엄격 CarPlay 회귀 한 번, 호스트 검사, 기기 시험(KitKat 가상 기기, 설치·업그레이드 훅, ARM 재생)과 다섯 시험 묶음. 네 묶음은 함께 돌고 작업자 수는 코어 수에 맞춰 나눕니다. 호스트 검사와 시험 묶음은 맨 끝에 회귀 영수증을 확인하므로 같은 회귀를 반복하지 않습니다.

시험 하나가 실패하면 함께 돌던 프로그램을 바로 끝냅니다. `qualification.json`에는 처음 실패한 시험만 `FAIL`로, 멈추거나 시작하지 않은 시험은 `NOT_RUN`으로 남습니다. 모든 실패를 한 번에 보려면 같은 명령에 `--diagnose`를 붙입니다. 묶음 이름(`history`, `host`, `devices`, `suites`)을 적으면 체인 시험 뒤에 그 묶음만 돌립니다. 진단 결과는 통과로 인정되지 않고 설치 ZIP도 생기지 않습니다.

호스트 부하가 높으면 `qualify.py`에 `--low-load`를 붙일 수 있습니다. 체인 시험 뒤에 엄격 CP, 호스트, 기기, 추가 시험 묶음을 차례로 실행합니다. 엄격 CP는 최대 3개, 추가 시험은 최대 4개 작업자를 씁니다. 개별 시험의 시간 제한과 필수 항목, 검증 영수증 및 설치 ZIP 생성 조건은 같습니다. 이전 실행에 실패한 경우 해당 기록을 보존하고 같은 조립본에 새 `--out` 경로를 지정합니다.

터널 거리 시험은 [시험용 플랫폼](../tests/lanes/HostMotionPlatform.java)과 [거리 시험](../tests/lanes/HostTunnelDistanceTest.java)만 게스트 시험 DEX에 넣습니다. GPM과 DiPO의 브리지 및 거리 클래스는 각 앱의 복원본에서 읽습니다. 호스트 JVM은 시험 묶음의 Linux 라이브러리를 사용하고 KitKat 게스트는 설치 후보에 든 ARM `libDLanes.so`를 사용합니다. 두 실행의 검사 건수가 일치해야 합니다.

| `qualify.py`의 종료 코드 | 뜻 |
|---:|---|
| 0 | 모든 시험을 통과했고 설치 ZIP이 생겼습니다. |
| 1 | 시험이 실패했거나 파일이 목록과 다릅니다. |
| 2 | 명령의 사용법이 잘못됐습니다. |
| 3 | 도구나 입력이 없어 판정하지 못했습니다(`INCOMPLETE`). 합격이 아닙니다. |

통과하면 `$out/package/usb/`에 `_Install.zip`, SafeMode ZIP, `SHA256SUMS`, `qualification.json`과 근거 영수증 4개가 생깁니다. 실패하거나 판정하지 못하면 `_Install.zip`은 없습니다. 입력 확인을 마친 뒤의 시험별 상태는 `$out/qualification.json`에서, 로그는 `$out/tests/`에서 확인합니다.

Linux에서 시험 하나를 직접 실행할 때도 묶음이 필요합니다. `DANPUNG_HISTORY_CHAIN_OUT`에 `test-kit/`이 든 조립 폴더를 지정합니다. 체크아웃의 커밋과 고친 내용이 묶음을 만들 때와 같아야 합니다. Windows에서는 묶음 없이 그 자리에서 컴파일합니다.

**3. 출고 점검을 실행합니다.** `$out/package/usb/` 폴더를 통째로 Windows에 복사하고 [6절](#6-실제-후보와-결과를-연결하기)의 사후 점검을 실행합니다. 정식판은 `--tier official-release`, 시험본은 `--tier fast-test`입니다. 시험 영수증이나 근거 영수증이 없거나 다른 ZIP의 것이면 거절합니다.

**Linux에서만 작업할 때**는 `--assemble-only` 없이 실행합니다. 시험 단계의 입력을 먼저 확인하고 `$out/assembly/`에 조립한 다음 바로 시험합니다. 설치 ZIP의 위치는 같습니다. 원장은 `DANPUNG_CP_HISTORY_LEDGER`로 지정합니다.

```sh
export PYTHONDONTWRITEBYTECODE=1 DANPUNG_VEHICLE_JOBS=auto DANPUNG_CP_JOBS=4
out=$(mktemp -d "$HOME/danpung-native-release.XXXXXXXX")
python3 -I -B toolchain/chain/rebuild.py --native-release \
  --private-dir "$DANPUNG_PRIVATE" --d-native-dir "$DANPUNG_D_NATIVE_DIR" --out "$out"
```

위 예시는 같은 소스로 만든 D-native를 재사용하고 회귀 검사 작업자 수를 4개로 지정합니다. D-native를 새로 컴파일하려면 `--d-native-dir`를 빼고 `DANPUNG_D_NATIVE_DIR`를 해제합니다.

- 정식 구성의 새 설치 기본값은 `projection_climate=on`, `dev=off`, `log=off`입니다. 공통 공조를 켜도 CarPlay S2는 무선 와이드 전체 화면에서만 요청합니다. 업데이트하면 기존 공조 선택과 배치를 유지합니다. `BUILD_RECEIPT.json`에서 `package_variant=native`와 `build_tier=official-release`를 확인합니다. `native_test`와 `test_build`는 없어야 합니다.
- 전체 17단계를 실행합니다. `chain-receipt.json`에서 `native_release=true`와 `stages.package.dex_comparison`의 ARM·Java 대조 63건을 확인합니다. 판정은 `qualification.json`의 `status=PASS`로 합니다. [ZIP별 회귀 영수증](#6-실제-후보와-결과를-연결하기)의 지문도 대조합니다.
- 등록하지 않은 차종의 프로필로는 설치본을 만들지 않습니다. [포팅 절차](PORTING_KO.md#축-5-네이티브-5종-승인과-usb-패키지-조립)의 `package_usb.py --mode external --verification-only`가 만드는 ZIP은 중간 대조용이며 출고본으로 쓸 수 없습니다.

## 6. 실제 후보와 결과를 연결하기

영수증마다 기록하는 내용이 다릅니다. Native의 합격 여부는 `qualification.json`에만 있습니다.

| 파일 | 기록하는 내용 |
|---|---|
| ZIP 안의 `BUILD_RECEIPT.json` | 버전, 커밋, 티어와 내용 지문입니다. Native는 [형식 2](technical/profiles-package.md#receipt-format)이며 빌드한 호스트와 QEMU 결과를 적지 않습니다. |
| `chain-receipt.json` | 조립한 호스트(`host_os`)와 단계별 결과입니다. Native는 `test_state`가 조립 뒤 `pending`, 시험 단계에서 `test-stage`가 됩니다. 이 값은 합격을 뜻하지 않습니다. |
| `qualification.json` | ZIP과 체인의 지문, 커밋, 시험별 상태와 건수, 근거 영수증의 지문입니다. `status=PASS`여야 합니다. |
| `chain-receipt.json`, `cp-history-receipt-native.json`, `suite-receipt.json`, `device-receipt.json` | Native의 근거 영수증입니다. 설치 ZIP과 같은 폴더에 둡니다. |

엄격 회귀는 시험 단계가 ZIP마다 한 번 실행합니다. 같은 ZIP에서 회귀만 다시 실행하려면 아래 명령을 사용합니다. `out`에는 그 ZIP이 `qualification.json`의 `status=PASS`를 받은 시험 단계의 출력 폴더를 지정합니다. 통과하지 않은 체인은 거절합니다. 새 결과는 기존 영수증과 다른 파일에 저장합니다.

```sh
export DANPUNG_HISTORY_CHAIN_OUT="$out"
export DANPUNG_CP_CHAIN_RECEIPT="$out/chain-receipt.json"
(
  set -eu
  set -- "$out"/package/usb/*_Install.zip
  test "$#" -eq 1 && test -f "$1" || exit 1
  python3 -I -B tools/cp_history_check.py --strict-all-engines --jobs auto \
    --archive "$1" --ledger "$DANPUNG_CP_HISTORY_LEDGER" \
    --receipt "$out/cp-history-again.json"
)
```

기대 결과는 `status=PASS`, `strict_all_engines=true`, 전체 변형 통과, 실패·누락·건너뜀·결속 위반·트레이스 오류 0건입니다. 필수 변형과 전체 건수는 후보 영수증에서 읽습니다. [결속표](../tests/core/cp_history_binding.tsv)를 확인합니다. 기존 영수증에 대한 `--verify-receipt`는 신규 회귀와 구분해 기록합니다.

[커밋 귀속 검사](../tools/workflow_preflight.py)는 일반 기여자, GitHub 비공개 주소 및 봇의 이름과 이메일을 확인합니다. 작성자와 커미터는 서로 다를 수 있습니다. 역할별로 빈 값·예시 이름·잘못된 주소를 거부하며 이 결과는 서명 검증이 아닙니다. 잘못된 기준 커밋이나 명시적으로 지정한 빈 커밋 범위도 실패합니다.

**사후 점검**은 제품 변경 커밋 후 설치 ZIP마다 실행합니다. `base`는 최초 기준 커밋, `tier`는 사전 점검과 같은 값입니다. [지문 갱신](#소스를-고쳐-지문이-달라졌을-때) 커밋에서 만든 시험 ZIP에는 `--base-ref <갱신 커밋> --commit-range "$base..HEAD"`를 씁니다. 아래 셸 예시는 해당 호스트에서 `ZIP`을 지정한 경우입니다.

```sh
python3 -I -B tools/workflow_preflight.py --phase postflight --tier "$tier" \
  --base-ref "$base" --commit-range "$base..HEAD" \
  --private-dir "$DANPUNG_PRIVATE" --require-vault --archive "$ZIP" --require-archive
```

```powershell
python -B tools/workflow_preflight.py --phase postflight --tier $tier --base-ref $base --commit-range "$base..HEAD" --private-dir "$vault" --require-vault --archive "$zip" --require-archive
```

- 형식 2의 Native ZIP은 시험 영수증도 대조합니다. 기본값은 ZIP 옆의 `qualification.json`이며 `--qualification`으로 다른 경로를 지정할 수 있습니다. 근거 영수증 4개와 SafeMode ZIP은 ZIP과 같은 폴더에 둡니다. 공개한 `1.0.3-r4` 설치본은 이전 형식이므로 이 옵션 없이 검사합니다. 더 이전 설치본은 그 버전 태그의 도구로 검사합니다.
- 사전·사후 검사는 `PASS`와 `SKIP` 개수를 함께 봅니다. 후보가 없으면 ZIP 옵션을 생략하고 그 이유를 기록합니다. 미커밋 수정은 `git_clean` 실패로 남습니다. 새 커밋이 없으면 빈 `--commit-range`를 전달하지 않습니다.
- `mksh`가 없는 호스트는 셸 문법 검사를 생략할 수 있습니다. Linux에서 `mksh -n`과 QEMU 실행 근거를 구분합니다. 8대 운영 검사, 기능 시험, ① PC·합성, ② 순정 복원, ③ 정차, ④ 주행의 통과 여부를 각각 기록합니다.
- [회귀 지문 범위](../tools/cp_history_check.py)의 `SOURCE_ROOTS`는 `tools/`와 `toolchain/`을 포함합니다. `toolchain/chain/` 등의 README와 도움말 문구도 `BACKEND_ROOTS`에 들어갑니다. 문서 수정 뒤에도 이전 ZIP 검증은 영수증의 **제품 커밋과 동일한 별도 깨끗한 체크아웃**에서 실행합니다. 새 지문이 생긴 작업 트리에 이전 합격을 이월하거나 검사를 통과시키려고 핀을 바꾸지 않습니다.
