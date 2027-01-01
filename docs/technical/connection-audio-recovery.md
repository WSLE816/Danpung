# 프로젝션 비정상 종료, 오디오 소유권 복구 및 무선 미디어 버퍼

무선 Android Auto(AA)에서 길안내를 시작하자마자 홈 화면으로 튕겨 나간 현상은 **GPM 프로세스가 네이티브 세그멘테이션 폴트로 실제 종료된 사건**이었고, 전환 직후 CarPlay(CP) 화면이 정상 표시되고 재생 막대까지 움직이는데 소리가 나지 않은 현상은 **차량 오디오 포커스와 `MainAudio` 소유권이 차량(`Accessory`)에 머물러 iPhone이 HID Play를 무시한 사건**이었다.

이 문서는 프로젝션 세션이 성립한 **이후** 발생하는 크래시·음소거·무음·끊김의 5가지 독립 경계를 다룬다: ① `r8.2` AA 한국어 경로 시작 크래시(`0xa6c38` STLport 초기화 결함)와 별도 96바이트 UTF-8 절단 수정, ② GPM 비정상 종료 뒤 순정 내비 음성 `SOUND_ON` 일괄 복구를 기각한 오디오 소유권 분석, ③ AA·CarPlay의 안전 가드 기반 자동 화면 진입 및 **비토글 `MainAudio` 선점형 자동 재생**, ④ 무선 AA 미디어 미승인 프레임 크레딧 윈도우(`aa_buffer`: `24 ↔ 36`), 그리고 ⑤ 단독 Bluetooth A2DP 음악 정지와의 명확한 경계 분리. [AA 네이티브 전송](../../src/kr-aanav/transport.S) · [유선 UTF-8 경계](../../src/kr-wired/utf8_prefix.S) · [AA 자동 진입·재생·버퍼](../../src/kr-lanes/DanpungAutoProjection.java) · [CarPlay 자동 진입·재생](../../src/kr-projection-owner/DanpungProjectionOwner.java)

---

## 1. 증상별 실패 계층 분류

| 관찰된 증상 | 먼저 구분할 상태 | 근본 원인 및 단풍의 대응 |
|---|---|---|
| **AA에서 길안내 시작 직후 홈으로 복귀** | GPM PID가 재시작됐는가 vs 다른 화면이 일시 전면으로 왔는가 | 네이티브 `danpung_emit`의 STLport 문자열 미초기화 크래시(`0xa6c38` null 쓰기) 수정(`r8.2`). 정상 연결 시 화면 자동 진입(`switch_autoenter`)과는 별개 영역. |
| **AA 경로 시작 후 순정 내비 안내음·효과음이 무음** | GPM 비정상 종료 후 재시작인가, 순정 내비 음소거 캐시가 남았는가 | 크래시 원인 자체를 제거. GPM 재기동 시 무조건 `SOUND_ON`을 쏘면 CarPlay·음성 메모의 정당한 음소거까지 깨뜨리므로 **강제 `SOUND_ON` 훅을 넣지 않음**. |
| **AA 사용 중 폰을 안 바꿨는데 CarPlay가 열림** | 사용자가 탭한 전환인가 vs 2차 iPhone의 자동 연결인가 | `DanpungProjectionOwner` + `Bluetooth.apk` 3중 방어선이 AA 활성 중 비요청 무선 CarPlay만 차단하고 수동·유선 전환은 보존. |
| **전환 후 CarPlay 화면은 떴으나 음악이 무음** | 재생 상태(`go`) vs 차량 오디오 포커스 vs `MainAudio` 소유권(`1=Controller` / `2=Accessory`) | `AutoCarPlay`가 포커스 확보 후 `MainAudio == 2`이면 `unborrowMainAudioAll()` + `changeModeUntakeMainAudio()`로 휴대전화에 주 오디오를 인계한 **뒤** 명시적 `Play` 송신(`0.9.3-r1`). |
| **무선 AA 음악만 간헐적으로 끊김** | 링크 단절인가 vs 무선 미디어 ACK 크레딧 창 고갈인가 | 무선 AA 미디어(`ch=4`/`20`)에 한해 `aa_buffer=large` 시 `nativeSetMaxUnackedFrames`를 `24 → 36`으로 확장(`0.9.3-r2`). 안내 음성(`ch=5`/`21`)·유선·단독 BT A2DP에는 미적용. |

---

## 2. `r8.2` AA 한국어 경로 시작 크래시(`0xa6c38`)와 96바이트 UTF-8 경계

### 2.1 `danpung_emit` STLport 인라인 버퍼 미초기화 크래시 (`transport.S`)

기준 차량(`NEEV.KOR V039`)에서 무선 AA 네이버 지도 경로 안내를 시작한 2회 연속 시도 모두 `libautoreceiver_infobank.so`의 주입 RX 영역(호출자 `0x18b5`)에서 **주소 `0xa6c38` null 포인터 쓰기**로 GPM이 즉시 종료되었다.

