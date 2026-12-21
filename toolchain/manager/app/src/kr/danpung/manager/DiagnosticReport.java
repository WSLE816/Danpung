// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.graphics.Typeface;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The view can be rebuilt on a size/theme change without re-reading the car. */
abstract class DiagnosticReport {
    static final int FILES = 1, STOCK = 2, RAW = 4;
    private int expanded;

    abstract void render(MainActivity app, LinearLayout box, boolean compact);

    static void line(MainActivity app, LinearLayout box, String label, String value) {
        LinearLayout row = new LinearLayout(app);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(app.dp(6), app.dp(4), app.dp(6), app.dp(4));
        TextView title = app.text(label, 12);
        title.setTextColor(DanpungColors.TEXT_SOFT);
        row.addView(title, new LinearLayout.LayoutParams(0, -2, 2));
        TextView detail = app.text(value, 12);
        detail.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(detail, new LinearLayout.LayoutParams(0, -2, 3));
        box.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    final void toggle(MainActivity app, LinearLayout box, String text, final int section) {
        final String open = section == RAW ? t("진단 원문 보기", "Show diagnostic text")
                : section == STOCK ? t("순정 파일 대조 보기", "Show original file matches") : t("파일별 결과 보기", "Show file results");
        final String close = section == RAW ? t("진단 원문 접기", "Hide diagnostic text")
                : section == STOCK ? t("순정 파일 대조 접기", "Hide original file matches") : t("파일별 결과 접기", "Hide file results");
        toggle(app, box, text, section, open, close);
    }

    final void toggle(MainActivity app, LinearLayout box, String text, final int section,
            final String open, final String close) {
        boolean visible = (expanded & section) != 0;
        final TextView content = app.text(text, section == RAW ? 11 : 12);
        content.setTextColor(DanpungColors.TEXT_SOFT);
        content.setLineSpacing(app.dp(2), 1.05f);
        content.setPadding(app.dp(8), app.dp(6), app.dp(8), app.dp(6));
        content.setBackground(DanpungIcons.wellSurface(app.density(), 7f));
        if (section == RAW) content.setTypeface(Typeface.MONOSPACE);
        content.setTextIsSelectable(true);
        content.setVisibility(visible ? View.VISIBLE : View.GONE);
        Button button = app.plainButton(visible ? close : open, new View.OnClickListener() {
            @Override public void onClick(View view) {
                boolean show = content.getVisibility() != View.VISIBLE;
                expanded = show ? expanded | section : expanded & ~section;
                content.setVisibility(show ? View.VISIBLE : View.GONE);
                ((Button) view).setText(show ? close : open);
            }
        });
        LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(-1, -2);
        slot.setMargins(0, app.dp(4), 0, app.dp(2));
        box.addView(button, slot);
        box.addView(content, new LinearLayout.LayoutParams(-1, -2));
    }
}
