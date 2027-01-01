# CarPlay 차량 앱 · IONIQ 5 테크 데모

관리 앱의 **CarPlay → 차량 앱 · 아이오닉 5 테크 데모**를 켜고 와이드 전체 화면에서 무선 CarPlay를 다시 연결한다. 기본값은 꺼짐이다. iPhone에서 **차량(Vehicle) → 단풍 · IONIQ 5** 섹션을 확인한다. 차량 앱의 이름과 구성은 iOS에 따라 달라질 수 있다.

단풍은 차량 앱이 그릴 항목과 이미지를 제공한다. iPhone은 이 자료를 받아 그림의 크기, 위치와 갱신 주기를 정한다. CarPlay 홈에 별도 아이콘을 등록하지 않는다. iPhone의 차량 앱이 그림을 크게 배치하거나 연속 교체하는지는 실차에서 확인해야 한다. **3D 보기**는 헤드유닛의 화면으로 이동하는 별도 버튼이다.

## 정차 시험

1. 공조와 테마가 동작하는 무선 전체 화면 S2에서 제조사 섹션과 **테크데모입니다.** 문구를 확인한다. 순정 분할·유선·일반 화면과 S1에서는 데모 구성을 보내지 않는다.
2. P단과 0 km/h에서 **다음 각도**를 눌러 그림과 각도 번호가 바뀌는지 확인한다. **처음 각도**는 앞쪽 사선으로 돌아간다. 동작 중 버튼을 다시 누르면 남은 회전을 취소한다.
3. **한 바퀴**는 최초 각도를 기준으로 16장을 차례로 요청한다. 매번 새 P단·차속 응답을 확인하며, 응답 지연·판정 불가·세션 종료 시 회전을 중단한다. 차량의 시트, 공조나 주행 설정에는 명령을 보내지 않는다.
4. **차량 · Live**에는 수신된 외기 온도·배터리 잔량·남은 거리를 표시한다. 세 항목 모두 없으면 확인 가능한 음량을 사용한다. 데이터가 없을 때는 표본값을 보내지 않는다.
5. 기호가 자동차 기본 모양에 머물면 표시 문제와 전송 문제를 구분한다. 단풍 기록에서 `VS demo catalogue S2`는 데모 설정이 선택됐다는 뜻이다. `VS demo image archive bytes=`는 이미지 묶음 요청에 응답을 구성했다는 뜻이다. 두 기록 모두 실제 그림 표시를 증명하지 않는다. 같은 세션에서 기호 구독과 이미지 요청이 없으면 각도 제어를 보류한다. 끈 뒤 다시 연결하면 기존 S2 구성을 사용한다.

## 헤드유닛에서 3D 보기

**3D 보기 · 3D View**는 iPhone의 이미지 구독과 독립적으로 사용할 수 있다. P단에서 정차한 뒤 차량 앱에서 버튼을 한 번 누른다. 각도 회전이 끝난 상태에서 시도한다. 단풍의 [별도 화면](../../toolchain/manager/app/src/vehicle/kr/danpung/manager/VehicleDemoActivity.java)에서 손가락으로 차체를 좌우로 돌리거나 **한 바퀴**, **처음 각도**를 누를 수 있다. 한 바퀴는 약 4초 후 멈춘다. **닫고 CarPlay로** 또는 뒤로 가기로 이 화면을 닫는다. Android가 직전 화면을 복원하며 단풍은 CarPlay를 강제로 다시 실행하거나 다른 앱을 덮지 않는다.

