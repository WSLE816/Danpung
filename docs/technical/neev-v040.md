# 국내형 V040(261103) 세 차종의 순정 입력과 포팅

단풍 `0.9.8-r11`은 아이오닉 5, 캐스퍼, 투싼 하이브리드의 V040 입력을 등록했습니다. 각 프로필의 `profile.json`에는 순정 22파일, `inputs.json`에는 이식에 사용할 전체 빌드 입력의 SHA-256이 있습니다. [검증 범위](../VERIFICATION_KO.md)

> V040 등록 프로필은 세 가지입니다. [Universal](profiles-package.md)은 등록되지 않은 국내 V040 조합도 검사합니다. 실제 설치에는 펌웨어·활성 모델, 패치 지점, 순정 파일 검사가 필요합니다. V041 이상은 전용 팩이 없어 설치를 거부합니다.

| 프로필 | 활성 모델 | 제품명 머리 | 입력 |
|---|---|---|---:|
| [아이오닉 5](../../profiles/hyundai/neev/kor/261103/profile.json) | `neev_kr` | `NEEV`, `ECOHMC` | 66 |
| [캐스퍼](../../profiles/hyundai/ax1/kor/261103/profile.json) | `ax1_kr` | `AX1`, `HYUNDAI` | 66 |
| [투싼 하이브리드](../../profiles/hyundai/nx4/kor/261103/profile.json) | `nx4_kr` | `NX4`, `HYUNDAI` | 67 |

세 차종 모두 `<제품명>.KOR.{0000,S5W_M}.V040.001.261103` 형식과 활성 모델의 조합을 확인합니다. 입력에 `lib/libc.so`가 포함되며 투싼은 `onebin/nx4hev_kr/featurexml.cfg`도 검사합니다. AX1과 NX4의 관리 ODEX 7개와 대상 네이티브 5개는 각각 서로 바이트가 같습니다. 빌드 체인은 각 차종의 프레임워크와 순정 이미지를 개별 검사합니다.

## 7개 앱의 펌웨어별 이식

단풍은 NEEV V039의 검증된 관리 DEX를 기준으로 V040의 iAP2·DiPO·GPM·Bluetooth 변경을 순정 메서드에 옮기고, 문자열로 찾는 대상까지 확인합니다. 변경된 메서드와 추가 클래스에는 대상 펌웨어의 Dalvik 검증을 적용합니다. [iAP2 이식](../../tools/port_neev040_iap2.py) · [관리 앱 이식](../../tools/port_neev040_apps.py) · [이식 및 검증 진입점](../../tools/build_neev040.py)

Universal ZIP에는 NEEV V039 기준 팩 28파일과 NEEV V040 기준 팩 28파일(합계 56파일)이 있습니다. `DCore hook pre`가 두 팩의 목록·내용을 대조하고 설치가 허용된 V039·V040에 각각 해당 세대 팩을 `files/porter`로 원자 게시합니다. `compat` 차량도 같은 규칙을 따릅니다. NEMESIS 1.17.2는 설치 전 훅이 성공한 후 `lp_prepare`에서 동일한 7개 `engine=dex` 슬롯을 실행하며, 포터 앵커가 대상 순정 파일과 일치하지 않으면 `lp_commit` 전에 설치 전체가 중단되어 `/system`이 단 한 바이트도 변경되지 않습니다(Fail-Closed). 설치된 패키지의 복구는 이미 선택한 팩을 사용합니다. 차량 펌웨어가 V039에서 등록된 V040으로 바뀌면 단풍 설치 ZIP을 다시 적용해 해당 팩을 선택합니다. [NEMESIS 설치 순서](https://github.com/xwtk/hmg_nemesis/blob/96fb4fd8d65a7fa3fd25c4a3ce8b670da5450456/NEMESIS%20Source/native/pkg.c#L701-L726)

| 구성 | 펌웨어 범위 | 선택자 수 · `os` 바이트 | 관리 앱 데이터 |
|---|---|---:|---|
| Fast | V039 4종, V040 3종 | 24 · 751 | 순정 지문별 관리 델타 34개 |
| Universal | 국내 V039·V040 등록 프로필 및 호환 후보 | 16 · 470 | 두 세대 팩 총 56파일 중 해당 세대 28파일 게시 |
| NEEV V040 Fast 시험 | NEEV V040 단일 | 4 | 고유 LPD1 7개 |
| NEEV Fast 시험 | NEEV V039·V040 | 8 · 251 | 관리 델타 14개 |
| NEEV+AX1 Fast 시험 | NEEV·AX1 V039·V040 | 16 · 503 | 관리 델타 28개 |

## WSL 및 Windows 네이티브 재현하기

`DANPUNG_PRIVATE`는 비공개 보관소, `WORK`는 그 보관소와 공개 저장소 밖의 작업 디렉터리입니다. 각 명령에는 새 출력 디렉터리가 필요합니다. `DANPUNG_NATIVE_PLANS`로 소스 플랜을 지정할 때는 승인된 SHA-256을 확인합니다. 반복 패스트 시험 시에는 순수 Windows 네이티브 패스트빌드(`DANPUNG_NO_WSL=1`)도 지원합니다. [빌드 준비](../PRIVATE_VAULT_SETUP_KO.md)

```sh
export PYTHONDONTWRITEBYTECODE=1
python3 -I -B toolchain/chain/rebuild.py --private-dir "$DANPUNG_PRIVATE" --out "$WORK/formal"
python3 -I -B toolchain/chain/rebuild.py --private-dir "$DANPUNG_PRIVATE" --neev040-fast-test --out "$WORK/neev040-fast"
python3 -I -B toolchain/chain/rebuild.py --private-dir "$DANPUNG_PRIVATE" --neev-fast-test --out "$WORK/neev-fast"
python3 -I -B toolchain/chain/rebuild.py --private-dir "$DANPUNG_PRIVATE" --neev-ax1-fast-test --out "$WORK/neev-ax1-fast"
```

출고 전에는 Fast·Universal 각각의 [필수 CarPlay 회귀 목록](../../tests/core/cp_history_required.txt)과 누적 회귀 결과를 `--verify-receipt`로 확인하고 [사전·사후 검사](../../tools/workflow_preflight.py)를 실행합니다. 정차 시험에서는 신규 페어링과 재접속, 무선 연결 안정화의 다음 연결 적용, S0·S2 전환, 개발 모드 S1, 센터 지도의 주야간 전환과 핫스팟 유지 여부를 확인합니다. 주행·물리 버튼과 계기판·HUD, 장시간 로그 비교는 별도 시험입니다.
