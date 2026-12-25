package app.altimeter.overlay;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Decides, fix by fix, what to warn about: which camera is ahead and how far along the approach we are,
 * and the average speed through a section-enforcement zone. No Android classes, so recorded or simulated
 * drives can be replayed through it in tests.
 */
final class AlertEngine {

    /** One position report. Times are milliseconds on any steadily running clock. */
    static final class Fix {
        double lat, lon;
        float kmh = Float.NaN;     // NaN when unknown
        float heading = Float.NaN; // direction of travel; NaN when unknown
        float accuracy = 5;        // metres
        long t;
        boolean gps = true;        // satellite fix (false: cell / Wi-Fi position, too coarse to measure distance)
    }

    /** How far along the approach to one camera we are. */
    enum Stage { NONE, APPROACH, NEAR, PASSED }

    /** What to show after a fix, and what to say. */
    static final class State {
        CameraDb.Camera cam;     // camera ahead; null when none
        double distance;
        Stage stage = Stage.NONE;
        boolean low;             // doubted by the road test: shown quietly, never spoken
        boolean over;            // above the limit that applies (camera ahead, or the section average)

        CameraDb.Camera section; // zone we are inside; null when none
        double sectionAvg = Double.NaN;  // km/h; NaN while it cannot be trusted
        double sectionLeft = Double.NaN; // metres to the end; NaN when the zone's length is unknown
        boolean sectionEstimated;        // part of the distance was bridged across a signal gap
        boolean signalLost;              // no usable fix right now

        final List<String> speech = new ArrayList<>();
    }

    static final double NEAR_M = 200;          // "about to arrive"
    static final double SETTLE_M = 25;         // stay this long on an approach before the first call
    static final double REARM_M = 300;         // driven past a camera before it may warn again
    static final long GAP_MS = 5000;           // longer than this between fixes is a signal gap
    static final float BAD_ACCURACY_M = 50;    // worse than this: do not trust the fix for distance
    static final double MAX_KMH = 250;         // a jump implying more than this is drift, not driving
    static final long STOPPED_MS = 180_000;    // standing this long inside a zone: we have left it or parked
    static final double UNKNOWN_CAP_M = 15000; // zones of unstated length are dropped after this much driving
    static final long UNKNOWN_CAP_MS = 20 * 60_000L;

    private static final class Track {
        Stage stage = Stage.NONE;
        double lastDist = Double.MAX_VALUE;
        long lastSeen;
        double passedOdo;
        float passedHeading = Float.NaN;
        boolean low;
        boolean ahead; // was in front of us at the previous fix
        double firstOdo = -1; // odometer when this approach began
    }

    private static final class Section {
        CameraDb.Camera cam;
        double length;      // 0 when unknown
        long startT;
        double driven;      // metres since crossing the start
        double farthest;    // greatest straight-line distance from the start so far
        long stoppedSince;
        boolean estimated;
    }

    private volatile CameraDb db;
    private final Map<CameraDb.Camera, Track> tracks = new HashMap<>();
    private final CameraDb.TrackHistory history = new CameraDb.TrackHistory();
    private Fix last;      // last satellite fix accepted
    private double odo;    // metres driven, from satellite fixes
    private int rejected;  // consecutive fixes thrown out as drift
    private float sustained = Float.NaN; // speed smoothed over roughly 20 s
    private long sustainedAt;
    private Section sec;
    private State shown = new State();

    AlertEngine(CameraDb db) {
        this.db = db;
    }

    /** Swaps in a newer camera database. Cameras being tracked belong to the old one and are forgotten. */
    void setDb(CameraDb db) {
        this.db = db;
        tracks.clear();
        sec = null;
    }

    boolean inSection() {
        return sec != null;
    }

