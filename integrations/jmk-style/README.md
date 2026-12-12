# 펌웨어별 기능표 예제

헤드유닛이 알려 준 **전체 펌웨어 문자열**을 넣으면 해당 표기에 등록한 기능만 출력합니다. 차량 연결 없이 PC(Python 3.10 이상, 전체 `toolchain/` 재현은 Python 3.11 이상)에서 실행할 수 있습니다.

```sh
python -B integrations/jmk-style/capabilities.py NEEV.KOR.0000.V039.001.260902
python -B integrations/jmk-style/test_capabilities.py
```

기준 행의 결과는 `phone_projection`, `cluster_guidance`, `climate_display`입니다. 기능 이름은 각각 폰 프로젝션, 계기판 안내, 공조 화면을 뜻합니다. 이 표는 개발자가 어떤 기능부터 비교할지 정하는 용도입니다. 좌석 장착 상태, 순정 파일 일치 여부와 같은 런타임 조건은 차량 프로필과 실제 차량에서 별도로 확인합니다. [단풍 기준 차량 프로필](../../profiles/hyundai/neev/kor/260902/profile.json)

## 다른 차종 추가

1. `firmware-features.json`을 복사해 새 전체 펌웨어 문자열을 키로 추가하고 빈 배열 `[]`로 시작합니다. 공유 펌웨어처럼 문자열 하나가 여러 차종을 가리키면(예: `0.9.5-r5`에서 `ax1_kr`/`nx4_kr`이 공유하는 `HYUNDAI.KOR.*`, `neev_kr`용 `ECOHMC.KOR.*`, `ceev_kr`용 `ECOHMCSE.KOR.*`) 이 표만으로 차종을 결정하지 말고 차량 프로필에서 활성 모델 조건을 먼저 확인하세요([외부 생태계 연동 문서](../../docs/technical/integration-interfaces.md)).
2. 대상 차량에서 확인한 출력에 맞는 기능 이름만 배열에 추가합니다. 예를 들어 계기판 안내만 확인했다면 `["cluster_guidance"]`로 둡니다.
3. `python -B integrations/jmk-style/capabilities.py --catalog 대상차량.json 펌웨어표기`로 조회합니다. 미등록 펌웨어는 종료 코드 `1`, 등록된 빈 배열은 `0`, 잘못된 표는 `2`입니다. 차종·지역·펌웨어 숫자 하나만 바꾼 사례를 함께 시험합니다.

JMK의 공개 `update/car-features.json`은 펌웨어 문자열에 기능 이름 배열을 연결합니다. JMK의 자료에는 공통 항목 `*`도 있습니다. 단풍 예제는 차종별 확인 결과를 보수적으로 읽기 위해 정확히 일치한 행만 채택합니다. 표의 기능명과 구현은 단풍용으로 작성했습니다. [JMK 기능표의 고정본](https://github.com/JMK-labs/jmk-gen5w/blob/7233af98ae9d2d82baf85c0fe0555b689f4c99f8/update/car-features.json)

JMK는 저장소 링크 공유를 허용하고 지정된 배포 파일의 수정·재게시를 제한합니다. 드라이버는 `driver/`의 GPL-2.0 조건을 따르며, HUD 프로젝트는 별도 소스로 안내합니다. 직접 사용할 JMK 패키지의 용도와 조건은 원저장소에서 확인할 수 있습니다. [JMK 사용 조건](https://github.com/JMK-labs/jmk-gen5w/blob/7233af98ae9d2d82baf85c0fe0555b689f4c99f8/LICENSE.md) · [구성요소별 안내](https://github.com/JMK-labs/jmk-gen5w/blob/7233af98ae9d2d82baf85c0fe0555b689f4c99f8/README.md)
