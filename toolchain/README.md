# 개발 도구와 구성요소 빌드

관리 앱, USB Wi-Fi 도우미, 주차 상태에서 사용하는 클러스터 시험 도구는 Android SDK와 GNU 교차 컴파일러로 빌드할 수 있다. 아래 명령은 저장소 최상위의 Linux x86-64 셸에서 실행한다. Windows에서는 WSL2 Ubuntu를 사용할 수 있다.

## Android 환경 준비

Python 3.11 이상, 컴파일러가 포함된 OpenJDK 17, Android SDK 명령줄 도구를 설치한다. `java -version`으로 JDK를 확인한다. 배포본을 재현한 환경은 Ubuntu 24.04, Python 3.12, OpenJDK 17.0.20.1이다. Android SDK의 `ANDROID_HOME`을 설치 디렉터리로 지정하고 API 18, 플랫폼 리비전 3을 설치한다. SDK 관리자가 표시하는 사용 조건을 검토한다. [Android sdkmanager](https://developer.android.com/tools/sdkmanager)

```sh
sdkmanager "platforms;android-18"
python3 -B toolchain/manager/build.py fetch
```

`fetch`는 Google Maven에서 R8 8.3.37(D8 포함)과 Linux AAPT2 8.3.2-10880808을 받아 SHA-256을 검사한다. 기본 저장 위치는 `~/.cache/danpung/android`이고 `XDG_CACHE_HOME` 또는 `--cache`로 바꿀 수 있다. 다운로드한 파일은 일반 개발 도구 캐시에 보관한다. 매 빌드에서 API 18의 `android.jar`와 사용 도구의 해시를 대조한다. [도구 지문](manager/release.json) · [R8/D8](https://r8.googlesource.com/r8/+/refs/heads/main/README.md) · [AAPT2](https://developer.android.com/tools/aapt2)

## 관리 앱

관리 앱의 Java 코드, 매니페스트, 아이콘은 [manager/app](manager/app)에 있다. `Bridge`는 허용 목록에 있는 작업을 설치된 단풍 서비스에 요청한다. 설정 화면을 수정한 뒤 `build`로 서명 전 APK를 만들 수 있다. 원본과의 일치 여부는 `verify`로 확인한다.

서명 또는 체인 빌드를 실행할 때는 `DANPUNG_PRIVATE`를 비공개 보관소의 절대 경로로 설정한다.

```sh
python3 -B toolchain/manager/build.py verify
python3 -B toolchain/manager/build.py build --output build/manager/unsigned.apk
python3 -B toolchain/manager/build.py sign --output build/manager/DanpungManager.apk \
  --keystore "$DANPUNG_PRIVATE/keys/danpung-control/control-ui.jks" \
  --password-file "$DANPUNG_PRIVATE/keys/danpung-control/signing-password.txt"
```

`verify`는 공개 서명본 전체의 SHA-256을 확인하고 재빌드한 DEX, 매니페스트, 리소스 테이블, 아이콘 네 개의 바이트를 서명본과 각각 대조한다. `sign`(또는 `build`에 `--keystore`/`--password-file` 지정)은 API 17 호환 v1(`SHA1withRSA`/`SHA1`) `jarsigner` 서명과 `aapt2 dump badging`·무권한·인증서 지문 검사를 함께 수행한다. `--java`, `--android-jar`, `--r8`, `--aapt2`로 도구나 SDK 파일을 직접 지정할 수 있다. [서명된 관리 앱](../artifacts/DanpungManager.apk)

## 런타임 도우미 세 종

Ubuntu 24.04의 GNU ARM 교차 컴파일러와 binutils를 설치한다. 기준 도구는 GCC 13과 binutils 2.42다. Java 전용 구성요소를 선택하면 ARM 도구가 필요하지 않다. 정확한 바이트를 재현할 때는 패키지 리비전과 개별 실행 파일의 지문까지 대조한다. [도구 버전과 SHA-256](linux-inputs.json)

```sh
sudo apt install gcc-13-arm-linux-gnueabi binutils-arm-linux-gnueabi
python3 -B toolchain/components/build.py all --output build/components --check-release
```

| 구성요소 | 빌드 선택자 | 용도 |
| --- | --- | --- |
| `dp-usbwifi/provider.jar` | `provider` | 내장 Wi-Fi 및 외부 USB 액세스 포인트(`bin/DCore netlink-ap` 커널 질의 포함)의 준비 상태와 전용 서비스 요청을 처리한다. |
| `dp-manager/pattern.jar` | `pattern` | 주차 상태의 클러스터 표시 시험을 담당한다. 컴파일에 쓰는 시그니처 선언은 출력 DEX에서 제외한다. |

`--output`에는 새 디렉터리를 지정한다. 각 도우미는 실제 패키지에서 사용하는 같은 상대 경로로 생성된다. 기준판 검증에는 `--check-release`를 사용한다. 수정한 소스는 이 옵션을 빼고 다른 디렉터리에 빌드한다. 지정한 도구 경로를 쓰려면 Java 쪽은 `--java`, `--r8`, `--android-jar`, GNU 쪽은 `--cc1`과 `--arm-prefix`를 사용한다. [기준 바이너리 지문](../packaging/binary-pins.json)

## 포팅용 도구

| 도구 | 기준 입력과 용도 |
| --- | --- |
| Zig 0.17.1 | 네이티브 공조/테마 세그먼트 컴파일러. Linux x86-64 아카이브의 SHA-256은 `3581863e3cbcfd0fce0efc682ce7e9e93da96668a977791d356a26d2a7e9b17a`이다. [Zig 다운로드](https://ziglang.org/download/) |
| Rust 1.98.1 | `lp-danpung`(`src/kr-livepatch/rust/`, 템플릿 `530,864 B`)과 네이티브 5종 전담 실행기 `lp-native-porter`(`src/kr-livepatch/native-porter/`, 템플릿 `565,236 B`) 두 제품 크레이트를 `armv7-unknown-linux-musleabi`와 `i686-unknown-linux-musl`로 빌드한다. Rust 배포판의 musl CRT와 LLD로 정적 링크하며 ELF의 ARM EABI5·인터프리터 부재·스택 속성과 실행 결과를 확인한다. |
| GNU binutils 2.42 · QEMU user 8.2.2 | ARM 바이너리를 조립·링크하고 사용자 모드에서 동작을 검사한다. |
| smali, baksmali, dexlib2 2.5.2 | 대상 Android DEX 명령과 클래스 구조를 대조할 때 사용한다. 기준 Ubuntu 패키지명은 `libsmali-java`이다. |
| `NEMESIS 1.17.2` `porter` (`toolchain/chain/porter/`) | `version=1.3` `engine=dex` 지문 팩(`fp/*.{zip,ids}`, `delta/*.delta`, `ref/*.res`) 생성·검증기(`antlr3`/`stringtemplate`/dexlib2 기반, AGPL-3.0). |
| bsdiff4 1.3.1 | 개발자가 준비한 원본과 수정본 간의 `LPD1` 바이너리 차이를 계산한다. [Python 의존성](../tools/requirements.txt) |
| mksh 59c | Android 셸 스크립트의 문법을 검사한다. |

Linux 개발환경의 `rustup`을 사용할 때 차량 실행기 두 종(`bin/lp-danpung`, `bin/lp-native-porter`)의 재현·검증 명령은 다음과 같다. `--rustc`에는 해당 도구 체인의 실제 컴파일러를 전달한다. 바이너리 명세는 Rust 커밋, LLVM 버전, 두 컴파일 타깃 및 소스 지문을 기록한다.

```sh
rustup toolchain install 1.98.1 --profile minimal
rustup target add --toolchain 1.98.1 armv7-unknown-linux-musleabi i686-unknown-linux-musl
cargo +1.98.1 fetch --locked --manifest-path src/kr-livepatch/rust/Cargo.toml
cargo +1.98.1 fetch --locked --manifest-path src/kr-livepatch/native-porter/Cargo.toml
python3 -I -B tools/build-lp-danpung.py --rustc "$(rustup which --toolchain 1.98.1 rustc)" --verify
python3 -I -B tools/build-native-porter.py --rustc "$(rustup which --toolchain 1.98.1 rustc)" --verify
```

차종에 맞춘 관리 코드를 수정하고 소스에서 새 DEX와 델타를 만드는 경로는 합성 계기판 예제로 실행할 수 있다. 실제 포트에서는 대상 펌웨어와 런타임 API도 확인한다. [관리 코드 포팅](managed/README.md)

## 종단 간 클린룸 체인 리빌드 (`toolchain/chain/`)

로컬 순정 펌웨어(`$DANPUNG_PRIVATE/stock/...`), 공개 2층 관리 앱 베이스 델타 5종(AA 네이티브 중간 베이스는 순정과 소스에서 직접 조립하며 [`base-deltas/`](../profiles/hyundai/neev/kor/260902/base-deltas) 이력을 함께 보존한다), 클린룸 체인 명세([`chain-specs/`](../profiles/hyundai/neev/kor/260902/chain-specs))를 결합해 **정식 릴리스 빌드(기본 엄격 모드)** 또는 **NEEV 실차 테스트 빌드(`--neev-fast-test`)**를 실행한다. [종단 간 체인 리빌드 안내](chain/README.md)

- **정식 릴리스 빌드 (17단계).** V039 4종과 V040 3종에서 7개 관리 DEX와 5개 네이티브 출력을 확인합니다. Fast는 정확한 24선택자와 34개 관리 델타를 사용합니다. Universal은 30선택자와 두 세대의 28파일 팩을 담고 설치 전에 한 팩을 선택합니다. 두 설치 ZIP에 누적 CarPlay 필수 변형 146개와 전체 출고 결속 검사를 적용합니다.
- **실차 시험 빌드.** NEEV 단독은 8선택자·14델타, NEEV+AX1은 16선택자·28델타입니다. [V040 빌드와 설치 절차](../docs/technical/neev-v040.md)

```sh
python -B toolchain/chain/rebuild.py fetch-tools
# 정식 릴리스 빌드 (기본 엄격 모드 · 7프로필 Fast/Universal 및 146변형 출고 게이트)
python -B toolchain/chain/rebuild.py --private-dir "$DANPUNG_PRIVATE" --out /tmp/danpung-chain
# NEEV 실차 시험 빌드 (V039·V040용 14델타)
python -B toolchain/chain/rebuild.py --neev-fast-test --private-dir "$DANPUNG_PRIVATE" --out /tmp/danpung-neev-fast
```

## 클린룸 체인 검증 범위

각 설치 ZIP의 세 외부 멤버와 내부 빌드 커밋, 배포 입력 지문을 대조합니다. 엄격 회귀에는 그 ZIP과 같은 클린룸 복원 결과가 필요합니다. [체인 구현](chain/rebuild.py) · [후보 검증 범위](../docs/VERIFICATION_KO.md)

### Linux·WSL에서 검증 시간 줄이기

정식 체인 명령 앞에 `DANPUNG_VEHICLE_JOBS=4 DANPUNG_LPD_CACHE=1`을 붙이면 세대별 차종 검사를 최대 4개씩 병렬 실행하고, 동일한 순정 바이트와 LPD1 델타의 복원 결과를 프로세스 안에서 재사용합니다. 차종별 포터 출력과 Dalvik 검사는 각 프로필에서 실행합니다. 병렬 차종 수는 1~4이며 기본값은 1입니다. 복원 캐시는 기본적으로 꺼져 있습니다. 켜면 입력 두 개와 결과의 합이 8 MiB 이하인 항목을 최대 32개 보관합니다.

기존 후보를 검증할 때는 제품 커밋을 체크아웃하고 `DANPUNG_HISTORY_CHAIN_OUT`과 `DANPUNG_CP_CHAIN_RECEIPT`를 그 후보의 복원 디렉터리와 체인 영수증에 맞춥니다. 다음 명령은 `USB_DIR`에 있는 Fast·Universal 설치 ZIP을 각각 실행해 `RECEIPT_DIR`에 두 영수증을 만듭니다. `DANPUNG_CP_HISTORY_LEDGER`에는 해당 릴리스의 비공개 사건 원장을 지정합니다.

```sh
for variant in Fast Universal; do
  PYTHONDONTWRITEBYTECODE=1 python3 -I -B tools/cp_history_check.py --strict-all-engines --jobs 5 \
    --archive "$USB_DIR/Danpung_0.9.7-r4_${variant}_Install.zip" \
    --ledger "$DANPUNG_CP_HISTORY_LEDGER" --receipt "$RECEIPT_DIR/cp-history-${variant}.json" || exit 1
done
```

`--jobs` 또는 `DANPUNG_CP_JOBS`로 한 ZIP에 배정할 회귀 워커 수를 지정합니다. 기본값 1은 직렬 실행입니다. 병렬 실행에는 Linux 사용자·네트워크 네임스페이스와 `unshare`, `ip`, `setpriv`가 필요합니다. 각 워커는 독립된 루프백에서 시험과 컴파일·파일 읽기 추적을 수행합니다. 상위 검사기가 수집된 시험 ID와 각 워커의 결과·추적 기록을 합쳐 해당 ZIP의 결속을 판정합니다.

Linux에서 `DANPUNG_CP_JOBS`를 2 이상으로 설정하고 정식 두 ZIP을 함께 조립하면 `package_usb.py`가 Fast와 Universal 검사를 동시에 시작합니다. 예를 들어 값 5는 ZIP당 5개, 두 ZIP 합계 최대 10개 워커입니다. 각 ZIP은 별도의 임시 디렉터리와 Cargo 출력 경로를 사용합니다. 두 출고 영수증이 모두 통과하고 ZIP의 SHA-256과 일치해야 패키저가 결과 디렉터리를 게시합니다.
