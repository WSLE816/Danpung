# 패킷 분석 — 휴대전화 프로토콜에서 81바이트 계기판 차선 프레임까지

같은 교차로에서도 센터 화면에는 차선 띠가 그려지고 계기판에는 큰 회전 화살표만 남을 수 있다. 센터 화면은 휴대전화가 렌더링한 영상 스트림이고, 계기판의 데이터 길안내는 차량 헤드유닛이 수신한 회전·차선·거리 필드를 해석해 `NavigationCluster` 바인더 프레임으로 다시 조립한 결과다. 차선이 비거나 추천 색이 빠진 지점을 정확히 가려내려면 **휴대전화 와이어 패킷 → 네이티브/Java 전달 및 의미 해석 → 81바이트 계기판 프레임(`0xF1`)**의 세 경계를 바이트 단위로 대조해야 한다.

## 1.0.2-r0 개발판의 AA 수신 진단

수신한 `0x8006` 경로와 `0x8007` 위치 메시지의 길이와 CRC가 맞으면 [Rust 경로 해석기](../../src/d-native/crates/d-aa/src/nav_shadow.rs)가 주 안내와 차선을 판단한다. 이후 [Rust 필드 검사기](../../src/d-native/crates/d-aa/src/nav_shape.rs)는 별도 커서로 구조만 센다. 진단이 실패하거나 한도를 넘어도 잘못된 경로를 승인하거나 유효한 회전을 지우지 않는다.

| 확인할 값 | 의미 |
| --- | --- |
| `scan` | 1은 검사 완료, 2는 형식 오류, 3은 진단 한도 도달, 4는 검사기 사용 불가 |
| `parse` | 2는 경로 수신, 3은 위치 수신, −1은 해석 거절 |
| `level` | 오류가 발생한 위치. 0 메시지, 1 단계, 2 차선, 3 방향, −1 해당 없음 |
| `fields` · `lanes` · `dirs` · `shapes` · `recfields` | 필드 수, 단계별 차선 수, 방향·모양·추천 필드 수. 검사 중단 시 그때까지 확인한 값만 기록한다. |
| `tags` | 모르는 필드의 위치·번호·형식·반복 수. 최대 32종이며 초과 시 `overflow=1`이다. |

- `scan=1`과 `parse=-1`이 함께 나올 수 있다. 외부 길이 필드가 정상이어도 내부 거리 값의 의미가 잘못됐을 수 있다.
- 최대 16 KiB의 본문에서 4,096개 필드, 64개 단계, 단계당 16개 차선, 차선당 16개 방향까지만 진단한다. 반환값은 헤더 12개와 단계별 개수, 미등록 필드별 숫자 네 개를 합친 최대 204개의 정수다. 원문·경로명·주소·내용 지문은 반환하지 않는다. 기존 안내 해석기의 필드 한도와 구분한다.
- 127바이트 이하의 위치 메시지에서 알려진 세 가지 최상위 필드만 있고 길이가 모두 한 바이트라면 Java에서 바로 개수만 센다. 더 긴 입력, 미등록 필드, 불완전한 길이는 Rust로 보낸다.
- [차량 수신 브리지](../../src/kr-lanes/DanpungNavBridge.java)는 메시지마다 같은 검사기를 전달한다. 독립 JAR의 기본 호출에서는 Android 라이브러리를 불러오지 않으며, 별도 검사기가 필요한 경우 `scan=4`로 남긴다. [JNI 검사](../../tests/lanes/HostNavShapeTest.java)에서 라이브러리 부재, 잘못된 경계와 집계 한도를 재생한다.
- GPM에 들어온 회전은 `turn ts=` 줄에 남긴다. `ev`·`side`·`ang`·`num`은 받은 회전 값이고 `act=drop`은 단풍이 버린 회전이다. 이 줄에는 숫자와 정해진 글자만 있고 도로 정보는 없다. 1.0.4-r1까지는 `road=` 항목이 있어 개인정보 검사가 줄 전체를 지웠다. [저장과 USB 확인 시험](../../tests/core/test_roundtrip_turn_row.py)

## 1.0.2-r0 개발판의 차선과 CarPlay 거리 해석

| 입력 | 네이티브 계산 | 앱이 보관하는 정보 |
| --- | --- | --- |
| AA 회전과 순정 차선 | [교차로 판정](../../src/d-native/crates/d-lanes/src/lanes/junction.rs)에서 유효한 방향과 거리 차이를 검사하고 선택된 분기를 표시한다. | 수신 시각, 동일 교차로 판단과 방향 전환 이력 |
| CarPlay `0x5201` | [표시 거리](../../src/d-native/crates/d-wireless/src/tbt_display.rs)를 계산할 때 소수 자릿수까지 비교한다. | 현재 회전과의 연결, 단위와 숫자 형식 검사 |
| CarPlay `0x5204` | [차로 한 행](../../src/d-native/crates/d-lanes/src/lanes/cp_blob.rs)의 위치와 길이, 회전 각도, 추천을 검사한다. [진출 판단](../../src/d-native/crates/d-lanes/src/lanes/cp_exits.rs)은 좌우 진출과 통과 가능성을 함께 계산한다. | 메시지의 행 순서와 차선 세트, 표시 수명 |

[DiPO의 거리 판독](../../src/kr-lanes/DanpungCpTurn.java)은 회전을 판단할 때 항목 10·11·12를, 도착을 판단할 때 항목 10·7을 한 번씩 묶어서 읽는다. 거리 값이 중복되거나 형식이 잘못되면 그 값을 거부한다. 순정 객체가 같은 배열을 다시 쓰더라도 [다음 판단에서 현재 메시지를 새로 읽는다](../../tests/lanes/HostCpLookupTest.java).

표시 거리가 `0.1`과 `0.10`이면 값은 같아도 반올림 정밀도가 다르다. 한 번 판독한 정밀도를 같은 수신 건의 거리 판단에 사용한다. 한 차선의 데이터를 읽다가 길이가 맞지 않으면 그 행의 일부만 유효 처리하지 않는다. 진단에는 실패 지점까지 본 항목을 남길 수 있다.

순정이 이미 강조한 차선이나 방향을 해석할 수 없는 차선은 덮어쓰지 않는다. 두 방향이 그려진 차선에서 회전이 확정되면 해당 분기만 강조한다. 아래쪽 차선 거리는 순정 차선 구간까지의 거리이고, 주 안내 거리는 휴대전화가 보낸 다음 회전까지의 거리다.

