// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

/**
 * The 단풍 colours: a dark warm ground (bark), maple red as the one strong accent, amber for headings and
 * the mode pill. Every screen colour comes from here so the look can change in one place.
 */
final class DanpungColors {
    private DanpungColors() {
    }

    /** Grounds, darkest first: window, header, left list, right pane. */
    static final int BG = 0xff120d0b, HEADER = 0xff1a1310, NAV = 0xff17110e, PANE = 0xff211814;
    /** Rows and buttons on the pane. */
    static final int CARD = 0xff2c201b, CARD_SUBTLE = 0xff261c17, CARD_PRESSED = 0xff3e2c24, CARD_DISABLED = 0xff221a16, CONSOLE = 0xff0f0b09;
    static final int DIRTY_BG = 0xff362412, DIRTY_BORDER = 0xfff29b38;
    static final int RULE = 0xff35271f, SELECTED = 0xff38231b;
    static final int TEXT = 0xfff8eee7, TEXT_SOFT = 0xffdccbbf, TEXT_MUTED = 0xffa48d7d, TEXT_DIM = 0xff6c5a4f;
    /** DanpungColors red, the accent (deep for the pressed and gradient side); amber for headings; crimson for faults. */
    static final int MAPLE = 0xffe2552d, MAPLE_DEEP = 0xffb93a1f, AMBER = 0xfff29b38, CRIMSON = 0xffd94444;
    static final int EMERALD = 0xff34d399, SKY = 0xff38bdf8;
    static final int CLEAR = 0x00000000;
    /** Recessed wells, elevated active segments, subtle specular hairlines, glows, and semantic tinted surfaces. */
    static final int WELL = 0xff120c09, WELL_BORDER = 0xff2b1f19, CARD_ELEVATED = 0xff33241e;
    static final int HAIRLINE_LIGHT = 0x14ffffff, HAIRLINE_STRONG = 0x22ffffff;
    static final int MAPLE_GLOW = 0x33e2552d, SKY_GLOW = 0x3338bdf8;
    static final int EMERALD_BG = 0xff132920, SKY_BG = 0xff122430, CRIMSON_BG = 0xff2e1416;
}
