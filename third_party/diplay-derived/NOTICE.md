# DiPlay와 xcertplay 파생 코드

Copyright (C) shilapi (xcertplay)

Copyright (C) shihabal3amri and DiPlay contributors

단풍은 2026-12-06에 아래 Kotlin 코드와 시험을 Rust로 옮겼다. 이 디렉터리의 소스에는 GNU GPL 제3판(`GPL-3.0-only`)을 적용한다. 파생 코드를 정적 링크하는 `libDCarPlay.so`와 이를 포함하는 단풍 설치 USB ZIP 전체의 실효 배포 조건은 GPL-3.0-only이다. 단풍 고유 소스의 개별 SPDX 표기와 LIVI 고지도 함께 유지한다. [GNU GPL 제3판 전문](LICENSE) · [공통 저작자 고지](../../NOTICE.md)

| 크레이트 | 이번 번역과 변경 |
| --- | --- |
| `dcp-geometry` | `AirPlayDisplaySettings`의 너비·높이 기준 물리 치수, 보고 범위 1–2,000 mm, 설정 범위 100–400 mm와 5 mm 단계를 옮겼다. `CarPlayDisplayScale`의 0.3–1.0배와 30–160% 모드에서 두 축을 짝수 픽셀로 정렬한다. 잘못된 치수와 출력 범위 초과는 오류로 반환한다. 두 상류 시험 파일의 치수 예제와 AX1 패널 예제를 호스트에서 검사한다. |
| `dcp-bplist` | `BplistCodec`의 bplist00 작성기와 경계 제한 해독기를 옮겼다. 업스트림에서 옮긴 것: 순서 보존 사전·배열·ASCII·바이트열·부울·정수 작성, 객체 읽기 100,000회와 입력 크기 비례 작업량, 반복 페이로드 4 MiB 예산, 트레일러·전체 오프셋 표 범위 검사, 참조·오프셋 폭을 객체 수와 오프셋 표 위치로 정하는 규칙. 단풍 변경: 64비트 실수(`0x23`)와 음수(`0x13` 8바이트 2의 보수) 작성, 2^63 이상 부호 없는 정수의 16바이트 `0x14`(상위 8바이트 0) 작성·해독, 해독 깊이 64(업스트림 32), 순환 참조 명시 거부. |
| `dcp-info` | `AirPlayInfoPlist.displayEntry`의 픽셀·물리 치수와 주사율을 한 개의 plist 사전으로 작성한다. |
| `dcp-diag` | `Tlv8Codec.encode`의 255바이트 분할 및 같은 타입의 연속 항목 사이 구분자를 이식했다. |

xcertplay `1298fb35`의 설정 단계는 50 mm이다. DiPlay `bf1238ee`는 5 mm 단계와 임의 정수 백분율 조정을 제공한다. 모든 가변 버퍼는 `d-kitkat-rt`의 실패 가능한 컨테이너를 사용한다. [DiPlay 고정 리비전](https://github.com/shihabal3amri/DiPlay/tree/bf1238ee49dde1f23dd0b8ced1f46893107095f8) · [xcertplay 고정 리비전](https://github.com/shilapi/xcertplay/tree/1298fb35e29ee30e7bd849cb0e751b52aa22a13f)

원장의 `diplay_delta_lines`는 xcertplay에서 DiPlay로 바뀐 원본 줄 수(`+추가/-삭제`)다. Git blob의 줄바꿈을 정규화한 뒤 Python SequenceMatcher의 동일 구간을 제외해 계산한다. 번역 입력은 원장에 열거한 두 저장소의 파일이다. Showcase 대조는 고정 트리의 경로·blob 일치 여부와 양쪽 번역 입력의 Showcase 참조를 검사했다. 원문과 일치하는 Showcase 파일과 참조는 0건이다. [파일별 출처 원장](PROVENANCE.tsv) · [Showcase 대조 리비전](https://github.com/amineross/showcase/tree/ce9d1d50758f67307deb3f00c901a8e82894930c)
