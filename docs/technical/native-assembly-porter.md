# 차량용 네이티브 지문 포터와 ARM 어셈블리 조각

NEEV V039·V040 시험본은 두 AA 수신기의 입력 지문을 구별하고 동일한 CarPlay Core 출력을 복원합니다. [기준 입력과 출력](modifications/native-config-and-runtime.md)

## 1. 현행 `0.9.7-r3` 통합 설치본과 5종 네이티브 구조 포터

`0.9.4-r5`에서 도입되어 `0.9.5-r3/r4` 구조 매칭을 거쳐 현행 `0.9.7-r3`(`package-version=0.9.7.3`)에 통합된 설치본은 다섯 시스템 라이브러리에 각각 `engine=exec`, `tool=bin/lp-native-porter`, `args=fragment <기능>`를 적용한다. USB 안의 `packages/danpung.zip`을 열면 `files/native-porter/<기능>/`에 소스·설치 지문·조립 산출물이 들어 있으며, 별도 네이티브 `.lpd`를 준비하지 않는다. 관리 앱 7개는 Universal에서 `engine=dex` 지문 포터로, Fast 후보에서 `engine=exec` 델타로 적용한다.

| 대상 | 기능 ID | `0.9.5-r5` 구조 매칭 및 입력 인정 조건 |
|---|---|---|
| AA 수신기 (`libautoreceiver_infobank.so`) | `aa-receiver` | 주소 0에 링크한 전송 조각과 상위 길안내 헬퍼 외부 참조표를 결합한다. 순정 ELF에서 명명된 함수·PLT·메모리 영역, 버전 요청 내부 호출 목적지, 길안내 문자열 복사·해제 ABI 지문을 구조 검증해 배치한다(동일 순정을 공유하는 `NEEV`·`AX1`·`NX4`와 재링크된 국내 아이오닉 6 `CEEV` 모두 지원; 대상 바깥의 컴파일러 주석 차이는 보존한다). |
| iAP2 (`libiap2session.so`) | `iap2-session` | 테마 세션·차선 값 처리·TLV 경계 검사를 포함한 모듈에 대해 명명된 함수·메시지 테이블·핸들러·재배치를 구조 검증하고 기기별 상대 주소표를 채워 재검증한다. |
| CarPlay Core (`libCarPlayCore.so`) | `carplay-core` | `libDCarPlay.so`에 연결하는 Micro-ABI v2 트램펄린을 링크하고 ELF 심볼·재배치 표와 호출 지점의 주변 명령·스택 사용이 유일하게 일치하는지 검증해 상대 주소표를 채운다. |
| CarPlay Audio (`libCarPlayAudio.so`) | `carplay-audio-formats` | 순정 형식 함수와 재생 작업자의 구조를 확인해 무선 형식 협상 조각과 101번 출력 관측 조각을 함께 적용한다. |
| CarPlay Utils (`libCarPlayUtils.so`) | `carplay-utils-converter` | 검증된 내장 변환기(공식 4개 프로필 `NEEV`·`AX1`·`NX4`·`CEEV` 포함)는 입력 바이트를 그대로 보존한다. 확인된 변환기 스텁과 FDK·Opus 공급자를 갖춘 프로필에서만 별도의 `libev6aac.so` 및 AAC 조각을 적용한다. |

### 1.1 라이브러리별 구조 검사 메커니즘

