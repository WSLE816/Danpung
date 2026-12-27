// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/** Separate draft view and root command queue. Only DCore enumerates USB or changes active policy. */
final class RouteEditor {
    private final MainActivity app;
    private final Bridge bridge;
    private AlertDialog dialog;
    private ScrollView scroll;
    private Runnable repaint;

    // Rebuild a local view only. In-flight USB and controller requests keep
    // their original serial and will render the reply with the new palette.
    void redraw() {
        if (!showing() || repaint == null) return;
        int top = scroll == null ? 0 : scroll.getScrollY();
        repaint.run();
        MainActivity.restoreScroll(scroll, top);
    }
    private RoutePreset.Catalog catalog;
    private boolean estimate;
    private int serial;
    private final Runnable home = new Runnable() {
        @Override public void run() { menu(""); }
    };

    RouteEditor(MainActivity app, Bridge bridge) {
        this.app = app;
        this.bridge = bridge;
    }

    boolean showing() { return dialog != null && dialog.isShowing(); }

    void close() {
        serial++;
        if (dialog != null) dialog.dismiss();
        dialog = null;
        scroll = null;
        repaint = null;
    }

    private LinearLayout body() {
        LinearLayout view = new LinearLayout(app);
        view.setOrientation(LinearLayout.VERTICAL);
        view.setBackgroundColor(DanpungColors.PANE);
        int pad = app.dp(12);
        view.setPadding(pad, pad, pad, pad);
        return view;
    }

    private TextView label(LinearLayout box, String value, boolean heading) {
        TextView text = app.text(value, heading ? 15 : 13);
        text.setTextColor(heading ? DanpungColors.AMBER : DanpungColors.TEXT_SOFT);
        if (heading) text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setPadding(0, app.dp(7), 0, app.dp(5));
        box.addView(text);
        return text;
    }