    /**
     * @param alertDist how far ahead to look, metres
     * @param enabled   false while camera warnings do not apply (on a train, in the air)
     */
    State onFix(Fix f, int alertDist, boolean enabled) {
        State s = new State();

        // Distance driven. A jump no car could make is thrown out; three in a row mean we really are elsewhere.
        double step = 0;
        boolean gap = false;
        if (f.gps) {
            if (last != null) {
                double dt = (f.t - last.t) / 1000.0;
                double d = CameraDb.distance(last.lat, last.lon, f.lat, f.lon);
                if (dt > 0 && d / dt * 3.6 > MAX_KMH && rejected < 3) {
                    rejected++;
                    return shown;
                }
                if (rejected >= 3 && sec != null) sec.estimated = true;
                gap = dt * 1000 > GAP_MS;
                if (gap || d > Math.max(2, f.accuracy / 4)) step = d;
            }
            rejected = 0;
            odo += step;
        }
        if (!Float.isNaN(f.kmh)) {
            float dt = sustainedAt == 0 ? 0 : Math.min((f.t - sustainedAt) / 1000f, 10f);
            sustainedAt = f.t;
            sustained = Float.isNaN(sustained) ? f.kmh : sustained + (f.kmh - sustained) * Math.min(1f, dt / 20f);
        }
        boolean moving = !Float.isNaN(f.kmh) && f.kmh >= 15f && !Float.isNaN(f.heading);
        if (f.gps && moving) history.add(f.lat, f.lon, f.kmh, f.heading, f.t);

        if (sec != null && f.gps) advanceSection(f, step, gap, s);

        // Cameras already being followed: have we driven past any of them?
        if (!Float.isNaN(f.heading)) {
            for (Iterator<Map.Entry<CameraDb.Camera, Track>> it = tracks.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<CameraDb.Camera, Track> e = it.next();
                CameraDb.Camera c = e.getKey();
                Track tr = e.getValue();
                double d = CameraDb.distance(f.lat, f.lon, c.lat, c.lon);
                // Still on the road leading to it (a bend can put the camera behind our shoulder), else by bearing.
                boolean ahead = c.onApproach(f.lat, f.lon, f.heading) != null
                        || CameraDb.angleDiff(f.heading, CameraDb.bearing(f.lat, f.lon, c.lat, c.lon)) < 90;
                if (tr.stage == Stage.PASSED) {
                    if (d > 2000 && odo - tr.passedOdo > 2000) it.remove();
                    continue;
                }
                if (!ahead && tr.ahead && tr.lastDist <= step + 150 && d <= step + 150) {
                    tr.stage = Stage.PASSED;
                    tr.passedOdo = odo;
                    tr.passedHeading = f.heading;
                    // A section zone starts where we cross its point, not on the way there.
                    if (c.section && !tr.low && enabled && d <= step + 60 && (sec == null || sec.cam != c)) {
                        enterSection(c, f, d, tr.lastDist, s);
                    }
                    continue;
                }
                if (f.t - tr.lastSeen > 120_000) {
                    it.remove();
                    continue;
                }
                tr.ahead = ahead;
                if (ahead) tr.lastDist = d;
            }
        }

        CameraDb.Hit hit = null;
        if (enabled && moving) {
            hit = db.ahead(f.lat, f.lon, f.heading, alertDist, Float.isNaN(sustained) ? f.kmh : sustained, history);
        }
        if (hit != null && sec != null && hit.cam == sec.cam) hit = null; // already inside it
        if (hit != null) {
            Track tr = tracks.get(hit.cam);
            if (tr == null) {
                tr = new Track();
                tracks.put(hit.cam, tr);
            }
            if (tr.stage == Stage.PASSED) {
                // Passed already. It warns again only once we have driven on, or turned round, and come back to it.
                boolean turned = !Float.isNaN(tr.passedHeading) && CameraDb.angleDiff(f.heading, tr.passedHeading) > 120;
                if (odo - tr.passedOdo > REARM_M || turned) tr.stage = Stage.NONE;
                else hit = null;
            }
            if (hit != null) {
                // A road that only brushes the approach for a moment (a fork, a slip lane) must not set it off:
                // the first call waits until we have stayed on it for a short stretch, unless it is already close.
                if (tr.stage == Stage.NONE && (tr.firstOdo < 0 || f.t - tr.lastSeen > 5000)) tr.firstOdo = odo;
                boolean settled = odo - tr.firstOdo >= SETTLE_M || hit.distance <= NEAR_M;
                tr.lastDist = hit.distance;
                tr.lastSeen = f.t;
                tr.low = hit.low;
                tr.ahead = true;
                boolean over = f.kmh > hit.cam.limit;
                if (!hit.low) {
                    if (tr.stage == Stage.NONE && settled) {
                        s.speech.add("前方" + CameraDb.formatDistance(hit.distance) + hit.cam.kind
                                + (hit.cam.section ? "區間測速起點" : "測速照相") + "，速限" + hit.cam.limit);
                        tr.stage = hit.distance <= NEAR_M ? Stage.NEAR : Stage.APPROACH;
                    } else if (tr.stage == Stage.APPROACH && hit.distance <= NEAR_M) {
                        tr.stage = Stage.NEAR;
                        // Quiet unless it matters: the second call comes only when still above the limit.
                        if (over) s.speech.add("已超速，速限" + hit.cam.limit);
                    }
                }
                s.cam = hit.cam;
                s.distance = hit.distance;
                s.stage = tr.stage;
                s.low = hit.low;
                s.over = over && !hit.low;
            }
        }

        if (f.gps) last = f;
        fillSection(s, f.kmh, f.t);
        shown = s;
        return s;
    }

