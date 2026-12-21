package app.altimeter.overlay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Keeps reading GPS in the foreground and draws a small draggable panel over other apps (e.g. a map). */
public class OverlayService extends Service implements LocationListener {

    static final String ACTION_STOP = "app.altimeter.overlay.STOP";
    static final String PREFS = "settings";
    static volatile boolean running = false;

    private static final String CHANNEL = "overlay";
    private static final int COLOR_PANEL = 0xE60B1220, COLOR_WARN = 0xF07A4A00, COLOR_OVER = 0xF0A01216;
    private static final int COLOR_TEXT = 0xFFEEF3FB, COLOR_DIM = 0xFF9FB0CC, COLOR_ACCENT = 0xFF4FD1C5, COLOR_DANGER = 0xFFFF6B6B;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    // Height conversion gets its own thread so it never waits behind a slow weather request.
    private final ExecutorService altIo = Executors.newSingleThreadExecutor();
    private final ExecutorService tripIo = Executors.newSingleThreadExecutor();
    private final CameraDb cameras = new CameraDb();
    private final Map<CameraDb.Camera, Long> warned = new HashMap<>();

    private SharedPreferences prefs;
    private WindowManager wm;
    private WindowManager.LayoutParams lp;
    private FrameLayout panel; // the floating window
    private LinearLayout alertRow;
    private GradientDrawable panelBg;
    private TextView speedView, infoView, limitView, alertDistView;
    private LocationManager lm;
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean started;

    private static final long STALE_MS = 4000;      // no fresh fix for this long: stop showing a speed
    private static final long GPS_PRIORITY_MS = 3000; // satellite fixes win over fused/network ones this recent

    private Location prevFix;
    private long lastFixAt, lastGpsAt; // SystemClock.elapsedRealtime()
    private boolean altBusy;

    // Section (average-speed) enforcement: set while driving through a zone.
    private static final double SECTION_ENTER_M = 120;     // this close to the zone's point counts as entering
    private static final double SECTION_FALLBACK_M = 5000; // zones whose length the data does not state
    private TripRecorder trip;
    private int panelColor = COLOR_PANEL; // background with the transparency chosen in the settings

    // Step counter: the sensor reports steps since the phone booted, so the first reading is the trip's zero.
    private android.hardware.SensorManager sensors;
    private float stepBase = -1;
    private final android.hardware.SensorEventListener stepListener = new android.hardware.SensorEventListener() {
        @Override
        public void onSensorChanged(android.hardware.SensorEvent e) {
            if (stepBase < 0) stepBase = e.values[0];
            if (trip != null) trip.steps = Math.max(0, Math.round(e.values[0] - stepBase));
        }

        @Override
        public void onAccuracyChanged(android.hardware.Sensor sensor, int accuracy) {
        }
    };

