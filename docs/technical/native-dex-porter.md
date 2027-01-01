# 순정 ODEX를 직접 변환하는 단풍 네이티브 포터

> **검증 기준** · [아이오닉 6 V040](neev-v040.md)을 포함해 V039 4종과 V040 5종을 확인한다. 각 조합에서 앱 7개의 결과를 비교하므로 설치 영수증과 결속한 체인의 `dex_comparison.java_matches`는 63이어야 한다.

정식판 `1.0.5-r9`는 국내형 Gen5W에서 **Native 설치 ZIP 한 개**를 사용한다. [차량 포터](../../src/kr-livepatch/dex-porter/src/main.rs)는 NEMESIS 1.17.4 이상의 `engine=exec` 규약으로 순정 앱 7개를 각각 변환한다. 이전 [Fast와 Universal](profiles-package.md) 설치본은 더 이상 조립하지 않는다.

| 구분 | 조립 옵션 | 설치 ZIP | `BUILD_RECEIPT.json`의 설정 |
|---|---|---|---|
| 정식판, 신규 `dev=off` | `--native-release` | `Danpung_1.0.5-r9_Native_Install.zip` | `build_tier=official-release`, 시험 표식 없음 |
| 시험판, `dev=on` | 생략 또는 `--native-test` | `Danpung_1.0.5-r9_Native_Test_Install.zip` | `build_tier=fast-test`, `test_build=true`, `native_test=true` |

