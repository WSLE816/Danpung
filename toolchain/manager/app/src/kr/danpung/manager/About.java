// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

/** 앱에 표시하는 이용허락과 출처. */
final class About {
    About() {
    }

    final String TITLE = t("단풍 (Danpung)", "Danpung");

    static final String VERSION = "1.0.5-r9";
    static final int VERSION_CODE = 99;
    final String LICENCE = t("단풍 ", "Danpung ") + VERSION + t("는 자유 소프트웨어입니다. GNU 일반 공중 사용 허가서(GNU General Public License) 3판에 따라 ", " is free software. You can redistribute and modify it under ")
        + t("다시 배포하거나 고칠 수 있습니다. src/d-native/의 단풍 고유 소스 파일에는 GPL-3.0-or-later가 적용됩니다. ", "version 3 of the GNU General Public License. Original Danpung sources in src/d-native/ use GPL-3.0-or-later. ")
        + t("third_party/diplay-derived/의 번역 코드를 정적 링크한 libDCarPlay.so와 이를 포함하는 단풍 설치 USB ZIP 전체의 실효 배포 조건은 GPL-3.0-only입니다. ", "The translated code in third_party/diplay-derived/ is linked into libDCarPlay.so. Both the library and the complete USB installer ZIP are distributed under GPL-3.0-only. ")
        + t("단풍 공개 저장소(동일 버전·커밋)에서 네이티브를 포함한 전체 대응 소스를 제공합니다. ", "The public repository provides the complete corresponding source, including native code, at the same version and commit. ")
        + t("NEMESIS 커뮤니티 패키지에서 온 스크립트에는 AGPL-3.0이 적용됩니다.\n", "Scripts from NEMESIS community packages use AGPL-3.0.\n")
        + t("이 프로그램은 쓸모 있기를 바라며 배포하지만 어떤 보증도 하지 않습니다. 상품성이나 특정 목적 적합성에 대한 묵시적 보증도 없습니다. ", "This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY, including the implied warranties of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. ")
        + t("자세한 내용은 GPL 3판 전문(https://www.gnu.org/licenses/gpl-3.0.html)을 보세요. 소스 코드는 이 판을 받은 곳에서 함께 받을 수 있습니다.", "See the GPL v3 text at https://www.gnu.org/licenses/gpl-3.0.html for details. You can obtain the source where you received this version.");

    final String FORK = t("Danpung은 VysseCodes(Bryan C Lieberman)의 HMG Leafia Plus를 포크한 것입니다.", "Danpung is a fork of HMG Leafia Plus by VysseCodes (Bryan C Lieberman).");