    // How we are travelling, guessed from the sustained speed: shown as a small moving picture.
    private static final int MODE_NONE = 0, MODE_WALK = 1, MODE_BIKE = 2, MODE_CAR = 3, MODE_TRAIN = 4, MODE_PLANE = 5;
    private static final String[] MODE_ICON = {"", "\uD83D\uDEB6", "\uD83D\uDEB4", "\uD83D\uDE97", "\uD83D\uDE84", "\u2708\uFE0F"};
    private static final long MODE_DOWN_MS = 120_000; // a slower mode must last this long (a car in a jam stays a car)
    private TextView modeView;
    private android.animation.ObjectAnimator modeAnim;
    private int mode = MODE_NONE;
    private float speedAvg = Float.NaN; // smoothed over roughly 20 s
    private long speedAvgAt, slowerSince;
    private double demLat = 999, demLon = 999;
    private long wxOkAt;
    private long tripSavedAt;
    private CameraDb.Camera section;
    private double sectionDist; // metres driven since entering
    private long sectionStart;  // SystemClock.elapsedRealtime()
    private Object altConverter; // android.location.altitude.AltitudeConverter, API 34+; used on altIo only
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (panel != null && lastFixAt != 0 && SystemClock.elapsedRealtime() - lastFixAt > STALE_MS) {
                speedView.setText("--");
                speedView.setTextColor(COLOR_TEXT);
                if (section == null) {
                    alertRow.setVisibility(View.GONE);
                    panelBg.setColor(panelColor);
                }
                prevFix = null;
                if (modeAnim.isStarted()) {
                    modeAnim.cancel();
                    modeView.setTranslationY(0);
                }
            }
            main.postDelayed(this, 1000);
        }
    };
    private float heading = Float.NaN;
    private Double mslAlt, demAlt, temperature;
    private double wxLat, wxLon;
    private long wxTime;
    private boolean wxBusy;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (started) return START_STICKY;

        boolean located = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        if (!located || !Settings.canDrawOverlays(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        try {
            startInForeground();
        } catch (RuntimeException e) { // the system refused a foreground start
            stopSelf();
            return START_NOT_STICKY;
        }
        started = true;
        running = true;

        io.execute(() -> {
            try {
                cameras.load(this);
            } catch (Exception ignored) {
                // the panel still shows speed, altitude and temperature without camera data
            }
        });
        tts = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS) return;
            tts.setLanguage(Locale.TAIWAN);
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            ttsReady = true;
        });
        showPanel();
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        trip = new TripRecorder();
        TripRecorder.current = trip;
        boolean mayCount = Build.VERSION.SDK_INT < 29
                || checkSelfPermission(android.Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED;
        sensors = (android.hardware.SensorManager) getSystemService(SENSOR_SERVICE);
        android.hardware.Sensor counter = sensors == null ? null : sensors.getDefaultSensor(android.hardware.Sensor.TYPE_STEP_COUNTER);
        if (mayCount && counter != null) {
            sensors.registerListener(stepListener, counter, android.hardware.SensorManager.SENSOR_DELAY_NORMAL);
        }
        startLocation();
        main.postDelayed(watchdog, 1000);
        return START_STICKY;
    }

    /**
     * Satellite fixes alone can take 10-30 s to appear after a cold start. The fused provider (what map apps
     * use) answers within a second or two, so both are requested; satellite fixes take priority once they flow.
     */
    private void startLocation() {
        boolean any = false;
        any |= request(LocationManager.GPS_PROVIDER);
        if (Build.VERSION.SDK_INT >= 31) any |= request(LocationManager.FUSED_PROVIDER);
        any |= request(LocationManager.NETWORK_PROVIDER);
        if (!any) {
            infoView.setText("無法使用定位");
            return;
        }
        // Show height and temperature right away from the most recent known position.
        Location best = null;
        for (String p : lm.getProviders(true)) {
            try {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getElapsedRealtimeNanos() > best.getElapsedRealtimeNanos())) best = l;
            } catch (SecurityException | IllegalArgumentException ignored) {
                // this provider is not available to us
            }
        }
        if (best != null && ageMs(best) < 2 * 60_000L) {
            refreshAltitude(best);
            refreshWeather(best.getLatitude(), best.getLongitude());
            renderInfo(best);
        }
    }

    private boolean request(String provider) {
        try {
            if (!lm.getAllProviders().contains(provider)) return false;
            if (Build.VERSION.SDK_INT >= 31) {
                android.location.LocationRequest req = new android.location.LocationRequest.Builder(1000)
                        .setQuality(android.location.LocationRequest.QUALITY_HIGH_ACCURACY)
                        .setMinUpdateIntervalMillis(0)
                        .setMinUpdateDistanceMeters(0)
                        .setMaxUpdateDelayMillis(0) // never batch: deliver every fix immediately
                        .build();
                lm.requestLocationUpdates(provider, req, getMainExecutor(), this);
            } else {
                lm.requestLocationUpdates(provider, 1000, 0, this, Looper.getMainLooper());
            }
            return true;
        } catch (SecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    private static long ageMs(Location loc) {
        return (SystemClock.elapsedRealtimeNanos() - loc.getElapsedRealtimeNanos()) / 1_000_000L;
    }

    private void startInForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "懸浮視窗", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, OverlayService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("B Speed 執行中")
                .setContentText("顯示時速、海拔、氣溫與測速提醒")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "關閉", stop).build())
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(1, n);
        }
    }

    // ---------- panel ----------

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView text(float sizeDp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setShadowLayer(dp(3), 0, dp(1), 0xE6000000); // keeps text readable over a see-through panel
        return t;
    }

    private void showPanel() {
        float s = prefs.getInt("size", 1) == 0 ? 0.8f : prefs.getInt("size", 1) == 2 ? 1.3f : 1f;

        int[] alphas = {0xE6, 0x8C, 0x40}; // solid, half, mostly see-through
        panelColor = (alphas[Math.max(0, Math.min(2, prefs.getInt("alpha", 1)))] << 24) | (COLOR_PANEL & 0xFFFFFF);
        panel = new FrameLayout(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(10 * s), dp(8 * s), dp(34 * s), dp(8 * s)); // room on the right for the close button
        panelBg = new GradientDrawable();
        panelBg.setCornerRadius(dp(14 * s));
        panelBg.setColor(panelColor);
        panelBg.setStroke(dp(1), 0x66FFFFFF);
        panel.setBackground(panelBg);

        // Camera warning: speed-limit sign and distance. Hidden until a camera is ahead.
        alertRow = new LinearLayout(this);
        alertRow.setOrientation(LinearLayout.HORIZONTAL);
        alertRow.setGravity(Gravity.CENTER_VERTICAL);
        alertRow.setVisibility(View.GONE);
        limitView = text(15 * s, Color.BLACK, true);
        limitView.setShadowLayer(0, 0, 0, 0);
        limitView.setGravity(Gravity.CENTER);
        GradientDrawable sign = new GradientDrawable();
        sign.setShape(GradientDrawable.OVAL);
        sign.setColor(Color.WHITE);
        sign.setStroke(dp(4 * s), 0xFFE0242B);
        limitView.setBackground(sign);
        alertRow.addView(limitView, new LinearLayout.LayoutParams(dp(38 * s), dp(38 * s)));
        alertDistView = text(15 * s, Color.WHITE, true);
        alertDistView.setPadding(dp(8 * s), 0, 0, 0);
        alertRow.addView(alertDistView);
        col.addView(alertRow);

        LinearLayout speedRow = new LinearLayout(this);
        speedRow.setOrientation(LinearLayout.HORIZONTAL);
        speedRow.setGravity(Gravity.BOTTOM);
        speedView = text(40 * s, COLOR_TEXT, true);
        speedView.setText("--");
        speedRow.addView(speedView);
        TextView unit = text(12 * s, COLOR_DIM, false);
        unit.setText(" km/h");
        unit.setPadding(0, 0, 0, dp(6 * s));
        speedRow.addView(unit);
        col.addView(speedRow);

        infoView = text(14 * s, COLOR_ACCENT, true);
        infoView.setText("定位中…");
        col.addView(infoView);
        panel.addView(col);

        // Close button, top right. A tap closes the window and stops the service.
        TextView close = text(17 * s, COLOR_TEXT, true);
        close.setText("✕");
        close.setGravity(Gravity.CENTER);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setShape(GradientDrawable.OVAL);
        closeBg.setColor(0x55FFFFFF);
        close.setBackground(closeBg);
        close.setContentDescription("關閉懸浮視窗");
        close.setOnClickListener(v -> stopSelf());
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(28 * s), dp(28 * s), Gravity.TOP | Gravity.END);
        clp.setMargins(0, dp(4 * s), dp(4 * s), 0);
        panel.addView(close, clp);

        // Travel-mode picture under the close button.
        modeView = text(20 * s, COLOR_TEXT, false);
        modeView.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(dp(30 * s), dp(30 * s), Gravity.TOP | Gravity.END);
        mlp.setMargins(0, dp(36 * s), dp(3 * s), 0);
        panel.addView(modeView, mlp);
        modeAnim = android.animation.ObjectAnimator.ofFloat(modeView, "translationY", 0f, -dp(4 * s));
        modeAnim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        modeAnim.setRepeatMode(android.animation.ValueAnimator.REVERSE);

        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = prefs.getInt("x", dp(12));
        lp.y = prefs.getInt("y", dp(120));
        panel.setOnTouchListener(new DragListener());
        try {
            wm.addView(panel, lp);
        } catch (RuntimeException e) { // overlay permission was withdrawn
            panel = null;
            stopSelf();
        }
    }

    /** Drag to move; the position is remembered. */
    private final class DragListener implements View.OnTouchListener {
        private int startX, startY;
        private float downX, downY;

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startX = lp.x;
                    startY = lp.y;
                    downX = e.getRawX();
                    downY = e.getRawY();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    lp.x = startX + Math.round(e.getRawX() - downX);
                    lp.y = startY + Math.round(e.getRawY() - downY);
                    try {
                        wm.updateViewLayout(panel, lp);
                    } catch (RuntimeException ignored) {
                        // view already removed
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    prefs.edit().putInt("x", lp.x).putInt("y", lp.y).apply();
                    return true;
                default:
                    return false;
            }
        }
    }

    // ---------- location ----------

    @Override
    public void onLocationChanged(Location loc) {
        if (panel == null) return;
        if (ageMs(loc) > STALE_MS) return; // delivered late: showing it would lag behind the car

        long nowMs = SystemClock.elapsedRealtime();
        boolean gps = LocationManager.GPS_PROVIDER.equals(loc.getProvider());
        if (gps) lastGpsAt = nowMs;
        else if (lastGpsAt != 0 && nowMs - lastGpsAt < GPS_PRIORITY_MS) return;
        lastFixAt = nowMs;

        // Speed and heading: from the receiver when it reports them, otherwise from the previous satellite fix.
        float kmh = Float.NaN;
        float brg = Float.NaN;
        float step = 0; // metres since the previous satellite fix
        if (loc.hasSpeed()) kmh = loc.getSpeed() * 3.6f;
        if (loc.hasBearing()) brg = loc.getBearing();
        if (!gps) {
            // Cell/Wi-Fi positions jump around too much to derive a speed from.
        } else if (prevFix != null && LocationManager.GPS_PROVIDER.equals(prevFix.getProvider())) {
            float dt = (loc.getElapsedRealtimeNanos() - prevFix.getElapsedRealtimeNanos()) / 1e9f;
            float d = prevFix.distanceTo(loc);
            if (dt >= 0.5f && dt <= 10f) {
                if (d > Math.max(2f, loc.getAccuracy() / 4f)) step = d;
                if (Float.isNaN(kmh)) kmh = d > Math.max(3f, loc.getAccuracy() / 4f) ? d / dt * 3.6f : 0f;
                if (Float.isNaN(brg) && d > 5f) brg = prevFix.bearingTo(loc);
            }
        }
        prevFix = loc;
        if (!Float.isNaN(brg) && !Float.isNaN(kmh) && kmh >= 5f) heading = (brg + 360f) % 360f;

        speedView.setText(Float.isNaN(kmh) ? "--" : String.valueOf(Math.round(kmh)));

        // Trip record: statistics and track; written to disk every minute so a crash loses little.
        if (trip != null && (gps || loc.hasSpeed())) {
            trip.add(loc, kmh, step, nowMs);
            if (nowMs - tripSavedAt > 60_000L) saveTrip();
        }

        // Camera ahead: only while driving toward it.
        CameraDb.Hit hit = null;
        updateMode(loc, kmh, nowMs);
        if (!Float.isNaN(kmh) && kmh >= 15f && !Float.isNaN(heading) && mode != MODE_TRAIN && mode != MODE_PLANE) {
            hit = cameras.ahead(loc.getLatitude(), loc.getLongitude(), heading, prefs.getInt("alertDist", 500));
        }

        // Section enforcement: entering at the zone's point, then average speed until its length is driven.
        if (section != null) {
            sectionDist += step;
            double len = section.sectionLen > 0 ? section.sectionLen : SECTION_FALLBACK_M;
            if (sectionDist >= len) {
                if (section.sectionLen > 0) say("區間測速結束");
                section = null;
            } else if (nowMs - sectionStart > 30 * 60_000L) {
                section = null; // parked or left the road
            }
        }
        if (hit != null && hit.cam.section && hit.cam != section && hit.distance <= SECTION_ENTER_M) {
            section = hit.cam;
            sectionDist = 0;
            sectionStart = nowMs;
            warned.put(section, System.currentTimeMillis());
            say("進入區間測速路段，速限" + section.limit
                    + (section.sectionLen > 0 ? "，全長" + CameraDb.formatDistance(section.sectionLen) : ""));
        }
        if (hit != null && hit.cam == section) hit = null; // already inside it

        boolean over;
        if (hit != null) {
            over = kmh > hit.cam.limit;
            limitView.setText(String.valueOf(hit.cam.limit));
            alertDistView.setText((hit.cam.section ? "區間起點 " : "固定照相 ") + CameraDb.formatDistance(hit.distance));
            alertRow.setVisibility(View.VISIBLE);
            panelBg.setColor(over ? COLOR_OVER : COLOR_WARN);
            announce(hit);
        } else if (section != null) {
            double secs = (nowMs - sectionStart) / 1000.0;
            double avg = secs >= 3 ? sectionDist / secs * 3.6 : (Float.isNaN(kmh) ? 0 : kmh);
            over = avg > section.limit;
            limitView.setText(String.valueOf(section.limit));
            alertDistView.setText("區間測速中 均速 " + Math.round(avg)
                    + (section.sectionLen > 0 ? "\n剩 " + CameraDb.formatDistance(Math.max(0, section.sectionLen - sectionDist)) : ""));
            alertRow.setVisibility(View.VISIBLE);
            panelBg.setColor(over ? COLOR_OVER : COLOR_WARN);
        } else {
            over = false;
            alertRow.setVisibility(View.GONE);
            panelBg.setColor(panelColor);
        }
        speedView.setTextColor(over ? COLOR_DANGER : COLOR_TEXT);

        refreshAltitude(loc);
        refreshWeather(loc.getLatitude(), loc.getLongitude());
        renderInfo(loc);
    }

    private void updateMode(Location loc, float kmh, long nowMs) {
        if (Float.isNaN(kmh)) return;
        float dt = speedAvgAt == 0 ? 0 : Math.min((nowMs - speedAvgAt) / 1000f, 10f);
        speedAvgAt = nowMs;
        speedAvg = Float.isNaN(speedAvg) ? kmh : speedAvg + (kmh - speedAvg) * Math.min(1f, dt / 20f);

        boolean moving = speedAvg >= 1.5f;
        if (moving) {
            // High and fast can only be an aircraft; otherwise the speed band decides.
            boolean high = loc.hasAltitude() && loc.getAltitude() > 3500;
            int guess = speedAvg >= 330 || (high && speedAvg >= 150) ? MODE_PLANE
                    : speedAvg >= 160 ? MODE_TRAIN
                    : speedAvg >= 30 ? MODE_CAR
                    : speedAvg >= 8 ? MODE_BIKE : MODE_WALK;
            if (guess >= mode) {
                mode = guess;
                slowerSince = 0;
            } else {
                if (slowerSince == 0) slowerSince = nowMs;
                if (nowMs - slowerSince >= MODE_DOWN_MS) {
                    mode = guess;
                    slowerSince = 0;
                }
            }
        }
        modeView.setText(MODE_ICON[mode]);
        // The picture bobs while moving - quicker for faster vehicles - and rests when stopped.
        if (moving && mode != MODE_NONE) {
            long period = mode == MODE_WALK ? 450 : mode == MODE_BIKE ? 350 : mode == MODE_CAR ? 250 : 180;
            if (modeAnim.getDuration() != period || !modeAnim.isStarted()) {
                modeAnim.cancel();
                modeAnim.setDuration(period);
                modeAnim.start();
            }
        } else if (modeAnim.isStarted()) {
            modeAnim.cancel();
            modeView.setTranslationY(0);
        }
    }

    private void saveTrip() {
        tripSavedAt = SystemClock.elapsedRealtime();
        if (trip == null || !trip.worthKeeping()) return;
        final java.io.File f = trip.file(this);
        final String json = trip.toJson().toString();
        tripIo.execute(() -> TripRecorder.write(f, json));
    }

    private void announce(CameraDb.Hit hit) {
        long now = System.currentTimeMillis();
        Long last = warned.get(hit.cam);
        if (last != null && now - last < 3 * 60_000L) return;
        warned.put(hit.cam, now);
        say("前方" + CameraDb.formatDistance(hit.distance) + (hit.cam.section ? "區間測速起點" : "固定式測速照相") + "，速限" + hit.cam.limit);
    }

    private void say(String msg) {
        if (!ttsReady || !prefs.getBoolean("voice", true)) return;
        tts.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "cam");
    }

    /** GPS height is above the ellipsoid; Android 14+ can convert it to height above sea level on the device. */
    private void refreshAltitude(Location loc) {
        if (!loc.hasAltitude()) return;
        if (Build.VERSION.SDK_INT < 34) return;
        if (loc.hasMslAltitude()) {
            mslAlt = loc.getMslAltitudeMeters();
            return;
        }
        if (altBusy) return; // one conversion at a time; the next fix is a second away
        altBusy = true;
        final Location copy = new Location(loc);
        altIo.execute(() -> {
            Double v = null;
            try {
                if (altConverter == null) altConverter = new android.location.altitude.AltitudeConverter();
                ((android.location.altitude.AltitudeConverter) altConverter).addMslAltitudeToLocation(this, copy);
                if (copy.hasMslAltitude()) v = copy.getMslAltitudeMeters();
            } catch (Exception | LinkageError ignored) {
                // fall back to terrain height or raw GPS height
            }
            final Double r = v;
            main.post(() -> {
                altBusy = false;
                if (r != null) mslAlt = r;
            });
        });
    }

    private void renderInfo(Location loc) {
        // Satellite height first (works with no network, also in the air). The terrain height from the network
        // only replaces a raw satellite height when it was fetched for this spot and we are clearly on the ground.
        Double gpsAlt = loc.hasAltitude() ? Double.valueOf(loc.getAltitude()) : null;
        boolean demHere = demAlt != null && CameraDb.distance(loc.getLatitude(), loc.getLongitude(), demLat, demLon) < 1500;
        Double alt;
        if (mslAlt != null && gpsAlt != null) alt = mslAlt;
        else if (demHere && (gpsAlt == null || Math.abs(gpsAlt - demAlt) < 100)) alt = demAlt;
        else alt = gpsAlt;
        // Ground temperature means nothing in the air, nor when it is old.
        boolean tempOk = temperature != null && mode != MODE_PLANE && SystemClock.elapsedRealtime() - wxOkAt < 30 * 60_000L;
        StringBuilder sb = new StringBuilder();
        sb.append("▲ ").append(alt == null ? "--" : String.valueOf(Math.round(alt))).append(" m");
        if (tempOk) sb.append("   ").append(String.format(Locale.US, "%.1f", temperature)).append("°C");
        if (trip != null && trip.steps >= 0 && (mode == MODE_WALK || mode == MODE_NONE)) {
            sb.append("\n\uD83D\uDC63 ").append(trip.steps).append(" 步");
        }
        infoView.setText(sb);
    }

    // ---------- weather and terrain height (Open-Meteo, worldwide) ----------

    private void refreshWeather(final double lat, final double lon) {
        long now = System.currentTimeMillis();
        if (wxBusy) return;
        if (wxTime != 0 && now - wxTime < 10 * 60_000L && CameraDb.distance(lat, lon, wxLat, wxLon) < 1000) return;
        if (wxTime != 0 && now - wxTime < 30_000L) return; // do not hammer the server after a failure
        wxBusy = true;
        wxTime = now;
        wxLat = lat;
        wxLon = lon;
        io.execute(() -> {
            Double temp = null, dem = null;
            try {
                JSONObject o = getJson(String.format(Locale.US,
                        "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m", lat, lon));
                temp = o.getJSONObject("current").getDouble("temperature_2m");
            } catch (Exception ignored) {
                // keep the last value
            }
            try {
                JSONObject o = getJson(String.format(Locale.US,
                        "https://api.open-meteo.com/v1/elevation?latitude=%.5f&longitude=%.5f", lat, lon));
                dem = o.getJSONArray("elevation").getDouble(0);
            } catch (Exception ignored) {
                // keep the last value
            }
            final Double t = temp, d = dem;
            main.post(() -> {
                wxBusy = false;
                if (t != null) {
                    temperature = t;
                    wxOkAt = SystemClock.elapsedRealtime();
                }
                if (d != null) {
                    demAlt = d;
                    demLat = lat;
                    demLon = lon;
                }
                if (t == null && d == null) wxLat = wxLon = 999; // offline: try again after the short back-off
            });
        });
    }

    private static JSONObject getJson(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } finally {
            c.disconnect();
        }
    }

    // ---------- lifecycle ----------

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
        if (infoView != null) infoView.setText("請開啟定位");
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public void onDestroy() {
        running = false;
        main.removeCallbacks(watchdog);
        if (modeAnim != null) modeAnim.cancel();
        if (sensors != null) sensors.unregisterListener(stepListener);
        saveTrip();
        tripIo.shutdown(); // lets the final save finish
        if (TripRecorder.current == trip) TripRecorder.current = null;
        if (lm != null) lm.removeUpdates(this);
        if (panel != null && wm != null) {
            try {
                wm.removeView(panel);
            } catch (RuntimeException ignored) {
                // already gone
            }
        }
        if (tts != null) tts.shutdown();
        io.shutdownNow();
        altIo.shutdownNow();
        super.onDestroy();
    }

    static void start(Context ctx) {
        ctx.startForegroundService(new Intent(ctx, OverlayService.class));
    }

    static void stop(Context ctx) {
        ctx.stopService(new Intent(ctx, OverlayService.class));
    }
}
