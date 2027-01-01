# 단풍 변경 항목과 공학 근거 원장

[정식 `1.0.5-r9`의 변경 기록](../../CHANGELOG_KO.md)과 [Native 설치 방식](../native-dex-porter.md)을 함께 확인합니다. `0.9.9-r0` 개발판은 네 앱의 무선 정책을 공통 Rust 라이브러리로 옮기고 PhoneProjection에서 관측 전용 훅 두 개를 제거했습니다. 아래 표의 무선 훅 수는 현재 소스 기준입니다. 각 원장의 과거 버전별 클래스 수와 검증 결과는 당시 기준을 따릅니다.

[NEEV V040 포팅 절차](../neev-v040.md)에서 세대별 입력과 시험 빌드 범위를 확인합니다. 차량별 정차·주행 결과는 호스트 시험과 구분합니다.

[1.0.5-r9 Native 편집 대상](../native-dex-porter.md#일곱-앱의-패치-지점-대조)은 세대별로 231개 메서드입니다. 아래 조립 명세는 조각별로 세므로 최종 메서드 수와 다릅니다. 기존 콜백에서 차선 상태와 마지막 회전을 처리하는 JNI 메서드가 추가되었습니다. [JNI 등록표](../../../tools/d_native/elf.py)는 `libDLanes.so` 7개, `libDAA.so` 26개, `libDCarPlay.so` 28개(DiPO 25개와 iAP2 3개), `libDWireless.so` 6개(무선 정책 4개와 기기 삭제·공조 브리지 각 1개)로 구성됩니다.

- 시스템 전체 조감도와 순정 4중 차단 구조 요약은 상위 문서 [../stock-changes-evidence.md](../stock-changes-evidence.md)와 [../README.md](../README.md)를 먼저 참조하세요.
- 원장의 모든 항목은 저장소 실측 데이터(`profile.json`, `managed-methods.json`, `hooks.json`, `native-interfaces/*.json`, `packaging/files.json`, `src/**/*.smali.inc`)와 1:1 대조되며, 누락 시 자동 테스트가 실패하도록 고정되어 있습니다.

---

## 1. 3부작 변경 근거 원장 색인

| 문서 | 담당 범위 | 포함 항목 수 (실측 기준) |
|---|---|---|
| [GPM·DiPO](gpm-and-dipo-hooks.md) | 관리 훅 및 외부 AP 훅, 미디어·소유권·공조, AA 수신기 적재 후 JNI 등록 | 관리 훅 88개(GPM 50, DiPO 38), USB Wi-Fi 훅 42개(GPM 33, DiPO 9) |
| [내비·iAP2·PhoneProjection·Bluetooth·설정](navi-iap2-pp-bt-hooks.md) | 나머지 5앱과 iAP2 앵커·소스 전환 | 관리 훅 24개(내비 19, iAP2 5), USB Wi-Fi 훅 36개(PhoneProjection 33, iAP2 3), Bluetooth 훅 10개 |
| [네이티브·패키징·운영](native-config-and-runtime.md) | 순정 지문과 조립 단계, 동적 파일 슬롯, 런타임과 대응 소스 | 순정 22종, 패치 13슬롯, 네이티브 단계 30개와 사이트 69개, 공개 소스 모듈 20개 |

---

## 2. 저장소 전체 100% 1:1 커버리지 집계

| 검증 축 (단일 진실 원천) | 전체 항목 수 | 수록 위치 |
|---|---:|---|
| `profiles/hyundai/neev/kor/260902/profile.json` — `stock` 기준 파일 *(캐스퍼 `ax1` · 투싼 `nx4` · 아이오닉 6 `ceev` 각 22파일 대조 포함)* | `22` | [`native-config-and-runtime.md`](native-config-and-runtime.md) |
| `profiles/hyundai/neev/kor/260902/profile.json` — `patches[]` (`key` · `target` · `stop=`) | `13` | [`native-config-and-runtime.md`](native-config-and-runtime.md) |
| `profiles/hyundai/neev/kor/260902/managed-methods.json` — 관리 훅 엔트리 (`id` · `fragment`) | `112` (`109` 고유 파일) | [`gpm-and-dipo-hooks.md`](gpm-and-dipo-hooks.md) · [`navi-iap2-pp-bt-hooks.md`](navi-iap2-pp-bt-hooks.md) |
| `src/kr-usbwifi-existing/hooks.json` — 외부 AP · 전환 훅 엔트리 (`fragment`) | `68` (`67` 고유 파일) | [`gpm-and-dipo-hooks.md`](gpm-and-dipo-hooks.md) · [`navi-iap2-pp-bt-hooks.md`](navi-iap2-pp-bt-hooks.md) |
| `src/kr-bluetooth/hooks.json` — BTCM/SPP 인라인 훅 (`id` · `fragment`) | `10` (`10` 고유 파일) | [`navi-iap2-pp-bt-hooks.md`](navi-iap2-pp-bt-hooks.md) |
| `src/**/*.smali.inc` — 저장소 내 모든 스말리 훅 조각 파일 | `194` | [`gpm-and-dipo-hooks.md`](gpm-and-dipo-hooks.md) · [`navi-iap2-pp-bt-hooks.md`](navi-iap2-pp-bt-hooks.md) |
| `profiles/hyundai/neev/kor/260902/native-interfaces/*.json` — 네이티브 단계 / 사이트 | `30`단계(AA 6, Core 14, Audio 6, iAP2 4) / `69`사이트(9, 35, 16, 9) | [`native-config-and-runtime.md`](native-config-and-runtime.md) |
| LivePatch 권한 XML `[file.1..4]` 및 영속 속성 `[prop.1..4]` | `4` XML / `4` 속성 | [`native-config-and-runtime.md`](native-config-and-runtime.md) |
| 패키징 정적 파일, 충돌·의존성, 대응 소스 | 정적 맵 **23종**(9개 트램펄린 + `bin/DCore`, 구 `mksh` 스크립트 5종 은퇴), `DEPENDS` 21항목(필수 1개, 충돌 20개). 외부 설치 USB는 경량화를 위해 `source/` 트리를 미동봉(외부 ZIP 3멤버)하며 동일 버전·커밋 공개 저장소로 대응 소스를 제공합니다. | [내부 패키지와 대응 소스](native-config-and-runtime.md) |
| 무선 정책의 DEX·JNI 결속 | `libDWireless.so` 한 개와 Java 소유자 네 앱 | [iAP2·PhoneProjection의 무선 정책](navi-iap2-pp-bt-hooks.md) · [전환 처리](../connection-handover.md) |
| 수작성 독립 클래스 `LeafiaRgRestart.smali` | `1` | [`gpm-and-dipo-hooks.md`](gpm-and-dipo-hooks.md) |
| Java에서 생성하는 `DanpungProjectionOwner.smali`, `DanpungProjectionDelete.smali` | 최상위 `2`종 | [DiPO 근거](gpm-and-dipo-hooks.md) · [기기 삭제 근거](navi-iap2-pp-bt-hooks.md) · [빌드 결과 검증](../../../tests/porting/test_built_smali_contracts.py) |
| `src/*` — 단풍 소스 모듈 디렉터리 | `19` | [`native-config-and-runtime.md`](native-config-and-runtime.md) |

---

## 3. 자동 커버리지 · 문서 위생 검증 명령

변경 훅·네이티브 사이트·패키징 파일·`src/*` 모듈을 추가하거나 수정한 뒤에는 아래 표준 라이브러리 기반 `unittest` 게이트를 실행해 100% 1:1 근거 수록, LF-only(UTF-8 무 BOM), 상대 링크 무결성을 확인합니다.

```sh
python -B -m unittest tests/porting/test_modification_rationale_coverage.py -v
```
