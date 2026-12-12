# 단풍 0.9.7-r6 변경 기록

[설치·업데이트](INSTALL_AND_SAFEMODE_KO.md) · [공조 ADB 명령](ADB_KO.md) · [기술 변경 내역](changelogs/0.9.7-r6_DETAILS_KO.md) · [공개 전 개발 기록](changelogs/README.md)

**`0.9.7-r6`는 GitHub 최초 공개판입니다.** 아래 변경점은 공개 전 기준판 `0.9.7-r4`와 비교했습니다. 중간 버전 `0.9.7-r5`는 아이오닉 5 V040 시험용입니다. 이번 정식판은 NEMESIS에 `0.9.7.6`으로 표시되며 관리 앱은 v36입니다.

## 달라진 점

- **휴대전화 전환** — Android Auto를 쓰다가 iPhone을 새로 페어링하면, 페어링 직후 90초 안에 한 번 CarPlay로 자동 전환을 시도합니다.
- **계기판과 HUD** — CarPlay가 반올림한 거리 뒤에 더 정확한 거리를 보내면, 이미 지나친 회전 안내를 지우도록 개선했습니다.
- **공조** — 공조 연결을 별도 서비스로 분리했습니다. CarPlay 모듈이 꺼져 있어도 Android Auto가 차량 공조와 통신할 수 있습니다.
- **CarPlay 주야간 표시** — 차량의 주야간 상태를 화면과 지도에 전달하는 시점과 초기값을 조정했습니다.
- **USB 진단 기록** — 저장 단계별 소요 시간을 기록하고 개인정보 가림 처리를 보완했습니다. Android Auto 원시 파일은 내보내지 않습니다.

## 설치 전에 확인하세요

새로 설치하면 CarPlay 공조·테마, 개발 모드, 로그 기록이 꺼져 있습니다. 공조와 테마는 [관리 앱](USER_GUIDE_KO.md)의 **CarPlay 공조 · 테마**에서 켤 수 있습니다.

[공식 7개 프로필](../README.md#지원-차량)의 순정 파일 복원과 PC·QEMU 검증을 진행했습니다. **0.9.7-r6의 정차·주행 시험은 전 차종에서 대기 중입니다.** [검증 범위](VERIFICATION_KO.md)를 확인하세요.

[설치 ZIP 체크섬](https://github.com/WSLE816/Danpung/releases/download/v0.9.7-r6/SHA256SUMS) · [배포 파일 확인 방법](PUBLIC_RELEASE_KO.md) · [공개 전 기준판 변경 기록](changelogs/0.9.7-r3_to_0.9.7-r4_KO.md)

<details>
<summary>개발자용 검증 자료와 파일 지문</summary>

### 앱별 포터 신규 클래스 수

[앱별 수치와 시험 기준](changelogs/0.9.7-r6_DETAILS_KO.md#앱별-포터-신규-클래스-수)

### 정식 출고 ZIP

`v0.9.7-r6` 태그가 가리키는 커밋으로 Fast와 Universal을 조립했습니다. [릴리스에 첨부된 SHA256SUMS](https://github.com/WSLE816/Danpung/releases/download/v0.9.7-r6/SHA256SUMS)의 두 지문은 주석 태그에서도 확인할 수 있습니다.

설치본별로 7개 프로필에서 네이티브 5종씩 QEMU로 대조하고, 필수 148건을 포함한 CarPlay 회귀 시험 261건을 통과했습니다. [공용 안전 모드 USB](../README.md#공용-안전-모드-usb)는 README에서 별도로 받을 수 있습니다.

</details>
