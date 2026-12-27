# CarPlay 오디오 네이티브 포팅과 코덱 의존성

### 개발 소스에서의 101번 PCM 공급

순정 V039 재생 작업자는 PCM 장치를 직접 열고 같은 출력 블록을 재시도한다. 단풍 [PCM 조각](../../src/kr-livepatch/audio-formats/pcm_write.S)은 무선 101번 안내음에서 256프레임 기간 4개와 시작 임계값 640프레임을 요청한다. 쓰기 단위는 종전의 스테레오 128프레임이다. 후보 핸들이 준비되지 않거나 협상값이 맞지 않으면 이를 닫고 첫 재생 전에 순정 형상을 한 번 연다. 100번 주 음악·통화와 102번 설정은 유지한다. 첫 실패 기록은 작업자에 보관하고 같은 블록의 장치 재시도 뒤에 속성을 게시한다.

이 변경은 짧은 공급 공백을 흡수할 여유를 준다. 지속적인 공급 부족이나 도착하지 않은 입력 음절을 복원하지는 않는다. 시작 임계값을 높여 생기는 지연과 갑작스러운 종료 직전의 꼬리 음절은 스피커 출력으로도 확인해야 한다.

## 1. 개요 및 5종 네이티브 라이브러리 처리 범위

`0.9.4-r3`에서 `libCarPlayAudio.so`의 무선 음악·음성 형식 협상 포터를 처음 도입한 뒤, `0.9.4-r5`에서 [Rust 어셈블리 포터](native-assembly-porter.md)(`bin/lp-native-porter`)가 다섯 네이티브 라이브러리를 모두 처리하도록 통합하고, `0.9.5-r3/r4`의 구조 매칭 확장과 `0.9.5-r5`의 CarPlay 내비 안내음 보강을 거쳤다. `0.9.6-r0`은 101번 안내음의 실제 PCM 쓰기 결과를 관측한다. 새 차종에서 순정 라이브러리의 주소가 달라졌어도 대상 함수의 구현과 호출 규약이 맞으면 같은 형식 협상·변환기·기능 코드를 옮길 수 있다.

오디오 형식 포터는 네 함수에서 적용 지점을 찾아 검증하며, 기존 RX 세그먼트 끝의 빈 공간이 부족하면 정렬된 새 RX 세그먼트를 만들고 분기를 다시 계산한다. 변환기 포터는 스텁 다섯 개의 심볼을 독립적으로 확인하고, `dlopen`과 `dlsym`은 동적 링커의 이름 및 PLT·GOT의 실제 연결로 검증해 각 분기를 현지 주소로 조립한다. 내장 코덱을 갖춘 검증된 원본(공식 4개 국내 V039 프로필 `neev`·`ax1`·`nx4`·`ceev` 모두 포함)은 `libCarPlayUtils.so`를 그대로 보존하며 별도 `libev6aac.so`를 포함하지 않는다. [어셈블리 포팅과 검증](native-assembly-porter.md)

| 라이브러리 | 설치 시 처리 |
|---|---|
| `libCarPlayAudio.so` | `carplay-audio-formats`가 네 함수·호출 대상·재배치·공간을 확인하고 조립된 형식 표를 적용한다. |
| `libCarPlayUtils.so`, `libopus.so` | 순정 내장 변환기(공식 4개 프로필 `neev`·`ax1`·`nx4`·`ceev` 포함, 바이트 보존 및 `libev6aac.so` 미포함) 또는 명시적으로 선택한 EV6 스텁을 대조한다. Opus는 차량의 실제 공급 파일에서 호출할 함수를 검사한다. |
| `libCarPlayCore.so`, `libiap2session.so`, `libautoreceiver_infobank.so` | 검증된 소스에서 빌드한 기능을 ELF 심볼·재배치·호출 문맥 기반 구조 매칭으로 검증해 주소 이동·재링크된 펌웨어에도 적용한다. 호출 규약이나 명령 구조 자체가 달라진 펌웨어는 새 명세를 검토해야 한다. |

