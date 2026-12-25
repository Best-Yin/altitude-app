package app.altimeter.overlay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Locale;

/** A camera warns only on the road that leads to it: checked on made-up roads and on every real camera. */
public class ApproachTest {

    /** A camera record with one traced approach through the given points (far end first, camera last). */
    static String cam(double[] at, int limit, String address, int clearance, double[]... line) {
        StringBuilder b = new StringBuilder("[" + clearance);
        for (double[] p : line) {
            b.append(String.format(Locale.US, ",%d,%d", Math.round((p[0] - at[0]) * 1e5), Math.round((p[1] - at[1]) * 1e5)));
        }
        return String.format(Locale.US, "[%.7f,%.7f,%d,null,\"%s\",0,[%s]]]", at[0], at[1], limit, address, b);
    }

    private static boolean shown(Sim s) {
        for (AlertEngine.State st : s.states) if (st.cam != null) return true;
        return false;
    }

    /** A road that runs north for 600 m, turns east, and reaches the camera 600 m later. */
    private static CameraDb bentRoad(int clearance) {
        return Sim.db(cam(Sim.at(600, 600), 50, "測試市轉彎路", clearance, Sim.at(0, 0), Sim.at(600, 0), Sim.at(600, 600)));
    }

    @Test
    public void followingTheRoadRoundItsBendWarnsWithTheRoadDistance() {
        Sim s = new Sim(bentRoad(30));
        s.alertDist = 1000;
        s.drive(0, 50, 43);   // north along the first leg; the camera is off to the right, not straight ahead
        assertEquals("warned on the first leg, before the bend: " + s.said, 1, s.said.size());
        assertTrue(s.said.get(0), s.said.get(0).startsWith("前方1.0 公里") || s.said.get(0).startsWith("前方9"));
        s.lat = Sim.at(600, 0)[0];
        s.lon = Sim.at(600, 0)[1];
        s.drive(90, 50, 50);  // east along the second leg, past the camera
        assertEquals(s.said.toString(), 1, s.said.size());
        assertNull("clears after passing", s.st.cam);
    }

    @Test
    public void aRoadCrossingTheApproachStaysSilent() {
        Sim s = new Sim(bentRoad(30));
        s.lat = Sim.at(300, -400)[0];
        s.lon = Sim.at(300, -400)[1];
        s.drive(90, 50, 60);  // eastbound across the first leg, pointing roughly at the camera
        assertEquals(s.said.toString(), 0, s.said.size());
        assertTrue("not even shown", !shown(s));
    }

    @Test
    public void theOppositeDirectionStaysSilent() {
        Sim s = new Sim(bentRoad(30));
        s.lat = Sim.at(600, 500)[0];
        s.lon = Sim.at(600, 500)[1];
        s.drive(270, 50, 30); // westbound on the camera's own road, away from it
        s.drive(180, 50, 40); // then south down the first leg
        assertEquals(s.said.toString(), 0, s.said.size());
        assertTrue(!shown(s));
    }

    @Test
    public void aStraightRoadAimedAtTheCameraButNotItsRoadStaysSilent() {
        // The old rule drew a straight line to the camera: this drive, heading straight for it across the
        // inside of the bend, set it off.
        Sim s = new Sim(bentRoad(30));
        s.lat = Sim.at(200, 200)[0];
        s.lon = Sim.at(200, 200)[1];
        s.drive(45, 50, 35);
        assertEquals(s.said.toString(), 0, s.said.size());
    }

    @Test
    public void aParallelRoadSixtyMetresAwayStaysSilent() {
        CameraDb db = Sim.db(cam(Sim.at(1500, 0), 60, "測試市直線路", 30, Sim.at(0, 0), Sim.at(1500, 0)));
        Sim s = new Sim(db);
        s.lon = Sim.at(0, 60)[1];
        s.drive(0, 60, 120);
        assertEquals(s.said.toString(), 0, s.said.size());
        assertTrue(!shown(s));
    }

    @Test
    public void besideAFrontageRoadTheCameraIsSpokenOnlyOnItsOwnLine() {
        // Another road runs 30 m to the side (clearance 15): on the line it speaks, on the other road it only shows.
        CameraDb db = Sim.db(cam(Sim.at(1500, 0), 100, "測試快速道路", 15, Sim.at(0, 0), Sim.at(1500, 0)));
        Sim on = new Sim(db);
        on.lon = Sim.at(0, 4)[1];
        on.drive(0, 90, 70);
        assertEquals(on.said.toString(), 1, on.said.size());
        Sim beside = new Sim(db);
        beside.lon = Sim.at(0, 26)[1];
        beside.drive(0, 50, 120);
        assertEquals(beside.said.toString(), 0, beside.said.size());
    }

