단풍 순정 /system 추출 USB (읽기 전용)

이 도구는 개발자 PC의 비공개 보관소를 구성하거나
다른 한국형(*.KOR.*) Gen5W 차종을 포팅하기 위해 헤드유닛의 /system에서
단풍 빌드에 필요한 순정 파일만 읽기 전용으로 복사합니다.

[안전 및 개인정보 보호 원칙]
- /system 파티션은 절대 수정하지 않습니다(읽기 전용).
- /data 파티션(계정, 블루투스 페어링 목록, Wi-Fi 설정, 기존 백업 등)과
  VIN·시리얼·MAC 주소는 일절 읽지 않습니다.
- libExSLNavi.so는 명시적으로 제외하며 절대 수집하지 않습니다.
- 패치 대상 파일 외에 플랫폼 참조 파일 lib/libc.so도 함께 복사합니다.
  펌웨어별 시스템 속성 영역 구조(값 길이, 이름 위치, setprop 메시지 크기)를
  PC에서 확인하는 데 씁니다. 패치하지 않는 파일이라 이 차량 고유 정보는 들어 있지 않습니다.
- NEMESIS LivePatch가 적용 중이면 패치된 오버레이가 순정으로 오인되지 않도록
  추출을 즉시 거부합니다.

[사용 순서]
1. 단풍 등 LivePatch 패키지가 설치된 차량이라면, 먼저 Danpung_SafeMode_USB.zip을
   별도 USB로 적용해 안전 모드(순정 상태)로 부팅하세요.
   (구형 /system 직접 수정 패키지가 있다면 먼저 Uninstall로 순정 복원해야 합니다.)
2. 빈 FAT32 USB 최상위에 이 ZIP의 내용물 4개(NEMESIS.data, DANPUNG-STOCK-EXTRACT,
   NEMESIS.sh, README_KO.txt)를 단독으로 압축 해제합니다.
   설치 USB나 안전 모드 USB 파일과 같은 USB에 섞지 마세요.
3. 시동을 켜고 정차(P단)에서 헤드유닛 부팅이 완전히 끝난 뒤 USB를 연결하고
   NEMESIS 실행 팝업을 승인합니다.
4. "단풍 순정 추출 완료 ... 이제 USB를 빼도 됩니다." 토스트가 뜰 때까지
   USB를 분리하지 마세요(수십 초 소요).
5. PC에서 USB의 DANPUNG-STOCK/RESULT_KO.txt, FIRMWARE_INFO.txt, collected.txt를
   확인한 뒤 DANPUNG-STOCK/system/ 폴더를 공개 저장소 바깥에 둔 비공개 보관소의
   stock/<profile_id>/system/ 위치로 복사합니다.
6. 추출한 OEM 순정 파일은 절대 공개 Git 저장소나 외부에 업로드하지 마세요.
   자세한 설정 방법은 공개 저장소의 docs/PRIVATE_VAULT_SETUP_KO.md를 참고하세요.
