package app.altimeter.overlay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The drives the warnings must get right, replayed fix by fix. */
public class DriveScenariosTest {

    private static boolean sawStage(Sim s, AlertEngine.Stage stage) {
        for (AlertEngine.State st : s.states) if (st.cam != null && st.stage == stage) return true;
        return false;
    }

    private static boolean sawDoubted(Sim s) {
        for (AlertEngine.State st : s.states) if (st.cam != null && st.low) return true;
        return false;
    }

    private static boolean sawAny(Sim s) {
        for (AlertEngine.State st : s.states) if (st.cam != null) return true;
        return false;
    }

    // ----- 1. freeway: normal driving, speeding, and a traffic jam -----

    @Test
    public void freewayNormalSpeaksOnceAndWalksThroughTheStages() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(2000, 0), 110, 0, "國道一號北向100公里", false)));
        s.drive(0, 100, 100);
        assertEquals(s.said.toString(), 1, s.said.size());
        assertTrue(s.said.get(0), s.said.get(0).matches("前方\\d+ 公尺高速公路測速照相，速限110"));
        assertTrue(sawStage(s, AlertEngine.Stage.APPROACH));
        assertTrue(sawStage(s, AlertEngine.Stage.NEAR));
        assertNull("warning must clear after passing", s.st.cam);
    }

    @Test
    public void freewaySpeedingGetsOneSecondCallNearTheCamera() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(2000, 0), 110, 0, "國道一號北向100公里", false)));
        s.drive(0, 125, 80);
        assertEquals(s.said.toString(), 2, s.said.size());
        assertEquals("已超速，速限110", s.said.get(1));
    }

    @Test
    public void freewayJamIsShownButNotSpoken() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(1000, 0), 110, 0, "國道一號北向100公里", false)));
        s.drive(0, 20, 220);
        assertEquals(s.said.toString(), 0, s.said.size());
        assertTrue("still shown, marked doubtful", sawDoubted(s));
    }

    // ----- 2. elevated road and the street under it -----

    @Test
    public void streetUnderAnElevatedRoadDoesNotSpeakTheElevatedCamera() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(0, 1500), 80, 90, "臺北市市民大道高架道路東向", false)));
        s.drive(90, 35, 200);
        assertEquals(s.said.toString(), 0, s.said.size());
        assertTrue(sawDoubted(s));
    }

    @Test
    public void elevatedRoadDoesNotSpeakTheCameraUnderTheBridge() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(0, 2000), 50, 90, "新北市環河路高架橋下東向", false)));
        s.drive(90, 95, 100);
        assertEquals(s.said.toString(), 0, s.said.size());
    }

    // ----- 3. camera watching the opposite direction -----

    @Test
    public void oppositeDirectionCameraIsIgnored() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(1500, 0), 60, 180, "臺中市臺灣大道南向", false)));
        s.drive(0, 55, 150);
        assertEquals(0, s.said.size());
        assertFalse(sawAny(s));
    }

    @Test
    public void roadRunningAcrossItsStatedDirectionStillWarns() {
        // Freeway 1 through Taoyuan is labelled "northbound" while the road itself runs east.
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(0, 1500), 100, 0, "國道一號國道一號北向50公里", false)));
        s.drive(90, 100, 90);
        assertEquals(1, s.said.size());
    }

    @Test
    public void bothWaysCameraWarnsFromEitherSide() {
        String cam = Sim.cam(Sim.at(1500, 0), 60, -1, "新北市省道台2線80K（雙向）", false);
        Sim north = new Sim(Sim.db(cam));
        north.drive(0, 55, 150);
        assertEquals(1, north.said.size());
        Sim south = new Sim(Sim.db(cam));
        south.lat = Sim.at(3000, 0)[0];
        south.drive(180, 55, 150);
        assertEquals(1, south.said.size());
    }

    // ----- 4. parallel road going the same way -----

    @Test
    public void parallelRoadCameraIsIgnored() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(1500, 80), 60, 0, "桃園市中正路北向", false)));
        s.drive(0, 55, 150);
        assertEquals(0, s.said.size());
        assertFalse(sawAny(s));
    }

    // ----- 5. interchange: staying on the freeway, and leaving it -----

    @Test
    public void rampCameraIsNotSpokenWhileStayingOnTheFreeway() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(2000, 25), 50, 0, "國道一號北向楠梓交流道出口匝道", false)));
        s.drive(0, 100, 100);
        assertEquals(s.said.toString(), 0, s.said.size());
    }

    @Test
    public void rampCameraIsSpokenAfterSlowingOntoTheRamp() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(2000, 25), 50, 0, "國道一號北向楠梓交流道出口匝道", false)));
        s.drive(0, 100, 30).drive(0, 48, 100);
        assertEquals(s.said.toString(), 1, s.said.size());
        assertTrue(s.said.get(0), s.said.get(0).contains("匝道測速照相，速限50"));
    }

    // ----- 6. mountain road with continuous bends -----

    @Test
    public void mountainBendsWarnOnceAndInGoodTime() {
        // Zigzag 35 degrees either side of north every 8 s at 40 km/h; the camera stands on the road itself.
        Sim path = new Sim(Sim.db());
        for (int leg = 0; leg < 15; leg++) path.drive(leg % 2 == 0 ? 325 : 35, 40, 8);
        double[] camAt = {path.lat, path.lon};

        Sim s = new Sim(Sim.db(Sim.cam(camAt, 40, -1, "南投縣台14線80K", false)));
        double firstDist = -1;
        for (int leg = 0; leg < 19; leg++) {
            for (int i = 0; i < 8; i++) {
                s.drive(leg % 2 == 0 ? 325 : 35, 40, 1);
                if (firstDist < 0 && !s.said.isEmpty()) firstDist = CameraDb.distance(s.lat, s.lon, camAt[0], camAt[1]);
            }
        }
        assertEquals(s.said.toString(), 1, s.said.size());
        assertTrue("warned only " + Math.round(firstDist) + " m before the camera", firstDist >= 150);
        assertNull(s.st.cam);
    }

    // ----- 7. section enforcement, in and out normally -----

    private static final String ZONE = "宜蘭縣台9線北向10K至13K";

    @Test
    public void sectionStartsAtTheLineAndEndsAfterItsLength() {
        double[] start = Sim.at(1000, 0);
        Sim s = new Sim(Sim.db(Sim.cam(start, 70, -1, ZONE, true)));
        double enteredAt = Double.NaN, endedAt = Double.NaN;
        for (int i = 0; i < 260; i++) {
            s.drive(0, 70, 1);
            if (Double.isNaN(enteredAt) && s.count("進入區間測速路段") == 1) enteredAt = s.northOf(start);
            if (Double.isNaN(endedAt) && s.count("區間測速結束") == 1) endedAt = s.northOf(start);
        }
        assertEquals(s.said.toString(), 3, s.said.size());
        assertTrue(s.said.get(0), s.said.get(0).contains("區間測速起點，速限70"));
        assertEquals("進入區間測速路段，速限70，全長3.0 公里", s.said.get(1));
        assertEquals("區間測速結束，平均時速70", s.said.get(2));
        assertTrue("entered " + enteredAt + " m past the line (must not be before it)", enteredAt >= 0 && enteredAt <= 25);
        assertEquals(3000, endedAt, 25);
        assertFalse(s.engine.inSection());
    }

    @Test
    public void sectionShowsAverageAndDistanceLeft() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(1000, 0), 70, -1, ZONE, true)));
        s.drive(0, 70, 52).drive(0, 90, 60); // one second past the line, then a minute above the limit
        assertNotNull(s.st.section);
        assertEquals(90, s.st.sectionAvg, 1.5);
        assertTrue(s.st.over);
        assertEquals(3000 - 60 * 25 - 11, s.st.sectionLeft, 30);
        assertFalse(s.st.sectionEstimated);
    }

    // ----- 8. leaving a section part-way -----

    @Test
    public void parkingInsideASectionEndsItQuietly() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(1000, 0), 70, -1, ZONE, true)));
        s.drive(0, 70, 100).stop(200);
        assertFalse(s.engine.inSection());
        assertEquals(0, s.count("區間測速結束"));
    }

    @Test
    public void turningRoundInsideASectionEndsItQuietly() {
        double[] start = Sim.at(1000, 0);
        Sim s = new Sim(Sim.db(Sim.cam(start, 70, -1, ZONE, true)));
        s.drive(0, 70, 95);  // about 850 m into the zone
        assertTrue(s.engine.inSection());
        s.drive(180, 70, 60); // back out through the start
        assertFalse(s.engine.inSection());
        assertEquals(0, s.count("區間測速結束"));
    }

    // ----- 9. tunnel: no signal -----

    @Test
    public void signalLostInsideASectionHidesTheAverageThenResumesAsAnEstimate() {
        double[] start = Sim.at(1000, 0);
        Sim s = new Sim(Sim.db(Sim.cam(start, 70, -1, "宜蘭縣台9線北向10K至14K(隧道)", true)));
        s.drive(0, 70, 77); // 500 m in
        assertTrue(s.engine.inSection());
        s.driveBlind(0, 70, 150);
        assertTrue("average must not be shown without a signal", s.st.signalLost && Double.isNaN(s.st.sectionAvg));
        assertNotNull(s.st.section);
        s.drive(0, 70, 5);
        assertFalse(s.st.signalLost);
        assertTrue(s.st.sectionEstimated);
        assertEquals(70, s.st.sectionAvg, 2);
        s.drive(0, 70, 60);
        assertEquals(1, s.count("區間測速結束"));
        assertEquals("no figure is announced for an estimated average", "區間測速結束", s.said.get(s.said.size() - 1));
    }

    @Test
    public void signalLostAcrossTheStartLineStillEntersTheSection() {
        double[] start = Sim.at(1000, 0);
        Sim s = new Sim(Sim.db(Sim.cam(start, 70, -1, "宜蘭縣台9線北向10K至14K(隧道)", true)));
        s.drive(0, 70, 41);       // about 200 m before the line
        s.driveBlind(0, 70, 26);  // signal gone until about 300 m past it
        s.drive(0, 70, 30);
        assertTrue(s.engine.inSection());
        assertTrue(s.st.sectionEstimated);
        assertEquals(70, s.st.sectionAvg, 3);
    }

    @Test
    public void positionJumpIsThrownOut() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(1000, 0), 70, -1, ZONE, true)));
        s.drive(0, 70, 100);
        double avg = s.st.sectionAvg, left = s.st.sectionLeft;
        s.fixAt(s.lat + 0.02, s.lon, 70f, 0f); // 2 km away one second later
        s.drive(0, 70, 1);
        assertEquals(avg, s.st.sectionAvg, 2); // the simulated car loses a second while the stray fix arrives
        assertEquals(left, s.st.sectionLeft, 60);
        assertFalse(s.st.sectionEstimated);
    }

    // ----- 10. two cameras in a row -----

    @Test
    public void twoCamerasInARowEachWarnOnce() {
        Sim s = new Sim(Sim.db(
                Sim.cam(Sim.at(1500, 0), 60, -1, "彰化縣台1線200K", false),
                Sim.cam(Sim.at(1900, 0), 50, -1, "彰化縣台1線200.4K", false)));
        s.drive(0, 48, 180);
        assertEquals(s.said.toString(), 2, s.said.size());
        assertTrue(s.said.get(0).endsWith("速限60"));
        assertTrue(s.said.get(1).endsWith("速限50"));
    }

    // ----- 11. turning round and coming back to the same camera -----

    @Test
    public void comingBackToACameraWarnsAgain() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(1000, 0), 50, -1, "嘉義縣台18線30K", false)));
        s.drive(0, 50, 115);   // pass it, 600 m beyond
        s.drive(180, 50, 90);  // back past it
        s.drive(0, 50, 90);    // and once more
        assertEquals(s.said.toString(), 3, s.said.size());
    }

    @Test
    public void quickTurnRoundJustPastACameraWarnsAgain() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(1000, 0), 50, -1, "嘉義縣台18線30K", false)));
        s.drive(0, 50, 80);   // 110 m beyond it
        s.drive(180, 50, 30);
        assertEquals(s.said.toString(), 2, s.said.size());
    }

    @Test
    public void aCameraJustPassedDoesNotWarnAgainOnABend() {
        Sim s = new Sim(Sim.db(Sim.cam(Sim.at(1000, 0), 50, -1, "嘉義縣台18線30K", false)));
        s.drive(0, 50, 75).drive(80, 50, 5).drive(350, 50, 20);
        assertEquals(s.said.toString(), 1, s.said.size());
    }

    // ----- real data -----

    @Test
    public void realDataFreewayThreeNorthbound() throws Exception {
        CameraDb db = new CameraDb();
        db.parse(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("../../cameras.json")));
        Sim s = new Sim(db);
        s.lat = 22.4950;
        s.lon = 120.524925;
        s.drive(0, 105, 60);
        assertEquals(s.said.toString(), 1, s.said.size());
        assertTrue(s.said.get(0), s.said.get(0).contains("高速公路測速照相，速限110"));
    }
}
