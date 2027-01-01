# 관리 앱 아키텍처, 9개 트램펄린 + `DCore` 단일 런타임 및 `dp-logd` 진단 수집 운영

## 1.0.2-r1 개발판에서 확인할 수 있는 진단

일반 모드와 개발 모드 모두 **진단**을 열고 원하는 항목을 누른다. 연결이나 공조에 관해 질문을 받으면 사용자가 화면을 확인한 시점과 어떤 연결에서 관측했는지 먼저 구분한다. 상시 기록을 켤 필요가 없다.

| 항목 | 화면에서 읽는 방법 | 확인할 수 있는 범위 |
| --- | --- | --- |
| **연결** | 이번 시동에서 마지막으로 관측한 AA 또는 CarPlay 한 건을 표시한다. 각 단계의 `+ms`는 첫 관측부터의 누적 시간이다. | 무선은 블루투스 통신, 세션, 영상, 화면 요청과 실제 전면 확인을 나눠 본다. 연결 모드가 확정되면 내장 또는 USB Wi-Fi 관측값을 함께 표시한다. AP 종류만으로 휴대전화의 접속 완료 시각을 알아낼 수 없다. 유선에는 블루투스·Wi-Fi 단계를 표시하지 않는다. |
| **공조** | 앞·뒷좌석을 눌러 지원 단계, 수신 값과 경과 시간, 차량 응답 경로, AA·CarPlay의 제어 조건을 확인한다. | 상태를 조회해도 열선이나 통풍 명령을 보내지 않는다. [공조 버튼별 상태](climate-theme.md)에서 연결 직후와 최근 값을 비교한다. |
| **무결성** | **순정 파일 대조 보기**에서 설치 때의 입력 13개, 기기 연결 앱이 고른 형식, 무선 상태 조회 4개의 검증·호환·미확인 표시를 확인한다. | [비교 기준](profiles-package.md)은 적용 수, 생성 파일 검증, 펌웨어 지원 여부와 독립적이다. 한 구성품이 여러 차종에 공통일 수 있다. |

[연결 기록](../../src/d-native/crates/d-core/src/hub/timeline.rs)은 전화번호, 기기 이름, 주소를 저장하지 않는다. 전면 표시를 요청해도 통화·후방 카메라·전원 조건으로 보류될 수 있다. 이미 전면에 있으면 별도 요청이 없을 수 있다. 종료 요청을 직접 확인한 경우에만 그 사실을 표시한다. `미확인`은 해당 단계를 읽지 못했다는 뜻이다. 시동이 바뀌거나 연결 관리 서비스가 다시 시작하면 이전 기록은 사라진다.

### 개발 모드의 라이브러리 메모리 측정

1. 정차 중 **진단 → 연결 전후 라이브러리 메모리 → 측정 시작**을 누르고 확인한다. 이전 시험 기록을 지우고 다음 연결을 기다린다.
2. 같은 전화기, 같은 프로젝션, 같은 유선 또는 무선 방식으로 연결한다. 끊고 다시 연결하는 동작을 두 번 더 수행한다. 각 연결을 2초 이상 유지한다. 종류나 연결 방식이 달라지거나 종료가 누락되면 새로 시작한다. 전화기 식별자는 수집하지 않으므로 같은 기기인지는 직접 확인한다.
3. **측정 결과**를 눌러 첫 번째와 세 번째 연결의 값을 비교한다. 메모리 측정 시각과 전면 확인 시각은 각각 해당 세션의 시작부터 잰다. 값이 없으면 `—`로 표시한다. **중단·지우기**, 개발 모드 해제 또는 시동 종료 시 기록을 비운다.

[측정 코드](../../src/d-native/crates/d-core/src/hub/memory.rs)는 인증한 GPM 또는 DiPO 프로세스에서 메모리에 올라온 단풍 라이브러리만 집계한다. 측정 시점은 연결 시작 후 약 2초다. 파일 이름과 장치 번호, inode가 일치하는 메모리 영역에서 RSS, 공유·전용 페이지, 공유 지분을 반영한 PSS를 KiB로 읽는다. 앱 전체의 힙이나 다른 프로세스의 메모리는 포함하지 않는다. 원문을 저장하거나 자동으로 USB에 내보내지 않는다. [설치 전 파일 비교](build-toolchain.md) 결과와 구분한다.

## 1.0.2-r1 개발판에서 적용 상태 확인

관리 앱 69의 **진단 → LivePatch**는 패키지에 선언한 대상이 연결돼 있는지 요약한다. **진단 → 무결성**은 생성 파일 검증과 적용 보고를 함께 보여 준다. 이 두 화면은 상태만 읽는다. 파일을 다시 만들려면 별도로 **패치 다시 빌드**를 선택하고 확인해야 한다. 이때 내비게이션과 프로젝션 앱이 다시 시작될 수 있으므로 주차 중에 사용한다.

| 확인할 값 | 해석 |
| --- | --- |
| `mounted` | 순정 파일 자리를 사용하는 대상 중 적용이 확인된 수. 상위 디렉터리 단위로 적용된 경우도 포함한다. |
| `farmed` | 단풍이 추가하는 파일 중 상위 디렉터리로 적용됐다고 보고된 수 |
| `live`, `unmounted` | 위 두 종류에서 적용 확인된 수와 확인되지 않은 수. 상태 행이 없을 때도 후자에 포함된다. |
| `out`, `out_chain` | 생성 파일의 검증 결과. 차종 설정은 여러 파일을 한 항목으로 집계하고, 적용 여부도 검사한다. 공동 적용 주체가 있으면 단독 검증과 체인 검증을 구분한다. |

