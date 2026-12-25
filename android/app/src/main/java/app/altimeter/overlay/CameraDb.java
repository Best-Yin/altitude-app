package app.altimeter.overlay;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Fixed speed cameras in Taiwan (National Police Agency open data), and the "is one ahead of me" test. */
final class CameraDb {

    static final class Camera {
        double lat, lon;
        int limit;
        int heading = -1; // travel direction the camera watches, degrees; -1 when unknown
        String address;
        boolean section;  // average-speed (section) enforcement
        String kind;      // which sort of road it stands on, in words, for the warning
        boolean mainline; // on a national freeway's own lanes, not a ramp
        boolean fast;     // on a freeway, expressway or elevated road, judging by the address
        double sectionLen; // metres, when the record states one length for the zone; 0 when unknown or ambiguous
        boolean both;      // the record says it covers both directions (as opposed to: direction not stated)
        Zone[] zones = new Zone[0]; // section enforcement: every kilometre-post range the address states
        Approach[] approaches = new Approach[0]; // the road leading to it, per direction watched; empty when not mapped
        double baseLat, baseLon;   // the position as officially stated; the approach lines are measured from it

        /**
         * Where we are on the road leading to this camera: {metres still to drive, metres off the line,
         * clearance of that line}. Null when this position and heading are not on any approach to it.
         */
        double[] onApproach(double atLat, double atLon, float ourHeading) {
            if (Float.isNaN(ourHeading)) return null;
            double px = (atLon - baseLon) * 111320.0 * Math.cos(Math.toRadians(baseLat));
            double py = (atLat - baseLat) * 110540.0;
            double[] best = null;
            for (Approach a : approaches) {
                int n = a.x.length;
                for (int i = 0; i < n - 1; i++) {
                    double dx = a.x[i + 1] - a.x[i], dy = a.y[i + 1] - a.y[i];
                    double l2 = dx * dx + dy * dy;
                    if (l2 == 0) continue;
                    double t = ((px - a.x[i]) * dx + (py - a.y[i]) * dy) / l2;
                    if (i == n - 2 && t > 1) continue; // already beyond the camera
                    t = Math.max(0, Math.min(1, t));
                    double off = Math.hypot(px - a.x[i] - t * dx, py - a.y[i] - t * dy);
                    if (off > Approach.REACH_M) continue;
                    double along = (Math.toDegrees(Math.atan2(dx, dy)) + 360) % 360;
                    if (angleDiff(ourHeading, along) > Approach.TURN_DEG) continue; // crossing it, or going the other way
                    double left = a.cum[n - 1] - a.cum[i] - t * Math.sqrt(l2);
                    // The closest line wins; where lines run together (two ways in to the same camera), the shorter.
                    if (best != null && (off > best[1] + 5 || (off > best[1] - 5 && left >= best[0]))) continue;
                    best = new double[]{left, off, a.clear};
                }
            }
            return best;
        }

        /** The stated zone for our direction of travel; null when the record does not settle which one applies. */
        Zone zoneFor(float ourHeading) {
            if (zones.length == 0) return null;
            if (zones.length == 1) return zones[0];
            Zone match = null;
            for (Zone z : zones) {
                if (z.heading >= 0 && !Float.isNaN(ourHeading) && angleDiff(ourHeading, z.heading) <= 60) {
                    if (match != null) return null;
                    match = z;
                }
            }
            if (match != null) return match;
            for (Zone z : zones) if (Math.abs(z.length - zones[0].length) > zones[0].length * 0.1) return null;
            return zones[0]; // all the same length: the direction does not matter
        }
    }

    /** One stretch of section enforcement as the address words it. The data gives no coordinates for its two ends. */
    static final class Zone {
        double fromKm, toKm; // kilometre posts, in the order written
        double length;       // metres
        int heading = -1;    // compass direction stated for this stretch; -1 when not stated
    }

    /**
     * The road leading to a camera for one direction of travel, traced on a road map when the data is built:
     * a line that ends at the camera. Being on this line, driving along it, is what "a camera ahead" means.
     */
    static final class Approach {
        static final double REACH_M = 30;  // how far from the line still counts as on this road
        static final double TURN_DEG = 50; // how far our heading may differ from the line's
        double[] x, y;  // metres east and north of the camera's stated position, far end first
        double[] cum;   // distance along the line up to each point
        double clear;   // half the gap to a different road running alongside, 8 to 30; 30 when there is none
    }

