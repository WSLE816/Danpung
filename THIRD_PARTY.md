# 저작자와 이용허락

단풍은 국내형 Gen5W용 패치다. [지원과 복원 검증 범위](docs/PORTING_KO.md)는 버전별로 관리한다. 순정 펌웨어와 OEM 서비스의 권리는 원저작자에게 있다. 단풍은 Bryan C Lieberman(VysseCodes)의 HMG Leafia Plus를 기반으로 하며 각 파일의 SPDX 식별자와 저작권 고지를 따른다. [GPL 전문](LICENSE) · [HMG Leafia Plus](https://github.com/VysseCodes/HMG-Leafia-Plus)

| 출처 | 단풍에서의 역할과 표기 |
| --- | --- |
| HMG Leafia Plus · VysseCodes | 패치 레시피와 도구, `lpatch`, 무선 CarPlay 연결과 오디오 처리의 기반이다. 원 프로젝트는 GPL-3.0을 사용한다. |
| NEMESIS · xwtk | 헤드유닛의 패키지 관리자와 LivePatch 실행 환경(`1.17.2+`) 및 `engine=dex` 지문 패커(`toolchain/chain/porter/`, `v1.17.2`, 커밋 `96fb4fd`)이다. 커뮤니티 패키지 Enable Wireless Features와 Turn-by-Turn Guidance for Phone Projection에서 가져온 부분과 `porter` 소스에는 원래의 AGPL-3.0이 적용된다. [AGPL 전문](LICENSES/AGPL-3.0.txt) · [NEMESIS](https://github.com/xwtk/hmg_nemesis) |
| CarPlay Ultra-Lite · cp-climate contributors | 단풍은 GPL-3.0-or-later로 제공된 공조·테마 구현을 한국형 헤드유닛에 맞게 수정했다. 원본에서 파생된 파일에는 출처와 변경 표시가 있다. |
| Copyright (C) shilapi [xcertplay] · Copyright (C) shihabal3amri [DiPlay] 및 기여자 | xcertplay에서 유래해 DiPlay에서 수정된 표시 치수, 이진 plist, 표시 속성과 진단 TLV를 Rust로 번역했다. 번역 코드 `third_party/diplay-derived/`에는 GNU GPL 제3판(GPL-3.0-only)이 적용된다. 이를 정적 링크한 `libDCarPlay.so`와 이를 포함하는 단풍 설치 USB ZIP 전체의 실효 배포 조건은 GPL-3.0-only이다. `src/d-native/`의 단풍 고유 소스 파일에는 GPL-3.0-or-later가 적용된다. [번역 고지](third_party/diplay-derived/NOTICE.md) · [파일별 출처](third_party/diplay-derived/PROVENANCE.tsv) |
| OpenX Assets · Dogan Ulus · andikapratamaw | CarPlay 차량 데모의 아이오닉 5 이미지는 [2022 Hyundai Ioniq 5 Long Range RWD](https://github.com/vevalabs/openx-assets/tree/20261015/src/vehicles/hyundai_ioniq_5_2022)의 [공개 GLB](https://github.com/vevalabs/openx-assets/releases/tag/20261015)를 각도별로 렌더링하고 축소·색상 양자화한 결과다. © 2026 Dogan Ulus, © 2022 [andikapratamaw](https://sketchfab.com/3d-models/hyundai-ioniq-5-lowpoly-675e78311e8440d88714bd212cb7a8fb). [MPL-2.0](https://www.mozilla.org/MPL/2.0/) AND [CC-BY-4.0](https://creativecommons.org/licenses/by/4.0/). 관리 앱의 정차용 3D 보기는 공개 GLB 원본을 변경 없이 포함한다. [Blender 원본과 메타데이터](https://github.com/vevalabs/openx-assets/tree/20261015/src/vehicles/hyundai_ioniq_5_2022)에서 소스를 받을 수 있다. [그림과 기능 설명](docs/technical/carplay-vehicle-demo.md) |
| LIVI · Lasse Heitgres | CarPlay 차량 상태, 공조 및 테마의 기반이다. Copyright (C) 2025–2026 Lasse Heitgres. GPL-3.0-or-later와 제7조 (b)의 저작자 표시 조건이 적용된다. [LIVI](https://github.com/f-io/LIVI) |
| Isaac Wisdom · W-Floyd · seogaemo | Isaac Wisdom은 CarPlay 회전 안내 인덱스 처리 수정에 기여했고 W-Floyd는 원 프로젝트를 도왔으며, seogaemo 등 커뮤니티 공개 자료를 참고했다. [Isaac Wisdom](https://github.com/isaacwisdom) · [W-Floyd](https://github.com/W-Floyd) |
| Open-HMG · HMG-API · gen5w-Evergreen · enhanced.projection | 공개 동작 설명은 무선 연결 전환, 차량 호환성, 패치 검사 설계의 참고자료다. [Open-HMG](https://github.com/Open-HMG) · [HMG-API](https://github.com/Open-HMG/HMG-API) · [gen5w-Evergreen](https://github.com/zpoon/gen5w-Evergreen) |
| open-android-auto · mrmees 및 기여자 | Android Auto Car Control 메시지의 공개 정의를 참고했다. 정의는 GPL-3.0-or-later이며 aasdk의 Michal Szwaj(f1x.studio) 및 프로젝트에 표시된 원저작자의 기여를 포함한다. [참조 리비전](https://github.com/mrmees/open-android-auto/tree/61eab61c5f9968154ff1a80faa8c0a427b208479) |

AA 수신기 `[patch.1]`의 Open-HMG TBT 구간은 NEMESIS `projection.tbt`에서 유래하며 AGPL-3.0이 적용된다. 수신기는 별도 GPL-3.0-or-later 라이브러리 `libDAA.so`를 Micro-ABI v2 함수표로 호출한다. HMG-API 훅 맵 실습에는 길안내 지점 하나에 필요한 AGPL-3.0 자료를 발췌해 고정 커밋과 편집 범위를 표시했다. [네이티브 경계와 소스 리비전](NOTICE.md) · [훅 맵 실습과 출처](integrations/hmg-api/HOOK_MAP_KO.md)

설치 USB ZIP에는 별도의 `source/` 트리를 동봉하지 않으며, 네이티브 패치 5종의 소스와 빌드 명세, Rust 작업공간, DiPlay 번역 코드, 빌드 도구와 고지를 포함한 전체 대응 소스는 단풍 공개 저장소(동일 버전·커밋)에서 제공한다. [대응 소스 목록 규칙](tools/outer_sources.py)

Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)

LIVI에서 파생된 부분을 수정·재배포할 때 이 문구를 문서와 제품의 적절한 고지 화면에 유지한다. 단풍 관리 앱은 정보 화면에 이 문구를 표시한다.

오디오 처리에서 사용하는 FDK AAC와 Opus 라이브러리는 차량 헤드유닛이 제공한다. Android SDK, JDK, LLVM 계열 도구와 GNU 도구는 각 배포처의 조건에 따라 개발 환경에 설치한다. [개발 도구와 빌드 방법](toolchain/README.md)

차량용 Rust 실행기는 정적 musl 및 Rust 표준 라이브러리와 Cargo.lock에 고정된 md5, miniz_oxide, adler2, libc를 사용한다. 설치 ZIP에 포함되는 원 저작자 고지와 이용 조건은 [배포 고지](NOTICE.md)에 수록한다.
