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
import android.view.ViewGroup;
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
    private boolean cameraAlert; // a camera warning is showing: the travel picture becomes a camera
    private float speedAvg = Float.NaN; // smoothed over roughly 20 s
    private long speedAvgAt, slowerSince;
    private double demLat = 999, demLon = 999;
    private long wxOkAt;
    private long tripSavedAt;
    private CameraDb.Camera section;

    // Diagnostics: the nearest camera and why it is or is not being warned about; cameras driven past.
    private String nearText = "";
    private final Map<CameraDb.Camera, String> lastWhy = new HashMap<>();
    private CameraDb.Camera lastPassed;
    private long testUntil;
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
                    if (cameraAlert) {
                        cameraAlert = false;
                        modeView.setText(MODE_ICON[mode]);
                    }
                }
                prevFix = null;
                if (modeAnim.isStarted()) restMode();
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
        instance = this;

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

    private LinearLayout col;
    private FrameLayout modeTrack;
    private TextView unitView, closeView;
    private GradientDrawable signBg;
    private float scale = 1f;

    private void showPanel() {
        // Size: pinch the window with two fingers. Older versions had three fixed sizes.
        float old = prefs.getInt("size", 1) == 0 ? 0.8f : prefs.getInt("size", 1) == 2 ? 1.3f : 1f;
        scale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, prefs.getFloat("scale", old)));

        int[] alphas = {0xE6, 0x8C, 0x40}; // solid, half, mostly see-through
        panelColor = (alphas[Math.max(0, Math.min(2, prefs.getInt("alpha", 1)))] << 24) | (COLOR_PANEL & 0xFFFFFF);
        panel = new FrameLayout(this);
        col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        panelBg = new GradientDrawable();
        panelBg.setColor(panelColor);
        panelBg.setStroke(dp(1), 0x66FFFFFF);
        panel.setBackground(panelBg);

        // Camera warning: speed-limit sign and distance. Hidden until a camera is ahead.
        alertRow = new LinearLayout(this);
        alertRow.setOrientation(LinearLayout.HORIZONTAL);
        alertRow.setGravity(Gravity.CENTER_VERTICAL);
        alertRow.setVisibility(View.GONE);
        limitView = text(15, Color.BLACK, true);
        limitView.setShadowLayer(0, 0, 0, 0);
        limitView.setGravity(Gravity.CENTER);
        signBg = new GradientDrawable();
        signBg.setShape(GradientDrawable.OVAL);
        signBg.setColor(Color.WHITE);
        limitView.setBackground(signBg);
        alertRow.addView(limitView, new LinearLayout.LayoutParams(dp(38), dp(38)));
        alertDistView = text(15, Color.WHITE, true);
        alertRow.addView(alertDistView);
        col.addView(alertRow);

        LinearLayout speedRow = new LinearLayout(this);
        speedRow.setOrientation(LinearLayout.HORIZONTAL);
        speedRow.setGravity(Gravity.BOTTOM);
        speedView = text(40, COLOR_TEXT, true);
        speedView.setText("--");
        speedRow.addView(speedView);
        unitView = text(12, COLOR_DIM, false);
        unitView.setText(" km/h");
        speedRow.addView(unitView);

        // Travel-mode picture: it travels across the free space to the right of the speed.
        modeTrack = new FrameLayout(this);
        modeView = text(28, COLOR_TEXT, false);
        modeView.setGravity(Gravity.CENTER);
        modeTrack.addView(modeView, new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM | Gravity.START));
        speedRow.addView(modeTrack, new LinearLayout.LayoutParams(0, dp(40), 1f));
        modeAnim = android.animation.ObjectAnimator.ofFloat(modeView, "translationX", 0f, 0f);
        modeAnim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        modeAnim.setRepeatMode(android.animation.ValueAnimator.RESTART);
        modeAnim.setInterpolator(new android.view.animation.LinearInterpolator());
        modeTrack.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol && modeAnim.isStarted()) runMode(modeAnim.getDuration());
        });
        col.addView(speedRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        infoView = text(14, COLOR_ACCENT, true);
        infoView.setText("定位中…");
        col.addView(infoView);
        panel.addView(col);

        // Close button, top right. A tap closes the window and stops the service.
        closeView = text(17, COLOR_TEXT, true);
        closeView.setText("✕");
        closeView.setGravity(Gravity.CENTER);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setShape(GradientDrawable.OVAL);
        closeBg.setColor(0x55FFFFFF);
        closeView.setBackground(closeBg);
        closeView.setContentDescription("關閉懸浮視窗");
        closeView.setOnClickListener(v -> stopSelf());
        panel.addView(closeView, new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP | Gravity.END));

        applyScale();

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
        if (dashboardVisible) panel.setVisibility(View.GONE);
        try {
            wm.addView(panel, lp);
        } catch (RuntimeException e) { // overlay permission was withdrawn
            panel = null;
            stopSelf();
        }
    }

    private static final float MIN_SCALE = 0.6f, MAX_SCALE = 3f;

    /** Every size in the window follows one factor, so a pinch resizes the whole thing. */
    private void applyScale() {
        float s = scale;
        col.setPadding(dp(10 * s), dp(8 * s), dp(34 * s), dp(8 * s)); // room on the right for the close button
        panelBg.setCornerRadius(dp(14 * s));
        size(limitView, 15 * s);
        signBg.setStroke(dp(4 * s), 0xFFE0242B);
        box(limitView, 38 * s, 0, 0);
        size(alertDistView, 15 * s);
        alertDistView.setPadding(dp(8 * s), 0, 0, 0);
        size(speedView, 40 * s);
        size(unitView, 12 * s);
        unitView.setPadding(0, 0, 0, dp(6 * s));
        size(infoView, 14 * s);
        size(closeView, 17 * s);
        box(closeView, 28 * s, 4 * s, 4 * s);
        size(modeView, 28 * s);
        ViewGroup.LayoutParams mp = modeView.getLayoutParams();
        mp.width = mp.height = dp(36 * s);
        modeView.setLayoutParams(mp);
        ViewGroup.LayoutParams tp = modeTrack.getLayoutParams();
        tp.height = dp(40 * s);
        modeTrack.setLayoutParams(tp);
        modeTrack.setMinimumWidth(dp(44 * s));
        if (modeAnim.isStarted()) runMode(modeAnim.getDuration());
    }

    /** (Re)starts the picture's trip across its track, right to left; one crossing takes the given time. */
    private void runMode(long crossingMs) {
        float travel = Math.max(0, modeTrack.getWidth() - dp(36 * scale));
        modeAnim.cancel();
        modeAnim.setFloatValues(travel, 0f);
        modeAnim.setDuration(crossingMs);
        modeAnim.start();
    }

    private void restMode() {
        modeAnim.cancel();
        modeView.setTranslationX(0);
    }

    private static void size(TextView t, float dp) {
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, dp);
    }

    private void box(View v, float sideDp, float topDp, float endDp) {
        ViewGroup.MarginLayoutParams p = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
        p.width = p.height = dp(sideDp);
        p.setMargins(0, dp(topDp), dp(endDp), 0);
        v.setLayoutParams(p);
    }

    /** One finger drags the window; two fingers pinch it bigger or smaller. Both are remembered. */
    private final class DragListener implements View.OnTouchListener {
        private int startX, startY;
        private float downX, downY, pinchSpan, pinchScale;
        private boolean pinching;

        private float span(MotionEvent e) {
            return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
        }

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startX = lp.x;
                    startY = lp.y;
                    downX = e.getRawX();
                    downY = e.getRawY();
                    pinching = false;
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    if (e.getPointerCount() == 2) {
                        pinching = true;
                        pinchSpan = Math.max(span(e), dp(20));
                        pinchScale = scale;
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (pinching) {
                        if (e.getPointerCount() >= 2) {
                            float next = Math.max(MIN_SCALE, Math.min(MAX_SCALE, pinchScale * span(e) / pinchSpan));
                            if (Math.abs(next - scale) >= 0.02f) {
                                scale = next;
                                applyScale();
                            }
                        }
                        return true; // no dragging until every finger is lifted
                    }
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
                    prefs.edit().putInt("x", lp.x).putInt("y", lp.y).putFloat("scale", scale).apply();
                    return true;
                default:
                    return true;
            }
        }
    }

    // ---------- the app's own page mirrors this window ----------

    /** The running service, for the app's own page to read from. Main thread only. */
    static OverlayService instance;
    private static boolean dashboardVisible;

    /** While the app's own page is on screen it shows the same figures, so the floating window steps aside. */
    static void setDashboardVisible(boolean visible) {
        dashboardVisible = visible;
        OverlayService s = instance;
        if (s != null && s.panel != null) s.panel.setVisibility(visible ? View.GONE : View.VISIBLE);
    }

    CharSequence speedText() { return speedView == null ? "--" : speedView.getText(); }
    CharSequence infoText() { return infoView == null ? "" : infoView.getText(); }
    CharSequence modeText() { return modeView == null ? "" : modeView.getText(); }
    boolean speeding() { return speedView != null && speedView.getCurrentTextColor() == COLOR_DANGER; }
    boolean alerting() { return alertRow != null && alertRow.getVisibility() == View.VISIBLE; }
    CharSequence alertLimit() { return limitView == null ? "" : limitView.getText(); }
    String nearText() { return nearText; }

    /** Shows and speaks a sample warning for a few seconds, to check that the window and the voice work. */
    void testAlert() {
        if (panel == null) return;
        testUntil = SystemClock.elapsedRealtime() + 6000;
        limitView.setText("50");
        alertDistView.setText("測試：平面道路照相\n500 公尺");
        alertRow.setVisibility(View.VISIBLE);
        panelBg.setColor(COLOR_WARN);
        say("測試。前方500 公尺平面道路測速照相，速限50");
        main.postDelayed(() -> {
            if (panel != null && section == null) {
                cameraAlert = false;
                modeView.setText(MODE_ICON[mode]);
                alertRow.setVisibility(View.GONE);
                panelBg.setColor(panelColor);
            }
        }, 6200);
    }

    CharSequence alertText() { return alertDistView == null ? "" : alertDistView.getText(); }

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
            hit = cameras.ahead(loc.getLatitude(), loc.getLongitude(), heading, prefs.getInt("alertDist", 500), Float.isNaN(speedAvg) ? kmh : speedAvg);
        }

        // Diagnostics, independent of the warning itself.
        CameraDb.Hit near = cameras.size() == 0 ? null : cameras.nearest(loc.getLatitude(), loc.getLongitude(), 2000);
        if (cameras.size() == 0) {
            nearText = "測速資料尚未載入";
        } else if (near == null) {
            nearText = "2 公里內沒有測速照相";
        } else {
            String why;
            if (Float.isNaN(kmh) || kmh < 15f) why = "時速未達 15";
            else if (Float.isNaN(heading)) why = "尚未取得行進方向";
            else if (mode == MODE_TRAIN || mode == MODE_PLANE) why = "判定為高鐵或飛機";
            else if (near.distance > prefs.getInt("alertDist", 500)) why = "還沒進入提醒距離";
            else why = CameraDb.why(near.cam, loc.getLatitude(), loc.getLongitude(), near.distance, heading, Float.isNaN(speedAvg) ? kmh : speedAvg);
            nearText = "最近的測速照相：" + CameraDb.formatDistance(near.distance) + "・" + near.cam.kind + "・速限 " + near.cam.limit
                    + "\n" + (why == null ? "✓ 提醒中" : "未提醒：" + why);
            if (near.distance <= 600 && !"在後方".equals(why)) lastWhy.put(near.cam, why == null ? "" : why);
            if (near.distance <= 120 && near.cam != lastPassed && trip != null && !Float.isNaN(kmh) && kmh >= 15f) {
                lastPassed = near.cam;
                Long at = warned.get(near.cam);
                boolean told = at != null && System.currentTimeMillis() - at < 3 * 60_000L;
                String note = lastWhy.get(near.cam);
                trip.passed(near.cam, told, told ? "" : note == null || note.isEmpty() ? "原因不明" : note);
            }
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
            alertDistView.setText(hit.cam.kind + (hit.cam.section ? "區間起點" : "照相") + "\n" + CameraDb.formatDistance(hit.distance));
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
            if (nowMs >= testUntil) { // a sample warning stays up for its few seconds
                alertRow.setVisibility(View.GONE);
                panelBg.setColor(panelColor);
            }
        }
        speedView.setTextColor(over ? COLOR_DANGER : COLOR_TEXT);

        // While a camera warning shows, a camera stands in for the walker / car; it comes back afterwards.
        boolean cam = alertRow.getVisibility() == View.VISIBLE;
        if (cam) {
            modeView.setText("\uD83D\uDCF7");
            if (modeAnim.isStarted()) restMode();
        } else if (cameraAlert) {
            modeView.setText(MODE_ICON[mode]);
        }
        cameraAlert = cam;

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
        if (cameraAlert) return; // the camera picture is showing instead
        modeView.setText(MODE_ICON[mode]);
        // The picture crosses its track while moving - quicker for faster vehicles - and rests when stopped.
        if (moving && mode != MODE_NONE) {
            long period = mode == MODE_WALK ? 4500 : mode == MODE_BIKE ? 3200 : mode == MODE_CAR ? 2200 : mode == MODE_TRAIN ? 1500 : 1100;
            if (modeAnim.getDuration() != period || !modeAnim.isStarted()) runMode(period);
        } else if (modeAnim.isStarted()) {
            restMode();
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
        say("前方" + CameraDb.formatDistance(hit.distance) + hit.cam.kind + (hit.cam.section ? "區間測速起點" : "測速照相") + "，速限" + hit.cam.limit);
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
        if (instance == this) instance = null;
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
