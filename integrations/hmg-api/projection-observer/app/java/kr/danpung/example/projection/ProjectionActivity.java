package kr.danpung.example.projection;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.widget.TextView;
import hmgapi.client.HmgApi;

public final class ProjectionActivity extends Activity {
    private ProjectionState state;
    private TextView status;
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!HmgApi.ACTION_PROJECTION.equals(intent.getAction())) return;
            if (!getPackageName().equals(intent.getPackage())) return;
            String event = intent.getStringExtra("event");
            if (event == null || !intent.hasExtra("value")) return;
            if (state.receive(event, intent.getIntExtra("value", -1))) showState();
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        status = new TextView(this);
        status.setTextSize(22);
        int margin = Math.round(20 * getResources().getDisplayMetrics().density);
        status.setPadding(margin, margin, margin, margin);
        setContentView(status);
    }

    @Override public void onStart() {
        super.onStart();
        state = new ProjectionState();
        showState();
        registerReceiver(receiver, new IntentFilter(HmgApi.ACTION_PROJECTION));
    }

    @Override public void onStop() {
        unregisterReceiver(receiver);
        super.onStop();
    }

    private String link(ProjectionState.Link value) {
        switch (value) {
            case CONNECTED: return "연결됨";
            case DISCONNECTED: return "연결 해제";
            default: return "통지 대기";
        }
    }

    private void showState() {
        String guidance;
        switch (state.guidance) {
            case ACTIVE: guidance = "안내 중"; break;
            case INACTIVE: guidance = "안내 종료"; break;
            case REROUTING: guidance = "경로 재탐색"; break;
            default: guidance = "확인 대기";
        }
        String cp = state.carPlayWireless ? "무선 연결됨" : link(state.carPlay);
        status.setText("Android Auto   " + link(state.androidAuto) + "\n길안내   " + guidance
                + "\nCarPlay   " + cp);
    }
}
