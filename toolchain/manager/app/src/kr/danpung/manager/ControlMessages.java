// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

/** Translate the human-readable part of DCore ctl replies only. Leave raw
 *  diagnostics, identifiers, status keys and exported recordings unchanged. */
final class ControlMessages {
    private ControlMessages() {}

    static String display(String line) {
        if (!UiText.english()) return line;
        return translate(line, true);
    }

    private static String translate(String line, boolean nested) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) < '가' || line.charAt(i) > '힣')) i++;
        if (i == line.length()) return line;
        switch (line) {
            case "설정값을 다시 적용하지 못했습니다.": return "Could not reapply settings.";
            case "이전 원본 캡처를 정리하지 못했습니다.": return "Could not remove an earlier capture.";
            case "상시 기록을 다음 부팅까지 쉽니다.": return "Background recording paused until reboot.";
            case "기록 서비스 기동을 확인하지 못했습니다.": return "Could not confirm recorder startup.";
            case "기록 중입니다.": return "Recording.";
            case "필요할 때만 기록으로 맞췄습니다.": return "Set to manual recording.";
            case "상시 기록": return "Auto recording";
            case "필요할 때만 기록": return "Manual recording";
            case "진행 중": return "In progress";
            case "없음": return "None";
            case "실행 중": return "Running";
            case "멈춤": return "Stopped";
            case "상시 기록: 다음 부팅까지 쉬는 중": return "Auto recording paused until reboot";
            case "주의: 기록 공간이 부족합니다.": return "Warning: Low storage.";
            case "주의: 기록기가 반복 종료되었습니다.": return "Warning: Recorder stopped repeatedly.";
            case "있음": return "Yes";
            case "실행 중인 기록 또는 작업을 먼저 종료하세요.": return "Stop the current recording or task first.";
            case "미저장 기록 일부를 지우지 못했습니다.": return "Some unsaved logs could not be deleted.";
            case "저장하지 않은 기록을 지웠습니다.": return "Unsaved logs deleted.";
            case "기록기 종료를 확인하지 못했습니다.": return "Could not confirm recorder shutdown.";
            case "기록기를 멈췄습니다.": return "Recording stopped.";
            case "기록기 준비를 확인하지 못했습니다.": return "Recorder readiness unknown.";
            case "진행 중인 시나리오가 없습니다.": return "No test is running.";
            case "NEMESIS 실행 파일을 찾을 수 없습니다.": return "NEMESIS executable missing.";
            case "패치를 다시 빌드하지 못했습니다.": return "Patch rebuild failed.";
            case "패치 다시 빌드를 마쳤습니다.": return "Patches rebuilt.";
            case "작업 상태 또는 재부팅 도구를 확인하세요.": return "Check the task status or reboot tool.";
            case "안전 모드 표식을 저장하지 못했습니다.": return "Could not save Safe mode status.";
            case "안전 모드를 변경했습니다. 헤드유닛을 재부팅합니다.": return "Safe mode changed. Rebooting the head unit.";
            case "주야간 신호 시험을 종료하지 못했습니다.": return "Could not end the day/night test.";
            case "주야간 신호 시험을 끄고 기존 설정으로 돌아갑니다.": return "Day/night test off. Restoring settings.";
            case "개발 모드에서만 쓸 수 있습니다.": return "Developer mode only.";
            case "차량 전원 종료 중에는 주야간 시험을 시작할 수 없습니다.": return "Cannot start the day/night test during shutdown.";
            case "주야간 시험을 지원하는 차량과 펌웨어인지 확인할 수 없습니다.": return "Could not verify day/night test support.";
            case "차량 기동 시간을 확인하지 못했습니다.": return "Vehicle uptime unavailable.";
            case "주야간 신호 시험을 시작하지 못했습니다.": return "Could not start the day/night test.";
            case "주간부터 10초마다 주야간 신호를 바꿉니다.": return "Switching day and night every 10 s, starting in day mode.";
            case "패턴 시험을 종료하지 못했습니다.": return "Could not end the pattern test.";
            case "USB와 개발 모드 설정 파일을 확인하세요.": return "Check the USB drive and developer configuration.";
            case "켰습니다": return "enabled";
            case "껐습니다": return "disabled";
            case "기록용 USB 하나를 연결하세요.": return "Connect one USB drive for logs.";
            case "기록 프로세스가 멈추지 않았습니다.": return "Recorder is still running.";
            case "USB 저장과 기록 재개에 실패했습니다.": return "USB save and recorder restart failed.";
            case "저장 성공·내부 정리 보류.": return "Saved. Internal cleanup pending.";
            case "일부 구간에 빠진 부분이 있을 수 있지만 저장을 마쳤습니다.": return "Saved. Some segments may be incomplete.";
            case "일반 기록 없이 기기 정보를 저장했습니다.": return "Device details saved without regular logs.";
            case "저장 완료.": return "Saved.";
            case "기록 상태는 진단 탭에서 확인하세요.": return "Check recording status in Diagnostics.";
            case "기록 폴더에 쓸 수 없습니다. /data 상태를 확인하세요.": return "Cannot write to the log directory. Check /data.";
            case "다른 기록 작업이 진행 중입니다. 끝난 뒤 다시 실행하세요.": return "Another recording task is running. Wait and retry.";
            case "기록 필터의 드레인 완료를 확인하지 못했습니다.": return "Could not confirm all buffered logs were written.";
            case "앱의 기록 파일이 아직 열려 있습니다.": return "App logs are still open.";
            case "기록을 닫는 동안 앱 프로세스가 교체되었습니다.": return "App restarted while closing logs.";
            case "다른 작업이 진행 중입니다. 끝난 뒤 다시 실행하세요.": return "Another task is running. Wait and retry.";
            case "작업 상태를 준비하지 못했습니다.": return "Could not prepare task status.";
            case "차량 전원이 복귀할 때까지 기록을 대기합니다.": return "Recording will resume when power returns.";
            case "기록을 시작하지 못했습니다. 진단 탭의 상태를 누르세요.": return "Recording failed. Check Status in Diagnostics.";
            case "상시 기록 모드입니다. 기록 중입니다.": return "Auto recording is active.";
            case "기록을 다시 시작하지 못했습니다. 진단 탭의 상태를 누르세요.": return "Could not restart recording. Check Status in Diagnostics.";
            case "이미 기록 중입니다.": return "Already recording.";
            case "저장하지 않은 기록이 있습니다. 먼저 USB에 저장하세요.": return "Save unsaved logs to USB first.";
            case "기록 표식을 쓸 수 없습니다.": return "Could not write the recording marker.";
            case "주의: 이전 자체 로그 일부를 옮기지 못했습니다.": return "Warning: Some earlier logs could not be moved.";
            case "로그 스위치를 켤 수 없습니다.": return "Could not enable logging.";
            case "기록 서비스가 시작 중입니다. 잠시 후 상태를 확인하세요.": return "Recorder starting. Refresh shortly.";
            case "기록을 시작했습니다. 증상을 재현한 뒤 저장하세요. 재부팅해도 이어서 기록합니다.": return "Recording started. Reproduce the issue and save. Recording continues across reboots.";
            case "알 수 없는 표시입니다.": return "Unknown marker.";
            case "알 수 없는 진단입니다.": return "Unknown diagnostic.";
            case "알 수 없는 동작입니다.": return "Unknown action.";
            case "NEMESIS root 권한이 필요합니다.": return "NEMESIS root access required.";
            case "한국형(*.KOR.*) Gen5W 차량 전용입니다.": return "For Korean Gen5W vehicles only (*.KOR.*).";
            case "부팅이 끝나지 않았습니다. 잠시 후 다시 실행하세요.": return "Booting. Try again shortly.";
            case "기록 폴더 또는 부팅 정보를 확인하지 못했습니다.": return "Could not verify log directory or boot information.";
            case "패턴 시험 중입니다. 먼저 시험 중단을 누르세요.": return "Stop the pattern test first.";
            case "실행 중인 패턴 시험이 없습니다.": return "No pattern test running.";
            case "패턴 복구 완료를 확인하지 못했습니다.": return "Could not verify pattern recovery.";
            case "패턴 시험 중단을 요청했습니다.": return "Stop requested.";
            case "패턴 시험 환경을 확인할 수 없습니다.": return "Cannot verify pattern test conditions.";
            case "패턴 시험 기록을 시작하지 못했습니다.": return "Could not start test recording.";
            case "클러스터 패턴 시험 종료. 원상 복구 완료.": return "Cluster test finished. Original state restored.";
            case "클러스터 패턴 시험 원상 복구 실패. 정차 상태에서 헤드유닛을 다시 시작하세요.": return "Cluster test recovery failed. Restart the head unit while parked.";
            case "안전 모드가 켜져 있어 전체 복구를 실행할 수 없습니다.": return "Leave Safe mode before restoring all modules.";
            case "D 모듈 설정을 변경할 수 없습니다.": return "Cannot change D module settings.";
            case "CarPlay 공조·테마 스위치를 맞추지 못했습니다. 다시 적용해 주세요.": return "Could not sync CarPlay climate and theme switches. Apply again.";
            case "무선 CarPlay 연결 안정화를 지원하는 차량인지 확인할 수 없습니다.": return "CarPlay stabilization support unknown.";
            case "허용되지 않은 설정입니다.": return "Setting not allowed.";
            case "기존 설정 파일을 읽을 수 없습니다.": return "Cannot read existing settings.";
            case "Android Auto 공조는 버전 요청 6.1에서만 설정할 수 있습니다.": return "Android Auto climate requires version 6.1.";
            case "값을 적용하지 못했습니다.": return "Could not apply value.";
            case "AA 버전 파일을 쓸 수 없습니다.": return "Cannot write AA version file.";
            case "설정 트랜잭션 정리를 마치지 못했습니다. 잠시 후 다시 시도하세요.": return "Settings cleanup incomplete. Retry shortly.";
            case "주의: Android Auto 공조의 보호 기록을 지우지 못했습니다. Android Auto를 한 번 연결했다 끊은 뒤 다시 켜 주세요.": return "Warning: Could not clear AA climate protection. Connect and disconnect AA once, then re-enable.";
            case "다음 무선 CarPlay 연결부터 적용됩니다.": return "Applies on the next wireless CarPlay connection.";
            case "기본값을 적용하지 못했습니다.": return "Could not restore defaults.";
            case "기본 설정은 저장했으나 Android Auto 공조 보호 기록을 지우지 못했습니다. 잠시 후 기본값 복원을 다시 실행하세요.": return "Defaults saved. AA climate protection remains. Retry Restore defaults shortly.";
            case "설정 복원 트랜잭션 정리를 마치지 못했습니다. 잠시 후 다시 시도하세요.": return "Restore cleanup incomplete. Retry shortly.";
            case "진행 중인 기록 구간을 유지합니다.": return "Keeping the current log segment.";
            case "저장하지 않은 기록이 남아 있습니다.": return "Unsaved logs remain.";
            case "다른 설정 작업이 진행 중입니다. 잠시 후 다시 시도하세요.": return "Settings busy. Retry shortly.";
            case "설정 폴더에 쓸 수 없습니다. /data 상태를 확인하세요.": return "Cannot write to settings directory. Check /data.";
            case "이전 설정 복구를 마치지 못했습니다. 잠시 후 다시 시도하세요.": return "Settings recovery incomplete. Retry shortly.";
            case "설정 파일을 쓸 수 없습니다.": return "Cannot write settings.";
            case "알 수 없는 배치입니다.": return "Unknown layout.";
            case "잘못된 CarPlay 공조 구성입니다.": return "Invalid CarPlay climate layout.";
            case "프리셋 값이 올바르지 않습니다.": return "Invalid preset.";
            case "CarPlay 공조 구성을 저장하지 못했습니다.": return "Could not save CarPlay layout.";
            case "프리셋을 변경하지 못했습니다.": return "Could not change preset.";
            case "기본값으로 되돌렸습니다.": return "Defaults restored.";
            case "기록기를 종료하지 못했습니다.": return "Could not stop recording.";
            case "차량 제어 배치 파일을 쓸 수 없습니다.": return "Cannot write climate layout.";
            case "사용자 공조 배치를 저장했습니다. 다음 Android Auto 연결부터 적용됩니다.": return "Custom layout saved. Reconnect Android Auto to apply.";
            case "CarPlay 공조 구성을 저장했습니다. 다음 CarPlay 연결부터 적용됩니다.": return "Climate layout saved. Reconnect CarPlay to apply.";
            case "CarPlay 테마 보호 중에만 재시도할 수 있습니다.": return "Retry is available during CarPlay theme protection only.";
            case "재시도 요청을 전달하지 못했습니다.": return "Could not send retry request.";
            case "테마 보호를 해제했습니다. iPhone을 다시 연결해 주세요.": return "Protection cleared. Reconnect your iPhone.";
            case "보호 해제를 확인하지 못했습니다.": return "Could not verify that protection was cleared.";
            case "표시를 저장하지 못했습니다. /data 상태를 확인하세요.": return "Cannot save marker. Check /data.";
            case "연결 실패": return "Connection failed";
            case "차선 없음": return "No lanes";
            case "게이지": return "Gauge";
            case "기타": return "Other";
            case "소리 문제": return "Audio";
            case ". 지금은 기록 중이 아닙니다.": return ". Recording is off.";
            case "대기": return "Waiting";
            case "기본 허용": return "Allowed by default";
            case "예외 적용": return "Exception active";
            case "예외 적용 · 요청 0건": return "Exception active · No requests";
            case "예외 적용 · 요청 감지": return "Exception active · Request seen";
            case "도구 없음": return "Tool unavailable";
            case "정책 갱신 중": return "Updating policy";
            case "규칙 충돌": return "Rule conflict";
            case "확인 실패": return "Check failed";
            case "권장 사양 충족 · AC1200급 이상": return "Meets target · AC1200 or better";
            case "권장 사양 충족 · AX1800급 이상": return "Meets target · AX1800 or better";
            case "AP 사용 불가 · 5 GHz 채널 또는 AP 모드 확인": return "AP unavailable · Check 5 GHz channel or AP mode";
            case "권장 사양 미달 · 2.4/5 GHz 듀얼밴드 필요": return "Below target · Requires dual band 2.4/5 GHz";
            case "권장 사양 미달 · 2×2 이상 필요": return "Below target · Requires 2×2 or better";
            case "권장 사양 미달 · AC1200 또는 AX1800급 이상 필요": return "Below target · Requires AC1200 or AX1800 or better";
            case "사양 확인 필요 · 무선 정보 부족": return "Insufficient Wi-Fi data to classify";
            case "칩셋 계열 미확인": return "Unknown chipset";
            case "ID 미확인": return "Unknown ID";
            case "미확인": return "Unknown";
            case "무선 장치 정보를 읽지 못했습니다. 잠시 후 다시 확인하세요.": return "Cannot read adapter. Try again shortly.";
            case "차량 Wi-Fi 감지 · 외장 USB 동글 없음": return "Vehicle Wi-Fi detected · No external USB adapter";
            case "AP 사용 중 · USB 동글 정보 미확인": return "AP active · USB adapter unknown";
            case "USB Wi-Fi 동글이 감지되지 않았습니다.": return "No USB Wi-Fi adapter detected.";
            case "연결과 드라이버를 확인하고 동글을 다시 누르세요.": return "Check the connection and driver and tap Wi-Fi again.";
            case "순정 관리": return "Factory";
            case "외부 USB": return "External USB";
            case "외부 Wi-Fi 접속 모드 · 프로젝션용 AP가 필요합니다.": return "Wi-Fi client mode · Projection requires an AP.";
            case "프로젝션용 AP 대기 중": return "Waiting for projection AP";
            case "프로젝션용 AP 주소 확인 중": return "Checking projection AP address";
            case "외부 AP의 설정과 보안 방식을 확인하세요.": return "Check external AP settings and security.";
            case "무선 상태 확인 중": return "Checking Wi-Fi";
            case "Wi-Fi 미인식 · 동글 연결과 WLAN 지원 패키지를 확인하세요.":
                return "No Wi-Fi. Check the USB adapter and WLAN driver.";
        }

        if (line.startsWith("USB ") || line.startsWith("AA ") || line.contains(" AP · ") || line.contains(" 계열")) {
            return line.replace("순정 관리 AP · 수신 정책", "Factory AP · Inbound policy")
                    .replace("외부 USB AP · 수신 정책", "External USB AP · Inbound policy")
                    .replace("예외 적용 · 요청 0건", "Exception active · No requests")
                    .replace("예외 적용 · 요청 감지", "Exception active · Request seen")
                    .replace("예외 적용", "Exception active").replace("기본 허용", "Allowed by default")
                    .replace("도구 없음", "Tool unavailable").replace("정책 갱신 중", "Updating policy")
                    .replace("규칙 충돌", "Rule conflict").replace("확인 실패", "Check failed")
                    .replace("대기", "Waiting").replace("계열 후보 · WLAN 미생성", "candidate · No WLAN")
                    .replace("칩셋 계열 미확인", "Unknown chipset").replace(" 계열", " family")
                    .replace("ID 미확인", "Unknown ID").replace("미확인", "Unknown").replace("드라이버", "Driver");
        }
        if (line.startsWith("표시를 남겼습니다: ")) {
            return line.replace("표시를 남겼습니다: ", "Marked · ").replace("연결 실패", "Connection failed")
                    .replace("차선 없음", "No lanes").replace("게이지", "Gauge").replace("기타", "Other")
                    .replace("소리 문제", "Audio").replace(", 가동 시간 ", ", uptime ").replace(" 초", " s")
                    .replace(". 지금은 기록 중이 아닙니다.", ". Recording is off.");
        }
        if (line.startsWith("USB 저장 실패. 기록은 기기에 남아 있습니다. ")) {
            String error = line.substring("USB 저장 실패. 기록은 기기에 남아 있습니다. ".length());
            return "USB save failed. Logs remain on the device. " + (nested ? translate(error, false) : error);
        }
        if (line.endsWith("이제 USB를 빼도 됩니다.")) {
            return line.replace("저장 성공·내부 정리 보류.", "Saved. Internal cleanup pending.")
                    .replace("일부 구간에 빠진 부분이 있을 수 있지만 저장을 마쳤습니다.", "Saved. Some segments may be incomplete.")
                    .replace("일반 기록 없이 기기 정보를 저장했습니다.", "Device details saved without regular logs.")
                    .replace("저장 완료.", "Saved.").replace("이제 USB를 빼도 됩니다.", "You can remove the USB drive.");
        }
        if (line.startsWith("시나리오 ")) {
            return line.replace("시나리오 ", "Test ").replace(", 단계 ", ", step ").replace(", 가동 시간 ", ", uptime ").replace("초", " s");
        }
        if (line.startsWith("패턴 ")) return line.replace("패턴 시험 상태: ", "Pattern status · ").replace("패턴 ", "Pattern ");
        if (line.startsWith("클러스터 패턴 시험 시작.")) return line.replace("클러스터 패턴 시험 시작. P단 정차 중에만 실행합니다. ", "Cluster test. Stay parked in P. ").replace("단계", " steps");
        if (line.startsWith("내 프리셋 ")) return line.replace("내 프리셋 ", "Preset ").replace(" 변경을 저장했습니다.", " saved.");
        if (line.startsWith("차량 제어 배치 ")) return line.replace("차량 제어 배치 ", "Layout ").replace("번으로 맞췄습니다. 다음 Android Auto 연결부터 적용됩니다.", " saved. Reconnect Android Auto to apply.");
        if (line.startsWith("USB가 ")) return line.replace("USB가 ", "USB drives connected · ").replace("개 연결되어 있습니다. 하나만 남겨 주세요.", ". Leave just one connected.");
        if (line.startsWith("설정했습니다: ")) return "Applied · " + line.substring("설정했습니다: ".length());
        if (line.startsWith("은퇴한 설정을 정리했습니다: ")) return line.replace("은퇴한 설정을 정리했습니다: ", "Removed obsolete setting · ");
        if (line.startsWith("거부: ")) return "Rejected · " + (nested ? translate(line.substring(4), false) : line.substring(4));
        if (line.equals("개발 모드를 켰습니다.")) return "Developer mode enabled.";
        if (line.equals("개발 모드를 껐습니다.")) return "Developer mode disabled.";
        int split = line.indexOf(": ");
        if (nested && split > 0) {
            String key = line.substring(0, split);
            String value = line.substring(split + 2);
            if ("구간 수".equals(key)) return "Segments · " + value;
            if ("/data 여유".equals(key)) return "Free on /data · " + value;
            if ("모드".equals(key)) return "Mode · " + translate(value, false);
            if ("기록 구간".equals(key)) return "Segment · " + translate(value, false);
            if ("기록기".equals(key)) return "Recorder · " + translate(value, false);
            if ("미저장 기록".equals(key)) return "Unsaved logs · " + translate(value, false);
        }
        return line;
    }
}
