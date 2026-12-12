# `NEMESIS 1.17.2+` 하이브리드 LivePatch, `lp-danpung` · `engine=dex` 지문 팩, `LPD1` 포맷 및 차종 프로필 계약

`0.9.7-r6` 정식 릴리스(`tier=official-release`)는 `id=danpung`, `package-version=0.9.7.6`, 관리 앱 `v36`(`versionCode=36`)입니다. 공식 Fast의 복원 대상은 V039 4종·V040 3종이며 고유 LPD1 델타는 34개입니다. 공식 Universal에는 V039·V040 지문 팩이 각 28파일씩(총 56파일) 들어갑니다. 시험용(`tier=fast-test`) NEEV V040 Fast는 4선택자·7델타, NEEV Fast는 8개 선택자·14델타, NEEV+AX1 Fast는 16개 선택자·28델타이며, 정식 새 설치 기본값(S0, `dev=off`)과 달리 시험 빌드 설치 시 개발 시험 기본값 6종이 적용됩니다. [버전별 검증 범위](../CHANGELOG_KO.md)

포터 신규 클래스(`N` 행)는 앱별 바이트코드 폐포(`LEGACY_JAVA` 공조 근 제거 포함)를 적용해 최소화했습니다. 런타임 표기는 `danpung-0.9.7-r6 lanes-v35`입니다(`lanes-v35` 유지). [앱별 클래스 수와 보존 조건](../CHANGELOG_KO.md#앱별-포터-신규-클래스-수)

---

## 1. `/system` 직패치(`0.8.x`)에서 `NEMESIS 1.17.2+` 하이브리드 LivePatch(`0.9.4-r1`)로의 전환

| 비교 항목 | 구형 `/system` 직패치 (`0.8.0-r6c` / `0.8.2` Stock-Vault) | `NEMESIS 1.17.2+` 하이브리드 LivePatch (`0.9.4-r1` 도입 · 현행 `0.9.7-r6`) |
|---|---|---|
| **`/system` 쓰기 여부** | `remount,rw` 후 APK·`.so`·`featurexml.cfg`·XML·`build.prop` 직접 덮어쓰기 및 `.odex` 삭제 | **0 바이트.** 모든 빌드 결과는 `/data/nemesis/livepatch/out/`에 생성되고 부팅 시 읽기 전용 바인드 마운트(`MS_BIND \| MS_REMOUNT \| MS_RDONLY`) 또는 `tmpfs` 심볼릭 링크 팜으로 중첩 |
| **패키지 토폴로지** | `danpung`과 `danpung.manager`를 분리하고 Stock-Vault 백업을 사용 | 단일 패키지 `id=danpung`. 공식 Fast는 관리 앱 델타 34개, Universal은 V039·V040용 28파일씩을 담고 설치 시 한 팩을 선택합니다. NEEV 전용 Fast는 델타 14개를 사용합니다. |
| **설치·업데이트 실패 위험** | `ro,remount` `EBUSY`(r8.1), `toolbox mv -f` 거부(`0.8.2-r1`), 반쯤 덮어쓴 `/system` 오염 위험 | `lp_prepare()`가 `/data/nemesis/livepatch/work/danpung`에서 전량 빌드·검증한 뒤 성공 시에만 원자적 커밋(`lp_commit()`). 설치 큐 완료 후 **단일 재부팅 카운트다운**(`stop=`은 `repair` 전용) |
| **부트루프 복구** | 별도 Recovery USB 필수 | NEMESIS 내장 부팅 실패 카운터(`tries > 2` / `zy > 3`) 자동 안전 모드 + `app_process.real` 선기록 보호 + 앱 토글 + `Danpung_SafeMode_On_USB.zip` 3중 보호 |
| **타 패키지 공존 및 다중 차종** | 같은 `/system` 파일 충돌 및 빌드별 `.lpd` 개별 생성 | 순정 `/system` 보존 + **`engine=dex` 메서드 단위 체이닝**(비충돌 메서드 공존 가능) + 공식 7개 프로필(V039 4차종 `neev_kr`·`ax1_kr`·`nx4_kr`·`ceev_kr` + V040 `261103` 3차종 `neev_kr`·`ax1_kr`·`nx4_kr`) 및 국내 `>= V039` 포팅 |

### 1.1 왜 `NEMESIS 1.17.2` 이상과 업그레이드 직후 1회 재부팅이 필수인가

단풍 `0.9.4-r1` 이후(현행 `0.9.7-r6` 포함)는 `NEMESIS.data`에 `version=1.3` 및 **`depends=usb-handler@>=1.17.2`**를 강제하고, 패키지 내부 `scripts/pre.sh` 트램펄린(`DCore hook pre`, 저장소 [`packaging/runtime/scripts/pre.sh`](../../packaging/runtime/scripts/pre.sh) → [`pre.rs`](../../src/d-native/crates/d-core/src/hooks/pre.rs))에서 `nemesis livepatch status` 첫 줄의 `wrapper=1`을 검증합니다.

1. **`1.17.2+` 필수 사유:** `1.17.0`의 엔진 파일 누락과 `1.17.1`의 `engine=exec` 통째 `.odex` 교체 한계를 넘어, **`NEMESIS 1.17.2`**가 도입한 `version=1.3` `engine=dex` 지문 팩(`pack=`, `app=`, `fp/*.{zip,ids}`, `delta/*.delta`, `ref/*.res`), 메서드 단위 체이닝, 최초 래퍼 설치 시 `/system/bin/app_process.real` 선기록 보호, 그리고 설치·제거 큐 완료 후 단일 재부팅 카운트다운을 활용합니다.
2. **1회 재부팅이 `wrapper=1`을 켜는 이유:** NEMESIS 업데이트 스크립트 자체는 `/system/bin/app_process`를 즉시 교체하지 않습니다. 업데이트 후 **첫 부팅 시 `watchdog`(`svc.c`)이 `lp_wrapper_install()`을 실행**해 순정 `/system/bin/app_process`를 `/system/bin/app_process.real`로 선기록 보존하고 5줄 셸 래퍼를 설치해야 비로소 `wrapper=1`이 활성화됩니다.
3. **Zygote 선택적 가로채기:** 이 래퍼는 인자에 `" --zygote "`가 포함되고 `$NO_ADDR_COMPAT_LAYOUT_FIXUP`이 비어 있을 때만 `/system/xbin/nemesis boot-apply`를 동기 실행한 뒤 `exec /system/bin/app_process.real "$@"`를 호출합니다. 따라서 일반 CLI(`am`, `pm`, `dp-usbwifi-provider`, `pattern.sh`)는 오버헤드 없이 곧장 `app_process.real`로 실행됩니다.

```mermaid
sequenceDiagram
    participant Init as Android init
    participant Wrap as /system/bin/app_process (wrapper=1)
    participant Nem as /system/xbin/nemesis boot-apply
    participant Lower as LP_LOWER (비재귀 순정 /system)
    participant Zyg as /system/bin/app_process.real (Zygote)

    Init->>Wrap: --zygote 기동
    Wrap->>Nem: 동기 호출 (일반 am/pm/서비스는 우회)
    Nem->>Nem: /data/nemesis/livepatch/boot 갱신 (tries, zy)
    alt safe=1 또는 tries > 2 또는 zy > 3
        Nem->>Nem: lp_unmount_all() -> 순정 부팅
    else 정상 부팅
        Nem->>Lower: 비재귀 읽기 전용 바인드 (진짜 순정 바이트 노출)
        Nem->>Nem: table 전 행 stock_md5 & out_md5 검증 (손상 시 LP_DAMAGED 기록)
        Nem->>Nem: [patch.1..4, 13] lp-native-porter (.so 5종) + [patch.12] lp-danpung (featurexml) + [patch.5..11] engine=dex (7 앱) RO 바인드
        Nem->>Nem: [file.1..7] 권한 XML·D 라이브러리 읽기 전용 팜
        Nem->>Nem: [prop.1..4] 속성 적용
    end
    Wrap->>Zyg: exec app_process.real
    Note over Nem,Zyg: sys.boot_completed=1 유지 5초 후 watchdog이 lp_boot_ok() 호출 -> tries=0 초기화
```

---

## 2. 하이브리드 엔진: `engine=exec` (`bin/lp-native-porter` · `bin/lp-danpung`) + `engine=dex` (`files/porter/`)

단풍 `0.9.7-r6`은 네이티브 바이너리·설정(`[patch.1..4, 12, 13]`)과 Pure-Odexed 시스템 앱(`[patch.5..11]`)에 각 영역의 장점을 극대화하는 이중 엔진을 결합합니다(`0.9.4-r1` 도입 당시에는 `[patch.1..4]` 네이티브 4종을 `bin/lp-danpung`과 `LPD1` 델타로 처리했으며, `0.9.4-r5` 이후 네이티브 5종 전체가 `bin/lp-native-porter` 0-LPD 구조로 전환되었습니다; [현행 포터 구조](native-assembly-porter.md)).

| 비교 기준 | `[patch.1..4, 13]` `bin/lp-native-porter` & `[patch.12]` `bin/lp-danpung` (`engine=exec`) | `[patch.5..11]` `engine=dex` (`files/porter/` 지문 팩) / `Fast` `engine=exec` 34델타 |
|---|---|---|
| **적용 대상** | 네이티브 `.so` 5종(`lp-native-porter`, `files/native-porter/` `16`파일, `.lpd` `0`개) + `/system/onebin/*/featurexml.cfg`(`lp-danpung`) | Pure-Odexed 시스템 앱 7종 (`HKMC_GPM`, `HKMC_DiPO`, `HKMC_Navi_ExSL`, `Iap2ServerApp`, `PhoneProjection`, `Bluetooth`, `HKMC_BtSettings`) |
| **패키지 전달 형식** | 정적 ARMv7 musl 실행기 두 개와 조립 입력 `files/native-porter/`, 역할별 지문 표 `files/lp/` | Universal의 `files/porter-v039/`·`files/porter-v040/` 각 28파일과 다이제스트 목록 또는 Fast의 `patches/<App>.<8hex>.lpd` |
| **패키지 OEM 바이트** | **0 바이트** (소스·구조 지문·조립 조각만 수록) | **0 바이트** (`validate_porter_fp_zip()`이 `.dex`/`.odex`/ELF/smali 옵코드 0건 강제 감사) |
| **다중 차종 및 타 패키지 공존** | ELF 심볼·재배치·호출 문맥 구조 매칭(`CEEV` 재링크 AA 수신기 포함) 및 `audit-audio` 코덱 선검사 | `Universal`은 V039·V040 두 세대 팩(56파일 중 설치 시 해당 세대 28파일을 `files/porter/`로 원자 게시; 미등록 차세대 `V04x` `compat` 후보는 기본 V039 팩을 배정받으며 포터 앵커 불일치 시 커밋 전 Fail-Closed로 설치 전체 중단·`/system` 무변경)의 메서드 본문 형태 매칭 + 리소스 ID 재작성으로 **공식 7개 프로필 + 국내 `>= V039`** 지원 및 비충돌 타 `engine=dex` 패키지와 체이닝; `Fast`는 공식 7개 프로필(V039 4개 + V040 3개)에서 34개 고유 `LPD1` 델타로 고속 복원 |
| **NEMESIS `chain_key()` 무효화** | 각 실행기의 4 KiB `DANPUNG_LP_MANIFEST_V2` 슬롯은 빌드와 역할, 외부 표 경로와 그 SHA-256을 고정합니다. 표를 바꾸면 `md5(tool)`도 바뀝니다. | `id@package-version` 기준. 같은 버전에서 강제 재빌드하는 명령은 `nemesis livepatch repair`입니다. |
| **보안·안정성 검증** | `O_NOFOLLOW` + 크기·ELF 검증, 비실행 `PT_GNU_STACK`, Rust `unsafe` 배제(매처), 호스트 32비트 + `qemu-arm-static` 공식 7개 프로필 네이티브 5종 ARM 출력 `35`건 검증 | 7-DEX 정적 Dalvik 검증(`dalvik-verify`, 앱 우선 해석 + `invoke-*`/`move-result*`, `violations=0`) + `porter_stage` 정확 `.delta` 클래스 범위 감사(`Bluetooth` 5개 BTCM 클래스) + KitKat ARM `dexopt` `Bluetooth` `365/365` 사전검증 회복 + 공식 7개 프로필 `49/49` DEX(`porter serve` 세대별 28파일 대조) |

### 2.1 `NEMESIS livepatch.c`의 `chain_key()` 캐시 함정과 4 KiB `.rodata` 각인

NEMESIS `livepatch.c`의 `chain_key()`는 `engine=exec` 단계의 캐시 키를 계산할 때 **`id@package-version`과 `md5(tool)`만 해시하고 `args`나 외부 파일 내용은 해시하지 않습니다.**

`bin/lp-danpung`은 `files/lp/manifest-dex.txt`, `bin/lp-native-porter`는 `files/lp/manifest-native.txt`를 검증합니다. `DANPUNG_LP_MANIFEST_V2`의 4 KiB 슬롯에는 `build`, `version`, `role`, `table`, `table_sha256`이 들어갑니다. DEX 표의 본문은 Fast 델타 행 또는 Universal 지문 팩 헤더를, 네이티브 표의 `asmfrag` 행은 각 조각 지문을 담습니다. [슬롯 판독](../../src/kr-livepatch/native/lp_manifest.rs) · [패키징 계약](../../tools/package_format.py)

### 2.2 실행 모드별 동작 흐름 (`lp-native-porter` · `engine=dex` · `lp-danpung`)

1. **`[patch.1..4, 13]` `engine=exec` · `bin/lp-native-porter fragment <feature>` (현행 `0.9.7-r6`):**
   - `files/native-porter/<feature>/fragment.fp`와 각인된 매니페스트 지문을 검증한 뒤 대상 ARMv7 ELF의 심볼·재배치·호출 문맥을 구조 매칭해 `<out>`을 생성·재검증합니다(구형 `0.9.4-r1`~`r4`의 `bin/lp-danpung so <key> <in> <out>` 경로는 `LPD1` 델타를 메모리 `MAXOUT = 12 MiB`로 복원·재검증하는 호환용으로 보존).
2. **`[patch.5..11]` `Universal` `engine=dex` (`pack=files/porter`) / `Fast` `engine=exec` (`bin/lp-danpung odex <App>`):**
   - 순정 V039 시스템 앱 7종은 `.apk` 내부에 `classes.dex`가 없고 형제 `/system/app/<App>.odex`가 `dey\n036\0` 40바이트 헤더 + 내부 `DEX035` + `BOOTCLASSPATH` 의존성 표를 담고 있는 pure-odexed 구조입니다.
   - `Universal` 설치 시 `NEMESIS 1.17.2` `porter`가 기기 안에서 각 앱에 대해 **`reading stock` → `matching names` → `porting / checking / building / optimizing`**을 실행하며, `Fast` 설치 시에는 `bin/lp-danpung odex <App>`가 공식 34개 고유 `LPD1` 델타에서 대상 DEX를 고속 복원한 뒤 `/system/bin/dexopt`로 현재 차량 프레임워크의 정확한 의존성 SHA-1 표를 가진 `.odex`를 생성합니다. [Rust ODEX 경로](../../src/kr-livepatch/rust/src/odex.rs)
3. **`[patch.12]` `engine=exec` · `bin/lp-danpung cfg featurexml <in> <out>` (`optional=1`):**
   - `/system/onebin/*/featurexml.cfg` 단일 와일드카드 대상에서 한국형 무선 권한 제외 3행만 앞에 `#`을 붙여 주석 처리합니다. 일치하는 행이 0개면 `<out>`을 삭제하고 **`exit 10`(NEMESIS pass-through)**으로 조용히 건너뜁니다.

> **주의 — `[file.1..4]`에 `optional=1`을 절대 쓰면 안 되는 이유:** NEMESIS `livepatch.c`에서 신규 파일 추가용 `[file.N]`에 `optional=1`을 붙이면 순정 `/system`에 해당 파일이 없을 때 **조용히 건너뛰어** 4개 무선 권한 XML이 전혀 생성되지 않습니다. [`package_format.py`](../../tools/package_format.py#L579-L596)가 빌드 시 `[file.1..N]`의 `optional=`/`create=`/`prebuilt=`/`src=` 키를 원천 차단합니다.

---

## 3. `LPD1` 바이너리 델타 포맷 명세

구형 `LPD1` 규격의 정수는 리틀엔디언이며, 호스트 검증 도구와 Rust 호환 모드가 다음 형식을 해석합니다. [델타 생성](../../tools/mkdelta.py) · [호스트 검증](../../tools/vehicle_port.py) · [Rust 델타 판독기](../../src/kr-livepatch/rust/src/delta.rs)

| 바이트 오프셋 | 크기 | 자료형 | 필드 및 검증 규칙 |
|---|---:|---|---|
| `0..3` | `4 B` | `char[4]` | 고정 매직 `"LPD1"` |
| `4..7` | `4 B` | `uint32` | 순정 입력 바이트 길이 `srclen` (상한 `MAXFILE = 8 MiB`) |
| `8..23` | `16 B` | `u8[16]` | 순정 입력 원시 MD5 (입력 파일 및 각인 매니페스트 `stock_md5`와 3중 일치 필수) |
| `24..27` | `4 B` | `uint32` | 복원 출력 바이트 길이 `outlen` (상한 `MAXOUT = 12 MiB`) |
| `28..43` | `16 B` | `u8[16]` | 복원 출력 원시 MD5 (복원 완료 후 실제 `obuf` MD5 및 매니페스트 `out_md5`와 일치 필수) |
| `44..47` | `4 B` | `uint32` | 압축 모드 `comp`: `0` = 무압축, `1` = raw DEFLATE (RFC 1951, `wbits=-15`, zlib 헤더 없음) |
| `48..51` | `4 B` | `uint32` | 뒤따르는 페이로드 길이 `paylen` (`52 + paylen == file_len`, 전체 델타 상한 `MAXDELTA = 6 MiB`) |
| `52..` | `paylen` | `bytes` | raw DEFLATE(`comp=1`, 압축 해제 상한 `MAXRAW = 16 MiB`, 트레일링 바이트 금지) 또는 평문 `body` |

압축을 푼 `body`의 내부 구조는 `bsdiff4` 3-블록 형식입니다.
1. `nctrl` (`uint32`): 제어 삼중항 개수.
2. `ctrl[nctrl]` (`12 × nctrl B`): 각 항목은 부호 있는 32비트 `(x, y, z)` (`<iii`). `x >= 0`, `y >= 0`이며, `obuf[newpos + k] = (diff[dpos + k] + stock[oldpos + k]) & 0xff` (`x`바이트, `oldpos + k` 범위 밖은 `0`으로 처리) 후 `extra`에서 `y`바이트 복사, `oldpos += x + z`.
3. `dlen` (`uint32`) + `diff[dlen]` + `elen` (`uint32`) + `extra[elen]`. 모든 오프셋/길이 검사는 32비트 랩어라운드를 막기 위해 `x > outlen - newpos` 형태의 뺄셈으로 수행됩니다.

---

## 4. 차종 프로필(`profile.json`) 22-파일 스키마와 국내형 `>= V039`의 두 호환 등급

### 4.1 `profile.json` 스키마 (공식 7개 프로필: V039 4개 + V040 3개)

V039 4개 프로필([`neev/260902`](../../profiles/hyundai/neev/kor/260902/profile.json), [`ax1/260902`](../../profiles/hyundai/ax1/kor/260902/profile.json), [`nx4/260902`](../../profiles/hyundai/nx4/kor/260902/profile.json), [`ceev/260902`](../../profiles/hyundai/ceev/kor/260902/profile.json))과 V040 3개 프로필([`neev/261103`](../../profiles/hyundai/neev/kor/261103/profile.json), [`ax1/261103`](../../profiles/hyundai/ax1/kor/261103/profile.json), [`nx4/261103`](../../profiles/hyundai/nx4/kor/261103/profile.json))은 모두 스키마 버전 `1`을 따릅니다.

| 필드 | 의미 및 검증 계약 |
|---|---|
| `schema`, `id`, `name`, `platform` | `schema=1`, `id`는 `제조사/모델/지역/펌웨어` 4세그먼트(`hyundai/{neev,ax1,nx4,ceev}/kor/260902` 및 `hyundai/{neev,ax1,nx4}/kor/261103`), `platform`은 `Gen5W TCC803x, Android 4.4.2 Dalvik` |
| `stock_product`, `target_product`, `selectors`, `model` | 공식 7개 프로필이 중복을 제외한 국내형 V039·V040 제품 선택자 24개(`751 B`)를 사용합니다. 공통 패키지의 모델은 `neev_kr,ax1_kr,nx4_kr,ceev_kr`입니다. 각 프로필의 `stock_product`와 `target_product`는 해당 `selectors`에 포함됩니다. |
| `stock` (정확히 22개 키) | 7개 시스템 앱의 `.apk`+`.odex`(14개) + 5개 `.so`(`libautoreceiver_infobank`, `libiap2session`, `libCarPlayAudio`, `libCarPlayCore`, `libCarPlayUtils`) + `framework/com.broadcom.bt.jar` + `etc/permissions/com.hkmc.software.wifi.module.xml` + `onebin/<model>/featurexml.cfg` 각각의 `size`, `md5`, `sha256` |
| `patches[]` (고정 13행) | `index` (`1..13`), `kind` (`so`/`odex`/`cfg`), `key`, `stock_rel`, `target`, `stop`, `stock_md5`, `out_md5`, `output_sha256`, `pkg_delta`, `delta_sha256`, `native_recipe`, `optional`. 패키지 생성 시 네이티브 5종(`[patch.1..4, 13]`, `pkg_delta=null`, `delta_sha256=null`)은 `native_recipe`를 사용해 `bin/lp-native-porter`(`args=fragment <feature>`, `.lpd` 0개)로, `[patch.5..11]`은 `Fast`에서 34개 고유 `LPD1` 델타(`bin/lp-danpung odex`)로 또는 `Universal`에서 V039·V040 두 세대 지문 팩(56파일 중 설치 시 해당 세대 28파일 `files/porter/` 원자 게시)으로, `[patch.12]`는 `bin/lp-danpung`(`cfg featurexml`)으로 조립됩니다(비기준 프로필은 `[patch.5..11]`의 `out_md5`/`pkg_delta`가 `null`이며 `Fast` 34델타 또는 `Universal` 지문 팩으로 복원·매칭합니다) |
| `reference` | `true`인 기준 프로필(`neev`)은 `vehicle_port.py bind`의 직접 덮어쓰기를 거부하고 `packaging/reference.sha256`으로 고정 대조 |

### 4.2 국내형 Gen5W `>= V039` 호환성 검사 (`DCore` `platform.rs` 및 `hooks/pre.rs`)

패키지 내부 `scripts/pre.sh` 트램펄린([`packaging/runtime/scripts/pre.sh`](../../packaging/runtime/scripts/pre.sh))이 호출하는 [`src/d-native/crates/d-core/src/hooks/pre.rs`](../../src/d-native/crates/d-core/src/hooks/pre.rs)와 [`src/d-native/crates/d-core/src/ctl/platform.rs`](../../src/d-native/crates/d-core/src/ctl/platform.rs)는 엄격한 `(펌웨어, 활성 모델)` 허용 쌍과 공급 기능을 확인합니다.

1. **엄격한 5-세그먼트 `>= V039` 펌웨어 및 모델 토큰 검사:** `ro.build.product`는 정확히 `[A-Z0-9_]+.KOR.[A-Z0-9_]+.(V039|V0[4-9][0-9]|V[1-9][0-9][0-9]).[0-9][0-9][0-9].[0-9][0-9][0-9][0-9][0-9][0-9]` 형식이어야 하며(비-KOR·V039 미만·비정형 문자열 즉시 거부), 활성 모델(`ll_onebin_model`)은 `ro.mobis.targetdir`·`ro.mobis.onebindir`·`/system/onebin/*`를 검사해 `none`(후보 0개), `ambiguous`(속성 충돌·다중 디렉터리·32자 초과 — **항상 `unsupported`**), `unreadable`(심볼릭 링크·권한 불가·비정상 문자 — **항상 `unsupported`**)을 엄격히 분리하고 국내 모델 토큰은 `[a-z0-9][a-z0-9_]*_kr`만 허용합니다(단독 `_kr`·선행 `_`·대문자 거부).
2. **공식 프로필 등급(`verified`) vs 추가 호환 등급(`compat`):**
   - **전용 공식 V039(`NEEV`, `AX1`, `NX4`, `CEEV` `.260902`):** 자기 모델 또는 `none`만 `verified`, 타 모델은 모두 `unsupported`.
   - **공용 공식 V039(`.260902`):** `ECOHMC`는 `neev_kr`만 `verified`, `ECOHMCSE`는 `ceev_kr`만 `verified`, `HYUNDAI`는 `ax1_kr|nx4_kr`만 `verified`이며 `none`과 타 공식 모델은 `unsupported`, 그 외 유효한 미명시 `*_kr`는 `compat`.
   - **공식 V040**. 261103의 `NEEV/ECOHMC`는 `neev_kr`, `AX1`은 `ax1_kr`, `NX4`는 `nx4_kr`, `HYUNDAI`는 `ax1_kr` 또는 `nx4_kr`가 필요합니다. `0000`과 `S5W_M`을 모두 확인합니다. 다른 날짜·펌웨어의 미등록 차세대 `V04x` 호환 여부는 `compat` 규칙으로 평가합니다.
   - **기타 미명시 국내 `>= V039`:** 유효한 미명시 `[a-z0-9][a-z0-9_]*_kr`만 `compat`(`none` 및 4개 공식 모델은 `unsupported`).
   - **Package A (`Fast`) vs Package B (`Universal`) 설치 가드:** `Fast` 패키지의 `pre.sh`는 `[ "$_lp_tier" = verified ]`만 허용해 미명시 `compat` 차량에서 즉시 거부하며(`--update` 바인드 마운트 `.odex` 해시 오탐 방지), `Universal` 패키지는 `verified`와 `compat` 모두에서 계기판 API·CarPlay 오디오 공급자·구조적 DEX/네이티브 앵커 검사를 거쳐 안전하게 적용합니다. 확인된 V040(`261103`) 세 차종에는 V040 지문 팩(28파일)을, 그 외 V039 및 미등록 차세대 `V04x` 호환(`compat`) 후보에는 기본 V039 지문 팩(28파일)을 배정하며, `NEMESIS engine=dex` 포터 앵커가 일치하지 않으면 `lp_commit()` 전에 설치 전체가 중단되어 `/system`이 변경되지 않습니다(**Fail-Closed**). 해외판·V039 미만·모순 쌍은 **`"펌웨어 버전을 확인해주세요"`** 안내와 함께 `/system` 무변경 종료합니다.
3. **계기판 API 11-심볼 읽기 전용 검사:** `/system/framework/automotive.odex` 또는 `automotive.jar`에서 11개 심볼(`updateTBTInfo`, `updateTBTSubInfo`, `updateTBTSubInfo2C`, `updateTBTTrapInfo`, `updateTPTurnList`, `updateTPTurnListNew`, `updateTPCrossroadName`, `updateTPFlexibleDestinationName`, `updateLaneInfo`, `updateOperationStatus`, `responseNaviAliveStatus`) 존재 여부를 확인합니다.
4. **CarPlay 코덱 공급 검사 (`lp_utils_audit` / `audit-audio`):** `audit-audio`가 실제 Utils와 Opus를 읽고 결과를 `/data/nemesis/danpung-native/install`에 저장합니다. 비-어댑터 패키지(기준 한국형)에서는 `/system/lib/libev6aac.so`가 이미 존재하면 코드 `23`(CarPlay 오디오 공급자 검사 실패)으로 거부하며, EV6 어댑터 프로필 패키지에서는 단풍이 관리하는 `libev6aac.so`(`lp_managed_ev6`)와 FDK/Opus 공급자를 검증해 허용합니다. [판정 코드와 적용 범위](native-audio-porter.md)
5. **구형 백업 5종 잔여물 차단:** 구형 백업 `/data/nemesis/backup/{wireless.projection,projection.tbt,wireless.carplay.bt,carplay.wifi.audio,projection.menu}` 존재 시 순정 복원을 안내하고 거부합니다.
6. **오래된 Dalvik 캐시 정리:** 7개 대상 앱의 `/data/dalvik-cache(/arm)/system@app@<App>*` 잔류 파일을 심볼릭 링크 안전 검사 후 삭제합니다.

---

## 5. 패키지 구조, 이중 배포 (`Fast` vs `Universal`), 공존 정책 및 수명주기 훅

### 5.1 공식 패키지와 NEEV·AX1 실차 시험 패키지

| 패키지 | 대상 선택자 | 관리 앱 `[patch.5..11]` |
|---|---|---|
| Fast | V039 4종·V040 3종, `os` 24개(751 B), `models=neev_kr,ax1_kr,nx4_kr,ceev_kr` | `engine=exec`, 중복 제거 LPD1 34개 |
| Universal | 국내 V039 이상, `os` 30개(680 B), `models=neev_kr,ax1_kr,nx4_kr,ceev_kr,*_kr` | `engine=dex`, 7개 앱용 V039·V040 팩 각 28파일 |
| NEEV V040 Fast (`--neev040-fast-test`) | 아이오닉 5 V040 단일, 선택자 4개, `models=neev_kr` | `engine=exec`, LPD1 7개 |
| NEEV+AX1 Fast (`--neev-ax1-fast-test`) | 두 차종의 V039·V040, 선택자 16개(503 B), `models=neev_kr,ax1_kr` | `engine=exec`, LPD1 28개 |
| NEEV Fast (`--neev-fast-test`) | 아이오닉 5 V039·V040, 선택자 8개(251 B), `models=neev_kr` | `engine=exec`, LPD1 14개 |

`0.9.7-r3`부터 외부 설치 USB ZIP은 `source/` 트리를 동봉하지 않고(`verify_no_outer_sources`), **`NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json` 정확히 3개 멤버**로만 경량화해 조립합니다(`OUTER_INSTALL_MEMBERS`). GPLv3 대응 소스(`native-porter`·`d-native` 포함)는 `NOTICE.md`·`THIRD_PARTY.md`·관리 앱 `About` 고지에 따라 **동일 버전·커밋(`BUILD_RECEIPT.json`에 각인)의 공개 저장소**에서 제공하며, 독립 대응 소스 추출·재빌드 검증은 호스트의 [`tools/outer_sources.py`](../../tools/outer_sources.py)와 `tests/porting/test_outer_source_rebuild.py`가 상시 보장합니다. `backend_sources_sha256`으로 백엔드와 포터 팩·Fast 델타의 세대를 대조합니다.

내부 `NEMESIS.data`는 0부터 시작하는 `[app.0]`과 `[service.0..3]`를 선언합니다. 서비스는 차례로 USB Wi-Fi, 로그, 네이티브 상태 감시, 공조입니다. `farmed_file_bindings`는 1부터 동적으로 `[file.N]`을 할당합니다. 공식 구성 `[file.1..7]`은 권한 XML 4개와 `libDLanes.so`·`libDCarPlay.so`·`libDAA.so` 세 개입니다. DSO 소스는 빌드 라벨과 라이브러리 바이트에서 파생한 `files/lib/<build8>/`에 두고 `/system/lib/`로 마운트합니다. 선택형 EV6 코덱 어댑터는 그 뒤 슬롯을 씁니다. [슬롯 생성 및 무결성 검증](../../tools/package_format.py)
- **C-구조체 바이트 상한 검증 ([`package_format.py`](../../tools/package_format.py)):** NEMESIS 1.17.2의 정적 C 버퍼(`meta.c`/`usb.c`)를 넘겨 잘림이나 파싱 실패가 나지 않도록 빌드 시 모든 필드의 상한을 강제 검사합니다.

| 제약 항목 | 상수명 (`package_format.py`) | 상한 / 규칙 |
|---|---|---|
| `NEMESIS.data` 전체 크기 | `META_USB_MAX_BYTES` / `META_MAX_BYTES` | `< 8,192 B` (USB 버퍼) / `< 16,384 B`, DB 구분자 `\|` 금지, LF UTF-8 무-BOM |
| `id` / `name` / `package-version` | `META_ID_MAX` / `META_NAME_MAX` / `META_PKG_VER_MAX` | `<= 64 B` / `<= 127 B` (괄호 `()` 금지) / `<= 31 B` (`\d+(?:\.\d+)*`, 현행 `0.9.7.6`) |
| `short-desc` / `detailed-desc` | `META_SHORT_*` / `META_DETAIL_*` | `<= 64자 · 256 B` / `<= 256자 · 1,024 B` |
| `depends` / `os` / `models` | `META_DEPENDS_MAX` / `META_OS_MAX` / `META_MODELS_MAX` | `<= 511 B` (자기 자신 참조 금지, **`usb-handler@>=1.17.2`** 필수) / `<= 1,023 B` (`Fast` `24`개 `751 B` · `Universal` `30`개 `680 B`) / `<= 1,023 B` (`Fast` `29 B` · `Universal` `34 B`) |
| `[patch.N]` `args` / `stop` / `restart` | `LP_ARGS_MAX` / `LP_STOP_MAX` / `LP_RESTART_MAX` | `<= 255 B` / `<= 255 B` / `<= 127 B` |
| `[prop.N]` `key` / `value` | `PROP_KEY_MAX` / `PROP_VAL_MAX` | 메타데이터 버퍼 `<= 95 B` / `<= 91 B`. KitKat Bionic에 게시할 실제 속성 이름은 ASCII 31바이트 이하 |
| `dp-manager/livepatch-targets.txt` | `render_livepatch_targets()` | 공식 구성은 패치 13행과 팜 7행을 대조합니다. 선택형 EV6 코덱 어댑터를 더하면 팜이 한 행 늘어납니다. |
| 정적 바이너리 · 지문 팩 · 셸 감사 | `binary-pins.json` · `validate_porter_pins()` · `check_livepatch_scripts()` | 정적 바이너리 해시 고정, 외부 ZIP `source/` 미포함(`OUTER_INSTALL_MEMBERS` 3멤버), `porter-pins.json` 및 `fast-deltas-manifest.json`의 `backend_sources_sha256` 일치 검증, `files/porter/fp/*.zip` 순정 옵코드/바이너리 `0`바이트 감사, `files/native-porter/` 5종 기능 팩(`16`파일) 무결성, **`23` 공개 / `19` 은퇴 / `43` 정리 설정 계약**, 9개 트램펄린 `mksh -n` + 금지 명령 19종 + 히어독 0건 + `/system` 쓰기 0건 |

### 5.2 공존 패키지 vs 충돌 차단 (`depends=`)과 `engine=dex` 체이닝

[`package_format.py`](../../tools/package_format.py#L73-L95)의 `DEPENDS`는 **`usb-handler@>=1.17.2`**와 **20개 `!conflict` 항목**으로 구성됩니다.
- **차단되는 충돌 패키지 (20종):** 구형 단풍 관리 앱(`!danpung.manager`), 타 무선 프로젝션·TBT·자동실행 패키지(`!wireless.projection`, `!enhanced.projection`, `!wireless.carplay.aa`, `!wireless.cp.aa.neev.kor`, `!carplay.session`, `!carplay.ultra.lite`, `!korea.projection`, `!projection.tbt`, `!wireless.carplay.bt`, `!carplay.wifi.audio`, `!carplay.debuglog`, `!projection.cardata`, `!leafia.kr.capture`, `!leafia.ioniq5.kr.combined.tbt`, `!leafia.ioniq5.kr.wired.tbt`, `!hmgapi.wireless-carplay-aa`, `!hmgapi.wireless-carplay-aa-neev-kor`, `!jmk-autoplay`, `!jmk-autoplay-hud`).
- **공존 허용 패키지:** `jmk-ambient-sound`, `jmk-wifi`, `jmk-map-menu`, `usbwifi.hotspot`, 그리고 위 20개 충돌 목록에 속하지 않으면서 단풍과 서로 다른 메서드를 수정하는 타 `NEMESIS 1.17.2+` `engine=dex` LivePatch 패키지(예: 사운드·편의 모드 등).
- **왜 `0.9.3-r1`에서 `!jmk-ambient-sound`를 제거했는가:** 초기 LivePatch 이행 시 보수적으로 차단 목록에 넣었으나, `jmk-ambient-sound`는 단풍의 13개 패치 대상(`[patch.1..13]`)·4개 권한 XML·4개 속성과 파일 충돌이 없고 실차 동시 사용 수요가 확인되어 `0.9.3-r1`에서 `DEPENDS`에서 제거했습니다.

### 5.3 `--update` 설치 순서와 실제 `Uninstall` 분기 (`preun.sh` / `post.sh` / `postun.sh`)

NEMESIS 1.17.2는 새 패키지를 스테이징 디렉터리에 풉니다. `--update`에서는 기존 서비스를 중지하고 구버전 제거 훅과 APK 제거를 처리한 뒤 기존 패키지 디렉터리를 제거합니다. 이어서 신규 설치와 같은 `do_fresh_install()`을 호출합니다. 이 순서에서는 새 버전의 준비가 실패하면 기존 패키지 디렉터리가 이미 제거되어 있을 수 있습니다. [NEMESIS 1.17.2 업데이트 코드](https://github.com/xwtk/hmg_nemesis/blob/96fb4fd8d65a7fa3fd25c4a3ce8b670da5450456/NEMESIS%20Source/native/pkg.c#L904-L946)

`do_fresh_install()`은 스테이징에서 `preinstall`을 실행합니다. 단풍 Universal은 이 시점에 V039·V040 두 세대 팩(합계 56파일)의 파일 지문을 확인하고, 확인된 V040(`261103`) 세 차종에는 V040 팩(28파일)을, 그 외 V039 및 미등록 차세대 `V04x` 호환(`compat`) 후보에는 기본 V039 팩(28파일)을 `files/porter`로 원자 게시합니다. NEMESIS는 `lp_check()`, `lp_prepare()`, 패키지 복사, APK 설치, `lp_commit()` 순서로 진행하며, `NEMESIS engine=dex` 포터 앵커가 대상 순정 파일과 일치하지 않으면 `lp_commit()` 전에 설치 전체가 중단되어 `/system`이 변경되지 않습니다(Fail-Closed). [원문 설치 코드](https://github.com/xwtk/hmg_nemesis/blob/96fb4fd8d65a7fa3fd25c4a3ce8b670da5450456/NEMESIS%20Source/native/pkg.c#L701-L726)

반면 **실제 `Uninstall`** 시에는 `LP_IS_UPDATE=0` 분기로 진입해 [`preun.sh`](../../packaging/runtime/scripts/preun.sh)와 [`postun.sh`](../../packaging/runtime/scripts/postun.sh)(`DCore hook preun`/`postun`, [`uninstall.rs`](../../src/d-native/crates/d-core/src/hooks/uninstall.rs))가 `adb.saved`를 원복하고, **43개 `persist.danpung.*`(+ 구형 `persist.leafia.*`)를 `setprop ""` 직후 `/data/property/<key>` 파일까지 삭제**(Android 4.4 빈 문자열 잔류 방지!), **`sys.danpung.*` 휘발 속성 29개(`sys.danpung.cpretry`·`sys.danpung.native.gen` 포함)** 초기화, **4개 `LL_IAP2_PROPS`** `f` 복원, DiPO/GPM 런타임 파일·7개 앱 dalvik-cache·`/data/local/tmp/lp-danpung.*` 정리 후 재설치 편의를 위해 `settings.conf`·`dpi216.migrated`·`keepbt0.migrated`·`cptheme1.migrated`·`cc.layout`·`cpcc.layout`·`cc.preset.[1-3]`·`cpcc.preset.[1-3]`(일반 파일, 심볼릭 링크만 제거)·`danpung-log/`만 보존합니다.

---

## 6. 3계층 안전 모드와 `Wipe NEMESIS` (`pkg.c cmd_wipe`) 영구 잠금 경고

### 6.1 3계층 안전 모드

1. **NEMESIS 자동 안전 모드:** `boot-apply`가 `/data/nemesis/livepatch/boot`의 `<boot_id> <tries> <zy>`를 기록해 연속 부팅 실패 `tries > 2`(3번째 시도, 2회 연속 실패 후) 또는 단일 부팅 내 Zygote 재시작 `zy > 3`(3회 연속 재시작 후) 시 `lp_unmount_all()`로 자동 순정 부팅합니다. 정상 부팅 후 `sys.boot_completed=1`이 5초 유지되면 `lp_boot_ok()`가 `tries=0`으로 초기화합니다.
2. **단풍 앱 수동 전환:** `DanpungManager` → `[진단]` → `[안전 모드 전환 (순정 부팅)]` / `[안전 모드 해제 (단풍 복귀)]`가 `nemesis livepatch safe on/off`를 호출합니다.
3. **비상 안전 모드 USB ([`Danpung_SafeMode_On_USB.zip`](../../artifacts/usb/Danpung_SafeMode_On_USB.zip)):** 순정 파일 없이 `python -B tools/package_usb.py --safemode-only --output build/safemode-usb`로 독립 빌드되는 4-멤버 ZIP(`NEMESIS.data`, `NEMESIS.emergency`, `NEMESIS.sh`, `README_KO.txt`). [`packaging/safemode/NEMESIS.sh`](../../packaging/safemode/NEMESIS.sh)는 이미 `safe=1`이고 `mounted`/`farmed` 대상이 0개이면 무한 재부팅을 막기 위해 재부팅하지 않고 즉시 종료합니다.

> **복구 한계:** 부트로더·커널·NEMESIS USB 처리기가 기동되지 않는(화면이 뜨지 않는) 상태에서는 앱 조작이나 `Danpung_SafeMode_On_USB.zip`으로 복구할 수 없습니다.

### 6.2 `Settings → Wipe NEMESIS` (`nemesis wipe --confirm` / `pkg.c cmd_wipe`)의 치명적 위험

**단풍 초기화·재설치 목적으로 `NEMESIS Manager → Settings → Wipe NEMESIS`를 절대 실행해서는 안 됩니다.**

- `pkg.c`의 `cmd_wipe()`는 사용자 패키지만 지우는 것이 아니라 **모든 LivePatch 마운트 해제, `/system/bin/app_process` 래퍼 제거(`lp_wrapper_remove()`), `NEMESIS` 바이너리 본체 및 `usb-handler`까지 영구 삭제**하는 완전 탈옥 해제 명령입니다.
- `usb-handler`가 사라지면 일반 USB의 `NEMESIS.data` 자동 팝업과 패키지 설치 경로가 영구히 닫힙니다(구형 패키지의 `Recovery.zip`도 실행 불가).
- 특히 구버전 펌웨어에서 NEMESIS를 설치한 뒤 OTA 업데이트를 거쳐 최신 펌웨어(`260902` 등)로 올라온 차량은 초기 엔지니어링/딜러 모드 진입 경로가 이미 막혀 있으므로, `Wipe NEMESIS`를 실행하는 순간 **NEMESIS와 단풍을 다시는 재설치할 수 없는 영구 잠금(lockout)** 상태에 빠집니다.
- 깨끗한 재설치가 필요할 때는 반드시 **`NEMESIS Manager → My Packages`**에서 시스템 잠금 항목(`usb-handler`)을 남긴 채 개별 사용자 패키지만 **`Uninstall`**해야 합니다([../INSTALL_AND_SAFEMODE_KO.md](../INSTALL_AND_SAFEMODE_KO.md#경로-d-기존-설치-패키지를-잘-모르거나-모두-정리하고-새로-설치할-때)).

---

## 7. 패키지 조립 및 포트 생성 명령 요약

```sh
# 1. 공식 4개 V039 프로필(아이오닉 5·캐스퍼·투싼 하이브리드·아이오닉 6) 순정 시스템 루트 22개 파일 대조
python -B tools/vehicle_port.py check --stock "$REFERENCE_STOCK"
python -B tools/vehicle_port.py check --profile profiles/hyundai/ax1/kor/260902/profile.json --stock "$AX1_STOCK"
python -B tools/vehicle_port.py check --profile profiles/hyundai/nx4/kor/260902/profile.json --stock "$NX4_STOCK"
python -B tools/vehicle_port.py check --profile profiles/hyundai/ceev/kor/260902/profile.json --stock "$CEEV_STOCK"

# 2. 새 한국형 Gen5W 차종 프로필 생성 및 대조
python -B tools/vehicle_port.py new --id "$PORT_ID" --name "$DISPLAY_NAME" \
  --model "$MODEL_DIR" --product "$BUILD_PRODUCT" --target "$BUILD_TARGET" \
  --stock "$STOCK_ROOT" --output "$NEW_PORT_DIR"
python -B tools/vehicle_port.py check --profile "$NEW_PORT_DIR/profile.json" --stock "$STOCK_ROOT"

# 3. 0.9.7-r6 네이티브 5종 어셈블리 포터 검증 및 프로필 등록 (Linux + QEMU ARM)
python3 -B tools/vehicle_port.py qualify-native --profile "$NEW_PORT_DIR/profile.json" --stock "$STOCK_ROOT"

# (선택) .odex 참고 LPD1 델타 생성 및 바인딩 (네이티브 .so는 bind 대신 위 qualify-native 사용)
# python -m pip install --require-hashes -r tools/requirements.txt
# python -B tools/mkdelta.py "$STOCK_ODEX" "$BUILT_ODEX" "$DELTA_FILE"
# python -B tools/vehicle_port.py bind --profile "$NEW_PORT_DIR/profile.json" \
#   --key "$ODEX_PATCH_KEY" --stock "$STOCK_ROOT" --delta "$DELTA_FILE" --expected "$BUILT_ODEX"

# 4. 완성된 포트 + NEMESIS 1.17.2 지문 팩(--porter-dir) / 이중 Fast+Universal / 실차 시험(--neev-ax1-fast-test) USB 조립
python -B tools/package_usb.py --profile "$NEW_PORT_DIR/profile.json" \
  --stock "$STOCK_ROOT" --porter-dir "$PORTER_PACK_DIR" --output build/candidate-usb
# 공식 7프로필(V039 4차종 + V040 3차종) 이중(Fast 34델타 + Universal 두 세대 팩) 조립은 17단계 클린룸 체인에서 --mode both --fast-deltas-dir 로 생성하며,
# NEEV(V039/V040)+캐스퍼 AX1(V039/V040) 실차 시험본(16선택자, 28델타)은 rebuild.py / package_usb.py 에 --neev-ax1-fast-test 를 지정합니다.

# 5. 순정 파일 없이 안전 모드 USB / 순정 추출 USB 단독 재현
python -B tools/package_usb.py --safemode-only --output build/safemode-usb
python -B tools/package_usb.py --stock-extract-only --output build/extract-usb
```
