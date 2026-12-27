// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;

/**
 * 관리 앱이 여는 모든 창. 배경, 제목, 본문, 목록, 버튼을 DanpungColors로 칠한다.
 * 제조사가 Holo 본문의 글자색을 연한 회색으로 바꿔 둔 펌웨어가 있다. 차량의 색에 맡기면 낮에 읽기 어렵다.
 */
final class DanpungWindow extends AlertDialog.Builder {
    private final MainActivity app;
    /** 없으면 null. */
    private final TextView title;
    /** 내용을 앱이 직접 만든 창. 낮과 밤이 바뀌면 그 화면이 새로 연다. 새로 열지 못하면 창 전체가 이전 색으로 남는다. */
    private boolean built;
    private AlertDialog window;
    /** 목록을 스크롤할 때도 이 창의 배경과 함께 정한 색을 쓴다. */
    private int rowColor = DanpungColors.TEXT;

    DanpungWindow(MainActivity app, String heading) {
        super(app, DanpungColors.light ? AlertDialog.THEME_HOLO_LIGHT : AlertDialog.THEME_HOLO_DARK);
        this.app = app;
        title = heading == null ? null : app.text(heading, 18);
        if (title == null) return;
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(app.dp(14), app.dp(12), app.dp(14), app.dp(5));
        setCustomTitle(title);
    }

    @Override public AlertDialog.Builder setView(View view) {
        built = true;
        return super.setView(view);
    }

    @Override public AlertDialog.Builder setItems(CharSequence[] items, DialogInterface.OnClickListener listener) {
        return setAdapter(new ArrayAdapter<CharSequence>(app, 0, items) {
            @Override public View getView(int position, View used, ViewGroup list) {
                TextView row = used == null ? app.text("", 18) : (TextView) used;
                row.setText(getItem(position));
                row.setTextColor(rowColor);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinHeight(app.dp(48));
                row.setPadding(app.dp(16), app.dp(4), app.dp(16), app.dp(4));
                return row;
            }
        }, listener);
    }

    @Override public AlertDialog show() {
        window = super.show();
        paint();
        app.opened(this);
        return window;
    }

    boolean showing() { return window != null && window.isShowing(); }

    /** 떠 있는 동안 낮과 밤이 바뀌었을 때. 배경을 칠할 수 없는 창은 글자도 처음 색으로 두어야 읽을 수 있다. */
    void repaint() { if (showing() && !built && panels() != null) paint(); }

    /**
     * 제목, 내용, 버튼의 판을 담은 뷰. 창 자체는 투명하고 판이 저마다 Holo 배경을 가진다. 판에는 공개된 이름이 없지만 모두 창 내용의
     * 첫 뷰 바로 아래에 있다. 구성이 다른 창이면 null이고, 그 창의 배경은 테마의 것으로 남는다.
     */
    private ViewGroup panels() {
        View content = window.findViewById(android.R.id.content);
        View first = content instanceof ViewGroup ? ((ViewGroup) content).getChildAt(0) : null;
        return first instanceof ViewGroup ? (ViewGroup) first : null;
    }

    /** 창에 있는 것만 칠한다. */
    private void paint() {
        ViewGroup panels = panels();
        if (panels != null) {
            rowColor = DanpungColors.TEXT;
            panels.setBackground(frame(DanpungColors.PANE, 1, DanpungColors.RULE));
            panels.setPadding(app.dp(1), app.dp(1), app.dp(1), app.dp(1));
            for (int i = 0; i < panels.getChildCount(); i++) {
                View panel = panels.getChildAt(i);
                panel.setBackground(null);
                panel.setPadding(0, 0, 0, 0);
            }
        }
        if (title != null) title.setTextColor(DanpungColors.AMBER);
        TextView body = (TextView) window.findViewById(android.R.id.message);
        if (body != null) body.setTextColor(DanpungColors.TEXT);
        ListView list = window.getListView();
        if (list != null) {
            list.setDivider(new ColorDrawable(DanpungColors.RULE));
            list.setDividerHeight(app.dp(1));
            list.setSelector(touched());
            list.invalidateViews();
        }
        for (int which : new int[] {DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL}) {
            Button button = window.getButton(which);
            if (button == null) continue;
            button.setBackground(touched());
            button.setTextColor(app.buttonText(DanpungColors.TEXT));
        }
    }

    private StateListDrawable touched() {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {-android.R.attr.state_enabled}, frame(DanpungColors.CARD_DISABLED, 0, 0));
        states.addState(new int[] {android.R.attr.state_pressed}, frame(DanpungColors.CARD_PRESSED, 0, 0));
        states.addState(new int[] {android.R.attr.state_focused}, frame(DanpungColors.SELECTED, 2, DanpungColors.TEXT_SOFT));
        states.addState(new int[0], frame(DanpungColors.CLEAR, 0, 0));
        return states;
    }

    private GradientDrawable frame(int fill, int line, int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(app.dp(6));
        if (line > 0) shape.setStroke(app.dp(line), color);
        return shape;
    }
}
