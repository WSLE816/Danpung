# 단풍의 NEMESIS LivePatch 설치 방식과 차종 프로필

단풍 `1.0.2-r7`의 배포 파일은 [Native 범용 설치 ZIP 한 개](../../README.md#설치-파일-선택)입니다. 패키지 ID는 `danpung`, `package-version`은 `1.0.2.7`, 관리 앱은 v75입니다. 국내형 Gen5W V039·V040에서 같은 ZIP을 사용합니다. 설치본의 `profile`과 `target`은 조립 기준인 아이오닉 5 V039를 가리킵니다. 차량에서는 펌웨어와 활성 모델, 순정 파일 및 패치 조건을 별도로 검사합니다.

이전 [`0.9.8-r11`](../changelogs/0.9.7-r6_to_0.9.8-r11_KO.md)은 Fast와 Universal 두 종류를 배포했습니다. 1.0.2-r7에서도 두 방식의 빌드와 비교 시험은 가능합니다.

<a id="universal-test"></a>

## Native 정식판과 비교 시험본

[단풍 네이티브 포터](native-dex-porter.md)가 순정 ODEX에서 앱 7개를 직접 변환합니다. `BUILD_RECEIPT.json`의 제품 커밋과 `payload_sha256`을 해당 설치본의 검증 영수증과 대조합니다.

[Linux 빌드 환경](../BUILD_HOSTS_KO.md)에서 순정 입력 9종과 CP 원장을 지정한 뒤 아래 명령을 실행합니다. `$native`는 현재 소스로 검증한 D-native 산출물 디렉터리이며 `$out`에는 새 경로를 지정합니다.

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/chain/rebuild.py \
  --native-release --private-dir "$vault" --d-native-dir "$native" --out "$out"
```

위 명령은 Native 정식 설치 ZIP을 만듭니다. 새 설치에서 개발 모드와 로그는 꺼져 있습니다. [사용자 설정](settings-reference.md)과 별개로 무선 CarPlay의 공조와 테마는 와이드 전체 화면에서 요청하며, 순정 분할과 일반 화면에서는 S0을 사용합니다.

기존 두 방식의 시험본을 함께 만들려면 새 출력 경로로 아래 명령을 실행합니다.

```sh
PYTHONDONTWRITEBYTECODE=1 python3 -I -B toolchain/chain/rebuild.py \
  --private-dir "$vault" --d-native-dir "$native" --universal-test --with-fast-test --out "$paired_out"
```

`--with-fast-test`를 생략하면 Universal만 생성합니다. 두 파일을 만들 때는 순정 9개 조합의 복원 결과를 대조하고 각 ZIP에서 엄격 CP 회귀를 따로 실행합니다. 설치·재설치 시 두 시험본 모두 `dev=on`, `cp_climate=on`, `cp_theme=on`, `cp_dock=left`, `cp_appearance=auto`, `cp_fps=60`을 적용합니다.

| `package/usb/`의 설치 파일 | DEX 복원 방식 | 설치 영수증 |
|---|---|---|
| `Danpung_1.0.2-r7_Native_Install.zip` | 세대별 규칙 7개로 순정 ODEX 직접 변환 | `build_tier=official-release`, 시험 표식 없음 |
| `Danpung_1.0.2-r7_Native_Test_Install.zip` | 세대별 규칙 7개로 순정 ODEX 직접 변환 | `build_tier=fast-test`, `native_test=true` |
| `Danpung_1.0.2-r7_Fast_Test_Install.zip` | 등록 9개 조합의 델타 47개 중 해당 7개를 적용 | `all_fast_test=true`, `dex_engine=exec` |
| `Danpung_1.0.2-r7_Universal_Test_Install.zip` | V039·V040 중 해당 세대의 지문 팩을 사용 | `universal_test=true`, `dex_engine=dex` |

**비교 시험용 Fast와 Universal 중 선택하기**

NEMESIS는 각 패키지의 명세에 지정한 엔진으로 7개 앱을 처리합니다. 차량에서 설치 도중 엔진을 바꾸지 않습니다. 순정 `system` 폴더가 있으면 [순정 대조](../../tools/fast_coverage.py)로 앱별 재사용 가능성을 확인하고, [설치본 선택기](../../tools/select_install.py)로 설치 전에 하나를 고를 수 있습니다.

```powershell
py -3.13 -B tools/vehicle_port.py fast-coverage --stock "$system" --model neev_kr --json
py -3.13 -B tools/select_install.py --stock "$system" --model neev_kr --bundle "$bundle"
```

`--model`에는 차량의 실제 활성 모델을 사용합니다. 추출본에서 하나로 확정되면 생략할 수 있습니다. `--bundle`에는 두 시험 ZIP, SHA256SUMS, 두 CP 영수증과 체인 영수증을 모읍니다. 동일 소스와 CP 원장이 필요합니다. 기본 동작은 결과 표시이며 `--output`에 새 폴더 경로를 지정하면 선택된 ZIP 하나를 복사합니다.

등록 프로필은 순정 입력과 체인 지문까지 맞아야 Fast를 선택합니다. 등록 정보가 충돌하면 중단합니다. 미등록 차량은 일부 또는 모든 앱의 델타가 일치해도 Fast 대상에 자동 추가되지 않습니다. 미등록 Universal 후보를 복사하려면 `--allow-universal-candidate`가 추가로 필요하고 실제 설치 가능 여부는 차량에서 검사합니다.

Universal 시험본도 V039·V040 전체 선택자와 세대별 28파일을 사용합니다. 미등록 조합은 국내형 제품명·활성 모델·순정 API와 오디오 공급자·패치 대상 파일이 모두 맞아야 설치할 수 있습니다. 호환 모드에서는 주 안내 바인더와 일부 CarPlay 설정의 사용 조건을 별도로 확인합니다. Native는 위의 전용 옵션으로 조립하며 이 선택기의 대상에서 제외됩니다.

**기아 EV6 국내형 V040과 활성 모델 확인**

이전 `0.9.8-r11` Universal은 EV6의 V040 팩을 선택할 수 있지만, 순정 PhoneProjection의 `dg()V`만 보고 V039의 무선 연결 멤버 이름을 사용합니다. EV6 V040의 서비스 멤버 5개는 V039와 같고 BTCM·핸들러·상태 조회 멤버 6개는 아이오닉 5 V040과 같습니다. `1.0.1-r7`은 [호출 대상 11개](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungPendingSwitch.java)를 대조해 이 조합을 구분합니다. 전용 제품명 `CVEV`는 활성 모델이 `cvev_kr`일 때만 허용합니다. 공용 제품명 `ECOKMC`만으로 차종을 추정하지 않습니다.

세대 번호와 구성품이 일대일로 대응하지 않습니다. EV6 V040 순정 AA 수신기 `libautoreceiver_infobank.so`는 아이오닉 5 V039와 일치합니다. `Iap2ServerApp.apk`와 iAP2 ODEX 안의 DEX는 아이오닉 5 V040과 일치합니다. ODEX 전체의 지문은 다릅니다. 아이오닉 6의 AA 수신기는 V039와 V040이 같습니다. 이 사례로 EV6 V039 안에 V038 부품이 들어 있다고 추정할 수 없습니다.

1.0.2-r1 개발판의 **진단 → 무결성 → 순정 파일 대조 보기**와 USB `sysinfo.txt`는 [등록된 순정 지문](../../tools/stock_references.py)을 설치 당시의 NEMESIS 입력 표와 비교합니다. Native 포터의 변환과 검증은 계속 [설치 규칙](native-dex-porter.md)을 따릅니다. 진단 화면에서 선택한 기준이나 파일 일치 수로 설치를 허용하거나 무결성 경고를 해제하지 않습니다.

- `stock_inputs=livepatch_table_v1`인 경우 `stock_baseline`이 비교 기준입니다. `stock_comparison`의 13자는 차례대로 AA 수신기, GPM, PhoneProjection, iAP2 앱, DiPO, 순정 내비, Bluetooth, 설정 앱, iAP2 세션, CarPlayCore, CarPlayAudio, CarPlayUtils, 활성 모델의 featurexml을 뜻합니다. `M`은 일치, `D`는 다름, `U`는 미확인입니다. ODEX는 파일 전체를 비교합니다.
- 구성품별 `stock_*`에는 원본과 지문이 같은 등록 조합을 표시합니다. `unlisted`는 일치하는 등록 자료 없음, `missing`은 해당 행 없음, `invalid`는 읽을 수 없는 값, `ambiguous`는 중복 경로입니다. 표나 차량 기준이 불확실하면 미확인으로 둡니다. 공통 구성품이 일치해도 다른 차의 펌웨어 세대를 대신 정하지 않습니다.
- `stock_selector`는 서비스 형식과 판정 근거를 차례로 기록합니다. 근거 0은 미확인, 1은 기존 형식 하나와 일치, 2는 여러 형식 일치, 3은 일부 선언 미확인입니다. 4는 r1의 상태 조회 네 개 재연결 기록입니다. r2의 `255,5`는 순정에서 [11개 역할](native-dex-porter.md)을 모두 추적해 하나의 표로 연결했다는 뜻입니다. 255는 모델 번호가 아닙니다. 관측 전에는 이 줄이 없을 수 있습니다.
- `stock_readers`는 **무선 상태 조회 4개**의 근거입니다. `verified`(검증)는 등록된 차량의 기기 연결 앱 입력과 선택 결과가 일치한 경우입니다. `compatible`(호환)은 입력이 등록 기준과 다르거나 차량 기준이 없어도 서비스 형식과 상태 조회를 확인한 경우입니다. 자료가 없거나 앞뒤가 맞지 않으면 `unknown`(미확인)입니다. 관리 앱은 설치 무결성을 통과하지 못해도 미확인으로 표시합니다.
- 이 결과는 프로젝션 종류·전송 방식·기기 상태·준비 상태를 읽는 방식에만 해당합니다. 차량 지원 등급 `compat_tier`, 설치 무결성, 실제 재접속·시트 작동은 별도로 확인합니다.

PC에서는 [순정 파일 대조 도구](../../tools/stock_map.py)에 Stock Extractor ZIP 또는 추출한 `system` 디렉터리를 입력합니다. 아래 예시는 공개 루트 기준이며 기존 출력 파일을 덮어쓰지 않습니다.

```powershell
python -B tools/stock_map.py "Danpung StockExtract.zip" --reference NEEV.V040 --stock-root ../Danpung-private/stock --html stock-review.html
```

등록된 22개 파일의 크기와 지문을 비교하고, 검토한 원본 폴더가 있으면 7개 ODEX 내부 DEX와 기기 연결 앱의 11개 필드·메서드 선언도 확인합니다. `CVEV.V039`처럼 등록 원본이 없으면 해당 버전에 대한 판정을 보류합니다. 파일 전체의 일치, 내부 DEX의 일치, 실행 중 앱이 고른 형식을 구분하세요.

Native는 등록·미등록 차량 모두 펌웨어 세대에 해당하는 규칙 7개를 적용합니다. 비교용 Universal은 해당 세대 지문 팩 28파일을 사용하고, Fast는 등록 조합의 순정 지문을 기준으로 델타 47개 중 앱별로 하나씩 선택합니다. Fast에 쓰이는 32개 제품 선택자는 Native의 호환 범위를 제한하지 않습니다.

[EV6 V040 프로필](../../profiles/kia/cvev/kor/261103/profile.json)은 `CVEV`·`ECOKMC`의 국내형 `V040.001.261103` 중 활성 모델이 `cvev_kr`인 경우에 적용됩니다. 제품명 중 `0000`은 실물 자료가 있고 `S5W_M`은 합성 대조 범위입니다. EV6 V039는 순정 입력을 확보하지 못해 Fast와 검증 차종에 포함하지 않았습니다. Native의 미등록 호환 검사를 거칩니다. EV6 V039에서의 설치 보고와 등록된 순정 입력으로 검증한 범위는 구분합니다.

아이오닉 5 전용 Fast 시험 ZIP은 EV6에 사용할 수 없습니다. 다른 차종을 추가할 때에도 [포터 결과의 멤버 검사](../../tools/port_neev040_reflection.py)와 [런타임 선택기 시험](../../tests/porting/test_neev040.py)을 함께 실행합니다. DEX 복원 성공만으로 이름 충돌을 검출할 수 없습니다.

앱별로 사용하는 코드만 포터에 포함합니다. 런타임 표기는 `danpung-1.0.2-r7 lanes-v35`입니다. [앱별 신규 클래스 집계](../CHANGELOG_KO.md#앱별-포터-신규-클래스-수)

---

## 1. `/system` 직패치(`0.8.x`)에서 `NEMESIS 1.17.2+` 하이브리드 LivePatch(`0.9.4-r1`)로의 전환

| 비교 항목 | 구형 `/system` 직패치 (`0.8.0-r6c` / `0.8.2` Stock-Vault) | `NEMESIS 1.17.2+` 하이브리드 LivePatch (`0.9.4-r1` 도입 · 현행 `1.0.2-r7`) |
|---|---|---|
| **`/system` 쓰기 여부** | `remount,rw` 후 APK·`.so`·`featurexml.cfg`·XML·`build.prop` 직접 덮어쓰기 및 `.odex` 삭제 | **0 바이트.** 모든 빌드 결과는 `/data/nemesis/livepatch/out/`에 생성되고 부팅 시 읽기 전용 바인드 마운트(`MS_BIND \| MS_REMOUNT \| MS_RDONLY`) 또는 `tmpfs` 심볼릭 링크 팜으로 중첩 |
| **패키지 구성** | `danpung`과 `danpung.manager`를 분리하고 Stock-Vault 백업을 사용 | 단일 패키지 `id=danpung`. Native는 두 세대의 규칙 14개를 담고 차량에서는 한 세대의 규칙 7개를 적용합니다. |
| **설치·업데이트 실패 위험** | `ro,remount` `EBUSY`(r8.1), `toolbox mv -f` 거부(`0.8.2-r1`), 반쯤 덮어쓴 `/system` 오염 위험 | `lp_prepare()`가 `/data/nemesis/livepatch/work/danpung`에서 전량 빌드·검증한 뒤 성공 시에만 원자적 커밋(`lp_commit()`). 설치 큐 완료 후 **단일 재부팅 카운트다운**(`stop=`은 `repair` 전용) |
| **부트루프 복구** | 별도 Recovery USB 필수 | NEMESIS 내장 부팅 실패 카운터(`tries > 2` / `zy > 3`) 자동 안전 모드 + `app_process.real` 선기록 보호 + 앱 토글 + `Danpung_SafeMode_On_USB.zip` 3중 보호 |
| **타 패키지 공존 및 다중 차종** | 같은 `/system` 파일 충돌 및 빌드별 `.lpd` 개별 생성 | 순정 `/system` 보존. 9개 등록 조합과 국내형 V039·V040 호환 후보를 검사합니다. Native로 같은 앱을 다른 패키지와 연속 수정하는 구성은 검증 범위에서 제외합니다. |

### 1.1 왜 `NEMESIS 1.17.2` 이상과 업그레이드 직후 1회 재부팅이 필수인가

단풍 `0.9.4-r1` 이후(현행 `1.0.2-r7` 포함)는 `NEMESIS.data`에 `version=1.3` 및 **`depends=usb-handler@>=1.17.2`**를 강제하고, 패키지 내부 `scripts/pre.sh` 트램펄린(`DCore hook pre`, 저장소 [`packaging/runtime/scripts/pre.sh`](../../packaging/runtime/scripts/pre.sh) → [`pre.rs`](../../src/d-native/crates/d-core/src/hooks/pre.rs))에서 `nemesis livepatch status` 첫 줄의 `wrapper=1`을 검증합니다.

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

## 2. 실행 엔진과 패치 대상

`1.0.2-r7` Native는 13개 패치 모두 `engine=exec` 호출을 사용합니다. `[patch.5..11]`의 앱 변환은 [`bin/lp-dex-porter`](native-dex-porter.md)가 담당합니다. 아래 표는 **이전 `0.9.8-r11` Fast·Universal**의 처리 방식을 비교합니다. [공용 네이티브 라이브러리 포터](native-assembly-porter.md)는 두 버전에서 모두 사용합니다.

| 비교 기준 | `[patch.1..4, 13]` `bin/lp-native-porter` & `[patch.12]` `bin/lp-danpung` (`engine=exec`) | `[patch.5..11]` `engine=dex` (`files/porter/` 지문 팩) / `Fast` `engine=exec` 34델타 |
|---|---|---|
| **적용 대상** | 네이티브 `.so` 5종(`lp-native-porter`, `files/native-porter/` `16`파일, `.lpd` `0`개) + `/system/onebin/*/featurexml.cfg`(`lp-danpung`) | Pure-Odexed 시스템 앱 7종 (`HKMC_GPM`, `HKMC_DiPO`, `HKMC_Navi_ExSL`, `Iap2ServerApp`, `PhoneProjection`, `Bluetooth`, `HKMC_BtSettings`) |
| **패키지 전달 형식** | 정적 ARMv7 musl 실행기 두 개와 조립 입력 `files/native-porter/`, 역할별 지문 표 `files/lp/` | Universal의 `files/porter-v039/`·`files/porter-v040/` 각 28파일과 다이제스트 목록 또는 Fast의 `patches/<App>.<8hex>.lpd` |
| **패키지 OEM 바이트** | **0 바이트** (소스·구조 지문·조립 조각만 수록) | **0 바이트** (`validate_porter_fp_zip()`이 `.dex`/`.odex`/ELF/smali 옵코드 0건 강제 감사) |
| **다중 차종 및 타 패키지 공존** | ELF 심볼·재배치·호출 문맥 구조 매칭(`CEEV` 재링크 AA 수신기 포함) 및 `audit-audio` 코덱 선검사 | Universal은 V039·V040 두 세대 팩 중 해당 세대 28파일을 `files/porter/`에 게시합니다. 메서드 형태와 리소스 ID를 대조해 충돌이 없는 다른 `engine=dex` 패키지와 공존할 수 있습니다. Fast는 등록된 7개 프로필의 순정 지문별 관리 델타를 사용합니다. |
| **NEMESIS `chain_key()` 무효화** | 각 실행기의 4 KiB `DANPUNG_LP_MANIFEST_V2` 슬롯은 빌드와 역할, 외부 표 경로와 그 SHA-256을 고정합니다. 표를 바꾸면 `md5(tool)`도 바뀝니다. | `id@package-version` 기준. 같은 버전에서 강제 재빌드하는 명령은 `nemesis livepatch repair`입니다. |
| **보안·안정성 검증** | `O_NOFOLLOW` + 크기·ELF 검증, 비실행 `PT_GNU_STACK`, Rust `unsafe` 배제(매처), 호스트 32비트 + `qemu-arm-static` 공식 7개 프로필 네이티브 5종 ARM 출력 `35`건 검증 | 7-DEX 정적 Dalvik 검증(`dalvik-verify`, 앱 우선 해석 + `invoke-*`/`move-result*`, `violations=0`) + `porter_stage` 정확 `.delta` 클래스 범위 감사(`Bluetooth` 5개 BTCM 클래스) + KitKat ARM `dexopt` `Bluetooth` `365/365` 사전검증 회복 + 공식 7개 프로필 `49/49` DEX(`porter serve` 세대별 28파일 대조) |

### 2.1 `NEMESIS livepatch.c`의 `chain_key()` 캐시 함정과 4 KiB `.rodata` 각인

NEMESIS 1.17.2의 `engine=exec` 캐시 키는 실행 파일과 패키지 버전에 의존한다. [1.17.4의 `chain_key()`와 `args_sig()`](https://github.com/xwtk/hmg_nemesis/blob/v1.17.4/NEMESIS%20Source/native/livepatch.c#L678-L736)는 인자 문자열과 인자 중 패키지 내부 파일을 가리키는 항목의 지문도 반영한다. `engine=dex` 단계는 앱별 지문 팩의 내용으로 변경 여부를 판정한다. 단풍 Native의 실행 인자 `odex <App>`에는 규칙 파일 경로가 없으므로 14개 규칙의 지문을 실행 파일에 계속 결속한다.

`bin/lp-danpung`은 `files/lp/manifest-dex.txt`, `bin/lp-native-porter`는 `files/lp/manifest-native.txt`를 검증합니다. `DANPUNG_LP_MANIFEST_V2`의 4 KiB 슬롯에는 `build`, `version`, `role`, `table`, `table_sha256`이 들어갑니다. 네이티브 표의 `asmfrag` 행은 각 조각 지문을 담습니다. Native에서는 DEX 표의 `rows=0`이며 `lp-dex-porter`가 `files/dex-native/SHA256SUMS`와 DNP1 규칙을 사용합니다. 비교용 Fast는 델타 행을, Universal은 지문 팩 헤더를 사용합니다. [슬롯 판독](../../src/kr-livepatch/native/lp_manifest.rs) · [패키징 계약](../../tools/package_format.py)

### 2.2 실행 모드별 동작 흐름 (`lp-dex-porter` · `lp-native-porter` · `engine=dex` · `lp-danpung`)

1. **`[patch.1..4, 13]` `engine=exec` · `bin/lp-native-porter fragment <feature>` (`1.0.2-r7`):**
   - `files/native-porter/<feature>/fragment.fp`와 각인된 매니페스트 지문을 검증한 뒤 대상 ARMv7 ELF의 심볼·재배치·호출 문맥을 구조 매칭해 `<out>`을 생성·재검증합니다(구형 `0.9.4-r1`~`r4`의 `bin/lp-danpung so <key> <in> <out>` 경로는 `LPD1` 델타를 메모리 `MAXOUT = 12 MiB`로 복원·재검증하는 호환용으로 보존).
2. **`[patch.5..11]` `Native` `engine=exec` (`bin/lp-dex-porter odex <App>`) / `Universal` `engine=dex` (`pack=files/porter`) / `Fast` `engine=exec` (`bin/lp-danpung odex <App>`):**
   - 순정 V039·V040 시스템 앱 7종은 `.apk` 내부에 `classes.dex`가 없고 형제 `/system/app/<App>.odex`가 `dey\n036\0` 40바이트 헤더 + 내부 `DEX035` + `BOOTCLASSPATH` 의존성 표를 담고 있는 pure-odexed 구조입니다.
   - `Native`는 세대별 앱 편집 규칙을 선택하고 차량의 순정 파일을 읽어 DEX를 생성한 뒤 순정 `dexopt`로 최적화합니다. [변환·검증 순서](native-dex-porter.md)
   - `Universal` 설치 시 `NEMESIS 1.17.2` `porter`가 기기 안에서 각 앱에 대해 **`reading stock` → `matching names` → `porting / checking / building / optimizing`**을 실행하며, `Fast` 설치 시에는 `bin/lp-danpung odex <App>`가 순정 지문별 관리 델타에서 대상 DEX를 고속 복원한 뒤 `/system/bin/dexopt`로 현재 차량 프레임워크의 정확한 의존성 SHA-1 표를 가진 `.odex`를 생성합니다. [Rust ODEX 경로](../../src/kr-livepatch/rust/src/odex.rs)
   - [Fast 패키지 생성기](../../tools/package_format.py)는 동일 앱에서 순정 MD5만 다른 델타를 찾으면 한 파일을 `LPD1`으로 보관합니다. 나머지는 `LPA1`과 해당 파일의 순정 MD5 16바이트로 구성된 참조를 사용합니다. 순정 지문별 항목은 `0.9.8-r11`에서 34개, `1.0.2-r7` Fast 비교본에서 47개입니다.
3. **`[patch.12]` `engine=exec` · `bin/lp-danpung cfg featurexml <in> <out>` (`optional=1`):**
   - `/system/onebin/*/featurexml.cfg` 단일 와일드카드 대상에서 한국형 무선 권한 제외 3행만 앞에 `#`을 붙여 주석 처리합니다. 일치하는 행이 0개면 `<out>`을 삭제하고 **`exit 10`(NEMESIS pass-through)**으로 조용히 건너뜁니다.

> **주의 — `[file.1..4]`에 `optional=1`을 절대 쓰면 안 되는 이유:** NEMESIS `livepatch.c`에서 신규 파일 추가용 `[file.N]`에 `optional=1`을 붙이면 순정 `/system`에 해당 파일이 없을 때 **조용히 건너뛰어** 4개 무선 권한 XML이 전혀 생성되지 않습니다. [`package_format.py`](../../tools/package_format.py#L579-L596)가 빌드 시 `[file.1..N]`의 `optional=`/`create=`/`prebuilt=`/`src=` 키를 원천 차단합니다.

---

### 2.3 개발판 `0.9.9-r2`의 설치 중 메모리 사용

Fast의 [복원기](../../src/kr-livepatch/rust/src/delta.rs)는 각 차분 구간과 순정 입력의 교집합에서만 바이트를 더한다. 음수 이동이나 입력 끝을 넘어선 부분은 기존과 같이 순정 바이트를 0으로 계산한다. 승인된 출력의 길이와 지문을 확인한 뒤 원본과 패치 버퍼를 해제한다. [임시 ZIP 작성기](../../src/kr-livepatch/rust/src/odex.rs)는 검증한 DEX 앞뒤에 헤더와 디렉터리를 직접 기록한다. 쓰기가 끝나야 순정 `dexopt`를 호출한다. `dplptime`의 `restore_ms`와 `dexopt_ms` 사이에 임시 ZIP을 준비하며 이 시간은 `total_ms`에 포함된다.

Universal의 [설치 전 검사](../../src/d-native/crates/d-core/src/hooks/porter.rs)는 32 KiB 버퍼 하나를 두 세대의 지문 팩에 재사용한다. 두 세대 모두 파일 목록과 SHA-256을 확인하고 선택한 세대만 게시한다. 읽는 도중 파일 길이가 바뀌거나 일반 파일 대신 심볼릭 링크가 있으면 거부한다. 재시도 시 이미 게시된 세대도 같은 방법으로 확인한다.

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

## 4. 차종 프로필(`profile.json`) 22-파일 스키마와 국내형 V039·V040의 두 호환 등급

<a id="41-profilejson-스키마-등록-8개-프로필-v039-4개와-v040-4개"></a>

### 4.1 `profile.json` 스키마 (등록 9개 프로필, V039 4개와 V040 5개)

V039 4개 프로필([`neev/260902`](../../profiles/hyundai/neev/kor/260902/profile.json), [`ax1/260902`](../../profiles/hyundai/ax1/kor/260902/profile.json), [`nx4/260902`](../../profiles/hyundai/nx4/kor/260902/profile.json), [`ceev/260902`](../../profiles/hyundai/ceev/kor/260902/profile.json))과 V040 5개 프로필([`neev/261103`](../../profiles/hyundai/neev/kor/261103/profile.json), [`ax1/261103`](../../profiles/hyundai/ax1/kor/261103/profile.json), [`nx4/261103`](../../profiles/hyundai/nx4/kor/261103/profile.json), [`ceev/261103`](../../profiles/hyundai/ceev/kor/261103/profile.json), [`cvev/261103`](../../profiles/kia/cvev/kor/261103/profile.json))은 모두 스키마 버전 `1`을 따릅니다.

| 필드 | 의미 및 검증 계약 |
|---|---|
| `schema`, `id`, `name`, `platform` | `schema=1`, `id`는 `제조사/모델/지역/펌웨어` 4세그먼트(`hyundai/{neev,ax1,nx4,ceev}/kor/260902` · `hyundai/{neev,ax1,nx4}/kor/261103` · `kia/cvev/kor/261103`), `platform`은 `Gen5W TCC803x, Android 4.4.2 Dalvik` |
| `stock_product`, `target_product`, `selectors`, `model` | 각 프로필의 제품명은 등록 선택자에 포함됩니다. Native는 선택자 15개(464 B)와 `neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr,*_kr` 모델 목록을 사용합니다. |
| `stock` (정확히 22개 키) | 7개 시스템 앱의 `.apk`+`.odex`(14개) + 5개 `.so`(`libautoreceiver_infobank`, `libiap2session`, `libCarPlayAudio`, `libCarPlayCore`, `libCarPlayUtils`) + `framework/com.broadcom.bt.jar` + `etc/permissions/com.hkmc.software.wifi.module.xml` + `onebin/<model>/featurexml.cfg` 각각의 `size`, `md5`, `sha256` |
| `patches[]` (고정 13행) | `index` (`1..13`), `kind` (`so`/`odex`/`cfg`), `key`, `stock_rel`, `target`, `stop`, `stock_md5`, `out_md5`, `output_sha256`, `pkg_delta`, `delta_sha256`, `native_recipe`, `optional`. Native는 `[patch.1..4, 13]`에 `native_recipe`와 `bin/lp-native-porter`, `[patch.5..11]`에 `bin/lp-dex-porter`, `[patch.12]`에 `bin/lp-danpung`을 사용합니다. |
| `reference` | `true`인 기준 프로필(`neev`)은 `vehicle_port.py bind`의 직접 덮어쓰기를 거부하고 `packaging/reference.sha256`으로 고정 대조 |

### 4.2 국내형 Gen5W V039·V040 호환성 검사 (`DCore` `platform.rs` 및 `hooks/pre.rs`)

패키지 내부 `scripts/pre.sh` 트램펄린([`packaging/runtime/scripts/pre.sh`](../../packaging/runtime/scripts/pre.sh))이 호출하는 [`src/d-native/crates/d-core/src/hooks/pre.rs`](../../src/d-native/crates/d-core/src/hooks/pre.rs)와 [`src/d-native/crates/d-core/src/ctl/platform.rs`](../../src/d-native/crates/d-core/src/ctl/platform.rs)는 엄격한 `(펌웨어, 활성 모델)` 허용 쌍과 공급 기능을 확인합니다.

1. **펌웨어와 활성 모델 판독** — `ro.build.product`를 점으로 나눈 여섯 필드가 `제품.KOR.변형.V039.001.260902` 형태여야 합니다. 제품과 변형에는 대문자·숫자·밑줄을 허용합니다. 네 번째 필드는 `V039` 또는 `V040`, 뒤 두 필드는 각각 숫자 3자리와 6자리여야 합니다. 활성 모델은 `ro.mobis.targetdir`과 `ro.mobis.onebindir`을 우선 확인하고, 둘 다 비어 있을 때 `/system/onebin`에서 찾습니다. 서로 다른 모델이 나오거나 모델을 읽을 수 없으면 거부합니다.
2. **설치 등급과 패키지 조건** — `tier_for`가 `verified` 또는 `compat`로 판정해도 `admits`에서 패키지의 `os`, `models`와 차종 제한을 추가로 확인합니다. `verified`는 등록된 펌웨어·모델 조합을 뜻하며 정차·주행 시험 여부는 [검증 범위](../VERIFICATION_KO.md)에서 확인합니다.
   - **V039 등록 조합** · `V039.001.260902`의 `0000`·`S5W_M` 두 형식입니다. 전용 제품명 `NEEV`·`AX1`·`NX4`·`CEEV`는 각 모델과 일치하거나 활성 모델이 없는 `none`일 때 `verified`입니다. 별도 단일 차종 제한이 있으면 `none`을 허용하지 않습니다.
   - **V040 등록 조합** · `V040.001.261103`의 `0000`·`S5W_M` 두 형식입니다. `NEEV`·`AX1`·`NX4`·`CEEV`·`CVEV`의 활성 모델이 각각 `neev_kr`·`ax1_kr`·`nx4_kr`·`ceev_kr`·`cvev_kr`로 확인돼야 합니다.
   - **공용 제품명** · `ECOHMC`는 `neev_kr`, `HYUNDAI`는 `ax1_kr` 또는 `nx4_kr`, `ECOHMCSE`는 `ceev_kr`만 허용합니다. `ECOHMCSE`는 V039와 V040에 모두 등록돼 있습니다. EV6 V040의 공용 `ECOKMC`는 `cvev_kr`과 일치할 때 등록 조합으로 판정합니다. `ECOHMC`·`HYUNDAI`·`ECOHMCSE`에 다른 모델이 붙으면 `tier_for`에서 `compat`가 나와도 설치 전 검사에서 거부합니다.
   - **그 밖의 호환 후보** · 미등록 제품명은 정상적인 국내 모델명(`*_kr`, 최대 32자)이 확인되고 등록된 다섯 모델과 겹치지 않을 때 `compat` 후보가 됩니다. 알려진 제품명의 다른 버전은 별도로 모델·날짜·세부 버전을 검사합니다. 전용 제품명과 활성 모델이 충돌하면 거부합니다.
   - **설치 파일 선택** · Native에서는 제품명으로 국내형 형식과 모델을 확인하고, 순정 앱별로 두 세대 규칙을 대조합니다. [세대 이름이 달라진 입력의 확인 방법](native-dex-porter.md#102-r7의-앱별-세대-판정)을 참고하세요. Universal 비교용은 V039·V040 [지문 팩](../../src/d-native/crates/d-core/src/hooks/porter.rs)을 선택하고 Fast 비교용은 등록된 선택자 32개를 대조합니다.
   - **이전 개발판 `0.9.9-r1`** · 전용 제품명 `CVEV`는 활성 모델이 `cvev_kr`일 때만 호환 후보로 받습니다. 공용 `ECOKMC`는 미등록 공용 제품명 검사 절차를 따릅니다. EV6는 Fast 프로필에 등록하지 않았습니다.
   - **비교용 지문 팩 누락 검사** · 차량을 확인할 때 읽은 같은 설치 명세에서 앱 패치 유형을 확인합니다. `engine=dex`로 국내 미등록 모델까지 받는 Universal은 두 세대의 팩과 지문 목록이 모두 필요합니다. 이미 선택된 팩은 재실행 때도 목록과 대조합니다. 두 세대와 목록이 한꺼번에 사라져도 설치를 중단합니다. 특정 모델에 한정한 단일 팩은 직접 배치한 앱별 필수 파일을 확인합니다. Fast에는 지문 팩을 섞지 않습니다.
3. **계기판 API 11-심볼 읽기 전용 검사:** `/system/framework/automotive.odex` 또는 `automotive.jar`에서 11개 심볼(`updateTBTInfo`, `updateTBTSubInfo`, `updateTBTSubInfo2C`, `updateTBTTrapInfo`, `updateTPTurnList`, `updateTPTurnListNew`, `updateTPCrossroadName`, `updateTPFlexibleDestinationName`, `updateLaneInfo`, `updateOperationStatus`, `responseNaviAliveStatus`) 존재 여부를 확인합니다.
4. **CarPlay 코덱 공급 검사 (`lp_utils_audit` / `audit-audio`):** `audit-audio`가 실제 Utils와 Opus를 읽고 결과를 `/data/nemesis/danpung-native/install`에 저장합니다. 비-어댑터 패키지(기준 한국형)에서는 `/system/lib/libev6aac.so`가 이미 존재하면 코드 `23`(CarPlay 오디오 공급자 검사 실패)으로 거부하며, EV6 어댑터 프로필 패키지에서는 단풍이 관리하는 `libev6aac.so`(`lp_managed_ev6`)와 FDK/Opus 공급자를 검증해 허용합니다. [판정 코드와 적용 범위](native-audio-porter.md)
5. **구형 백업 5종 잔여물 차단:** 구형 백업 `/data/nemesis/backup/{wireless.projection,projection.tbt,wireless.carplay.bt,carplay.wifi.audio,projection.menu}` 존재 시 순정 복원을 안내하고 거부합니다.
6. **오래된 Dalvik 캐시 정리:** 7개 대상 앱의 `/data/dalvik-cache(/arm)/system@app@<App>*` 잔류 파일을 심볼릭 링크 안전 검사 후 삭제합니다.

---

## 5. 설치 패키지 구조와 공존 정책

### 5.1 Native 정식판과 시험 구성

| 패키지 | 대상 선택자 | 관리 앱 `[patch.5..11]` |
|---|---|---|
| **1.0.2-r7 Native 정식판** (`--native-release`) | 국내형 Gen5W, `os` 15개(464 B), `models=neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr,*_kr` | `engine=exec`, 앱별로 두 세대 규칙을 대조 |
| **1.0.2-r7 Native 시험본** (`--native-test`) | 국내형 Gen5W, `os` 15개(464 B), 기존 모델 선택 유지 | [V039·V040을 포함한 모든 후보의 앱별 규칙 대조](native-dex-porter.md#102-r7의-앱별-세대-판정), `engine=exec` |
| Fast 비교용 | V039 4종·V040 5종, `os` 32개(1,007 B), `models=neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr` | `engine=exec`, 순정 지문별 관리 델타 47개 |
| Universal 비교용 | 국내 V039·V040, `os` 16개(470 B), `models=neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr,*_kr` | `engine=dex`, 7개 앱용 V039·V040 팩 각 28파일 |
| NEEV V040 Fast (`--neev040-fast-test`) | 아이오닉 5 V040 단일, 선택자 4개, `models=neev_kr` | `engine=exec`, LPD1 7개 |
| NEEV+AX1 Fast (`--neev-ax1-fast-test`) | 두 차종의 V039·V040, 선택자 16개(503 B), `models=neev_kr,ax1_kr` | `engine=exec`, 관리 델타 28개 |
| NEEV Fast (`--neev-fast-test`) | 아이오닉 5 V039·V040, 선택자 8개(251 B), `models=neev_kr` | `engine=exec`, 관리 델타 14개 |

`0.9.7-r3`부터 외부 설치 USB ZIP은 `source/` 트리를 동봉하지 않고(`verify_no_outer_sources`), **`NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json` 정확히 3개 멤버**로만 경량화해 조립합니다(`OUTER_INSTALL_MEMBERS`). GPLv3 대응 소스(`native-porter`·`d-native` 포함)는 `NOTICE.md`·`THIRD_PARTY.md`·관리 앱 `About` 고지에 따라 **동일 버전·커밋(`BUILD_RECEIPT.json`에 각인)의 공개 저장소**에서 제공하며, 독립 대응 소스 추출·재빌드 검증은 호스트의 [`tools/outer_sources.py`](../../tools/outer_sources.py)와 `tests/porting/test_outer_source_rebuild.py`가 상시 보장합니다. `backend_sources_sha256`으로 백엔드와 포터 팩·Fast 델타의 세대를 대조합니다.

내부 `NEMESIS.data`는 0부터 시작하는 `[app.0]`과 `[service.0..3]`를 선언합니다. 서비스는 차례로 USB Wi-Fi, 로그, 네이티브 상태 감시, 공조입니다. `farmed_file_bindings`는 1부터 동적으로 `[file.N]`을 할당합니다. 공식 구성 `[file.1..8]`은 권한 XML 4개와 `libDLanes.so`·`libDCarPlay.so`·`libDAA.so`·`libDWireless.so` 네 개입니다. DSO 소스는 빌드 라벨과 라이브러리 바이트에서 파생한 `files/lib/<build8>/`에 두고 `/system/lib/`로 마운트합니다. 선택형 EV6 코덱 어댑터는 그 뒤 슬롯을 씁니다. [슬롯 생성 및 무결성 검증](../../tools/package_format.py)
- **C-구조체 바이트 상한 검증 ([`package_format.py`](../../tools/package_format.py)):** NEMESIS 1.17.2의 정적 C 버퍼(`meta.c`/`usb.c`)를 넘겨 잘림이나 파싱 실패가 나지 않도록 빌드 시 모든 필드의 상한을 강제 검사합니다.

| 제약 항목 | 상수명 (`package_format.py`) | 상한 / 규칙 |
|---|---|---|
| `NEMESIS.data` 전체 크기 | `META_USB_MAX_BYTES` / `META_MAX_BYTES` | `< 8,192 B` (USB 버퍼) / `< 16,384 B`, DB 구분자 `\|` 금지, LF UTF-8 무-BOM |
| `id` / `name` / `package-version` | `META_ID_MAX` / `META_NAME_MAX` / `META_PKG_VER_MAX` | `<= 64 B` / `<= 127 B` (괄호 `()` 금지) / `<= 31 B` (`\d+(?:\.\d+)*`, 현행 `1.0.2.7`) |
| `short-desc` / `detailed-desc` | `META_SHORT_*` / `META_DETAIL_*` | `<= 64자 · 256 B` / `<= 256자 · 1,024 B` |
| `depends` / `os` / `models` | `META_DEPENDS_MAX` / `META_OS_MAX` / `META_MODELS_MAX` | `<= 511 B` (자기 자신 참조 금지, **`usb-handler@>=1.17.2`** 필수) / `<= 1,023 B` (1.0.1-r7 Native 16개, 470 B · 1.0.2-r7 Native 15개, 464 B) / `<= 1,023 B` (Native 42 B) |
| `[patch.N]` `args` / `stop` / `restart` | `LP_ARGS_MAX` / `LP_STOP_MAX` / `LP_RESTART_MAX` | `<= 255 B` / `<= 255 B` / `<= 127 B` |
| `[prop.N]` `key` / `value` | `PROP_KEY_MAX` / `PROP_VAL_MAX` | 메타데이터 버퍼 `<= 95 B` / `<= 91 B`. KitKat Bionic에 게시할 실제 속성 이름은 ASCII 31바이트 이하 |
| `dp-manager/livepatch-targets.txt` | `render_livepatch_targets()` | 공식 구성은 패치 13행과 팜 8행을 대조합니다. 선택형 EV6 코덱 어댑터를 더하면 팜이 한 행 늘어납니다. |
| 정적 바이너리 · 지문 팩 · 셸 감사 | `binary-pins.json` · `validate_porter_pins()` · `check_livepatch_scripts()` | 정적 바이너리 해시 고정, 외부 ZIP `source/` 미포함(`OUTER_INSTALL_MEMBERS` 3멤버), Native 규칙 14개 검증, 비교용 `porter-pins.json` 및 `fast-deltas-manifest.json`의 `backend_sources_sha256` 일치 검증, `files/porter/fp/*.zip` 순정 옵코드/바이너리 `0`바이트 감사, `files/native-porter/` 5종 기능 팩(`16`파일) 무결성, **`25` 공개 / `20` 은퇴 / `46` 정리 설정 계약**, 9개 트램펄린 `mksh -n` + 금지 명령 19종 + 히어독 0건 + `/system` 쓰기 0건 |

### 5.2 공존 패키지 vs 충돌 차단 (`depends=`)과 `engine=dex` 체이닝

[`package_format.py`](../../tools/package_format.py#L73-L95)의 `DEPENDS`는 **`usb-handler@>=1.17.2`**와 **20개 `!conflict` 항목**으로 구성됩니다.
- **차단되는 충돌 패키지 (20종):** 구형 단풍 관리 앱(`!danpung.manager`), 타 무선 프로젝션·TBT·자동실행 패키지(`!wireless.projection`, `!enhanced.projection`, `!wireless.carplay.aa`, `!wireless.cp.aa.neev.kor`, `!carplay.session`, `!carplay.ultra.lite`, `!korea.projection`, `!projection.tbt`, `!wireless.carplay.bt`, `!carplay.wifi.audio`, `!carplay.debuglog`, `!projection.cardata`, `!leafia.kr.capture`, `!leafia.ioniq5.kr.combined.tbt`, `!leafia.ioniq5.kr.wired.tbt`, `!hmgapi.wireless-carplay-aa`, `!hmgapi.wireless-carplay-aa-neev-kor`, `!jmk-autoplay`, `!jmk-autoplay-hud`).
- **다른 패키지와의 공존** · 충돌 목록에 없더라도 동일한 앱을 여러 패키지가 수정하는 구성은 Native 검증 범위 밖입니다. 이전 Universal의 `engine=dex` 체이닝 결과를 Native에 그대로 적용할 수 없습니다.
- **왜 `0.9.3-r1`에서 `!jmk-ambient-sound`를 제거했는가:** 초기 LivePatch 이행 시 보수적으로 차단 목록에 넣었으나, `jmk-ambient-sound`는 단풍의 13개 패치 대상(`[patch.1..13]`)·4개 권한 XML·4개 속성과 파일 충돌이 없고 실차 동시 사용 수요가 확인되어 `0.9.3-r1`에서 `DEPENDS`에서 제거했습니다.

### 5.3 `--update` 설치 순서와 실제 `Uninstall` 분기 (`preun.sh` / `post.sh` / `postun.sh`)

[NEMESIS 1.17.4](https://github.com/xwtk/hmg_nemesis/blob/v1.17.4/NEMESIS%20Source/native/pkg.c)는 업데이트할 때 기존 버전을 보관하고 실패하면 복구를 시도합니다. [저장소 이전](https://github.com/xwtk/hmg_nemesis/blob/v1.17.4/NEMESIS%20Source/native/storage.c) 뒤에는 `/data/nemesis/apps`가 `/data/nemesis/storage/apps`를 가리킵니다. [단풍의 설치 후크와 서비스](native-dex-porter.md)는 이전 전 디렉터리와 공식 링크를 구분해 검사합니다.

NEMESIS 1.17.2는 새 패키지를 스테이징 디렉터리에 풉니다. `--update`에서는 기존 서비스를 중지하고 구버전 제거 훅과 APK 제거를 처리한 뒤 기존 패키지 디렉터리를 제거합니다. 이어서 신규 설치와 같은 `do_fresh_install()`을 호출합니다. 이 순서에서는 새 버전의 준비가 실패하면 기존 패키지 디렉터리가 이미 제거되어 있을 수 있습니다. [NEMESIS 1.17.2 업데이트 코드](https://github.com/xwtk/hmg_nemesis/blob/96fb4fd8d65a7fa3fd25c4a3ce8b670da5450456/NEMESIS%20Source/native/pkg.c#L904-L946)

`do_fresh_install()`은 스테이징에서 `preinstall`을 실행합니다. Native는 [설치 전 검사](../../src/d-native/crates/d-core/src/hooks/porter.rs)에서 양쪽 세대의 편집 규칙 14개와 ARM 실행 파일을 확인합니다. 비교용 Universal은 이 시점에 V039·V040 두 세대 팩(합계 56파일)의 파일 지문을 확인하고, 허용된 제품명의 네 번째 필드에 맞는 28파일을 `files/porter`로 원자 게시합니다. NEMESIS는 `lp_check()`, `lp_prepare()`, 패키지 복사, APK 설치, `lp_commit()` 순서로 진행하며, `NEMESIS engine=dex` 포터 앵커가 대상 순정 파일과 일치하지 않으면 `lp_commit()` 전에 설치 전체가 중단되어 `/system`이 변경되지 않습니다(Fail-Closed). [원문 설치 코드](https://github.com/xwtk/hmg_nemesis/blob/96fb4fd8d65a7fa3fd25c4a3ce8b670da5450456/NEMESIS%20Source/native/pkg.c#L701-L726)

반면 **실제 `Uninstall`** 시에는 업데이트 요청이 없는지 확인하고 [`preun.sh`](../../packaging/runtime/scripts/preun.sh)와 [`postun.sh`](../../packaging/runtime/scripts/postun.sh)(`DCore hook preun`/`postun`, [`uninstall.rs`](../../src/d-native/crates/d-core/src/hooks/uninstall.rs))가 `adb.saved`를 원복하고, **53개 `persist.danpung.*`(+ 구형 `persist.leafia.*`)를 `setprop ""` 직후 `/data/property/<key>` 파일까지 삭제**(Android 4.4 빈 문자열 잔류 방지!), **`sys.danpung.*` 휘발 속성 31개(`SYSTEM_PROPS`)와 별도 세대 표식 `sys.danpung.native.gen`** 초기화, **4개 `LL_IAP2_PROPS`** `f` 복원, DiPO/GPM 런타임 파일·7개 앱 dalvik-cache·`/data/local/tmp/lp-danpung.*` 정리 후 재설치 편의를 위해 `settings.conf`·`dpi216.migrated`·`keepbt0.migrated`·`cptheme1.migrated`·`cc.layout`·`cpcc.layout`·`cc.preset.[1-3]`·`cpcc.preset.[1-3]`(일반 파일, 심볼릭 링크만 제거)·`danpung-log/`만 보존합니다.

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

# 3. 1.0.2-r7 네이티브 5종 어셈블리 포터 검증 및 프로필 등록 (Linux + QEMU ARM)
python3 -B tools/vehicle_port.py qualify-native --profile "$NEW_PORT_DIR/profile.json" --stock "$STOCK_ROOT"

# (선택) .odex 참고 LPD1 델타 생성 및 바인딩 (네이티브 .so는 bind 대신 위 qualify-native 사용)
# python -m pip install --require-hashes -r tools/requirements.txt
# python -B tools/mkdelta.py "$STOCK_ODEX" "$BUILT_ODEX" "$DELTA_FILE"
# python -B tools/vehicle_port.py bind --profile "$NEW_PORT_DIR/profile.json" \
#   --key "$ODEX_PATCH_KEY" --stock "$STOCK_ROOT" --delta "$DELTA_FILE" --expected "$BUILT_ODEX"

# 4. 완성된 포트 + NEMESIS 1.17.2 지문 팩(--porter-dir) / 이중 Fast+Universal / 실차 시험(--neev-ax1-fast-test) USB 조립
python -B tools/package_usb.py --profile "$NEW_PORT_DIR/profile.json" \
  --stock "$STOCK_ROOT" --porter-dir "$PORTER_PACK_DIR" --output build/candidate-usb
# 1.0.2-r7 정식 Native 설치본 조립은 문서 상단의 --native-release 명령을 사용합니다.
# NEEV(V039/V040)+캐스퍼 AX1(V039/V040) 실차 시험본(16선택자, 28델타)은 rebuild.py / package_usb.py 에 --neev-ax1-fast-test 를 지정합니다.

# 5. 순정 파일 없이 안전 모드 USB / 순정 추출 USB 단독 재현
python -B tools/package_usb.py --safemode-only --output build/safemode-usb
python -B tools/package_usb.py --stock-extract-only --output build/extract-usb
```