순정 라이브러리와 코덱은 OEM이 제공한다. 오디오 형식 협상 변경의 출처는 상위 `upstream.carplay_audio_formats`다. 단풍은 설치 입력의 구조와 의존성을 검사하고 출력 파일을 만든다. NEMESIS가 이를 마운트하고 롤백한다. [기준 네이티브 원장](modifications/native-config-and-runtime.md) · [오디오 형식 어셈블리](../../src/kr-livepatch/audio-formats/formats.S) · [현재 Rust 구현](../../src/kr-livepatch/native/carplay_audio_formats.rs)

## 2. CarPlay 내비 안내음(`AltAudio 101`) 수신·유예 처리 (`0.9.5-r5`)

무선 CarPlay의 안내음은 독립된 alternate audio 스트림(101)으로 협상한다. 단풍은 V039의 무선 압축 오디오 제안을 유지하며, 사용자가 선택하는 안내음 설정은 없다. 주 오디오의 음악·통화·Siri와 유선 CarPlay에는 각각의 협상 규칙이 있다. [오디오 형식 조각](../../src/kr-livepatch/audio-formats/formats.S) · [Apple 차량 시스템의 오디오 정의](https://developer.apple.com/videos/play/wwdc2016/722/?time=480)

안내가 시작된 뒤 데이터를 일찍 받았어도 디코더가 알림을 놓치거나, 재생 중 현재 요청의 일부가 늦어 지터 버퍼 전체가 다시 채우기 상태로 들어가면 안내가 끊길 수 있다. V039에서 유선 LPCM과 무선 Opus는 같은 디코더 작업자에게 패킷 도착을 알린다. 단풍은 안내음 스트림의 생산자가 먼저 보낸 신호를 작업자가 확인할 수 있게 보존한다. 48 kHz 모노 Opus에서 직전 출력을 모두 제공했고 후속 패킷이 연속한 부분 부족은 한 번만 유예한다. 전체 블록 부족과 연속 부족은 순정 처리를 따른다. 숫자 진단(`navaudio`)에는 협상 형식, 재버퍼링, 한 번의 유예 및 대기 생략 횟수가 남으며 첫 버퍼 완료 시각과 스피커 출력 시각은 따로 측정한다. [W4a 안내음 처리](../../src/d-native/crates/d-carplay/src/nav_audio.rs) · [호출 지문](../../toolchain/native-recipes/carplay-core/recipe.json) · [관리 앱 `navaudio` 진단 확인](manager-operations.md)

### 101번 PCM 출력 쓰기 관측 (0.9.6-r0)

`[patch.4]`는 형식 협상 조각과 `pcm_write.S`를 같은 레시피로 검증한다. 포터는 재생 함수의 스택 프레임·스트림 유형·재시도 인덱스와 `pcm_write`의 실제 PLT 호출을 확인한다. 필요한 범위가 중복되거나 이미 적용한 조각의 일부만 남은 입력은 거절한다. 국내 V039 네 차종의 같은 순정 입력에서는 176바이트와 560바이트 조각을 기존 RX 구간 끝에 놓고, 프로그램 헤더에서 RW 메모리를 12바이트 확장한다. 포터를 다시 실행하면 같은 바이트가 나온다. [두 조각 명세](../../src/kr-livepatch/audio-formats/recipe.json) · [적용 검사](../../src/kr-livepatch/native/pcm_write.rs)

기본 기록을 꺼도 마지막 101번 오류는 `sys.danpung.navpcm`에 남는다. 공백으로 구분한 정수 10개의 순서는 `1 gen block first state second gap_us retry_us failures omitted`이다. `gen`은 DiPO 프로세스 안에서 각 101번 출력 작업자가 받은 세대이며 `block`은 0부터 시작한다. `first`와 `second`는 순정 쓰기의 부호 있는 반환값이다. `state=0`은 재시도 결과를 받기 전으로, 이때 `second=0`은 빈 자리를 채운 값이다. `state=1`과 `state=2`는 각각 같은 블록의 재시도 성공과 실패다. `gap_us`는 직전 성공과 이번 첫 실패 반환 직후 사이, `retry_us`는 첫 실패와 재시도 반환 직후 사이의 경과 마이크로초다. 이전 성공이 없거나 구간을 측정할 수 없거나 1초 이상이면 `-1`로 표기한다. 해당 V039의 실행 중 `-32`는 언더런 단서이며 일반 `-1`은 하위 장치 오류 여러 가지로 나올 수 있다.

정상 101번 쓰기에는 완료 시각을 얻는 순정 단조시계 호출 한 번이 추가된다. 정상 100·102번 스트림은 이전과 같은 PCM 인자·시도 횟수를 사용하며 추가 시간 조회가 없다. 각 작업자는 처음 16개 실패 블록을 속성에 기록한다. 그 뒤에는 메모리에서 마지막 블록과 누계를 유지하고 종료할 때 다시 게시한다. `failures`는 첫 쓰기에 실패한 블록 수이고 `omitted`는 즉시 게시 한도를 넘은 블록 수이며 둘 다 999999에서 멈춘다. 스피커에서 들린 시간과 실제 차종별 부하는 차량에서 확인한다. [PCM 조각](../../src/kr-livepatch/audio-formats/pcm_write.S) · [관리 앱 진단](manager-operations.md)

### 후속 개발본의 101번 장치 설정

현재 소스는 V039의 48 kHz 모노 안내음이 스테레오 PCM 장치를 256프레임 × 2기간, 기본 시작 임계값으로 여는 경우를 구분한다. 작업자 전용 설정 사본에 4기간과 시작 임계값 640프레임을 요청한다. 장치가 준비됐고 256 × 4와 실제 1,024프레임 용량이 모두 확인되어야 채택한다. 거부나 다른 협상 결과가 나오면 해당 핸들을 닫고 순정 설정으로 돌아간다. 재생 루프는 계속 256바이트의 모노 원음을 받아 같은 128프레임을 512바이트 스테레오로 쓴다. 따라서 지터 읽기의 부분 부족 판정도 유지된다.

순정 TinyALSA에서 기본 시작 임계값은 협상된 링의 절반이다. 3기간의 기본값은 384프레임으로, 48 kHz 장치에서 약 552프레임이 소모되는 11.490 ms 공백까지 버티기 어렵다. 시간에 따라 소모되는 합성 장치에서 4기간·640프레임 설정은 이 공백을 통과했고, 정상 속도로 공급한 경우 첫 소리는 8 ms 늦어졌다. 가상 장치 결과는 실제 드라이버 협상이나 스피커의 음질을 보증하지 않는다.

관측 및 장치 설정 조각은 776바이트다. 첫 실패와 같은 블록의 순정 재시도 사이에는 작업자 메모리에 숫자만 남긴다. 속성 서비스 호출은 재시도 뒤 또는 작업자가 정상 종료할 때 수행하므로, 재시도 전에 프로세스가 중단된 경우에는 0.9.6-r0에서의 중간 `state=0` 속성이 남지 않을 수 있다. 작업자 세대와 현재 세대를 비교한 다음 게시한다. [조각과 수치](../../src/kr-livepatch/audio-formats/recipe.json) · [실행 위치 검증](../../src/kr-livepatch/native/pcm_write.rs)

## 3. 새 차종의 입력을 검증하는 방법

1. 해당 펌웨어의 **순정** 시스템 파일로 외부 프로필을 생성한다. `vehicle_port.py check`에서 입력 22개의 크기와 지문을 대조한다. 기본 다섯 대상 전체를 검사하려면 AA 수신기·iAP2·CarPlay Core의 승인된 소스 빌드 결과도 준비한다. [준비할 입력과 재빌드 방법](native-assembly-porter.md)
2. Linux에서 아래 명령으로 다섯 대상의 레시피를 실행한다. 패키지에 넣는 ARM 프리빌트를 QEMU로 실행하고, 성공 시 복원 결과의 MD5·SHA-256을 해당 프로필에 기록한다. 동일 입력으로 다시 실행해 같은 출력을 확인할 수 있다.
3. 같은 순정 폴더를 `package_usb.py --stock`에 전달한다. 패키징할 때 다섯 네이티브 출력을 다시 만들고 각 프로필 지문과 대조한다. 실패한 바이너리는 해당 차종의 명세를 별도로 검토한다.

```sh
python3 -B tools/vehicle_port.py check --profile "$PROFILE" --stock "$STOCK"
python3 -B tools/vehicle_port.py qualify-native --profile "$PROFILE" --stock "$STOCK"
python3 -B tools/package_usb.py --profile "$PROFILE" --stock "$STOCK" --output "$OUTPUT"
```

위 변수는 각각 외부 프로필, 추출한 순정 시스템 디렉터리와 출력 디렉터리다. 오디오 포터는 이름으로 내보낸 네 함수에서 레지스터와 스택 사용, 형식 비교와 반환 분기, CoreFoundation 호출 대상 및 리터럴의 의미를 확인한다. 각 수정 위치가 하나로 결정될 때 해당 주소에 맞춰 조립한 무선 형식 조각을 배치한다. 기존 실행 세그먼트 끝에 176바이트 조각을 놓을 공간이 부족하면 파일 끝에 페이지 정렬된 실행 세그먼트를 추가하고 로더용 프로그램 헤더를 함께 옮긴다. 포터는 생성물을 한 번 더 읽어서 모든 호출 목적지와 조각 본문이 일치하는지 확인한다. 합성 이동과 여유 공간 소진은 호스트·펌웨어 재현 시험에 해당하며 실제 오디오 출력은 차량별로 확인한다. [프로필 도구](../../tools/vehicle_port.py) · [종단 간 회귀](../../tests/porting/test_carplay_audio_porter.py)

## 4. 다른 패키지와 같은 네이티브 대상을 변경하는 경우

`diag integrity`의 `out`은 목표 파일의 단풍 지문 검증 수다. `livepatch/table`에는 전체 체인의 입력·최종 출력 지문이 들어간다. 1.17.4에서는 `pkg/<id>/status`의 성공 행을, 1.18.0에서는 `pkg/<id>/entries`에 등록한 대상을 대조한다. 등록되어 있어도 실제 마운트나 지문이 다르면 성공으로 표시하지 않는다. 두 패키지가 같은 라이브러리를 변경하면 `shared`가 증가한다. 이때 실제 출력과 표의 최종 지문이 같으면 `chain_only`가 증가하고 단풍 단독 판정은 `unavailable`이 된다. 두 지문이 다르면 `mismatch`다. 단독이어도 프로필이 승인하지 않은 오디오 출력은 `out`에 더하지 않는다. 서로 다른 경로에 적용된 패키지는 각각의 승인 지문으로 확인한다. [무결성 구현](../../src/d-native/crates/d-core/src/ctl/livepatch/integrity.rs) · [공동 적용 회귀](../../tests/core/test_native_integrity.py)

## 5. 설치 결과와 일반 로그 OFF에서 확인할 수 있는 장애

설치기는 차량의 라이브러리 검색 순서대로 첫 공급 파일을 검사한다. 국내 V039 내장 변환기 5개와 AAC 함수 6개, `libopus.so`의 인코더·디코더 함수 7개를 확인한다. 공식 4개 프로필(`neev`·`ax1`·`nx4`·`ceev`)처럼 변환기가 이미 내장된 프로필은 `libCarPlayUtils.so` 파일을 그대로 내보내며 `libev6aac.so`를 포함하지 않는다. 공급 파일 확인 뒤의 실제 인코딩·디코딩과 통화 마이크는 정차·주행 시험으로 확인한다. [설치 검사](../../packaging/runtime/scripts/pre.sh) · [ELF 판정](../../src/kr-livepatch/native/ev6_codec.rs)

외부 프로필에서 `qualify-native`를 실행하면 순정 내장 변환기를 먼저 확인한다. 내장 변환기를 인식할 수 없으면 EV6 스텁과 FDK·Opus 공급자를 검사하고, 다섯 대상이 모두 통과한 경우 프로필에 `"native_codec_adapter": "ev6aac"`를 기록한다. 이 값을 미리 지정한 프로필도 똑같이 검사한다. `--stock`에는 추출한 `system` 폴더를 전달한다. 이 폴더의 `lib`, 그리고 펌웨어에 있는 경우 `system/vendor/lib` 또는 인접한 `vendor/lib`에 실제 코덱을 준비한다. 패키징 시 ARM 도구가 다섯 변환기 함수를 이름별로 찾고 Thumb 본문, 원래 호출하는 PLT 심볼과 리터럴이 가리키는 문자열·객체를 검증한다. 각 조각의 `B.W`와 `BLX`를 실제 공통 진입점, `dlopen`, `dlsym` 주소에 맞춰 다시 인코딩하며 출력에 재적용해 멱등성을 확인한다. 설치 시에는 같은 함수를 다시 확인하고 `libstagefright_soft_aacdec.so` 또는 `libbt-codec_aac_dec.so`에서 FDK 함수 6개, `libopus.so`에서 Opus 함수 7개를 확인한다. 빠진 공급자·미검증 스텁·다른 패키지의 helper가 있으면 설치를 중지한다. [포팅 코드](../../tools/ev6_codec.py) · [어셈블리 조각](../../src/ev6aac/converter.S) · [다섯 함수 레시피](../../src/ev6aac/recipe.json)

선택한 프로필의 패키지만 `/system/lib/libev6aac.so`를 추가한다. 이 라이브러리는 차량의 AAC·Opus 구현에 입출력을 연결한다. 어댑터와 포터 조각은 Linux에서 `python3 -I -B toolchain/native-features/build_ev6aac.py --verify`로 재조립해 비교할 수 있다. **실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`)에서만 수행했으며(현행 `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기), 캐스퍼(`AX1`)·투싼 하이브리드(`NX4`)·아이오닉 6(`CEEV`)·구형 EV6 스텁 타깃 및 그 외 모든 차종은 수준 ①·② 설치 지원 단계**이므로 해당 차량의 순정 입력과 코덱으로 먼저 검증하고 설치 후 정차 상태에서 음악 재생, 마이크, 통화 입출력을 확인한다. [어댑터 소스](../../src/ev6aac/ev6aac.rs) · [독립 재빌드](../../toolchain/native-features/build_ev6aac.py)