[적용 여부 판정](../../src/d-native/crates/d-core/src/ctl/livepatch/integrity.rs)은 NEMESIS 실행 파일에서 버전을 읽는다. 1.17.4는 패키지별 `status`에서 해당 대상의 상태를 확인한다. [1.18.0](https://github.com/xwtk/hmg_nemesis/blob/v1.18.0/NEMESIS%20Source/native/livepatch.c#L587-L615)은 `entries`의 파일·패치 대상을 대조하며, 업그레이드 전에 쓰던 `status`는 판정에서 제외한다. 등록 목록에서 단풍 대상이 빠졌거나 읽기 어려우면 단독 적용 성공을 표시하지 않는다. 두 버전 모두 마운트 보고, LivePatch 표의 경로와 지문, 실제 생성 파일을 별도로 확인한다.

**1.0.5 개발판의 순정 변환기 대조**. [NEMESIS 1.18의 커밋 처리](https://github.com/xwtk/hmg_nemesis/blob/v1.18.0/NEMESIS%20Source/native/livepatch.c#L3739-L3763)는 출력이 순정과 같으면 해당 출력을 지우고 표에서 행을 뺀다. 단풍의 `libCarPlayUtils.so`에 이 규칙이 적용되면 원래 21개 중 패치 20개를 `live=20/20 out=20/20`으로, 변환기는 `stock_kept=CarPlayUtils`로 따로 표시한다. 직접 설치한 파일과 순정 보관 경로를 가리키는 정확한 NEMESIS 링크만 검사한다. 단독 등록과 출력 부재, 변경 없는 변환기 규칙, 실제 파일의 크기·SHA-256이 모두 맞아야 한다. 상태 행이 남아 있거나 출력을 바꾸는 어댑터가 필요한 경우, 공동 소유나 확인 실패 시에는 제외하지 않는다. 1.17.4의 생성 파일과 적용 판정은 유지한다.

가령 `mounted=5/13`, `farmed=8/8`이면 적용 확인은 13개, 미확인은 8개다. 손상 여부는 이 숫자만으로 알 수 없다. **진단 → 무결성** 또는 **기록 → USB 저장**을 실행하면 문제가 있는 구성품의 상태와 내용을 따로 확인할 수 있다. 상시 기록은 필요하지 않다.

- [개별 확인](../../src/d-native/crates/d-core/src/ctl/livepatch/integrity/visibility.rs)에서 `same`은 두 경로가 같은 파일을 가리키고, `equal`은 비교한 내용이 같다는 뜻이다. `different`는 크기 또는 내용이 다름을 뜻한다. `unknown`과 `unreadable`은 판단 보류다. 현재 진단 프로세스가 볼 수 있는 파일만 확인하므로 이미 실행된 앱의 코드는 별도로 확인해야 한다.
- 상세 확인은 요청당 32행과 추가 읽기 합계 64 MiB로 제한한다. 비교에 쓴 시간이 600 ms에 도달하면 새 묶음을 읽지 않는다. 읽기를 기다리는 시간까지 강제로 끊는 제한은 아니다. 이름은 허용한 구성품만 사용한다. 이 비교가 기존 무결성 경고를 해제하지 않는다.
- [패치 다시 빌드](../../src/d-native/crates/d-core/src/ctl/actions.rs)는 직전 적용 수를 읽고 NEMESIS 명령을 한 번 실행한다. 성공하면 [무결성 판정](../../src/d-native/crates/d-core/src/ctl/livepatch/integrity.rs)을 새로 실행한다. 명령이 실패하면 그 결과만 표시한다. 재시도, 재설치, 재부팅을 자동으로 실행하지 않는다.
- [작업 결과](../../src/d-native/crates/d-core/src/ctl/jobs.rs)의 `rc`는 작업의 종료값이다. `repair_status`와 `repair_live`는 해당 부팅에서 완료된 작업의 별도 확인 결과다. 앱은 모든 대상이 적용되고 `repair_status=ok`일 때만 확인 완료를 표시한다. 적용 수가 가득 차도 무결성 판정이 실패할 수 있다. 이전 부팅의 영수증과 외부 명령의 일반 메시지로는 정상 적용을 표시하지 않는다.
- USB 기록의 `spool/marks.txt`에서 `livepatch_repair`의 `before`, `ok`, `rc`로 직전 집계와 외부 명령 결과를 확인한다. 성공 후 `livepatch_check`의 `status`, `live`, `out`이 후속 검사 결과다. 후속 행이 없을 때는 적용 여부를 추정하지 않는다.

### 숫자가 같아도 판정이 달라지는 경우

1. [대상 목록과 적용 보고](../../src/d-native/crates/d-core/src/ctl/livepatch.rs)를 맞춘다. 단풍의 대상 목록이 없거나 읽을 수 없으면 다른 패키지의 수를 가져오지 않는다. 같은 대상이 두 번 보고돼도 성공으로 세지 않는다. 적용 보고는 기존 파일과 추가 파일을 구분한다. 설치 이력은 가장 최근 8건을 받은 순서대로 표시한다.
2. NEMESIS의 상태 열이 `pending restart`이면 재시작을 기다리는 중이다. 설명에 과거의 `active`가 남아 있어도 상태 열을 따른다. 적용 수가 모두 찼을 때도 생성 검증이 끝나지 않았거나 실패 기록이 있으면 앱은 검사 통과로 표시하지 않는다.
3. 생성 파일을 검사할 때 NEMESIS 표의 출력 위치가 실제 검사할 대상과 일치하는지 먼저 확인한다. 표의 기존 4열과 체인 정보가 있는 5열을 모두 읽는다. 단독 검증이 불가능한 경우에는 다른 패키지와 함께 생성한 파일인지, 등록된 순정 자료에 없는지 원문에서 확인한다. 체인 정보 자체는 내보내지 않는다.
4. [관리 앱의 상세 카드](../../toolchain/manager/app/src/kr/danpung/manager/IntegrityDiagnostics.java)에서 **파일별 결과 보기**로 개별 보고와 비교 결과를 확인한다. 예를 들어 앱 7개와 차량 설정 1묶음이 미확인이고 설정 파일이 2개면 적용 미확인은 8건이고 파일 비교는 9건이다. 이 예시의 구성품을 집계만 보고 확정할 수는 없다.
5. **순정 파일 대조 보기**는 [등록 자료와 일치하는 구성품](profiles-package.md)을, **진단 원문 보기**는 이번 검사 응답을 보여 준다. 패널을 접고 펼칠 때 다시 읽거나 패치를 실행하지 않는다. 이전 검사 결과는 다른 진단을 선택하면 비운다.

### 설정 확인과 새 기능

- **새 기능**에서 `1.0.3 → 1.0.4` 사이의 변경을 설명한다. [공통 공조, 와이드 분할, 추천 차선과 거리](manager-103.md)의 설정과 실제 연결 결과는 각각 관리 앱과 진단 화면에서 확인할 수 있다.
- **닫기**는 이번 창만 닫는다. **다시 열지 않기**를 눌러 저장한 경우에만 확인 버전이 바뀐다. 같은 버전·티어의 시험본을 다시 설치할 때에는 **정보**에서 직접 열어 볼 수 있다.
- AA와 CarPlay의 배치가 바뀌면 적용 전이라는 사실을 탭에 표시한다. 화면에 보이는 편집 내용, 저장한 값, 현재 연결에 적용된 값은 서로 다를 수 있다. 마지막 적용이 확인되기 전에는 새 배치로 바뀌었다고 판단하지 않는다.

### 앱 업데이트 화면

**정보 → 업데이트**는 [AppUpdate](../../toolchain/manager/app/src/kr/danpung/manager/AppUpdate.java)가 맡는다. 확인, 받기, 설치 요청을 별도 Bridge와 작업 스레드에서 하나씩 실행한다.

- 앱이 화면에 나온 뒤 처음 읽은 `ui-state`가 정상이고 24시간이 지났으면 최신 정식판의 태그만 조용히 읽는다. 상주 서비스, 알람, 부팅 수신기는 없다. 그 밖의 통신은 모두 버튼을 눌러야 시작한다.
- 시험판(`build_tier=fast-test`)이 설치되어 있고 같은 번호의 정식판이 목록에 있으면 최신이거나 설치된 버전이라고 하지 않고, 정식판은 USB로 설치하라고 적는다. 앱은 같은 번호를 다시 설치하지 않는다.
- 누른 작업마다 `ui-state`를 새로 읽는다. `net_modem=1`이 아니면 내장 모뎀을 쓰지 않는다. 켜져 있던 옵션은 새로 요청하기 전과 받는 동안에도 10초마다 다시 읽는다. 꺼졌거나 읽지 못하면 모뎀으로는 나머지를 받지 않고, 받은 데까지 남겨 다음에 이어 받는다. 옵션이 꺼진 때와 읽지 못한 때는 문장을 구분한다. [AppNetwork](../../toolchain/manager/app/src/kr/danpung/manager/AppNetwork.java)가 활성 연결을, [UpdateNetwork](../../toolchain/manager/app/src/kr/danpung/manager/UpdateNetwork.java)가 실제 경로와 장치를 확인한다.
- 앱에서 설치하려면 `compat_tier=verified`와 NEMESIS 1.17.4 이상이 필요하다. NEMESIS만 올리면 설치할 수 있는 버전은 미리 받을 수 있고, 잃는 설정을 받기 전에도 보여 준다.
- 설치된 버전보다 낮은 버전은 누를 때만 고를 수 있고 새 버전으로 알리지 않는다. 업데이트 기능이 있는 1.0.4부터의 정식판은 모두 열고 `설정은 유지하고, 이 버전이 모르는 것은 기본값이 됩니다`라고 적는다. 그보다 낮은 버전은 [대조한 네 버전](../../toolchain/manager/app/src/kr/danpung/manager/UpdateOffer.java)만 열고 잃는 것을 버전마다 적는다. 나머지는 이유를 적고 막는다. 첫 목록에는 이전 버전을 세 개까지 보이고 나머지는 **이전 버전 더 보기**에 넣는다. 더 보이면 800x480에서 목록이 창보다 길어진다.
- 1.0.4부터 표 없이 여는 근거는 [`test_update_path.py`](../../tests/core/test_update_path.py)다. 그 소스의 DCore를 이전 버전으로 놓고, 더 새 버전이 모르는 키와 값, 새 형식의 안내 필터와 공조 배치를 남긴 상태에서 `preun`, `pre`, `post`를 실행하고, 다시 시작한 뒤의 두 서비스를 띄워 본 다음 다시 올린다. 읽을 수 있는 설정이 바뀌거나 후크와 서비스 시작이 실패하면 시험이 실패하므로, 정식판마다 이 시험을 통과해야 한다. 새 버전이 파일의 형식을 바꿀 때는 버전 번호도 바꿔야 이전 버전이 잘못 읽지 않는다.
- API 조회 제한(IP마다 시간당 60회)에 걸리면 피드에서 태그를 읽는다. 피드는 시험판과 공개를 중단한 버전을 구분하지 않는다. 새 버전은 GitHub가 최신 정식판으로 알린 하나만 고르고, 설치된 버전보다 높고 최신보다 낮은 버전은 보이지 않는다. 이전 버전은 1.0.4부터 모두 보이되, 확인하지 못했다는 사실을 받기 창과 설치 창에 적는다. GitHub가 최신이라고 알린 버전은 확인된 것이므로 적지 않는다. 받을 때 `SHA256SUMS`가 없으면 `missing`, 시험본이면 [UpdatePackage](../../toolchain/manager/app/src/kr/danpung/manager/UpdatePackage.java)가 `package`로 막는다. 공개를 중단한 정식판을 Pre-release로만 바꾸면 이 경로에서 걸러지지 않으므로 그 릴리스의 `SHA256SUMS`도 지운다.
- 받아 둔 파일은 그 버전의 공개를 중단한 뒤에도 고를 수 있다. 1.0.4 이후의 이전 버전은 **업데이트**를 누를 때 읽은 목록과 대조한다. API 목록에 없으면 공개를 중단했을 수 있다고, 피드로만 읽었거나 목록을 읽지 못했으면 확인하지 못했다고 설치 창에 적는다. API 목록은 최근 30개까지라 막지는 않는다. 이 말은 이전 버전이라는 줄을 대신하므로 800x480에서 P단 안내가 창 밖으로 밀리지 않는다.
- `reboot_pending=1`이면 카드에 다시 시작해야 한다고 계속 적는다. 파일은 받을 수 있지만 설치는 묻지 않는다.
- 진행 창을 숨기거나 앱을 나가도 작업은 이어진다. 그때는 끝나도 창을 열지 않고 결과를 카드에 적는다. 앱을 나간 동안 나온 결과는 돌아와서 한 번 보인 다음에 지운다. 확인을 취소하면 차량 상태의 답을 기다리지 않고 바로 멈춘다.
- 저장하지 않은 기록이 있으면 설치 창에 `segments`와 `incidents`의 수를 적고 **USB에 저장** 버튼을 함께 보여 준다. 이 버튼은 설치하지 않고 **기록** 탭에서 `collect`를 시작한다. 수는 화면이 갖고 있던 상태가 아니라 **업데이트**를 누른 때와 받기를 마친 때 새로 읽은 상태로 센다. 창을 띄워 둔 동안 기록이 생기거나 수가 달라졌으면 설치를 요청하지 않고 새 수를 적어 다시 묻는다. 1.0.4-r1보다 낮은 버전은 설치할 때 기록을 비우지 않는다. 그 버전들은 오류 기록을 앞의 10건까지만 읽고 1.0.0-r4는 하나도 읽지 않으므로, 읽지 못할 기록이 있을 때만 이전 버전이라는 줄에 그 사실을 함께 적고 같은 버튼을 보여 준다. 줄을 늘리면 800x480에서 P단 안내가 창 밖으로 밀린다.
- 설치할 때 받은 ZIP을 다시 확인하고 안쪽 패키지를 `files/update/danpung.zip`에 놓은 뒤 DCore에 `update <패키지 버전> <SHA-256>`을 보낸다. 답을 받으면 이 파일을 지운다. 답이 없으면 실패로 단정하지 않고 NEMESIS Manager에서 확인하도록 안내한다.
- 설치가 시작되면 NEMESIS가 앱을 먼저 지운다. 대기열에 넣은 뒤 5분이 지나도 앱이 살아 있으면 다시 시작한다는 안내를 거두고 NEMESIS Manager를 확인하도록 적는다. 그 사이 목록을 다시 확인하거나 파일을 받아도 카드의 P단 대기 안내와 처음 맡긴 시각은 유지한다. 미저장 기록의 수가 바뀌어 설치를 다시 묻거나 준비 단계에서 멈춰도 같다. 새 설치 명령을 보낸 뒤에도 DCore가 대기열을 사용 중이라고 답하면(`queue`) 기존 타이머를 유지한다. 다른 결과를 받으면 기존 타이머를 취소하고 새로 대기열에 들어간 설치에만 5분을 다시 센다.
- 받기 전에 설치까지 필요한 공간이 있는지 확인하고, DCore에 넘기기 전에 실제 패키지 크기로 다시 확인한다. 기준은 [DCore의 `space`](#14-받아-둔-업데이트의-설치-요청-update)와 같다. `/oem_data`로 옮기지 못한 차량인지는 DCore만 알 수 있어, 그때 더 필요한 공간은 설치를 요청할 때 확인한다. 모자라면 받다 만 다른 파일과 받아 둔 낮은 버전부터 지운다. 설치할 파일은 남긴다. 다 지워도 모자라면 아무것도 지우지 않고 알린다.
- DCore가 거절한 이유는 아래 표의 낱말에 맞춰 카드에 문장으로 적는다. `missing`과 `damaged`는 사용자가 할 일이 같아 같은 문장을 쓴다. 낱말이 없는 거절은 `설치를 요청하지 못했습니다`로 적는다.
- 자동 확인, 누른 확인, 받기, 설치 요청이 끝날 때마다 결과 번호 한 줄을 앱의 `files/update.check`, `update.get`, `update.install`에 남긴다. 확인할 때가 됐는데 쓸 수 있는 연결이 없어 요청을 보내지 않은 때도 남긴다. 화면의 말은 바뀌지 않는다. [번호와 형식](#update-results)
- SHA-256 비교는 GitHub에 올린 파일과 같은지를 확인하며 만든 사람을 증명하지 않는다.
- 앱 권한은 `INTERNET`과 `ACCESS_NETWORK_STATE`뿐이다. USB를 읽는 권한이 없어 USB 설치는 NEMESIS Manager가 맡는다.

[업데이트 부품 시험](../../tests/core/test_manager_update.py) · [앱 버튼부터 NEMESIS 대기열까지의 시험](../../tests/core/test_update_path.py) · [관리 앱 표시와 조작 시험](../../tests/core/ManagerUiContractTest.java) · [분리 작업 시험](../../tests/core/test_storage_export.py) · [적용 보고와 실제 파일 대조](../../tests/core/test_native_integrity.py) · [관리 앱 명령 전달 시험](../../tests/core/ManagerBridgeTest.java)

## 1.0.3-r4 관리 앱

[관리 앱 `1.0.3-r4`, `versionCode=80`](../../toolchain/manager/app/src/kr/danpung/manager/About.java)은 [일곱 메뉴](../USER_GUIDE_KO.md#메뉴-찾기)를 사용합니다. 상단의 정식판·시험판은 설치 등급이고 일반 모드·개발 모드는 앱 설정입니다. `BUILD_RECEIPT.json`의 `build_tier`로 설치 등급을 확인할 수 있습니다.

- [새 기능 창](../../toolchain/manager/app/src/kr/danpung/manager/WhatsNew.java)은 앱 전용 `releases.xml`의 확인 버전과 APK의 버전 이름·코드를 비교한다. **다시 열지 않기**로 저장한 경우에만 같은 빌드에서 자동 표시를 멈춘다. **닫기**는 저장하지 않는다. 빌드를 내려도 확인 기록을 되돌리지 않는다.
- **1.0.3 → 1.0.4** 변경 사항을 안내합니다. [업데이트](../USER_GUIDE_KO.md#app-update), [CarPlay 음악 음량](carplay-music-panel.md), [추천 차선](../USER_GUIDE_KO.md#계기판-차선)을 확인하세요. 직전 시험판 번호에 따라 일부 항목을 빼지 않습니다. **정보 → 새 기능 다시 보기**에서 같은 내용을 확인할 수 있습니다.
- [안내 예시](../../toolchain/manager/app/src/kr/danpung/manager/GuidancePreview.java)는 고정된 주행 상황에 실제 설정을 적용한다. 공통 설정, AA 차선과 새 기능 창은 확인된 설정을 따른다. [필터 상세 화면](../../toolchain/manager/app/src/kr/danpung/manager/RouteEditor.java)은 선택한 규칙이나 편집 중 검사를 통과한 값을 보여 준다. 적용 중인 파일과 속성이 일치해야 DCore가 `nav_preview`의 수치 13개를 전달한다. 이름이나 경로는 이 필드에 넣지 않는다.
- 설정 백업 전체와 길안내 필터의 편집·저장·적용은 DCore의 [주차 확인](../../src/d-native/crates/d-core/src/startup.rs)을 통과해야 한다. 등록되지 않은 조합(`compat_tier=compat`)은 전원 신호를 읽지 않아 이 확인이 항상 거부된다. 등록 차종이라도 소프트웨어 버전이 다르면 여기에 든다. 필터 목록을 보거나 필터를 끄는 것은 된다. 관리 앱은 거부 코드가 `park`이고 `compat_tier=compat`일 때만 등록되지 않은 차량 또는 소프트웨어 버전이라고 알린다. 등록 조합도 시동 직후에는 전원 값이 없을 수 있어 다시 시도하라는 안내를 유지한다.
- [화면 전환](../../toolchain/manager/app/src/kr/danpung/manager/MainActivity.java)은 Android의 `Configuration.uiMode`에서 야간 모드 비트만 읽는다. 주간은 밝게, 야간은 어둡게 표시한다. 처음 상태가 미정이면 기존 어두운 화면으로 열고, 사용 도중 미정으로 바뀌면 기존 색을 유지한다. 화면을 다시 그릴 때 편집 초안과 보고 있던 예시를 복원한다. AA와 CarPlay 지도 테마 설정과는 별개다.
- 앱이 여는 창은 모두 [DanpungWindow](../../toolchain/manager/app/src/kr/danpung/manager/DanpungWindow.java)를 거친다. 배경, 제목, 본문, 목록, 버튼을 [DanpungColors](../../toolchain/manager/app/src/kr/danpung/manager/DanpungColors.java)로 칠하고 테마의 글자색에 맡기지 않는다. 제조사가 Holo 창 본문의 글자색을 연한 회색으로 바꿔 둔 펌웨어가 있어, 맡겨 두면 주간의 밝은 창에서 읽기 어렵다. 버튼이나 판이 없는 창에서는 있는 것만 칠한다. 창이 떠 있는 동안 주야간이 바뀌면 새 색으로 다시 칠한다. 배경을 칠할 수 없는 창은 글자도 연 때의 색으로 둔다. 목록을 스크롤해 새로 보이는 행도 그 창의 배경에 맞춘 글자색을 유지한다. 새 기능, Wi-Fi 안내와 길안내 필터처럼 내용을 앱이 직접 만든 창은 그 화면이 새로 연다. 필터에서 답을 기다리는 창, 오류를 알리는 창, USB 목록은 이전 색으로 읽을 수 있게 남고 다음 화면부터 새 색으로 연다.
- 주간의 글자색은 꺼진 버튼과 작은 설명까지 실제로 놓이는 모든 배경에서 명암비가 4.5:1 이상이고, 창의 본문은 7:1 이상이다. [관리 앱 표시와 조작 시험](../../tests/core/ManagerUiContractTest.java)이 화면을 차례로 지나며 실제 뷰와 색으로 잰다. 차량 화면의 밝기와 반사는 재지 않는다.
- **공통 설정 → 안내 보정 (알고리즘 기반)**에서 AA·CarPlay 도착 및 터널 설정을 고른다. [길안내 필터 편집기](../../toolchain/manager/app/src/kr/danpung/manager/RouteEditor.java)의 프리셋은 AA에만 적용한다. **계기판·HUD 차선 안내**와 **회전교차로 진행 방향**은 Android Auto 메뉴에 있다.
- [설정 사전](settings-reference.md#101-r7의-안내-보정)에서 정식 설치와 기본값 복원, 업데이트 시 적용 범위를 확인한다.

## 자동 오류 기록

[오류 기록과 USB 저장](incident-logs.md)에서 감지 조건, 메모리 한도, 오래된 기록 교체 순서와 ZIP 구조를 확인할 수 있다. 일반 기록을 꺼도 상태 감시기가 최근 1분의 진단 신호를 기억한다. 오류를 감지하면 최대 20건을 차량에 남긴다. 저장하지 않은 기록이 20건 모두 찬 뒤 AA·CarPlay를 시작하면 정차 후 USB 저장을 안내한다. 1.0.3-r4까지는 최대 10건이었고 한 건만 있어도 안내했다. `ui-state`의 `incidents`는 1건부터 20건까지의 전체 건수이고 `incident_links`는 그중 AA 연결이 끊긴 기록의 건수다. 0이면 줄을 생략한다.

<a id="100-r4-개발판의-표시-언어와-wi-fi-안내"></a>

## 1.0.0-r4의 표시 언어와 Wi-Fi 안내

관리 앱 59는 [상단 언어 버튼](../../toolchain/manager/app/src/kr/danpung/manager/MainActivity.java)에 현재 선택을 `KO` 또는 `EN`으로 표시합니다. 처음 열 때 한국어 시스템이면 한국어, 그 밖에는 영어를 사용합니다. 직접 선택하면 관리 앱의 비공개 환경설정에 저장합니다. 선택 전에는 시스템 언어 변경을 따라갑니다. 설정 탭, 상태 설명, 접근성 문구, 공조 편집기, 시나리오와 안내 창을 선택한 언어로 다시 그립니다. 차량 설정 키와 명령, 원시 진단 코드, USB 로그 형식은 유지합니다.

장치를 찾지 못하면 관리 앱이 [JMK QR](../../toolchain/manager/app/src/kr/danpung/manager/JmkQr.java)과 주소를 함께 표시합니다. **진단 → USB Wi-Fi 드라이버 안내**에서도 열 수 있습니다. QR의 한 칸은 정수 픽셀로 그리며 사방에 네 칸의 여백을 둡니다. 높이가 부족하면 안내 내용을 스크롤할 수 있습니다. 새 Android 권한과 인터넷 연결이 필요하지 않습니다.

<a id="100-r2-개발판의-무선-진단"></a>

## 1.0.0-r4의 무선 진단

관리 앱은 **진단 → 동글**에서 USB 칩셋 계열, 드라이버, 권장 사양, AP 관리 방식과 AA·CP 수신 예외를 표시합니다. 내장 Wi-Fi가 감지된 차량과 WLAN이 생성되지 않은 차량을 구분합니다. DCore가 부재를 확인하면 `wifi_notice=missing`을 전달합니다. 앱은 화면이 보이고 다른 작업과 안전 모드가 비활성일 때 안내 창을 한 번 표시합니다. 안내 창에서 **동글 확인**을 누르면 현재 장치를 다시 조회합니다. 자동 설치나 외부 앱 실행은 없습니다.

[USB Wi-Fi 패키지와 알림](usb-wifi-packages.md) 및 [수신 정책과 카운터](wireless-provider.md)를 참조하세요. CarPlay 연결 안정화는 내부 정책입니다. 적용 여부는 진단에서 확인합니다.

<a id="099-r5-native-설치와-수집-기록-해석"></a>

## 1.0.3-r4 Native 설치와 수집 기록 해석

정식판은 [관리 앱 80](../../toolchain/manager/release.json)와 DCore `103r4`를 사용합니다. [Native 정식 조립](native-dex-porter.md)에서 `package_variant=native`, `build_tier=official-release`와 시험 표식이 없는지 확인합니다.

- **설치 결과**는 해당 작업의 큐 등록, 작업 종료, `hooks.last`, `integrity`를 함께 확인합니다. `live`와 `out`은 대상 파일 수입니다. 패치 대상 13개와 추가 파일 8개의 적용 결과를 따로 대조합니다. 런타임 빌드 이름만으로 같은 버전의 ZIP을 구별할 수 없으므로 설치 ZIP의 지문과 `BUILD_RECEIPT.json`의 `package_variant`, `build_tier`도 보관합니다.
- **설치 시간**은 같은 작업의 큐 등록부터 성공 종료까지 비교합니다. [앱별 시간 수집기](../../src/d-native/crates/d-core/src/ctl/collect/timing.rs)는 Fast와 Java 포터의 마지막 기록을 읽습니다. 다른 설치 방식으로 바꾸거나 캐시를 재사용하면 예전 값이 남습니다. `last_fast_ms`와 `last_porter_ms`를 [Native 설치본](native-dex-porter.md)의 시간으로 합산하지 마세요. Java의 단계 합계에는 VM 시작과 순정 최적화가 빠집니다.
- **USB 저장**을 요청할 때 정리 작업이 `collect.pin`을 사용 중이면 [수집기](../../src/d-native/crates/d-core/src/ctl/collect.rs)가 최대 1초 동안 잠금을 재시도합니다. [기록기](../../src/d-native/crates/d-core/src/supervisor/mod.rs)는 저장 공간 검사와 정리를 끝낸 뒤 주기별 준비 신호를 보냅니다. USB의 `REPORT.txt`에서 기본 기록 손실과 상세 기록 생략을 구분합니다.

## 관리 앱과 DCore

관리 앱 버전 코드는 직전 `1.0.2-r7`의 75에서 `1.0.3-r4`의 80으로 바뀌었습니다. 앱과 [셸 진입점](../../packaging/runtime/dp-manager/control.sh)은 관리와 진단을 [DCore](../../src/d-native/crates/d-core/src/ctl/mod.rs)에 위임합니다. 사용자 설정 30개와 내부 정책 6개를 구분합니다.

단풍 관리 앱(`DanpungManager.apk`, 패키지명 `kr.danpung.manager`)은 국내형 Gen5W 헤드유닛에 설치된 단풍 LivePatch 런타임의 현재 상태를 조회하고, 사용자가 선택한 설정·진단·안전 모드·복구 작업을 NEMESIS 루트 브리지를 통해 `bin/DCore ctl`(및 호환 트램펄린 `dp-manager/control.sh`)에 위임합니다. 차량의 순정 설정 앱은 단풍의 근접 안내 거리, 스마트폰 공조 선언, CarPlay 표시·오디오 설정 네 가지, 무선 오디오 버퍼, 진단 링 버퍼 수집 및 USB 저장 상태를 알지 못하므로, 관리 앱이 이를 단일 인터페이스로 통합하고 **설정 파일에 영구 저장된 값**과 **현재 차량 런타임이 실제로 읽고 있는 값**을 명확히 구분해 표시합니다.

[화면 조건](climate-theme.md)에 따라 `cp_view`에는 `wide`, `split`, `compact`, `pending`을 표시합니다. `cp_mode_live`는 연결에서 관찰한 결과입니다. 관찰 전 상태와 S0을 구분하세요. `cp_stability`는 일반·개발 모드 공통 내부 설정입니다.

[사용자 안내](../USER_GUIDE_KO.md) · [설치 및 안전 모드 안내](../INSTALL_AND_SAFEMODE_KO.md) · [30개 설정값과 내부 값 6개 사전](settings-reference.md) · [공개본 검증 범위](../VERIFICATION_KO.md)

CarPlay 테마 보호 상태에서 **재시도**를 누르면 DCore가 이전 응답을 지웠는지 확인하고 `sys.danpung.cpretry`에 요청을 기록합니다. DiPO 워커는 요청을 받으면 `busy`를 기록하고 유휴 상태에서 보호를 해제한 뒤 `done`을 기록합니다. 관리 앱은 보호 속성 `0`과 완료 응답을 함께 확인해야 성공을 표시합니다. [제어 명령](../../src/d-native/crates/d-core/src/ctl/settings.rs) · [DiPO 워커](../../src/kr-cptheme/java/kr/danpung/cpc/DanpungTheme.java)

---

## 1. 전체 아키텍처: `DanpungManager.apk` ↔ NEMESIS 루트 브리지 ↔ `bin/DCore`

단풍 관리 스택은 권한 분리(unprivileged UI 프로세스 vs root `DCore` 네이티브 제어 계층)와 비차단 동시성(UI 스레드 보호 + 백그라운드 작업 분리)을 전제로 설계되었습니다.

```mermaid
flowchart LR
    UI["MainActivity (API 18 UI Thread · v80)"]
    B1["Primary Bridge (queue + 120s timeout)"]
    B2["markBridge (instant mark / scenario)"]
    B3["stopBridge (instant pattern-stop)"]
    NR["/system/xbin/nemesis root -c"]
    CTL["bin/DCore ctl (control.sh와 같은 실행 경로)"]
    TXN["ctl/settings + transaction.rs (25 공개 / 20 은퇴 / 46 정리)"]
    HOOKS["DCore hook pre/post/preun/postun (scripts/*.sh 트램펄린)"]
    CONF["/data/nemesis/danpung-control/settings.conf + flag files"]
    PROP["Android persist.danpung.* / sys.danpung.* (DCore prop)"]
    LOGD["dp-logd ([service.1] DCore logd supervise · 상시 상세 필터)"]
    NHEALTH["dp-native-health ([service.2] DCore health supervise)"]
    CLIMATE["dp-climate ([service.3] DCore climate supervise)"]
    WIFI["dp-usbwifi ([service.0] DCore usbwifi)"]
    LP["nemesis livepatch (status / safe / repair)"]

    UI --> B1
    UI --> B2
    UI --> B3
    B1 --> NR
    B2 --> NR
    B3 --> NR
    NR --> CTL
    CTL --> TXN
    CTL --> HOOKS
    TXN --> CONF
    TXN --> PROP
    CTL --> LOGD
    CTL --> NHEALTH
    CTL --> CLIMATE
    CTL --> WIFI
    CTL --> LP
```

### 1.1 다중 브리지 동시성 (`bridge` · `markBridge` · `stopBridge`)

`MainActivity`는 단일 실행 파이프라인에 모든 버튼을 직렬화하지 않고, 응답 지연이 치명적인 작업을 독립 브리지로 분리합니다. [MainActivity.java](../../toolchain/manager/app/src/kr/danpung/manager/MainActivity.java)

| 브리지 인스턴스 | 담당 요청 | 동시성 및 대기열 정책 | 셸 잠금(`take_lock`) 여부 |
|---|---|---|---|
| `bridge` (주 브리지) | `ui-state`, `set`, `defaults`, `start`, `stop`, `collect`, `job-status`, `job-read`, `diag *`, `livepatch-*`, `erase-unsaved`, `pattern *`, `scenario-arm`, `dev-*`, `cc-layout`, `cpcc-layout`, `cc-preset-save`, `cpcc-preset-save`, `cc-preset-clear`, `cpcc-preset-clear`, `cp-theme-retry` | 한 번에 1건만 실행합니다. 실행 중 들어온 요청은 중복을 제거한 FIFO 대기열(`queue`)에 넣고, 완료 시 `StatusModel.nextCall()`로 이어 실행합니다. 실행 중에는 일반 액션 버튼을 비활성화합니다. | 읽기 전용 조회(`ui-state`, `job-status`, `job-read`, `diag`, `livepatch-status`)는 잠금 없음. 쓰기/상태 변경 작업은 디렉터리 잠금 획득 |
| `markBridge` (증상·시나리오 전용) | `mark <1-5> [age_s]`, `scenario <n> <step> <result> [age_s]` | USB 저장이나 `ui-state` 조회가 진행 중이어도 대기하지 않고 즉시 실행됩니다. 동일 증상 연타는 `marks` 맵에서 1건으로 병합하며, 앞선 마크가 전송 중일 때 대기한 버튼은 누른 시각(`SystemClock.elapsedRealtime()`)과의 차이(`StatusModel.markAge()`, `0..9999`초)를 함께 전달해 타임스탬프 정확도를 보전합니다. | **잠금 없음** (`marks.txt` 한 줄 append 및 `toolbox log` 기록만 수행) |
| `AppUpdate`의 브리지 (업데이트 전용) | `ui-state`, `update <패키지 버전> <SHA-256>` | 업데이트의 작업 스레드에서 한 번에 하나씩 실행합니다. 다른 버튼을 막지 않습니다. 단풍의 다른 작업과 겹치면 DCore가 `busy`로 거절합니다. | `ui-state`는 잠금 없음. `update`는 답할 때까지 획득 |
| `stopBridge` (패턴 중단 전용) | `pattern-stop` | 주차 상태 계기판 패턴 시험 도중 사용자가 중단을 누르면 `job-status` 폴링이나 다른 설정 호출을 기다리지 않고 즉시 `pattern.sh` 자식 프로세스(`job.child`)에 `SIGTERM`을 전달합니다. `SIGTERM`을 받은 `pattern.sh`의 `finish()` 트랩이 계기판 프레임을 순정 상태로 복구합니다. | **잠금 없음** (`job.child` PID 소유권 검증 후 `kill -TERM`) |

> **Gen5W KitKat `onBackPressed()` 특수 대응:** 기준 V039 펌웨어의 순정 `Activity.finish()` 경로는 `android.permission.GET_TASKS` 권한을 요구하며, 일반 앱인 `DanpungManager`가 기본 뒤로 가기로 `finish()`를 타면 예외로 종료됩니다. 따라서 `MainActivity.onBackPressed()`는 `relaunchResetTab = true`만 설정하고 `moveTaskToBack(true)`로 앱을 백그라운드로 보냅니다. 이후 사용자가 다시 아이콘으로 진입하면 첫 유효 `ui-state` 응답 시 기록·작업이 진행 중이 아닐 때 기본 탭(**기록**)으로 복귀하고, 후방 카메라·통화·프로젝션 화면이 잠시 덮었다가 돌아온 경우에는 기존 탭을 유지합니다.

### 1.2 `Bridge.allowedAction()` 화이트리스트와 실행 격리

`Bridge.java`는 UI에서 조립한 고정 액션 문자열만 `/system/xbin/nemesis root -c "exec /data/nemesis/apps/danpung/bin/DCore ctl <action>"`으로 넘깁니다(`dp-manager/control.sh` 역시 동일한 `exec /data/nemesis/apps/danpung/bin/DCore ctl "$@"` 트램펄린입니다). 사용자 자유 입력 문자열은 앱 어디에서도 받지 않으며, 실행 직전 `Bridge.allowedAction()`이 일반 명령(`cp-theme-retry`, `(?:cc|cpcc)-preset-clear [1-3]`, CarPlay 표시·오디오 설정과 공조 배치 포함)은 **80자 이하 + `CONTROL_ACTION` 정규식 전체 일치(`matches()`)**로, `cc-layout <spec>` 및 `cc-preset-save <1-3> <spec>`은 **`ClimateLayoutSpec.isValidSpec()`**(최대 200자, 순수 ASCII `[A-Za-z0-9_,:-]`, 프리셋 `1..7` 또는 `v2:<stepper|compact>:<leftCsv|->:<rightCsv|->`, 20개 허용 토큰·중복·스마트시트 충돌 검증)으로, `cpcc-layout <v1:...>` 및 `cpcc-preset-save <1-3> <v1:...>`은 **`CpClimateLayout.parse()`**(`>= 0`, 22비트 CarPlay 공조 마스크)로 강제합니다. [Bridge.java](../../toolchain/manager/app/src/kr/danpung/manager/Bridge.java) · [ClimateLayoutSpec.java](../../toolchain/manager/app/src/kr/danpung/manager/ClimateLayoutSpec.java) · [CpClimateLayout.java](../../toolchain/manager/app/src/kr/danpung/manager/CpClimateLayout.java)

- **의미적 값 강제(Defense-in-Depth):** 예를 들어 무선 Android Auto 오디오 버퍼 변경 시 UI는 `set aa_buffer large` 또는 `set aa_buffer normal`만 허용하고, 내부 프레임 수에 해당하는 `set aa_buffer 36`이나 `set aa_buffer 24`는 Java 정규식 단계(`set aa_buffer (?:normal|large)`)와 셸 `control.sh` 1차 `case` 검증 양쪽에서 모두 거부합니다. 이렇게 UI 계약을 의미적 라벨로 고정함으로써 향후 펌웨어별 내부 크레딧 윈도우 값이 바뀌더라도 앱과 제어 스크립트의 인터페이스가 깨지지 않습니다.
- **내부 진입점 차단:** 패키지 수명 주기 전용 명령(`reconcile`, `stop-for-uninstall`), 수동 북마크 명령(`status`), 내부 자식 호출(`pattern-note`, `job <...>`)은 `Bridge.allowedAction()` 목록에 의도적으로 제외되어 있어 UI 앱에서 호출할 수 없습니다.
- **출력·시간 상한:** `ProcessBuilder.redirectErrorStream(true)`로 표준 출력과 오류를 합치고, 별도 데몬 리더 스레드(`danpung-control-output`)가 UTF-8로 **최대 `16,384`자**까지만 보관합니다. 호출 제한 시간은 **120초(`TIMEOUT_MS`)**이며, 시간 초과 시 프로세스를 `destroy()`하고 실패(`-1`)를 돌려줍니다. 단, 이미 `do_detach()`로 분리된 차량 작업(`collect`, `pattern`, `livepatch-repair`)은 백그라운드에서 계속 수행되므로 앱은 이후 `job-status`로 실제 완료 여부를 다시 조회합니다.

### 1.3 `StatusModel` 응답 검증과 낙관적 UI 거짓 표시 방지

`MainActivity`는 사용자가 스위치를 눌렀다고 해서 UI 토글을 먼저 옮기지 않습니다. 모든 스위치와 숫자 라벨은 오직 차량(`control.sh ui-state`)이 돌려준 최신 상태를 기준으로만 렌더링됩니다. [StatusModel.java](../../toolchain/manager/app/src/kr/danpung/manager/StatusModel.java)

1. **키/문장 분리 파싱 (`StatusModel.parse`):** 응답의 각 줄에서 첫 `=` 앞부분이 `[A-Za-z0-9_.-]+` 토큰이면 `key=value` 상태 맵에 저장하고, `out=`으로 시작하면 작업 출력 문장(`lines`)으로 수집합니다. `설정했습니다: ar_dist_m=110`처럼 공백이나 한글이 포함된 문장은 `isKey()`가 거짓을 반환하므로 상태 키로 오인하지 않고 알림 문장으로 보존합니다.
2. **필수 계약 키 검증 (`validState`):** `ui-state` 응답은 **`exitCode == 0`이고 `build` 키와 `job` 키가 모두 존재할 때만** 유효(`statusValid = true`)로 인정합니다. NEMESIS 루트 브리지 오류, 부팅 미완료 거부, 부분 출력 절단이 발생하면 `statusValid = false`를 유지하고 모든 스위치를 `SwitchDrawable.UNKNOWN`(가운데 회색) 상태로 잠그며 1초 뒤 재조회(`retryState`)를 예약합니다.
3. **작업 완료 보고와 `lost` 판별 (`followUp` · `job_unread` · `job-read`):**
   - `collect`, `pattern`, `livepatch-repair`는 수십 초~수 분이 걸리므로 `control.sh`가 `do_detach()`로 표준 입출력을 닫은 독립 프로세스(`control.sh job ...`)를 띄우고 즉시 `job=started`를 반환합니다.
   - `MainActivity`는 작업이 실행 중(`job=running`)이면 `150 → 300 → 500 → 1,000 ms`(`JOB_POLL_MS`) 적응형 무잠금 폴링으로 `job-status`를 조회해 `job.out`의 마지막 24줄(`JOB_LINES[24]` 링 버퍼)을 표시합니다(읽기 전용 조회는 일반 UI를 잠그지 않고 충돌 작업 버튼만 비활성으로 유지해 1 Hz 버튼 깜빡임을 제거했습니다).
   - 작업이 앱 종료나 재부팅 사이에 끝났더라도 `control.sh`는 `/data/nemesis/danpung-log/run/job.read` 파일이 생길 때까지 `job_unread=1`을 보고합니다. `StatusModel.followUp()`은 이를 감지해 `job-status`를 1회 조회하고, 사용자 화면에 결과를 표시한 뒤 `job-read`로 확인 마커를 기록합니다. 인스턴스 플래그 `jobAnswered` 덕분에 `job.read` 쓰기가 실패하는 디스크 오류 상황에서도 폴링 무한 루프에 빠지지 않습니다.
   - `control.sh`의 `job_read()`는 `job.state`가 `running`인데 `job.pid` 소유 프로세스가 사라진 경우 즉시 `lost`로 단정하지 않고 `job.state`를 한 번 더 읽습니다. 종료 트랩(`on_exit`)이 `job.state`를 `done`으로 갱신한 직후 `job.pid`를 지우는 찰나의 경합(race)만 `done`으로 구제하고, 실제 비정상 종료·전원 차단으로 소유자가 사라진 작업은 `lost`로 보고합니다.
4. **현재값 강조, 공조 프리셋·초안 제어 및 AA 전원 첫 칸 안내 (`MainActivity` · `ClimateLayoutSpec`):**
   - **공통 설정**과 **Android Auto** 탭에서는 고정 거리, 공통 공조, DPI, 버퍼의 현재 적용값을 단풍색 테두리로 표시해 선택 상태를 즉시 식별할 수 있습니다.
   - 공통 공조를 켠 상태에서 [AA·CarPlay 공조 요소 편집](climate-103.md#공조-요소-편집과-내-프리셋)에서 내 프리셋(`1..3`)을 불러온 뒤 적용하면 다음 연결부터 반영됩니다. 비어 있는 슬롯의 저장과 기존 슬롯의 덮어쓰기를 구분해 안내하며, 편집 중인 초안이 있을 때만 적용·되돌리기 버튼을 활성화합니다.
   - `0.9.6-r4`(`versionCode=24`)에서는 KitKat API 19 `StateListDrawable → LayerDrawable.mutate()` NPE를 `LayerDrawable` 완전 제거 및 6개 커스텀 `Drawable` `ConstantState` 구현으로 원천 차단하고, 전체화면·우상단 닫기 버튼, 2상태(`탐지됨`/`미탐지`) 공조 사양 표시, 그리고 `ClimateLayoutSpec.powerNotFirst()` 기반의 AA 공조 전원 첫 칸 이동 미리보기(`ccPowerFirst` 버튼·`ccLeftWarnLine` 경고)를 제공합니다. [MainActivity.java](../../toolchain/manager/app/src/kr/danpung/manager/MainActivity.java) · [ClimateLayoutSpec.java](../../toolchain/manager/app/src/kr/danpung/manager/ClimateLayoutSpec.java)

### 1.4 받아 둔 업데이트의 설치 요청 (`update`)

앱이 내려받은 단풍 패키지를 NEMESIS 설치 대기열에 넣는 동작입니다. 앱은 `update <패키지 버전> <SHA-256>`만 보냅니다. 파일 위치는 `/data/data/kr.danpung.manager/files/update/danpung.zip`으로 정해져 있습니다. [DCore의 update.rs](../../src/d-native/crates/d-core/src/ctl/update.rs)가 처리합니다.

앱은 자기 폴더의 파일을 언제든 바꿀 수 있습니다. 그래서 DCore는 루트만 읽을 수 있는 사본(`danpung-log/run/update.zip`, 0600)을 만들면서 지문을 계산하고, 그 사본만 검사해 NEMESIS에 넘깁니다. NEMESIS 1.17.4의 `queue add`는 끝나기 전에 파일을 `/data/nemesis/queue-zips`로 복사합니다. 따라서 DCore의 사본은 결과와 관계없이 바로 지웁니다. 지우기 전에 전원이 끊기면 다음 부팅에서 [기록 서비스](../../src/d-native/crates/d-core/src/supervisor/mod.rs)가 시작할 때 지웁니다.

성공하면 `update=queued`와 `seq=<작업 번호>`를 답하고 0으로 끝납니다. 거절하면 `update_error=<낱말>`을 답하고 1로 끝납니다. 아래 순서로 확인하며 처음 걸린 조건을 답합니다.

| 낱말 | 거절하는 조건 |
|---|---|
| `compat` | 확인된 차종과 펌웨어가 아님 |
| `busy` | 단풍의 다른 작업이나 같은 요청이 실행 중 |
| `nemesis` | NEMESIS가 1.17.4보다 이전. `/system/xbin/nemesis version`의 답으로 확인 |
| `queue` | NEMESIS에 대기 중이거나 실행 중인 작업이 있음. 대기열을 거치지 않은 설치·제거·초기화·업데이트도 `/data/nemesis/queue/job.lock`의 잠금으로 확인하며, 잠금 파일을 읽지 못한 때도 같음 |
| `restart` | 설치 후 다시 시작하지 않았거나, 다른 패키지가 재시작을 요청했거나, 재시작 여부를 알 수 없음 |
| `settings` | `settings.txn`, `settings.restore`, `nav.rollback` 가운데 하나가 남아 있음. 이전 버전으로 바꾸기 전에 설정을 보관하지 못한 때도 같음 |
| `park` | P단과 속도 0을 확인하지 못함. 안전 모드에서는 이를 알리는 앱이 돌지 않아 항상 이 답이며, 앱이 안전 모드를 이유로 적는다 |
| `missing` | 파일이 없거나 비었거나 16 MiB를 넘음. 링크, 다른 이름이 있는 파일, 일반 파일이 아닌 것도 받지 않음 |
| `space` | `/data`의 여유가 패키지 크기의 네 배에 73 MiB를 더한 값보다 적음. DCore의 사본과 NEMESIS가 요구하는 세 배를 쓴 뒤에도 기록할 공간을 남김. NEMESIS가 `livepatch/out`을 `/oem_data`로 옮기지 못한 차량에서는 113 MiB를 더함. NEMESIS는 이때 `/data`에 100 MiB와 패치할 파일의 크기를 요구하는데 이전 버전을 내린 다음에야 확인하기 때문 |
| `damaged` | 사본의 SHA-256이 요청과 다름 |
| `depends` | 이 패키지가 요구하는 다른 패키지(지금은 `usb-handler`)가 없거나 버전이 낮음. `nemesis pkg-info`는 이때도 `compat=full`로 답하므로 `dep-missing`과 `dep-version` 줄로 확인 |
| `package` | `nemesis pkg-info`로 읽은 ID나 버전이 요청과 다르거나, 패키지가 잠겼거나, 이 차량과 맞지 않음. 이 패키지에 의존하거나 충돌하는 다른 패키지가 있다고 답한 때도 같음 |
| `refused` | NEMESIS가 대기열에 넣지 않음 |

패키지를 확인한 다음 `queue`, `restart`, `park` 조건을 한 번 더 확인하고 대기열에 넣습니다. 위험을 감수하는 `--accept-risk`는 쓰지 않습니다. `queue add`가 45초 안에 답하지 않으면 대기열을 다시 읽어 작업이 들어갔는지 확인합니다. 복사하다 멈춰 내용 없는 작업만 새로 남았으면 `queue delete`로 그 작업과 복사하던 파일을 지웁니다. 루트 권한이 없거나 부팅이 끝나지 않은 때는 다른 동작과 같은 거부 문장을 답합니다.

설치된 버전보다 이전 버전을 넣을 때는 `settings.conf`를 `danpung-control/settings.txn.tmp.kept`에 한 벌 남깁니다. 이전 버전이 모르는 설정을 지우고 모르는 값을 기본값으로 바꾸기 때문입니다. 읽지 못하는 새 형식의 안내 필터와 공조 배치 파일은 지우지 않으므로 다시 올리면 그대로 쓰입니다. 관리 앱을 지워도 남으며, 1.0.0-r4 이후의 단풍을 제거하면 함께 지워집니다. 자동으로 되돌리지는 않습니다.

설치가 끝나면 [설치 훅](../../src/d-native/crates/d-core/src/hooks/mod.rs)이 이전 버전의 일반 기록과 오류 기록을 비웁니다. 앱, USB, NEMESIS Manager 가운데 무엇으로 설치해도 같은 훅을 지납니다. `pre`는 `d.build`가 있으면 이미 설치된 단풍을 바꾸는 설치로 보고 `hooks.last`에 `update=1`을 적습니다. `post`가 성공하고 바로 앞의 줄이 그 `pre`의 성공일 때만 **미저장 삭제**와 같은 [`erase()`](../../src/d-native/crates/d-core/src/ctl/actions.rs)를 실행합니다.

- 처음 설치했거나 `pre`, 패치, `post` 가운데 하나라도 실패하면 기록을 그대로 둡니다. NEMESIS 1.17.4는 실패한 업데이트를 되돌릴 때 보관한 폴더(`apps/.danpung.old`)에서 이전 버전의 `pre`와 `post`를 다시 실행합니다. 그 폴더에서 실행한 `pre`는 `update=0`으로 적어 구분합니다.
- 기록기가 아직 실행 중이면 먼저 멈춥니다. NEMESIS가 훅 다음에 새 버전의 서비스를 시작하므로 **Later**를 눌러 재시작을 미뤄도 상시 기록과 오류 기록은 바로 이어집니다.
- 직접 시작한 기록은 이전 버전의 `preun`과 새 버전의 `post`가 표식 `session`을 되돌려 놓아 이어집니다. 1.0.4-r0까지의 `preun`은 이 표식을 지웠으므로 그 버전에서 올린 직후에는 직접 시작한 기록이 꺼져 있습니다.
- USB 저장이 진행 중이면 비우지 않습니다. 저장이 성공하면 그 작업이 저장한 기록을 직접 지웁니다.
- 설정, `hooks.last`, NEMESIS의 설치 기록과 `queue-zips`의 패키지는 지우지 않습니다. 비우지 못해도 설치는 성공으로 끝납니다. 결과는 [`update.erase`](#update-results)에 남습니다.
- 설치한 뒤 다시 시작하기 전까지는 앱이 이전 버전으로 실행됩니다. 그동안 생긴 오류 기록에는 `reboot_pending=1`과 `boot_build`가 남습니다.

[훅 시험](../../src/d-native/crates/d-core/src/hooks/update_tests.rs)은 처음 설치, 업데이트, 같은 버전의 재설치, 되돌리기, `post` 실패, USB 저장 중, 기록기 실행 중을 NEMESIS와 같은 순서로 실행합니다. [저장 시험](../../tests/core/test_storage_export.py)은 업데이트한 뒤와 차량을 다시 시작한 뒤에 실제 기록기와 오류 기록기가 다시 기록하는지 확인합니다.

<a id="update-results"></a>

#### 저장하는 로그에 남는 결과 번호

USB에 저장한 `sysinfo.txt`에는 업데이트의 마지막 결과가 다섯 줄로 나옵니다. 각 줄은 `이름=v=1 at=<초> by=<누가> rc=<번호>`입니다. `at`은 차량 시계의 1970년부터 센 초이고, `by`는 자동이면 `0`, 버튼이면 `1`입니다. 결과가 없으면 `none`, 정해진 형식이 아니면 `invalid`입니다. DCore는 숫자 세 개가 정해진 범위에 있을 때만 옮기므로 네트워크 이름이나 다른 글은 저장본에 들어가지 않습니다.

| 이름 | 쓰는 곳 | 내용 |
|---|---|---|
| `update.check` | 앱 | 마지막 확인. 자동 확인도 포함 |
| `update.get` | 앱 | 마지막 받기 |
| `update.install` | 앱 | 마지막 설치 요청에서 앱이 본 결과 |
| `update.request` | DCore | 마지막 설치 요청에 DCore가 한 답 |
| `update.erase` | DCore의 `post` 훅 | 업데이트한 뒤 이전 기록을 비운 결과 |

앱이 쓰는 번호입니다. 이미 저장된 로그도 같은 번호로 읽으므로 순서를 바꾸지 않고 뒤에만 더합니다.

| 번호 | 뜻 |
|---|---|
| 0 · 1 · 2 | 최신임 · 새 버전 있음 · 최신인지 확인하지 못함 |
| **3 · 4 · 5** | **쓸 수 있는 연결이 없어 보내지 않음.** 차례로 연결이 없음 · 내장 모뎀뿐인데 옵션이 꺼짐 · 내장 모뎀뿐인데 옵션을 읽지 못함 |
| 6 · 7 · 8 · 9 | 차량 시각이 틀림 · 연결 거절 · 응답 없음 · 연결 끊김 |
| 10 · 11 · 12 | 인증서 확인 실패 · 다른 주소로 넘김 · GitHub 조회 제한 |
| 13 · 14 · 15 | 파일 없음 · 이어 받을 위치가 틀림 · 그 밖의 HTTP 응답 |
| 16 | 취소 |
| 17 · 18 · 19 · 20 · 21 | 내용을 읽지 못함 · 너무 큼 · 손상됨 · 단풍 설치 파일이 아님 · GitHub의 지문과 다름 |
| 22 · 23 · 24 | 공간 부족 · 쓰기 실패 · 차량 상태를 읽지 못함 |
| 25 | 받기를 마침. `update.install`에서는 기록의 수가 달라져 다시 물음 |
| 26 · 27 · 28 | 대기열에 넣음 · 답이 없음 · 5분이 지나도 설치되지 않음 |
| 29 · 30 · 31 · 32 | 등록되지 않은 차량 · NEMESIS가 낮음 · 이미 설치된 버전 · 확인하지 않은 이전 버전 |
| 98 · 99 | DCore가 거절함(이유는 `update.request`) · 여기 없는 이유 |

- `update.request`는 `0` 대기열에 넣음, `1` `compat`, `2` `busy`, `3` `nemesis`, `4` `settings`, `5` `park`, `6` `missing`, `7` `damaged`, `8` `space`, `9` `package`, `10` `depends`, `11` `queue`, `12` `restart`, `13` `refused`, `99` 그 밖의 이유입니다. 낱말은 [위의 표](#14-받아-둔-업데이트의-설치-요청-update)와 같습니다.
- `update.erase`는 `0` 비움, `1` 잠금을 얻지 못함(보통 USB 저장 중), `2` USB 저장 중, `3` 기록기를 멈추지 못함, `4` 비우지 못했거나 일부만 비움입니다.

NEMESIS가 앱을 바꾸면 앱의 자료도 지워져 앱이 쓴 세 줄은 `none`이 됩니다. 업데이트가 실패해 이전 버전을 다시 설치한 때도 같으므로 **`none`은 성공했다는 뜻이 아닙니다.** `danpung-control`에 있는 `update.request`와 `update.erase`는 남고, 단풍을 제거하면 지웁니다. 1.0.4-r1에서 올린 직후에는 `update.request`가 `none`입니다.

설치가 성공했는지는 `build`의 버전과 `update.erase`의 시각으로 봅니다.

- 실패한 업데이트는 기록을 비우지 않으므로 `update.erase`는 앞선 업데이트의 시각 그대로입니다. 앱에서 요청한 설치라면 `update.erase`의 `at`이 `update.request`의 `at`보다 나중이어야 성공입니다. `rc`는 비운 결과일 뿐이라 0이 아니어도 설치는 성공입니다.
- `hooks.last`로는 구분하지 못합니다. 이전 버전으로 되돌린 설치도 성공한 설치와 같은 줄을 남깁니다.
- 1.0.4-r1과 그 이전 버전은 `update.erase`를 쓰지 않습니다. 그 버전으로 내렸다면 `build`로 봅니다.

여기 적은 내용은 PC 시험으로 확인했습니다. [번호와 저장본 시험](../../tests/core/test_storage_export.py) · [거절 번호 시험](../../tests/core/test_dcore_update.py) · [앱이 남기는 번호 시험](../../tests/core/ManagerUiContractTest.java)

`ui-state`에는 업데이트 화면이 쓰는 두 값이 있습니다.

- `net_modem`은 NEMESIS의 내장 모뎀 사용 설정입니다. 켜져 있으면 `1`, 꺼져 있거나 설정한 적이 없으면 `0`, 확실히 읽지 못하면 `unknown`입니다.
- `reboot_pending`은 단풍을 설치한 뒤 다시 시작하지 않았으면 `1`, 다시 시작했으면 `0`, 확인하지 못하면 `unknown`입니다.

[DCore 동작 시험](../../tests/core/test_dcore_update.py)은 낱말마다 그 조건 하나만 깨뜨리고, 복사하는 동안 바뀐 파일과 링크, 두 번 누른 요청을 확인합니다. [이어진 시험](../../tests/core/test_update_path.py)은 앱의 버튼에서 시작해 받은 ZIP을 풀고, 차량과 같은 Bridge 명령으로 ARM DCore를 실행한 뒤 시험용 `nemesis`가 받은 인수와 파일, 앱에 보이는 한국어와 영어를 대조합니다. 모두 ① PC 검증이며 실제 NEMESIS의 설치와 차량 동작은 포함하지 않습니다.

---

## 2. 런타임 `mksh` 제거, 9개 트램펄린 + `DCore` 이관 및 비상 USB `mksh` 하드닝 (`R43` 교훈)

국내 Gen5W 헤드유닛(Android 4.4.2 KitKat)은 GNU coreutils나 BusyBox 없이 최소한의 **`mksh`(MirBSD Korn Shell)**와 **`toolbox`**만 탑재하고 있습니다. `0.9.7-r2`까지는 제어·설정·로그 필터(`common.sh`, `settings.sh`, `logfilter.sh`, `detailfilter.sh`, `pattern.sh` 등)를 `mksh`로 유지했으나, **`0.9.7-r3`에서 해당 5개 셸 스크립트를 완전히 제거(`packaging/files.json` 27 → 22개)**하고 모든 런타임 로직을 정적 Rust 실행기 `bin/DCore`(`ctl`, `hook`, `logd`, `health`, `climate`, `usbwifi`)로 완전 이관했습니다. [설치 전 스크립트](../../packaging/runtime/scripts/pre.sh)는 패키지 작업 디렉터리의 `./bin/DCore`를 호출합니다. 나머지 8개 스크립트는 [NEMESIS 1.17.4 저장소 이전](native-dex-porter.md) 여부를 확인합니다. 기존 `/data/nemesis/apps` 디렉터리 또는 정확한 `/data/nemesis/storage/apps` 링크를 확인한 뒤 해당 경로의 `danpung/bin/DCore`를 실행합니다. 상대 경로와 중첩 링크를 거부합니다. [관리 앱 명령](../../packaging/runtime/dp-manager/control.sh)과 [기록 서비스](../../packaging/runtime/dp-manager/logd.sh)도 이 검사를 적용합니다.

### 2.1 Here-Document(`<<EOF`) 및 Here-String(`<<<`) 전면 금지

Android 4.4.2 `mksh`는 here-document(`<<EOF`)와 here-string(`<<<`) 본문을 파이프 메모리가 아니라 **임시 파일(`$TMPDIR/shXXXXXX.tmp`, 미설정 시 `/tmp/shXXXXXX.tmp`)**에 기록한 뒤 열어 읽습니다. 그러나 Gen5W 헤드유닛의 루트 파일시스템(`/`)은 읽기 전용(`ro`)으로 마운트되어 있으며 NEMESIS 서비스·훅 실행 환경에서 `TMPDIR`이 설정되지 않는 경우가 많습니다. 그 결과 heredoc을 사용한 셸 함수는 실차에서 예외 없이 다음 오류로 실패합니다.

```text
can't create temporary file /tmp/shXXXXXX.tmp: Read-only file system
```

단풍은 모든 배포 셸 스크립트에서 heredoc/here-string을 100% 제거하고 다음의 순수 인셸(in-shell) 패턴으로 대체했습니다.

- **개행 기반 줄 순회:** `common.sh`의 `ll_procs()`, `conn_bt()`, `ll_dir_kib()`, `ll_free_mib()`, `control.sh`의 `lp_state_for()`, `lp_read_status()`, `lp_featurexml_status()`, `safemode/NEMESIS.sh`의 안전 모드 중복 부팅 방지 파서 모두 `while read <<EOF` 대신 셸 내장 매개변수 확장으로 줄을 분리합니다.
  ```sh
  _rest=$_out$_nl
  while [ -n "$_rest" ]; do
      _line=${_rest%%"$_nl"*}
      _rest=${_rest#*"$_nl"}
      ...
  done
  ```
- **문자열 직접 출력:** 다중 줄 파일(`settings.conf`, `seg.meta`, `REPORT.txt`, `filter.stats`)은 `cat <<EOF` 대신 단일 `print -r -- "..."` 호출로 출력합니다.
- **정적 빌드 게이트 강제:** `tools/package_format.py`의 `check_livepatch_scripts()`는 `strip_shell_noncode()`로 주석·따옴표·`${...}`·`$((...))`를 벗긴 코드 본문에 `HEREDOC_RE`(`<<<?`)가 단 한 건이라도 나타나면 패키지 빌드를 즉시 실패시키며, `mksh -n` 문법 검사까지 함께 통과해야 합니다.

### 2.2 금지 외부 명령어 19종, 32비트 산술 및 특수 내장 명령어 주의점

1. **19개 금지 외부 명령 차단 (`BANNED_CMDS`):** `printf`, `awk`, `sed`, `head`, `tail`, `wc`, `od`, `find`, `xargs`, `cut`, `tr`, `sort`, `uniq`, `expr`, `basename`, `dirname`, `busybox`, `toybox`, `md5sum`은 Gen5W `toolbox`에 없거나 동작이 달라 `package_format.py`에서 전면 금지합니다. 대신 `print -r --`, `${var##*/}`, `${var%/*}`, `typeset -Z6`, `typeset -l`, `ls -l`, `df /data`, `md5`(toolbox), `grep`, `cmp`, `dd`만 사용합니다.
2. **`:` 특수 내장 명령 리다이렉션 금지:** POSIX/`mksh`에서 `:`는 특수 내장 명령이므로 `: > "$file"`이 파일 열기에 실패하면 오류 핸들러나 `||` 분기가 실행되지 않고 셸 전체가 즉시 종료됩니다. 따라서 빈 파일 생성/초기화는 항상 일반 내장 명령인 `ll_touch()` (`print -n 2>/dev/null > "$1"`)를 사용하며, 오류 메시지 억제용 `2>/dev/null`을 리다이렉션보다 먼저 배치합니다.
3. **32비트 정수 오버플로 방어:** 구형 32비트 `mksh`의 산술식은 32비트 부호 있는 정수(`2,147,483,647`)를 넘으면 래핑됩니다. `common.sh`의 `ll_dir_kib()`는 바이트 대신 `KiB` 단위로 합산하고, `logfilter.sh`의 `ranged()`는 10자리 숫자 문자열을 사전식 비교(`[[ "$_d" > 2147483647 ]]`)로 먼저 걸러냅니다.
4. **심볼릭 링크 차단과 데이터 전용 파싱:** `settings.conf`, `DANPUNG-DEV.ini`, 각종 플래그 파일은 절대 `.`으로 소싱(source)하지 않고 `IFS='=' read -r`로 데이터만 읽으며, 모든 경로에 `[ ! -L ... ]` 심볼릭 링크 방어를 적용합니다.

### 2.3 프로세스 소유권 토큰, 원자적 잠금, 설정 교체 및 롤백

- **PID 재사용 방지 소유권 토큰 (`ll_pid_token` · `ll_write_self`):** Android/Linux에서 PID만 저장하면 재부팅이나 PID 래핑 후 무관한 시스템 프로세스에 시그널을 보낼 위험이 있습니다. `common.sh`는 모든 PID 파일에 **`<pid> <starttime_ticks> <kernel_boot_id>`** 3튜플(`/proc/<pid>/stat`의 22번째 필드인 부팅 이후 시작 틱 + `/proc/sys/kernel/random/boot_id` 36자 UUID)을 기록하고, 시그널 송신 전 현재 `/proc` 값과 3요소가 모두 일치할 때만 소유 프로세스로 인정합니다.
- **원자적 디렉터리 잠금 (`take_lock` · `EVICT` · `LL_SETTINGS_LOCK`):** `control.sh`는 파일 생성이 아닌 **임시 디렉터리(`lock.$$.new`)에 `owner`를 먼저 쓴 뒤 `mv`로 `lock`에 게시하고 자신의 `owner` 레코드를 다시 읽어 확인하는** 원자적 잠금을 사용합니다. 소유자가 죽은 채 남겨진 잠금은 별도 단기 잠금(`lock.evict`)을 획득한 단일 호출자만 죽은 소유자 레코드를 재확인한 뒤 안전하게 회수(`lock_clear_dead`)합니다. 또한 `settings.sh`/`logd.sh` 부팅 복구와 `control.sh` 설정 트랜잭션 사이의 동시 경합을 차단하기 위해 전용 `LL_SETTINGS_LOCK` 직렬화 계층을 사용하며, `do_ui_state()` 역시 `take_lock`을 비차단으로 시도해 미완료 트랜잭션을 경합 없이 정리합니다.
- **설정 저장과 복구** · [저장 트랜잭션](../../src/d-native/crates/d-core/src/ctl/settings/transaction.rs)이 공개 설정 30개와 관련 속성·파일을 함께 관리합니다. 중단된 변경이 있으면 설치 설정을 적용하기 전에 저널을 확인합니다.
- **2단계 영구 트랜잭션 저널 및 중단 복구 (`do_set` · `do_defaults` · `do_cc_layout` · `do_cpcc_layout` · `do_preset` · `logd.sh`):**
  - `do_set()`, `do_defaults()`, `do_cc_layout()`은 속성을 단 하나라도 변경하기 전에 기존 `settings.conf` 존재 시 열기·파싱 성공을 먼저 확인하고(`#26`), 이전 설정·속성·플래그(`aa_version`, `cpclimate.on`, `cptheme.on`, `cc.layout`) 스냅숏을 `settings.txn` + `settings.txn.old`에, 목표 설정을 `settings.txn.new`에 원자적으로 기록합니다(`txn_begin`). `do_cpcc_layout()`(`cpcc.layout`, `ls_cpcc_write`)과 `do_preset()`(`{cc,cpcc}.preset.[1-3]`, `ls_preset_write`) 역시 `LL_SETTINGS_LOCK` 안에서 `txn_recover` 후 원자적으로 저장하며, `do_defaults()`는 활성 배치 `cc.layout`(1번)과 `cpcc.layout`(기본값)을 모두 초기화하되 사용자 프리셋 `{cc,cpcc}.preset.[1-3]`은 보존합니다.
  - 이어서 모든 속성(`prop_set` / `prop_clear_if_set`)과 보조 플래그를 반영한 뒤 최종 커밋 지점(`txn_commit_conf`: `mv settings.txn.new settings.conf` → `txn_close`)을 수행합니다. 중간에 실패하거나 프로세스가 `SIGKILL`로 중단되면 다음 `do_set`/`do_defaults`/`do_cc_layout`/`do_cpcc_layout`/`do_preset`/`do_reconcile`/`do_ui_state`(비차단)는 물론, **부팅 직후 `logd.sh`가 `log=off`일 때도 최우선으로 `txn_recover`를 실행**하여 커밋 이전 중단은 **전부 이전값으로 롤백**, 커밋 이후 중단은 **전부 새값으로 롤포워드**합니다(`#27`, `#32`).
- **단일 소유 패키지 목록(`OWN_PACKAGES`) 기반 미저장 삭제(`#35`):** `unsaved()`, `own_present()`, `move_own()`, `do_erase()`가 모두 `OWN_PACKAGES`(`com.google.android.projection.sink`, `com.daudio.app.dipo`, `com.mnsoft.navi`)를 공유해 6개 앱 자체 로그(`danpung-lane.log`, `.1`)와 원시 AA 파일까지 누락 없이 집계·삭제하며, 일부 삭제에 실패하면 완료 문구를 출력하지 않고 거부합니다. 관리 앱의 두 `미저장 기록 삭제` 버튼(`기록` 탭, `설정 관리` 탭)도 동일한 `StatusModel.canEraseUnsaved()` 조건으로 기록·작업 중 함께 비활성화됩니다.

---

## 3. `dp-logd` 유계 링 버퍼 진단 수집 아키텍처

`[service.0]`은 `dp-usbwifi-provider`입니다. `[service.1]`의 `dp-logd`는 수동 세션이나 상시 기록이 켜졌을 때 기록합니다(`log=off` 출하). `[service.2]`의 `dp-native-health`는 기록 설정과 독립적으로 네이티브 장애를 감시하고 `[service.3]`의 `dp-climate`는 공조 요청을 중계합니다. 서비스 진입 스크립트는 모드 `0755`의 정적 ARMv7 musl 실행기 `bin/DCore`를 사용합니다. [서비스 선언](../../tools/package_format.py) · [멀티콜 진입점](../../src/d-native/crates/d-core/src/main.rs)

### 3.1 로그 입력, 필터 및 서비스 폴백

`DCore logd`의 M8 리더는 KitKat 커널의 `main`·`system` 입력을 각 링의 선두 레코드 중 `(sec, nsec)`가 이른 것을 선택해 시간순으로 병합합니다. 두 링에 따로 기록한 `DanpungLogEpoch` 표식으로 시작 경계를 맞추고 Android `tzdata`로 현지 시각을 계산합니다. `BasicFilter`와 `DetailFilter`는 같은 프로세스에서 동작합니다. PCM XRUN 샘플러는 독립적으로 `/apps` 스케줄링 그룹과 `nice 0`을 사용합니다. [리더](../../src/d-native/crates/d-core/src/sys/logger.rs) · [시각 변환](../../src/d-native/crates/d-core/src/sys/tz.rs) · [PCM 샘플러](../../src/d-native/crates/d-core/src/supervisor/pcm.rs)

`0.9.7-r2`의 `DCore`(`097r2`)에서 기본·상세 로그 필터를 ARM QEMU 1,000,000행 차분으로 기존 셸 필터와 대조해 출력 불일치와 식별용 카나리 노출 0건을 증명한 데 이어, **`0.9.7-r3`(`097r3`)에서는 셸 폴백 필터(`logfilter.sh`, `detailfilter.sh`)를 제거하고 `DCore logd` 단일 수집기로 일원화**했습니다. `detail_log` 공개 스위치 역시 은퇴시켜 기록이 켜진 동안에는 마스킹된 `DetailFilter`가 상시 함께 가동됩니다. 네 차종의 정차·주행 및 8시간 `tee --shadow` 실차 비교는 대기 중입니다. [서비스 트램펄린](../../packaging/runtime/dp-manager/logd.sh) · [감독자 구현](../../src/d-native/crates/d-core/src/supervisor/mod.rs)

`DCore prop`은 31바이트 이하 이름으로 Bionic 속성 트리를 읽습니다. `ctl`은 비동기 `stop`을 접수하고 영구 속성을 비운 뒤 `/data/property/` 잔여 파일을 정리합니다. 관리 앱의 `d-set`은 모듈별 사용 여부를, `d-reset`은 퓨즈 초기화를 제어합니다. 적재 중 `loading`과 세션 시작 후 `starts`/`sess_guard`를 구분해 늦은 실패도 다음 시작에서 감지합니다. 안전 모드는 공통 `D.off.safemode` 표식으로 차단합니다. [속성 제어](../../src/d-native/crates/d-core/src/prop/mod.rs) · [모듈 설정](../../src/d-native/crates/d-core/src/ctl/settings/modules.rs)

#### 기록 시작과 종료에 사용하는 PID

`DCore logd supervise`는 기본 필터가 준비되면 `run/dfilter.pid`에 감독자의 PID·시작 틱·부팅 ID(`PidToken`)를 기록하고, 함께 가동되는 인프로세스 상세 필터의 표식으로 `run/ddetailf.pid`에도 같은 토큰을 기록합니다(기록 종료 시 정리). 자정에 세그먼트가 바뀌어도 감독자의 소유권 표식은 이어집니다. [감독자와 필터 수명](../../src/d-native/crates/d-core/src/supervisor/mod.rs) · [상태 및 PID 검증](../../src/d-native/crates/d-core/src/ctl/state.rs)

[기록 감독자](../../src/d-native/crates/d-core/src/supervisor/mod.rs)는 정지 신호를 프레임마다 확인합니다. 파일로 남긴 정지 요청은 기존 50ms 주기와 깨우기 신호에 맞춰 확인합니다. 로그가 몰려도 프레임마다 같은 파일을 조회하지 않습니다.

전원 정지를 확인하면 수집기를 세우고 기존 구간의 기본·상세 원본을 마감합니다. 이때 [USB 내보내기용 캐시](../../src/d-native/crates/d-core/src/logd/export_cache.rs)를 새로 만들지 않고 진행 중인 임시 작업도 취소합니다. 임시 파일 정리에는 최대 200ms를 기다립니다. 기존에 완료한 캐시는 유지합니다. 캐시에는 만든 DCore 실행 파일의 지문이 들어갑니다. USB 저장은 캐시가 없거나 원본과 다르거나 다른 DCore가 만든 캐시이면 원본을 읽어 같은 필터를 적용합니다. 전원 복귀 후 새 구간에서 캐시 생성을 다시 허용합니다.

AA·CarPlay·순정 내비게이션의 [로그 작성자](../../src/kr-lanes/DanpungLog.java)는 `FileObserver`로 USB 저장 요청 파일의 게시를 감지합니다. Android 콜백은 기존 작업자만 깨웁니다. 이전 파일 쓰기가 끝나고 기록 세대가 바뀐 뒤에 작업자가 응답합니다. 같은 요청이 두 번 도착해도 한 번만 처리합니다.

알림을 놓치면 평상시 80ms 간격으로 다시 확인합니다. 감시 등록에서 예외가 발생하면 기존 25·50ms 확인 방식을 씁니다. 전원 정지와 기록 종료가 함께 확인되면 12회 중 한 번만 파일을 확인하고 복귀 속성과 새 알림은 계속 확인합니다. 앱 응답 대기 180ms와 기록 감독자 응답 대기 200ms는 서로 다른 기한입니다. [기록 세대와 저장 응답 시험](../../tests/lanes/HostLogFenceTest.java)

관리 앱의 **기록 시작**, 기록 상태·마크, 상시 기록 재개, PCM·연결 샘플러는 현재 모드의 유효한 표식을 확인합니다. 기동 확인 8초가 지나도 감독자가 준비 중이면 세션을 보존해 다음 요청에서 이어받습니다. 종료 시에는 감독자를 `cpuctl/apps`로 승격해 마지막 기록을 처리하도록 합니다. 네이티브 제어기는 감독자의 15초 드레인을 기다리며, 최종 정리까지 포함한 종료 대기의 상한은 20초입니다. [네이티브 제어기](../../src/d-native/crates/d-core/src/ctl/jobs.rs) · [F12 시작·종료 회귀](../../tests/core/test_f12_dlogd_ctl_lifecycle.py)

### 3.2 유계 링 버퍼 및 보존 예산

한 세그먼트(`$LL_SEG/s000001`…) 안에서 내비게이션 로그와 연결/오류 이벤트를 **서로 다른 링 버퍼**로 분리하여, 초당 여러 줄 쏟아지는 TBT/차선 로그가 장시간 주행 도중 부팅 직후의 연결·BT·크래시 이벤트를 덮어쓰지 못하게 설계했습니다.

| 스트림 / 파일 | 청크 줄 상한 | 청크 바이트 상한 | 회전 파일 수 | 세그먼트당 최대 용량 | 핵심 설계 목적 |
|---|---:|---:|---:|---:|---|
| **내비게이션 링** (`navlog.txt`, `.1`~`.7`) | `16,384` 줄 | `2 MiB` (`2,097,152` B) | `8` 파일 | `16 MiB` | `DanpungLane`, `DanpungCpLanes`의 구조화 수치 레코드(`navdiag`, `navmain`, `cpdiag`, `tbtout`, `hud*` 등). 줄/바이트 중 먼저 찬 쪽이 회전 시점을 결정 |
| **이벤트 링** (`events.txt`, `.1`~`.3`) | `2,048` 줄 | `1 MiB` (`1,048,576` B) | `4` 파일 | `4 MiB` | 크래시(`AndroidRuntime`, `libc`, `DEBUG`, `dalvikvm`), 프로젝션 전환(`DanpungPPSwitch`, `DanpungPPOwner`), `ActivityManager` 프로세스 사망/재시작(`com.android.bluetooth`/`btsettings` 포함), 세션 메타(`navproto`, `aaversion`, `aaaudio`, `systemevent`) |
| **초기 이벤트 보존 파일** (`events-first.txt`) | `256` 줄 | `512 KiB` (`524,288` B) | `1` 파일 (회전 없음) | `512 KiB` | **1~2시간 장거리 주행 후에도 부팅·초기 연결 핸드셰이크가 소실되지 않도록** 첫 256줄/512 KiB를 별도 영구 보존. 동일 `systemevent` 시그니처(`domain.event.a`)는 최대 3회까지만 채택(`head_sig_take`)해 반복 잡음에 초기 슬롯이 소진되는 것을 차단하며, `btdev` 동반 줄은 쌍으로 원자적 채택 |
| **클러스터 / 오디오 / 연결 스냅숏** | `4,096` / `1,024` / `2,048` 줄 | — | 각 `2` 파일 | 소용량 텍스트 | 변경분만 기록하는 상태 덤프(`cluster.txt`, `audio.txt`, `conn.txt`) |
| **상시 상세 스트림** (`detail.txt`, `.1`~`.7`) | `32,768` 줄 | `2 MiB` (`2,097,152` B) | `8` 파일 | `16 MiB` | `0.9.7-r3`부터 `detail_log` 은퇴에 따라 기록 실행 중인 동안 감독자 내부의 `DetailFilter`가 상시 기록합니다. |

- **전체 `/data/nemesis/danpung-log` 저장소 예산 및 3단계 축출(`ll_prune`):**
  - 전체 예산 **`65,536 KiB` (`64 MiB`)**, 최대 세그먼트 수 **`200`개**, `/data` 최소 여유 공간 하한 **`64 MiB`**. 이 수치는 유계 저장 상한이며 특정 주행 시간(예: 60~120분)의 무조건적 보존을 보증하지 않습니다.
  - 예산 초과 시 ① 빈 닫힌 세그먼트 즉시 삭제 → ② 주차 중 깨어남으로 생긴 희소 세그먼트(`<= 8 KiB`, `sparse`) 오래된 순 삭제 → ③ 닫힌 세그먼트의 `detail.txt*` 텍스트만 먼저 삭제(수치 기록 우선 보존) → ④ 마지막으로 가장 오래된 닫힌 세그먼트 삭제 순으로 정리합니다.
- **동일 부팅 연속성과 링 갭 감지:** 재시작 시 직전 세그먼트의 마지막 타임스탬프와 동일 밀리초 줄 수(`last.stamp` = `MM-DD HH:MM:SS.mmm|N`)를 `logfilter.sh`에 전달해 중복 저장을 방지합니다. 동시에 `stop.wall`과 `logcat -d -b main` / `-b system`의 첫 줄 타임스탬프를 **버퍼별로 독립 비교**해(`ll_ring_gap`), 시스템 버퍼가 남아 있더라도 바쁜 `main` 버퍼가 래핑되었다면 `ring_gap=1`을 정직하게 보고합니다.

### 3.3 상시 상세 기록 `DCore` `DetailFilter`의 개인정보·비밀값 보호와 속도 제한

`0.9.7-r3`부터 기록(`log=on` 또는 수동 세션)이 실행되는 동안 항상 함께 가동되는 `DCore` 인프로세스 `DetailFilter`([`src/d-native/crates/d-core/src/logd/detail.rs`](../../src/d-native/crates/d-core/src/logd/detail.rs))는 연결 디버깅용 텍스트 로그와 iAP2 제어 메시지 이름(`LL_IAP2_PROPS` — **단, Wi-Fi 암호·링크 키가 평문 유출되는 `persist.iap2.debug.log` / `persist.iap2.dump.*`는 절대 켜지 않음**)을 수집하면서 다층 필터링을 적용합니다. [detail.rs](../../src/d-native/crates/d-core/src/logd/detail.rs) · [supervisor/mod.rs](../../src/d-native/crates/d-core/src/supervisor/mod.rs)

- **다중 토큰 버킷 속도 제한:** 일반 태그 초당 `60`줄(버스트 `3,000`), `iAP2` 태그 초당 `30`줄(버스트 `1,500`), `hostapd`/`wpa_supplicant` 무선 데몬 태그 초당 `10`줄 별도 버킷으로 분리 제한해 로그 폭주로 CPU나 상세 링이 포화되는 것을 방지합니다. 반면 핵심 세션 생명주기 줄(`CarPlayService`, `ByeBye`, `ping timed out`, `onDisconnected`, `setGpmStatus`)은 `sessions.txt`에 별도 기록하며 토큰 소비를 면제합니다(`session_exempt`).
- **비밀값 차단 및 마스킹:**
  - 원시 hex 덤프(`< Dump `, 8바이트 16진 쌍열)는 즉시 드롭(`dump_dropped`)합니다.
  - `passphrase`, `password`, `psk`, `linkkey`, `privatekey`, `secret`, `authtoken`, `imei`, `imsi`, `iccid`, `0x4301`/`17153`, `cpc-airplay`, `danpung-theme.reply`, 40자 이상 Base64 패턴 등은 줄 본문 전체를 `<WITHHELD>`로 치환합니다.
  - 기기명(`mask_names`, `star_name` — `BTCMService` 경유 페어링 기기명 패턴 포함), MAC(`:`·`-`·`_` 구분 포함) 및 부분 MAC(`AB:C***`), 16자 이상 16진 키(`<HEX>`), 48비트 AirPlay ID(`0x<ID>`), IPv6 링크-로컬(`fe80:...` → `<IPV6LL>`), 9자리 이상 연속 숫자(`<NUM>`), `serial` 값을 마스킹하며, 마스킹 후에도 금지 패턴이 잔존하면 Fail-Closed로 `<WITHHELD mask failed>` 처리합니다.
- **공개 공유 금지 원칙:** 위 마스킹에도 불구하고 상세 로그(`detail.txt`)에는 알려진 패턴 밖의 차량·AP 이름이나 경로·목적지·기기 맥락 문자열이 평문으로 남을 수 있으므로, 마스킹 보강 여부와 무관하게 공개 이슈나 커뮤니티에 첨부·공유하지 않고 사용자가 로컬에서만 보관·분석합니다.

### 3.4 USB 로그 ZIP 만들기와 검증

관리 앱에서 **기록 → USB 저장**을 실행하면 [수집기](../../src/d-native/crates/d-core/src/ctl/collect.rs)가 진단 자료를 묶고 [ZIP 저장기](../../src/d-native/crates/d-core/src/ctl/collect/zip.rs)가 USB에 `DANPUNG-LOG-<번호>.zip`을 기록합니다. 기록이 꺼져 있어도 기기 정보와 수집 가능한 USB 로그를 저장합니다. 내부 파티션의 전체 파일 트리 자동 조사는 꺼져 있습니다. [이전 조사 자료 형식](storage-inventory.md)

1. USB 슬롯이 하나인지 확인합니다. 같은 번호의 폴더·ZIP 또는 미완료 파일이 있으면 다음 번호를 선택합니다.
2. 수동 기록은 마무리하고, 상시 기록은 저장할 구간을 확정한 뒤 이어 갑니다. 수동 기록이나 개발 모드에서는 Android Auto 원본 데이터도 수집할 수 있습니다.
3. 로그와 진단 파일을 준비하고 `REPORT.txt`를 만듭니다. 무압축 ZIP(`ZIP_STORED`)의 각 파일에 CRC를 기록합니다.
4. 임시 ZIP을 다시 열어 전체 파일 길이와 SHA-256을 확인한 뒤 기존 파일을 덮어쓰지 않는 방식으로 최종 이름을 지정합니다. 최종 저장을 확인하고 수집 시점과 동일한 기기 원본만 정리합니다.
5. 앱에서 완료 안내가 표시될 때까지 기다립니다. 진행 중에는 저장·삭제처럼 충돌할 수 있는 버튼을 잠급니다. [관리 앱 시험](../../tests/core/ManagerUiContractTest.java)

#### ZIP 내부와 결과 확인

| ZIP 내부 경로 | 확인할 내용 |
|---|---|
| `REPORT.txt` | `report_version=2`, `RESULT`, `recording_result`, `storage_tree=disabled`, 수집한 파일과 누락 항목 수 |
| `sysinfo.txt` | 버전, 설치 등급, 기기와 연결 상태, 공조·프로젝션 진단, 저장공간 |
| `collect-trace.txt` | 수집 단계별·파일별 소요 시간 |
| `seg/`, `spool/`, `spool/marks.txt` | 기록 구간, 앱 로그, 이전 기록과 증상 표시. 수집 상태에 따라 일부 파일이 없을 수 있습니다. |
| `nemesis/` | 수집 가능한 NEMESIS USB 로그 |

`RESULT=OK`는 준비된 파일에 미완료 구간, 로그 공백, 제외된 위험 항목이 없다는 뜻입니다. `RESULT=PARTIAL`이면 `unclean`, `ring_gaps`, `unsafe`를 확인합니다. `REPORT.txt`는 ZIP을 쓰기 전에 만드는 자료입니다(`verification_scope=prepared_members`). 전체 ZIP의 길이·SHA-256과 `reverify=cold` 또는 `cached`는 저장 후 `ARCHIVE` 기록에서 확인합니다.

USB 저장에 실패하면 앱의 오류 문구를 기록해 주세요. 로그에는 이동 경로와 기기 정보가 포함될 수 있습니다. [제보용 로그](../ISSUE_REPORT_KO.md#logs)는 증상 전후의 텍스트만 골라 개인정보를 가리고 이메일로 보내세요. 공개 이슈에는 가린 발췌만 올려 주세요.

---

## 4. 진단 명령 · LivePatch 상태 조회 · 안전 모드 · 패치 다시 빌드

USB 저장은 기록을 먼저 정지한 뒤 `sysinfo.txt`를 만듭니다. 다음 행은 **저장 시점**의 상태이므로, 기록 중이던 순간을 확인하려면 세그먼트의 `filter.done`·`detail.done`과 기록 시각을 함께 확인합니다. [수집기와 필드 정의](../../packaging/runtime/dp-manager/control.sh) · [CP36 진단 회귀](../../tests/core/test_cp36_bridge_files_and_dclimate_sysinfo.py)

| 행 | 읽는 방법 |
|---|---|
| `sys.danpung.d.climate` | `dcore`와 `off`는 `DCore` `BinderRuntime`이 게시한 공조 레일 상태입니다(`0.9.7-r3`에서 `LEGACY_JAVA` 제거, `0.9.7-r6`에서 `DClimateBinder` 독립 기동으로 Fail-Closed 관리). 빈 값과 호환 값은 그대로 출력하고 허용 목록 밖의 값은 `unreadable`로 표시합니다. |
| `iap2files` | `dir`은 iAP2 앱의 실제 `files/` 디렉터리 유무입니다. `d_carplay.loading`·`d_carplay.starts`·`d_carplay.sess_guard`·`d_lanes.loading`·`d_lanes.starts`는 링크를 제외한 일반 파일의 존재를 0·1로 표시합니다. |
| `dcontrol` | 킬스위치는 존재 여부를 표시합니다. `dcrash.<모듈>=1/0`은 기록이 있고 현재 부팅에서는 퓨즈가 열리지 않은 경우, `1/1`은 현재 부팅에 차단된 경우입니다. 링크·판독 불가·잘못된 형식은 차단으로 처리합니다. `0/0`은 기록 부재입니다. 부팅 ID와 기록 본문은 USB로 내보내지 않습니다. |
| `ddaemons` | `climate_sh`·`logd_sh`는 감독 셸, `climate`·`logd`·`health`는 해당 DCore 프로세스, `dfilter`는 별도 `DLogBasic` 또는 `DLogDetail` 프로세스가 보이는지를 0·1로 표시합니다. 감독자 안에서 필터가 실행되면 `ddaemons`의 `dfilter=0`과 유효한 `run/dfilter.pid`가 함께 성립할 수 있습니다. |

무선 CarPlay 화면이 멈췄을 때 `events.txt`의 `cplink`에서 화면 응답 시간 초과·정지·시작(1~3), 화면 데이터 길이·본문·송신 중단(4~6), 연결 확인 작업자 시작·종료·만료(7~9), 오디오 없는 유휴 만료(10), 제어 연결 종료·TEARDOWN(11~12), AP 연결 해제·접속·비활성(13~15), 연결 확인 작업자 오류(16)를 확인합니다. 각 종류의 최초·최근 시각은 세션 시작 뒤 경과 초이며 `-1`은 측정 불가입니다. 순정 수신기가 해당 로그를 출력해야 집계됩니다. 경로 안내는 `routesub`에 OEM 구독 요청과 반환을, `cproute`의 `first_ms`에 수집기가 처음 양의 거리를 받은 시점을 세션 시작 기준으로 기록합니다.

Broadcom AP가 단말 해제 사유를 출력하면 **17은 무선 ACK 연속 누락**, **18은 단말 무활동**입니다. 일반 피어 이탈 표식은 13입니다. 이 신호는 기본 기록을 켠 세션에서 확인할 수 있습니다.

관리 앱의 진단과 USB `sysinfo.txt`는 무선 CarPlay 단절 스냅샷을 읽습니다. `cp.link v2`는 ARM에서 `LINK.with`/`try_with`로 메모리 상태를 갱신하고 별도 pthread가 100 ms 주기로 28개 필드를 파일에 기록합니다. 호스트 시험은 SPSC(생산자 하나, 소비자 하나) 큐를 사용합니다. `cp.link.*`와 `cp.link.prev.*`를 함께 보면 재연결 전후 세션을 구분할 수 있습니다. [진단 필드](../../src/d-native/crates/d-carplay/src/link_v2.rs) · [ARM 출력 워커](../../src/d-native/crates/d-carplay/src/arm/link.rs) · [호스트 큐](../../src/d-native/crates/d-carplay/src/link_worker.rs)

| 스냅샷 필드 | 판독 방법 |
|---|---|
| `v`, `gen` | 스키마 버전과 DiPO 프로세스 안의 세션 세대 |
| `ka_prof`, `ka_err`, `lp_neg` | 연결 확인 프로필(0 미확인, 1 초기 TCP 31초, 2 활성 TCP 10초, 3 TCP 해제·유휴 UDP 30초), 마지막 순정 설정 반환값, 저전력 연결 확인 협상 여부 |
| `first_end`, `end_err` | 최초 종료 진입점(0 미관측, 1 제어 연결 종료 콜백, 2 세션 사망 통지, 3 전체 RTSP 종료, 4 스트림 RTSP 종료)과 그때의 순정 반환값 |
| `scr_phase`, `scr_exp`, `scr_got`, `scr_err` | 화면 오류 단계(0 미관측, 1 헤더 대기, 2 본문 대기, 3 장시간 무활동, 4 취소, 5 EOF·기타 오류), 기대·누적 바이트와 최종 오류값 |
| `grace_try`, `grace_ok`, `grace_fail`, `grace_cancel` | 화면 읽기 유예 시도·완료·만료·취소 횟수 |
| `dt_scr_end_ms`, `dt_rtsp_ms`, `dt_aud_ms`, `dt_scr_ms` | 최초 화면 오류부터 종료 진입까지, 또는 마지막 RTSP 요청·일반 오디오·완성 화면 프레임부터 종료 진입까지 경과 밀리초. `-1`은 측정값 없음 |

`diag health`와 USB의 `sysinfo.txt`는 최근 세션의 `navaudio`에 실제 협상 코덱·주파수·채널, 안내음 시작·재버퍼링·유예·디코더 대기 생략·PCM 쓰기 재시도 횟수, 첫 버퍼 완료까지 측정된 최소·최대 밀리초를 표시합니다. 코덱 값 1은 Opus, 2는 PCM, 3은 OEM 협상 기록의 AAC-LC입니다. 네이티브 종료 요약의 `policy`는 0(기본 처리), 1(패킷 도착 신호 보존), 2(신호 보존과 조건부 부분 부족 유예)입니다. `wake`는 실제로 대기를 생략한 누계입니다. 수집 전에 끝난 세션이나 출력되지 않은 표식에서는 미관측 값이 남습니다. 또한 **진단 → 상태**와 `sysinfo.txt`에서는 최근 두 CarPlay 세션의 좌석 상태(`cp.seats.*`, `cp.seats.prev.*`)를 숫자로 확인할 수 있으며, `diag integrity`·**LivePatch**·`sysinfo.txt`의 `nemesis.history`에는 최근 NEMESIS 큐 작업 최대 8건의 등록 상태·종료값·훅 중단 여부가 시각순으로 남습니다(작업 이름·파일 경로·임의 오류 원문은 내보내지 않으며, 성공한 작업은 NEMESIS가 삭제하므로 0행일 수 있습니다).

| 제어 요청 | 잠금 | 동작과 출력 범위 |
|---|---|---|
| `diag lanes` / `diag conn` | 없음 | 최신 세그먼트에서 차선(`lane.*`) 또는 연결(`conn.*`, `cplink.*`)을 표시합니다. `cplink.last_fault`는 마지막 오류의 세대·종류·값·세션 시작 후 경과 초·누적 횟수입니다. |
| `diag health` | 없음 | 호환 등급(`compat_tier`, `onebin_model`), 핵심 프로세스 8종(`sink`/`pp`/`dipo`/`iap2`/`navi`/`bt`/`btsettings`/`manager`) PID:시작틱(`ll_procs`), `dp-logd`·`dp-usbwifi-provider`·**`service.native` (`dp-native-health`)** 서비스 상태, **`native_health_lines`**(`native.install`, `native.observed`, `native.last.<comp>.<reason>`, `native.iap2.{pending,interrupted,fault}`), `cp.link.*`/`cp.link.prev.*`, 최근 2세션 CarPlay 좌석 통지(`cp.seats.*`), `navaudio` 협상·버퍼 요약, LivePatch 요약, **범용 USB Wi-Fi 백엔드(`wifi.backend`: `builtin`/`usb-wlan0`/`grt`/`external-usb`/`none`, 드라이버명만 출력·MAC 미수집)**, `eth0` 대역 충돌(`wifi.eth_clash`), `/data` 여유 MiB |
| `diag integrity` | 없음 | `livepatch-targets.txt`에서 Native 정식 구성 21행(패치 13개, 권한 XML 4개, D 라이브러리 4개)을 NEMESIS 상태 및 출력과 대조하고 `.so`·`.odex`·`.apk` LivePatch 동거 패키지를 함께 감지합니다(`integrity.rs`). 선택형 코덱 어댑터가 있으면 대상이 하나 늘어납니다. |
| `livepatch-status` | 없음 | `wrapper`, `safe`, `mounted_ok/total`, `farmed_ok/total`, `unmounted`, `build` 출력 |
| `livepatch-safe on\|off` | 획득 | 패턴 시험 및 실행 중 분리 작업(`job.pid`) 없음을 확인한 뒤 `nemesis livepatch safe <on\|off>` → `sync` → 마크 기록 → 1초 후 `/system/bin/reboot` |
| `livepatch-repair` | 분리 후 해제 | `do_detach`로 분리 실행. `NEMESIS 1.17.2+`의 7개 앱 `porter` 지문 패치 + 캐시 없는 `dexopt --preopt`와 `stop=` 재기동이 수 분~최대 15분 소요될 수 있으므로 `do_livepatch_repair()` 진입 직후 전역 `$LOCK`을 해제해 `ui-state`/`job-status`/`mark` 응답성을 유지(동시성 보호는 `job.pid` 담당) |
| `update <패키지 버전> <SHA-256>` | 획득 | 앱이 받아 둔 패키지를 검사해 NEMESIS 설치 대기열에 넣습니다. [조건과 답](#14-받아-둔-업데이트의-설치-요청-update) |
| `reconcile` / `stop-for-uninstall` | 획득 | 앱 `Bridge`에는 노출되지 않는 설치·제거 수명 주기 전용 명령(`post.sh`/`preun.sh` 호출). `stop-for-uninstall`은 실행 중인 `pattern.sh`가 계기판 복구를 마칠 수 있도록 최대 50초 대기 후 로거를 종료하되 미저장 기록은 보존. 업데이트의 `preun`이 부른 때는 직접 시작한 기록의 표식 `session`을 되돌려 놓아 새 버전에서 이어지게 함 |

---

## 5. 수정 후 확인 절차

관리 앱 또는 `dp-manager` 스크립트를 수정한 뒤에는 다음 항목을 순서대로 검증합니다.

1. **Java ↔ `DCore` 허용 계약 동기화:** `set aa_buffer large` 허용과 `set aa_buffer 36` 거부, 새 키 추가 시 `Bridge.java`의 `CONTROL_ACTION`과 `DCore` [`settings.rs`](../../src/d-native/crates/d-core/src/ctl/settings.rs)의 `valid()`/`precheck()` 및 [`danpung_contract.toml`](../../src/d-native/schema/danpung_contract.toml)이 모두 일치하는지 대조합니다.
2. **`ui-state` 및 작업 경계 확인:** `job` 또는 `build` 키가 빠진 응답에서 스위치가 잠기는지, 알 수 없는 부가 키가 섞인 정상 응답을 안전하게 무시하는지, `job=running` 직후 소유 프로세스가 정상 종료(`done`)할 때와 비정상 소멸(`lost`)할 때를 구분하는지 확인합니다.
3. **트램펄린·비상 셸 및 설정 계약 검사:** `tools/package_format.py`의 `check_livepatch_scripts()`(9개 트램펄린 및 안전 모드/추출 스크립트 LF-only, BOM 없음, 금지 명령 19종 0건, heredoc/here-string 0건, `/system` 쓰기 0건, `mksh -n` 통과)와 설정 계약(**25 공개 / 20 은퇴 / 46 정리**)을 통과해야 합니다.
4. **관리 앱 확인.** `python -B toolchain/manager/build.py verify`로 패키지 `kr.danpung.manager`, `versionName=1.0.3-r4`, `versionCode=80`, v1 서명과 재빌드한 앱의 내용을 확인합니다. [관리 앱 빌더](../../toolchain/manager/build.py) · [배포 파일 지문](../../packaging/binary-pins.json)

## 0.9.6-r0 ~ 0.9.6-r4 진단 필터 및 안내음 출력 진단 (`navpcm` · `tp_*` · `routesub` · `AAVER`)

`진단 → 상태`와 USB의 `sysinfo.txt`는 마지막 101번 안내음의 쓰기 실패를 `navpcm`에 표시한다. 현재 부팅에서 유효한 오류 기록을 읽을 수 없으면 `unobserved`다. 일반 기록을 끈 상태에서도 이 숫자 요약을 읽을 수 있다. [관리 앱 셸](../../packaging/runtime/dp-manager/control.sh) · [출력 계측 조각](../../src/kr-livepatch/audio-formats/pcm_write.S)

| 항목 | 의미 |
|---|---|
| `gen`, `block` | 101번 출력 작업자의 세대, 작업자 안에서 0부터 센 PCM 블록 순번 |
| `first`, `state`, `second` | 첫 쓰기의 원 반환값. 상태 0은 재시도 결과 미관측, 1은 성공, 2는 두 번째도 실패한 경우다. 상태 0의 second=0은 채움값이다. |
| `gap_us`, `retry_us` | 마지막 성공 쓰기 완료부터 첫 실패 완료까지, 첫 실패에서 재시도 완료까지의 마이크로초. -1은 미측정이거나 범위 밖이다. |
| `failures`, `omitted` | 해당 작업자의 실패 블록 수와 즉시 게시를 생략한 수. 정상 PCM 블록은 기록하지 않는다. |

일반 기록의 `navaudio` 요약은 구형 13필드와 현행 15필드를 읽는다. 유효한 `live.kv`를 먼저 채택하고 손상된 경우 `detail.stats`로 진행한다. PID·TID와 스트림 타입이 일치할 때만 TinyALSA 쓰기 재시도를 101번에 귀속한다.

또한 `0.9.6-r2`~`r4`에서 정립되어 `0.9.7-r3` `DCore` 로그 엔진([`basic.rs`](../../src/d-native/crates/d-core/src/logd/basic.rs) · [`detail.rs`](../../src/d-native/crates/d-core/src/logd/detail.rs) · [`records.rs`](../../src/d-native/crates/d-core/src/logd/records.rs))으로 완전 이관된 진단 보강은 다음과 같다:
- **기본 필터 (`BasicFilter`):** `routesub` (`op:1:5`), `cpdiag stage=14` 7필드(`derived:0:1`), `cpdiag stage=15` 회전 결정, `AAVER` (`aaver v=1`), `climprobe v=1`, `climbridge v=1`, CarPlay 외관 무손실(`tier0`) 진단(`cpdim`·`cpinfo_appear`·`cpnight_tx`·`cpappear`·`cpuisync`/`cptheme_neg`) 및 캐스퍼 AA `aadisp v=1`·`aacompact v=2`·`aatouch v=1` 숫자 요약 필터 수록.
- **상시 상세 필터 (`DetailFilter`):** HUD(`tp_hud_begin` `_id=28`)·계기판(`tp_clu_begin` `_id=34`)·`tp_valid`/`tp_invalid`/`tp_err` 순수 숫자 전용 미디어 팝업 분리 진단(개인정보 유출 0건), `wait_usec(101)`을 미사용 `_id=1`에 격리해 `_id=24`를 `wait_status(101)` 오류 전용으로 유지, 그리고 `ALT_EXEMPT_SEC < 16` 초당 버스트 면제로 TBT 버스트 구간에서도 `Alt(101)` 안내음 이정표가 탈락하지 않도록 보호.
- **펌웨어 거부 안내 통일:** `DCore` 설치 전 검사([`pre.rs`](../../src/d-native/crates/d-core/src/hooks/pre.rs)) 및 플랫폼 등급 판정([`platform.rs`](../../src/d-native/crates/d-core/src/ctl/platform.rs))에서 V039 미만·해외형·불일치 펌웨어 거부 안내를 `"펌웨어 버전을 확인해주세요"`로 통일했다.
