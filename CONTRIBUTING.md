# 단풍에 기여하기

[지원 차량](README.md#지원-차량) · [개발 환경](docs/BUILD_HOSTS_KO.md) · [기능별 코드 지도](docs/technical/PROJECT_GUIDE_KO.md) · [차종 포팅](docs/PORTING_KO.md)

## 문제를 제보할 때

오류, 설치 거부, 다른 차종의 동작 결과를 [GitHub 이슈](https://github.com/WSLE816/Danpung/issues/new?template=bug_report.md) 또는 [interseb@naver.com](mailto:interseb@naver.com)으로 알려 주세요. [제보 양식과 작성 예시](docs/ISSUE_REPORT_KO.md)를 복사해 쓰면 됩니다. 오류에는 발생 시각과 [증상 전후의 로그](docs/ISSUE_REPORT_KO.md#logs)를 포함해 주세요. 설치 전이거나 수집에 실패했다면 그 사유를 적어 주세요.

GitHub에는 개인정보를 가린 발췌만 올려 주세요. 로그 사본과 [미확인 차종·펌웨어의 순정 파일](docs/ISSUE_REPORT_KO.md#stock)은 제공 권한을 확인한 후 이메일로만 전달하세요. 이슈·PR·커밋에는 추출본이나 비공개 다운로드 링크를 넣지 마세요.

## 공개 소스만으로 시작하기

Git, Python 3.11 이상, JDK 17을 준비합니다. [호스트별 첫 실행](docs/BUILD_HOSTS_KO.md#2-공개-체크아웃-첫-실행)에서 핵심 JAR와 합성 예제를 실행할 수 있습니다. 변경 전후에 같은 입력을 사용하세요.

Windows PowerShell

```powershell
python -B tools/build.py --jar-only
python -B docs/technical/examples/run.py
python -B -m unittest tests/porting/test_workflow_preflight.py tests/porting/test_modification_rationale_coverage.py
```

Linux · macOS 셸에서는 격리 모드에 맞춰 `-t .`으로 저장소 루트를 지정합니다.

```sh
export PYTHONDONTWRITEBYTECODE=1
python3 -I -B tools/build.py --jar-only
python3 -I -B docs/technical/examples/run.py
python3 -I -B -m unittest discover -s tests/porting -t . -p test_workflow_preflight.py
python3 -I -B -m unittest discover -s tests/porting -t . -p test_modification_rationale_coverage.py
```

Windows에서는 Native `_Verification.zip` 조립까지 로컬에서 진행할 수 있습니다. ARM 실행과 정식 검증은 Linux x86-64 환경을 사용합니다. 차량 순정 입력이 필요한 단계는 [보관소 안내](docs/PRIVATE_VAULT_SETUP_KO.md)에서 확인하세요. 해당 입력이 없으면 실행 가능한 시험부터 진행하고 미실행 항목과 이유를 적습니다.

## 변경을 제안할 때

- 하나의 문제와 재현 절차를 중심으로 변경합니다. 순정·상류·단풍 중 무엇을 수정했는지 밝히고, 회귀를 확인하는 시험을 포함합니다.
- 커밋에는 본인 이름 또는 활동명과 유효한 이메일을 사용합니다. GitHub 비공개 이메일 주소와 병합 커밋도 지원합니다. 다른 기여자나 봇의 정보를 복사할 필요가 없습니다.
- [사전 점검](tools/workflow_preflight.py)은 작성자와 커미터를 각각 검사합니다. 형식 검사로 서명이나 소유권을 인증하지 않습니다. 작업 기준은 자신의 브랜치와 공통 조상이 있는 커밋을 선택하세요.
- 문서는 한국어, UTF-8(BOM 없음), LF를 사용합니다. 기능을 바꾸면 관련 안내와 [변경 근거](docs/technical/modifications/README.md)를 갱신합니다. 원저작자와 [라이선스 고지](THIRD_PARTY.md)를 유지합니다.
- PC 시험, 펌웨어 복원, 정차 시험, 주행 관찰은 각각 구분해 기록합니다. 호스트에서 성공한 결과를 실차 성공으로 표시하지 않습니다.