    /** Call about once a second when no fix arrives, so a lost signal shows instead of a stale average. */
    State onTick(long now) {
        if (last == null || now - last.t <= GAP_MS) return shown;
        State s = new State();
        if (sec != null) {
            s.section = sec.cam;
            s.signalLost = true;
            if (sec.length > 0) s.sectionLeft = Double.NaN; // position unknown until the signal returns
        }
        return s;
    }

    private void enterSection(CameraDb.Camera c, Fix f, double beyond, double before, State s) {
        CameraDb.Zone z = c.zoneFor(f.heading);
        sec = new Section();
        sec.cam = c;
        sec.length = z == null ? 0 : z.length;
        sec.driven = beyond;
        // When the crossing happened between two fixes (or inside a signal gap), place it in proportion.
        long prevT = last == null ? f.t : last.t;
        double span = before + beyond;
        sec.startT = span <= 0 ? f.t : prevT + Math.round((f.t - prevT) * (before / span));
        sec.estimated = last != null && f.t - last.t > GAP_MS;
        // One point cannot be the start for both directions, so for those records we do not claim "entering".
        s.speech.add((c.both ? "區間測速路段，速限" : "進入區間測速路段，速限") + c.limit
                + (sec.length > 0 ? "，全長" + CameraDb.formatDistance(sec.length) : ""));
    }

    private void advanceSection(Fix f, double step, boolean gap, State s) {
        sec.driven += step;
        if (gap || f.accuracy > BAD_ACCURACY_M) sec.estimated = true;
        double fromStart = CameraDb.distance(sec.cam.lat, sec.cam.lon, f.lat, f.lon);
        long elapsed = f.t - sec.startT;

        boolean leave = false;
        if (!Float.isNaN(f.kmh) && f.kmh < 3f) {
            if (sec.stoppedSince == 0) sec.stoppedSince = f.t;
            else if (f.t - sec.stoppedSince > STOPPED_MS) leave = true; // parked, or pulled off the road
        } else {
            sec.stoppedSince = 0;
        }
        if (sec.farthest > 300 && fromStart < 80) leave = true; // turned round and came back to the start
        sec.farthest = Math.max(sec.farthest, fromStart);

        if (sec.length > 0) {
            if (sec.driven >= sec.length) {
                double avg = elapsed > 0 ? sec.driven / (elapsed / 1000.0) * 3.6 : Double.NaN;
                s.speech.add(sec.estimated || Double.isNaN(avg) ? "區間測速結束" : "區間測速結束，平均時速" + Math.round(avg));
                finishSection();
                return;
            }
            if (fromStart > sec.length + 500) leave = true; // farther from the start than the zone is long
            if (elapsed > Math.max(600_000L, (long) (sec.length / (10 / 3.6) * 1000))) leave = true;
        } else if (sec.driven > UNKNOWN_CAP_M || elapsed > UNKNOWN_CAP_MS) {
            leave = true;
        }
        if (leave) finishSection();
    }

    private void finishSection() {
        Track tr = tracks.get(sec.cam);
        if (tr == null) {
            tr = new Track();
            tracks.put(sec.cam, tr);
        }
        tr.stage = Stage.PASSED;
        tr.passedOdo = odo;
        sec = null;
    }

    private void fillSection(State s, float kmh, long now) {
        if (sec == null) return;
        s.section = sec.cam;
        s.sectionEstimated = sec.estimated;
        double secs = (now - sec.startT) / 1000.0;
        s.sectionAvg = secs >= 3 ? sec.driven / secs * 3.6 : (Float.isNaN(kmh) ? Double.NaN : kmh);
        if (sec.length > 0) s.sectionLeft = Math.max(0, sec.length - sec.driven);
        if (s.cam == null) s.over = !Double.isNaN(s.sectionAvg) && s.sectionAvg > sec.cam.limit;
    }
}