| 코드 | 의미 |
|---|---|
| `0` | 해당 공급자가 정적 검사를 통과했다. |
| `20 / 21` | 파일 읽기 실패 / 지원 ELF·ABI 또는 로더 정보 불일치 |
| `22 / 23` | 필수 함수 정의 누락 / 검증된 변환기 본문과 불일치 |
| `24 / 25` | 공급 파일 없음 / 검사기 준비 또는 실행 오류 |

설치 결과는 `/data/nemesis/danpung-native/install`에 기록한다. 설치 이후에는 관리 진단의 `native.install`에서 확인한다. `dp-native-health`는 일반 로그 설정과 독립적으로 알려진 JNI·로더 오류의 **구성요소와 사유**를 저장한다. iAP2 외부 AP 인계에서는 호출 전 `pending`, 거절·연결 누락·어댑터 오류 시 `fault`를 남긴다. 이후 호출에서 이전 기록이 남아 있으면 `interrupted`로 보존한다. 중단 표식만으로 프로세스 종료 원인을 확정할 수 없다. 관리 진단에는 식별자·주소·원문 오류를 내보내지 않는다. [장애 분류기](../../packaging/runtime/dp-manager/native-health.sh) · [호출 전후 기록](../../src/kr-usbwifi-existing/kr/danpung/usbexisting/IapNativeHealth.java)

첫 설치가 거절되면 설치 화면 오류와 `install` 파일을 확인한다. 예를 들어 `v1 0 24`는 변환기 검사를 통과했지만 Opus 공급 파일을 찾지 못했다는 뜻이다. `native.last.iap2.jni=current …`는 이번 부팅에 iAP2의 JNI 오류가 관측됐다는 뜻이고, `previous`는 이전 부팅의 기록이다. 관리 앱의 `diag health`에는 `service.native` 상태도 표시한다. NEMESIS는 중단된 감시 서비스를 재기동하지만 연속 실패 횟수에 제한이 있다. 수집기 정지 중 버퍼에서 사라진 오류나 프로세스를 식별할 단서가 없는 로그는 복원할 수 없다. [설치 및 장애 회귀](../../tests/core/test_native_health.py)
