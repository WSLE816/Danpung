// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

/** Manager only. The single-task activity builds and updates its views on
 * the UI thread. Map preferences and phone appearance do not set this palette. */
final class DanpungColors {
    private DanpungColors() {}

    static final int CLEAR = 0x00000000;
    // Keep the cluster inset dark in both modes. Its white, blue and gray
    // arrows must retain their distinct meanings on the daytime page too.
    static final int ROAD = 0xff111b25, ROAD_PANEL = 0xff192937, ROAD_RULE = 0xff3c5366;
    static final int GUIDE = 0xff55ceff, GUIDE_WHITE = 0xfff3f8ff, GUIDE_SOFT = 0xffbed1de;
    static final int OTHER = 0xff748797, PARK = 0xffffbf66, PARK_BG = 0xff352a21;

    static int BG, HEADER, NAV, PANE;
    static int CARD, CARD_SUBTLE, CARD_PRESSED, CARD_DISABLED, CONSOLE;
    static int DIRTY_BG, DIRTY_BORDER, RULE, SELECTED;
    static int TEXT, TEXT_SOFT, TEXT_MUTED, TEXT_DIM;
    static int MAPLE, MAPLE_DEEP, AMBER, CRIMSON, EMERALD, SKY, LINK;
    static int WELL, WELL_BORDER, CARD_ELEVATED, HAIRLINE_LIGHT, HAIRLINE_STRONG;
    static int MAPLE_GLOW, SKY_GLOW, EMERALD_BG, SKY_BG, CRIMSON_BG;
    static boolean light;

    static { select(false); }

    static void select(boolean day) {
        light = day;
        BG = day ? 0xfffaf9f6 : 0xff120d0b;
        HEADER = day ? 0xfffffefa : 0xff1a1310;
        NAV = day ? 0xfff1efe9 : 0xff17110e;
        PANE = day ? 0xfff8f7f3 : 0xff211814;
        CARD = day ? 0xffffffff : 0xff2c201b;
        CARD_SUBTLE = day ? 0xfff3f1ec : 0xff261c17;
        CARD_PRESSED = day ? 0xfffce1d0 : 0xff3e2c24;
        CARD_DISABLED = day ? 0xffedeae4 : 0xff221a16;
        CONSOLE = day ? 0xffefede7 : 0xff0f0b09;
        DIRTY_BG = day ? 0xfffff1d9 : 0xff362412;
        DIRTY_BORDER = day ? 0xffb66315 : 0xfff29b38;
        RULE = day ? 0xffdedbd2 : 0xff35271f;
        SELECTED = day ? 0xffffede2 : 0xff38231b;
        TEXT = day ? 0xff22241f : 0xfff8eee7;
        // By day even TEXT_DIM keeps 4.5:1 on every surface: the sun washes out anything lighter.
        TEXT_SOFT = day ? 0xff3c3e38 : 0xffdccbbf;
        TEXT_MUTED = day ? 0xff504f49 : 0xffa48d7d;
        TEXT_DIM = day ? 0xff696760 : 0xff6c5a4f;
        MAPLE = day ? 0xffbe411c : 0xffe2552d;
        MAPLE_DEEP = day ? 0xffa23516 : 0xffb93a1f;
        AMBER = day ? 0xff9c3c0b : 0xfff29b38;
        CRIMSON = day ? 0xffaa2432 : 0xffff7e76;
        EMERALD = day ? 0xff006f52 : 0xff34d399;
        SKY = day ? 0xff066795 : 0xff38bdf8;
        LINK = day ? SKY : GUIDE;
        WELL = day ? 0xffeeede7 : 0xff120c09;
        WELL_BORDER = day ? 0xffd4d2c9 : 0xff2b1f19;
        CARD_ELEVATED = day ? 0xffffffff : 0xff33241e;
        HAIRLINE_LIGHT = day ? 0x10000000 : 0x14ffffff;
        HAIRLINE_STRONG = day ? 0x26000000 : 0x22ffffff;
        MAPLE_GLOW = day ? 0x22be411c : 0x33e2552d;
        SKY_GLOW = day ? 0x22066795 : 0x3338bdf8;
        EMERALD_BG = day ? 0xffe1f4ec : 0xff132920;
        SKY_BG = day ? 0xffe5f3fa : 0xff122430;
        CRIMSON_BG = day ? 0xffffe9e7 : 0xff2e1416;
    }
}
