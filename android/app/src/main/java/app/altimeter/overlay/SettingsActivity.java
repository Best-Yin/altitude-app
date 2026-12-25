package app.altimeter.overlay;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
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

/** Settings, kept off the main page: voice, alert distance, transparency, Google Maps link, updates. */
public class SettingsActivity extends Activity {

    private static final int[] DISTANCES = {300, 500, 1000};
    private static final String[] DISTANCE_LABELS = {"300 公尺", "500 公尺", "1 公里"};

    private SharedPreferences prefs;
    private Button link;
    private int pad;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences(OverlayService.PREFS, MODE_PRIVATE);
        pad = Math.round(20 * getResources().getDisplayMetrics().density);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad * 2, pad, pad);

        TextView title = new TextView(this);
        title.setText("設定");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        Switch voice = new Switch(this);
        voice.setText("語音提醒");
        voice.setTextSize(16);
        voice.setPadding(0, pad, 0, pad / 2);
        voice.setChecked(prefs.getBoolean("voice", true));
        voice.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean("voice", on).apply());
        col.addView(voice);

        col.addView(label("測速提醒距離"));
        int distIndex = 1;
        for (int i = 0; i < DISTANCES.length; i++) if (DISTANCES[i] == prefs.getInt("alertDist", 500)) distIndex = i;
        col.addView(spinner(DISTANCE_LABELS, distIndex, i -> prefs.edit().putInt("alertDist", DISTANCES[i]).apply()));

        col.addView(label("懸浮視窗透明度（變更後請關閉再重新啟動懸浮視窗）"));
        col.addView(spinner(new String[]{"不透明", "半透明", "高透明"}, prefs.getInt("alpha", 1), i -> prefs.edit().putInt("alpha", i).apply()));

        col.addView(label("懸浮視窗大小：用兩隻手指在視窗上張開或捏合即可調整。"));

        link = button("", v -> {
            try {
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            } catch (RuntimeException ignored) {
                // no such settings page on this phone
            }
        });
        col.addView(link, wide(pad));

        col.addView(button("測試測速提醒（畫面與語音）", v -> {
            OverlayService s = OverlayService.instance;
            if (s == null) {
                android.widget.Toast.makeText(this, "請先回主畫面啟動 B Speed", android.widget.Toast.LENGTH_LONG).show();
            } else {
                s.testAlert();
                android.widget.Toast.makeText(this, "已送出測試提醒：請聽語音，並回主畫面或看懸浮視窗", android.widget.Toast.LENGTH_LONG).show();
            }
        }), wide(0));
        col.addView(button("重新查看使用說明", v -> startActivity(new Intent(this, SetupActivity.class))), wide(0));
        col.addView(button("檢查更新（目前版本 " + Updater.installedName(this) + "）", v -> {
            startActivity(new Intent(this, MainActivity.class).putExtra("checkUpdate", true)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
        }), wide(0));

        TextView note = label("測速資料：內政部警政署「測速執法設置點」（政府資料開放平臺 7320），僅含固定式。"
                + "氣象與地形高度：Open-Meteo。提醒僅供參考，請依現場標誌行駛。");
        note.setPadding(0, pad, 0, 0);
        note.setTextSize(12);
        col.addView(note);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(col);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        link.setText(Perms.mapsLink(this) ? "Google 地圖連動：已開啟（點此可關閉）" : "Google 地圖連動：未開啟（點此開啟）");
    }

    private LinearLayout.LayoutParams wide(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = top;
        return p;
    }

    private Button button(String s, View.OnClickListener on) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(s);
        b.setOnClickListener(on);
        return b;
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(15);
        t.setPadding(0, pad / 2, 0, 6);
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
}