- **AA 수신기 (`aa-receiver`)와 국내 아이오닉 6(`CEEV`) 재링크 대응:** AA 수신기 포터는 주소 0에 링크한 전송 조각과 상위 길안내 헬퍼의 외부 참조표를 결합하고, 순정 ELF에서 명명된 함수·PLT·메모리 영역을 찾아 구한 주소 차이로 조각을 배치한다. 국내 `CEEV` V039 순정(`dbfe7bd2` → 출력 `5a88dd95`)은 국내 `NEEV`·`AX1`·`NX4`(`48ee793a` → 출력 `86b3c2e1`)와 내부 함수 배치가 다르다. 버전 요청에서는 내부 호출 목적지 함수가 활성 상태와 채널을 읽고 인자를 복원한 뒤 `MessageRouter::queueOutgoingUnencrypted`로 분기하는지 검증하며, 길안내 문자열은 `NavigationStatusEndpoint::handleNavigationNextTurnEvent` 안에서 복사·해제 호출을 각각 한 곳씩 찾는다. 인라인 구현과 여러 함수로 나뉜 구현 모두 본문에서 변위만 지운 지문을 검사하고 지운 각 분기가 실제 할당·복사·해제 대상에 도달하는지 추적한다. 호출·문맥이 유일하게 일치한 경우에만 조각을 조립하며, 다른 함수를 가리키거나 후보가 중복되면 출력 파일을 보존하고 코드 `2`를 반환한다. 기존 세 차종(`NEEV`·`AX1`·`NX4`)의 네이티브 출력 지문은 그대로 유지된다. [AA 매칭 명세](../../toolchain/native-recipes/aa-receiver/recipe.json) · [문자열 ABI 지문](../../toolchain/native-recipes/aa-receiver/helper-abi.json) · [Rust 구현](../../src/kr-livepatch/native-porter/src/aa_receiver.rs) · [CEEV 적용 조건](../../profiles/hyundai/ceev/kor/260902/profile.json) · [호출·거부 회귀](../../tests/porting/test_structural_aa.py)
- **CarPlay Core (`carplay-core`) 및 iAP2 (`iap2-session`):** CarPlay Core는 ELF의 심볼과 재배치 표에서 공조·테마·화면 유예 모듈이 호출할 함수와 데이터 주소를 구하며, 각 호출 위치는 주변 명령과 스택 사용이 일치하는 곳 한 군데여야 한다. iAP2는 명명된 함수와 메시지 테이블에서 대상 필드 및 핸들러를 확인한다. 두 포터 모두 기기별 주소로 모듈의 상대 주소표를 채우고 설치된 파일을 다시 읽어 분기·주소표·페이로드를 검증한다. [Core 매칭 명세](../../toolchain/native-recipes/carplay-core/recipe.json) · [iAP2 매칭 명세](../../toolchain/native-recipes/iap2-session/recipe.json) · [Rust 구현](../../src/kr-livepatch/native-porter/src/cp_projection.rs)
- **CarPlay Audio와 Utils.** Audio 포터는 순정 형식 협상 조각(176 B)과 101번 PCM 쓰기 관측 조각(560 B)을 조립한다. 작업자 함수, 원래 쓰기 대상, 코드·데이터 공간을 검사한다. Utils 포터는 실제 코드 공급자와 변환기 스텁을 확인한 프로필에 선택형 AAC를 연결한다. [오디오 포터](../../src/kr-livepatch/native/carplay_audio_formats.rs) · [두 조각 명세](../../src/kr-livepatch/audio-formats/recipe.json) · [변환기 포터](../../src/kr-livepatch/native/ev6_codec.rs)

공식 4개 V039 프로필(`NEEV`·`AX1`·`NX4`·`CEEV`, 네이티브 5종 ARM 출력 20건)은 위 구조 매칭 게이트를 모두 통과한다. 다만 호출 규약이나 명령 의미 자체가 달라진 신규 펌웨어는 해당 차종에 맞게 소스 단계와 명세를 다시 검토해야 하며, 작은 독립 조각의 위치 검색 시험이나 특정 차종의 통과를 미확인 펌웨어의 검증으로 대치하지 않는다. **실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`)에서만 수행했으며(당시 `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기), 현대 캐스퍼(`AX1`)·투싼 하이브리드(`NX4`)·아이오닉 6(`CEEV`)·구형 EV6 및 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계로 실차 테스트가 필요하다.**

### 1.2 상위 소스 구성요소, 비공개 플랜 및 재빌드 절차

