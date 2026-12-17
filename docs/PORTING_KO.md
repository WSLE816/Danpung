# 다른 한국형(`*.KOR.*`) Gen5W 차량으로 단풍 포팅하기

이 문서는 국내형 Gen5W(Android 4.4.2 KitKat · Telechips TCC803x · pure-odexed Dalvik)의 다른 차종과 펌웨어에 단풍을 이식하는 개발자 체크리스트입니다. [1.0.0-r4 Native 설치 대상](../README.md#지원-차량)은 국내형 V039·V040으로 한정합니다. V041 이상은 별도의 포팅과 검증이 필요합니다.

[Native 정식 설치본](technical/native-dex-porter.md)은 등록된 차종과 미등록 호환 후보에 같은 ZIP을 사용합니다. `compat`로 판정돼도 순정 라이브러리나 앱의 변환 조건이 맞지 않으면 설치가 중단됩니다. 아래 표에는 순정 파일로 복원을 대조한 조합을 모았습니다. [설치 전 판정](../src/d-native/crates/d-core/src/hooks/pre.rs) · [포터 검사](../src/d-native/crates/d-core/src/hooks/porter.rs)

| 펌웨어 | 1.0.0-r4 Native 정식판의 복원 검증 기준 |
|---|---|
| V039 `260902` | [아이오닉 5](../profiles/hyundai/neev/kor/260902/profile.json) · [캐스퍼](../profiles/hyundai/ax1/kor/260902/profile.json) · [투싼 하이브리드](../profiles/hyundai/nx4/kor/260902/profile.json) · [아이오닉 6](../profiles/hyundai/ceev/kor/260902/profile.json) |
| V040 `261103` | [아이오닉 5](../profiles/hyundai/neev/kor/261103/profile.json) · [캐스퍼](../profiles/hyundai/ax1/kor/261103/profile.json) · [투싼 하이브리드](../profiles/hyundai/nx4/kor/261103/profile.json) · [아이오닉 6](../profiles/hyundai/ceev/kor/261103/profile.json) · [기아 EV6](../profiles/kia/cvev/kor/261103/profile.json) |

[OS별 빌드 가이드](BUILD_HOSTS_KO.md)에서 작업 환경과 티어를 정한 뒤 [순정 추출과 비공개 보관소 구성](PRIVATE_VAULT_SETUP_KO.md)을 확인합니다. `1.0.0-r4`는 위 9개 조합에서 ARM 포터의 DEX를 PC의 Java 포터 결과와 대조합니다. 직전 정식판은 아이오닉 6 V040을 제외한 8개 조합이 기준이었습니다. `--neev040-fast-test`, `--neev-fast-test`, `--neev-ax1-fast-test`는 각각 정해진 차종·세대만 검사합니다. [펌웨어 복원과 실차 검증](VERIFICATION_KO.md)

---

아이오닉 5·캐스퍼·투싼 하이브리드·아이오닉 6·EV6 V040에 필요한 입력과 ODEX 공유 범위는 [V040 이식 절차](technical/neev-v040.md)를 참조하세요.

## 0. 전체 포팅 워크플로 한눈에 보기

```mermaid
flowchart TD
    P0["Phase 0 · 차량 없는 PC 샌드박스: tools/check.py · managed/example.py · connection_replay.py"]
    P1["Phase 1 · 대상 차종 적합성 & 2-Tier 판정: OS/API 19 · *.KOR.* · automotive 11심볼 · .so 5종 기능 지문과 순정 22파일 대조"]
    T2{"기존 프로필의 네이티브 5종과 7개 앱 포터가 모두 검증됐는가?"}
    Compat["등록된 조합의 Native 설치 결과와 무결성 확인"]
    P2["Phase 2 · 차종 프로필 생성: vehicle_port.py new (순정 등록)"]
    P3["Phase 3 · ① 앱별 변환 규칙과 Java 대조 ② 네이티브 라이브러리 ③ OEM Binder·공조·화면 ④ Wi-Fi·featurexml"]
    P4["Phase 4 · Dalvik 검증, 포터 비교, 라이브러리 5종 검증과 Native 조립"]
    P5["Phase 5 · 정차(P단) 단계별 실차 검증: Native 기본 무결성 21/21 -> 무선 연결/전환 -> 계기판 패턴 -> 공조/안전모드"]

    P0 --> P1 --> T2
    T2 -->|"예 (검증된 프로필)"| Compat --> P5
    T2 -->|"아니오 (.so 상이 또는 overrides 필요)"| P2 --> P3 --> P4 --> P5
```

---

## 1. Phase 0: 차량 없이 개발 환경과 핵심 로직부터 검증

Windows에서는 PowerShell로 JAR와 연결 재생부터 확인합니다. [호스트 검사](../tools/호스트검사.md)에 따라 `tools/check.py`가 호출하는 누적 회귀에서 미실행 항목을 별도로 기록합니다.

```powershell
python -B tools/build.py --jar-only
python -B docs/technical/examples/connection_replay.py
python -B docs/technical/examples/connection_fd_check.py
python -B tools/check.py
```

Linux·macOS에서는 공통 JAR 빌드에 `PYTHONDONTWRITEBYTECODE=1 python3 -I -B tools/build.py --jar-only`를 사용합니다. [합성 계기판 예제](../toolchain/managed/README.md)는 Linux x86-64 또는 WSL2에서 JDK 17·API 18 JAR·R8·smali·Enjarify를 준비해 실행합니다. `smali` 명령이 없으면 `--smali-classpath`에 smali와 의존 JAR의 클래스패스를 지정합니다. 새 결과 디렉터리를 사용합니다.

```bash
PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/managed/example.py \
  --android-jar "$DANPUNG_ANDROID_JAR" --output build/lane-panel
```

`managed/example.py`는 실제 차로 해석 소스(`DanpungLegacyLanes.java`, `DanpungPhoneFrame.java`)를 합성 계기판(`LaneOutput.smali`)과 조립해 허용 차로 수 `8 → 4` 변경 시 6차로 입력이 `6 → 0`으로 거절되는지 검증하고, `LPD1` 델타를 적용해 두 번째 `DEX035`가 바이트 단위로 복원되는지 확인합니다([toolchain/managed/README.md](../toolchain/managed/README.md)).

---

## 2. Phase 1: 대상 차종 플랫폼 적합성 및 2-Tier 호환성 점검

대상 헤드유닛에서 다음 6개 플랫폼 전제 조건을 **읽기 전용**으로 먼저 확인합니다.

| 점검 항목 | 대상 확인 명령 / 위치 | 통과 기준 (불충족 시 조치) |
|---|---|---|
| **1. 플랫폼 / OS** | `getprop ro.build.version.sdk`, `ro.board.platform` | **Android 4.4.2 KitKat (SDK 19)** · ARMv7 TCC803x · pure-odexed Dalvik. Android 5+/ART(ccNC 등)는 전혀 다른 플랫폼이므로 본 툴체인으로 포팅 불가 |
| **2. 한국형 제품·모델** | `getprop ro.build.product`, `getprop ro.mobis.targetdir` | `*.KOR.*` 형식(예: `CEEV.KOR.S5W_M.V039...`, `CVEV.KOR...`) 및 `/system/onebin/<model>/featurexml.cfg` 존재 |
| **3. `BOOTCLASSPATH` 16 JAR** | `/system/framework/*.jar` | [Rust ODEX 호환 경로](../src/kr-livepatch/rust/src/odex.rs)가 `dexopt --preopt`에 전달하는 16개 JAR(`core.jar` .. `automotive.jar`) 전부 존재 여부 확인 |
| **4. 계기판 API 11 심볼** | `/system/framework/automotive.{odex,jar}` | `DCore` 설치 전 검사의 11개 심볼(`updateTBTInfo`, `updateLaneInfo`, `updateTBTTrapInfo`, `updateTPTurnListNew` 등) 전부 존재 확인 |
| **5. `libCarPlayUtils.so` 코덱** | 순정 `/system/lib/libCarPlayUtils.so` 정적 기호·함수 확인 | 내장 변환기는 보존합니다. 검증된 스텁과 FDK AAC·Opus 공급자가 있는 차종은 `qualify-native`가 별도 어댑터를 선택하고 설치 시 다시 확인합니다. [선택형 변환기](../src/ev6aac/ev6aac.c) |
| **6. 22개 순정 파일 지문** | 개발자 PC의 순정 `system` 루트 | [기존 차종 대조](PRIVATE_VAULT_SETUP_KO.md)에는 `vehicle_port.py check --profile … --stock …`로 차종과 펌웨어를 모두 지정합니다. 기본 프로필은 NEEV V039입니다. 새 펌웨어의 네이티브 5종과 DEX 7개의 적용성은 별도로 검증합니다. |

### 2.1 공용 이미지 활성 모델 판별 규칙 (`HYUNDAI.KOR.*` · `ECOHMCSE.KOR.*`)

- **공용 `HYUNDAI.KOR.*` 이미지**에서 `DCore`는 `ro.mobis.targetdir`를 먼저 읽고 비어 있으면 `ro.mobis.onebindir`를 확인합니다. [등록된 세부 버전](INSTALL_AND_SAFEMODE_KO.md#23-지원-차량-안내)에서 활성 모델이 `ax1_kr` 또는 `nx4_kr`이면 `verified`로 판정합니다. 그 밖의 국내형 모델은 `compat` 후보가 될 수 있지만, 공용 이미지에서 활성 모델을 특정할 수 없으면 설치를 거부합니다. 투싼 하이브리드([NX4 V039 프로필](../profiles/hyundai/nx4/kor/260902/profile.json))는 공식 업데이트 순정 22개(`--nx4-stock-dir` 입력)를 기준으로 하며 `nx4hev_kr`는 설정 패치 비교 대상으로 보관합니다. V036은 설치 대상에서 제외합니다.
- **공용 `ECOHMCSE.KOR.*` 이미지**를 쓰는 2023 국내형 아이오닉 6([CEEV V039 프로필](../profiles/hyundai/ceev/kor/260902/profile.json))는 차량 추출본과 독립 체크섬 대조를 기준으로 합니다. 등록된 V039에서 전용 `CEEV.KOR.*`는 활성 모델이 비어 있거나 `ceev_kr`이면, 공용 `ECOHMCSE.KOR.*`는 활성 모델이 `ceev_kr`이면 `verified`입니다. V040의 `CEEV`는 Native와 Universal의 호환성 검사 대상입니다. [판정 코드](../src/d-native/crates/d-core/src/ctl/platform.rs) · [실차 검증 범위](VERIFICATION_KO.md)
- **기아 EV6**는 `CVEV` 또는 `ECOKMC` 제품명에 활성 모델 `cvev_kr`가 일치하고 `V040.001.261103` 및 [등록된 세부 형식](../profiles/kia/cvev/kor/261103/profile.json)을 만족할 때 `verified`입니다. V039는 미등록입니다. 제품명만으로 활성 모델을 추정하지 않습니다. [설치 판정](../src/d-native/crates/d-core/src/ctl/platform.rs) · [무선 안정화의 별도 판정](../src/d-native/crates/d-common/src/lib.rs)

---

## 3. Phase 2: 새 차종 프로필 생성 (`vehicle_port.py new`)

기존 등록 프로필과 분리한 **새 출력 경로**에서만 실습합니다. 아래 예시의 EV6 V039 값은 명령 형식을 보여 주는 자리표시자입니다. 제품 문자열·모델·펌웨어를 대상 차량의 실측값으로 교체하고 기존 EV6 V040 프로필은 보존합니다. `DANPUNG_PRIVATE`는 셸에서 지정한 보관소 루트입니다.

Windows PowerShell

```powershell
$portId = 'kia/cvev/kor/260902'
$stock = Join-Path $env:DANPUNG_PRIVATE "stock/$portId/system"
$port = "build/ports/$portId"
python -B tools/vehicle_port.py new `
    --id $portId --name '기아 EV6 국내형' --model cvev_kr `
    --product CVEV.KOR.0000.V039.001.260902 --target CVEV.KOR.S5W_M.V039.001.260902 `
    --stock $stock --output $port
if ($LASTEXITCODE -ne 0) { throw '새 프로필 생성 실패' }
python -B tools/vehicle_port.py check --profile "$port/profile.json" --stock $stock
```

Linux·macOS에서 프로필을 생성할 때는 아래 명령을 사용합니다. Windows에서 이미 만들었다면 같은 프로필과 순정 입력을 Linux 검증 환경에 준비하고 `check`부터 실행합니다.

```bash
export PYTHONDONTWRITEBYTECODE=1
: "${DANPUNG_PRIVATE:?보관소 경로를 지정하세요}"
PORT_ID="kia/cvev/kor/260902"
STOCK_ROOT="$DANPUNG_PRIVATE/stock/$PORT_ID/system"

python3 -I -B tools/vehicle_port.py new \
  --id "$PORT_ID" --name "기아 EV6 국내형" --model cvev_kr \
  --product CVEV.KOR.0000.V039.001.260902 --target CVEV.KOR.S5W_M.V039.001.260902 \
  --stock "$STOCK_ROOT" --output "build/ports/$PORT_ID"

python3 -I -B tools/vehicle_port.py check \
  --profile "build/ports/$PORT_ID/profile.json" --stock "$STOCK_ROOT"
```

- `vehicle_port.py new`는 `onebin/neev_kr/` 경로를 자동으로 `onebin/<model>/`로 치환해 22개 순정 파일의 지문을 계산합니다.
- DEX의 호스트 검증 자료와 네이티브 설치 입력을 따로 관리합니다. 새 차종의 `.so` 다섯 종은 `qualify-native`로 실제 순정에서 ARM 포터를 실행해 결과를 등록합니다.
- 승인한 네이티브 항목도 `pkg_delta=null`, `delta_sha256=null`입니다. 적용한 `native_recipe`, `out_md5`, `output_sha256`으로 이식 성공 여부를 확인합니다.
- 공유 제품 문자열(`ECOHMC.KOR.*` 등)이 있는 차종은 `profile.json`의 `selectors` 배열에 실제 차량의 `ro.build.product` 후보들을 모두 등록하고, `DCore` 설치 전 검사의 활성 모델 조건이 정확히 일치하는지 확인합니다.

---

## 4. Phase 3: 5대 서브시스템별 차종 이식 체크리스트

빈 슬롯으로 남은 대상과 차종 고유 장비 차이를 아래 5개 축으로 나누어 점검·빌드합니다.

### 축 1. 시스템 앱 7개의 Native 변환 규칙

정식 Native의 `[patch.5..11]`은 `engine=exec`로 [`bin/lp-dex-porter`](../src/kr-livepatch/dex-porter/src/device.rs)를 호출합니다. `files/dex-native/{V039,V040}/<App>.dnp`에 들어 있는 편집 규칙으로 해당 세대의 순정 ODEX를 변환합니다. 각 앱의 바이트코드 참조 범위, 리플렉션 대상과 JNI 등록을 확인하고 규칙이 정확히 한 대상과 일치하는지 검사하세요. [QEMU에서 실행한 ARM 포터의 결과](technical/native-dex-porter.md#재현과-검증)를 PC Java 포터가 복원한 DEX와 바이트 단위로 대조합니다.

#### 축 1. 관리 코드(7개 Pure-Odexed `.odex`) — `NEMESIS 1.17.2+` `engine=dex` 지문 팩 · `overrides/` 포팅

기존 Universal 방식은 설치 전 훅이 펌웨어에 맞는 지문 팩 28파일을 선택하고 NEMESIS `engine=dex`로 적용합니다. Fast 방식은 미리 계산한 ODEX 델타를 사용합니다. 두 방식의 입력은 비교용으로 유지합니다. 아래 Java 포터의 지문 팩·`overrides/` 점검과 함께 Native 규칙과 순정 최적화 출력도 검증하세요.

1. **사전 훅 맵·기능표·`porter serve` 대조:**
   - [integrations/jmk-style](../integrations/jmk-style/README.md)에 새 펌웨어 행을 빈 배열 `[]`로 등록해 확인된 기능만 단계적으로 추가합니다.
   - [integrations/hmg-api/HOOK_MAP_KO.md](../integrations/hmg-api/HOOK_MAP_KO.md) 방식으로 의미 지점(예: `gpm.navigation_status.status`)을 확인하고, 17단계 체인의 `porter-fp`(`porter.Main serve`)를 대상 차종 순정 `system/`에 대해 실행해 7개 앱 자동 매칭·리소스 재작성·`dalvik_verify` 통과 여부를 먼저 판별합니다.
2. **메서드 본문이 달라 자동 매칭되지 않는 앱의 `overrides/<App>/*.smali` 보완:**
   - **`HKMC_GPM`:** `GpmNaviTBTManager` vs `GalConnectionSession$4`의 동명 `onNextTurn`/`onNextTurnDistance` 혼동 금지. `WirelessExplorer.sendVersionRequestMessage`의 프로토콜 14/15 분기, `AudioSink.init` 시그니처, `ro.protocol.version` 및 `BluetoothEndpoint` JNI 지원 여부, 화면 크기별 프로파일(12.3"/10.25" 와이드 `1920×720` vs 8인치 `1280×720` 캐스퍼 `MainActivity.az()V` `SurfaceView` 확장 및 AA 풀스크린 `1920×1080`) 확인([connection-establishment.md](technical/connection-establishment.md)).
   - **`HKMC_DiPO`:** `e/c`, `e/v`, `e/u`, `e/e` 난독화 이름 대조, `DipoService`의 `resetUSB()` 호출처(`bP`/`cv`/`cw` 대응) 및 `HANDLER_MESSAGE_STOP_DIPO`(`0x1c`)·`bQ()`·`TccCarPlay_Stop()` 경로 확인.
   - **`HKMC_Navi_ExSL`:** `e/a.sendClusterData` vs `NativeCall.sendClusterData` 구별, `NaviTbtTrapInfo` 레코드 길이(`22 int`) 및 인덱스 11 옆 막대 위치 확인.
   - **`Iap2ServerApp` · `PhoneProjection` · `Bluetooth` · `HKMC_BtSettings`:** `Bluetooth` 빌드 시 `baksmali_x()`는 16개 `BOOTCLASSPATH`와 대상 차종의 명시적 의존성 `framework/com.broadcom.bt.jar`만 `-c`로 전달해야 하며(비-BCP `framework/*.odex` 무차별 `-c` 금지 — `Lcom/mnsoft/navi/b;` 섀도잉 방지), `porter_stage.py`가 `Bluetooth.delta` 5개 BTCM 클래스 범위를 감사하고 `dalvik_verify.py`가 `invoke-*`/`move-result*` 호출 규약과 `365/365` 사전검증 일치를 확인합니다. `HKMC_BtSettings`는 대상 차종의 설정 메뉴 진입점([src/kr-btsettings-menu/NOTICE.txt](../src/kr-btsettings-menu/NOTICE.txt))과 기기 삭제 흐름을 확인합니다.
3. **KitKat Dalvik 정적 접근성(`dalvik-verify`) · 바이트코드 감사 (필수):**
   - `toolchain/managed/feature.py <lanes|carplay|peer-removal|wifi-client>`로 `DEX035`(`--min-api 18 --no-desugaring`, Java 7)를 빌드합니다.
   - Android 4.4.2 `dexopt --preopt`는 접근 위반(`IllegalAccessError`)에 `rc=0`을 반환하고 런타임에 `0xed`로 크래시하므로, 반드시 `toolchain/chain/dalvik_verify.py`로 7개 DEX 전수 접근성·심볼·앱 클래스 우선 해석·`invoke-*`/`move-result*` 호출 규약 검증(`violations=0`)을 통과하고, `xor-int`/`div-long`/`rem-long` `0`건과 `0x7f[0-9a-f]{6}` 비리소스 상수 부재를 확인합니다([build-toolchain.md](technical/build-toolchain.md#4-kitkat-dalvik-dex035-바이트코드-및-smali-훅-함정-개발자-필독)).

### 축 2. 네이티브 ARM ELF32 5종과 iAP2 TLV 경계 검사

내부 패키지는 네이티브 조각과 지문을 실행기에 공급하고, 외부 USB 아카이브에는 `source/` 트리를 동봉하지 않는 대신(`outer_sources=0`, 3멤버) 동일 버전·커밋의 단풍 공개 저장소가 전체 대응 소스를 제공합니다. V039의 AA 수신기·iAP2·Core 코드 또는 데이터 배치가 달라지면 해당 펌웨어로 다시 검증합니다. [네이티브 지문 및 조립 절차](technical/native-assembly-porter.md)

| 대상 `.so` | 새 차종에서 반드시 확인할 항목 |
|---|---|
| **`libautoreceiver_infobank.so`** | `PT_LOAD` 여유 및 9개 훅 오프셋(`version_request`, `media_sink`, `route.raw_tap`, `tx/rx`), **STLport 인라인 문자열 생성자/소멸자 ABI**(`.03-r8.2` `0xa6c38` 크래시 재발 방지), `utf8_prefix.S` 96바이트 한글 경계 |
| **`libCarPlayCore.so`** | OEM ELF에 적용한 트램펄린과 별도 `libDCarPlay.so`([`d-danpung-cp`](../src/d-native/crates/d-danpung-cp) + `third_party/diplay-derived`)의 Micro-ABI v2를 검사합니다. 32 B `DAnchorV2`, 끝에서 32 B의 푸터, `1,500 ms` 화면 이어읽기, 표시·오디오 제어(`cp_scale`·`cp_dock`·`cp_fps`·`cp_nav_db`)와 `cp.link` v2 진단을 검증합니다. AX1에서는 S1/S2 물리 치수와 와이드 분할 화면 식별을 별도로 시험합니다. |
| **`libCarPlayUtils.so`** | 다섯 순정 변환기 함수와 의존 라이브러리를 확인합니다. 스텁 차종용 `libev6aac.so`는 다섯 번째 패치(`[patch.13]`)와 별개인 동적 목록의 마지막 조건부 공급 파일입니다 |
| **`libCarPlayAudio.so`** | 새 순정 파일에서 `qualify-native`로 네 함수의 구현·호출·재배치 및 CarPlay 안내음 자동 보정·`101`번 PCM 계측/공급 여유(`out_md5=4ad0faab`)를 확인한 뒤 출력 지문을 고정합니다. 설치 시 Utils의 변환기·AAC 및 별도 Opus 공급 파일도 함께 확인합니다. [오디오 레시피와 설치 코드표](technical/native-audio-porter.md) |
| **`libiap2session.so`** | `[patch.2]` 포터 조각과 `libDCarPlay.so` iAP2 바인딩을 해당 순정 ELF에 재적용합니다. 잘린 상위·하위 TLV, 이웃 항목 경계, 바인딩 보류·재시도를 확인합니다. [네이티브 변경 근거](technical/modifications/native-config-and-runtime.md) |

> **네이티브 포터 입력 상한 및 출력 재검증:** `1.0.0-r4` Native 설치 패키지는 네이티브 `.lpd` 없이 네이티브 5종을 모두 `bin/lp-native-porter`가 처리하며, 입력 파일 상한은 `8 MiB`(`MAX_FILE`)이고 출력 파일을 교체하기 전에 임시 파일을 다시 읽어 생성한 바이트와 대조합니다([조립 포터](../src/kr-livepatch/native-porter/src/main.rs)). `bin/lp-danpung`의 LPD1 크기 상한(입력 `8 MiB`, LPD `6 MiB`, 복원 결과 `12 MiB`)은 `Fast` 패키지의 `.odex` 델타 복원 및 구버전 호환 경로에 사용됩니다([델타 복원](../src/kr-livepatch/rust/src/delta.rs) · [파일 읽기 및 출력 검증](../src/kr-livepatch/rust/src/main.rs)).

### 축 3. OEM Binder · 공조 · 좌석 · 계기판 능력 검증 (부트루프 방지 핵심!)

`DCore climate`는 `LEGACY_JAVA` 폴백 없는 Fail-Closed 단일 공조 서버로서 `DCL1` 요청을 처리하고 `DCB1`(`MethodId` 46개, `abi_ok_mask u64`)으로 `DipoBinderPort`에 OEM 호출을 위임합니다. 대상 차종의 안전 입력과 `DrivingSafetyGate`의 동기 판정을 확인합니다.

차종이 바뀌면 앱 바이트코드가 비슷하더라도 **차량 하드웨어·Binder ABI 차이**로 심각한 장애가 날 수 있습니다.

1. **`IBCMListener` `0x25`/`0x27` `out byte[]` 부트루프 점검:** `BCMService` 트랜잭션 코드가 변경되었는지 `CarApi.fingerprint()`와 `DipoListeners.replyOutArray()`로 확인합니다. `out byte[]` 응답 길이가 어긋나면 `system_server`가 `bad array lengths`로 부트루프에 빠집니다([EVOLUTION_AND_INSIGHTS_KO.md](research/EVOLUTION_AND_INSIGHTS_KO.md)).
2. **공조 온도 범위·내기/외기 코드 (`DATCService`):** `IDATCService.isNewTempRange()` 유무(`16.5..27.5 °C` vs 구형 `17..27 °C`, `LO=0x01`, `HI=0xfe`), 동승석 `0xfe` 부호 확장(`-2.0f`) 여부, 싱글존 공조 여부(`SYNC`/`DUAL` 가드), 내기순환 해제 쓰기 명령(`vr(11, 0, 0)` vs 구형 코드), `onTemperatureInformation` 외기 온도 콜백 단위를 확인합니다.
3. **좌석 열선·통풍 이중 백엔드(`USM` + `BCM+VR`) 및 핸들 열선 사양:** 전·후석 유무, 통풍 시트 지원 여부, `USMService` 사양(`get*SeatHeat_*Option()` 반환값 `1/2/5/6`) 또는 비-USM 차량(캐스퍼 등)의 `BCM` 사양·상태 및 `VR` 사양(`BCM+VR` 백엔드: 1열 `VR` 주 경로 + `BCM` 1회 폴백, 2열 `BCM`), 핸들 열선 옵션(`getStrgWhlHeatingOpt()`), `DCL1` 26워드 `SEAT_CAPS`/`STEER_MAX`, `ops 23..32` 직접 제어 응답 및 `climprobe v=1` 사양 프로브 출력을 호스트 시험에 먼저 추가합니다.
4. **우핸들(RHD) / 내연기관(ICE)·HEV · 디스플레이 크기 차이:** 우핸들 차량이나 내연기관(캐스퍼·그랜저·쏘렌토·K8 등)에서 `SIDE_DRIVER`/`SIDE_PASSENGER` 레일 배치, 디스플레이 해상도(12.3"/10.25" `1920×720` vs 8인치 `1280×720`), 전기차 전용 히트펌프/전력 옵션, 후석 공조 유무를 대조합니다.
5. **계기판 표현 능력 사전 시험:** 실제 전화 패킷을 연결하기 전에 주차 상태에서 [`src/kr-cluster-pattern-r2`](../src/kr-cluster-pattern-r2/kr/danpung/clupat2/Cases.java) (`pattern.jar`)로 대상 계기판이 지원하는 화살표 코드·추천색·`barGraphLevel` 범위를 독립적으로 확인합니다.

### 축 4. 무선 Wi-Fi 백엔드 · `featurexml.cfg` 확인

- 대상 차종의 `/system/onebin/<model>/featurexml.cfg`에 3개 무선 권한 제외 행(`wifihotspot.xml`, `androidauto_wireless.xml`, `carplay_wireless.xml`)이 존재하는지, 혹은 다른 경로·표기를 쓰는지 확인합니다.
- 내장 Wi-Fi 칩이 탑재된 차종(일부 고급 트림/신형)은 `dp-usbwifi-provider`의 `BuiltinGate`가 `BUILTIN_PRESENT`로 자동 양보하는지 확인하고, 내장 Wi-Fi가 없는 차종은 `usb-wlan0` 또는 외부 `hostapd` 동글에서 5 GHz 채널과 `ApLease`가 정상 공급되는지 점검합니다([wireless-provider.md](technical/wireless-provider.md)).

### 4.1 한국형 Gen5W 차종군별 우선 점검 차이표 (포팅 조사 가이드)

아래 표는 정식판 `1.0.0-r4`의 등록 프로필 9개와 그 밖의 국내형 Gen5W를 비교할 때 먼저 확인할 항목입니다. Native는 V039 명시값 14개와 국내형 V039·V040 패턴 2개를 사용합니다. [세부 버전과 활성 모델](INSTALL_AND_SAFEMODE_KO.md#23-지원-차량-안내) 및 순정 지문을 대조하세요. [복원 검증](VERIFICATION_KO.md)은 해당 순정 입력에 한정됩니다.

| 차종군 예시 (`onebin/<model>`) | 순정 바이너리 · 공유 이미지 점검 | `libCarPlayUtils.so` 코덱 점검 | 공조 · 좌석 · 디스플레이 · Wi-Fi 중점 점검 |
|---|---|---|---|
| **아이오닉 5 (`neev_kr`, 공식 기준)** | `NEEV.KOR.*` / `ECOHMC.KOR.*` V039(`260902`)·V040(`261103`) 기준 각 22파일 고정 | FDK AAC · Opus 내장 (`e85385d7`, `ev6aac` 불필요) | 12.3" `1920×720`, 신형 `16.5..27.5 °C`, 전·후석 열선/통풍(`USM` 백엔드), 내장 Wi-Fi 없음(USB Wi-Fi) |
| **현대 캐스퍼 (`ax1_kr`, 공식 프로필)** | `AX1.KOR.*` / `HYUNDAI.KOR.*`(`ax1_kr` 활성 모델 확인) V039·V040 각 22파일 등록(V039 기준 `.so` 5종 등 9파일은 NEEV와 동일, 7개 앱 `.odex` 전부와 `.apk` 5종·`featurexml.cfg` 상이; 동일 지문 팩으로 `porter` 7/7 통과; 수준 ①·② 완료, 실차 테스트 필요) | FDK AAC · Opus 내장 (`e85385d7`, `ev6aac` 불필요) | **8인치 `1280×720` 패널**(확장된 `1280×720` `SurfaceView`에 `1920×1080` `16:9` `1.5×` 풀스크린 AA Hero + 비-USM `BCM+VR` 시트 백엔드 + 무선 CarPlay S0 순정·S1/S2 물리 치수 보정(5 mm 단위, 순정 픽셀과 `viewArea` 보존)), 싱글존 `SYNC` 가드, 내장 Wi-Fi 없음(USB Wi-Fi) |
| **현대 투싼 하이브리드 (`nx4_kr`, 공식 프로필)** | `NX4.KOR.*` / `HYUNDAI.KOR.*`(`nx4_kr` 활성 모델 필수, `nx4hev_kr` 설정 비교 보관, V036 미지원) V039·V040 각 22파일 등록, 동일 지문 팩으로 `porter` 7/7 통과 및 네이티브 5종 ARM 출력 일치(수준 ①·② 완료, 실차 테스트 필요) | FDK AAC · Opus 내장 (`e85385d7`, `ev6aac` 불필요) | 하이브리드 공조·좌석 옵션, 디스플레이 해상도, 내장 Wi-Fi 탑재 트림 여부 실차 확인 필요 |
| **아이오닉 6 2023 (`ceev_kr`, 공식 프로필)** | V039 전용 `CEEV.KOR.*`(활성 모델 비어 있거나 `ceev_kr`) / 공용 **`ECOHMCSE.KOR.*`**(`ceev_kr` 활성 모델 필수 — `ECOHMC.KOR.*` 아님). 차량 추출본 22파일·독립 체크섬 대조 및 `porter` 7/7 통과(`HKMC_GPM.odex` `24889def…`, `libautoreceiver_infobank.so` 재링크 순정 `dbfe7bd2…` → 구조 포터 출력 지문 [`profile.json`](../profiles/hyundai/ceev/kor/260902/profile.json) 고정, `onebin/ceev_kr/featurexml.cfg` `6c739ea4…`; 공식 암호화 매체 평문 대조 및 수준 ③·④ 실차 시험 대기). [V040](../profiles/hyundai/ceev/kor/261103/profile.json)은 `CEEV`·`ECOHMCSE` 모두 활성 모델 `ceev_kr` 필수, 전체 빌드 입력 67개 | FDK AAC · Opus 내장 확인 (`e85385d7`, `ev6aac` 불필요) | 12.3" 와이드 화면, 전·후석 공조·시트 사양 및 USB Wi-Fi 실차 확인 필요 |
| **기아 EV6 (`cvev_kr`, V040 등록)** | `CVEV.KOR.*` 또는 `ECOKMC.KOR.*`와 활성 모델을 함께 확인. [V040 기준 지문](../profiles/kia/cvev/kor/261103/profile.json) 22개, 전체 빌드 입력 66개 | 등록된 `libCarPlayUtils.so`는 `e85385d7`로 입력과 출력 MD5가 같습니다. 구형 `-6735` 스텁에서만 `qualify-native` 결과에 따라 선택형 `ev6aac` 어댑터를 별도로 검증합니다. | 기아 공조 UI·전환형 조작계와 `DATCService` 내기/외기 코드, 좌석 단수(`1/2/5/6`) 확인 |
| **내연기관 · HEV (그랜저 `gn7_kr` · 쏘렌토 `mq4_kr` · K8 `gl3_kr` 등)** | ccNC가 아닌 **Gen5W KitKat(SDK 19)** 연식인지 먼저 확인 (ccNC는 포팅 불가) | 순정 코덱 내장 여부 확인 필요 | 10.25"(`1920×720`, `realDensity=200`) / 8" 화면 확인, 구형 `17..27 °C` vs 신형 `16.5..27.5 °C`, 후석 공조 존, 2단 vs 3단 통풍/열선, 내장 Wi-Fi 탑재 트림 여부 |

### 축 5. 네이티브 5종 승인과 USB 패키지 조립

이 단계는 Linux x86-64 또는 WSL2에서 진행합니다. `qualify-native`는 외부 포팅 프로필을 갱신하므로 원본 지문과 대조한 작업 사본을 사용합니다. [소스 조립과 승인 조건](technical/native-assembly-porter.md)에 맞춰 `DANPUNG_NATIVE_PLANS`를 지정하고, 7개 앱의 DEX 지문 팩을 준비합니다. 아래 셸은 Phase 2의 `PORT_ID`·`STOCK_ROOT`를 사용합니다. 외부 프로필을 검사하는 예시이며, [정식 Native 포장기](../tools/package_usb.py)는 등록된 기준 프로필만 받습니다.

```bash
(
set -eu
export PYTHONDONTWRITEBYTECODE=1
python3 -I -B tools/vehicle_port.py qualify-native \
  --profile "build/ports/$PORT_ID/profile.json" --stock "$STOCK_ROOT"

python3 -I -B tools/package_usb.py --safemode-only --output "build/ports/$PORT_ID/safemode-usb"

python3 -I -B tools/package_usb.py --verification-only \
  --profile "build/ports/$PORT_ID/profile.json" \
  --stock "$STOCK_ROOT" \
  --porter-dir "build/ports/$PORT_ID/porter-pack" \
  --output "build/ports/$PORT_ID/candidate-usb"
)
```

`_Verification.zip`은 외부 프로필의 중간 대조용입니다. 새 대상의 규칙과 지문, 활성 모델 판정, 7개 앱의 ARM·Java 대조와 순정 최적화를 검증한 뒤 출고 범위를 정합니다. 기존 정식판을 재현할 때는 [전체 체인](BUILD_HOSTS_KO.md#d-정식-출고)의 `--native-release`를 사용합니다. 설치본의 `package_variant=native`, `build_tier=official-release`, `native_rule_count=14`, `fast_delta_count=0`과 시험 표식 부재를 확인하세요. 등록되지 않은 입력을 기존 프로필에 덮어쓰지 않습니다.

---

## 5. Phase 5: 단계별 정차(P단) 실차 인수 기준표

새 차종을 차량에 적용할 때는 **반드시 비상용 `Danpung_SafeMode_On_USB.zip`을 별도 FAT32 USB에 미리 준비**하고, **순정 `/system`을 수정하는 구형 패키지가 없는 `NEMESIS 1.17.2+` (`wrapper=1`) 환경**에서 정차(P단) 상태로 검증합니다.

| 검증 단계 | 합격 기준 | 참조 문서 |
|---|---|---|
| **1. PC 구조 · `dalvik-verify` · `porter-fp` · 호스트 시험** | 22개 순정 지문 일치, `.so` 5종의 실제 ARM 설치 결과 일치, 7-DEX `dalvik-verify` (`violations=0`), `porter serve` 7/7 통과와 순정 옵코드 0바이트 감사, Native ARM·PC Java 결과 대조 및 순정 최적화 확인, `package_format` C-구조체·설정(`24/19/44` 공개/은퇴/정리 대상, 별칭 `lane_log`, 속성명 31자 이내)/9개 트램펄린 `mksh -n`/금지명령 감사 통과, `tools/check.py` 100% 통과 | [build-toolchain.md](technical/build-toolchain.md) · [verification.md](technical/verification.md) |
| **2. 설치 · 무결성 · 안전 모드 왕복** | Native 포터의 변환과 순정 최적화 완료 후 재부팅. **진단 → LivePatch**에서 `마운트 13/13 · 팜 8/8`(기본 구성 21/21)을 확인합니다. 다른 버전이나 별도 어댑터를 사용한 경우 해당 `livepatch-targets.txt`를 기준으로 대조합니다. 안전 모드 전환, 순정 부팅, 복귀 및 제거 후 순정 동작도 확인합니다. | [설치와 복구](INSTALL_AND_SAFEMODE_KO.md) · [패키지 계약](technical/profiles-package.md) |
| **3. 무선 연결 · 전환 · 오디오 · 장기 주행** | 최초 BT 페어링(30초 타임아웃 없음), 무선 AA(5 GHz·`AAC-LC`) & 무선 CP(`resetUSB` 미차단), 양방향 `AA ↔ CP` 단일 패스 전환, 자동 화면 진입 & `MainAudio` 비토글 자동 재생, 15분 이상 연속 유지 시 `EMFILE`/`FATAL` 0건 | [CONNECTION_CHECK_KO.md](CONNECTION_CHECK_KO.md) · [connection-fixes.md](technical/connection-fixes.md) |
| **4. 계기판 · HUD · 공조 · 테마** | 주차 패턴 시험(`pattern.jar`) 합격, AA/CP 주 회전·차선 띠·근접 AR 옆 막대(단속 경고 양보 포함)·HUD 거리 일치, AA Hero 공조(캐스퍼는 `1920×1080` 풀스크린 영상·실측 `SurfaceView` 터치 좌표·`BCM+VR` 시트 백엔드·싱글존 `SYNC` 가드 포함) & 외기 시트 자동 선택 & 핸들 열선 & 물리 버튼 동시 조작 정합, 후방카메라/통화 중 쓰기 잠금, 무선 CarPlay S0/S1/S2 재연결·공조·표시·오디오 설정(`cp_scale`·`cp_dock`·`cp_fps`·`cp_nav_db`) 응답, AX1 S1/S2 물리 치수 보정 및 순정 픽셀·분할 표시 영역 보존 | [climate-theme.md](technical/climate-theme.md) · [system-lifecycle.md](technical/system-lifecycle.md) |

### 5.1 포팅 시험 중 주요 오류 증상별 즉시 대응표

| 발생 단계 · 증상 | 가장 유력한 원인 | 즉시 확인할 위치 |
|---|---|---|
| 설치 시작 `<0.5초` 만에 중단 (`incompatible stock binary`) | 네이티브 명세와 차종의 ABI·코드 배치 또는 코덱 공급자 조건 불일치 | `vehicle_port.py check --stock`으로 22개 지문 중 상이한 파일 식별 |
| `pre.sh` 거부 (`wrapper=1` 또는 `automotive` 11심볼 누락) | `NEMESIS 1.17.2+` 업그레이드 후 1회 재부팅 미수행, 또는 계기판 프레임워크 API 상이 | `nemesis livepatch status` 첫 줄 및 `/system/framework/automotive.{odex,jar}` |
| Native 앱 변환 중단 | 펌웨어 세대, 부팅 의존 파일, 앱별 규칙 지문과 편집 대상의 유일성, 순정 최적화 출력 확인 | [Native 포터 검증](technical/native-dex-porter.md#재현과-검증) · [차종 제보](ISSUE_REPORT_KO.md) |
| Universal `engine=dex` `porter` 또는 `dexopt` 단계 실패 / 런타임 `IllegalAccessError` | 메서드 본문 상이(`overrides/` 필요), KitKat `DEX035` 위반, `private` 접근 위반(`dexopt`는 `rc=0` 통과 후 런타임 `0xed`!), `wide` 레지스터 쌍 오염 | `/data/nemesis/logs/livepatch-danpung.log` 마지막 줄 + `toolchain/chain/dalvik_verify.py` + [build-toolchain.md](technical/build-toolchain.md#4-kitkat-dalvik-dex035-바이트코드-및-smali-훅-함정-개발자-필독) |
| 부팅 직후 `system_server` 재시작 반복 (`tries > 2` 자동 안전 모드 진입) | `IBCMListener` `0x25`/`0x27` `out byte[]` ABI 불일치 또는 `CarApi` 트랜잭션 코드 어긋남 | 안전 모드 순정 부팅 후 `logcat`의 `bad array lengths` / `CarApi.fingerprint()` 점검 |
| 무선 CarPlay 연결 직후 6초 뒤 USB 동글 끊김 또는 신규 AA 페어링 30초 타임아웃 | `DipoService.resetUSB()` 훅 누락 또는 `BluetoothEndpoint >= 15` 오개방 | `skipWirelessUsbReset()` 호출처 및 `ro.protocol.version=14` 유지 여부 확인 |

> **필수 안전 경고:**
> - **화면이 뜨지 않는 차는 단풍으로 되돌릴 수 없습니다.** 안전 모드 USB도 부팅·화면 표시가 살아 있는 상태를 전제하므로, 특히 `IBCMListener`처럼 `system_server`에 직접 붙는 ABI 변경을 처음 시험할 때는 부팅 실패 카운터(`tries > 2`)가 정상 작동하는 `NEMESIS 1.17.2+` 환경에서 단계적으로 검증하세요.
> - **절대 `NEMESIS Manager → Settings → Wipe NEMESIS`를 테스트 초기화 수단으로 쓰지 마세요.** `usb-handler`까지 영구 삭제되어 최신 OTA 펌웨어 차량에서 NEMESIS 재설치가 영구 차단될 수 있습니다. 패키지 초기화는 반드시 `My Packages → Uninstall`만 사용하세요.
> - 실차에서 직접 확인한 기능만 [VERIFICATION_KO.md](VERIFICATION_KO.md)와 해당 차종 기능표에 기록하고, 미확인 기능(예: HUD 미장착 트림, 통풍 미장착 좌석, 특정 내비 앱의 차선 송신율)은 명확히 구분해 표기합니다.
