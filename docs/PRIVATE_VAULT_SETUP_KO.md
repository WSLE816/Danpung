# 비공개 보관소 구성 및 순정 `/system` 추출 안내서

[OS별 개발·검증 절차](BUILD_HOSTS_KO.md)에서 작업할 호스트와 빌드 티어를 먼저 정합니다. 이 문서는 공개 저장소에 포함하지 않는 순정 입력, 승인된 네이티브 소스 플랜, 서명 자산과 시험 원장의 배치 기준을 설명합니다. [호스트 JAR](../tools/호스트검사.md)는 순정 입력 없이 시작할 수 있습니다.

`0.9.8-r11`의 Fast·Universal은 현대 V039 4개와 [V040 3개 프로필](technical/neev-v040.md)을 검증합니다. `0.9.9-r5`의 [Native 정식 빌드](technical/native-dex-porter.md)에는 [기아 EV6 V040](../profiles/kia/cvev/kor/261103/profile.json)을 더해 8개 조합을 사용했습니다. `1.0.0-r4`부터 [아이오닉 6 V040](../profiles/hyundai/ceev/kor/261103/profile.json)을 추가한 9개 조합을 검증합니다. 해당 순정 입력은 `stock/hyundai/ceev/kor/261103/system`에 두거나 `--ceev040-stock-dir`로 지정합니다. EV6 순정 입력은 `stock/kia/cvev/kor/261103/system`에 둡니다. 다른 위치를 쓰면 `rebuild.py --cvev040-stock-dir`에 해당 `system` 경로를 지정합니다. `CVEV`·`ECOKMC`는 활성 모델 `cvev_kr`를 함께 대조합니다. EV6 V039는 등록되지 않았습니다.

설치 ZIP의 대상과 체인 빌드에 필요한 입력을 구분하세요. 예를 들어 NEEV V040 단독 시험 체인도 V039 기준 입력을 사용합니다.

---

## 1. 비공개 보관소의 디렉터리 구조와 필수 파일

명령을 실행하는 셸에서 `DANPUNG_PRIVATE`를 해당 호스트의 로컬 절대 경로로 지정합니다. 아래는 공개 저장소 루트에서 형제 디렉터리를 사용하는 예입니다. 다른 경로를 쓴다면 해당 경로로 대체합니다.

| 셸 | 기존 보관소 선택 |
|---|---|
| Windows PowerShell | `$env:DANPUNG_PRIVATE = (Resolve-Path -LiteralPath ../Danpung-private).Path` |
| Linux·WSL2·macOS | `DANPUNG_PRIVATE="$(cd ../Danpung-private && pwd -P)" && export DANPUNG_PRIVATE` |

새 보관소는 공개 저장소 밖에 만들고 Git 원격을 연결하지 않습니다. 비공개 입력과 작업 기록을 공개 커밋에 포함하지 않습니다. 로컬 Git을 사용하는 경우 순정·서명·원시 로그·배포물은 추적에서 제외합니다.

