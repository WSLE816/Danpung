# 개발 도구와 구성요소 빌드

먼저 [운영체제별 작업 절차](../docs/BUILD_HOSTS_KO.md)에서 호스트와 필요한 입력을 확인합니다. 아래 명령은 공개 저장소 루트에서 실행합니다. 구성요소를 확인할 때는 순정 바이너리 없이 해당 도구만 실행할 수 있습니다. 설치 ZIP이 필요하면 [클린룸 체인](chain/README.md)으로 진행합니다.

| 목표 | Windows x86-64 | Linux x86-64 · WSL2 Ubuntu | macOS |
|---|---|---|---|
| 관리 앱 APK 검증·빌드 | Windows용 AAPT2 사용 | Linux용 AAPT2 사용 | [빌더](manager/build.py)가 지원하는 두 호스트 중 하나로 위임 |
| Java 도우미 JAR 3종 | JDK 17 + D8 | JDK 17 + D8 | 동일한 JDK와 해시가 맞는 SDK·R8 JAR로 개별 확인 가능. macOS 재현 결과는 미확인 |
| D-native·DEX·네이티브 조립, Native `_Verification.zip`, 지문 갱신 | Windows에서 우선 반복. 정적 검증 | 조립 가능 | Linux x86-64 환경에서 실행 |
| ARM 실행, 엄격 CP 회귀, Native 시험 단계 | WSL2 또는 별도 Linux 호스트에서 실행 | 전체 검증 지원 | Linux x86-64 환경에서 실행 |

## Android 환경 준비

Python 3.11 이상과 `javac`를 포함한 JDK 17을 준비합니다. `java -version`과 `javac -version`을 모두 확인합니다. 체인의 자동 JDK 탐색과 달리 관리 앱과 도우미를 직접 빌드하면 기본값은 PATH의 `java`입니다. 필요한 경우 `--java`로 JDK 17의 실행 파일을 지정합니다.

