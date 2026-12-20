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
            list[i] = c;
        }
        cams = list;
    }

    int size() {
        return cams.length;
    }

    /**
     * The nearest camera within maxDist metres that lies ahead on our course and, when its direction is known,
     * watches the way we are travelling. Null when there is none.
     */
    Hit ahead(double lat, double lon, float heading, double maxDist) {
        double dLat = maxDist / 111000.0;
        double dLon = dLat / Math.cos(Math.toRadians(lat));
        Hit best = null;
        for (Camera c : cams) {
            if (Math.abs(c.lat - lat) > dLat || Math.abs(c.lon - lon) > dLon) continue;
            double d = distance(lat, lon, c.lat, c.lon);
            if (d > maxDist || (best != null && d >= best.distance)) continue;
            if (angleDiff(heading, bearing(lat, lon, c.lat, c.lon)) > 50) continue;
            if (c.heading >= 0 && angleDiff(heading, c.heading) > 60) continue;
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