```text
$DANPUNG_PRIVATE/                                # 공개 저장소(Danpung) 바깥의 비공개 디렉터리 (절대 공개 업로드 금지)
├── stock/                                         # [필수] 차량에서 읽기 전용으로 추출한 순정 /system
│   ├── hyundai/neev/kor/260902/                   # 기준 차량 <profile_id> (아이오닉 5; 타 차종은 <vendor>/<model>/kor/<fw>)
│   │   └── system/
│   │       ├── build.prop                         # 순정 펌웨어 식별 정보 (1개)
│   │       ├── app/                               # 7개 앱 × (apk + odex) = 14개 (.apk는 ref/<App>.res 및 porter-fp 입력으로 사용)
│   │       │   ├── Bluetooth.apk
│   │       │   ├── Bluetooth.odex
│   │       │   ├── HKMC_BtSettings.apk
│   │       │   ├── HKMC_BtSettings.odex
│   │       │   ├── HKMC_DiPO.apk
│   │       │   ├── HKMC_DiPO.odex
│   │       │   ├── HKMC_GPM.apk
│   │       │   ├── HKMC_GPM.odex
│   │       │   ├── HKMC_Navi_ExSL.apk
│   │       │   ├── HKMC_Navi_ExSL.odex
│   │       │   ├── Iap2ServerApp.apk
│   │       │   ├── Iap2ServerApp.odex
│   │       │   ├── PhoneProjection.apk
│   │       │   └── PhoneProjection.odex
│   │       ├── lib/                               # 패치 대상 5종과 참조용 libc.so. 내비 분석용 2종은 별도 보관
│   │       │   ├── libautoreceiver_infobank.so
│   │       │   ├── libiap2session.so
│   │       │   ├── libCarPlayAudio.so
│   │       │   ├── libCarPlayCore.so
│   │       │   └── libCarPlayUtils.so
│   │       ├── framework/
│   │       │   ├── com.broadcom.bt.jar            # Broadcom BTCM 클래스패스 JAR (1개)
│   │       │   └── *.odex                         # /system/framework/*.odex 전체 (V039 기준 42개)
│   │       ├── etc/
│   │       │   └── permissions/
│   │       │       └── com.hkmc.software.wifi.module.xml
│   │       └── onebin/
│   │           └── neev_kr/                       # 타 차종은 해당 차종의 <model> 디렉터리명
│   │               └── featurexml.cfg
│   ├── hyundai/ax1/kor/260902/                    # [공식 V039] 현대 캐스퍼 V039 순정 (onebin/ax1_kr/featurexml.cfg; 실차 테스트 미검증)
│   │   └── system/...
│   ├── hyundai/nx4/kor/260902/                    # [공식 V039] 현대 투싼 하이브리드 V039 순정 (onebin/nx4_kr/featurexml.cfg; 실차 테스트 미검증)
│   │   └── system/...
│   ├── hyundai/ceev/kor/260902/                   # [공식 V039] 현대 아이오닉 6 2023 V039 차량 추출본 (onebin/ceev_kr/featurexml.cfg; 실차 테스트 미검증)
│   │   └── system/...
│   ├── hyundai/neev/kor/261103/system/             # 전체 빌드 입력 66파일
│   ├── hyundai/ax1/kor/261103/system/              # 전체 빌드 입력 66파일
│   ├── hyundai/nx4/kor/261103/system/              # 전체 빌드 입력 67파일
│   ├── hyundai/ceev/kor/261103/system/             # 아이오닉 6 V040 전체 빌드 입력 67파일
│   └── kia/cvev/kor/261103/system/                 # EV6 V040 전체 빌드 입력 66파일
├── withheld/                                      # 네이티브 소스 플랜 기본 경로 (DANPUNG_NATIVE_PLANS로 지정 가능)
│   └── 096r1-native-source-plans/
│       ├── aa-receiver/
│       │   ├── source_plan.json                   # libautoreceiver_infobank.so 소스 재빌드 명세
│       │   └── feature.bin                        # 링크된 기능 페이로드
│       ├── carplay-core/
│       │   ├── source_plan.json                   # libCarPlayCore.so 소스 재빌드 명세
│       │   └── feature.bin                        # 링크된 기능 페이로드
│       ├── iap2-session/
│       │   ├── source_plan.json                   # libiap2session.so (danpung.iap2_theme_climate_pair_r5) 소스 재빌드 명세
│       │   └── feature.bin                        # 링크된 기능 페이로드
│       └── upstream/
│           └── tbt-v039.thumb                     # rebuild.py Stage 12(aanav-native) 상위 TBT 세그먼트 입력
├── keys/                                          # [조건부 필수] 관리 앱(DanpungManager) 수정·재서명 시에만 필요
│   └── danpung-control/
│       ├── control-ui.jks                         # API 17 호환 2048-bit RSA JKS (alias: danpung-control)
│       └── signing-password.txt                   # 키스토어·키 비밀번호 1줄 (chmod 600)
├── history/                                       # 작업 일지·검증 영수증·비공개 사건 원장
├── logs/                                          # 실차 원시 자료 (공개 문서와 배포 ZIP에서 제외)
└── dist/                                          # 검증 완료한 로컬 배포 번들
```

### 항목별 필수 여부와 소비 도구

