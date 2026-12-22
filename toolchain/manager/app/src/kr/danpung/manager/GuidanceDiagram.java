// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.DanpungColors.*;
import static kr.danpung.manager.UiText.t;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/** Illustrations only. No network, map data, animation loop or live vehicle state. */
final class GuidanceDiagram extends View {
    static final int TUNNEL = 0, LANES = 1, TURN = 2, GAP = 3, FORK = 4, ARRIVAL = 5, CRAWL = 6, SPLIT = 7, SMART = 8, FOCUS = 9;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bounds = new RectF();
    private final Path path = new Path();
    private int scene;
    private GuidancePreview preview;
    private float scale, width, origin;

    GuidanceDiagram(Context context) {
        super(context);
        ink.setTextAlign(Paint.Align.CENTER);
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeCap(Paint.Cap.ROUND);
        pen.setStrokeJoin(Paint.Join.ROUND);
    }

    void show(int value, GuidancePreview data) {
        scene = value;
        preview = data;
        setContentDescription(data.caption(value));
        invalidate();
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (getWidth() < 1 || getHeight() < 1) return;
        // Fit the available dialogue width, including 4:3 and high-density
        // displays. Keep a readable aspect ratio on ultra-wide head units.
        scale = getHeight() / 144f;
        origin = 0;
        width = getWidth() / scale;
        box(c, 0, 0, width, 144, 10, ROAD);
        origin = Math.max(0f, (width - 750) * .5f);
        width = Math.min(750, width);
        if (preview == null || !preview.ready(scene)) {
            text(c, t("설정 확인 중", "Checking settings"), width / 2, 78, 18, width - 24, GUIDE_SOFT);
            return;
        }
        switch (scene) {
            case SMART:
                if (!preview.climate) {
                    text(c, t("공조 꺼짐", "Climate off"), width / 2, 78, 18, width - 24, GUIDE_SOFT);
                    break;
                }
                pair(c, "< " + preview.smart + " °C", "≥ " + preview.smart + " °C",
                    t("핸들 열선", "Wheel heat"), "MAX A/C");
                break;
            case FOCUS:
                pair(c, t("자동 곡 전환", "Auto change"), t("직접 넘김", "Manual skip"),
                    preview.popup == GuidancePreview.OFF ? t("팝업 꺼짐", "No popup")
                            : preview.focus == 1 ? t("길안내 유지", "Guidance") : t("곡명 표시", "Track"),
                    t("곡명 표시", "Track"));
                break;
            case CRAWL:
            case ARRIVAL: arrival(c); break;
            case TUNNEL: tunnel(c); break;
            case SPLIT:
                widePanel(c, width * .25f, "Android Auto", 1280);
                widePanel(c, width * .75f, "CarPlay", 1280);
                break;
            case LANES: lanes(c); break;
            case TURN: turn(c); break;
            case GAP: gap(c); break;
            case FORK: fork(c); break;
        }
    }

    private float x(float value) { return (value + origin) * scale; }

    private void box(Canvas c, float l, float t, float r, float b, float radius, int color) {
        bounds.set(x(l), t * scale, x(r), b * scale);
        fill.setColor(color);
        c.drawRoundRect(bounds, radius * scale, radius * scale, fill);
    }

    private void dot(Canvas c, float cx, float cy, float radius, int color) {
        fill.setColor(color);
        c.drawCircle(x(cx), cy * scale, radius * scale, fill);
    }

    private void stroke(int color, float size) {
        pen.setColor(color);
        pen.setStrokeWidth(size * scale);
    }

    private void line(Canvas c, float a, float b, float d, float e, int color, float size) {
        stroke(color, size);
        c.drawLine(x(a), b * scale, x(d), e * scale, pen);
    }