- **진짜 원인**: 한글 문자 자체의 인코딩 오류가 아니었다. AA 내비게이션 프로토부프(`0x8006`/`0x8007`, 최대 16 KiB, `CRC32` 검증, 256바이트 16진수 청크 스트리밍)를 Java 콜백으로 전달하는 `danpung_emit`가 스택의 32바이트 STLport `std::string` 객체 2개를 **0으로만 채운 뒤** 순정 문자열 범위 복사 함수에 넘겼다. STLport의 Short-String Optimization(SSO) 구현은 빈 문자열이라도 객체 내부의 인라인 버퍼 시작/끝 포인터가 유효한 자기 내부 주소를 가리키고 있어야 한다. 0으로 채워진 포인터에 빈 첫 `BEGIN (0x70)` 문자열을 쓰려 하자 즉시 null 역참조 크래시가 발생했다.
- **수정 (`r8.2`, `src/kr-aanav/transport.S · danpung_emit`)**:
  1. `danpung_emit`가 92바이트 스택 프레임 내 두 32바이트 객체(`sp+16`, `sp+48`) 각각에 대해 `danpung_init_string`(상대 주소 리터럴 Thumb 꼬리 호출)을 실행해 순정 브리지가 쓰는 것과 동일한 **원본 STLport 문자열 생성자(`danpung_original_string_init`)**로 인라인 버퍼 포인터를 올바르게 초기화한다.
  2. 범위 복사 헬퍼(`[r4, #24]`)로 `sp+16`에 텍스트(`text_ptr..text_ptr+len`), `sp+48`에 빈 문자열을 채운 뒤 Java 브리지 콜백(`[r4, #16]`)을 호출한다(`0x70 BEGIN`, `0x71 CHUNK`, `0x72 COMMIT`, `0x73 END`, `0x74 INVALID`).
  3. 콜백 반환 직후 두 객체 모두에 대해 **원본 STLport 소멸자(`[r4, #28]`)**를 역순(`sp+48` → `sp+16`)으로 호출해 힙 할당 문자열(512바이트 hex 청크 등)까지 누수 없이 해제한다.
- **검증 지문 및 범위**: V039 순정 입력에 `0.9.4-r5`부터 도입된 어셈블리 포터(`aa-receiver`, 현행 `0.9.5-r5` 유지)를 적용한 기준 차량 `NEEV`(및 `AX1`·`NX4`)의 최종 `libautoreceiver_infobank.so` SHA-256은 **`381c1a0bab03df2c816d9ebe4ba931ccf6793656ecb06503c56bb731aaa7b51f`**이며(자체 재링크 순정을 쓰는 `CEEV`는 동일 구조 포터로 `7762895eba15…`, `out_md5=5a88dd95` 생성), 수정 당시 실제 ARM 명령 실행으로 기존 오류 재현 4건 + 문자열 경계 7건 + 전달·기존 동작 21건(**총 32건 ABI 시험**)과 별도 native 회귀 21건을 통과했다. [라이브러리 지문](../../profiles/hyundai/neev/kor/260902/native-interfaces/libautoreceiver_infobank.so.json) · [전송 어셈블리](../../src/kr-aanav/transport.S)

### 2.2 `danpung_nav_transport` 프레임 전송 계약 (`0x70..0x74`) 및 상위 버전 메시지 통과

`danpung_emit`를 호출하는 상위 진입점 `danpung_nav_transport`(`transport.S`)는 AA 내비게이션 채널의 원시 프로토부프 `0x8006`(STATE)과 `0x8007`(POSITION)을 Java로 무손실 전달하면서 순정 레거시 브리지도 그대로 호출한다.

| 이벤트 코드 (`r1`) | 의미 | 전달 인자 (`angle`/`number`/문자열) | 비고 |
|---:|---|---|---|
| **`0x70` (`BEGIN`)** | 새 프레임 시작 알림 | 전체 길이(`<= 16,384 B`), `CRC32` (`0xEDB88320`), 빈 문자열 | `r8.1`에서 빈 문자열 전달 시 `0xa6c38` 크래시가 나던 지점 |
| **`0x71` (`CHUNK`)** | 256바이트 원시 페이로드 청크 | 현재 바이트 오프셋, `CRC32`, 512바이트 소문자 16진수 문자열 | `sp+64` 버퍼에서 최대 256 B씩 변환해 스트리밍 |
| **`0x72` (`COMMIT`)** | 모든 청크 전송 완료 | 전체 길이, `CRC32`, 빈 문자열 | 이후 순정 `danpung_original_navbridge` 실행 |
| **`0x73` (`END`)** | 순정 브리지 실행 완료 후 마감 | 전체 길이, `CRC32`, 빈 문자열 | `r11 == 1`(유효 수신기·콜백 확인)일 때만 안전 발행 |
| **`0x74` (`INVALID`)** | 입력 거부 알림 | 원본 길이, 오류 사유(`1`=null, `2`=음수, `3`=`>16 KiB`, `4`=거리 콜백 누락) | 순정 경로는 계속 실행해 하위 호환 유지 |