AA의 상위 5,546 B TBT 코드는 고정된 Open-HMG 독립 컴파일 구성요소를 사용한다. 이 구성요소에 단풍의 `utf8_prefix.S`와 `transport.S`를 결합하며, 새로운 단풍 전체를 이전 LPD에서 추출하지 않는다. [상위 소스 및 고정 리비전](https://github.com/Open-HMG/hmgapi-wireless-cp-aa/tree/23c564fb09d9951d2c81e1fe599bf1cd058918fb) · [AA 전송 어셈블리](../../src/kr-aanav/transport.S) · [원본 소스 재빌드](../../toolchain/chain/native_stages.py)

세 완성 기능(`aa-receiver`·`iap2-session`·`carplay-core`)의 링크 산출물은 비공개 볼트 `withheld/r5-native-source-plans/`에 둔다. 링크 산출물이 있는 디렉터리를 `DANPUNG_NATIVE_PLANS`로 지정할 수 있다. 공개 저장소의 허용 지문과 맞아야 조립할 수 있다. 새 차종에서는 실제 순정 폴더로 `tools/vehicle_port.py qualify-native --profile "$PROFILE" --stock "$STOCK"`를 실행하고, 다섯 개가 전부 통과했을 때 해당 차종의 출력 지문 및 조건부 AAC 선택을 기록한다. [전체 ZIP ARM 검증](../../tools/verify_native_assembly_package.py) · [CarPlay 오디오 어셈블리](../../src/kr-livepatch/audio-formats/formats.S)

순정 `system`과 승인된 상위 원본 레시피에서 세 완성 기능을 다시 조립하려면 빈 비공개 출력 경로를 지정한다. 다음 두 번째 명령은 오디오 `formats.S`와 `pcm_write.S`를 각각 조립하여 설치용 두 조각과 대조한다. [원본 소스 빌더](../../tools/build_native_release_sources.py) · [오디오 재조립](../../tools/native_audio_formats.py)

```sh
python3 -I -B tools/build_native_release_sources.py --stock "$STOCK" --upstream-aa-recipe "$RECIPE" --output "$PRIVATE_OUTPUT"
python3 -I -B tools/native_audio_formats.py
export DANPUNG_NATIVE_PLANS="$PRIVATE_OUTPUT"
```

---

## 2. 독립된 동일 길이 조각 (`--native-fragment`)

단풍의 독립 네이티브 포터 `lp-native-porter`는 **.so 전체 MD5가 바뀌어도 대상 SONAME과 지역 코드 지문이 일치하면 그 위치에 `.S` 조각을 적용**한다. NEMESIS 1.17.2의 `engine=exec`가 현재 체인의 입력 파일을 넘기고, Rust 실행기는 별도의 출력 파일을 만든다. NEMESIS의 DEX 포터는 기존대로 smali를 처리한다. [Rust 실행기](../../src/kr-livepatch/native-porter/src/main.rs) · [ELF 검사](../../src/kr-livepatch/native-porter/src/fragment_elf.rs)

### 2.1 실제 설치 팩을 열어 보면

USB ZIP의 `NEMESIS.data`에 적힌 **`packages/*.zip`을 한 번 더 연다.** 안에 `bin/lp-native-porter`와 `files/native-porter/<기능 ID>/`가 있다. 각 기능 폴더에 사람이 읽을 `.S`, 지역 지문·슬롯의 `recipe.json`, 실행기가 읽는 `fragment.fp`가 들어 있다. `fragment.fp`에 적용 전후의 코드 창 SHA-256, 정렬, 창 길이, 창 안의 조각 위치, PC에서 조립한 바이트가 기록된다. 실행기에는 허용한 SONAME·기능 ID·팩 해시를 각인한다. **폰이나 차량에서 어셈블러를 실행할 필요가 없다.**

차량에서는 ARMv7 ELF와 로더의 SONAME을 확인한 뒤 실행 가능한 `.text`에서 정확히 일치하는 창을 찾는다. 대상 명령의 파일 내 주소가 바뀌거나 다른 코드·데이터가 추가돼도 창이 일치하면 적용한다. 이미 적용된 유일한 창은 그대로 통과한다. 창이 없거나 두 곳 이상이거나 여러 슬롯의 상태가 섞였거나 대상이 동적 재배치와 겹치면 실패한다. 실패한 경우 기존 입력과 출력은 보존한다. **창 내부의 명령 인코딩 자체가 달라지는 재컴파일은 새 지문 검토 대상이다.** ELF 섹션 표가 있는 ARM32 EABI5, 기존 공간과 같은 길이이며 외부 재배치가 없는 조각을 지원한다.

### 2.2 독립 조각 USB 만들기

다음 명령은 등록된 두 기능의 지문과 소스를 포함하는 독립 USB를 만든다. 완성 `.so` 델타나 차량별 전체 파일 지문은 필요하지 않다. 저장소의 검증된 `fragments.json`과 ARM 템플릿을 사용하므로 USB를 조립할 때는 GNU assembler도 필요하지 않다.

```sh
python3 -I -B tools/package_usb.py \
  --native-fragment aa-version-priority \
  --native-fragment iap2-lane-value \
  --output build/native-fragment-usb
```

기능을 하나만 배포하려면 해당 옵션만 지정한다. 기본 설치 대상은 4개 공식 한국형 V039 프로필(`neev_kr`, `ax1_kr`, `nx4_kr`, `ceev_kr`)의 `14`개 선택자다. 다른 한국형 프로필은 `--profile <profile.json>`으로 모델과 펌웨어 선택자를 지정한다. NEMESIS의 차량 선택자와 포터의 코드 지문은 별개다. 기본 빌드는 단풍 본체의 릴리스 번호를 따른다. 현재는 표시 `0.9.7-r3`, NEMESIS `0.9.7.3`이다.

이 독립 팩은 선택한 조각만 설치한다. 기존 `0.9.4-r4` 통합 ZIP(승인된 동반 LPD 사용)뿐 아니라 현행 `0.9.7-r3` 통합 설치본(`bin/lp-native-porter`, 구조 매칭, `.lpd` 0개)도 동일하게 두 라이브러리의 전체 기능(`aa-receiver`, `iap2-session`)을 포함하며 엄격한 구조·지문 검사를 수행한다. 같은 대상에 독립 조각 팩을 먼저 적용하면 그 출력을 통합 설치본이 순정 입력으로 인정하지 않고 거부할 수 있다. 이미 `0.9.4-r4` 또는 `0.9.4-r5` 이후 통합 설치본을 사용하는 차량에서 기존 두 기능을 쓰기 위해 이 팩을 추가 설치할 필요는 없다.

### 2.3 다른 라이브러리의 기능 추가

1. 기능 디렉터리에 검토한 `.S`를 놓고 기준 ELF에서 대상 명령과 주변 구간을 확인한다. 아래 생성기의 `--window-start`는 **개발자가 기준 파일에서 한 번 지정하는 파일 오프셋**이다. 배포하는 지역 지문에는 이 절대 위치가 없다. 도구가 적용 전후 SHA-256과 조립된 조각의 지문을 계산하고, 기준 파일에서 유일한 위치에 실제로 의도한 바이트만 바뀌는지 대조한 다음 같은 디렉터리에 `recipe.json`을 생성한다.

```sh
python3 -I -B tools/native_recipe_fingerprint.py \
  --reference "$REFERENCE_SO" --source "$FEATURE_DIR/value.S" \
  --window-start "$REFERENCE_FILE_OFFSET" --window-size "$WINDOW_BYTES" \
  --slot-offset "$OFFSET_IN_WINDOW" --alignment 2
```

2. [카탈로그](../../toolchain/native-recipes/catalog.json)에 고유한 `id`, 상대 `recipe` 경로, 생성기가 출력한 `recipe_sha256`와 `sources`, 그리고 `extension`의 `stop`에 실제 중지 대상 프로세스를 등록한다. 새 독립 기능에는 `variants`나 순정 파일 전체 해시가 필요 없다. 여러 슬롯이 한 기능이라면 같은 `recipe.json`의 `slots`에 넣는다.
3. Linux의 GNU ARM assembler로 아래 명령을 실행한다. `compile-fragments`는 등록한 소스로 [fragments.json](../../toolchain/native-recipes/fragments.json)을 만들고 `check-fragments`는 재조립해 같은지 확인한다. 그다음 `--native-fragment <기능 ID>`로 USB를 만든다.
4. 단풍 통합 패키지의 **새 대상**으로 연결하려면 해당 차종 프로필에 `"native_extensions": [{"feature": "<기능 ID>"}]`를 추가한다. 패키저가 별도 `[patch.N]`에 `tool=bin/lp-native-porter`와 `args=fragment <기능 ID>`를 기록한다. 같은 SONAME에 대한 기존 복합 패치를 이 방법으로 축소하지 않는다.

```sh
python3 -I -B tools/package_native_asm.py compile-fragments
python3 -I -B tools/package_native_asm.py check-fragments
```

[지문 생성기](../../tools/native_recipe_fingerprint.py) · [독립 USB 조립기](../../tools/package_native_fragments.py) · [독립 ARM 실행기 빌더](../../tools/build-native-porter.py) · [설치 팩 회귀](../../tests/porting/test_native_fragment_package.py)

---

## 3. 참고: 구형 `0.9.4-r4` 이식 범위 및 동반 LPD 복원 경로

### 3.1 `0.9.4-r4` 독립 팩에 사용한 작은 레시피

| 라이브러리 | 조각의 역할 | 소스와 명세 |
|---|---|---|
| `libautoreceiver_infobank.so` | 기존 AA 버전 요청의 전송 우선순위 설정 | [priority.S](../../toolchain/native-recipes/aa-version-priority/priority.S) · [recipe.json](../../toolchain/native-recipes/aa-version-priority/recipe.json) |
| `libiap2session.so` | 차선 안내 원문을 기존 TLV 검사·처리 경로에 넘기는 분기에서 레지스터 값을 준비 | [lane-value.S](../../toolchain/native-recipes/iap2-lane-value/lane-value.S) · [recipe.json](../../toolchain/native-recipes/iap2-lane-value/recipe.json) |

두 명세의 `offset`은 **일치한 창 안에서의 위치**다. 순정 코드와 조립 후 코드의 창 SHA-256, ELF SONAME, 정렬, 창과 조각 길이로 매칭한다. 한 기능에 여러 슬롯을 등록할 수 있다. 현재 조각은 기존 공간과 길이가 같고 외부 재배치가 없어야 한다. 더 큰 실행 영역을 추가하거나 외부 함수 주소를 다시 연결하는 레시피는 1절의 구조 포터로 별도 지원한다.

### 3.2 `0.9.4-r4` 당시 네 라이브러리의 이식 범위

| `0.9.4-r4` 대상 | `0.9.4-r4` 당시 다른 전체 지문에 적용할 수 있었던 범위 | 통합 설치본에 남아 있는 변경 |
|---|---|---|
| AA 수신기 (`libautoreceiver_infobank.so`) | 독립 포터로 버전 요청의 송신 우선순위 2바이트 | 길안내 원문 전송, CarControl, 유선 문자 처리까지 포함한 완성 파일은 기준 순정 대비 24,800 B 커진다. |
| iAP2 세션 (`libiap2session.so`) | 독립 포터로 차선 안내 값을 처리하는 명령 2바이트 | 테마 세션, 차선 메시지의 경계 검사와 전달까지 포함한 완성 파일은 9,476 B 커진다. |
| CarPlay Core (`libCarPlayCore.so`) | 독립 포터에 등록한 기능 없음 | 공조·테마 코드와 화면 선언 데이터, 세션 처리가 함께 바뀌며 완성 파일은 67,680 B 커진다. |
| CarPlay Audio (`libCarPlayAudio.so`) | `carplay-audio-formats` | 순정 형식 함수와 재생 작업자의 구조를 확인해 무선 형식 협상 조각과 101번 출력 관측 조각을 함께 적용한다. |

위 표는 `0.9.4-r4`의 LPD 배포 이력이다. `0.9.4-r5`부터 네이티브 5종을 어셈블리 포터로 이전했다. `0.9.6-r0` 국내 V039 후보의 CarPlay Core는 177,760 B(+48,808 B), iAP2는 223,792 B(+9,540 B)다. [파일별 변경 원장](modifications/native-config-and-runtime.md) · [오디오 포팅 조건](native-audio-porter.md)

### 3.3 구형 `0.9.4-r4` 통합 설치본의 동반 LPD 복원 경로

1. **PC에서 후보 검토.** 새 펌웨어에서는 변경할 기능의 순정 ELF, 의존 함수와 호출 규약을 확인한다. 로컬 `.S`를 조립해 GNU object의 `.text`를 읽고, 대상 ELF에서 창 하나가 일치하는지와 동적 재배치가 슬롯을 덮는지 검사한다. 잘못된 SONAME, 중복된 창, 미해결 심볼, 겹치는 슬롯, 부분적으로 이미 적용된 입력은 거절한다.
2. **정식 대상 등록.** [카탈로그](../../toolchain/native-recipes/catalog.json)에 검토한 명세와 소스 및 차종별 순정·기능·전체 출력 지문을 등록한다. 새 라이브러리를 추가하는 프로필은 `native_extensions`에서 승인된 기능 ID와 실제 순정 SHA-256을 선택한다. 대상 이름과 정지할 프로세스는 저장소의 승인 정보에서 가져온다. 새 대상을 위해 Rust 매처에 라이브러리 이름이나 차량별 주소를 넣을 필요가 없다.
3. **USB 조립.** 패키지는 한 라이브러리에 필요한 기존 변경을 함께 싣고 **조각 자리만 0으로 비운 동반 LPD**를 사용한다. 조립된 조각 바이트, 매칭 조건, 중간·최종 지문은 패키지의 ARM 실행기에 각인한다. 이 단계에서 다른 필수 기능을 빠뜨린 채 두 바이트만 바른 파일을 차량에 제공하지 않는다.
4. **차량에서 실제 적용.** NEMESIS가 기존 `bin/lp-danpung`을 호출한다. Rust 실행기가 차량의 입력 지문에 해당하는 동반 델타를 복원한 뒤, 같은 실행기 안의 매처가 중간 ELF의 유일한 RX `.text` 창을 찾아 조각을 채운다. Rust는 모든 슬롯의 범위·중복·적용 후 창 지문을 먼저 검사한다. 전체 출력 지문까지 일치해야 NEMESIS 출력 파일을 기록한다.

### 3.4 구형 `0.9.4-r4` 통합 설치본 재현 및 실행기 역할 분리

Linux에서 다음 명령을 실행한다. `STOCK`은 해당 차량에서 추출한 순정 `system` 폴더다. 여러 승인 지문을 검증할 때는 `--stock`을 반복한다. 후보 감사 결과만으로 차종이 승인 목록에 추가되지는 않는다.

```sh
python3 -B tools/package_native_asm.py audit --stock "$STOCK"
python3 -B tools/package_native_asm.py check --stock "$STOCK"
python3 -B tools/package_native_asm.py verify-package --stock "$STOCK" --package "$INSTALL_ZIP"
```

호스트 쪽 Python은 명세·어셈블러 호출·승인 지문·패키지를 관리한다. 차량용 `bin/lp-danpung`(`0.9.4-r4` 호환 경로 및 현행 `cfg featurexml`·`audit-audio`·수동 `storage-tree` 담당)과 현행 네이티브 5종 어셈블리 포터 `bin/lp-native-porter`(ELF 구조 매칭 및 조각 적용 담당) 모두 전체를 Rust로 작성한 정적 ARMv7 Linux musl 실행기이며, `0.9.4-r5` 이후 두 실행기의 역할이 명확히 분리되어 있다. ELF 조각 매처에는 `unsafe`를 금지했다. 디렉터리 파일 기술자·파일시스템 용량 등 운영체제 API를 사용하는 저장공간 모듈에는 범위를 한정한 libc 호출이 있다. [Rust 실행 진입점](../../src/kr-livepatch/rust/src/main.rs) · [잠긴 빌드 의존성](../../src/kr-livepatch/rust/Cargo.lock) · [조립 및 검증 도구](../../tools/package_native_asm.py) · [실행기 빌더](../../tools/build-lp-danpung.py) · [Rust 안전성 회귀](../../tests/porting/assembly_safety.rs)
