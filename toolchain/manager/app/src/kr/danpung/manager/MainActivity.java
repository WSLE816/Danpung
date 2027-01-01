package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Sections 기록, 공통 설정, CarPlay, Android Auto, 진단, 시나리오, 설정 관리, 정보 over DCore ctl. Every value it sends is one of the
 *  fixed strings or strictly validated specs below. Danpung LivePatch: NEMESIS Manager installs and removes; the app can
 *  download an update and hand it to NEMESIS. It adapts cleanly to both ultrawide (1920x720) and 8"/4:3/compact (800x480, 1024x768) head-unit screens. */
public final class MainActivity extends Activity {
    private static final long[] JOB_POLL_MS = {150L, 300L, 500L, 1000L};
    private static final int COMPACT_BREAKPOINT_DP = 1120;
    private static final int VERY_COMPACT_BREAKPOINT_DP = 640;
    private static final String TAG_PRESET_GRID = "dp_preset_grid";
    private static final String[] TABS = {"기록", "공통 설정", "CarPlay", "Android Auto", "진단", "시나리오", "설정 관리", "정보"};
    private static final int RECORD_TAB = 0, COMMON_TAB = 1, CARPLAY_TAB = 2, AUTO_TAB = 3,
            DIAG_TAB = 4, SCENARIO_TAB = 5, MANAGE_TAB = 6, ABOUT_TAB = 7;
    // Compare with 1.0.4. A tab with both new and updated features highlights the former.
    static final int NEW = 1, MOD = 2;
    private static final int[] TAB_CHANGES = {0, NEW, MOD, NEW, NEW, NEW, 0, MOD};

    private static String announcement(int change) {
        return change == NEW ? t(" · 새 기능", " · New feature")
                : change == MOD ? t(" · 수정된 기능", " · Modified feature") : "";
    }

    private Drawable marker(int change) {
        return change == 0 ? null : DanpungIcons.marker(dp(19), change == NEW, compactLayout);
    }

    void markChange(TextView view, int change, Drawable accent) {
        view.setCompoundDrawablesWithIntrinsicBounds(accent, null, marker(change), null);
        view.setCompoundDrawablePadding(dp(6));
        if (change != 0) view.setContentDescription(view.getText() + announcement(change));
    }

    /** Under each section name until DCore ctl answers; render() replaces the ones that show a state. */
    private static final String[] TAB_NOTES = {"확인 중", "확인 중", "확인 중", "확인 중", "차선 · 연결 · 상태 · 무결성", "연결 전환 시험",
        "확인 중", "라이선스와 크레디트"};
    /** 순정 진입 거리와 기본 설정값은 350 m다. */
    private static final int[] PRESETS = {100, 350, 500, 1000};
    /** the densities the AA side layout accepts (DanpungAaSide), default 216. */
    private static final String[] AA_DPI = {"240", "216", "200", "180", "160"};
    private static final int[] PREVIEW_DPI_VALUES = {0, 240, 216, 200, 180, 160};
    private static final String[] CP_SCALE_VALUES = {"85", "92", "100", "108", "115"};
    private static final String[] CP_SCALE_LABELS = {"작게 85%", "약간 작게 92%", "표준 100%", "약간 크게 108%", "크게 115%"};
    private static final String[] CP_DOCK_VALUES = {"auto", "bottom", "left"};
    private static final String[] CP_DOCK_LABELS = {"자동", "하단 독", "좌측 독"};
    private static final String[] CP_FPS_VALUES = {"60", "30"};
    private static final String[] CP_FPS_LABELS = {"60 FPS", "30 FPS"};
    private static final String[] CP_NAV_DB_VALUES = {"0", "3", "6", "9", "12"};
    private static final String[] CP_NAV_DB_LABELS = {"0 dB", "-3 dB", "-6 dB", "-9 dB", "-12 dB"};
    private static final String[] SYMPTOMS = {"연결 실패", "차선 없음", "게이지", "기타", "소리 문제"};
    private static final int[] SYMPTOM_COLORS = {
        DanpungColors.CRIMSON, DanpungColors.AMBER, DanpungColors.AMBER,
        DanpungColors.TEXT_MUTED, DanpungColors.SKY
    };
    private static final String[] DIAG_LABELS = {"차선", "연결", "동글", "공조", "상태", "무결성", "LivePatch"};
    private static final String[] DIAG_ACTIONS = {"diag lanes", "diag conn", "diag wifi", "diag climate", "diag health", "diag integrity", "livepatch-status"};
    private static String diagnosticHint() {
        return t("연결  ·  최근 복귀 경과와 화면 상태\n공조  ·  좌석별 상태와 버튼 제어 조건\n동글  ·  USB Wi-Fi 사양과 수신 정책\n무결성  ·  패치 적용 상태와 순정 파일 비교",
                 "Link  ·  Latest return and screen status\nClimate  ·  Seats and button availability\nWi-Fi  ·  USB adapter and connection policy\nIntegrity  ·  Applied patches and original files");
    }
    private static final String[] D_MODULES = {
        "D", "DCore", "DCorectl", "DHealth", "DLogd", "DClimate", "DCarPlay", "DLanes", "DAA"
    };
    private static final String[][] PATTERNS = {{"a", "막대"}, {"b", "거리"}, {"c", "함께"}, {"d", "남은 거리"},
        {"e", "보조 화살표"}, {"f", "보조 거리"}, {"g", "옆길"}, {"h", "눈금"}, {"i", "차로 수"}, {"j", "빈 차로"}, {"k", "짝 화살표"}, {"l", "덫 막대"}, {"all", "전체"}};
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private final Bridge bridge = new Bridge();
    /** DCore ctl takes no lock for mark, so a mark never waits for the call in flight. One that waits for a mark sends its age. */
    private final Bridge markBridge = new Bridge();
    /** Nor for pattern-stop: the way out of a test must not wait for job-status or a slow setting. */
    private final Bridge stopBridge = new Bridge();
    private final List<View> actions = new ArrayList<View>();
    private final List<View> needStatus = new ArrayList<View>();
    private final List<View> jobActions = new ArrayList<View>();
    private boolean controlsLocked;
    private Runnable batchAfterRead;
    /** The switch rows: button, the setting it shows, its switch drawable. */
    private final List<Button> toggleRows = new ArrayList<Button>();
    private final List<String> toggleKeys = new ArrayList<String>();
    private final List<SwitchDrawable> toggleLooks = new ArrayList<SwitchDrawable>();
    private int viewportWidthDp;
    private int viewportHeightDp;
    private int rawPanelWidthPx;
    private int rawPanelHeightPx;
    private boolean compactLayout;
    private boolean veryCompactLayout;
    private boolean compactHeroDisplay;
    private ClimateLayoutSpec.DisplayProfile displayProfile =
            ClimateLayoutSpec.DisplayProfile.resolve(1920, 720, "");
    private TextView aboutBuild;
    private TextView aboutIdentity, updateLine;
    private TextView diagnosticBuild;
    /** Header: the build under the name, a recording pill and a mode pill. */
    private TextView headerBuild;
    private TextView recordPill;
    private TextView modePill;
    private final LinearLayout[] pages = new LinearLayout[TABS.length];
    /** The section list on the left. The name is the first line of each, so a press finds it by name. */
    private final Button[] tabs = new Button[TABS.length];
    private final List<String> queue = new ArrayList<String>();
    /** Waiting marks and their press times, one per kind of press, so a short list. */
    private final Map<String, Long> marks = new LinkedHashMap<String, Long>();
    private String markSending;
    private StatusModel status = StatusModel.parse("");
    private boolean statusValid;
    private boolean statusFailureShown;
    private final WhatsNew news = new WhatsNew(this);
    private final RouteEditor routes = new RouteEditor(this, new Bridge());
    private final AppUpdate update = new AppUpdate(this, new Bridge());
    private TextView navSelection;
    /** 떠 있는 창. 낮과 밤이 바뀌면 새 색으로 다시 칠한다. */
    private final List<DanpungWindow> windows = new ArrayList<DanpungWindow>();
    private AlertDialog wifiNotice;
    private AlertDialog languageDialog;
    private boolean wifiNoticeShown;
    private boolean manualWifiGuide;
    private StatusModel unreadJob;
    /** This instance read the finished job. Stops a loop when DCore ctl cannot keep its read marker. */
    private boolean jobAnswered;
    private TextView stateLine;
    private TextView laneLine, unsavedLine, spaceLine, incidentNotice;
    private LinearLayout laneTile, unsavedTile, spaceTile;
    private LinearLayout spaceBarTrack;
    private View spaceBarFill, spaceBarRest;
    private Button recordStart, recordSave;
    private TextView speedState, fixedState;
    private final String[] navNotes = TAB_NOTES.clone();
    private ScrollView resultScroll;
    private TextView resultOutput;
    private final String[] tabResultText = {"", "", "", "", "", "", "", ""};
    private final boolean[] tabResultComplete = new boolean[TABS.length];
    private final boolean[] tabResultFault = new boolean[TABS.length];
    private boolean watchingJob;
    private boolean suppressUnreadJobBanner;
    private TextView distanceLine;
    private TextView bootNotice, releaseRead, laneCaption;
    private GuidanceDiagram laneDiagram;
    private GuidanceExamples commonExamples;

