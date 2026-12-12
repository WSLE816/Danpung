package kr.danpung.manager;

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
        host.subHeading(page, "내 프리셋");
        for (int i = 0; i < loads.length; i++) {
            final int index = i;
            loads[i] = host.plainButton("", new View.OnClickListener() {
                public void onClick(View view) {
                    if (ready && !values[index].isEmpty()) UserPresetSlots.this.draft.load(values[index]);
                }
            });
            saves[i] = host.plainButton("저장", new View.OnClickListener() {
                public void onClick(View view) {
                    if (ready) host.saveUserPreset(UserPresetSlots.this.carPlay, index + 1,
                            UserPresetSlots.this.draft.value(), !values[index].isEmpty());
                }
            });
            saves[i].setContentDescription("내 프리셋 " + (i + 1) + "에 저장");
            host.presetRow(page, loads[i], saves[i]);
        }
    }

    void update(StatusModel model, boolean enabled) {
        ready = enabled;
        for (int i = 0; i < values.length; i++) {
            values[i] = model.userPreset(carPlay, i + 1);
            boolean occupied = !values[i].isEmpty();
            boolean matches = occupied && values[i].equals(draft.value());
            String title = "내 프리셋 " + (i + 1);
            String summary = !occupied ? "비어 있음" : matches ? "현재 편집과 일치" : draft.summary(values[i]);
            host.chipLabel(loads[i], title, summary, matches);
            loads[i].setEnabled(enabled && occupied);
            String action = occupied ? "덮어쓰기" : "저장";
            saves[i].setText(action);
            saves[i].setContentDescription(title + "에 " + action);
            host.styleChipButton(saves[i], occupied);
            saves[i].setEnabled(enabled);
        }
    }
}