[AA 수신 시험](../../tests/lanes/HostNavShapeTest.java) · [CarPlay 차로 입력 시험](../../tests/lanes/HostCpBlobTest.java) · [기존 계기판 프레임 계약](#4-81바이트-gen5w-계기판-차선-프레임0xf1-명세)

## 이전 수신 경로

`0.9.7-r3`(`lanes-v34`)에서 `libDAA.so`는 `0x70..0x74`와 `0x8008`·`0x8014`·`0x8015` 수신 경로를 연결하고 `JniLocalFrameGuard`로 호출별 JNI 지역 참조를 회수하며, CarPlay 차선 경로는 세부 차선 거리 숫자 라벨을 상시 차단(`laneMeters(CP) = -1`)한다. 차선 프레임 인코더 `libDLanes.so`는 `lane_count==1`을 포함한 345,600개 입력을 호스트에서 전수 대조했다. `0x22`는 상류 `projection_tbt`의 콜백이다. [AA 수신기](../../src/d-native/crates/d-aa/src/receiver.rs) · [차선 시험](../../src/d-native/crates/d-lanes/src/tests.rs)
이 문서의 기준은 `NEEV.KOR V039.001.260902`와 단풍 `0.9.5-r5`다. 본문의 16진수 합성 예제는 현재 저장소의 Java 브리지와 Rust 라이브러리를 호스트에서 컴파일해 재현할 수 있다. JDK와 Python 3.10 이상, Rust와 Cargo가 필요하다. 차량 연결이나 Android 서비스 실행은 필요하지 않다. [실습 소스](examples/PacketWalkthrough.java) · [실행기](examples/run.py)

```sh
python -B docs/technical/examples/run.py
```

---

## 1. 엔드투엔드 패킷 흐름과 3계층 책임 경계

기준 펌웨어의 `HKMC_GPM`(Android Auto)과 `HKMC_DiPO`(Apple CarPlay)는 이미 회전·거리·계기판 호출 경로를 갖고 있다. 단풍은 순정 바이너리 위에 상위 프로젝션 브리지(`upstream.projection_tbt`)가 추가한 경로와 단풍 자체 해석 경로를 엄격히 구분한다. 기존 `EV_LANES=0x22` 콜백의 정보 손실을 공장 출고 순정 전체의 한계로 오인하면 변경 주체와 수정 지점을 잘못 짚게 된다. [순정·중간·최종 바이너리 대조](stock-changes-evidence.md) · [AA 네이티브 단계 지문](../../profiles/hyundai/neev/kor/260902/native-interfaces/libautoreceiver_infobank.so.json)

```mermaid
flowchart LR
    subgraph AA["Android Auto 경로 (HKMC_GPM)"]
        A1["휴대전화 0x8006 STATE · 0x8007 POSITION"] --> A2["libautoreceiver_infobank.so / danpung_nav_transport"]
        A2 -->|"0x70 BEGIN · 0x71 CHUNK · 0x72 COMMIT · 0x73 END"| A3["DanpungNav.accept · CRC32 · Protobuf 디코더"]
        A2 -->|"원래 navbridge 실행"| A4["GpmNaviTBTManager · EV_LANES=0x22 · onNextTurn"]
        A3 --> A5["DanpungNavBridge · 방향별 추천 보존 · 거리 분리"]
        A4 -->|"EV_LANES=0x22"| A6["DanpungLegacyLanes · 보수적 중립 해석"]
        A5 --> F1["DanpungPhoneFrame · 81바이트 0xF1 프레임"]
        A6 --> F1
    end

    subgraph CP["Apple CarPlay 경로 (HKMC_DiPO · Iap2ServerApp)"]
        C1["iPhone iAP2 0x5201 · 0x5202 · 0x5204"] --> C2["libiap2session.so (0.9.4-r5~0.9.5-r5 iap2-session · NEEV CarPlay 확인 · 0x5204 단독 검증 대기)"]
        C2 --> C3["Iap2ServerApp → HKMC_DiPO"]
        C3 --> C4["DanpungCpLaneSet · 빅엔디언 TLV · 인덱스 저장소"]
        C4 --> C5["DanpungLane.cpLane · 일반 ∪ 강조 각도 합집합"]
        C5 --> F1
    end

    F1 --> K["NavigationCluster.updateLaneInfo(byte[81]) → ClusterService 0x52 → MICOM"]
```

| 처리 경계 | 출처 계층 | 전달되는 정보 | 다음 단계에서 발생하는 의미 차이 |
|---|---|---|---|
| 순정 `GpmNaviTBTManager` 회전·거리 | 차량 순정 (`V039`) | 회전 종류, 방향, 각도, 거리 콜백 | 여러 콜백이 동일 회전 소속인지, 차로 내 어느 방향이 추천인지 표현하지 못한다. |
| 기존 `EV_LANES=0x22` 헥스 문자열 | 상위 `upstream.projection_tbt` | 차로 수, 차로 단위 선호 상태(`1`/`2`), 남은 화살표 1~3개 | 네이티브가 방향별 추천을 차로 플래그로 합친 뒤 미지원·4번째 방향을 탈락시킨다. 단풍은 남은 화살표를 중립으로만 표시한다. |
| 단풍 AA 의미 본문 전달 | 단풍 (`transport.S` + `DanpungNav`) | `0x8006` 전체 스텝·차로·방향·방향별 추천, `0x8007` 현재 스텝 거리·시간 | 최대 16 KiB 원시 Protobuf를 CRC32 검증 후 `libDAA.so`에서 해석한다. 본문에 없는 필드는 추측하지 않고 미확인으로 둔다. |
| CarPlay 차선 소비자 | 단풍 (`DanpungCpLaneSet` + `libDLanes.so` + `DanpungLane`) | `0x5201` 경로 인덱스·표시 상태, `0x5202` 회전, `0x5204` 차로 TLV | `Angles(2)`와 `HighlightedAngles(3)` 합집합 및 부호 있는 16비트 각도를 복원해 계기판 형식으로 변환한다. 앞단 네이티브 생산자(`libiap2session.so`, `danpung.iap2_theme_climate_pair_r5`, `out_md5=a2a52f9d`, `output_sha256=a404ab6e…`, `item_span.c`)는 `0.9.4-r5`에서 도입되어 후속 `0.9.5-r5`에서도 공식 V039 프로필 4종(`neev`·`ax1`·`nx4`·`ceev`) 모두에 `bin/lp-native-porter`(`iap2-session`, `.lpd` 미포함)로 동일하게 적용된다. 직전 `0.9.4-r5` 국내형 아이오닉 5(`NEEV`) 정차·주행 실차에서 무선 CarPlay 2세션 연결·테마/공조 승인·크래시 0건이 확인되었으며, 후속 `0.9.5-r5`는 `NEEV` 정차 설치·무결성·진단 확인까지 완료했다(주행 시험, `0x5204` 차선 Parcel 왕복 단독 검증 및 `AX1`·`NX4`·`CEEV` 등 타 차종 실차 테스트는 대기). |

---

## 2. AA 네이티브→Java 제어 전송 규약 (`transport.S` → `DanpungNav.java`)

`libautoreceiver_infobank.so`의 `danpung_nav_transport` 함수(ARMv7-A Thumb-2)는 상위 `navbridge` 진입점 앞에 삽입된다. 입력 메시지 종류(`r5`)가 `0x8006`(`STATE_KIND`) 또는 `0x8007`(`POSITION_KIND`)일 때만 원시 페이로드를 잘라 Java로 보낸 뒤 원래 `navbridge`를 실행하고, 마지막에 닫힘 제어 이벤트를 보낸다. 그 밖의 메시지(`0x8003..0x8005` 등)는 제어 이벤트를 발생시키지 않고 `.Llegacy`로 직행한다. (참고로 AA 5.1 이상에서 들어오는 `0x8008`은 기존 파서가 `-253`을 반환할 때 `danpung_session_high` 플래그가 켜져 있으면 `0`으로 삼켜 비정상 종료 응답 `00 FF`를 막는다.) [네이티브 전달 어셈블리](../../src/kr-aanav/transport.S)

### 2.1 내부 제어 이벤트와 매개변수 매핑

제어 이벤트 번호 `0x70..0x74`는 기존 `onNextTurn(road, side, event, angle, number)` 시그니처를 빌려 쓰지만, 휴대전화가 보내는 AA 프로토콜 메시지 번호가 아니라 네이티브→Java 내부 전송 프레임이다. `DanpungNavBridge.in()`은 `DanpungNav.isEvent(event)`가 참이면 무조건 `false`를 반환해 순정 회전 처리기로 새지 않게 차단한다. [조립·CRC·채택 로직](../../src/kr-lanes/DanpungNav.java) · [브리지 진입점](../../src/kr-lanes/DanpungNavBridge.java)

| 이벤트 이름 | `event` 값 | `side` 인수 | `angle` 인수 | `number` 인수 | `text` 인수 | 의미 |
|---|---:|---|---|---|---|---|
| `BEGIN` | `0x70` | `0x8006` 또는 `0x8007` | 전체 바이트 길이 (`0..16384`) | 페이로드 CRC32 | `""` (빈 문자열) | 수신기별 새 조립 버퍼 할당. 이전 미완성 조립이나 미종료 커밋이 남아 있으면 즉시 거부 |
| `CHUNK` | `0x71` | `0x8006` 또는 `0x8007` | 현재 바이트 오프셋 (`used`) | 페이로드 CRC32 | 소문자 16진수(최대 512자 = 256B) | `nativeRouteChunk`가 순서와 시간, 길이, 16진 문자를 확인하고 수신기의 `Stream.body`에 기록 |
| `COMMIT` | `0x72` | `0x8006` 또는 `0x8007` | 전체 바이트 길이 (`== used`) | 페이로드 CRC32 | `""` (빈 문자열) | Java `CRC32` 재계산 일치 확인 → 구조 진단(`inspectSafely`) → 의미 파싱(`apply`) 게시 |
| `END` | `0x73` | `0x8006` 또는 `0x8007` | 전체 바이트 길이 | 커밋 CRC32 (`INVALID` 뒤는 `0`) | `""` (빈 문자열) | 원래 `navbridge` 반환 직후 호출. 커밋 메타데이터 일치 시 스코프 한정 억제 해제 |
| `INVALID` | `0x74` | `0x8006` 또는 `0x8007` | 보고된 길이 | 사유 코드 `1..4` | `""` (빈 문자열) | 네이티브 사전 검사 실패(`1`=null 페이로드, `2`=음수 길이, `3`=`>16384B`, `4`=거리 콜백 누락) |

`1.0.5-r9`의 [Rust 수신부](../../src/d-native/crates/d-aa/src/envelope.rs)는 `GetStringRegion`으로 최대 512개의 코드 단위를 읽는다. 영문 대소문자와 숫자로 된 16진 표기만 허용한다. 8비트로 잘랐을 때만 숫자로 보이는 문자나 대리 코드 단위도 거부한다. 조각마다 Java에 임시 바이트 배열을 만들지 않는다. 조각을 쓸 때 오류가 나면 Java에서 해당 조립 상태를 폐기한다. 완성한 메시지는 `COMMIT`에서 전체 길이와 CRC32를 다시 대조하고 의미 검사를 거친다.

### 2.2 전송 상한·타이밍 계약과 STLport ABI 보호

| 상수 / 항목 | 값 | 근거와 경계 |
|---|---:|---|
| `MAX_BYTES` | `16,384` B | 기존 600B 덤프 절단 한계를 없애고 다수 스텝·차로를 보존하되 메모리 상한을 고정 |
| `CHUNK_BYTES` | `256` B | 송신부의 512바이트 16진 버퍼와 Rust 수신부의 최대 512개 UTF-16 코드 단위에 대응 |
| `MAX_RECEIVERS` | `8` 개 | `WeakHashMap<Object, Stream>` 수신기 수 상한으로 교차 세션 누수 방지 |
| `ASSEMBLY_MS` | `2,000` ms | `BEGIN` 이후 2초 내 `COMMIT` 미완료 시 부분 조립 즉시 폐기 |
| `SCOPE_MS` | `2,000` ms | `COMMIT` 후 `END`가 유실돼도 최대 2초 뒤 레거시 억제를 자동 해제 |
| `FRESH_MS` / `HOLD_MS` | `15,000` ms / `600,000` ms | 일반 스냅숏 신선도 15초; 침묵 유지 상한 10분(차가 서 있던 시간 제외) |
| `CRC32` 다항식 | `0xEDB88320` | ARM 루프(`danpung_crc32`)와 Java `java.util.zip.CRC32`가 동일한 표준 IEEE 802.3 CRC32 사용 |
| STLport 문자열 초기화 | `danpung_original_string_init` | `danpung_emit`은 스택 위 32바이트 STLport 문자열 2개를 순정 초기화기로 초기화하고 콜백 직후 순정 소멸자로 해제한다(`.03-r8.2`에서 `0xa6c38` 널 포인터 쓰기 크래시를 교정한 핵심 ABI 계약). |
| 유선 텍스트 96B 경계 | `danpung_utf8_prefix` | 유선 AA 도로명·안내 문자열을 최대 96바이트로 자를 때 `0x80` 연속 바이트(`(b & 0xC0) == 0x80`)를 역추적해 한글 UTF-8 멀티바이트 문자가 중간에서 깨지지 않게 보호한다. [UTF-8 경계 어셈블리](../../src/kr-wired/utf8_prefix.S) |

### 2.3 스코프 한정 억제(`armSuppression`) 시퀀스

```mermaid
sequenceDiagram
    participant N as Native danpung_nav_transport
    participant B as Java DanpungNavBridge
    participant P as Java DanpungNav
    participant R as Rust libDAA
    participant O as Original navbridge (C++)

    N->>B: onNextTurn(event=0x70 BEGIN, kind, len, crc)
    B->>P: accept() -> CONTROL (억제 미활성)
    loop 256B 조각 반복
        N->>B: onNextTurn(event=0x71 CHUNK, offset, crc, hex)
        B->>P: accept()
        P->>R: nativeRouteChunk(wire, body, text, now)
        R-->>P: 검증한 조각 기록 또는 거부
        P-->>B: CONTROL 또는 REJECTED
    end
    N->>B: onNextTurn(event=0x72 COMMIT, len, crc)
    B->>P: accept() -> CRC32 확인 -> apply() -> STATE/POSITION
    B->>B: render() (차선 프레임/게이트 처리 성공)
    B->>P: armSuppression() -> suppress=true (스코프 개시)
    N->>O: danpung_original_navbridge() 호출
    O->>B: onNextTurn / onNextTurnDistance / EV_LANES=0x22
    Note over B,P: suppressLegacy()==true 구간 — 현재 스텝 일치 주 콜백만 통과, 불일치 콜백 차단
    N->>B: onNextTurn(event=0x73 END, len, crc)
    B->>P: accept() -> suppress=false, canArm=false, committed=false
    Note over B: 이후 도착하는 독립 레거시 콜백은 차단하지 않음
```

억제가 `COMMIT` 직후가 아니라 **`DanpungNavBridge.render()` 성공 뒤에 `armSuppression()`을 호출했을 때만** 켜지고 `END` 또는 `SCOPE_MS(2 s)` 만료로 닫히는 이유는 명확하다. 조립 도중 잘린 메시지, CRC 불일치, Protobuf 구문 오류, 또는 바인더 예외가 발생했을 때 `reject(s)`가 `state/position/suppress`를 일괄 정리해 불완전한 패킷 하나가 기존 순정 안내까지 영구적으로 막는 상황을 원천 차단하기 때문이다. [전송·스코프 시험](../../tests/lanes/NavigationMessageTest.java)

---

## 3. AA `0x8006` · `0x8007` Protobuf 와이어 해부 및 거리 귀속

[Rust 입력 판독기](../../src/d-native/crates/d-aa/src/protobuf.rs)는 Wire Type `0`(Varint), `1`(64-bit), `2`(Length-delimited), `5`(32-bit)만 허용하고 구식 그룹(`3`/`4`)과 미정의 타입(`6`/`7`), 10바이트 초과 Varint, 필드 번호 `0`, 전체 필드 예산 `MAX_FIELDS = 8,192` 초과, 잘못된 UTF-8 시퀀스를 모두 거부한다. 특히 `Step.lanes`(필드 3)는 `MAX_LANES=16` 또는 차로당 `MAX_DIRECTIONS=16`을 넘겨도 메시지 전체를 버리지 않고 `laneOverflow=true`로 표기해 주 회전(`Maneuver`)과 `STATE` 세대를 보존하면서 차선 출력만 보류한다. [화면 데이터 어댑터](../../src/kr-lanes/DanpungNav.java)

개발판에서는 진단용 TBT 요약과 GPM이 같은 의미 해석 규칙을 사용한다. [JNI 변환](../../src/d-native/crates/d-aa/src/nav_shadow/detail.rs)은 확인한 숫자와 원문 내 문자열의 위치·길이를 넘긴다. 도로명, 차선, 회전, 목적지 목록은 해당 GPM 수신기의 Java 객체로 만든다. 요약에는 도로명이나 주소가 들어가지 않는다. 구조 검사는 별도 예산으로 실행하며, 의미 판독기와 출력의 동등성은 이전 구현과 대조한다.

### 3.1 `0x8006` (`NavigationState`) 와이어 스키마

| 계층 | 필드 번호 | 태그 16진수 | Wire Type | 의미 및 `DanpungNav` 제약 |
|---|---:|---:|---:|---|
| Root (`0x8006`) | 1 | `0a` | 2 (len) | `Step` 반복 목록 (`MAX_STEPS = 64`). 빈 페이로드(`0 B`)는 기존 스텝을 명시적으로 지우는 빈 상태로 허용 |
| Root (`0x8006`) | 2 | `12` | 2 (len) | `Destination` 반복 목록 (`MAX_DESTINATIONS = 16`, 주소 `1=string`, 충전 정보 `2=Charging`) |
| `Step` | 1 | `0a` | 2 (len) | `Maneuver` (단일, 중복 거부): `1=type(varint >=0)`, `2=exitNumber(int32)`, `3=angle(int32)` |
| `Step` | 2 | `12` | 2 (len) | `Instruction` (단일): `1=text(UTF-8 string, <= 4096B)`. 도로명 변경(`type=2`)은 도로 이름이 이 필드에만 있을 수 있음 |
| `Step` | 3 | `1a` | 2 (len) | `Lane` 반복 (`MAX_LANES = 16`, 초과 시 `laneOverflow=true`로 차선만 비우고 `STATE` 유지) |
| `Step` | 4 | `22` | 2 (len) | `Roads` (단일): `1=roadName` 반복 (`MAX_ROAD_NAMES = 16`). 도로 이름 대신 "우회전" 같은 안내 문구가 올 수 있어 이 글자만으로 같은 회전이라고 판단하지 않음 |
| `Lane` | 1 | `0a` | 2 (len) | `Direction` 반복 (`MAX_DIRECTIONS = 16`, 초과 시 해당 스텝 `laneOverflow=true`) |
| `Direction` | 1 | `08` | 0 (varint) | `shape` (단일, `0..9` 기지 값; `hasShape` 존재 플래그 별도 보관) |
| `Direction` | 2 | `10` | 0 (varint) | `is_recommended` (단일, `0` 또는 `1`만 허용; **`hasRecommendation` 존재 플래그와 `recommended` 불리언 값을 분리 보관**) |

> **주의 — API 상수와 와이어 번호의 분리:** AndroidX `LaneDirection.SHAPE_*` 상수(`1..10`)와 AA 프로토콜 `0x8006`의 `Direction.shape` 와이어 값(`0..9`), 그리고 AOSP `android.car.navigation.NavigationState`의 필드 번호(`Step.distance=1, maneuver=2`)는 서로 다른 계약이다. `NavigationMessageTest`는 AOSP 필드 배치가 들어올 때 잘못 추측하지 않고 `REJECTED`를 반환함을 검증한다.

| AA 와이어 `Direction.shape` | 의미 | `DanpungNavBridge.arrow()` 출력 코드 | 계기판 화살표 |
|---:|---|---:|---|
| `0` / 미수신 / `>=10` | 미상 (알 수 없음) | `0` (표현 불가 `UNREP_UNKNOWN`) | 프레임 생성 보류 |
| `1` | 직진 (`STRAIGHT`) | `1` | 직진 |
| `2` / `3` | 완만한 좌회전 / 완만한 우회전 | `8` / `2` | 좌측 약간 / 우측 약간 |
| `4` / `5` | 좌회전 / 우회전 | `7` / `3` | 좌회전 / 우회전 |
| `6` / `7` | 급 좌회전 / 급 우회전 | `6` / `4` | 좌측 급 / 우측 급 |
| `8` / `9` | 좌측 유턴 / 우측 유턴 | `5` / `5` | 유턴 (동일 코드로 병합) |

### 3.2 `0x8007` (`NavigationPosition`) 와이어 스키마

| 계층 | 필드 번호 | 태그 16진수 | Wire Type | 의미 및 `DanpungNav` 제약 |
|---|---:|---:|---:|---|
| Root (`0x8007`) | 1 | `0a` | 2 (len) | `StepDistance` (단일): `1=Distance(len)`, `2=seconds(varint >= -1)` — **항상 `steps[0]` 전용** |
| Root (`0x8007`) | 2 | `12` | 2 (len) | `DestinationEstimate` 반복 (`MAX_DESTINATIONS = 16`): `1=Distance`, `2=arrivalText`, `3=seconds` |
| Root (`0x8007`) | 3 | `1a` | 2 (len) | `currentRoad` (`Text`: `1=string`) |
| `Distance` | 1 | `08` | 0 (varint) | `rawMeters` (`int32 >= -1`, `hasRawMeters=true`이면 표시 문자열보다 항상 우선) |
| `Distance` | 2 | `12` | 2 (len) | `displayText` (최대 24자 십진수, `rawMeters` 부재 시에만 환산) |
| `Distance` | 3 | `18` | 0 (varint) | `unit` (`1`=m, `2`/`3`=km[×1000], `4`/`5`=mi[×1609.344], `6`=ft[×0.3048], `7`=yd[×0.9144]) |

### 3.3 20바이트 `0x8006` 바이트 전개: 추천 필드의 ‘명시적 거짓’ vs ‘생략’

아래 20바이트 본문(`PacketWalkthrough.CURRENT`)은 스텝 1개(`type=3`), 차로 1개, 방향 2개(직진 명시적 비추천, 좌회전 명시적 추천)를 담는다.

```text
0a 12                                  Root.1 Step (wire=2, length=18)
   0a 02 08 03                         Step.1 Maneuver (wire=2, len=2) -> field 1 type=3
   1a 0c                               Step.3 Lane (wire=2, length=12)
      0a 04 08 01 10 00                Lane.1 Direction (len=4) -> shape=1(직진), is_recommended=0(명시적 false)
      0a 04 08 04 10 01                Lane.1 Direction (len=4) -> shape=4(좌회전), is_recommended=1(명시적 true)
```

직진 방향에서 `10 00`을 빼고 중첩 길이를 줄인 18바이트 변형(`0a 10 0a 02 08 03 1a 0a 0a 02 08 01 0a 04 08 04 10 01`)은 외형상 같은 두 화살표(`직진` + `좌회전`)를 갖지만 `hasRecommendation`이 달라져 계기판 색상 바이트가 `0x0E`에서 `0x06`으로 바뀐다.

### 3.4 왜 스텝 0의 거리 `120 m`가 스텝 1 차선에 붙으면 안 되는가

`0x8006`에 `step 0 = 직진(type=36, 0a 04 0a 02 08 24)`과 `step 1 = 좌회전 + 차선(CURRENT)`을 순서대로 넣고, 뒤이어 `0x8007` 본문 `0a 04 0a 02 08 78`(`StepDistance.Distance.rawMeters = 0x78 = 120 m`)을 수신하는 경우를 보자. `0x8007`에는 스텝 식별자(ID)가 없으며 프로토콜상 현재 진행 중인 첫 번째 스텝(`index 0`)의 거리만 가리킨다.

| 단계 | `DanpungNav.Snapshot` 결과 | 해석과 방지되는 오류 |
|---|---|---|
| 2-스텝 `STATE` + `POSITION(120 m)` 수신 | `currentIndex()=0`, `primaryIndex()=1`, `laneIndex()=1` | 현재 스텝(`0`)과 다음 주 회전·차선 스텝(`1`)의 인덱스를 분리해 보관한다. |
| 스텝별 거리 조회 | `distanceForStep(0)=120`, `distanceForStep(1)=-1` | 스텝 0의 `120 m`를 스텝 1의 차선 라벨에 빌려 쓰지 않는다. 빌려 쓰면 다음 교차로 차선에 직전 직진 구간의 거리가 정확해 보이는 숫자로 오표시된다. |
| 첫 직진 스텝이 끝나고 `STATE`에 `CURRENT`만 남음 | `stepGeneration++`, `currentDistance=-1`, `position=null` | `semanticKey`가 바뀌었으므로 새 `0x8007`이 올 때까지 이전 `120 m`를 즉시 폐기한다. |
| 동일 `STATE`가 필드 순서만 바뀌어 재수신됨 | `semanticKey` 일치 → `currentDistance` 유지, 단 `positionAt` 미갱신 | 재전송으로 기존 위치가 사라지지 않게 보호하되, `positionAt` 나이는 유지해 15초 만료를 속이지 않는다. |

또한 `Distance`에서 `rawMeters`가 명시적으로 `-1`(미상)로 온 경우에는 `displayText="888"`이 함께 있어도 `meters=-1`을 유지한다(`hasRawMeters` 우선). 표시용 반올림 문자열(`"0.9 km"`)이 근접 AR 임계값이나 차선 거리 판단을 왜곡하지 못하게 하기 위한 경계다.

---

## 1.0.1-r4 개발판의 차선 처리 경계

[공통 차선 변환기](../../src/d-native/crates/d-lanes/src/lanes/phone.rs)가 AA와 CarPlay의 차선 묶음을 검증하고, 차선 한 묶음의 결과를 한 번의 JNI 호출로 반환한다. AA의 추천 필드가 없을 때와 명시적으로 추천하지 않을 때를 구분한다. 하나의 차선이라도 구조가 잘못되면 앞부분만 계기판에 보내지 않는다.

CarPlay의 [iAP2 항목 길이 검사](../../src/kr-cptheme/native/item_span.rs)는 순정 수신 경로의 ARM 코드에 정적으로 결합된다. 외부 라이브러리가 아직 준비되지 않은 시점에도 0x5204 차선 정보가 주어진 길이 안에 들어오는지 확인한다. 이전 절에서 설명한 C 검사기는 도입 당시의 구현이다.

## 4. 81바이트 Gen5W 계기판 차선 프레임(`0xF1`) 명세

`NavigationCluster.updateLaneInfo(byte[])`는 81바이트 배열을 수정 없이 `ClusterService`(메시지 `0x52`, `LANEINFOTP`) → `TP_TxHandleCon_H_UCLU_193` → MICOM으로 그대로 전달한다. Java 프레임워크 계층은 내부 바이트를 해석하지 않으므로 모든 바이트의 시각 의미는 계기판 ECU 계약으로 고정된다. [공유 프레임 인코더](../../src/d-native/crates/d-lanes/src/lanes/phone.rs) · [차선 훅 및 캡처](../../src/kr-lanes/DanpungLane.java)

개발판의 `libDLanes.so`는 [AA 구형 콜백](../../src/d-native/crates/d-lanes/src/lanes/legacy.rs)과 [CarPlay 각도 합집합](../../src/d-native/crates/d-lanes/src/lanes/cp_blob.rs)을 처리한다. Java는 원본과 분리한 배열로 완성된 출력만 반영한다. 필수 모듈을 사용할 수 없으면 새 추천을 만들지 않는다. 이전 구현은 [호스트 비교용](../../tests/lanes/LaneReference.java)으로만 보관한다.

### 4.1 81바이트 프레임 메모리 레이아웃

| 바이트 오프셋 | 크기 | 필드명 | 값과 인코딩 규칙 |
|---|---:|---|---|
| `[0]` | 1 B | 프레임 시그니처 | 고정 `0xF1`. 이 값이 아니면 계기판/단풍 인코더가 차선 프레임으로 인식하지 않는다. |
| `[1]` | 1 B | `laneCount` (`n`) | 차로 수. `0x00`은 명시적 차선 지우기. AA rich 최대 `16`, AA legacy/CP 최대 `8`. |
| `[2]` | 1 B | 포켓(전용차로) 바이트 | 상위 4비트=좌측 전용차로 수, 하위 4비트=우측 전용차로 수. 순정 내비는 지도 데이터로 채우지만, 단풍 폰 차선 인코더(`DanpungNavBridge`, `encodeCp`)는 추론 포켓을 만들지 않고 `0x00`을 기록한다. |
| `[3 .. 18]` | 16 B | 차로 `k (0..15)` 색상 상태 | 하위 2비트 `[1:0]` = 화살표 슬롯 0(주 화살표) 색, 다음 2비트 `[3:2]` = 슬롯 1·2(보조 화살표) 공유 색. 색 값: `0`=숨김, `1`=흰색(중립/진행 가능), `2`=하늘색(추천), `3`=회색(명시적 비추천/경로 아님). 상위 비트 `[7:4]`는 순정 특수차로 용도이며 폰 경로는 `0`. |
| `[19 .. 66]` | 48 B | 차로 `k`의 화살표 슬롯 3칸 | 차로 `k`는 `[19 + 3k]`, `[20 + 3k]`, `[21 + 3k]` 3바이트를 차지한다. 미사용 슬롯은 `0x00`. 기본 코드 `1..8` 또는 CP/순정 복합 쌍 코드(`09 0c`, `10 12`, `0e 0a`). |
| `[67 .. 80]` | 14 B | 예약/패딩 | `0x00` 고정. |

### 4.2 2-색상 그룹 제약, 실차 회색 가림 보정, AA vs CP 복합 쌍 코드

계기판 ECU는 한 차로에 화살표를 최대 3개까지 표시하지만 색상 그룹은 **2개(`slot 0`과 `slot 1..2` 공유)**뿐이다. `DanpungPhoneFrame`은 이 하드웨어 제약을 다음과 같이 처리한다.

1. **3색 충돌 완화(`DanpungPhoneFrame.lane`)**: 화살표 3개의 색이 `1, 2, 3`으로 모두 다르면 2그룹에 담을 수 없으므로, 긍정 추천(`2`)을 보존하고 비추천(`3`)을 중립(`1`)으로 완화한다.
2. **추천 슬롯 배치(AA 경로)**: `size == 2`에서 `colors[0] != 2 && colors[1] == 2`이면 슬롯 0과 1을 맞바꿔 추천 화살표를 주 슬롯(`[1:0]`)에 둔다. `size == 3`에서 `colors[1] != colors[2]`이면 유일 색을 슬롯 0으로 옮겨 슬롯 1·2가 같은 색 그룹을 쓰도록 맞춘다.
3. **실차 패턴 근거 회색 가림 보정**: 정차 계기판 패턴 시험에서 주 슬롯이 회색(`3`)이고 보조 슬롯이 하늘색(`2`)인 상태 바이트(`0x0B`)는 계기판이 보조 하늘색 화살표까지 회색으로 덮어 버리는 현상이 확인됐다. 따라서 `size > 1 && colors[0] == 3 && colors[1] == 2`이면 `colors[0]`을 `1`(흰색)로 완화해 보조 추천 화살표의 하늘색이 사라지지 않게 보호한다.
4. **AA 중복 방향 병합(`DanpungNavBridge.merge`)**: 서로 다른 입력 방향이 같은 계기판 코드로 접히면(예: 좌·우 유턴 `shape=8, 9 → 5`) 우선순위 `추천(2) > 중립(1) > 비추천(3)`으로 병합한다. 병합 후에도 서로 다른 화살표가 4개 이상이면 앞 3개만 임의로 자르지 않고 `UNREP_ARROWS`로 프레임 생성을 거부한다.
5. **CP 전용 복합 쌍 코드(`DanpungPhoneFrame.cpLane`)**: CarPlay 경로는 2화살표 차로가 아래 3개 순정 조합에 해당하면 단일 코드 대신 순정 복합 코드 쌍을 쓰고, 쌍 코드의 고정 순서를 유지한 채 각 화살표의 색을 해당 비트 그룹에 배치한다. 쌍 코드의 주 방향이 회색이고 보조 방향이 청색이면 기본 방향 코드로 전환한다. 추천 1개와 명시적으로 미강조인 나머지 방향은 추천을 주 슬롯에 두고 회색을 보조 슬롯에 묶는다. 세 갈래에서 추천 2개·미강조 1개이면, 회색 주 슬롯이 두 추천을 가리는 차량 표시 특성 때문에 두 추천 방향만 보낸다.

| `DanpungPhoneFrame.pair()` 입력 쌍 | 슬롯 0 (`[19+3k]`) | 슬롯 1 (`[20+3k]`) | 슬롯 0 기준 화살표 | 비고 |
|---|---:|---:|---:|---|
| 직진(`1`) + 좌회전(`7`) | `0x09` | `0x0C` | 직진(`1`) | 직진 추천·좌회전 미강조 → `0x0E`. 좌회전 추천·직진 미강조는 기본 코드 `07 01`과 `0x0E` |
| 직진(`1`) + 우회전(`3`) | `0x10` | `0x12` | 직진(`1`) | 직진 추천·우회전 미강조 → `0x0E`. 우회전 추천·직진 미강조는 기본 코드 `03 01`과 `0x0E` |
| 좌회전(`7`) + 유턴(`5`) | `0x0E` | `0x0A` | 좌회전(`7`) | 좌회전 추천·유턴 미강조 → `0x0E`. 유턴 추천·좌회전 미강조는 기본 코드 `05 07`과 `0x0E` |

### 4.3 같은 차로에서 경로별 생성 프레임 바이트 비교

| 입력 경로 및 조건 | `[1]` (`n`) | `[3]` (`status`) | `[19..21]` (`arrows`) | 비트 산출 및 해석 |
|---|---:|---:|---|---|
| AA `0x8006`: 직진 `rec=false`, 좌회전 `rec=true` | `01` | `0e` | `07 01 00` | 추천 좌회전(`7`)이 슬롯 0(`2`), 명시 비추천 직진(`1`)이 슬롯 1(`3`) → `2 \| (3 << 2) = 14 (0x0E)` |
| AA `0x8006`: 직진 추천 필드 생략, 좌회전 `rec=true` | `01` | `06` | `07 01 00` | 추천 좌회전(`7`)이 슬롯 0(`2`), 미확인 직진(`1`)이 슬롯 1(`1`) → `2 \| (1 << 2) = 6 (0x06)` |
| AA `EV_LANES`: `"0102010000"` (차로 선호 2, 직진 1) | `01` | `01` | `01 00 00` | 탈락된 방향의 추천 가능성 때문에 직진을 승격하지 않음 → 중립 `1 (0x01)` |
| CP `0x5204`: `status=2`, 일반 `0°`, 강조 `-90°` | `01` | `0e` | `07 01 00` | 회색 주 슬롯이 추천을 가리지 않도록 기본 방향에서 추천 좌회전을 먼저 두고 직진을 회색으로 표시한다. |

### 4.4 기록에 남은 프레임 읽기

일반 기록 중에는 순정 내비와 CarPlay의 차선 프레임이 바뀔 때마다 `navlog.txt`와 `detail.txt`에 `src=stocknavi` 또는 `src=cp` 줄이 남는다. AA는 길안내 표시를 모두 지울 때만 빈 프레임을 `src=aa` 줄로 남긴다. AA가 보낸 차선은 `navdiag`와 `rich lanes=` 줄로 확인한다.

| 필드 | 뜻 |
|---|---|
| `len`, `b0`, `n` | 프레임 길이, `[0]`, `[1]` |
| `st`, `ar` | 앞 8개 차로의 `[3+k]`와 `[19+3k .. 21+3k]`. 16진수다. |
| `other` | 위에 들어가지 않은 0이 아닌 바이트. `위치:값` 형식이며 위치는 10진수, 값은 16진수다. 9번째 이후 차로도 여기에 남는다. |
| `out.st`, `out.b2`, `out.ar` | 단풍이 바꿔 보낸 프레임의 차로 상태, `[2]`, 화살표. `out.st`가 비어 있으면 차선을 지운 프레임이다. 앞 8개 차로만 남는다. |
| `gate=block` | 단풍이 막아서 계기판에 보내지 않은 순정 내비 프레임이다. 이 줄의 `st`와 `ar`를 화면에 나온 차선으로 읽지 않는다. |

1.0.3-r4까지는 같은 줄 끝에 프레임 전체를 16진수로 이어 쓴 `hex=`와 `after=`가 있었다. 이 길이가 인증 문자열을 막는 가림 조건과 같아 USB 파일에서는 줄 전체가 `<WITHHELD>`로 바뀌었다. 1.0.4부터 두 필드를 쓰지 않는다. 남은 필드로 원래 프레임을 다시 만들 수 있다. 이전 버전이 저장한 줄은 새 버전으로 내보내도 계속 가려진다. [왕복 시험](../../tests/core/test_roundtrip_lane_frame.py)

---

### 4.5 AA 차선 추정과 순정 복합 화살표

차선 추정 모드에서 휴대폰이 차선을 표시하지 않을 때, [GPM의 Rust 판정기](../../src/d-native/crates/d-aa/src/route_filter/lane.rs)는 전송에 성공한 주 안내의 방향과 원래 거리 측정 시각을 함께 넘긴다. [공유 규격](../../src/d-native/crates/d-common/src/lane_signal.rs)은 `sys.danpung.aaroute` 형식 3의 한 자리 값으로 도착과 방향 미확인, 완만한 회전과 급회전을 구별한다. 순정 내비가 보내는 거리와 차로 수, 주머니 차로, 화살표 배치는 순정 내비 소유다.

1. [교차로 판정기](../../src/d-native/crates/d-lanes/src/estimate.rs)는 주 안내 발신자, 세션, 측정 시각과 거리 차이를 확인한다. 일반 화살표에서 직진·좌·우·유턴 방향이 맞으면 그 결과를 우선한다.
2. 일반 화살표에서 해당 방향을 찾지 못한 경우 [복합 화살표 판독기](../../src/d-native/crates/d-lanes/src/lanes/junction.rs)가 주 안내의 표준 각도와 대조한다. `0e 0b 00`은 순서대로 270°와 225°, `15 12 00`은 45°와 90°다. 흰색 상태 `05`에서 정확히 한 가지가 맞을 때만 해당 가지를 강조한다. 두 번째 가지를 강조할 때에는 줄기를 흰색으로 남긴다. 보호 표시, 미확인 기호, 차로 위치, 회전교차로 출구 각도로는 추천을 만들지 않는다.
3. 도착 안내는 회전 방향을 주지 않는다. 목적지가 순정 교차로보다 50m 넘게 더 멀면 중간 직진은 흰색으로 두고 옆 방향을 흐리게 한다. km 단위로 반올림한 거리는 각각 100m의 여유를 더한다. 이미 판정한 같은 교차로에서만 20m의 변동을 허용한다. 거리 상승으로 다음 교차로가 시작되거나 정책이 바뀌면 다시 판정한다.

[호스트 회귀시험](../../tests/lanes/HostStockLanesTest.java)은 입력과 출력의 바이트, 정차 유지, 다음 교차로, 도착 전후 경계를 검사한다. 실제 계기판의 색과 가독성은 차량 확인 대상이다.

---

## 5. `EV_LANES=0x22` 콜백의 정보 손실과 보수적 처리 (`DanpungLegacyLanes.java`)

상위 `upstream.projection_tbt`가 `0x8006`을 해석해 GPM에 전달하는 `EV_LANES=0x22` 콜백은 공백 없는 16진 문자열 포맷이다. 앞 2글자는 차로 수(`00..08`), 뒤이어 차로당 8글자(`status` 2글자 + 화살표 슬롯 3개 각 2글자)가 이어져 총 길이는 반드시 `2 + 8 × n`이어야 한다. 빈 문자열 `""`과 `"00"`은 명시적 차선 지우기(`EMPTY`)로 처리된다. [기존 콜백 해석기](../../src/kr-lanes/DanpungLegacyLanes.java) · [기존 콜백 시험](../../tests/lanes/HostLegacyLanesTest.java)

### 5.1 왜 남은 화살표가 하나여도 추천색을 칠하지 않는가

상위 네이티브 파서는 한 차로 안의 여러 방향을 순회하면서 **하나라도 `is_recommended=true`이면 차로 전체 `status`를 `2`로 올린 뒤**, 지원하지 않는 방향 모양이나 4번째 이후 방향을 버린다. 실제 ARM 파서 바이너리에 합성 입력을 통과시킨 검증에서 **“비추천 직진(`shape=1, rec=false`) + 추천 우측 유턴(`shape=9, rec=true`)”**이 `0102010000`(차로 1개, `status=2`, 화살표 `01 00 00`)으로 축약되는 현상이 직접 확인됐다.

만약 Java가 “화살표가 직진 1개뿐이고 `status=2`이므로 직진이 추천”이라고 추론하면, **운전자에게 원래 비추천이었던 직진을 추천(하늘색)으로 잘못 칠하는 역전 오류**가 발생한다. 따라서 `DanpungLegacyLanes.parse()`는 `status == 2`인 모든 차로에서 화살표 수와 무관하게 `colors[size] = 1`(중립 흰색)을 기록하고 `preferredLanes++`, `ambiguousLanes++`, `recommendedDirections = 0`으로 진단 통계를 남긴다.

또한 `DanpungNavBridge.in()`은 모든 `EV_LANES` 콜백을 반드시 `DanpungLegacyLanes`로만 소비하고(`return false`), rich 경로가 표현 불가(`UNREP_*`)로 판정한 스텝을 손실된 레거시 콜백이나 순정 차선으로 대체하지 않는다.

| `DanpungLegacyLanes` 거부 사유 코드 | 상수명 | 거부 조건 |
|---:|---|---|
| `1` | `NULL_INPUT` | `text == null` (지우기가 아닌 입력 부재) |
| `2` | `LENGTH` | 홀수 길이, `> 66`자, 또는 `length != 2 + lanes * 8` |
| `3` | `HEX` | ASCII `0-9`, `a-f`, `A-F` 외 문자(공백·전각 숫자 포함) |
| `4` | `COUNT` | `lanes > 8` (`09`, `0A` 등) |
| `5` | `LANE_STATUS` | `status`가 `1` 또는 `2`가 아님 (`00`, `03` 등) |
| `6` | `ARROW` | 화살표 코드 `> 8` |
| `7` | `HOLE` | `00` 패딩 뒤에 `0`이 아닌 화살표가 다시 등장 (`01 00 02`, `00 01 00`) |
| `8` | `NO_DIRECTION` | 슬롯 3개가 모두 `00` (`0102000000`) |
| `9` | `ENCODING` | `DanpungPhoneFrame.lane()` 인코딩 실패 |

---

#### EV 개발 시험에서 다음 정차지의 충전 정보 확인

개발 모드에서 전기차 모듈과 AA 목적지 시험이 켜진 경우, 새 `0x8006`을 정상적으로 해석하면 `navdiag` 끝에 `evnext`를 추가한다. [상류 수신기의 Google 지도 관측](https://github.com/xwtk/projection.carplay-aa/blob/af206c3c08ccc7fbf3aa7fa3b58a3c396d1026d2/native/livepatch/nav_bridge.c#L700-L716)을 참고해 다음 정차지 한 곳의 필드 2 안에 있는 정수 필드 2를 [Rust에서 구분](../../src/d-native/crates/d-aa/src/nav_trace.rs)한다.

| `evnext` | 기록한 범위 |
|---|---|
| 0 | 확인할 수 있는 양수가 없음 |
| 1 | 1~50,000 |
| 2 | 50,000 초과. Google 지도가 W로 보낸 경우 급속 충전소 후보 |

다른 앱의 단위와 의미는 확인되지 않았다. 필드가 없을 때 두 번째 정차지나 앞선 경로의 값을 쓰지 않는다. 위치·목적지명·원시 정수는 이 진단에 남기지 않는다. 이 수치로 목적지 전송 성공을 판정하거나 프리컨디셔닝을 시작하지 않는다. `0x8007`에 충전 여부를 합성하지 않으며 차량 제어 조건도 바뀌지 않는다.

## 6. CarPlay iAP2 `0x5201` · `0x5202` · `0x5204` TLV와 각도 합집합

Apple CarPlay 경로 안내는 Android Auto와 달리 경로 상태(`0x5201`), 개별 회전(`0x5202`), 차로 안내 세트(`0x5204`)가 서로 다른 iAP2 메시지로 비동기 도착한다. 단풍의 `Iap2ServerApp` 훅은 `persist.danpung.cp.lanes`가 켜진 기본 상태에서 `RouteGuidanceDisplayComponent` 식별 정보에 `id=7 (MaxLaneGuidanceDescriptionLength=64)`과 `id=8 (MaxLaneGuidanceStorageCapacity=1)`을 추가하고, `HKMC_DiPO`의 `DanpungCpLaneSet`·`DanpungLane`이 도착한 차로 데이터를 검증·결합한다. `0.9.5-r5` 기준 단계별 입력·경계 관측은 의사결정에 개입하지 않는 [`DanpungCpInput`](../../src/kr-lanes/DanpungCpInput.java)(`cpdiag v=1`)과 [`DanpungCpRoute`](../../src/kr-lanes/DanpungCpRoute.java)(`0x5201`·`0x5202`·`0x5204` 구조 서명·미지 ID 기록) 도우미가 담당한다. [CP 차선 세트 관리자](../../src/kr-lanes/DanpungCpLaneSet.java) · [CP 타입 허용 훅](../../src/kr-lanes/hooks/dipo-r1-lane-types.smali.inc)

### 6.1 iAP2 메시지 3종과 핵심 항목 ID

| iAP2 메시지 | 역할 | 단풍이 읽는 주요 항목 ID |
|---|---|---|
| `0x5201` `RouteGuidanceUpdate` | 활성 경로 상태, 현재 회전·차로 인덱스, 거리 | `1`=RouteGuidanceState(`0` 비활성, `1` 안내 중, `2` 도착), `10`=현재 회전까지 정확한 거리(m), `13`=현재 회전 인덱스(스텝 변화 감지), `15`=Visible, `16`=LaneGuidanceCurrentIndex, `17`=LaneGuidanceTotalCount, `18`=LaneGuidanceBeingShownInApp |
| `0x5202` `RouteGuidanceManeuverUpdate` | 회전 유형, 주행측, 교차로 형식, 진출 각도, 연결 차로 | `1`=ManeuverIndex, `11`=ExitAngle(signed), `12`=LinkedLaneGuidanceInfoIndex (DiPO `e/v`의 `DM/DR/DS/DU/DV`에 반영) |
| `0x5204` `LaneGuidanceInformation` | 차로 세트 1개(최대 8차로)의 방향·강조 각도 | 상위 `0`=Component(무시), `1`=LaneGuidanceIndex(`1/2/4B` unsigned `<=65535`), `2`=LaneInformation 블롭 반복(`type=11`, `MAX_BLOB=4096B`), `3`=DescriptionText(무시) |

> **직접 거리 우선과 제한적 구간 보완(`stage=14 derived=1`):** 현재 회전까지 직접 받은 미터 값(item 10, 명시적 `0` 포함)을 계기판과 HUD 근접 막대에 우선 적용한다. 그 값과 현재 거리 표시 문자열이 모두 빠지면 활성 세션의 선택된 회전 `0x5202`에서 새로 받은 구간 거리·미터 단위·표시 숫자가 일치하는지 확인하고, 시작점을 확인한 구간에서만 경로 잔여 거리의 감소분을 빼서 현재 거리를 추정한다(경로 재탐색이나 구간 소진 시 추정 중단, 진단 `stage=14 derived=1`). [CarPlay 거리 처리](../../src/kr-lanes/DanpungCpStandard.java) · [길안내 렌더링 §4.2](guidance-rendering.md)

#### 개발판의 주 안내 브리지 준비와 지연 판독

[DCore의 주 안내 작업자](../../src/d-native/crates/d-core/src/climate/primary.rs)는 새 브리지의 최초 응답과 클라이언트 접속을 한 루프에서 기다린다. 최초 응답이 불완전한 동안에는 새 요청을 대기열에 쌓지 않는다. 클라이언트는 아직 요청을 쓰기 전이므로 로컬 경로를 쓸 수 있다. 준비 25ms와 전체 75ms는 [클라이언트](../../src/d-native/crates/d-projection-ipc/src/tbt.rs)의 기한이다. 독립 브리지의 응답 기한은 전송 단계에서 35ms다.

개발판 `0.9.9-r1`의 DCore는 준비 응답을 주기 직전의 전원 세대와 요청 전체를 받은 직후의 전원 세대를 대조한다. PhoneProjection이 정지를 확인해 세대를 바꿨거나 정지 상태가 확인되면, 아직 독립 브리지에 전달하지 않은 이전 회전과 소거를 거부한다. 이 경우 `denied`에 포함하고 앱에 코드 4를 보낸다. 앱은 이를 JNI 결과 −2로 해석해 로컬 재전송과 성공 처리를 모두 생략한다. 다음 새 요청은 바로 시도할 수 있다. 뒤늦은 응답은 기한을 넘겼으므로 여전히 결과 불명이다. 세대가 누락된 것만으로는 취소하지 않는다. 이미 독립 브리지에 전달한 요청의 결과나 순정 HUD 처리는 이 검사로 바꾸지 않는다.

전송 이후 결과가 불명확하면 같은 안내를 재전송하지 않는다. 시스템 정보의 `tbt_primary.unknown_seq`는 해당 자식의 요청 순번, `unknown_ack_bytes`는 수신한 응답 바이트 수, `unknown_client_write`는 결과 한 바이트를 클라이언트 소켓에 썼는지를 뜻한다. 세 값만으로 차량 표시 성공 여부를 판정할 수 없다. [부분 응답·과거 순번·전송 지연 시험](../../tests/porting/test_tbt_primary.py)

수동 기록이 이어지는 동안 전원을 껐다 켜거나 DCore가 다시 시작되면 같은 부팅과 같은 기록 표식에 저장된 집계와 마지막 응답 불명 정보만 읽는다. 이전 요청 본문과 송신 권한은 복원하지 않는다. 다른 기록의 집계, 잘린 필드, 범위를 벗어난 값은 버린다. 이전 형식의 짧은 기록은 원래 필드만 사용한다. 강제 종료 직전 디스크에 저장되지 않은 집계는 유실될 수 있다.

#### 개발판의 CarPlay 주 안내 판정

`0.9.9-r1`은 CarPlay 주 안내(TBT)의 회전 형상·거리·구간 진행 판정을 Rust로 옮겼다. [DanpungCpTurn](../../src/kr-lanes/DanpungCpTurn.java)은 현재 안내 구독, 경로·회전 객체, 컴포넌트와 인덱스가 일치하는지 확인한다. [DanpungCpStandard](../../src/kr-lanes/DanpungCpStandard.java)는 이 확인 결과와 각도·거리·경과 시간을 [`libDWireless.so`의 JNI 진입점](../../src/d-native/crates/d-wireless/src/lib.rs)에 숫자로 넘긴다. Rust는 호출마다 판정값만 반환한다. DiPO가 구간 시작값과 이전 출력 이력을 보관하며, 순정 계기판 호출이 성공한 뒤에만 해당 출력을 소유한 것으로 기록한다.

DiPO는 같은 순정 필드를 반복 조회할 때 선언을 최대 128개까지 재사용한다. 선언 클래스와 이름이 모두 일치할 때만 현재 객체에서 값을 읽는다. 정수는 `int`와 `Integer`만 받는다. 이름이 고정된 구독 검사 메서드는 조회에 성공한 경우에만 선언을 보관하고 매 이벤트에서 다시 호출한다. 거리, 회전 객체, 안내 권한, 토큰의 유효성은 저장한 선언으로 대신 판단하지 않는다. [다른 클래스·이름 충돌·동시 읽기 시험](../../tests/lanes/HostCpLookupTest.java)

[DanpungCpRoute](../../src/kr-lanes/DanpungCpRoute.java)는 DiPO와 iAP2에서 순정 메시지 접근 메서드의 선언만 최대 32개까지 재사용한다. `getObjItem(int)`만 위치를 전달하고 나머지는 인자 없이 호출한다. 같은 메시지에 항목이 추가되거나 getter가 예외 뒤 정상으로 돌아온 경우에도 목록과 배열은 다시 읽는다. 항목 수 제한과 중복·자료형·거리 범위 검사는 계속 적용한다.

| Rust 판정 | 적용 조건 |
|---|---|
| [회전 형상과 아이콘](../../src/d-native/crates/d-wireless/src/tbt_turn.rs) | 유효한 순정 아이콘을 우선한다. 순정 아이콘이 비고 회전 유형도 미분류(`DM=0`)이면 안내 중인 일반 교차로에서 주행측과 `0x5202` 항목 11의 진출 각도가 확인돼야 한다. 정규화한 각도의 절댓값이 68°~120°이고 현재 회전의 양수 거리가 직접 확인되거나 구간에서 계산된 경우에만 좌우 방향을 보완한다. |
| [구간 진행과 통과](../../src/d-native/crates/d-wireless/src/tbt_progress.rs) | 시작점을 확인한 구간에 새 회전 상세를 결합할 때 수신 후 5초 이내인지 검사한다. 경로 잔여 거리가 3,154 m에서 3,100 m로 바뀌어도 반올림만으로 40 m 앞의 회전을 지났다고 판정하지 않는다. 이후 3,090 m처럼 정밀한 값으로 통과를 확인한다. |
| [거리와 표시 이력](../../src/d-native/crates/d-wireless/src/tbt_distance.rs) | 같은 회전의 검증값은 확인 시점부터 10초 이내에만 재사용한다. 반올림으로 파생 거리가 무효가 되면 이미 출력한 동일 회전의 소유권과 형상이 유지될 때만 방향을 최대 180초간 유지한다. 이때 거리·게이지를 갱신하지 않고 근접 막대를 내린다. 반복 입력으로 보류 기한을 늘리지 않는다. |
| [표시 거리 검증](../../src/d-native/crates/d-wireless/src/tbt_display.rs) | 1.0.2-r0에서 항목 11의 십진수 자릿수와 항목 12의 단위로 반올림 간격, 정확한 거리와의 일치 여부와 상한 초과를 판정한다. 숫자 0은 별도 유효값으로 다룬다. |

`0.9.9-r3`부터 미분류 회전의 근접 AR 표시(`type=13`)는 **원본 각도로 위 조건을 검사한 뒤** 가장 가까운 45° 방향을 사용한다. 절댓값 68°~112°는 좌 270°·우 90°, 113°~120°는 좌 225°·우 135°를 보낸다. 예를 들어 `−120°`는 원거리 좌회전 아이콘 70을 유지하고 근접 화면에는 225°를 보낸다. `−121°`는 허용 범위 밖이므로 보완하지 않는다. 원본 진출 각도와 차로 정보, 유형이 명시된 회전과 회전교차로의 각도 처리는 그대로 유지한다. [ARM 호출 시험](../../src/d-native/guest/wireless.c) · [DiPO 호출 시험](../../tests/core/test_dipo_owner.py)

표시 문자열만 있거나 이전 거리만 재사용할 때는 방향을 새로 추정하지 않는다. 보완한 방향은 다음 메시지에 물려주지 않는다. JNI를 사용할 수 없으면 구독·인덱스 검사를 통과한 순정 아이콘을 그대로 돌려준다.

가령 `0.1 km`와 `0.10 km`는 모두 100m다. 전자는 100m 단위로 반올림한 표시일 수 있고 후자는 더 세밀하다. 마일은 `.25`와 `.75`도 반올림 표기로 본다. [경로 메시지 판독기](../../src/kr-lanes/DanpungCpRoute.java)는 앞뒤 공백을 제외한 16자까지의 음이 아닌 십진수만 받아들이고 뒤쪽 0의 개수를 보존한다. 표시값과 단위는 같은 메시지에 하나씩 있어야 한다. 문자열과 순정 객체는 앱에 남고, JNI 연산 94에는 지점까지의 거리, 단위, 소수 자릿수와 숫자 부분만 전달한다. 판정 기능이 응답하지 않으면 보정 근거로 사용하지 않는다. 정확한 거리가 0m인데 표시값이 양수이거나 그 반대이면 오차 범위 안이어도 일치로 보지 않는다.

이 판독기는 DiPO와 iAP2 두 앱의 공통 코드다. 패키지 [조립 단계](../../toolchain/chain/dex_stages.py)부터 AA와 순정 내비 앱에 포함하지 않는다. [최종 DEX 대조](../../tests/porting/test_dex_closure.py)에서는 두 앱 모두 자기 프로세스에 있는 무선 정책 JNI를 참조하는지 확인한다. iAP2가 DiPO의 경로 객체를 읽거나 계기판을 직접 제어하는 일은 없다.

회전 인덱스가 바뀌어도 직전 거리 29 m가 그대로 들어오고 새 구간 길이가 1,500 m라면 새 회전까지 29 m라고 즉시 표시하지 않는다. [거리 전환 시험](../../src/d-native/crates/d-wireless/src/tbt_distance.rs)처럼 인덱스가 앞으로 진행하고 새 구간이 직전 거리의 두 배 이상이면서 100 m 이상 더 길면, 다른 거리가 오거나 1,500 ms 뒤 명시적인 목록으로 다시 확인될 때까지 기다린다. 이전 인덱스로 되돌아온 목록이 같은 거리를 반복하면 재확인 간격은 250 ms다.

거리의 출처는 주 안내 기호와 별도로 검사한다. 기호가 없으면 같은 세션과 컴포넌트에서 직전 CP 주 안내를 정상적으로 지운 기록과 현재 회전의 직접 거리가 모두 있을 때만 기존 `sendHudDist`로 HUD 거리 칸을 갱신한다. 첫 안내부터 기호가 불분명하거나 AA가 표시를 인수한 경우에는 이 경로를 열지 않는다. 실제 전송이 끝난 뒤에만 거리 칸을 정리할 권한이 생긴다. 거리만 보낸 상태에서는 주 안내를 지우지 않는다.

기록이 켜져 있으면 [`cpdiag v=1`](../../src/kr-lanes/DanpungCpInput.java)의 두 단계를 같은 `comp`·`index`로 대조한다. 동일한 판정의 반복은 생략하므로 행 수를 출력 횟수로 해석하지 않는다.

- `stage=15`는 아이콘 입력·출력(`in`, `out`)과 판정 이유를 기록한다. `why`는 0 통과, 1 구독·회전 목록 검증 실패 또는 이전 목록 보류, 2 거리 미확인, 3 주 안내 아이콘 없음, 4 기존 방향 보류다. `kind`는 0 미확정, 1 직접 거리, 2 이전 검증값, 3 구간 파생, 4 표시값·단위 쌍, 5 명시적 도착이다.
- `stage=14`는 주 안내 출력 후 단계나 거리 출처가 바뀔 때 경로 잔여 거리(`rem`)와 현재 회전 거리(`m`)를 기록한다. `derived=1`은 구간에서 계산한 거리를 썼다는 뜻이다. [기본 로그 필터](../../src/d-native/crates/d-core/src/logd/basic.rs)와 [주 안내 호스트 시험](../../tests/lanes/HostCpStandardTest.java)에서 필드 범위와 중복 생략을 확인할 수 있다.

#### 경로 종료와 차선 전송 순서

DiPO는 승인된 `0x5201`을 순정 경로 처리기에 전달한 뒤 `DanpungCpLaneSet.route`를 호출한다. [상류의 차선 수명 검토](https://github.com/xwtk/projection.turn-by-turn/blob/8f16ab0b5e44e6e6f3b1c4f4474e97fb6b5d0b01/docs/ar-hud-atlas.md#11-lane-guidance-p)를 대조해 다음 경계를 [Rust 차선 상태](../../src/d-native/crates/d-lanes/src/cp_sets.rs)와 [DiPO 브리지 시험](../../tests/lanes/HostCpStandardTest.java)에 반영했다.

- `0x5201`을 처음 분류할 때 [Rust 판독기](../../src/d-native/crates/d-wireless/src/tbt_packet.rs)가 같은 항목으로 주 안내와 차선 전용 갱신을 함께 판정한다. 순정 판독기가 다음 항목에서 배열을 재사용해도 처음 확인한 대상만 적용한다. 차선 전용으로 명시한 대상은 모두 활성 상태여야 한다. 대상이 없으면 현재 구성 요소를 포함한 전체 경로가 활성 상태일 때만 허용한다. 차선 전용 응답은 주 안내의 유지 시간을 갱신하지 않는다.
- 첫 경로의 `0x5204`는 순서가 앞서도 저장한다. 표시하려면 안내 상태 1~3, 현재 번호와 표시 허용이 모두 필요하다. 현재 번호를 확인한 뒤에만 번호가 없는 바이트 형식의 세트를 임시로 연결한다.
- 경로 종료(상태 0)는 현재 번호·표시 여부·회전·차선 캐시를 함께 폐기한다. 지연된 `0x5204`에 경로 세대가 없으므로 새 안내 상태가 오기 전에는 저장하지 않는다. 이 구간에 다음 경로의 첫 차선이 먼저 오면 다시 수신할 때까지 비게 된다. 직전 물리 소거가 실패했다면 같은 소유자에게만 재시도한다.
- 연결 교체와 안내 비활성화는 판독 중인 객체와 전송 직전 배열에도 적용한다. 순정 그룹 형식(Type 13)은 같은 계기판 객체에서 호출이 끝나야 표시를 기록하고, 숨길 때 한 번 소거한다. 바이트 형식(Type 11)의 원시 행을 그룹의 표시로 재사용하지 않는다.
- `cpdiag`의 `stage=10`에 찍히는 수신 번호·연결 번호·행 수·판정과 `stage=6`의 전송 직전 허용 여부(`gate`)를 나눠 확인한다. `act=8`은 늦은 세트다. 차량의 실제 표시는 별도로 확인한다. 경로 상태만으로 개별 차선 각도를 받았다고 판단할 수 없다.

### 6.2 `0x5204` 내부 차로 블롭의 빅엔디언 TLV와 `Uint8` / `Int16` 타입 경계

`0x5204`의 상위 항목 `id=2` 안에 들어 있는 각 차로 블롭은 빅엔디언(네트워크 바이트 순서) 4바이트 헤더 `[u16 length(헤더 포함)][u16 inner_id]` 뒤에 폭 `1`, `2`, `4`바이트 값이 붙는 중첩 TLV 구조다.

```text
00 05 00 01 02        len=5 (hdr 4 + val 1), inner_id=1 (Status)          -> unsigned 0x02 (Preferred)
00 06 00 02 00 00     len=6 (hdr 4 + val 2), inner_id=2 (LaneAngle)       -> signed Int16 0x0000 (0°, 직진)
00 06 00 03 ff a6     len=6 (hdr 4 + val 2), inner_id=3 (HighlightAngle)  -> signed Int16 0xFFA6 (-90°, 좌회전)
```

| 내부 TLV ID | 의미 | 부호 처리(`DanpungCpLaneSet.value`) | 허용 횟수 / 제약 |
|---:|---|---|---|
| `0` | Position (차로 위치) | Unsigned (진단 `stage=11` 기록 전용, 의사결정 미사용) | 차로당 최대 1회 (`WHY_POSITION=9`) |
| `1` | Status (`0` 비적합, `1` 가능, `2` 선호) | **Unsigned** (`width 1/2/4`, 음수 확장 시 `Integer.MAX_VALUE`) | 차로당 최대 1회 (`WHY_DUPLICATE=15`) |
| `2` | `Angles` (일반 진행 가능 각도) | **Signed** (`width=1 -> byte`, `width=2 -> (short)u16`, `width=4 -> int`) | 차로당 최대 3개 (`WHY_ANGLES=2`) |
| `3` | `HighlightedAngles` (강조 추천 각도) | **Signed** (`-180..+180°`, 호환상 `0..360°` 허용) | 차로당 최대 3개 (`WHY_ANGLES=2`) |

V039 순정 `Iap2NotiMsg` 프레임워크의 `ParamType` 계약은 `Int16 = 1`, `Uint8 = 4`, `Uint16 = 5`, `Enum = 8`, `Bytes = 11`이다. 기존 `laneOne` 경로는 `5(Uint16)`와 `8(Enum)`만 허용해 실제 iOS가 보내는 부호 있는 16비트 각도(`Int16=1`)와 1바이트 상태(`Uint8=4`)를 탈락시키는 결함이 있었다. 단풍의 `dipo-r1-lane-types.smali.inc`는 이를 무차별 개방하지 않고 **필드 한정으로 `id=2, 3`(각도)에만 `ParamType=1(Int16)`, `id=1`(상태)에만 `ParamType=4(Uint8)`를 추가**해 부호 없는 값을 부호 있는 각도로 오해석하는 사고를 막았다.

### 6.3 `Angles(2) ∪ HighlightedAngles(3)` 합집합과 45° 섹터 변환

Apple CarPlay `CPLane` API(`primaryAngle` / `secondaryAngles`) 계약상 강조 각도는 일반 각도 목록에 중복 포함되지 않을 수 있다. 이전 `cpLane` 구현은 일반 각도 배열만 순회한 뒤 강조 표식을 덧칠했기 때문에, 일반 `0°`·강조 `-90°`(또는 `90°`)가 분리 전달되면 추천 회전 화살표 자체가 프레임에서 사라지는 결정적 손실이 발생했다.

`DanpungLane.cpLane()`은 `pass=0 (angles)`와 `pass=1 (highlights)` 두 패스로 **합집합**을 구축하고, `pass=1`에서 일치하는 화살표 코드에 `ARROW_HIGHLIGHT (0x100)` 비트를 설정한다. 합집합의 서로 다른 화살표가 3개를 넘거나(`reason=2`), 유효 각도 범위(`-180..360°`)를 벗어나거나(`reason=1`), 화살표가 0개이거나(`reason=3`), 입력 배열이 `CP_MAX_ANGLES=64`를 넘으면(`reason=4`) `CP_INVALID`를 붙여 프레임 전체를 비운다(부분 절단 금지).

| 정규화 각도 (`-180..+180°`) | `DanpungLane.icon()` 코드 | 방향 의미 |
|---:|---:|---|
| `-22° .. +22°` | `1` | 직진 |
| `+23° .. +67°` / `-67° .. -23°` | `2` / `8` | 우측 약간 / 좌측 약간 |
| `+68° .. +112°` / `-112° .. -68°` | `3` / `7` | 우회전 / 좌회전 |
| `+113° .. +157°` / `-157° .. -113°` | `4` / `6` | 우측 급 / 좌측 급 |
| `+158° .. +180°` 또는 `-180° .. -158°` | `5` | 유턴 |

**강조 여부별 색상 규칙(`0.9.5-r4` 복합 차선 반영):**
- **경로 밖 차로 (`status=0`):** 회색으로 표시한다.
- **경로 안 차로 (`status=1, 2`, 유효한 방향 강조 존재 시):** 미강조 방향은 회색으로, 강조 방향은 가능 차로(`status=1`)에서 흰색·추천 차로(`status=2`)에서 청색으로 표시하며, §4.2–§4.3의 복합 쌍 코드 및 회색 가림 보정 규칙을 함께 적용한다.
- **강조 정보 부재 및 빈 슬롯:** 유효한 강조 정보가 없으면 흰색을 유지하고, 빈 화살표 슬롯에 붙은 강조 비트는 무시한다.

### 6.4 인덱스 저장소와 네이티브 생산자(`libiap2session.so`) TLV 경계 검증

**1.0.2-r0 개발판의 차선 입력**에서 [DiPO](../../src/kr-lanes/DanpungCpLaneSet.java)는 순정 항목의 형식을 먼저 확인하고 바이트 배열인 경우에만 내용을 읽는다. 한 메시지에서 최대 8개 차선에 [작업 배열](../../src/kr-lanes/DLanesBridge.java) 하나를 재사용한다. [Rust 판독기](../../src/d-native/crates/d-lanes/src/lanes/cp_blob.rs)는 차선당 최대 4,096바이트의 길이·ID·값을 읽어 일반 화살표와 추천 화살표를 합친다. 같은 방향의 추천은 기존 화살표에 강조를 더한다. 서로 다른 네 번째 화살표, 잘못된 각도 또는 잘린 항목이 있으면 전체 메시지를 거절한다.

모듈을 처음부터 쓸 수 없으면 기존 Java 판독기가 한 메시지 전체를 처리한다. 도중에 JNI 읽기·쓰기가 실패하면 두 경로의 결과를 섞지 않고 표시를 보류한다. [두 경로 비교 시험](../../tests/lanes/HostCpBlobTest.java)은 58,353개 합성 메시지의 차선별 결과, 진단값, 거절 사유, 항목 조회 횟수를 이전 개발판 및 두 판독기 사이에서 대조한다. [ARM 경계 시험](../../src/d-native/guest/lanes.c)은 잘못된 출력 길이와 읽기·쓰기 예외도 확인한다.

`DanpungCpLaneSet`은 최대 `MAX_SETS=8`개의 차로 세트를 인덱스와 함께 보관한다. `collect()`는 다음 회전용 세트가 미리 도착해도 현재 인덱스(`cur`)와 다르면 저장만 하고 `-1`을 반환하며(`ACT_HOLD`), 결코 `0`을 반환해 현재 표시 중인 차선 띠를 지우지 않는다. 이후 `0x5201`이 도착하면 `route()` → `decide()`가 `state != 0 && shown == 1 && cur >= 0`과 인덱스 일치를 확인해 `ACT_SEND` 또는 `ACT_CLEAR`를 결정한다. 15종 전체 메시지 거절 사유(`WHY_LANES=1 .. WHY_DUPLICATE=15`) 중 하나라도 발생하면 해당 메시지의 어떤 차로도 저장하지 않는다.

다만 이 검사는 Android 객체·Parcel이 이미 생성된 **Java 소비자 계층**의 방어다. 앞단 네이티브 `libiap2session.so` 생산자(`danpung.iap2_theme_climate_pair_r5`, `223,792 B`, `out_md5=a2a52f9d`, `output_sha256=a404ab6e…`, `src/kr-cptheme/native/item_span.{c,h}`)는 상위/하위 TLV 항목 길이·잔여 버퍼 경계 검증(`dp_validate_lane_guidance`)과 테마·공조 쌍 승인을 통합해 수준 ①(C99 ASan/UBSan)과 수준 ②(ARM ELF32 ABI/클린룸 재현) 검증을 마쳤으며, `0.9.4-r5`에서 도입되어 후속 `0.9.5-r5`에서도 `.lpd` 대신 `bin/lp-native-porter`(`files/native-porter/iap2-session/`)로 공식 V039 프로필 4종(`neev`·`ax1`·`nx4`·`ceev`) 모두에 동일하게 배포된다(구형 미수정 결함 델타 `a3e880b0…`는 `HELD_DELTAS`로 영구 차단). 실차 확인(수준 ③·④)은 국내형 아이오닉 5(`NEEV`)에서만 수행했으며, 직전 `0.9.4-r5` 정차·주행 이력에서 13/13 마운트와 무선 CarPlay 2세션 연결·테마/공조 승인·우회전 근접 막대 출력·크래시 0건이 확인되었고 후속 `0.9.5-r5`는 `NEEV` 정차 설치·무결성·진단 확인까지 완료했다(주행 시험, `0x5204` 차선 Parcel 왕복 단독 검증 및 `AX1`·`NX4`·`CEEV` 등 타 차종[수준 ①·② 설치 지원 단계]의 실차 테스트는 별도 대기 상태다; [네이티브 변경 근거](modifications/native-config-and-runtime.md) · [검증 한계](verification.md)).

---

## 7. 3-코퍼스 실증 대조 및 재현 실습

차선이 계기판에 보이지 않을 때 **① 휴대전화가 와이어에 차선 필드를 넣었는가**, **② 단풍 파서가 복원했는가**, **③ 계기판 인코더·게이트가 통과시켰는가**를 분리해 관측해야 한다. 아래 표의 분모는 모두 수신된 `0x8006` STATE 메시지 수이며, 차량 수나 지도 앱 전체의 지원율을 뜻하지 않는다.

| 관측 코퍼스 | 차선 필드 존재 STATE / 전체 | 확인된 구조 및 해석 결과 |
|---|---:|---|
| 국내 Gen5W 분석 표본 (서드파티 AA 내비) | **0 / 416** | `DanpungNav.Diagnostics` 구조 스캔 기준 스텝 내 관찰 필드 합집합은 `1(Maneuver)·2(Instruction)·4(Roads)`뿐이며 알려진 차선 필드 `3`이 `0`건이었다(2026-11-06 차량 2회차 `151 + 245`건 포함, `scan=1, unknown=0, overflow=0, gate=1`). |
| 공개 VW MIB3 (`open-android-auto`) | **34 / 46** | 46건 모두 단풍 `DanpungNav` 수락. 차선 필드가 있는 34건 전부가 비어 있지 않은 81B `0xF1` 프레임으로 변환됐다(`maxLanes=4, maxRecommended=1`). |
| 공개 DHU `active-navigation` | **0 / 18** | 18건 모두 단풍 `DanpungNav` 수락. 차선 필드가 없어 프레임 생성 대상 스텝이 `0`건이었다. |

### 7.1 계기판 영상 스트림 가설 반증과 폰 측 AndroidX 경로 분석

- **영상 채널 가설 반증**: 공개 VW MIB3 캡처는 별도 계기판 영상 채널 없이 **MAIN 영상 채널만으로도** 구조화 차선(34/46)을 수신했다. 반대로 공개 DHU `active-navigation` 캡처는 **별도 CLUSTER 영상 구성이 있었는데도** 구조화 차선이 `0/18`이었다. 따라서 “별도 계기판 영상 채널이 있어야 구조화 차선이 온다”는 주장과 “영상 채널만 추가하면 구조화 차선이 생긴다”는 주장 모두 관측 사실과 어긋난다. (휴대전화·앱·경로를 통제한 비교는 아니므로 특정 제조사나 앱의 우열로 일반화하지 않는다.) [VW 공개 표본](https://github.com/mrmees/open-android-auto/tree/61eab61c5f9968154ff1a80faa8c0a427b208479/captures/oem-vw-mib3oi-2026-04-06) · [DHU 공개 표본](https://github.com/mrmees/open-android-auto/tree/61eab61c5f9968154ff1a80faa8c0a427b208479/captures/active-navigation)
- **폰 측 `updateTrip` 경로 분석**: AndroidX `Step`은 의미 차선 목록(`addLane`)과 화면 카드 그림(`lanesImage`)을 분리해 정의한다. 검토한 Android Auto 17.9·18.0의 AndroidX `NavigationManager.updateTrip` 처리 경로에서는 `Step`의 차선·차선 그림을 센터 화면 카드 구성에 사용하면서도, 차량 계기판용 회전 이벤트를 조립할 때 같은 차선 목록을 복사하지 않는 경로가 확인됐다. 뒤 단계 직렬화기가 이미 채워진 차선 목록을 `0x8006`에 실을 수 있더라도, 이 입력 경로를 탄 앱의 계기판 메시지는 차선 필드가 비어 나간다. 이는 해당 빌드·경로에 대한 분석이며 다른 공급자 경로나 CarPlay 차선 송신(국내 CarPlay 티맵 차선 정상 수신)까지 일반화하지 않는다. [AndroidX Step 모델](https://developer.android.com/reference/androidx/car/app/navigation/model/Step) · [AndroidX LaneDirection 모델](https://developer.android.com/reference/androidx/car/app/navigation/model/LaneDirection) · [NavigationManager API](https://developer.android.com/reference/androidx/car/app/navigation/NavigationManager)

### 7.2 재현 명령과 기대 출력

저장소 루트에서 아래 명령을 실행하면 본문의 AA 명시적 추천·추천 생략·차선 부재·`EV_LANES` 중립·2-스텝 거리 귀속·연속 스텝 거리 초기화·CarPlay 합집합·분기 그림 선택까지 모든 숫자를 실제 단풍 클래스로 검증한다.

```sh
python -B docs/technical/examples/run.py
```

```text
AA/explicit  n=1 status=0e arrows=07 01 00
AA/absent  n=1 status=06 arrows=07 01 00
AA/no-lane  primary=0 lane=-1
AA/legacy  n=1 status=01 arrows=01 00 00
AA/two-steps  current=0 primary=1 lane=1 meters=[120,-1]
AA/changed-step  meters=-1
CP/union  n=1 status=0e arrows=07 01 00
CP/junction  highlight=true next=-1 picture=[10193,10194] reason=0
CP/junction  highlight=true next=23 picture=[10168,10170] reason=0
CP/junction  highlight=false next=-1 picture=[-1,-1] reason=15
```

`open-android-auto` 커밋 `61eab61c5f9968154ff1a80faa8c0a427b208479`의 `captures` 폴더를 준비해 `--public-samples` 옵션을 주면 공개 2-코퍼스 집계도 동일 코드로 재계산할 수 있다. (입력 순서를 재생해 STATE 본문 해석과 프레임 생성만 검증하며, 차량 타이밍·화면 게이트·바인더 호출·픽셀 렌더링은 대상 차량 확인 영역이다.)

```sh
python -B docs/technical/examples/run.py --public-samples /path/to/open-android-auto/captures
```

```text
VW   STATE=46 accepted=46 withLane=34 withFrame=34 maxLanes=4 maxRecommended=1
DHU  STATE=18 accepted=18 withLane=0 withFrame=0 maxLanes=0 maxRecommended=0
```

다음 장에서는 해석이 끝난 회전·각도·차선 데이터가 계기판 회전 코드, CarPlay 부분 갱신 기하 유지, 고속도로 분기 그림, 그리고 정차 계기판 능력 프로브로 어떻게 이어지는지 살펴본다. [길안내 렌더링과 회전 매핑](guidance-rendering.md) · [상태 전이·소유권·AR 거리 막대](system-lifecycle.md)

## 개발 소스의 AA 배터리 정보 공유

EV 모듈이 설치된 차량의 개발 모드에서만 명시적으로 켤 수 있다. 기본은 꺼짐이며, 켠 뒤 AA를 다시 연결해 새 서비스 목록을 교환한다. 센서 서비스 3에서 잔량·주행가능거리(유형 6)와 확인된 잔여 전력량·배터리 용량(유형 23)을 지원 범위에 맞춰 알린다.

일부 휴대전화는 기본 센서들만 요청한다. 이때 단풍은 유효한 센서 채널에서 첫 순정 센서 묶음이 나가거나 서로 다른 순정 센서 요청 두 개가 확인되면 최근 측정값을 한 번 보낸다. 거부된 전송은 2초 이상 지난 다음 전송 기회에 한 번 더 시도할 수 있다. 폰이 명시적으로 구독해야 이후 갱신을 보낸다. 순정 요청 처리는 계속 순정 측이 맡는다. 새 연결, 공유 해제 및 재허용 뒤에는 기존 구독을 넘겨받지 않는다. 전송을 위해 휴대전화의 요청이나 응답을 만들어 내지 않는다.

같은 연결에서도 센서 목록을 다시 협상하면 이전 목록의 구독은 끝난다. 목록을 요청할 때 이미 처리 중인 센서 읽기가 있어 순정 목록만 보냈다면 다음 목록에 배터리 항목을 다시 알릴 때까지 전송하지 않는다. 응답 확인과 데이터 전송 사이에 목록이 바뀌면 뒤의 데이터를 보내지 않는다. 반대로 송신 큐가 이미 수락한 초기 측정값은 한 번으로 기록하고 중복 전송하지 않는다.

`aagal v=2`의 `offer`는 알린 항목, `sub`는 실제 구독, `seed`는 초기 전송에 성공한 항목을 나타낸다. 각각 잔량 계열 1과 전력량 계열 2를 더한 값이다. `seen`은 순정 요청 1과 송신 기회 2를 더한 값이다. `tx`는 차량의 송신 큐가 수락한 데이터 건수다. `txsoc`는 마지막으로 수락한 표본의 잔량을 0.001% 단위로 나타내고, `-1`은 해당 표본이 없다는 뜻이다. 지도 앱의 수신과 화면 표시는 별도로 확인한다.

[AA 센서 상태](../../src/d-native/crates/d-aa/src/gal/mod.rs) · [값과 단위](../../src/d-native/crates/d-aa/src/gal/energy.rs)
