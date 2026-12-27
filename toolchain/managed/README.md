# Android 관리 코드 포팅

차종에 맞게 수정한 Java 코드와 해당 차종용으로 검토한 smali 소스 트리를 PC에서 한 개의 DEX035로 조립한다. Java 쪽에서 호출할 차량 API의 선언은 컴파일용 JAR로 제공한다. 실행 코드는 프로젝트 Java 클래스와 입력 smali 트리에서 온다.

## 독립 실행 예제

이 예제는 휴대전화가 전달한 차로 정보를 합성 계기판에 표시한다. 실제 소스인 [DanpungLegacyLanes.java](../../src/kr-lanes/DanpungLegacyLanes.java)와 [DanpungPhoneFrame.java](../../src/kr-lanes/DanpungPhoneFrame.java)를 사용한다. 예제 차량의 [화면 구현](example/smali/sample/dashboard/LaneOutput.smali)은 최종 DEX에 들어가고 [동일 API의 선언](example/api/LaneOutput.java)은 Java 컴파일에만 쓰인다.

Ubuntu 24.04에서 [Android 개발 환경](../README.md)을 준비하고 아래 명령을 저장소 최상위에서 실행한다. smali 2.5.2는 Ubuntu의 `libsmali-java` 패키지가 제공한다. Enjarify는 DEX에 들어간 합성 표시기를 JVM에서 실행하는 데 사용한다. [Ubuntu smali 패키지](https://packages.ubuntu.com/noble/libsmali-java) · [Enjarify](https://github.com/Storyyeller/enjarify)

```sh
sudo apt install openjdk-17-jdk-headless libsmali-java enjarify python3-venv
python3 -m venv --system-site-packages .venv
.venv/bin/python -m pip install --require-hashes -r tools/requirements.txt
.venv/bin/python -B toolchain/manager/build.py fetch
.venv/bin/python -B toolchain/managed/example.py --output build/lane-panel
```

스크립트는 임시 복사본에서 허용 차로 수를 8에서 4로 변경한다. 한 차로와 여섯 차로를 나타내는 합성 입력을 각각 실행해 화면 코드가 받은 차로 수를 확인한다. 네 차로를 지원하는 표시기에 여섯 차로가 들어오면 단풍의 범위 검사가 해당 프레임 전체를 거절한다.

| 빌드 | 한 차로 입력 | 여섯 차로 입력 |
| --- | ---: | ---: |
| `panel8.dex` | 1 | 6 |
| `panel4.dex` | 1 | 0 |

각 DEX에서 변환한 JVM 클래스로 위 값을 검사한 뒤 `lane-panel.lpd`를 생성한다. 차종 프로필 도구의 델타 판독기로 첫 DEX에 이를 적용하고, 두 번째 DEX와 바이트가 일치하는지 확인한다. 출력 디렉터리에는 두 DEX, 델타, SHA-256과 실제 출력 값을 담은 `result.json`이 남는다. 이 검사의 범위는 관리 코드와 패키지 입력 형식이다. 차량용 표시 API의 호출 결과와 실제 계기판 표시는 해당 차종에서 확인한다.

## 차종 소스 빌드

기능별 Java 소스 선택 도우미(`feature.py`)와 `engine=dex` 체이닝 주의사항은 [차량용 관리 코드 소스 선택](차종별모듈.md)에서 확인할 수 있다.

1. 해당 표시기의 소스 트리에서 차량 API의 클래스 이름, 인자·반환형, 표시 단위를 확인한다. Java에서 이 API를 참조하는 경우 검토한 선언만으로 컴파일 JAR를 만든다.
2. 대상의 smali 트리와 단풍에서 사용할 `.java` 파일을 지정한다. 같은 클래스 정의가 양쪽에 중복되면 D8가 빌드를 거절한다. Java 소스는 `--java-source`를, 컴파일 전용 JAR는 `--api-jar`를 파일마다 반복한다.
3. 포트의 DEX를 기준 순정 파일과 대조해 기준 프로필용 `LPD1` 델타로 바인딩하거나, **`NEMESIS 1.17.2+` (`version=1.3` `engine=dex`) 지문 팩(`files/porter/{fp,delta,ref}/*`, 선택적 `overrides/<App>/*.smali`)**으로 패킹한다(`python -B toolchain/chain/rebuild.py --stages porter-fp`는 `NEEV` 순정으로 팩만 만든다. 등록된 9개 조합의 재실행과 Dalvik 검증은 `--refresh-pins`와 `qualify.py`가 맡는다). 이 팩은 Native 결과를 대조하는 기준과 [외부 프로필 검증 ZIP](../../docs/PORTING_KO.md#축-5-네이티브-5종-승인과-usb-패키지-조립)에 쓰며 Native 설치본에는 들어가지 않는다. 대상의 런타임 의존성과 호출자까지 소스에서 확인한다. DEX의 조립 성공만으로 단위, 호출 시점, 런타임 API 호환성을 판정할 수는 없다.

아래는 로컬에서 준비한 입력 경로를 변수로 받는다. `STOCK_FILE`은 차종 프로필의 패치 항목이 지정한 정확한 순정 파일이고 `STOCK_ROOT`는 그 입력 세트의 최상위 디렉터리다.

```sh
python3 -B toolchain/managed/build.py \
  --smali-dir "$DISPLAY_SMALI" --api-jar "$DISPLAY_API_JAR" \
  --java-source src/kr-lanes/DanpungLegacyLanes.java \
  --java-source src/kr-lanes/DanpungPhoneFrame.java \
  --java-source "$DISPLAY_ADAPTER_JAVA" --output build/port/display.dex
.venv/bin/python -B tools/mkdelta.py "$STOCK_FILE" build/port/display.dex build/port/display.lpd
python3 -B tools/vehicle_port.py bind --profile "$PORT_PROFILE" --key "$PATCH_KEY" \
  --stock "$STOCK_ROOT" --delta build/port/display.lpd --expected build/port/display.dex
```

빌드 도구는 `PATH`의 `smali`와 `java`를 사용한다. JAR 묶음으로 smali를 설치했다면 `--smali-classpath`에 smali, dexlib2와 실행 의존성을 포함한 Java 클래스패스를 전달한다. `--r8`, `--android-jar`, `--java`로 개발 도구를 직접 지정할 수 있다.