    private Button button(String name, final Runnable work) {
        return app.plainButton(name, new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!bridge.busy() && app.routeReady()) work.run();
            }
        });
    }

    private void buttons(LinearLayout box, Button... entries) {
        List<Button> list = new ArrayList<Button>();
        for (Button b : entries) list.add(b);
        box.addView(app.adaptiveButtons(list, 2, 42));
    }

    private void show(String title, LinearLayout box) {
        close();
        scroll = new ScrollView(app);
        scroll.addView(box);
        dialog = app.titledDialog(title).setView(scroll)
                .setNegativeButton(t("닫기", "Close"), null).show();
        dialog.setCanceledOnTouchOutside(false);
    }

    private void error(String code) {
        String message;
        if ("park".equals(code)) message = app.previewStatus().parkRefusal(
                t("P단과 차속 0을 확인한 뒤 다시 시도하세요.", "Park the vehicle and try again at zero speed."));
        else if ("usb".equals(code)) message = t("USB 하나를 연결하고 DANPUNG/FILTERS 폴더를 확인하세요.", "Connect one USB drive and check DANPUNG/FILTERS.");
        else if ("changed".equals(code)) message = t("파일이나 USB가 변경됐습니다. 목록에서 다시 선택하세요.", "The file or drive changed. Select it again.");
        else if ("duplicate_name".equals(code)) message = t("같은 이름이 있습니다. 다른 이름으로 저장하세요.", "This name is in use. Choose another name.");
        else if ("full".equals(code)) message = t("사용자 프리셋은 24개까지 저장할 수 있습니다.", "You can save up to 24 user presets.");
        else if ("export".equals(code)) message = t("USB 쓰기 권한과 남은 공간을 확인하세요.", "Check the drive’s write permission and available space.");
        else message = t("처리하지 못했습니다. 상태를 다시 확인하세요.", "Could not complete this action. Check the current status.");
        LinearLayout box = body();
        label(box, message, false);
        if (code.matches("[a-z0-9._]{1,48}")) label(box, code, false);
        buttons(box, button(t("목록 새로고침", "Refresh"), new Runnable() {
            @Override public void run() { open(estimate); }
        }));
        show(t("길안내 필터", "Guidance filters"), box);
    }

    private interface Reply { void received(String output); }

    private void request(String command, final Reply reply) {
        if (!app.routeReady() || bridge.busy()) return;
        LinearLayout box = body();
        label(box, t("저장 상태와 차량 정보를 확인하고 있습니다.", "Checking stored data and vehicle status."), false);
        show(t("길안내 필터", "Guidance filters"), box);
        final int request = serial;
        if (!bridge.run(command, new Bridge.Listener() {
            @Override public void finished(String action, int code, String output) {
                if (request != serial || !showing() || !app.routeReady()) {
                    if (request == serial) close();
                    app.refreshRoute();
                    return;
                }
                if (code != 0 || !RoutePreset.complete(output)) {
                    error(output.startsWith("naverr=") ? output.substring(7).trim() : "response");
                    return;
                }
                try { reply.received(output); }
                catch (IllegalArgumentException invalid) { error("response"); }
            }
        })) error("busy");
    }

    void open(boolean laneEstimate) {
        estimate = laneEstimate;
        reload("");
    }

    private void reload(final String note) {
        request("nav-list", new Reply() {
            @Override public void received(String output) {
                catalog = RoutePreset.catalog(output, false);
                menu(note);
            }
        });
    }

    private void update(final String command, final String done) {
        request(command, new Reply() {
            @Override public void received(String output) {
                String result = done;
                if (command.startsWith("nav-export ")) {
                    String name = output.split("\n")[1];
                    if (!name.matches("exported route-[0-9]{2}-[0-9]{2}\\.toml")) throw new IllegalArgumentException();
                    result += "\nDANPUNG/FILTERS/" + name.substring(9);
                }
                app.refreshRoute();
                reload(result);
            }
        });
    }

    private void menu(final String notice) {
        LinearLayout box = body();
        if (notice.length() > 0) label(box, notice, true);
        String current = catalog.active == null ? t("끔", "Off") : catalog.active.title();
        label(box, t("적용 중 · ", "Active · ") + current, true);
        if (catalog.damaged) label(box, t("적용본이 손상되어 보정을 중단했습니다. 다시 선택하세요.",
                "The active file is damaged. Select a preset to resume filtering."), false);
        label(box, t("프리셋을 눌러 예시를 비교하세요. 적용을 누르기 전까지 현재 안내가 유지됩니다.",
                "Select a preset to preview it. Your current guidance stays active until you tap Apply."), false);
        buttons(box, button(t("필터 끄기", "Turn off"), new Runnable() {
            @Override public void run() { update("nav-off", t("기본 안내로 전환했습니다.", "Original guidance restored.")); }
        }), button(t("USB에서 가져오기", "Import from USB"), new Runnable() {
            @Override public void run() { scan(null); }
        }));
        label(box, t("기본 프리셋", "Built-in presets"), true);
        for (final RoutePreset p : catalog.saved) if (p.id == 1 || p.id == 2) {
            boolean active = catalog.active != null && catalog.active.id == p.id && catalog.active.digest.equals(p.digest);
            LinearLayout card = new LinearLayout(app);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(app.dp(9), app.dp(5), app.dp(6), app.dp(2));
            card.setBackground(DanpungIcons.leftAccentSurface(app.dp(100) / 100f,
                    active ? DanpungColors.SKY_BG : DanpungColors.CARD_SUBTLE, DanpungColors.RULE,
                    active ? DanpungColors.SKY : DanpungColors.TEXT_MUTED, 8));
            Button open = button(p.title(), new Runnable() { @Override public void run() { detail(p); } });
            open.setTypeface(Typeface.DEFAULT_BOLD);
            if (active) open.setTextColor(DanpungColors.LINK);
            open.setMinHeight(app.dp(42));
            open.setMinimumHeight(app.dp(42));
            card.addView(open, new LinearLayout.LayoutParams(-1, -2));
            label(card, p.id == 1 ? t("2.5초 확인  ·  회전 통과 전까지 최대 10분  ·  다음 갈림길은 비스듬히",
                    "2.5 s check  ·  Hold up to 10 min before the turn  ·  Diagonal for the next fork")
                    : t("기본값  ·  1.5초 확인  ·  이동 중 최대 30초  ·  갈림길은 두 갈래",
                    "Default  ·  1.5 s check  ·  Up to 30 s in motion  ·  Split arrows"), false);
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
            layout.setMargins(0, 0, 0, app.dp(6));
            box.addView(card, layout);
        }
        label(box, t("AA나 지도 앱이 업데이트되면 필터를 꺼서 비교할 수 있습니다. 터널 보정은 공통 설정에서 선택하세요.",
                "After an AA or map update, turn off the filter to compare. Tunnel guidance is in General."), false);
        label(box, t("내 프리셋", "My presets"), true);
        box.addView(button(t("새 프리셋 작성", "Create preset"), new Runnable() {
            @Override public void run() { startEdit(RoutePreset.blank()); }
        }));
        for (final RoutePreset p : catalog.saved) if (p.id > 2) {
            boolean active = catalog.active != null && p.id == catalog.active.id;
            String flag = !active ? "" : p.digest.equals(catalog.active.digest) ? t(" · 적용 중", " · Active")
                    : t(" · 저장본 변경", " · Edited");
            box.addView(button(p.title() + "  r" + p.revision + flag, new Runnable() {
                @Override public void run() { detail(p); }
            }));
        }
        for (String problem : catalog.errors) label(box, problem, false);
        label(box, t("USB 경로  DANPUNG/FILTERS/*.toml   ·   UTF-8, 최대 8 KiB",
                "USB folder  DANPUNG/FILTERS/*.toml   ·   UTF-8, up to 8 KiB"), false);
        show(t("AA 길안내 필터", "AA guidance filters"), box);
        repaint = new Runnable() { @Override public void run() { menu(notice); } };
    }

    private void preview(LinearLayout box, RoutePreset p) {
        label(box, t("현재 적용본과의 차이", "Changes from active guidance"), true);
        label(box, p.changes(catalog.active, estimate), false);
        label(box, "TOML", true);
        TextView toml = label(box, p.toml(), false);
        toml.setTextIsSelectable(true);
    }

    private void detail(final RoutePreset p) { detail(p, 0, false); }

    private void detail(final RoutePreset p, int scene, boolean expanded) {
        LinearLayout box = body();
        final boolean builtIn = !p.usb && (p.id == 1 || p.id == 2);
        final GuidanceExamples examples = new GuidanceExamples(app, p, 138);
        examples.select(scene);
        box.addView(examples);
        final LinearLayout rules = new LinearLayout(app);
        if (!builtIn) preview(box, p);
        buttons(box, button(t("적용", "Apply"), new Runnable() {
            @Override public void run() { update("nav-set " + p.ref(), t("적용했습니다.", "Applied.")); }
        }), button(t("USB로 내보내기", "Export to USB"), new Runnable() {
            @Override public void run() { scan(p); }
        }));
        buttons(box, button(t("복제", "Duplicate"), new Runnable() {
            @Override public void run() { startEdit(p.copy(true)); }
        }), button(t("목록", "Back to list"), home));
        if (p.id > 2) buttons(box, button(t("편집", "Edit"), new Runnable() {
            @Override public void run() { startEdit(p.copy(false)); }
        }), button(t("삭제", "Delete"), new Runnable() {
            @Override public void run() { confirmDelete(p); }
        }));
        if (builtIn) {
            rules.setOrientation(LinearLayout.VERTICAL);
            preview(rules, p);
            rules.setVisibility(View.GONE);
            final Button more = app.plainButton(t("세부 규칙과 TOML 보기", "View rules and TOML"), null);
            more.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    boolean expand = rules.getVisibility() == View.GONE;
                    rules.setVisibility(expand ? View.VISIBLE : View.GONE);
                    more.setText(expand ? t("세부 규칙 접기", "Hide rules") : t("세부 규칙과 TOML 보기", "View rules and TOML"));
                }
            });
            box.addView(more);
            box.addView(rules);
            if (expanded) more.performClick();
        }
        show(p.title(), box);
        repaint = new Runnable() { @Override public void run() {
            detail(p, examples.selected(), builtIn && rules.getVisibility() == View.VISIBLE);
        } };
    }

    private void confirmDelete(final RoutePreset p) {
        final boolean active = catalog.active != null && catalog.active.id == p.id;
        LinearLayout box = body();
        label(box, active ? t("이 프리셋을 삭제하면 필터도 꺼집니다.", "Deleting this preset will also turn off filtering.")
                : t("저장한 프리셋을 삭제할까요?", "Delete the saved preset?"), false);
        buttons(box, button(t("취소", "Cancel"), home), button(t("삭제", "Delete"), new Runnable() {
            @Override public void run() {
                update("nav-delete " + p.ref() + " " + (active ? catalog.active.digest : "0"), t("삭제했습니다.", "Deleted."));
            }
        }));
        show(p.title(), box);
        repaint = new Runnable() { @Override public void run() { confirmDelete(p); } };
    }

    private void scan(final RoutePreset export) {
        request("nav-scan", new Reply() {
            @Override public void received(String output) {
                final RoutePreset.Catalog source = RoutePreset.catalog(output, true);
                LinearLayout box = body();
                label(box, "DANPUNG/FILTERS", true);
                if (export != null) {
                    label(box, export.title() + t("을 새 TOML 파일로 저장합니다.", " will be saved as a new TOML file."), false);
                    box.addView(button(t("새 파일로 내보내기", "Export as new file"), new Runnable() {
                        @Override public void run() {
                            update("nav-export " + export.ref() + " " + source.device, t("내보냈습니다.", "Exported."));
                        }
                    }));
                } else {
                    for (final RoutePreset p : source.saved) box.addView(button("#" + p.id + "   " + p.name, new Runnable() {
                        @Override public void run() { edit(p); }
                    }));
                    for (String issue : source.errors) label(box, t("읽기 실패 · ", "Invalid file · ") + issue, false);
                    if (source.saved.isEmpty()) label(box, t("가져올 TOML 파일이 없습니다.", "No valid TOML files found."), false);
                }
                box.addView(button(t("목록", "Back to list"), home));
                show(export == null ? t("USB에서 가져오기", "Import from USB") : t("USB로 내보내기", "Export to USB"), box);
            }
        });
    }

    private void startEdit(final RoutePreset p) {
        request("nav-edit", new Reply() {
            @Override public void received(String output) { edit(p); }
        });
    }

    private EditText field(String value, String hint, boolean number) {
        EditText edit = new EditText(app);
        edit.setSingleLine(true);
        edit.setContentDescription(hint);
        edit.setTextColor(DanpungColors.TEXT);
        edit.setTextSize(15);
        if (number) edit.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED);
        edit.setText(value);
        return edit;
    }

    private void edit(final RoutePreset p) { edit(p, null, null, ""); }

    private void edit(final RoutePreset p, String title, String[] draft, String error) {
        LinearLayout box = body();
        label(box, t("표시 이름 · 최대 40자", "Display name · Up to 40 characters"), true);
        final EditText name = field(title == null ? p.name : title, t("이름", "Name"), false);
        box.addView(name);
        final EditText[] entries = new EditText[p.values.length];
        final String[] labels = RoutePreset.labels();
        if (!p.usb) {
            for (int index = 0; index < entries.length; ++index) {
                final int k = index;
                boolean choice = RoutePreset.MODES[k] != null;
                LinearLayout row = new LinearLayout(app);
                row.setBaselineAligned(false);
                row.setGravity(Gravity.CENTER_VERTICAL);
                String label = labels[k] + (choice ? "" : "  " + RoutePreset.MIN[k] + "…" + RoutePreset.MAX[k]);
                row.addView(app.text(label, 13), new LinearLayout.LayoutParams(0, -2, 3f));
                View input;
                if (choice) {
                    input = app.plainButton(p.display(k), new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            p.values[k] = (p.values[k] + 1) % RoutePreset.MODES[k].length;
                            ((Button)v).setText(p.display(k));
                        }
                    });
                    input.setContentDescription(labels[k]);
                } else {
                    entries[k] = field(draft == null ? Integer.toString(p.values[k]) : draft[k], labels[k], true);
                    input = entries[k];
                }
                row.addView(input, new LinearLayout.LayoutParams(0, -2, 2f));
                box.addView(row);
            }
        } else {
            label(box, t("가져온 설정은 저장 후 편집할 수 있습니다.", "You can edit the imported settings after saving."), false);
        }
        final TextView warning = label(box, error, false);
        warning.setTextColor(DanpungColors.AMBER);
        buttons(box, button(t("취소", "Cancel"), home), button(t("검사 및 미리보기", "Validate and preview"), new Runnable() {
            @Override public void run() {
                p.name = name.getText().toString();
                for (int k = 0; k < entries.length; ++k) if (entries[k] != null) {
                    try { p.values[k] = Integer.parseInt(entries[k].getText().toString()); }
                    catch (NumberFormatException bad) { p.values[k] = Integer.MIN_VALUE; }
                }
                int bad = p.problem();
                if (bad == -2) warning.setText(t("이름은 앞뒤 공백 없이 1~40자로 입력하세요.", "Enter a name of 1–40 characters with no surrounding spaces."));
                else if (bad >= 0) {
                    String extra = bad == 6 ? t("짝 확인 시간 이상", "Must cover the pairing window")
                            : bad == 8 ? t("시간 제한 모드는 60초 이하", "Timed mode allows up to 60 s")
                            : RoutePreset.MIN[bad] + "…" + RoutePreset.MAX[bad];
                    warning.setText(labels[bad] + " · " + extra);
                } else review(p);
            }
        }));
        show(p.usb ? t("가져올 이름", "Import name") : t("프리셋 편집", "Edit preset"), box);
        repaint = new Runnable() { @Override public void run() {
            // Preserve partial input (empty, minus sign, etc.) without parsing,
            // committing, or rechecking USB permissions on a theme change.
            String[] raw = new String[entries.length];
            for (int i = 0; i < entries.length; ++i)
                if (entries[i] != null) raw[i] = entries[i].getText().toString();
            edit(p, name.getText().toString(), raw, warning.getText().toString());
        } };
    }

    private void review(final RoutePreset p) { review(p, 0); }

    private void review(final RoutePreset p, int scene) {
        LinearLayout box = body();
        final GuidanceExamples examples = new GuidanceExamples(app, p, 138);
        examples.select(scene);
        box.addView(examples);
        preview(box, p);
        final RoutePreset same = catalog.named(p.name);
        final boolean conflict = same != null && (p.usb || p.id != same.id);
        label(box, t("저장해도 적용 중인 안내는 바뀌지 않습니다. 목록에서 적용할 수 있습니다.",
                "Saving keeps your active guidance unchanged. Apply the saved preset from the list."), true);
        if (conflict) label(box, t("같은 이름이 있습니다. 기본 프리셋은 덮어쓸 수 없습니다.",
                "This name is in use. Built-in presets are read-only."), false);
        if (!conflict || same.id > 2) box.addView(button(conflict ? t("기존 저장본 덮어쓰기", "Replace saved preset")
                : t("저장", "Save"), new Runnable() {
            @Override public void run() {
                String target = conflict ? same.ref() : p.usb ? "0 0" : p.ref();
                String fields = target + " " + RoutePreset.encode(p.name);
                String action = p.usb ? "nav-import " + p.ref() + " " + fields : "nav-save " + fields + " " + p.vector();
                update(action, t("저장했습니다. 적용하려면 목록에서 선택하세요.", "Saved. Select the preset to apply it."));
            }
        }));
        buttons(box, button(conflict ? t("이름 변경", "Rename") : t("수정", "Revise"), new Runnable() {
            @Override public void run() { edit(p); }
        }), button(t("취소", "Cancel"), home));
        show(p.name, box);
        repaint = new Runnable() { @Override public void run() { review(p, examples.selected()); } };
    }
}
