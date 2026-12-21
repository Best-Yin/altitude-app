package app.altimeter.overlay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.Locale;

/** Trip records: the list of saved trips, or (with the "file" extra) one trip's statistics and its track on a map. */
public class TripActivity extends Activity {

    private int pad;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        pad = Math.round(20 * getResources().getDisplayMetrics().density);
        String name = getIntent().getStringExtra("file");
        if (name == null) return; // the list is built in onResume
        File f = new File(TripRecorder.dir(this), new File(name).getName());
        try {
            showTrip(f, TripRecorder.read(f));
        } catch (Exception e) {
            finish();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (getIntent().getStringExtra("file") == null) showList();
    }

    private TextView text(String s, float size, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout.LayoutParams wide() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void showList() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad * 2, pad, pad);
        col.addView(text("行程紀錄", 26, true));
        File[] files = TripRecorder.list(this);
        if (files.length == 0) {
            TextView none = text("還沒有紀錄。啟動懸浮視窗後開車，關閉視窗時會自動存成一筆行程。", 15, false);
            none.setPadding(0, pad, 0, 0);
            col.addView(none);
        }
        for (File f : files) {
            String label;
            try {
                label = TripRecorder.oneLine(TripRecorder.read(f));
            } catch (Exception e) {
                continue;
            }
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setText(label);
            b.setOnClickListener(v -> startActivity(new Intent(this, TripActivity.class).putExtra("file", f.getName())));
            col.addView(b, wide());
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(col);
        setContentView(scroll);
    }

    private void showTrip(File f, JSONObject trip) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad * 2, pad, pad / 2);
        col.addView(text("行程內容", 24, true));
        TextView stats = text(TripRecorder.summary(trip), 15, false);
        stats.setPadding(0, pad / 2, 0, pad / 2);
        stats.setLineSpacing(0, 1.25f);
        col.addView(stats);

        // The track, drawn on a map. Colour shows speed; tiles need a network connection.
        WebView web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setUserAgentString(web.getSettings().getUserAgentString() + " AltimeterOverlay");
        final String data = trip.toString();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                view.evaluateJavascript("showTrip(" + data + ")", null);
            }
        });
        web.loadUrl("file:///android_asset/trip.html");
        col.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        Button gmaps = new Button(this);
        gmaps.setAllCaps(false);
        gmaps.setText("在 Google 地圖開啟路線");
        gmaps.setOnClickListener(v -> openInGoogleMaps(trip));
        row.addView(gmaps, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button del = new Button(this);
        del.setText("刪除");
        del.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("刪除這筆行程紀錄？")
                .setPositiveButton("刪除", (d, w) -> {
                    f.delete();
                    finish();
                })
                .setNegativeButton("取消", null).show());
        row.addView(del);
        col.addView(row, wide());
        setContentView(col);
    }

    /** Google Maps cannot draw a recorded track, so it is given the start, the end and a few points in between. */
    private void openInGoogleMaps(JSONObject trip) {
        JSONArray pts = trip.optJSONArray("points");
        if (pts == null || pts.length() < 2) return;
        int n = pts.length(), via = Math.min(8, n - 2);
        StringBuilder way = new StringBuilder();
        for (int i = 1; i <= via; i++) {
            if (way.length() > 0) way.append('|');
            way.append(latLon(pts.optJSONArray((int) ((long) i * (n - 1) / (via + 1)))));
        }
        Uri.Builder u = Uri.parse("https://www.google.com/maps/dir/?api=1").buildUpon()
                .appendQueryParameter("origin", latLon(pts.optJSONArray(0)))
                .appendQueryParameter("destination", latLon(pts.optJSONArray(n - 1)))
                .appendQueryParameter("travelmode", "driving");
        if (way.length() > 0) u.appendQueryParameter("waypoints", way.toString());
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u.build()));
        } catch (RuntimeException ignored) {
            // no app can open the link
        }
    }

    private static String latLon(JSONArray p) {
        return String.format(Locale.US, "%.6f,%.6f", p.optDouble(1), p.optDouble(2));
    }
}