- 차량 앱에서 이 버튼의 단독 쓰기 요청(1356)이 오고 동일 채널에 응답을 보낸 경우에만 동작한다. 자동 실행이나 자동 재시도는 없다. 5초 이내 반복 요청은 열지 않는다. 화면·세션이 바뀌었거나 통화·카메라 등 보호 상태이면 전환하지 않는다.
- 관리 앱은 요청을 보낸 DiPO 패키지와 UID, 차량의 무선 S2 연결, 1920×720, P단과 0 km/h를 다시 확인한다. `demo-guard`는 화면이 활성화된 동안만 약 750ms 간격으로 읽는다. 세션 변경, 주차 조건 해제, 응답 만료 또는 포커스 상실 시 닫는다. 확인 과정에서 차량 설정을 쓰지 않는다.
- [GL 뷰](../../toolchain/manager/app/src/vehicle/kr/danpung/manager/IoniqView.java)는 관리 앱 내부의 2022 아이오닉 5 GLB를 OpenGL ES 2.0으로 직접 렌더링한다. 기기에서 렌더링이 불가능하면 뷰를 종료한다. 이 경로는 Android 전체 화면 전환이다. Apple의 Punch-through 지원 여부와 별개다.

r2에서 [데모 화면](../../toolchain/manager/app/src/vehicle/kr/danpung/manager/VehicleDemoActivity.java)을 닫으면 주차 허용 상태를 폐기하고 화면 갱신을 취소한다. 일부 펌웨어에서 `Activity.finish()`가 권한 오류로 종료되므로 전용 태스크의 루트일 때만 뒤로 보낸다. 시스템에서 이동을 거부하면 모델을 숨기고 **닫기**를 다시 누를 수 있게 한다. 다른 화면이 포커스를 얻은 동안에는 그 화면을 방해하지 않는다. 기존 관리 앱에 추가 권한은 필요하지 않다.

## Punch-through 관련 단서 확인

