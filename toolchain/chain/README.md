# 클린룸 종단 간 리빌드 파이프라인 (`toolchain/chain/`)

`0.9.7-r3`(`package-version=0.9.7.3`)의 공식 체인은 국내 V039 4차종의 7개 관리 DEX와 5개 네이티브 패치 대상을 재구성합니다. 실차 시험 체인은 아이오닉 5 전용 `--neev-fast-test`(V039·V040, 5선택자, 14델타)와 단일 USB로 아이오닉 5·캐스퍼를 함께 시험하는 `--neev-ax1-fast-test`(NEEV V039·V040 + AX1 V039, 9선택자, 21델타)를 지원합니다. 직전 기준은 `0.9.7-r2`(`0.9.7.2`, 관리 앱 v33), 실차 기록이 있는 마지막 공식 공개본은 `0.9.6-r4`입니다. 현행 출고 기준은 관리 앱 v34와 `DCore` 표지 `097r3`입니다. [변경 기록](../../docs/CHANGELOG_KO.md)

- **패키지 구성과 출고 검증.** `wave=0.9.7-r3`의 공식 설치본은 Fast 20델타·Universal 포터 28파일이며, 실차 시험본은 NEEV Fast 14델타·NEEV+AX1 Fast 21델타입니다. 모든 설치 USB ZIP의 외부 아카이브는 `source/` 트리를 배제해 3개 멤버(`NEMESIS.data`, `packages/danpung.zip`, `BUILD_RECEIPT.json`, `outer_sources=0`)로 경량화하고 동일 버전·커밋의 공개 저장소에서 대응 소스를 제공합니다. 정식 출고 설치 ZIP은 필수 변형 142개를 모두 통과하고 누락·건너뜀·실패·결속 위반이 각각 0건이어야 하며, 내부 `BUILD`와 외부 `BUILD_RECEIPT.json`의 wave·릴리스·제품·시험 커밋을 함께 대조합니다.
- **실차 시험 빌드 (`--neev-fast-test` · `--neev-ax1-fast-test`).** `--neev-fast-test`는 NEEV V039·V040을 복원해 14델타(`Danpung_0.9.7-r3_NEEV_Fast_Install.zip`)를 생성하고, `--neev-ax1-fast-test`는 여기에 캐스퍼 AX1 V039를 더해 `models=neev_kr,ax1_kr`, 9개 선택자(`281 B`), 21델타(`Danpung_0.9.7-r3_NEEV_AX1_Fast_Install.zip`)를 단일 USB로 조립합니다. NEEV Fast 출고 시에는 `--strict-neev-pins`를 함께 지정해 중간 핀을 적용하고 두 펌웨어의 DEX·LPD1과 V040 포터 지문을 커밋본에 대조합니다. 네 차종의 수준 ③ 정차, ④ 주행과 8시간 `tee --shadow` 시험은 대기 중입니다.
- **WSL 단일 호스트 네이티브 빌드와 결속.** Tier A의 `libDLanes.so`·`libDCarPlay.so`([`d-danpung-cp`](../../src/d-native/crates/d-danpung-cp) + `third_party/diplay-derived`)·`libDAA.so`와 Tier B의 `bin/DCore`(`MAX_DCORE_BYTES` `1.5 MiB`, 런타임 `mksh` 이관 통합)를 WSL Linux 단일 호스트 `tools/build-d-native.py --verify`(반복 시험 시 `--fast`)로 검증합니다. `dalvik_verify.py`는 `DPJNI01`과 `RegisterNatives`를 1:1로 대조합니다. `DANPUNG_LP_MANIFEST_V2`는 `files/lp/manifest-dex.txt`와 `files/lp/manifest-native.txt`를 구분합니다. [산출물 결속 원장](../../tests/core/cp_history_binding.tsv)
- **앱별 DEX 폐포와 `LEGACY_JAVA` 제거.** 관리 훅의 바이트코드 참조를 재귀적으로 추적해 JNI·리플렉션 계약에서 도달하는 클래스만 남기며, `0.9.7-r2`에서 한 릴리스 한시 유지했던 `LEGACY_JAVA`(`DCC4`) 공조 복귀 루트를 `0.9.7-r3`에서 완전 제거해 7개 `.delta`의 신규 클래스(`N` 행) 합계를 `466`개에서 추가 감축했습니다. [앱별 측정표](../../docs/CHANGELOG_KO.md#앱별-포터-신규-클래스-수)

- 공개 저장소에는 단풍 소스, NEMESIS 관리 DEX 포터, 기준 프로필과 지문을 둡니다. `0.9.7-r3` 체인은 관리 앱 5개의 베이스 델타와 최종 관리 DEX 7개의 호스트 검증 델타를 읽습니다. AA 네이티브 중간 베이스는 순정에서 소스로 구성합니다. [체인 명세](../../profiles/hyundai/neev/kor/260902/chain-specs) · [기준 프로필](../../profiles/hyundai/neev/kor/260902/profile.json)
- 비공개 보관소에는 네 차종(`NEEV`·`AX1`·`NX4`·`CEEV`)의 순정 파일, 서명키 및 인증된 세 가지 프로젝션 소스 재빌드의 명세와 조립물을 보관합니다. [비공개 보관소 구성](../../docs/PRIVATE_VAULT_SETUP_KO.md)
  1. `stock/hyundai/{neev,ax1,nx4,ceev}/kor/260902/system/` — 각 차종의 V039 순정 22개 기준 파일 + `framework/*.odex` 42종 + `framework/com.broadcom.bt.jar` + `build.prop` (`--ax1-stock-dir`·`--nx4-stock-dir`·`--ceev-stock-dir` 미지정 시 `<private-dir>/stock/hyundai/{ax1,nx4,ceev}/kor/260902/system` 자동 탐색, 필수 4차종 `porter serve` 7/7 + `dalvik-verify` 검증)
  2. `--key-dir`는 관리 앱을 다시 서명할 때 쓸 키 디렉터리를 지정합니다. 기존 APK와 핀이 일치하면 서명 검증으로 진행합니다.
  3. `DANPUNG_NATIVE_PLANS`로 승인된 기능별 `source_plan.json`·`feature.bin` 및 상류 TBT 입력을 찾습니다. AA 수신기·CarPlay Core·iAP2의 소스 명세와 조립물은 12~14단계에서 다시 생성합니다.
- **빌드 도구:** Ubuntu 24.04(WSL2) 시스템 패키지와 표준 공개 캐시(`~/.cache/danpung`)만 사용합니다(`porter`는 `toolchain/chain/porter/` 소스에서 `libsmali-java`/`antlr3`/`stringtemplate`으로 자동 빌드).

---

## 1. 공개 도구 준비 (`fetch-tools`)

```sh
# 1. Google Maven (R8 8.3.37, AAPT2 8.3.2) + 공식 Zig 0.17.1 다운로드 및 SHA-256 검증
python -B toolchain/chain/rebuild.py fetch-tools

# 2. WSL Ubuntu 24.04 시스템 도구 및 Python bsdiff4 1.3.1 설치
sudo apt install openjdk-17-jdk-headless libsmali-java gcc-13-arm-linux-gnueabi binutils-arm-linux-gnueabi mksh
sdkmanager "platforms;android-18"
python3 -B -m pip install --require-hashes -r tools/requirements.txt
```

Windows에서 `python -B toolchain/chain/rebuild.py ...`를 실행하면 경로를 `/mnt/...`로 자동 변환해 `wsl.exe -d Ubuntu -- env PYTHONDONTWRITEBYTECODE=1 python3 -B ...`로 재실행합니다.
반복 빌드·감사를 빠르게 수행하려면 느린 `/mnt/c` 9P 대신 두 저장소를 WSL2 네이티브 `ext4`(`~/.cache/danpung/wsl-workspace/`, 볼트 권한 `0700`)에 스테이징하고 `--out /tmp/...`로 실행하는 고속 절차를 권장합니다([비공개 보관소 안내서 §4.3](../../docs/PRIVATE_VAULT_SETUP_KO.md#43-wsl2-네이티브-ext4-고속-스테이징-반복-빌드감사-가속)).

---

## 2. 전체 17단계 실행 흐름

| # | 스테이지 | 입력 | 산출물 |
|---:|---|---|---|
| 1 | `stubs` | `stock/framework/*.odex` + `com.broadcom.bt.jar` + 복원된 `HKMC_DiPO.r2.dex`/`HKMC_BtSettings.menu.dex` | `--out/stubs/oem-signatures.jar` (컴파일 전용, 최종 DEX 미포함) |
| 2 | `java-owner` | `src/kr-projection-owner` + `src/kr-cpclimate/java` + `src/kr-cptheme/java` | `--out/java-owner/smali` |
| 3 | `owner` | `HKMC_DiPO.r2.dex` + `java-owner` | `--out/owner/HKMC_DiPO.dex` + 중간 `.lpd` |
| 4 | `java-delete` | `src/kr-projection-delete/DanpungProjectionDelete.java` | `--out/java-delete/smali` |
| 5 | `delete` | `HKMC_BtSettings.menu.dex` + `java-delete` | `HKMC_BtSettings.menu.dc56bcfe.lpd` |
| 6 | `java-lanes` | `src/kr-lanes/stubs` + `src/kr-lanes/*.java` (JNI 브리지·미디어 팝업 포함) | `--out/java-lanes/compile/smali` |
| 7 | `lanes` | `HKMC_GPM.wired.dex`, `HKMC_Navi_ExSL.wired.dex`, `Iap2ServerApp.combined.dex`, `owner/HKMC_DiPO.dex` + `hooks/*.smali.inc` + `media_stages.py` (`apply_media()`) | `HKMC_Navi_ExSL.tbt.lpd` + 후속 3앱 DEX (`HKMC_GPM`·`HKMC_DiPO` 미디어 팝업 훅 결합 포함) |
| 8 | `usbwifi-existing` | `src/kr-usbwifi-existing` + `lanes` 3앱 DEX + 순정 `PhoneProjection.odex` | `HKMC_GPM.tbt.lpd`, `HKMC_DiPO.bridge.lpd`, `Iap2ServerApp.bridge.lpd`, `PhoneProjection.bridge.lpd` |
| 9 | `bluetooth` | 순정 `Bluetooth.odex` + `src/kr-bluetooth`의 훅 | `Bluetooth.bridge.lpd` |
| 10 | `dalvik-verify` | `stock/framework/*.odex` + `com.broadcom.bt.jar` + 최종 7개 DEX | `--out/dalvik-verify/dalvik-verify-receipt.json` (접근 제어·호출 종류·미해결 참조 0건 강제, DEX와 `DPJNI01`의 JNI 대응 검사) |
| 11 | `porter-fp` | 최종 7개 DEX + 기준 순정 `NEEV` `.odex`/`.apk` (+ 필수 `AX1`·`NX4`·`CEEV` 순정: 기본 `<private-dir>/stock/hyundai/{ax1,nx4,ceev}/kor/260902/system` 또는 `--{ax1,nx4,ceev}-stock-dir`) | `--out/porter-fp/pack/` (`files/porter/{fp,delta,ref}/*` 28파일, OEM 오피코드 유출 0건 감사 + `NEEV`/`AX1`/`NX4`/`CEEV` 4차종 `porter serve` 7/7 + `dalvik-verify` 검증) |
| 12 | `aanav-native` | 순정에서 구성한 무선 베이스, `transport.S`, `utf8_prefix.S` | `libautoreceiver_infobank.so`, `plan/source_plan.json`, `plan/feature.bin` |
| 13 | `cpcore-native` | 순정 CarPlay Core, `seg.S`·`link_seg.inc`의 Micro-ABI v2 트램펄린 | `libCarPlayCore.so`와 동일 구성의 소스 명세·조립물 |
| 14 | `iap2-native` | 순정 iAP2, `seg.S`, `item_span.{c,h}` | `libiap2session.so`와 동일 구성의 소스 명세·조립물 |
| 15 | `components` | [`toolchain/components/build.py`](../components/build.py) | `provider.jar`, `pattern.jar` (`netlink-ap`는 `bin/DCore`로 통합) |
| 16 | `manager` | [`toolchain/manager/build.py`](../manager/build.py) (`verify` + `packaging/binary-pins.json` 대조, 수정 시 `--propagate`로 `sign`) | `DanpungManager.apk` 검증 또는 재서명 |
| 17 | `package` | 관리 DEX 7개, 배포 지문 팩, 네이티브 패치 5개, DSO 3개와 DCore(`097r3`), v34 APK | 외부 `source/` 미동봉(`outer_sources=0`, 3멤버) 설치 ZIP·안전 모드 ZIP, 네 V039 순정(`NEEV`·`AX1`·`NX4`·`CEEV`)에서 실행한 네이티브 20개 결과(`4차종 × 5종`)의 SHA-256·MD5 및 `NX4`·`CEEV` `featurexml.cfg` 변환·재적용(`rc=10`) 검증 |

---

## 3. 실행 예시

### 3.1 기준 지문 재현 (기본 엄격 모드)

아래 명령의 `VAULT`에는 로컬 비공개 보관소 경로를 지정합니다.

```sh
python -B toolchain/chain/rebuild.py \
  --private-dir "$VAULT" \
  --out /tmp/danpung-verify
```

- `--private-dir`만 지정하면 `<private-dir>/stock/hyundai/{neev,ax1,nx4,ceev}/kor/260902/system` 4차종 순정 트리를 자동 탐색하며, 필요 시 `--ax1-stock-dir`, `--nx4-stock-dir`, `--ceev-stock-dir`로 개별 경로를 재정의할 수 있습니다.
- 관리 DEX 델타 7개의 SHA-256과 기준 지문을 비교합니다. 네이티브 5개는 4차종(`NEEV`·`AX1`·`NX4`·`CEEV`) 프로필의 전체 출력 SHA-256·MD5(총 20건)를 검증합니다. 세 프로젝션 라이브러리는 체인 12~14단계에서 만든 라이브러리, 소스 명세 및 조립 자료까지 설치 ZIP의 산출물과 바이트 단위로 대조합니다(수준 ② 펌웨어 복원).

### 3.2 코드 수정 후 전파 빌드 (`--propagate`)

Java(`src/kr-lanes`, `src/kr-projection-owner`, `src/kr-cpclimate`, `src/kr-usbwifi-existing`), Smali(`.smali.inc`), C/ASM(`src/kr-aanav/transport.S`, `src/kr-cpclimate/native/seg.S`, `src/kr-cptheme/native/`), 또는 `toolchain/manager/app`을 수정한 뒤에는 `--propagate`로 중간 입력 DEX 핀 충돌 없이 최종 USB ZIP까지 한 번에 빌드합니다.

```sh
python -B toolchain/chain/rebuild.py \
  --private-dir "$VAULT" \
  --out /tmp/danpung-dev-build \
  --propagate \
  --export-profile /tmp/danpung-exported-profile
```

- `--propagate`에서도 순정 `profile.json` 22개 파일 지문, 메서드 원본 `body_sha256`, 고유 훅 앵커, 가역 삽입 감사, `DEX035`/스텁 비유입, 네이티브 재배치 비겹침, `package_format.py` `mksh -n` 검증은 그대로 강제됩니다.
- `--export-profile`은 호스트 검증용 관리 DEX 델타 7개, 지문 팩, 프로필과 참조 지문을 새 디렉터리에 저장합니다. 네이티브 출력의 전체 지문은 프로필 및 체인 영수증에 저장합니다.

---

## 4. 모듈 구성

- [`rebuild.py`](rebuild.py) — 진입점 CLI(`fetch-tools` + 17단계 실행, `chain-receipt.json` 기록)
- [`common.py`](common.py) — WSL 자동 재실행, 시스템/캐시 도구 탐색(`ToolEnv`), `LPD1` 생성·복원, `DEX035`/Java 7/D8/`baksmali`/`smali` 래퍼
- [`stubs.py`](stubs.py) · [`JavaSignatureInventory.java`](JavaSignatureInventory.java) — `dexlib2` 시그니처 추출 및 컴파일 전용 `oem-signatures.jar` 동적 생성
- [`dex_stages.py`](dex_stages.py) — `java-owner`..`bluetooth` 8단계 DEX035 변환 및 무수정 클래스/메서드 전수 감사
- [`media_stages.py`](media_stages.py) — `HKMC_GPM`(`MediaPlaybackInfo`·`InputSource`) 및 `HKMC_DiPO`(`DipoService`·`CarPlayService`·`service/v`)의 `DanpungMediaPopup` 미디어 계기판 팝업 훅 결합
- [`dalvik_verify.py`](dalvik_verify.py) — 7개 최종 DEX의 AOSP `AccessCheck.cpp` 기반 접근 제어·호출 종류·미해결 참조 정적 검증기
- [`porter_stage.py`](porter_stage.py) · `porter/` — `NEMESIS 1.17.2` `porter` (`version=1.3` `engine=dex`, AGPL-3.0) 기반 `files/porter/` 지문 팩 생성·무오피코드 감사·`NEEV`/`AX1`/`NX4`/`CEEV` 4차종 `porter serve` 검증
- [`native_stages.py`](native_stages.py) — AA·CarPlay Core·iAP2의 ELF32 결과, 기능별 소스 명세, 링크 결과를 생성합니다.