또한 `aa_version >= 5.1` (`danpung_session_high == 1`) 세션에서 순정 수신기가 `-253`으로 거부하면 연결이 끊길 수 있는 상위 버전 제어 메시지(`0x8008`, `0x8014`, `0x8015`)는 `danpung_nav_transport` 말미와 `danpung_sink_default`에서 정상 수신(`0`)으로 흡수한다.

### 2.3 유선 AA 계기판 96바이트 UTF-8 절단 경계 (`utf8_prefix.S`)

위 STLport 수명 결함과 **완전히 별개의 수정**으로, 유선 AA의 계기판 안내 문자열은 최대 **96바이트** 버퍼로 잘린다. `danpung_utf8_prefix`는 정확히 32바이트 코드 슬롯 안에서 `r1 <= 96`이면 그대로 반환하고, `r1 > 96`이면 `input[96]`부터 역방향으로 UTF-8 연속 바이트(`(byte & 0xC0) == 0x80`)를 건너뛰어 **완전한 코드 포인트가 끝나는 최대 바이트 길이(`<= 96`)**를 반환한다. [UTF-8 접두부 어셈블리](../../src/kr-wired/utf8_prefix.S)

| 입력 문자열 바이트 배치 예 | `input[96]` 바이트 | 역방향 스캔 결과 (`r0`) | 의미 |
|---|---|---:|---|
| 길이 `<= 96 B` (유효 UTF-8) | 검사 안 함 | 원래 길이 `r1` | 96 B 이하는 한 바이트도 손대지 않고 원형 보존 |
| `0..95` ASCII + `96..98` 3바이트 한글 (`0xEA 0xB0 0x80`) | `0xEA` (`& 0xC0 != 0x80`) | **`96`** | 96번째 바이트가 새 문자의 시작이므로 앞 96 B 완전 |
| `0..94` ASCII + `95..97` 3바이트 한글 (`0xEA 0xB0 0x80`) | `0xB0` (연속 바이트 `0x80`) | **`95`** | 1바이트만 잘린 한글(`0xEA`)을 통째로 제외해 깨짐 방지 |
| `0..92` ASCII + `93..96` 4바이트 문자 (`0xF0 0x9F 0x9A 0x97`) | `0x97` → `0x9A` → `0x9F` → `0xF0` | **`93`** | 4바이트 코드 포인트가 반쯤 잘리는 경계도 정확히 후퇴 |

---

## 3. 왜 GPM 재시작 시 무조건 `SOUND_ON` 복구 훅을 기각했는가

`r8.1` 크래시 제보 당시, AA가 크래시한 뒤 순정 내비게이션 안내 음성과 효과음이 들리지 않았다는 관찰이 함께 보고되었다. 기존 GPM·순정 내비 DEX의 오디오 방송 경로를 **8개 시나리오 · 46개 조건**으로 재현한 결과는 다음과 같았다.

| 오디오 소유 시나리오 | DEX 동작 분석 결과 | 설계 결정 |
|---|---|---|
| **정상 내비 포커스 교대** | GPM이 AA 안내 시작 시 `SOUND_OFF`로 순정 내비 음성을 억제하고, 안내 종료 시 `SOUND_ON`으로 정상 반환 | 정상 반환 흐름을 그대로 존중 |
| **GPM이 `SOUND_OFF` 후 반환 전 크래시 → 새 인스턴스 기동** | 새로 뜬 GPM 인스턴스의 로컬 캐시는 "현재 억제 중 아님"으로 초기화되어 있어 복귀용 `SOUND_ON` 방송을 생략 → 살아 있는 순정 내비에 음소거 상태가 잔류할 수 있음 | 재현 가능한 이론적 경로이지만, 당시 차량 실차에서 실제 음소거 방송 상태가 기록되지 않았음 |
| **GPM 기동/재연결마다 일괄 `SOUND_ON` 강제 방송 (검토 후 기각)** | CarPlay 안내나 차량 음성 메모 등 **다른 합법적 오디오 소유자가 순정 내비 음성을 억제 중인 상태까지 강제로 음소거 해제**하는 심각한 소유권 침해 발생 | **강제 `SOUND_ON` 훅을 영구 기각.** 근본 원인인 GPM 크래시 자체를 제거하고, 실차 확인 시 ① AA 전 순정 음성 → ② AA 안내 2회 → ③ AA 종료 후 순정 음성을 분리 대조 |

---

## 4. 자동 화면 진입(`switch_autoenter`)과 비토글 `MainAudio` 선점 자동 재생(`switch_autoplay`)

`0.9.3`에서 도입되고 `0.9.3-r1`에서 CarPlay `MainAudio` 선점과 종료 중 가드가 완성된 자동 진입·자동 재생 시스템은 **"절대 재생/일시정지 토글을 쓰지 않는다"**, **"이미 재생 중이면 엄격한 NO-OP"**, **"안전·통화·카메라·종료 중 조건에서는 절대 개입하지 않는다"**는 세 가지 불변식을 강제한다. (`0.9.3-r2`부터 `switch_autoenter`는 항상 켜진 내장 기본 동작이며, `switch_autoplay`는 앱 `[공통 설정] → 미디어 · 오디오`에서 AA·CP 공통으로 켜고 끌 수 있다.)