    StatusModel previewStatus() { return statusValid ? status : StatusModel.parse(""); }
    private TextView arFixedValueLine;
    private Button speedToggle;
    private Button roundToggle;
    private TextView roundExampleLine;
    private TextView lowLine;
    private TextView highLine;
    private final Button[] arPresetButtons = new Button[PRESETS.length];
    private MapleSliderView arDistSlider;
    private ArSpeedCurveView arCurveView;
    private TextView arLowKmhVal, arLowMVal, arHighKmhVal, arHighMVal;
    private Button arFixedMinusBtn;
    private Button arFixedPlusBtn;
    private Button arLowKmhMinusBtn;
    private Button arLowKmhPlusBtn;
    private Button arLowMMinusBtn;
    private Button arLowMPlusBtn;
    private Button arHighKmhMinusBtn;
    private Button arHighKmhPlusBtn;
    private Button arHighMMinusBtn;
    private Button arHighMPlusBtn;
    private LinearLayout arDraftBar;
    private TextView arDraftHintLine;
    private Button arCancelButton;
    private Button arApplyButton;
    private int savedArDistM = 350, savedArLowKmh = 30, savedArLowM = 300, savedArHighKmh = 80, savedArHighM = 1000;
    private int draftArDistM = 350, draftArLowKmh = 30, draftArLowM = 300, draftArHighKmh = 80, draftArHighM = 1000;
    private boolean arDraftInit;
    private boolean arDraftDirty;
    private final Button[] diagTabButtons = new Button[DIAG_LABELS.length];
    private String activeDiagAction = "";
    private TextView diagOutput;
    private LinearLayout diagnosticCards;
    private Button wifiGuideButton;
    private DiagnosticReport diagnosticResult;
    private String lastDiagText = "";
    private TextView livepatchLine;
    private TextView lpMountVal, lpFarmVal;
    private LinearLayout lpMountTile, lpFarmTile;
    private Button livepatchSafeButton;
    private Button livepatchRepairButton;
    private TextView optionLine;
    private Button logToggle;
    private Button autoPlayToggle;
    private TextView cpModeLine;
    private final List<View> cpDeveloperViews = new ArrayList<View>();
    private TextView aaSeatTempLine;
    private final Map<Button, String[]> choiceButtons = new LinkedHashMap<Button, String[]>();
    private Button aaSeatDefaultBtn;
    private Button aaSeatMinusBtn;
    private Button aaSeatPlusBtn;
    private MapleSliderView aaSeatSlider;
    private Button aaSeatCancelBtn;
    private Button aaSeatApplyBtn;
    private int savedAaSeatC = 18;
    private int draftAaSeatC = 18;
    private boolean aaSeatDraftInit;
    private boolean aaSeatDraftDirty;
    private TextView aaDpiLine;
    private TextView aaDpiReadoutLine;
    private TextView aaBufferLine;
    /** The parked cluster test. Every build ships it; DCore ctl offers it (pattern_tools) only in dev mode. */
    private LinearLayout patternGroup, memoryGroup;
    private TextView memoryResult;
    private LinearLayout dModuleGroup, dModuleControls;
    private TextView dModuleStatus;
    /** Dev mode switch (USB DANPUNG-DEV.ini <-> release mode) and both unsaved log cleanup buttons (#35). */
    private Button devEnable;
    private Button releaseSwitch;
    private Button recordErase;
    private Button manageErase;
    /** In-app AA Climate Layout Builder & Live Preview (available in both release and dev modes). */
    private boolean ccEditorExpanded;
    private Button ccEditorToggleBtn;
    private LinearLayout ccEditorPanel;
    private boolean ccSplitEdit;
    private final java.util.Set<String> ccPinned = new java.util.HashSet<String>();
    private final Button[] ccScreenButtons = new Button[2];
    private Button ccSuggest, ccCopy, ccInherit;
    private TextView ccProfileNote;
    private TextView ccStateDraftLine;
    private TextView ccStateSavedLine;
    private TextView ccStateLiveLine;
    private TextView ccMeterLine, previewDpiLabel;
    private TextView ccLeftWarnLine;
    private ClimatePreviewView ccPreview;
    private final Button[] ccPresetButtons = new Button[ClimateLayoutSpec.UI_PRESETS.length];
    private final Button[] ccPreviewDpiButtons = new Button[PREVIEW_DPI_VALUES.length];
    private int ccPreviewDpiOverride;
    private Button ccFanStepperBtn;
    private Button ccFanCompactBtn;
    private final Button[] ccArrangeButtons = new Button[3];
    private TextView ccLeftHeader;
    private TextView ccRightHeader;
    private TextView ccPoolHeader;
    private LinearLayout ccLeftList;
    private LinearLayout ccRightList;
    private LinearLayout ccPoolList;
    private Button ccApplyButton;
    private Button ccReloadButton;
    private UserPresetSlots aaSlots;
    private static final String[] AA_PRESET_NAMES = {"기본", "★ 실속형", "열선·풍량 집중"};
    private static final String[] AA_PRESET_HINTS = {"13개 · 좌 온도 / 우 풍량", "12개 · 풍량 컴팩트", "12개 · 온도 제외"};
    private final List<Button> ccDynamicButtons = new ArrayList<Button>();
    private final List<Boolean> ccDynamicBaseEnabled = new ArrayList<Boolean>();
    private ClimateLayoutSpec draftLayout = ClimateLayoutSpec.preset(1);
    private String lastAppliedCcLayout = "1";
    private boolean draftDirty;
    private CarPlayClimateEditor cpEditor;
    private LinearLayout cpEditorHost;
    private TextView cpClimateLine;
    private View resumeControl;
    private boolean showConnectionReport;
    private Button cpThemeRetry, vehicleDemo;
    private TextView cpThemeLine;
    private TextView cpAppearanceLine;
    private LinearLayout lightTestControls;
    private LinearLayout cpProbeCard;
    private TextView cpProbeLine;
    private TextView cpScaleLine;
    private TextView cpDockLine;
    private TextView cpFpsLine;
    private TextView cpNavDbLine;
    private TextView aaClimateLine;
    private int shownPage;
    private final Bridge labBridge = new Bridge(), deliveryBridge = new Bridge(), watchBridge = new Bridge();
    private TextView labKey, labHint, labNote, labStatus, labDelivery, labStation;
    private Button labMode, labAa, labEnergy, labRadio, labFork, labDensity;
    private LinearLayout labDensityCard;
    private boolean literalDpi;
    private boolean simpleFork;
    private boolean aaDestination, shareEnergy, labHasEv;
    private int labEpoch;
    private LinearLayout labDestCard, labEvCard, labEnergyCard;
    private AlertDialog labDialog;
    private String labPlace = "", labToken = "";
    private boolean visible;
    private boolean polling;
    private int jobPollStep;
    private boolean retryPending;
    private boolean destroyed;
    /** Set by the back key or a new launch intent; the first fresh ui-state after resume opens 기록. */
    private boolean relaunchResetTab;
    private LinearLayout nav;
    private ScrollView navScroll;
    private Button acknowledgeJob;
    private ScrollView pageScroll;

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            polling = false;
            if (visible) call("job-status");
        }
    };

    private final Runnable retryState = new Runnable() {
        @Override public void run() {
            retryPending = false;
            if (visible && !statusValid && !bridge.busy() && queue.isEmpty()) call("ui-state");
        }
    };

    @Override public void onCreate(Bundle saved) {
        syncTheme(getResources().getConfiguration(), true);
        super.onCreate(saved);
        syncLanguage(getResources().getConfiguration());
        measureViewport();
        buildContent(RECORD_TAB);
    }

    // Only Android's system UI night bits control the manager. Never
    // modify the user's AA/CarPlay map setting or infer night from language.
    private boolean syncTheme(Configuration config, boolean first) {
        int mode = config.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        boolean light = mode == Configuration.UI_MODE_NIGHT_NO ||
                !first && mode != Configuration.UI_MODE_NIGHT_YES && DanpungColors.light;
        if (!first && light == DanpungColors.light) return false;
        DanpungColors.select(light);
        setTheme(light ? android.R.style.Theme_Holo_Light_NoActionBar_Fullscreen
                : android.R.style.Theme_Holo_NoActionBar_Fullscreen);
        return true;
    }

    AlertDialog.Builder dialogBuilder() { return new DanpungWindow(this, null); }

    AlertDialog.Builder titledDialog(String value) { return new DanpungWindow(this, value); }

    void opened(DanpungWindow window) {
        for (int i = windows.size() - 1; i >= 0; i--) if (!windows.get(i).showing()) windows.remove(i);
        windows.add(window);
    }

    private boolean syncLanguage(Configuration config) {
        String saved = getSharedPreferences("ui", Context.MODE_PRIVATE).getString("language", "");
        return UiText.select(saved, config.locale);
    }

    private void chooseLanguage() {
        if (languageDialog != null) languageDialog.dismiss();
        languageDialog = titledDialog("KO / EN")
                .setItems(new String[] {"KO", "EN"}, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        if (!alive() || which < 0 || which > 1) return;
                        getSharedPreferences("ui", Context.MODE_PRIVATE).edit()
                                .putString("language", which == 0 ? "ko" : "en").apply();
                        if (syncLanguage(getResources().getConfiguration())) rebuildPage(true);
                    }
                }).show();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean prevCompact = compactLayout;
        boolean prevVeryCompact = veryCompactLayout;
        boolean prevCompactHero = compactHeroDisplay;
        int prevProfileMode = displayProfile.mode;
        int prevWidth = viewportWidthDp;
        int prevHeight = viewportHeightDp;
        measureViewport();
        boolean themeChanged = syncTheme(newConfig, false);
        boolean languageChanged = syncLanguage(newConfig);
        if (languageChanged || themeChanged || prevCompact != compactLayout || prevVeryCompact != veryCompactLayout
                || prevCompactHero != compactHeroDisplay
                || prevProfileMode != displayProfile.mode
                || Math.abs(prevWidth - viewportWidthDp) >= 60
                || Math.abs(prevHeight - viewportHeightDp) >= 40) {
            rebuildPage(languageChanged);
        }
    }

    /** Reuse the live editor drafts and command queue across a display or language change. */
    private void rebuildPage(boolean languageChanged) {
        int contentY = pageScroll == null ? 0 : pageScroll.getScrollY();
        int navY = navScroll == null ? 0 : navScroll.getScrollY();
        int example = commonExamples == null ? 0 : commonExamples.selected();
        int offset = news.offset();
        boolean choose = languageDialog != null && languageDialog.isShowing();
        if (choose) languageDialog.dismiss();
        if (languageChanged) {
            routes.close();
            update.close();
        }
        boolean showNews = news.showing();
        boolean manualNews = news.manual();
        news.dismiss();
        boolean showWifi = wifiNotice != null && wifiNotice.isShowing();
        boolean manual = manualWifiGuide;
        boolean needsAck = acknowledgeJob.getVisibility() == View.VISIBLE;
        dismissWifiNotice();
        if (languageChanged) {
            Arrays.fill(tabResultText, "");
            Arrays.fill(tabResultFault, false);
            Arrays.fill(tabResultComplete, false);
            lastDiagText = "";
            activeDiagAction = "";
            diagnosticResult = null;
        }
        buildContent(shownPage);
        if (statusValid) render();
        else {
            renderArDraft();
            renderAaSeatDraft();
            renderClimateLayoutEditor();
        }
        enable(!controlsLocked);
        if (needsAck && unreadJob != null) {
            acknowledgeJob.setVisibility(View.VISIBLE);
            if (languageChanged) {
                boolean failed = "lost".equals(unreadJob.get("job", "")) || !"0".equals(unreadJob.get("rc", "0"));
                showResultForTab(RECORD_TAB, unreadJob.jobText(), failed, true);
            }
        }
        applyDisplayedResult(tabResultText[shownPage], tabResultFault[shownPage], tabResultComplete[shownPage]);
        if (lastDiagText.length() > 0 && diagOutput != null) setDiagText(lastDiagText);
        if (diagnosticResult != null) displayReport(diagnosticResult);
        if (commonExamples != null) commonExamples.select(example);
        restoreScroll(pageScroll, contentY);
        restoreScroll(navScroll, navY);
        if (routes.showing()) routes.redraw();
        else if (showWifi && visible) showWifiGuide(manual);
        else if (showNews && visible) {
            news.launch();
            news.show(previewStatus(), manualNews, viewportHeightDp);
            news.restoreOffset(offset);
        } else if (choose && visible && !languageChanged) chooseLanguage();
        for (DanpungWindow window : windows) window.repaint();
    }

    static void restoreScroll(final ScrollView scroll, final int value) {
        if (scroll == null || value <= 0) return;
        scroll.post(new Runnable() {
            @Override public void run() { scroll.scrollTo(0, value); }
        });
    }

    private void measureViewport() {
        DisplayMetrics winDm = getResources().getDisplayMetrics();
        float density = winDm.density > 0f ? winDm.density : 1f;
        viewportWidthDp = Math.round(winDm.widthPixels / density);
        viewportHeightDp = Math.round(winDm.heightPixels / density);
        compactLayout = isCompactViewport(winDm.widthPixels, winDm.heightPixels, density);
        veryCompactLayout = viewportWidthDp < VERY_COMPACT_BREAKPOINT_DP;
        int rawW = winDm.widthPixels, rawH = winDm.heightPixels;
        try {
            WindowManager wm = getWindowManager();
            if (wm != null && wm.getDefaultDisplay() != null) {
                DisplayMetrics realDm = new DisplayMetrics();
                wm.getDefaultDisplay().getRealMetrics(realDm);
                if (realDm.widthPixels > 0 && realDm.heightPixels > 0) {
                    rawW = realDm.widthPixels;
                    rawH = realDm.heightPixels;
                }
            }
        } catch (Throwable ignored) {
            // Fallback cleanly to window DisplayMetrics.
        }
        rawPanelWidthPx = rawW;
        rawPanelHeightPx = rawH;
        displayProfile = ClimateLayoutSpec.DisplayProfile.resolve(rawW, rawH, status.get("onebin_model", ""));
        compactHeroDisplay = displayProfile.compactHero;
    }

    /** True for 4:3, 16:10, and compact screens (< 1120dp wide or aspect < 19:10), including 1024x768 @ 160dpi (4:3 mdpi);
     *  false for ultrawide head units such as 1920x720 at both 240dpi (1280dp) and 160dpi (1920dp). */
    static boolean isCompactViewport(int widthPx, int heightPx, float density) {
        float d = density > 0f ? density : 1f;
        int widthDp = Math.round(widthPx / d);
        if (widthDp < COMPACT_BREAKPOINT_DP) return true;
        return heightPx > 0 && (long) widthPx * 10L < (long) heightPx * 19L;
    }

    private void buildContent(int initialTab) {
        for (int i = 0; i < navNotes.length; i++) navNotes[i] = UiText.label(TAB_NOTES[i]);
        actions.clear();
        needStatus.clear();
        jobActions.clear();
        cpDeveloperViews.clear();
        toggleRows.clear();
        toggleKeys.clear();
        toggleLooks.clear();
        choiceButtons.clear();
        ccDynamicButtons.clear();
        ccDynamicBaseEnabled.clear();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(DanpungColors.BG);
        LinearLayout hdr = header();
        root.addView(hdr, new LinearLayout.LayoutParams(-1, compactLayout ? -2 : dp(46)));
        root.addView(rule(), new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.VERTICAL);
        nav.setPadding(dp(compactLayout ? 5 : 6), dp(compactLayout ? 3 : 4), dp(compactLayout ? 5 : 6), dp(compactLayout ? 3 : 4));
        int tabHeightDp = compactLayout ? 37 : 40;
        for (int i = 0; i < TABS.length; i++) {
            final int index = i;
            tabs[i] = plainButton(UiText.label(TABS[i]), new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (tabs[index].getVisibility() == View.VISIBLE) onTabClicked(index);
                }
            });
            tabs[i].setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
            tabs[i].setTextSize(compactLayout ? 13 : 14);
            tabs[i].setMaxLines(2);
            tabs[i].setEllipsize(TextUtils.TruncateAt.END);
            tabs[i].setMinWidth(0);
            tabs[i].setMinimumWidth(0);
            tabs[i].setMinHeight(dp(tabHeightDp));
            tabs[i].setMinimumHeight(dp(tabHeightDp));
            navText(i, navNotes[i]);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(tabHeightDp));
            params.setMargins(0, 0, 0, dp(2));
            nav.addView(tabs[i], params);
        }
        // Shown by render() once DCore ctl says dev_mode=1.
        tabs[SCENARIO_TAB].setVisibility(View.GONE);
        navScroll = new ScrollView(this);
        navScroll.setBackgroundColor(DanpungColors.NAV);
        navScroll.addView(nav);
        int navWidthDp = compactLayout ? (veryCompactLayout ? 132 : 146) : 200;
        body.addView(navScroll, new LinearLayout.LayoutParams(dp(navWidthDp), -1));
        body.addView(rule(), new LinearLayout.LayoutParams(dp(1), -1));
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackgroundColor(DanpungColors.PANE);
        int panePadX = compactLayout ? 8 : 12;
        right.setPadding(dp(panePadX), dp(compactLayout ? 5 : 6), dp(panePadX), dp(4));
        ScrollView scroll = new ScrollView(this);
        pageScroll = scroll;
        LinearLayout holder = new LinearLayout(this);
        holder.setOrientation(LinearLayout.VERTICAL);
        holder.setPadding(0, 0, 0, dp(6));
        for (int i = 0; i < pages.length; i++) {
            pages[i] = new LinearLayout(this);
            pages[i].setOrientation(LinearLayout.VERTICAL);
            holder.addView(pages[i]);
        }
        scroll.addView(holder);
        right.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        body.addView(right, new LinearLayout.LayoutParams(0, -1, 1));
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        recordPage(pages[RECORD_TAB]);
        commonPage(pages[COMMON_TAB]);
        carplayPage(pages[CARPLAY_TAB]);
        autoPage(pages[AUTO_TAB]);
        diagnosticsPage(pages[DIAG_TAB]);
        scenarioPage(pages[SCENARIO_TAB]);
        managePage(pages[MANAGE_TAB]);
        aboutPage(pages[ABOUT_TAB]);
        setContentView(root);
        renderArDraft();
        renderAaSeatDraft();
        renderClimateLayoutEditor();
        show(initialTab);
    }

    /** This firmware's Activity.finish requires GET_TASKS, which this app does not hold: the default back key crashes it. */
    @Override public void onBackPressed() {
        relaunchResetTab = true;
        moveTaskToBack(true);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        news.launch();
        relaunchResetTab = true;
        if (visible) scheduleNotice();
    }

    @Override protected void onResume() {
        super.onResume();
        if (syncTheme(getResources().getConfiguration(), false)) rebuildPage(false);
        visible = true;
        news.launch();
        scheduleNotice();
        statusValid = false;
        showLabEv(false);
        update.opened();
        refreshLaneExample(previewStatus());
        if (commonExamples != null) commonExamples.update(previewStatus());
        enable(!controlsLocked);
        jobAnswered = false;
        suppressUnreadJobBanner = false;
        MAIN.removeCallbacks(retryState);
        retryPending = false;
        acknowledgeJob.setVisibility(View.GONE);
        call("ui-state");
    }

    @Override protected void onPause() {
        visible = false;
        clearPlace.run();
        MAIN.removeCallbacks(noticeFallback);
        routes.close();
        update.close();
        news.dismiss();
        if (languageDialog != null) {
            languageDialog.dismiss();
            languageDialog = null;
        }
        dismissWifiNotice();
        clearTransientDiagnostics();
        resetJobPoll();
        MAIN.removeCallbacks(retryState);
        retryPending = false;
        super.onPause();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        MAIN.removeCallbacks(noticeFallback);
        routes.close();
        update.destroy();
        news.dismiss();
        dismissWifiNotice();
        resetJobPoll();
        MAIN.removeCallbacks(retryState);
        retryPending = false;
        super.onDestroy();
    }

    /** Responsive compact header:
     *  - Wide: single 46dp row with Left | Center resultBox | Right.
     *  - Compact (8" 800x425 / 4:3): 46dp Row 1 idle; Row 2 resultScroll (+34dp) appears only while a message is shown. */
    private LinearLayout header() {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.HORIZONTAL);
        left.setGravity(Gravity.CENTER_VERTICAL);
        View logo = new View(this);
        logo.setBackground(getResources().getDrawable(getApplicationInfo().icon));
        int logoDp = compactLayout ? 26 : 30;
        left.addView(logo, new LinearLayout.LayoutParams(dp(logoDp), dp(logoDp)));
        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        names.setPadding(dp(compactLayout ? 5 : 7), 0, dp(compactLayout ? 6 : 8), 0);
        LinearLayout first = new LinearLayout(this);
        first.setOrientation(LinearLayout.HORIZONTAL);
        first.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(t("단풍", "Danpung"), compactLayout ? 15 : 16);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        first.addView(title);
        modePill = text("", 10);
        modePill.setTypeface(Typeface.DEFAULT_BOLD);
        modePill.setGravity(Gravity.CENTER);
        modePill.setSingleLine(true);
        modePill.setPadding(dp(6), dp(2), dp(6), dp(2));
        modePill.setVisibility(View.GONE);
        first.addView(modePill, margins(new LinearLayout.LayoutParams(-2, -2), dp(5), 0, 0, 0));
        names.addView(first);
        headerBuild = text(t("빌드 확인 중", "Checking build"), 10);
        headerBuild.setTextSize(10.5f);
        headerBuild.setTextColor(DanpungColors.TEXT_MUTED);
        headerBuild.setSingleLine(true);
        headerBuild.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(headerBuild);
        names.setOnClickListener(buildInfo());
        left.addView(names, new LinearLayout.LayoutParams(0, -2, 1));
        int pillMaxDp = veryCompactLayout ? 92 : (compactLayout ? (viewportWidthDp >= 900 ? 250 : 184) : 216);
        recordPill = pill(compactLayout ? 11 : 12, dp(pillMaxDp));
        fullText(recordPill, t("기록 상태", "Recording"));
        left.addView(recordPill, new LinearLayout.LayoutParams(-2, dp(compactLayout ? 24 : 26)));
        pill(recordPill, t("상태 확인 중", "Checking status"), DanpungColors.TEXT_DIM, false, 10);

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.HORIZONTAL);
        right.setGravity(Gravity.CENTER_VERTICAL);
        if (!compactLayout) right.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        int btnHeightDp = compactLayout ? 34 : 36;
        int actionPad = dp(veryCompactLayout ? 6 : compactLayout ? 8 : 11);
        float actionTextSp = compactLayout ? 12f : 13f;

        Button language = plainButton(t("KO", "EN"), new View.OnClickListener() {
            @Override public void onClick(View view) { chooseLanguage(); }
        });
        language.setContentDescription(t("언어 선택", "Choose language"));
        configureHeaderButton(language, actionTextSp, dp(4), btnHeightDp);
        right.addView(language, margins(new LinearLayout.LayoutParams(dp(46), dp(btnHeightDp)), 0, 0, dp(5), 0));

        Button save = button(veryCompactLayout ? "USB" : t("USB 저장", "Save to USB"), new View.OnClickListener() {
            @Override public void onClick(View view) { call("collect"); }
        });
        jobActions.add(save);
        save.setContentDescription(t("USB 저장", "Save to USB"));
        stylePrimaryAction(save, true);
        configureHeaderButton(save, actionTextSp, actionPad, btnHeightDp);
        save.setCompoundDrawablesWithIntrinsicBounds(
                DanpungIcons.icon(DanpungIcons.ICON_USB, dp(15), 0xffffffff), null, null, null);
        save.setCompoundDrawablePadding(dp(5));
        right.addView(save, new LinearLayout.LayoutParams(-2, dp(btnHeightDp)));

        if (compactLayout) {
            Button check = iconOnlyButton(DanpungIcons.ICON_REFRESH, 16, btnHeightDp,
                    DanpungColors.TEXT_SOFT, t("상태 확인", "Refresh"), DanpungColors.HEADER, DanpungColors.RULE, 8f,
                    new View.OnClickListener() {
                        @Override public void onClick(View view) { call("ui-state"); }
                    });
            actions.add(check);
            right.addView(check, margins(new LinearLayout.LayoutParams(dp(btnHeightDp), dp(btnHeightDp)), dp(5), 0, 0, 0));
        } else {
            Button check = button(t("상태 확인", "Refresh"), new View.OnClickListener() {
                @Override public void onClick(View view) { call("ui-state"); }
            });
            check.setBackground(buttonBackground(
                    DanpungIcons.cardSurface(density(), DanpungColors.HEADER, DanpungColors.RULE, 8f, true),
                    shape(DanpungColors.CARD_PRESSED, dp(8))));
            configureHeaderButton(check, actionTextSp, actionPad, btnHeightDp);
            check.setCompoundDrawablesWithIntrinsicBounds(
                    DanpungIcons.icon(DanpungIcons.ICON_REFRESH, dp(15), DanpungColors.TEXT_SOFT), null, null, null);
            check.setCompoundDrawablePadding(dp(5));
            right.addView(check, margins(new LinearLayout.LayoutParams(-2, dp(btnHeightDp)), dp(5), 0, 0, 0));
        }

        Button close = iconOnlyButton(DanpungIcons.ICON_CLOSE, compactLayout ? 16 : 18, btnHeightDp,
                DanpungColors.TEXT_SOFT, t("닫기", "Close"), DanpungColors.HEADER, DanpungColors.RULE, 8f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) { onBackPressed(); }
                });
        right.addView(close, margins(new LinearLayout.LayoutParams(dp(btnHeightDp), dp(btnHeightDp)), dp(5), 0, 0, 0));

        if (compactLayout) {
            LinearLayout container = new LinearLayout(this);
            container.setOrientation(LinearLayout.VERTICAL);
            container.setBackgroundColor(DanpungColors.HEADER);
            container.setPadding(dp(8), dp(4), dp(8), dp(4));
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            topRow.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
            topRow.addView(right, margins(new LinearLayout.LayoutParams(-2, -2), dp(6), 0, 0, 0));
            container.addView(topRow, new LinearLayout.LayoutParams(-1, dp(38)));
            resultBox(container, -1, 34, true);
            resultScroll.setVisibility(View.GONE);
            return container;
        }

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(DanpungColors.HEADER);
        bar.setPadding(dp(12), dp(4), dp(10), dp(4));
        bar.addView(left, new LinearLayout.LayoutParams(0, -1, 1));
        int boxWidthDp = Math.min(420, Math.max(260, viewportWidthDp * 32 / 100));
        resultBox(bar, dp(boxWidthDp), 36, false);
        resultScroll.setVisibility(View.INVISIBLE);
        bar.addView(right, new LinearLayout.LayoutParams(0, -1, 1));
        return bar;
    }

    private void configureHeaderButton(Button button, float textSp, int padX, int heightDp) {
        button.setSingleLine(true);
        button.setTextSize(textSp);
        button.setPadding(padX, 0, padX, 0);
        button.setMinWidth(dp(44));
        button.setMinimumWidth(dp(44));
        button.setMinHeight(dp(heightDp));
        button.setMinimumHeight(dp(heightDp));
    }

    /** Set confirmations, refusals and job results show only here. diag output stays in the 진단 page's own console. */
    private void resultBox(LinearLayout parent, int widthPx, int heightDp, boolean topMargin) {
        resultOutput = text("", compactLayout ? 11 : 12);
        resultOutput.setTextColor(DanpungColors.TEXT_SOFT);
        resultOutput.setGravity(Gravity.CENTER);
        resultOutput.setPadding(dp(8), dp(2), dp(8), dp(2));
        resultOutput.setMinHeight(dp(heightDp));
        resultOutput.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View view, int left, int top, int right, int bottom,
                    int oldLeft, int oldTop, int oldRight, int oldBottom) {
                resultScroll.scrollTo(0, bottom - top);
            }
        });
        resultScroll = new ScrollView(this);
        resultScroll.setBackground(console());
        resultScroll.addView(resultOutput, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(widthPx, dp(heightDp));
        if (topMargin) lp.setMargins(0, dp(4), 0, 0);
        parent.addView(resultScroll, lp);
    }

    private void recordPage(LinearLayout page) {
        pageTitle(page, UiText.label(TABS[RECORD_TAB]), t("오류 기록은 정차 후 USB에 저장해 개발자에게 보내 주세요.", "When parked, save error logs to USB and send them to the developer."));
        LinearLayout record = createSectionCard(t("기록 상태", "Recording"));
        stateLine = text(t("상태 확인 중", "Checking status"), compactLayout ? 13 : 14);
        stateLine.setTypeface(Typeface.DEFAULT_BOLD);
        stateLine.setMaxLines(2);
        stateLine.setEllipsize(TextUtils.TruncateAt.END);
        fullText(stateLine, t("기록 상태", "Recording"));
        stateLine.setGravity(Gravity.CENTER_VERTICAL);
        stateLine.setCompoundDrawablesWithIntrinsicBounds(
                DanpungIcons.dot(dp(10), DanpungColors.TEXT_DIM, false), null, null, null);
        stateLine.setCompoundDrawablePadding(dp(7));

        LinearLayout metrics = new LinearLayout(this);
        metrics.setOrientation(LinearLayout.HORIZONTAL);
        metrics.setBaselineAligned(false);
        TextView[] outVal = new TextView[1];
        laneTile = accentMetricTile(metrics, t("AA 차선", "AA lanes"), DanpungColors.SKY, outVal);
        laneLine = outVal[0];
        unsavedTile = accentMetricTile(metrics, t("미저장", "Unsaved"), DanpungColors.RULE, outVal);
        unsavedLine = outVal[0];
        spaceTile = accentMetricTile(metrics, t("/data 여유", "Free on /data"), DanpungColors.EMERALD, outVal);
        spaceLine = outVal[0];
        if (compactLayout && !veryCompactLayout) {
            stateLine.setPadding(dp(2), 0, dp(2), 0);
            stateLine.setMaxWidth(dp(176));
            LinearLayout statusMetricsRow = new LinearLayout(this);
            statusMetricsRow.setOrientation(LinearLayout.HORIZONTAL);
            statusMetricsRow.setGravity(Gravity.CENTER_VERTICAL);
            statusMetricsRow.setBaselineAligned(false);
            statusMetricsRow.addView(stateLine, margins(new LinearLayout.LayoutParams(-2, -2), 0, 0, dp(8), 0));
            statusMetricsRow.addView(metrics, new LinearLayout.LayoutParams(0, -2, 1f));
            record.addView(statusMetricsRow, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(2)));
        } else {
            stateLine.setPadding(dp(2), dp(1), dp(2), dp(4));
            record.addView(stateLine, new LinearLayout.LayoutParams(-1, -2));
            record.addView(metrics, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(3)));
        }

        spaceBarTrack = new LinearLayout(this);
        spaceBarTrack.setOrientation(LinearLayout.HORIZONTAL);
        spaceBarTrack.setBackground(DanpungIcons.wellSurface(density(), 2f));
        spaceBarFill = new View(this);
        spaceBarFill.setBackground(shape(DanpungColors.RULE, dp(2)));
        spaceBarRest = new View(this);
        spaceBarTrack.addView(spaceBarFill, new LinearLayout.LayoutParams(0, -1, 0.04f));
        spaceBarTrack.addView(spaceBarRest, new LinearLayout.LayoutParams(0, -1, 0.96f));
        record.addView(spaceBarTrack, margins(new LinearLayout.LayoutParams(-1, dp(4)), dp(2), 0, dp(2), dp(compactLayout ? 3 : 5)));

        incidentNotice = text("", compactLayout ? 12 : 13);
        incidentNotice.setPadding(dp(10), dp(6), dp(8), dp(6));
        incidentNotice.setBackground(DanpungIcons.leftAccentSurface(density(), DanpungColors.DIRTY_BG,
                DanpungColors.DIRTY_BORDER, DanpungColors.AMBER, 7f));
        incidentNotice.setTextColor(DanpungColors.TEXT);
        incidentNotice.setVisibility(View.GONE);
        record.addView(incidentNotice, margins(new LinearLayout.LayoutParams(-1, -2), dp(2), 0, dp(2), dp(6)));

        List<Button> controls = new ArrayList<Button>(4);
        recordStart = commandButton(t("시작", "Start"), "start");
        recordSave = centeredIconButton(t("USB 저장", "Save to USB"), dp(4), dp(2), true, new View.OnClickListener() {
            @Override public void onClick(View view) { call("collect"); }
        });
        recordSave.setCompoundDrawablesWithIntrinsicBounds(
                DanpungIcons.icon(DanpungIcons.ICON_USB, dp(14), DanpungColors.TEXT_SOFT), null, null, null);
        recordSave.setCompoundDrawablePadding(dp(4));
        recordErase = fromStatus(button(t("미저장 삭제", "Discard"), confirm(t("미저장 일반 기록과 오류 기록을 모두 지울까요? 되돌릴 수 없습니다.", "Delete all unsaved logs, including error logs? This cannot be undone."), "erase-unsaved")));
        styleDangerAction(recordErase);
        controls.add(recordStart);
        controls.add(commandButton(t("종료", "Stop"), "stop"));
        controls.add(recordSave);
        controls.add(recordErase);
        jobActions.addAll(controls);
        for (int i = 0; i < controls.size(); i++) {
            controls.get(i).setSingleLine(true);
            controls.get(i).setTextSize(compactLayout ? 12f : 12.5f);
        }
        record.addView(adaptiveButtons(controls, veryCompactLayout ? 2 : 4, compactLayout ? 32 : 34));
        acknowledgeJob = plainButton(t("기록 작업 결과 확인", "Check result"), new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (visible && shownPage == RECORD_TAB && jobAnswered && !bridge.busy()
                        && acknowledgeJob.getVisibility() == View.VISIBLE) call("job-read");
            }
        });
        int ackH = compactLayout ? 32 : 34;
        acknowledgeJob.setMinHeight(dp(ackH));
        acknowledgeJob.setMinimumHeight(dp(ackH));
        acknowledgeJob.setVisibility(View.GONE);
        record.addView(acknowledgeJob, margins(new LinearLayout.LayoutParams(-1, -2), dp(2), dp(3), dp(2), dp(2)));
        if (!compactLayout) {
            record.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1f));
        }
        note(record, t("직접 기록하면 AA 원본과 연결·공조 진단도 저장합니다. USB 로그에는 경로·기기 정보가 포함될 수 있습니다.", "Manual recording includes raw AA data and connection and climate details. USB logs may contain routes and device information."));

        LinearLayout rightCol = new LinearLayout(this);
        rightCol.setOrientation(LinearLayout.VERTICAL);

        LinearLayout marks = createSectionCard(t("증상 표시", "Mark an issue"));
        List<Button> symptomBtns = new ArrayList<Button>(SYMPTOMS.length);
        float d = density();
        for (int i = 0; i < SYMPTOMS.length; i++) {
            final String action = "mark " + (i + 1);
            Button btn = centeredIconButton(UiText.label(SYMPTOMS[i]), dp(4), dp(2), false, new View.OnClickListener() {
                @Override public void onClick(View view) { mark(action); }
            });
            btn.setTextSize(compactLayout ? 11f : 12f);
            btn.setBackground(pillChipBackground(d));
            btn.setCompoundDrawablesWithIntrinsicBounds(
                    DanpungIcons.dot(dp(8), SYMPTOM_COLORS[i], false), null, null, null);
            btn.setCompoundDrawablePadding(dp(4));
            symptomBtns.add(btn);
        }
        marks.addView(adaptiveButtons(symptomBtns, veryCompactLayout ? 3 : 5, compactLayout ? 30 : 32));
        note(marks, t("정차 중에 증상을 선택하면 현재 시각을 기록합니다.", "While parked, select an issue to mark the current time."));
        rightCol.addView(marks, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(compactLayout ? 2 : 5)));


        twoColumnRow(page, record, 55, rightCol, 45);
    }

    private void commonPage(LinearLayout page) {
        pageTitle(page, UiText.label(TABS[COMMON_TAB]), t("Android Auto · CarPlay 공조, 미디어, 테마와 길안내", "Climate, media, themes and guidance for Android Auto and CarPlay"));

        LinearLayout climate = sectionCard(page, t("공조", "Climate"), false, MOD);
        climate.addView(fromStatus(toggle(t("AA 공조 · CarPlay 공조 및 테마(S2)", "AA climate · CarPlay climate and themes (S2)"),
                "set projection_climate ", "projection_climate")), weighted(44, true));
        note(climate, t("기본 켜짐 · 끄면 AA 6.1은 유지되고 CarPlay는 순정 모드(S0)로 연결됩니다. 공조 배치와 설정은 보관됩니다. 변경 후 휴대전화를 다시 연결하세요.",
                "On by default. Turning this off keeps AA 6.1 and uses stock CarPlay (S0). Your layouts and settings are saved. Reconnect your phone after changing this setting."));

        LinearLayout knob = sectionCard(page, t("지도 노브 · AA / 무선 CarPlay", "Map knob · AA / Wireless CarPlay"), false, NEW);
        knob.addView(fromStatus(toggle(t("포커스 이동·선택", "Move focus and select"),
                "set knob_focus ", "knob_focus")), weighted(36, true));
        note(knob, t("기본 꺼짐 · 순정 지도 확대·축소에 배정한 조작부를 돌리거나 위아래로 움직이면 포커스가 이동합니다. 짧게 누르면 선택합니다. 전원과 음량은 그대로입니다.",
                "Off by default. Turn or rock the control assigned to factory map zoom to move focus. Press briefly to select. Power and volume stay unchanged."));
        note(knob, t("변경 후 휴대전화를 다시 연결하세요. 무선 CarPlay에서 반응이 없으면 다음 시동 후 확인하세요.",
                "Reconnect your phone after changes. If wireless CarPlay does not respond, check again after the next vehicle start."));

        LinearLayout media = sectionCard(page, t("미디어 · 오디오", "Media and audio"), false, MOD);
        LinearLayout mediaCol1 = subtleBox();
        autoPlayToggle = fromStatus(toggle(t("연결 시 음악 자동 재생", "Play music on connection"), "set switch_autoplay ", "switch_autoplay"));
        mediaCol1.addView(autoPlayToggle, weighted(36, true));
        resumeControl = developerRow(fromStatus(toggle(t("복귀 시 이전 재생 상태 유지", "Respect playback state on return"), "set music_resume ", "music_resume")));
        resumeControl.setContentDescription(t("개발 전용 · 동일한 무선 기기가 복귀하면 재생 중이던 음악만 다시 요청", "Developer only · Request playback only on return of the same previously playing wireless device"));
        resumeControl.setVisibility(View.GONE);
        mediaCol1.addView(resumeControl);
        note(mediaCol1, t("자동 재생은 기본 켜짐입니다. 연결·전환 후 재생 중이 아닐 때만 시작합니다.", "Autoplay is on by default. It requests playback after connecting or switching if nothing is playing."));

        LinearLayout mediaCol2 = subtleBox();
        Button popupToggle = fromStatus(toggle(t("자동 곡 전환 시 계기판/HUD 팝업", "Show track changes on the cluster and HUD"),
                "set media_auto_popup ", "media_auto_popup"));
        mediaCol2.addView(popupToggle, weighted(36, true));
        mediaCol2.addView(fromStatus(toggle(t("길안내 집중 모드", "Navigation focus"), "set nav_focus ", "nav_focus")), weighted(36, true));
        note(mediaCol2, t("회전·경고 중에는 자동 팝업만 쉬어갑니다. 직접 넘긴 곡은 표시합니다.", "During guidance and alerts, hide automatic popups. Manual skips still show."));
        note(mediaCol2, t("자동 곡명 팝업은 기본 꺼짐입니다.", "Automatic track popups are off by default."));

        LinearLayout mediaRow = new LinearLayout(this);
        mediaRow.setBaselineAligned(false);
        if (compactLayout) {
            mediaRow.setOrientation(LinearLayout.VERTICAL);
            mediaRow.addView(mediaCol1, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(3)));
            mediaRow.addView(mediaCol2, new LinearLayout.LayoutParams(-1, -2));
        } else {
            mediaRow.setOrientation(LinearLayout.HORIZONTAL);
            mediaRow.addView(mediaCol1, margins(new LinearLayout.LayoutParams(0, -1, 1), 0, 0, dp(4), 0));
            mediaRow.addView(mediaCol2, margins(new LinearLayout.LayoutParams(0, -1, 1), dp(4), 0, 0, 0));
        }
        media.addView(mediaRow, new LinearLayout.LayoutParams(-1, -2));

        note(sectionCard(page, WhatsNew.guidanceTitle(), false, NEW), WhatsNew.guidanceNote());

        addSmartThreshold(page);

        // Keep the persisted key for existing installs. Both projections read this day/night preference.
        LinearLayout lighting = sectionCard(page, t("화면 테마", "Display theme"), false, MOD);
        lighting.addView(choiceRow("cp_appearance", new String[]{t("자동", "Auto"), t("라이트", "Light"), t("다크", "Dark")},
                new String[]{"auto", "light", "dark"}, 3), new LinearLayout.LayoutParams(-1, -2));
        note(lighting, t("자동은 순정 지도의 주야간 변경 알림을 우선합니다. 알림이 없으면 차량 화면 설정을 참고합니다. CarPlay 설정에서 지도를 항상 다크 모드로 보는 옵션을 꺼 주세요.",
                "Auto follows day and night changes from the factory map. Without a map update, it uses vehicle display settings. Turn off Always Show Dark Maps in CarPlay settings."));
        note(lighting, t("휴대폰과 지도 앱 설정에 따라 표시가 달라질 수 있습니다. Android Auto는 화면 복귀 또는 재연결 시 반영됩니다.", "Phone and map settings can affect appearance. Android Auto applies changes when you return to the screen or reconnect."));
        lightTestControls = new LinearLayout(this);
        lightTestControls.setOrientation(LinearLayout.VERTICAL);
        lightTestControls.setVisibility(View.GONE);
        lightTestControls.addView(developerRow(fromStatus(toggle(
                t("10초마다 주간·야간 전환", "Alternate day and night every 10 seconds"), "light-test ", "light_test"))));
        note(lightTestControls, t("정차 시험용입니다. 주간부터 시작하며 화면을 나가도 계속됩니다. 끄거나 재부팅하면 위 설정으로 돌아갑니다.", "For parked tests. Starts in day mode and continues after you leave this page. Turn it off or reboot to restore the setting above."));
        lighting.addView(lightTestControls, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(4), 0, 0));

        LinearLayout warnings = sectionCard(page, t("순정 경고와 근접 안내", "Factory warnings and close-up guidance"));
        warnings.addView(fromStatus(toggle(t("순정 경고 막대 우선", "Prioritize the factory warning bar"),
                "set warn_guard ", "warn_guard")), weighted(36, true));
        note(warnings, t("경고가 끝나면 현재 회전 막대로 돌아옵니다. 끄면 회전 막대를 우선하며 단속 경고는 유지됩니다.",
                "After a warning, the current turn bar returns. Turn this off to prioritize the turn bar. Camera alerts remain active."));

        guidanceCard(page);

        LinearLayout startup = sectionCard(page, t("시동 시 안내", "Startup notice"));
        startup.addView(fromStatus(toggle(t("시동 안내 자동 확인", "Confirm startup notice automatically"),
                "set boot_confirm ", "boot_confirm")), weighted(36, true));
        note(startup, t("기본 꺼짐 · 다음 시동부터 P단 정차와 순정 시작 안내를 확인할 때만 작동합니다. 다른 패키지가 담당하면 건너뜁니다. 운전자 프로필이 늦게 나타날 수 있습니다.",
                "Off by default. From the next start, requires Park, zero speed and the factory notice. Yields to other providers. The driver profile may appear later."));
        bootNotice = text("", compactLayout ? 13 : 14);
        startup.addView(bootNotice);

        LinearLayout near = sectionCard(page, t("근접 안내 전환 거리", "Close-up guidance"));
        distanceLine = text(t("근접 안내 전환 거리: 확인 중", "Close-up guidance · Checking"), compactLayout ? 13 : 14);
        distanceLine.setTypeface(Typeface.DEFAULT_BOLD);
        speedToggle = fromStatus(toggle(t("속도 연동", "By speed"), "set ar_speed ", "ar_speed"));
        speedToggle.setMinHeight(dp(34));
        speedToggle.setMinimumHeight(dp(34));
        if (compactLayout) {
            distanceLine.setPadding(dp(2), 0, dp(2), dp(2));
            near.addView(distanceLine);
            near.addView(speedToggle, weighted(34, true));
        } else {
            LinearLayout topBar = new LinearLayout(this);
            topBar.setOrientation(LinearLayout.HORIZONTAL);
            topBar.setGravity(Gravity.CENTER_VERTICAL);
            topBar.setBaselineAligned(false);
            topBar.addView(distanceLine, new LinearLayout.LayoutParams(0, -2, 1));
            topBar.addView(speedToggle, margins(new LinearLayout.LayoutParams(dp(196), -2), dp(8), 0, 0, 0));
            near.addView(topBar, new LinearLayout.LayoutParams(-1, -2));
        }
        note(near, t("다음 안내 진입 시 계기판 근접 화면 전환 거리입니다 (기본 고정 350 m · 2초 내 반영).", "Distance at which the cluster switches to a close-up. Default is 350 m. Changes take effect within 2 seconds."));

        LinearLayout fixedPane = subtleBox();
        LinearLayout fixedHdr = new LinearLayout(this);
        fixedHdr.setOrientation(LinearLayout.HORIZONTAL);
        fixedHdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView fixedTitle = text(t("고정 거리", "Fixed distance"), compactLayout ? 12 : 13);
        fixedTitle.setTypeface(Typeface.DEFAULT_BOLD);
        fixedHdr.addView(fixedTitle);
        arFixedValueLine = text("350 m", compactLayout ? 12 : 13);
        arFixedValueLine.setTypeface(Typeface.DEFAULT_BOLD);
        arFixedValueLine.setPadding(dp(6), 0, dp(6), 0);
        fixedHdr.addView(arFixedValueLine, new LinearLayout.LayoutParams(0, -2, 1));
        fixedState = pill(11, 0);
        fixedHdr.addView(fixedState, new LinearLayout.LayoutParams(-2, dp(20)));
        fixedPane.addView(fixedHdr, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(4)));

        List<Button> presetBtns = new ArrayList<Button>(PRESETS.length);
        for (int i = 0; i < PRESETS.length; i++) {
            final int value = PRESETS[i];
            Button btn = plainButton(value + " m", new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!statusValid || controlsLocked) return;
                    draftArDistM = StatusModel.clampMeter(value);
                    onArDraftEdited();
                }
            });
            btn.setTextSize(compactLayout ? 11f : 12f);
            arPresetButtons[i] = btn;
            presetBtns.add(btn);
        }
        fixedPane.addView(segmentedTrack(presetBtns, 4), new LinearLayout.LayoutParams(-1, -2));

        arFixedMinusBtn = iconOnlyButton(DanpungIcons.ICON_MINUS, 13, 28,
                DanpungColors.TEXT, t("고정 거리 10m 감소", "Decrease fixed distance by 10 m"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        if (!statusValid || controlsLocked) return;
                        draftArDistM = StatusModel.clampMeter(draftArDistM - 10);
                        onArDraftEdited();
                    }
                });
        arDistSlider = new MapleSliderView(this, MapleSliderView.STYLE_DISTANCE, 50, 1000, 10, 350);
        arDistSlider.setTicks(PRESETS);
        arDistSlider.setOnValueChangeListener(new MapleSliderView.OnValueChangeListener() {
            @Override public void onValueChanged(int value, boolean fromUser) {
                if (!fromUser || !statusValid || controlsLocked) return;
                draftArDistM = StatusModel.clampMeter(value);
                onArDraftEdited();
            }
        });
        arFixedPlusBtn = iconOnlyButton(DanpungIcons.ICON_PLUS, 13, 28,
                DanpungColors.TEXT, t("고정 거리 10m 증가", "Increase fixed distance by 10 m"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        if (!statusValid || controlsLocked) return;
                        draftArDistM = StatusModel.clampMeter(draftArDistM + 10);
                        onArDraftEdited();
                    }
                });
        LinearLayout fixedSliderRow = new LinearLayout(this);
        fixedSliderRow.setOrientation(LinearLayout.HORIZONTAL);
        fixedSliderRow.setGravity(Gravity.CENTER_VERTICAL);
        fixedSliderRow.setBaselineAligned(false);
        fixedSliderRow.addView(arFixedMinusBtn, new LinearLayout.LayoutParams(dp(28), dp(28)));
        fixedSliderRow.addView(arDistSlider, margins(new LinearLayout.LayoutParams(0, -2, 1f), dp(4), 0, dp(4), 0));
        fixedSliderRow.addView(arFixedPlusBtn, new LinearLayout.LayoutParams(dp(28), dp(28)));
        fixedPane.addView(fixedSliderRow, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(4), 0, 0));

        LinearLayout speedPane = subtleBox();
        LinearLayout speedHdr = new LinearLayout(this);
        speedHdr.setOrientation(LinearLayout.HORIZONTAL);
        speedHdr.setGravity(Gravity.CENTER_VERTICAL);
        TextView speedTitle = text(t("속도 연동 구간", "Speed range"), compactLayout ? 12 : 13);
        speedTitle.setTypeface(Typeface.DEFAULT_BOLD);
        speedHdr.addView(speedTitle, new LinearLayout.LayoutParams(0, -2, 1));
        speedState = pill(11, 0);
        speedHdr.addView(speedState, new LinearLayout.LayoutParams(-2, dp(20)));
        speedPane.addView(speedHdr, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(3)));

        int capBoxDp = compactLayout ? 26 : 28;
        arLowKmhVal = text("30 km/h", 12);
        arLowMVal = text("300 m", 12);
        arLowKmhMinusBtn = iconOnlyButton(DanpungIcons.ICON_MINUS, 13, capBoxDp,
                DanpungColors.TEXT, t("저속 속도 5km/h 감소", "Decrease low speed by 5 km/h"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) { stepArLowKmh(-5); }
                });
        arLowKmhPlusBtn = iconOnlyButton(DanpungIcons.ICON_PLUS, 13, capBoxDp,
                DanpungColors.TEXT, t("저속 속도 5km/h 증가", "Increase low speed by 5 km/h"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) { stepArLowKmh(5); }
                });
        arLowMMinusBtn = iconOnlyButton(DanpungIcons.ICON_MINUS, 13, capBoxDp,
                DanpungColors.TEXT, t("저속 거리 10m 감소", "Decrease low-speed distance by 10 m"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        if (!statusValid || controlsLocked) return;
                        draftArLowM = StatusModel.clampMeter(draftArLowM - 10);
                        onArDraftEdited();
                    }
                });
        arLowMPlusBtn = iconOnlyButton(DanpungIcons.ICON_PLUS, 13, capBoxDp,
                DanpungColors.TEXT, t("저속 거리 10m 증가", "Increase low-speed distance by 10 m"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        if (!statusValid || controlsLocked) return;
                        draftArLowM = StatusModel.clampMeter(draftArLowM + 10);
                        onArDraftEdited();
                    }
                });
        speedPane.addView(speedStepperRow(t("저속", "Low"),
                stepperCapsule(arLowKmhMinusBtn, arLowKmhVal, arLowKmhPlusBtn),
                stepperCapsule(arLowMMinusBtn, arLowMVal, arLowMPlusBtn)),
                margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(4)));

        arHighKmhVal = text("80 km/h", 12);
        arHighMVal = text("1000 m", 12);
        arHighKmhMinusBtn = iconOnlyButton(DanpungIcons.ICON_MINUS, 13, capBoxDp,
                DanpungColors.TEXT, t("고속 속도 5km/h 감소", "Decrease high speed by 5 km/h"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) { stepArHighKmh(-5); }
                });
        arHighKmhPlusBtn = iconOnlyButton(DanpungIcons.ICON_PLUS, 13, capBoxDp,
                DanpungColors.TEXT, t("고속 속도 5km/h 증가", "Increase high speed by 5 km/h"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) { stepArHighKmh(5); }
                });
        arHighMMinusBtn = iconOnlyButton(DanpungIcons.ICON_MINUS, 13, capBoxDp,
                DanpungColors.TEXT, t("고속 거리 10m 감소", "Decrease high-speed distance by 10 m"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        if (!statusValid || controlsLocked) return;
                        draftArHighM = StatusModel.clampMeter(draftArHighM - 10);
                        onArDraftEdited();
                    }
                });
        arHighMPlusBtn = iconOnlyButton(DanpungIcons.ICON_PLUS, 13, capBoxDp,
                DanpungColors.TEXT, t("고속 거리 10m 증가", "Increase high-speed distance by 10 m"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        if (!statusValid || controlsLocked) return;
                        draftArHighM = StatusModel.clampMeter(draftArHighM + 10);
                        onArDraftEdited();
                    }
                });
        speedPane.addView(speedStepperRow(t("고속", "High"),
                stepperCapsule(arHighKmhMinusBtn, arHighKmhVal, arHighKmhPlusBtn),
                stepperCapsule(arHighMMinusBtn, arHighMVal, arHighMPlusBtn)),
                margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(2)));

        LinearLayout speedSummary = new LinearLayout(this);
        speedSummary.setOrientation(LinearLayout.HORIZONTAL);
        speedSummary.setBaselineAligned(false);
        lowLine = text(t("저속: 확인 중", "Low · Checking"), 10);
        lowLine.setTextSize(10.5f);
        lowLine.setSingleLine(true);
        lowLine.setEllipsize(TextUtils.TruncateAt.END);
        lowLine.setTextColor(DanpungColors.TEXT_MUTED);
        highLine = text(t("고속: 확인 중", "High · Checking"), 10);
        highLine.setTextSize(10.5f);
        highLine.setSingleLine(true);
        highLine.setEllipsize(TextUtils.TruncateAt.END);
        highLine.setTextColor(DanpungColors.TEXT_MUTED);
        highLine.setGravity(Gravity.RIGHT);
        speedSummary.addView(lowLine, new LinearLayout.LayoutParams(0, -2, 1f));
        speedSummary.addView(highLine, margins(new LinearLayout.LayoutParams(0, -2, 1f), dp(6), 0, 0, 0));
        speedPane.addView(speedSummary, margins(new LinearLayout.LayoutParams(-1, -2), dp(2), dp(1), dp(2), 0));

        arCurveView = new ArSpeedCurveView(this);

        LinearLayout nearBody = new LinearLayout(this);
        nearBody.setBaselineAligned(false);
        if (compactLayout) {
            nearBody.setOrientation(LinearLayout.VERTICAL);
            nearBody.addView(fixedPane, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(4)));
            nearBody.addView(speedPane, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(4)));
            nearBody.addView(arCurveView, margins(new LinearLayout.LayoutParams(-1, dp(52)), 0, 0, 0, dp(2)));
        } else {
            nearBody.setOrientation(LinearLayout.HORIZONTAL);
            nearBody.addView(fixedPane, margins(new LinearLayout.LayoutParams(0, -1, 37), 0, dp(2), dp(3), dp(2)));
            nearBody.addView(speedPane, margins(new LinearLayout.LayoutParams(0, -1, 41), dp(3), dp(2), dp(3), dp(2)));
            nearBody.addView(arCurveView, margins(new LinearLayout.LayoutParams(0, -1, 22), dp(3), dp(2), 0, dp(2)));
        }
        near.addView(nearBody, new LinearLayout.LayoutParams(-1, -2));

        arDraftBar = new LinearLayout(this);
        arDraftBar.setOrientation(LinearLayout.HORIZONTAL);
        arDraftBar.setGravity(Gravity.CENTER_VERTICAL);
        arDraftBar.setBaselineAligned(false);
        arDraftBar.setPadding(dp(8), dp(2), dp(4), dp(2));
        arDraftBar.setMinimumHeight(dp(compactLayout ? 32 : 34));
        arDraftHintLine = text(t("슬라이더·스텝퍼로 값을 맞춘 뒤 [적용]을 누르세요", "Adjust values and tap Apply."), compactLayout ? 11 : 12);
        arDraftHintLine.setTypeface(Typeface.DEFAULT_BOLD);
        arDraftHintLine.setTextColor(DanpungColors.TEXT_MUTED);
        arDraftHintLine.setGravity(Gravity.CENTER_VERTICAL);
        arDraftHintLine.setCompoundDrawablePadding(dp(6));
        arDraftBar.addView(arDraftHintLine, new LinearLayout.LayoutParams(0, -2, 1));
        int barBtnH = compactLayout ? 28 : 30;
        arCancelButton = plainButton(t("취소", "Cancel"), new View.OnClickListener() {
            @Override public void onClick(View view) { cancelArDraft(); }
        });
        arCancelButton.setSingleLine(true);
        arCancelButton.setTextSize(compactLayout ? 11.5f : 12f);
        arCancelButton.setPadding(dp(4), 0, dp(4), 0);
        arCancelButton.setMinWidth(0);
        arCancelButton.setMinimumWidth(0);
        arCancelButton.setMinHeight(dp(barBtnH));
        arCancelButton.setMinimumHeight(dp(barBtnH));
        arDraftBar.addView(arCancelButton, margins(new LinearLayout.LayoutParams(dp(68), dp(barBtnH)), dp(6), 0, 0, 0));
        arApplyButton = plainButton(t("적용", "Apply"), new View.OnClickListener() {
            @Override public void onClick(View view) { applyArDraft(); }
        });
        arApplyButton.setSingleLine(true);
        arApplyButton.setTextSize(compactLayout ? 11.5f : 12f);
        arApplyButton.setPadding(dp(4), 0, dp(4), 0);
        arApplyButton.setMinWidth(0);
        arApplyButton.setMinimumWidth(0);
        arApplyButton.setMinHeight(dp(barBtnH));
        arApplyButton.setMinimumHeight(dp(barBtnH));
        arDraftBar.addView(arApplyButton, margins(new LinearLayout.LayoutParams(dp(76), dp(barBtnH)), dp(4), 0, 0, 0));
        near.addView(arDraftBar, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(4), 0, 0));

        LinearLayout distance = sectionCard(page, t("거리 표시", "Distance display"));
        roundToggle = fromStatus(toggle(t("거리 표시 순정처럼", "Round like factory navigation"), "set dist_round ", "dist_round"));
        roundExampleLine = text(t("예: 1,240 m / 385 m 정밀 표시", "Precise distances, e.g. 1,240 m / 385 m"), compactLayout ? 11 : 12);
        roundExampleLine.setTextSize(compactLayout ? 11f : 11.5f);
        roundExampleLine.setTypeface(Typeface.DEFAULT_BOLD);
        roundExampleLine.setTextColor(DanpungColors.TEXT_MUTED);
        roundExampleLine.setSingleLine(true);
        roundExampleLine.setEllipsize(TextUtils.TruncateAt.END);
        roundExampleLine.setBackground(DanpungIcons.leftAccentSurface(density(),
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, DanpungColors.RULE, 7f));
        roundExampleLine.setPadding(dp(9), dp(5), dp(8), dp(5));
        String roundNote = t("기본 꺼짐 · 켜면 순정 단위 반올림 (1km↑ 0.1km · 300m↑ 100m · 미만 10m)", "Off by default. Rounds to 0.1 km from 1 km, 100 m from 300 m and 10 m below that.");
        if (compactLayout) {
            distance.addView(roundToggle, weighted(36, true));
            distance.addView(roundExampleLine, margins(new LinearLayout.LayoutParams(-1, -2), dp(2), dp(2), dp(2), dp(2)));
            note(distance, roundNote);
        } else {
            LinearLayout distRow = new LinearLayout(this);
            distRow.setOrientation(LinearLayout.HORIZONTAL);
            distRow.setGravity(Gravity.CENTER_VERTICAL);
            distRow.setBaselineAligned(false);
            distRow.addView(roundToggle, new LinearLayout.LayoutParams(dp(260), -2));
            distRow.addView(roundExampleLine, margins(new LinearLayout.LayoutParams(-2, -2), dp(8), 0, 0, 0));
            TextView roundNoteView = text(roundNote, 12);
            roundNoteView.setTextSize(11.5f);
            roundNoteView.setTextColor(DanpungColors.TEXT_MUTED);
            roundNoteView.setPadding(dp(8), 0, dp(2), 0);
            distRow.addView(roundNoteView, new LinearLayout.LayoutParams(0, -2, 1));
            distance.addView(distRow, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private LinearLayout speedStepperRow(String badgeLabel, LinearLayout kmhCap, LinearLayout mCap) {
        TextView badge = text(badgeLabel, 11);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(DanpungColors.TEXT_MUTED);
        badge.setGravity(Gravity.CENTER);
        badge.setMinWidth(dp(30));
        badge.setSingleLine(true);

        if (veryCompactLayout) {
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            badge.setGravity(Gravity.LEFT);
            col.addView(badge, margins(new LinearLayout.LayoutParams(-2, -2), dp(2), 0, 0, dp(2)));
            col.addView(kmhCap, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(2)));
            col.addView(mCap, new LinearLayout.LayoutParams(-1, -2));
            return col;
        }

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBaselineAligned(false);
        row.addView(badge, margins(new LinearLayout.LayoutParams(dp(30), -2), 0, 0, dp(4), 0));
        row.addView(kmhCap, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView arrow = text("→", 11);
        arrow.setTextColor(DanpungColors.TEXT_MUTED);
        arrow.setGravity(Gravity.CENTER);
        arrow.setPadding(dp(4), 0, dp(4), 0);
        row.addView(arrow, new LinearLayout.LayoutParams(-2, -2));
        row.addView(mCap, new LinearLayout.LayoutParams(0, -2, 1f));
        return row;
    }

    private void stepArLowKmh(int delta) {
        if (!statusValid || controlsLocked) return;
        if (delta < 0) {
            draftArLowKmh = StatusModel.clampKmh(draftArLowKmh + delta);
        } else if (draftArLowKmh < draftArHighKmh) {
            int maxLow = Math.min(195, draftArHighKmh - 5);
            draftArLowKmh = Math.min(maxLow, StatusModel.clampKmh(draftArLowKmh + delta));
        }
        onArDraftEdited();
    }

    private void stepArHighKmh(int delta) {
        if (!statusValid || controlsLocked) return;
        if (delta > 0) {
            draftArHighKmh = StatusModel.clampKmh(draftArHighKmh + delta);
        } else if (draftArLowKmh < draftArHighKmh) {
            int minHigh = Math.max(5, draftArLowKmh + 5);
            draftArHighKmh = Math.max(minHigh, StatusModel.clampKmh(draftArHighKmh + delta));
        }
        onArDraftEdited();
    }

    private int arChangedCount() {
        int changed = 0;
        if (draftArDistM != savedArDistM) changed++;
        if (draftArLowKmh != savedArLowKmh) changed++;
        if (draftArLowM != savedArLowM) changed++;
        if (draftArHighKmh != savedArHighKmh) changed++;
        if (draftArHighM != savedArHighM) changed++;
        return changed;
    }

    private boolean arDraftValid() {
        return draftArLowKmh < draftArHighKmh
                || (draftArLowKmh == savedArLowKmh && draftArHighKmh == savedArHighKmh);
    }

    private void onArDraftEdited() {
        arDraftDirty = arChangedCount() > 0;
        renderArDraft();
        refreshCommonTabNote();
    }

    private void cancelArDraft() {
        draftArDistM = savedArDistM;
        draftArLowKmh = savedArLowKmh;
        draftArLowM = savedArLowM;
        draftArHighKmh = savedArHighKmh;
        draftArHighM = savedArHighM;
        arDraftDirty = false;
        renderArDraft();
        refreshCommonTabNote();
    }

    private void applyArDraft() {
        if (!statusValid || controlsLocked || !arDraftDirty || !arDraftValid()) return;
        List<String> cmds = new ArrayList<String>(5);
        if (draftArDistM != savedArDistM) cmds.add("set ar_dist_m " + draftArDistM);
        boolean lowKmhChanged = draftArLowKmh != savedArLowKmh;
        boolean highKmhChanged = draftArHighKmh != savedArHighKmh;
        if (lowKmhChanged && highKmhChanged) {
            if (draftArHighKmh > savedArHighKmh) {
                cmds.add("set ar_high_kmh " + draftArHighKmh);
                cmds.add("set ar_low_kmh " + draftArLowKmh);
            } else {
                cmds.add("set ar_low_kmh " + draftArLowKmh);
                cmds.add("set ar_high_kmh " + draftArHighKmh);
            }
        } else if (lowKmhChanged) {
            cmds.add("set ar_low_kmh " + draftArLowKmh);
        } else if (highKmhChanged) {
            cmds.add("set ar_high_kmh " + draftArHighKmh);
        }
        if (draftArLowM != savedArLowM) cmds.add("set ar_low_m " + draftArLowM);
        if (draftArHighM != savedArHighM) cmds.add("set ar_high_m " + draftArHighM);
        if (cmds.isEmpty()) {
            arDraftDirty = false;
            renderArDraft();
            refreshCommonTabNote();
            return;
        }
        MAIN.removeCallbacks(retryState);
        retryPending = false;
        enable(false);
        showResult(t("설정 적용 중... (", "Applying (") + cmds.size() + t("건)", " changes)"));
        submitBatch(cmds, new Bridge.BatchListener() {
            @Override public void finished(int appliedCount, int totalCount, String failedAction, int exitCode, String output) {
                suppressUnreadJobBanner = true;
                if (exitCode == 0) {
                    arDraftDirty = false;
                    showResult(t("근접 안내 설정 ", "Close-up settings applied · ") + totalCount + t("건 적용 완료", " total"), false);
                } else {
                    String err = StatusModel.parse(output).outputText().trim();
                    if (err.length() == 0) err = output == null ? "" : output.trim();
                    showResult(t("적용 실패 (", "Failed (") + appliedCount + "/" + totalCount + "): " + err, true);
                }
                if (alive()) {
                    call("ui-state");
                } else {
                    enable(true);
                }
            }
        });
    }

    private void renderArDraft() {
        if (distanceLine == null || arDraftBar == null) return;
        if (statusValid) {
            distanceLine.setText(status.arDraftLine(draftArDistM, draftArLowKmh, draftArLowM,
                    draftArHighKmh, draftArHighM, arDraftDirty));
            boolean speed = status.on("ar_speed");
            pill(speedState, speed ? t("적용 중", "Applying") : t("대기", "Idle"), speed ? DanpungColors.EMERALD : DanpungColors.TEXT_MUTED);
            pill(fixedState, speed ? t("대기", "Idle") : t("적용 중", "Applying"), speed ? DanpungColors.TEXT_MUTED : DanpungColors.EMERALD);
        } else {
            distanceLine.setText(t("근접 안내 전환 거리: 확인 중", "Close-up guidance · Checking"));
            pill(speedState, t("확인 중", "Checking"), DanpungColors.TEXT_DIM);
            pill(fixedState, t("확인 중", "Checking"), DanpungColors.TEXT_DIM);
        }
        boolean fixedDirty = arDraftInit && draftArDistM != savedArDistM;
        arFixedValueLine.setText(draftArDistM + " m" + (fixedDirty ? t(" · 미적용", " · Pending") : ""));
        arFixedValueLine.setTextColor(fixedDirty ? DanpungColors.AMBER : DanpungColors.TEXT);
        for (int i = 0; i < arPresetButtons.length; i++) {
            if (arPresetButtons[i] != null) {
                styleSegmentButton(arPresetButtons[i], arDraftInit && draftArDistM == PRESETS[i]);
            }
        }
        if (arDistSlider != null) arDistSlider.setValue(draftArDistM);

        boolean valid = arDraftValid();
        boolean lowKmhDirty = arDraftInit && draftArLowKmh != savedArLowKmh;
        boolean lowMDirty = arDraftInit && draftArLowM != savedArLowM;
        boolean highKmhDirty = arDraftInit && draftArHighKmh != savedArHighKmh;
        boolean highMDirty = arDraftInit && draftArHighM != savedArHighM;
        if (arLowKmhVal != null) {
            arLowKmhVal.setText(draftArLowKmh + " km/h");
            arLowKmhVal.setTextColor(!valid ? DanpungColors.CRIMSON : lowKmhDirty ? DanpungColors.AMBER : DanpungColors.TEXT);
        }
        if (arLowMVal != null) {
            arLowMVal.setText(draftArLowM + " m");
            arLowMVal.setTextColor(lowMDirty ? DanpungColors.AMBER : DanpungColors.TEXT);
        }
        if (arHighKmhVal != null) {
            arHighKmhVal.setText(draftArHighKmh + " km/h");
            arHighKmhVal.setTextColor(!valid ? DanpungColors.CRIMSON : highKmhDirty ? DanpungColors.AMBER : DanpungColors.TEXT);
        }
        if (arHighMVal != null) {
            arHighMVal.setText(draftArHighM + " m");
            arHighMVal.setTextColor(highMDirty ? DanpungColors.AMBER : DanpungColors.TEXT);
        }
        boolean lowDirty = lowKmhDirty || lowMDirty;
        boolean highDirty = highKmhDirty || highMDirty;
        lowLine.setText(t("저속 ≤", "Low ≤ ") + draftArLowKmh + "km/h · " + draftArLowM + "m");
        lowLine.setTextColor(!valid ? DanpungColors.CRIMSON : lowDirty ? DanpungColors.AMBER : DanpungColors.TEXT_MUTED);
        highLine.setText(t("고속 ≥", "High ≥ ") + draftArHighKmh + "km/h · " + draftArHighM + "m");
        highLine.setTextColor(!valid ? DanpungColors.CRIMSON : highDirty ? DanpungColors.AMBER : DanpungColors.TEXT_MUTED);

        if (arCurveView != null) {
            arCurveView.update(draftArDistM, draftArLowKmh, draftArLowM, draftArHighKmh, draftArHighM,
                    statusValid && status.on("ar_speed"), status.number("ar_kmh", -1),
                    status.number("ar_win", -1), valid);
        }

        int dotColor;
        boolean dotGlow = false;
        if (!valid) {
            arDraftHintLine.setText(t("저속 속도는 고속 속도보다 작아야 합니다", "Low speed must be below high speed"));
            arDraftHintLine.setTextColor(DanpungColors.CRIMSON);
            dotColor = DanpungColors.CRIMSON;
        } else if (arDraftDirty) {
            arDraftHintLine.setText(t("미적용 변경 ", "Pending changes · ") + arChangedCount() + t("건", ""));
            arDraftHintLine.setTextColor(DanpungColors.AMBER);
            dotColor = DanpungColors.AMBER;
            dotGlow = true;
        } else {
            arDraftHintLine.setText(t("슬라이더·스텝퍼로 값을 맞춘 뒤 [적용]을 누르세요", "Adjust values and tap Apply."));
            arDraftHintLine.setTextColor(DanpungColors.TEXT_MUTED);
            dotColor = DanpungColors.TEXT_DIM;
        }
        arDraftHintLine.setCompoundDrawablesWithIntrinsicBounds(
                DanpungIcons.dot(dp(8), dotColor, dotGlow), null, null, null);
        GradientDrawable barBg = shape(arDraftDirty ? DanpungColors.DIRTY_BG : DanpungColors.CARD_SUBTLE, dp(8));
        barBg.setStroke(dp(1), !valid ? DanpungColors.CRIMSON
                : arDraftDirty ? DanpungColors.DIRTY_BORDER : DanpungColors.RULE);
        arDraftBar.setBackground(barBg);
        applyArDraftEnabled(!controlsLocked);
    }

    private void applyArDraftEnabled(boolean on) {
        if (arApplyButton == null) return;
        boolean arOk = on && statusValid;
        for (int i = 0; i < arPresetButtons.length; i++) {
            if (arPresetButtons[i] != null) arPresetButtons[i].setEnabled(arOk);
        }
        if (arDistSlider != null) arDistSlider.setEnabled(arOk);
        if (arFixedMinusBtn != null) arFixedMinusBtn.setEnabled(arOk && draftArDistM > 50);
        if (arFixedPlusBtn != null) arFixedPlusBtn.setEnabled(arOk && draftArDistM < 1000);
        if (arLowKmhMinusBtn != null) arLowKmhMinusBtn.setEnabled(arOk && draftArLowKmh > 0);
        if (arLowKmhPlusBtn != null) {
            arLowKmhPlusBtn.setEnabled(arOk && draftArLowKmh < draftArHighKmh
                    && draftArHighKmh - draftArLowKmh > 5 && draftArLowKmh < 195);
        }
        if (arLowMMinusBtn != null) arLowMMinusBtn.setEnabled(arOk && draftArLowM > 50);
        if (arLowMPlusBtn != null) arLowMPlusBtn.setEnabled(arOk && draftArLowM < 1000);
        if (arHighKmhMinusBtn != null) {
            arHighKmhMinusBtn.setEnabled(arOk && draftArLowKmh < draftArHighKmh
                    && draftArHighKmh - draftArLowKmh > 5 && draftArHighKmh > 5);
        }
        if (arHighKmhPlusBtn != null) arHighKmhPlusBtn.setEnabled(arOk && draftArHighKmh < 200);
        if (arHighMMinusBtn != null) arHighMMinusBtn.setEnabled(arOk && draftArHighM > 50);
        if (arHighMPlusBtn != null) arHighMPlusBtn.setEnabled(arOk && draftArHighM < 1000);
        if (arCancelButton != null) arCancelButton.setEnabled(arOk && arDraftDirty);
        boolean canApply = arOk && arDraftDirty && arDraftValid();
        stylePrimaryAction(arApplyButton, canApply);
        arApplyButton.setEnabled(canApply);
    }

    private void diagnosticsPage(LinearLayout page) {
        pageTitle(page, UiText.label(TABS[DIAG_TAB]), t("연결·동글·공조·설치 상태 점검과 복구", "Check connections, Wi-Fi, climate and installation"));
        LinearLayout checks = createSectionCard(t("진단 결과", "Results"), false, MOD);
        List<Button> diagBtns = new ArrayList<Button>(DIAG_LABELS.length);
        for (int i = 0; i < DIAG_LABELS.length; i++) {
            final String action = DIAG_ACTIONS[i];
            Button btn = button(UiText.label(DIAG_LABELS[i]), new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (controlsLocked) return;
                    runDiagnostic(action);
                }
            });
            btn.setTextSize(compactLayout ? 11f : 12f);
            diagTabButtons[i] = btn;
            diagBtns.add(btn);
        }
        checks.addView(segmentedTrack(diagBtns, viewportWidthDp < 800 ? 4 : DIAG_LABELS.length),
                margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(1), 0, dp(4)));
        renderDiagTabs();

        diagOutput = text(diagnosticHint(), 12);
        diagOutput.setTypeface(Typeface.DEFAULT);
        diagOutput.setMinHeight(dp(compactLayout ? 64 : 88));
        diagOutput.setTextIsSelectable(true);
        diagOutput.setTextColor(DanpungColors.TEXT_SOFT);
        diagOutput.setBackground(DanpungIcons.wellSurface(density(), 7f));
        diagOutput.setPadding(dp(8), dp(6), dp(8), dp(6));
        // Let the existing page scroll carry all rows, including multiple adapters.
        checks.addView(diagOutput, margins(new LinearLayout.LayoutParams(-1, -2), dp(1), 0, dp(1), 0));
        diagnosticCards = new LinearLayout(this);
        diagnosticCards.setOrientation(LinearLayout.VERTICAL);
        diagnosticCards.setVisibility(View.GONE);
        checks.addView(diagnosticCards, new LinearLayout.LayoutParams(-1, -2));
        checks.addView(fromStatus(button(t("이번 연결의 적용 결과", "Current session features"), new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (controlsLocked || !statusValid || !alive()) return;
                showConnectionReport = true;
                call("ui-state");
            }
        })), margins(new LinearLayout.LayoutParams(-1, dp(40)), 0, dp(6), 0, 0));
        wifiGuideButton = plainButton(t("USB Wi-Fi 드라이버 안내 · JMK QR", "USB Wi-Fi driver guide · JMK QR"),
                new View.OnClickListener() {
                    @Override public void onClick(View view) { showWifiGuide(true); }
                });
        checks.addView(wifiGuideButton, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(4), 0, 0));
        updateWifiGuide();

        // Let long results scroll alongside the module controls. A single
        // stretched LivePatch card used to put its note below the fold.
        LinearLayout maintenance = new LinearLayout(this);
        maintenance.setOrientation(LinearLayout.VERTICAL);
        LinearLayout patch = sectionCard(maintenance, "LivePatch", false, MOD);
        diagnosticBuild = text(t("빌드 확인 중", "Checking build"), 12);
        diagnosticBuild.setTextColor(DanpungColors.LINK);
        diagnosticBuild.setPadding(dp(2), dp(5), dp(2), dp(5));
        diagnosticBuild.setOnClickListener(buildInfo());
        patch.addView(diagnosticBuild);
        livepatchLine = text(t("적용 상태 확인 중", "Checking applied files"), compactLayout ? 12 : 13);
        livepatchLine.setTypeface(Typeface.DEFAULT_BOLD);
        livepatchLine.setPadding(dp(2), dp(1), dp(2), dp(4));
        patch.addView(livepatchLine);

        LinearLayout lpMetrics = new LinearLayout(this);
        lpMetrics.setOrientation(LinearLayout.HORIZONTAL);
        lpMetrics.setBaselineAligned(false);
        TextView[] outVal = new TextView[1];
        lpMountTile = accentMetricTile(lpMetrics, t("기존 파일", "Existing files"), DanpungColors.EMERALD, outVal);
        lpMountVal = outVal[0];
        lpFarmTile = accentMetricTile(lpMetrics, t("추가 파일", "Added files"), DanpungColors.SKY, outVal);
        lpFarmVal = outVal[0];
        patch.addView(lpMetrics, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(5)));

        livepatchSafeButton = fromStatus(button(t("안전 모드 전환 (순정 부팅)", "Safe mode (stock boot)"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                boolean safe = status.livepatchSafe();
                String question = safe
                        ? t("안전 모드를 해제하고 헤드유닛을 재부팅할까요? 다음 부팅부터 단풍 패치가 다시 적용됩니다.", "Leave Safe mode and reboot? Danpung patches will apply on the next boot.")
                        : t("안전 모드로 전환하고 헤드유닛을 재부팅할까요? 다음 부팅부터 단풍 패치 없이 순정 상태로 부팅됩니다.", "Enter Safe mode and reboot? The next boot will use stock software without Danpung patches.");
                final String action = safe ? "livepatch-safe off" : "livepatch-safe on";
                MainActivity.this.dialogBuilder().setMessage(question).setNegativeButton(t("취소", "Cancel"), null)
                    .setPositiveButton(t("실행", "Run"), new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) { call(action); }
                    }).show();
            }
        }));
        livepatchSafeButton.setSingleLine(true);
        livepatchSafeButton.setEllipsize(TextUtils.TruncateAt.END);
        livepatchSafeButton.setTextSize(compactLayout ? 11.5f : 12f);
        livepatchRepairButton = button(t("패치 다시 빌드 (복구)", "Rebuild patches"), confirm(
                t("단풍 패치를 다시 빌드하고 적용 상태를 확인할까요?\n내비·CarPlay·Android Auto가 재시작될 수 있습니다. ",
                  "Rebuild Danpung patches and verify their status?\nNavigation, CarPlay and Android Auto may restart. ")
                + t("권한 변경은 재부팅 후 반영됩니다.", "Reboot afterwards to apply permission changes."), "livepatch-repair"));
        livepatchRepairButton.setSingleLine(true);
        livepatchRepairButton.setEllipsize(TextUtils.TruncateAt.END);
        livepatchRepairButton.setTextSize(compactLayout ? 11.5f : 12f);
        List<Button> lpBtns = Arrays.asList(livepatchSafeButton, livepatchRepairButton);
        jobActions.addAll(lpBtns);
        patch.addView(adaptiveButtons(lpBtns, veryCompactLayout ? 1 : 2, compactLayout ? 34 : 36));
        Button serviceGuide = plainButton(t("다른 패키지 정비 안내", "Other packages"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                titledDialog(t("JMK Wi-Fi 설치 · HMG-API 제거", "JMK Wi-Fi install · HMG-API removal"))
                        .setMessage(maintenanceGuide())
                        .setPositiveButton(t("닫기", "Close"), null).show();
            }
        });
        markChange(serviceGuide, NEW, null);
        patch.addView(serviceGuide, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(3), 0, 0));
        note(patch, t("업데이트는 정보에서, 제거는 NEMESIS Manager에서 진행 (화면 미출력 시 복구 불가)", "Update under About. Remove in NEMESIS Manager. A blank display prevents in-app recovery."));

        twoColumnRow(page, checks, 58, maintenance, 42);

        dModuleGroup = sectionCard(maintenance, t("D 네이티브 모듈 상태", "D modules"));
        dModuleGroup.setVisibility(View.GONE);
        dModuleStatus = text("", compactLayout ? 12 : 13);
        dModuleGroup.addView(dModuleStatus);
        Button reset = fromStatus(button(t("전체 복구", "Restore all"), confirm(t("모든 D 모듈의 차단 설정과 충돌 기록을 초기화할까요?", "Clear all D module blocks and crash history?"), "d-reset")));
        List<Button> moduleButtons = Arrays.asList(dModuleButton(true), dModuleButton(false), reset);
        jobActions.addAll(moduleButtons);
        dModuleControls = developerRow(adaptiveButtons(moduleButtons, veryCompactLayout ? 2 : 3, compactLayout ? 34 : 36));
        dModuleGroup.addView(dModuleControls);

        memoryGroup = developerCard(maintenance, t("연결 전후 라이브러리 메모리", "Library memory on reconnect"));
        memoryGroup.setVisibility(View.GONE);
        memoryResult = text(LibraryTrial.hint(), compactLayout ? 12 : 13);
        memoryResult.setTextColor(DanpungColors.TEXT_SOFT);
        memoryResult.setPadding(dp(2), dp(4), dp(2), dp(6));
        memoryGroup.addView(memoryResult);
        Button begin = fromStatus(button(t("측정 시작", "Start test"), confirm(t(
                "이전 결과를 지우고 다음 연결부터 메모리를 측정할까요? 첫 연결과 세 번째 연결 2초 후에 단풍 라이브러리의 공유·전용 메모리와 화면 표시 시간을 확인합니다.",
                "Replace any prior result and measure the next three connections? The test reads shared and private memory for Danpung libraries two seconds after connections one and three and records foreground timing."), "memory arm")));
        memoryGroup.addView(adaptiveButtons(Arrays.asList(begin,
                commandButton(t("측정 결과", "Read results"), "memory status"),
                button(t("중단·지우기", "Stop and clear"), confirm(t("이번 측정을 중단하고 결과를 지울까요?",
                        "Stop and clear this measurement?"), "memory clear"))), veryCompactLayout ? 2 : 3, compactLayout ? 32 : 35));

        patternGroup = sectionCard(page, t("계기판 패턴 시험", "Cluster test"), true, MOD);
        patternGroup.setVisibility(View.GONE);
        note(patternGroup, t("P단·폰 미연결 시 동작 · 계기판을 촬영하며 누르세요 (결과는 USB 저장에 포함).", "Park in P and disconnect phones. Film the cluster while testing. Results are included in USB logs."));
        List<Button> testControls = new ArrayList<Button>(2);
        testControls.add(commandButton(t("변속 값 읽기 (표시 없음)", "Read gear (no display)"), "pattern check"));
        testControls.add(plainButton(t("시험 중단", "Stop test"), new View.OnClickListener() {
            // A second press while the first is on its way asks nothing new.
            @Override public void onClick(View view) { stopBridge.run("pattern-stop", stopped); }
        }));
        patternGroup.addView(adaptiveButtons(testControls, 2, compactLayout ? 32 : 34));
        String[] patLabels = new String[PATTERNS.length];
        String[] patCalls = new String[PATTERNS.length];
        for (int i = 0; i < PATTERNS.length; i++) {
            patLabels[i] = UiText.label(PATTERNS[i][1]);
            patCalls[i] = "pattern " + PATTERNS[i][0];
        }
        patternGroup.addView(adaptiveRow(patLabels, patCalls, compactLayout ? 4 : 5, compactLayout ? 32 : 34));
    }

    private Button dModuleButton(final boolean on) {
        return fromStatus(button(on ? t("모듈 켜기", "Enable") : t("모듈 끄기", "Disable"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                MainActivity.this.titledDialog(on ? t("켤 D 모듈 선택", "Enable a D module") : t("끌 D 모듈 선택", "Disable a D module"))
                    .setItems(D_MODULES, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int index) {
                            call("d-set " + D_MODULES[index] + (on ? " on" : " off"));
                        }
                    }).setNegativeButton(t("취소", "Cancel"), null).show();
            }
        }));
    }

    private void renderDModules() {
        String cleared = status.get("doff_cleared", status.get("sys.danpung.doff_cleared", ""));
        if (cleared.length() == 0) {
            // API 18 SDK에는 숨겨진 속성 읽기 API가 없다. 이전 펌웨어에서 접근할 수 없어도 진단은 계속한다.
            try {
                cleared = (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                        .invoke(null, "sys.danpung.doff_cleared");
            } catch (Exception ignored) {
            } catch (LinkageError ignored) {
            }
        }
        String summary = status.dModuleSummary(cleared);
        dModuleGroup.setVisibility(summary.length() > 0 ? View.VISIBLE : View.GONE);
        dModuleStatus.setText(summary);
        dModuleControls.setVisibility(status.on("dev_mode") && status.hasDModuleStatus() ? View.VISIBLE : View.GONE);
    }

    private void runDiagnostic(String action) {
        activeDiagAction = action;
        renderDiagTabs();
        setDiagText("diag wifi".equals(action) ? t("USB Wi-Fi 동글 확인 중…", "Checking USB Wi-Fi…") : t("진단 결과 확인 중…", "Running diagnostics…"));
        pageScroll.scrollTo(0, 0);
        call(action);
    }

    private void dismissWifiNotice() {
        if (wifiNotice != null) {
            wifiNotice.dismiss();
            wifiNotice = null;
        }
    }

    boolean routeReady() {
        return visible && alive() && statusValid && !controlsLocked && !jobActive() && !status.on("lp_safe");
    }

    void refreshRoute() {
        if (visible && alive()) call("ui-state");
    }

    void refreshAcknowledgement() {
        if (releaseRead != null) releaseRead.setText(news.acknowledgement());
    }

    String releaseChannel() {
        return statusValid ? WhatsNew.channel(status) : "";
    }

    // A prior USB job can remain unread across updates. It must not
    // suppress the APK's local release notice on every subsequent launch.
    private final Runnable noticeFallback = new Runnable() {
        @Override public void run() { updateReleaseNotice(); }
    };

    private void scheduleNotice() {
        MAIN.removeCallbacks(noticeFallback);
        MAIN.postDelayed(noticeFallback, 1800L);
    }

    private void updateReleaseNotice() {
        if (!visible || !alive() || jobActive() || routes.showing() || status.on("lp_safe")
                || (languageDialog != null && languageDialog.isShowing())
                || (wifiNotice != null && wifiNotice.isShowing())) return;
        news.show(statusValid ? status : StatusModel.parse(""), false, viewportHeightDp);
    }

    private void updateWifiNotice() {
        if (news.showing() || routes.showing()) return;
        if (manualWifiGuide && wifiNotice != null && wifiNotice.isShowing()) return;
        if (!"missing".equals(status.get("wifi_notice", ""))) {
            dismissWifiNotice();
            return;
        }
        if (!visible || !alive() || wifiNoticeShown || jobActive() || status.on("lp_safe")) return;
        wifiNoticeShown = true;
        showWifiGuide(false);
    }

    private String maintenanceGuide() {
        String current = statusValid ? status.maintenanceText()
                : t("적용 상태 미확인 · 진단을 다시 확인하세요.", "Patch status unavailable. Check Diagnostics again.");
        return current + "\n\n" + t(
                "JMK Wi-Fi로 이미 무선 연결이 되면 다시 설치할 필요가 없습니다. 처음 설치할 때는 단풍보다 먼저 설치하세요.\n\n"
                + "단풍을 제거한 상태에서 HMG-API 제거가 남았다면, 단풍을 다시 설치하기 전에 공식 제거와 재부팅을 마치세요.\n\n"
                + "단풍 사용 중에는 NEMESIS가 라이브러리와 권한 폴더를 읽기 전용으로 보호할 수 있습니다. 정비가 필요할 때만 다음 순서로 진행하세요.\n\n"
                + "1. P단에 정차하고 로그와 설정을 USB에 백업하세요.\n"
                + "2. 진단 → 안전 모드 전환 (순정 부팅) 후 재부팅하세요. 모든 LivePatch 패키지가 정지합니다.\n"
                + "3. 진단에서 ‘패치 해제 확인’이 보일 때만 공식 설치기나 제거기로 한 건씩 진행하세요. 미확인 상태이거나 작업이 실패하면 중단하세요.\n"
                + "4. 완료 후 진단 → 안전 모드 해제 (단풍 복귀) → 재부팅 → 무결성 순서로 확인하세요.\n\n"
                + "시스템 폴더를 강제로 변경하거나 백업과 복구 기록을 지우지 마세요.",
                "If wireless projection already works with JMK Wi-Fi, keep the driver. For a new setup, install it before Danpung.\n\n"
                + "If Danpung is already removed and HMG-API removal is pending, finish the official uninstall and restart before reinstalling Danpung.\n\n"
                + "NEMESIS may protect the library and permissions folders as read-only. Only when maintenance is needed, follow these steps.\n\n"
                + "1. Park in P and back up logs and settings to USB.\n"
                + "2. Open Diagnostics → Safe mode (stock boot) and restart. This pauses every LivePatch package.\n"
                + "3. Wait for ‘Patches inactive’ in Diagnostics. Use one official installer or uninstaller at a time. Stop on failure or if the status is uncertain.\n"
                + "4. When finished, go to Diagnostics → Leave Safe mode, restart and check integrity.\n\n"
                + "Do not force system changes or delete backups or recovery records.");
    }

    private void showWifiGuide(boolean manual) {
        dismissWifiNotice();
        manualWifiGuide = manual;
        boolean missing = "missing".equals(status.get("wifi_notice", ""));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(veryCompactLayout ? 6 : 12);
        body.setPadding(pad, dp(6), pad, dp(6));
        int edge = JmkQr.edge(getResources().getDisplayMetrics(), viewportHeightDp);
        body.addView(new JmkQr(this), new LinearLayout.LayoutParams(edge, edge));
        LinearLayout instructions = new LinearLayout(this);
        instructions.setOrientation(LinearLayout.VERTICAL);
        instructions.setPadding(pad, 0, 0, 0);
        TextView address = text(JmkQr.URL, veryCompactLayout ? 12 : 14);
        address.setTextIsSelectable(true);
        address.setTextColor(DanpungColors.SKY);
        instructions.addView(address);
        instructions.addView(text(t("내장 Wi-Fi가 없다면 USB 동글과 WLAN 지원 패키지가 필요합니다. 정차 후 QR 코드를 스캔해 JMK Wi-Fi Driver (jmk-wifi)를 확인하세요.",
                "Without built-in Wi-Fi, use a USB adapter and a WLAN driver. Scan while parked for JMK Wi-Fi Driver (jmk-wifi)."), veryCompactLayout ? 12 : 14));
        if (missing) instructions.addView(text(t("이미 설치했다면 동글을 연결한 뒤 다시 확인하세요.",
                "Already installed? Connect the adapter and check again."), 12));
        instructions.addView(text(maintenanceGuide(), veryCompactLayout ? 11 : 12));
        body.addView(instructions, new LinearLayout.LayoutParams(0, -2, 1));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        wifiNotice = titledDialog(missing ? t("Wi-Fi 장치를 찾을 수 없습니다", "No Wi-Fi device found") : "JMK Wi-Fi Driver")
                .setView(scroll)
                .setNegativeButton(t("닫기", "Close"), null)
                .setPositiveButton(t("동글 확인", "Check Wi-Fi"), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        if (!visible || !alive() || controlsLocked) return;
                        show(DIAG_TAB);
                        runDiagnostic("diag wifi");
                    }
                }).show();
        wifiNotice.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override public void onDismiss(DialogInterface dialog) {
                if (!manualWifiGuide && shownPage != DIAG_TAB) updateReleaseNotice();
            }
        });
    }

    private void setDiagText(String value) {
        diagnosticResult = null;
        diagnosticCards.removeAllViews();
        diagnosticCards.setVisibility(View.GONE);
        diagOutput.setVisibility(View.VISIBLE);
        lastDiagText = value;
        diagOutput.setTypeface(activeDiagAction.length() > 0 && value.indexOf('=') >= 0
                ? Typeface.MONOSPACE : Typeface.DEFAULT);
        diagOutput.setText(value);
    }

    private void displayReport(DiagnosticReport snapshot) {
        diagnosticResult = snapshot;
        lastDiagText = "";
        diagOutput.setVisibility(View.GONE);
        snapshot.render(this, diagnosticCards, veryCompactLayout);
        diagnosticCards.setVisibility(View.VISIBLE);
    }

    private void clearTransientDiagnostics() {
        // Never present a previous inspection as a fresh reading.
        if (!"diag conn".equals(activeDiagAction) && !"diag wifi".equals(activeDiagAction) && !"diag climate".equals(activeDiagAction)
                && !"diag integrity".equals(activeDiagAction) && !"livepatch-status".equals(activeDiagAction)) return;
        activeDiagAction = "";
        renderDiagTabs();
        setDiagText(diagnosticHint());
    }

    private void updateWifiGuide() {
        if (wifiGuideButton != null) wifiGuideButton.setVisibility(
                "diag climate".equals(activeDiagAction) || "diag integrity".equals(activeDiagAction)
                        || "livepatch-status".equals(activeDiagAction) ? View.GONE : View.VISIBLE);
    }

    private void renderDiagTabs() {
        updateWifiGuide();
        for (int i = 0; i < diagTabButtons.length; i++) {
            if (diagTabButtons[i] != null) {
                styleSegmentButton(diagTabButtons[i], DIAG_ACTIONS[i].equals(activeDiagAction));
            }
        }
    }

    private boolean wideCarPlayPanel() {
        return rawPanelWidthPx == 1920 && displayProfile.mode == ClimateLayoutSpec.DisplayProfile.MODE_WIDE_HERO;
    }

    private void updateCpEditor(boolean idle) {
        if (cpEditor == null) return;
        boolean available = status.cpWideAvailable();
        cpEditorHost.setVisibility(available ? View.VISIBLE : View.GONE);
        cpEditor.update(status, statusValid, idle && available && status.on("projection_climate"));
    }

    private void carplayPage(LinearLayout page) {
        boolean wide = wideCarPlayPanel();
        pageTitle(page, UiText.label(TABS[CARPLAY_TAB]), wide
                ? t("화면 배율, 내비 안내음과 공조 버튼 배치", "Display scale, navigation audio and climate layout")
                : t("화면 배율과 내비 안내음", "Display scale and navigation audio"));
        float d = density();
        LinearLayout climate = createSectionCard(t("연결 상태", "Connection status"), false, MOD);
        cpModeLine = text(t("CarPlay 모드 확인 중", "Checking CarPlay mode"), compactLayout ? 12 : 13);
        climate.addView(cpModeLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(4), 0, dp(2)));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(veryCompactLayout ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        statusRow.setBaselineAligned(false);
        cpClimateLine = text(t("CarPlay 공조 상태: 확인 중", "CarPlay climate · Checking"), compactLayout ? 11 : 12);
        cpClimateLine.setTextSize(compactLayout ? 11.5f : 12f);
        cpClimateLine.setBackground(DanpungIcons.leftAccentSurface(d,
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, DanpungColors.RULE, 7f));
        cpClimateLine.setPadding(dp(9), dp(5), dp(6), dp(5));
        cpThemeLine = text(t("CarPlay 테마 상태: 확인 중", "CarPlay theme · Checking"), compactLayout ? 11 : 12);
        cpThemeLine.setTextSize(compactLayout ? 11.5f : 12f);
        cpThemeLine.setBackground(DanpungIcons.leftAccentSurface(d,
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, DanpungColors.RULE, 7f));
        cpThemeLine.setPadding(dp(9), dp(5), dp(6), dp(5));
        if (veryCompactLayout) {
            statusRow.addView(cpClimateLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(2)));
            statusRow.addView(cpThemeLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(2)));
        } else {
            statusRow.addView(cpClimateLine, margins(new LinearLayout.LayoutParams(0, -1, 1), 0, dp(2), dp(3), dp(2)));
            statusRow.addView(cpThemeLine, margins(new LinearLayout.LayoutParams(0, -1, 1), dp(3), dp(2), 0, dp(2)));
        }
        climate.addView(statusRow, new LinearLayout.LayoutParams(-1, -2));
        cpAppearanceLine = text(t("CarPlay 주야간 신호 확인 중", "Checking CarPlay day/night signal"), compactLayout ? 11 : 12);
        cpAppearanceLine.setPadding(dp(6), dp(3), dp(6), dp(3));
        climate.addView(cpAppearanceLine, new LinearLayout.LayoutParams(-1, -2));

        cpThemeRetry = fromStatus(button(t("테마 보호 해제 · 다시 연결", "Reset theme protection"), confirm(
                t("CarPlay 연결을 종료한 뒤 눌러 주세요. 이번 시동의 테마 보호를 해제하고 다음 iPhone 연결에서 다시 시도합니다.", "Disconnect CarPlay first. This resets theme protection for this boot so the next iPhone connection can try again."), "cp-theme-retry")));
        cpThemeRetry.setVisibility(View.GONE);
        climate.addView(cpThemeRetry, weighted(34, true));
        vehicleDemo = fromStatus(toggle(t("차량 앱 · 아이오닉 5 테크 데모", "Vehicle app · IONIQ 5 tech demo"), "set cp_demo ", "cp_demo"));
        climate.addView(vehicleDemo, weighted(36, true));
        note(climate, t("무선 전체 화면(S2)으로 다시 연결하세요. P단 정차 중 차량 앱에서 3D 보기를 누르면 단풍 화면으로 전환됩니다.", "Reconnect in wireless full screen (S2). Tap 3D View in Vehicle while parked to open the Danpung viewer."));
        if (wide) {
            note(climate, t("공통 설정에서 공조를 켜고 와이드 전체 화면에서 무선으로 다시 연결하세요(iOS 26 이상). 유선 연결과 순정 분할 화면은 순정 모드(S0)입니다.",
                    "Turn on climate in General and reconnect wirelessly in wide full screen (iOS 26 or later). Wired and factory split-screen sessions use stock mode (S0)."));
        } else {
            note(climate, t("이 화면은 S0 순정 모드를 사용합니다. CarPlay 공조·테마는 1920×720 와이드 전체 화면에서만 지원합니다.",
                    "This display uses stock S0. CarPlay climate and themes require a full 1920×720 wide display."));
        }
        page.addView(climate, margins(new LinearLayout.LayoutParams(-1, -2), dp(2), dp(3), dp(2), dp(3)));

        cpProbeCard = developerCard(page, t("CarPlay 협상 확인", "CarPlay negotiation"));
        cpProbeCard.setVisibility(View.GONE);
        cpProbeLine = cpStatusTile("");
        cpProbeCard.addView(cpProbeLine, new LinearLayout.LayoutParams(-1, -2));
        note(cpProbeCard, t("st는 원본 차로 등급입니다. 0 제외 · 1 가능 · 2 추천. 이번 경로에서 받은 차로 수를 누적합니다. 최근 차로는 수신 순서로 표시합니다.", "Lane codes use the original st field. 0 is excluded, 1 is usable and 2 is recommended. Totals cover this route. Recent lanes are in arrival order."));
        LinearLayout helpRow = new LinearLayout(this);
        helpRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView help = text(t("정차 중 CarPlay 연결 전에 ‘기록’에서 수동 기록을 시작하세요. ", "While parked, start manual recording under Logs before connecting CarPlay. ")
                + t("옵션을 바꾸면 다시 연결하고 지도 앱에서 길안내를 시작하세요.", "After changing settings, reconnect and start navigation in the map app."), compactLayout ? 11 : 12);
        help.setTextColor(DanpungColors.TEXT_MUTED);
        helpRow.addView(help, new LinearLayout.LayoutParams(0, -2, 1));
        Button refresh = fromStatus(button(t("협상 정보 새로고침", "Refresh details"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (statusValid && status.on("dev_mode")) call("ui-state");
            }
        }));
        helpRow.addView(refresh, margins(new LinearLayout.LayoutParams(-2, -2), dp(6), 0, 0, 0));
        cpProbeCard.addView(helpRow);

        LinearLayout displayLayout = createSectionCard(t("화면 배율", "Display scale"));
        cpScaleLine = cpStatusTile(t("화면 UI 배율: 확인 중", "Scale · Checking"));
        displayLayout.addView(cpScaleLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(1), 0, dp(3)));
        displayLayout.addView(choiceRow("cp_scale", UiText.labels(CP_SCALE_LABELS), CP_SCALE_VALUES, veryCompactLayout ? 3 : 5),
                margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(2)));
        note(displayLayout, t("기본 표준 100% · 낮출수록 지도·정보 영역이 넓어지며 다음 무선 CarPlay 연결부터 반영", "Default is 100%. Smaller values show more of the map and other content. Reconnect to apply."));
        LinearLayout audio = createSectionCard(t("내비 안내음", "Navigation audio"), false, MOD);
        cpNavDbLine = cpStatusTile(t("안내음 상한 확인 중", "Guidance volume · Checking"));
        audio.addView(cpNavDbLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(1), 0, dp(3)));
        audio.addView(choiceRow("cp_nav_db", CP_NAV_DB_LABELS, CP_NAV_DB_VALUES, veryCompactLayout ? 3 : 5),
                margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(2)));
        note(audio, t("여기에서 안내음 상한을 저장합니다. 무선 전체 화면에서 CarPlay 차량 앱의 안내 음량을 더 줄일 수 있습니다. 최저는 -12 dB입니다. 마지막 안내 음량은 이 차량에 저장되며 재연결·재시동 후에도 상한 안에서 유지됩니다.", "Save the guidance limit here. In full-screen wireless CarPlay, the Vehicle app can reduce guidance to −12 dB. The last level is shared by phones in this vehicle and restored within this limit after reconnecting or restarting."));
        twoColumnRow(page, displayLayout, 56, audio, 44);

        LinearLayout dock = createSectionCard(t("S0·S1 독 · 상태바 위치", "S0/S1 dock and status bar"), true);
        cpDockLine = cpStatusTile(t("독 · 상태바 위치: 확인 중", "Dock · Checking"));
        dock.addView(cpDockLine);
        dock.addView(choiceRow("cp_dock", UiText.labels(CP_DOCK_LABELS), CP_DOCK_VALUES, 3));
        note(dock, t("S2는 좌측 독으로 고정됩니다. 하단 온도 바가 보이지 않을 수 있습니다. 위 선택은 S0·S1에만 적용됩니다.", "S2 uses the left dock and may hide the bottom temperature bar. The selection above applies only to S0 and S1."));
        LinearLayout fps = createSectionCard(t("최대 프레임레이트", "Frame rate limit"), true);
        cpFpsLine = cpStatusTile(t("최대 프레임레이트: 확인 중", "Frame rate · Checking"));
        fps.addView(cpFpsLine);
        fps.addView(choiceRow("cp_fps", CP_FPS_LABELS, CP_FPS_VALUES, 2));
        note(fps, t("기본값은 60 FPS입니다. 발열을 줄이려면 30 FPS를 선택하세요.", "Default is 60 FPS. Choose 30 FPS to reduce heat."));
        devCarPlay(twoColumnRow(page, dock, 56, fps, 44));

        CarPlayClimateEditor previousEditor = cpEditor;
        cpEditor = null;
        cpEditorHost = null;
        if (wide) {
            cpEditorHost = new LinearLayout(this);
            cpEditorHost.setOrientation(LinearLayout.VERTICAL);
            page.addView(cpEditorHost, new LinearLayout.LayoutParams(-1, -2));
            cpEditor = new CarPlayClimateEditor(this, cpEditorHost, compactLayout);
            cpEditor.restoreDraft(previousEditor);
            styleCpEditorAccordion(cpEditorHost, 0);
            updateCpEditor(!controlsLocked);
        }
    }

    private void devCarPlay(View view) {
        cpDeveloperViews.add(view);
        view.setVisibility(View.GONE);
    }

    private TextView cpStatusTile(String initialText) {
        TextView tile = text(initialText, compactLayout ? 11 : 12);
        tile.setTextSize(compactLayout ? 11.5f : 12f);
        tile.setTextColor(DanpungColors.TEXT_SOFT);
        tile.setBackground(DanpungIcons.leftAccentSurface(density(),
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, DanpungColors.RULE, 7f));
        tile.setPadding(dp(9), dp(5), dp(6), dp(5));
        return tile;
    }

    private static String formatCpScaleLine(StatusModel s) {
        String v = s.get("cp_scale", "");
        if ("85".equals(v)) return t("화면 UI 배율: 작게 85% · 다음 무선 CarPlay 연결부터 반영", "Small 85% · Reconnect to apply");
        if ("92".equals(v)) return t("화면 UI 배율: 약간 작게 92% · 다음 무선 CarPlay 연결부터 반영", "Smaller 92% · Reconnect to apply");
        if ("100".equals(v)) return t("화면 UI 배율: 표준 100% (기본)", "Normal 100% (default)");
        if ("108".equals(v)) return t("화면 UI 배율: 약간 크게 108% · 다음 무선 CarPlay 연결부터 반영", "Larger 108% · Reconnect to apply");
        if ("115".equals(v)) return t("화면 UI 배율: 크게 115% · 다음 무선 CarPlay 연결부터 반영", "Large 115% · Reconnect to apply");
        return t("화면 UI 배율: ?", "Scale unknown");
    }

    private static String formatCpDockLine(StatusModel s) {
        String v = s.get("cp_dock", "");
        if ("auto".equals(v)) return t("독 · 상태바 위치: 자동 (기본)", "Auto dock (default)");
        if ("bottom".equals(v)) return t("독 · 상태바 위치: 하단 독 (공조 온도 표시)", "Bottom dock with climate temperature");
        if ("left".equals(v)) return t("독 · 상태바 위치: 좌측 독 (세로 지도 확장 · 하단 온도 바 미표시)", "Left dock with a taller map and no bottom temperature bar");
        return t("독 · 상태바 위치: ?", "Dock unknown");
    }

    private static String formatCpFpsLine(StatusModel s) {
        String v = s.get("cp_fps", "");
        if ("60".equals(v)) return t("최대 프레임레이트: 60 FPS 부드러움 (기본)", "60 FPS · Smooth (default)");
        if ("30".equals(v)) return t("최대 프레임레이트: 30 FPS (발열 · 무선 안정성 우선)", "30 FPS · Less heat, improved link stability");
        return t("최대 프레임레이트: ?", "Frame rate unknown");
    }

    private static String formatCpNavDbLine(StatusModel s) {
        String v = s.get("cp_nav_db", "");
        if ("0".equals(v)) return t("안내음 상한 0 dB (기본)", "Guidance limit · 0 dB (default)");
        if ("3".equals(v) || "6".equals(v) || "9".equals(v) || "12".equals(v)) {
            return t("안내음 상한 -", "Guidance limit −") + v + t(" dB", " dB");
        }
        return t("안내음 상한 확인 불가", "Guidance limit unknown");
    }

    private void renderCpExtraSettings(float d) {
        if (cpScaleLine != null) {
            String scaleVal = status.get("cp_scale", "");
            int scaleAccent = scaleVal.length() == 0 ? DanpungColors.RULE
                    : "100".equals(scaleVal) ? DanpungColors.EMERALD : DanpungColors.SKY;
            cpScaleLine.setText(formatCpScaleLine(status));
            cpScaleLine.setBackground(DanpungIcons.leftAccentSurface(d,
                    DanpungColors.CARD_SUBTLE, DanpungColors.RULE, scaleAccent, 7f));
        }
        if (cpDockLine != null) {
            String dockVal = status.get("cp_dock", "");
            int dockAccent = dockVal.length() == 0 ? DanpungColors.RULE
                    : "auto".equals(dockVal) ? DanpungColors.EMERALD : DanpungColors.SKY;
            cpDockLine.setText(formatCpDockLine(status));
            cpDockLine.setBackground(DanpungIcons.leftAccentSurface(d,
                    DanpungColors.CARD_SUBTLE, DanpungColors.RULE, dockAccent, 7f));
        }
        if (cpFpsLine != null) {
            String fpsVal = status.get("cp_fps", "");
            int fpsAccent = fpsVal.length() == 0 ? DanpungColors.RULE
                    : "60".equals(fpsVal) ? DanpungColors.EMERALD : DanpungColors.AMBER;
            cpFpsLine.setText(formatCpFpsLine(status));
            cpFpsLine.setBackground(DanpungIcons.leftAccentSurface(d,
                    DanpungColors.CARD_SUBTLE, DanpungColors.RULE, fpsAccent, 7f));
        }
        if (cpNavDbLine != null) {
            String dbVal = status.get("cp_nav_db", "");
            int dbAccent = dbVal.length() == 0 ? DanpungColors.RULE
                    : "0".equals(dbVal) ? DanpungColors.EMERALD : DanpungColors.SKY;
            cpNavDbLine.setText(formatCpNavDbLine(status));
            cpNavDbLine.setBackground(DanpungIcons.leftAccentSurface(d,
                    DanpungColors.CARD_SUBTLE, DanpungColors.RULE, dbAccent, 7f));
        }
    }

    private void styleCpEditorAccordion(LinearLayout page, int childIndex) {
        if (childIndex < 0 || childIndex >= page.getChildCount()) return;
        View child = page.getChildAt(childIndex);
        if (!(child instanceof Button)) return;
        final Button open = (Button) child;
        int h = compactLayout ? 36 : 38;
        open.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
        open.setSingleLine(true);
        open.setEllipsize(TextUtils.TruncateAt.END);
        open.setTextSize(compactLayout ? 12.5f : 13.5f);
        open.setTypeface(Typeface.DEFAULT_BOLD);
        open.setPadding(dp(12), dp(4), dp(12), dp(4));
        open.setMinHeight(dp(h));
        open.setMinimumHeight(dp(h));
        open.setBackground(buttonBackground(
                DanpungIcons.cardSurface(density(), DanpungColors.CARD, DanpungColors.RULE, 8f, true),
                shape(DanpungColors.CARD_PRESSED, dp(8))));
        open.setCompoundDrawablePadding(dp(8));
        updateAccordionChevron(open);
        open.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { updateAccordionChevron(open); }
        });
    }

    private void updateAccordionChevron(Button btn) {
        CharSequence txt = btn.getText();
        boolean expanded = txt != null && txt.length() > 0 && txt.charAt(0) == '▾';
        int iconId = expanded ? DanpungIcons.ICON_CHEVRON_DOWN : DanpungIcons.ICON_CHEVRON_RIGHT;
        btn.setCompoundDrawablesWithIntrinsicBounds(null, null,
                DanpungIcons.icon(iconId, dp(16), DanpungColors.TEXT_MUTED), null);
    }

    private void autoPage(LinearLayout page) {
        pageTitle(page, UiText.label(TABS[AUTO_TAB]), t("오디오, 화면 밀도, 길안내와 공조 버튼 배치", "Audio, display density, guidance and climate layout"));
        float d = density();

        // The manager window may be narrower than the physical panel. Offer the saved
        // split preference everywhere. Only GPM can confirm the stock split video tuple.
        LinearLayout split = sectionCard(page, t("순정 분할 화면", "Factory split screen"));
        Button request = fromStatus(toggle(t("분할 화면 공조 강제 요청", "Force split-screen climate request"),
                "set aa_split_cc ", "aa_split_cc"));
        split.addView(request, weighted(44, true));
        note(split, t("공통 설정에서 공조를 켜야 사용할 수 있습니다. 와이드 차량의 순정 분할에서만 적용됩니다. 변경 후 AA를 다시 연결하세요. 휴대전화에 따라 버튼이 보이지 않을 수 있습니다.",
                "Requires climate in General and factory split mode on a wide display. Reconnect AA after changing this setting. Some phones may hide climate controls."));
        subHeading(split, t("분할 화면 밀도 (DPI)", "Split-screen density (DPI)"));
        split.addView(choiceRow("aa_split_dpi", new String[]{t("자동", "Auto"), "240", "216", "200", "180", "160"},
                new String[]{"auto", "240", "216", "200", "180", "160"}, compactLayout ? 3 : 6));
        note(split, t("자동은 공조 요청 시 216 DPI, 그 외에는 차량 기본값을 사용합니다. 전체 화면 설정은 바뀌지 않습니다.",
                "Auto uses 216 DPI when requesting climate and the factory DPI otherwise. Full-screen settings stay unchanged."));

        LinearLayout connAudio = createSectionCard(t("무선 오디오", "Wireless audio"));
        LinearLayout bufRow = new LinearLayout(this);
        bufRow.setOrientation(LinearLayout.HORIZONTAL);
        bufRow.setGravity(Gravity.CENTER_VERTICAL);
        bufRow.setBaselineAligned(false);
        aaBufferLine = text(t("오디오 버퍼: 확인 중", "Audio buffer · Checking"), compactLayout ? 12 : 13);
        aaBufferLine.setTypeface(Typeface.DEFAULT_BOLD);
        bufRow.addView(aaBufferLine, new LinearLayout.LayoutParams(0, -2, 1));
        bufRow.addView(choiceRow("aa_buffer", new String[]{t("기본", "Default"), t("크게", "Large")}, new String[]{"normal", "large"}, 2),
                margins(new LinearLayout.LayoutParams(dp(compactLayout ? 116 : 130), -2), dp(6), 0, 0, 0));
        connAudio.addView(bufRow, new LinearLayout.LayoutParams(-1, -2));
        note(connAudio, t("무선 음끊김 시 [크게] 선택 (곡 전환 반응 소폭 지연 · 다음 연결 적용)", "Choose Large for wireless audio dropouts. Track changes may take longer. Reconnect to apply."));

        String sync = t("주차 중 영상 싱크", "Parked video sync");
        TextView title = text(sync, compactLayout ? 12 : 13);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        markChange(title, NEW, null);
        connAudio.addView(title);
        note(connAudio, WhatsNew.videoSyncNote());
        LinearLayout display = createSectionCard(t("전체 화면 밀도", "Full-screen density"));
        aaDpiLine = text(t("Android Auto 화면 밀도(DPI): 확인 중", "AA density · Checking"), compactLayout ? 12 : 13);
        aaDpiLine.setTypeface(Typeface.DEFAULT_BOLD);
        aaDpiLine.setPadding(dp(2), dp(1), dp(2), dp(3));
        display.addView(aaDpiLine);
        display.addView(choiceRow("aa_dpi", AA_DPI, AA_DPI, veryCompactLayout ? 3 : 5),
                margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(4)));
        aaDpiReadoutLine = text("", compactLayout ? 11 : 12);
        aaDpiReadoutLine.setTextSize(compactLayout ? 11f : 11.5f);
        aaDpiReadoutLine.setTextColor(DanpungColors.TEXT_SOFT);
        aaDpiReadoutLine.setLineSpacing(dp(2), 1.05f);
        aaDpiReadoutLine.setBackground(DanpungIcons.leftAccentSurface(d,
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, DanpungColors.SKY, 7f));
        aaDpiReadoutLine.setPadding(dp(9), dp(5), dp(8), dp(5));
        updateAaDpiReadout(216);
        display.addView(aaDpiReadoutLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(3)));
        if (!compactLayout) display.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1f));
        note(display, t("낮출수록 더 많은 항목이 보입니다. 기본 216, 캐스퍼 권장 160.", "Lower DPI shows more items. Default 216, recommended 160 for Casper."));

        twoColumnRow(page, connAudio, 52, display, 48);
        LinearLayout lanes = sectionCard(page, t("계기판·HUD 차선 안내", "Cluster and HUD lanes"), false, MOD);
        lanes.addView(choiceRow("aa_stock_lanes", new String[]{t("끔", "Off"), t("순정 차선", "Factory lanes"),
                t("추천 추정", "Estimate lanes")}, new String[]{"off", "on", "estimate"}, 3));
        laneDiagram = new GuidanceDiagram(this);
        lanes.addView(laneDiagram, margins(new LinearLayout.LayoutParams(-1, dp(compactLayout ? 110 : 134)), 0, dp(5), 0, 0));
        laneCaption = text("", 12);
        laneCaption.setTextColor(DanpungColors.TEXT_SOFT);
        laneCaption.setPadding(dp(3), dp(5), dp(3), dp(3));
        lanes.addView(laneCaption);
        refreshLaneExample(previewStatus());
        LinearLayout circles = sectionCard(page, t("회전교차로 진행 방향", "Roundabout direction"), false, MOD);
        circles.addView(choiceRow("aa_roundabout", new String[]{t("자동", "Auto"), t("반시계", "Counterclockwise"),
                t("시계", "Clockwise")}, new String[]{"auto", "ccw", "cw"}, 3));
        note(circles, t("자동은 현재 AA 안내 방향을 따릅니다. 방향이 없으면 차량 지역 설정을 사용합니다.",
                "Auto uses the current AA maneuver. If direction is missing, the vehicle region sets the default."));

        LinearLayout climate = sectionCard(page, t("공조 상태", "Climate status"), false, MOD);
        LinearLayout climateLeft = new LinearLayout(this);
        climateLeft.setOrientation(LinearLayout.VERTICAL);
        aaClimateLine = text(t("공조 채널 상태: 확인 중", "Climate channel · Checking"), compactLayout ? 11 : 12);
        aaClimateLine.setTextSize(compactLayout ? 11.5f : 12f);
        aaClimateLine.setBackground(DanpungIcons.leftAccentSurface(d,
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, DanpungColors.RULE, 7f));
        aaClimateLine.setPadding(dp(9), dp(5), dp(6), dp(5));
        climateLeft.addView(aaClimateLine, margins(new LinearLayout.LayoutParams(-1, -2), dp(2), dp(2), dp(2), dp(2)));
        if (!compactLayout) climateLeft.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1f));
        note(climateLeft, t("음성으로 공조를 조절하려면 핸들 음성 버튼을 짧게 누르세요.", "Press the steering wheel voice button briefly for climate controls."));

        climate.addView(climateLeft, new LinearLayout.LayoutParams(-1, -2));
        buildClimateLayoutSection(page);
    }

    private void updateAaDpiReadout(int dpi) {
        if (aaDpiReadoutLine == null) return;
        boolean wide = displayProfile.mode == ClimateLayoutSpec.DisplayProfile.MODE_WIDE_HERO;
        aaDpiReadoutLine.setText((wide ? t("전체 화면  ·  ", "Full screen  ·  ") : "") + displayProfile.resolutionBadge(dpi)
                + t(" · 논리 ", " · Logical ") + displayProfile.screenWidthDp(dpi) + "×" + displayProfile.screenHeightDp(dpi) + "dp\n"
                + t("공조 레일 가용: 좌 ", "Rail space · L ") + displayProfile.usableLeftDp(dpi) + t("dp · 우 ", "dp · R ")
                + displayProfile.usableRightNoOverflowDp(dpi) + "dp"
                + (wide ? t("\n순정 분할  ·  유효 폭 1280px  ·  기본값은 차량 DPI 사용",
                        "\nFactory split  ·  1280 px usable  ·  Default uses vehicle DPI") : ""));
    }

    private void addSmartThreshold(LinearLayout page) {
        LinearLayout seatRight = sectionCard(page, t("스마트 공조 · Android Auto / CarPlay", "Smart climate · Android Auto / CarPlay"));
        aaSeatTempLine = text(t("외기 전환 기준  · 확인 중", "Outside temperature · Checking"), compactLayout ? 11 : 12);
        aaSeatTempLine.setTextSize(compactLayout ? 11.5f : 12.5f);
        aaSeatTempLine.setTypeface(Typeface.DEFAULT_BOLD);
        aaSeatTempLine.setTextColor(DanpungColors.AMBER);
        aaSeatTempLine.setSingleLine(true);
        aaSeatTempLine.setEllipsize(TextUtils.TruncateAt.END);
        fullText(aaSeatTempLine, t("외기 전환 기준", "Outside temperature threshold"));
        aaSeatTempLine.setBackground(shape(DanpungColors.SELECTED, dp(6)));
        aaSeatTempLine.setPadding(dp(8), dp(4), dp(8), dp(4));

        int seatActionH = compactLayout ? 34 : 40;
        aaSeatDefaultBtn = plainButton(t("기본 18°", "18° reset"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (controlsLocked || !statusValid) return;
                setAaSeatDraft(18);
            }
        });
        aaSeatDefaultBtn.setSingleLine(true);
        aaSeatDefaultBtn.setTextSize(11f);
        aaSeatDefaultBtn.setPadding(dp(3), 0, dp(3), 0);
        aaSeatDefaultBtn.setMinWidth(0);
        aaSeatDefaultBtn.setMinimumWidth(0);
        aaSeatDefaultBtn.setMinHeight(dp(seatActionH));
        aaSeatDefaultBtn.setMinimumHeight(dp(seatActionH));

        aaSeatCancelBtn = plainButton(t("취소", "Cancel"), new View.OnClickListener() {
            @Override public void onClick(View view) { cancelAaSeatDraft(); }
        });
        aaSeatCancelBtn.setSingleLine(true);
        aaSeatCancelBtn.setTextSize(11.5f);
        aaSeatCancelBtn.setPadding(dp(3), 0, dp(3), 0);
        aaSeatCancelBtn.setMinWidth(0);
        aaSeatCancelBtn.setMinimumWidth(0);
        aaSeatCancelBtn.setMinHeight(dp(seatActionH));
        aaSeatCancelBtn.setMinimumHeight(dp(seatActionH));

        aaSeatApplyBtn = plainButton(t("기준 적용", "Apply"), new View.OnClickListener() {
            @Override public void onClick(View view) { applyAaSeatDraft(); }
        });
        aaSeatApplyBtn.setSingleLine(true);
        aaSeatApplyBtn.setTextSize(11.5f);
        aaSeatApplyBtn.setPadding(dp(3), 0, dp(3), 0);
        aaSeatApplyBtn.setMinWidth(0);
        aaSeatApplyBtn.setMinimumWidth(0);
        aaSeatApplyBtn.setMinHeight(dp(seatActionH));
        aaSeatApplyBtn.setMinimumHeight(dp(seatActionH));

        if (veryCompactLayout) {
            seatRight.addView(aaSeatTempLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(3)));
            LinearLayout seatActRow = new LinearLayout(this);
            seatActRow.setOrientation(LinearLayout.HORIZONTAL);
            seatActRow.setBaselineAligned(false);
            seatActRow.addView(aaSeatDefaultBtn, margins(new LinearLayout.LayoutParams(0, dp(seatActionH), 1f), 0, 0, dp(3), 0));
            seatActRow.addView(aaSeatCancelBtn, margins(new LinearLayout.LayoutParams(0, dp(seatActionH), 1f), 0, 0, dp(3), 0));
            seatActRow.addView(aaSeatApplyBtn, new LinearLayout.LayoutParams(0, dp(seatActionH), 1f));
            seatRight.addView(seatActRow, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(3)));
        } else {
            LinearLayout seatHeader = new LinearLayout(this);
            seatHeader.setOrientation(LinearLayout.HORIZONTAL);
            seatHeader.setGravity(Gravity.CENTER_VERTICAL);
            seatHeader.setBaselineAligned(false);
            seatHeader.addView(aaSeatTempLine, new LinearLayout.LayoutParams(0, -2, 1));
            seatHeader.addView(aaSeatDefaultBtn, margins(new LinearLayout.LayoutParams(dp(58), dp(seatActionH)), dp(4), 0, 0, 0));
            seatHeader.addView(aaSeatCancelBtn, margins(new LinearLayout.LayoutParams(dp(56), dp(seatActionH)), dp(3), 0, 0, 0));
            seatHeader.addView(aaSeatApplyBtn, margins(new LinearLayout.LayoutParams(dp(62), dp(seatActionH)), dp(3), 0, 0, 0));
            seatRight.addView(seatHeader, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(4)));
        }

        aaSeatMinusBtn = iconOnlyButton(DanpungIcons.ICON_MINUS, 15, 38,
                DanpungColors.TEXT, t("외기 전환 기준 1도 감소", "Lower outside temperature threshold by 1 degree"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        if (controlsLocked || !statusValid) return;
                        setAaSeatDraft(draftAaSeatC - 1);
                    }
                });
        aaSeatSlider = new MapleSliderView(this, MapleSliderView.STYLE_THERMAL, 0, 35, 1, 18);
        aaSeatSlider.setOnValueChangeListener(new MapleSliderView.OnValueChangeListener() {
            @Override public void onValueChanged(int value, boolean fromUser) {
                if (!fromUser || controlsLocked || !statusValid) return;
                setAaSeatDraft(value);
            }
        });
        aaSeatPlusBtn = iconOnlyButton(DanpungIcons.ICON_PLUS, 15, 38,
                DanpungColors.TEXT, t("외기 전환 기준 1도 증가", "Raise outside temperature threshold by 1 degree"), DanpungColors.CARD, DanpungColors.RULE, 6f,
                new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        if (controlsLocked || !statusValid) return;
                        setAaSeatDraft(draftAaSeatC + 1);
                    }
                });
        LinearLayout thermalRow = new LinearLayout(this);
        thermalRow.setOrientation(LinearLayout.HORIZONTAL);
        thermalRow.setGravity(Gravity.CENTER_VERTICAL);
        thermalRow.setBaselineAligned(false);
        thermalRow.addView(aaSeatMinusBtn, new LinearLayout.LayoutParams(dp(38), dp(38)));
        thermalRow.addView(aaSeatSlider, margins(new LinearLayout.LayoutParams(0, -2, 1f), dp(4), 0, dp(4), 0));
        thermalRow.addView(aaSeatPlusBtn, new LinearLayout.LayoutParams(dp(38), dp(38)));
        seatRight.addView(thermalRow, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(1), 0, dp(2)));
        note(seatRight, t("공조 배치에서 스마트 버튼을 선택하세요. 기준 미만이면 시트·핸들 열선, 기준 이상이면 시트 통풍·MAX A/C를 표시합니다.",
                "Select smart buttons in each climate layout. Below the threshold they show seat and wheel heat. At or above it they show seat cooling and MAX A/C."));
        note(seatRight, t("다시 연결하면 적용됩니다. 고정 버튼은 그대로 유지하며 장비를 자동으로 켜지 않습니다.",
                "Reconnect to apply. Fixed buttons stay as selected. Equipment is never activated automatically."));
    }

    private void setAaSeatDraft(int value) {
        draftAaSeatC = StatusModel.clampSeatC(value);
        aaSeatDraftDirty = (draftAaSeatC != savedAaSeatC);
        renderAaSeatDraft();
        if (ccPreview != null) {
            int savedDpi = editorDpi();
            int dpi = ccPreviewDpiOverride > 0 ? ccPreviewDpiOverride : savedDpi;
            ccPreview.update(draftLayout, dpi, draftAaSeatC, editorScreen(), compactLayout, viewportHeightDp);
        }
        refreshCommonTabNote();
    }

    private void cancelAaSeatDraft() {
        draftAaSeatC = savedAaSeatC;
        aaSeatDraftDirty = false;
        renderAaSeatDraft();
        renderClimateLayoutEditor();
        refreshCommonTabNote();
    }

    private void applyAaSeatDraft() {
        if (controlsLocked || !statusValid || !aaSeatDraftDirty) return;
        final int target = draftAaSeatC;
        List<String> cmds = new ArrayList<String>(1);
        cmds.add("set aa_seat_c " + target);
        MAIN.removeCallbacks(retryState);
        retryPending = false;
        enable(false);
        showResult(t("설정 적용 중... (1건)", "Applying one change…"));
        submitBatch(cmds, new Bridge.BatchListener() {
            @Override public void finished(int appliedCount, int totalCount, String failedAction, int exitCode, String output) {
                suppressUnreadJobBanner = true;
                if (exitCode == 0) {
                    aaSeatDraftDirty = false;
                    showResult(t("외기 전환 기준 ", "Outside temperature ") + target + t(" °C 적용 완료", " °C applied"), false);
                } else {
                    String err = StatusModel.parse(output).outputText().trim();
                    if (err.length() == 0) err = output == null ? "" : output.trim();
                    showResult(t("적용 실패 (", "Failed (") + appliedCount + "/" + totalCount + "): " + err, true);
                }
                if (alive()) {
                    call("ui-state");
                } else {
                    enable(true);
                }
            }
        });
    }

    private void renderAaSeatDraft() {
        if (aaSeatTempLine == null) return;
        if (!statusValid && !aaSeatDraftInit) {
            aaSeatTempLine.setText(t("외기 전환 기준  · 확인 중", "Outside temperature · Checking"));
        } else {
            aaSeatTempLine.setText(t("외기 전환 기준  · ", "Outside temperature ") + draftAaSeatC + " °C"
                    + (aaSeatDraftDirty ? t(" (미적용)", " (pending)") : ""));
        }
        GradientDrawable pillBg = shape(aaSeatDraftDirty ? DanpungColors.DIRTY_BG : DanpungColors.SELECTED, dp(6));
        if (aaSeatDraftDirty) pillBg.setStroke(dp(1), DanpungColors.DIRTY_BORDER);
        aaSeatTempLine.setBackground(pillBg);
        aaSeatTempLine.setTextColor(DanpungColors.AMBER);
        if (aaSeatSlider != null) aaSeatSlider.setValue(draftAaSeatC);
        if (aaSeatDefaultBtn != null) styleChipButton(aaSeatDefaultBtn, aaSeatDraftInit && draftAaSeatC == 18);
        applyAaSeatDraftEnabled(!controlsLocked);
    }

    private void applyAaSeatDraftEnabled(boolean on) {
        boolean seatOk = on && statusValid && status.on("projection_climate");
        if (aaSeatMinusBtn != null) aaSeatMinusBtn.setEnabled(seatOk && draftAaSeatC > 0);
        if (aaSeatPlusBtn != null) aaSeatPlusBtn.setEnabled(seatOk && draftAaSeatC < 35);
        if (aaSeatDefaultBtn != null) aaSeatDefaultBtn.setEnabled(seatOk);
        if (aaSeatSlider != null) aaSeatSlider.setEnabled(seatOk);
        if (aaSeatCancelBtn != null) aaSeatCancelBtn.setEnabled(seatOk && aaSeatDraftDirty);
        if (aaSeatApplyBtn != null) {
            boolean canApply = seatOk && aaSeatDraftDirty;
            stylePrimaryAction(aaSeatApplyBtn, canApply);
            aaSeatApplyBtn.setEnabled(canApply);
        }
    }

    /** Collapsible AA Climate Layout Builder & Vehicle-Aspect Live Preview inside autoPage. */
    private void buildClimateLayoutSection(LinearLayout page) {
        LinearLayout card = sectionCard(page, t("공조 레일 · 상태 및 편집", "Climate rails"), false, MOD);
        LinearLayout stateStrip = subtleBox();
        ccStateDraftLine = text("", 12);
        ccStateDraftLine.setTypeface(Typeface.DEFAULT_BOLD);
        ccStateDraftLine.setTextColor(DanpungColors.AMBER);
        ccStateDraftLine.setPadding(dp(2), dp(1), dp(2), dp(2));
        ccStateDraftLine.setVisibility(View.GONE);
        stateStrip.addView(ccStateDraftLine);
        ccStateSavedLine = text(t("저장됨(다음 AA 재연결부터 적용): 확인 중", "Saved for next AA connection · Checking"), 12);
        ccStateSavedLine.setTypeface(Typeface.DEFAULT_BOLD);
        ccStateSavedLine.setTextColor(DanpungColors.TEXT);
        ccStateSavedLine.setPadding(dp(2), dp(1), dp(2), dp(1));
        stateStrip.addView(ccStateSavedLine);
        ccStateLiveLine = text(t("현재 AA 연결 적용됨: 확인 중", "Current AA layout · Checking"), 12);
        ccStateLiveLine.setTypeface(Typeface.DEFAULT_BOLD);
        ccStateLiveLine.setTextColor(DanpungColors.TEXT_MUTED);
        ccStateLiveLine.setPadding(dp(2), dp(1), dp(2), dp(1));
        stateStrip.addView(ccStateLiveLine);
        card.addView(stateStrip, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(1), 0, dp(4)));

        ccEditorToggleBtn = plainButton("", new View.OnClickListener() {
            @Override public void onClick(View view) {
                ccEditorExpanded = !ccEditorExpanded;
                ccEditorPanel.setVisibility(ccEditorExpanded ? View.VISIBLE : View.GONE);
                updateCcToggleLabel();
            }
        });
        ccEditorToggleBtn.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
        ccEditorToggleBtn.setSingleLine(true);
        ccEditorToggleBtn.setEllipsize(TextUtils.TruncateAt.END);
        ccEditorToggleBtn.setTextSize(compactLayout ? 12.5f : 13.5f);
        ccEditorToggleBtn.setTypeface(Typeface.DEFAULT_BOLD);
        ccEditorToggleBtn.setPadding(dp(12), dp(4), dp(12), dp(4));
        ccEditorToggleBtn.setCompoundDrawablePadding(dp(8));
        int toggleH = compactLayout ? 36 : 38;
        ccEditorToggleBtn.setMinHeight(dp(toggleH));
        ccEditorToggleBtn.setMinimumHeight(dp(toggleH));
        card.addView(ccEditorToggleBtn, weighted(toggleH, true));

        ccEditorPanel = new LinearLayout(this);
        ccEditorPanel.setOrientation(LinearLayout.VERTICAL);
        ccEditorPanel.setVisibility(ccEditorExpanded ? View.VISIBLE : View.GONE);
        card.addView(ccEditorPanel, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(4), 0, 0));

        addClimateProfiles(ccEditorPanel);

        // Block 1: Recommended Presets + User Preset Slots (3-column grid)
        subHeading(ccEditorPanel, t("추천 프리셋", "Presets"));
        List<Button> presetBtns = new ArrayList<Button>(ClimateLayoutSpec.UI_PRESETS.length);
        for (int i = 0; i < ClimateLayoutSpec.UI_PRESETS.length; i++) {
            final int presetId = ClimateLayoutSpec.UI_PRESETS[i].id;
            Button btn = plainButton(UiText.label(ClimateLayoutSpec.UI_PRESETS[i].shortTitle), new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!climateLayoutInteractive(!controlsLocked)) return;
                    ccPinned.clear();
                    draftLayout = ClimateLayoutSpec.preset(presetId);
                    updateDraftDirty();
                    renderClimateLayoutEditor();
                }
            });
            btn.setTextSize(compactLayout ? 11.5f : 12.5f);
            ccPresetButtons[i] = btn;
            presetBtns.add(btn);
        }
        ccEditorPanel.addView(adaptiveButtons(presetBtns, veryCompactLayout ? 1 : 3, 48));
        aaSlots = new UserPresetSlots(this, ccEditorPanel, false, new UserPresetSlots.Draft() {
            public String value() { return draftLayout.toWireSpec(); }
            public void load(String value) { useClimateDraft(ClimateLayoutSpec.parseStrict(value)); }
            public String summary(String value) {
                ClimateLayoutSpec p = ClimateLayoutSpec.parseStrict(value);
                return p.isEmpty() ? t("공조 항목 없음", "No climate controls") : p.railCounts() + " · " + p.fanModeLabel();
            }
        });

        // Block 2: Vehicle-Aspect Live Preview (2-col on BOTH wide and 800x425 compact)
        subHeading(ccEditorPanel, t("실시간 미리보기", "Live preview"));
        LinearLayout previewSplit = new LinearLayout(this);
        previewSplit.setOrientation(veryCompactLayout ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        previewSplit.setGravity(Gravity.CENTER_VERTICAL);
        previewSplit.setBaselineAligned(false);

        ccPreview = new ClimatePreviewView(this);
        LinearLayout previewControls = new LinearLayout(this);
        previewControls.setOrientation(LinearLayout.VERTICAL);

        TextView fanCap = microCaption(t("풍량 표시", "Fan style"));
        previewControls.addView(fanCap);
        List<Button> fanBtns = new ArrayList<Button>(2);
        ccFanStepperBtn = plainButton(t("풍량 스텝퍼", "Fan steps"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (!climateLayoutInteractive(!controlsLocked)) return;
                draftLayout.setCompactFan(false);
                updateDraftDirty();
                renderClimateLayoutEditor();
            }
        });
        ccFanStepperBtn.setTextSize(compactLayout ? 11f : 12f);
        ccFanCompactBtn = plainButton(t("풍량 컴팩트", "Compact fan"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (!climateLayoutInteractive(!controlsLocked)) return;
                draftLayout.setCompactFan(true);
                updateDraftDirty();
                renderClimateLayoutEditor();
            }
        });
        ccFanCompactBtn.setTextSize(compactLayout ? 11f : 12f);
        fanBtns.add(ccFanStepperBtn);
        fanBtns.add(ccFanCompactBtn);
        previewControls.addView(segmentedTrack(fanBtns, 2),
                margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(4)));

        previewDpiLabel = microCaption(t("미리보기 DPI", "Preview DPI"));
        previewControls.addView(previewDpiLabel);
        List<Button> previewDpiBtns = new ArrayList<Button>(PREVIEW_DPI_VALUES.length);
        for (int i = 0; i < PREVIEW_DPI_VALUES.length; i++) {
            final int dpiVal = PREVIEW_DPI_VALUES[i];
            String lbl = dpiVal == 0 ? t("저장값", "Saved") : Integer.toString(dpiVal);
            Button btn = plainButton(lbl, new View.OnClickListener() {
                @Override public void onClick(View view) {
                    ccPreviewDpiOverride = dpiVal;
                    renderClimateLayoutEditor();
                }
            });
            btn.setTextSize(compactLayout ? 10.5f : 11.5f);
            ccPreviewDpiButtons[i] = btn;
            previewDpiBtns.add(btn);
        }
        previewControls.addView(segmentedTrack(previewDpiBtns, veryCompactLayout ? 3 : 6),
                margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(4)));

        int initLeft = displayProfile.usableLeftDp(216);
        int initRight = displayProfile.usableRightNoOverflowDp(216);
        ccMeterLine = text(t("좌 ", "L ") + initLeft + t("dp · 우 ", "dp · R ") + initRight + "dp", compactLayout ? 11 : 12);
        ccMeterLine.setTypeface(Typeface.DEFAULT_BOLD);
        ccMeterLine.setBackground(DanpungIcons.leftAccentSurface(density(),
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, DanpungColors.EMERALD, 7f));
        ccMeterLine.setPadding(dp(9), dp(4), dp(6), dp(4));
        previewControls.addView(ccMeterLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(2)));
        ccLeftWarnLine = text("", 11);
        ccLeftWarnLine.setTypeface(Typeface.DEFAULT_BOLD);
        ccLeftWarnLine.setTextColor(DanpungColors.CRIMSON);
        ccLeftWarnLine.setPadding(dp(3), 0, dp(3), dp(2));
        ccLeftWarnLine.setVisibility(View.GONE);
        previewControls.addView(ccLeftWarnLine);
        note(previewControls, t("컴팩트 풍량에는 자동 공조가 작동할 때 AUTO가 표시됩니다. ", "Compact fan shows AUTO when automatic climate is on. ")
                + t("풍량을 0단으로 내리면 공조가 꺼집니다. 풍량을 올리면 다시 켜집니다.", "Set fan speed to 0 to turn climate off. Increase it to turn climate back on."));

        if (veryCompactLayout) {
            previewSplit.addView(ccPreview, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(4)));
            previewSplit.addView(previewControls, new LinearLayout.LayoutParams(-1, -2));
        } else {
            previewSplit.addView(ccPreview, margins(new LinearLayout.LayoutParams(0, -2, 48), 0, dp(2), dp(6), dp(2)));
            previewSplit.addView(previewControls, new LinearLayout.LayoutParams(0, -2, 52));
        }
        ccEditorPanel.addView(previewSplit, new LinearLayout.LayoutParams(-1, -2));

        // Block 3: 3-Pane Rail Editor (Wide: 3-col Left|Right|Pool; 8" Compact: 2-col Left|Right above 2-col Pool)
        subHeading(ccEditorPanel, t("레일 항목 편집", "Edit controls"));
        LinearLayout leftCard = editorCard();
        ccLeftHeader = text(t("왼쪽 운전석 레일", "Left · Driver"), 12);
        ccLeftHeader.setTypeface(Typeface.DEFAULT_BOLD);
        ccLeftHeader.setTextColor(DanpungColors.AMBER);
        leftCard.addView(ccLeftHeader);
        leftCard.addView(rule(), margins(new LinearLayout.LayoutParams(-1, dp(1)), 0, dp(3), 0, dp(3)));
        ccLeftList = new LinearLayout(this);
        ccLeftList.setOrientation(LinearLayout.VERTICAL);
        leftCard.addView(ccLeftList);

        LinearLayout rightCard = editorCard();
        ccRightHeader = text(t("오른쪽 조수석 레일", "Right · Passenger"), 12);
        ccRightHeader.setTypeface(Typeface.DEFAULT_BOLD);
        ccRightHeader.setTextColor(DanpungColors.AMBER);
        rightCard.addView(ccRightHeader);
        rightCard.addView(rule(), margins(new LinearLayout.LayoutParams(-1, dp(1)), 0, dp(3), 0, dp(3)));
        ccRightList = new LinearLayout(this);
        ccRightList.setOrientation(LinearLayout.VERTICAL);
        rightCard.addView(ccRightList);

        LinearLayout poolCard = editorCard();
        ccPoolHeader = text(t("미배치 위젯 보관함", "Unused controls"), 12);
        ccPoolHeader.setTypeface(Typeface.DEFAULT_BOLD);
        ccPoolHeader.setTextColor(DanpungColors.AMBER);
        poolCard.addView(ccPoolHeader);
        poolCard.addView(rule(), margins(new LinearLayout.LayoutParams(-1, dp(1)), 0, dp(3), 0, dp(3)));
        ccPoolList = new LinearLayout(this);
        ccPoolList.setOrientation(LinearLayout.VERTICAL);
        poolCard.addView(ccPoolList);

        if (veryCompactLayout) {
            ccEditorPanel.addView(leftCard, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(3)));
            ccEditorPanel.addView(rightCard, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(3)));
            ccEditorPanel.addView(poolCard, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(3)));
        } else if (compactLayout) {
            LinearLayout lrRow = new LinearLayout(this);
            lrRow.setOrientation(LinearLayout.HORIZONTAL);
            lrRow.setBaselineAligned(false);
            lrRow.addView(leftCard, margins(new LinearLayout.LayoutParams(0, -1, 1), 0, dp(2), dp(3), dp(3)));
            lrRow.addView(rightCard, margins(new LinearLayout.LayoutParams(0, -1, 1), dp(3), dp(2), 0, dp(3)));
            ccEditorPanel.addView(lrRow, new LinearLayout.LayoutParams(-1, -2));
            ccEditorPanel.addView(poolCard, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(3)));
        } else {
            LinearLayout editorRow = new LinearLayout(this);
            editorRow.setOrientation(LinearLayout.HORIZONTAL);
            editorRow.setBaselineAligned(false);
            editorRow.addView(leftCard, margins(new LinearLayout.LayoutParams(0, -1, 1), 0, dp(2), dp(3), dp(2)));
            editorRow.addView(rightCard, margins(new LinearLayout.LayoutParams(0, -1, 1), dp(3), dp(2), dp(3), dp(2)));
            editorRow.addView(poolCard, margins(new LinearLayout.LayoutParams(0, -1, 1), dp(3), dp(2), 0, dp(2)));
            ccEditorPanel.addView(editorRow, new LinearLayout.LayoutParams(-1, -2));
        }

        String[] arrangeLabels = {t("자동 맞춤", "Auto fit"), t("공용 항목 좌우 교환", "Swap shared"), t("전체 좌우 교환", "Swap all")};
        for (int i = 0; i < arrangeLabels.length; i++) {
            final int mode = i;
            ccArrangeButtons[i] = plainButton(arrangeLabels[i], new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!climateLayoutInteractive(!controlsLocked)) return;
                    if (mode == 0) offerClimateBalance(false);
                    else useClimateDraft(draftLayout.swapRails(mode == 1));
                }
            });
            ccArrangeButtons[i].setSingleLine(true);
            ccArrangeButtons[i].setTextSize(compactLayout ? 11.5f : 12f);
        }
        ccEditorPanel.addView(adaptiveButtons(Arrays.asList(ccArrangeButtons), veryCompactLayout ? 1 : 3, compactLayout ? 32 : 34));

        List<Button> actionBtns = new ArrayList<Button>(2);
        ccApplyButton = fromStatus(button(t("배치 적용", "Apply layout"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (!climateLayoutInteractive(!controlsLocked)) return;
                if (!draftLayout.isValid()) {
                    showResult(t("최소 1개 이상의 유효한 공조 항목을 배치해야 합니다.", "Add at least one valid climate control."), true);
                    return;
                }
                applyClimateDraft();
            }
        }));
        actionBtns.add(ccApplyButton);
        ccReloadButton = plainButton(t("적용값 되돌리기", "Revert"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (!climateLayoutInteractive(!controlsLocked)) return;
                ccPinned.clear();
                draftLayout = ClimateLayoutSpec.parseOrDefault(lastAppliedCcLayout).forEditor();
                draftDirty = false;
                renderClimateLayoutEditor();
                refreshAutoTabNote();
            }
        });
        actionBtns.add(ccReloadButton);
        ccEditorPanel.addView(adaptiveButtons(actionBtns, veryCompactLayout ? 1 : 2, compactLayout ? 32 : 34));
        note(ccEditorPanel, t("스마트 시트는 열선과 통풍을, 스마트 핸들은 핸들 열선과 MAX A/C를 한 칸으로 묶습니다. 같은 기능의 고정 버튼과 스마트 버튼 중 나중에 추가한 쪽이 남습니다.",
                "Smart seats combine heat and ventilation. Smart wheel combines wheel heat and MAX A/C. Adding a fixed or smart control replaces the other in this draft."));
    }

    private TextView microCaption(String label) {
        TextView view = text(label, 10);
        view.setTextSize(10.5f);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setTextColor(DanpungColors.TEXT_MUTED);
        view.setPadding(dp(2), dp(1), 0, dp(2));
        return view;
    }

    private void updateCcToggleLabel() {
        if (ccEditorToggleBtn == null) return;
        String summary = draftLayout != null ? draftLayout.compactSummary() : "";
        String prefix = ccEditorExpanded ? "▾ " : "▸ ";
        ccEditorToggleBtn.setText(prefix + t("공조 레일 배치 · 미리보기 편집 · ", "Edit climate rails · ") + summary
                + (draftDirty ? t(" (미저장)", " (unsaved)") : ""));
        styleChipButton(ccEditorToggleBtn, ccEditorExpanded || draftDirty);
        updateAccordionChevron(ccEditorToggleBtn);
    }

    LinearLayout editorCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(DanpungIcons.cardSurface(density(), DanpungColors.NAV, DanpungColors.RULE, 8f, true));
        card.setPadding(dp(8), dp(6), dp(8), dp(6));
        return card;
    }

    private LinearLayout subtleBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(DanpungIcons.cardSurface(density(), DanpungColors.CARD_SUBTLE, DanpungColors.RULE, 8f, false));
        box.setPadding(dp(7), dp(5), dp(7), dp(5));
        return box;
    }

    private LinearLayout createSectionCard(String title) {
        return createSectionCard(title, false);
    }

    private LinearLayout developerRow(View content) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(content, new LinearLayout.LayoutParams(0, -2, 1));
        TextView badge = text(t("개발용", "Dev"), 10);
        badge.setSingleLine(true);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(DanpungColors.AMBER);
        badge.setPadding(dp(7), dp(1), dp(7), dp(1));
        GradientDrawable bg = shape(DanpungColors.DIRTY_BG, dp(12));
        bg.setStroke(dp(1), DanpungColors.AMBER);
        badge.setBackground(bg);
        row.addView(badge, margins(new LinearLayout.LayoutParams(-2, -2), dp(6), 0, 0, 0));
        return row;
    }

    private LinearLayout createSectionCard(String title, boolean developer) {
        return createSectionCard(title, developer, 0);
    }

    private LinearLayout createSectionCard(String title, boolean developer, int change) {
        LinearLayout card = editorCard();
        TextView sectionTitle = text(title, compactLayout ? 13 : 14);
        sectionTitle.setTypeface(Typeface.DEFAULT_BOLD);
        sectionTitle.setTextColor(DanpungColors.TEXT);
        GradientDrawable accent = shape(DanpungColors.AMBER, dp(2));
        accent.setSize(dp(3), dp(13));
        markChange(sectionTitle, change, accent);
        sectionTitle.setPadding(0, 0, 0, dp(3));
        card.addView(developer ? developerRow(sectionTitle) : sectionTitle);
        return card;
    }

    LinearLayout sectionCard(LinearLayout page, String title) {
        return sectionCard(page, title, false);
    }

    private LinearLayout developerCard(LinearLayout page, String title) {
        return sectionCard(page, title, true);
    }

    private LinearLayout sectionCard(LinearLayout page, String title, boolean developer) {
        return sectionCard(page, title, developer, 0);
    }

    private LinearLayout sectionCard(LinearLayout page, String title, boolean developer, int change) {
        LinearLayout card = createSectionCard(title, developer, change);
        page.addView(card, margins(new LinearLayout.LayoutParams(-1, -2), dp(2), dp(3), dp(2), dp(3)));
        return card;
    }

    private LinearLayout twoColumnRow(LinearLayout parent, View left, int leftWeight, View right, int rightWeight) {
        LinearLayout row = new LinearLayout(this);
        row.setBaselineAligned(false);
        if (compactLayout) {
            row.setOrientation(LinearLayout.VERTICAL);
            row.addView(left, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(3)));
            row.addView(right, new LinearLayout.LayoutParams(-1, -2));
        } else {
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.addView(left, margins(new LinearLayout.LayoutParams(0, -1, leftWeight), 0, 0, dp(4), 0));
            row.addView(right, margins(new LinearLayout.LayoutParams(0, -1, rightWeight), dp(4), 0, 0, 0));
        }
        parent.addView(row, margins(new LinearLayout.LayoutParams(-1, -2), dp(2), dp(2), dp(2), dp(2)));
        return row;
    }

    void presetRow(LinearLayout card, Button load, Button save) {
        load.setMinWidth(0);
        load.setMinimumWidth(0);
        save.setMinWidth(0);
        save.setMinimumWidth(0);
        save.setSingleLine(true);
        save.setPadding(dp(4), dp(2), dp(4), dp(2));
        save.setTextSize(compactLayout ? 11.5f : 12f);

        if (veryCompactLayout) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            row.setGravity(Gravity.CENTER_VERTICAL);
            load.setMinHeight(dp(34));
            load.setMinimumHeight(dp(34));
            save.setMinHeight(dp(34));
            save.setMinimumHeight(dp(34));
            row.addView(load, margins(new LinearLayout.LayoutParams(0, -1, 1), dp(2), dp(2), dp(2), dp(2)));
            row.addView(save, margins(new LinearLayout.LayoutParams(dp(64), -1), dp(2), dp(2), dp(2), dp(2)));
            card.addView(row, new LinearLayout.LayoutParams(-1, -2));
            return;
        }

        LinearLayout grid = null;
        int childCount = card.getChildCount();
        if (childCount > 0) {
            View last = card.getChildAt(childCount - 1);
            if (last instanceof LinearLayout && TAG_PRESET_GRID.equals(last.getTag())
                    && ((LinearLayout) last).getChildCount() < 3) {
                grid = (LinearLayout) last;
            }
        }
        if (grid == null) {
            grid = new LinearLayout(this);
            grid.setTag(TAG_PRESET_GRID);
            grid.setOrientation(LinearLayout.HORIZONTAL);
            grid.setBaselineAligned(false);
            card.addView(grid, new LinearLayout.LayoutParams(-1, -2));
        }

        LinearLayout cell = new LinearLayout(this);
        cell.setBaselineAligned(false);
        if (compactLayout) {
            cell.setOrientation(LinearLayout.VERTICAL);
            load.setMinHeight(dp(36));
            load.setMinimumHeight(dp(36));
            load.setPadding(dp(5), dp(2), dp(5), dp(2));
            save.setMinHeight(dp(32));
            save.setMinimumHeight(dp(32));
            cell.addView(load, margins(new LinearLayout.LayoutParams(-1, -2), 0, 0, 0, dp(2)));
            cell.addView(save, new LinearLayout.LayoutParams(-1, dp(32)));
        } else {
            cell.setOrientation(LinearLayout.HORIZONTAL);
            cell.setGravity(Gravity.CENTER_VERTICAL);
            load.setMinHeight(dp(36));
            load.setMinimumHeight(dp(36));
            load.setPadding(dp(6), dp(2), dp(6), dp(2));
            save.setMinHeight(dp(36));
            save.setMinimumHeight(dp(36));
            cell.addView(load, margins(new LinearLayout.LayoutParams(0, -1, 1), 0, 0, dp(2), 0));
            cell.addView(save, new LinearLayout.LayoutParams(dp(62), -1));
        }
        grid.addView(cell, margins(new LinearLayout.LayoutParams(0, -1, 1), dp(2), dp(2), dp(2), dp(2)));
    }

    void chipLabel(Button button, String title, String hint, boolean selected) {
        styleChipButton(button, selected);
        SpannableStringBuilder label = new SpannableStringBuilder((selected ? "✓ " : "") + title);
        int end = label.length();
        label.setSpan(new StyleSpan(Typeface.BOLD), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.setSpan(new AbsoluteSizeSpan(compactLayout ? 12 : 13, true), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.append("\n").append(hint);
        label.setSpan(new AbsoluteSizeSpan(10, true), end + 1, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int hintColor = (t("탐지됨", "Detected").equals(hint) || t("기본", "Default").equals(hint)) ? DanpungColors.EMERALD
                : t("미탐지", "Unverified").equals(hint) ? DanpungColors.AMBER : DanpungColors.TEXT_MUTED;
        label.setSpan(new ForegroundColorSpan(hintColor), end + 1, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        button.setText(label);
    }

    void stylePrimaryAction(Button btn, boolean active) {
        if (!active) {
            styleChipButton(btn, false);
        } else {
            btn.setTypeface(Typeface.DEFAULT_BOLD);
            btn.setTextColor(buttonText(0xffffffff));
            GradientDrawable gradient = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[] {DanpungColors.MAPLE_DEEP, DanpungColors.MAPLE});
            gradient.setCornerRadius(dp(8));
            btn.setBackground(buttonBackground(gradient, shape(DanpungColors.MAPLE_DEEP, dp(8))));
        }
        if (cpEditor != null && tabs[CARPLAY_TAB] != null && navNotes[CARPLAY_TAB] != null) {
            navText(CARPLAY_TAB, navNotes[CARPLAY_TAB]);
        }
    }

    private void styleDangerAction(Button button) {
        Drawable border = DanpungIcons.cardSurface(density(), DanpungColors.CARD, DanpungColors.CRIMSON, 8f, true);
        button.setBackground(buttonBackground(border, shape(DanpungColors.CARD_PRESSED, dp(8))));
        button.setTextColor(buttonText(DanpungColors.CRIMSON));
    }

    LinearLayout accentMetricTile(LinearLayout row, String label, int accentColor, TextView[] outValue) {
        int cellH = compactLayout ? 34 : 42;
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_VERTICAL);
        cell.setBackground(DanpungIcons.leftAccentSurface(density(),
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, accentColor, 7f));
        cell.setPadding(dp(9), dp(compactLayout ? 2 : 3), dp(6), dp(compactLayout ? 2 : 3));
        cell.setMinimumHeight(dp(cellH));
        TextView caption = text(label, 10);
        caption.setTextSize(10f);
        caption.setTextColor(DanpungColors.TEXT_MUTED);
        caption.setSingleLine(true);
        cell.addView(caption);
        TextView value = text(t("확인 중", "Checking"), compactLayout ? 12 : 13);
        value.setTypeface(Typeface.DEFAULT_BOLD);
        value.setSingleLine(true);
        value.setEllipsize(TextUtils.TruncateAt.END);
        fullText(value, label);
        cell.addView(value);
        row.addView(cell, margins(new LinearLayout.LayoutParams(0, -1, 1f), dp(2), dp(2), dp(2), dp(2)));
        outValue[0] = value;
        return cell;
    }

    void saveUserPreset(boolean carPlay, int slot, String value, boolean occupied) {
        final String command = (carPlay ? "cpcc" : "cc") + "-preset-save " + slot + " " + value;
        if (!occupied) { call(command); return; }
        dialogBuilder().setMessage(t("내 프리셋 ", "Preset ") + slot + t("을 현재 편집값으로 덮어쓸까요?", " — replace with this layout?"))
                .setNegativeButton(t("취소", "Cancel"), null).setPositiveButton(t("덮어쓰기", "Replace"), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) { call(command); }
                }).show();
    }

    void editorPanel(LinearLayout parent, LinearLayout panel) {
        parent.addView(panel, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(4), 0, 0));
    }

    void previewGrid(LinearLayout parent, LinearLayout[] cards, boolean compact) {
        LinearLayout row = null;
        for (int i = 0; i < cards.length; i++) {
            if (veryCompactLayout) {
                parent.addView(cards[i], margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(3), 0, dp(3)));
                continue;
            }
            if (i % 2 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setBaselineAligned(false);
                parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
            row.addView(cards[i], margins(new LinearLayout.LayoutParams(0, -1, 1), dp(2), dp(2), dp(2), dp(2)));
        }
    }

    int presetColumns() { return veryCompactLayout ? 1 : 3; }

    static String[] climateDraftNames() {
        return new String[]{t("운전자 중심", "Driver"), t("균형형", "Balanced"),
                t("가족용", "Family"), t("스마트 공조", "Smart climate"), t("최대 표시", "Maximum")};
    }

    static String smartClimateNote(StatusModel status) {
        int limit = StatusModel.clampSeatC(status.number("aa_seat_c", 18));
        return t("스마트 버튼  ·  ", "Smart controls  ·  ") + limit
                + t("°C 미만 열선, 이상 통풍 / MAX A/C  ·  공통 설정에서 변경",
                    "°C  ·  Heat below, cooling / MAX A/C at or above. Change in General.");
    }

    void saveCarPlayLayout(int mask) {
        call("cpcc-layout " + CpClimateLayout.wire(mask));
    }

    void clearVariant(final String slot) {
        titledDialog(t("기본 배치를 따를까요?", "Use the base layout?"))
                .setMessage(t("이 칸에 따로 저장한 배치를 지웁니다. 다른 배치와 내 프리셋은 유지됩니다.",
                        "Remove the saved override for this slot. Other layouts and your presets stay unchanged."))
                .setPositiveButton(t("기본 배치 사용", "Use base"), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) { call("climate-layout " + slot + " absent"); }
                }).setNegativeButton(t("취소","Cancel"), null).show();
    }

    private String editorKey() {
        return ccSplitEdit ? "cc_split" : "cc_layout";
    }

    private String selectedCcLayout() {
        if (ccSplitEdit) {
            String split = ClimateLayoutSpec.normalizeStoredSpec(status.get("cc_split", ""));
            if (split != null) return split;
        }
        return status.savedCcLayoutSpec();
    }

    private ClimateLayoutSpec.DisplayProfile editorScreen() {
        if (!ccSplitEdit) return displayProfile;
        return new ClimateLayoutSpec.DisplayProfile(1280, 720, 1920, 1080,
                ClimateLayoutSpec.DisplayProfile.MODE_COMPACT_HERO, true);
    }

    private int editorDpi() {
        if (!statusValid) return 216;
        return ccSplitEdit ? status.number("aa_split_dpi", 216) : status.aaDpi();
    }

    private void selectClimateProfile(boolean split) {
        if (!climateLayoutInteractive(!controlsLocked)) return;
        if (draftDirty) {
            showResult(t("먼저 배치를 적용하거나 되돌리세요.", "Apply or revert this draft first."), true);
            return;
        }
        ccSplitEdit = split;
        ccPinned.clear();
        ccPreviewDpiOverride = 0;
        lastAppliedCcLayout = selectedCcLayout();
        draftLayout = ClimateLayoutSpec.parseOrDefault(lastAppliedCcLayout).forEditor();
        renderClimateLayoutEditor();
    }

    private void addClimateProfiles(LinearLayout parent) {
        subHeading(parent, t("편집할 배치", "Layout to edit"));
        for (int i = 0; i < ccScreenButtons.length; i++) {
            final boolean split = i == 1;
            ccScreenButtons[i] = plainButton(split ? t("분할", "Split") : t("전체", "Full"), new View.OnClickListener() {
                public void onClick(View v) { selectClimateProfile(split); }
            });
        }
        parent.addView(segmentedTrack(Arrays.asList(ccScreenButtons), 2));
        ccProfileNote = text("", 12);
        parent.addView(ccProfileNote);
        List<Button> actions = new ArrayList<Button>();
        ccSuggest = plainButton(t("내 차량에 맞게 구성", "Match my car"), new View.OnClickListener() {
            public void onClick(View v) {
                titledDialog(t("차량 사양으로 초안 만들기", "Build a draft for your car")).setItems(climateDraftNames(),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface dialog, int style) {
                                if (!climateLayoutInteractive(!controlsLocked)) return;
                                ClimateLayoutSpec candidate = ClimateLayoutSpec.suggested(style, status.cpClimateDetected());
                                ccPinned.clear();
                                ccPreviewDpiOverride = 0;
                                useClimateDraft(candidate.fit(editorDpi(), editorScreen(), ccPinned));
                                showResult(t("확인된 장비로 만든 초안입니다. 미확인 항목은 보관함에서 추가하고 적용하세요.",
                                        "Draft based on confirmed equipment. Add unverified controls from the list before applying."));
                            }
                        }).setNegativeButton(t("취소","Cancel"),null).show();
            }
        });
        actions.add(ccSuggest);
        ccCopy = plainButton(t("다른 화면에서 복사", "Copy other layout"), new View.OnClickListener() {
            public void onClick(View v) {
                boolean split = ccSplitEdit;
                ccSplitEdit = !split;
                String source = selectedCcLayout();
                ccSplitEdit = split;
                ccPinned.clear();
                useClimateDraft(ClimateLayoutSpec.parseOrDefault(source));
            }
        });
        actions.add(ccCopy);
        ccInherit = plainButton(t("기본 배치 따르기", "Use base"), new View.OnClickListener() {
            public void onClick(View v) { clearVariant(editorKey()); }
        });
        actions.add(ccInherit);
        parent.addView(adaptiveButtons(actions, veryCompactLayout ? 1 : 3, 48));
        note(parent,t("자동 맞춤에서 위치를 유지하려면 편집 목록의 항목 이름을 누르세요. 고정은 이번 편집에만 적용됩니다.",
                "Tap a control name in the rail editor to pin its position for this editing session."));
    }

    private void renderClimateProfile(boolean enabled) {
        if (ccProfileNote == null) return;
        for (int i = 0; i < ccScreenButtons.length; i++) if (ccScreenButtons[i] != null) {
            styleSegmentButton(ccScreenButtons[i], ccSplitEdit == (i == 1));
            ccScreenButtons[i].setEnabled(enabled);
        }
        boolean hasLayout = !status.get(editorKey(), "").isEmpty();
        String note = smartClimateNote(status);
        if (ccSplitEdit && !hasLayout) note += t("\n전체 화면 배치 사용 중", "\nUsing the full-screen layout");
        if (statusValid && !status.on("projection_climate")) note += t("\n공통 설정에서 공조를 켜면 저장된 배치를 편집할 수 있습니다.",
                "\nTurn on climate in General to edit the saved layout.");
        else if (ccSplitEdit && !status.on("aa_split_cc")) note += t("\n분할 공조를 켜야 이 배치가 적용됩니다.",
                "\nEnable split climate controls to use this layout.");
        ccProfileNote.setText(note);
        ccSuggest.setEnabled(enabled);
        ccCopy.setEnabled(enabled);
        ccInherit.setEnabled(enabled && ccSplitEdit && hasLayout && !draftDirty);
    }

    private String layoutCommand(ClimateLayoutSpec layout) {
        String prefix = ccSplitEdit ? "climate-layout cc_split " : "cc-layout ";
        return prefix + layout.toWireSpec();
    }

    private void applyClimateDraft() {
        if (!draftLayout.needsExpandPill(editorDpi(), editorScreen())) {
            call(layoutCommand(draftLayout));
            return;
        }
        offerClimateBalance(true);
    }

    private void useClimateDraft(ClimateLayoutSpec next) {
        draftLayout = next.forEditor();
        updateDraftDirty();
        renderClimateLayoutEditor();
    }

    private String movedItems(List<String> from, List<String> to) {
        List<String> labels = new ArrayList<String>();
        for (String id : to) if (from.contains(id)) labels.add(UiText.label(ClimateLayoutSpec.info(id).shortLabel));
        return labels.isEmpty() ? t("없음", "None") : TextUtils.join(", ", labels);
    }

    private void offerClimateBalance(final boolean save) {
        final ClimateLayoutSpec original = draftLayout.copy();
        final ClimateLayoutSpec.DisplayProfile screen = editorScreen();
        final int dpi = !save && ccPreviewDpiOverride > 0 ? ccPreviewDpiOverride : editorDpi();
        final int selected = original.fitDpi(dpi, screen, ccPinned);
        final ClimateLayoutSpec proposal = original.fit(selected, screen, ccPinned);
        final int overflow = proposal.overflowDp(selected, screen);
        String message = t("현재 ", "Current ") + dpi + " DPI   →   " + selected + " DPI\n"
                + t("위치 고정 ", "Pinned ") + ccPinned.size() + t("개", "") + "\n"
                + t("오른쪽 → 왼쪽   ", "Right → left   ") + movedItems(original.right(), proposal.left()) + "\n"
                + t("왼쪽 → 오른쪽   ", "Left → right   ") + movedItems(original.left(), proposal.right()) + "\n"
                + (overflow > 0 ? t("버튼을 모두 유지하면 ", "Keeping every button leaves ") + overflow
                    + t("dp가 넘칩니다. 고정을 풀거나 항목을 줄여 보세요.", "dp of overflow. Unpin controls or remove items.")
                    : t("모든 항목이 양쪽 레일에 들어갈 것으로 예상됩니다.", "All controls should fit on the two rails."));
        if (selected != editorDpi()) message += t("\nDPI는 편집 중인 화면에만 적용됩니다.",
                "\nDPI applies only to the selected display.");
        AlertDialog.Builder dialog = titledDialog(t("공조 자동 맞춤", "Auto-fit controls"))
                .setMessage(message)
                .setPositiveButton(save ? t("맞춰서 적용", "Fit & apply") : t("미리보기", "Preview"),
                    new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface dialog, int which) {
                            if (!climateLayoutInteractive(!controlsLocked)) return;
                            ccPreviewDpiOverride = selected == editorDpi() ? 0 : selected;
                            useClimateDraft(proposal);
                            if (save) saveFitted(proposal, selected);
                        }
                    }).setNegativeButton(t("취소", "Cancel"), null);
        if (save) dialog.setNeutralButton(t("원래대로 저장", "Save as is"), new DialogInterface.OnClickListener() {
            public void onClick(DialogInterface dialog, int which) {
                if (climateLayoutInteractive(!controlsLocked)) call(layoutCommand(original));
            }
        });
        else dialog.setNeutralButton(t("맞춰서 적용", "Fit & apply"), new DialogInterface.OnClickListener() {
            public void onClick(DialogInterface dialog, int which) {
                if (climateLayoutInteractive(!controlsLocked)) saveFitted(proposal, selected);
            }
        });
        dialog.show();
    }

    private void saveFitted(ClimateLayoutSpec proposal, int dpi) {
        if (dpi == editorDpi()) {
            call(layoutCommand(proposal));
            return;
        }
        List<String> commands = new ArrayList<String>(2);
        commands.add(layoutCommand(proposal));
        commands.add("set " + (ccSplitEdit ? "aa_split_dpi " : "aa_dpi ") + dpi);
        MAIN.removeCallbacks(retryState);
        retryPending = false;
        enable(false);
        submitBatch(commands, new Bridge.BatchListener() {
            public void finished(int count, int total, String failed, int code, String output) {
                suppressUnreadJobBanner = true;
                if (count > 0) draftDirty = false;
                if (code == 0) {
                    ccPreviewDpiOverride = 0;
                    showResult(t("배치와 DPI를 저장했습니다. AA를 다시 연결하세요.", "Layout and DPI saved. Reconnect AA."), false);
                } else showResult(count > 0
                        ? t("배치만 저장됐습니다. 화면 밀도를 다시 적용하세요.", "Layout saved. Retry the DPI setting.")
                        : t("저장하지 못했습니다. 배치를 확인하세요.", "Could not save. Check your layout."), true);
                if (alive()) call("ui-state");
                else enable(true);
            }
        });
    }

    private void updateDraftDirty() {
        draftDirty = !draftLayout.toWireSpec().equals(ClimateLayoutSpec.parseOrDefault(lastAppliedCcLayout).forEditor().toWireSpec());
        refreshAutoTabNote();
    }

    private boolean climateLayoutInteractive(boolean bridgeIdle) {
        return bridgeIdle && statusValid && status.aaClimateRequested();
    }

    private void applyClimateLayoutEnabled(boolean bridgeIdle) {
        boolean ccOk = climateLayoutInteractive(bridgeIdle);
        renderClimateProfile(ccOk);
        for (int i = 0; i < ccPresetButtons.length; i++) {
            if (ccPresetButtons[i] != null) ccPresetButtons[i].setEnabled(ccOk);
        }
        if (ccFanStepperBtn != null) ccFanStepperBtn.setEnabled(ccOk);
        if (ccFanCompactBtn != null) ccFanCompactBtn.setEnabled(ccOk);
        for (Button button : ccArrangeButtons) if (button != null) button.setEnabled(ccOk && draftLayout.totalCount() > 0);
        if (ccApplyButton != null) {
            stylePrimaryAction(ccApplyButton, ccOk && draftDirty);
            ccApplyButton.setEnabled(ccOk && draftDirty);
        }
        if (ccReloadButton != null) ccReloadButton.setEnabled(ccOk && draftDirty);
        if (aaSlots != null) aaSlots.update(status, ccOk);
        for (int i = 0; i < ccDynamicButtons.size(); i++) {
            ccDynamicButtons.get(i).setEnabled(ccOk && ccDynamicBaseEnabled.get(i).booleanValue());
        }
    }

    private void renderClimateLayoutEditor() {
        if (ccPreview == null || ccLeftList == null || ccRightList == null || ccPoolList == null) return;
        ccDynamicButtons.clear();
        ccDynamicBaseEnabled.clear();
        int savedDpi = editorDpi();
        int dpi = ccPreviewDpiOverride > 0 ? ccPreviewDpiOverride : savedDpi;
        int seatC = aaSeatDraftInit ? draftAaSeatC : (statusValid ? status.number("aa_seat_c", 18) : 18);
        ClimateLayoutSpec.RailMetrics leftM = draftLayout.computeRail(true, dpi, editorScreen());
        ClimateLayoutSpec.RailMetrics rightM = draftLayout.computeRail(false, dpi, editorScreen());

        // 3-State layout status: Draft (unsaved) / Saved (next AA reconnect) / Live AA session
        String draftText = status.ccLayoutDraftLine(draftLayout, draftDirty);
        if (draftText.length() > 0) {
            ccStateDraftLine.setText(draftText);
            ccStateDraftLine.setVisibility(View.VISIBLE);
        } else {
            ccStateDraftLine.setVisibility(View.GONE);
        }
        ccStateSavedLine.setText(ccSplitEdit || status.on("aa_split_cc")
                ? t("편집 대상  ·  ", "Editing  ·  ") + (ccSplitEdit ? t("분할", "Split") : t("전체", "Full"))
                    + "  ·  " + ClimateLayoutSpec.parseOrDefault(lastAppliedCcLayout).compactSummary()
                : status.ccLayoutSavedLine(statusValid));
        boolean liveSession = statusValid && status.hasLiveAaClimateSession();
        boolean multipleTargets = ccSplitEdit || status.on("aa_split_cc");
        StatusModel.AaClimateDiag diag = status.parseAaClimateDiag();
        ClimateLayoutSpec selected = ClimateLayoutSpec.parseOrDefault(lastAppliedCcLayout);
        boolean liveMatches = liveSession && diag != null
                && diag.matchesSpec(selected, StatusModel.expectedLayoutId(lastAppliedCcLayout, selected));
        ccStateSavedLine.setTextColor(!statusValid ? DanpungColors.TEXT_MUTED
                : liveMatches ? DanpungColors.TEXT : DanpungColors.SKY);
        ccStateLiveLine.setText(liveSession && multipleTargets
                ? liveMatches ? t("현재 AA 배치가 편집 대상과 같습니다.", "Current AA matches this saved layout.")
                    : t("현재 AA는 다른 배치를 사용 중입니다.", "AA is using a different layout.")
                : status.ccLayoutLiveLine(statusValid));
        ccStateLiveLine.setTextColor(!statusValid ? DanpungColors.TEXT_MUTED
                : liveMatches ? DanpungColors.EMERALD
                : liveSession ? DanpungColors.AMBER : DanpungColors.TEXT_MUTED);
        updateCcToggleLabel();

        // Preset & fan style highlight
        int matched = draftLayout.matchedPreset();
        for (int i = 0; i < ccPresetButtons.length; i++) {
            boolean active = ClimateLayoutSpec.UI_PRESETS[i].id == matched;
            chipLabel(ccPresetButtons[i], UiText.label(AA_PRESET_NAMES[i]), UiText.label(AA_PRESET_HINTS[i]), active);
        }
        styleSegmentButton(ccFanStepperBtn, !draftLayout.isCompactFan());
        styleSegmentButton(ccFanCompactBtn, draftLayout.isCompactFan());

        // Keep the saved density visible even on a six-button compact row.
        previewDpiLabel.setText(t("미리보기 DPI  ·  저장값 ", "Preview DPI  ·  Saved ") + savedDpi);
        for (int i = 0; i < ccPreviewDpiButtons.length; i++) {
            if (ccPreviewDpiButtons[i] == null) continue;
            if (i == 0) ccPreviewDpiButtons[i].setContentDescription(t("저장한 DPI ", "Saved DPI ") + savedDpi);
            styleSegmentButton(ccPreviewDpiButtons[i], ccPreviewDpiOverride == PREVIEW_DPI_VALUES[i]);
        }

        // Meter, left-rail warning & Live Preview
        boolean leftOverflow = leftM.overflowCount > 0;
        boolean overflow = leftOverflow || rightM.overflowCount > 0;
        StringBuilder meter = new StringBuilder();
        meter.append(editorScreen().resolutionBadge(dpi));
        if (ccPreviewDpiOverride > 0 && ccPreviewDpiOverride != savedDpi) {
            meter.append(t(" [미리보기 · 저장 ", " [Preview · Saved ")).append(savedDpi).append("]");
        }
        if (draftLayout.isEmpty()) {
            meter.append(t("\n공조 항목 없음 · 보관함에서 항목을 추가하세요", "\nNo controls. Add one from the list below."));
        } else {
            meter.append(t("\n좌 ", "\nL ")).append(leftM.visibleUsedDp).append("/").append(leftM.usableDp)
                    .append("dp (").append(leftM.visibleCount).append("/").append(leftM.drawnCount()).append(")")
                    .append(t(" · 우 ", " · R ")).append(rightM.visibleUsedDp).append("/").append(rightM.usableDp)
                    .append("dp (").append(rightM.visibleCount).append("/").append(rightM.drawnCount()).append(")")
                    .append(rightM.expandPill ? t(" · 더보기 예상", " · May overflow") : t(" · 공간 충분", " · Fits"));
        }
        if ((draftLayout.contains("HEAT_DRV") && draftLayout.contains("VENT_DRV"))
                || (draftLayout.contains("HEAT_PASS") && draftLayout.contains("VENT_PASS"))) {
            meter.append(t("\nAA 시트 순서 고정 · 운전석 열선→통풍 · 조수석 통풍→열선",
                    "\nAA seat order · Driver heat then cool · Passenger cool then heat"));
        }
        int meterColor = leftOverflow ? DanpungColors.CRIMSON
                : overflow ? DanpungColors.AMBER : DanpungColors.EMERALD;
        ccMeterLine.setText(meter.toString());
        ccMeterLine.setTextColor(meterColor);
        ccMeterLine.setBackground(DanpungIcons.leftAccentSurface(density(),
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, meterColor, 7f));

        if (overflow) {
            ccLeftWarnLine.setText(t("공간 초과 시 일부 항목이 반대편·더보기로 이동합니다. 순서 조정 또는 낮은 DPI를 확인하세요.", "Extra controls may move to the opposite side or More. Reorder them or try a lower DPI."));
            ccLeftWarnLine.setVisibility(View.VISIBLE);
        } else {
            ccLeftWarnLine.setVisibility(View.GONE);
        }
        ccPreview.update(draftLayout, dpi, seatC, editorScreen(), compactLayout, viewportHeightDp);

        // Rail Headers
        ccLeftHeader.setText(t("왼쪽 운전석 · ", "Left · Driver · ") + railSpace(leftM));
        ccRightHeader.setText(t("오른쪽 조수석 · ", "Right · Passenger · ") + railSpace(rightM)
                + (rightM.expandPill ? t(" · +더보기", " · +More") : ""));
        List<ClimateLayoutSpec.WidgetInfo> pool = draftLayout.pool();
        ccPoolHeader.setText(t("미배치 위젯 보관함 (", "Unused controls (") + pool.size() + t("개)", ")"));

        boolean ccOk = climateLayoutInteractive(!controlsLocked);
        populateRailList(ccLeftList, true, leftM, ccOk);
        populateRailList(ccRightList, false, rightM, ccOk);
        populatePoolList(ccPoolList, pool, ccOk);
        applyClimateLayoutEnabled(!controlsLocked);
    }

    private static String railSpace(ClimateLayoutSpec.RailMetrics m) {
        return m.totalDp + "/" + m.usableDp + t("dp (여유 ", "dp (free ") + m.freeIconSlots() + t("칸)", " slots)");
    }

    void styleChipButton(Button btn, boolean active) {
        if (btn == null) return;
        float d = density();
        if (active) {
            btn.setBackground(buttonBackground(
                    DanpungIcons.cardSurface(d, DanpungColors.SELECTED, DanpungColors.MAPLE, 8f, true),
                    shape(DanpungColors.CARD_PRESSED, dp(8))));
            btn.setTextColor(buttonText(DanpungColors.TEXT));
            btn.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            btn.setBackground(buttonBackground(
                    DanpungIcons.cardSurface(d, DanpungColors.CARD, DanpungColors.RULE, 8f, true),
                    shape(DanpungColors.CARD_PRESSED, dp(8))));
            btn.setTextColor(buttonText(DanpungColors.TEXT_SOFT));
            btn.setTypeface(Typeface.DEFAULT);
        }
    }

    private void populateRailList(LinearLayout container, final boolean driverLeft, ClimateLayoutSpec.RailMetrics metrics, boolean ccOk) {
        container.removeAllViews();
        if (metrics.items.isEmpty()) {
            TextView empty = text(t("비어 있음 — 보관함에서 +좌/+우로 추가", "Empty. Use +L or +R below."), 11);
            empty.setTextColor(DanpungColors.TEXT_MUTED);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(4), dp(8), dp(4), dp(8));
            container.addView(empty);
            return;
        }
        int total = metrics.items.size();
        for (int i = 0; i < total; i++) {
            final int idx = i;
            ClimateLayoutSpec.PlacedItem item = metrics.items.get(i);
            ClimateLayoutSpec.WidgetInfo info = ClimateLayoutSpec.info(item.id);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable rowBg = shape(DanpungColors.CARD, dp(6));
            rowBg.setStroke(dp(1), item.fits ? DanpungColors.RULE : DanpungColors.CRIMSON);
            row.setBackground(rowBg);
            row.setPadding(dp(5), dp(3), dp(3), dp(3));

            LinearLayout labels = new LinearLayout(this);
            labels.setOrientation(LinearLayout.VERTICAL);
            TextView main = text((i + 1) + ". " + (info != null ? UiText.label(info.shortLabel) : item.id), 11);
            main.setTextSize(compactLayout ? 11f : 11.5f);
            main.setTypeface(Typeface.DEFAULT_BOLD);
            main.setSingleLine(true);
            main.setEllipsize(TextUtils.TruncateAt.END);
            main.setTextColor(item.fits ? DanpungColors.TEXT : DanpungColors.TEXT_SOFT);
            labels.addView(main);
            String subText = item.dp == 0 ? t("레일 미표시 · 상태 연동", "Hidden · Synced")
                    : item.dp + t("dp · 누적 ", "dp · Total ") + item.cumulativeDp + "dp" + (item.fits ? "" : t(" (초과)", " (over)"));
            final String mate = ClimateLayoutSpec.partner(item.id);
            if (mate != null && draftLayout.contains(mate)) {
                subText = t("AA 묶음 · 함께 이동", "AA pair · Move together") + (item.fits ? "" : t(" (초과)", " (over)"));
            }
            TextView sub = text(subText, 10);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setTextColor(item.fits ? DanpungColors.TEXT_MUTED : (driverLeft ? DanpungColors.CRIMSON : DanpungColors.AMBER));
            labels.addView(sub);
            final String widget = item.id;
            boolean pinned = ccPinned.contains(widget);
            if (pinned) {
                main.setText(t("고정 · ", "Pinned · ") + main.getText());
                main.setTextColor(DanpungColors.SKY);
            }
            labels.setContentDescription(main.getText() + (pinned ? t(" 고정 해제", " Unpin") : t(" 위치 고정", " Pin")));
            labels.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!climateLayoutInteractive(!controlsLocked)) return;
                    if (ccPinned.remove(widget)) {
                        ccPinned.remove(mate);
                    } else {
                        ccPinned.add(widget);
                        if (mate != null && draftLayout.contains(mate)) ccPinned.add(mate);
                    }
                    renderClimateLayoutEditor();
                }
            });
            row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));

            row.addView(miniIconAction(DanpungIcons.ICON_ARROW_UP, t("위로 이동", "Move up"), draftLayout.canMove(driverLeft, idx, true), ccOk, false, new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!climateLayoutInteractive(!controlsLocked)) return;
                    if (draftLayout.moveUp(driverLeft, idx)) {
                        updateDraftDirty();
                        renderClimateLayoutEditor();
                    }
                }
            }));
            row.addView(miniIconAction(DanpungIcons.ICON_ARROW_DOWN, t("아래로 이동", "Move down"), draftLayout.canMove(driverLeft, idx, false), ccOk, false, new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!climateLayoutInteractive(!controlsLocked)) return;
                    if (draftLayout.moveDown(driverLeft, idx)) {
                        updateDraftDirty();
                        renderClimateLayoutEditor();
                    }
                }
            }));
            row.addView(miniIconAction(DanpungIcons.ICON_SWAP_HORIZ, t("반대편 레일로 이동", "Move to other rail"), true, ccOk, false, new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!climateLayoutInteractive(!controlsLocked)) return;
                    if (draftLayout.swapRail(driverLeft, idx)) {
                        updateDraftDirty();
                        renderClimateLayoutEditor();
                    }
                }
            }));
            row.addView(miniIconAction(DanpungIcons.ICON_CLOSE, t("레일에서 제거", "Remove"), draftLayout.canRemove(driverLeft, idx), ccOk, true, new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!climateLayoutInteractive(!controlsLocked)) return;
                    if (draftLayout.remove(driverLeft, idx)) {
                        ccPinned.remove(widget);
                        updateDraftDirty();
                        renderClimateLayoutEditor();
                    }
                }
            }));
            container.addView(row, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(2)));
        }
    }

    private void addClimateControl(boolean left, String id) {
        if (!draftLayout.replaceOnRail(left, id)) return;
        String[] replaced = ClimateLayoutSpec.conflicts(id);
        if (replaced != null) for (String item : replaced) ccPinned.remove(item);
        if (ccPinned.contains(ClimateLayoutSpec.partner(id))) ccPinned.add(id);
        updateDraftDirty();
        renderClimateLayoutEditor();
    }

    private void populatePoolList(LinearLayout container, List<ClimateLayoutSpec.WidgetInfo> pool, boolean ccOk) {
        container.removeAllViews();
        if (pool.isEmpty()) {
            TextView empty = text(t("모든 위젯이 배치되었습니다.", "All controls are on the rails."), 11);
            empty.setTextColor(DanpungColors.TEXT_MUTED);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(4), dp(8), dp(4), dp(8));
            container.addView(empty);
            return;
        }
        boolean twoColPool = compactLayout && !veryCompactLayout;
        LinearLayout pairRow = null;
        for (int i = 0; i < pool.size(); i++) {
            final ClimateLayoutSpec.WidgetInfo info = pool.get(i);
            String conflict = draftLayout.conflictReason(info.id);
            boolean canAdd = conflict == null || ClimateLayoutSpec.conflicts(info.id) != null;
            int itemDp = ClimateLayoutSpec.itemDp(info.id, draftLayout.isCompactFan());

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(outline(DanpungColors.CARD));
            row.setPadding(dp(5), dp(3), dp(3), dp(3));

            LinearLayout labels = new LinearLayout(this);
            labels.setOrientation(LinearLayout.VERTICAL);
            TextView main = text(UiText.label(info.shortLabel) + " (" + itemDp + "dp)", 11);
            main.setTextSize(compactLayout ? 11f : 11.5f);
            main.setTypeface(Typeface.DEFAULT_BOLD);
            main.setSingleLine(true);
            main.setEllipsize(TextUtils.TruncateAt.END);
            main.setTextColor(canAdd ? DanpungColors.TEXT : DanpungColors.TEXT_DIM);
            labels.addView(main);
            TextView sub = text(conflict == null ? (UiText.label(info.areaLabel) + " · " + UiText.label(info.badge)) : conflict, 10);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setTextColor(conflict == null ? DanpungColors.TEXT_MUTED : DanpungColors.AMBER);
            labels.addView(sub);
            row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));

            row.addView(miniAction(t("+좌", "+L"), canAdd && draftLayout.canJoin(true, info.id), ccOk, false, new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!climateLayoutInteractive(!controlsLocked)) return;
                    addClimateControl(true, info.id);
                }
            }));
            row.addView(miniAction(t("+우", "+R"), canAdd && draftLayout.canJoin(false, info.id), ccOk, false, new View.OnClickListener() {
                @Override public void onClick(View view) {
                    if (!climateLayoutInteractive(!controlsLocked)) return;
                    addClimateControl(false, info.id);
                }
            }));
            if (twoColPool) {
                if (i % 2 == 0) {
                    pairRow = new LinearLayout(this);
                    pairRow.setOrientation(LinearLayout.HORIZONTAL);
                    pairRow.setBaselineAligned(false);
                    container.addView(pairRow, new LinearLayout.LayoutParams(-1, -2));
                }
                pairRow.addView(row, margins(new LinearLayout.LayoutParams(0, -1, 1),
                        i % 2 == 0 ? 0 : dp(2), dp(2), i % 2 == 0 ? dp(2) : 0, dp(2)));
            } else {
                container.addView(row, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(2)));
            }
        }
        if (twoColPool && pairRow != null && pool.size() % 2 == 1) {
            pairRow.addView(new View(this), new LinearLayout.LayoutParams(0, -1, 1));
        }
    }

    private Button miniIconAction(int iconId, String contentDesc, boolean baseEnabled, boolean ccOk,
            boolean danger, View.OnClickListener listener) {
        int boxDp = compactLayout ? 28 : 30;
        int iconColor = danger ? DanpungColors.CRIMSON : DanpungColors.TEXT_SOFT;
        int borderColor = danger ? DanpungColors.CRIMSON : DanpungColors.RULE;
        Button b = iconOnlyButton(iconId, 14, boxDp, iconColor, contentDesc, DanpungColors.PANE, borderColor, 6f, listener);
        b.setEnabled(ccOk && baseEnabled);
        ccDynamicButtons.add(b);
        ccDynamicBaseEnabled.add(Boolean.valueOf(baseEnabled));
        int boxPx = dp(boxDp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(boxPx, boxPx);
        lp.setMargins(dp(1), 0, dp(1), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private Button miniAction(String label, boolean baseEnabled, boolean ccOk, boolean danger, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(11);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setTextColor(buttonText(danger ? DanpungColors.CRIMSON : DanpungColors.TEXT));
        b.setBackground(buttonBackground(outline(DanpungColors.PANE), shape(DanpungColors.CARD_PRESSED, dp(6))));
        b.setPadding(dp(4), 0, dp(4), 0);
        int touchSize = dp(compactLayout ? 28 : 30);
        b.setMinWidth(touchSize);
        b.setMinimumWidth(touchSize);
        b.setMinHeight(touchSize);
        b.setMinimumHeight(touchSize);
        b.setEnabled(ccOk && baseEnabled);
        b.setOnClickListener(listener);
        ccDynamicButtons.add(b);
        ccDynamicBaseEnabled.add(Boolean.valueOf(baseEnabled));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, touchSize);
        lp.setMargins(dp(1), 0, dp(1), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private final SettingsBackup backups = new SettingsBackup(this);

    void backupMessage(String message, boolean error) { showResult(message, error); }

    void backupCommand(String command) {
        if (!alive() || !visible || controlsLocked || !statusValid || jobActive()) return;
        if (!editsPending()) call(command);
    }

    /** The install window can save the records first. The 기록 tab shows the progress and the result. */
    void saveRecords() {
        if (!shown()) return;
        show(RECORD_TAB);
        if (!controlsLocked && statusValid && !jobActive()) call("collect");
    }

    /** Edits that were not applied would be lost. Says so and returns true. */
    boolean editsPending() {
        if (!isTabDirty(AUTO_TAB) && !isTabDirty(CARPLAY_TAB) && !isTabDirty(COMMON_TAB)) return false;
        showResult(t("먼저 편집 중인 설정을 적용하거나 되돌리세요.", "Apply or revert pending edits first."), true);
        return true;
    }

    void backupApplied(String language) {
        getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putString("language", language).apply();
        if (!alive()) return;
        if (cpEditor != null) cpEditor.defaultsApplied();
        draftDirty = false;
        arDraftDirty = aaSeatDraftDirty = false;
        ccPreviewDpiOverride = 0;
        if (syncLanguage(getResources().getConfiguration())) rebuildPage(true);
        showResult(t("복원 완료 · 공조와 화면 변경은 다음 연결에 반영됩니다.", "Restored. Climate and display changes take effect on reconnect."), false);
    }

    private Button backupButton(String label, final String command) {
        Button action = fromStatus(button(label, new View.OnClickListener() {
            @Override public void onClick(View view) { backups.request(command); }
        }));
        jobActions.add(action);
        return action;
    }

    private void managePage(LinearLayout page) {
        pageTitle(page, UiText.label(TABS[MANAGE_TAB]), t("상시 기록, 기본값 복원, 미저장 삭제 및 개발 모드 전환", "Background recording, defaults, log cleanup and developer mode"));
        LinearLayout settings = createSectionCard(t("관리 상태", "Status"));
        optionLine = text(t("상태 확인 중", "Checking status"), compactLayout ? 11 : 12);
        optionLine.setTextSize(compactLayout ? 11.5f : 12.5f);
        optionLine.setTextColor(DanpungColors.TEXT_SOFT);
        optionLine.setBackground(DanpungIcons.leftAccentSurface(density(),
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, DanpungColors.SKY, 7f));
        optionLine.setPadding(dp(9), dp(5), dp(8), dp(5));
        settings.addView(optionLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(1), 0, dp(4)));
        logToggle = fromStatus(toggle(t("상시 기록", "Always record"), "set log ", "log"));
        settings.addView(logToggle, weighted(36, true));
        if (!compactLayout) settings.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1f));
        note(settings, t("상시 기록을 켜면 주행 중 차선·연결 이벤트를 자동 저장합니다.", "Automatically log lane and connection events while driving."));
        note(settings, t("상시 기록을 꺼도 오류가 감지되면 직전 1분을 최대 20건 보관합니다. 21번째부터 이전 기록 하나를 교체합니다.",
                "Even with background recording off, detected errors save the previous minute. Up to 20 are kept. After that, each new one replaces an earlier one."));

        LinearLayout restore = createSectionCard(t("기록 삭제 및 설정 복원", "Logs and defaults"));
        Button defaultsBtn = button(t("기본값 복원", "Restore defaults"), confirm(t("AA와 CarPlay의 적용 배치를 기본값으로 되돌릴까요? 내 프리셋은 모두 보존됩니다.", "Restore the default AA and CarPlay layouts? Your presets will be kept."), "defaults"));
        manageErase = fromStatus(button(t("미저장 기록 삭제", "Delete unsaved logs"), confirm(t("미저장 일반 기록과 오류 기록을 모두 지울까요? 되돌릴 수 없습니다.", "Delete all unsaved logs, including error logs? This cannot be undone."), "erase-unsaved")));
        styleDangerAction(manageErase);
        jobActions.addAll(Arrays.asList(logToggle, defaultsBtn, manageErase));
        int btnH = compactLayout ? 34 : 36;
        restore.addView(adaptiveButtons(Arrays.asList(defaultsBtn, manageErase), 2, btnH));
        note(restore, t("기본값 복원 시 내 프리셋(1~3)은 유지됩니다.", "Restoring defaults keeps your three presets."));
        twoColumnRow(page, settings, 46, restore, 54);

        LinearLayout backup = sectionCard(page, t("내 설정 백업", "Settings backup"));
        backup.addView(adaptiveButtons(Arrays.asList(
                backupButton(t("USB에 백업", "Back up to USB"), "backup-save"),
                backupButton(t("비교 및 복원", "Compare & restore"), "backup-list"),
                backupButton(t("복원 되돌리기", "Undo restore"), "backup-undo-preview")),
                veryCompactLayout ? 1 : 3, btnH));
        note(backup, t("주차 중 USB 한 개를 연결하세요. 언어, 공조 배치와 프리셋, 길안내 필터와 일반 설정을 저장합니다. 상시 기록·시동 확인·개발 설정은 이 차에 유지됩니다.",
                "Park and connect one USB drive. Includes language, climate layouts, presets, filters and normal settings. Logging, startup confirmation and developer settings stay local."));

        LinearLayout developer = developerCard(page, t("개발 모드", "Developer mode"));
        devEnable = button(t("USB에서 개발 모드 켜기", "Enable from USB"), confirm(t("USB 최상위의 DANPUNG-DEV.ini를 확인해 개발 모드를 켤까요? ", "Check for DANPUNG-DEV.ini at the root of the USB drive and enable developer mode? ")
                + t("패턴 시험과 시나리오 탭이 열립니다.", "This enables cluster tests and the Scenarios tab."), "dev-from-usb"));
        devEnable.setVisibility(View.GONE);
        releaseSwitch = fromStatus(button(t("일반 모드로 전환", "Use standard mode"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (controlsLocked || !statusValid || !status.on("dev_mode") || jobActive()) return;
                final String question = status.leaveDeveloperQuestion();
                titledDialog(t("일반 모드로 전환할까요?", "Switch to standard mode?"))
                        .setMessage(question).setNegativeButton(t("취소", "Cancel"), null)
                        .setPositiveButton(t("전환", "Switch"), new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface dialog, int which) {
                                if (!statusValid || !status.on("dev_mode") || jobActive()
                                        || !question.equals(status.leaveDeveloperQuestion())) {
                                    showResult(t("상태가 바뀌었습니다. 다시 확인하세요.", "Status changed. Review the settings again."), true);
                                    return;
                                }
                                call("dev-off");
                            }
                        }).show();
            }
        }));
        releaseSwitch.setVisibility(View.GONE);
        jobActions.addAll(Arrays.asList(devEnable, releaseSwitch));

        developer.addView(devEnable, weighted(btnH, true));
        developer.addView(releaseSwitch, weighted(btnH, true));
    }

    private void scenarioPage(LinearLayout page) {
        pageTitle(page, UiText.label(TABS[SCENARIO_TAB]), t("개발용 · 정차 후 P단에서 시험하세요.", "Developer tests · Park before testing."));
        LinearLayout input = sectionCard(page, t("지도 키 시험 · AA / 무선 CP", "Map key tests · AA / Wireless CP"), true, NEW);
        labMode = plainButton("", new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!labReady()) return;
                final int epoch = labEpoch;
                labDialog = titledDialog(t("노브 동작 시험 목록", "Rotary control tests")).setItems(Scenarios.modes(labHasEv),
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int i) { if (epoch == labEpoch) experiment("mode " + Scenarios.modeAt(labHasEv, i)); }
                }).show();
            }
        });
        labMode.setContentDescription(t("지도 조작 기능 선택", "Choose map control mode"));
        input.addView(labMode, new LinearLayout.LayoutParams(-1, dp(44)));
        labHint = text(Scenarios.modeHint(0), 14);
        input.addView(labHint);
        labKey = text("", 14);
        input.addView(labKey);
        labButtons(input, new String[]{t("입력 확인", "Read input"), t("시험 끄기", "End test")}, new String[]{"inspect","mode 0"});
        note(input, t("시험 중에는 선택한 동작을 우선합니다. 시험을 끄면 공통 설정으로 돌아갑니다. ‘미동작’은 r6 실차 시험에서 의도한 동작을 확인하지 못한 항목입니다.",
                "A selected test takes priority. End the test to use General settings. Inactive means the r6 vehicle test did not show the expected action."));
        note(input, t("무선 CP는 항목을 선택한 뒤 다시 연결하세요. 지도 확대·축소는 무선 CP 전용입니다.",
                "Select a wireless CP test and reconnect. Map zoom is for wireless CP only."));

        labDensityCard = sectionCard(page, t("소형 화면 · AA 대시보드", "Compact screen · AA dashboard"), true, NEW);
        labDensity = labAction("", "aa240");
        labDensityCard.addView(labDensity, new LinearLayout.LayoutParams(-1, dp(44)));
        note(labDensityCard, t("공통 공조를 켜고 AA를 다시 연결하세요. 1920×1080 영상에 240 DPI를 그대로 요청합니다. 분할 구성은 휴대전화가 결정하며 다음 부팅에 꺼집니다.",
                "Enable projection climate and reconnect AA. Request 1920×1080 at 240 DPI. Your phone controls the layout. Resets on reboot."));
        labDensityCard.setVisibility(View.GONE);

        LinearLayout radio = sectionCard(page,t("AA 순정 라디오", "Factory radio in AA"), true, NEW);
        labRadio = labAction("", "radio");
        radio.addView(labRadio, new LinearLayout.LayoutParams(-1, dp(42)));
        note(radio, t("기본 꺼짐 · 순정 FM 또는 AM을 재생한 뒤 AA를 다시 연결하세요. 정차·P단에서 AA의 이전·다음 요청을 주파수 탐색 또는 프리셋 이동에 사용합니다.",
                "Off by default. Start FM or AM on the car and reconnect AA. While parked in P, AA previous/next requests can seek stations or step through presets."));
        note(radio,t("휴대전화와 차량에 따라 항목이 없거나 응답하지 않을 수 있습니다. 오디오 소스 전환, 전체 음소거, 프리셋 저장은 하지 않습니다.",
                "Availability depends on your phone and car. This does not switch the audio source, mute the car or save presets."));
        LinearLayout hud = sectionCard(page, t("HUD 갈림길", "HUD forks"), true, NEW);
        labFork = labAction("", "hudfork");
        hud.addView(labFork, new LinearLayout.LayoutParams(-1, dp(44)));
        note(hud, t("연결 전에 선택하세요. 현재 갈림길만 완만한 좌우 화살표로 표시합니다. 다음 부팅에 꺼집니다.",
                "Choose before connecting. Only the current fork uses a slight arrow. Resets on reboot."));

        LinearLayout dest = sectionCard(page, t("충전소와 목적지", "Charging station and destination"), true, NEW);
        note(dest, t("충전소 선택은 90초 안에 한 번 눌러 가장 가까운 한 곳을 조회합니다.",
                "In station mode, press once within 90 s for the nearest station."));
        labStation = text(t("조회하거나 입력 확인으로 임시 저장을 불러오세요.", "Search or tap Read input to refresh the saved selection."), 15);
        dest.addView(labStation);
        labButtons(dest, new String[]{t("조회·임시 저장", "Find and save"), t("저장 지우기", "Clear")},
                new String[]{"lookup","clear"});
        note(dest, t("직접 고르려면 순정 검색에서 목적지 안내를 시작한 뒤 돌아와서 불러오세요. 실제 충전소인지 확인하세요.",
                "To use a selected stop, start guidance in stock navigation, return here and load the destination. Verify the place."));
        labButtons(dest, new String[]{t("순정 검색", "Stock search"), t("순정 목적지 불러오기", "Load stock destination")},
                new String[]{"search","route"});
        labAa = labAction("", "aaev");
        dest.addView(labAa, new LinearLayout.LayoutParams(-1, dp(42)));
        note(dest, t("개발 모드로 AA를 연결하면 전송 준비를 시작합니다. 전송은 기본 꺼짐입니다. 장소는 2분 또는 전송 시도까지 보관합니다.",
                "Connect AA in developer mode. Sending is off by default. A place expires in 2 min or after a send attempt."));
        labButtons(dest, new String[]{t("10초 뒤 AA", "AA in 10 s"), t("10초 뒤 무선 CP", "Wireless CP in 10 s"), t("예약 취소", "Cancel")},
                new String[]{"aa","cp","cancel"});
        labDelivery = text("", 14);
        dest.addView(labDelivery);
        labEnergyCard = sectionCard(page, t("AA 배터리 정보 공유", "Share battery data with AA"), true, NEW);
        labEnergy = labAction("", "energy");
        labEnergyCard.addView(labEnergy, new LinearLayout.LayoutParams(-1, dp(42)));
        note(labEnergyCard, t("기본 꺼짐 · 켠 뒤 AA를 다시 연결하세요. 센서 연결 시 잔량과 확인된 주행가능거리·용량·잔여 전력량을 한 번 보내고, 이후에는 폰이 요청한 항목을 갱신합니다. 재시작이나 개발 모드 해제 시 꺼집니다.",
                "Off by default. Reconnect AA to send charge and available range, capacity and remaining energy once. Updates require a phone request. Rebooting or leaving developer mode turns sharing off."));
        note(labEnergyCard, t("경로 예측 지원은 지도 앱에 따라 다릅니다. 목적지 전송이나 프리컨디셔닝을 실행하지 않습니다.",
                "Route predictions depend on the map app. This does not send a destination or start conditioning."));
        LinearLayout ev = sectionCard(page, t("배터리 프리컨디셔닝", "Battery preconditioning"), true, NEW);
        labStatus = text(t("현재 상태를 눌러 차량 표시를 확인하세요. — 는 미확인입니다.", "Read vehicle status. — means unknown."), 14);
        ev.addView(labStatus);
        labButtons(ev, new String[]{t("현재 상태", "Status"), t("순정 EV 화면", "Stock EV"), t("연동 시험", "Test route")},
                new String[]{"status","settings","test"});
        note(ev, t("순정 EV 설정을 확인하고 급속 충전소를 순정 경로에 지정합니다. 차량이 작동 여부를 결정합니다. 폰으로 이름만 보내면 작동하지 않습니다.",
                "Check EV settings and select a DC charger in stock navigation. The vehicle decides whether to condition. Sending a name alone is insufficient."));
        labNote = text("", 14);
        ev.addView(labNote);
        labDestCard = dest;
        labEvCard = ev;
        showLabEv(false);
    }

    private void showLabEv(boolean enabled) {
        if (labHasEv != enabled) {
            labEpoch++;
            if (labDialog != null) labDialog.dismiss();
            labDialog = null;
            resetLab();
            clearResultForTab(SCENARIO_TAB);
        }
        labHasEv = enabled;
        if (labDestCard == null) return;
        labDestCard.setVisibility(enabled ? View.VISIBLE : View.GONE);
        labEvCard.setVisibility(enabled ? View.VISIBLE : View.GONE);
        labEnergyCard.setVisibility(enabled ? View.VISIBLE : View.GONE);
    }

    private String[] radioModes() {
        return new String[]{t("끔","Off"),t("주파수 탐색","Seek stations"),t("프리셋 이동","Step through presets")};
    }
    private boolean labAllows(String cmd) {
        if ("radio".equals(cmd) || cmd.startsWith("radio ")) return labReady() &&
                ("radio".equals(cmd) || Bridge.allowedAction("lab " + cmd));
        if ("aa240".equals(cmd) || "aa240 1".equals(cmd) || "aa240 0".equals(cmd))
            return labReady() && displayProfile.mode == ClimateLayoutSpec.DisplayProfile.MODE_COMPACT_HERO;
        return labReady() && (labHasEv || "hudfork".equals(cmd)
                || "hudfork 1".equals(cmd) || "hudfork 0".equals(cmd) || "inspect".equals(cmd)
                || (cmd.startsWith("mode ") && Bridge.allowedAction("lab " + cmd)));
    }

    private boolean labReady() {
        return alive() && visible && statusValid && status.on("dev_mode") && shownPage == SCENARIO_TAB;
    }

    private void labButtons(LinearLayout parent, String[] labels, String[] commands) {
        List<Button> row = new ArrayList<Button>();
        for (int i = 0; i < labels.length; i++) row.add(labAction(labels[i], commands[i]));
        parent.addView(adaptiveButtons(row, veryCompactLayout ? 2 : labels.length, 42));
    }

    private Button labAction(String label, final String cmd) {
        return plainButton(label, new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!labAllows(cmd)) return;
                final int epoch = labEpoch;
                final String action;
                String question;
                if ("aa240".equals(cmd)) {
                    experiment(literalDpi ? "aa240 0" : "aa240 1");
                    return;
                }
                if ("radio".equals(cmd)) {
                    labDialog=titledDialog(t("AA 라디오 시험", "AA radio test")).setItems(radioModes(),
                            new DialogInterface.OnClickListener() {
                                @Override public void onClick(DialogInterface d, int i) {
                                    if (epoch == labEpoch) experiment("radio " + i);
                                }
                            }).show();
                    return;
                }
                if ("hudfork".equals(cmd)) {
                    experiment(simpleFork ? "hudfork 0" : "hudfork 1");
                    return;
                }
                if ("aa".equals(cmd) && !aaDestination) {
                    action = "aaev 1";
                    question = t("AA 목적지 전송을 켤까요? 지금은 전송하지 않습니다. 켠 뒤 장소를 확인하고 다시 누르세요.",
                            "Enable AA destinations? Nothing will be sent now. Check the place, then press again.");
                } else if ("aa".equals(cmd) || "cp".equals(cmd)) {
                    if (labToken.isEmpty()) {
                        showResult(t("충전소를 조회하거나 순정 목적지를 불러오세요.", "Find a station or load the destination first."), true);
                        return;
                    }
                    if ("cp".equals(cmd)) {
                        chooseMap(epoch, labPlace, labToken);
                        return;
                    }
                    action = "send aa " + labToken;
                    question = labPlace + "\n" + t("10초 뒤 AA에 장소를 보낼까요? AA로 돌아가 검색 결과와 기존 경로를 확인하세요.",
                            "Send this place to AA in 10 s? Return to AA to check the result and current route.");
                } else if ("test".equals(cmd)) {
                    action = cmd;
                    question = t("순정 충전소 검색을 열까요? 급속 충전소를 목적지로 직접 선택하면 기존 경로가 바뀔 수 있습니다.",
                            "Open stock search? Choosing a DC charger may replace the existing route.");
                } else if ("energy".equals(cmd)) {
                    if (shareEnergy) { experiment("energy 0"); return; }
                    action = "energy 1";
                    question = t("다음 AA 센서 연결 시 배터리 정보를 한 번 보내고, 이후 휴대전화가 요청한 항목을 공유할까요?",
                            "Send battery data once when AA sensors connect and share subsequent updates when requested by the phone?");
                } else if ("aaev".equals(cmd)) {
                    action = aaDestination ? "aaev 0" : "aaev 1";
                    question = t("AA 목적지 전송 설정을 바꿀까요? 대기 중인 AA 전송은 취소됩니다.", "Change AA delivery and cancel pending AA requests?");
                } else { experiment(cmd); return; }
                confirmLab(epoch, action, question);
            }
        });
    }

    private void chooseMap(final int epoch, final String place, final String token) {
        final String[] labels = {t("Apple 지도 · 경로", "Apple Maps · Directions"),
                t("네이버 지도 · 검색 (시험)", "NAVER Map · Search (test)"),
                t("카카오맵 · 검색 (시험)", "KakaoMap · Search (test)"),
                t("Google 지도 · 경로 (시험)", "Google Maps · Directions (test)")};
        final String[] targets = {"cp", "naver", "kakao", "google"};
        labDialog = titledDialog(t("무선 CarPlay 지도 선택", "Wireless CarPlay map")).setItems(labels,
                new DialogInterface.OnClickListener() {
            @Override public void onClick(DialogInterface d, int i) {
                if (epoch != labEpoch || !labAllows("cp") || i < 0 || i >= targets.length) return;
                if (!token.equals(labToken)) { showResult(Scenarios.result("expired"), true); return; }
                String prompt = place + "\n" + labels[i] + "\n" + t(
                        "10초 뒤 이 앱으로 요청할까요? 무선 CarPlay로 돌아가 장소와 경로를 확인하세요.",
                        "Send to this app in 10 s? Return to wireless CarPlay to verify the place and route.");
                prompt += i == 0 ? t(" iOS 18.4 이상용입니다.", " Requires iOS 18.4 or later.")
                        : t(" 앱을 설치해도 iPhone이 요청을 무시할 수 있습니다.",
                            " The iPhone may ignore this request even if the app is installed.");
                confirmLab(epoch, "send " + targets[i] + " " + token, prompt);
            }
        }).show();
    }

    private void confirmLab(final int epoch, final String action, String question) {
        labDialog = titledDialog(t("시험 확인", "Confirm test")).setMessage(question)
                .setNegativeButton(t("취소","Cancel"), null)
                .setPositiveButton(t("실행","Run"), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int i) {
                        if (epoch != labEpoch || !labAllows(action)) return;
                        if (action.startsWith("send ") && (labToken.isEmpty() || !action.endsWith(" " + labToken))) {
                            showResult(Scenarios.result("expired"), true);
                            return;
                        }
                        experiment(action);
                    }
                }).show();
    }

    private void experiment(final String cmd) {
        if (!labAllows(cmd)) return;
        final int epoch = labEpoch;
        final boolean sending = cmd.startsWith("send ");
        Bridge channel = sending ? deliveryBridge : "mode 4".equals(cmd) ? watchBridge : labBridge;
        final EvReply receiver;
        try {
            boolean route = "route".equals(cmd);
            receiver = route || "lookup".equals(cmd) || "mode 4".equals(cmd)
                    ? new EvReply(getApplicationContext(), route) : null;
        } catch (RuntimeException unavailable) {
            clearPlace.run();
            showResult(Scenarios.lookup("unavailable", 13), true);
            return;
        }
        boolean started = false;
        try {
            started = channel.run("lab " + cmd + (receiver == null ? "" : " " + receiver.id), new Bridge.Listener() {
                @Override public void finished(String action, int rc, String output) {
                    if (receiver != null) receiver.close();
                    if (!alive()) return;
                    if (epoch != labEpoch || !labAllows(cmd)) return;
                    StatusModel response = StatusModel.parse(output);
                    String result = response.get("ev_result", response.get("lab_result", "failed"));
                    if ("mode 4".equals(cmd) && rc != 0 && ("cancelled".equals(result) || "failed".equals(result))) {
                        experiment("inspect");
                        return;
                    }
                    if (!"inspect".equals(cmd)) {
                        String message = "aaev 1".equals(cmd) && "ok".equals(result)
                                ? Scenarios.result("aa_enabled") : Scenarios.result(result, labHasEv);
                        if (labHasEv) labNote.setText(message);
                        showResult(message, rc != 0 || "blocked".equals(result) || "unavailable".equals(result) || "unsupported".equals(result) || "timeout".equals(result));
                    }
                    if ("status".equals(cmd) || "test".equals(cmd))
                        labStatus.setText(Scenarios.telemetry(response));
                    if ("inspect".equals(cmd)) {
                        if (rc == 0) renderLab(response);
                        else resetLab();
                    } else {
                        experiment("inspect");
                    }
                }
            });
        } finally {
            if (!started && receiver != null) receiver.close();
        }
        if (!started) {
            if (!"inspect".equals(cmd)) showResult(Scenarios.result("busy"), true);
            return;
        }
        if ("mode 4".equals(cmd)) {
            labMode.setText(Scenarios.modeName(4) + "   ▼");
            labHint.setText(Scenarios.modeHint(4));
            clearPlace.run();
            labKey.setText(t("최대 90초 대기 · 폰 화면으로 돌아가서 키를 누르세요.", "Up to 90 s. Return to the phone screen and press the key."));
        }
        if (sending) {
            labDelivery.setText(Scenarios.result("waiting"));
            clearPlace.run();
        }
        if ("lookup".equals(cmd) || "route".equals(cmd) || "clear".equals(cmd) || "search".equals(cmd)) {
            labPlace = labToken = "";
            labStation.setText(t("처리 중…","Working…"));
        }
    }

    private final Runnable clearPlace = new Runnable() {
        @Override public void run() {
            MAIN.removeCallbacks(this);
            labPlace = labToken = "";
            if (labHasEv && labStation != null) labStation.setText(t("조회·입력 확인으로 저장 상태를 확인하세요.", "Check the saved station with Read input."));
        }
    };

    private void resetLab() {
        MAIN.removeCallbacks(clearPlace);
        labPlace = labToken = "";
        aaDestination = shareEnergy = false;
        if (labStation == null) return;
        literalDpi = false;
        labDensityCard.setVisibility(View.GONE);
        simpleFork = false;
        labFork.setText(t("HUD 단순 화살표 · 꺼짐", "Simple HUD arrows · Off"));
        labStation.setText("");
        labAa.setText("");
        labEnergy.setText("");
        labRadio.setText(radioModes()[0] + "   ▼");
        labMode.setText(Scenarios.modeName(0) + "   ▼");
        labHint.setText(Scenarios.modeHint(0));
        labStatus.setText("");
        labKey.setText("");
        labDelivery.setText("");
        labNote.setText("");
    }

    private void renderLabSummary(StatusModel m) {
        literalDpi = m.on("lab_aa240");
        labDensityCard.setVisibility(displayProfile.mode == ClimateLayoutSpec.DisplayProfile.MODE_COMPACT_HERO
                ? View.VISIBLE : View.GONE);
        labDensity.setText(t("고해상도 240 DPI · ", "High resolution 240 DPI · ") + onOff(literalDpi));
        int radio = m.number("lab_radio",0);
        labRadio.setText(radioModes()[radio==1 || radio==2 ? radio : 0] + "   ▼");
        simpleFork = "1".equals(m.get("lab_hudfork","0"));
        labFork.setText(simpleFork ? t("HUD 단순 화살표 · 켜짐", "Simple HUD arrows · On")
                : t("HUD 단순 화살표 · 꺼짐", "Simple HUD arrows · Off"));
        int mode = m.number("lab_mode", 0);
        int visibleMode = !labHasEv && mode == 4 ? 0 : mode;
        labMode.setText(Scenarios.modeName(visibleMode) + "   ▼");
        labHint.setText(Scenarios.modeHint(visibleMode));
        if (!labHasEv) {
            String key = m.get("lab_key","");
            labKey.setText(Scenarios.event(mode == 4 || key.endsWith(",near") || key.endsWith(",select") ? "" : key));
            return;
        }
        shareEnergy = m.on("lab_energy");
        labEnergy.setText(t("AA 배터리 공유 · ", "AA battery sharing · ") + onOff(shareEnergy));
        aaDestination = m.on("lab_aaev");
        labAa.setText(t("AA 목적지 서비스  ", "AA destinations  ") + onOff(aaDestination));
        labKey.setText(Scenarios.event(m.get("lab_key","")) + (m.on("lab_wait") ? t("  ·  누름 대기 중","  ·  Waiting") : ""));
        String delivery = m.get("lab_delivery","");
        labDelivery.setText(delivery.isEmpty() ? "" : Scenarios.result(delivery));
    }

    private void renderLab(StatusModel m) {
        renderLabSummary(m);
        if (!labHasEv) return;
        MAIN.removeCallbacks(clearPlace);
        labPlace = Scenarios.station(m.get("lab_station",""));
        if (!labPlace.isEmpty()) MAIN.postDelayed(clearPlace, 1000L * Math.max(1,Math.min(120,m.number("lab_ttl",120))));
        labToken = labPlace.isEmpty() ? "" : m.get("lab_token","");
        String last = m.get("lab_query","");
        String empty = last.isEmpty() || "ok".equals(last) ? t("임시 저장된 장소 없음", "No saved place") : Scenarios.lookup(last, m.number("lab_step", 0));
        labStation.setText(labPlace.isEmpty() ? empty : labPlace);
    }

    /** 정보: licence, fork notice and credits from About, plus the build DCore ctl reports and the update. */
    private void aboutPage(LinearLayout page) {
        About info = new About();
        pageTitle(page, info.TITLE, t("빌드 정보, 이용허락(GPL-3.0) 및 오픈소스 크레디트", "Build, GPL-3.0 license and credits"));
        LinearLayout buildCard = sectionCard(page, t("빌드 및 복구 안내", "Build and recovery"));
        aboutBuild = text(t("빌드 확인 중", "Checking build"), compactLayout ? 13 : 14);
        aboutBuild.setTypeface(Typeface.DEFAULT_BOLD);
        aboutBuild.setTextColor(DanpungColors.AMBER);
        aboutBuild.setBackground(DanpungIcons.leftAccentSurface(density(),
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, DanpungColors.AMBER, 7f));
        aboutBuild.setPadding(dp(9), dp(5), dp(8), dp(5));
        buildCard.addView(aboutBuild, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(1), 0, dp(3)));
        note(buildCard, t("관리 앱 ", "Manager ") + About.VERSION + " (v" + About.VERSION_CODE + ")");
        updateLine = text("", compactLayout ? 12 : 13);
        updateLine.setPadding(dp(9), dp(5), dp(8), dp(5));
        buildCard.addView(updateLine, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(1), 0, dp(4)));
        buildCard.addView(adaptiveButtons(Arrays.asList(
                button(t("업데이트", "Update"), new View.OnClickListener() {
                    @Override public void onClick(View v) { update.press(); }
                }),
                button(t("새 기능과 수정 사항", "What’s new and fixed"), new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (visible && alive() && !jobActive()) news.show(status, true, viewportHeightDp);
                    }
                })), 2, compactLayout ? 34 : 36));
        update.render();
        aboutIdentity = text("", 12);
        aboutIdentity.setTextColor(DanpungColors.TEXT_SOFT);
        aboutIdentity.setTextIsSelectable(true);
        aboutIdentity.setPadding(dp(2), dp(2), dp(2), dp(4));
        buildCard.addView(aboutIdentity);
        releaseRead = text(news.acknowledgement(), 13);
        releaseRead.setTextColor(DanpungColors.TEXT_SOFT);
        releaseRead.setPadding(0, dp(2), 0, dp(5));
        buildCard.addView(releaseRead);
        TextView guide = text(info.INSTALL_GUIDE, 12);
        guide.setTextSize(11.5f);
        guide.setTextIsSelectable(true);
        guide.setTextColor(DanpungColors.TEXT_SOFT);
        guide.setPadding(0, dp(2), 0, 0);
        buildCard.addView(guide);

        LinearLayout legal = sectionCard(page, t("라이선스 및 크레디트", "License and credits"));
        TextView licence = text(info.LICENCE, 12);
        licence.setTextSize(11.5f);
        licence.setTextIsSelectable(true);
        licence.setTextColor(DanpungColors.TEXT_SOFT);
        legal.addView(licence);
        TextView fork = text(info.FORK, 12);
        fork.setTextSize(11.5f);
        fork.setTextIsSelectable(true);
        fork.setTextColor(DanpungColors.TEXT_SOFT);
        fork.setPadding(0, dp(4), 0, 0);
        legal.addView(fork);

        subHeading(legal, t("크레디트", "Credits"));
        LinearLayout creditRow = null;
        for (int i = 0; i < info.CREDITS.length; i++) {
            TextView item = text("· " + info.CREDITS[i], 11);
            item.setTextIsSelectable(true);
            item.setTextColor(DanpungColors.TEXT_SOFT);
            item.setBackground(shape(DanpungColors.CARD_SUBTLE, dp(6)));
            item.setPadding(dp(6), dp(4), dp(6), dp(4));
            if (compactLayout) {
                legal.addView(item, margins(new LinearLayout.LayoutParams(-1, -2), 0, dp(2), 0, dp(2)));
            } else {
                if (i % 2 == 0) {
                    creditRow = new LinearLayout(this);
                    creditRow.setOrientation(LinearLayout.HORIZONTAL);
                    creditRow.setBaselineAligned(false);
                    legal.addView(creditRow, new LinearLayout.LayoutParams(-1, -2));
                }
                creditRow.addView(item, margins(new LinearLayout.LayoutParams(0, -1, 1),
                        i % 2 == 0 ? 0 : dp(3), dp(2), i % 2 == 0 ? dp(3) : 0, dp(2)));
            }
        }
        if (!compactLayout && creditRow != null && info.CREDITS.length % 2 == 1) {
            creditRow.addView(new View(this), new LinearLayout.LayoutParams(0, -1, 1));
        }

        TextView runtime = text(info.RUNTIME, 12);
        runtime.setTextSize(11.5f);
        runtime.setTextIsSelectable(true);
        runtime.setTextColor(DanpungColors.TEXT_MUTED);
        runtime.setPadding(0, dp(4), 0, 0);
        legal.addView(runtime);
        TextView unrelated = text(info.UNRELATED, 12);
        unrelated.setTextSize(11.5f);
        unrelated.setTextIsSelectable(true);
        unrelated.setTextColor(DanpungColors.TEXT_MUTED);
        unrelated.setPadding(0, dp(2), 0, 0);
        legal.addView(unrelated);
    }

    private View.OnClickListener buildInfo() {
        return new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (!statusValid) return;
                titledDialog(status.modeLine()).setMessage(status.buildDetails()
                        + t("\n관리 앱  ", "\nManager  ") + About.VERSION + " (v" + About.VERSION_CODE + ")")
                        .setPositiveButton(t("닫기", "Close"), null).show();
            }
        };
    }

    /** Ellipsized labels can always be read in full, even at the smallest viewport. */
    private void fullText(final TextView value, final String title) {
        value.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (value.getText().length() == 0) return;
                titledDialog(title).setMessage(value.getText()).setPositiveButton(t("닫기", "Close"), null).show();
            }
        });
    }

    private View.OnClickListener confirm(final String question, final String action) {
        return new View.OnClickListener() {
            @Override public void onClick(View view) {
                MainActivity.this.dialogBuilder().setMessage(question).setNegativeButton(t("취소", "Cancel"), null)
                    .setPositiveButton(t("실행", "Run"), new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) { call(action); }
                    }).show();
            }
        };
    }

    /** Adaptive grid of action buttons: splits into rows of at most maxCols so narrow/4:3 displays never squish text. */
    private Button settingChoice(String label, final String key, final String value) {
        Button choice = fromStatus(button(label, new View.OnClickListener() {
            @Override public void onClick(View view) { call("set " + key + " " + value); }
        }));
        choice.setSingleLine(true);
        choice.setTextSize(compactLayout ? 12f : 12.5f);
        choiceButtons.put(choice, new String[]{key, value});
        return choice;
    }

    private LinearLayout choiceRow(String key, String[] labels, String[] values, int columns) {
        List<Button> buttons = new ArrayList<Button>(values.length);
        for (int i = 0; i < values.length; i++) buttons.add(settingChoice(labels[i], key, values[i]));
        return segmentedTrack(buttons, columns);
    }

    private LinearLayout segmentedTrack(List<Button> buttons, int maxCols) {
        int cols = Math.max(1, maxCols);
        int innerH = dp(compactLayout ? 28 : 30);
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);
        outer.setBackground(DanpungIcons.wellSurface(density(), 8f));
        outer.setPadding(dp(2), dp(2), dp(2), dp(2));
        for (int start = 0; start < buttons.size(); start += cols) {
            if (start > 0) {
                View hDiv = new View(this);
                hDiv.setBackgroundColor(DanpungColors.WELL_BORDER);
                outer.addView(hDiv, margins(new LinearLayout.LayoutParams(-1, dp(1)), dp(2), dp(2), dp(2), dp(2)));
            }
            int end = Math.min(start + cols, buttons.size());
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBaselineAligned(false);
            for (int i = start; i < end; i++) {
                if (i > start) {
                    View vDiv = new View(this);
                    vDiv.setBackgroundColor(DanpungColors.WELL_BORDER);
                    row.addView(vDiv, new LinearLayout.LayoutParams(dp(1), dp(compactLayout ? 16 : 18)));
                }
                Button btn = buttons.get(i);
                btn.setSingleLine(true);
                btn.setEllipsize(TextUtils.TruncateAt.END);
                btn.setMinWidth(0);
                btn.setMinimumWidth(0);
                btn.setMinHeight(innerH);
                btn.setMinimumHeight(innerH);
                btn.setPadding(dp(3), 0, dp(3), 0);
                styleSegmentButton(btn, false);
                row.addView(btn, new LinearLayout.LayoutParams(0, innerH, 1f));
            }
            outer.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        return outer;
    }

    private void styleSegmentButton(Button btn, boolean active) {
        if (btn == null) return;
        float d = density();
        if (active) {
            StateListDrawable states = new StateListDrawable();
            states.addState(new int[] {-android.R.attr.state_enabled},
                    DanpungIcons.cardSurface(d, DanpungColors.CARD_DISABLED, DanpungColors.RULE, 6.5f, false));
            states.addState(new int[] {android.R.attr.state_pressed}, shape(DanpungColors.CARD_PRESSED, dp(6)));
            states.addState(new int[0], DanpungIcons.activeSegmentSurface(d, 6.5f, DanpungColors.MAPLE));
            btn.setBackground(states);
            btn.setTextColor(buttonText(DanpungColors.TEXT));
            btn.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            StateListDrawable states = new StateListDrawable();
            states.addState(new int[] {-android.R.attr.state_enabled}, shape(DanpungColors.CLEAR, dp(6)));
            states.addState(new int[] {android.R.attr.state_pressed}, shape(DanpungColors.CARD_PRESSED, dp(6)));
            states.addState(new int[0], shape(DanpungColors.CLEAR, dp(6)));
            btn.setBackground(states);
            btn.setTextColor(buttonText(DanpungColors.TEXT_MUTED));
            btn.setTypeface(Typeface.DEFAULT);
        }
    }

    private LinearLayout stepperCapsule(Button minusBtn, TextView valueView, Button plusBtn) {
        int boxDp = compactLayout ? 26 : 28;
        int capsuleH = dp(compactLayout ? 30 : 32);
        LinearLayout cap = new LinearLayout(this);
        cap.setOrientation(LinearLayout.HORIZONTAL);
        cap.setGravity(Gravity.CENTER_VERTICAL);
        cap.setBaselineAligned(false);
        cap.setBackground(DanpungIcons.wellSurface(density(), 7f));
        cap.setPadding(dp(2), dp(2), dp(2), dp(2));
        cap.setMinimumHeight(capsuleH);
        cap.addView(minusBtn, new LinearLayout.LayoutParams(dp(boxDp), dp(boxDp)));
        valueView.setTypeface(Typeface.DEFAULT_BOLD);
        valueView.setTextSize(compactLayout ? 11.5f : 12.5f);
        valueView.setGravity(Gravity.CENTER);
        valueView.setSingleLine(true);
        valueView.setMinWidth(dp(compactLayout ? 46 : 52));
        valueView.setPadding(dp(3), 0, dp(3), 0);
        cap.addView(valueView, new LinearLayout.LayoutParams(0, -2, 1f));
        cap.addView(plusBtn, new LinearLayout.LayoutParams(dp(boxDp), dp(boxDp)));
        return cap;
    }

    private Button iconOnlyButton(int iconId, int iconDp, int boxDp, int iconColor, String contentDesc,
            int surfaceFill, int borderColor, float radiusDp, View.OnClickListener listener) {
        int boxPx = dp(boxDp);
        int iconPx = dp(iconDp);
        float d = density();

        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] {-android.R.attr.state_enabled},
                DanpungIcons.iconSurface(d, DanpungColors.CARD_DISABLED, DanpungColors.CLEAR,
                        radiusDp, false, iconId, iconPx, DanpungColors.TEXT_DIM));
        bg.addState(new int[] {android.R.attr.state_pressed},
                DanpungIcons.iconSurface(d, DanpungColors.CARD_PRESSED, DanpungColors.CLEAR,
                        radiusDp, false, iconId, iconPx, iconColor));
        bg.addState(new int[0],
                DanpungIcons.iconSurface(d, surfaceFill, borderColor,
                        radiusDp, true, iconId, iconPx, iconColor));

        Button btn = plainButton("", listener);
        btn.setContentDescription(contentDesc);
        btn.setPadding(0, 0, 0, 0);
        btn.setMinWidth(boxPx);
        btn.setMinimumWidth(boxPx);
        btn.setMinHeight(boxPx);
        btn.setMinimumHeight(boxPx);
        btn.setBackground(bg);
        return btn;
    }

    private StateListDrawable pillChipBackground(float d) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {-android.R.attr.state_enabled}, shape(DanpungColors.CARD_DISABLED, dp(15)));
        states.addState(new int[] {android.R.attr.state_pressed}, shape(DanpungColors.CARD_PRESSED, dp(15)));
        states.addState(new int[0], DanpungIcons.cardSurface(d, DanpungColors.CARD, DanpungColors.RULE, 15f, true));
        return states;
    }

    /** Button whose [leading drawable + gap + single-line label] stays grouped and optically centered at any width. */
    private static final class CenteredIconButton extends Button {
        private final int minPadX;
        private final int padY;
        private boolean initialized;
        private int opticalShiftX;

        CenteredIconButton(Context context, int minPadX, int padY) {
            super(context);
            this.minPadX = minPadX;
            this.padY = padY;
            this.initialized = true;
            setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
            setSingleLine(true);
            setEllipsize(TextUtils.TruncateAt.END);
            super.setPadding(minPadX, padY, minPadX, padY);
        }

        private void updateOpticalShift(int viewWidth) {
            int nextShift = 0;
            if (viewWidth > 0) {
                Drawable[] cds = getCompoundDrawables();
                Drawable left = cds != null && cds.length > 0 ? cds[0] : null;
                int iconW = left != null ? Math.max(left.getIntrinsicWidth(), left.getBounds().width()) : 0;
                int gap = iconW > 0 ? getCompoundDrawablePadding() : 0;
                CharSequence cs = getText();
                float textW = (cs != null && cs.length() > 0 && getPaint() != null)
                        ? getPaint().measureText(cs, 0, cs.length()) : 0f;
                int contentW = iconW + gap + (int) Math.ceil(textW);
                int targetLeft = Math.max(minPadX, Math.round((viewWidth - contentW) * 0.5f));
                nextShift = Math.max(0, targetLeft - getPaddingLeft());
            }
            if (nextShift != opticalShiftX) {
                opticalShiftX = nextShift;
                invalidate();
            }
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (!initialized) return;
            updateOpticalShift(w);
        }

        @Override protected void onDraw(Canvas canvas) {
            if (opticalShiftX > 0) {
                canvas.save();
                canvas.translate(opticalShiftX, 0f);
                super.onDraw(canvas);
                canvas.restore();
            } else {
                super.onDraw(canvas);
            }
        }

        @Override public void setText(CharSequence text, BufferType type) {
            super.setText(text, type);
            if (!initialized) return;
            updateOpticalShift(getWidth());
        }

        @Override public void setTextSize(int unit, float size) {
            super.setTextSize(unit, size);
            if (!initialized) return;
            updateOpticalShift(getWidth());
        }

        @Override public void setTypeface(Typeface tf) {
            super.setTypeface(tf);
            if (!initialized) return;
            updateOpticalShift(getWidth());
        }

        @Override public void setTypeface(Typeface tf, int style) {
            super.setTypeface(tf, style);
            if (!initialized) return;
            updateOpticalShift(getWidth());
        }

        @Override public void setCompoundDrawablesWithIntrinsicBounds(Drawable l, Drawable t, Drawable r, Drawable b) {
            super.setCompoundDrawablesWithIntrinsicBounds(l, t, r, b);
            if (!initialized) return;
            updateOpticalShift(getWidth());
        }

        @Override public void setCompoundDrawablePadding(int pad) {
            super.setCompoundDrawablePadding(pad);
            if (!initialized) return;
            updateOpticalShift(getWidth());
        }

        @Override public void setBackground(Drawable background) {
            super.setBackground(background);
            if (!initialized) return;
            if (getPaddingLeft() != minPadX || getPaddingRight() != minPadX
                    || getPaddingTop() != padY || getPaddingBottom() != padY) {
                super.setPadding(minPadX, padY, minPadX, padY);
            }
            updateOpticalShift(getWidth());
        }
    }

    private Button centeredIconButton(String label, int minPadX, int padY, boolean addToActions, View.OnClickListener listener) {
        int h = compactLayout ? 32 : 34;
        CenteredIconButton btn = new CenteredIconButton(this, minPadX, padY);
        btn.setText(label);
        btn.setTextSize(compactLayout ? 12f : 13f);
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setMinHeight(dp(h));
        btn.setMinimumHeight(dp(h));
        btn.setTextColor(buttonText(DanpungColors.TEXT));
        btn.setBackground(buttonBackground(
                DanpungIcons.cardSurface(density(), DanpungColors.CARD, DanpungColors.RULE, 8f, true),
                shape(DanpungColors.CARD_PRESSED, dp(8))));
        btn.setOnClickListener(listener);
        if (addToActions) actions.add(btn);
        return btn;
    }

    private Button commandButton(String label, final String action) {
        Button control = button(label, new View.OnClickListener() {
            @Override public void onClick(View view) { call(action); }
        });
        if (action.startsWith("pattern ")) jobActions.add(control);
        return control;
    }

    private LinearLayout adaptiveRow(String[] labels, final String[] calls, int maxCols, int minHeightDp) {
        List<Button> buttons = new ArrayList<Button>(labels.length);
        for (int i = 0; i < labels.length; i++) {
            Button btn = commandButton(labels[i], calls[i]);
            btn.setSingleLine(true);
            btn.setTextSize(compactLayout ? 11.5f : 12.5f);
            btn.setPadding(dp(4), dp(2), dp(4), dp(2));
            buttons.add(btn);
        }
        return adaptiveButtons(buttons, maxCols, minHeightDp);
    }

    LinearLayout adaptiveButtons(List<Button> buttons, int maxCols, int minHeightDp) {
        int eff = minHeightDp >= 48 ? (compactLayout ? 36 : 38) : Math.max(28, minHeightDp);
        int cols = Math.max(1, maxCols);
        if (buttons.size() <= cols) {
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setBaselineAligned(false);
            for (int i = 0; i < buttons.size(); i++) {
                Button btn = buttons.get(i);
                btn.setMinWidth(0);
                btn.setMinimumWidth(0);
                btn.setMinHeight(dp(eff));
                btn.setMinimumHeight(dp(eff));
                line.addView(btn, weighted(eff, false));
            }
            return line;
        }
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        for (int start = 0; start < buttons.size(); start += cols) {
            int end = Math.min(start + cols, buttons.size());
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setBaselineAligned(false);
            for (int i = start; i < end; i++) {
                Button btn = buttons.get(i);
                btn.setMinWidth(0);
                btn.setMinimumWidth(0);
                btn.setMinHeight(dp(eff));
                btn.setMinimumHeight(dp(eff));
                line.addView(btn, weighted(eff, false));
            }
            grid.addView(line, new LinearLayout.LayoutParams(-1, -2));
        }
        return grid;
    }

    private Button button(String label, View.OnClickListener listener) {
        Button button = plainButton(label, listener);
        actions.add(button);
        return button;
    }

    /** An on/off setting as a phone-style switch row: the label on the left, a SwitchDrawable (track and thumb) on the right. */
    private Button toggle(final String label, final String prefix, final String key) {
        Button row = button(label, new View.OnClickListener() {
            @Override public void onClick(View view) { call(prefix + (status.on(key) ? "off" : "on")); }
        });
        int h = 36;
        row.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
        row.setTextSize(compactLayout ? 13 : 13.5f);
        row.setMinWidth(0);
        row.setMinimumWidth(0);
        row.setMinHeight(dp(h));
        row.setMinimumHeight(dp(h));
        row.setBackground(rowBackground());
        row.setPadding(dp(10), dp(4), dp(8), dp(4));
        SwitchDrawable look = new SwitchDrawable(dp(40), dp(22), dp(2));
        row.setCompoundDrawablesWithIntrinsicBounds(null, null, look, null);
        row.setCompoundDrawablePadding(dp(8));
        row.setContentDescription(label + t(" 확인 중", " · Checking"));
        toggleRows.add(row);
        toggleKeys.add(key);
        toggleLooks.add(look);
        return row;
    }

    private StateListDrawable rowBackground() {
        return buttonBackground(
                DanpungIcons.cardSurface(density(), DanpungColors.CARD, DanpungColors.RULE, 8f, true),
                shape(DanpungColors.CARD_PRESSED, dp(8)));
    }

    private StateListDrawable buttonBackground(Drawable normal, Drawable pressed) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {-android.R.attr.state_enabled}, shape(DanpungColors.CARD_DISABLED, dp(8)));
        states.addState(new int[] {android.R.attr.state_pressed}, pressed);
        states.addState(new int[0], normal);
        return states;
    }

    ColorStateList buttonText(int color) {
        return new ColorStateList(new int[][] {{-android.R.attr.state_enabled}, {}}, new int[] {DanpungColors.TEXT_DIM, color});
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        return shape;
    }

    private GradientDrawable outline(int fill) {
        GradientDrawable shape = shape(fill, dp(8));
        shape.setStroke(dp(1), DanpungColors.RULE);
        return shape;
    }

    private GradientDrawable console() {
        GradientDrawable shape = shape(DanpungColors.CONSOLE, dp(7));
        shape.setStroke(dp(1), DanpungColors.RULE);
        return shape;
    }

    private View rule() {
        View line = new View(this);
        line.setBackgroundColor(DanpungColors.RULE);
        return line;
    }

    void pageTitle(LinearLayout page, String title, String about) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(2), dp(1), dp(2), dp(1));
        TextView name = text(title, compactLayout ? 15 : 16);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        row.addView(name);
        if (about.length() > 0) {
            TextView line = text(about, compactLayout ? 11 : 12);
            line.setTextColor(DanpungColors.TEXT_MUTED);
            line.setSingleLine(true);
            line.setEllipsize(TextUtils.TruncateAt.END);
            fullText(line, title);
            row.addView(line, margins(new LinearLayout.LayoutParams(0, -2, 1), dp(8), 0, 0, 0));
        }
        page.addView(row, new LinearLayout.LayoutParams(-1, -2));
        page.addView(rule(), margins(new LinearLayout.LayoutParams(-1, dp(1)), 0, dp(3), 0, dp(3)));
    }

    void subHeading(LinearLayout page, String title) {
        TextView view = text(title, compactLayout ? 12 : 13);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setTextColor(DanpungColors.AMBER);
        view.setPadding(dp(2), dp(4), 0, dp(2));
        page.addView(view);
    }

    void note(LinearLayout page, String value) {
        TextView view = text(value, compactLayout ? 11 : 12);
        if (!compactLayout) view.setTextSize(11.5f);
        view.setTextColor(DanpungColors.TEXT_MUTED);
        view.setLineSpacing(dp(1), 1.05f);
        view.setPadding(dp(2), dp(1), dp(2), dp(2));
        page.addView(view);
    }

    private TextView pill(int size, int maxWidth) {
        boolean tag = size < 12;
        TextView view = text("", size);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        if (maxWidth > 0) view.setMaxWidth(maxWidth);
        view.setCompoundDrawablePadding(dp(tag ? 4 : 5));
        GradientDrawable shape = shape(DanpungColors.CLEAR, dp(tag ? 9 : 13));
        shape.setStroke(dp(1), DanpungColors.RULE);
        view.setBackground(shape);
        view.setPadding(dp(tag ? 5 : 8), 0, dp(tag ? 7 : 10), 0);
        return view;
    }

    private void pill(TextView view, String value, int color) {
        pill(view, value, color, false, 8);
    }

    private void pill(TextView view, String value, int color, boolean glow, int dotDp) {
        view.setCompoundDrawablesWithIntrinsicBounds(
                DanpungIcons.dot(dp(dotDp), color, glow), null, null, null);
        view.setText(value);
        view.setTextColor(color == DanpungColors.TEXT_DIM ? DanpungColors.TEXT_SOFT : color);
    }

    private boolean isTabDirty(int index) {
        if (index == COMMON_TAB) return arDraftDirty || aaSeatDraftDirty;
        if (index == CARPLAY_TAB) return cpEditor != null && cpEditor.isDirty();
        if (index == AUTO_TAB) return draftDirty;
        return false;
    }

    static String startupResult(String value) {
        switch (value) {
            case "off": return t("꺼짐", "Off");
            case "waiting": return t("다음 시동 대기", "Waiting for next start");
            case "checking": return t("기동 조건 확인 중", "Checking startup conditions");
            case "factory82": return t("외부 담당 · local.hkmc.factory82", "External provider · local.hkmc.factory82");
            case "comfort": return t("외부 담당 · Comfort", "External provider · Comfort");
            case "shared": return t("보류 · 다른 시작 안내 기능이 있을 수 있음", "Skipped · Another startup provider may be active");
            case "registry": return t("보류 · 패키지 등록 확인 불가", "Skipped · Could not verify registered packages");
            case "storage": return t("보류 · 설치 상태 확인 불가", "Skipped · Could not verify installation");
            case "disabled": return t("보류 · 안전 모드 또는 설정 변경 중", "Skipped · Safe mode or settings change");
            case "model": return t("보류 · 차량 형식 확인 불가", "Skipped · Unverified vehicle");
            case "power": return t("보류 · 정상 시동 확인 불가", "Skipped · Normal start unconfirmed");
            case "transition": return t("보류 · 기기 전환 중", "Skipped · Projection changing");
            case "stationary": return t("보류 · P단 정차 확인 불가", "Skipped · Park and zero speed unconfirmed");
            case "service": return t("보류 · 순정 서비스 확인 불가", "Skipped · Factory service unavailable");
            case "window": return t("보류 · 순정 시작 안내 창 확인 불가", "Skipped · Factory notice not detected");
            case "confirmed": return t("순정 확인 상태 전환 감지", "Factory confirmation observed");
            case "sent": return t("확인 요청 전송 · 화면 결과 미확인", "Request sent · Screen result unverified");
            case "failed": return t("요청 실패 또는 응답 확인 불가", "Request failed or response unconfirmed");
            default: return t("상태 확인 불가", "Status unavailable");
        }
    }

    private void refreshLaneExample(StatusModel current) {
        if (laneDiagram == null || laneCaption == null) return;
        GuidancePreview preview = new GuidancePreview(current, null);
        laneDiagram.show(GuidanceDiagram.LANES, preview);
        laneCaption.setText(preview.caption(GuidanceDiagram.LANES));
    }

    private void guidanceCard(LinearLayout page) {
        LinearLayout box = sectionCard(page, t("안내 보정 (알고리즘 기반)", "Guidance adjustments"));
        sectionCaption(box, t("도착지 · AA와 CarPlay", "Arrival · AA and CarPlay"));
        box.addView(fromStatus(toggle(t("도착 안내 유지", "Keep guidance until arrival"),
                "set arrival_hold ", "arrival_hold")), weighted(36, true));
        note(box, t("안내가 끝나도 이동이 확인되면 최대 1분까지 차속으로 거리를 보완합니다. 남은 거리 10m 이내에서 3초 연속 정차해도 도착으로 봅니다. 근처에서 직접 취소해도 표시될 수 있습니다. CarPlay 도착 신호가 우선합니다.",
                "After guidance ends, distance can update for up to a minute while moving. A 3-second stop within 10 m also counts as arrival. Canceling nearby may trigger it. CarPlay’s arrival signal takes priority."));

        sectionCaption(box, t("터널 · AA와 CarPlay", "Tunnels · AA and CarPlay"));
        box.addView(fromStatus(toggle(t("차속으로 남은 거리 보정", "Use vehicle speed for distance"),
                "set tunnel_guide ", "tunnel_guide")), weighted(36, true));
        note(box, t("순정 내비의 터널 진입부터 출구까지 차속으로 거리를 보완합니다. 멈추면 거리도 멈춥니다. 새 회전과 정상적인 휴대전화 안내가 우선합니다.",
                "Vehicle speed helps track distance between factory tunnel entry and exit signals. Distance pauses at a stop. New turns and reliable phone updates take priority."));
        commonExamples = new GuidanceExamples(this, null, compactLayout ? 110 : 124,
                new int[]{GuidanceDiagram.ARRIVAL, GuidanceDiagram.TUNNEL});
        box.addView(commonExamples);
        sectionCaption(box, t("커스텀 필터 · Android Auto 전용", "Custom filters · Android Auto only"));
        navSelection = text(t("필터 확인 중", "Checking filters"), 14);
        navSelection.setTextColor(DanpungColors.SKY);
        navSelection.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(navSelection);
        Button filters = fromStatus(button(t("길안내 필터 및 프리셋", "Guidance filters and presets"), new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (routeReady()) routes.open("estimate".equals(status.get("aa_stock_lanes", "off")));
            }
        }));
        jobActions.add(filters);
        box.addView(filters, weighted(38, true));
        note(box, t("정차 후 P단에서 프리셋을 편집하거나 USB로 옮길 수 있습니다. 필터는 Android Auto에만 적용됩니다.",
                "Park to edit presets or transfer them by USB. Filters apply only to Android Auto."));
    }

    private void sectionCaption(LinearLayout box, String title) {
        TextView caption = text(title, 14);
        caption.setTypeface(Typeface.DEFAULT_BOLD);
        caption.setTextColor(DanpungColors.AMBER);
        caption.setPadding(dp(2), dp(8), dp(2), dp(3));
        box.addView(caption);
    }

    private void refreshCommonTabNote() {
        if (tabs[COMMON_TAB] == null) return;
        if (bootNotice != null) {
            bootNotice.setText(startupResult(statusValid ? status.get("boot_notice", "") : ""));
        }
        if (statusValid) {
            boolean speed = status.on("ar_speed");
            // The wide tab also carries the NEW badge. Keep both values on
            // one line, even with a four-digit distance and the English label.
            String note;
            if (compactLayout || arDraftDirty) {
                note = speed ? t("속도 연동", "By speed") : t("고정 ", "Fixed ") + savedArDistM + "m";
            } else {
                note = (speed ? t("속도별", "Speed") : savedArDistM + "m")
                        + t(" · 팝업 ", " · Popup ") + onOff(status.on("media_auto_popup"));
            }
            navText(COMMON_TAB, note);
        } else {
            navText(COMMON_TAB, navNotes[COMMON_TAB]);
        }
    }

    private void refreshAutoTabNote() {
        if (tabs[AUTO_TAB] == null) return;
        if (statusValid) {
            String state = status.get("aa_climate_state", "");
            boolean paused = "paused".equals(state) || "guarded".equals(state);
            navText(AUTO_TAB, !status.on("projection_climate") ? t("공조 꺼짐", "Climate off")
                    : paused ? t("공조 일시 중지", "Climate paused") : status.get("aa_dpi", "216") + " DPI");
        } else {
            navText(AUTO_TAB, navNotes[AUTO_TAB]);
        }
    }

    private void navText(int index, String under) {
        navNotes[index] = under;
        boolean dirty = isTabDirty(index);
        SpannableStringBuilder value = new SpannableStringBuilder(UiText.label(TABS[index]));
        int titleEnd = value.length();
        value.setSpan(new StyleSpan(Typeface.BOLD), 0, titleEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (index == SCENARIO_TAB) {
            value.append(t("  개발용", "  Dev"));
            value.setSpan(new RelativeSizeSpan(veryCompactLayout ? 0.72f : 0.78f), titleEnd, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            value.setSpan(new ForegroundColorSpan(DanpungColors.AMBER), titleEnd, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        int subStart = value.length();
        String pending = t("변경 미적용", "Changes pending");
        value.append("\n").append(dirty ? pending : under);
        value.setSpan(new RelativeSizeSpan(0.78f), subStart, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        int tint = dirty ? DanpungColors.AMBER
                : index == shownPage ? DanpungColors.TEXT_SOFT : DanpungColors.TEXT_MUTED;
        value.setSpan(new ForegroundColorSpan(tint), subStart, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (dirty) value.setSpan(new StyleSpan(Typeface.BOLD), subStart, value.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tabs[index].setContentDescription(UiText.label(TABS[index]) + announcement(TAB_CHANGES[index])
                + (index == SCENARIO_TAB ? t(" · 개발용", " · Developer") : "")
                + " · " + under + (dirty ? " · " + pending : ""));
        tabs[index].setText(value);
    }

    private static String onOff(boolean on) {
        return on ? t("켬", "On") : t("끔", "Off");
    }

    private void renderToggles() {
        for (Map.Entry<Button, String[]> entry : choiceButtons.entrySet()) {
            String[] option = entry.getValue();
            boolean selected = statusValid && option[1].equals(status.get(option[0], ""));
            entry.getKey().setSelected(selected);
            styleSegmentButton(entry.getKey(), selected);
        }
        for (int i = 0; i < toggleRows.size(); i++) {
            Button row = toggleRows.get(i);
            String key = toggleKeys.get(i);
            // Preserve the saved preference on the switch while its parent is off.
            if ("aa_split_cc".equals(key) || "cp_demo".equals(key))
                row.setEnabled(statusValid && !controlsLocked && status.on("projection_climate"));
            boolean on = status.on(key);
            int state = statusValid ? (on ? SwitchDrawable.ON : SwitchDrawable.OFF) : SwitchDrawable.UNKNOWN;
            toggleLooks.get(i).show(state, row.isEnabled());
            row.setContentDescription(row.getText() + (state == SwitchDrawable.UNKNOWN ? t(" 확인 중", " · Checking") : on ? t(" 켜짐", " on") : t(" 꺼짐", " off")));
        }
    }

    private Button fromStatus(Button button) {
        needStatus.add(button);
        button.setEnabled(false);
        return button;
    }

    Button plainButton(String label, View.OnClickListener listener) {
        int h = compactLayout ? 32 : 34;
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(compactLayout ? 12f : 13f);
        button.setSingleLine(false);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(h));
        button.setMinimumHeight(dp(h));
        button.setTextColor(buttonText(DanpungColors.TEXT));
        button.setBackground(buttonBackground(
                DanpungIcons.cardSurface(density(), DanpungColors.CARD, DanpungColors.RULE, 8f, true),
                shape(DanpungColors.CARD_PRESSED, dp(8))));
        button.setPadding(dp(compactLayout ? 6 : 8), dp(2), dp(compactLayout ? 6 : 8), dp(2));
        button.setOnClickListener(listener);
        return button;
    }

    LinearLayout.LayoutParams weighted(int minHeightDp) {
        return weighted(minHeightDp, false);
    }

    LinearLayout.LayoutParams weighted(int minHeightDp, boolean whole) {
        LinearLayout.LayoutParams params = whole ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -2, 1);
        return margins(params, dp(2), dp(2), dp(2), dp(2));
    }

    private LinearLayout.LayoutParams margins(LinearLayout.LayoutParams params, int left, int top, int right, int bottom) {
        params.setMargins(left, top, right, bottom);
        return params;
    }

    float density() {
        float d = getResources().getDisplayMetrics().density;
        return d > 0f ? d : 1f;
    }

    int dp(int value) {
        return (int) (value * density() + 0.5f);
    }

    TextView text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(DanpungColors.TEXT);
        return view;
    }

    private void scrollNavToTab(final int index) {
        if (navScroll == null) return;
        navScroll.post(new Runnable() {
            @Override public void run() {
                if (navScroll == null || nav == null || shownPage != index) return;
                if (index == RECORD_TAB) {
                    navScroll.scrollTo(0, 0);
                } else {
                    View tab = tabs[index];
                    if (tab.getVisibility() == View.VISIBLE) {
                        navScroll.requestChildRectangleOnScreen(tab, new Rect(0, 0, tab.getWidth(), tab.getHeight()), true);
                    }
                }
            }
        });
    }

    private void onTabClicked(int index) {
        boolean changed = shownPage != index;
        show(index);
        if (changed && statusValid && StatusModel.shouldFetchUnreadJob(index, status, jobAnswered, false)) {
            suppressUnreadJobBanner = false;
            if (!bridge.busy()) call("job-status");
        }
    }

    private void show(int index) {
        boolean changed = shownPage != index;
        if (changed && shownPage == DIAG_TAB) clearTransientDiagnostics();
        if (changed && pageScroll != null) pageScroll.scrollTo(0, 0);
        shownPage = index;

        if (index == DIAG_TAB && statusValid) renderDModules();
        scrollNavToTab(index);
        float d = density();
        for (int i = 0; i < pages.length; i++) {
            pages[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
            boolean chosen = i == index;
            Drawable mark = marker(TAB_CHANGES[i]);
            // On narrow displays keep both lines of text by using the existing icon slot.
            boolean replaceIcon = compactLayout && mark != null;
            tabs[i].setCompoundDrawablesWithIntrinsicBounds(
                    replaceIcon ? mark : i == SCENARIO_TAB && mark != null
                            ? DanpungIcons.dot(dp(7), DanpungColors.AMBER, false)
                            : DanpungIcons.navIcon(i, d, compactLayout, chosen), null,
                    replaceIcon ? null : mark != null ? mark
                            : i == SCENARIO_TAB ? DanpungIcons.dot(dp(7), DanpungColors.AMBER, false) : null, null);
            tabs[i].setCompoundDrawablePadding(dp(compactLayout ? 5 : 7));
            Drawable normalBg = chosen
                    ? DanpungIcons.cardSurface(d, DanpungColors.SELECTED, DanpungColors.RULE, 8f, true)
                    : shape(DanpungColors.CLEAR, dp(8));
            tabs[i].setBackground(buttonBackground(normalBg, shape(DanpungColors.CARD_PRESSED, dp(8))));
            tabs[i].setTextColor(buttonText(chosen ? DanpungColors.TEXT : DanpungColors.TEXT_SOFT));
            tabs[i].setPadding(dp(compactLayout ? 4 : 5), dp(2), dp(compactLayout ? 4 : 5), dp(2));
            navText(i, navNotes[i]);
        }
        applyDisplayedResult(tabResultText[index], tabResultFault[index], tabResultComplete[index]);
        if (changed && updateVisible()) update.render();
    }

    /** The update card, and the note under the tab name when a newer version is known. */
    void updateState(String value, int color) {
        updateLine.setText(value);
        updateLine.setTextColor(color == DanpungColors.CRIMSON ? color : DanpungColors.TEXT_SOFT);
        updateLine.setBackground(DanpungIcons.leftAccentSurface(density(), DanpungColors.CARD_SUBTLE, DanpungColors.RULE, color, 7f));
        if (statusValid) navText(ABOUT_TAB, update.note(status.buildLabel()));
    }

    boolean updateVisible() { return shownPage == ABOUT_TAB && shown(); }

    boolean shown() { return visible && alive(); }

    private boolean alive() {
        return !destroyed && !isFinishing();
    }

    private boolean jobActive() {
        return watchingJob || (statusValid && status.jobRunning());
    }

    private static boolean conflictsWithJob(String action) {
        return "start".equals(action) || "stop".equals(action) || "collect".equals(action)
                || "erase-unsaved".equals(action) || action.startsWith("pattern ")
                || action.startsWith("set log ") || "defaults".equals(action)
                || "dev-from-usb".equals(action) || "dev-off".equals(action)
                || action.startsWith("d-set ") || "d-reset".equals(action)
                || action.startsWith("livepatch-safe ") || "livepatch-repair".equals(action);
    }

    private void submitBatch(final List<String> commands, final Bridge.BatchListener listener) {
        // A read-only poll leaves draft controls usable. Preserve an Apply press until its reply.
        if (bridge.busy()) {
            batchAfterRead = new Runnable() {
                @Override public void run() { submitBatch(commands, listener); }
            };
        } else if (!bridge.runBatch(commands, listener)) {
            enable(true);
            showResult(t("설정 명령을 적용할 수 없습니다.", "Could not apply this setting."), true);
        }
    }

    private void call(String action) {
        if (jobActive() && conflictsWithJob(action)) return;
        if ("livepatch-repair".equals(action) || action.startsWith("livepatch-safe ")) clearTransientDiagnostics();
        MAIN.removeCallbacks(retryState);
        retryPending = false;
        boolean read = "job-status".equals(action) || "job-read".equals(action) || "ui-state".equals(action);
        if (!read) enable(false);
        if (!bridge.run(action, finished)) {
            if (!queue.contains(action)) queue.add(action);
        }
    }

    private void mark(String action) {
        if (action.equals(markSending) || marks.containsKey(action)) return;
        sendMark(action, SystemClock.elapsedRealtime());
    }

    private void sendMark(String action, long pressed) {
        if (markBridge.run(action + " " + StatusModel.markAge(SystemClock.elapsedRealtime() - pressed), marked)) {
            markSending = action;
            return;
        }
        marks.put(action, pressed);
        showResult(t("표시 대기 ", "Pending marks · ") + marks.size() + t("건", ""));
    }

    private final Bridge.Listener marked = new Bridge.Listener() {
        @Override public void finished(String action, int exitCode, String output) {
            markSending = null;
            StatusModel result = StatusModel.parse(output);
            showResult(result.actionText(exitCode), exitCode != 0);
            if (marks.isEmpty()) return;
            String oldest = marks.keySet().iterator().next();
            sendMark(oldest, marks.remove(oldest));
        }
    };

    private final Bridge.Listener stopped = new Bridge.Listener() {
        @Override public void finished(String action, int exitCode, String output) {
            showResult(StatusModel.parse(output).actionText(exitCode), exitCode != 0);
            if (alive()) call("ui-state");
        }
    };

    private final Bridge.Listener finished = new Bridge.Listener() {
        @Override public void finished(String action, int exitCode, String output) {
            StatusModel result = StatusModel.parse(output);
            boolean willResetRecord = "ui-state".equals(action) && result.validState(exitCode)
                    && relaunchResetTab && visible && !result.on("recording") && !result.jobRunning();
            int effectiveTab = willResetRecord ? RECORD_TAB : shownPage;
            boolean suppress = willResetRecord ? false : suppressUnreadJobBanner;
            boolean allowUnread = "ui-state".equals(action)
                    && StatusModel.shouldFetchUnreadJob(effectiveTab, result, jobAnswered, suppress);
            String next = StatusModel.followUp(action, exitCode, result, jobAnswered, allowUnread);
            String jobKind = "job-status".equals(action) ? resolveJobKind(result) : "";
            if ("job-read".equals(next) && !"stop".equals(jobKind)) {
                next = statusValid && status.jobRunning() ? "ui-state" : null;
            }
            if (action.startsWith("backup-")) {
                if ((alive() && visible) || (exitCode == 0 && (action.startsWith("backup-restore ") || action.startsWith("backup-undo "))))
                    backups.handle(action, exitCode, output);
            } else handle(action, exitCode, result);
            if (jobActive()) {
                // A pending status read can discover a job after the user presses a button.
                for (int i = queue.size() - 1; i >= 0; i--) {
                    if (conflictsWithJob(queue.get(i))) queue.remove(i);
                }
            }
            if (!alive()) next = null;
            if (batchAfterRead != null) {
                Runnable batch = batchAfterRead;
                batchAfterRead = null;
                if (alive() && statusValid) {
                    if (next != null && !queue.contains(next)) queue.add(next);
                    batch.run();
                    return;
                }
            }
            next = StatusModel.nextCall(queue, next);
            if (next != null) {
                call(next);
            } else {
                if (controlsLocked || !"job-status".equals(action) || !result.jobRunning() || !statusValid) enable(true);
                if ("ui-state".equals(action) || "job-status".equals(action) || "job-read".equals(action)) updateReleaseNotice();
                schedule();
            }
        }
    };

    private void handle(String action, int exitCode, StatusModel result) {
        if (action.startsWith("memory ")) {
            if (statusValid && status.on("dev_mode") && shownPage == DIAG_TAB) {
                String report = exitCode == 0 ? result.get("memory", "") : "";
                memoryResult.setText("memory arm".equals(action) && "idle".equals(report)
                        ? t("측정을 시작하지 못했습니다. 전원과 개발 모드를 확인하세요.",
                            "Could not start. Check power and developer mode.") : LibraryTrial.describe(report));
            }
            return;
        }
        if ("ui-state".equals(action)) {
            MAIN.removeCallbacks(noticeFallback);
            boolean inspect = showConnectionReport && alive() && visible && shownPage == DIAG_TAB;
            showConnectionReport = false;
            statusValid = result.validState(exitCode);
            if (statusValid) {
                String previousChannel = WhatsNew.channel(status);
                status = result;
                if (inspect) {
                    status.setCpWidePanel(wideCarPlayPanel());
                    titledDialog(t("이번 연결의 적용 결과", "Current session features"))
                            .setMessage(SessionReport.describe(status)).setPositiveButton(t("닫기","Close"),null).show();
                }
                if (!previousChannel.equals(WhatsNew.channel(status))) refreshAcknowledgement();
                if (!status.jobRunning()) resetJobPoll();
                render();
                updateJobActions(!controlsLocked);
                if (relaunchResetTab && visible) {
                    relaunchResetTab = false;
                    if (!status.on("recording") && !status.jobRunning()) show(RECORD_TAB);
                }
                if (!status.on("job_unread") || status.jobRunning()) {
                    unreadJob = null;
                    jobAnswered = false;
                    acknowledgeJob.setVisibility(View.GONE);
                }
                if (statusFailureShown) clearResult();
                updateWifiNotice();
                updateReleaseNotice();
                update.daily(status);
            } else {
                dismissWifiNotice();
                stateFailed(result);
            }
        } else if ("job-status".equals(action)) {
            if (exitCode != 0) {
                stateFailed(result);
            } else {
                if (!result.jobRunning()) {
                    resetJobPoll();
                    jobAnswered = true;
                }
                String jobKind = resolveJobKind(result);
                int ownerTab = StatusModel.jobOwnerTab(jobKind);
                if (ownerTab == RECORD_TAB) {
                    boolean needsAck = result.jobEnded() && !"stop".equals(jobKind);
                    unreadJob = needsAck ? result : null;
                    acknowledgeJob.setVisibility(visible && needsAck ? View.VISIBLE : View.GONE);
                }
                boolean fault = "lost".equals(result.get("job", "")) || !"0".equals(result.get("rc", "0"))
                        || result.repairNeedsAttention();
                String text = result.jobText();
                if (watchingJob) {
                    if (text.length() > 0) {
                        showResultForTab(ownerTab, text, fault, !result.jobRunning());
                        if (shownPage != ownerTab) showResultForTab(shownPage, text, fault, !result.jobRunning());
                    } else if (!result.jobRunning() && "stop".equals(jobKind) && !fault) {
                        String stopStart = StatusModel.startText("stop");
                        if (stopStart.equals(tabResultText[ownerTab])) clearResultForTab(ownerTab);
                        if (shownPage != ownerTab && stopStart.equals(tabResultText[shownPage])) {
                            clearResultForTab(shownPage);
                        }
                    }
                    if (!result.jobRunning()) watchingJob = false;
                } else {
                    // Never overwrite Settings/Climate tab banners with an unread RECORD_TAB completion notice.
                    showResultForTab(ownerTab, text, fault, !result.jobRunning());
                }
            }
        } else if ("job-read".equals(action)) {
            if (exitCode == 0) {
                acknowledgeJob.setVisibility(View.GONE);
                unreadJob = null;
            }
            return;
        } else if (action.startsWith("diag ") || "livepatch-status".equals(action)) {
            if (!action.equals(activeDiagAction)) return;
            if ("diag climate".equals(action)) {
                if (exitCode == 0 && !result.get("seat.backend", "").isEmpty()) {
                    displayReport(new SeatDiagnostics(result, statusValid ? status : null));
                } else {
                    setDiagText(t("공조 상태를 확인하지 못했습니다. 공조를 다시 눌러 주세요.",
                            "Seat status unavailable. Tap Climate to retry."));
                }
                return;
            }
            String text = result.text().trim();
            if (exitCode == 0 && "diag conn".equals(action)) {
                displayReport(new ReturnDiagnostics(result, text));
                return;
            }
            if (exitCode == 0 && "diag integrity".equals(action)) {
                IntegrityDiagnostics report = new IntegrityDiagnostics(result, text);
                if (report.readable()) {
                    displayReport(report);
                    return;
                }
                text = IntegrityDiagnostics.describe(result, text);
            }
            if (text.length() == 0) text = t("응답이 없습니다. 항목을 다시 눌러 주세요.", "No response. Tap again.");
            if (exitCode != 0) {
                text = ("diag wifi".equals(action) ? t("동글 정보를 확인하지 못했습니다.", "Could not read adapter details.") : t("진단에 실패했습니다.", "Diagnostics failed."))
                        + "\n" + text;
            }
            setDiagText(text);
        } else if ("started".equals(result.get("job", ""))) {
            resetJobPoll();
            jobAnswered = false;
            watchingJob = true;
            enable(true);
            suppressUnreadJobBanner = false;
            acknowledgeJob.setVisibility(View.GONE);
            String startedText = StatusModel.startText(action);
            showResult(startedText);
            int ownerTab = StatusModel.actionOwnerTab(action);
            if (ownerTab != shownPage) showResultForTab(ownerTab, startedText, false, false);
        } else {
            suppressUnreadJobBanner = true;
            if (exitCode == 0) {
                if ("defaults".equals(action)) {
                    if (cpEditor != null) cpEditor.defaultsApplied();
                    draftDirty = false;
                    ccPreviewDpiOverride = 0;
                    arDraftDirty = false;
                    aaSeatDraftDirty = false;
                } else if (action.startsWith("cc-layout ")) {
                    String sentSpec = action.substring("cc-layout ".length());
                    if (sentSpec.equals(draftLayout.toWireSpec())) {
                        draftDirty = false;
                    }
                } else if (action.startsWith("climate-layout " + editorKey() + " ")) {
                    draftDirty = false;
                } else if (action.startsWith("set aa_dpi ") || action.startsWith("set aa_split_dpi ")) {
                    ccPreviewDpiOverride = 0;
                }
            }
            showResult(result.actionText(exitCode), exitCode != 0);
        }
    }

    private String resolveJobKind(StatusModel result) {
        String kind = result.get("kind", "");
        if (kind.length() > 0 && !"-".equals(kind)) return kind;
        kind = result.get("job_kind", "");
        if (kind.length() > 0 && !"-".equals(kind)) return kind;
        return status.get("job_kind", "");
    }

    private void stateFailed(StatusModel result) {
        resetJobPoll();
        statusValid = false;
        modePill.setVisibility(View.GONE);
        String unavailable = t("설치 정보 미확인", "Installation details unavailable");
        headerBuild.setText(unavailable);
        aboutBuild.setText(unavailable);
        diagnosticBuild.setText(unavailable);
        aboutIdentity.setText("");
        optionLine.setText(unavailable);
        cpModeLine.setText(t("CarPlay 모드 확인 중", "Checking CarPlay mode"));
        stateLine.setText(t("상태를 읽지 못했습니다", "Could not read status"));
        dModuleGroup.setVisibility(View.GONE);
        renderDeveloperMode(false);
        stateLine.setTextColor(DanpungColors.CRIMSON);
        stateLine.setCompoundDrawablesWithIntrinsicBounds(
                DanpungIcons.dot(dp(10), DanpungColors.CRIMSON, false), null, null, null);
        pill(recordPill, t("상태를 읽지 못함", "Status unavailable"), DanpungColors.CRIMSON, false, 10);
        showResult(result.failureText(), true);
        statusFailureShown = true;
    }

    private void showResult(String value) {
        showResultForTab(shownPage, value, false, false);
    }

    private void showResult(String value, boolean fault) {
        showResultForTab(shownPage, value, fault, !fault);
    }

    private void showResultForTab(int tab, String value, boolean fault, boolean complete) {
        if (value == null || value.length() == 0) return;
        int idx = tab >= 0 && tab < tabResultText.length ? tab : shownPage;
        String shown = value.trim();
        tabResultText[idx] = shown;
        tabResultFault[idx] = fault;
        tabResultComplete[idx] = complete;
        if (idx == shownPage) {
            statusFailureShown = false;
            applyDisplayedResult(shown, fault, complete);
        }
    }

    private void applyDisplayedResult(String shown, boolean fault, boolean complete) {
        if (resultOutput == null) return;
        String safe = shown == null ? "" : shown;
        resultOutput.setText(safe);
        boolean caution = safe.startsWith(t("주의", "Warning")) || safe.contains(t("\n주의", "\nWarning"));
        GradientDrawable border = console();
        int edge = fault ? DanpungColors.CRIMSON : caution ? DanpungColors.AMBER
                : complete && !safe.isEmpty() ? DanpungColors.EMERALD : safe.isEmpty() ? DanpungColors.RULE : DanpungColors.MAPLE;
        border.setStroke(dp(1), edge);
        resultScroll.setBackground(border);
        resultOutput.setTextColor(fault ? DanpungColors.CRIMSON
                : caution ? DanpungColors.AMBER : DanpungColors.TEXT_SOFT);
        if (compactLayout) {
            resultScroll.setVisibility(safe.isEmpty() ? View.GONE : View.VISIBLE);
        } else {
            resultScroll.setVisibility(safe.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        }
    }

    private void clearResult() {
        clearResultForTab(shownPage);
    }

    private void clearResultForTab(int tab) {
        int idx = tab >= 0 && tab < tabResultText.length ? tab : shownPage;
        tabResultText[idx] = "";
        tabResultFault[idx] = false;
        tabResultComplete[idx] = false;
        if (idx == shownPage) {
            statusFailureShown = false;
            applyDisplayedResult("", false, false);
        }
    }

    private int recordingColor() {
        String alert = status.get("alert", "");
        if ("low_space".equals(alert) || "restart_limit".equals(alert)) return DanpungColors.CRIMSON;
        if (status.jobRunning()) return DanpungColors.MAPLE;
        if (status.on("recording")) return DanpungColors.EMERALD;
        if (status.on("unsaved") || status.on("paused")) return DanpungColors.AMBER;
        return DanpungColors.TEXT;
    }

    private int climateColor(String key) {
        String state = status.channelState(key);
        if ("active".equals(state) || "ready".equals(state)) return DanpungColors.EMERALD;
        if ("guarded".equals(state) || "preparing".equals(state) || "no_offer".equals(state) || "no_sync".equals(state)) return DanpungColors.AMBER;
        if ("idle".equals(state) || "waiting".equals(state) || "wait_first".equals(state)
                || "declared".equals(state) || "setup_only".equals(state) || "not_ready".equals(state))
            return DanpungColors.SKY;
        return DanpungColors.TEXT_MUTED;
    }

    private int livepatchColor() {
        StatusModel.PatchState state = status.patchState();
        if (state == StatusModel.PatchState.FAULT) return DanpungColors.CRIMSON;
        if (state == StatusModel.PatchState.COMPATIBLE || state == StatusModel.PatchState.SAFE) return DanpungColors.AMBER;
        if (state == StatusModel.PatchState.HEALTHY) return DanpungColors.EMERALD;
        return DanpungColors.TEXT_MUTED;
    }

    private void render() {
        StatusModel confirmed = previewStatus();
        refreshLaneExample(confirmed);
        if (commonExamples != null) commonExamples.update(confirmed);
        int filterSlot = status.number("nav_slot", 0);
        String mode = status.get("nav_filter", "");
        navSelection.setText("damaged".equals(mode) ? t("필터 꺼짐 · 적용본 확인 필요", "Filter off · Check active file")
                : !"on".equals(mode) ? t("길안내 필터 꺼짐", "Guidance filter off")
                : filterSlot == 1 ? t("기본 프리셋 1 · 회전 우선", "Preset 1 · Turn priority")
                : filterSlot == 2 ? t("기본 프리셋 2 · 최소 보정", "Preset 2 · Minimal changes")
                : t("내 프리셋 ", "User preset ") + (filterSlot - 2) + " · r" + status.get("nav_revision", "?"));
        float d = density();
        displayProfile = ClimateLayoutSpec.DisplayProfile.resolve(
                rawPanelWidthPx, rawPanelHeightPx, status.get("onebin_model", ""))
                .withCompactDpi(status.on("dev_mode") && status.on("projection_climate") && status.on("lab_aa240"));
        compactHeroDisplay = displayProfile.compactHero;

        int recColor = recordingColor();
        boolean recGlow = status.on("recording") || status.jobRunning();
        stateLine.setText(status.recordingLine());
        stateLine.setTextColor(recColor);
        stateLine.setCompoundDrawablesWithIntrinsicBounds(
                DanpungIcons.dot(dp(10), recColor, recGlow), null, null, null);
        laneLine.setText(status.laneMetric());
        boolean hasUnsaved = status.on("unsaved");
        int errors = status.number("incidents", 0);
        boolean pending = hasUnsaved && errors > 0 && errors <= StatusModel.SLOTS;
        incidentNotice.setVisibility(pending ? View.VISIBLE : View.GONE);
        if (pending) incidentNotice.setText(status.incidentNotice());
        unsavedLine.setText(status.unsavedLabel());
        unsavedLine.setTextColor(hasUnsaved ? DanpungColors.AMBER : DanpungColors.TEXT_SOFT);
        if (unsavedTile != null) {
            unsavedTile.setBackground(DanpungIcons.leftAccentSurface(d,
                    DanpungColors.CARD_SUBTLE, DanpungColors.RULE,
                    hasUnsaved ? DanpungColors.AMBER : DanpungColors.RULE, 7f));
        }
        int free = status.number("free_mib", -1);
        boolean lowSpace = free >= 0 && free < 64;
        spaceLine.setText(free < 0 ? t("확인 중", "Checking") : free + " MiB");
        spaceLine.setTextColor(lowSpace ? DanpungColors.CRIMSON : DanpungColors.TEXT_SOFT);
        if (spaceTile != null) {
            spaceTile.setBackground(DanpungIcons.leftAccentSurface(d,
                    DanpungColors.CARD_SUBTLE, DanpungColors.RULE,
                    lowSpace ? DanpungColors.CRIMSON : DanpungColors.EMERALD, 7f));
        }
        if (spaceBarFill != null && spaceBarRest != null && spaceBarTrack != null) {
            float ratio = free < 0 ? 0.04f : Math.max(0.04f, Math.min(1f, free / 512f));
            int barColor = free < 0 ? DanpungColors.RULE
                    : lowSpace ? DanpungColors.CRIMSON
                    : free < 128 ? DanpungColors.AMBER : DanpungColors.EMERALD;
            spaceBarFill.setBackground(shape(barColor, dp(2)));
            ((LinearLayout.LayoutParams) spaceBarFill.getLayoutParams()).weight = ratio;
            ((LinearLayout.LayoutParams) spaceBarRest.getLayoutParams()).weight = Math.max(0f, 1f - ratio);
            spaceBarTrack.requestLayout();
        }
        boolean collecting = hasUnsaved || status.on("recording");
        boolean savePrimary = hasUnsaved && !status.on("recording");
        stylePrimaryAction(recordStart, !collecting);
        stylePrimaryAction(recordSave, savePrimary);
        recordSave.setCompoundDrawablesWithIntrinsicBounds(
                DanpungIcons.icon(DanpungIcons.ICON_USB, dp(14), savePrimary ? 0xffffffff : DanpungColors.TEXT_SOFT),
                null, null, null);

        savedArDistM = StatusModel.clampMeter(status.number("ar_dist_m", 350));
        savedArLowKmh = StatusModel.clampKmh(status.number("ar_low_kmh", 30));
        savedArLowM = StatusModel.clampMeter(status.number("ar_low_m", 300));
        savedArHighKmh = StatusModel.clampKmh(status.number("ar_high_kmh", 80));
        savedArHighM = StatusModel.clampMeter(status.number("ar_high_m", 1000));
        if (!arDraftInit || !arDraftDirty) {
            draftArDistM = savedArDistM;
            draftArLowKmh = savedArLowKmh;
            draftArLowM = savedArLowM;
            draftArHighKmh = savedArHighKmh;
            draftArHighM = savedArHighM;
            arDraftInit = true;
            arDraftDirty = false;
        } else {
            arDraftDirty = arChangedCount() > 0;
        }
        renderArDraft();

        if (roundExampleLine != null) {
            boolean rounded = status.on("dist_round");
            roundExampleLine.setText(rounded ? t("예: 1.2 km → 400 m → 90 m", "1.2 km → 400 m → 90 m") : t("예: 1,240 m / 385 m 정밀 표시", "Precise distances, e.g. 1,240 m / 385 m"));
            roundExampleLine.setTextColor(rounded ? DanpungColors.TEXT : DanpungColors.TEXT_SOFT);
            roundExampleLine.setBackground(DanpungIcons.leftAccentSurface(d,
                    DanpungColors.CARD_SUBTLE, DanpungColors.RULE,
                    rounded ? DanpungColors.EMERALD : DanpungColors.SKY, 7f));
        }

        savedAaSeatC = StatusModel.clampSeatC(status.number("aa_seat_c", 18));
        if (!aaSeatDraftInit || !aaSeatDraftDirty) {
            draftAaSeatC = savedAaSeatC;
            aaSeatDraftInit = true;
            aaSeatDraftDirty = false;
        } else {
            aaSeatDraftDirty = (draftAaSeatC != savedAaSeatC);
        }

        boolean dev = status.on("dev_mode");
        if (shownPage == DIAG_TAB) renderDModules();
        headerBuild.setText(status.buildLabel());
        pill(recordPill, status.recordingBadge(), recColor, recGlow, 10);
        modePill.setText(status.modeLabel());
        modePill.setTextColor(dev ? DanpungColors.AMBER : DanpungColors.TEXT_MUTED);
        GradientDrawable modeBg = shape(dev ? DanpungColors.DIRTY_BG : DanpungColors.CARD_SUBTLE, dp(5));
        modeBg.setStroke(dp(1), dev ? DanpungColors.DIRTY_BORDER : DanpungColors.RULE);
        modePill.setBackground(modeBg);
        modePill.setVisibility(View.VISIBLE);

        int lpColor = livepatchColor();
        livepatchLine.setText(status.livepatchSummary());
        livepatchLine.setTextColor(lpColor);
        int mountColor = status.groupApplied(false) ? DanpungColors.EMERALD : lpColor;
        int farmColor = status.groupApplied(true) ? DanpungColors.SKY : lpColor;
        lpMountVal.setText(status.mountMetric());
        lpFarmVal.setText(status.farmMetric());
        lpMountVal.setTextColor(mountColor);
        lpFarmVal.setTextColor(farmColor);
        lpMountTile.setBackground(DanpungIcons.leftAccentSurface(d,
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, mountColor, 7f));
        lpFarmTile.setBackground(DanpungIcons.leftAccentSurface(d,
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, farmColor, 7f));
        livepatchSafeButton.setText(status.livepatchSafe() ? t("안전 모드 해제 (단풍 복귀)", "Leave Safe mode") : t("안전 모드 전환 (순정 부팅)", "Safe mode (stock boot)"));
        String installation = status.modeLine();
        aboutBuild.setText(installation);
        aboutIdentity.setText(status.buildDetails());
        diagnosticBuild.setText(installation + t("  ·  상세 보기", "  ·  View details"));
        optionLine.setText(installation + t("  ·  구간 ", "  ·  Segment ") + status.number("segments", 0));
        renderDeveloperMode(dev);
        renderToggles();
        status.setCpWidePanel(wideCarPlayPanel());
        updateCpEditor(!controlsLocked);
        int cpClimateClr = climateColor("cp_climate_state");
        int cpThemeClr = climateColor("cp_theme_state");
        cpModeLine.setText(status.cpModeLine());
        cpClimateLine.setText(status.cpClimateStateLine());
        cpThemeLine.setText(status.cpThemeStateLine());
        if (cpAppearanceLine != null) cpAppearanceLine.setText(status.cpAppearanceStateLine());
        cpClimateLine.setTextColor(cpClimateClr);
        cpThemeLine.setTextColor(cpThemeClr);
        cpClimateLine.setBackground(DanpungIcons.leftAccentSurface(d,
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, cpClimateClr, 7f));
        cpThemeLine.setBackground(DanpungIcons.leftAccentSurface(d,
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, cpThemeClr, 7f));
        vehicleDemo.setVisibility(status.cpWideAvailable() ? View.VISIBLE : View.GONE);
        cpThemeRetry.setVisibility(status.cpWideAvailable() && status.on("projection_climate") && "guarded".equals(status.get("cp_theme_state", ""))
                ? View.VISIBLE : View.GONE);
        renderCpExtraSettings(d);
        int aaClimateClr = climateColor("aa_climate_state");
        aaClimateLine.setText(status.aaClimateStateLine());
        aaClimateLine.setTextColor(aaClimateClr);
        aaClimateLine.setBackground(DanpungIcons.leftAccentSurface(d,
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, aaClimateClr, 7f));
        aaDpiLine.setText(status.aaDpiLine());
        updateAaDpiReadout(status.aaDpi());
        aaBufferLine.setText(status.aaBufferLine());
        renderAaSeatDraft();
        String appliedLayout = selectedCcLayout();
        boolean appliedChanged = !appliedLayout.equals(lastAppliedCcLayout);
        lastAppliedCcLayout = appliedLayout;
        if (!draftDirty) {
            draftLayout = ClimateLayoutSpec.parseOrDefault(appliedLayout).forEditor();
        } else if (appliedChanged) {
            updateDraftDirty();
        }
        renderClimateLayoutEditor();
        navText(RECORD_TAB, status.recordingBadge());
        refreshCommonTabNote();
        navText(CARPLAY_TAB, status.cpConnectionNote());
        refreshAutoTabNote();
        navText(DIAG_TAB, status.livepatchNavNote());
        navText(MANAGE_TAB, t("상시 기록 ", "Always record ") + onOff(status.on("log")));
        update.render();
        if (status.on("dev_mode")) {
            renderLabSummary(status);
            if (labReady()) experiment("inspect");
        }
    }

    private void renderDeveloperMode(boolean dev) {
        resumeControl.setVisibility(dev ? View.VISIBLE : View.GONE);
        for (View view : cpDeveloperViews) view.setVisibility(dev ? View.VISIBLE : View.GONE);
        String probe = dev ? status.cpProbeSummary() : "";
        cpProbeLine.setText(probe);
        cpProbeCard.setVisibility(probe.isEmpty() ? View.GONE : View.VISIBLE);
        if (lightTestControls != null) lightTestControls.setVisibility(dev ? View.VISIBLE : View.GONE);
        devEnable.setVisibility(statusValid && !dev ? View.VISIBLE : View.GONE);
        releaseSwitch.setVisibility(dev ? View.VISIBLE : View.GONE);
        tabs[SCENARIO_TAB].setVisibility(dev ? View.VISIBLE : View.GONE);
        showLabEv(dev && statusValid && "1".equals(status.get("ev_module", "")));
        if (!dev) resetLab();
        if (!dev && shownPage == SCENARIO_TAB) show(RECORD_TAB);
        memoryGroup.setVisibility(dev ? View.VISIBLE : View.GONE);
        if (!dev) memoryResult.setText(LibraryTrial.hint());
        patternGroup.setVisibility(dev && status.on("pattern_tools") ? View.VISIBLE : View.GONE);
    }

    private void resetJobPoll() {
        MAIN.removeCallbacks(poll);
        polling = false;
        jobPollStep = 0;
    }

    private void schedule() {
        if (visible && !statusValid && !retryPending && !bridge.busy() && queue.isEmpty()) {
            retryPending = true;
            MAIN.postDelayed(retryState, 1000L);
        }
        if (visible && statusValid && jobActive() && !polling) {
            polling = true;
            MAIN.postDelayed(poll, JOB_POLL_MS[jobPollStep]);
            if (jobPollStep < JOB_POLL_MS.length - 1) jobPollStep++;
        }
    }

    private void enable(boolean on) {
        controlsLocked = !on;
        for (View view : actions) {
            if (!jobActions.contains(view)) view.setEnabled(on && (statusValid || !needStatus.contains(view)));
        }
        updateJobActions(on);
        applyArDraftEnabled(on);
        applyAaSeatDraftEnabled(on);
        updateCpEditor(on);
        applyClimateLayoutEnabled(on);
        renderToggles();
    }

    private void updateJobActions(boolean on) {
        boolean job = jobActive();
        boolean available = on && !job;
        for (View view : jobActions) {
            boolean enabled = available && (statusValid || !needStatus.contains(view));
            if (view == recordErase || view == manageErase) enabled &= status.canEraseUnsaved();
            view.setEnabled(enabled);
        }
    }
}