    final String[] CREDITS = {
        "HMG Leafia Plus: VysseCodes (Bryan C Lieberman), GPL-3.0. https://github.com/VysseCodes/HMG-Leafia-Plus",
        t("NEMESIS: xwtk, AGPL-3.0. 단풍은 NEMESIS로 설치되며, NEMESIS 커뮤니티 패키지 Enable Wireless Features와 ", "NEMESIS by xwtk, AGPL-3.0. Danpung installs through NEMESIS and uses scripts from the community packages Enable Wireless Features and ")
            + t("Turn-by-Turn Guidance for Phone Projection의 스크립트를 씁니다. https://github.com/xwtk/hmg_nemesis", "Turn-by-Turn Guidance for Phone Projection. https://github.com/xwtk/hmg_nemesis"),
        t("차량 앱 그림과 3D 보기에 OpenX Assets의 2022 아이오닉 5 모델을 사용했습니다. ", "Vehicle app images and 3D View use the 2022 IONIQ 5 model from OpenX Assets. ")
            + "© 2026 Dogan Ulus · © 2022 andikapratamaw. MPL-2.0 AND CC-BY-4.0. "
            + "https://github.com/vevalabs/openx-assets/tree/20261015/src/vehicles/hyundai_ioniq_5_2022 "
            + "https://creativecommons.org/licenses/by/4.0/ https://mozilla.org/MPL/2.0/",
        t("HMG-API의 차종별 훅 맵을 포팅 실습에 사용했습니다. AA 수신기의 TBT 구간은 NEMESIS에서 유래한 Open-HMG 모듈을 따르며 ", "We used HMG-API model hook maps for porting exercises. The AA receiver's TBT section follows the NEMESIS-derived Open-HMG module ")
            + t("이 구간에는 AGPL-3.0이 적용됩니다. https://github.com/Open-HMG/HMG-API", "and is licensed under AGPL-3.0. https://github.com/Open-HMG/HMG-API"),
        t("gen5w-Evergreen: zpoon, GPL-3.0. lpatch 결함 검토와 패치 방식 비교에 참고했습니다. Evergreen에만 있는 코드는 들어 있지 않습니다. ", "gen5w-Evergreen by zpoon, GPL-3.0. We consulted it to review lpatch issues and compare patch methods. No Evergreen-specific code is included. ")
            + "https://github.com/zpoon/gen5w-Evergreen",
        t("Isaac Wisdom: CarPlay 턴바이턴 안내의 회전 번호(maneuver index) 고침. https://github.com/isaacwisdom", "Isaac Wisdom corrected CarPlay turn-by-turn maneuver indices. https://github.com/isaacwisdom"),
        t("W-Floyd: HMG Leafia Plus 프로젝트를 도움. https://github.com/W-Floyd", "W-Floyd contributed to HMG Leafia Plus. https://github.com/W-Floyd"),
        t("CarPlay Ultra-Lite 1.0.0: cp-climate contributors, GPL-3.0-or-later. CarPlay 공조(cp_climate)와 테마(cp_theme)의 ", "CarPlay Ultra-Lite 1.0.0 by cp-climate contributors, GPL-3.0-or-later. We adapted native hooks and Java code for CarPlay climate (cp_climate) ")
            + t("네이티브 훅과 Java 코드를 한국형 차량에 맞게 고쳤습니다.", "and themes (cp_theme) to Korean vehicles."),
        t("LIVI: Copyright (C) 2025-2026 Lasse Heitgres, GPL-3.0-or-later. 제7조 (b)에 따른 저작자 표시. ", "LIVI, Copyright (C) 2025-2026 Lasse Heitgres, GPL-3.0-or-later. Attribution under section 7(b). ")
            + "Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)",
        t("shilapi의 xcertplay 및 이를 계승한 shihabal3amri 및 기여자의 DiPlay에서 표시 치수, 이진 plist, 표시 속성과 진단 TLV 코드를 Rust로 번역했습니다. ", "We translated display sizing, binary plist, display properties and diagnostic TLVs from xcertplay by shilapi and its successor DiPlay by shihabal3amri and contributors into Rust. ")
            + t("Copyright (C) shilapi [xcertplay]. Copyright (C) shihabal3amri [DiPlay] 및 기여자. GPL-3.0-only.", "Copyright (C) shilapi [xcertplay]. Copyright (C) shihabal3amri [DiPlay] and contributors. GPL-3.0-only."),
        t("Android Auto Car Control 메시지에는 open-android-auto와 그 기반인 aasdk의 공개 필드 정의를 참고했습니다. ", "Android Auto Car Control messages use public field definitions from open-android-auto and its underlying library aasdk. ")
            + "Copyright (C) 2018 f1x.studio (Michal Szwaj). GPL-3.0-or-later.",
    };

    final String INSTALL_GUIDE = t("새 버전은 위의 ‘업데이트’에서 받아 설치합니다. 처음 설치와 제거, USB 설치는 NEMESIS Manager에서 진행합니다. ", "Use Update above to download and install a new version. Use NEMESIS Manager for the first install, USB installs and removal. ")
        + t("문제가 생기면 [진단]에서 안전 모드(순정 부팅)로 전환하거나 패치 다시 빌드를 실행할 수 있습니다. ", "In Diagnostics you can start Safe mode (stock boot) or rebuild the patches. ")
        + t("화면이 뜨지 않는 차는 단풍으로 되돌릴 수 없습니다.", "If the screen stays blank, this app cannot restore the system.");

    final String RUNTIME = t("오디오 변환기는 헤드 유닛에 있는 FDK AAC와 Opus 라이브러리를 실행할 때 불러 씁니다. 그 코드는 단풍에 들어 있지 않습니다.", "The audio converter loads the head unit's FDK AAC and Opus libraries at runtime. Danpung does not include those libraries.");

    final String UNRELATED = t("단풍은 Hyundai, Kia, Genesis, Apple, Google과 관계가 없고 이들의 승인을 받지 않았습니다. ", "Danpung is independent of Hyundai, Kia, Genesis, Apple and Google. None of these companies endorse it. ")
        + t("각 상표는 그 소유자의 것입니다.", "All trademarks belong to their respective owners.");

    /** The tab's paragraphs, in order. The build line comes from control.sh and is added by MainActivity. */
    static String[] paragraphs() {
        return new About().lines();
    }

    private String[] lines() {
        String[] out = new String[CREDITS.length + 6];
        int i = 0;
        out[i++] = INSTALL_GUIDE;
        out[i++] = LICENCE;
        out[i++] = FORK;
        out[i++] = t("크레디트", "Credits");
        for (String credit : CREDITS) out[i++] = "· " + credit;
        out[i++] = RUNTIME;
        out[i++] = UNRELATED;
        return out;
    }
}
