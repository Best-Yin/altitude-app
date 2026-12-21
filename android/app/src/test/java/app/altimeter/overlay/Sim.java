package app.altimeter.overlay;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Replays a made-up drive, one fix a second, through the warning engine and records what it said and showed. */
final class Sim {
    static final double LAT0 = 24.0, LON0 = 121.0;

    final AlertEngine engine;
    final List<String> said = new ArrayList<>();
    final List<AlertEngine.State> states = new ArrayList<>();
    final List<double[]> saidAt = new ArrayList<>(); // position at each spoken message
    double lat = LAT0, lon = LON0;
    long t = 1_000_000;
    int alertDist = 500;
    AlertEngine.State st = new AlertEngine.State();

    Sim(CameraDb db) {
        engine = new AlertEngine(db);
    }

    /** Drive on a compass heading at a steady speed, with a fix every second. */
    Sim drive(double heading, double kmh, int seconds) {
        for (int i = 0; i < seconds; i++) {
            double[] p = move(lat, lon, heading, kmh / 3.6);
            lat = p[0];
            lon = p[1];
            t += 1000;
            fix((float) kmh, (float) heading, 5f);
        }
        return this;
    }

    /** Stand still, still receiving fixes. */
    Sim stop(int seconds) {
        for (int i = 0; i < seconds; i++) {
            t += 1000;
            fix(0f, Float.NaN, 5f);
        }
        return this;
    }

    /** Drive with no signal at all (a tunnel): the engine only gets its once-a-second tick. */
    Sim driveBlind(double heading, double kmh, int seconds) {
        for (int i = 0; i < seconds; i++) {
            double[] p = move(lat, lon, heading, kmh / 3.6);
            lat = p[0];
            lon = p[1];
            t += 1000;
            st = engine.onTick(t);
            states.add(st);
        }
        return this;
    }

    /** One fix at an arbitrary place (drift). */
    Sim fixAt(double la, double lo, float kmh, float heading) {
        t += 1000;
        double keepLat = lat, keepLon = lon;
        lat = la;
        lon = lo;
        fix(kmh, heading, 5f);
        lat = keepLat;
        lon = keepLon;
        return this;
    }

    private void fix(float kmh, float heading, float accuracy) {
        AlertEngine.Fix f = new AlertEngine.Fix();
        f.lat = lat;
        f.lon = lon;
        f.kmh = kmh;
        f.heading = heading;
        f.accuracy = accuracy;
        f.t = t;
        st = engine.onFix(f, alertDist, true);
        states.add(st);
        for (String s : st.speech) {
            said.add(s);
            saidAt.add(new double[]{lat, lon});
        }
        st.speech.clear(); // a repeated state object (drift fix thrown out) must not speak twice
    }

    int count(String part) {
        int n = 0;
        for (String s : said) if (s.contains(part)) n++;
        return n;
    }

    static double[] move(double lat, double lon, double bearing, double metres) {
        double r = 6371000, d = metres / r, b = Math.toRadians(bearing), p1 = Math.toRadians(lat), l1 = Math.toRadians(lon);
        double p2 = Math.asin(Math.sin(p1) * Math.cos(d) + Math.cos(p1) * Math.sin(d) * Math.cos(b));
        double l2 = l1 + Math.atan2(Math.sin(b) * Math.sin(d) * Math.cos(p1), Math.cos(d) - Math.sin(p1) * Math.sin(p2));
        return new double[]{Math.toDegrees(p2), Math.toDegrees(l2)};
    }

    /** A camera record as the data file writes it. heading -1 means not stated. */
    static String cam(double[] at, int limit, int heading, String address, boolean section) {
        return String.format(Locale.US, "[%.7f,%.7f,%d,%s,\"%s\",%d]", at[0], at[1], limit,
                heading < 0 ? "null" : String.valueOf(heading), address, section ? 1 : 0);
    }

    static CameraDb db(String... cams) {
        try {
            CameraDb db = new CameraDb();
            db.parse(("{\"updated\":\"2026-01-01T00:00:00Z\",\"cams\":[" + String.join(",", cams) + "]}").getBytes("UTF-8"));
            return db;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A point this far north and east of the start. */
    static double[] at(double north, double east) {
        double[] p = move(LAT0, LON0, 0, north);
        return move(p[0], p[1], 90, east);
    }

    double northOf(double[] p) {
        double d = CameraDb.distance(p[0], p[1], lat, p[1]);
        return lat >= p[0] ? d : -d;
    }
}
