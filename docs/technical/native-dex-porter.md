# 순정 ODEX를 직접 변환하는 단풍 네이티브 포터

> **검증 기준** · [아이오닉 6 V040](neev-v040.md)을 포함해 V039 4종과 V040 5종을 확인한다. 각 조합에서 앱 7개의 결과를 비교하므로 설치 영수증과 결속한 체인의 `dex_comparison.java_matches`는 63이어야 한다.

정식판 `1.0.1-r7`의 **Native 범용 설치본**은 국내형 Gen5W V039·V040에서 같은 ZIP을 사용한다. 순정 앱 7개를 차량에서 처리하는 실행 파일은 [`bin/lp-dex-porter`](../../src/kr-livepatch/dex-porter/src/main.rs)다. NEMESIS 1.17.2 이상의 기존 LivePatch `engine=exec` 호출 규약을 사용한다. [Fast와 Universal](profiles-package.md#universal-test)은 이전 방식과의 비교를 위해 빌드 경로를 유지한다. 릴리스에는 정식 설정의 Native 설치본만 첨부한다.

| 구분 | 조립 옵션 | 설치 ZIP | `BUILD_RECEIPT.json`의 설정 |
|---|---|---|---|
| 정식 배포 설정(S2, `dev=off`) | `--native-release` | `Danpung_1.0.1-r7_Native_Install.zip` | `build_tier=official-release`, 시험 표식 없음 |
| 실차 시험 설정(S2, `dev=on`) | `--native-test` | `Danpung_1.0.1-r7_Native_Test_Install.zip` | `build_tier=fast-test`, `test_build=true`, `native_test=true` |

[새 설치 시](../USER_GUIDE_KO.md#native-trial) 두 구성 모두 무선 CarPlay 공조·테마를 켠 상태(S2)로 시작한다. 정식판은 개발 모드와 로그가 꺼져 있고, 시험본은 개발 모드를 켜고 시험 설정 6개를 적용한다. 정식판으로 업데이트하면 저장한 공조·테마 선택을 유지한다. [설치 후크](../../src/d-native/crates/d-core/src/hooks/install.rs)가 `NativeRelease`를 선택하면 [설정 적용 코드](../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs)는 복구 후 `settings.conf`가 없을 때만 두 항목을 켠다. 기본값 복원에는 [공통 기본값](../../packaging/runtime/files/settings-default.conf)인 공조·테마 꺼짐(S0)을 적용한다. 이전 [`0.9.8-r11`](../changelogs/0.9.7-r6_to_0.9.8-r11_KO.md)의 새 설치에서는 공조·테마가 꺼져 있었다(S0).

| 항목 | 두 Native 구성의 공통 사항 |
|---|---|
| 버전 | `package-version=1.0.1.7`, 관리 앱 67, DCore `101r7` |
| 설치 영수증 | `package_variant=native`, `dex_engine=exec`, `fast_delta_count=0`, `native_rule_count=14` |
| 순정 입력 | 앱별 ODEX036 안의 DEX035와 해당 기기의 부팅 의존 파일 16개 |
| 설치 입력 | 정적 ARMv7 실행 파일, `files/dex-native/SHA256SUMS`, `V039`와 `V040` 아래 앱별 `.dnp` 한 개씩 |
| 적용 범위 | `[patch.5..11]`의 GPM·DiPO·Navi·iAP2·PhoneProjection·Bluetooth·BtSettings |
| 그 밖의 패치 | 공유 라이브러리 5개는 기존 [어셈블리 포터](native-assembly-porter.md), `featurexml.cfg`는 `lp-danpung`이 담당 |

Native는 일반 Fast의 `patches/*.lpd`·별칭과 Universal의 `files/porter*`를 싣지 않는다. 차량에서 앱을 변환하는 동안 Java 포터, 이름 캐시, 다른 차종의 완성 DEX, 다른 설치 방식으로의 자동 재시도는 사용하지 않는다. 최종 ODEX 생성에는 순정 KitKat `dexopt`가 필요하다.

<a id="100-r4-개발판의-nemesis-1174-호환성"></a>

### 1.0.0-r4의 NEMESIS 1.17.4 호환성

[NEMESIS 1.17.4 저장소 이전](https://github.com/xwtk/hmg_nemesis/blob/v1.17.4/NEMESIS%20Source/native/storage.c) 후에는 `/data/nemesis/apps`가 `/data/nemesis/storage/apps`를 가리킬 수 있다. 이전을 보류한 기기는 원래 디렉터리를 유지한다. 단풍은 버전 문자열로 경로를 추정하지 않는다. 설치 후크와 서비스는 기존 디렉터리 또는 공식 절대 링크를 확인한다. [DCore](../../src/d-native/crates/d-core/src/hooks/mod.rs)는 디렉터리 핸들을 고정해 대상의 각 경로 성분을 열고 소유자와 쓰기 권한을 확인한다. 추가 링크, 상대 경로, 임의 대상은 거부한다. 설치 전 후크는 패키지 작업 디렉터리를 계속 사용한다.

부팅 의존 ODEX 16개의 순서와 서명은 기존처럼 대조한다. [부팅 클래스 리더](../../src/kr-livepatch/dex-porter/src/reader.rs)는 각 파일의 인덱스와 참조를 검사한 후 클래스 계층과 인스턴스 필드·가상 메서드 배치에 필요한 정보만 유지한다. 앱 간에 쓰기 가능한 캐시를 공유하지 않는다. NEMESIS가 병렬로 실행하는 각 작업은 기존 14개 편집 규칙 전체와 결속된 실행 파일을 사용한다. 따라서 하나의 규칙을 바꿔도 다른 앱의 실행 파일 캐시 키가 달라질 수 있다.

[설치 시 출력 검사](../../src/kr-livepatch/dex-porter/src/device.rs)는 `dexopt` 종료 후 원본 DEX의 서명·헤더, 부팅 의존 항목 16개의 순서와 서명, 클래스 정의와 검증 표시를 대조한다. 사전 검증을 통과한 클래스가 하나도 없거나 정의가 예상 범위 밖으로 바뀌면 출력을 게시하지 않는다. 별도 라이브러리가 필요한 클래스는 검증이 지연될 수 있다. 로그의 `verified`와 `deferred`는 각각 사전 검증 표시가 있는 클래스와 없는 클래스의 수다. 실제 로드 가능 여부는 해당 라이브러리가 있는 환경에서 별도로 확인한다. 임시 파일을 동기화한 뒤 같은 파일 핸들에서 16 KiB씩 원문과 대조하고 대상 파일을 교체한다.

## 빌드 호스트와 차량의 역할

### 호스트에서 세대별 편집 규칙 만들기

1. [빌드 체인](../../toolchain/chain/rebuild.py)이 순정 입력과 단풍 소스를 검증한다. 세대별 기준은 NEEV V039·V040이다. [편집 규칙 컴파일러](../../toolchain/dex_porter/patch_source.py)는 두 기준 ODEX를 Rust로 최적화 해제하고, 기존 지문 팩의 텍스트 편집 명세(`N`·`F`·`A`·`K`·`H`)를 읽는다. 이 명세의 확장자는 `.delta`다. Fast의 이진 LPD1과 형식 및 용도가 다르다.
2. 빌드 PC에서만 baksmali와 smali를 사용한다. 기존 명령의 출처 주소를 임시 행 정보로 기록해 새 클래스와 편집 메서드 조각을 조립한다. [Rust 컴파일러](../../src/kr-livepatch/dex-porter/src/rules.rs)가 보존할 기존 명령과 참조 피연산자를 비우고, 복사 구간과 레지스터·분기 위치 보정값, 메서드 문맥 SHA-256, 단풍 코드가 참조할 순정 선언을 기록한다. 임시 조립 파일은 배포하지 않는다.
3. `DNP1` 파일은 형식 표시, 압축 전 길이, 본문 SHA-256, DEFLATE 본문으로 구성된다. 본문에는 편집 명세와 빈 구간이 있는 DEX 조각이 들어간다. 차량에서 순정 파일을 읽어야 완전한 앱을 만들 수 있다.
4. [ARM 빌더](../../toolchain/dex_porter/native_dex.py)는 정렬된 규칙 14개의 지문 목록에서 SHA-256을 계산해 버전과 함께 실행 파일에 넣는다. NEMESIS의 [실행기 캐시 키](profiles-package.md#21-nemesis-livepatchc의-chain_key-캐시-함정과-4-kib-rodata-각인)에 외부 규칙 변경도 반영된다. 실행 파일까지 더한 15행의 지문 목록은 `files/lp/manifest-dex.txt`의 `porter-pack`과 대조한다.

개발 저장소의 NEEV 기준 델타 검증과 Java 포터 비교는 기존 빌드 체인에 남아 있다. Native 규칙 컴파일러의 입력은 두 순정 시스템과 텍스트 편집 명세로 한정한다. Java가 차종별로 복원한 DEX는 대조할 때만 읽는다. Native 조립에서는 전체 Fast 델타 47개를 생성하지 않는다.

### 차량에서 원본을 읽어 ODEX 만들기

1. [DCore 설치 전 검사](../../src/d-native/crates/d-core/src/hooks/porter.rs)는 기존 제품명·활성 모델·API·오디오 검사와 함께 7개 패치의 실행기, 두 세대의 규칙 14개, ARM 실행 파일을 확인한다. 한쪽 세대라도 파일이 빠지거나 다른 포터와 섞이면 중단한다.
2. [실행기](../../src/kr-livepatch/dex-porter/src/device.rs)는 `ro.build.product`에서 세대를 읽고 앱별 규칙의 지문을 다시 확인한다. [입력 검사](../../src/kr-livepatch/dex-porter/src/binary.rs)는 ODEX와 내장 DEX의 길이·체크섬, 부팅 파일 목록과 의존 서명을 검사한다.
3. [클래스 계층](../../src/kr-livepatch/dex-porter/src/hierarchy.rs)과 [레지스터 자료 흐름](../../src/kr-livepatch/dex-porter/src/deodex.rs)으로 Dalvik 최적화 명령의 원래 필드와 메서드를 복원한다. [이름 대조](../../src/kr-livepatch/dex-porter/src/link.rs)는 같은 소유 클래스와 호출 서명에서 명령·상수·예외 처리 위치를 대조한다. 짧은 지역 식별자의 차이는 명령 위치별 일대일 대응이 성립할 때만 허용한다.
4. 대상 차량에서 읽은 명령을 비워 둔 구간에 넣고 [DEX 작성기](../../src/kr-livepatch/dex-porter/src/writer.rs)가 색인·오프셋·주석·디버그 정보와 헤더를 다시 쓴다. 순정 `dexopt` 실행 후 최적화 결과를 검사하고 재독출이 일치한 임시 파일을 출력 위치에 게시한다.

설치 선택자는 같은 버전의 Universal과 같다. 등록 9개 조합에서의 일치로 미등록 펌웨어의 성공을 보장할 수 없다. 이름과 함께 호출 서명·명령 구조·상수·리소스 ID가 바뀐 경우, 새 부팅 파일 구성이 필요한 경우, 여러 메서드가 같은 후보로 남는 경우에는 별도 대조가 필요하다. 여러 패키지가 같은 앱을 연이어 수정하는 구성은 검증 범위에서 제외한다. V041 이상은 설치를 거부한다.

## 재현과 검증

[호스트별 빌드 절차](../BUILD_HOSTS_KO.md)에 따라 JDK 17, Android API 18, Rust와 정적 ARMv7 musl 대상, QEMU, 두 세대의 순정 입력 9종과 CP 원장을 준비한다. 아래 명령은 저장소 루트에서 정식 설정의 Native 한 개를 조립한다. `$out`은 새 디렉터리, `$native`는 현재 소스로 검증한 D-native 산출물이다.

```sh
cargo test --locked --offline --features tools --manifest-path src/kr-livepatch/dex-porter/Cargo.toml
PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/chain/rebuild.py \
  --native-release --private-dir "$vault" --d-native-dir "$native" --out "$out"
```

실차 시험 설정은 `--native-release`를 `--native-test`로 바꾸고 다른 출력 경로를 지정한다. 두 옵션 모두 전체 17단계를 실행한다. 정식 설정에서는 `chain-receipt.json`의 `native_release=true`를 확인하고, `package/usb/`의 설치 ZIP에서 `BUILD_RECEIPT.json`의 버전·커밋·설정·내용 지문을 확인한다.

Windows에서 편집·단위 검사를 할 때는 `py -3.13 -B -m unittest tests.porting.test_native_dex -v`로 규칙과 패키지 계약을 확인할 수 있다. 전체 조립과 ARM 실행은 Linux 또는 WSL에서 수행한다.

- **호스트 검사**는 후보 모호성·편집 문맥·참조 선언·잘린 입력과 손상된 규칙을 포함한다.
- **순정 복원 검사**는 NEEV·AX1·NX4·CEEV의 두 세대와 CVEV V040을 각각 확인한다. [비교기](../../toolchain/dex_porter/native_dex.py)는 후보 ZIP에서 꺼낸 실행 파일을 QEMU로 실행해 DEX 전 바이트를 Java `serve` 결과와 대조한다. `chain-receipt.json`의 `stages.package.dex_comparison`에서 63개 결과와 지문을 확인한다. CP 회귀에는 ARM이 출력한 DEX를 사용한다.
- **엄격 CarPlay 회귀**는 각 설치 ZIP과 해당 ARM 복원 결과에 대해 실행한다. `stages.package.cp_history`가 `passed`인지 확인하고 [ZIP과 회귀 영수증](../BUILD_HOSTS_KO.md#6-실제-후보와-결과를-연결하기)의 지문을 대조한다.
- **실차 검사**에는 실제 헤드유닛에서의 설치·재시작·AA/CP 연결과 주행 확인이 필요하다. 호스트·ARM 에뮬레이션 결과는 이 항목에 포함하지 않는다.
