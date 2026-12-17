// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.DisplayMetrics;
import android.view.View;

/** Fixed public URL, QR version 4 Q. Draw whole pixels with a four-module quiet zone. */
final class JmkQr extends View {
    static final String URL = "https://github.com/JMK-labs/jmk-gen5w";
    private static final String[] ROWS = {
        "111111100101010000110001001111111",
        "100000100001100100110110001000001",
        "101110101111010001101101101011101",
        "101110100100111101010111101011101",
        "101110101110110111010001001011101",
        "100000101111011111101100001000001",
        "111111101010101010101010101111111",
        "000000000011010011111111100000000",
        "010010101100111011101100010110100",
        "101000010111100101110101010001110",
        "110100100010110000100001001001010",
        "011001000100010000010011011000010",
        "001011110111101100000011011011011",
        "011111001101110100111101110100100",
        "110010110100110010001001011011110",
        "011111011011001101000110111000000",
        "111101100011000001011111101011010",
        "010011001101101001010001010001110",
        "110101111011110010001111011101010",
        "010010000100001100111101110100000",
        "011011110100101010001000101011000",
        "101110000001001101010011010100110",
        "001000111111011010110011110100110",
        "000010011010011111011101111101010",
        "111001111110001001101110111110001",
        "000000001101110010001101100010110",
        "111111100000111100101000101011010",
        "100000100110100010101010100010010",
        "101110101011111100000010111111000",
        "101110100000011011111101101111010",
        "101110100100111010101001101110100",
        "100000101111010010100101110000000",
        "111111100101110101011111100000001"
    };
    private static final int SIDE = ROWS.length + 8;
    private final Paint ink = new Paint();

    JmkQr(Context context) {
        super(context);
        ink.setColor(0xff000000);
        setBackgroundColor(0xffffffff);
        setContentDescription("JMK QR · " + URL);
    }

    static int edge(DisplayMetrics dm, int heightDp) {
        // Keep space for dialog chrome and a second column, even at 800 × 480.
        int limit = Math.min(dm.widthPixels / 4, Math.round((heightDp - 156) * dm.density));
        int modules = Math.min(9, Math.max(3, limit / SIDE));
        return modules * SIDE;
    }

    @Override protected void onDraw(Canvas canvas) {
        int unit = Math.min(getWidth(), getHeight()) / SIDE;
        if (unit == 0) return;
        int left = (getWidth() - ROWS.length * unit) / 2;
        int top = (getHeight() - ROWS.length * unit) / 2;
        for (int y = 0; y < ROWS.length; y++) {
            String row = ROWS[y];
            for (int x = 0; x < row.length(); x++) {
                if (row.charAt(x) == '0') continue;
                int l = left + x * unit, t = top + y * unit;
                canvas.drawRect(l, t, l + unit, t + unit, ink);
            }
        }
    }
}
