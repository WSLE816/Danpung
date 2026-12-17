package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;

/** A saved slot changes the editor draft only when the user loads it. */
final class UserPresetSlots {
    interface Draft {
        String value();
        void load(String value);
        String summary(String value);
    }

    private final MainActivity host;
    private final boolean carPlay;
    private final Draft draft;
    private final Button[] loads = new Button[3], saves = new Button[3];
    private final String[] values = {"", "", ""};
    private boolean ready;

    UserPresetSlots(MainActivity activity, LinearLayout page, boolean carPlay, Draft draft) {
        this.host = activity;
        this.carPlay = carPlay;
        this.draft = draft;
        host.subHeading(page, t("내 프리셋", "My presets"));
        for (int i = 0; i < loads.length; i++) {
            final int index = i;
            loads[i] = host.plainButton("", new View.OnClickListener() {
                public void onClick(View view) {
                    if (ready && !values[index].isEmpty()) UserPresetSlots.this.draft.load(values[index]);
                }
            });
            saves[i] = host.plainButton(t("저장", "Save"), new View.OnClickListener() {
                public void onClick(View view) {
                    if (ready) host.saveUserPreset(UserPresetSlots.this.carPlay, index + 1,
                            UserPresetSlots.this.draft.value(), !values[index].isEmpty());
                }
            });
            saves[i].setContentDescription(t("내 프리셋 ", "Preset ") + (i + 1) + t("에 저장", " · Save"));
            host.presetRow(page, loads[i], saves[i]);
        }
    }

    void update(StatusModel model, boolean enabled) {
        ready = enabled;
        for (int i = 0; i < values.length; i++) {
            values[i] = model.userPreset(carPlay, i + 1);
            boolean occupied = !values[i].isEmpty();
            boolean matches = occupied && values[i].equals(draft.value());
            String title = t("내 프리셋 ", "Preset ") + (i + 1);
            String summary = !occupied ? t("비어 있음", "Empty") : matches ? t("현재 편집과 일치", "Matches draft") : draft.summary(values[i]);
            host.chipLabel(loads[i], title, summary, matches);
            loads[i].setEnabled(enabled && occupied);
            String action = occupied ? t("덮어쓰기", "Replace") : t("저장", "Save");
            saves[i].setText(action);
            saves[i].setContentDescription(title + t("에 ", " · ") + action);
            host.styleChipButton(saves[i], occupied);
            saves[i].setEnabled(enabled);
        }
    }
}
