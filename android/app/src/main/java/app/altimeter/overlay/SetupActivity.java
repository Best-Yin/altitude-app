package app.altimeter.overlay;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** First-run page: how to use the app, then the permissions one by one. Not shown again once finished. */
public class SetupActivity extends Activity {

    private SharedPreferences prefs;
    private TextView status;
    private Button next, done;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences(OverlayService.PREFS, MODE_PRIVATE);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad * 2, pad, pad);

        TextView title = new TextView(this);
        title.setText("B Speed 使用說明");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        TextView how = new TextView(this);
        how.setTextSize(15);
        how.setLineSpacing(0, 1.3f);
        how.setPadding(0, pad / 2, 0, 0);
        how.setText("• 打開 Google 地圖時，B Speed 懸浮視窗會自動出現，顯示時速、海拔、氣溫與測速照相提醒。\n"
                + "• 一隻手指拖曳可移動視窗；兩隻手指在視窗上張開或捏合可放大、縮小。\n"
                + "• 視窗右上角的 ✕ 可關閉。\n"
                + "• 單獨打開 B Speed 會看到自己的主畫面；右上角 ⚙ 是設定，行程紀錄也在主畫面。\n"
                + "• 這頁只在第一次出現，之後可從設定重新查看。");
        col.addView(how);

        status = new TextView(this);
        status.setTextSize(15);
        status.setLineSpacing(0, 1.3f);
        status.setPadding(0, pad, 0, pad / 2);
        col.addView(status);

        next = new Button(this);
        next.setTextSize(18);
        next.setAllCaps(false);
        next.setOnClickListener(v -> onNext());
        col.addView(next, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        done = new Button(this);
        done.setAllCaps(false);
        done.setOnClickListener(v -> finishSetup());
        col.addView(done, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(col);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** 1 location, 2 overlay, 3 step counting (optional), 4 notification (optional), 5 Google Maps link, 0 nothing left. */
    private int step() {
        if (!Perms.location(this)) return 1;
        if (!Perms.overlay(this)) return 2;
        if (Build.VERSION.SDK_INT >= 29 && !granted(Manifest.permission.ACTIVITY_RECOGNITION) && !prefs.getBoolean("askedSteps", false)) return 3;
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS) && !prefs.getBoolean("askedNotif", false)) return 4;
        if (!Perms.mapsLink(this)) return 5;
        return 0;
    }

    private void refresh() {
        status.setText((Perms.location(this) ? "✓" : "✗") + " 位置權限（必要）\n"
                + (Perms.overlay(this) ? "✓" : "✗") + " 顯示在其他應用程式上層（必要）\n"
                + (Perms.mapsLink(this) ? "✓" : "✗") + " Google 地圖連動（開地圖自動帶出視窗）");
        int st = step();
        next.setVisibility(st == 0 ? View.GONE : View.VISIBLE);
        next.setText(st == 1 ? "第 1 步：允許位置權限"
                : st == 2 ? "第 2 步：允許顯示在其他 App 上層"
                : st == 3 ? "第 3 步：允許計步（體能活動）"
                : st == 4 ? "第 4 步：允許通知"
                : "第 5 步：開啟 Google 地圖連動\n（在清單中找到 B Speed，把開關打開）");
        done.setVisibility(Perms.ready(this) ? View.VISIBLE : View.GONE);
        done.setText(st == 0 ? "開始使用" : "略過，直接開始使用");
    }

    private void onNext() {
        switch (step()) {
            case 1:
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, 1);
                break;
            case 2:
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                break;
            case 3:
                prefs.edit().putBoolean("askedSteps", true).apply();
                requestPermissions(new String[]{Manifest.permission.ACTIVITY_RECOGNITION}, 3);
                break;
            case 4:
                prefs.edit().putBoolean("askedNotif", true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 4);
                break;
            case 5:
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (RuntimeException ignored) {
                    // no such settings page on this phone
                }
                break;
            default:
                finishSetup();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        refresh();
    }

    private void finishSetup() {
        prefs.edit().putBoolean("setupDone", true).apply();
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        finish();
    }
}