[Apple의 차량 설정 설명](https://developer.apple.com/videos/play/wwdc2024/10111/?time=1320)에는 제조사 설정 목록, iPhone에 설치된 제조사 앱으로 가는 링크, 차량이 직접 그리는 Punch-through 화면이 각각 등장한다. 이 진단은 차량 상태 채널에 들어오는 설정 요청을 관찰한다. 관측한 신호를 근거로 앱을 실행하거나 화면 전환을 요청하지 않는다. 임의의 URL·HTML·WebGL을 실행하는 경로도 추가하지 않았다.

정차 중 기록을 켜고 데모에 들어가 **다음 각도**를 누른 뒤 USB 기록에서 `cpvehicle v=1`을 찾는다. `lane`은 일반(0)·우선(1) 채널이다. 같은 세션의 같은 채널에서 중복된 관측은 생략하므로 줄 수는 요청 횟수와 다를 수 있다.

| ev | 확인할 수 있는 사실 |
|---|---|
| 1 | iPhone에서 구성을 요청했다. |
| 2 | 이미지 기호를 구독했다. |
| 3 | 이미지 묶음을 요청해 응답을 구성했다. |
| 4 | 데모 버튼 요청을 받았다. kind 1은 한 바퀴, 2는 다음 각도, 3은 처음 각도, 4는 헤드유닛 3D 보기다. kind 4만으로 화면이 열렸다고 판정하지 않는다. |
| 5 | 수신 명령명이나 필드명에서 Punch-through 관련 철자를 관찰했다. |
| 6 | 일반 화면 요청 명칭을 관찰했다. |
| 7 | 링크·URL 필드명만 보였다. URL 내용은 기록하지 않는다. |
| 8 | kind 0은 미분류 명령이다. kind 6은 관리 앱에서 렌더러를 시작했고, 7은 화면을 닫았다. 실제 픽셀 표시는 기기에서 확인한다. |

8번의 로컬 화면 기록은 lane 0을 쓰고, kind 7의 flags는 닫기 0, 준비 실패 2, 응답 만료 3, 허용 조건 불일치 4, 렌더러 실패 5, 화면 이탈 6, 중복 실행 7이다. 4번과 8번 이외의 `kind`는 미분류 0, 구성 1, 구독 2, 읽기 3, 쓰기 4, 제어 5다. `flags`는 단풍이 정한 관찰용 비트의 합이다.

| 비트 값 | 1 | 2 | 4 | 8 | 16 | 32 | 64 | 128 |
|---|---|---|---|---|---|---|---|---|
| 이름 | `punchThrough` | `punchThroughUI` | `punchThroughIdentifier` | `requestUI` | `requestHostUI` | `deepLink` | `url` | `punchThroughRequest` |

**해석 범위**는 현재 데모가 활성화된 S2 세션의 차량 상태 OPACK 메시지다. 이름들은 공개 Apple 문서에서 확인된 통신 규격으로 간주할 수 없다. 5번은 추가 조사할 단서이고, 1~4번·6~8번으로 Punch-through 지원 여부를 판정할 수 없다. 다른 스트림, 숫자로 인코딩된 기능, 검사 깊이·개수 한도 밖의 필드는 이 검사에 잡히지 않는다. 신호가 없을 때도 지원 여부는 미확인이다. 단풍에서 이 진단에 사용하는 기록은 정해진 정수만 남긴다.

## 구현과 출처

| 단계 | 구현 |
|---|---|
| 연결 | [Rust 세션](../../src/d-native/crates/d-carplay/src/arm/session.rs)이 최초 기능 SETUP에서 설정을 고정한다. S2가 승인된 뒤 `/info`가 오면 [데모용 VSPI](../../src/d-native/crates/d-danpung-cp/src/vspi-demo.bplist)를 게시한다. S1으로 낮아지거나 `/info`가 먼저 오면 그 연결은 기존 구성을 쓴다. 기본 S1·S2 자료와 DBX 외관 식별자는 유지한다. |
| 채널 | [차량 상태 채널](../../src/kr-cpclimate/java/kr/danpung/cpc/VsChannel.java) 7130·7131은 같은 연결에서 S2와 데모 구성 게시가 확인된 경우에만 데모 상태를 공유한다. 이전 형식이나 다른 연결의 승인은 재사용하지 않는다. 도중에 켜면 다시 연결해야 하며, 끄면 회전 동작이 중지된다. |
| 구성 | [생성기](../../toolchain/native-features/cp_demo.py)는 제조사 설정 1280과 차량 자원 768을 바꾼다. iPhone 초기 설명과 OPACK 응답을 같은 자료에서 생성한다. |
| 그림 | 2022년형 현대 아이오닉 5 롱 레인지 후륜구동 3D 모델을 22.5° 간격으로 렌더링했다. [확정한 PNG 16장](../../toolchain/native-features/cp_demo_frames/)만 128×128px로 전달한다. [빌드 검사](../../toolchain/native-features/cp_demo_model.py)는 첫 장부터 마지막 장까지 순서와 내용이 일치하는지 확인한다. |
| 통신 | [VehicleState](../../src/kr-cpclimate/java/kr/danpung/cpc/VehicleState.java)와 [제어 코드](../../src/kr-cpclimate/java/kr/danpung/cpc/CpDemoPage.java)는 776 서비스의 778 요청 때만 이미지 묶음을 제공한다. [Rust 라이브러리](../../src/d-native/crates/d-carplay/src/lib.rs)에 담은 PNG 묶음을 요청 시 JNI로 전달한다. 1286 기호에는 `imageArchive` 참조만 보낸다. 무한 재생이나 휴대전화 식별자 저장은 없다. |
| 점검 | [정적 검증](../../tests/climate/test_cp_vehicle_demo.py)과 [JVM 회귀](../../tests/climate/VehicleStateTest.java)가 기본값, 카탈로그, 읽기·쓰기 응답, 재요청과 취소, 새 세션의 상태 분리를 검사한다. |

[SafariForest 시험 배포판](https://github.com/SafariForest/carplay-ultra-lite-gen5w/releases/tag/v1.3.3-test)의 `tools/MkVspi.java`와 `VehiclePage.java`에서 제조사 섹션과 버튼 형식을 대조했다. [LIVI의 차량 상태](https://github.com/f-io/LIVI/blob/ded95e8b4c59e76d743653d67a3a8437b72e1361/native/crates/livi-cp/src/vehicle_state.rs)와 [이미지 묶음 구조](https://github.com/f-io/LIVI/blob/ded95e8b4c59e76d743653d67a3a8437b72e1361/native/crates/livi-cp/src/image_archive.rs)를 참고했다. 단풍이 추가한 각도 순환은 iPhone의 지원 여부를 확인하기 위한 시험 기능이다.

Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)

## 차량 그림 출처와 변경 내용

- 3D 모델은 [OpenX Assets의 Hyundai Ioniq 5 2022](https://github.com/vevalabs/openx-assets/tree/1a63f13b5cfee3e01207a84b13b40fc172d92a95/src/vehicles/hyundai_ioniq_5_2022) © 2026 Dogan Ulus다. [20261015 배포본](https://github.com/vevalabs/openx-assets/releases/tag/20261015)의 GLB를 사용했다. 원작은 [Hyundai Ioniq 5 lowpoly](https://sketchfab.com/3d-models/hyundai-ioniq-5-lowpoly-675e78311e8440d88714bd212cb7a8fb) © 2022 andikapratamaw다.
- 모델의 저작자 표시와 이용 조건은 [MPL 2.0](https://www.mozilla.org/MPL/2.0/) 및 [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)이다. 원작의 이용 조건은 CC BY 4.0이다. 단풍에서 차량 형상과 부품 배치는 그대로 두고 차체를 밝은 청회색 메탈릭으로 표현했다. 유리, 휠 주변 마감과 램프 재질을 조정하고 스튜디오 조명과 카메라를 배치했다.
- Blender 5.2.6 Cycles에서 앞쪽 사선부터 16개 각도를 896×896px로 렌더링했다. 차량 전송본은 각 그림을 128×128px로 축소해 투명 배경을 가진 팔레트 PNG로 저장했다. 이미지 묶음은 목록을 포함해 30,192바이트다. PC용 고해상도 이미지는 설치본에 넣지 않는다. 3D 보기용 관리 APK에는 [수정하지 않은 원본 GLB](../../toolchain/manager/app/res/raw/ioniq5.glb)를 포함한다. 헤드램프 앞의 투명 덮개 삼각형 31개는 불투명 표시에서만 제외한다.

## 전송 자료 준비

무선 연결을 시작할 때 쓰는 VSPI는 빌드 도구가 표준 설정표의 반복 구간과 두 변형의 차이를 기록한다. Rust는 세션 시작 시 원래 바이트와 각 객체의 위치를 복원한 뒤 선택한 장비에 맞춰 참조와 버전을 바꾼다. 공유하는 온도 범위는 변경 전에 모두 읽는다. 표준 화면은 응답 배열을 그대로 쓰고, 와이드 화면과 데모는 표준 설정표 길이인 14,372바이트만 임시로 빌린다. 순정 파서로 넘기기 전에 임시 배열을 해제한다.

공조와 차량 앱 설명, 초기값과 16장짜리 그림 묶음은 빌드할 때 4 KiB씩 나누어 압축한다. Rust는 각 조각의 길이와 CRC를 확인하고 Dalvik의 응답 배열에 차례로 쓴다. 그림 묶음은 일반 표 번호로 읽을 수 없다. 차량 앱 테크 데모를 허용한 현재 세션에서 폰이 요청하면 원래 ZIP 30,192바이트를 그대로 보낸다. 세션마다 필요한 표의 길이와 압축 종료 지점을 확인하고 새 응답을 만든다. 이미 사용한 응답을 바꿔도 다음 연결의 초기값에는 영향이 없다. [표 생성기](../../toolchain/native-features/cp_catalog.py)와 [원본 대조 시험](../../tests/climate/test_cp_catalog.py)에서 형식과 내용을 확인할 수 있다.

## 빌드 확인

```text
python -B toolchain/native-features/cp_demo.py
python -B -m unittest tests/climate/test_cp_vehicle_demo.py -v
```

빌드할 때 Blender나 모델 다운로드는 필요 없다. 새 각도 그림을 승인할 때는 00번부터 15번까지의 PNG를 순서대로 이어 붙인 SHA-256을 확인하고 `cp_demo_model.py`의 `SERIES_HASH`에 기록한다. 승인한 그림이나 차량 앱 항목이 바뀌면 생성기에 `--write`를 붙여 카탈로그, Java 상수와 Rust에 내장할 이미지 묶음을 함께 갱신한 뒤 위 두 명령으로 다시 대조한다.