| 디렉터리 / 파일 | 필수 여부 | 확인할 입력 | 사용하는 도구 및 근거 |
|---|---|---|---|
| `stock/<profile_id>/system/` | Native 정식판 9개 프로필의 순정 입력 | 각 프로필의 순정 22파일, V040 전체 빌드 입력은 NEEV 66개·AX1 66개·NX4 67개·[CEEV 67개](../profiles/hyundai/ceev/kor/261103/inputs.json)·[CVEV 66개](../profiles/kia/cvev/kor/261103/inputs.json)이며 각각 순정 22파일을 포함합니다. NX4에는 `onebin/nx4hev_kr/featurexml.cfg`가 필요합니다. | [프로필 검사](../tools/vehicle_port.py), [클린룸 체인](../toolchain/chain/README.md) |
| `withheld/096r1-native-source-plans/` | 네이티브 단계 및 패키징 | **7개** (`aa-receiver`·`carplay-core`·`iap2-session` 각 `source_plan.json` + `feature.bin` 6개, `upstream/tbt-v039.thumb` 1개; `DANPUNG_NATIVE_PLANS`로 경로 지정 가능) | [`tools/projection_source_plans.py`](../tools/projection_source_plans.py), [`tools/package_usb.py`](../tools/package_usb.py), [`toolchain/chain/native_stages.py`](../toolchain/chain/native_stages.py), [`toolchain/chain/rebuild.py`](../toolchain/chain/README.md) |
| `keys/danpung-control/` | **조건부 필수** | 2개 (`control-ui.jks`, `signing-password.txt`) | [`toolchain/manager/build.py`](../toolchain/manager/build.py) (`sign`), `rebuild.py --propagate` (관리 앱 소스를 수정하지 않으면 공개 `artifacts/DanpungManager.apk`를 자동 검증하므로 없어도 통과) |
| `history/` | 세션 기록 및 엄격 회귀 | 비공개 사건 원장과 필수 변형 목록의 연결을 확인합니다. 위치는 `DANPUNG_CP_HISTORY_LEDGER`로 지정합니다. | [검사기](../tools/cp_history_check.py), [운영 점검](../tools/workflow_preflight.py), [문서 분류 정책](DOCUMENTATION_POLICY_KO.md) |

경로가 존재해도 현재 소스에 승인된 파일인지 확인해야 합니다. 기본 플랜과 [승인된 명세 지문](../tools/projection_source_plans.py)이 다르면 승인본을 `DANPUNG_NATIVE_PLANS`로 지정합니다. 임의로 지문을 바꾸거나 캐시의 과거 사본을 덮어쓰지 않습니다. 정식·시험 설치 ZIP의 엄격 회귀에는 [비공개 원장과 대조 자료](CONNECTION_CHECK_KO.md)가 필요합니다. [운영 점검](../tools/workflow_preflight.py)의 보관소 위생 검사에는 `MANIFEST.json`과 `.gitignore`가 필요합니다. `history/`가 있으면 `history/sop/ORCHESTRATION_SOP_KO.md`도 검사합니다.

> **포함 금지 항목 (프라이버시·안전 원칙):**
> - `/data`에서 읽는 파일은 `/data/data/com.mnsoft.navi/BIN/` 아래의 `libExSLNavi.so`와 `libExSLAndroidJNI.so` 두 이름으로 제한합니다. 사용자 계정, 내비 검색·방문 기록, 백업, 페어링 목록과 무선 설정을 수집하지 않습니다.
> - 같은 두 이름을 `/system/lib/`와 두 내비 저장소의 `G40`·`G45` 폴더에서도 확인합니다. 링크를 거부하고 크기와 ARM ELF 헤더를 확인합니다. [도구의 전체 범위](../packaging/stock-extract/README_KO.txt)에 동의하고 조사 권한이 있는 차량에서만 실행하세요.
> - VIN·시리얼·MAC 주소·인증서 비밀번호는 공개 저장소·이슈·PR·패키지 ZIP에 절대 넣지 않습니다.

---

## 2. 차량에서 순정 `/system` 추출하기 (`Danpung_StockExtract_USB.zip`)

공개 저장소에는 선별한 순정 파일과 내비 분석용 라이브러리를 읽기 전용으로 복사하는 **`packaging/stock-extract/`** 툴킷이 포함되어 있습니다([`NEMESIS.sh`](../packaging/stock-extract/NEMESIS.sh) · [`README_KO.txt`](../packaging/stock-extract/README_KO.txt)).