[새 설치와 업데이트](../USER_GUIDE_KO.md#native-trial)에서 AA 6.1과 무선 CarPlay 연결 안정화는 공통 정책이다. [공통 공조](climate-103.md)를 켜면 AA 공조와 무선 CarPlay의 공조·테마를 요청한다. CarPlay는 지원되는 와이드 전체 화면에서만 S2를 요청한다. [기본값](../../packaging/runtime/files/settings-default.conf)과 [내부 값](../../src/d-native/schema/danpung_contract.toml)을 구분한다.

| 항목 | 두 Native 구성의 공통 사항 |
|---|---|
| 버전 | `package-version=1.0.5.9`, 관리 앱 99, DCore 고정 컴파일 라벨 `104r0` |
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
4. [ARM 빌더](../../toolchain/dex_porter/native_dex.py)는 정렬된 규칙 14개의 지문 목록에서 SHA-256을 계산해 실행 파일에 넣는다. 제품 버전은 넣지 않으므로 규칙과 Rust 소스가 같으면 버전을 올려도 실행 파일이 그대로다. NEMESIS의 [실행기 캐시 키](profiles-package.md#21-nemesis-livepatchc의-chain_key-캐시-함정과-4-kib-rodata-각인)에 외부 규칙 변경도 반영된다. 실행 파일까지 더한 15행의 지문 목록은 `files/lp/manifest-dex.txt`의 `porter-pack`과 대조한다.

NEEV 기준 델타 검증과 Java 포터 비교는 빌드 체인에 남아 있다. Native 규칙 컴파일러의 입력은 두 순정 시스템과 텍스트 편집 명세로 한정한다. Java가 차종별로 복원한 DEX는 대조할 때만 읽는다.

### 차량에서 원본을 읽어 ODEX 만들기

1. [DCore 설치 전 검사](../../src/d-native/crates/d-core/src/hooks/porter.rs)는 기존 제품명·활성 모델·API·오디오 검사와 함께 7개 패치의 실행기, 두 세대의 규칙 14개, ARM 실행 파일을 확인한다. 한쪽 세대라도 파일이 빠지거나 다른 포터와 섞이면 중단한다.
2. [실행기](../../src/kr-livepatch/dex-porter/src/device.rs)는 `ro.build.product`에서 세대를 읽고 앱별 규칙의 지문을 다시 확인한다. [입력 검사](../../src/kr-livepatch/dex-porter/src/binary.rs)는 ODEX와 내장 DEX의 길이·체크섬, 부팅 파일 목록과 의존 서명을 검사한다.
3. [클래스 계층](../../src/kr-livepatch/dex-porter/src/hierarchy.rs)과 [레지스터 자료 흐름](../../src/kr-livepatch/dex-porter/src/deodex.rs)으로 Dalvik 최적화 명령의 원래 필드와 메서드를 복원한다. [이름 대조](../../src/kr-livepatch/dex-porter/src/link.rs)는 같은 소유 클래스와 호출 서명에서 명령·상수·예외 처리 위치를 대조한다. 짧은 지역 식별자의 차이는 명령 위치별 일대일 대응이 성립할 때만 허용한다.
4. 대상 차량에서 읽은 명령을 비워 둔 구간에 넣고 [DEX 작성기](../../src/kr-livepatch/dex-porter/src/writer.rs)가 색인·오프셋·주석·디버그 정보와 헤더를 다시 쓴다. 순정 `dexopt` 실행 후 최적화 결과를 검사하고 재독출이 일치한 임시 파일을 출력 위치에 게시한다.

정식판 `1.0.1-r7`과 `1.0.2-r5`까지는 Universal과 같은 제품명 선택자를 사용했다. 여러 패키지가 같은 앱을 연이어 수정하는 구성은 검증 범위에서 제외한다.

### 1.0.2-r6 Native의 다른 펌웨어 시도

국내형 Gen5W의 제품 문자열에 `V039`·`V040` 외의 세대가 있어도 Native 포터를 실행할 수 있다. [제품 형식 검사](../../src/d-native/crates/d-common/src/firmware.rs)는 지역 `KOR`, 세대 `V001`~`V999`, 세 자리 세부 버전, 여섯 자리 날짜를 확인한다. [DCore](../../src/d-native/crates/d-core/src/ctl/platform.rs)는 다른 세대에서 활성 모델이 식별되고 제품과 일치해야 호환 후보(`compat`)로 표시한다. 기존 순정 파일 대조를 마친 9개 조합은 그대로 유지한다.

1. 설치 전에 [14개 편집 규칙과 실행 파일](../../src/d-native/crates/d-core/src/hooks/porter.rs)을 모두 검사한다. 한쪽 세대의 규칙이 훼손돼도 중단한다.
2. r6의 [앱별 포터](../../src/kr-livepatch/dex-porter/src/device.rs)는 V039·V040에서 해당 세대의 규칙 하나를 선택했다. 다른 세대에서는 같은 순정 ODEX를 읽어 두 규칙을 독립적으로 대조했다. r7부터 아래의 공통 판정을 사용한다.
3. 한 규칙만 맞으면 그 결과를 사용한다. 둘 다 맞으면 DEX 전체 바이트와 부팅 의존 정보까지 같아야 한다. 둘 다 실패하거나 결과가 다르면 해당 앱을 내보내지 않는다. 입력 읽기와 부팅 의존 검사, 직렬화 오류도 중단 사유다.
4. 출력의 `gen`은 기기가 보고한 세대이고 `recipe`는 적용한 규칙(`V039`, `V040`, `both`)이다. 순정 공유 라이브러리 5개와 오디오 공급자, 권한, 모델 및 `dexopt` 검사도 통과해야 한다. 확인된 차량에만 적용하는 전원 상태 등의 기능은 기존 판정 범위를 유지한다.

[ARM 비교 시험](../../toolchain/dex_porter/native_dex.py)은 등록 9개 조합에서 제품의 세대 표기만 V038 또는 V041로 바꿔 포팅한다. 63개 결과 중 단일 규칙 45개와 양쪽 일치 18개가 각 순정 입력의 Java 대조본과 같았다. 실제 다른 세대의 파일은 별도 추출과 검증이 필요하다.

### 1.0.2-r7의 앱별 세대 판정

같은 버전이라도 차종과 앱에 따라 내부 구조가 다를 수 있다. r7 Native는 제품명이 V039 또는 V040인 기기에서도 일곱 앱을 각각 두 규칙과 대조한다. 예를 들어 V039라고 보고한 차량에서 한 앱만 V040 규칙에 맞아도 그 결과를 다른 여섯 앱에 강제하지 않는다. 등록된 프로필과 호환 후보의 구분은 유지한다.

| 같은 앱의 순정 ODEX에 대조한 결과 | 처리와 기록 |
|---|---|
| 규칙 하나만 유효 | 해당 결과를 쓰고 `recipe=V039` 또는 `recipe=V040`을 기록한다. |
| 두 규칙 자체가 동일 | 양쪽 규칙 파일의 무결성을 확인하고 한 번만 변환해 `recipe=both`로 기록한다. |
| 서로 다른 두 규칙이 모두 유효 | DEX 전체와 부팅 의존 정보가 같은 경우에만 `recipe=both`가 된다. |
| 두 결과가 다르거나 둘 다 부적합 | 해당 앱의 결과를 내보내지 않는다. 순정 추출 USB는 이 설치 판정을 실행하지 않는다. |

[기기 코드](../../src/kr-livepatch/dex-porter/src/device.rs)에서 `gen`은 차량이 보고한 세대로 유지한다. 세대 표기는 검사 순서에만 영향을 준다. 첫 규칙을 준비하다가 일치하지 않으면 [추가한 심벌만 되돌려](../../src/kr-livepatch/dex-porter/src/model.rs) 같은 원본 클래스를 재사용한다. 편집을 시작했다면 원본에서 다시 읽는다. 파일·부팅 의존 정보·직렬화 오류를 무시하고 다음 규칙으로 넘어가지 않는다.

[비교 시험](../../toolchain/dex_porter/native_dex.py)은 먼저 두 규칙을 각각 지정해 실행하고 Java 대조본과 일치한 규칙의 지문을 `matched_rules`에 기록한다. 이어서 앱마다 원래 세대, 반대 세대, V038 또는 V041로 제품 표기만 바꾼 세 경우의 `product_probes`를 기록한다. 세 경우의 `selected_recipe`와 최종 DEX가 같아야 하며 Java 기준 결과와도 바이트 단위로 대조한다. 실제 EV6 V039처럼 미확보한 펌웨어의 작동 여부는 해당 기기의 순정 입력으로 별도 검증해야 한다.

### 1.0.2-r2에서 확인하는 기기 연결 앱의 11개 역할

같은 `jP()I`가 아이오닉 5 V039에서는 준비 상태를, V040에서는 프로젝션 종류를 돌려준다. 두 함수는 인수와 반환형이 같다. [Native 포터](../../src/kr-livepatch/dex-porter/src/phone.rs)는 순정 `WPPDeviceStatusInfo`의 코드를 복원한 다음 어떤 필드에서 반환값이 왔는지 먼저 확인한다.

| 확인할 값 | 자기 객체에서 읽는 정수 필드 | 아이오닉 5 V039 | 아이오닉 5 V040 · EV6 V040 |
|---|---|---|---|
| 프로젝션 종류 | `mPPType` | `jN()` | `jP()` |
| 전송 방식 | `mTransferType` | `iU()` | `iW()` |
| 기기 상태 | `mDeviceStatus` | `jO()` | `jQ()` |
| 준비 상태 | `mReadyStatus` | `jP()` | `jR()` |

1. 순정의 `iget-quick`은 객체 안의 위치를 사용한다. 포터는 해당 차량의 클래스와 프레임워크로 필드를 복원한다. 특정 위치를 모든 차량에 공통으로 가정하지 않는다.
2. 인수가 없는 공개 인스턴스 함수 중 해당 필드를 읽고 같은 레지스터의 정수를 그대로 반환하는 함수를 찾는다. 네 역할마다 하나씩 있어야 한다. r2에서는 다른 값을 반환하거나 추가 계산·호출·예외 처리가 있는 함수를 후보에서 제외했다. [r5의 조회 함수 판정](#r5-roles)에서는 값에 영향을 주지 않는 일부 진단 로그와 정수 이동도 확인할 수 있다. 같은 이름의 인수 없는 선언이 겹쳐도 거부한다.
3. [서비스 분석](../../src/kr-livepatch/dex-porter/src/phone/flow.rs)은 아래 일곱 역할이 실제로 어떻게 초기화되고 쓰이는지 확인한다. 같은 자료형의 필드가 여러 개라면 그 필드를 읽어 어느 함수에 넘기는지도 추적한다. 예를 들어 현재 기기와 연결 요청 기기는 같은 형식이므로 형식이나 선언 순서만으로 구별할 수 없다.
4. 네 조회 함수와 일곱 역할을 모두 확인한 후 기존 표로 표현할 수 있는지 판정한다. 기존 표와 일치할 때는 비교용 Java 포터와 같은 DEX를 유지한다. 다른 경우에는 [단풍 조회표](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungPendingSwitch.java)의 예약된 열 하나에 11개 이름을 모두 연결한다. 근거 누락, 복수 후보, 중복 칸, 잘못된 호출 형식은 이 앱의 변환을 중단시킨다.

| 역할 | 순정 코드에서 확인하는 동작 |
|---|---|
| 블루투스 관리자 | 초기화 때 받은 관리자를 필드에 저장하고 같은 필드로 SPP 연결을 요청한다. |
| 메시지를 받는 서비스 | 핸들러 생성 때 전달받은 서비스를 저장하고 메시지 처리 때 같은 객체를 읽는다. |
| 등록 기기 목록 | 생성자에서 목록을 만들고 동기화된 조회에서 해당 목록을 순회한다. |
| 전송 큐 | 전용 핸들러를 만들고 즉시 전송과 지연 전송에 같은 큐를 쓴다. |
| 현재 기기 | AP가 준비됐을 때 읽은 상태 객체에 기기 상태 조회 함수를 호출한다. |
| 연결 요청 기기 | 선택한 기기의 프로젝션 종류와 전송 방식을 별도 상태 객체에 쓰고 요청 초기화 때 그 객체를 지운다. |
| AP 준비 후 재개 | 현재 기기의 상태를 확인하고 순정 연결 경로를 호출한다. 인수 없는 공개 인스턴스 함수이고 반환형은 `void`여야 한다. |

연결 과정에서는 필드의 접근 정보만 한 번 구한다. 이후에는 매번 해당 객체의 현재 값을 직접 읽는다. 기기 객체와 과거 상태값을 보관하지 않는다. 네 상태 조회 함수의 본문은 편집하지 않는다. AP 준비 시 재개 여부는 [Rust 무선 정책](../../src/d-native/crates/d-wireless/src/wireless_ap.rs)에서 판단하고 Android 객체 호출은 [기존 진입점](../../src/kr-usbwifi-existing/hooks/pp-ap-ready.smali.inc)에서 수행한다.

### 1.0.2-r3에서 추가한 여섯 앱의 역할 판정

이름이 달라진 함수를 찾을 때 포터는 먼저 순정 코드가 어떤 값을 읽고 쓰며 어느 함수에 전달하는지 확인한다. 예를 들어 CarPlay의 현재 재생 위치와 곡 전체 길이는 모두 정수다. 두 전달 함수의 본문 모양도 같다. 이때 예전 이름이 그대로 남아 있더라도, 호출받은 함수에서 값을 어디에 쓰는지 확인해야 둘을 구분할 수 있다.

[공통 대조기](../../src/kr-livepatch/dex-porter/src/link.rs)는 일곱 앱 모두에서 소유 클래스, 인수와 반환형, 명령과 상수, 예외 처리, 참조의 일대일 대응을 검사한다. r3의 [추가 분석](../../src/kr-livepatch/dex-porter/src/roles.rs)은 아래 여섯 앱에서 편집 대상 클래스의 필드 읽기·쓰기, 호출하는 쪽의 특성, 한 단계 아래 함수가 접근하는 필드와 호출 대상을 함께 비교한다. 별도로 식별하는 역할 22개 중 21개가 편집 대상이다. 나머지 하나인 DiPO 재생 상태는 두 시간 신호와 구분할 때만 쓴다.

| 순정 앱 | 구분하는 역할과 근거 | 짧은 이름 변경 시험 |
|---|---|---:|
| Bluetooth | 연결 수, 연결 기기 조회, 소켓 제거, SPP 수신 스레드 시작 | 36 |
| HKMC_BtSettings | 설정 화면 진입과 등록 기기 삭제 시 프로젝션 서비스 호출 | 18 |
| HKMC_DiPO | 현재 위치·전체 길이·재생 상태, 경로 안내 구독·해제, 화면 폭 읽기 | 351 |
| HKMC_GPM | SPP 쓰기, 터치 화면 등록, 무선 AP 정보 구성 | 18 |
| HKMC_Navi_ExSL | 배열·바이트 입력별 회전 안내와 단속 경고, 경고 거리 전달 | 63 |
| Iap2ServerApp | 네이티브 이벤트의 거부된 매개변수 처리, Parcel 전송 | 35 |
| **합계** | **V039 네 조합과 V040 다섯 조합** | **521** |

- [DiPO 시간 신호](../../src/kr-livepatch/dex-porter/src/roles/media.rs)는 전달한 인수와 실제 수신 객체를 추적한다. 현재 위치는 모드·전원 확인과 시간 합산, 전체 길이는 같은 출력 필드의 정수·불리언 설정과 전송을 확인한다. 곡명과 오디오 상태를 읽는 재생 상태 경로를 따로 구분한다.
- [iAP2 거부 알림](../../src/kr-livepatch/dex-porter/src/roles/rejection.rs)은 순정 이벤트 `0xc8`에서 원래 Parcel이 전달되는 분기, 메시지 복사, 저장 필드와 잠금 객체, 그 잠금 안에서 복사본을 돌려주는 조회 경로를 확인한다. V039의 `updateRejectedParameter`와 V040의 `f`가 같은 역할이다.
- [나머지 서비스](../../src/kr-livepatch/dex-porter/src/roles/services.rs)도 실제 호출 대상과 인수 형식을 함께 확인한다. 필수 역할이 없거나, 이름이 그대로인데도 근거가 같은 짧은 이름 후보가 둘 이상 남으면 편집 전에 중단한다. 순정 전환·삭제·공조 작업을 실행하거나 새 후크를 설치해서 후보를 시험하지 않는다.

### 1.0.2-r4의 추가 역할과 본문 변화 허용 범위

단풍 설치 포터는 짧은 함수 이름이 달라져도 **실제로 다루는 값과 호출 대상**으로 후보를 찾는다. 후보를 하나로 좁힌 뒤에는 원래 편집 규칙과 맞는지 한 번 더 확인한다. 예를 들어 DiPO의 `af(I)V`는 정수 인수를 자기 서비스의 필드에 저장한다. 그 필드를 다시 읽고, 같은 서비스가 가진 `DiPOManager`에 같은 인수로 `setDiPOConnectStatus(I)V`를 호출해야 한다. 다른 필드를 읽거나 다른 정수를 보내면 이름이 그대로여도 이 역할에 해당하지 않는다.

| 여섯 앱의 짧은 이름 편집 대상 | 9개 조합에서 나온 횟수 | 중복을 뺀 함수 서명 | 실제 역할 |
|---|---:|---:|---:|
| r3부터 직접 판정 | 172 | 24 | 20 |
| r4에 추가한 DiPO | 306 | 38 | 34 |
| r4에 추가한 순정 내비 | 18 | 2 | 2 |
| r4에 추가한 iAP2 | 25 | 5 | 5 |
| **합계** | **521** | **69** | **61** |

서명은 소유 클래스, 함수 이름, 인수형과 반환형을 합쳐 센다. 두 세대에 서로 다른 이름으로 들어간 같은 동작은 실제 역할 한 개로 센다. r4에 추가한 349건은 45종의 서명과 41개 역할에 대응한다.

- [DiPO](../../src/kr-livepatch/dex-porter/src/roles/behavior/dipo.rs)에서는 예를 들어 계기판 길안내를 시작할 때와 끝낼 때 같은 두 메서드를 부른다. 포터는 같은 계기판 필드를 읽는지, 호출 직전 두 인수의 값이 시작 조합 `1, 1` 또는 종료 조합 `0, 2`인지 확인한다. [서비스의 상태 전달과 전환](../../src/kr-livepatch/dex-porter/src/roles/behavior/dipo/service.rs)도 읽고 쓰는 대상에 따라 구분한다.
- [순정 내비와 iAP2](../../src/kr-livepatch/dex-porter/src/roles/behavior/messages.rs)에서는 회전·경고 패킷 해석기를 실제로 부르는 경로와 교통 정보 처리 경로를 구분한다. iAP2가 기능을 읽을 때는 속성 키와 필드 갱신을, 전송할 때는 메시지 그룹을 만들고 값을 넣는 호출을 확인한다. iAP2의 추가 5개 역할은 V039에서 긴 이름을 쓴 20건에도 적용한다.
- 긴 이름의 GPM Wi-Fi 정보 조회 역할과 편집하지 않는 DiPO 재생 상태까지 포함하면 여섯 앱에서 식별하는 역할은 63개다. 그중 62개가 각 조합에서 직접 편집된다. PhoneProjection의 11개 역할은 별도로 검사한다. 521건은 모든 앱의 전체 편집 수와 다르다.

#### 같은 동작으로 인정하는 조건

r4에서는 새 역할 41개에 한해 [명령 형식 정보](../../src/kr-livepatch/dex-porter/src/layout.rs)를 해당 세대의 편집 규칙 끝에 `DW02`로 기록했다. 명령 길이, 호출 인수 표기 방식, 분기 극성, 독립 대입 순서와 기존 로그 위치를 대조하는 데 쓴다. 기존 로그에는 인수와 호출 대상의 지문을 함께 기록한다. 새 로그가 바로 앞에 추가된 경우에도 원래 호출을 식별해 전체 함수 대조에 남긴다. 차에서 읽어야 할 순정 명령이나 상수, 레지스터 번호는 여기에 넣지 않는다. r5의 형식은 아래와 같다. 포터와 편집 규칙은 반드시 같은 빌드를 한 쌍으로 사용한다.

| 관찰한 차이 | 통과 조건 | 중단 예 |
|---|---|---|
| 진단 로그 추가 | 두 문자열을 넘기는 Android Log·Slog 또는 내부 전달 경로를 확인한 DiPO 로그 함수다. 임시 레지스터가 안전하고 새 로그를 원래 흐름에 복원할 수 있어야 한다. | 다른 호출, 잠금, 결과값 사용, 인수 덮어쓰기, 예외 처리 범위 안에 추가된 로그 |
| 인코딩 변경 | `invoke`와 `invoke/range`의 실제 인수가 순서대로 일치한다. `move`, 정수 상수, 문자열 인덱스, `goto`는 폭이 바뀌어도 값과 대상이 같다. | 인수 순서 변경, 상수값 변경, 표현 범위 초과 |
| 조건문 재배치 | 반대 조건으로 바로 다음 `goto` 하나를 건너뛰며 두 경로의 목적지가 같다. | 참·거짓 경로 변경, 다른 경로가 중간 명령으로 진입 |
| 독립 대입 순서 변경 | 연속한 `const/4` 둘이 서로 다른 지역 레지스터에 쓰고 두 명령 사이에 진입점이나 예외 처리 경계가 없다. | 같은 레지스터 재사용, 다른 분기나 예외 처리의 도착점 |
| 위치 변경 | 분기, switch 표, 배열 데이터, 예외 처리 구간을 모두 원래 명령 경계에 다시 대응할 수 있다. | 데이터로 점프, 표 정렬 오류, 잘린 명령, 변환할 수 없는 오프셋 |

추가 로그는 [인수와 임시 레지스터 검사](../../src/kr-livepatch/dex-porter/src/layout/trace.rs)를 거친다. 함수 중간에 들어간 로그는 유지할 순정 구간 안에서만 복원한다. [DiPO 로그 전달 함수](../../src/kr-livepatch/dex-porter/src/layout/loggers.rs)도 호출 이름만으로 허용하지 않는다. 한 함수의 추가 로그는 최대 8개, 추가 패딩은 64개까지 검사한다. 이 범위를 넘거나 호출 대상·필드 관계·제어 흐름을 입증할 수 없으면 변환을 멈춘다. 각 함수의 나머지 명령, 참조와 예외 처리도 기존 대조를 통과해야 한다. 임의의 펌웨어 변경을 허용하거나 설치 대상 세대를 늘리는 기능은 아니다.

<a id="r5-roles"></a>

### 1.0.2-r5의 74개 역할과 본문 변경

설치 포터는 기존 여섯 앱의 역할 22개, r4에서 추가한 41개, PhoneProjection의 11개를 구분한다. 한 펌웨어 조합에 역할 74개가 있으며 9개 조합에서 확인할 대상은 666건이다. 예를 들어 아이오닉 5 V040에서 `jR()`의 이름이 달라지고 그 함수가 로그를 기록해도 반환하는 정수가 여전히 `mReadyStatus`에서 왔는지 추적할 수 있다.

| 역할 | 수 | 순정 본문이 달라졌을 때 확인하는 사항 |
|---|---:|---|
| 기존 여섯 앱의 편집 함수 | 21 | 호출 대상과 자료형, 원래 인수를 대조한다. DiPO의 두 시간값은 수신 객체와 실제 전달값을 확인한다. iAP2 거부 알림은 이벤트·메시지 복사·잠금·조회 관계도 유지해야 한다. |
| 기존 DiPO의 재생 상태 | 1 | 시간값 두 개와 혼동하지 않도록 전달 경로와 두 상수를 확인한다. 순정 함수를 그대로 둔다. |
| r4에서 추가한 편집 함수 | 41 | 역할과 호출 관계를 확인하고, 허용된 명령 표현 차이를 정렬한 뒤 원래 편집 규칙과 대조한다. |
| PhoneProjection 상태 조회 | 4 | 자기 객체의 지정된 정수 필드를 읽어 그대로 반환해야 한다. 로그가 반환값 또는 인수를 덮거나, 다른 필드·계산 결과를 반환하거나, 복수 후보가 남으면 중단한다. 조회 함수에 새 후크를 추가하지 않는다. |
| PhoneProjection AP 준비 후 재개 | 1 | 현재 기기 객체에 기기 상태 조회를 호출하고 순정 연결 단계에 필요한 호출이 있어야 한다. |
| PhoneProjection 서비스 필드 | 6 | 필드의 선언, 초기화, 읽기, 쓰기 및 소비 객체를 대조한다. 이름과 함께 실제로 필드를 사용하는 함수의 본문이 달라지는 경우를 확인한다. |

**역할 수와 편집 함수 수를 구분한다.** 74개 역할 가운데 직접 편집하는 함수가 63개다. 이외에 PhoneProjection의 메시지 수신, 큐 생성, 큐 전송, 기기 선택을 담당하는 기존 편집 함수 4개에서도 관련 필드의 쓰임을 확인한다. 따라서 조합 하나에서 명령 형식을 기록하는 함수는 67개다. 하나의 AP 재개 함수가 현재 기기 필드의 판정에도 쓰인다. 나머지 편집 지점에서는 기존 검증을 유지한다.

**필드 이름과 그 필드를 사용하는 함수 이름을 따로 검사한다.** 예를 들어 메시지 큐 변수명과 메시지를 전송하는 함수명이 함께 바뀔 수 있다. 이때 즉시 전송과 지연 전송이 같은 큐를 사용하는지 확인한다. 블루투스 연결 조회, 메시지 전송, 기기 선택은 호출하는 쪽의 참조도 함께 연결하며 각각의 소유 클래스, 인수와 반환형, 공개 여부, 재정의 가능 여부를 대조한다. 이 세 함수는 기존 필드 역할을 확인하는 데 쓰이며 관리 앱이나 서비스에 별도 후크를 추가하지 않는다.

Android가 정해진 이름으로 호출하는 `handleMessage`와 `onCreate`는 그 이름을 유지한다. r5까지는 단풍이 직접 이름을 지정하는 기기 조회 함수도 이름이 달라지면 거부했다.

**r6의 기기 조회 함수 연결.** 순정 코드의 `j(String, String)`이 다른 이름으로 바뀌어도 [기기 목록 조회 흐름](../../src/kr-livepatch/dex-porter/src/phone/flow.rs)을 확인한다. 주소와 일련번호 순서, 같은 목록의 잠금과 `indexOf`·`get`, 검색 실패 분기와 복사본 반환을 대조한다. 같은 역할이 두 개이거나 리플렉션으로 구별할 수 없는 선언이 있으면 중단한다. 하나로 확정되면 [포터](../../src/kr-livepatch/dex-porter/src/phone.rs)가 [단풍의 `ReflectRuntime.oemRecord`](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungPendingSwitch.java)에서 해당 호출의 함수명 인수 한 곳만 바꾼다. 같은 문자열을 공유하는 블루투스 조회 `j(String)`에는 영향이 없다. 기존 기기 목록 역할에 속하므로 역할 수는 74개로 유지된다.

- [조회와 호출 판정](../../src/kr-livepatch/dex-porter/src/layout/evidence.rs)은 일부 `invoke/range`와 `invoke`를 같은 인수 목록으로 해석한다. [PhoneProjection](../../src/kr-livepatch/dex-porter/src/phone/flow.rs)은 필드를 읽은 뒤 임시 객체로 옮겨 호출해도 수신 객체가 같은지 확인한다. 분기나 예외 경계가 중간에 들어가거나 다른 인수와 충돌하면 추가 경로를 채택하지 않는다.
- [편집 규칙](../../src/kr-livepatch/dex-porter/src/layout.rs)은 `DW03`에 원래 지역 레지스터 수를 함께 기록한다. [AA SPP 전송과 iAP2 어댑터](../../src/kr-livepatch/dex-porter/src/layout/registers.rs)의 지역 레지스터가 하나일 때, 진입 로그에 필요한 한 칸을 추가한 경우만 제한적으로 처리한다. 원래 인수 위치를 대조하고 편집 후 호출부에도 동일한 위치 변환을 적용한다. 임시 칸이 다른 연산에 쓰이면 거부한다.
- [편집 함수의 본문 복원](../../src/kr-livepatch/dex-porter/src/rules.rs)은 새 진단 로그를 보존한다. 로그 때문에 명령 위치가 달라지면 분기·예외 처리·데이터 표를 다시 계산한다. 임시 객체 복사가 추가된 경우에는 실제 호출 인수, 복사한 값의 사용 종료와 원래 경로를 확인한 뒤 동등한 직접 호출로 되돌릴 수 있다. 판정에만 쓰는 함수의 코드는 그대로 유지한다.

역할 판정은 주어진 순정 입력과 편집 규칙에 대한 호환성 검사다. 전체 레지스터 재배치, 동작 변경, 외부 호출 규약 변경이나 미등록 세대의 호환성을 보장하지 않는다. 포터가 하나의 안전한 편집을 확정할 수 없으면 해당 변환을 중단한다.

### 1.0.3의 순정 음성인식 상태 판정

CarPlay 음악 표시를 제어할 때 순정 음성인식의 시작·종료를 같은 상태 저장 지점에서 관찰한다. DiPO에는 같은 명령 배열로 서로 다른 참·거짓 값을 저장하는 메서드가 여러 개 있다. [역할 판정](../../src/kr-livepatch/dex-porter/src/roles/media.rs)은 단풍이 호출하는 순정 조회 함수 `it()Z`가 실제로 읽어 반환하는 필드를 먼저 확인한다. 그 필드에 자신의 인자를 저장하는 메서드가 한 개여야 한다. 같은 순정 오디오 리스너의 시작·종료 콜백과 서비스의 별도 정수 이벤트 처리 경로 모두 해당 함수를 호출해야 한다.

검증한 두 세대에서 서비스의 별도 호출은 Kakao i 종료 처리다. 조회 API나 호출 관계가 바뀌고 근거가 부족해지면 설치 포터가 해당 규칙을 거부한다. [회귀 시험](../../src/kr-livepatch/dex-porter/src/roles/tests.rs)은 저장 함수가 이름을 바꾼 경우와 이전 이름을 가진 다른 함수, 중복 저장자, 다른 필드와 레지스터, 시작·종료·별도 경로 중 하나가 다른 함수를 부르는 경우를 구분한다.

### 일곱 앱의 패치 지점 대조

정식 `1.0.5-r9`의 두 세대 규칙은 각각 **231개** 순정 메서드를 편집한다. 세대별로 GPM 85개, DiPO 90개, 내비 11개, iAP2 11개, PhoneProjection 25개, Bluetooth 7개, BtSettings 2개다. 두 세대 합계 462건에는 같은 역할의 메서드가 세대마다 한 번씩 포함된다. 신규 클래스는 세대별로 397개다. [관리 훅 명세](modifications/README.md)의 조각 수와 [신규 클래스 수](../CHANGELOG_KO.md#앱별-포터-신규-클래스-수)는 별도 지표다.

`1.0.2-r5`에서 역할 판정을 점검한 기록은 PhoneProjection 24개와 나머지 여섯 앱 185개를 기준으로 한다. 여섯 앱의 9개 조합에서 총 1,665건 중 영문자 1~3자 이름이 붙은 521건을 따로 검사했다. `1.0.2-r2`에서 구분이 어려웠던 23건은 DiPO 시간 신호 두 개씩 9조합과 iAP2 거부 알림 한 개씩 V040 5조합이다.

`tools` 기능으로 만든 호스트 포터는 [접근 기록](../../src/kr-livepatch/dex-porter/src/audit.rs)을 출력한다. `$stock`은 한 차량에서 함께 확보한 `system` 디렉터리, `$rules`는 같은 세대의 `files/dex-native/V039` 또는 `V040` 디렉터리, `$work`는 빈 작업 폴더로 지정한다.

```sh
cargo build --release --offline --locked --features tools --manifest-path src/kr-livepatch/dex-porter/Cargo.toml --target-dir "$work/target"
porter="$work/target/release/lp-dex-porter"
for app in Bluetooth HKMC_BtSettings HKMC_DiPO HKMC_GPM HKMC_Navi_ExSL Iap2ServerApp PhoneProjection
do
    "$porter" normalize "$stock/app/$app.odex" "$stock/framework" "$work/$app.dex" || exit 1
    "$porter" audit "$rules/$app.dnp" "$work/$app.dex" >"$work/$app.tsv" || exit 1
done
"$porter" phone-roles "$work/PhoneProjection.dex"
for app in Bluetooth HKMC_BtSettings HKMC_DiPO HKMC_GPM HKMC_Navi_ExSL Iap2ServerApp
do
    "$porter" replay-roles "$rules/$app.dnp" "$work/$app.dex" >"$work/$app.renamed.tsv" || exit 1
done
# 1.0.2-r5 포터와 같은 빌드의 편집 규칙
for app in Bluetooth HKMC_BtSettings HKMC_DiPO HKMC_GPM HKMC_Navi_ExSL Iap2ServerApp PhoneProjection
do
    "$porter" replay-drift "$rules/$app.dnp" "$work/$app.dex" >"$work/$app.drift.tsv" || exit 1
done
```

[이름 변경 시험](../../src/kr-livepatch/dex-porter/src/replay.rs)은 정규화한 DEX를 메모리에서 읽고, 각 함수의 이름과 직접 호출부를 함께 바꿔 전체 편집 지점의 선택을 대조한다. 한 앱의 이름을 한꺼번에 바꾼 뒤에는 DEX를 다시 만들고 읽어서 이전 참조가 남았거나 대상 함수가 빠졌는지도 검사한다. 각 `rename` 행에는 원래 함수, 시험용 이름, 직접 호출 수가 들어간다. 마지막 `verified` 행은 전체 편집 수, 변경 수, 호출 수, 일괄 변경 결과의 SHA-256 순서다. 원본 파일은 그대로 두며, 시험용 DEX는 디스크에 기록하지 않는다.

[본문 변경 시험](../../src/kr-livepatch/dex-porter/src/replay/drift.rs)은 명령 형식 정보가 있고 짧은 이름을 쓰는 편집 함수에 같은 이름 변경을 적용하고, 명령 형식 변경·진입 로그 추가·두 변형을 합친 경우를 각각 확인한다. 로그 인수를 잘못 연결한 반례가 통과하면 실패한다. 한 앱에서 대상 함수를 모두 바꾼 뒤에는 출력 DEX를 다시 읽어 삽입했던 로그가 남았는지 확인한다. 각 `drift` 행에는 역할 번호, 원래 함수, 새 이름, 명령 변경 종류와 호출 수가 들어간다. 마지막 `verified` 행은 함수 수, 정상 통과 수, 잘못된 로그 거부 수 순서다. `1.0.2-r5` 당시 9개 조합에서 이 명령으로 검사한 짧은 이름의 편집 함수는 여섯 앱 521건과 PhoneProjection 27건이다. 긴 이름과 편집하지 않는 조회 함수, 필드 자체의 이름 변경은 이 수에 들어가지 않는다. V039의 iAP2는 대상 함수 이름이 길어 이 명령에서는 0건이다.

[PC 검사](../../tools/port_neev040_reflection.py)는 네 조회 함수의 반환 경로를 독립적으로 추적한다. [Rust 시험](../../src/kr-livepatch/dex-porter/src/phone/tests.rs)에는 이름 교환, 중복 후보, 비정상 반환과 참조 혼선이 포함된다. 원본 기기의 [검증·호환·미확인 판정](profiles-package.md)은 별도로 확인한다. 이 호스트 명령들은 차량에 설치하는 실행 파일에서 제외된다.

### 설치되는 코드의 범위

- Android Auto는 `getWiFiInfo`에서 임대 정보를 읽는다. 이 함수에서만 쓰던 내부 IP·BSSID 조회 두 곳은 순정 함수로 유지한다.
- CarPlay는 블루투스 강제 유지가 꺼져 있으므로 순정 `g(Z)Z`를 그대로 둔다. 이 선택에만 필요한 보조 클래스와 종료 시각 기록도 설치 DEX에서 제외한다.
- [DEX 조립 검사](../../toolchain/chain/dex_closure.py)는 Wi-Fi 처리 함수 세 개 모두에서 상태 재확인과 후속 알림 경로를 확인한다. 이후 PhoneProjection은 AP 켜기, iAP2는 접속 정보 전송, DiPO는 핫스폿 소유권 판정만 각각 남긴다. [복원본 검사](../../tests/core/test_cp_lifecycle_history.py)는 각 앱의 실제 호출 지점도 대조한다.
- Java에서 Rust를 호출하는 정적 함수는 [대상 서명 목록](../../toolchain/chain/dex_closure.py)에 있고 해당 앱에서 호출·반사 조회·외부 시험에 쓰이지 않는 경우에만 제외한다. 같은 이름의 다른 오버로드와 JNI 등록 대상은 보존한다.

## 재현과 검증

[호스트별 빌드 절차](../BUILD_HOSTS_KO.md)에 따라 JDK 17, Android API 18, Rust와 정적 ARMv7 musl 대상, 두 세대의 순정 입력 9종을 준비한다. 시험 단계에는 QEMU와 CP 원장도 필요하다. 아래 명령은 저장소 루트에서 정식 설정의 Native 후보 한 개를 조립한다. Windows와 Linux에서 모두 실행할 수 있다. `$out`은 새 디렉터리다.

```sh
cargo test --locked --offline --features tools --manifest-path src/kr-livepatch/dex-porter/Cargo.toml
python -B toolchain/chain/rebuild.py --native-release --assemble-only --private-dir "$vault" --out "$out"
```

결과는 `package/candidate/`의 `_Verification.zip`이다. ARM 실행, 엄격 회귀와 설치 이름 확정은 Linux의 [시험 단계](../BUILD_HOSTS_KO.md#d-정식-출고)가 맡는다. 시험을 모두 통과해야 `package/usb/`에 `_Install.zip`이 생긴다. 이 절은 현재 개발 소스의 절차다. 공개한 `1.0.3-r4`는 Linux에서 조립과 시험을 한 번에 실행했다.

실차 시험 설정은 `--native-release`를 빼거나 `--native-test`로 바꾸고 다른 출력 경로를 지정한다. 두 설정 모두 전체 17단계를 실행한다. 변환 결과가 커밋된 지문과 다르면 [지문 갱신](../BUILD_HOSTS_KO.md#소스를-고쳐-지문이-달라졌을-때)을 먼저 진행한다. 정식 설정에서는 `chain-receipt.json`의 `native_release=true`를 확인하고, 설치 ZIP에서 `BUILD_RECEIPT.json`의 버전·커밋·설정·내용 지문을 확인한다.

Windows에서 편집·단위 검사를 할 때는 `py -3.13 -B -m unittest tests.porting.test_native_dex -v`로 규칙과 패키지 계약을 확인할 수 있다. ARM 실행은 Linux 또는 WSL에서 수행한다.

- **호스트 검사**는 후보 모호성·편집 문맥·참조 선언·잘린 입력과 손상된 규칙을 포함한다.
- **순정 복원 검사**는 시험 단계에서 NEEV·AX1·NX4·CEEV의 두 세대와 CVEV V040을 각각 확인한다. [비교기](../../toolchain/dex_porter/native_dex.py)는 후보 ZIP에서 꺼낸 실행 파일을 QEMU로 실행해 DEX 전 바이트를 Java `serve` 결과와 대조한다. `chain-receipt.json`의 `stages.package.dex_comparison`에서 63개 결과와 지문을 확인한다. CP 회귀에는 ARM이 출력한 DEX를 사용한다.
- **엄격 CarPlay 회귀**는 각 ZIP과 해당 ARM 복원 결과에 대해 한 번 실행한다. `qualification.json`의 `status`가 `PASS`인지 확인하고 [ZIP과 회귀 영수증](../BUILD_HOSTS_KO.md#6-실제-후보와-결과를-연결하기)의 지문을 대조한다.
- **실차 검사**에는 실제 헤드유닛에서의 설치·재시작·AA/CP 연결과 주행 확인이 필요하다. 호스트·ARM 에뮬레이션 결과는 이 항목에 포함하지 않는다.
