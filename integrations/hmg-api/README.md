# HMG-API의 프로젝션 이벤트를 읽는 예제

`projection-observer`는 Android Auto와 CarPlay의 상태를 화면에 표시하는 Android 앱과 HMG-API 모드 선언입니다. 단풍 런타임과 별도로 만든 예제입니다. 모드의 `projection.events`를 `true`로 설정하면 HMG-API가 `apps`에 선언한 패키지로 이벤트를 보냅니다. 앱은 표준 Android `BroadcastReceiver`로 이를 받습니다. [공식 모드 명세](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/docs/mod-reference.md#phone-projection) · [모드 선언](projection-observer/mod.json)

| 수신 이벤트 | 이 예제의 처리 |
|---|---|
| `aa_connected`, `aa_disconnected` | Android Auto 연결 상태를 바꾸고 연결 종료 시 해당 길안내 값을 비웁니다. |
| `aa_guidance` | 연결 중 `value`가 1이면 안내 중, 2이면 안내 종료, 3이면 경로 재탐색으로 표시합니다. |
| `cp_connected`, `cp_disconnected` | CarPlay 연결 상태를 바꿉니다. 연결 값이 1일 때만 무선이라고 표시합니다. |
| 그 밖의 이벤트 | 화면 상태를 유지합니다. 경로, 목적지, 원본 메시지 본문은 읽지 않습니다. |

앱이 열릴 때 상태는 **통지 대기**입니다. 수신기는 화면이 보이는 동안만 등록되므로 앱을 열기 전에 일어난 연결은 다음 통지가 올 때까지 알 수 없습니다. 이 이벤트에는 송신자 인증을 제공하는 서명 권한이 선언되어 있지 않아, 예제는 수신값을 단순 화면 표시로만 사용합니다. [클라이언트 액션 정의](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/core/client/java/hmgapi/client/HmgApi.java) · [상태 변환](projection-observer/app/java/kr/danpung/example/projection/ProjectionState.java)

## PC에서 시험하기

Python 3.10 이상(전체 `toolchain/` 재현은 Python 3.11 이상)과 `javac`·`java`가 있는 JDK 11 이상을 준비합니다. 저장소 최상위에서 다음 명령을 실행하면 모드·앱 선언의 일치 여부와 합성 이벤트의 순서, 중복, 지연, 잘못된 값을 검사합니다.

```sh
python -B integrations/hmg-api/verify.py
```

실제 API 시그니처까지 확인하려면 공식 **HMG-API 모드 SDK 1.1.0-rc.10**의 ZIP과 Android SDK 플랫폼의 `android.jar`를 지정합니다. 검증기는 ZIP의 SHA-256이 `48e362e3ec83d826c384b21c8237eb475d87b4e4c9dbc7bcc7dfcc1178b68368`인지 먼저 확인합니다. 이어서 SDK 안의 `lib/hmgapi-client.jar`와 지정한 플랫폼을 사용해 Android 화면과 수신기를 컴파일합니다. [공식 SDK 배포 페이지](https://github.com/Open-HMG/HMG-API/releases/tag/v1.1.0-rc.10)

```sh
python -B integrations/hmg-api/verify.py --sdk-zip hmgapi-mod-sdk-1.1.0-rc.10.zip --android-jar "$ANDROID_HOME/platforms/android-35/android.jar"
```

예제의 Android 소스는 공식 클라이언트와 Android API 35로 컴파일했고, Android Build Tools 35.0.1에서 리소스 연결과 API 19용 DEX 생성을 확인했습니다. 검증용 서명 전 APK의 패키지명은 `kr.danpung.example.projection`이고 시작 화면은 `ProjectionActivity`입니다.

SDK 형식의 APK와 모드 폴더를 만들려면 Linux에서 Android SDK 빌드 도구와 플랫폼을 준비합니다. `HMGAPI_SDK`는 공식 SDK 압축을 푼 경로, `ANDROID_HOME`은 Android SDK 경로로 설정합니다. 아래 예제의 출력은 `build/projection-observer/app/ProjectionObserver.apk`와 `mod.json`입니다. 공식 빌더의 기본 서명은 예제용입니다. [SDK 빌드 도구 설명](https://github.com/Open-HMG/HMG-API/blob/daa083717f07565ba16dc8a4d26291b7d68d3bf4/tools/sdk/README.txt)

```sh
"$HMGAPI_SDK/bin/build-mod.sh" integrations/hmg-api/projection-observer build/projection-observer
```

## 다른 기능에 적용하기

국내 아이오닉 5와 아이오닉 6에서 같은 길안내 상태 지점이 어떤 메서드로 해석되는지 PC에서 비교할 수 있습니다. [차종별 훅 맵 조회 예제](HOOK_MAP_KO.md)

차종이 달라져도 HMG-API가 동일한 액션과 이벤트 의미를 제공하면 상태 변환과 화면 코드를 재사용할 수 있습니다. 모드 이름, APK 패키지, 매니페스트의 액티비티 이름을 바꿀 때는 `mod.json`의 `apps`와 `provides.launcher`도 함께 맞춥니다. HMG-API에서 해당 차량의 이벤트를 제공하는지는 별도 확인 대상입니다. 이 앱의 컴파일 시험은 실제 차종의 신호 전달이나 단풍 패키지와의 동시 설치를 검증하지 않습니다. [Android 수신기 구현](projection-observer/app/java/kr/danpung/example/projection/ProjectionActivity.java) · [외부 생태계 연동 · 공존 경계](../../docs/technical/integration-interfaces.md)
