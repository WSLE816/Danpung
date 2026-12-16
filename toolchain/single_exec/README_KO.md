# 단일 exec로 두 DEX 복원 경로 평가하기

이 도구는 기존 r4 순정 지문과 검증된 두 시험본으로 한 개의 ARM 실행 파일을 평가합니다. 차량용 설치 ZIP을 생성하지 않습니다. NEMESIS 본체, 순정 앱, Java 포터의 소스 및 기존 r4 설치 ZIP은 수정하지 않습니다.

## 동작

- [입력 준비](prepare.py)는 고정된 r4 제품 커밋의 ZIP 두 개와 CP 영수증 두 개, 체인 영수증의 원본 지문을 확인합니다. Fast의 공유 참조를 해소하고 41개 LPD1, 두 세대의 포터 자료 각 28개와 순정 8조합의 입력 목록을 만듭니다. 공개 저장소에는 순정 파일과 산출물을 넣지 않습니다.
- [ARM 도구](src/main.rs)는 `odex <앱> <입력> <출력>`으로 호출합니다. `bin/DCore ctl ui-state`에서 호환 등급과 활성 모델을 확인하고 차량 제품 문자열에서 펌웨어 세대를 읽습니다. 재현용 실행 파일만 모의 입력을 받습니다.
- [입력 판정](src/catalog.rs)은 등록 모델의 7개 APK·ODEX와 프레임워크 43개를 같은 조합으로 확인합니다. 부팅용 JAR는 추출본에 없는 경우 이미 고정한 같은 이름의 ODEX에 딸린 파일만 허용합니다. 등록 모델의 입력 불일치와 손상된 델타는 거부합니다. 호환 등급이라도 실제 입력과 시스템 앱의 ODEX가 다르면 중단합니다.
- [동적 포팅](src/port.rs)은 호환 등급에서 해당 세대의 전체 팩을 확인하고 1.17.2의 고정 지문을 가진 기기 포터 JAR를 읽기 전용으로 사용합니다. 별도 VM에서 한 번 요청하고 정상 응답, NDZ1 크기·CRC, DEX 헤더·체크섬을 확인합니다. 실패 시 다른 경로로 재시도하지 않습니다. 두 경로 모두 단풍의 기존 [dexopt 처리](../../src/kr-livepatch/rust/src/odex.rs)를 사용합니다.

## 재현

Linux x86-64, 프로젝트의 오프라인 Rust 및 ARMv7 musl 도구, JDK 17, 기존 r4 입력·도구가 필요합니다. `bundle`은 r4의 두 설치 시험 ZIP, 체인 및 CP 영수증을 담은 폴더이고 `classes`는 같은 체인의 `porter-fp/porter-build/classes`입니다. `run`에는 새 작업 디렉터리를 지정합니다. 저장소 루트에서 실행합니다.

```sh
export PYTHONDONTWRITEBYTECODE=1
dir=toolchain/single_exec
bash "$dir/build.sh" "$run/build"
python3 -I -B "$dir/prepare.py" --bundle "$bundle" --vault "$vault" --out "$run/prepared"
python3 -I -B "$dir/replay.py" --vault "$vault" --classes "$classes" --prepared "$run/prepared" \
  --exe "$run/build/replay-host" --out "$run/suite" --jobs 2
python3 -I -B "$dir/refusals.py" --vault "$vault" --prepared "$run/prepared" --exe "$run/build/replay-host"
python3 -I -B "$dir/bundle.py" --vault "$vault" --bundle "$bundle" --binary "$run/build/exec-arm" \
  --replay "$run/suite/replay.json" --out "$run/SingleExec_DEX_Bench.zip"
```

[회귀 시험](../../tests/porting/test_single_exec_prepare.py)은 형식과 거부 조건을 검사합니다. 모의 호환 등급은 등록 차량의 원본 파일에 다른 차량 식별 조건을 부여합니다. 실제 미등록 차종의 순정 파일이 포팅될지는 이 시험으로 확정할 수 없습니다.

## 적용 한계

검증 ZIP에는 DEX 대상 7개의 실행 계획과 단풍 ARM 도구, DCore, 두 세대 입력만 들어 있습니다. `EXEC_PLAN.json`은 시험용입니다. 설치 명세, USB 지시 파일, 서비스 등록 및 차량 설치·제거 작업을 포함하지 않습니다.

실차 설치에 통합하기 전에는 다음 항목을 검증해야 합니다.

1. [LivePatch exec 계약](https://github.com/xwtk/hmg_nemesis/wiki/LivePatch#34-the-exec-engine)에 따라 같은 입력과 인자에서 캐시, 복구와 재포팅이 동일한 결과를 내도록 보장해야 합니다. 현재 시제품은 실행 중 조회한 모델·프레임워크·외부 포터에도 의존합니다. 앱마다 확인하는 차량 상태를 설치 단위에서 고정하고 캐시 재사용 조건과 함께 검증해야 합니다.
2. 실제 대상 APK와 부팅용 JAR가 포함된 펌웨어별 파일 구성, 동시 설치된 다른 패키지가 있는 경우의 순정·직전 입력 판별, 다른 포터 버전, 중간 실패 후 복구를 확인해야 합니다.
3. 기존 제품의 네이티브 5종, 설정, 기기 호환성 검사와 함께 새 설치 계약을 검증해야 합니다. 기존 CP 영수증은 r4 입력의 출처를 확인하는 데만 사용합니다. 새 설치본에는 별도 엄격 회귀와 실차 검증이 필요합니다.