    static final class Hit {
        Camera cam;
        double distance;
        boolean low; // the road test doubts it (our speed does not fit that road): show it, do not speak it
    }

    /** Judges whether a camera stands on the road we are on. A map-based matcher can replace the default. */
    interface RoadMatcher {
        /** True when the track so far fits the camera's road. */
        boolean fits(Camera c, float sustainedKmh, TrackHistory history);
    }

    /** The last minutes of positions, kept for road matching. */
    static final class TrackHistory {
        static final int SIZE = 120;
        final double[] lat = new double[SIZE], lon = new double[SIZE];
        final float[] kmh = new float[SIZE], heading = new float[SIZE];
        final long[] t = new long[SIZE];
        int count, next;

        void add(double la, double lo, float k, float h, long time) {
            lat[next] = la;
            lon[next] = lo;
            kmh[next] = k;
            heading[next] = h;
            t[next] = time;
            next = (next + 1) % SIZE;
            if (count < SIZE) count++;
        }

        /**
         * True on a road that keeps swinging left and right (a mountain road): three or more swings of at least
         * 15 degrees in the last minute. One turn at a junction does not count.
         */
        boolean winding() {
            if (count < 3) return false;
            long newest = t[(next - 1 + SIZE) % SIZE];
            int swings = 0, dir = 0;
            double run = 0;
            float prev = Float.NaN;
            for (int k = count; k >= 1; k--) {
                int i = (next - k + SIZE) % SIZE;
                if (newest - t[i] > 60_000) continue;
                if (!Float.isNaN(prev)) {
                    double d = ((heading[i] - prev + 540) % 360) - 180;
                    if (d * run < 0) run = 0;
                    run += d;
                    if (Math.abs(run) >= 15) {
                        int now = run > 0 ? 1 : -1;
                        if (now != dir) {
                            swings++;
                            dir = now;
                        }
                    }
                }
                prev = heading[i];
            }
            return swings >= 3;
        }
    }

    /**
     * Without a road map: a freeway or elevated camera is doubted while our sustained speed is far below its
     * limit (we are probably on the street beside or beneath it), and a low-limit street camera is doubted
     * while we hold a speed far above its limit (it belongs to a ramp or a road beside or below).
     * Low limits on a freeway's own lanes, where it ends, are never doubted.
     */
    static final RoadMatcher BY_SPEED = (c, avgKmh, history) -> {
        if (c.fast && c.limit >= 70 && avgKmh < c.limit * 0.6f) return false;
        return c.mainline || c.limit > 60 || avgKmh < c.limit + 35;
    };

    RoadMatcher matcher = BY_SPEED;

    private Camera[] cams = new Camera[0];

    String updated = ""; // the data's own date stamp