[Android SDK](https://developer.android.com/tools/sdkmanager)의 API 18 플랫폼 리비전 3을 설치한 뒤 `ANDROID_HOME`을 SDK 루트로 설정합니다. 승인된 `android.jar`가 이미 있으면 아래 예시의 `--android-jar` 경로만 맞춰도 됩니다. 차량의 실행 환경은 API 19입니다.

Windows PowerShell에서 SDK와 Android 도구를 처음 준비할 때 다음 명령을 사용합니다.

```powershell
sdkmanager "platforms;android-18"
python -B toolchain/manager/build.py fetch
```

Linux 또는 WSL에서는 현재 Python 환경을 확인하고 다음 명령을 사용합니다.

```bash
export PYTHONDONTWRITEBYTECODE=1
sdkmanager "platforms;android-18"
python3 -I -B toolchain/manager/build.py fetch
```

`fetch`가 받는 파일은 R8 8.3.37(D8 포함)과 호스트별 AAPT2 8.3.2-10880808 JAR입니다. 두 파일의 SHA-256을 검사합니다. 기본 캐시는 `~/.cache/danpung/android`입니다. `XDG_CACHE_HOME`을 지정하면 그 아래 `danpung/android`를 사용합니다. 관리 앱의 `--cache`는 Android 도구 폴더 자체를 받습니다. macOS에서 `fetch`는 Linux용 AAPT2를 선택하므로 실행하지 않습니다. [도구 지문](manager/release.json) · [Windows AAPT2 지문](manager/build.py) · [R8/D8](https://r8.googlesource.com/r8/+/refs/heads/main/README.md) · [AAPT2](https://developer.android.com/tools/aapt2)

## 관리 앱

[관리 앱 소스](manager/app)의 `Bridge`는 허용 목록에 있는 작업을 설치된 단풍 서비스에 요청합니다. 변경 전 `verify`로 [현재 체크아웃의 서명본](../artifacts/DanpungManager.apk)을 확인합니다. APK 전체와 인증서의 SHA-256, 재빌드한 DEX·매니페스트·리소스 테이블·아이콘 4개를 [release.json](manager/release.json)과 대조합니다. 검증과 서명 전 빌드에는 개인키가 필요하지 않습니다.

Windows PowerShell에서 새 출력 경로를 만듭니다.

```powershell
$androidJar = Join-Path $env:ANDROID_HOME 'platforms/android-18/android.jar'
$work = Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString())
New-Item -ItemType Directory -Path $work | Out-Null
python -B toolchain/manager/build.py verify --android-jar $androidJar
if ($LASTEXITCODE -ne 0) { throw '관리 앱 기준 검증 실패' }
python -B toolchain/manager/build.py build --android-jar $androidJar --output "$work/unsigned.apk"
```

Linux 또는 WSL에서 같은 작업을 실행합니다.

```bash
export PYTHONDONTWRITEBYTECODE=1
android_jar="$ANDROID_HOME/platforms/android-18/android.jar"
work="$(mktemp -d)" || exit 1
python3 -I -B toolchain/manager/build.py verify --android-jar "$android_jar" || exit 1
python3 -I -B toolchain/manager/build.py build --android-jar "$android_jar" --output "$work/unsigned.apk"
```

관리 앱 소스를 변경하면 기존 서명본과 차이가 날 수 있습니다. `build`로 차이를 검토한 뒤 서명이 필요한 경우에만 `DANPUNG_PRIVATE`를 지정합니다. 다음은 Linux에서 v1 서명하는 예입니다. Windows도 같은 인자 이름을 사용합니다. 비밀번호는 파일 경로만 전달하며 내용과 그 해시를 기록하지 않습니다.

```bash
keys="$DANPUNG_PRIVATE/keys/danpung-control"
python3 -I -B toolchain/manager/build.py sign \
  --android-jar "$android_jar" --output "$work/DanpungManager.apk" \
  --keystore "$keys/control-ui.jks" --password-file "$keys/signing-password.txt"
```

기본 서명은 `jarsigner` 방식입니다. `--apksigner`로 승인된 Android Build Tools 35.0.0의 `apksigner.jar`를 지정할 수 있습니다. 두 경로 모두 서명 결과와 인증서를 검사합니다. 새 APK를 배포할 때는 서명 연속성과 릴리스 지문을 확인합니다.

## 런타임 도우미 세 종

[도우미 빌더](components/build.py)는 Java 7 호환 소스를 JDK 17로 컴파일하고 D8로 변환합니다. 단독 빌드에는 ARM 교차 컴파일러가 필요하지 않습니다. 위에서 준비한 JDK·SDK·R8을 그대로 사용합니다.

```powershell
python -B toolchain/components/build.py all --android-jar $androidJar --output "$work/components" --check-release
```

```bash
PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/components/build.py all \
  --android-jar "$android_jar" --output "$work/components" --check-release
```

| 구성요소 | 빌드 선택자 | 용도 |
| --- | --- | --- |
| `dp-manager/DClimateBinder.jar` | `climate-binder` | `DCore climate`가 감독하는 OEM 공조 바인더 브리지 |
| `dp-usbwifi/provider.jar` | `provider` | 내장 Wi-Fi와 외부 USB 액세스 포인트의 준비 상태와 서비스 요청 처리 |
| `dp-manager/pattern.jar` | `pattern` | 정차 상태의 클러스터 표시 시험. 컴파일용 시그니처 선언은 출력 DEX에서 제외 |

`--output`에는 아직 존재하지 않는 디렉터리를 지정합니다. `all` 대신 선택자 하나를 쓸 수 있습니다. `--check-release`는 [기준 바이너리 지문](../packaging/binary-pins.json)과 대조합니다. 변경 후보를 만들 때는 이 옵션을 빼고 새 경로를 지정합니다. 별도의 R8을 사용할 때는 `--r8`로 지정합니다.

## 포팅용 도구

| 도구 | 기준 입력과 용도 |
| --- | --- |
| Zig 0.17.1 | 네이티브 공조/테마 세그먼트 컴파일러. Linux x86-64 아카이브의 SHA-256은 `3581863e3cbcfd0fce0efc682ce7e9e93da96668a977791d356a26d2a7e9b17a`이다. [Zig 다운로드](https://ziglang.org/download/) |
| Rust 1.98.1 | `lp-danpung`(`src/kr-livepatch/rust/`)과 네이티브 5종 전담 실행기 `lp-native-porter`(`src/kr-livepatch/native-porter/`) 두 제품 크레이트를 `armv7-unknown-linux-musleabi`와 `i686-unknown-linux-musl`로 빌드한다. Rust 배포판의 musl CRT와 LLD로 정적 링크하며 ELF의 ARM EABI5·인터프리터 부재·스택 속성과 실행 결과를 확인한다. D-native와 `lp-dex-porter`도 같은 버전으로 빌드한다. Windows용 사본은 `rebuild.py fetch-tools`가 [고정한 지문](chain/fetch_tools.py)으로 설치한다. |
| GNU binutils 2.42 · QEMU user 8.2.2 | ARM 바이너리를 조립·링크하고 사용자 모드에서 동작을 검사한다. |
| smali, baksmali, dexlib2 2.5.2 | 대상 Android DEX 명령과 클래스 구조를 대조할 때 사용한다. 기준 Ubuntu 패키지명은 `libsmali-java`이다. |
| `NEMESIS 1.17.2` `porter` (`toolchain/chain/porter/`) | `version=1.3` `engine=dex` 지문 팩(`fp/*.{zip,ids}`, `delta/*.delta`, `ref/*.res`) 생성·검증기(`antlr3`/`stringtemplate`/dexlib2 기반, AGPL-3.0). |
| bsdiff4 1.3.1 | 개발자가 준비한 원본과 수정본 간의 `LPD1` 바이너리 차이를 계산한다. [Python 의존성](../tools/requirements.txt) |
| mksh 59c | Android 셸 스크립트의 문법을 검사한다. |

Linux 개발환경의 `rustup`을 사용할 때 차량 실행기 두 종(`bin/lp-danpung`, `bin/lp-native-porter`)의 재현·검증 명령은 다음과 같다. `--rustc`에는 해당 도구 체인의 실제 컴파일러를 전달한다. 바이너리 명세는 Rust 커밋, LLVM 버전, 두 컴파일 타깃 및 소스 지문을 기록한다.

```sh
export PYTHONDONTWRITEBYTECODE=1
rustup toolchain install 1.98.1 --profile minimal
rustup target add --toolchain 1.98.1 armv7-unknown-linux-musleabi i686-unknown-linux-musl
cargo +1.98.1 fetch --locked --manifest-path src/kr-livepatch/rust/Cargo.toml
cargo +1.98.1 fetch --locked --manifest-path src/kr-livepatch/native-porter/Cargo.toml
python3 -I -B tools/build-lp-danpung.py --rustc "$(rustup which --toolchain 1.98.1 rustc)" --verify
python3 -I -B tools/build-native-porter.py --rustc "$(rustup which --toolchain 1.98.1 rustc)" --verify
```

차종에 맞춘 관리 코드를 수정하고 소스에서 새 DEX와 델타를 만드는 경로는 합성 계기판 예제로 실행할 수 있다. 실제 포트에서는 대상 펌웨어와 런타임 API도 확인한다. [관리 코드 포팅](managed/README.md)

## 종단 간 클린룸 체인 리빌드 (`toolchain/chain/`)

[체인 안내](chain/README.md)에서 입력, 단계별 산출물, 실행 명령, Windows ZIP의 Linux 검증 범위를 확인합니다. 현재 소스의 버전은 [release.json](../packaging/release.json)과 [관리 앱 메타데이터](manager/release.json)에서 읽습니다. [정식 변경 기록](../docs/CHANGELOG_KO.md)의 버전은 개발 HEAD와 다를 수 있습니다.

- **실차 시험본**은 `rebuild.py`의 기본값이며 `--native-test`를 지정한 것과 같습니다. **정식판**은 `--native-release`를 지정해야 합니다. 둘 다 조립한 뒤 [`qualify.py`](chain/qualify.py)로 시험합니다. 설치 ZIP은 시험을 통과한 뒤 생깁니다. [조립과 시험 절차](../docs/BUILD_HOSTS_KO.md#d-정식-출고)
- **소스 변경으로 기준 지문이 달라지면** `rebuild.py --refresh-pins`로 새 지문을 만들고 `refresh_pins.py apply`로 적용합니다. [갱신 순서](../docs/BUILD_HOSTS_KO.md#소스를-고쳐-지문이-달라졌을-때)
- 시험 단계가 요구하는 회귀 시험 ID는 [필수 목록](../tests/core/cp_history_required.txt)에서 확인하고, 실제 통과 수는 ZIP의 영수증에서 읽습니다.

### Linux·WSL에서 검증 시간 줄이기

- 차종별 재현은 CPU 4개와 남은 메모리 3 GB마다 한 대씩, 최대 8대를 함께 실행합니다(`DANPUNG_VEHICLE_JOBS=auto`, 기본값). `1`~`4`를 지정하면 그 수만 실행합니다. [porter_stage.py](chain/porter_stage.py)가 7개 앱과 프레임워크 입력 전체의 지문이 같은 차종의 결과를 재사용합니다.
- `DANPUNG_LPD_CACHE=1`은 동일한 순정 바이트와 LPD1 델타의 복원을 프로세스 안에서 재사용합니다. 한 항목은 입력·출력 합계 8 MiB 이하이고 최대 32개를 보관합니다.
- `DANPUNG_CP_JOBS=auto` 또는 회귀 명령의 `--jobs auto`는 Linux에서 ZIP당 최대 6개 워커를 사용합니다. 병렬 실행에는 사용자·네트워크 네임스페이스와 `unshare`, `ip`, `setpriv`가 필요합니다. 사용할 수 없는 환경은 `1`로 직렬 실행합니다.
