# 같은 길안내 기능을 두 차종의 훅 맵에서 찾기

Android Auto 길안내 상태는 앱에 `안내 중`, `안내 종료`, `재탐색`으로 표시할 수 있습니다. HMG-API의 `gpm.navigation_status.status`는 이 상태를 받는 메서드에 붙인 기능 이름입니다. 차량별 Java 클래스나 메서드 이름이 달라져도 이 이름으로 비교합니다. 오프라인 예제는 파일에 적힌 선언만 읽으며 차량이나 실행 중인 프로세스에 연결하지 않습니다. [공식 훅 지점 목록](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/docs/hook-points.md)

## 조회하기

단풍 저장소 최상위에서 아래 명령을 실행합니다. 두 차량의 길안내 상태 메서드에 필요한 공식 맵 발췌본이 `navigation-maps`에 들어 있어 Python 3만 있으면 오프라인으로 조회할 수 있습니다. [동봉한 항목과 출처](navigation-maps/README.md)

```sh
python -B integrations/hmg-api/hook_map.py integrations/hmg-api/navigation-maps hyundai/neev/kor/260902 hyundai/ceev/kor/260902
python -B integrations/hmg-api/tests/test_hook_map.py
```

| 공개 맵 | GPM 파일 식별값(MD5) | 실제 조회 결과 |
|---|---|---|
| 국내 아이오닉 5 `hyundai/neev/kor/260902` | `c38a7fd61f90973625401501215375db` | `BOUND` |
| 국내 아이오닉 6 `hyundai/ceev/kor/260902` | `24889def8c0cd3a081140ca44b0eec73` | `BOUND` |

두 파일의 식별값은 다릅니다. 두 공개 맵은 같은 지점을 `Lcom/google/android/projection/protocol/NavigationStatus;->navigationStatusCallback(I)V`로 해석합니다. `(I)V`는 정수 인수 하나를 받고 반환값이 없다는 JVM 표기입니다. 여기서 `BOUND`는 **공개 맵에 한 가지 호환 선언이 있다**는 결과입니다. 휴대전화가 현재 내비 앱의 이벤트를 보내는지, 실제 차량에서 수신되는지는 별도 관찰이 필요합니다. [아이오닉 5 맵](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/maps/hyundai/neev/kor/260902/car.json) · [아이오닉 6 맵](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/maps/hyundai/ceev/kor/260902/car.json)

다른 차종까지 조사하려면 첫 명령에서 `integrations/hmg-api/navigation-maps`를 전체 HMG-API 저장소 경로로 바꿉니다. 기준 리비전은 `daa083717f07565ba16dc8a4d26291b7d68d3bf4`입니다. 이 리비전의 전체 원본 네 파일과 동봉한 발췌본에서 두 출력 행이 일치하는 것을 확인했습니다. [전체 기준 소스](https://github.com/Open-HMG/HMG-API/tree/daa083717f07565ba16dc8a4d26291b7d68d3bf4)

## 새 차종에 적용하는 순서

1. **기능 계약**을 먼저 읽습니다. `core/hookpoints/gpm.json`에서 `id`가 `gpm.navigation_status.status`인 단일 `method`와 그 `of`가 가리키는 `class`를 찾습니다. `find.params`는 `["int"]`, `find.ret`는 `void`입니다. [GPM 카탈로그](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/core/hookpoints/gpm.json)
2. **차량별 선언**을 해석합니다. 대상 `car.json`의 `apps`·`app_files`에 GPM이 있으면 공통 `maps/base/gpm.json`을 읽고 `names`에 있는 클래스·메서드 선언을 각각 우선합니다. `missing`에 있으면 공통값이 존재해도 `UNBOUND`입니다. 공식 도구는 `unconfirmed`의 코드 서명을 제거해 맵을 전개합니다. 이 비교 예제는 명시적으로 미확인인 지점도 `UNBOUND`로 두어 추가 확인이 필요한 행을 드러냅니다. [공통 이름 맵](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/maps/base/gpm.json) · [공식 맵 전개 규칙](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/tools/maplib.py)
3. **변경된 이름과 사라진 기능**을 구별합니다. 합성 시험에서는 대상 클래스가 `sample.b.N`, 메서드가 `x`로 바뀌어도 기능 ID와 계약이 같으면 `Lsample/b/N;->x(I)V`가 나옵니다. `int`가 `long`으로 바뀌거나 두 개의 같은 기능 ID가 발견되면 `UNBOUND`로 보고합니다. 여러 차종 중 한 곳이라도 미결이면 종료 코드는 `1`이며, 출력에는 해당 차종과 이유가 남습니다. [조회 구현](hook_map.py) · [합성 입력과 시험](tests/test_hook_map.py)
4. **모드가 받는 결과**를 확인합니다. 플랫폼이 기능을 제공하는 차량에서는 예제 앱이 `aa_guidance` 이벤트를 읽습니다. 담당자가 새 차종을 확인할 때는 공개 맵의 매핑 결과와 실제 앱에 도착한 상태값을 별개 항목으로 기입합니다. [이벤트 구독과 합성 시험](README.md) · [단풍 공식 V039 프로필 4종](../../profiles/hyundai) · [차종 포팅 안내](../../docs/PORTING_KO.md)