    static byte[] bundled(Context ctx) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = ctx.getAssets().open("cameras.json")) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    void load(Context ctx) throws Exception {
        parse(bundled(ctx));
    }

    void parse(byte[] json) throws Exception {
        JSONObject root = new JSONObject(new String(json, StandardCharsets.UTF_8));
        updated = root.optString("updated", "");
        JSONArray arr = root.getJSONArray("cams");
        Camera[] list = new Camera[arr.length()];
        for (int i = 0; i < list.length; i++) {
            JSONArray a = arr.getJSONArray(i);
            Camera c = new Camera();
            c.lat = a.getDouble(0);
            c.lon = a.getDouble(1);
            c.limit = a.getInt(2);
            c.heading = a.isNull(3) ? -1 : a.getInt(3);
            c.address = a.optString(4, "");
            c.section = a.optInt(5, 0) != 0;
            c.baseLat = c.lat;
            c.baseLon = c.lon;
            c.approaches = approachesOf(a.optJSONArray(6), c.lat);
            if (c.approaches.length > 0) {
                // Stand the camera on its road: the stated position can be tens of metres to the side.
                Approach first = c.approaches[0];
                int n = first.x.length - 1;
                c.lat = c.baseLat + first.y[n] / 110540.0;
                c.lon = c.baseLon + first.x[n] / (111320.0 * Math.cos(Math.toRadians(c.baseLat)));
            }
            c.both = c.address.contains("雙向");
            if (c.section) {
                c.zones = zonesOf(c.address);
                Zone only = c.zones.length == 1 ? c.zones[0] : null;
                c.sectionLen = only == null ? 0 : only.length;
            }
            if (c.heading < 0) c.heading = headingFromText(c.address);
            c.fast = FAST_ROAD.matcher(c.address).find();
            c.kind = kindOf(c.address);
            c.mainline = c.address.contains("國道") && !c.address.contains("匝道") && !c.address.contains("交流道");
            list[i] = c;
        }
        cams = list;
    }

    /** Each line is [clearance, dLat, dLon, dLat, dLon, ...] in 1e-5 degrees from the camera, far end first. */
    private static Approach[] approachesOf(JSONArray lines, double lat) {
        if (lines == null) return new Approach[0];
        java.util.List<Approach> out = new java.util.ArrayList<>();
        double kx = 111320.0 * Math.cos(Math.toRadians(lat));
        for (int i = 0; i < lines.length(); i++) {
            JSONArray l = lines.optJSONArray(i);
            if (l == null || l.length() < 5) continue;
            int n = (l.length() - 1) / 2;
            Approach a = new Approach();
            a.clear = l.optDouble(0, 30);
            a.x = new double[n];
            a.y = new double[n];
            a.cum = new double[n];
            for (int k = 0; k < n; k++) {
                a.y[k] = l.optDouble(1 + 2 * k) * 1e-5 * 110540.0;
                a.x[k] = l.optDouble(2 + 2 * k) * 1e-5 * kx;
                if (k > 0) a.cum[k] = a.cum[k - 1] + Math.hypot(a.x[k] - a.x[k - 1], a.y[k] - a.y[k - 1]);
            }
            out.add(a);
        }
        return out.toArray(new Approach[0]);
    }

    // "8.5-13.7K", "137K+295m至141K+458m", "7.9K主線至4.5K", "110k+960m至蘇澳鎮台9線108k+224m", "129.61至126.13K"
    private static final String KM_UNIT = "(?:[Kk]|公里)(?:\\s*\\+\\s*(\\d+)\\s*[Mm])?";
    private static final java.util.regex.Pattern KM_RANGE = java.util.regex.Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(?:" + KM_UNIT + ")?[^\\d至~到\\-]{0,4}(?:-|至|~|到)"
                    + "(?:[^\\d]{0,8}[台臺]\\d+[甲乙丙丁]?線)?\\s*(\\d+(?:\\.\\d+)?)\\s*" + KM_UNIT);

    /** Every kilometre-post range in a section-enforcement address; empty when it states none. */
    static Zone[] zonesOf(String address) {
        if (address == null) return new Zone[0];
        java.util.List<Zone> out = new java.util.ArrayList<>();
        for (String part : address.split("[/／;；及]")) {
            java.util.regex.Matcher m = KM_RANGE.matcher(part);
            if (!m.find()) continue;
            Zone z = new Zone();
            z.fromKm = Double.parseDouble(m.group(1)) + (m.group(2) == null ? 0 : Double.parseDouble(m.group(2)) / 1000);
            z.toKm = Double.parseDouble(m.group(3)) + (m.group(4) == null ? 0 : Double.parseDouble(m.group(4)) / 1000);
            z.length = Math.abs(z.toKm - z.fromKm) * 1000;
            if (z.length < 200 || z.length > 20000) continue; // not a believable zone: treat as not stated
            z.heading = headingFromText(part);
            out.add(z);
        }
        return out.toArray(new Zone[0]);
    }

    /** Length of the zone when the address states exactly one; 0 otherwise. */
    static double sectionLength(String address) {
        Zone[] z = zonesOf(address);
        return z.length == 1 ? z[0].length : 0;
    }

    private static final java.util.regex.Pattern FAST_ROAD = java.util.regex.Pattern.compile(
            "國道|快速|高架|台(?:61|62|64|65|66|68|72|74|76|78|82|84|86|88)線");
    private static final java.util.regex.Pattern A_TO_B = java.util.regex.Pattern.compile("[東西南北]向([東西南北])");
    private static final java.util.regex.Pattern ONE_WAY = java.util.regex.Pattern.compile(
            "(?<![東西南北])([東西南北])向(?![東西南北])|往([東西南北])[)）]|(北)上|(南)下");

    /** Travel direction stated in words ("南向北", "北上", "(往南)"); -1 when absent or when it covers both ways. */
    static int headingFromText(String address) {
        if (address == null || address.contains("雙向") || address.matches(".*[/／;；及、].*")) return -1;
        java.util.regex.Matcher m = A_TO_B.matcher(address);
        String d = null;
        if (m.find()) {
            d = m.group(1);
        } else {
            m = ONE_WAY.matcher(address);
            if (m.find()) for (int g = 1; g <= 4 && d == null; g++) d = m.group(g);
        }
        if (d == null) return -1;
        return "北".equals(d) ? 0 : "東".equals(d) ? 90 : "南".equals(d) ? 180 : 270;
    }

    /** The sort of road, read from the address. Shown and spoken so a camera on another level can be told apart. */
    static String kindOf(String a) {
        if (a == null) return "平面道路";
        if (a.matches(".*(高架下|高架橋下|橋下|下方|下橋|平面).*")) return "高架橋下";
        if (a.contains("匝道") || a.contains("交流道")) return "匝道";
        if (a.contains("國道")) return "高速公路";
        if (a.contains("隧道")) return "隧道";
        if (a.contains("高架")) return "高架道路";
        if (FAST_ROAD.matcher(a).find()) return "快速道路";
        return "平面道路";
    }

    int size() {
        return cams.length;
    }

    /**
     * The nearest camera within maxDist metres of driving that we are heading for. Null when there is none.
     *
     * A camera whose road was traced on the map counts only while we are on that road, driving along it
     * towards the camera; the distance is measured along the road. Cameras on crossing roads, on the other
     * carriageway, or on a road that merely passes nearby are left out.
     *
     * Where a different road runs right alongside or above (a frontage road, a street under a viaduct),
     * position cannot always tell the two apart: the camera is then marked low when we are off its line
     * or when the road test (see RoadMatcher) says our speed does not fit it.
     *
     * The few cameras with no traced road fall back to a straight-line test with a narrow corridor.
     */
    Hit ahead(double lat, double lon, float heading, double maxDist, float avgKmh) {
        return ahead(lat, lon, heading, maxDist, avgKmh, null);
    }

    /** As above. A doubted camera is still returned, marked low, when no undoubted one is in range. */
    Hit ahead(double lat, double lon, float heading, double maxDist, float avgKmh, TrackHistory history) {
        double dLat = (maxDist + 150) / 111000.0;
        double dLon = dLat / Math.cos(Math.toRadians(lat));
        Hit best = null, doubted = null;
        boolean winding = history != null && history.winding();
        for (Camera c : cams) {
            if (Math.abs(c.lat - lat) > dLat || Math.abs(c.lon - lon) > dLon) continue;
            double d;
            boolean fits;
            if (c.approaches.length > 0) {
                double[] on = c.onApproach(lat, lon, heading);
                if (on == null || on[0] > maxDist) continue;
                d = on[0];
                if (on[2] >= 30) fits = true;                 // no other road alongside: it is ours
                else if (on[2] >= 15) fits = on[1] <= on[2];  // roads apart enough to tell by position
                else fits = on[1] <= Math.max(on[2], 12) && matcher.fits(c, avgKmh, history); // stacked or touching
            } else {
                d = distance(lat, lon, c.lat, c.lon);
                if (d > maxDist) continue;
                double off = angleDiff(heading, bearing(lat, lon, c.lat, c.lon));
                if (off >= 90) continue; // behind us
                double allow = winding ? Math.max(40, d * 0.75) : Math.min(70, 40 + d * 0.06);
                if (d * Math.sin(Math.toRadians(off)) > allow) continue; // not on our road
                if (c.heading >= 0 && angleDiff(heading, c.heading) > 60) continue;
                fits = matcher.fits(c, avgKmh, history);
            }
            Hit current = fits ? best : doubted;
            if (current != null && d >= current.distance) continue;
            Hit h = new Hit();
            h.cam = c;
            h.distance = d;
            h.low = !fits;
            if (fits) best = h;
            else doubted = h;
        }
        return best != null ? best : doubted;
    }

    /** For tests and tools. */
    Camera[] all() {
        return cams;
    }

    static double distance(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1), dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 6371000 * 2 * Math.asin(Math.sqrt(a));
    }

    static double bearing(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2), dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    static double angleDiff(double a, double b) {
        return Math.abs(((a - b + 540) % 360) - 180);
    }

    static String formatDistance(double m) {
        if (m >= 1000) return String.format(java.util.Locale.US, "%.1f 公里", m / 1000);
        return (Math.round(m / 10) * 10) + " 公尺";
    }
}
