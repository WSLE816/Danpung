package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/** The phone places the chosen CAF elements. The preview lists their effective groups. */
final class CarPlayClimateEditor {
    private final MainActivity host;
    private final LinearLayout panel;
    private final Button open;
    private final Button[] choices = new Button[CpClimateLayout.LABELS.length];
    private final List<Button> presets = new ArrayList<Button>();
    private final LinearLayout[] previewCards = new LinearLayout[4];
    private final TextView[] previewLabels = new TextView[4];
    private final String[] GROUPS = {t("공통 공조", "Climate"), t("운전석", "Driver"), t("동승석", "Passenger"), t("뒷좌석", "Rear")};
    private final String[] NAMES = {t("표준 기본", "Standard"), t("★ 한국형 추천", "★ Recommended"), t("전체 기능", "All controls")};
    private final String[] HINTS = {t("17개 · 기본 공조", "17 · Basic controls"), t("20개 · 구역 전원 제외", "20 · No zone power"), t("22개 · 전체 선택", "22 · All selected")};
    private static final int[] MASKS = {CpClimateLayout.DEFAULT, CpClimateLayout.RECOMMENDED, CpClimateLayout.FULL};
    private final TextView empty, state;
    private final Button clear;
    private final UserPresetSlots slots;
    private StatusModel status = StatusModel.parse("");
    private final Button apply, reload;
    private int saved = CpClimateLayout.DEFAULT, draft = saved, detected = -1;
    private boolean dirty, ready;
    private final Button suggest;
    private final TextView threshold;

