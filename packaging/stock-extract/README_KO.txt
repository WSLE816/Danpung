단풍 순정 파일 추출 USB · Danpung_StockExtract_USB.zip

차종 포팅과 순정 지문 대조를 위한 개발자용 도구입니다. 일반 오류 제보에는 필요 없습니다.
본인이 소유하거나 조사 권한이 있는 차량의 자료만 다루세요. 빈 USB를 사용하고 이전 추출 결과와 섞지 마세요.

이 도구는 개발자 PC의 비공개 보관소를 구성하거나
다른 한국형(*.KOR.*) Gen5W 차종을 포팅하기 위해 헤드유닛의 /system에서
선택한 앱·라이브러리, 프레임워크 ODEX와 설정 파일을 읽어 USB로 복사합니다.
펌웨어 식별 정보도 기록합니다. 순정 내비의 터널 상태 통지 등을 분석할 수 있도록
아래 라이브러리 두 종류도 USB에 따로 복사합니다. 이 범위에 동의할 때만 실행하세요.

[안전 및 개인정보 보호 원칙]
- /system 파티션은 절대 수정하지 않습니다(읽기 전용).
- /data에서 읽는 파일은 /data/data/com.mnsoft.navi/BIN/ 안의 libExSLNavi.so와
  libExSLAndroidJNI.so 두 경로로 제한합니다. 계정, 검색·방문 기록, 내비 DB, 사용자 로그,
  페어링 목록, Wi-Fi 설정, 기존 백업, 키, VIN·시리얼·MAC 주소는 수집하지 않습니다.
- 같은 두 파일명을 /system/lib/와 /storage/navi/navi/BIN/, /storage/navi2/navi/BIN/의
  G40 및 G45 폴더에서도 확인합니다. 하위 폴더를 검색하거나 파일을 실행하지 않습니다.
- 경로의 링크와 일반 파일이 아닌 항목을 거부합니다. 파일 크기와 ARM ELF 헤더를 검사하고
  원본과 사본을 대조합니다. 암호화된 배포 자료나 지도 데이터 파일은 복사하지 않습니다.
- 결과는 DANPUNG-STOCK/stock-extras/ 안에 app-bin, system-lib, navi-G40, navi-G45,
  navi2-G40, navi2-G45로 나눠 저장합니다. 차량마다 일부 위치에만 있을 수 있습니다.
  이 파일은 제보용 기본 system/ 트리와 분리해 관리하며 공개 업로드하지 마세요.
- 패치 대상 파일 외에 플랫폼 참조 파일 lib/libc.so도 함께 복사합니다.
  펌웨어별 시스템 속성 영역 구조(값 길이, 이름 위치, setprop 메시지 크기)를
  PC에서 확인하는 데 씁니다. 패치하지 않는 파일이라 이 차량 고유 정보는 들어 있지 않습니다.
- NEMESIS LivePatch가 적용 중이면 패치된 오버레이가 순정으로 오인되지 않도록
  추출을 즉시 거부합니다.

[사용 순서]
1. 단풍 등 LivePatch 패키지가 설치된 차량이라면, 먼저 Danpung_SafeMode_On_USB.zip을
   별도 USB로 적용해 안전 모드(순정 상태)로 부팅하세요.
   (구형 /system 직접 수정 패키지가 있다면 먼저 Uninstall로 순정 복원해야 합니다.)
2. 여유 공간 2GB 이상을 권장합니다. 빈 FAT32 USB 최상위에 이 ZIP의 내용물 4개(NEMESIS.data, DANPUNG-STOCK-EXTRACT,
   NEMESIS.sh, README_KO.txt)를 단독으로 압축 해제합니다.
   기존 DANPUNG-STOCK이 있으면 덮어쓰지 않고 중단됩니다. 기존 결과를 먼저 PC에 보관하세요.
   설치 USB나 안전 모드 USB 파일과 같은 USB에 섞지 마세요.
3. 시동을 켜고 정차(P단)에서 헤드유닛 부팅이 완전히 끝난 뒤 USB를 연결하고
   NEMESIS 실행 팝업을 승인합니다.
4. "단풍 순정 추출 완료 ... 이제 USB를 빼도 됩니다." 토스트가 뜰 때까지
   USB를 분리하지 마세요. 파일 수와 USB 속도에 따라 몇 분 걸릴 수 있습니다.
5. PC에서 DANPUNG-STOCK/RESULT_KO.txt와 collected.txt를 확인하세요.
   '완료(일부 없음)'도 완료 알림이 표시됩니다. 필수 파일이 빠졌거나 FAIL 항목이 있으면
   빌드에 쓰지 말고 차종과 펌웨어 버전, 누락 파일명을 확인하세요.
   collected.txt의 navigation은 별도 라이브러리 집계입니다. ok=0이면 실행 파일을
   확보하지 못했습니다. absent는 해당 위치에 파일이 없음을, FAIL은 검증 실패를 뜻합니다.
6. 결과는 저장소 밖의 비공개 위치에 보관하세요. 순정 여부는 PC에서 해당 프로필의
   지문과 대조해 확인합니다. 강제로 수정한 시스템은 복사만으로 순정이 되지 않습니다.
   자세한 절차는 docs/PRIVATE_VAULT_SETUP_KO.md를 참고하세요.

[제보]
오류 제보에는 발생 시각과 개인정보를 가린 증상 전후의 로그를 함께 보내 주세요.
확인 목록에 없는 차종·펌웨어 조합은 제공 권한이 있으면 DANPUNG-STOCK의
FIRMWARE_INFO.txt, RESULT_KO.txt, collected.txt와 제공 가능한 system/ 파일을
폴더 구조를 유지해 별도 ZIP으로 묶어 주세요. 일부 없음이나 FAIL 항목도 알려 주세요.
첨부 파일이나 수신자 전용 링크는 차종·연식·소프트웨어 버전 전체와 함께
interseb@naver.com으로 보내 주세요. 공개 이슈에는 파일이나 링크를 올리지 마세요.
USB 전체, 개인정보, 키는 보내지 마세요. 자세한 안내는 docs/ISSUE_REPORT_KO.md에 있습니다.