### 4.1 Android Auto 자동 진입 및 자동 재생 (`DanpungAutoProjection.java`)

```mermaid
sequenceDiagram
    participant GPM as HKMC_GPM (GalConnectionSession)
    participant Auto as DanpungAutoProjection (aaSessionGen)
    participant Safe as 안전 가드 8종 (allSafe)
    participant Audio as AudioFocusManager 및 MediaPlaybackInfo

    GPM->>Auto: setGpmStatus(6) (STATUS_CONNECTED)
    Auto->>Auto: aaSessionGen++ (이전 예약 전부 취소)
    Auto->>Auto: +350ms runEnter 예약 / +1600ms runPlay 예약
    opt 영상 포커스 먼저 도착 (VIDEO_FOCUS_PROJECTED)
        GPM->>Auto: setCurrentVideoFocusMode(1)
        Auto->>Auto: 미시도 상태면 runPlay를 +800ms로 앞당겨 재예약
    end
    Note over Auto: +350ms runEnter 실행
    Auto->>Safe: isGpmActivated, !powerOff, !displayOff, !rearView, !modemCall, !sos, confirmDismissed
    alt 안전 통과 및 !isGpmForeground
        Auto->>GPM: startMainActivity() (이미 전면이면 생략)
    end
    Note over Auto: +1600ms 또는 +800ms runPlay 실행
    Auto->>Safe: allSafe(checkSoundSettings=true) 검사
    alt 일시적 !allSafe (후방카메라 · 통화 등) 및 미재시도
        Auto->>Auto: STAGE_PLAY_RETRY(3) 1회 한정 +1500ms retryTask 재예약
    else !allSafe 재시도까지 실패
        Note over Auto: 안전 중단 (NO-OP)
    else allSafe 통과
        Auto->>Audio: isMediaPlaying() 확인
        alt 이미 재생 중 == true
            Note over Auto: 엄격한 NO-OP (playDone=true, 재시도 취소)
        else 정지 상태 == false
            Auto->>Audio: cancelTryGetAudioFocus() -> requestAudioFocus()
            alt focus == GRANTED (1) 또는 hasAudioFocus()
                Auto->>Audio: setPhoneFocusState(AUDIO_FOCUS_STATE_GAIN, true)
                Auto->>GPM: onStartMusicPlay() (명시적 Play, 토글 금지)
            end
            Auto->>Auto: 1회 한정 +1500ms runPlay(isRetry=true) 재검사 예약
        end
    end
    Note over GPM,Auto: status <= 1 또는 cleanService() -> aaSessionGen++ 및 모든 콜백 취소
```

### 4.2 CarPlay 자동 진입 및 `MainAudio=2 → 1` 선점형 자동 재생 (`AutoCarPlay`)

`0.9.3` 실차 로그에서 CarPlay 화면이 열리고 `switch_autoplay`가 HID `Play`(`k(true)`)를 보냈는데도 무음이 남았던 원인은, **차량 오디오 포커스(`AudioManager`)와 CarPlay 프로토콜의 `MainAudio` 소유권이 별개**였기 때문이다. V039 `DipoService` / `e/r` / `libCarPlay.so` 분석 결과, `DiPOMode.getMainAudio()` 값 **`1`은 Controller(iPhone)**, **`2`는 Accessory(차량)**이며, 순정 `DipoService.a(fK)` → `v()`(`untakeMainAudio()`) 경로는 `fN = true` 및 `mMainAudioCurrentTransferType == NA` 때문에 자동 전환 직후 조용히 무동작(no-op)으로 빠져 `MainAudio`가 `2(Accessory)`에 고착되었다.

```mermaid
sequenceDiagram
    participant DiPO as HKMC_DiPO (DipoService)
    participant ACP as DanpungProjectionOwner.AutoCarPlay
    participant Guard as isTearingDown 및 safeGuards 9종
    participant Audio as AudioManager / fH (MainAudio) / HID

    DiPO->>ACP: cpAutoActivated(svc, transport)
    ACP->>Guard: isTearingDown() 검사 (cp.stopping / disconnectRequested / stopPeer)
    ACP->>ACP: cpSessionGen++ -> +1200ms runEnter / +1500ms runPlay 예약
    opt 화면 활성화 먼저 도착
        DiPO->>ACP: cpAutoScreenEnabled(svc)
        ACP->>ACP: 미시도(playAttempted==false)면 +600ms runPlay 예약
    end
    Note over ACP: runPlay 실행 (playAttempted=true로 중복 차단)
    ACP->>Guard: isActivated && safeGuards(checkSoundSettings=true)
    ACP->>Audio: isMusicPlaying(go) && getMainAudio(dY) 조회
    alt isMusicPlaying==true && MainAudio==1 (Controller)
        Note over ACP: 엄격한 NO-OP (포커스·소유권·재생 명령 전부 생략)
    else 정지 또는 MainAudio==2 (Accessory)
        ACP->>Audio: acquireAudioFocusAndMicom() (AudioManager + eL)
        opt 포커스 획득 성공 && getMainAudio()==2
            ACP->>Audio: fH.x() unborrowMainAudioAll()
            ACP->>Audio: fH.al.changeModeUntakeMainAudio() (MainAudio 2 -> 1 인계 요청)
        end
        ACP->>Audio: playExplicit() -> DipoService.k(true) (HID CarPlayConsumer.Play)
        ACP->>ACP: 미종료 시 +1500ms 1회 한정 runPlay(isRetry=true) 예약
    end
    Note over DiPO,ACP: disconnect / abortUnsolicitedAa / endWired / finalized -> onFinalized() 즉시 차단
```