    CarPlayClimateEditor(final MainActivity host, LinearLayout page, boolean compact) {
        this.host = host;
        open = host.plainButton(t("CarPlay 공조 요소 편집", "Edit CarPlay controls"), new View.OnClickListener() {
            public void onClick(View v) { expand(); }
        });
        page.addView(open, host.weighted(48, true));
        panel = new LinearLayout(host);
        panel.setOrientation(LinearLayout.VERTICAL);
        host.editorPanel(page, panel);
        panel.setVisibility(View.GONE);

        LinearLayout presetsCard = host.editorCard();
        panel.addView(presetsCard);
        host.note(presetsCard, t("표시할 공조 기능을 선택하세요. 위치는 iPhone이 정하며, 미탐지 항목도 선택할 수 있고 정상 작동이 확인되면 탐지됨으로 기록됩니다.", "Select climate controls. The iPhone sets their positions. You can select unverified controls. They are marked as detected once they work."));
        state = host.text("", compact ? 13 : 14);
        presetsCard.addView(state);
        threshold = host.text("", 12);
        presetsCard.addView(threshold);
        host.note(presetsCard, t("스마트 시트는 열선과 통풍을, 스마트 핸들은 핸들 열선과 MAX A/C를 한 칸으로 묶습니다. 스마트와 고정 중 나중에 선택한 쪽으로 교체됩니다.",
                "Smart seats combine heat and ventilation. Smart wheel combines wheel heat and MAX A/C. Choosing a fixed or smart option replaces the other in your draft."));
        suggest = host.plainButton(t("내 차량에 맞게 구성", "Match my car"), new View.OnClickListener() {
            public void onClick(View v) {
                if (!ready) return;
                host.titledDialog(t("확인된 장비로 초안 만들기", "Draft from confirmed equipment"))
                        .setItems(MainActivity.climateDraftNames(), new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface dialog, int style) {
                                if (ready) change(CpClimateLayout.suggested(style, detected));
                            }
                        }).setNegativeButton(t("취소", "Cancel"), null).show();
            }
        });
        presetsCard.addView(suggest, host.weighted(48, true));
        host.subHeading(presetsCard, t("추천 프리셋", "Presets"));
        for (int i = 0; i < MASKS.length; i++) presets.add(preset(NAMES[i], MASKS[i]));
        presetsCard.addView(host.adaptiveButtons(presets, host.presetColumns(), 48));
        slots = new UserPresetSlots(host, presetsCard, true, new UserPresetSlots.Draft() {
            public String value() { return CpClimateLayout.wire(draft); }
            public void load(String value) { change(CpClimateLayout.parse(value)); }
            public String summary(String value) {
                int mask = CpClimateLayout.parse(value);
                for (int i = 0; i < MASKS.length; i++) if (mask == MASKS[i]) return NAMES[i] + " · " + Integer.bitCount(mask) + t("개", " items");
                return Integer.bitCount(mask) + t("개 선택", " selected");
            }
        });

        LinearLayout groupsCard = host.editorCard();
        host.editorPanel(panel, groupsCard);
        for (int group = 0; group < GROUPS.length; group++) {
            host.subHeading(groupsCard, GROUPS[group]);
            List<Button> options = new ArrayList<Button>();
            for (int i = 0; i < choices.length; i++) {
                if (CpClimateLayout.group(i) != group) continue;
                final int bit = 1 << i;
                choices[i] = host.plainButton("", new View.OnClickListener() {
                    public void onClick(View v) { if (ready) change(CpClimateLayout.toggle(draft, bit)); }
                });
                options.add(choices[i]);
            }
            groupsCard.addView(host.adaptiveButtons(options, compact ? 3 : 4, 48));
        }

        host.subHeading(panel, t("선택한 요소 미리보기", "Selected controls"));
        for (int i = 0; i < GROUPS.length; i++) {
            previewCards[i] = host.editorCard();
            host.subHeading(previewCards[i], GROUPS[i]);
            previewLabels[i] = host.text("", compact ? 12 : 13);
            previewCards[i].addView(previewLabels[i]);
        }
        host.previewGrid(panel, previewCards, compact);
        empty = host.text(t("표시할 공조 요소 없음", "No controls selected"), compact ? 13 : 14);
        panel.addView(empty);
        List<Button> commands = new ArrayList<Button>();
        apply = host.plainButton(t("다음 연결에 적용", "Apply on reconnect"), new View.OnClickListener() {
            public void onClick(View v) { if (ready && dirty) host.saveCarPlayLayout(draft); }
        });
        commands.add(apply);
        reload = host.plainButton(t("저장값 되돌리기", "Revert"), new View.OnClickListener() {
            public void onClick(View v) { if (ready) change(saved); }
        });
        commands.add(reload);
        clear = preset(t("전체 해제", "Clear all"), 0);
        commands.add(clear);
        panel.addView(host.adaptiveButtons(commands, host.presetColumns(), 48));
        render();
    }

    private Button preset(String label, final int mask) {
        return host.plainButton(label, new View.OnClickListener() {
            public void onClick(View v) { if (ready) change(mask); }
        });
    }

    private void expand() {
        boolean show = panel.getVisibility() != View.VISIBLE;
        panel.setVisibility(show ? View.VISIBLE : View.GONE);
        updateOpenLabel();
    }

    private void updateOpenLabel() {
        boolean expanded = panel.getVisibility() == View.VISIBLE;
        open.setText((expanded ? "▾ " : "▸ ") + t("CarPlay 공조 요소 편집 · ", "CarPlay controls · ") + Integer.bitCount(draft) + t("개 선택", " selected"));
        open.setContentDescription(t("CarPlay 공조 요소 편집 ", "CarPlay controls ") + (expanded ? t("접기", "Collapse") : t("펼치기", "Expand")) + ", " + Integer.bitCount(draft) + t("개 선택", " selected"));
    }

    private void change(int mask) {
        draft = mask;
        dirty = draft != saved;
        render();
    }

    void update(StatusModel model, boolean valid, boolean idle) {
        if (valid) {
            status = model;
            saved = model.cpClimateLayout();
            if (!dirty) draft = saved;
            dirty = draft != saved;
            detected = model.cpClimateDetected();
        }
        ready = valid && idle;
        render();
    }

    void restoreDraft(CarPlayClimateEditor old) {
        if (old == null) return;
        status = old.status;
        draft = old.draft;
        saved = old.saved;
        dirty = old.dirty;
        detected = old.detected;
        if (old.panel.getVisibility() == View.VISIBLE) expand();
        render();
    }

    void defaultsApplied() {
        dirty = false;
    }

    boolean isDirty() {
        return dirty;
    }

    private void render() {
        threshold.setText(MainActivity.smartClimateNote(status));
        suggest.setEnabled(ready);
        updateOpenLabel();
        int detEquip = CpClimateLayout.detectedIn(draft, detected);
        int undetEquip = CpClimateLayout.undetectedIn(draft, detected);
        StringBuilder[] groups = new StringBuilder[previewCards.length];
        for (int i = 0; i < groups.length; i++) groups[i] = new StringBuilder();
        for (int i = 0; i < choices.length; i++) {
            int bit = 1 << i;
            boolean selected = (draft & bit) != 0;
            boolean equippedOption = (CpClimateLayout.EQUIPMENT & bit) != 0;
            boolean isDetected = equippedOption && detected >= 0 && (detected & bit) != 0;
            String hint = !equippedOption ? t("기본", "Default") : (isDetected ? t("탐지됨", "Detected") : t("미탐지", "Unverified"));
            if ((bit & CpClimateLayout.SMART) != 0) hint = bit == CpClimateLayout.SMART_WHEEL
                    ? t("열선 ↔ MAX A/C", "Heat ↔ MAX A/C") : t("열선 ↔ 통풍", "Heat ↔ Cool");
            String label = UiText.label(CpClimateLayout.LABELS[i]);
            choices[i].setEnabled(ready);
            host.chipLabel(choices[i], label, hint, selected);
            choices[i].setContentDescription(label + (selected ? t(" 선택됨", " selected") : t(" 제외됨", " excluded")) + " · " + hint);
            if (selected) {
                StringBuilder list = groups[CpClimateLayout.group(i)];
                if (list.length() > 0) list.append("  ·  ");
                list.append(label);
                if (equippedOption && !isDetected) list.append(t(" (미탐지)", " (unverified)"));
            }
        }
        for (int i = 0; i < groups.length; i++) {
            previewCards[i].setVisibility(groups[i].length() == 0 ? View.GONE : View.VISIBLE);
            previewLabels[i].setText(groups[i].toString());
        }
        empty.setVisibility(draft == 0 ? View.VISIBLE : View.GONE);
        state.setText(t("저장된 구성 ", "Saved ") + Integer.bitCount(saved) + t("개", " items") + (dirty ? t(" · 편집 중(미저장)", " · Unsaved") : "")
                + t(" · 선택 ", " · Selected ") + Integer.bitCount(draft) + t("개 (탐지됨 ", " (detected ") + Integer.bitCount(detEquip)
                + t(" / 미탐지 ", " / unverified ") + Integer.bitCount(undetEquip) + ")");
        state.setTextColor(dirty ? DanpungColors.AMBER : DanpungColors.SKY);
        for (int i = 0; i < presets.size(); i++) {
            host.chipLabel(presets.get(i), NAMES[i], HINTS[i], draft == MASKS[i]);
            presets.get(i).setEnabled(ready);
        }
        slots.update(status, ready);
        clear.setEnabled(ready && draft != 0);
        host.stylePrimaryAction(apply, ready && dirty);
        apply.setEnabled(ready && dirty);
        reload.setEnabled(ready && dirty);
    }
}
