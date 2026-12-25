package app.altimeter.overlay;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * The app's own page: a full-screen dashboard with the same figures as the floating window, plus this trip's
 * statistics. Settings and the first-run guide live on their own pages.
 */
public class MainActivity extends Activity {

    private static final int BG = 0xFF0B1220, TEXT = 0xFFEEF3FB, DIM = 0xFF9FB0CC, ACCENT = 0xFF4FD1C5, DANGER = 0xFFFF6B6B;

    private SharedPreferences prefs;
    private LinearLayout alertRow;
    private TextView speed, info, mode, limit, alertText, tripView, updateStatus;
    private boolean updating;
    private long lastCheck;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            render();
            speed.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences(OverlayService.PREFS, MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        int pad = dp(20);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setBackgroundColor(BG);
        col.setPadding(pad, pad * 2, pad, pad);
        col.setGravity(Gravity.CENTER_HORIZONTAL);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("B Speed", 22, TEXT, true);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mode = text("", 30, TEXT, false);
        mode.setPadding(0, 0, dp(12), 0);
        top.addView(mode);
        TextView gear = text("⚙", 28, DIM, false);
        gear.setContentDescription("設定");
        gear.setPadding(dp(8), 0, 0, 0);
        gear.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        top.addView(gear);
        col.addView(top, wide(0));

        // Camera warning, as in the floating window.
        alertRow = new LinearLayout(this);
        alertRow.setGravity(Gravity.CENTER_VERTICAL);
        alertRow.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable alertBg = new GradientDrawable();
        alertBg.setCornerRadius(dp(14));
        alertBg.setColor(0xFF7A4A00);
        alertRow.setBackground(alertBg);
        limit = text("", 22, Color.BLACK, true);
        limit.setGravity(Gravity.CENTER);
        GradientDrawable sign = new GradientDrawable();
        sign.setShape(GradientDrawable.OVAL);
        sign.setColor(Color.WHITE);
        sign.setStroke(dp(5), 0xFFE0242B);
        limit.setBackground(sign);
        alertRow.addView(limit, new LinearLayout.LayoutParams(dp(56), dp(56)));
        alertText = text("", 20, Color.WHITE, true);
        alertText.setPadding(dp(12), 0, 0, 0);
        alertRow.addView(alertText);
        alertRow.setVisibility(View.INVISIBLE);
        col.addView(alertRow, wide(pad));

        speed = text("--", 120, TEXT, true);
        speed.setGravity(Gravity.CENTER);
        speed.setIncludeFontPadding(false);
        col.addView(speed, wide(pad / 2));
        TextView unit = text("km/h", 18, DIM, false);
        unit.setGravity(Gravity.CENTER);
        col.addView(unit, wide(0));

        info = text("", 24, ACCENT, true);
        info.setGravity(Gravity.CENTER);
        col.addView(info, wide(pad / 2));

        tripView = text("", 15, DIM, false);
        tripView.setLineSpacing(0, 1.3f);
        col.addView(tripView, wide(pad));

        updateStatus = text("", 13, ACCENT, false);
        updateStatus.setVisibility(View.GONE);
        col.addView(updateStatus, wide(pad / 2));

        col.addView(button("開啟 Google 地圖", v -> openMaps()), wide(pad));
        LinearLayout row = new LinearLayout(this);
        row.addView(button("行程紀錄", v -> startActivity(new Intent(this, TripActivity.class))),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(button("結束", v -> {
            OverlayService.stop(this);
            OverlayService.running = false;
            finish();
        }), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(row, wide(0));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        scroll.addView(col);
        setContentView(scroll);
        onIntent(getIntent());
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String s, View.OnClickListener on) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(s);
        b.setOnClickListener(on);
        return b;
    }

    private LinearLayout.LayoutParams wide(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = top;
        return p;
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The guide and the permission steps appear only the first time, or when a required permission is missing.
        if (!prefs.getBoolean("setupDone", false) || !Perms.ready(this)) {
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        if (!OverlayService.running) {
            try {
                OverlayService.start(this);
            } catch (RuntimeException ignored) {
                // the system refused the start; the page then shows no figures
            }
        }
        OverlayService.setDashboardVisible(true);
        speed.removeCallbacks(tick);
        tick.run();
        checkUpdate(false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        speed.removeCallbacks(tick);
        OverlayService.setDashboardVisible(false);
    }

    private void render() {
        OverlayService s = OverlayService.instance;
        if (s == null) {
            speed.setText("--");
            speed.setTextColor(TEXT);
            info.setText(OverlayService.running ? "啟動中…" : "已結束");
            mode.setText("");
            alertRow.setVisibility(View.INVISIBLE);
        } else {
            OverlayService.setDashboardVisible(true); // the window may have been created after this page opened
            speed.setText(s.speedText());
            speed.setTextColor(s.speeding() ? DANGER : TEXT);
            info.setText(s.infoText());
            mode.setText(s.modeText());
            if (s.alerting()) {
                limit.setText(s.alertLimit());
                alertText.setText(s.alertText());
                ((GradientDrawable) alertRow.getBackground()).setColor(s.speeding() ? 0xFFA01216 : 0xFF7A4A00);
                alertRow.setVisibility(View.VISIBLE);
            } else {
                alertRow.setVisibility(View.INVISIBLE);
            }
        }
        TripRecorder t = TripRecorder.current;
        tripView.setText((s == null ? "" : s.nearText() + "\n\n") + (t == null ? "" : "本次行程\n" + TripRecorder.summary(t.toJson())));
    }

    private void openMaps() {
        Intent i = getPackageManager().getLaunchIntentForPackage("com.google.android.apps.maps");
        if (i == null) i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps"));
        try {
            startActivity(i);
        } catch (RuntimeException ignored) {
            // no app can open it
        }
    }

    // ---------- self-update: silent unless there is something to tell ----------

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        onIntent(intent);
    }

    private void onIntent(Intent intent) {
        if (intent == null) return;
        if (intent.getBooleanExtra("checkUpdate", false)) {
            intent.removeExtra("checkUpdate");
            checkUpdate(true);
        }
        onInstallResult(intent);
    }

    private void say(String msg) {
        updateStatus.setText(msg);
        updateStatus.setVisibility(View.VISIBLE);
    }

    /** The system installer reports back here: either it needs the user's confirmation, or it finished. */
    private void onInstallResult(Intent intent) {
        if (!Updater.ACTION_INSTALL_RESULT.equals(intent.getAction())) return;
        if (Updater.token == 0 || intent.getLongExtra(Updater.EXTRA_TOKEN, 0) != Updater.token) return;
        int st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : (Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                try {
                    startActivity(confirm);
                    say("請在系統畫面按「更新」完成安裝。");
                } catch (RuntimeException e) {
                    say("無法開啟安裝畫面。");
                }
            }
        } else if (st != PackageInstaller.STATUS_SUCCESS) {
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            say("更新未完成" + (msg == null ? "" : "（" + msg + "）") + "，可到設定再按「檢查更新」。");
        }
        intent.setAction(null); // handle once
    }

    private void checkUpdate(boolean manual) {
        long now = System.currentTimeMillis();
        if (updating || (!manual && now - lastCheck < 10 * 60_000L)) return;
        // Installing restarts the app, so never do it unasked while on the move.
        TripRecorder trip = TripRecorder.current;
        if (!manual && trip != null && trip.moving()) return;
        updating = true;
        lastCheck = now;
        if (manual) say("檢查更新中…");
        final int mine = Updater.installedCode(this);
        new Thread(() -> {
            String msg;
            try {
                Updater.Release r = Updater.latest();
                if (r.code <= mine) {
                    msg = manual ? "目前版本 " + Updater.installedName(this) + "，已是最新。" : null;
                } else {
                    runOnUiThread(() -> say("發現新版 " + r.name + "，下載中…"));
                    Updater.downloadAndInstall(getApplicationContext(), r);
                    msg = "新版 " + r.name + " 已下載，安裝中…（安裝完成後請重新開啟 B Speed）";
                }
            } catch (Exception e) {
                msg = manual ? "無法檢查更新，請確認網路後再試。" : null;
            }
            final String m = msg;
            runOnUiThread(() -> {
                updating = false;
                if (m != null) say(m);
            });
        }).start();
    }
}