    private void text(Canvas c, String s, float cx, float baseline, float size, float maxWidth, int color) {
        ink.setColor(color);
        ink.setTypeface(size >= 15 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        ink.setTextSize(size * scale);
        float measured = ink.measureText(s);
        if (measured > maxWidth * scale) ink.setTextSize(size * scale * maxWidth * scale / measured);
        c.drawText(s, x(cx), baseline * scale, ink);
    }

    private void chevron(Canvas c, float at, float y) {
        line(c, at - 3, y - 5, at + 2, y, GUIDE_SOFT, 2);
        line(c, at + 2, y, at - 3, y + 5, GUIDE_SOFT, 2);
    }

    // Both screens represent the same 1920 x 720 panel. AA's 40 pixels
    // of horizontal padding are not usable space in the phone viewport.
    private void widePanel(Canvas c, float center, String name, int phonePx) {
        float w = Math.min(280, width * .5f - 22);
        float h = w * 720 / 1920, l = center - w * .5f, r = l + w;
        float top = 82 - h * .5f, bottom = top + h, split = l + w * phonePx / 1920;
        float phone = (l + split) * .5f, widget = (split + r) * .5f;
        float title = top - 8;
        text(c, name, center, title, 16, w - 6, GUIDE_WHITE);
        box(c, l, top, r, bottom, 8, ROAD_RULE);
        box(c, l + 2, top + 2, split - 1, bottom - 2, 6, ROAD_PANEL);
        box(c, split + 1, top + 2, r - 2, bottom - 2, 6, PARK_BG);
        float left = split - l - 10, right = r - split - 9;
        float paneTitle = top + .40f * h;
        float paneWidth = top + .71f * h;
        text(c, t("폰 화면", "Phone"), phone, paneTitle, 15, left, GUIDE_SOFT);
        text(c, phonePx + " px", phone, paneWidth, 20, left, GUIDE);
        text(c, t("순정", "Factory"), widget, paneTitle, 15, right, GUIDE_SOFT);
        text(c, (1920 - phonePx) + " px", widget, paneWidth, 17, right, PARK);
    }

    private void pair(Canvas c, String a, String b, String first, String second) {
        float w = width * .5f;
        for (int i = 0; i < 2; i++) {
            float at = (i + .5f) * w;
            box(c, at - w * .46f, 17, at + w * .46f, 127, 9, i == 0 ? ROAD_PANEL : PARK_BG);
            line(c, at - w * .31f, 67, at + w * .31f, 67, ROAD_RULE, 1.5f);
            dot(c, at, 67, 3, i == 0 ? GUIDE : PARK);
            text(c, i == 0 ? a : b, at, 54, 18, w * .85f, GUIDE_WHITE);
            text(c, i == 0 ? first : second, at, 96, 24, w * .85f, i == 0 ? GUIDE : PARK);
        }
    }

    private void car(Canvas c, float at, int color) {
        // Road tunnel portal and a small rear elevation.
        stroke(ROAD_RULE, 3);
        path.reset();
        path.moveTo(x(at - 22), 99 * scale);
        path.lineTo(x(at - 22), 83 * scale);
        path.cubicTo(x(at - 22), 55 * scale, x(at + 22), 55 * scale, x(at + 22), 83 * scale);
        path.lineTo(x(at + 22), 99 * scale);
        c.drawPath(path, pen);
        box(c, at - 11, 77, at + 11, 93, 5, color);
        box(c, at - 8, 79, at + 8, 84, 2, ROAD);
        box(c, at - 15, 85, at + 15, 95, 3, color);
        box(c, at - 13, 94, at - 8, 99, 1, color);
        box(c, at + 8, 94, at + 13, 99, 1, color);
        line(c, at - 11, 89, at - 7, 89, ROAD, 2.5f);
        line(c, at + 7, 89, at + 11, 89, ROAD, 2.5f);
    }

    private void tunnel(Canvas c) {
        boolean follow = preview.tunnel != GuidancePreview.OFF;
        float w = width / 4f;
        box(c, w, 6, 3 * w, 138, 8, PARK_BG);
        line(c, w * .22f, 101, width - w * .22f, 101, ROAD_RULE, 2);
        for (int i = 0; i < 4; i++) {
            float at = w * (i + .5f);
            boolean stopped = i == 1 || i == 2;
            String label = i == 0 ? t("터널 진입", "Entry") : i == 1 ? t("정차", "Stop")
                    : i == 2 ? t("계속 정차", "Still stopped") : t("재출발 후", "Moving");
            text(c, label, at, 24, 14, w - 6, stopped ? PARK : GUIDE_SOFT);
            String distance = i == 0 ? "450 m" : i == 1 ? "350 m" : i == 2 ? (follow ? "350 m" : "250 m")
                    : (follow ? "250 m" : "150 m");
            text(c, distance, at, 50, 22, w - 8,
                    stopped ? PARK : GUIDE_WHITE);
            car(c, at, stopped ? PARK : GUIDE);
        }
        chevron(c, w, 84);
        chevron(c, w * 3, 84);
        if (follow) {
            line(c, 2 * w - 5, 81, 2 * w + 5, 81, PARK, 2.5f);
            line(c, 2 * w - 5, 87, 2 * w + 5, 87, PARK, 2.5f);
        } else chevron(c, 2 * w, 84);
        text(c, "36 km/h", w * .5f, 126, 14, w - 6, GUIDE);
        text(c, "0 km/h", 2 * w, 126, 15, 2 * w - 10, PARK);
        text(c, "36 km/h", w * 3.5f, 126, 14, w - 6, GUIDE);
    }

    private void up(Canvas c, float at, float y, float h, int color, float weight) {
        line(c, at, y, at, y - h, color, weight);
        line(c, at, y - h, at - h * .19f, y - h * .78f, color, weight);
        line(c, at, y - h, at + h * .19f, y - h * .78f, color, weight);
    }

    private void bend(Canvas c, float at, float y, float h, int hand, int color, float weight) {
        float dx = hand * h;
        stroke(color, weight);
        path.reset();
        path.moveTo(x(at), y * scale);
        path.lineTo(x(at), (y - h * .48f) * scale);
        path.quadTo(x(at), (y - h * .8f) * scale, x(at + dx * .34f), (y - h * .8f) * scale);
        path.lineTo(x(at + dx * .68f), (y - h * .8f) * scale);
        c.drawPath(path, pen);
        line(c, at + dx * .47f, y - h, at + dx * .68f, y - h * .8f, color, weight);
        line(c, at + dx * .47f, y - h * .6f, at + dx * .68f, y - h * .8f, color, weight);
    }

    private void arrival(Canvas c) {
        boolean hold = preview.arrival != GuidancePreview.OFF;
        boolean crawl = scene == CRAWL;
        float w = width / 3;
        for (int i = 0; i < 3; ++i) {
            float at = (i + .5f) * w;
            String label = i == 0 ? t("AA 안내 종료", "AA ends")
                    : crawl ? (i == 1 ? t("18초 뒤", "18 s later") : t("약 29초 뒤", "About 29 s"))
                    : i == 1 ? t("3초 정차", "Stopped 3 s") : t("다시 3초 뒤", "3 s later");
            boolean arrived = hold && i == (crawl ? 2 : 1);
            text(c, label, at, 25, 15, w - 12, GUIDE_SOFT);
            box(c, i * w + 12, 37, (i + 1) * w - 12, 107, 9, arrived ? PARK_BG : ROAD_PANEL);
            if (hold && (i == 0 || (crawl && i == 1))) {
                float margin = Math.min(34, w * .30f);
                bend(c, at - margin, 86, margin * .84f, 1, GUIDE, 4);
                String remaining = crawl ? (i == 0 ? "40 m" : "15 m") : "8 m";
                text(c, remaining, at + margin * .38f, 82, 20, w * .42f, GUIDE_WHITE);
            } else if (arrived) {
                line(c, at - 16, 51, at - 16, 94, PARK, 3);
                for (int j = 0; j < 12; ++j) {
                    float left = at - 14 + j % 4 * 8;
                    float top = 52 + (j / 4) * 8;
                    box(c, left, top, left + 8, top + 8, 0, (j + j / 4) % 2 == 0 ? PARK : ROAD);
                }
            } else text(c, t("안내 해제", "Cleared"), at, 78, 17, w - 32, GUIDE_SOFT);
            text(c, arrived ? t("도착", "Arrival") : crawl ? "5 km/h" : "0 km/h", at, 130, 14, w - 13, arrived ? PARK : GUIDE_SOFT);
        }
        chevron(c, w, 73); chevron(c, w * 2, 73);
    }

    private void lanes(Canvas c) {
        float half = width * .5f;
        for (int i = 0; i < 2; ++i) {
            boolean near = i == 1;
            boolean highlight = near && preview.match;
            boolean standard = preview.lanes == GuidancePreview.FACTORY || near && !highlight;
            int other = standard ? GUIDE_WHITE : OTHER;
            float at = half * (i + .5f);
            text(c, near ? t("우회전 39 m", "Right in 39 m") : t("우회전 500 m", "Right in 500 m"),
                    at, 27, 16, half - 16, highlight ? GUIDE : GUIDE_WHITE);
            if (preview.lanes == GuidancePreview.OFF) {
                box(c, i * half + 16, 39, (i + 1) * half - 16, 106, 8, ROAD_PANEL);
                bend(c, at - 8, 89, 32, 1, GUIDE, 4);
                text(c, t("차선 표시 끔", "Lane row off"), at, 130, 14, half - 18, GUIDE_SOFT);
                continue;
            }
            float step = Math.min(55, (half - 20) / 4f);
            float h = Math.min(39, step * .77f);
            float wt = Math.max(2, h * .115f);
            box(c, at - 2 * step, 39, at + 2 * step, 106, 8, ROAD_PANEL);
            for (int j = 0; j < 4; j++) {
                float mid = at + step * (j - 1.5f);
                if (j != 0) for (int k = 48; k < 100; k += 15)
                    line(c, mid - .5f * step, k, mid - .5f * step, k + 6, ROAD_RULE, 1.3f);
                float base = 73 + h * .5f;
                if (j == 0) bend(c, mid + .32f * h, base, h, -1, other, wt);
                if (j == 1) up(c, mid, base, h, highlight ? OTHER : GUIDE_WHITE, wt);
                if (j == 2) bend(c, mid - .32f * h, base, h, 1, highlight ? GUIDE : other, wt);
                if (j == 3) {
                    // Match the cluster codec. A recommended side branch
                    // replaces the compound stem on the visible copy.
                    if (highlight) bend(c, mid - .32f * h, base, h, 1, GUIDE, wt);
                    else {
                        float stem = mid - h * .18f;
                        bend(c, stem, base, h * .81f, 1, other, wt);
                        up(c, stem, base, h, GUIDE_WHITE, wt);
                    }
                }
            }
            text(c, standard ? t("순정 차선 · 30 m", "Factory · 30 m")
                    : highlight ? t("회전할 차선", "Recommended turn") : t("앞 교차로 직진", "Continue straight"),
                    at, 130, 14, half - 18, highlight ? GUIDE : GUIDE_WHITE);
        }
        chevron(c, half, 73);
    }

    private void dash(Canvas c, float a, float b, float d, float e) {
        for (int i = 0; i < 24; i += 2) {
            float dx = (d - a) / 24f, dy = (e - b) / 24f;
            line(c, a + i * dx, b + i * dy, a + (i + 1) * dx, b + (i + 1) * dy, PARK, 2);
        }
    }

    // An illustrative slice of a real AA sequence. The secondary event
    // arrives with its own distance. Never combine that distance and the turn.
    private void turn(Canvas c) {
        float mid = width * .5f, l = width * .14f, r = width - l;
        text(c, t("계기판 · HUD", "Cluster & HUD"), width * .25f, 20, 13, width * .45f, GUIDE);
        text(c, t("AA 수신 거리", "AA distance"), width * .75f, 20, 13, width * .45f, PARK);
        if (!preview.paired) {
            line(c, l, 61, mid, 96, GUIDE, 3);
            line(c, mid, 96, r, 70, GUIDE, 3);
            for (int i = 0; i < 3; ++i) {
                float cx = i == 0 ? l : i == 1 ? mid : r;
                float cy = i == 0 ? 61 : i == 1 ? 96 : 70;
                dot(c, cx, cy, 6, GUIDE);
                dot(c, cx, cy, 3, PARK);
                text(c, i == 0 ? "677 m" : i == 1 ? "348 m" : "631 m", cx, cy - 13, 17, width * .26f, GUIDE_WHITE);
                if (i == 1) up(c, cx, 124, 18, PARK, 3);
                else bend(c, cx - 7, cy + 34, 18, 1, GUIDE, 3);
            }
            return;
        }
        dash(c, l, 61, mid, 109);
        dash(c, mid, 109, r, 70);
        line(c, l, 61, mid, 61, GUIDE, 3);
        line(c, mid, 61, r, 70, GUIDE, 3);
        for (int i = 0; i < 3; ++i) {
            float at = i == 0 ? l : i == 1 ? mid : r;
            float y = i == 2 ? 70 : 61;
            dot(c, at, y, 6, GUIDE);
            dot(c, at, y, 2.5f, ROAD);
            text(c, i == 2 ? "631 m" : "677 m", at, y - 13, 17, width * .26f, GUIDE_WHITE);
        }
        bend(c, l - 7, 95, 18, 1, GUIDE, 3);
        bend(c, mid - 7, 94, 18, 1, GUIDE, 3);
        bend(c, r - 7, 104, 18, 1, GUIDE, 3);
        dot(c, mid, 109, 5, PARK);
        text(c, t("이름 변경 348 m", "Name change at 348 m"), mid, 134, 15, width - 20, PARK);
    }

    private void gap(Canvas c) {
        float m = width * .5f;
        text(c, t("일반 도로 · 36 km/h", "Open road · 36 km/h"), m, 23, 14, width - 18, GUIDE_SOFT);
        for (int i = 0; i < 2; i++) {
            float at = width * (i == 0 ? .25f : .75f);
            boolean show = i == 0 || preview.longGap;
            box(c, at - .215f * width, 36, at + .215f * width, 103, 9, ROAD_PANEL);
            float span = Math.min(126, width * .34f);
            if (show) {
                bend(c, at - span * .39f, 85, Math.min(33, span * .29f), 1, GUIDE, 4);
                text(c, "900 m", at + span * .17f, 78, 22, span * .62f, GUIDE_WHITE);
            } else text(c, t("표시 종료", "Hidden"), at, 77, 18, span, GUIDE_SOFT);
            text(c, i == 0 ? t("마지막 수신", "Last update") : t("45초 뒤", "45 s later"), at, 127, 14, span, GUIDE_SOFT);
        }
        chevron(c, m, 70);
    }

    private void fork(Canvas c) {
        float m = width * .5f;
        line(c, m, 14, m, 130, ROAD_RULE, 1);
        for (int i = 0; i < 2; i++) {
            float at = width * (i == 0 ? .25f : .75f);
            boolean split = i == 0 || !preview.diagonal;
            text(c, i == 0 ? t("주 안내", "Current") : t("후속 안내", "Up next"), at, 23, 14, m - 10, GUIDE_SOFT);
            if (split) line(c, at, 77, at - 29, 45, OTHER, 6);
            else at -= 13;
            line(c, at, 99, at, 77, GUIDE, 6);
            line(c, at, 77, at + 31, 44, GUIDE, 6);
            line(c, at + 11, 44, at + 31, 44, GUIDE, 6);
            line(c, at + 31, 44, at + 31, 64, GUIDE, 6);
            text(c, split ? t("두 갈래", "Split arrow") : t("비스듬히", "Diagonal"),
                    width * (i == 0 ? .25f : .75f), 129, 15, m - 10, GUIDE_WHITE);
        }
    }
}
