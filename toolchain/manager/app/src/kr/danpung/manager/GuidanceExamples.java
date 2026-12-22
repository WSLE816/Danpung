// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.graphics.Typeface;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Locally selectable examples. Selection never issues a command or changes a preset. */
final class GuidanceExamples extends LinearLayout {
    private final Button[] choices;
    private final int[] scenes;
    private final GuidanceDiagram diagram;
    private final TextView caption;
    private final float density;
    private final RoutePreset preset;
    private GuidancePreview preview;
    private int selected;

    GuidanceExamples(MainActivity app, RoutePreset value, int height) {
        this(app, value, height, value == null
                ? new int[]{GuidanceDiagram.TUNNEL, GuidanceDiagram.ARRIVAL, GuidanceDiagram.LANES, GuidanceDiagram.TURN}
                : new int[]{GuidanceDiagram.TURN, GuidanceDiagram.GAP, GuidanceDiagram.FORK});
    }

    GuidanceExamples(MainActivity app, RoutePreset value, int height, int[] pages) {
        super(app);
        preset = value;
        preview = new GuidancePreview(app.previewStatus(), value);
        density = app.dp(100) / 100f;
        setOrientation(VERTICAL);
        scenes = pages;
        choices = new Button[scenes.length];
        LinearLayout tabs = new LinearLayout(app);
        tabs.setBaselineAligned(false);
        tabs.setOrientation(HORIZONTAL);
        for (int i = 0; i < scenes.length; i++) {
            final int index = i;
            Button tab = app.plainButton(name(scenes[i]), new View.OnClickListener() {
                @Override public void onClick(View view) { select(index); }
            });
            tab.setTextSize(14);
            tab.setMinHeight(app.dp(38));
            tab.setMinimumHeight(app.dp(38));
            LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, -2, 1f);
            slot.setMargins(i == 0 ? 0 : app.dp(4), 0, 0, 0);
            tabs.addView(tab, slot);
            choices[i] = tab;
        }
        addView(tabs, new LinearLayout.LayoutParams(-1, -2));
        diagram = new GuidanceDiagram(app);
        LinearLayout.LayoutParams frame = new LinearLayout.LayoutParams(-1, app.dp(height));
        frame.setMargins(0, app.dp(5), 0, 0);
        addView(diagram, frame);
        caption = app.text("", 14);
        caption.setTextColor(DanpungColors.TEXT_SOFT);
        caption.setPadding(app.dp(4), app.dp(6), app.dp(4), app.dp(9));
        addView(caption, new LinearLayout.LayoutParams(-1, -2));
        select(0);
    }

    int selected() { return selected; }

    void update(StatusModel status) {
        if (preset != null) return;
        GuidancePreview fresh = new GuidancePreview(status, null);
        int index = selected;
        if (preview != null && scenes[index] != GuidanceDiagram.SPLIT) {
            boolean arrivalChanged = fresh.arrival != preview.arrival && preview.arrival >= 0;
            boolean tunnelChanged = fresh.tunnel != preview.tunnel && preview.tunnel >= 0;
            for (int i = 0; i < scenes.length; i++) {
                if (arrivalChanged && (scenes[i] == GuidanceDiagram.ARRIVAL || scenes[i] == GuidanceDiagram.CRAWL)) index = i;
                if (tunnelChanged && scenes[i] == GuidanceDiagram.TUNNEL) index = i;
            }
        }
        preview = fresh;
        select(index);
    }

    void select(int index) {
        if (index < 0 || index >= scenes.length) return;
        selected = index;
        for (int i = 0; i < choices.length; i++) {
            boolean active = i == index;
            Button tab = choices[i];
            tab.setSelected(active);
            tab.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tab.setTextColor(active ? DanpungColors.LINK : DanpungColors.TEXT_SOFT);
            tab.setBackground(active ? DanpungIcons.activeSegmentSurface(density, 8, DanpungColors.SKY)
                    : DanpungIcons.wellSurface(density, 8));
        }
        diagram.show(scenes[index], preview);
        caption.setText(preview.caption(scenes[index]));
    }

    private static String name(int scene) {
        switch (scene) {
            case GuidanceDiagram.TUNNEL: return t("터널 정체", "In traffic");
            case GuidanceDiagram.ARRIVAL: return t("도착 안내", "Arrival");
            case GuidanceDiagram.CRAWL: return t("저속 도착", "Slow approach");
            case GuidanceDiagram.SMART: return t("스마트 버튼", "Smart control");
            case GuidanceDiagram.FOCUS: return t("길안내 집중", "Focus");
            case GuidanceDiagram.SPLIT: return t("순정 분할", "Split screen");
            case GuidanceDiagram.LANES: return t("추천 차선", "Lanes");
            case GuidanceDiagram.GAP: return t("수신 중단", "Signal gap");
            case GuidanceDiagram.FORK: return t("갈림길", "Forks");
            default: return t("회전 유지", "Turn hold");
        }
    }
}
