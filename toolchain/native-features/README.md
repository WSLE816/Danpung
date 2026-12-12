# ARM 네이티브 기능 빌드

Core와 iAP2의 Thumb 트램펄린, iAP2 차선 길이 검사 C 코드를 독립적인 ARM ELF로 묶어 변경 결과를 비교할 수 있다. 입력은 이 저장소의 소스와 Zig 0.17.1이다. 컴파일러를 PATH에 두거나 실행 파일 경로를 `--zig`로 지정한다.

```sh
python3 -B toolchain/native-features/build.py --zig zig --out build/native-baseline --reference toolchain/native-features/reference.json
python3 -B toolchain/native-features/build.py --zig zig --out build/native-edited
```

첫 번째 명령은 수록한 기준과 결과를 대조한다. 두 번째 명령은 기능을 수정한 뒤 새 기준 후보를 만든다. 두 결과의 `reference.json`에서 구성 요소별 코드 크기와 SHA-256을 확인한다. ELF에는 디버깅·분석용 기호가 있으며 결과 JSON은 코드와 읽기 전용 데이터를 합한 섹션만 해싱한다.

| 기능 | 수정 위치 | 확인할 경계 |
| --- | --- | --- |
| CarPlay Core | [Thumb 진입점](../../src/kr-cpclimate/native/seg.S) · [연결 진입점](../../src/kr-cpclimate/native/link_seg.inc) · [Rust 세션 처리](../../src/d-native/crates/d-carplay/src/arm/session.rs) | Core 조각은 2,144 B다. 별도 DSO가 승인 정책과 VSPI 카탈로그를 처리한다. |
| iAP2 | [Thumb 진입점](../../src/kr-cptheme/native/seg.S) · [TLV 경계 검사](../../src/kr-cptheme/native/item_span.c) · [Rust 테마 처리](../../src/d-native/crates/d-carplay/src/arm/iap2.rs) | iAP2 조각은 680 B다. DSO를 바인딩하기 전에도 차선 TLV 경계를 확인한다. |
| AA 내비게이션 표시 | [transport.S](../../src/kr-aanav/transport.S), [DanpungNav.java](../../src/kr-lanes/DanpungNav.java) | 네이티브 전달 규약과 Java의 메시지 파서가 짝을 이룬다. 호스트의 `NavigationMessageTest`로 가상의 메시지를 입력해 결과를 확인한다. |
| 유선 문자 처리 | [utf8_prefix.S](../../src/kr-wired/utf8_prefix.S) | 입력 길이가 경계를 넘을 때 UTF-8 코드 포인트 중간을 자르지 않는지 확인한다. |
| AAC 변환 | [ev6aac.c](../../src/ev6aac/ev6aac.c), [converter.S](../../src/ev6aac/converter.S), [build_ev6aac.py](build_ev6aac.py) | `--verify`로 ARM helper와 다섯 조각을 각각 두 번 재조립해 지문을 비교한다. 선택 프로필은 차량 순정 Utils, FDK, Opus를 함께 검사한다. |

## 링크와 비교

컴파일 대상은 Cortex-A8 계열의 32비트 리틀엔디언 ARM과 Thumb 명령 집합이다. 두 빌드 모두 프리스탠딩 PIC를 사용한다. 링커는 진입 코드인 `.text.entry`, 일반 `.text`, 상수 `.rodata`를 순서대로 배치한다. 기능별 진입점은 공조의 `cpc_stub_info`와 테마의 `theme_notify`다. 기준 주소 `0x10000`은 독립 빌드 비교를 위한 좌표다. 두 ELF를 차량 운영체제에 설치하거나 직접 실행할 수 없다.

빌더가 미해결 기호, 실행 중 재배치, 동적 섹션, 쓰기 가능한 데이터 영역을 거부한다. 동일한 소스를 별도 디렉터리에서 두 번 빌드해 공조 `40,888`바이트(`reference.json` 기준, 코드 SHA-256 `f011e5b4…`), 테마 `2,608`바이트(코드 SHA-256 `157db4b3…`)의 코드 섹션 해시가 각각 일치했다. LLVM 또는 Zig 버전을 바꿀 때는 컴파일러 식별자, 섹션 크기, 기호와 공개 인터페이스, 호스트 테스트를 차례로 비교한다.

차종을 옮길 때는 ARM 호출 규약, 기기 서비스별 메서드 서명과 인수, 속성 목록에 선언한 장치 기능, 타깃 프로세스의 기호와 시작·종료 조건을 대상 펌웨어에서 개별적으로 확인한다. 차종 간 코드 해시가 같더라도 프레임워크의 서비스 서명과 센서의 물리 단위가 다를 수 있다. 공조기 온도 단위, 읽을 수 없는 값의 처리, 좌석 열선·통풍의 지원 단수를 Java 호스트 테스트에 먼저 추가한 뒤 해당 차종 프로필에 기록한다.

Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
