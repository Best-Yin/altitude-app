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
        double sectionLen; // metres, read from the kilometre posts in the address; 0 when unknown
    }

    static final class Hit {
        Camera cam;
        double distance;
    }

    private Camera[] cams = new Camera[0];

    void load(Context ctx) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = ctx.getAssets().open("cameras.json")) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        JSONArray arr = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8)).getJSONArray("cams");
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
            if (c.section) c.sectionLen = sectionLength(c.address);
            if (c.heading < 0) c.heading = headingFromText(c.address);
            c.fast = FAST_ROAD.matcher(c.address).find();
            c.kind = kindOf(c.address);
            c.mainline = c.address.contains("國道") && !c.address.contains("匝道") && !c.address.contains("交流道");
            list[i] = c;
        }
        cams = list;
    }

    private static final java.util.regex.Pattern KM_RANGE = java.util.regex.Pattern.compile(
            "(\\d+(?:\\.\\d+)?)\\s*(?:(?:[Kk]|公里)(?:\\+(\\d+)\\s*[Mm])?)?\\s*(?:-|至|~|到)\\s*(\\d+(?:\\.\\d+)?)\\s*(?:[Kk]|公里)(?:\\+(\\d+)\\s*[Mm])?");

    /** Length of a section-enforcement zone from text such as "8.5-13.7K" or "137K+295m至141K+458m"; 0 when not stated. */
    static double sectionLength(String address) {
        if (address == null) return 0;
        java.util.regex.Matcher m = KM_RANGE.matcher(address);
        if (!m.find()) return 0;
        double a = Double.parseDouble(m.group(1)) * 1000 + (m.group(2) == null ? 0 : Double.parseDouble(m.group(2)));
        double b = Double.parseDouble(m.group(3)) * 1000 + (m.group(4) == null ? 0 : Double.parseDouble(m.group(4)));
        double len = Math.abs(b - a);
        return len >= 300 && len <= 15000 ? len : 0;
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
     * The nearest camera within maxDist metres that lies on the road ahead and, when its direction is known,
     * watches the way we are travelling. Null when there is none.
     *
     * "On the road ahead" means close to the line we are driving along, so cameras on parallel or crossing
     * roads are left out. Cameras on freeways and elevated roads are left out while our sustained speed
     * (avgKmh) is far below their limit: we are then most likely on the street beside or beneath them.
     * Likewise low-limit street cameras are left out while we hold a speed far above their limit.
     */
    Hit ahead(double lat, double lon, float heading, double maxDist, float avgKmh) {
        double dLat = maxDist / 111000.0;
        double dLon = dLat / Math.cos(Math.toRadians(lat));
        Hit best = null;
        for (Camera c : cams) {
            if (Math.abs(c.lat - lat) > dLat || Math.abs(c.lon - lon) > dLon) continue;
            double d = distance(lat, lon, c.lat, c.lon);
            if (d > maxDist || (best != null && d >= best.distance)) continue;
            if (why(c, lat, lon, d, heading, avgKmh) != null) continue;
            best = new Hit();
            best.cam = c;
            best.distance = d;
        }
        return best;
    }

    /** Why a camera at distance d is not warned about, in words for the diagnostics; null when it qualifies. */
    static String why(Camera c, double lat, double lon, double d, float heading, float avgKmh) {
        double off = angleDiff(heading, bearing(lat, lon, c.lat, c.lon));
        if (off >= 90) return "在後方";
        double lateral = d * Math.sin(Math.toRadians(off));
        if (off > 25 && lateral > 60) return "不在行進路線上（偏 " + Math.round(lateral) + " 公尺）";
        if (c.fast && c.limit >= 70 && avgKmh < c.limit * 0.6f) return "車速遠低於速限，判定在橋下或旁邊道路";
        // The reverse: holding freeway speed, a 40-60 km/h camera belongs to a ramp or a road beside or below.
        // Low limits on the freeway's own lanes (where it ends) are always kept.
        if (!c.mainline && c.limit <= 60 && avgKmh >= c.limit + 35) return "車速遠高於速限，判定在別條路";
        // Stated directions are rough (four compass points, or a freeway's nominal north/south), so only a
        // clearly opposite one rules a camera out.
        if (c.heading >= 0 && angleDiff(heading, c.heading) > 110) return "對向車道";
        return null;
    }

    /** The closest camera within maxDist metres in any direction; null when there is none. */
    Hit nearest(double lat, double lon, double maxDist) {
        double dLat = maxDist / 111000.0;
        double dLon = dLat / Math.cos(Math.toRadians(lat));
        Hit best = null;
        for (Camera c : cams) {
            if (Math.abs(c.lat - lat) > dLat || Math.abs(c.lon - lon) > dLon) continue;
            double d = distance(lat, lon, c.lat, c.lon);
            if (d > maxDist || (best != null && d >= best.distance)) continue;
            best = new Hit();
            best.cam = c;
            best.distance = d;
        }
        return best;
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