### 4.3 Android Auto vs CarPlay 자동 진입·자동 재생 비교표

| 비교 항목 | Android Auto (`DanpungAutoProjection`) | CarPlay (`DanpungProjectionOwner.AutoCarPlay`) |
|---|---|---|
| **화면 자동 진입 타이밍** | `setGpmStatus(6)` → `+350 ms` `startMainActivity()` (이미 전면이면 생략) | `updateInitAppState()` `Screen TAKE` + `onActivated()` → `+1,200 ms` `Z(0)` 폴백 (`getScreen() == 1`이면 생략) |
| **재생 시도 타이밍** | 연결 `+1,600 ms` (영상 포커스 수신 시 `+800 ms` 앞당김), 실패/미재생 시 `+1,500 ms` 최대 1회 재검사 | 활성화 `+1,500 ms` (화면 활성화 시 `+600 ms`), 실패/미재생 시 `+1,500 ms` 최대 1회 재검사 |
| **안전 가드 (fail-closed)** | 8종: 활성, 전원, 화면, 후방 카메라, 통화, SOS, 확인창 해제, (재생 시) 소리 설정 화면 | 9종: `isTearingDown()`, 활성, 전원, 화면, 후방 카메라, `PhoneCall==0`, `CallStatus==0`, Siri, 차량 VUI, (재생 시) 소리 설정 화면 |
| **기재생 NO-OP 판정** | `mMediaPlaybackInfo.isMediaPlaying() == true` | `DipoService.go == true && DiPOMode.getMainAudio() == 1` |
| **오디오 소유권 확보** | `requestAudioFocus() == 1 \|\| hasAudioFocus()` → `setPhoneFocusState(GAIN, true)` → `onStartMusicPlay()` | `acquireAudioFocusAndMicom()` → (`MainAudio == 2`일 때만 `fH.x()` + `changeModeUntakeMainAudio()`) → `k(true)` |
| **종료/재연결 세대 격리** | `status <= 1` 또는 `cleanService()` 시 `aaSessionGen++` & 콜백 제거 | `disconnect()`/`abortUnsolicitedAa()`/`endWired()`/`finalized()` 시 `cpSessionGen++` & `isTearingDown()` |

### 4.4 자동 진입 · 자동 재생 진단 로그 판독표 (`events.txt`)