    @Test
    public void aSlowQueueOnTheCamerasOwnRoadStillWarnsWhenNoOtherRoadIsNear() {
        CameraDb db = Sim.db(cam(Sim.at(1000, 0), 110, "國道一號北向100公里", 30, Sim.at(0, 0), Sim.at(1000, 0)));
        Sim s = new Sim(db);
        s.drive(0, 25, 150);
        assertEquals(s.said.toString(), 1, s.said.size());
    }

    @Test
    public void brushingTheApproachAtAForkDoesNotSetItOff() {
        // We share the line for one second only, then bear away.
        CameraDb db = Sim.db(cam(Sim.at(1000, 0), 60, "測試市直線路", 30, Sim.at(0, 0), Sim.at(1000, 0)));
        Sim s = new Sim(db);
        s.lat = Sim.at(380, -25)[0];
        s.lon = Sim.at(380, -25)[1];
        s.drive(40, 60, 6);
        assertEquals(s.said.toString(), 0, s.said.size());
    }

    // ----- the real data -----

    private static CameraDb real() throws Exception {
        File f = new File("../../cameras.json");
        CameraDb db = new CameraDb();
        db.parse(Files.readAllBytes(f.toPath()));
        return db;
    }

    @Test
    public void nearlyEveryRealCameraHasItsRoadTraced() throws Exception {
        CameraDb db = real();
        int traced = 0;
        for (CameraDb.Camera c : db.all()) if (c.approaches.length > 0) traced++;
        assertTrue(traced + " of " + db.size(), traced >= db.size() * 0.98);
    }

    @Test
    public void drivingEveryRealApproachFindsACameraAllTheWay() throws Exception {
        CameraDb db = real();
        int lines = 0, samples = 0, missed = 0;
        for (CameraDb.Camera c : db.all()) {
            double kx = 111320.0 * Math.cos(Math.toRadians(c.baseLat));
            for (CameraDb.Approach a : c.approaches) {
                lines++;
                int n = a.x.length;
                double total = a.cum[n - 1];
                for (double left = Math.min(990, total - 1); left > 20; left -= 50) {
                    double pos = total - left;
                    int i = 0;
                    while (i < n - 2 && a.cum[i + 1] < pos) i++;
                    double seg = a.cum[i + 1] - a.cum[i], t = seg == 0 ? 0 : (pos - a.cum[i]) / seg;
                    double x = a.x[i] + t * (a.x[i + 1] - a.x[i]), y = a.y[i] + t * (a.y[i + 1] - a.y[i]);
                    float heading = (float) ((Math.toDegrees(Math.atan2(a.x[i + 1] - a.x[i], a.y[i + 1] - a.y[i])) + 360) % 360);
                    CameraDb.Hit h = db.ahead(c.baseLat + y / 110540.0, c.baseLon + x / kx, heading, 1000, c.limit, null);
                    samples++;
                    if (h == null || h.distance > left + 5) missed++;
                }
            }
        }
        assertTrue("approaches " + lines, lines > 2500);
        assertEquals("positions on an approach where no camera was found, of " + samples, 0, missed);
    }

    @Test
    public void aRealCameraIsSilentFromItsCrossStreet() throws Exception {
        CameraDb db = real();
        int tried = 0, wrong = 0;
        for (CameraDb.Camera c : db.all()) {
            if (c.approaches.length != 1) continue;
            CameraDb.Approach a = c.approaches[0];
            int n = a.x.length;
            double along = (Math.toDegrees(Math.atan2(a.x[n - 1] - a.x[n - 2], a.y[n - 1] - a.y[n - 2])) + 360) % 360;
            // Only where the road runs straight into the camera: on a road that turns just before it,
            // "at right angles" can be the approach itself.
            boolean straight = true;
            for (int i = n - 2; i >= 0 && a.cum[n - 1] - a.cum[i + 1] < 400; i--) {
                double b = (Math.toDegrees(Math.atan2(a.x[i + 1] - a.x[i], a.y[i + 1] - a.y[i])) + 360) % 360;
                if (CameraDb.angleDiff(b, along) > 20) straight = false;
            }
            if (!straight) continue;
            // Arrive at the camera's spot at right angles to its road, from 300 m out.
            for (double side : new double[]{90, 270}) {
                double from = (along + side) % 360;
                for (double d = 300; d >= 20; d -= 20) {
                    double[] p = Sim.move(c.lat, c.lon, from, d);
                    CameraDb.Hit h = db.ahead(p[0], p[1], (float) ((from + 180) % 360), 500, c.limit, null);
                    tried++;
                    if (h != null && h.cam == c) wrong++;
                }
            }
        }
        assertTrue("positions tried: " + tried, tried > 10000);
        assertEquals("cross-street positions that still found the camera, of " + tried, 0, wrong);
    }
}
