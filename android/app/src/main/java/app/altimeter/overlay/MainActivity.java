package app.altimeter.overlay;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

/** Control panel: grants the permissions one by one, then starts or stops the floating panel. */
public class MainActivity extends Activity {

    private static final int[] DISTANCES = {300, 500, 1000};
    private static final String[] DISTANCE_LABELS = {"300 公尺", "500 公尺", "1 公里"};
    private static final String[] SIZE_LABELS = {"小", "中", "大"};

    private SharedPreferences prefs;
    private TextView status;
    private Button toggle, update;
    private TextView updateStatus, tripNow;
    private final Runnable tripTick = new Runnable() {
        @Override
        public void run() {
            TripRecorder t = TripRecorder.current;
            tripNow.setText(t == null ? "本次行程：懸浮視窗未啟動。關閉視窗時會自動存成一筆紀錄。"
                    : "本次行程（進行中）\n" + TripRecorder.summary(t.toJson()));
            tripNow.postDelayed(this, 2000);
        }
    };
    private boolean updating;
    private long lastCheck;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences(OverlayService.PREFS, MODE_PRIVATE);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad * 2, pad, pad);

        TextView title = new TextView(this);
        title.setText("B Speed");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        TextView intro = label("在 Google 地圖等任何 App 上方顯示時速、海拔、氣溫，接近測速照相時提醒。視窗可用手指拖曳到任何位置。");
        col.addView(intro);

        status = label("");
        status.setPadding(0, pad, 0, pad / 2);
        col.addView(status);

        toggle = new Button(this);
        toggle.setTextSize(18);
        toggle.setOnClickListener(v -> onToggle());
        col.addView(toggle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button maps = new Button(this);
        maps.setText("開啟 Google 地圖");
        maps.setOnClickListener(v -> openMaps());
        col.addView(maps, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Switch voice = new Switch(this);
        voice.setText("語音提醒");
        voice.setTextSize(16);
        voice.setPadding(0, pad, 0, pad / 2);
        voice.setChecked(prefs.getBoolean("voice", true));
        voice.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean("voice", on).apply());
        col.addView(voice);

        col.addView(label("提醒距離"));
        int distIndex = 1;
        for (int i = 0; i < DISTANCES.length; i++) if (DISTANCES[i] == prefs.getInt("alertDist", 500)) distIndex = i;
        col.addView(spinner(DISTANCE_LABELS, distIndex, i -> prefs.edit().putInt("alertDist", DISTANCES[i]).apply()));

        col.addView(label("視窗大小（變更後請關閉再重新啟動懸浮視窗）"));
        col.addView(spinner(SIZE_LABELS, prefs.getInt("size", 1), i -> prefs.edit().putInt("size", i).apply()));

        col.addView(label("視窗透明度（變更後請關閉再重新啟動懸浮視窗）"));
        col.addView(spinner(new String[]{"不透明", "半透明", "高透明"}, prefs.getInt("alpha", 1), i -> prefs.edit().putInt("alpha", i).apply()));

        Button trips = new Button(this);
        trips.setText("行程紀錄");
        trips.setOnClickListener(v -> startActivity(new Intent(this, TripActivity.class)));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = pad;
        col.addView(trips, tlp);
        tripNow = label("");
        tripNow.setTextSize(13);
        col.addView(tripNow);

        update = new Button(this);
        update.setText("檢查更新");
        update.setOnClickListener(v -> checkUpdate(true));
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = pad;
        col.addView(update, ulp);
        updateStatus = label("目前版本 " + Updater.installedName(this) + "。開啟本頁時會自動檢查並安裝新版。");
        updateStatus.setTextSize(13);
        col.addView(updateStatus);

        TextView note = label("測速資料：內政部警政署「測速執法設置點」（政府資料開放平臺 7320），僅含固定式。"
                + "氣象與地形高度：Open-Meteo。提醒僅供參考，請依現場標誌行駛。");
        note.setPadding(0, pad, 0, 0);
        note.setTextSize(12);
        col.addView(note);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(col);
        setContentView(scroll);
        onInstallResult(getIntent());
    }

    // ---------- self-update ----------

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        onInstallResult(intent);
    }

    /** The system installer reports back here: either it needs the user's confirmation, or it finished. */
    private void onInstallResult(Intent intent) {
        if (intent == null || !Updater.ACTION_INSTALL_RESULT.equals(intent.getAction())) return;
        if (Updater.token == 0 || intent.getLongExtra(Updater.EXTRA_TOKEN, 0) != Updater.token) return;
        int st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : (Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                try {
                    startActivity(confirm);
                    updateStatus.setText("請在系統畫面按「更新」完成安裝。");
                } catch (RuntimeException e) {
                    updateStatus.setText("無法開啟安裝畫面。");
                }
            }
        } else if (st != PackageInstaller.STATUS_SUCCESS) {
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            updateStatus.setText("更新未完成" + (msg == null ? "" : "（" + msg + "）") + "，可再按「檢查更新」。");
        }
        intent.setAction(null); // handle once
    }

    private void checkUpdate(boolean manual) {
        long now = System.currentTimeMillis();
        if (updating || (!manual && now - lastCheck < 10 * 60_000L)) return;
        updating = true;
        lastCheck = now;
        if (manual) updateStatus.setText("檢查中…");
        final int mine = Updater.installedCode(this);
        new Thread(() -> {
            String msg;
            try {
                Updater.Release r = Updater.latest();
                if (r.code <= mine) {
                    msg = "目前版本 " + Updater.installedName(this) + "，已是最新。";
                } else {
                    runOnUiThread(() -> updateStatus.setText("發現新版 " + r.name + "，下載中…"));
                    Updater.downloadAndInstall(getApplicationContext(), r);
                    msg = "新版 " + r.name + " 已下載，安裝中…（安裝完成後請重新開啟 B Speed）";
                }
            } catch (Exception e) {
                msg = manual ? "無法檢查更新，請確認網路後再試。" : null;
            }
            final String m = msg;
            runOnUiThread(() -> {
                updating = false;
                if (m != null) updateStatus.setText(m);
            });
        }).start();
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(15);
        t.setPadding(0, 12, 0, 6);
        return t;
    }

    private interface OnPick {
        void pick(int index);
    }

    private Spinner spinner(String[] items, int selected, OnPick onPick) {
        Spinner sp = new Spinner(this);
        ArrayAdapter<String> ad = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(ad);
        sp.setSelection(Math.max(0, Math.min(items.length - 1, selected)));
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                onPick.pick(position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        return sp;
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        checkUpdate(false);
        tripNow.removeCallbacks(tripTick);
        tripTick.run();
    }

    @Override
    protected void onPause() {
        super.onPause();
        tripNow.removeCallbacks(tripTick);
    }

    private boolean hasLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasNotifications() {
        return Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private void refresh() {
        boolean overlay = Settings.canDrawOverlays(this);
        status.setText((hasLocation() ? "✓" : "✗") + " 位置權限\n"
                + (overlay ? "✓" : "✗") + " 顯示在其他應用程式上層\n"
                + (OverlayService.running ? "懸浮視窗：執行中" : "懸浮視窗：未啟動"));
        if (OverlayService.running) toggle.setText("關閉懸浮視窗");
        else if (!hasLocation()) toggle.setText("第 1 步：允許位置權限");
        else if (!overlay) toggle.setText("第 2 步：允許顯示在其他 App 上層");
        else toggle.setText("啟動懸浮視窗");
    }

    private void onToggle() {
        if (OverlayService.running) {
            OverlayService.stop(this);
            OverlayService.running = false;
        } else if (!hasLocation()) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, 1);
        } else if (!Settings.canDrawOverlays(this)) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        } else {
            // Step counting is optional too: asked once, and the panel starts either way.
            if (Build.VERSION.SDK_INT >= 29 && !prefs.getBoolean("askedSteps", false)
                    && checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) {
                prefs.edit().putBoolean("askedSteps", true).apply();
                requestPermissions(new String[]{Manifest.permission.ACTIVITY_RECOGNITION}, 4);
                return;
            }
            // The notification only carries the "close" button; the panel works without it.
            if (!hasNotifications() && !prefs.getBoolean("askedNotif", false)) {
                prefs.edit().putBoolean("askedNotif", true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
                return;
            }
            OverlayService.start(this);
            status.postDelayed(this::refresh, 600);
        }
        refresh();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == 4) {
            onToggle(); // carry on to the next step
            return;
        }
        if (code == 2 && hasLocation() && Settings.canDrawOverlays(this)) {
            OverlayService.start(this);
            status.postDelayed(this::refresh, 600);
        }
        refresh();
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
}
