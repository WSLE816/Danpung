package kr.danpung.manager;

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
    private static final String[] GROUPS = {"공통 공조", "운전석", "동승석", "뒷좌석"};
    private static final String[] NAMES = {"표준 기본", "★ 한국형 추천", "전체 기능"};
    private static final String[] HINTS = {"17개 · 기본 공조", "20개 · 구역 전원 제외", "22개 · 전체 선택"};
    private static final int[] MASKS = {CpClimateLayout.DEFAULT, CpClimateLayout.RECOMMENDED, CpClimateLayout.FULL};
    private final TextView empty, state;
    private final Button clear;
    private final UserPresetSlots slots;
    private StatusModel status = StatusModel.parse("");
    private final Button apply, reload;
    private int saved = CpClimateLayout.DEFAULT, draft = saved, detected = -1;
    private boolean dirty, ready;

    CarPlayClimateEditor(final MainActivity host, LinearLayout page, boolean compact) {
        this.host = host;
        open = host.plainButton("CarPlay 공조 요소 편집", new View.OnClickListener() {
            public void onClick(View v) { expand(); }
        });
        page.addView(open, host.weighted(48, true));
        panel = new LinearLayout(host);
        panel.setOrientation(LinearLayout.VERTICAL);
        host.editorPanel(page, panel);
        panel.setVisibility(View.GONE);

        LinearLayout presetsCard = host.editorCard();
        panel.addView(presetsCard);
        host.note(presetsCard, "표시할 공조 기능을 선택하세요. 위치는 iPhone이 정하며, 미탐지 항목도 선택할 수 있고 정상 작동이 확인되면 탐지됨으로 기록됩니다.");
        state = host.text("", compact ? 13 : 14);
        presetsCard.addView(state);
        host.subHeading(presetsCard, "추천 프리셋");
        for (int i = 0; i < MASKS.length; i++) presets.add(preset(NAMES[i], MASKS[i]));
        presetsCard.addView(host.adaptiveButtons(presets, host.presetColumns(), 48));
        slots = new UserPresetSlots(host, presetsCard, true, new UserPresetSlots.Draft() {
            public String value() { return CpClimateLayout.wire(draft); }
            public void load(String value) { change(CpClimateLayout.parse(value)); }
            public String summary(String value) {
                int mask = CpClimateLayout.parse(value);
                for (int i = 0; i < MASKS.length; i++) if (mask == MASKS[i]) return NAMES[i] + " · " + Integer.bitCount(mask) + "개";
                return Integer.bitCount(mask) + "개 선택";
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
                    public void onClick(View v) { if (ready) change(draft ^ bit); }
                });
                options.add(choices[i]);
            }
            groupsCard.addView(host.adaptiveButtons(options, compact ? 3 : 4, 48));
        }

        host.subHeading(panel, "선택한 요소 미리보기");
        for (int i = 0; i < GROUPS.length; i++) {
            previewCards[i] = host.editorCard();
            host.subHeading(previewCards[i], GROUPS[i]);
            previewLabels[i] = host.text("", compact ? 12 : 13);
            previewCards[i].addView(previewLabels[i]);
        }
        host.previewGrid(panel, previewCards, compact);
        empty = host.text("표시할 공조 요소 없음", compact ? 13 : 14);
        panel.addView(empty);
        List<Button> commands = new ArrayList<Button>();
        apply = host.plainButton("다음 연결에 적용", new View.OnClickListener() {
            public void onClick(View v) { if (ready && dirty) host.saveCarPlayLayout(draft); }
        });
        commands.add(apply);
        reload = host.plainButton("저장값 되돌리기", new View.OnClickListener() {
            public void onClick(View v) { if (ready) change(saved); }
        });
        commands.add(reload);
        clear = preset("전체 해제", 0);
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
        open.setText((expanded ? "▾ " : "▸ ") + "CarPlay 공조 요소 편집 · " + Integer.bitCount(draft) + "개 선택");
        open.setContentDescription("CarPlay 공조 요소 편집 " + (expanded ? "접기" : "펼치기") + ", " + Integer.bitCount(draft) + "개 선택");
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
            String hint = !equippedOption ? "기본" : (isDetected ? "탐지됨" : "미탐지");
            String label = CpClimateLayout.LABELS[i];
            choices[i].setEnabled(ready);
            host.chipLabel(choices[i], label, hint, selected);
            choices[i].setContentDescription(label + (selected ? " 선택됨" : " 제외됨") + " · " + hint);
            if (selected) {
                StringBuilder list = groups[CpClimateLayout.group(i)];
                if (list.length() > 0) list.append("  ·  ");
                list.append(label);
                if (equippedOption && !isDetected) list.append(" (미탐지)");
            }
        }
        for (int i = 0; i < groups.length; i++) {
            previewCards[i].setVisibility(groups[i].length() == 0 ? View.GONE : View.VISIBLE);
            previewLabels[i].setText(groups[i].toString());
        }
        empty.setVisibility(draft == 0 ? View.VISIBLE : View.GONE);
        state.setText("저장된 구성 " + Integer.bitCount(saved) + "개" + (dirty ? " · 편집 중(미저장)" : "")
                + " · 선택 " + Integer.bitCount(draft) + "개 (탐지됨 " + Integer.bitCount(detEquip)
                + " / 미탐지 " + Integer.bitCount(undetEquip) + ")");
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
