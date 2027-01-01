package kr.danpung.manager;

import android.os.Handler;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** From the repository root, run python -B toolchain/manager/test_ui.py. */
public final class ManagerUiContractTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static List<TextView> visibleLabels(View view) {
        List<TextView> labels = new ArrayList<>();
        if (view.getVisibility() != View.VISIBLE) return labels;
        if (view instanceof TextView) labels.add((TextView) view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) labels.addAll(visibleLabels(group.getChildAt(i)));
        }
        return labels;
    }

    private static boolean containsText(View view, String text) {
        for (TextView label : visibleLabels(view)) if (label.getText().toString().contains(text)) return true;
        return false;
    }

    private static List<TextView> matching(View view, String label) {
        List<TextView> matches = new ArrayList<>();
        for (TextView item : visibleLabels(view)) {
            if (label.contentEquals(item.getText()) || label.contentEquals(
                    item.getContentDescription() == null ? "" : item.getContentDescription())) matches.add(item);
        }
        return matches;
    }

    private static TextView one(View view, String label) {
        if (day) look(view);
        List<TextView> matches = matching(view, label);
        check(matches.size() == 1, "expected one visible '" + label + "', got " + matches.size());
        return matches.get(0);
    }

    private static void hasBadge(View row) {
        TextView badge = one(row, "개발용");
        check(badge.getCurrentTextColor() == DanpungColors.AMBER && badge.getBackground() != null, "amber pill");
    }

    private static final int ON = android.R.attr.state_enabled, PRESSED = android.R.attr.state_pressed, FOCUSED = android.R.attr.state_focused;
    /** 낮 화면으로 시작하고, 시험이 보는 화면마다 글자와 바탕의 대비를 잰다. */
    private static boolean day;
    private static final java.util.Set<String> faint = new java.util.TreeSet<>();
    private static final java.util.Set<Integer> inks = new java.util.HashSet<>(), windows = new java.util.HashSet<>();

    private static double brightness(int color) {
        double sum = 0;
        for (int i = 0; i < 3; i++) {
            double c = (color >> 8 * i & 255) / 255.0;
            sum += new double[] {.0722, .7152, .2126}[i] * (c <= .03928 ? c / 12.92 : Math.pow((c + .055) / 1.055, 2.4));
        }
        return sum;
    }

    /** WCAG 2의 명암비. */
    private static double contrast(int ink, int face) {
        double a = brightness(ink), b = brightness(face);
        return (Math.max(a, b) + .05) / (Math.min(a, b) + .05);
    }

    private static void ink(int color, int face, String text) {
        inks.add(color);
        double ratio = contrast(color, face);
        if (ratio < 4.5) faint.add(String.format("%.2f  #%06x on #%06x", ratio, color & 0xffffff, face & 0xffffff)
                + (color == TextView.UNSET ? " (left to the car)" : ""));
    }

    /** 이 상태의 배경을 바탕 위에 그렸을 때 글자가 놓이는 왼쪽과 오른쪽의 색. */
    private static java.util.Set<Integer> faces(android.graphics.drawable.Drawable background, int[] state, int under) {
        if (background == null) return java.util.Collections.singleton(under);
        android.graphics.Canvas canvas = new android.graphics.Canvas();
        canvas.under = under;
        background.setState(state);
        background.setBounds(0, 0, 300, 60);
        background.draw(canvas);
        return new java.util.HashSet<>(Arrays.asList(canvas.colorAt(60, 50), canvas.colorAt(240, 50)));
    }

    /** 보이는 글자를 실제 뷰가 가질 수 있는 상태마다 본다. 단추는 화면이 잠기면 꺼지므로 꺼진 상태도 본다. */
    private static void legible(View view, int under) {
        if (view.getVisibility() != View.VISIBLE) return;
        boolean press = view instanceof Button || view.clickListener != null;
        List<int[]> states = new ArrayList<>();
        if (view.isEnabled()) states.add(new int[] {ON});
        if (view.isEnabled() && press) states.addAll(Arrays.asList(new int[] {ON, PRESSED}, new int[] {ON, FOCUSED}));
        if (!view.isEnabled() || press) states.add(new int[0]);
        for (int[] state : states) for (int face : faces(view.getBackground(), state, under)) {
            if (view instanceof TextView) {
                CharSequence text = ((TextView) view).getText();
                if (text.toString().trim().isEmpty()) continue;
                ink(((TextView) view).getTextColors().getColorForState(state, 0), face, text.toString());
                if (text instanceof android.text.SpannableStringBuilder) for (Object span : ((android.text.SpannableStringBuilder) text).spans)
                    if (span instanceof android.text.style.ForegroundColorSpan) ink(((android.text.style.ForegroundColorSpan) span).color, face, text.toString());
            } else if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                java.util.Set<Integer> rows = new java.util.HashSet<>(Arrays.asList(face));
                if (view instanceof android.widget.ListView) for (int touch : new int[] {PRESSED, FOCUSED})
                    rows.addAll(faces(((android.widget.ListView) view).selector, new int[] {ON, touch}, face));
                for (int row : rows) for (int i = 0; i < group.getChildCount(); i++) legible(group.getChildAt(i), row);
            } else {
                view.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), 0);
                view.layoutSize(view.getWidth(), view.getHeight());
                android.graphics.Canvas canvas = new android.graphics.Canvas();
                canvas.under = face;
                view.renderTo(canvas);
                for (int i = 0; i < canvas.inks.size(); i++) ink(canvas.inks.get(i)[0], canvas.inks.get(i)[1], canvas.labels.get(i));
            }
        }
    }

    private static void look(View page) {
        while (page.parent instanceof View) page = (View) page.parent;
        // 시험이 따로 만들어 화면에 붙이지 않은 뷰에는 바탕이 없다.
        if (page.getBackground() != null) legible(page, TextView.UNSET);
        android.app.AlertDialog window = android.app.AlertDialog.last;
        if (window == null || !window.isShowing()) return;
        legible(window.frame, TextView.UNSET);
        painted(window);
        windows.add(System.identityHashCode(window));
    }

    /** 창의 배경, 제목, 본문, 목록, 단추가 모두 지금 팔레트의 색이다. */
    private static void painted(android.app.AlertDialog window) {
        ViewGroup panels = (ViewGroup) window.frame.getChildAt(0);
        check(faces(panels.getBackground(), new int[0], 0).equals(java.util.Collections.singleton(DanpungColors.PANE)), "window background");
        for (int i = 0; i < panels.getChildCount(); i++) check(panels.getChildAt(i).getBackground() == null, "the car's own panel " + i);
        List<TextView> main = new ArrayList<>(Arrays.asList(window.body));
        if (window.list != null) for (TextView row : visibleLabels(window.list)) main.add(row);
        if (window.message == null) main.remove(0);
        for (int which = -1; which >= -3; which--) if (window.getButton(which) != null) main.add(window.getButton(which));
        for (TextView text : main) check(text.getCurrentTextColor() == DanpungColors.TEXT,
                "text of a window '" + text.getText() + "' #" + Integer.toHexString(text.getCurrentTextColor()));
        check(contrast(DanpungColors.TEXT, DanpungColors.PANE) >= 7, "main text of windows");
    }

    /** 차량의 Holo를 어떻게 바꿔 두었든 창은 앱의 색으로 나온다. 떠 있는 동안 낮과 밤이 바뀌어도 한쪽 색으로만 남는다. */
    private static void windowColors(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            android.app.AlertDialog.last.dismiss();
            for (int mode : new int[] {android.content.res.Configuration.UI_MODE_NIGHT_NO, android.content.res.Configuration.UI_MODE_NIGHT_YES}) {
                theme(f, mode);
                int other = 48 - mode;
                android.app.AlertDialog text = f.activity.titledDialog("제목").setMessage("본문").setPositiveButton("예", null)
                        .setNegativeButton("아니요", null).setNeutralButton("나중에", null).show();
                painted(text);
                android.app.AlertDialog list = f.activity.dialogBuilder().setItems(new String[] {"하나", "둘"}, null).show();
                painted(list);
                TextView row = visibleLabels(list.list).get(0);
                android.graphics.drawable.Drawable button = text.getButton(-1).getBackground();
                for (android.graphics.drawable.Drawable touched : new android.graphics.drawable.Drawable[] {button, list.list.selector}) {
                    check(faces(touched, new int[] {ON}, DanpungColors.PANE).contains(DanpungColors.PANE), "quiet at rest");
                    check(faces(touched, new int[] {ON, PRESSED}, DanpungColors.PANE).contains(DanpungColors.CARD_PRESSED), "pressed");
                    check(faces(touched, new int[] {ON, FOCUSED}, DanpungColors.PANE).contains(DanpungColors.SELECTED), "focused");
                }
                check(faces(button, new int[0], DanpungColors.PANE).contains(DanpungColors.CARD_DISABLED), "disabled");
                text.getButton(-1).setEnabled(false);
                check(text.getButton(-1).getCurrentTextColor() == DanpungColors.TEXT_DIM, "disabled text");
                text.getButton(-1).setEnabled(true);
                TextView own = f.activity.text("직접 만든 내용", 13);
                android.app.AlertDialog view = f.activity.titledDialog("제목").setView(own).setNegativeButton("닫기", null).show();
                painted(view);
                int before = own.getCurrentTextColor(), title = matching(view.frame, "제목").get(0).getCurrentTextColor();
                theme(f, other);
                painted(text);
                painted(list);
                check(visibleLabels(list.list).get(0) == row && matching(text.frame, "제목").get(0).getCurrentTextColor() == DanpungColors.AMBER,
                        "the same rows in the new colours");
                check(before != DanpungColors.TEXT && own.getCurrentTextColor() == before && title != DanpungColors.AMBER
                        && matching(view.frame, "제목").get(0).getCurrentTextColor() == title
                        && view.getButton(-2).getCurrentTextColor() == before, "a window with its own content keeps one palette");
                for (android.app.AlertDialog shown : new android.app.AlertDialog[] {text, list, view}) shown.dismiss();
            }
        } finally { DanpungColors.select(false); }
    }

    private static List<Integer> textColors(android.app.AlertDialog window) {
        List<Integer> colors = new ArrayList<>();
        for (TextView text : visibleLabels(window.frame)) colors.add(text.getCurrentTextColor());
        return colors;
    }

    /** 버튼이나 내용 뷰가 없는 창도 열리고 나머지는 칠한다. 배경을 칠하지 못한 창은 낮과 밤이 바뀌어도 처음 글자색으로 남아야 읽을 수 있다. */
    private static void missingParts(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            android.app.AlertDialog.last.dismiss();
            android.app.AlertDialog.fewer = true;
            ViewGroup empty = new android.widget.LinearLayout(f.activity), leaf = new android.widget.LinearLayout(f.activity);
            leaf.addView(new View(f.activity));
            List<java.util.function.UnaryOperator<View>> outers = Arrays.asList(
                    frame -> frame, frame -> null, frame -> leaf.getChildAt(0), frame -> empty, frame -> leaf);
            for (int mode : new int[] {android.content.res.Configuration.UI_MODE_NIGHT_NO, android.content.res.Configuration.UI_MODE_NIGHT_YES})
                for (java.util.function.UnaryOperator<View> outer : outers) {
                    theme(f, mode);
                    android.app.AlertDialog.outer = outer;
                    android.app.AlertDialog text = f.activity.titledDialog("제목").setMessage("본문").setNegativeButton("닫기", null).show();
                    android.app.AlertDialog list = f.activity.titledDialog("제목").setItems(new String[] {"하나"}, null).setPositiveButton("예", null).show();
                    android.app.AlertDialog bare = f.activity.dialogBuilder().setMessage("본문").show();
                    check(text.getButton(-1) == null && text.getButton(-3) == null && list.getButton(-2) == null && bare.getButton(-2) == null, "missing buttons");
                    List<Integer> all = Arrays.asList(DanpungColors.AMBER, DanpungColors.TEXT, DanpungColors.TEXT);
                    check(textColors(text).equals(all) && textColors(list).equals(all) && textColors(bare).equals(all.subList(1, 2)), "the colours it can set");
                    check(list.list.selector != null && list.list.divider != null && list.getButton(-1).getBackground() != null
                            && text.getButton(-2).getBackground() != null, "list and buttons");
                    boolean whole = outer == outers.get(0);
                    theme(f, 48 - mode);
                    if (whole) all = Arrays.asList(DanpungColors.AMBER, DanpungColors.TEXT, DanpungColors.TEXT);
                    check(textColors(text).equals(all) && textColors(list).equals(all) && textColors(bare).equals(all.subList(1, 2)),
                            "one palette for the text and what it lies on");
                    list.list.invalidateViews();
                    check(textColors(list).equals(all), "reused rows must match the dialog background " + textColors(list) + " expected " + all);
                    list.list.removeAllViews();
                    list.list.invalidateViews();
                    check(textColors(list).equals(all), "new rows must match the dialog background");
                    for (android.app.AlertDialog shown : new android.app.AlertDialog[] {text, list, bare}) {
                        if (whole) painted(shown);
                        shown.dismiss();
                    }
                }
        } finally {
            android.app.AlertDialog.fewer = false;
            android.app.AlertDialog.outer = frame -> frame;
            DanpungColors.select(false);
        }
    }

    private interface Screens { void run() throws Exception; }

    /** 시험이 지나는 화면과 창을 낮에 한 번 더 지나며 모든 글자의 명암비를 잰다. */
    private static void daylight(int width, Screens screens) throws Exception {
        day = true;
        try { screens.run(); }
        finally {
            day = false;
            DanpungColors.select(false);
        }
        for (Field colour : DanpungColors.class.getDeclaredFields()) if (colour.getName().startsWith("TEXT")) {
            DanpungColors.select(true);
            check(inks.contains(colour.getInt(null)), colour.getName() + " was on no screen");
            DanpungColors.select(false);
        }
        check(faint.isEmpty(), "faint by day at " + width + ":\n" + String.join("\n", faint));
        System.out.println("daylight passed width=" + width + " colours=" + inks.size() + " windows=" + windows.size());
        inks.clear();
        windows.clear();
    }

    private static Process response(String body) { return response(body, 0); }

    private static Process response(String body, int code) {
        return new Process() {
            final InputStream out = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
            public InputStream getInputStream() { return out; }
            public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
            public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
            public int waitFor() { return code; }
            public int exitValue() { return code; }
            public void destroy() {}
        };
    }

    /** The bridge threads still add while a check reads. Never counts a change, so no reader stops with an exception. */
    private static final class Requests extends java.util.AbstractList<String> {
        private final List<String> all = new ArrayList<>();
        @Override public synchronized boolean add(String action) { return all.add(action); }
        @Override public synchronized String get(int at) { return all.get(at); }
        @Override public synchronized int size() { return all.size(); }
    }

    private static final class Fixture implements AutoCloseable {
        final MainActivity activity = new MainActivity();
        final List<String> requests = new Requests();
        String climate = "off", theme = "off", job = "none", kind = "collect";
        String stability = "on";
        boolean projectionClimate = true;
        String cpProbe;
        String release = "build=0.9.7-r4";
        String seatData = "", integrityData = "", connectionData = "", cpLive = "unknown", cpView = "", themeState = "ready";
        int seatC = 18;
        boolean dev, guarded;
        String unsaved = "1";

        Fixture(int width, boolean developer, String initialJob) throws Exception { this(width, developer, initialJob, null); }

        /** site가 없으면 연결이 없는 차량이다. */
        Fixture(int width, boolean developer, String initialJob, Online site) throws Exception {
            dev = developer;
            job = initialJob;
            DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
            metrics.widthPixels = width;
            metrics.heightPixels = width == 800 ? 480 : 720;
            metrics.density = width == 800 ? 1f : 1.5f;
            if (site != null) {
                Field update = MainActivity.class.getDeclaredField("update");
                update.setAccessible(true);
                update.set(activity, site.make(activity));
            }
            if (day) activity.getResources().getConfiguration().uiMode = android.content.res.Configuration.UI_MODE_NIGHT_NO;
            activity.onCreate(null);
            final boolean[] lightTest = {false};
            Bridge bridge = new Bridge(action -> {
                requests.add(action);
                if ("ui-state".equals(action)) return response(release + "\njob=" + job
                        + "\njob_kind=" + kind + "\nunsaved=" + unsaved + "\npattern_tools=1\nd_off=none\nd_fused=none"
                        + "\nprojection_climate=" + (projectionClimate ? "on" : "off")
                        + "\naa_climate=" + (projectionClimate ? "on" : "off") + "\naa_seat_c=" + seatC + (lightTest[0] ? "\nlight_test=on" : "")
                        + "\ndev_mode=" + (dev ? "1" : "0") + "\ncp_climate=" + climate + "\ncp_theme=" + theme
                        + (stability == null ? "" : "\ncp_stability=" + stability)
                        + "\ncp_mode_live=" + cpLive + "\ncp_view=" + cpView
                        + (cpProbe == null ? "" : "\ncp_probe=" + cpProbe)
                        + "\ncp_theme_state=" + (guarded ? "guarded" : themeState)
                        + "\ncp_climate_state=" + (guarded ? "guarded" : "idle"));
                if (action.startsWith("set projection_climate ")) projectionClimate = action.endsWith(" on");
                if (action.startsWith("set aa_seat_c ")) seatC = Integer.parseInt(action.substring("set aa_seat_c ".length()));
                if (action.startsWith("set ")) return response("");
                if (action.startsWith("light-test ")) {
                    lightTest[0] = "light-test on".equals(action);
                    return response("");
                }
                if ("collect".equals(action) || "stop".equals(action)) {
                    job = "running";
                    kind = action;
                    return response("job=started");
                }
                if ("job-status".equals(action)) return response("job=" + job + "\nkind=" + kind + "\nrc=0");
                if ("memory status".equals(action)) return response("memory=done,3,2,16 212,2001,1 8,4,4,6 x x x 324,2000,2 12,4,8,10 x x x");
                if ("diag conn".equals(action)) return response(connectionData);
                if ("diag climate".equals(action)) return response(seatData);
                if ("diag integrity".equals(action)) return response(integrityData);
                if ("job-read".equals(action)) return response("");
                throw new AssertionError(action);
            }, 5000);
            Field field = MainActivity.class.getDeclaredField("bridge");
            field.setAccessible(true);
            field.set(activity, bridge);
            Field stop = MainActivity.class.getDeclaredField("stopBridge");
            stop.setAccessible(true);
            stop.set(activity, new Bridge(action -> {
                check("pattern-stop".equals(action), "expected independent pattern-stop");
                requests.add(action);
                return response("");
            }, 5000));
            activity.onResume();
            Handler.deliverReply();
        }

        View root() { return activity.rootView; }

        Button nav(String name) {
            for (TextView item : visibleLabels(root())) {
                String text = item.getText().toString();
                if (item instanceof Button && text.contains("\n")
                        && (text.startsWith(name + "\n") || text.startsWith(name + "  "))) return (Button) item;
            }
            return null;
        }

        void tab(String name) {
            Button button = nav(name);
            check(button != null, "missing tab " + name);
            button.performClick();
        }

        void refresh() throws Exception {
            one(root(), UiText.t("상태 확인", "Refresh")).performClick();
            Handler.deliverReply();
        }

        void expectCommand(String label, String expected) throws Exception {
            TextView control = one(root(), label);
            check(control.isEnabled(), label + " should be enabled");
            int before = requests.size();
            control.performClick();
            Handler.deliverReply();
            Handler.deliverReply();
            check(requests.subList(before, requests.size()).equals(Arrays.asList(expected, "ui-state")),
                    label + " must send one write then refresh: " + requests.subList(before, requests.size()));
        }

        public void close() {
            if (day) for (String name : new String[] {"기록", "공통 설정", "CarPlay", "Android Auto", "진단", "시나리오", "설정 관리", "정보"}) {
                Button tab = nav(UiText.label(name));
                if (tab == null) continue;
                tab.performClick();
                look(root());
            }
            activity.onPause();
            activity.onDestroy();
            check(Handler.delayed.isEmpty(), "poll after destroy");
        }
    }

    private static void fixedControls(Fixture f) throws Exception {
        for (String label : Arrays.asList("CarPlay 공조 · 테마", "CarPlay 공조", "CarPlay 세로 테마",
                "무선 CarPlay 중 블루투스 유지", "무선 연결 안정화"))
            check(matching(f.root(), label).isEmpty(), "internal CP option " + label);
        f.tab("Android Auto");
        for (String label : Arrays.asList("1.6", "6.1", "Android Auto 공조"))
            check(matching(f.root(), label).isEmpty(), "internal AA option " + label);
        f.tab("CarPlay");
    }

    private static void projectionClimate(int width, boolean dev) throws Exception {
        String master = "AA 공조 · CarPlay 공조 및 테마(S2)";
        String split = "분할 화면 공조 강제 요청";
        String demo = "차량 앱 · 아이오닉 5 테크 데모";
        try (Fixture f = new Fixture(width, dev, "none")) {
            f.tab("공통 설정");
            one(f.root(), master + " 켜짐");
            f.expectCommand(master, "set projection_climate off");
            one(f.root(), master + " 꺼짐");
            check(!one(f.root(), "외기 전환 기준 1도 증가").isEnabled(), "disabled threshold");
            f.tab("Android Auto");
            check(!one(f.root(), split).isEnabled() && matching(f.root(), master).isEmpty(), "split respects General");
            f.tab("CarPlay");
            check(matching(f.root(), master).isEmpty(), "no duplicate master");
            if (width == 1920) check(!one(f.root(), demo).isEnabled(), "disabled S2 demo");
            f.tab("공통 설정");
            f.expectCommand(master, "set projection_climate on");
            check(one(f.root(), "외기 전환 기준 1도 증가").isEnabled(), "restored threshold");
            f.tab("Android Auto");
            check(one(f.root(), split).isEnabled(), "restored split switch");
            f.tab("CarPlay");
            if (width == 1920) check(one(f.root(), demo).isEnabled(), "restored S2 demo");
        }
    }

    private static void evReceiver() throws Exception {
        android.content.Context ctx = new android.content.Context();
        android.content.Intent intent = new android.content.Intent();
        for (int uid : new int[]{10001, 0}) {
            android.net.LocalSocket.closed = false;
            android.net.LocalSocket.socketName = null;
            android.net.LocalSocket.uid = uid;
            EvReply callback = new EvReply(ctx, false);
            String id = callback.id;
            check(Bridge.allowedAction("lab lookup " + id) && Bridge.allowedAction("lab mode 4 " + id)
                    && !Bridge.allowedAction("lab lookup") && !Bridge.allowedAction("lab mode 4")
                    && !Bridge.allowedAction("lab lookup " + id.substring(1))
                    && !Bridge.allowedAction("lab mode 3 " + id), "one-shot EV bridge");
            intent.action = "other";
            callback.onReceive(ctx, intent);
            intent.action = "com.hkmc.telematics.gis.action.RESPONSE_NEAREST_CHARGING_STATION";
            callback.sticky = true;
            callback.onReceive(ctx, intent);
            check(android.net.LocalSocket.socketName == null, "wrong or sticky broadcast");
            callback.sticky = false;
            callback.onReceive(ctx, intent);
            for (int i = 0; i < 200 && !android.net.LocalSocket.closed; i++) Thread.sleep(5);
            check(android.net.LocalSocket.closed && ("dp105.ev." + id).equals(android.net.LocalSocket.socketName), "private connection");
            byte[] bytes = android.net.LocalSocket.data.toByteArray();
            if (uid != 0) check(bytes.length == 0, "no data to non-DCore peer");
            else {
                java.nio.ByteBuffer frame = java.nio.ByteBuffer.wrap(bytes);
                check(frame.getInt() == 1000 && frame.getInt() == 1 && frame.getFloat() == 17.5f && frame.getInt() == 2 &&
                        frame.getInt() == 6, "boot clock and stock distance");
                byte[] label = new byte[6];
                frame.get(label);
                check("시험".equals(new String(label, "UTF-8")) && frame.getInt() == 1 && frame.get() == 'A'
                        && !frame.hasRemaining(), "UTF-8 station framing");
            }
            callback.close();
            callback.close();
            check(android.content.Context.receivers == 0, "receiver released exactly once");
        }
    }

    private static void scenarioControls(Fixture f) throws Exception {
        List<String> calls = new Requests();
        int[] forkMode = {0}, requested = {0}, station = {0}, energy = {0};
        Bridge bridge = new Bridge(action -> {
            calls.add(action);
            if (action.matches("lab radio [012]")) {
                station[0]=action.charAt(action.length()-1)-'0';
                return response("lab_result=ok");
            }
            if (action.matches("lab energy [01]")) {
                energy[0]=action.charAt(action.length()-1)-'0';
                return response("lab_result=ok");
            }
            if ("lab hudfork 1".equals(action)) { forkMode[0] = 1; return response("lab_result=ok"); }
            if ("lab aa240 1".equals(action) || "lab aa240 0".equals(action)) {
                requested[0] = action.endsWith(" 1") ? 1 : 0;
                return response("lab_result=ok");
            }
            if ("lab inspect".equals(action)) return response("lab_radio=" + station[0] + "\nlab_energy=" + energy[0] + "\nlab_aa240=" + requested[0] + "\nlab_hudfork=" + forkMode[0] + "\nlab_mode=1\nlab_key=aa,223,down,4,input\n"
                    + "lab_station=4556\nlab_token=0123456789abcdef\nlab_aaev=0\nlab_result=ok");
            if ("lab status".equals(action)) return response("ev_result=ok\nev_ready=1\nev_soc=82\nev_parked=0\nev_gear_p=1\nev_setting=1\nev_indicator=0");
            if (action.matches("lab send (cp|google|naver|kakao) 0123456789abcdef")) return response("lab_result=sent");
            if ("lab mode 1".equals(action) || action.matches("lab (lookup|route) [0-9a-f]{32}")) return response("ev_result=ok");
            throw new AssertionError(action);
        }, 5000);
        for (String name : new String[]{"labBridge","deliveryBridge"}) {
            Field field = MainActivity.class.getDeclaredField(name);
            field.setAccessible(true); field.set(f.activity,bridge);
        }
        ClimateLayoutSpec.DisplayProfile venue = ClimateLayoutSpec.DisplayProfile.resolve(1280,720,"qx23_kr");
        check(venue.declaredDpi(240)==338 && venue.withCompactDpi(true).declaredDpi(240)==240
                && venue.screenWidthDp(240)==1280 && venue.screenHeightDp(240)==720
                && venue.withCompactDpi(false).declaredDpi(240)==338, "compact resolution comparison");
        check(ClimateLayoutSpec.DisplayProfile.resolve(1920,720,"neev_kr").withCompactDpi(true).declaredDpi(216)==216,
                "wide never uses compact override");
        check(Bridge.allowedAction("lab aa240 1") && Bridge.allowedAction("lab aa240 0")
                && !Bridge.allowedAction("lab aa240 2") && !Bridge.allowedAction("lab aa240 1 extra"),
                "compact toggle input range");
        check(Bridge.allowedAction("lab energy 1") && Bridge.allowedAction("lab energy 0")
                && !Bridge.allowedAction("lab energy 2") && !Bridge.allowedAction("lab energy 1 2"),
                "independent EV sensor control");
        check(!Bridge.allowedAction("lab hudfork 2") && Bridge.allowedAction("lab hudfork 0")
              && Bridge.allowedAction("lab mode 10") && !Bridge.allowedAction("lab mode 11") && !Bridge.allowedAction("lab mode 2") && !Bridge.allowedAction("lab mode 8") && Bridge.allowedAction("lab mode 5") && !Bridge.allowedAction("lab send cp test")
              && !Bridge.allowedAction("lab test force") && !Bridge.allowedAction("lab lookup;")
              && Bridge.allowedAction("lab aaev 1") && Bridge.allowedAction("lab cancel"),"developer command gate");
        f.tab("시나리오");
        boolean compact = f.activity.getResources().getDisplayMetrics().widthPixels != 1920;
        badge(one(f.root(), "지도 키 시험 · AA / 무선 CP"), "NEW", compact, false);
        badge(one(f.root(), "AA 순정 라디오"), "NEW", compact, false);
        badge(one(f.root(), "HUD 갈림길"), "NEW", compact, false);
        check(matching(f.root(),"시나리오 기록").isEmpty(),"retired list");
        one(f.root(),"시험 끔 · 공통 설정 사용   ▼").performClick();
        check(window().items.length == 8 && !Arrays.toString(window().items).contains("충전소"), "unknown module only allows general controls");
        for (int row=0; row<window().items.length; row++) {
            int code=Scenarios.modeAt(false,row);
            check(code != 4 && Bridge.allowedAction("lab mode " + code)
                    && window().items[row].equals(Scenarios.modeName(code)), "mode code mismatch " + row);
        }
        check(window().items[2].toString().contains("AA") && window().items[3].toString().contains("CP")
                && window().items[6].toString().contains("CP")
                && window().items[2].toString().contains("포커스") && !window().items[3].toString().contains("AA")
                && !Arrays.toString(window().items).contains("손가락")
                && window().items[7].toString().contains("무선 CP") && window().items[7].toString().contains("확대·축소")
                && Scenarios.modeAt(false,7)==10 && Scenarios.modeHint(10).contains("중앙 화면")
                && Scenarios.event("cp,223,down,2,mapin").contains("확대 요청")
                && Scenarios.event("cp,224,down,3,mapout").contains("축소 요청"), "CP zoom must not add an AA gesture");
        check(Scenarios.modeName(3).contains("하위 호환") && Scenarios.modeHint(3).contains("공통 설정")
                && Scenarios.modeName(0).contains("공통 설정"), "developer control must hand back to General");
        for (int id : new int[]{4,5,6,7,9,10})
            check(Scenarios.modeName(id).contains("미동작"), "vehicle outcome missing for test " + id);
        pick("입력 확인");
        Handler.deliverReply(); Handler.deliverReply();
        check(calls.equals(Arrays.asList("lab mode 1","lab inspect")), "mode then read back");
        check(containsText(f.root(),"223") && containsText(f.root(),"입력 확인"), "map event");
        check(!containsText(f.root(), "시작 무음") && !containsText(f.root(), "무음 길이")
                && !containsText(f.root(), "AA  ·  80ms") && !containsText(f.root(), "CarPlay  ·  80ms"),
                "retired cue selectors");
        for (String key : new String[]{"aalead","cplead"}) {
            for (String value : new String[]{"0","40","60","80","100","120","080","121","0 1","80;"})
                check(!Bridge.allowedAction("lab " + key + " " + value), "retired buffer control " + key);
        }
        check(!Bridge.allowedAction("lab radio 3"),"no unlisted radio mode");
        one(f.root(),"AA 순정 라디오");
        one(f.root(),"끔   ▼").performClick();
        pick("프리셋 이동");
        Handler.deliverReply(); Handler.deliverReply();
        one(f.root(),"프리셋 이동   ▼").performClick();
        pick("주파수 탐색");
        Handler.deliverReply(); Handler.deliverReply();
        one(f.root(),"주파수 탐색   ▼").performClick();
        pick("끔");
        Handler.deliverReply(); Handler.deliverReply();
        check(station[0]==0 && calls.contains("lab radio 1") && calls.contains("lab radio 2"),"radio trial lifecycle");
        check(Scenarios.lookup("timeout", 6).contains("순정 내비")
                && Scenarios.lookup("cancelled", 10).contains("임시 저장"), "lookup stage visibility");
        check(Scenarios.event("aa,224,down,10,unbound").contains("등록하지 않았습니다")
                && Scenarios.event("aa,223,down,11,rotate").contains("회전 전송")
                && Scenarios.event("aa,223,up,12,cancel").contains("클릭 취소"), "key dispatch is not phone acknowledgement");
        check(!containsText(f.root(),"AA 배터리") && !containsText(f.root(),"충전소")
                && !containsText(f.root(),"프리컨디셔닝")
                && !containsText(f.root(),"목적지 서비스"), "unknown module suppresses station response");
        f.tab("설정 관리");
        f.release += "\nev_module=1";
        f.refresh();
        f.tab("시나리오");
        one(f.root(),"시험 끔 · 공통 설정 사용   ▼").performClick();
        check(window().items.length == 9 && window().items[3].toString().contains("충전소"),
                "EV control choices");
        pick("입력 확인");
        Handler.deliverReply(); Handler.deliverReply();
        badge(one(f.root(), "AA 배터리 정보 공유"), "NEW", compact, false);
        badge(one(f.root(), "충전소와 목적지"), "NEW", compact, false);
        badge(one(f.root(), "배터리 프리컨디셔닝"), "NEW", compact, false);
        one(f.root(), "AA 배터리 공유 · 끔").performClick();
        check(window().message.toString().contains("배터리 정보"),"ask before sharing");
        answer(false);
        check(!calls.contains("lab energy 1"),"dismissing energy consent must not start sharing");
        one(f.root(), "AA 배터리 공유 · 끔").performClick();
        answer(true);
        Handler.deliverReply(); Handler.deliverReply();
        one(f.root(), "AA 배터리 공유 · 켬").performClick();
        Handler.deliverReply(); Handler.deliverReply();
        check(energy[0]==0 && calls.contains("lab energy 1") && calls.contains("lab energy 0"),"stop independently");
        one(f.root(),"10초 뒤 AA").performClick();
        check(!window().message.toString().contains("다시 연결")
                && window().message.toString().contains("전송하지"), "AA off offers enable only, not an unsupported send");
        answer(false);
        check(!calls.contains("lab aaev 1") && !calls.contains("lab send aa 0123456789abcdef"),
                "dismissing AA setup never sends");
        check(Scenarios.result("aa_not_open").contains("휴대전화")
                && Scenarios.result("aa_reconnect").contains("다시 연결")
                && Scenarios.result("aa_off").contains("켜고")
                && !Scenarios.result("aa_reconnect").contains("6.1")
                && Scenarios.result("aa_register").contains("등록")
                && Scenarios.result("aa_owner").contains("연결")
                && Scenarios.result("aa_classic").contains("1.6")
                && Scenarios.result("cp_session").contains("무선"), "distinct channel errors");
        TextView lookup = one(f.root(),"조회·임시 저장");
        lookup.performClick();
        check(android.content.Context.receivers == 1, "application receiver active before request");
        Handler.deliverReply(); Handler.deliverReply();
        check(android.content.Context.receivers == 0, "application receiver released on result");
        one(f.root(),"순정 목적지 불러오기").performClick();
        Handler.deliverReply(); Handler.deliverReply();
        check(android.content.Context.receivers == 0 && calls.get(calls.size()-2).matches("lab route [0-9a-f]{32}"),
                "active destination read is a separate explicit request");
        one(f.root(),"10초 뒤 무선 CP").performClick();
        check(window().items.length == 4, "choose an app before asking to send");
        pick("Apple 지도");
        check(window().message.toString().contains("EV") && window().message.toString().contains("Apple 지도")
                && window().message.toString().contains("10초") && window().message.toString().contains("18.4"),
                "show the selected station, map, platform and delay before sending");
        answer(false);
        check(!calls.contains("lab send cp 0123456789abcdef"),"dismiss never dispatches");
        check(!Bridge.allowedAction("lab send maps:// 0123456789abcdef"),"app allowlist");
        for (String[] choice : new String[][]{{"Apple 지도","cp","경로"}, {"네이버 지도","naver","검색"},
                {"카카오맵","kakao","검색"},{"Google 지도","google","경로"}}) {
            one(f.root(),"10초 뒤 무선 CP").performClick();
            pick(choice[0]);
            String prompt = window().message.toString();
            String request = "lab send "+choice[1]+" 0123456789abcdef";
            check(prompt.contains(choice[0]) && prompt.contains(choice[2]) && prompt.contains("10초")
                    && prompt.contains("EV") && !calls.contains(request), "explicit map and place prompt");
            answer(true); Handler.deliverReply(); Handler.deliverReply();
            check(calls.contains(request),"app and token only "+choice[1]);
        }
        one(f.root(),"현재 상태").performClick();
        Handler.deliverReply(); Handler.deliverReply();
        check(containsText(f.root(),"82%") && containsText(f.root(),"P 켜짐"),"battery and conditioning state");
        one(f.root(),"연동 시험").performClick(); answer(false);
        check(!calls.contains("lab test"),"no implicit EV action");
        f.tab("설정 관리");
        f.release = f.release.replace("ev_module=1","ev_module=0")
                + "\nlab_mode=4\nlab_key=cp,243,up,1,near\nlab_wait=1";
        f.refresh();
        f.tab("시나리오");
        check(!containsText(f.root(),"AA 배터리") && !containsText(f.root(),"충전소")
                && !containsText(f.root(),"프리컨디셔닝")
                && !containsText(f.root(),"목적지 서비스") && matching(f.root(),"조회·임시 저장").isEmpty() && matching(f.root(),"순정 목적지 불러오기").isEmpty(),
                "non EV hides both cards after EV");
        check(!containsText(f.root(),"near") && !containsText(f.root(),"누름 대기 중")
                && !Scenarios.result("blocked",false).contains("EV"), "EV status stays hidden");
        f.release = f.release.substring(0, f.release.indexOf("\nev_module="));
        int prior = calls.size();
        lookup.performClick();
        one(f.root(),"시험 끔 · 공통 설정 사용   ▼").performClick();
        check(window().items.length == 8, "non EV keeps general controls");
        pick("입력 확인");
        Handler.deliverReply(); Handler.deliverReply();
        check(calls.subList(prior,calls.size()).equals(Arrays.asList("lab mode 1","lab inspect")),
                "stale EV control cannot dispatch");
        one(f.root(),"HUD 단순 화살표 · 꺼짐").performClick();
        Handler.deliverReply(); Handler.deliverReply();
        one(f.root(),"HUD 단순 화살표 · 켜짐");
        check(calls.subList(calls.size()-2,calls.size()).equals(Arrays.asList("lab hudfork 1","lab inspect")),
                "HUD is independent of EV controls");
        int width = f.activity.getResources().getDisplayMetrics().widthPixels;
        f.tab("설정 관리");
        String restore = f.release;
        f.release += "\nonebin_model=qx23_kr";
        f.refresh();
        f.tab("시나리오");
        if (width == 1920) {
            check(!containsText(f.root(),"고해상도 240 DPI"), "wide control hidden");
        } else {
            one(f.root(),"고해상도 240 DPI · 끔").performClick();
            Handler.deliverReply(); Handler.deliverReply();
            one(f.root(),"고해상도 240 DPI · 켬").performClick();
            Handler.deliverReply(); Handler.deliverReply();
            check(calls.subList(calls.size()-4,calls.size()).equals(Arrays.asList("lab aa240 1","lab inspect",
                    "lab aa240 0","lab inspect")), "both compact commands require readback");
        }
        f.release = restore;
    }

    private static void badge(TextView view, String expected, boolean compact, boolean nav) {
        boolean fresh = "NEW".equals(expected);
        String label = compact ? expected.substring(0, 1) : expected;
        String cd = String.valueOf(view.getContentDescription());
        check(cd.contains(fresh ? UiText.t("새 기능", "New feature") : UiText.t("수정된 기능", "Modified feature")), "menu announcement " + cd);
        android.graphics.drawable.Drawable d = view.getCompoundDrawables()[nav && compact ? 0 : 2];
        check(d != null && d.getConstantState() != null, "KitKat change marker " + label);
        for (int i = 0; i < 2; ++i) {
            if (i == 1) d = d.getConstantState().newDrawable();
            int w = d.getIntrinsicWidth(), h = d.getIntrinsicHeight();
            check(h > 0 && w == h * (compact ? 1 : 2), "marker aspect " + label);
            d.setBounds(3, 7, 3 + w, 7 + h);
            android.graphics.Canvas c = new android.graphics.Canvas();
            d.draw(c);
            check(c.labels.equals(Arrays.asList(label)), "marker text " + c.labels);
            check(compact ? c.circles == 1 && c.rounded == 0 && c.radius == h * 0.5f
                    : c.rounded == 1 && c.circles == 0 && c.radius > 0 && c.radius < h * 0.5f,
                    "marker shape " + label);
            check(c.inks.get(0)[0] == 0xffffffff
                    && c.inks.get(0)[1] == (fresh ? 0xffc62828 : 0xff1559ba), "marker ink " + label);
        }
    }

    private static void modeControls(int width) throws Exception {
        String[] devOnly = {"S0·S1 독 · 상태바 위치", "최대 프레임레이트"};
        try (Fixture f = new Fixture(width, false, "none")) {
            f.tab("공통 설정");
            one(f.root(), "화면 테마");
            check(matching(f.root(), "복귀 시 이전 재생 상태 유지").isEmpty(), "developer music setting visible outside dev");
            f.expectCommand("길안내 집중 모드","set nav_focus on");
            boolean small = width != 1920;
            badge(f.nav("공통 설정"), "NEW", small, true);
            badge(one(f.root(), "지도 노브 · AA / 무선 CarPlay"), "NEW", small, false);
            for (String name : new String[]{"공조", "미디어 · 오디오", "화면 테마"})
                badge(one(f.root(), name), "MOD", small, false);
            check(one(f.root(), "시동 시 안내").getCompoundDrawables()[2] == null, "unchanged heading");
            check(f.nav("기록").getCompoundDrawables()[2] == null, "unchanged tab is unmarked");
            badge(f.nav("Android Auto"), "NEW", small, true);
            badge(f.nav("진단"), "NEW", small, true);
            badge(f.nav("정보"), "MOD", small, true);
            badge(f.nav("CarPlay"), "MOD", small, true);
            check(containsText(f.root(), "전원과 음량") && !containsText(f.root(), "하위 호환"), "ordinary map control");
            f.expectCommand("포커스 이동·선택","set knob_focus on");
            check(!containsText(f.root(), "계절별 공조") && !containsText(f.root(), "외기 온도에 따른 공조 배치"),
                    "retired seasonal layouts");
            one(f.root(), "외기 전환 기준 1도 증가");
            f.tab("Android Auto");
            badge(one(f.root(), "주차 중 영상 싱크"), "NEW", small, false);
            for (String name : new String[]{"계기판·HUD 차선 안내", "회전교차로 진행 방향", "공조 상태"})
                badge(one(f.root(), name), "MOD", small, false);
            check(!containsText(f.root(), "외기 전환 기준"), "threshold must only be edited in General");
            f.expectCommand("분할 화면 공조 강제 요청", "set aa_split_cc on");
            one(f.root(), "분할 화면 밀도 (DPI)");
            f.tab("공통 설정");
            check(matching(f.root(), "10초마다 주간·야간 전환").isEmpty(), "light test visible outside development mode");
            f.expectCommand("라이트", "set cp_appearance light");
            f.expectCommand("다크", "set cp_appearance dark");
            f.expectCommand("자동", "set cp_appearance auto");
            f.tab("CarPlay");
            check(matching(f.root(), "화면 테마").isEmpty(), "duplicate release selector");
            badge(one(f.root(), "연결 상태"), "MOD", small, false);
            badge(one(f.root(), "내비 안내음"), "MOD", small, false);
            check(f.nav("시나리오") == null, "release scenario tab");
            for (String label : devOnly) check(matching(f.root(), label).isEmpty(), "release exposed " + label);
            for (String label : Arrays.asList("표준 100%", "0 dB")) one(f.root(), label);
            check(matching(f.root(), "개발용").isEmpty(), "release CarPlay developer badge");
            fixedControls(f);
            for (TextView label : visibleLabels(f.root()))
                check(!label.getText().toString().contains("실시간 차량 상태"), "retired vehicle switch");
            if (width == 1920) {
                TextView editor = one(f.root(), "CarPlay 공조 요소 편집 펼치기, " + Integer.bitCount(CpClimateLayout.DEFAULT) + "개 선택");
                editor.performClick();
                for (int slot = 1; slot <= 3; slot++) check(one(f.root(), "내 프리셋 " + slot + "에 저장").isEnabled(),
                        "release preset slot " + slot);
                editor.performClick();
                f.cpView = "split";
                f.refresh();
                check(!containsText(f.root(), "CarPlay 공조 요소 편집") && containsText(f.root(), "순정 분할 화면"),
                        "split hides the saved editor while session mode is pending");
                one(f.root(), "공조는 차량에서 조절하세요");
                f.cpView = "wide";
                f.refresh();
                check(containsText(f.root(), "CarPlay 공조 요소 편집"), "full screen restores editor");
            } else {
                check(!containsText(f.root(), "CarPlay 공조 요소 편집")
                        && containsText(f.root(), "1920×720 와이드 전체 화면"), "compact has no climate editor");
            }
            for (String value : Arrays.asList(null, "", "unknown", "on", "off")) {
                f.stability = value;
                f.refresh();
                fixedControls(f);
            }
            if (width == 1920) {
                f.cpLive = "S2";
                f.refresh();
                one(f.root(), "CarPlay 공조 상태: 응답 대기 중");
                one(f.root(), "CarPlay 테마 상태: 준비 완료");
                f.themeState = "no_offer";
                f.refresh();
                one(f.root(), "CarPlay 테마 · 이번 연결에 화면 동기화 요청 없음");
                one(f.root(), "CarPlay 공조 상태: 응답 대기 중");
                f.themeState = "no_sync";
                f.refresh();
                one(f.root(), "CarPlay 테마 · 화면 동기화 미승인");
                f.themeState = "ready";
                f.cpLive = "S1";
                f.refresh();
                one(f.root(), "CarPlay 공조 상태: 응답 대기 중");
                one(f.root(), "CarPlay 테마 상태: 표준 화면");
            } else {
                f.cpView = "wide";
                f.refresh();
                check(!containsText(f.root(), "CarPlay 공조 요소 편집"), "stale wide cannot enable compact controls");
            }
            f.cpLive = "S0";
            f.refresh();
            one(f.root(), "공조는 차량에서 조절하세요");
            one(f.root(), "CarPlay 테마 상태: 표준 화면");
            f.guarded = true;
            f.refresh();
            if (width == 1920) {
                one(f.root(), "테마 보호 해제 · 다시 연결");
                f.cpView = "split";
                f.refresh();
            }
            check(matching(f.root(), "테마 보호 해제 · 다시 연결").isEmpty(), "no theme retry in stock-only view");
            one(f.root(), "CarPlay 공조 상태: 이번 시동 보호 중지");
            one(f.root(), "CarPlay 테마 상태: 이번 시동 Ultra 테마 보호 중지");
            f.tab("진단");
            check(matching(f.root(), "모듈 켜기").isEmpty() && matching(f.root(), "막대").isEmpty(),
                    "release diagnostic mutation exposed");
            f.tab("설정 관리");
            one(f.root(), "USB에서 개발 모드 켜기");
            hasBadge(f.root());

            f.dev = true;
            f.refresh();
            one(f.root(), "일반 모드로 전환");
            hasBadge(f.root());
            badge(f.nav("시나리오"), "NEW", width != 1920, true);
            if (width != 1920) check(f.nav("시나리오").getCompoundDrawables()[2] == null,
                    "don't crowd the developer label in the compact menu");
            check(f.nav("시나리오") != null && f.nav("시나리오").getText().toString().contains("개발용"),
                    "developer scenario tab badge");
            scenarioControls(f);
            f.tab("진단");
            one(f.root(), "모듈 켜기");
            one(f.root(), "막대");
            check(matching(f.root(), "개발용").size() >= 2, "missing diagnostic badges");
            f.tab("공통 설정");
            one(f.root(), "화면 테마");
            f.expectCommand("복귀 시 이전 재생 상태 유지", "set music_resume on");
            f.expectCommand("10초마다 주간·야간 전환", "light-test on");
            f.tab("CarPlay");
            f.tab("공통 설정");
            f.expectCommand("10초마다 주간·야간 전환", "light-test off");
            f.expectCommand("다크", "set cp_appearance dark");
            f.tab("CarPlay");
            check(matching(f.root(), "화면 테마").isEmpty(), "duplicate developer selector");
            for (String label : devOnly) hasBadge((View) one(f.root(), label).getParent());
            for (String label : Arrays.asList("좌측 독", "30 FPS")) one(f.root(), label);
            fixedControls(f);
            f.climate = "on";
            f.theme = "off";
            f.refresh();
            fixedControls(f);
            f.dev = false;
            f.refresh();
            fixedControls(f);
            for (String label : devOnly) check(matching(f.root(), label).isEmpty(), "developer view after release switch");
        }
    }

    private static final String SEATS = "seat.backend=usm\nseat.driver.heat=3\nseat.driver.vent=3\n"
            + "seat.driver.mode=unknown\nseat.driver.level=-1\nseat.driver.reason=no_state\nseat.driver.cp_reason=no_state\nseat.driver.age_ms=-1\n"
            + "seat.passenger.heat=2\nseat.passenger.vent=0\nseat.passenger.mode=none\n"
            + "seat.passenger.level=0\nseat.passenger.reason=ready\nseat.passenger.cp_reason=ready\nseat.passenger.age_ms=126";

    private static void climateAndBuild(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            postpone(android.app.AlertDialog.last);
            final String product = "0123456789abcdef0123456789abcdef01234567";
            final String release = "build=danpung-" + About.VERSION + "\nbuild_tier=fast-test"
                    + "\nonebin_model=cvev_kr\ncc_layout=1\nproduct_commit=" + product
                    + "\ncommit=unsafe-input\ntest_commit=" + product;
            f.release = release;
            f.refresh();
            one(f.root(), "일반 모드");
            one(f.root(), "시험판 · " + About.VERSION);
            f.tab("진단");
            one(f.root(), "시험판 · " + About.VERSION + "  ·  일반 모드  ·  상세 보기").performClick();
            String details = android.app.AlertDialog.last.message.toString();
            check(details.contains("cvev_kr") && details.contains(product.substring(0, 12))
                    && !details.contains(product) && !details.contains("unsafe-input"), "validated build IDs");
            android.app.AlertDialog.last.dismiss();
            check(matching(f.root(), "측정 시작").isEmpty(), "memory trial hidden from normal mode");
            check(Bridge.allowedAction("memory status") && Bridge.allowedAction("memory arm")
                    && Bridge.allowedAction("memory clear") && !Bridge.allowedAction("memory 1024")
                    && !Bridge.allowedAction("memory arm extra"), "memory has a closed command vocabulary");
            f.connectionData = "recording=0\nreturn_trace=2,1,1,0,5,3,1,980,990,x,x";
            one(f.root(), "연결").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "같은 휴대전화 복귀") && containsText(f.root(), "후방 카메라 사용 중 보류")
                    && containsText(f.root(), "+980 ms") && !containsText(f.root(), "return_trace"), "wireless timeline");
            f.connectionData = "recording=0\nreturn_trace=3,2,0,1,11,0,0,0,310,450,802";
            one(f.root(), "연결").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "CarPlay  ·  유선") && containsText(f.root(), "연결 종료 요청 확인")
                    && containsText(f.root(), "+802 ms") && !containsText(f.root(), "블루투스 통신"), "wired stop");
            f.connectionData = "recording=0\nreturn_trace=3,2,1,1,0,0,1,x,x,20,30";
            one(f.root(), "연결").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "이번 시동의 연결 기록이 아직 없습니다.") && !containsText(f.root(), "+802 ms"),
                    "invalid timeline never retains older proof");
            f.seatData = SEATS + "\nseat.rear_left.heat=2\nseat.rear_left.vent=0\nseat.rear_left.reason=rear_locked"
                    + "\nseat.rear_right.heat=3\nseat.rear_right.vent=0\nseat.rear_right.mode=heat\nseat.rear_right.level=2"
                    + "\nseat.rear_right.reason=ready\nseat.rear_right.cp_reason=ready\nseat.rear_right.age_ms=15"
                    + "\nseat.rear_right.source=usm\nseat.rear_right.raw=7"
                    + "\nseat.aa.buttons=-------r-----d--------\nseat.aa.first=0\nseat.aa.latest=128\nseat.aa.shown=8320\nseat.aa.seed=0"
                    + "\nseat.cp.buttons=------------b---------\nseat.cp.first=0\nseat.cp.latest=4096\nseat.cp.shown=4096";
            int begin = f.requests.size();
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "앞좌석 공조  ·  USM");
            one(f.root(), "뒷좌석 왼쪽  ·  뒷좌석 잠금");
            one(f.root(), "Android Auto 버튼별 상태 보기").performClick();
            check(containsText(f.root(), "풍향  ·  활성화 전송 미확인")
                    && containsText(f.root(), "비활성 → 활성") && containsText(f.root(), "응답 전의 초기값"),
                    "show first and recent AA permissions without inventing seed values");
            one(f.root(), "CarPlay 버튼별 상태 보기").performClick();
            check(containsText(f.root(), "뒷유리 열선  ·  차량 제어 제한") && containsText(f.root(), "미수신 → 수신")
                    && containsText(f.root(), "iPhone 화면 표시는 다를 수 있습니다."), "CP reports vehicle readings");
            one(f.root(), "뒷좌석 오른쪽  ·  차량 제어 가능").performClick();
            String card = android.app.AlertDialog.last.message.toString();
            check(card.contains("열선 2단") && card.contains("차량 상태 코드  7")
                    && card.contains("CarPlay  ·  차량 제어 가능"), "each rear card uses the correct seat");
            android.app.AlertDialog.last.dismiss();
            one(f.root(), "운전석  ·  현재 단계 미수신");
            one(f.root(), "동승석  ·  차량 제어 가능");
            one(f.root(), "열선 3단  ·  통풍 3단\n관측 상태  미확인\n응답 경과  미확인\nAA 저장 배치  스마트 시트 (18 °C)");
            one(f.root(), "열선 2단  ·  통풍 미장착\n관측 상태  꺼짐\n응답 경과  126 ms\nAA 저장 배치  스마트 시트 (18 °C)");
            theme(f, android.content.res.Configuration.UI_MODE_NIGHT_NO);
            one(f.root(), "운전석  ·  현재 단계 미수신");
            f.seatData = SEATS.replace("usm", "bcm_vr").replace("no_state", "read_only")
                    .replace("level=-1", "level=2").replace("mode=unknown", "mode=heat")
                    .replace("age_ms=-1", "age_ms=1532");
            one(f.root(), "공조").performClick();
            check(matching(f.root(), "운전석  ·  현재 단계 미수신").isEmpty(), "clear pending snapshot");
            Handler.deliverReply();
            one(f.root(), "앞좌석 공조  ·  BCM + VR");
            one(f.root(), "운전석  ·  차량 제어 제한");
            one(f.root(), "열선 3단  ·  통풍 3단\n관측 상태  열선 2단\n응답 경과  1.5초\nAA 저장 배치  스마트 시트 (18 °C)");
            String split = f.seatData.replace("driver.cp_reason=read_only", "driver.cp_reason=ready")
                    .replace("passenger.cp_reason=ready", "passenger.cp_reason=read_only");
            f.seatData = split;
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "운전석  ·  AA 제한  ·  CarPlay 가능");
            one(f.root(), "동승석  ·  AA 가능  ·  CarPlay 제한");
            f.seatData = "seat.backend=none\nseat.driver.reason=unavailable\nseat.passenger.reason=disabled";
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "운전석  ·  차량 응답 없음");
            one(f.root(), "동승석  ·  공조 제어 꺼짐");
            f.seatData = "seat.backend=usm\nseat.driver.reason=ready\nseat.driver.level=0";
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "운전석  ·  제어 가능 여부 미확인");
            f.seatData = "";
            one(f.root(), "공조").performClick();
            Handler.deliverReply();
            one(f.root(), "공조 상태를 확인하지 못했습니다. 공조를 다시 눌러 주세요.");
            f.seatData = SEATS;
            one(f.root(), "공조").performClick();
            f.tab("정보");
            Handler.deliverReply();
            f.tab("진단");
            check(matching(f.root(), "운전석  ·  현재 단계 미수신").isEmpty(), "late snapshot after leaving tab");
            check(f.requests.subList(begin, f.requests.size()).equals(
                    java.util.Collections.nCopies(7, "diag climate")), "seat diagnostics must issue only explicit reads");
            f.tab("설정 관리");
            f.dev = true;
            f.climate = "on";
            f.release = release.replace("fast-test", "official-release") + "\ncp_dock=left\ncp_fps=30";
            f.refresh();
            check(matching(f.root(), "개발 모드").size() == 2, "developer header and settings card");
            f.tab("진단");
            int beforeMeasure = f.requests.size();
            one(f.root(), "측정 시작").performClick();
            check(android.app.AlertDialog.last.message.toString().contains("다음 연결부터")
                    && f.requests.size() == beforeMeasure, "explicit consent before memory measurements");
            android.app.AlertDialog.last.dismiss();
            one(f.root(), "측정 결과").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "전용 4 → 8") && containsText(f.root(), "전면 확인 212 → 324 ms")
                    && !containsText(f.root(), "DCarPlay   RSS"), "memory report is restricted to observed libraries");
            f.tab("설정 관리");
            one(f.root(), "정식판 · " + About.VERSION);
            one(f.root(), "일반 모드로 전환").performClick();
            String changes = android.app.AlertDialog.last.message.toString();
            check(changes.contains("독 위치 → 자동") && changes.contains("최대 프레임 → 60 FPS")
                    && !changes.contains("세로 테마"), "show real changes");
            android.app.AlertDialog.last.dismiss();
            f.release = release + "\ncp_dock=auto\ncp_fps=60";
            f.theme = "on";
            f.refresh();
            one(f.root(), "일반 모드로 전환").performClick();
            check(!android.app.AlertDialog.last.message.toString().contains("CarPlay"), "exclude unchanged options");
            android.app.AlertDialog.last.dismiss();
            UiText.select("en", null);
            try {
                String report = "integrity_detail=v1\nintegrity_scope=collector\nintegrity_items=9\n"
                        + "integrity_equal=9\nintegrity_different=0\nintegrity_unknown=0\nintegrity_truncated=0";
                String raw = "status = mismatch";
                String same = IntegrityDiagnostics.describe(StatusModel.parse(report), raw);
                check(same.contains("compared files match") && same.endsWith(raw), "preserve original warning");
                String change = report.replace("equal=9", "equal=8").replace("different=0", "different=1");
                check(IntegrityDiagnostics.describe(StatusModel.parse(change), raw).contains("Visible files differ"),
                        "different current file");
                check(IntegrityDiagnostics.describe(StatusModel.parse(report.replace("equal=9", "equal=10")), raw)
                        .equals(raw), "do not summarise broken counts");
                check(IntegrityDiagnostics.describe(StatusModel.parse(report.replace("truncated=0", "truncated=1")), raw)
                        .contains("could not be compared"), "partial evidence");
                StatusModel settings = StatusModel.parse("cc_layout=4\nbuild_tier=other\ncp_theme=on\ncp_climate=off");
                check(settings.tierLabel().equals("Tier unknown"), "unknown tier is not official");
                check(!settings.leaveDeveloperQuestion().contains("theme"), "leaving developer mode never changes the fixed theme");
                android.widget.LinearLayout box = new android.widget.LinearLayout(f.activity);
                new SeatDiagnostics(StatusModel.parse(SEATS), settings).render(f.activity, box, true);
                one(box, "Driver  ·  Waiting for seat state");
                one(box, "Passenger  ·  Vehicle control available");
                one(box, "Heat 2 levels  ·  Vent Not fitted\nObserved  Off\nSample age  126 ms\nSaved AA layout  No button");
                String mixed = SEATS.replace("seat.backend=usm", "seat.backend=mixed")
                        + "\nseat.driver.source=usm\nseat.passenger.source=bcm";
                new SeatDiagnostics(StatusModel.parse(mixed), settings).render(f.activity, box, true);
                one(box, "Front seats  ·  Per-seat sources");
                one(box, "Passenger  ·  Vehicle control available");
                check(containsText(box, "Source  USM") && containsText(box, "Source  BCM + VR"),
                        "mixed service sources follow the individual seat");
                new SeatDiagnostics(StatusModel.parse(mixed.replace("source=bcm", "source=bogus")), settings)
                        .render(f.activity, box, false);
                check(matching(box, "Passenger  ·  Vehicle control available").isEmpty(), "unknown route is never ready");

                String two = mixed.replace("mode=none", "mode=heat").replace("level=0", "level=2");
                for (String wrong : new String[]{two.replace("level=2", "level=3"), two.replace("mode=heat", "mode=vent"),
                        two.replace("heat=2", "heat=9"), two.replace("vent=0", "vent=-1"), two.replace("age_ms=126", "age_ms=5001")}) {
                    new SeatDiagnostics(StatusModel.parse(wrong), settings).render(f.activity, box, true);
                    check(matching(box, "Passenger  ·  Vehicle control available").isEmpty(),
                            "out-of-range, incomplete or stale samples cannot claim control");
                }
                new SeatDiagnostics(StatusModel.parse(two.replace("age_ms=126", "age_ms=5000")), settings)
                        .render(f.activity, box, false);
                one(box, "Passenger  ·  Vehicle control available");
                check(containsText(box, "Observed  Heat 2"), "valid two-step upper limit");
                new SeatDiagnostics(StatusModel.parse(split), settings).render(f.activity, box, true);
                one(box, "Driver  ·  AA restricted  ·  CarPlay available");
                one(box, "Passenger  ·  AA available  ·  CarPlay restricted");
                new SeatDiagnostics(StatusModel.parse(SEATS.replace("seat.passenger.cp_reason=ready", "")),
                        settings).render(f.activity, box, true);
                one(box, "Passenger  ·  AA available  ·  CarPlay unknown");
                new SeatDiagnostics(StatusModel.parse(SEATS.replace("driver.cp_reason=no_state", "driver.cp_reason=ready")),
                        settings).render(f.activity, box, true);
                one(box, "Driver  ·  AA Waiting for seat state  ·  CarPlay unknown");
            } finally { UiText.select("ko", null); }
        }
    }

    private static void assertJobControls(List<TextView> controls, boolean idle, TextView refresh, String phase) {
        for (TextView control : controls)
            check(control.isEnabled() == idle, phase + " / " + control.getText() + " enabled=" + control.isEnabled());
        check(refresh.isEnabled(), phase + " / status refresh flickered");
    }

    private static void polling(int width, boolean alreadyRunning) throws Exception {
        try (Fixture f = new Fixture(width, true, alreadyRunning ? "running" : "none")) {
            f.tab("진단");
            List<TextView> conflicts = new ArrayList<>();
            conflicts.add(one(f.root(), "막대"));
            conflicts.add(one(f.root(), "변속 값 읽기 (표시 없음)"));
            conflicts.add(one(f.root(), "모듈 끄기"));
            TextView abort = one(f.root(), "시험 중단");
            f.tab("설정 관리");
            for (String label : Arrays.asList("미저장 기록 삭제", "상시 기록", "기본값 복원", "일반 모드로 전환"))
                conflicts.add(one(f.root(), label));
            f.tab("기록");
            List<TextView> saves = matching(f.root(), "USB 저장");
            check(saves.size() == 2, "header and record save controls");
            conflicts.addAll(saves);
            for (String label : Arrays.asList("시작", "종료", "미저장 삭제")) conflicts.add(one(f.root(), label));
            TextView refresh = one(f.root(), "상태 확인");
            if (!alreadyRunning) {
                assertJobControls(conflicts, true, refresh, "idle");
                one(f.root(), "종료").performClick();
                Handler.deliverReply();
                assertJobControls(conflicts, false, refresh, "job started, ui-state pending");
                Handler.deliverReply();
            }
            assertJobControls(conflicts, false, refresh, "running");
            int beforeAbort = f.requests.size();
            check(abort.isEnabled(), "immediate pattern stop disabled during job");
            f.tab("진단");
            abort.performClick();
            Handler.deliverReply();
            Handler.deliverReply();
            check(f.requests.subList(beforeAbort, f.requests.size()).equals(Arrays.asList("pattern-stop", "ui-state")),
                    "independent pattern stop");
            f.tab("기록");
            for (long delay : new long[]{150, 300, 500, 1000, 1000}) {
                check(Handler.delayed.size() == 1 && Handler.delayed.get(0).delay == delay, "poll schedule " + delay);
                Handler.delayed.remove(0).task.run();
                assertJobControls(conflicts, false, refresh, "job-status in flight " + delay);
                Handler.deliverReply();
                assertJobControls(conflicts, false, refresh, "job-status received " + delay);
                check("job-status".equals(f.requests.get(f.requests.size() - 1)), "missing poll");
            }
            f.job = "done";
            Handler.delayed.remove(0).task.run();
            Handler.deliverReply();
            if (!alreadyRunning) {
                check(refresh.isEnabled(), "job-read in flight");
                Handler.deliverReply();
                check(f.requests.contains("job-read"), "stop completion acknowledgement missing");
            }
            check(refresh.isEnabled(), "completion ui-state in flight");
            Handler.deliverReply();
            assertJobControls(conflicts, true, refresh, "completed");
            check(Handler.delayed.isEmpty(), "polling beyond completion");
        }
    }

    private static void queuedDuringRead(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            // The first read that discovers another job races a button which was enabled while idle.
            f.job = "running";
            one(f.root(), "상태 확인").performClick();
            one(f.root(), "시작").performClick();
            Handler.deliverReply();
            check(f.requests.equals(Arrays.asList("ui-state", "ui-state")), "queued recording start ran");
            check(!one(f.root(), "시작").isEnabled(), "conflicting control after discovery");

            f.tab("공통 설정");
            Handler.delayed.remove(0).task.run();
            TextView step = one(f.root(), "외기 전환 기준 1도 증가");
            check(step.isEnabled(), "draft edit during job-status");
            step.performClick();
            TextView apply = one(f.root(), "기준 적용");
            check(apply.isEnabled(), "draft Apply during job-status");
            apply.performClick();
            check(!apply.isEnabled(), "duplicate Apply while waiting");
            Handler.deliverReply(); // running job-status releases the queued batch
            Handler.deliverReply(); // batch requests fresh ui-state
            Handler.deliverReply();
            check(f.requests.equals(Arrays.asList("ui-state", "ui-state", "job-status", "set aa_seat_c 19", "ui-state")),
                    "overlapping read/write request order " + f.requests);
            one(f.root(), "외기 전환 기준  · 19 °C");
            check(step.isEnabled() && !apply.isEnabled(), "saved draft state");
            check(Handler.delayed.size() == 1, "lost polling after Apply");
        }
    }

    private static void probeCard(int width) throws Exception {
        String title = "CarPlay 협상 확인", refresh = "협상 정보 새로고침";
        String mixed = "v1;7;1;2;15;15;292;110;2;0;1;1;1;1;1;12";
        String tied = "v1;8;0;0;1;0;0;0;1;1;2;0;1;0;2;22";
        try (Fixture f = new Fixture(width, false, "none")) {
            f.tab("CarPlay");
            f.cpProbe = mixed;
            f.climate = f.theme = "on";
            f.refresh();
            check(matching(f.root(), title).isEmpty(), "release must not display probe data");
            f.dev = true;
            f.cpProbe = "off";
            f.refresh();
            hasBadge((View) one(f.root(), title).getParent());
            one(f.root(), "수동 기록이 꺼져 있습니다.");
            f.cpProbe = "waiting";
            f.refresh();
            one(f.root(), "기록 중 · CarPlay 연결 대기");
            int before = f.requests.size();
            f.cpProbe = mixed;
            one(f.root(), refresh).performClick();
            Handler.deliverReply();
            check(f.requests.subList(before, f.requests.size()).equals(Arrays.asList("ui-state")),
                    "probe only requests one ui-state");
            check(Handler.delayed.isEmpty(), "probe must not poll");
            String text = "요청 S2 · 연결 7 · 관측 S2\n제안 15 / 활성 15 · 292×110 mm · 독 왼쪽 · 경로 응답 · 회전 상태 관측"
                    + "\n원본 st=1 수신 1개 · st=2 누적 1개\n차로 1묶음 · 최근 1·2";
            TextView probe = one(f.root(), text);
            one(f.root(), "st는 원본 차로 등급입니다. 0 제외 · 1 가능 · 2 추천. 이번 경로에서 받은 차로 수를 누적합니다. 최근 차로는 수신 순서로 표시합니다.");
            check(probe.getLayoutParams().width == ViewGroup.LayoutParams.MATCH_PARENT
                    && probe.getLayoutParams().height == ViewGroup.LayoutParams.WRAP_CONTENT
                    && probe.getMaxLines() == Integer.MAX_VALUE && probe.getEllipsize() == null,
                    "probe must wrap at width " + width + " without truncating lane status");
            f.cpProbe = tied;
            f.refresh();
            one(f.root(), "요청 S2 · 연결 8 종료 · 관측 S0 · 첫 협상 공조 보호"
                    + "\n제안 1 / 활성 0 · 크기 미확인 · 독 하단 · 경로 종료 · 회전 상태 미관측"
                    + "\n원본 st=1 미관측 · st=2 누적 2개\n차로 1묶음 · 최근 2·2 (추천 2개)");
            f.cpProbe = "v1;9;1;-1;-1;-1;0;0;0;0;0;0;0;0;0;-";
            f.refresh();
            one(f.root(), "요청 S2 · 연결 9 · 관측 미확인\n제안 미확인 / 활성 미확인 · 크기 미확인 · 독 미확인"
                    + " · 경로 대기 · 회전 상태 미관측\n차로 미수신 · 판정 보류");
            // DCore snapshot vectors. Guard, incoming item 2 and lane rank are independent.
            String dev = "dev_mode=1\ncp_climate=on\ncp_theme=on\ncp_probe=";
            String first = StatusModel.parse(dev + "v1;1;1;0;7;4;0;0;0;1;0;0;0;0;0;-").cpProbeSummary();
            check(first.contains("관측 S0 · 첫 협상 공조 보호") && first.contains("제안 7 / 활성 4")
                    && first.contains("차로 미수신") && !first.contains("st=1"), "no lane sample means no verdict");
            String noRanks = StatusModel.parse(dev + "v1;2;1;2;15;15;292;110;1;0;1;1;1;0;2;22").cpProbeSummary();
            check(noRanks.contains("회전 상태 관측") && noRanks.contains("원본 st=1 미관측")
                    && noRanks.contains("2·2 (추천 2개)"), "maneuver observation is not a rank verdict");
            String ranked = StatusModel.parse(dev + "v1;2;0;2;15;15;292;110;1;0;1;0;1;1;1;12").cpProbeSummary();
            check(ranked.contains("연결 2 종료") && ranked.contains("회전 상태 미관측")
                    && ranked.contains("원본 st=1 수신 1개 · st=2 누적 1개\n차로 1묶음 · 최근 1·2"), "ended session retains ranks");
            String full = StatusModel.parse(dev + "v1;9999;1;1;5;5;9999;9999;2;0;1;0;9999;79992;0;11111111").cpProbeSummary();
            check(full.contains("관측 S1") && full.contains("원본 st=1 수신 79992개 · st=2 누적 0개")
                    && full.endsWith("최근 1·1·1·1·1·1·1·1"), "maximum counters");
            String previous = StatusModel.parse(dev + "v1;2;1;2;15;15;292;110;1;0;1;0;2;1;3;022").cpProbeSummary();
            check(previous.contains("원본 st=1 수신 1개 · st=2 누적 3개") && previous.contains("0·2·2 (추천 2개)"),
                    "preserve previous good rank and a leading excluded lane");
            String excluded = StatusModel.parse(dev + "v1;2;1;2;15;15;292;110;1;0;1;1;1;0;0;00").cpProbeSummary();
            check(excluded.endsWith("원본 st=1 미관측 · st=2 누적 0개\n차로 1묶음 · 최근 0·0"),
                    "an excluded-only set was received");
            for (String bad : Arrays.asList(null, "", "unsupported", "v1;7;1", mixed + ";",
                    "v1;1;1;2;1;15;0;0;0;0;0;0;0;0;0;-",
                    "v1;1;1;2;15;15;0;0;0;0;0;0;9999;79993;0;11111111",
                    "v1;1;1;2;15;15;0;0;0;0;0;0;1;1;1;00",
                    mixed.replace("v1;", "v2;"), mixed.replace(";7;", ";0;"), mixed.replace(";7;", ";+7;"),
                    mixed.replace(";15;", ";16;"), mixed.replace(";292;", ";10000;"),
                    mixed.replace(";110;", ";-1;"), mixed.replace(";12", ";13"),
                    mixed.replace(";12", ";000000012"), mixed.replace(";12", ";22"),
                    mixed.replace(";12", ";-"), mixed.replace(";12", ";11"), tied.replace(";22", ";12"),
                    "v1;1;1;0;0;0;0;0;0;0;0;0;0;0;0;0",
                    "v1;1;1;0;0;0;0;0;0;0;0;0;0;1;0;-")) {
                f.cpProbe = bad;
                f.refresh();
                check(matching(f.root(), title).isEmpty() && matching(f.root(), refresh).isEmpty(),
                        "malformed or absent observation must clear the card");
            }
            f.cpProbe = mixed;
            f.refresh();
            one(f.root(), text);
            f.dev = false;
            f.refresh();
            check(matching(f.root(), title).isEmpty() && matching(f.root(), text).isEmpty(),
                    "stale developer observations after release switch");
        }
    }

    private static final String PREVIEW = "\nnav_focus=on\naa_split_cc=off\naa_stock_lanes=estimate\narrival_hold=on\nnav_filter=on\nnav_slot=2"
            + "\nnav_preview=1,8,40,1000,100,1500,12000,1,30,1,-120,80,0";

    private static GuidanceDiagram illustration(View root) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof GuidanceDiagram) return (GuidanceDiagram) root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); ++i) {
                GuidanceDiagram v = illustration(group.getChildAt(i));
                if (v != null) return v;
            }
        }
        return null;
    }

    /** Climate and focus drawings. No page shows them now, so the test opens them itself. */
    private static GuidanceExamples samples(Fixture f) {
        return new GuidanceExamples(f.activity, null, 138,
                new int[]{GuidanceDiagram.SMART, GuidanceDiagram.FOCUS, GuidanceDiagram.SPLIT});
    }

    private static void diagram(View root, String text) {
        GuidanceDiagram view = illustration(root);
        check(view != null && view.getContentDescription().length() > 0, "missing accessible example");
        for (int width : new int[]{268, 310, 420, 580, 1200, 1620}) {
            int height = width < 400 ? 114 : 144;
            view.layoutSize(width, height);
            android.graphics.Canvas canvas = new android.graphics.Canvas();
            view.renderTo(canvas);
            check(canvas.drawOps >= 10 && canvas.labels.contains(text), "example " + text + " " + canvas.labels);
        }
    }

    private static void tunnelControls(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            f.tab("공통 설정");
            f.release += PREVIEW + "\ntunnel_guide=off\ntunnel_max_s=120\ntunnel_exit_s=5";
            f.refresh();
            one(f.root(), "안내 보정 (알고리즘 기반)");
            one(f.root(), "커스텀 필터 · Android Auto 전용");
            one(f.root(), "길안내 필터 및 프리셋");
            check(matching(f.root(), "120 s").isEmpty(), "hide disabled tunnel settings");
            f.expectCommand("차속으로 남은 거리 보정", "set tunnel_guide on");
            f.release = f.release.replace("tunnel_guide=off", "tunnel_guide=on");
            f.refresh();
            for (String option : new String[]{"이동 시간 한도", "출구 후 거리 확인", "120 s", "180 s"})
                check(matching(f.root(), option).isEmpty(), "no tunnel timer " + option);
            f.expectCommand("차속으로 남은 거리 보정", "set tunnel_guide off");
            f.tab("Android Auto");
            check(matching(f.root(), "차속으로 남은 거리 보정").isEmpty(), "common only");
            check(matching(f.root(), "길안내 필터 및 프리셋").isEmpty(), "one entry in General");
            one(f.root(), "추천 추정");
            diagram(f.root(), "우회전 39 m");
        }
    }

    private static void theme(Fixture f, int mode) {
        android.content.res.Configuration config = f.activity.getResources().getConfiguration();
        config.uiMode = mode;
        f.activity.onConfigurationChanged(config);
    }

    private static void appearanceAndExamples(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            int dark = DanpungColors.BG;
            check(!DanpungColors.light, "unknown boot mode must keep the old night palette");
            android.app.AlertDialog first = android.app.AlertDialog.last;
            check(first != null && first.isShowing(), "notice at launch");
            check(illustration(first.content) == null, "no example of an older release in the notice");
            GuidanceExamples samples = samples(f);
            one(samples, "길안내 집중").performClick();
            GuidanceDiagram waiting = illustration(samples);
            check(waiting.getContentDescription().toString().contains("설정을 확인"), "no made-up setting before read");
            f.release += PREVIEW + "\ntunnel_guide=on\ncp_appearance=dark";
            f.refresh();
            samples.update(f.activity.previewStatus());
            diagram(samples, "길안내 유지");
            int before = f.requests.size();
            theme(f, android.content.res.Configuration.UI_MODE_NIGHT_NO | 3);
            android.app.AlertDialog light = android.app.AlertDialog.last;
            check(DanpungColors.light && DanpungColors.BG != dark && !first.isShowing()
                    && light != first && light.isShowing(), "daytime rebuilds visible notice");
            check(f.activity.selectedTheme == android.R.style.Theme_Holo_Light_NoActionBar_Fullscreen, "day theme");
            samples = samples(f);
            one(samples, "길안내 집중").performClick();
            diagram(samples, "직접 넘김");
            diagram(samples, "길안내 유지");
            one(samples, "스마트 버튼").performClick();
            diagram(samples, "MAX A/C");
            theme(f, 0);
            check(DanpungColors.light && light.isShowing(), "undefined uiMode keeps current appearance");
            postpone(light);
            check(f.requests.size() == before && f.activity.prefs.getString("ack/app", "").isEmpty(),
                    "display change neither writes nor acknowledges");
            f.tab("Android Auto");
            diagram(f.root(), "회전할 차선");
            f.release = f.release.replace("aa_stock_lanes=estimate", "aa_stock_lanes=off");
            f.refresh();
            diagram(f.root(), "차선 표시 끔");
            f.release = f.release.replace("aa_stock_lanes=off", "aa_stock_lanes=on");
            f.refresh();
            diagram(f.root(), "순정 차선 · 30 m");
            f.release = f.release.replace("aa_stock_lanes=on", "aa_stock_lanes=estimate")
                    .replace(",-120,80,0", ",-120,8,0");
            f.refresh();
            diagram(f.root(), "순정 차선 · 30 m");
            check(illustration(f.root()).getContentDescription().toString().contains("9m"), "custom 8 m bound");
            f.release = f.release.replace(",-120,8,0", ",-120,9,0");
            f.refresh();
            diagram(f.root(), "회전할 차선");
            f.release = f.release.replace("nav_filter=on", "nav_filter=off");
            f.refresh();
            diagram(f.root(), "회전할 차선");
            f.tab("공통 설정");
            one(f.root(), "도착 안내").performClick();
            diagram(f.root(), "도착");
            f.release = f.release.replace("arrival_hold=on", "arrival_hold=off");
            f.refresh();
            diagram(f.root(), "안내 해제");
            check(illustration(f.root()).getContentDescription().toString().startsWith("꺼짐"), "arrival off");
            f.release = f.release.replace("tunnel_guide=on", "tunnel_guide=off").replace("cp_appearance=dark", "cp_appearance=light");
            f.refresh();
            diagram(f.root(), "150 m");
            before = f.requests.size();
            theme(f, android.content.res.Configuration.UI_MODE_NIGHT_YES | 3);
            check(!DanpungColors.light && DanpungColors.BG == dark
                    && f.activity.selectedTheme == android.R.style.Theme_Holo_NoActionBar_Fullscreen,
                    "vehicle night mode independent of phone appearance");
            diagram(f.root(), "150 m");
            check(f.requests.size() == before, "redraw must not reissue vehicle commands");
            f.release = f.release.replace("tunnel_guide=off", "tunnel_guide=on");
            f.refresh();
            diagram(f.root(), "350 m");
            check(illustration(f.root()).getContentDescription().toString().startsWith("켜짐"), "tunnel on");
        }
    }

    private static void postpone(android.app.AlertDialog notice) {
        check(matching(notice.content, "×").isEmpty() && matching(notice.content, UiText.t("나중에 보기", "Show later")).isEmpty(),
                "no duplicate close affordance");
        TextView later = one(notice.content, UiText.t("닫기", "Close"));
        TextView save = one(notice.content, UiText.t("다시 열지 않기", "Don’t show again"));
        check(later.isFocused() && !save.isFocused(), "default action must be reversible");
        ViewGroup actions = (ViewGroup) later.getParent();
        check(actions.getChildCount() == 2 && actions.getChildAt(0) == save
                && actions.getChildAt(1) == later, "permanent choice left, primary dismissal right");
        android.graphics.drawable.StateListDrawable bg =
                (android.graphics.drawable.StateListDrawable) later.getBackground();
        android.graphics.drawable.GradientDrawable normal =
                (android.graphics.drawable.GradientDrawable) bg.drawables.get(bg.drawables.size() - 1);
        check(normal.fillColor == DanpungColors.AMBER && later.getCurrentTextColor() == DanpungColors.BG,
                "highlight only the temporary action");
        check(save.getCurrentTextColor() == DanpungColors.TEXT_SOFT, "quiet permanent action");
        later.performClick();
        check(!notice.isShowing(), "postponement closes this window");
    }

    private static List<String> releaseComparison(View root, int width) {
        List<String> copy = new ArrayList<>();
        boolean notes = false;
        for (TextView v : visibleLabels(root)) {
            String label = v.getText().toString();
            check(!label.contains("이전 업데이트") && !label.contains("Previous update")
                    && !label.matches("(?s).*1\\.0\\.[0-9]+-r[0-9].*"), "no trial history in a release comparison");
            if (label.equals(UiText.t("설치 전 확인", "Before you install"))) notes = true;
            if (notes && !(v instanceof Button)) copy.add(label);
        }
        one(root, UiText.t("새 기능과 수정 사항", "What’s new and fixed") + "  ·  1.0.4 → 1.0.5");
        check(copy.size() == 28, "backup first, then two headings and twelve changes with descriptions " + copy.size());
        check(copy.get(2).equals(UiText.t("새 기능", "New features"))
                && copy.get(13).equals(UiText.t("수정 사항", "Changes and fixes")), "separate new and modified items");
        String backup = copy.get(1);
        check(backup.contains("NEMESIS 1.17.4")
                && backup.contains(UiText.t("USB와 앱 설치 모두", "USB and in-app installation both"))
                && backup.contains(UiText.t("기록 → USB 저장", "Logs → Save to USB"))
                && backup.contains(UiText.t("주차한 상태", "stay parked"))
                && backup.indexOf("USB") < backup.indexOf(UiText.t("정보 → 업데이트", "About → Update")),
                "backup and compatibility advice precede this release’s changes");
        check(one(root, copy.get(0)).getCompoundDrawables()[2] == null, "existing installation procedure is not new");
        boolean compact = width != 1920;
        badge(one(root, UiText.t("지도 노브로 포커스 이동·선택", "Map knob navigation")), "NEW", compact, false);
        badge(one(root, UiText.t("Android Auto 주차 중 영상 싱크", "Parked video sync in Android Auto")), "NEW", compact, false);
        badge(one(root, UiText.t("안내·경보 첫 소리 보정", "Navigation prompts and alerts")), "NEW", compact, false);
        badge(one(root, UiText.t("다른 패키지 정비 안내", "Other packages")), "NEW", compact, false);
        badge(one(root, UiText.t("메뉴의 변경 표시", "Menu badges")), "NEW", compact, false);
        badge(one(root, UiText.t("화면 테마", "Display theme")), "MOD", compact, false);
        badge(one(root, UiText.t("CarPlay 내비 안내음", "CarPlay navigation audio")), "MOD", compact, false);
        badge(one(root, UiText.t("Android Auto 공조 버튼 배치", "Android Auto climate controls")), "MOD", compact, false);
        badge(one(root, UiText.t("계기판 추천 차선", "Recommended lanes in the cluster")), "MOD", compact, false);
        badge(one(root, UiText.t("니로 회전교차로 출구", "Roundabout exits on Niro")), "MOD", compact, false);
        badge(one(root, UiText.t("무선 연결과 기기 전환", "Wireless connections and switching phones")), "MOD", compact, false);
        badge(one(root, UiText.t("설치 파일 확인", "Installed file checks")), "MOD", compact, false);
        for (String old : new String[]{UiText.t("앱에서 업데이트", "Update in the app"),
                UiText.t("빨라진 공조 반응", "Faster climate response"), UiText.t("CarPlay 음악 음량", "CarPlay music volume"),
                UiText.t("CarPlay 첫 연결", "First CarPlay connection"), UiText.t("회전 안내 거리", "Turn distance"),
                UiText.t("추천 차선", "Recommended lane"), UiText.t("단속 카메라 막대", "Camera distance bar"),
                UiText.t("연결 끊김과 오류 알림", "Lost connection and error notices")})
            check(!copy.contains(old), "do not repeat the preceding release's notes " + old);
        for (String said : new String[]{UiText.t("휴대전화의 동기화 요청", "the phone requests sync"),
                UiText.t("한 프레임에 최대 100ms", "up to 100 ms per frame"),
                UiText.t("짧은 버퍼", "a short buffer"),
                UiText.t("추천 색이 잠시 사라질 수", "highlight may disappear briefly"),
                UiText.t("이미 저장된 정상 값을 유지", "preserves a valid first reading"),
                UiText.t("마지막 값이 이 차량에 저장", "last guidance volume for this car"),
                UiText.t("한 쌍으로 이동", "move together"), "CarPlayUtils"})
            check(copy.toString().contains(said), "the notes say " + said);
        for (String internal : new String[]{UiText.t("개발용", "eveloper"), "audio-timeline", "aaenergy", "hudfork"})
            check(!copy.toString().contains(internal), "internal topic in the owner's notes " + internal);
        return copy;
    }

    /**
     * KitKat의 가로 줄은 높이를 채우지 않는 자식이 하나라도 있으면 채우는 자식을 빼고 줄 높이를 정한다.
     * 홀수째 항목 옆의 빈 칸이 1픽셀이면 그 항목의 높이가 0이 되어 보이지도 눌리지도 않는다.
     */
    private static int filledRows(View view, String at) {
        if (!(view instanceof ViewGroup)) return 0;
        ViewGroup group = (ViewGroup) view;
        int rows = 0;
        boolean fills = false;
        View low = null;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            rows += filledRows(child, at);
            if (child.getLayoutParams() == null || child.getLayoutParams().width != 0) continue;
            fills |= child.getLayoutParams().height == ViewGroup.LayoutParams.MATCH_PARENT;
            if (child.getClass() == View.class && child.getLayoutParams().height >= 0) low = child;
        }
        check(!fills || low == null, at + ": a filler of " + (low == null ? 0 : low.getLayoutParams().height) + " px hides the item beside it");
        return rows + (fills ? 1 : 0);
    }

    /** 스무 건이 찬 뒤에는 끊김 기록을 오류보다 먼저 내주므로, 교체하는 것이 가장 오래된 기록이라고 하지 않는다. */
    private static void fullStoreNote(int width) throws Exception {
        for (String language : new String[] {"ko", "en"}) {
            UiText.select(language, null);
            Online site = new Online(About.VERSION);
            site.type = -1;
            site.language = language;
            try (Fixture f = new Fixture(width, false, "none", site)) {
                badge(f.nav(UiText.label("공통 설정")), "NEW", width != 1920, true);
                badge(f.nav("CarPlay"), "MOD", width != 1920, true);
                f.tab(UiText.label("공통 설정"));
                badge(one(f.root(), UiText.t("안내·경보 첫 소리 보정", "Navigation prompts and alerts")),
                        "NEW", width != 1920, false);
                one(f.root(), WhatsNew.guidanceNote());
                String cue = WhatsNew.guidanceNote();
                check(cue.contains(UiText.t("짧은 버퍼", "a short buffer"))
                        && !cue.matches(".*[0-9].*"), "describe the fixed buffer without a duration");
                if (width == 1920) {
                    String original = f.release;
                    String general = UiText.label("공통 설정");
                    f.release = original + "\nar_dist_m=1000\nar_speed=off\nmedia_auto_popup=off";
                    f.refresh();
                    check(f.nav(general).getText().toString().endsWith(
                            UiText.t("1000m · 팝업 끔", "1000m · Popup Off")), "full distance and popup state");
                    f.release = original + "\nar_speed=on\nmedia_auto_popup=on";
                    f.refresh();
                    check(f.nav(general).getText().toString().endsWith(
                            UiText.t("속도별 · 팝업 켬", "Speed · Popup On")), "speed and popup state");
                    f.release = original;
                    f.refresh();
                }
                f.tab(UiText.label("설정 관리"));
                said(f, "최대 20건 보관합니다. 21번째부터 이전 기록 하나를 교체합니다.", "Up to 20 are kept. After that, each new one replaces an earlier one.");
            }
        }
        UiText.select("ko", null);
    }

    private static void oddRows(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            f.release += "\ncc_layout=1";
            f.refresh();
            f.tab("Android Auto");
            for (TextView label : visibleLabels(f.root())) if (label.getText().toString().contains("공조 레일 배치 · 미리보기 편집")) label.performClick();
            check(containsText(f.root(), "미배치 위젯 보관함 (7개)") && new About().CREDITS.length % 2 == 1, "odd numbers");
            check(filledRows(f.root(), "width " + width) > 2, "rows that fill their height");
        }
    }

    private static void newFeatures(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            check(WhatsNew.newer(About.VERSION + "/" + About.VERSION_CODE, "1.0.4-r6/87"), "upgrade from last official");
            check(WhatsNew.newer(About.VERSION + "/" + About.VERSION_CODE, "1.0.5-r9/97"), "the corrected notes follow the first r9 APK");
            check(WhatsNew.newer(About.VERSION + "/" + About.VERSION_CODE, "1.0.5-r9/98"), "offer revised notes after the r9 trial");
            check(WhatsNew.newer("1.0.1-r10/70", "1.0.1-r9/69"), "numeric revision");
            check(WhatsNew.newer("1.10.0-r0/70", "1.9.99-r8/69"), "numeric release");
            check(!WhatsNew.newer("1.0.1-r6/66", "1.0.1-r7/67"), "no downgrade");
            check(!WhatsNew.newer("1.0.1-r6/66", "1.0.1-r6/66"), "same acknowledgement");
            check(WhatsNew.newer("1.0.1-r6/66", "broken"), "malformed acknowledgement");
            android.app.AlertDialog initial = android.app.AlertDialog.last;
            check(initial != null && initial.isShowing(), "APK notice even when the running service is older");
            postpone(initial);
            check(f.activity.prefs.getString("ack/app", "").isEmpty(), "close must not persist");
            android.app.AlertDialog.last = null;
            String version = "build=danpung-" + About.VERSION + PREVIEW + "\ntunnel_guide=on";
            f.activity.onNewIntent(null);
            f.release = version + "\nbuild_tier=fast-test\nlp_safe=on";
            f.refresh();
            check(android.app.AlertDialog.last == null, "safety mode priority");
            f.release = version;
            f.refresh();
            check(android.app.AlertDialog.last.isShowing(), "missing tier cannot block the APK notice");
            postpone(android.app.AlertDialog.last);
            f.activity.onNewIntent(null);
            f.kind = "check";
            f.release = version + "\nbuild_tier=fast-test\njob_unread=1";
            f.refresh();
            f.release = version + "\nbuild_tier=fast-test";
            android.app.AlertDialog trial = android.app.AlertDialog.last;
            check(trial != null && trial.isShowing() && !trial.outside, "first trial notice");
            List<String> complete = releaseComparison(trial.content, width);
            GuidanceExamples samples = samples(f);
            diagram(samples, "핸들 열선");
            diagram(samples, "MAX A/C");
            int calls = f.requests.size();
            one(samples, "순정 분할").performClick();
            for (String text : new String[]{"Android Auto", "CarPlay", "1280 px", "640 px"})
                diagram(samples, text);
            one(samples, "길안내 집중").performClick();
            samples.update(StatusModel.parse(version + "\nbuild_tier=fast-test\nmedia_auto_popup=on\nnav_focus=on"));
            diagram(samples, "길안내 유지");
            samples.update(StatusModel.parse(version + "\nbuild_tier=fast-test\nmedia_auto_popup=off"));
            diagram(samples, "팝업 꺼짐");
            one(samples, "스마트 버튼").performClick();
            for (int seat : new int[]{26, 18}) {
                samples.update(StatusModel.parse(version + "\nbuild_tier=fast-test\naa_seat_c=" + seat));
                diagram(samples, "≥ " + seat + " °C");
                diagram(samples, seat == 26 ? "< 26 °C" : "MAX A/C");
            }
            check(f.requests.size() == calls, "examples send no commands");
            check(matching(trial.content, "교차로 추천 차선").isEmpty(), "no stale release notes");
            postpone(trial);
            check(f.activity.prefs.getString("ack/test", "").isEmpty()
                    && f.activity.prefs.getString("ack/app", "").isEmpty(), "postponement cannot confirm");
            f.refresh();
            check(!trial.isShowing() && android.app.AlertDialog.last == trial, "no duplicate during launch");
            f.activity.onPause();
            f.activity.onResume();
            Handler.deliverReply();
            check(android.app.AlertDialog.last.isShowing(), "unconfirmed notice returns on resume");
            postpone(android.app.AlertDialog.last);
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing(), "new explicit launch");
            f.activity.prefs.failCommit = true;
            one(trial.content, "다시 열지 않기").performClick();
            check(trial.isShowing(), "failed commit retains notice");
            f.activity.prefs.failCommit = false;
            one(trial.content, "저장 실패 · 다시 시도").performClick();
            check(!trial.isShowing(), "trial acknowledged");
            check(f.activity.prefs.getString("ack/test", "").equals(About.VERSION + "/" + About.VERSION_CODE),
                    "only explicit confirmation saves this APK");
            f.activity.onNewIntent(null);
            f.refresh();
            check(android.app.AlertDialog.last == trial, "trial acknowledgement persisted");
            f.activity.prefs.edit().putString("ack/test", NEXT + "/" + (About.VERSION_CODE + 1)).commit();
            f.activity.onNewIntent(null);
            f.refresh();
            check(!trial.isShowing() && android.app.AlertDialog.last == trial, "older test build stays acknowledged");
            f.activity.prefs.edit().putString("ack/test", "1.0.1-r6/66")
                    .putString("seen/test/1.0.1-r6", "1").commit();
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing() && matching(trial.content, "설치 전 확인").size() == 1,
                    "earlier acknowledgement still gets the full 1.0.4 to 1.0.5 comparison");
            check(complete.equals(releaseComparison(trial.content, width)), "full comparison after r6");
            postpone(trial);
            check(f.activity.prefs.getString("ack/test", "").equals("1.0.1-r6/66"),
                    "previous version must survive postponement");
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing(), "new release still pending");
            one(trial.content, "다시 열지 않기").performClick();
            f.activity.prefs.edit().putString("ack/test", "1.0.1-r4/64").commit();
            f.activity.onNewIntent(null);
            f.refresh();
            trial = android.app.AlertDialog.last;
            check(trial.isShowing(), "a new test version opens even with the whole catalog marked as read");
            check(complete.equals(releaseComparison(trial.content, width)), "full comparison after r4");
            one(trial.content, "다시 열지 않기").performClick();
            f.activity.prefs.edit().putString("ack/official", "1.0.1-r7/67").commit();
            f.release = version + "\nbuild_tier=official-release\ndev_mode=1";
            f.activity.onNewIntent(null);
            f.refresh();
            android.app.AlertDialog official = android.app.AlertDialog.last;
            check(official != trial && official.isShowing(), "release independent of test acknowledgement");
            check(complete.equals(releaseComparison(official.content, width)), "full comparison after 1.0.1");
            one(official.content, "다시 열지 않기").performClick();
            f.tab("정보");
            one(f.root(), "새 기능 확인 버전  ·  " + About.VERSION);
            one(f.root(), "새 기능과 수정 사항").performClick();
            check(android.app.AlertDialog.last.isShowing(), "manual release notice");
            check(complete.equals(releaseComparison(android.app.AlertDialog.last.content, width)), "full manual comparison");
            check(matching(android.app.AlertDialog.last.content, "다시 열지 않기").isEmpty(), "already saved");
            one(android.app.AlertDialog.last.content, "닫기").performClick();
            check(WhatsNew.RELEASE_RANGE.endsWith(About.VERSION.split("-r")[0]), "comparison covers this release");
        }
    }

    private static void delayedNotice(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            postpone(android.app.AlertDialog.last);
            f.activity.onPause();
            f.release = "build=danpung-" + About.VERSION + "\nbuild_tier=fast-test";
            f.activity.onResume();
            check(Handler.delayed.size() == 1 && Handler.delayed.get(0).delay == 1800, "APK fallback scheduled");
            Handler.delayed.remove(0).task.run();
            android.app.AlertDialog notice = android.app.AlertDialog.last;
            check(notice.isShowing(), "can show without a daemon reply");
            one(notice.content, "다시 열지 않기").performClick();
            check(f.activity.prefs.getString("ack/app", "").equals(About.VERSION + "/" + About.VERSION_CODE),
                    "APK-only acknowledgement saved");
            Handler.deliverReply();
            f.activity.onNewIntent(null);
            f.refresh();
            check(!notice.isShowing() && android.app.AlertDialog.last == notice, "do not ask twice after reconnect");
        }
    }

    private static View routeView() {
        android.app.AlertDialog dialog = android.app.AlertDialog.last;
        check(dialog != null && dialog.isShowing() && dialog.content instanceof android.widget.ScrollView,
                "preset body must scroll");
        if (day) look(dialog.frame);
        return dialog.content;
    }

    private static void pressRoute(String ko, String en, int replies) throws Exception {
        one(routeView(), UiText.t(ko, en)).performClick();
        for (int i = 0; i < replies; ++i) Handler.deliverReply();
    }

    private static void guidance(int width, boolean english) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            UiText.select(english ? "en" : "ko", null);
            WhatsNew preview = new WhatsNew(f.activity);
            preview.show(StatusModel.parse(""), true, 360);
            releaseComparison(android.app.AlertDialog.last.content, width);
            postpone(android.app.AlertDialog.last);
            check(f.activity.prefs.getString("ack/app", "").isEmpty(), "manual postponement is local");
            final String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
            final String basic = "1,8,40,1000,100,1500,12000,1,30,1,-120,80,0";
            final String turn = "1,8,40,1000,100,2500,12000,2,600,1,-120,80,1";
            final String original = RoutePreset.encode("Built-in 2");
            final String label = "Test #1 \"길\"";
            final String mine = RoutePreset.encode(label);
            final String row = "2 1 " + sha + " " + original + " " + basic + "\n";
            final String user = "3 1 " + sha + " " + mine + " " + basic + "\n";
            final String menu = "nav=1\nactive " + row + "row 1 1 " + sha + " 31 " + turn
                    + "\nrow " + row + "row " + user + "end=ok\n";
            final List<String> commands = new ArrayList<>();
            RouteEditor editor = new RouteEditor(f.activity, new Bridge(action -> {
                commands.add(action);
                if ("nav-list".equals(action)) return response(menu);
                if ("nav-edit".equals(action)) return response("nav=1\nparked\nend=ok\n");
                if ("nav-scan".equals(action)) return response("nav=1\ndevice " + sha + "\nusb 1 "
                        + sha + " " + mine + " " + basic + "\ninvalid 2 62 gap.max_s\nend=ok\n");
                if (action.startsWith("nav-save ") || action.startsWith("nav-import "))
                    return response("nav=1\nsaved " + user + "end=ok\n");
                if (action.startsWith("nav-export ")) return response("nav=1\nexported route-02-01.toml\nend=ok\n");
                if (action.startsWith("nav-set ")) return response("nav=1\nactive " + row + "end=ok\n");
                if ("nav-off".equals(action)) return response("nav=1\noff\nend=ok\n");
                throw new AssertionError(action);
            }, 5000));
            check("off".equals(MainActivity.startupResult("off").toLowerCase(java.util.Locale.ROOT)) == english,
                    "localized startup outcome");
            editor.open(true);
            Handler.deliverReply();
            check(editor.showing(), "guidance menu");
            pressRoute("기본 프리셋 1 · 회전 우선", "Preset 1 · Turn priority", 0);
            diagram(routeView(), "677 m");
            pressRoute("수신 중단", "Signal gap", 0);
            diagram(routeView(), UiText.t("45초 뒤", "45 s later"));
            pressRoute("갈림길", "Forks", 0);
            diagram(routeView(), UiText.t("비스듬히", "Diagonal"));
            editor.redraw();
            diagram(routeView(), UiText.t("비스듬히", "Diagonal"));
            check(matching(routeView(), "TOML").isEmpty(), "raw view collapsed");
            pressRoute("세부 규칙과 TOML 보기", "View rules and TOML", 0);
            one(routeView(), "TOML");
            pressRoute("세부 규칙 접기", "Hide rules", 0);
            pressRoute("목록", "Back to list", 0);
            pressRoute("기본 프리셋 2 · 최소 보정", "Preset 2 · Minimal changes", 0);
            pressRoute("수신 중단", "Signal gap", 0);
            diagram(routeView(), UiText.t("표시 종료", "Hidden"));
            pressRoute("갈림길", "Forks", 0);
            diagram(routeView(), UiText.t("두 갈래", "Split arrow"));
            check(commands.size() == 1, "preview and navigation are local only");
            check(matching(routeView(), UiText.t("편집", "Edit")).isEmpty(), "built-in must be read-only");
            pressRoute("복제", "Duplicate", 1);
            TextView name = one(routeView(), UiText.t("이름", "Name"));
            name.setText(" City ");
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            one(routeView(), UiText.t("이름은 앞뒤 공백 없이 1~40자로 입력하세요.",
                    "Enter a name of 1–40 characters with no surrounding spaces."));
            name.setText("City");
            TextView hold = one(routeView(), RoutePreset.labels()[6]);
            hold.setText("-");
            editor.redraw();
            hold = one(routeView(), RoutePreset.labels()[6]);
            check("City".contentEquals(one(routeView(), UiText.t("이름", "Name")).getText())
                    && "-".contentEquals(hold.getText()), "rebuilding must keep unfinished editor input");
            hold.setText("200");
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            check(commands.size() == 2, "invalid draft must stay in editor");
            hold.setText("12000");
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            one(routeView(), "TOML");
            pressRoute("저장", "Save", 3);
            check(commands.contains("nav-save 0 0 43697479 " + basic), "exact fields and no implicit application");
            pressRoute("USB에서 가져오기", "Import from USB", 1);
            pressRoute("#1   " + label, "#1   " + label, 0);
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            one(routeView(), UiText.t("기존 저장본 덮어쓰기", "Replace saved preset"));
            pressRoute("이름 변경", "Rename", 0);
            one(routeView(), UiText.t("이름", "Name")).setText("Trip");
            pressRoute("검사 및 미리보기", "Validate and preview", 0);
            pressRoute("저장", "Save", 3);
            check(commands.contains("nav-import 1 " + sha + " 0 0 54726970"), "import binds device file hash");
            pressRoute("기본 프리셋 2 · 최소 보정", "Preset 2 · Minimal changes", 0);
            pressRoute("USB로 내보내기", "Export to USB", 1);
            pressRoute("새 파일로 내보내기", "Export as new file", 3);
            check(commands.contains("nav-export 2 " + sha + " " + sha), "export device hash");
            pressRoute("기본 프리셋 2 · 최소 보정", "Preset 2 · Minimal changes", 0);
            pressRoute("적용", "Apply", 3);
            pressRoute("필터 끄기", "Turn off", 3);
            check(commands.contains("nav-set 2 " + sha) && commands.contains("nav-off"), "explicit activation");
            for (String bad : new String[] {menu.replace("end=ok\n", ""), menu + "extra",
                    menu.replace("row 1 ", "row 2 "), menu.replace(sha, "nohash"),
                    menu.replace(basic, basic.replace(",30,1,", ",61,1,")), menu.replace(original, "ff"), menu.replace(basic, basic + ",120"),
                    menu.replace(basic, basic + ",601,5"), menu.replace(basic, basic + ",120,11")}) {
                try {
                    RoutePreset.catalog(bad, false);
                    throw new AssertionError("broken response accepted");
                } catch (IllegalArgumentException expected) { }
            }
            RoutePreset value = RoutePreset.catalog(menu, false).saved.get(2);
            check(value.vector().equals(basic) && value.values.length == 13 && !value.toml().contains("[tunnel]"), "AA rules only");
            String prefix = "nav-save 0 0 43697479 ";
            check(Bridge.allowedAction(prefix + basic) && !Bridge.allowedAction(prefix + basic + ",180,8"),
                    "retired tunnel fields never sent to AA");
            for (String option : new String[]{"guide on","guide off"})
                check(Bridge.allowedAction("set tunnel_" + option), "common range " + option);
            for (String option : new String[]{"guide 1","max_s 1","max_s 600","exit_s 0","exit_s 10","max_s 00","max_s 0","max_s 601","exit_s 11","exit_s -1"})
                check(!Bridge.allowedAction("set tunnel_" + option), "invalid common range " + option);
            check(value.name.equals(label) && value.toml().contains("Test #1 \\\"길\\\""), "UTF-8 and TOML escaping");
            check(!RoutePreset.validName("\u202E") && !RoutePreset.validName("\udcff"), "reject hidden characters");
            editor.close();
            editor.open(false);
            editor.close();
            Handler.deliverReply();
            Handler.deliverReply();
            check(!editor.showing(), "late reply after close");
        } finally { UiText.select("ko", null); }
    }

    private static final String PATCH_OK = "lp_wrapper=1\nlp_safe=0\nlp_mounted_ok=13\nlp_mounted_total=13\n"
            + "lp_farmed_ok=8\nlp_farmed_total=8\nlp_unmounted=0";
    /** 등록되지 않은 조합만 이유를 말한다. 등록 차종도 펌웨어가 다르면 compat이다. 등록 조합과 아직 모르는 상태는 다시 시도하라고 안내한다. */
    private static void parkRefusal(int width) throws Exception {
        String unregistered = "등록되지 않은 차량 또는 소프트웨어 버전이라 차량 전원 상태를 확인할 수 없습니다. 이 기능은 쓸 수 없습니다.";
        String backup = "주차 상태를 확인한 뒤 다시 시도하세요.", filter = "P단과 차속 0을 확인한 뒤 다시 시도하세요.";
        String safemode = "안전 모드에서는 주차 상태를 확인할 수 없습니다. 진단에서 안전 모드를 해제하고, 다시 시작한 뒤 시도하세요.";
        for (String tier : new String[]{"compat", "verified", "", "verified\nlp_wrapper=1\nlp_safe=1", "compat\nlp_wrapper=1\nlp_safe=1"}) {
            try (Fixture f = new Fixture(width, false, "none")) {
                boolean compat = tier.startsWith("compat"), safe = tier.startsWith("verified\n");
                if (safe) backup = safemode;
                if (!tier.isEmpty()) f.release += "\ncompat_tier=" + tier;
                f.refresh();
                // DCore backup.rs의 거부 응답.
                new SettingsBackup(f.activity).handle("backup-list ko", 1, "backup_error=park\n");
                check(containsText(f.root(), unregistered) == compat && containsText(f.root(), backup) != compat
                        && containsText(f.root(), safemode) == safe, "backup refusal " + tier);
                new SettingsBackup(f.activity).handle("backup-list ko", 1, "backup_error=usb\n");
                check(containsText(f.root(), "기록용 USB 한 개와 여유 공간을 확인하세요."), "other refusals keep their text");
                // 필터 목록은 어느 차량에서나 열리고 편집만 거부된다. 안전 모드에서는 요청을 보내지 않는다.
                if (tier.contains("lp_safe=1")) continue;
                String sha = new String(new char[64]).replace('\0', 'e');
                String rows = "row 1 1 " + sha + " 31 1,8,40,1000,100,2500,12000,2,600,1,-120,80,1\n"
                        + "row 2 1 " + sha + " 32 1,8,40,1000,100,1500,12000,1,30,1,-120,80,0\n";
                RouteEditor editor = new RouteEditor(f.activity, new Bridge(action -> response(
                        "nav-list".equals(action) ? "nav=1\noff\n" + rows + "end=ok\n" : "naverr=park\n"), 5000));
                editor.open(false);
                Handler.deliverReply();
                pressRoute("기본 프리셋 1 · 회전 우선", "Preset 1 · Turn priority", 0);
                pressRoute("복제", "Duplicate", 1);
                check(containsText(routeView(), unregistered) == compat && containsText(routeView(), filter) != compat,
                        "filter refusal " + tier);
                editor.close();
            }
        }
        try {
            UiText.select("en", null);
            check(StatusModel.parse("compat_tier=compat").parkRefusal("retry").startsWith("This vehicle or software version is not registered")
                    && "retry".equals(StatusModel.parse("").parkRefusal("retry"))
                    && StatusModel.parse("compat_tier=verified\nlp_safe=1").parkRefusal("retry").startsWith("The parked state cannot be checked in Safe mode. Leave Safe mode"), "English refusal");
        } finally { UiText.select("ko", null); }
    }

    private static final String PATCH_GAP = PATCH_OK.replace("mounted_ok=13", "mounted_ok=5")
            .replace("unmounted=0", "unmounted=8") + "\ncompat_tier=compat";

    private static String integrityReport(boolean ok) {
        String counts = ok ? "status=ok wrapper=1 safe=0 live=21/21 out=21/21 mounted=13/13 farmed=8/8 unmounted=0"
                : "status=mismatch wrapper=1 safe=0 live=13/21 out=20/21 mounted=5/13 farmed=8/8 unmounted=8";
        counts += " pkg_status=ok";
        String reply = "integrity=" + counts + "\n" + counts.replace(" out=", " out_verified=").replace(" ", "\n");
        if (ok) return reply;
        StringBuilder s = new StringBuilder(reply).append("\nintegrity_detail=v1\nintegrity_scope=collector")
                .append("\nintegrity_items=9\nintegrity_equal=7\nintegrity_different=1\nintegrity_unknown=1\nintegrity_truncated=0");
        int i = 0;
        for (String name : new String[]{"GPM","DiPO","Navi","PhoneProjection","iAP2","Bluetooth","BtSettings"})
            s.append("\nintegrity_item_").append(++i).append('=').append(name).append(",unmounted,verified,equal");
        return s.append("\nintegrity_item_8=FeatureXml,unmounted,verified,different")
                .append("\nintegrity_item_9=FeatureXml,absent,unavailable,unknown").toString();
    }

    private static void patchCard(int width) throws Exception {
        try (Fixture f = new Fixture(width, false, "none")) {
            f.release += "\n" + PATCH_GAP + "\nincidents=20";
            f.refresh();
            check(containsText(f.root(), "오류 기록 20건") && containsText(f.root(), "USB 저장 대기"), "retention hint");
            f.release = f.release.replace("\nincidents=20", "\nincidents=2\nincident_links=2");
            f.refresh();
            check(containsText(f.root(), "Android Auto 연결이 끊긴 기록") && containsText(f.root(), "끊김 2건")
                    && !containsText(f.root(), "오류 기록이"), "a lost link has its own notice");
            f.tab("진단");
            check(containsText(f.root(), "적용 확인  13/21") && containsText(f.root(), "호환 모드"), "watch summary");
            one(f.root(), "기존 파일");
            one(f.root(), "추가 파일");
            int beforeGuide = f.requests.size();
            badge(one(f.root(), "다른 패키지 정비 안내"), "NEW", width != 1920, false);
            badge(one(f.root(), "진단 결과"), "MOD", width != 1920, false);
            one(f.root(), "다른 패키지 정비 안내").performClick();
            check(window().message.toString().contains("패치 해제 확인") && window().message.toString().contains("JMK Wi-Fi")
                    && window().message.toString().contains("다시 설치할 필요가 없습니다")
                    && window().message.toString().contains("HMG-API")
                    && window().message.toString().contains("단풍을 다시 설치하기 전에")
                    && window().message.toString().contains("읽기 전용")
                    && window().message.toString().contains("안전 모드 해제 (단풍 복귀)")
                    && window().message.toString().contains("복구 기록")
                    && beforeGuide == f.requests.size(), "maintenance help cannot schedule changes");
            window().dismiss();
            check(!containsText(f.root(), "DEX 팜"), "additional files are not DEX");
            f.integrityData = integrityReport(false)
                    + "\nstock_inputs=livepatch_table_v1\nstock_aa_receiver=AX1.V039,CVEV.V040,NEEV.V039,NX4.V039"
                    + "\nstock_gpm=unlisted\nstock_phone_projection=missing\nstock_iap2=../../synthetic";
            one(f.root(), "무결성").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "점검 필요  ·  적용 확인 13/21  ·  미확인 8")
                    && containsText(f.root(), "일치 7  ·  다름 1  ·  미확인 1"), "logical and physical counts");
            check(!containsText(f.root(), "integrity_item_") && !containsText(f.root(), "1.  Android Auto"),
                    "details start closed");
            int commands = f.requests.size();
            one(f.root(), "파일별 결과 보기").performClick();
            check(containsText(f.root(), "8.  차량 설정  ·  적용 미확인  ·  내용 다름"), "settings are individual files");
            check(!containsText(f.root(), "USB Wi-Fi 드라이버 안내"), "keep unrelated controls out of file comparisons");
            one(f.root(), "순정 파일 대조 보기").performClick();
            check(containsText(f.root(), "AA 수신기  ·  AX1 V039, CVEV V040, NEEV V039, NX4 V039")
                    && containsText(f.root(), "AA 앱  ·  일치 자료 없음")
                    && containsText(f.root(), "폰 프로젝션  ·  기록 없음")
                    && containsText(f.root(), "iAP2 앱  ·  확인 불가") && !containsText(f.root(), "synthetic"),
                    "only show closed stock labels outside raw view");
            one(f.root(), "순정 파일 대조 접기").performClick();
            one(f.root(), "진단 원문 보기").performClick();
            check(containsText(f.root(), "integrity_item_9 = FeatureXml,absent"), "preserve raw details");
            one(f.root(), "파일별 결과 접기").performClick();
            one(f.root(), "진단 원문 접기").performClick();
            check(f.requests.size() == commands, "expansion is purely local");
            String records = integrityReport(true) + "\nstock_inputs=livepatch_table_v1"
                    + "\nstock_aa_receiver=NEEV.V039,CVEV.V040\nstock_gpm=unlisted\nstock_cp_utils=CEEV.V040,CVEV.V040";
            f.integrityData = records + "\nstock_baseline=CVEV.V040\nstock_comparison=MDUUUUUUUUUMU\nstock_selector=240,1";
            one(f.root(), "무결성").performClick();
            Handler.deliverReply();
            one(f.root(), "순정 파일 대조 보기").performClick();
            check(containsText(f.root(), "CVEV V040 기준   일치 2  ·  다름 1  ·  미확인 10")
                    && containsText(f.root(), "EV6 V040 혼합형  ·  11개 선언 일치")
                    && containsText(f.root(), "기기 연결  ·  미확인")
                    && containsText(f.root(), "미확인   차량 설정"), "active model and observed selector are separate");
            String confirmed = records + "\nstock_baseline=CVEV.V040\nstock_comparison=MDMUUUUUUUUMU"
                    + "\nstock_selector=240,1\nstock_phone_projection=CVEV.V040\nstock_readers=verified";
            String mapped = records + "\nstock_baseline=unknown\nstock_comparison=UUUUUUUUUUUUU"
                    + "\nstock_selector=240,4\nstock_phone_projection=unlisted\nstock_readers=compatible";
            for (String[] example : new String[][]{
                    {confirmed, "검증"}, {mapped, "호환"},
                    {mapped.replace("240,4", "255,5"), "호환"},
                    {mapped.replace("240,4", "255,5").replace("compatible", "verified"), "미확인"},
                    {confirmed.replace("240,1", "255,5"), "미확인"},
                    {mapped.replace("240,4", "240,1"), "호환"},
                    {mapped.replace("unlisted\nstock_readers", "missing\nstock_readers"), "미확인"},
                    {confirmed.replace("240,1", "240,4"), "미확인"},
                    {confirmed.replace("MDM", "MDD"), "미확인"},
                    {confirmed.replace("240,1", "240,2"), "미확인"},
                    {mapped.replace("compatible", "verified"), "미확인"},
                    {mapped.replace(integrityReport(true), integrityReport(false)), "미확인"}}) {
                f.integrityData = example[0];
                one(f.root(), "무결성").performClick();
                Handler.deliverReply();
                one(f.root(), "순정 파일 대조 보기").performClick();
                boolean roles = example[0].contains("stock_selector=255,5");
                if (roles) check(containsText(f.root(), "11개 역할 자동 연결"), "missing native role result");
                check(containsText(f.root(), "기기 연결  ·  " + example[1]),
                        "reader grade must agree with stock input and current integrity " + example[1]);
            }
            f.integrityData = records + "\nstock_baseline=unknown\nstock_comparison=UUUUUUUUUUUUU\nstock_selector=39,3";
            one(f.root(), "무결성").performClick();
            Handler.deliverReply();
            one(f.root(), "순정 파일 대조 보기").performClick();
            check(containsText(f.root(), "차량 기준 미확인") && containsText(f.root(), "정보 부족으로 기본값 사용")
                    && !containsText(f.root(), "혼합형"), "never infer a vehicle from the fallback or a shared hash");
            f.integrityData = integrityReport(true);
            one(f.root(), "무결성").performClick();
            Handler.deliverReply();
            check(containsText(f.root(), "검사 통과  ·  적용 확인 21/21")
                    && !containsText(f.root(), "파일별 결과 보기"), "replace, never retain stale warnings");
            f.tab("기록");
            f.tab("진단");
            check(!containsText(f.root(), "검사 통과"), "discard stale evidence");
        }
        UiText.select("en", null);
        try {
            String full = integrityReport(true);
            for (String damaged : new String[]{full.replace("live=21", "live=13"),
                    full.replace("\nmounted=13/13", ""), full.replace("out_verified=21", "out_verified=19"),
                    full.replace("wrapper=1", "wrapper=0"), full.replace("farmed=8/8", "farmed=08/8"),
                    full.replace("unmounted=0", "unmounted=2"), full + "\nintegrity_detail=v1"})
                check(!new IntegrityDiagnostics(StatusModel.parse(damaged), damaged).readable(), "reject false pass");
            check(new IntegrityDiagnostics(StatusModel.parse(full), full).readable(), "complete report");
            String retained = full.replace("21/21", "20/20").replace("13/13", "12/12")
                    .replace(" pkg_status=ok", " pkg_status=ok stock_kept=CarPlayUtils") + "\nstock_kept=CarPlayUtils";
            IntegrityDiagnostics stock = new IntegrityDiagnostics(StatusModel.parse(retained), retained);
            check(stock.readable(), "verified retained converter");
            android.widget.LinearLayout verified = new android.widget.LinearLayout(new MainActivity());
            stock.render(new MainActivity(), verified, false);
            check(containsText(verified, "CarPlayUtils kept stock") && containsText(verified, "20/20"),
                    "stock retained is not a missing mount or an invented output");
            String unresolved = retained.replace("status=ok wrapper=", "status=unavailable wrapper=")
                    .replace("\nstatus=ok\n", "\nstatus=unavailable\n")
                    .replace("out=20/20", "out=19/20").replace("out_verified=20/20", "out_verified=19/20")
                    .replace(" stock_kept=CarPlayUtils", " stock_kept=CarPlayUtils sys_bad=0 chain_only=1 shared=0 out_chain=20/20")
                    + "\nstock_inputs=livepatch_table_v1\nstock_cp_audio=unlisted"
                    + "\nintegrity_detail=v1\nintegrity_scope=collector\nintegrity_items=1"
                    + "\nintegrity_equal=0\nintegrity_different=0\nintegrity_unknown=1\nintegrity_truncated=0"
                    + "\nintegrity_item_1=CarPlayAudio,farmed,chain,unknown";
            for (String item : new String[]{unresolved, unresolved.replace("shared=0","shared=1"),
                    unresolved.replace("chain,unknown","failed,unknown"), unresolved.replace("sys_bad=0","sys_bad=1"),
                    unresolved.replace("unlisted","NEEV.V040"), unresolved.replace("out_chain=20","out_chain=19")}) {
                IntegrityDiagnostics info=new IntegrityDiagnostics(StatusModel.parse(item),item);
                android.widget.LinearLayout summary = new android.widget.LinearLayout(new MainActivity());
                check(info.readable(),"unconfirmed audio report readable");
                info.render(new MainActivity(),summary,false);
                check(containsText(summary,"stock audio reference is missing")==item.equals(unresolved)
                        && !containsText(summary,"Checks passed"),"do not promote chain-only audio");
            }
            for (String skew : new String[]{retained.replace(" stock_kept=CarPlayUtils", ""),
                    retained.replace("\nstock_kept=CarPlayUtils", ""), retained.replace("CarPlayUtils","GPM")})
                check(!new IntegrityDiagnostics(StatusModel.parse(skew), skew).readable(), "conflicting retained row");
            String events = "nemesis_history_rows=2\nnemesis.history=seq=3 rc=26\nnemesis.history=seq=4 rc=0\n";
            StatusModel history = StatusModel.parse(events + full);
            check(history.text().contains("seq=3 rc=26") && history.text().indexOf("seq=3 rc=26")
                    < history.text().indexOf("seq=4 rc=0"), "keep each history row");
            check(new IntegrityDiagnostics(history, history.text()).readable(), "expected repeated history rows");
            for (String bad : new String[]{full.replace("pkg_status=ok", "pkg_status=pending"),
                    full.replace("pkg_status=ok", "pkg_status=bad"), full.replace("pkg_status=ok", ""),
                    full.replace("status=ok wrapper", "status=mismatch status=ok wrapper"),
                    full.replace("live=21/21 ", "live=0/21 live=21/21 "),
                    full + "\npkg_status=bad", "status=mismatch\n" + full}) {
                check(!new IntegrityDiagnostics(StatusModel.parse(bad), bad).readable(), "reject conflicting package status");
            }
            String pending = full.replace("pkg_status=ok", "pkg_status=pending")
                    .replace("status=ok", "status=unavailable");
            IntegrityDiagnostics waiting = new IntegrityDiagnostics(StatusModel.parse(pending), pending);
            check(waiting.readable(), "retain counts while pending");
            android.widget.LinearLayout pendingBox = new android.widget.LinearLayout(new MainActivity());
            waiting.render(new MainActivity(), pendingBox, false);
            one(pendingBox, "Restart pending");
            check(!containsText(pendingBox, "Checks passed"), "wait before claiming success");
            String empty = full.replace("status=ok", "status=unavailable").replace("21/21", "0/0")
                    .replace("13/13", "0/0").replace("8/8", "0/0");
            IntegrityDiagnostics missing = new IntegrityDiagnostics(StatusModel.parse(empty), empty);
            check(missing.readable(), "recognize explicitly missing targets");
            missing.render(new MainActivity(), pendingBox, false);
            one(pendingBox, "Danpung target list unavailable");
            check(!containsText(pendingBox, "0 / 0") && !containsText(pendingBox, "Checks passed"), "unknown counts");
            String zero = empty.replace("status=unavailable", "status=ok");
            check(!new IntegrityDiagnostics(StatusModel.parse(zero), zero).readable(), "reject an empty pass");
            String gap = integrityReport(false);
            android.widget.LinearLayout box = new android.widget.LinearLayout(new MainActivity());
            new IntegrityDiagnostics(StatusModel.parse(gap), gap).render(new MainActivity(), box, false);
            one(box, "Check needed  ·  Applied 13/21  ·  Unconfirmed 8");
            one(box, "Show file results").performClick();
            check(containsText(box, "Vehicle settings  ·  Unconfirmed  ·  Different"), "English details");
            check(containsText(box, "Missing output record"), "insufficient data for output check");
            String local = gap.replace("FeatureXml,absent,unavailable", "AaReceiver,farmed,chain");
            new IntegrityDiagnostics(StatusModel.parse(local), local).render(new MainActivity(), box, false);
            one(box, "Show file results").performClick();
            check(containsText(box, "AA receiver  ·  Reported applied  ·  Danpung not verified separately"),
                    "chain-only verification cannot be presented as a confirmed file");
        } finally { UiText.select("ko", null); }
    }

    private static void patchCounts() {
        for (String fragment : new String[]{"lp_unmounted=0", "lp_mounted_ok=13", "lp_farmed_total=8"}) {
            StatusModel partial = StatusModel.parse(PATCH_OK.replace(fragment, ""));
            check(partial.patchState() != StatusModel.PatchState.HEALTHY, "partial " + fragment);
        }
        for (String invalid : new String[]{"-1", "2147483647", "x", "08", "+8", "8.0"}) {
            StatusModel partial = StatusModel.parse(PATCH_OK.replace("=8", "=" + invalid));
            check(partial.patchState() != StatusModel.PatchState.HEALTHY, "bad report " + invalid);
        }
        check(StatusModel.parse(PATCH_OK).patchState() == StatusModel.PatchState.HEALTHY, "all targets applied");
        check(StatusModel.parse(PATCH_OK.replace("lp_", "")).patchState() == StatusModel.PatchState.HEALTHY,
                "standalone livepatch-status fields");
        check(StatusModel.parse(PATCH_OK.replace("lp_safe=0", "lp_safe=on")).patchState() ==
                StatusModel.PatchState.SAFE, "active safety mode");
        check(StatusModel.parse(PATCH_OK.replace("lp_farmed_ok=", "farmed_ok=")).patchState()
                != StatusModel.PatchState.HEALTHY, "no mixing two snapshots");
        String paused = PATCH_OK.replace("safe=0", "safe=1").replace("mounted_ok=13", "mounted_ok=0")
                .replace("farmed_ok=8", "farmed_ok=0").replace("unmounted=0", "unmounted=21");
        check(StatusModel.parse(paused+"\nlp_maintenance=paused").patchesPaused(), "safe and every row released");
        for (String state : new String[]{paused, paused+"\nmaintenance=paused", PATCH_OK+"\nlp_maintenance=paused",
                paused+"\nlp_maintenance=lib", paused+"\nlp_maintenance=active",
                paused+"\nlp_maintenance=paused\nlp_maintenance=paused",
                PATCH_OK.replace("safe=0","safe=1")+"\nlp_maintenance=paused"})
            check(!StatusModel.parse(state).patchesPaused(), "never infer release from the safe flag");
        check(StatusModel.parse(PATCH_OK+"\nlp_maintenance=both").maintenanceText().contains("JMK"), "JMK and HMG-API notice");
        String original = PATCH_OK.replace("=13", "=12") + "\nlp_stock_kept=CarPlayUtils\n";
        for (String brief : new String[]{original, original.replace("lp_", "")}) {
            StatusModel kept = StatusModel.parse(brief);
            check(kept.patchState() == StatusModel.PatchState.HEALTHY && kept.livepatchSummary().contains("20/20")
                    && kept.livepatchSummary().contains("CarPlayUtils"), "show retained stock in live summary");
        }
        StatusModel gap = StatusModel.parse(PATCH_GAP);
        check(gap.patchState() == StatusModel.PatchState.FAULT
                && gap.livepatchSummary().contains("13/21") && gap.livepatchNavNote().contains("13/21"),
                "report aggregate in both views");
    }

    private static void release103() {
        String proof = new String(new char[64]).replace('\0','e');
        for (String req : Arrays.asList("backup-save ko", "backup-list auto", "backup-preview 99 en",
                "backup-restore 1 "+proof+" ko","backup-undo "+proof+" en","backup-undo-preview auto",
                "set nav_focus on","set music_resume on","set cp_demo off","set aa_seat_c 0","set aa_seat_c 35",
                "set aa_split_dpi 200","set aa_split_cc on","climate-layout cc_split 1",
                "cpcc-layout v2:16777216","climate-layout cc_split v2:compact:SMART_WHEEL:AC")) {
            check(Bridge.allowedAction(req), "new command rejected " + req);
        }
        for (String req : Arrays.asList("backup-preview 0 ko", "backup-save en extra", "backup-list",
                "backup-restore 1 x ko", "backup-undo "+proof+" ../", "backup-undo "+proof+" ko\n",
                "climate-layout ../cc.layout 1","climate-layout cpcc_winter 2","set aa_split_dpi 600",
                "set cc_season off","set cc_smart on","climate-layout cpcc_summer v1:3","climate-layout cc_winter absent",
                "cpcc-layout v2:16777218","climate-layout cc_split v2:compact:SMART_WHEEL:MAX_AC",
                "set aa_split_cc true","set cp_demo 1")) {
            check(!Bridge.allowedAction(req), "unsafe command " + req);
        }
        for (String lang : new String[]{"ko","en"}) {
            UiText.select(lang,null);
            String raw = "aa_view=v1;1920;1080;324;1280;720\naa_transport=wireless\naa_version=6.1\naa_climate=on\naa_split_cc=on\naa_climate_state=active";
            StatusModel view = StatusModel.parse(raw);
            String aa = SessionReport.describe(view);
            String split = UiText.t("분할 공조 설정", "Split climate preference");
            view.setCpWidePanel(false);
            check(aa.contains(split) && !SessionReport.describe(view).contains(split), "1280 alone is not split");
            check(aa.contains("1920×1080") && aa.contains("1280×720") && aa.contains("324 DPI")
                    && aa.contains(UiText.t("미확인","unconfirmed")) && !aa.contains("CarPlay"),"AA observations");
            String cp = SessionReport.describe(StatusModel.parse("cp_transport=usb\ncp_mode_live=S0\ncp_theme=on\ncp_climate=on\ncp_pixels=1280x720"));
            check(cp.contains("USB") && cp.contains("1280×720") && cp.contains("S0") && !cp.contains("S2"),"USB CP observations");
            String stale = SessionReport.describe(StatusModel.parse("cp_transport=wireless\ncp_mode_live=S2\naa_view=v1;1234;BAD;8;6;9"));
            check(!stale.contains("1234") && stale.contains("S2"),"invalid frame omitted");
            StatusModel disabled = StatusModel.parse(raw + "\nprojection_climate=off\ncp_climate=on\ncp_theme=on\ncp_mode_live=S2\naa_seat_c=16");
            GuidancePreview preview = new GuidancePreview(disabled, null);
            check(!disabled.aaClimateRequested() && "S0".equals(disabled.cpRequestedMode())
                    && disabled.cpModeLine().contains("S2"), "stored request and live mode remain separate");
            check(disabled.on("aa_split_cc") && preview.splitClimate == GuidancePreview.OFF
                    && preview.caption(GuidanceDiagram.SPLIT).contains(UiText.t("공통 설정", "General"))
                    && preview.caption(GuidanceDiagram.SMART).contains(UiText.t("공통 설정", "General")),
                    "remember saved split request while the common switch is off");
            String[] focusStates = {"media_auto_popup=off\nnav_focus=on", "media_auto_popup=on\nnav_focus=on",
                    "media_auto_popup=on\nnav_focus=off"};
            String[] focusText = {UiText.t("팝업 꺼짐", "popups off"), UiText.t("집중 켜짐", "Focus on"),
                    UiText.t("집중 꺼짐", "Focus off")};
            for (int i = 0; i < focusStates.length; ++i)
                check(new GuidancePreview(StatusModel.parse(focusStates[i]), null)
                        .caption(GuidanceDiagram.FOCUS).contains(focusText[i]), "focus example " + i);
            for (String saved : new String[]{"off", "on"})
                check(new GuidancePreview(StatusModel.parse("projection_climate=on\naa_split_cc=" + saved), null)
                        .caption(GuidanceDiagram.SPLIT).contains(UiText.t("AA 분할 공조 ", "AA split climate ")
                        + ("on".equals(saved) ? UiText.t("켜짐", "on") : UiText.t("꺼짐", "off"))), "split example " + saved);
            String diff=SettingsBackup.changes("change aa_dpi 216 180\nchange projection_climate on off\nfile cc.split add\nfile nav.03.toml remove\n");
            check(diff.contains("216 → 180") && diff.contains(UiText.t("AA 분할","AA split"))
                  && diff.contains("on → off") && !diff.contains("projection_climate")
                  && diff.contains(UiText.t("삭제","Remove")), "backup comparison");
        }
        UiText.select("ko",null);
    }

    // ---- 정보 탭의 업데이트 ----

    private static final String NEXT = following(About.VERSION), LATER = "새 버전이 있습니다. " + About.VERSION + " → " + NEXT;
    private static final String DEFAULT = "앱을 열 때 하루 한 번 새 버전을 확인합니다. 받기와 설치는 직접 누를 때만 합니다.";
    private static final String REPO = "https://github.com/WSLE816/Danpung/releases", API = "https://api.github.com/repos/WSLE816/Danpung/releases?per_page=30";
    private static final long DAY = 24 * 60 * 60 * 1000L;

    /** 설치된 버전의 다음 재빌드. 버전을 올려도 새 버전으로 남는다. */
    private static String following(String version) {
        int build = version.lastIndexOf("-r") + 2;
        return version.substring(0, build) + (Integer.parseInt(version.substring(build)) + 1);
    }

    private static String sha(byte[] data) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte b : java.security.MessageDigest.getInstance("SHA-256").digest(data)) out.append(String.format("%02x", b));
        return out.toString();
    }

    private static byte[] zip(Object... members) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
            for (int i = 0; i < members.length; i += 2) {
                java.util.zip.ZipEntry entry = new java.util.zip.ZipEntry((String) members[i]);
                entry.setTime(1700000000000L);
                zip.putNextEntry(entry);
                zip.write(members[i + 1] instanceof byte[] ? (byte[]) members[i + 1] : members[i + 1].toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        return out.toByteArray();
    }

    private static byte[] inner(String version) throws Exception {
        byte[] load = new byte[300000];
        new java.util.Random(version.hashCode()).nextBytes(load);
        return zip("NEMESIS.data", "[nemesis]\nid=danpung\npackage-version=" + UpdateVersion.parse(version).packageVersion() + "\n", "bin/DCore", load);
    }

    private static byte[] release(String version) throws Exception {
        byte[] inner = inner(version);
        return zip("NEMESIS.data", "[nemesis]\n", "packages/danpung.zip", inner, "BUILD_RECEIPT.json", "{\"label\":\"danpung-" + version
                + "\",\"version\":\"" + version + "\",\"build_tier\":\"official-release\",\"package_variant\":\"native\",\"package_sha256\":\"" + sha(inner) + "\"}");
    }

    /** 이 프로세스를 벗어나지 않는 GitHub와, 업데이트가 따로 여는 DCore. */
    private static final class Online {
        static final String WIFI = "wlan0", MODEM = "rmnet0";
        final java.io.File files;
        /** 실제 DCore에 묻는다. */
        final boolean car;
        final java.util.Map<String, Object[]> pages = new java.util.concurrent.ConcurrentHashMap<>();
        final List<String> urls = new java.util.concurrent.CopyOnWriteArrayList<>(), actions = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.Map<String, byte[]> built = new java.util.HashMap<>();
        volatile int type = 1, exit, stateExit;
        volatile String route = WIFI, language = "ko", nemesis = "1.17.4";
        volatile long now = UpdateNetwork.BUILT + 10 * DAY;
        volatile String status = "net_modem=0\ncompat_tier=verified", answer = "update=queued\nseq=7";
        /** 파일을 이만큼 보낸 뒤 기다린다. */
        volatile java.util.concurrent.CountDownLatch hold;
        /** 최신 태그의 답을 미룬다. */
        volatile java.util.concurrent.CountDownLatch late;
        volatile boolean cut;
        /** 상태 조회가 이것이 열릴 때까지 답하지 않는다. */
        volatile java.util.concurrent.CountDownLatch mute;
        /** 모뎀 옵션을 다시 읽는 간격. */
        int againMs = 10000;
        String handed;

        Online(String... versions) throws Exception {
            this(java.nio.file.Files.createTempDirectory("danpung-ui-update-").toFile(), false, versions);
        }

        Online(java.io.File files, boolean car, String... versions) throws Exception {
            this.files = files;
            this.car = car;
            for (String version : versions) built.put(version, release(version));
            publish();
        }

        void publish() throws Exception {
            StringBuilder list = new StringBuilder();
            UpdateVersion latest = null;
            for (String name : built.keySet()) {
                byte[] data = built.get(name);
                UpdateVersion version = UpdateVersion.parse(name);
                if (latest == null || version.compareTo(latest) > 0) latest = version;
                list.append(list.length() == 0 ? "" : ",").append("{\"tag_name\":\"v" + name + "\",\"draft\":false,\"prerelease\":false,\"assets\":[{\"name\":\""
                        + version.asset() + "\",\"state\":\"uploaded\",\"size\":" + data.length + ",\"digest\":\"sha256:" + sha(data) + "\"}]}");
                String base = REPO + "/download/v" + name + "/";
                page(base + "SHA256SUMS", 200, sha(data) + "  " + version.asset() + "\n");
                page(base + version.asset(), 302, "", "Location", "https://release-assets.githubusercontent.com/" + name);
                page("https://release-assets.githubusercontent.com/" + name, 200, data);
            }
            page(API, 200, "[" + list + "]");
            page(REPO + "/latest", 302, "", "Location", REPO + "/tag/v" + latest);
        }

        void page(String url, int status, Object body, String... headers) {
            pages.put(url, new Object[] {status, body instanceof byte[] ? body : body.toString().getBytes(StandardCharsets.UTF_8), headers});
        }

        AppUpdate make(MainActivity activity) {
            activity.testFiles = files;
            if (nemesis != null) activity.testPackages.versions.put("com.nemesis.manager", nemesis);
            activity.prefs.edit().putString("language", language).commit();
            AppUpdate update = new AppUpdate(activity, car ? new Bridge() : new Bridge(action -> {
                actions.add(action);
                if (mute != null) await(mute);
                if ("ui-state".equals(action)) return response("build=danpung-" + About.VERSION + "\njob=none\n" + status, stateExit);
                check(action.startsWith("update "), "unexpected action " + action);
                java.io.File ready = new java.io.File(files, "update/danpung.zip");
                handed = ready.isFile() ? hash(ready) : "missing";
                if (exit < 0) throw new java.io.IOException("no nemesis");
                return response(answer, exit);
            }, 5000)) {
                @Override UpdateNetwork network(Modem modem) {
                    return new UpdateNetwork() {
                        @Override int type() { return type; }
                        @Override boolean modemAllowed() { return modem.on(); }
                        @Override long now() { return now; }
                        @Override String routes() { return "Iface\n" + route + "\t00000000\t0102A8C0\t0003\t0\t0\t0\t00000000\t0\t0\t0\n"; }
                    };
                }

                @Override UpdateHttp http(UpdateNetwork network) throws UpdateFailure {
                    return new UpdateHttp(network) {
                        @Override java.net.URLConnection open(java.net.URL url) { urls.add(url.toString()); return new Page(url); }
                        @Override java.net.InetAddress[] addresses(String host) { return new java.net.InetAddress[1]; }
                    };
                }
            };
            update.againMs = againMs;
            return update;
        }

        private final class Page extends javax.net.ssl.HttpsURLConnection {
            final Object[] page;
            Page(java.net.URL url) {
                super(url);
                page = pages.getOrDefault(url.toString(), new Object[] {404, new byte[0], new String[0]});
            }
            @Override public int getResponseCode() {
                if (late != null && url.getPath().endsWith("/latest")) await(late);
                return (Integer) page[0];
            }
            @Override public String getHeaderField(String name) {
                String[] headers = (String[]) page[2];
                for (int i = 0; i < headers.length; i += 2) if (headers[i].equals(name)) return headers[i + 1];
                return "Content-Length".equals(name) ? Integer.toString(((byte[]) page[1]).length) : null;
            }
            @Override public InputStream getInputStream() {
                boolean file = url.getHost().startsWith("release-assets");
                byte[] body = (byte[]) page[1];
                return new ByteArrayInputStream(body, 0, file && cut ? body.length / 2 : body.length) {
                    @Override public synchronized int read(byte[] buffer, int from, int length) {
                        if (file && pos > 0 && hold != null) await(hold);
                        return super.read(buffer, from, length);
                    }
                };
            }
            @Override public void connect() {}
            @Override public void disconnect() {}
            @Override public boolean usingProxy() { return false; }
            @Override public String getCipherSuite() { return null; }
            @Override public java.security.cert.Certificate[] getLocalCertificates() { return null; }
            @Override public java.security.cert.Certificate[] getServerCertificates() { return null; }
        }

        List<String> installs() {
            List<String> out = new ArrayList<>();
            for (String action : actions) if (!"ui-state".equals(action)) out.add(action);
            return out;
        }
    }

    private static void await(java.util.concurrent.CountDownLatch latch) {
        try {
            check(latch.await(20, java.util.concurrent.TimeUnit.SECONDS), "held too long");
        } catch (InterruptedException stopped) {
            throw new AssertionError(stopped);
        }
    }

    private static String hash(java.io.File file) {
        try {
            return sha(java.nio.file.Files.readAllBytes(file.toPath()));
        } catch (Exception broken) {
            throw new AssertionError(broken);
        }
    }

    private static Object updating(Fixture f) throws Exception {
        Field update = MainActivity.class.getDeclaredField("update"), job = AppUpdate.class.getDeclaredField("job");
        update.setAccessible(true);
        job.setAccessible(true);
        return job.get(update.get(f.activity));
    }

    /** 화면 스레드가 받을 일을 작업이 끝날 때까지 처리한다. */
    private static void settle(Fixture f) throws Exception {
        while (updating(f) != null) Handler.deliverReply();
    }

    private static android.app.AlertDialog window() {
        android.app.AlertDialog last = android.app.AlertDialog.last;
        check(last != null && last.isShowing(), "expected a window");
        if (day) look(last.frame);
        return last;
    }

    /** KitKat처럼 단추의 일을 먼저 하고 그 창을 닫는다. */
    private static void answer(boolean yes) {
        android.app.AlertDialog shown = window();
        android.content.DialogInterface.OnClickListener listener = yes ? shown.positive : shown.negative;
        check((yes ? shown.positiveText : shown.negativeText) != null, "the button exists");
        if (listener != null) listener.onClick(null, 0);
        shown.dismiss();
    }

    private static void pick(String label) {
        android.app.AlertDialog shown = window();
        for (int i = 0; i < shown.items.length; i++) if (shown.items[i].toString().contains(label)) {
            shown.select.onClick(null, i);
            shown.dismiss();
            return;
        }
        throw new AssertionError(label + " is not in " + Arrays.asList(shown.items));
    }

    /** ‘업데이트’를 누르고 결과까지 기다린다. */
    private static void askUpdate(Fixture f) throws Exception {
        one(f.root(), UiText.t("업데이트", "Update")).performClick();
        settle(f);
    }

    private static void about(Fixture f) { f.tab(UiText.label("정보")); }

    /** 저장하는 로그에 남을 결과. 시각을 뺀 누가 했는지와 번호다. */
    private static String noted(Online site, String step) throws Exception {
        java.io.File file = new java.io.File(site.files, "update." + step);
        if (!file.exists()) return "none";
        String line = new String(java.nio.file.Files.readAllBytes(file.toPath()), "US-ASCII");
        check(line.matches("v=1 at=[1-9][0-9]{9} by=[01] rc=[0-9]{1,2}\n"), step + " line " + line);
        return line.substring(line.indexOf("by=") + 3).trim();
    }

    private static void noted(Online site, String step, String want) throws Exception {
        check(want.equals(noted(site, step)), step + " in the saved log " + noted(site, step) + ", expected " + want);
    }

    /** 자동 확인. 앱을 열 때 하루 한 번만 나가고, 알릴 것이 없으면 아무것도 바꾸지 않는다. */
    private static void dailyCheck(int width) throws Exception {
        Online site = new Online(NEXT, About.VERSION);
        try (Fixture f = new Fixture(width, false, "none", site)) {
            settle(f);
            check(site.urls.equals(Arrays.asList(REPO + "/latest")), "one request on opening: " + site.urls);
            check(f.requests.equals(Arrays.asList("ui-state")) && site.actions.isEmpty(), "no action beyond ui-state: " + f.requests + site.actions);
            check(f.nav("정보").getText().toString().contains("새 버전 " + NEXT), "subtitle " + f.nav("정보").getText());
            check(android.app.AlertDialog.last.content != null && !containsText(android.app.AlertDialog.last.content, NEXT), "no popup for a new version");
            noted(site, "check", "0 rc=1");
            about(f);
            one(f.root(), LATER);
            for (int i = 0; i < 3; i++) {
                site.now += DAY / 4;
                f.activity.onPause();
                f.activity.onResume();
                Handler.deliverReply();
                f.refresh();
            }
            check(site.urls.size() == 1 && updating(f) == null, "once per day");
            check(f.nav("정보").getText().toString().contains("새 버전 " + NEXT), "the found version stays");
            site.now += DAY / 4;
            f.refresh();
            check(site.urls.size() == 1 && updating(f) == null, "only opening the app starts the check");
            f.activity.onPause();
            f.activity.onResume();
            Handler.deliverReply();
            settle(f);
            check(site.urls.size() == 2, "again after 24 hours");
        }
        // 실패는 조용하다. 요청을 보냈으면 그날은 다시 묻지 않는다.
        site = new Online(NEXT);
        site.page(REPO + "/latest", 503, "");
        try (Fixture f = new Fixture(width, false, "none", site)) {
            android.app.AlertDialog before = android.app.AlertDialog.last;
            settle(f);
            about(f);
            one(f.root(), DEFAULT);
            check(android.app.AlertDialog.last == before && f.nav("정보").getText().toString().contains("0.9.7-r4"), "silent failure");
            f.activity.onPause();
            f.activity.onResume();
            Handler.deliverReply();
            check(site.urls.size() == 1 && updating(f) == null, "a failed check also waits a day");
            noted(site, "check", "0 rc=17");
        }
        // 최신이면 자동 확인은 말하지 않는다.
        site = new Online(About.VERSION);
        try (Fixture f = new Fixture(width, false, "none", site)) {
            settle(f);
            about(f);
            one(f.root(), DEFAULT);
            noted(site, "check", "0 rc=0");
        }
        // 자동 확인이 끝나지 않았어도 누르면 바로 시작한다. 늦게 끝난 자동 확인은 누른 작업을 건드리지 않는다.
        site = new Online(NEXT);
        site.late = new java.util.concurrent.CountDownLatch(1);
        try (Fixture f = new Fixture(width, false, "none", site)) {
            about(f);
            Object silent = updating(f);
            one(f.root(), DEFAULT);
            one(f.root(), "업데이트").performClick();
            Object pressed = updating(f);
            check(silent != null && pressed != silent && "새 버전을 확인하고 있습니다.".contentEquals(window().message), "a press replaces the silent check");
            Handler.deliverReply();
            check(updating(f) == pressed && window().message != null, "the late end of the silent check changes nothing");
            noted(site, "check", "none");
            site.late.countDown();
            settle(f);
            check(LATER.contentEquals(window().title), "the pressed check finishes");
            noted(site, "check", "1 rc=1");
        }
        // 연결이 없으면 작업도 만들지 않고, 모뎀뿐이면 옵션이 1일 때만 나간다. 허용된 연결이 생기면 그때 확인한다.
        site = new Online(NEXT);
        site.type = -1;
        try (Fixture f = new Fixture(width, false, "none", site)) {
            check(updating(f) == null && site.urls.isEmpty(), "offline");
            noted(site, "check", "0 rc=3");
            site.type = 0;
            site.route = Online.MODEM;
            for (String option : new String[] {"", "\nnet_modem=0", "\nnet_modem=unknown", "\nnet_modem=01", "\nnet_modem=1"}) {
                f.release = "build=0.9.7-r4" + option;
                f.activity.onPause();
                f.activity.onResume();
                Handler.deliverReply();
                settle(f);
                check(site.urls.size() == (option.endsWith("=1") ? 1 : 0), "modem option '" + option.trim() + "' " + site.urls);
                noted(site, "check", "0 rc=" + (option.endsWith("=1") ? 1 : option.endsWith("=0") ? 4 : 5));
            }
        }
    }

    /** 확인, 받기, 설치를 차례로 누른다. 누르지 않은 일은 하지 않는다. */
    private static void updateSteps(int width) throws Exception {
        Online site = new Online(NEXT, About.VERSION, "1.0.2-r7", "1.0.0-r4", "0.9.9-r5");
        site.type = -1;
        try (Fixture f = new Fixture(width, false, "none", site)) {
            site.type = 1;
            about(f);
            one(f.root(), DEFAULT);
            check(one(f.root(), "업데이트").getParent() == one(f.root(), "새 기능과 수정 사항").getParent(), "one new button beside the existing one");
            check(site.urls.isEmpty() && site.actions.isEmpty(), "nothing before a press");
            one(f.root(), "업데이트").performClick();
            check("새 버전을 확인하고 있습니다.".contentEquals(window().message) && "취소".contentEquals(window().negativeText), "progress window");
            settle(f);
            check(site.actions.equals(Arrays.asList("ui-state")) && site.urls.equals(Arrays.asList(API, REPO + "/latest")), "fresh state, then the list");
            check(LATER.contentEquals(window().title), "title " + window().title);
            check(Arrays.asList(window().items).equals(Arrays.asList(NEXT + "   새 버전", About.VERSION + "   설치됨", "1.0.2-r7   이전 버전",
                    "이전 버전 더 보기")), "list " + Arrays.asList(window().items));
            pick(About.VERSION);
            check(window().positiveText == null && "지금 설치된 버전입니다.".contentEquals(window().message), "installed");
            askUpdate(f);
            pick("이전 버전 더 보기");
            check(Arrays.asList(window().items).equals(Arrays.asList("1.0.0-r4   이전 버전", "0.9.9-r5   이전 버전")), "deep list");
            pick("0.9.9-r5");
            check(window().positiveText == null && window().message.toString().startsWith("설정을 안전하게 되돌릴 수 있는지 확인하지 않은"), "never checked");
            askUpdate(f);
            pick("이전 버전 더 보기");
            pick("1.0.0-r4");
            for (String loss : new String[] {"지금보다 이전 버전입니다.", "다시 올리려면 USB가 필요합니다.", "설정 6개를 잃습니다.", "CarPlay 공조와 테마가 꺼집니다.", "안내 필터를 쓰지 않으며"})
                check(window().message.toString().contains(loss), "loss " + loss);

            // 새 버전 받기. 창을 숨겨도 이어지고 두 번 눌러도 하나만 받는다.
            askUpdate(f);
            int before = site.urls.size();
            pick(NEXT);
            check("받기".contentEquals(window().positiveText) && window().message.toString().contains("MB. 받은 뒤 설치할지 다시 묻습니다.")
                    && !window().message.toString().contains("이전 버전"), "download window " + window().message);
            check(site.urls.size() == before, "choosing does not download");
            site.hold = new java.util.concurrent.CountDownLatch(1);
            android.app.AlertDialog asked = window();
            asked.positive.onClick(null, 0);
            Object job = updating(f);
            asked.positive.onClick(null, 0);
            asked.dismiss();
            check(job != null && updating(f) == job, "a double press starts one download");
            // 그리는 사이에 양이 바뀌면 창이 카드보다 먼저 새 양을 보인다. 다음 갱신까지는 둘 다 나와야 한다.
            while (!window().message.toString().contains("%") || !containsText(f.root(), NEXT + " 받는 중\n")) Handler.deliverReply();
            check(window().message.toString().startsWith(NEXT + " 받는 중\n"), "progress " + window().message);
            check(containsText(f.root(), NEXT + " 받는 중\n"), "progress in the card");
            answer(true);
            check(updating(f) == job, "hidden, still running");
            f.activity.onPause();
            f.activity.onResume();
            Handler.deliverReply();
            check(updating(f) == job, "the daily check does not disturb a download");
            one(f.root(), "업데이트").performClick();
            check(updating(f) == job && window().message.toString().startsWith(NEXT + " 받는 중"), "pressing shows it again");
            site.hold.countDown();
            settle(f);
            check(site.urls.subList(before, site.urls.size()).equals(Arrays.asList(REPO + "/download/v" + NEXT + "/SHA256SUMS",
                    REPO + "/download/v" + NEXT + "/" + UpdateVersion.parse(NEXT).asset(), "https://release-assets.githubusercontent.com/" + NEXT)), "requests " + site.urls);

            // 받은 뒤 바로 설치하지 않고 다시 묻는다.
            check(site.installs().isEmpty() && (NEXT + "  ·  설치").contentEquals(window().title), "confirm window");
            check(window().body.getPaint().getTextSize() == 15, "every notice of the oldest version fits at 800 and 1280 with this size");
            for (String said : new String[] {"단풍 앱이 닫힙니다", "답하지 않아도 25초 뒤", "‘Later’(나중에)를 눌러야만 멈춥니다", "다시 시작이 끝날 때까지 P단에 세워 두세요"})
                check(window().message.toString().contains(said), "confirm says " + said);
            answer(false);
            check(site.installs().isEmpty() && updating(f) == null, "cancel installs nothing");
            noted(site, "check", "1 rc=1");
            noted(site, "get", "1 rc=25");
            noted(site, "install", "none");
            one(f.root(), NEXT + " 받기를 마쳤습니다. 설치하려면 ‘업데이트’에서 고르세요.");
            before = site.urls.size();
            askUpdate(f);
            pick(NEXT + "   새 버전 · 받음");
            check("설치".contentEquals(window().positiveText) && site.urls.size() == before + 2, "no second download");

            // 적용하지 않은 편집이 있으면 먼저 정리하게 한다.
            Field dirty = MainActivity.class.getDeclaredField("draftDirty");
            dirty.setAccessible(true);
            dirty.set(f.activity, true);
            asked = window();
            asked.positive.onClick(null, 0);
            check(updating(f) == null && containsText(f.root(), "먼저 편집 중인 설정을 적용하거나 되돌리세요."), "drafts first");
            dirty.set(f.activity, false);

            before = site.actions.size();
            asked.positive.onClick(null, 0);
            asked.positive.onClick(null, 0);
            asked.dismiss();
            check(window().negativeText == null, "a handed over install cannot be cancelled");
            settle(f);
            byte[] ready = inner(NEXT);
            check(site.actions.subList(before, site.actions.size()).equals(Arrays.asList("ui-state", "update " + UpdateVersion.parse(NEXT).packageVersion() + " " + sha(ready))), "one install " + site.actions);
            check(sha(ready).equals(site.handed), "DCore finds the inner package");
            check(!new java.io.File(site.files, "update/danpung.zip").exists(), "removed after the reply");
            check(containsText(f.root(), "NEMESIS에 설치를 맡겼습니다."), "queued");
            noted(site, "install", "1 rc=26");
            check(f.requests.stream().allMatch(action -> "ui-state".equals(action)), "the screen's own bridge sent only ui-state");
        }
    }

    private static final String CAR = "net_modem=0\ncompat_tier=verified";

    /** 차량에 남은 기록을 바꾼다. 화면은 앱을 다시 열 때까지 모르고, 업데이트 작업은 다음에 물을 때 안다. */
    private static void records(Fixture f, Online site, String base, String unsaved, String rows) {
        f.unsaved = unsaved;
        f.release = base + rows;
        site.status = CAR + "\nunsaved=" + unsaved + rows;
    }

    /** 앱을 나갔다 돌아와 상태를 다시 읽는다. */
    private static void reopen(Fixture f) throws Exception {
        f.activity.onPause();
        f.activity.onResume();
        Handler.deliverReply();
    }

    private static void named(String korean, String english) {
        check(window().message.toString().startsWith(UiText.t("저장하지 않은 기록이 있습니다. (" + korean + ")\n설치가 끝나면 모두 지워집니다. 필요하면 먼저 USB에 저장하세요.\n\n",
                "You have unsaved records: " + english + ".\nThe install deletes them. Save them to USB first if you need them.\n\n"))
                && UiText.t("USB에 저장", "Save to USB").contentEquals(window().neutralText), "records " + window().message);
    }

    /** 설치를 누르기 전에 지워질 기록과 그 수를 알리고, 먼저 저장할 수 있게 한다. */
    private static void updateRecords(int width, boolean english) throws Exception {
        Online site = new Online(NEXT, About.VERSION, "1.0.2-r7", "1.0.0-r4");
        site.language = english ? "en" : "ko";
        try (Fixture f = new Fixture(width, false, "none", site)) {
            about(f);
            String base = f.release;
            records(f, site, base, "0", "");
            reopen(f);
            askUpdate(f);
            pick(NEXT);
            check(!window().message.toString().contains(UiText.t("기록", "nsaved")), "a download deletes nothing");
            answer(true);
            settle(f);
            check(window().neutralText == null && !window().message.toString().contains(UiText.t("저장하지 않은 기록", "nsaved")), "nothing is unsaved");
            String[][] cases = {{"1", "", "일반 기록", "logs"}, {"1", "\nsegments=2", "일반 기록 2개", "2 logs"},
                {"1", "\nsegments=0\nincidents=20", "오류 20건", "20 errors"},
                {"1", "\nsegments=1\nincidents=5\nincident_links=1", "일반 기록 1개 · 오류 4 · 끊김 1", "1 log · 4 err · 1 drop"}};
            for (String[] now : cases) {
                records(f, site, base, now[0], now[1]);
                reopen(f);
                askUpdate(f);
                pick(NEXT);
                named(now[2], now[3]);
            }
            // 앱을 연 채로 기록이 늘거나 저장돼도 창은 ‘업데이트’를 누른 때의 차량을 말한다.
            records(f, site, base, "1", "\nsegments=0\nincidents=3");
            askUpdate(f);
            pick(NEXT);
            named("오류 3건", "3 errors");
            answer(false);
            records(f, site, base, "0", "");
            askUpdate(f);
            pick(NEXT);
            check(window().neutralText == null, "saved in the meantime " + window().message);
            // 창을 띄워 둔 동안 생긴 기록은 창이 말하지 않았으므로 설치하지 않고 다시 묻는다.
            records(f, site, base, "1", "\nsegments=0\nincidents=2");
            answer(true);
            settle(f);
            check(site.installs().isEmpty(), "asked again before the install " + site.installs());
            named("오류 2건", "2 errors");
            // 창에 적은 수보다 늘었을 때도 늘어난 수를 보여 주고 다시 묻는다.
            records(f, site, base, "1", "\nsegments=0\nincidents=4");
            answer(true);
            settle(f);
            check(site.installs().isEmpty(), "asked again with the new count " + site.installs());
            named("오류 4건", "4 errors");
            // 1.0.4-r1보다 낮은 버전은 설치할 때 기록을 비우지 않는다.
            answer(false);
            askUpdate(f);
            pick("1.0.2-r7");
            answer(true);
            settle(f);
            check(window().title.toString().startsWith("1.0.2-r7") && window().neutralText == null
                    && !window().message.toString().contains(UiText.t("저장하지 않은 기록", "nsaved")), "an older version keeps the records");
            // 이전 버전은 앞의 10건만 읽는다. 더 있으면 설치하기 전에 저장하라고 한다.
            String ten = UiText.t(TEN[0], TEN[1]);
            for (int count : new int[] {10, 11, 20}) {
                answer(false);
                records(f, site, base, "1", "\nsegments=2\nincidents=" + count);
                askUpdate(f);
                pick("1.0.2-r7");
                String said = window().message.toString();
                check(said.contains(ten) == count > 10 && (window().neutralText != null) == count > 10, count + " records on an older version: " + said);
                check(!said.contains(UiText.t("모두 지워집니다", "deletes them")), "an older version deletes nothing " + said);
                // 줄이 늘면 800x480에서 P단 안내가 창 밖으로 밀린다.
                check(said.split("\n").length == 10, "no more lines than before " + said);
            }
            // 창을 띄워 둔 동안 10건을 넘었을 때도 같다. 한 번 알린 뒤에는 수가 더 늘어도 다시 묻지 않는다.
            answer(false);
            records(f, site, base, "1", "\nsegments=2\nincidents=9");
            askUpdate(f);
            pick("1.0.2-r7");
            records(f, site, base, "1", "\nsegments=2\nincidents=12");
            answer(true);
            settle(f);
            check(site.installs().isEmpty() && window().message.toString().contains(ten), "asked again for an older version " + site.installs());
            // 1.0.0-r4에는 오류 기록이 없어 한 건도 저장하지 못한다.
            answer(false);
            for (int count : new int[] {1, 0}) {
                records(f, site, base, "1", "\nsegments=2\nincidents=" + count);
                askUpdate(f);
                pick(UiText.t("이전 버전 더 보기", "More older versions"));
                pick("1.0.0-r4");
                if (window().message.toString().contains("MB")) {
                    answer(true);
                    settle(f);
                }
                check(window().message.toString().contains(UiText.t("이전 버전은 오류 기록을 읽지 못합니다.", "This older version saves no error records.")) == count > 0,
                        count + " records on 1.0.0-r4: " + window().message);
                answer(false);
            }
            records(f, site, base, "1", "\nsegments=0\nincidents=4");
            askUpdate(f);
            pick(NEXT);
            int before = f.requests.size();
            window().neutral.onClick(null, 0);
            window().dismiss();
            Handler.deliverReply();
            check(f.requests.subList(before, f.requests.size()).contains("collect") && site.installs().isEmpty() && updating(f) == null,
                    "saved instead of installed " + f.requests + site.installs());
            Field page = MainActivity.class.getDeclaredField("shownPage");
            page.setAccessible(true);
            check(page.getInt(f.activity) == 0, "the 기록 tab shows the save");
        }
        // 받는 동안 생긴 기록은 다 받은 뒤에 여는 설치 창이 말한다. 알고도 설치를 누르면 다시 묻지 않는다.
        site = new Online(NEXT, About.VERSION);
        site.language = english ? "en" : "ko";
        try (Fixture f = new Fixture(width, false, "none", site)) {
            about(f);
            String base = f.release;
            records(f, site, base, "0", "");
            reopen(f);
            askUpdate(f);
            pick(NEXT);
            site.hold = new java.util.concurrent.CountDownLatch(1);
            answer(true);
            records(f, site, base, "1", "\nsegments=0\nincidents=1");
            site.hold.countDown();
            settle(f);
            named("오류 1건", "1 error");
            answer(true);
            settle(f);
            check(site.installs().size() == 1, "one request " + site.installs());
        }
        UiText.select("ko", null);
    }

    /** 1.0.4-r1보다 낮은 버전으로 돌아가기 전에, 저장할 수 없는 기록이 있을 때 하는 말. */
    private static final String[] TEN = {"이전 버전이라 오류 기록을 10건까지만 저장할 수 있습니다. 먼저 USB에 저장하세요.",
        "This older version can save only 10 error records. Save yours to USB first."};

    private static void starts(String korean, String english) {
        check(window().message.toString().startsWith(UiText.t(korean, english)), "expected '" + UiText.t(korean, english) + "' in " + window().message);
    }

    /**
     * 표에 적지 않은 1.0.4 이후 정식판으로 돌아간다. 새 버전과 섞이지 않고, 이전 버전이라는 말과 설정이 어떻게 되는지를 받기 전과 설치
     * 전에 모두 말한다. 조회 제한 때문에 피드에서 고른 버전은 정식 설치 파일이 있을 때만 받는다.
     */
    private static void olderVersions(int width, boolean english) throws Exception {
        String[] versions = {About.VERSION, "1.0.4-r1", "1.0.4-r0", "1.0.3-r4", "1.0.2-r7", "1.0.0-r4", "0.9.9-r5"};
        Online site = new Online(versions);
        site.language = english ? "en" : "ko";
        try (Fixture f = new Fixture(width, false, "none", site)) {
            settle(f);
            String older = UiText.t("   이전 버전", "   Older"), more = UiText.t("이전 버전 더 보기", "More older versions");
            check(!f.nav(UiText.label("정보")).getText().toString().contains(UiText.t("새 버전", "New")), "an older version is no news");
            about(f);
            check(site.urls.equals(Arrays.asList(REPO + "/latest")) && site.installs().isEmpty(), "nothing is chosen without a press " + site.urls);
            askUpdate(f);
            check((UiText.t("최신 버전입니다. (", "Up to date. (") + About.VERSION + ")").contentEquals(window().title), "title " + window().title);
            List<String> near = Arrays.asList(About.VERSION + UiText.t("   설치됨", "   Installed"), "1.0.4-r1" + older, "1.0.4-r0" + older, "1.0.3-r4" + older, more);
            check(Arrays.asList(window().items).equals(near), "list " + Arrays.asList(window().items));
            pick(more);
            check(Arrays.asList(window().items).equals(Arrays.asList("1.0.2-r7" + older, "1.0.0-r4" + older, "0.9.9-r5" + older)),
                    "the rest " + Arrays.asList(window().items));
            pick("0.9.9-r5");
            check(window().positiveText == null, "too old");
            starts("설정을 안전하게 되돌릴 수 있는지 확인하지 않은 이전 버전이라", AppUpdate.reason("unchecked"));

            askUpdate(f);
            int before = site.urls.size();
            pick("1.0.4-r1");
            String said = UiText.t("· 지금보다 이전 버전입니다.\n· 설정은 유지하고, 이 버전이 모르는 것은 기본값이 됩니다.\n\n",
                    "· This version is older than the installed one.\n· Settings are kept. What this version does not know returns to its default.\n\n");
            starts(said, said);
            check(UiText.t("받기", "Download").contentEquals(window().positiveText) && site.urls.size() == before, "asked before the download");
            check(!window().message.toString().contains("USB"), "no USB is needed to go up again " + window().message);
            // 받는 동안 생긴 기록이 있어도 이전 버전이라는 말은 남는다.
            site.status = CAR + "\nunsaved=1\nsegments=2\nincidents=14";
            answer(true);
            settle(f);
            check(("1.0.4-r1  ·  " + UiText.t("설치", "Install")).contentEquals(window().title) && site.installs().isEmpty(), "asked again " + window().title);
            starts(said + "저장하지 않은 기록이 있습니다. (일반 기록 2개 · 오류 14건)\n", said + "You have unsaved records: 2 logs · 14 errors.\n");
            answer(true);
            settle(f);
            check(site.installs().equals(Arrays.asList("update 1.0.4.1 " + sha(inner("1.0.4-r1")))), "one install " + site.installs());
            // 1.0.4-r1보다 낮은 버전은 기록을 비우지 않지만 10건까지만 저장할 수 있다.
            askUpdate(f);
            pick("1.0.4-r0");
            answer(true);
            settle(f);
            starts("· " + TEN[0] + "\n· 설정은 유지", "· " + TEN[1] + "\n· Settings are kept");
            answer(false);
        }
        // 조회 제한에 걸리면 피드에서 고른다. 표에 없는 버전은 공개를 중단했는지 모른다고 알린다.
        Online feed = new Online(NEXT, About.VERSION, "1.0.4-r1", "1.0.4-r0", "1.0.3-r4");
        feed.language = english ? "en" : "ko";
        feed.page(API, 403, "", "X-RateLimit-Remaining", "0", "X-RateLimit-Reset", Long.toString(feed.now / 1000 + 1800));
        StringBuilder tags = new StringBuilder();
        for (String version : new String[] {NEXT, About.VERSION, "1.0.4-r1", "1.0.4-r0", "1.0.3-r4", "1.0.3-r3"})
            tags.append("<id>tag:github.com,2008:Repository/1/v").append(version).append("</id>");
        feed.page(REPO + ".atom", 200, tags);
        // 정식 설치 파일이 없는 시험판과, 정식판과 같은 이름으로 올라온 시험본이다.
        feed.pages.remove(REPO + "/download/v1.0.4-r1/SHA256SUMS");
        byte[] inner = inner("1.0.4-r0"), trial = zip("NEMESIS.data", "[nemesis]\n", "packages/danpung.zip", inner, "BUILD_RECEIPT.json",
                "{\"label\":\"danpung-1.0.4-r0\",\"version\":\"1.0.4-r0\",\"build_tier\":\"fast-test\",\"package_variant\":\"native\",\"package_sha256\":\"" + sha(inner) + "\"}");
        feed.page(REPO + "/download/v1.0.4-r0/SHA256SUMS", 200, sha(trial) + "  " + UpdateVersion.parse("1.0.4-r0").asset() + "\n");
        feed.page("https://release-assets.githubusercontent.com/1.0.4-r0", 200, trial);
        try (Fixture f = new Fixture(width, false, "none", feed)) {
            settle(f);
            about(f);
            askUpdate(f);
            String older = UiText.t("   이전 버전", "   Older"), unlisted = UiText.t("· GitHub 조회 제한으로 공개를 중단한 버전인지 확인하지 못했습니다.\n",
                    "· GitHub’s request limit prevented a check whether this version was withdrawn.\n");
            check(Arrays.asList(window().items).equals(Arrays.asList(NEXT + UiText.t("   새 버전", "   New"), About.VERSION + UiText.t("   설치됨", "   Installed"),
                    "1.0.4-r1" + older, "1.0.4-r0" + older, "1.0.3-r4" + older)), "feed list " + Arrays.asList(window().items));
            for (String version : new String[] {"1.0.4-r1", "1.0.4-r0", "1.0.3-r4", NEXT}) {
                askUpdate(f);
                pick(version);
                check(window().message.toString().contains(unlisted) == Arrays.asList("1.0.4-r1", "1.0.4-r0").contains(version), version + " from the feed " + window().message);
            }
            askUpdate(f);
            pick("1.0.4-r1");
            answer(true);
            settle(f);
            said(f, "GitHub에 이 버전의 정식 설치 파일이 없습니다. 다른 버전을 고르세요.", "GitHub has no official install file for this version. Choose another version.");
            noted(feed, "get", "1 rc=13");
            askUpdate(f);
            pick("1.0.4-r0");
            answer(true);
            settle(f);
            said(f, "단풍 정식 설치 파일의 형식이 아니거나", AppUpdate.reason("package"));
            check(feed.installs().isEmpty() && new java.io.File(feed.files, "update").list().length == 0, "nothing is kept or installed " + feed.installs());
        }
        UiText.select("ko", null);
    }

    /**
     * 공개를 중단한 이전 버전. 받아 둔 파일은 GitHub의 목록에서 빠진 뒤에도 고를 수 있으므로, 받을 때뿐 아니라 설치하기 전에도 말한다.
     * 말이 하나 늘어도 800x480에서 P단 안내가 밀리지 않게 줄 수는 그대로다.
     */
    private static void withdrawnVersion(int width, boolean english) throws Exception {
        Online site = new Online(NEXT, About.VERSION, "1.0.4-r1", "1.0.4-r0", "1.0.3-r4");
        site.language = english ? "en" : "ko";
        site.status = CAR + "\nunsaved=1\nsegments=2\nincidents=14";
        String listed = new String((byte[]) site.pages.get(API)[1], StandardCharsets.UTF_8);
        int at = listed.indexOf("\"tag_name\":\"v1.0.4-r1\"");
        String withdrawn = listed.substring(0, at) + listed.substring(at).replaceFirst("\"prerelease\":false", "\"prerelease\":true");
        StringBuilder tags = new StringBuilder();
        for (String version : new String[] {NEXT, About.VERSION, "1.0.4-r1", "1.0.4-r0", "1.0.3-r4"})
            tags.append("<id>tag:github.com,2008:Repository/1/v").append(version).append("</id>");
        site.page(REPO + ".atom", 200, tags);
        site.page(API, 403, "", "X-RateLimit-Remaining", "0", "X-RateLimit-Reset", Long.toString(site.now / 1000 + 1800));
        try (Fixture f = new Fixture(width, false, "none", site)) {
            settle(f);
            about(f);
            String older = "· " + AppUpdate.notice("older") + "\n", kept = "· " + AppUpdate.notice("settings_newer") + "\n\n",
                unsaved = UiText.t("저장하지 않은 기록이 있습니다. (일반 기록 2개", "You have unsaved records: 2 logs"),
                unlisted = AppUpdate.notice("unlisted"), unsure = UiText.t("· 공개를 중단했는지 확인하지 못한 이전 버전입니다.\n",
                    "· Older version. Could not check whether it was withdrawn.\n"),
                absent = UiText.t("· GitHub에서 공개를 중단했을 수 있는 이전 버전입니다.\n", "· Older version, possibly withdrawn. GitHub does not list it.\n");
            // GitHub가 이 버전을 최신 정식판으로 알리면 이전 버전이어도 확인된 것이다.
            site.page(REPO + "/latest", 302, "", "Location", REPO + "/tag/v1.0.4-r1");
            askUpdate(f);
            pick("1.0.4-r1");
            check(window().message.toString().startsWith(older + kept), "named by GitHub as its latest release: " + window().message);
            site.page(REPO + "/latest", 302, "", "Location", REPO + "/tag/v" + NEXT);
            // 조회 제한에 걸린 채로 받는다. 받은 뒤 바로 여는 설치 창과, 나중에 다시 고른 설치 창도 확인하지 못했다고 한다.
            askUpdate(f);
            pick("1.0.4-r1");
            check(window().message.toString().startsWith(older) && window().message.toString().contains(unlisted), "before the download " + window().message);
            answer(true);
            settle(f);
            starts(unsure + kept + unsaved, unsure + kept + unsaved);
            answer(false);
            askUpdate(f);
            pick("1.0.4-r1");
            starts(unsure + kept + unsaved, unsure + kept + unsaved);
            answer(false);
            // 목록을 읽지 못한 때도 확인한 것이 아니다.
            site.type = -1;
            askUpdate(f);
            check(window().title.toString().contains(UiText.t("받아 둔 버전은 설치할 수 있습니다.", "You can still install a downloaded version.")), "offline " + window().title);
            pick("1.0.4-r1");
            starts(unsure + kept + unsaved, unsure + kept + unsaved);
            answer(false);
            site.type = 1;
            // 1.0.4-r1보다 낮은 버전은 기록에 대한 말이 이전 버전이라는 줄을 대신하므로 따로 적는다.
            askUpdate(f);
            pick("1.0.4-r0");
            answer(true);
            settle(f);
            starts("· " + TEN[0] + "\n" + unsure + kept, "· " + TEN[1] + "\n" + unsure + kept);
            answer(false);
            // 정식판 목록을 다시 읽었고 그 버전이 빠져 있다. 목록은 최근 30개까지라 막지 않고 알린다.
            site.page(API, 200, withdrawn);
            askUpdate(f);
            check(Arrays.asList(window().items).contains("1.0.4-r1" + UiText.t("   이전 버전 · 받음", "   Older · Downloaded")), "still kept " + Arrays.asList(window().items));
            pick("1.0.4-r1");
            starts(absent + kept + unsaved, absent + kept + unsaved);
            int lines = window().message.toString().split("\n").length;
            check(site.installs().isEmpty(), "nothing is installed without a press " + site.installs());
            answer(false);
            // 확인된 정식판이면 아무 말도 더하지 않는다.
            site.page(API, 200, listed);
            askUpdate(f);
            pick("1.0.4-r1");
            starts(older + kept + unsaved, older + kept + unsaved);
            check(window().message.toString().split("\n").length == lines, "no more lines than for a listed release " + window().message);
            answer(true);
            settle(f);
            check(site.installs().equals(Arrays.asList("update 1.0.4.1 " + sha(inner("1.0.4-r1")))), "one install " + site.installs());
        }
        UiText.select("ko", null);
    }

    private static List<Handler.Scheduled> stuck() {
        List<Handler.Scheduled> out = new ArrayList<>();
        for (Handler.Scheduled one : Handler.delayed) if (one.delay == 300000) out.add(one);
        return out;
    }

    /** 이전 버전을 설치하도록 맡긴 뒤 목록 조회가 먼저 끝나도 설치 시한은 그대로다. */
    private static void checkedDuringInstall(int width, boolean english) throws Exception {
        Online site = new Online(About.VERSION, "1.0.4-r1");
        site.language = english ? "en" : "ko";
        try (Fixture f = new Fixture(width, false, "none", site)) {
            settle(f);
            about(f);
            askUpdate(f);
            pick("1.0.4-r1");
            answer(true);
            settle(f);
            answer(false);
            for (int type : new int[]{1, -1}) {
                askUpdate(f);
                pick("1.0.4-r1");
                answer(true);
                settle(f);
                noted(site, "install", "1 rc=26");
                Runnable timer = stuck().get(0).task;
                site.type = type;
                askUpdate(f);
                window().dismiss();
                check(stuck().size() == 1 && stuck().get(0).task == timer, "checking must not restart the timer");
                said(f, "그때까지 P단에 세워 두세요.", "Stay parked in P until then.");
                check(!containsText(f.root(), AppUpdate.reason("current")), "the check must not displace the install");
                // A change in the number of records returns to the prompt, without a second update command.
                site.status = CAR;
                askUpdate(f);
                pick("1.0.4-r1");
                int count = site.installs().size();
                site.status = CAR + "\nunsaved=1\nsegments=1\nincidents=0";
                answer(true);
                settle(f);
                check(site.installs().size() == count, "no new install before confirmation");
                check(window().message.toString().contains(UiText.t("저장하지 않은 기록", "unsaved records")), "new record");
                answer(false);
                noted(site, "install", "1 rc=25");
                check(stuck().size() == 1 && stuck().get(0).task == timer, "record precheck must preserve the timer");
                said(f, "그때까지 P단에 세워 두세요.", "Stay parked in P until then.");
                site.status = CAR;
                timer.run();
                noted(site, "install", "1 rc=28");
                noted(site, "check", type == 1 ? "1 rc=0" : "1 rc=3");
                said(f, "설치가 아직 끝나지 않았습니다. 출발하기 전에 NEMESIS Manager에서 상태를 확인하세요.",
                        "The install has not finished. Check NEMESIS Manager before you drive.");
            }
        }
        UiText.select("ko", null);
    }

    /** NEMESIS는 실패를 앱에 알리지 않는다. 설치가 되면 앱이 닫히므로, 5분 뒤에도 살아 있으면 다시 시작한다는 말을 거둔다. */
    private static void downloadDuringInstall(int width, boolean english, boolean cut, boolean expireFirst) throws Exception {
        Online site = new Online(NEXT, About.VERSION, "1.0.4-r1");
        site.language = english ? "en" : "ko";
        site.type = -1;
        Handler.delayed.clear();
        try (Fixture f = new Fixture(width, false, "none", site)) {
            site.type = 1;
            settle(f);
            about(f);
            askUpdate(f);
            pick(NEXT);
            answer(true);
            settle(f);
            answer(true);
            settle(f);
            Runnable mark = stuck().get(0).task;
            askUpdate(f);
            pick("1.0.4-r1");
            site.cut = cut;
            site.hold = new java.util.concurrent.CountDownLatch(1);
            try {
                answer(true);
                answer(true);
                if (expireFirst) mark.run();
            } finally {
                site.hold.countDown();
            }
            settle(f);
            String ko = cut ? "연결이 끊겼습니다." : "1.0.4-r1 받기를 마쳤습니다.";
            String en = cut ? "The connection was interrupted." : "1.0.4-r1 is downloaded.";
            said(f, ko, en);
            if (!expireFirst) {
                said(f, "그때까지 P단에 세워 두세요.", "Stay parked in P until then.");
                mark.run();
            }
            said(f, ko, en);
            said(f, "설치가 아직 끝나지 않았습니다.", "The install has not finished.");
            check(!containsText(f.root(), AppUpdate.reason("queued")), "no restart promise after timeout");
            noted(site, "install", "1 rc=28");
            if (!cut) noted(site, "get", "1 rc=25");
            check(site.installs().size() == 1, "only the first version was handed off");
        }
        UiText.select("ko", null);
    }

    private static void stuckInstall(int width, boolean english) throws Exception {
        Online site = new Online(NEXT, About.VERSION);
        site.type = -1;
        site.language = english ? "en" : "ko";
        Handler.delayed.clear();
        try (Fixture f = new Fixture(width, false, "none", site)) {
            site.type = 1;
            about(f);
            askUpdate(f);
            pick(NEXT);
            answer(true);
            settle(f);
            answer(false);
            for (boolean away : new boolean[] {false, true}) {
                installNext(f);
                check(stuck().size() == 1, "one timer for each request " + stuck().size());
                for (int i = 0; i < 2; i++) {
                    reopen(f);
                    said(f, "NEMESIS에 설치를 맡겼습니다.", "NEMESIS is installing it.");
                }
                if (away) f.activity.onPause();
                stuck().get(0).task.run();
                noted(site, "install", "1 rc=28");
                if (away) {
                    f.activity.onResume();
                    Handler.deliverReply();
                }
                check(!containsText(f.root(), UiText.t("NEMESIS에 설치를 맡겼습니다.", "NEMESIS is installing it.")), "no promise of a restart");
                said(f, "설치가 아직 끝나지 않았습니다. 출발하기 전에 NEMESIS Manager에서 상태를 확인하세요.", "The install has not finished. Check NEMESIS Manager before you drive.");
                said(f, LATER, "New version available. ");
                reopen(f);
                check(!containsText(f.root(), UiText.t("설치가 아직 끝나지", "The install has not finished")), "shown once");
            }
            // 그 사이에 확인을 눌렀어도 설치의 결과로 남는다. 확인을 취소하면 취소로 남는다.
            installNext(f);
            site.mute = new java.util.concurrent.CountDownLatch(1);
            one(f.root(), UiText.t("업데이트", "Update")).performClick();
            stuck().get(0).task.run();
            noted(site, "install", "1 rc=28");
            noted(site, "check", "1 rc=1");
            // 확인이 아직 진행 중이면 화면을 다시 열어도 경고를 본 적이 없다.
            reopen(f);
            one(f.root(), UiText.t("업데이트", "Update")).performClick();
            answer(false);
            check(updating(f) == null, "a check stops at once");
            noted(site, "check", "1 rc=16");
            site.mute.countDown();
            site.mute = null;
            said(f, "설치가 아직 끝나지 않았습니다.", "The install has not finished.");
            // 거절된 재시도는 이미 대기열에 있는 설치를 대신하지 않는다.
            installNext(f);
            Runnable late = stuck().get(0).task;
            site.exit = 1;
            site.answer = "update_error=queue";
            installNext(f);
            said(f, "NEMESIS가 다른 설치를 처리하고 있습니다.", "NEMESIS is handling another install.");
            said(f, "그때까지 P단에 세워 두세요.", "Stay parked in P until then.");
            check(stuck().size() == 1 && stuck().get(0).task == late, "queue refusal preserves previous timer");
            late.run();
            noted(site, "install", "1 rc=28");
            said(f, "설치가 아직 끝나지 않았습니다.", "The install has not finished.");
            // A refused retry leaves the previously accepted install in flight.
            site.exit = 0;
            site.answer = "update=queued\nseq=8";
            installNext(f);
            late = stuck().get(0).task;
            site.exit = 1;
            site.answer = "update_error=park";
            installNext(f);
            check(stuck().size() == 1 && stuck().get(0).task == late, "a refusal cannot replace the accepted request");
            said(f, "P단과 차속 0을 확인한 뒤", "Park the vehicle and try again");
            f.tab(UiText.label("기록"));
            late.run();
            check(stuck().isEmpty(), "the original deadline ran once");
            reopen(f);
            about(f);
            said(f, "설치가 아직 끝나지 않았습니다.", "The install has not finished.");
            noted(site, "install", "1 rc=28");
            site.exit = 0;
            site.answer = "update=queued\nseq=9";
            installNext(f);
            late.run();
            noted(site, "install", "1 rc=26");
            said(f, "NEMESIS에 설치를 맡겼습니다.", "NEMESIS is installing it.");
        }
        check(stuck().isEmpty(), "nothing is left after the app is closed");
        UiText.select("ko", null);
    }

    /** 카드에 보이는 말을 상황마다 한국어와 영어로 확인한다. */
    private static void updateTexts(int width, boolean english) throws Exception {
        Online site = new Online(NEXT, About.VERSION);
        site.type = -1;
        site.language = english ? "en" : "ko";
        try (Fixture f = new Fixture(width, false, "none", site)) {
            about(f);
            said(f, "앱을 열 때 하루 한 번 새 버전을 확인합니다.", "Checks for a new version once a day");
            askUpdate(f);
            said(f, "인터넷에 연결되어 있지 않습니다. Wi-Fi나 핫스팟에 연결한 뒤 다시 확인하세요. USB 설치는 인터넷 없이", "No internet connection.");
            noted(site, "check", "1 rc=3");
            site.type = 0;
            site.route = Online.MODEM;
            askUpdate(f);
            said(f, "지금은 차량 내장 통신망만 연결되어 있습니다.", "Only the car’s built-in modem is connected.");
            check(site.urls.isEmpty(), "nothing over the modem " + site.urls);
            noted(site, "check", "1 rc=4");
            site.type = 1;
            site.route = Online.WIFI;
            long now = site.now;
            site.now = UpdateNetwork.BUILT - DAY;
            askUpdate(f);
            said(f, "차량 시각이 맞지 않아", "The car’s clock is wrong");
            site.now = now;
            Object[] list = site.pages.get(API), latest = site.pages.get(REPO + "/latest");
            long reset = now / 1000 + 1800;
            site.page(API, 403, "", "X-RateLimit-Remaining", "0", "X-RateLimit-Reset", Long.toString(reset));
            site.page(REPO + "/latest", 503, "");
            askUpdate(f);
            String clock = new java.text.SimpleDateFormat("HH:mm").format(new java.util.Date(reset * 1000));
            said(f, "GitHub 조회 횟수 제한에 걸렸습니다. " + clock + " 이후에", "GitHub’s request limit was reached. Check again after " + clock);
            site.page(API, 200, "{}");
            askUpdate(f);
            said(f, "GitHub에서 설치 파일 정보를 읽지 못했습니다.", "Could not read the release information");
            site.pages.put(API, list);
            askUpdate(f);
            said(f, "새 버전이 있습니다. ", "New version available. ");
            window().dismiss();
            site.pages.put(REPO + "/latest", latest);

            // 취소와 실패는 파일을 설치로 넘기지 않는다.
            String next = UiText.t("   새 버전", "   New");
            askUpdate(f);
            pick(NEXT + next);
            int sent = site.urls.size();
            site.type = 0;
            site.route = Online.MODEM;
            answer(true);
            settle(f);
            said(f, "지금은 차량 내장 통신망만 연결되어 있습니다.", "Only the car’s built-in modem is connected.");
            check(site.urls.size() == sent, "the download asks for the network again");
            noted(site, "get", "1 rc=4");
            site.status += "\nnet_modem=1";
            site.status = site.status.replace("net_modem=0\n", "");
            askUpdate(f);
            check(site.urls.size() == sent + 2, "the option allows the modem");
            window().dismiss();
            site.status = "net_modem=0\ncompat_tier=verified";
            site.type = 1;
            site.route = Online.WIFI;
            site.hold = new java.util.concurrent.CountDownLatch(1);
            askUpdate(f);
            pick(NEXT + next);
            answer(true);
            while (!window().message.toString().contains("%")) Handler.deliverReply();
            answer(false);
            site.hold.countDown();
            settle(f);
            said(f, "취소했습니다.", "Cancelled.");
            noted(site, "get", "1 rc=16");
            site.hold = null;
            site.cut = true;
            askUpdate(f);
            pick(NEXT + next);
            answer(true);
            settle(f);
            said(f, "연결이 끊겼습니다.", "The connection was interrupted.");
            check(containsText(f.root(), UiText.t(LATER, "New version available. ")), "the new version is still named");
            site.cut = false;
            byte[] wrong = site.built.get(NEXT).clone();
            wrong[wrong.length / 2] ^= 1;
            site.page("https://release-assets.githubusercontent.com/" + NEXT, 200, wrong);
            askUpdate(f);
            pick(NEXT + next);
            answer(true);
            settle(f);
            said(f, "받은 파일이 원본과 달라 지웠습니다.", "The file did not match the original and was deleted.");
            noted(site, "get", "1 rc=19");
            site.page("https://release-assets.githubusercontent.com/" + NEXT, 200, site.built.get(NEXT));
            askUpdate(f);
            pick(NEXT + next);
            answer(true);
            settle(f);
            check(window().message.toString().contains(UiText.t("25초 뒤", "in 25 seconds")) && site.installs().isEmpty(), "confirm");
            answer(false);

            // DCore가 거절한 이유. 목록은 UPDATE-WIRING의 계약과 같다.
            String[][] refusals = {{"compat", "등록되지 않은 차량이라", "This vehicle is not registered"}, {"busy", "단풍이 다른 작업을", "Danpung is busy"},
                {"queue", "NEMESIS가 다른 설치를 처리하고 있습니다.", "NEMESIS is handling another install."}, {"restart", "먼저 차량 화면을 다시 시작해야", "The head unit has to restart first."},
                {"park", "P단과 차속 0을 확인한 뒤", "Park the vehicle and try again"}, {"missing", "설치 파일을 넘기는 중에", "Not installed. The file could not"},
                {"space", "차량 저장 공간이 부족합니다.", "Not enough storage"}, {"damaged", "설치 파일을 넘기는 중에", "Not installed. The file could not"},
                {"package", "NEMESIS에서 이 차에 설치할 수 있는 파일인지", "Not installed. NEMESIS did not confirm"}, {"nemesis", "NEMESIS가 1.17.4 이상인지", "Could not confirm NEMESIS 1.17.4"},
                {"settings", "끝나지 않은 설정 변경이", "A settings change is unfinished, or"},
                {"depends", "이 버전에 필요한 NEMESIS 패키지가 없거나 오래되어 설치하지 않았습니다. NEMESIS를 업데이트한 뒤", "Not installed. This version needs a NEMESIS package"}, {"refused", "NEMESIS가 설치를 받지", "NEMESIS did not accept"},
                {"new-word", "설치를 요청하지 못했습니다.", "Could not request the install."}};
            for (String[] refusal : refusals) {
                site.exit = 1;
                site.answer = "update_error=" + refusal[0];
                installNext(f);
                said(f, refusal[1], refusal[2]);
            }
            check(site.installs().size() == refusals.length, "each press asked once");
            noted(site, "install", "1 rc=98");
            String plain = site.status;
            site.status = plain + "\nlp_wrapper=1\nlp_safe=1";
            site.answer = "update_error=park";
            installNext(f);
            said(f, "안전 모드에서는 주차 상태를 확인할 수 없습니다.", "The parked state cannot be checked in Safe mode.");
            check(!containsText(f.root(), UiText.t("P단과 차속 0을 확인한 뒤", "Park the vehicle and try again")), "no advice that cannot help");
            site.status = plain;
            site.actions.remove(site.actions.size() - 1);
            for (int code : new int[] {-1, 0}) {
                site.exit = code;
                site.answer = "";
                installNext(f);
                said(f, "설치 요청의 답을 받지 못했습니다.", "No answer to the install request.");
                noted(site, "install", "1 rc=27");
            }

            // 앱이 설치를 막는 상태에서는 DCore에 요청하지 않는다.
            int asked = site.installs().size();
            site.status = "net_modem=0\ncompat_tier=compat";
            askUpdate(f);
            pick(NEXT + next);
            check(window().positiveText == null && window().message.toString().contains(UiText.t("등록되지 않은 차량이라", "This vehicle is not registered")), "unregistered car");
            site.status = "net_modem=0\ncompat_tier=verified";
            f.activity.testPackages.versions.put("com.nemesis.manager", "1.17.3");
            askUpdate(f);
            pick(NEXT + next);
            check(window().positiveText == null && window().message.toString().contains(UiText.t("NEMESIS 1.17.4 이상이 필요합니다", "needs NEMESIS 1.17.4")), "old NEMESIS");
            f.activity.testPackages.versions.put("com.nemesis.manager", "1.17.4");
            askUpdate(f);
            pick(NEXT + next);
            site.status = "net_modem=0\ncompat_tier=compat";
            answer(true);
            settle(f);
            said(f, "등록되지 않은 차량이라", "This vehicle is not registered");
            check(site.installs().size() == asked, "nothing was asked " + site.installs());

            // 연결이 없어도 받아 둔 버전은 설치할 수 있다.
            site.status = "net_modem=0\ncompat_tier=verified";
            site.type = -1;
            site.exit = 0;
            site.answer = "update=queued\nseq=9";
            askUpdate(f);
            check(window().title.toString().contains(UiText.t("받아 둔 버전은 설치할 수 있습니다.", "You can still install a downloaded version."))
                    && window().items.length == 1, "saved versions offline " + window().title);
            pick(NEXT);
            answer(true);
            settle(f);
            said(f, "NEMESIS에 설치를 맡겼습니다.", "NEMESIS is installing it.");
            check(site.installs().size() == asked + 1, "installed offline");
        }
        // 시험판은 같은 번호의 정식판이 나와도 최신이 아니다. 정식판과, 더 이전 정식판만 있을 때의 시험판은 최신이다.
        for (String[] now : new String[][] {{About.VERSION, "fast-test"}, {About.VERSION, "official-release"}, {"1.0.3-r4", "fast-test"}}) {
            site = new Online(now[0]);
            site.language = english ? "en" : "ko";
            site.status += "\nbuild_tier=" + now[1];
            boolean trial = now[0].equals(About.VERSION) && "fast-test".equals(now[1]);
            String korean = "같은 번호의 시험판이 설치되어 있습니다. 정식판은 USB로 설치하세요.", other = "A test build with the same number is installed. Install the official release from USB.";
            try (Fixture f = new Fixture(width, false, "none", site)) {
                about(f);
                askUpdate(f);
                if (trial) said(f, korean, other);
                else said(f, "최신 버전입니다. (" + About.VERSION + ")", "Up to date. (" + About.VERSION + ")");
                check((window().title + "").contains(UiText.t(korean, other)) == trial, "list title " + window().title);
                if (now[0].equals(About.VERSION)) {
                    pick(About.VERSION);
                    check(window().message.toString().equals(trial ? UiText.t(korean, other) : UiText.t("지금 설치된 버전입니다.", "This version is installed now."))
                            && window().positiveText == null, "the same number " + window().message);
                }
            }
        }
        // 최신이라는 말은 확인했을 때만 한다. 설치 뒤에는 다시 시작을 기다린다고 알린다.
        site = new Online(About.VERSION);
        site.type = -1;
        site.language = english ? "en" : "ko";
        try (Fixture f = new Fixture(width, false, "none", site)) {
            site.type = 1;
            about(f);
            askUpdate(f);
            said(f, "최신 버전입니다. (" + About.VERSION + ")", "Up to date. (" + About.VERSION + ")");
            window().dismiss();
            site.page(REPO + "/latest", 503, "");
            askUpdate(f);
            said(f, "최신 버전인지 확인하지 못했습니다.", "Could not confirm the newest version.");
            window().dismiss();
            for (String pending : new String[] {"0", "unknown", "1"}) {
                f.release = "build=0.9.7-r4\nreboot_pending=" + pending;
                f.activity.onPause();
                f.activity.onResume();
                Handler.deliverReply();
                check(containsText(f.root(), UiText.t("설치했습니다. 다시 시작하면 적용됩니다.", "Installed. Restart to apply it.") + " (" + About.VERSION + ")") == "1".equals(pending), "restart " + pending);
            }
        }
        UiText.select("ko", null);
    }

    private static void said(Fixture f, String ko, String en) {
        check(containsText(f.root(), UiText.t(ko, en)), "expected '" + UiText.t(ko, en) + "'");
    }

    private static void installNext(Fixture f) throws Exception {
        askUpdate(f);
        pick(NEXT);
        answer(true);
        settle(f);
    }

    /** 나머지 경우. 이전 NEMESIS에서는 받기까지만 되고, 읽지 못한 상태와 바뀐 파일, 닫힌 앱에서 멈춘다. */
    private static void updateLimits(int width) throws Exception {
        Online site = new Online(NEXT);
        site.type = -1;
        site.nemesis = "1.17.3";
        try (Fixture f = new Fixture(width, false, "none", site)) {
            site.type = 1;
            about(f);
            askUpdate(f);
            pick(NEXT);
            check("받기".contentEquals(window().positiveText) && window().message.toString().contains("NEMESIS 1.17.4 이상이 필요합니다"), "download with an old NEMESIS");
            answer(true);
            settle(f);
            check(window().positiveText == null, "but no install");
            f.activity.testPackages.versions.clear();
            askUpdate(f);
            pick(NEXT);
            check(window().positiveText == null, "unknown NEMESIS");
            f.activity.testPackages.versions.put("com.nemesis.manager", "1.17.4");

            // GitHub의 파일이 바뀌었으면 받아 둔 것으로 치지 않는다.
            site.built.put(NEXT, zip("other", "file"));
            site.publish();
            askUpdate(f);
            check((NEXT + "   새 버전").contentEquals(window().items[0]), "another digest is not the saved file");
            site.built.put(NEXT, release(NEXT));
            site.publish();

            site.stateExit = 1;
            askUpdate(f);
            pick(NEXT);
            check(window().positiveText == null && window().message.toString().startsWith("차량 상태를 읽지 못했습니다."), "unreadable state is not an unregistered car");
            site.stateExit = 0;

            // 화면에서 벗어난 동안 끝난 확인은 창을 열지 않는다.
            one(f.root(), "업데이트").performClick();
            f.activity.onPause();
            android.app.AlertDialog last = android.app.AlertDialog.last;
            settle(f);
            check(android.app.AlertDialog.last == last && !last.isShowing(), "no window over another app");
            check(site.installs().isEmpty(), "nothing was installed");
        }
        site = new Online(NEXT);
        site.type = -1;
        Fixture f = new Fixture(width, false, "none", site);
        site.type = 1;
        about(f);
        askUpdate(f);
        pick(NEXT);
        site.hold = new java.util.concurrent.CountDownLatch(1);
        answer(true);
        while (!window().message.toString().contains("%")) Handler.deliverReply();
        f.close();
        site.hold.countDown();
        Handler.deliverReply();
        check(updating(f) == null && site.installs().isEmpty() && android.app.AlertDialog.last.dismissed, "closing the app stops the download");
    }

    /** 이전 NEMESIS에서도 설치된 버전과 확인하지 않은 버전은 받지 않는다. 받을 수 있는 이전 버전은 잃는 것을 먼저 알린다. */
    private static void oldNemesis(int width) throws Exception {
        Online site = new Online(NEXT, About.VERSION, "1.0.2-r7", "0.9.9-r5");
        site.nemesis = "1.17.3";
        site.type = -1;
        try (Fixture f = new Fixture(width, false, "none", site)) {
            site.type = 1;
            about(f);
            askUpdate(f);
            pick(About.VERSION);
            check(window().positiveText == null && "지금 설치된 버전입니다.".contentEquals(window().message), "the installed version is not downloaded");
            askUpdate(f);
            pick("이전 버전 더 보기");
            pick("0.9.9-r5");
            check(window().positiveText == null && window().message.toString().startsWith("설정을 안전하게 되돌릴 수 있는지"), "a version that can never be installed");
            askUpdate(f);
            pick("1.0.2-r7");
            String said = window().message.toString();
            check("받기".contentEquals(window().positiveText) && said.startsWith("앱에서 설치하려면 NEMESIS 1.17.4 이상이 필요합니다.")
                    && said.contains("설정 6개를 잃습니다.") && said.contains("꺼 둔 공조가 다시 켜집니다."), "losses before the download " + said);
            check(said.endsWith(" MB.") && !said.contains("다시 묻습니다"), "no question is promised " + said);
        }
    }

    /** 앱을 나간 동안 나온 결과는 돌아왔을 때 보이고, 본 뒤에 다시 나갔다 오면 지워진다. */
    private static void resultsWhileAway(int width) throws Exception {
        String[][] answers = {{"update_error=park", "P단과 차속 0을 확인한 뒤"}, {"update_error=settings", "끝나지 않은 설정 변경이"},
            {"update_error=queue", "NEMESIS가 다른 설치를 처리하고"}, {"", "설치가 시작됐을 수 있으니 NEMESIS Manager에서 확인하세요."}, {null, "연결이 끊겼습니다."}};
        for (String[] answer : answers) {
            Online site = new Online(NEXT, About.VERSION);
            site.type = -1;
            try (Fixture f = new Fixture(width, false, "none", site)) {
                site.type = 1;
                about(f);
                askUpdate(f);
                pick(NEXT);
                site.cut = answer[0] == null;
                java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
                if (site.cut) site.hold = gate;
                answer(true);
                if (!site.cut) {
                    settle(f);
                    site.exit = answer[0].isEmpty() ? -1 : 1;
                    site.answer = answer[0];
                    site.mute = gate;
                    answer(true);
                }
                f.activity.onPause();
                gate.countDown();
                settle(f);
                site.mute = null;
                for (boolean first : new boolean[] {true, false}) {
                    f.activity.onResume();
                    Handler.deliverReply();
                    check(containsText(f.root(), answer[1]) == first, (first ? "shown after returning: " : "cleared once seen: ") + answer[1]);
                    f.activity.onPause();
                }
            }
        }
    }

    /** 숨긴 작업은 끝나도 창을 열지 않는다. 확인을 취소하면 차량 상태의 답을 기다리지 않는다. */
    private static void hiddenJobs(int width) throws Exception {
        Online site = new Online(NEXT, About.VERSION);
        site.type = -1;
        try (Fixture f = new Fixture(width, false, "none", site)) {
            site.type = 1;
            about(f);
            one(f.root(), "업데이트").performClick();
            answer(true);
            f.tab("공통 설정");
            android.app.AlertDialog last = android.app.AlertDialog.last;
            settle(f);
            check(android.app.AlertDialog.last == last && last.dismissed, "a hidden check opens no list");
            about(f);
            one(f.root(), LATER);
            askUpdate(f);
            pick(NEXT);
            site.hold = new java.util.concurrent.CountDownLatch(1);
            answer(true);
            while (!window().message.toString().contains("%")) Handler.deliverReply();
            answer(true);
            f.tab("공통 설정");
            last = android.app.AlertDialog.last;
            site.hold.countDown();
            settle(f);
            check(android.app.AlertDialog.last == last && last.dismissed, "a hidden download opens no install window");
            about(f);
            one(f.root(), NEXT + " 받기를 마쳤습니다. 설치하려면 ‘업데이트’에서 고르세요.");

            site.mute = new java.util.concurrent.CountDownLatch(1);
            int before = site.actions.size();
            one(f.root(), "업데이트").performClick();
            check("새 버전을 확인하고 있습니다.".contentEquals(window().message), "waiting for the car");
            while (site.actions.size() == before) Thread.sleep(1);
            answer(false);
            check(updating(f) == null && containsText(f.root(), LATER), "cancelled at once");
            before = site.urls.size();
            java.util.concurrent.CountDownLatch silent = site.mute;
            site.mute = null;
            askUpdate(f);
            check(LATER.contentEquals(window().title), "the next press works while the first answer is missing");
            window().dismiss();
            silent.countDown();
            Handler.deliverReply();
            check(site.urls.size() == before + 2 && android.app.AlertDialog.last.dismissed && containsText(f.root(), LATER), "the late answer changes nothing " + site.urls);
        }
    }

    /** 받는 동안 모뎀 옵션을 끄면 나머지를 받지 않는다. 옵션을 읽지 못한 것은 꺼진 것과 다르게 말한다. */
    private static void modemOption(int width) throws Exception {
        for (boolean english : new boolean[] {false, true}) for (String option : new String[] {"net_modem=0", "net_modem=unknown", null}) {
            Online site = new Online(NEXT, About.VERSION);
            site.language = english ? "en" : "ko";
            site.type = -1;
            site.againMs = 0;
            site.status = "net_modem=1\ncompat_tier=verified";
            try (Fixture f = new Fixture(width, false, "none", site)) {
                site.type = 0;
                site.route = Online.MODEM;
                about(f);
                askUpdate(f);
                pick(NEXT);
                site.hold = new java.util.concurrent.CountDownLatch(1);
                answer(true);
                while (!window().message.toString().contains("%")) Handler.deliverReply();
                if (option == null) site.stateExit = 1; else site.status = option + "\ncompat_tier=verified";
                site.hold.countDown();
                settle(f);
                boolean off = "net_modem=0".equals(option);
                String ko = off ? "가 꺼져 있어 사용하지 않았습니다." : "써도 되는지 확인하지 못해", en = off ? "is off in NEMESIS." : "Could not tell whether the car’s built-in modem may be used";
                said(f, ko, en);
                String[] parts = new java.io.File(site.files, "update").list((folder, name) -> name.endsWith(".part"));
                check(parts.length == 1 && new java.io.File(site.files, "update/" + parts[0]).length() < site.built.get(NEXT).length, "the rest was not received");
                // 처음부터 읽지 못한 때도 같다.
                int sent = site.urls.size();
                askUpdate(f);
                said(f, ko, en);
                check(site.urls.size() == sent, "nothing over the modem");
                // Wi-Fi로 바꾸면 받던 데서 이어진다.
                site.type = 1;
                site.route = Online.WIFI;
                site.stateExit = 0;
                askUpdate(f);
                pick(NEXT);
                answer(true);
                settle(f);
                check(window().title.toString().startsWith(NEXT) && window().positiveText != null, "finished over Wi-Fi " + window().title);
            }
        }
        UiText.select("ko", null);
    }

    /** 다시 시작을 기다리는 동안에는 확인한 뒤에도 그 사실을 알리고, DCore가 거절할 설치를 묻지 않는다. */
    private static void restartPending(int width) throws Exception {
        String pending = "설치했습니다. 다시 시작하면 적용됩니다. (" + About.VERSION + ")", first = "먼저 차량 화면을 다시 시작해야 합니다. 다시 시작한 뒤 시도하세요.";
        for (boolean newer : new boolean[] {true, false}) {
            Online site = newer ? new Online(NEXT, About.VERSION) : new Online(About.VERSION);
            site.type = -1;
            site.status += "\nreboot_pending=1";
            try (Fixture f = new Fixture(width, false, "none", site)) {
                f.release = "build=0.9.7-r4\nreboot_pending=1";
                f.activity.onPause();
                f.activity.onResume();
                Handler.deliverReply();
                site.type = 1;
                about(f);
                one(f.root(), pending);
                askUpdate(f);
                one(f.root(), (newer ? LATER : "최신 버전입니다. (" + About.VERSION + ")") + "\n" + pending);
                if (!newer) continue;
                pick(NEXT);
                String said = window().message.toString();
                check("받기".contentEquals(window().positiveText) && said.startsWith(first) && !said.contains("다시 묻습니다"), "download before the restart " + said);
                answer(true);
                settle(f);
                check(window().positiveText == null && first.contentEquals(window().message), "no install before the restart " + window().message);
                check(site.installs().isEmpty(), "nothing was asked");
            }
        }
    }

    /**
     * 앱을 열고, 확인하고, 받고, 설치를 누르는 일을 실제 Bridge와 DCore로 한 번 한다. tests/core/test_update_path.py가 차량과 같은 경로에
     * DCore와 시험용 nemesis를 두고 부른다. 화면에 보인 말을 적어 주고 판정은 부른 쪽이 한다.
     */
    private static void path(String version, boolean modem, String archive) throws Exception {
        Handler.patience = 90;
        Online site = new Online(new java.io.File("/data/data/kr.danpung.manager/files"), true, version, About.VERSION);
        if (archive != null) {
            site.built.put(version, java.nio.file.Files.readAllBytes(new java.io.File(archive).toPath()));
            site.publish();
        }
        site.type = -1;
        try (Fixture f = new Fixture(1920, false, "none", site)) {
            for (Object[] part : new Object[][] {{"bridge", new Bridge()}, {"stopBridge", null}}) {
                Field field = MainActivity.class.getDeclaredField((String) part[0]);
                field.setAccessible(true);
                field.set(f.activity, part[1]);
            }
            f.activity.onPause();
            f.activity.onResume();
            Handler.deliverReply();
            about(f);
            card(f, "opened");
            site.type = modem ? 0 : 1;
            site.route = modem ? Online.MODEM : Online.WIFI;
            askUpdate(f);
            System.out.println("requests=" + site.urls.size());
            if (!site.urls.isEmpty()) {
                pick(version);
                answer(true);
                settle(f);
                check(window().title.toString().startsWith(version + "  ·  설치"), "asked again before the install: " + window().title);
                line("window", window().message);
                if (window().positiveText != null) {
                    answer(true);
                    settle(f);
                }
            }
            card(f, "ko");
            UiText.select("en", null);
            Field update = MainActivity.class.getDeclaredField("update");
            update.setAccessible(true);
            ((AppUpdate) update.get(f.activity)).render();
            card(f, "en");
        }
    }

    private static void line(String name, CharSequence text) { System.out.println(name + "=" + text.toString().replace('\n', ' ')); }

    /** 업데이트 카드에 지금 보이는 말. */
    private static void card(Fixture f, String name) throws Exception {
        Field field = MainActivity.class.getDeclaredField("updateLine");
        field.setAccessible(true);
        CharSequence text = ((TextView) field.get(f.activity)).getText();
        check(containsText(f.root(), text.toString()), "the card is on the screen");
        line(name, text);
    }

    /** 정해 둔 단어는 모두 두 언어의 말이 있고, 모르는 단어도 빈 말이 되지 않는다. */
    private static void updateWords() {
        String[] words = {"current", "trial", "unknown", "queued", "unfinished", "unanswered", "state", "offline", "modem", "modem_unknown", "restart", "clock", "refused", "timeout", "connection", "trust",
            "cancelled", "damaged", "package", "differs", "space", "write", "vehicle", "nemesis", "installed", "unchecked"};
        String[] refusals = {"compat", "busy", "queue", "restart", "park", "missing", "space", "damaged", "depends", "package", "nemesis", "settings", "refused"};
        String[] notices = {"older", "no_updater", "settings_lost", "climate_on", "climate_off", "guidance_lost", "settings_newer", "unlisted", "unsure", "absent"};
        StatusModel car = StatusModel.parse("compat_tier=verified");
        List<String> ko = new ArrayList<>(), en = new ArrayList<>();
        for (List<String> out : Arrays.asList(ko, en)) {
            UiText.select(out == en ? "en" : "ko", null);
            for (String word : words) {
                out.add(AppUpdate.reason(word));
                check(!AppUpdate.reason(word).equals(AppUpdate.reason("?")), "own text for " + word);
            }
            for (String word : refusals) {
                out.add(AppUpdate.refusal(word, car));
                check(!AppUpdate.refusal(word, car).equals(AppUpdate.refusal("?", car)), "own text for refusal " + word);
            }
            for (String word : notices) out.add(AppUpdate.notice(word));
            out.add(AppUpdate.reason("?"));
            out.add(AppUpdate.refusal("", car));
        }
        UiText.select("ko", null);
        for (int i = 0; i < ko.size(); i++) check(ko.get(i).matches("(?s).*[가-힣].*") && !en.get(i).matches("(?s).*[가-힣].*") && en.get(i).length() > 10, "two languages: " + en.get(i));
        for (String text : en) check(!text.toLowerCase(java.util.Locale.ROOT).contains("signature"), "a digest is not a signature");
        for (String text : ko) check(!text.contains("서명"), "지문은 서명이 아니다");
    }

    private static void adapter() {
        MainActivity activity = new MainActivity();
        AppUpdate update = new AppUpdate(activity, new Bridge(action -> response("build=x\njob=none\nnet_modem=0"), 5000));
        AppNetwork off = new AppNetwork(activity, update.new Modem(StatusModel.parse("net_modem=0"))),
                on = new AppNetwork(activity, update.new Modem(StatusModel.parse("net_modem=1")));
        check(off.type() == -1 && !off.modemAllowed() && on.modemAllowed(), "no network");
        update.againMs = 0;
        check(!on.modemAllowed(), "the option is read again");
        activity.testNetwork.active = new android.net.NetworkInfo(1, false);
        check(off.type() == -1, "not connected yet");
        activity.testNetwork.active = new android.net.NetworkInfo(9, true);
        check(off.type() == 9, "type of the active network");
    }

    public static void main(String[] args) throws Exception {
        evReceiver();
        String bothCoolFirst = "v2:stepper:TEMP_DRV,DUAL,STEER_HEAT,VENT_DRV,HEAT_DRV:TEMP_PASS,FAN_DIR,VENT_PASS,HEAT_PASS";
        String phoneOrder = "v2:stepper:TEMP_DRV,DUAL,STEER_HEAT,HEAT_DRV,VENT_DRV:TEMP_PASS,FAN_DIR,VENT_PASS,HEAT_PASS";
        ClimateLayoutSpec bothSeats = ClimateLayoutSpec.parseStrict(bothCoolFirst);
        check(bothCoolFirst.equals(bothSeats.toWireSpec())
                && phoneOrder.equals(bothSeats.copy().forEditor().toWireSpec())
                && phoneOrder.equals(ClimateLayoutSpec.parseStrict(phoneOrder).forEditor().toWireSpec()),
                "same requested order on both front seats uses the corresponding side on the phone");
        ClimateLayoutSpec pair = ClimateLayoutSpec.parseStrict("v2:stepper:-:VENT_PASS,HEAT_PASS,AC,DUAL,HEAT_RR");
        check(pair.moveDown(false, 0)
                && "v2:stepper:-:AC,VENT_PASS,HEAT_PASS,DUAL,HEAT_RR".equals(pair.toWireSpec()),
                "keep the two buttons of one AA property together");
        String raw = "v2:compact:VENT_DRV,AC,HEAT_PASS,DUAL:VENT_PASS,HEAT_RR,HEAT_DRV";
        ClimateLayoutSpec stored = ClimateLayoutSpec.parseStrict(raw);
        ClimateLayoutSpec editor = stored.copy().forEditor();
        check(raw.equals(stored.toWireSpec()) && ClimateLayoutSpec.isValidSpec(raw)
                && "v2:compact:HEAT_DRV,VENT_DRV,AC,VENT_PASS,HEAT_PASS,DUAL:HEAT_RR".equals(editor.toWireSpec()),
                "read old layouts unchanged and preview the actual AA slot order");
        check(!editor.moveUp(true, 1) && editor.moveUp(true, 4) && editor.moveDown(true, 1)
                && "v2:compact:VENT_PASS,HEAT_PASS,HEAT_DRV,VENT_DRV,AC,DUAL:HEAT_RR".equals(editor.toWireSpec())
                && editor.swapRail(true, 1) && !editor.moveDown(false, 1)
                && "v2:compact:HEAT_DRV,VENT_DRV,AC,DUAL:HEAT_RR,VENT_PASS,HEAT_PASS".equals(editor.toWireSpec()),
                "move whole seat pairs in both directions and across rails");
        check(editor.remove(false, 1) && !editor.addToRail(true, "VENT_PASS")
                && editor.addToRail(false, "VENT_PASS") && editor.replaceOnRail(false, "SMART_SEAT_PASS")
                && "v2:compact:HEAT_DRV,VENT_DRV,AC,DUAL:HEAT_RR,SMART_SEAT_PASS".equals(editor.toWireSpec()),
                "allow a single control, keep partner together, replace both with smart seat");
        String right = "v2:stepper:-:HEAT_PASS,VENT_PASS,AC,DUAL,HEAT_RR";
        check(ClimateLayoutSpec.parseStrict(right).forEditor().toWireSpec().equals(
                "v2:stepper:-:VENT_PASS,HEAT_PASS,AC,DUAL,HEAT_RR"), "passenger cool precedes heat");
        java.net.URL.setURLStreamHandlerFactory(protocol -> !protocol.startsWith("http") ? null : new java.net.URLStreamHandler() {
            @Override protected java.net.URLConnection openConnection(java.net.URL url) { throw new AssertionError("a test went online"); }
            @Override protected java.net.URLConnection openConnection(java.net.URL url, java.net.Proxy proxy) { return openConnection(url); }
        });
        if (args.length > 2 && "path".equals(args[0])) {
            path(args[1], "modem".equals(args[2]), args.length > 3 ? args[3] : null);
            return;
        }
        release103();
        patchCounts();
        check(args.length == 0 || (args.length == 1 && Arrays.asList("polling", "modes", "update", "colors").contains(args[0])),
                "expected polling, modes, update or colors");
        if (args.length == 0 || "colors".equals(args[0])) for (int width : new int[]{800, 1920}) {
            windowColors(width);
            missingParts(width);
            daylight(width, () -> {
                guidance(width, false);
                newFeatures(width);
                tunnelControls(width);
                projectionClimate(width, true);
                modeControls(width);
                climateAndBuild(width);
                patchCard(width);
                probeCard(width);
                parkRefusal(width);
            });
        }
        if (args.length == 0 || "modes".equals(args[0])) {
            for (int width : new int[]{800, 1280, 1920}) {
                guidance(width, false);
                guidance(width, true);
                System.out.println("guidance passed ko/en width=" + width);
            }
        }
        for (int width : new int[]{1920, 1280, 800}) {
            if (args.length == 0 || "polling".equals(args[0])) {
                polling(width, true);
                polling(width, false);
                queuedDuringRead(width);
                System.out.println("polling passed width=" + width);
            }
            if (args.length == 0 || "modes".equals(args[0])) {
                oddRows(width);
                fullStoreNote(width);
                newFeatures(width);
                delayedNotice(width);
                tunnelControls(width);
                appearanceAndExamples(width);
                projectionClimate(width, false);
                projectionClimate(width, true);
                modeControls(width);
                climateAndBuild(width);
                patchCard(width);
                probeCard(width);
                parkRefusal(width);
                System.out.println("CarPlay and developer controls passed width=" + width);
            }
            if (args.length == 0 || "update".equals(args[0])) {
                updateWords();
                adapter();
                dailyCheck(width);
                updateSteps(width);
                updateRecords(width, false);
                updateRecords(width, true);
                olderVersions(width, false);
                olderVersions(width, true);
                withdrawnVersion(width, false);
                withdrawnVersion(width, true);
                checkedDuringInstall(width, false);
                checkedDuringInstall(width, true);
                stuckInstall(width, false);
                stuckInstall(width, true);
                for (boolean en : new boolean[]{false, true}) for (boolean cut : new boolean[]{false, true}) {
                    downloadDuringInstall(width, en, cut, true);
                    downloadDuringInstall(width, en, cut, false);
                }
                updateTexts(width, false);
                updateTexts(width, true);
                updateLimits(width);
                oldNemesis(width);
                resultsWhileAway(width);
                hiddenJobs(width);
                modemOption(width);
                restartPending(width);
                System.out.println("updates passed ko/en width=" + width);
            }
        }
        // 업데이트 시험은 늦은 답을 남길 수 있어 마지막에 지난다.
        if (args.length == 0 || "colors".equals(args[0])) for (int width : new int[]{800, 1920}) daylight(width, () -> {
            updateSteps(width);
            updateLimits(width);
        });
    }
}