| 로그 태그 및 메시지 | 의미 |
|---|---|
| `DanpungLane`: `src=aa aaplay v=1 …` | AA 자동 재생 시도 한 번이 끝난 이유. [필드와 결과 값](audio-focus-resume-103.md#aa-자동-재생-기록) |
| `DanpungPPOwner`: `cp auto arm gen=N tr=1 enter=1 play=1` | CarPlay 활성화로 폴백 진입(`+1,200 ms`)·재생(`+1,500 ms`) 예약 (`cp auto arm skipped teardown`이면 종료 중 차단) |
| `DanpungPPOwner`: `cp auto play noop_playing` / `sent ... main=1` / `main=0` | `isMusicPlaying && MainAudio==1` NO-OP / `MainAudio=2→1` 인계 후 Play 송신 / 이미 `MainAudio==1`에서 Play 송신 |

---

## 5. 무선 AA 오디오 버퍼 (`aa_buffer` / `nativeSetMaxUnackedFrames`)와 BT 단독 음악 경계

### 5.1 미승인 프레임 크레딧 윈도우 (`DanpungAutoProjection.aaAudioFrames`)

무선 Android Auto에서 전파 간섭이나 순간 지터로 패킷 도착 간격이 흔들릴 때 오디오 싱크가 미리 버퍼링할 수 있는 **미승인(unacked) 미디어 프레임 수 상한**이 부족하면 음악이 간헐적으로 뚝뚝 끊길 수 있다. `0.9.3-r2`는 `AudioSink.init(IJ)Z`에서 `nativeSetMaxUnackedFrames(int)`에 전달되는 값을 제어하는 `gpm-aa-audio-buffer.smali.inc` 훅과 `DanpungAutoProjection.selectAudioFrames()`를 추가했다. [오디오 버퍼 선택기](../../src/kr-lanes/DanpungAutoProjection.java) · [싱크 훅](../../src/kr-lanes/hooks/gpm-aa-audio-buffer.smali.inc)

| 연결 모드 (`mGpmStartMode`) | 오디오 채널 (`serviceId`) | 코덱 | 순정 `stockFrames` (V039 `stepofspec=110`) | `aa_buffer=normal` (`0`) | `aa_buffer=large` (`1`) |
|---|---|---|---:|---:|---:|
| **무선 (`2`)** | 미디어 PCM `4` | PCM | `24` | **`24`** | **`36`** (`0x24`) |
| **무선 (`2`)** | 미디어 AAC-LC `20` | AAC-LC | `24` | **`24`** | **`36`** (`0x24`) |
| **무선 (`2`)** | 미디어 `4` / `20` (저사양 `stepofspec < 40` 가정) | PCM/AAC | `8` 또는 `16` (`< 24`) | 순정값 유지 | **순정값 유지** (`stockFrames >= 24` 조건 미충족) |
| **무선 (`2`)** | 안내 음성 `5` (PCM) / `21` (AAC-LC) | PCM/AAC | `24` | **`24`** | **`24`** (저지연 내비 안내 보호) |
| **유선 (`1`)** | 모든 채널 (`4`, `5` 등) | PCM | 순정값 | 순정값 유지 | **순정값 유지** |

- **UI와 진단 계약**: 앱 `[Android Auto] → 오디오` 화면에는 내부 숫자(`24`/`36`)를 노출하지 않고 **`[기본]` / `[크게]`**만 표시한다. 채널 초기화 때마다 로그가 켜져 있으면 `src=aa aaaudio v=1 seq=<s> ch=<c> mode=<m> frames=<f> aac=<a> buf=<b>` 숫자 전용 진단 줄을 `events.txt`에 남긴다.
- **물리적 의미와 비교 원칙**: `24`/`36`은 바이트 수나 밀리초가 아니라 **승인 응답(ACK)을 기다릴 수 있는 프레임 개수 상한**이다. `[크게]`는 지터 흡수 여유를 늘리는 대신 일시정지·곡 넘김 반응 지연이 소폭 늘 수 있으므로, 동일 전화·동일 곡에서 설정 하나만 바꿔 체감을 비교해야 한다.

### 5.2 `aaaudio v=1` 숫자 진단 필드 해석표

| 필드 | 범위 | 의미 (`DanpungAutoProjection.aaAudioFrames`) |
|---|---|---|
| `seq` | `1..99999999` | GPM 프로세스 기동 이후 `AudioSink.init` 호출 순번 |
| `ch` | `0..99` | GAL 오디오 채널 ID (`4`=PCM 미디어, `5`=PCM 안내, `20`=AAC-LC 미디어, `21`=AAC-LC 안내) |
| `mode` | `0..9` | `GalReceiver.mGpmStartMode` (`1`=유선 USB, `2`=무선 Wi-Fi, `0`=미읽음) |
| `frames` | `1..99` | `nativeSetMaxUnackedFrames(int)`에 실제 전달된 최종 크레딧 창 (`24` 또는 `36`, 저사양은 순정값) |
| `aac` | `0 \| 1` | `ch == 20 \|\| ch == 21`이면 `1` (무선 AAC-LC 경로 활성 확인) |
| `buf` | `0 \| 1` | `persist.danpung.aa.buffer` 판독 결과 (`0`=기본 `normal`, `1`=크게 `large`) |

### 5.3 순정 Bluetooth 단독 음악(A2DP) 정지와의 구분

`aa_buffer` 크레딧 창은 Android Auto 프로젝션 미디어 채널(`4`/`20`)에만 작용하며, **순정 헤드유닛 Bluetooth(A2DP) 단독 음악 스트림에는 일절 관여하지 않는다.** 또한 `r8.2` STLport 수정이나 `skipWirelessUsbReset()` 보호를 단독 A2DP 음악 정지의 원인으로 일반화해서는 안 된다. 순정 BT 음악이 멈추는 현상이 관찰되면 정차 상태에서 아래 4개 조건을 분리 기록해야 원인을 좁힐 수 있다.

1. **순정 BT 음악 단독**: 프로젝션을 한 번도 연결하지 않은 시동에서 A2DP 음악의 재생·일시정지·곡 넘김.
2. **무선 프로젝션 음악**: AA (`ch=20`, `buf=0` vs `buf=1`) 및 CarPlay (`MainAudio=1`)에서의 음악 지속성.
3. **프로젝션 정상 종료 후 순정 복귀**: AA/CP 종료 후 순정 내비 음성·효과음과 순정 BT 음악이 정상 복귀하는지.
4. **멈춤 부위 분리**: 센터 화면 UI가 얼었는지, 재생 타임스탬프가 멈췄는지, 타임스탬프는 흐르는데 스피커만 무음인지 구분 기록.

> **`0.9.5-r5` 관련 오디오·미디어 확장 경계:**
> - **CarPlay 안내음 자동 보정 (`danpung.cp_nav_audio_auto_095r5`):** 유선·무선 alternate audio 스트림(`101`)에서 패킷이 디코더보다 먼저 도착해도 생산자 도착 신호를 보존해 즉시 처리하고, 무선 48 kHz 모노 Opus에서 일부 프레임만 지연된 경우 전체 버퍼 재충전을 1회 유예한다. 별도 설정 없이 상시 자동 적용되며(`cp_nav_audio` 은퇴), 상태는 진단 줄 `navaudio=...`로 확인한다. [CarPlay 오디오 네이티브 포팅](native-audio-porter.md)
> - **계기판/HUD 곡명 팝업 (`media_auto_popup`, `DanpungMediaPopup`):** 물리 이전·다음 곡 입력의 5초 결합과 이전 곡 키로 현재 곡을 실제 되감은 경우의 1회 팝업을 보장하며, 곡 끝 자동 전환 시 팝업 표시는 `[공통 설정] → 미디어 · 오디오`의 `media_auto_popup`으로 선택한다(`MediaPopupTest` 통과). [설정 사전](settings-reference.md) · [시스템 생명주기](system-lifecycle.md)

---

## 6. 검증 현황, 시간 상수 요약 및 경계

### 6.1 자동 진입 · 자동 재생 핵심 시간 상수 일람

| 클래스 | 상수 이름 | 값 | 역할 |
|---|---|---:|---|
| `DanpungAutoProjection` | `ENTER_DELAY_MS` | `350 ms` | AA `status=6` 진입 후 `startMainActivity()` 지연 |
| `DanpungAutoProjection` | `PLAY_DELAY_CONNECT_MS` / `PLAY_DELAY_VFOCUS_MS` | `1,600 ms` / `800 ms` | AA 첫 재생 시도 지연 (영상 포커스 선행 시 800 ms로 단축) |
| `DanpungAutoProjection` | `PLAY_RETRY_DELAY_MS` | `1,500 ms` | AA 동일 세션 최대 1회 재검사 지연 |
| `AutoCarPlay` | `ENTER_FALLBACK_MS` | `1,200 ms` | CarPlay 활성화 후 `Z(0)` 폴백 화면 진입 지연 |
| `AutoCarPlay` | `PLAY_DELAY_ACTIVATED_MS` / `PLAY_DELAY_SCREEN_MS` | `1,500 ms` / `600 ms` | CarPlay 첫 재생 시도 지연 (화면 활성화 선행 시 600 ms) |
| `AutoCarPlay` | `PLAY_RETRY_DELAY_MS` | `1,500 ms` | CarPlay 동일 세션 최대 1회 재검사 지연 |

### 6.2 공개 검증 도구와 실차 확인 경계

- **공개 저장소 정적 검사**: `python -B docs/technical/examples/connection_stop_check.py`로 `DanpungProjectionOwner.smali`의 `0x11` 분기·`3,000 ms` 시한·실제 `finalized` 분리를 검증할 수 있다. [정지 분기 검사기](examples/connection_stop_check.py)
- **JVM 호스트 회귀**: 공개 [`DanpungAutoProjection.java`](../../src/kr-lanes/DanpungAutoProjection.java)에 대해 **35개 조건**(자동 진입·안전 가드 8종·기재생 NO-OP·포커스 거절·`1,500 ms` 1회 재시도·세대 취소·`selectAudioFrames` 무선/유선/안내 분기)을 검증했고, [`DanpungProjectionOwner.java`](../../src/kr-projection-owner/DanpungProjectionOwner.java)는 CarPlay 자동 진입·`MainAudio=2→1` 인계·종료 중 `isTearingDown()` 가드·`0x11`·USB 리셋·무선 재생/경로 구독을 포함한 **`tests/core/test_dipo_owner.py` 31개 회귀 스위트**(세부 62개 조건 포함)와 `0.9.5-r5` 신규 `MediaPopupTest`를 통과했다.
- **실차 확인 범위와 한계**: 공식 V039 프로필 4종(`neev`/`ax1`/`nx4`/`ceev`) 중 실차 테스트(수준 ③·④)는 국내형 아이오닉 5(`NEEV`, `0.9.5-r5` 정차 설치·무결성·진단 확인 완료, 주행 시험 대기)에서만 수행했으며, `AX1`·`NX4`·`CEEV` 및 그 외 모든 차종은 설치 지원(호스트·순정 복원 검증, 수준 ①·②) 단계로 실차 테스트가 필요하다. 모형 서비스와 합성 시계로 검증한 호스트 결과만으로는 실제 스마트폰에서 첫 음원이 스피커로 출력되기까지의 지연, `MainAudio` 인계 후 iPhone별 재생 반응, `aa_buffer=large` 체감 차이, 통화 음질·경로 시작 후 순정 안내음 복귀를 대체 확정할 수 없다. [검증 범위](verification.md) · [정차 차량 확인표](../CONNECTION_CHECK_KO.md)
### 개발 소스의 비동기 MainAudio 인계

순정 모드 조회가 2이면 단풍은 세대당 한 번 MainAudio 인계를 요청한다. 기존 재시도 창 안에서 모드 1을 확인하고 음악이 재생 중이지 않을 때 명시적인 Play를 보낸다. 차량이 인계를 거절하거나 전화가 바뀌면 대기하던 Play를 보내지 않는다. [호스트 시험](../../tests/core/AudioOwnership.java)은 인계 전 Play를 거절하는 상대를 사용해 설정 조합과 실제 재생 데이터 발생 여부를 확인한다.

<a id="개발-소스의-안내음과-주차-영상"></a>

## 1.0.5의 안내음과 주차 영상

### 안내와 경보가 다시 시작될 때

단풍은 안내용 재생 버퍼가 빈 뒤 새 안내나 경보가 시작될 때 짧은 버퍼를 한 번 추가한다. 연속된 안내에는 다시 추가하지 않는다. 시간 간격이나 문장 수로 판정하지 않으므로 바로 이어진 짧은 경보도 그 사이에 버퍼가 비었다면 대상이 된다. 음악에 이미 섞인 소리, 통화와 차량 자체 경고는 제외한다.

| 입력 | 판정과 처리 | 확인할 기록 |
|---|---|---|
| AA PCM 5 · AAC 21 | 순정 재생 스레드의 PCM 쓰기 직전에 실제 `AudioTrack::IBFramesReady()`를 읽는다. 스트림 14, 16kHz·모노·PCM16과 현재 트랙이 맞고 대기 프레임이 0일 때만 0으로 채운 PCM을 한 번 쓴다. 원본 쓰기와 ACK는 순정 경로를 그대로 지난다. | `aabuf v=1`의 `lead_ms`, `primed`, `warm`, `fail`. `warm`은 버퍼에 표본이 남아 있던 쓰기 횟수다. |
| CarPlay 보조 스트림 101 | 순정 지터 버퍼가 다시 채워지는 시점에 기존 무음 출력 기한을 한 번 연장한다. 디코딩한 음성과 재생 커서를 보존한다. 일시적인 패킷 지연을 기존 유예 처리가 흡수하면 새로 시작하지 않는다. 풀 여유가 5개 이하로 줄면 추가한 대기만 철회한다. | 스트림이 닫힐 때 `danpung-nav-audio v=4`에서 `lead_ms`와 `primed`를 집계한다. `init_ms`는 기존 시작 지터 버퍼 설정이다. |

**공통 설정 → 안내·경보 첫 소리 보정**에서 자동 적용 범위를 확인할 수 있다. 개발 모드와 EV 모듈에 관계없이 같은 길이를 사용한다. 재생 중 설정이나 속성을 읽지 않으며 `aa_buffer`의 음악 프레임 수와 CarPlay 음량 설정은 바꾸지 않는다. 기록 판독기는 이전 버전의 진단 값도 읽는다.

[AA 출력 훅](../../src/kr-aanav/transport.S) · [AA 무음 처리](../../src/d-native/crates/d-aa/src/media/voice.rs) · [CarPlay 지터 버퍼](../../src/d-native/crates/d-carplay/src/nav_audio.rs) · [공통 버퍼 길이](../../src/d-native/crates/d-common/src/voice.rs)

### 주차 중 Android Auto 영상 동기화

휴대전화의 미디어 동기화 요청, 현재 세션, 정차·P단, 순정 규제 해제와 전경 화면이 모두 확인돼야 한다. 통화·카메라·화면 가림·제어권 변경·표본 만료는 대기를 차단한다. 휴대전화가 제공하는 영상 기능이나 주행 규제는 변경하지 않는다.

- 재생 대기 프레임 수와 `latency_ex()`의 전체 지연을 나눠 읽는다. 전체 지연이 앱의 큐 한도보다 클 때는 실제 대기량과 출력 지연이 허용 범위임을 별도로 확인한다. 시각이 끊기거나 재생 장치가 바뀌면 이전 기준을 버린다.
- 영상이 소리보다 앞선 시간이 길고 일관되면 디코더 입력 스레드에서 조금씩 속도를 맞추고, 실제 출력 직전에 남는 차이를 보정한다. 음성 전송과 AA 수신 스레드는 이 대기를 하지 않는다. 영상이 늦을 때 프레임을 버리거나 음성을 지연시키지 않는다.
- 두 단계에서 한 프레임에 요청하는 대기는 합쳐서 최대 100ms이며 한 번에 최대 5ms씩 기다린다. 휴대전화가 허용한 전체 영상 지연 범위 안에서 최대 500ms까지 보정한다. 시간 측정과 스케줄링 오차가 있고 더 큰 차이는 남을 수 있다.
- `aaav v=2`의 `sync`는 요청, `on`은 현재 허용, `pair`는 시각 대응, `done`은 완료한 출력 대기다. `aabuf v=1`은 `queued`로 큐 잔량(ms), `over`로 한도를 넘은 전체 지연 중 별도 검증에 통과한 횟수를 표시한다. `badlag`·`reset`·`gap`은 시각을 버린 원인을 구분한다. `holds`·`done`·`abort`는 디코더 입력 대기, `spent`는 완료한 입력 대기 총시간(ms), `ahead`와 `skew`는 각각 입력과 출력에서 추정한 부호 있는 차이(ms)다. 두 기록의 `done`은 서로 다른 단계다. 스피커와 화면의 물리적 차이는 따로 측정한다.

[AA 시각 대응과 대기](../../src/d-native/crates/d-aa/src/media/clock.rs) · [ARM 출력 시험](../../src/d-native/guest/aa.c) · [CarPlay 버퍼 시험](../../src/d-native/guest/cpcore.c)
