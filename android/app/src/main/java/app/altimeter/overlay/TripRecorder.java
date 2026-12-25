package app.altimeter.overlay;

import android.content.Context;
import android.location.Location;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * One trip = from starting the floating panel to closing it. Keeps the running statistics (time, distance,
 * average / highest / lowest speed) and the track, and stores each trip as a JSON file. Main thread only.
 */
final class TripRecorder {

    /** The trip being recorded, for the control panel to show. Null when the panel is not running. */
    static TripRecorder current;

    private static final float MOVING_KMH = 5f;   // below this the car counts as stopped
    private static final double MIN_TRIP_M = 200; // shorter outings are not kept

    final long startWall = System.currentTimeMillis();
    private long firstEl, lastEl, movingMs;
    private double dist;
    int steps = -1; // counted by the phone's step sensor since the trip began; -1 when unavailable
    private float max = Float.NaN, min = Float.NaN;
    private final JSONArray cams = new JSONArray(); // cameras passed: [address, limit, kind, warned 0/1, note]
    private final JSONArray pts = new JSONArray(); // [seconds since start, lat, lon, km/h, altitude m]
    private double lastLat = 999, lastLon = 999;
    private long lastPtEl;

    /** @param kmh current speed, NaN when unknown; @param step metres driven since the previous satellite fix */
    void add(Location loc, float kmh, float step, long nowEl) {
        if (firstEl == 0) firstEl = nowEl;
        long dt = lastEl == 0 ? 0 : Math.min(nowEl - lastEl, 5000);
        lastEl = nowEl;
        dist += step;
        boolean trusted = !Float.isNaN(kmh) && (!loc.hasAccuracy() || loc.getAccuracy() <= 30f);
        movingNow = trusted && kmh >= MOVING_KMH;
        if (movingNow) {
            movingMs += dt;
            if (Float.isNaN(max) || kmh > max) max = kmh;
            if (Float.isNaN(min) || kmh < min) min = kmh;
        }
        // Track point: every 10 m of movement, or every 30 s while standing.
        boolean far = lastLat > 900 || CameraDb.distance(lastLat, lastLon, loc.getLatitude(), loc.getLongitude()) >= 10;
        if (trusted && (far || nowEl - lastPtEl >= 30_000)) {
            try {
                JSONArray p = new JSONArray();
                p.put(Math.round((nowEl - firstEl) / 100.0) / 10.0);
                p.put(Math.round(loc.getLatitude() * 1e6) / 1e6);
                p.put(Math.round(loc.getLongitude() * 1e6) / 1e6);
                p.put(Math.round(kmh));
                p.put(loc.hasAltitude() ? Math.round(loc.getAltitude()) : JSONObject.NULL);
                pts.put(p);
            } catch (Exception ignored) {
                // a non-finite value: skip this point
            }
            lastLat = loc.getLatitude();
            lastLon = loc.getLongitude();
            lastPtEl = nowEl;
        }
    }

    private boolean movingNow;

    /** Whether the last fix showed us on the move. */
    boolean moving() {
        return movingNow;
    }

    /** Notes a camera we drove past, and whether a warning was given, so misses can be looked into afterwards. */
    void passed(CameraDb.Camera c, boolean warned, String note) {
        JSONArray r = new JSONArray();
        r.put(c.address).put(c.limit).put(c.kind).put(warned ? 1 : 0).put(note == null ? "" : note);
        cams.put(r);
    }

    boolean worthKeeping() {
        return dist >= MIN_TRIP_M && pts.length() >= 2;
    }

    JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            long ms = lastEl - firstEl;
            o.put("start", startWall);
            o.put("durationMs", ms);
            o.put("movingMs", movingMs);
            o.put("distanceM", Math.round(dist));
            if (ms > 0) o.put("avgKmh", Math.round(dist / (ms / 1000.0) * 36) / 10.0);
            if (movingMs > 0) o.put("movingAvgKmh", Math.round(dist / (movingMs / 1000.0) * 36) / 10.0);
            if (!Float.isNaN(max)) o.put("maxKmh", Math.round(max));
            if (!Float.isNaN(min)) o.put("minKmh", Math.round(min));
            if (steps >= 0) o.put("steps", steps);
            o.put("cams", cams);
            o.put("points", pts);
        } catch (Exception ignored) {
            // values above are always finite
        }
        return o;
    }

    // ---------- storage ----------

    static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "trips");
        d.mkdirs();
        return d;
    }

    File file(Context ctx) {
        return new File(dir(ctx), startWall + ".json");
    }

    static void write(File f, String json) {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return;
        }
        tmp.renameTo(f);
    }

    /** Saved trips, newest first. */
    static File[] list(Context ctx) {
        File[] fs = dir(ctx).listFiles((d, name) -> name.endsWith(".json"));
        if (fs == null) return new File[0];
        Arrays.sort(fs, (a, b) -> b.getName().compareTo(a.getName()));
        return fs;
    }

    static JSONObject read(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    // ---------- text ----------

    static String duration(long ms) {
        long s = ms / 1000, h = s / 3600, m = s % 3600 / 60;
        return h > 0 ? h + " 小時 " + m + " 分" : m + " 分 " + s % 60 + " 秒";
    }

    static String km(double m) {
        return String.format(Locale.US, "%.1f 公里", m / 1000);
    }

    static String when(long wall) {
        return new SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.TAIWAN).format(new Date(wall));
    }

    private static String num(JSONObject o, String key) {
        return o.has(key) ? String.valueOf(Math.round(o.optDouble(key))) : "--";
    }

    static String oneLine(JSONObject o) {
        return when(o.optLong("start")) + "　" + km(o.optDouble("distanceM")) + "　" + duration(o.optLong("durationMs"));
    }

    private static String camSummary(JSONObject o) {
        JSONArray cs = o.optJSONArray("cams");
        if (cs == null || cs.length() == 0) return "";
        int warned = 0;
        StringBuilder missed = new StringBuilder();
        for (int i = 0; i < cs.length(); i++) {
            JSONArray r = cs.optJSONArray(i);
            if (r == null) continue;
            if (r.optInt(3) == 1) {
                warned++;
            } else {
                missed.append("\n　✗ ").append(r.optString(2)).append(" 速限").append(r.optInt(1)).append("　").append(r.optString(0))
                        .append("\n　　").append(r.optString(4));
            }
        }
        return "\n經過測速照相　" + cs.length() + " 支，已提醒 " + warned + " 支" + (missed.length() > 0 ? "\n未提醒的：" + missed : "");
    }

    static String summary(JSONObject o) {
        long ms = o.optLong("durationMs"), moving = o.optLong("movingMs");
        return "出發時間　" + when(o.optLong("start"))
                + "\n花費時間　" + duration(ms) + "（行進 " + duration(moving) + "，停等 " + duration(Math.max(0, ms - moving)) + "）"
                + "\n行駛距離　" + km(o.optDouble("distanceM"))
                + "\n平均時速　" + num(o, "avgKmh") + " km/h（全程，含停等）"
                + "\n行進均速　" + num(o, "movingAvgKmh") + " km/h（不含停等）"
                + "\n最高時速　" + num(o, "maxKmh") + " km/h"
                + "\n最低時速　" + num(o, "minKmh") + " km/h（行進中，不計停車）"
                + (o.has("steps") ? "\n步數　　　" + o.optInt("steps") + " 步" : "")
                + camSummary(o);
    }
}