아래에서 `Danpung_StockExtract_USB.zip`을 내려받거나 `packaging/stock-extract/`에서 같은 파일을 직접 조립할 수 있습니다. 일반 설치와 안전 모드 전환에는 [공용 안전 모드 USB](../README.md#공용-안전-모드-usb)를 참고하세요.

**[순정 파일 전용 USB 다운로드](../artifacts/usb/Danpung_StockExtract_USB.zip)** · [공용 USB 체크섬](../artifacts/usb/SHA256SUMS) · [차종 호환성 제보](ISSUE_REPORT_KO.md)

다운로드한 ZIP을 사용하면 PC 빌드는 생략할 수 있습니다. 본인 차량이거나 조사 권한을 받은 경우에만 사용하세요. 일반 문제를 제보할 때는 추출 도구가 필요 없습니다. 확인 목록에 없는 차종·펌웨어라면 [추출본 제공 절차](ISSUE_REPORT_KO.md#stock)에 따라 제공 권한이 있는 파일만 골라 비공개로 전달할 수 있습니다. GitHub에는 파일이나 링크를 올리지 마세요.

### 2.1 PC에서 순정 추출 USB 빌드 및 준비

저장소 루트에서 새 출력 경로를 사용합니다. `--output`에 이미 존재하는 디렉터리를 지정하면 조립기가 거부합니다.

```powershell
python -B tools/package_usb.py --stock-extract-only --output build/extract-usb
if ($LASTEXITCODE -ne 0) { throw '순정 추출 USB 생성 실패' }
Get-Content -LiteralPath build/extract-usb/SHA256SUMS
Get-FileHash -Algorithm SHA256 -LiteralPath build/extract-usb/Danpung_StockExtract_USB.zip
```

```bash
PYTHONDONTWRITEBYTECODE=1 python3 -I -B tools/package_usb.py --stock-extract-only --output build/extract-usb
```

생성에 성공한 경우에만 출력한 ZIP의 SHA-256을 `SHA256SUMS`와 대조합니다.

1. 빈 **FAT32** USB 메모리 최상위(루트)에 `build/extract-usb/Danpung_StockExtract_USB.zip`의 내용물 4개(`NEMESIS.data`, `DANPUNG-STOCK-EXTRACT`, `NEMESIS.sh`, `README_KO.txt`)를 **단독으로** 압축 해제합니다.
2. 설치 USB(`Danpung_*_Install.zip`)나 안전 모드 USB(`Danpung_SafeMode_On_USB.zip`)와 같은 USB에 섞어 넣지 마세요(모두 루트에 `NEMESIS.data`를 사용합니다).

### 2.2 추출 전 필수 안전 절차 — LivePatch 오염 방지 (안전 모드 부팅)

**이미 단풍이나 다른 NEMESIS LivePatch 패키지가 설치된 차량이라면, 반드시 먼저 순정 안전 모드로 부팅한 뒤 추출해야 합니다.**

1. 별도의 빈 FAT32 USB에 안전 모드 USB([`artifacts/usb/Danpung_SafeMode_On_USB.zip`](../artifacts/usb/Danpung_SafeMode_On_USB.zip), 또는 `python -B tools/package_usb.py --safemode-only --output build/safemode-usb`)를 풀어 차량에 적용해 안전 모드(순정 `/system`)로 부팅합니다(자세한 절차는 [설치 및 안전 모드 안내서](INSTALL_AND_SAFEMODE_KO.md#71-안전-모드-전환-순정-부팅-및-복귀)).
   - *이미 단풍 앱이 열려 있다면 단풍 앱 `[진단] → [안전 모드 전환 (순정 부팅)]`을 이용해도 됩니다.*
   - *구형 `/system` 직접 수정 패키지가 깔려 있는 차량은 안전 모드로 풀리지 않으므로, 먼저 `NEMESIS Manager → My Packages → Uninstall` 또는 해당 패키지의 복원 절차로 순정 `/system`을 복구해야 합니다.*
2. **`NEMESIS.sh`의 내장 이중 안전 가드:** 추출 스크립트는 파일을 단 1바이트도 복사하기 전에
   - `/system/xbin/nemesis livepatch status` 출력에 `" mounted"` 또는 `" farmed"` 항목이 있는지, 그리고
   - `/proc/mounts`에 `/data/livepatch`, `/system/etc/permissions tmpfs`, 또는 `/system/{app,lib,framework,onebin}/*` 바인드 마운트가 남아 있는지
   를 **이중 검사**합니다. LivePatch 오버레이가 하나라도 활성이면 즉시 추출을 중단하고 화면에 `"LivePatch가 적용 중입니다. 안전 모드 USB로 부팅한 뒤 순정 상태에서 추출하세요."` 토스트를 띄워 패치된 파일이 순정으로 오인되는 사고를 원천 차단합니다.

### 2.3 차량에서 추출 실행

1. 시동(또는 유틸리티 모드)을 켜고 **정차(P단)** 상태에서 헤드유닛 부팅이 완전히 끝날 때까지 기다립니다(`sys.boot_completed=1` 필수).
2. 준비한 **순정 추출 USB**를 차량 USB 단자에 연결하고 NEMESIS 실행 팝업을 승인합니다.
3. 추출이 시작되면 안내 토스트가 뜨고, 수십 초 뒤 **`"단풍 순정 추출 완료 (성공 N개, 없음 M개). 이제 USB를 빼도 됩니다."`** 토스트가 표시됩니다.
   - 스크립트는 `DANPUNG-STOCK/RESULT_KO.txt`, `FIRMWARE_INFO.txt`, `collected.txt`를 모두 기록한 뒤 `sync`를 마친 다음에 완료 토스트를 띄웁니다. 토스트가 뜨기 전에는 USB를 분리하지 마세요.
4. 추출이 끝나면(안전 모드로 부팅했던 차량은) 필요 시 단풍 앱 `[진단] → [안전 모드 해제 (단풍 복귀)]`로 일상 상태로 복귀할 수 있습니다.

### 2.4 PC로 복사 및 지문 검증 (`vehicle_port.py check --stock`)

1. USB를 PC에 연결해 `DANPUNG-STOCK/RESULT_KO.txt`와 `DANPUNG-STOCK/collected.txt`에서 실패(`FAIL`)와 누락(`absent`) 항목을 확인합니다. <strong>완료(일부 없음)</strong>으로 표시되면 필수 파일의 누락 여부를 먼저 대조하세요. 완료 알림만으로 순정 파일의 일치가 확인되지는 않습니다.
   - `DANPUNG-STOCK/FIRMWARE_INFO.txt`에는 `ro.build.display.id`, `ro.build.product`, `ro.product.model`, `ro.mobis.targetdir` 등 펌웨어 식별값만 기록됩니다(VIN·MAC·시리얼 없음).
   - `navigation` 집계는 내비 분석용 별도 파일입니다. `DANPUNG-STOCK/stock-extras/`는 위치별로 비공개 보관하고 `system/`에 합치지 않습니다. 22개 순정 파일의 지문 대조와 분리하며 일반 호환성 제보에는 첨부할 필요가 없습니다.
2. `DANPUNG-STOCK/system/`을 보관소 아래 해당 모델·펌웨어의 `stock/<profile_id>/system/`에 복사합니다. 기존 기준 입력을 덮어쓰거나 서로 다른 펌웨어의 파일을 합치지 않습니다.
3. 저장소 루트에서 실제 차종·펌웨어의 `profile.json`과 대조합니다. 아래는 아이오닉 5 V040 예시입니다. `--profile` 생략 시 아이오닉 5 V039가 기본값입니다.

```powershell
$id = 'hyundai/neev/kor/261103'
python -B tools/vehicle_port.py check --profile "profiles/$id/profile.json" --stock "$env:DANPUNG_PRIVATE/stock/$id/system"
```

```bash
id='hyundai/neev/kor/261103'
PYTHONDONTWRITEBYTECODE=1 python3 -I -B tools/vehicle_port.py check \
  --profile "profiles/$id/profile.json" --stock "$DANPUNG_PRIVATE/stock/$id/system"
```

`순정 파일 22개 일치`는 프로필에 등록한 파일의 크기·지문 대조 결과입니다. 전체 빌드에는 프레임워크 ODEX, `build.prop` 및 [V040 추가 입력](../tools/v040_inputs.py)도 필요합니다. 등록된 펌웨어의 지문이 다르면 먼저 순정 추출 상태와 프로필을 재확인합니다. 미등록 차종·펌웨어는 [새 프로필 생성 절차](PORTING_KO.md#3-phase-2-새-차종-프로필-생성-vehicle_portpy-new)를 따릅니다.

---

## 3. 관리 앱 v1 서명 키(`$DANPUNG_PRIVATE/keys/danpung-control/`) 준비

관리 앱(`kr.danpung.manager`, `minSdkVersion=17` / Android 4.4.2 KitKat)은 [`toolchain/manager/build.py`](../toolchain/manager/build.py)에서 <strong>v1 JAR 서명(`SHA1withRSA` / `SHA1`)</strong>으로 서명·검증됩니다.

### 경우 A — 관리 앱(`toolchain/manager/app`)을 수정하지 않는 경우

- **별도 키가 필요 없습니다.** `toolchain/chain/rebuild.py`의 `manager` 스테이지는 먼저 공개 저장소의 `artifacts/DanpungManager.apk`와 현재 소스의 빌드 본문 일치를 `verify`로 검사하며, 일치하면 서명 키 없이 통과합니다.

### 경우 B — 기존 `danpung-control` 키가 있는 경우

- 보유 중인 `control-ui.jks`와 비밀번호 1줄이 들어 있는 `signing-password.txt`를 아래 위치에 배치하고 소유자 전용 권한(`600`)으로 제한합니다.
  ```bash
  : "${DANPUNG_PRIVATE:?보관소 경로를 지정하세요}"
  mkdir -p "$DANPUNG_PRIVATE/keys/danpung-control"
  chmod 700 "$DANPUNG_PRIVATE/keys/danpung-control"
  # control-ui.jks, signing-password.txt 배치 후:
  chmod 600 "$DANPUNG_PRIVATE/keys/danpung-control/control-ui.jks" \
            "$DANPUNG_PRIVATE/keys/danpung-control/signing-password.txt"
  ```

### 경우 C — 새 포크·로컬 개발용 API 17 호환 `2048-bit RSA` JKS 키 새로 발급하기

이 절차는 처음으로 개인 포크를 서명할 때만 사용합니다. 기존 공식 키를 교체하지 않습니다. 기존 키 또는 비밀번호 파일이 없는 별도 포크용 보관소에서 JDK 17의 `keytool`을 사용합니다(Linux·WSL2의 Bash).

```bash
(
set -euC
: "${DANPUNG_PRIVATE:?포크용 보관소 경로를 지정하세요}"
mkdir -p "$DANPUNG_PRIVATE/keys/danpung-control"
chmod 700 "$DANPUNG_PRIVATE/keys/danpung-control"

test ! -e "$DANPUNG_PRIVATE/keys/danpung-control/control-ui.jks"
# 1. 비밀번호를 터미널 에코 없이 입력받아 600 권한 파일로 저장 (셸 히스토리 노출 방지)
umask 077
read -rs -p "키스토어 비밀번호 입력 (6자 이상): " DANPUNG_KEYPASS; echo
export DANPUNG_KEYPASS
printf '%s\n' "$DANPUNG_KEYPASS" > "$DANPUNG_PRIVATE/keys/danpung-control/signing-password.txt"

# 2. API 17 이상 호환 2048-bit RSA JKS 생성 (alias는 반드시 danpung-control)
keytool -genkeypair \
  -storetype JKS \
  -keystore "$DANPUNG_PRIVATE/keys/danpung-control/control-ui.jks" \
  -storepass:env DANPUNG_KEYPASS \
  -keypass:env DANPUNG_KEYPASS \
  -alias danpung-control \
  -keyalg RSA -keysize 2048 \
  -sigalg SHA256withRSA \
  -validity 10000 \
  -dname "CN=Danpung Control Local, OU=Dev, O=Local, C=KR"

unset DANPUNG_KEYPASS
)
```

- `toolchain/manager/build.py sign`은 이 JKS 키로 `-sigalg SHA1withRSA -digestalg SHA1` v1 서명을 수행하고 `aapt2 dump badging`·무권한·`jarsigner -verify`·인증서 SHA-256 지문까지 자동 검증합니다.
- **차량 업그레이드 시 서명 키 주의:** 기존에 다른 서명 키로 설치된 `kr.danpung.manager`가 차량에 남아 있는 상태에서 새 키로 서명한 APK를 바로 덮어쓰면 Android 서명 불일치 오류가 발생합니다. 새 키로 전환할 때는 차량에서 기존 단풍 패키지를 먼저 `My Packages → Uninstall`로 제거한 뒤 새 빌드를 설치하세요.

---

## 4. 빌드 입력을 준비한 다음

### 4.1 호스트 선택

기본 개발 경로는 Windows입니다. 해당 PC에서 소스 편집·JAR·DEX 빌드, 패스트 시험 조립과 가능한 호스트 검사를 진행합니다. Windows `rebuild.py`는 `--wsl`을 지정해야 WSL로 위임합니다. Linux x86-64에서는 처음부터 같은 호스트에서 진행할 수 있습니다. macOS에서는 공개 소스 및 프로필 검사 후 Linux가 필요한 단계를 인계합니다.

### 4.2 시험과 정식 출고

- [OS별 환경 및 실행 명령](BUILD_HOSTS_KO.md)에서 도구 캐시와 현재 입력의 지문을 확인합니다. [전체 체인](../toolchain/chain/README.md)의 `--out`은 양쪽 저장소 바깥의 새 경로를 지정합니다.
- Windows 정적 검증과 ARM 실행 결과를 구분합니다. ARM QEMU, `mksh -n`, 엄격 회귀, D-native 새 컴파일 및 정식 전체 체인은 Linux x86-64 또는 WSL2에서 확인합니다. 신규 차종은 [외부 포팅 프로필 승인](PORTING_KO.md#축-5-네이티브-5종-승인과-usb-패키지-조립)을 먼저 진행합니다.
- `1.0.1-r7` [정식 출고](BUILD_HOSTS_KO.md#d-정식-출고)는 `--native-release`로 **Native 설치 ZIP 하나**를 조립합니다. `--native-test`는 실차 시험 설정(S2)입니다. 설치 방식 옵션을 생략하면 기존 Fast·Universal이 조립됩니다. [전체 프로필 시험](BUILD_HOSTS_KO.md)과 정식 출고는 체인에서 설치 ZIP마다 엄격 회귀를 실행합니다. 일부 차종만 조립하는 Fast 시험본은 [엄격 회귀](CONNECTION_CHECK_KO.md)를 별도로 실행합니다. 안전 모드와 순정 추출용 USB는 각각 `--safemode-only`, `--stock-extract-only`로 별도 생성합니다.

### 4.3 WSL2 네이티브 `ext4` 고속 스테이징 (반복 빌드·감사 가속)

대량의 Linux 파일 검사가 필요할 때만 ext4 작업 사본을 준비합니다. 예시 작업 루트는 `~/.cache/danpung/wsl-workspace/`이며, 그 아래 `Danpung/`과 `Danpung-private/`를 분리합니다. 이 경로의 존재나 최신 상태를 가정하지 않습니다.

1. Windows 원본의 Git 커밋과 작업 트리 상태를 기록합니다. 새 사본으로 동기화하고 `git rev-parse HEAD`와 실제 변경 파일을 대조합니다. 다른 작업의 기존 사본을 지우지 않습니다.
2. 필요한 차종 입력·승인 플랜·원장과 대조 자료만 준비합니다. 서명하지 않는 검증에 개인키나 원시 실차 로그를 복제할 필요가 없습니다. 비공개 디렉터리는 소유자만 접근하도록 제한합니다.
3. Linux 셸에서 `DANPUNG_PRIVATE`와 입력 경로를 다시 지정합니다. Windows와 WSL의 홈 디렉터리 및 도구 캐시는 다릅니다. 임시 출력과 원본을 분리하고 검증한 변경·영수증만 해당 저장소에 반영합니다.

## 5. 관련 문서

- [클린룸 종단 간 리빌드 파이프라인 (`toolchain/chain/README.md`)](../toolchain/chain/README.md)
- [다른 한국형(`*.KOR.*`) Gen5W 차량으로 단풍 포팅하기 (`PORTING_KO.md`)](PORTING_KO.md)
- [설치 · 업그레이드 및 안전 모드 안내서 (`INSTALL_AND_SAFEMODE_KO.md`)](INSTALL_AND_SAFEMODE_KO.md)
- [패키징·추출 툴킷 1:1 공학 근거 (`native-config-and-runtime.md`)](technical/modifications/native-config-and-runtime.md#46-순정-system-추출-usb-packagingstock-extract-4개-파일-11-근거)
