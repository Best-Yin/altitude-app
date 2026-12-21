package app.altimeter.overlay;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Keeps the speed camera data up to date independently of app updates.
 *
 * Three copies, tried in this order: the newest download, the one before it, and the copy shipped inside
 * the app. A download is checked (checksum, readable, plausible size, newer than what we have) before it
 * replaces anything, and whatever goes wrong the last good copy stays in use.
 * The checksum catches damaged or cut-off downloads; it is not a signature.
 */
final class CameraStore {

    interface Fetcher {
        byte[] get(String url) throws Exception;
    }

    interface Bundled {
        byte[] read() throws Exception;
    }

    static final class Loaded {
        CameraDb db;     // null when no copy could be read
        String source;   // "current", "previous" or "bundled"
        String problem;  // set when db is null
        boolean rolledBack; // the newest download was unusable and an older copy took its place
    }

    static final int MIN_COUNT = 1000;           // fewer records than this is not a full data set
    static final long CHECK_EVERY_MS = 24 * 3600_000L;
    static final long RETRY_AFTER_MS = 3600_000L; // after a failed check

    private final File dir;
    private final Bundled bundled;

    CameraStore(File dir, Bundled bundled) {
        this.dir = dir;
        this.bundled = bundled;
    }

    private File current() { return new File(dir, "current.json"); }
    private File currentSum() { return new File(dir, "current.sha256"); }
    private File previous() { return new File(dir, "previous.json"); }
    private File previousSum() { return new File(dir, "previous.sha256"); }
    private File state() { return new File(dir, "state.json"); }

    /** Reads the best copy available. Never throws. */
    Loaded load() {
        Loaded out = new Loaded();
        CameraDb db = readChecked(current(), currentSum());
        if (db != null) {
            out.db = db;
            out.source = "current";
            return out;
        }
        if (current().exists()) {
            // The newest download is damaged: fall back to the one before it.
            out.rolledBack = true;
            current().delete();
            currentSum().delete();
        }
        db = readChecked(previous(), previousSum());
        if (db != null) {
            previous().renameTo(current());
            previousSum().renameTo(currentSum());
            out.db = db;
            out.source = "previous";
            return out;
        }
        try {
            CameraDb b = new CameraDb();
            b.parse(bundled.read());
            if (b.size() < MIN_COUNT) throw new Exception("only " + b.size() + " records");
            out.db = b;
            out.source = "bundled";
        } catch (Exception e) {
            out.problem = String.valueOf(e.getMessage());
        }
        return out;
    }

    private static CameraDb readChecked(File data, File sum) {
        try {
            if (!data.exists() || !sum.exists()) return null;
            byte[] bytes = read(data);
            if (!sha256(bytes).equalsIgnoreCase(new String(read(sum), StandardCharsets.UTF_8).trim())) return null;
            CameraDb db = new CameraDb();
            db.parse(bytes);
            return db.size() >= MIN_COUNT ? db : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** True when it is time to ask the server again. */
    boolean due(long now) {
        try {
            JSONObject s = new JSONObject(new String(read(state()), StandardCharsets.UTF_8));
            long at = s.optLong("checkedAt", 0);
            return now - at >= (s.optBoolean("ok", false) ? CHECK_EVERY_MS : RETRY_AFTER_MS) || now < at;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Asks the server for newer data and installs it if it passes every check.
     *
     * @param inUse the database now in use (its date and size are what a download must beat)
     * @return "updated", "fresh" (nothing newer), or "failed: " and the reason. The copy in use is untouched
     *         unless the result is "updated".
     */
    String update(Fetcher net, String metaUrl, String dataUrl, CameraDb inUse, long now) {
        String result;
        try {
            JSONObject meta = new JSONObject(new String(net.get(metaUrl), StandardCharsets.UTF_8));
            String updated = meta.getString("updated");
            String sum = meta.getString("sha256");
            if (inUse != null && updated.compareTo(inUse.updated) <= 0) {
                result = "fresh";
            } else {
                byte[] bytes = net.get(dataUrl);
                String why = check(bytes, sum, updated, inUse);
                if (why != null) {
                    result = "failed: " + why;
                } else {
                    install(bytes, sum);
                    result = "updated";
                }
            }
        } catch (Exception e) {
            result = "failed: " + e;
        }
        try {
            JSONObject s = new JSONObject();
            s.put("checkedAt", now);
            s.put("ok", !result.startsWith("failed"));
            s.put("result", result);
            write(state(), s.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // without the note we simply ask again sooner
        }
        return result;
    }

    /** Why a download must not be used; null when it is good. */
    static String check(byte[] bytes, String expectedSum, String expectedDate, CameraDb inUse) {
        if (!sha256(bytes).equalsIgnoreCase(expectedSum.trim())) return "checksum mismatch";
        CameraDb db = new CameraDb();
        try {
            db.parse(bytes);
        } catch (Exception e) {
            return "unreadable";
        }
        if (!expectedDate.equals(db.updated)) return "date does not match";
        if (db.size() < MIN_COUNT) return "too few records";
        if (inUse != null && db.size() < inUse.size() * 0.8) return "far fewer records than before";
        return null;
    }

    private void install(byte[] bytes, String sum) throws Exception {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("cannot create " + dir);
        File tmp = new File(dir, "download.tmp");
        write(tmp, bytes);
        if (current().exists() && currentSum().exists()) {
            previous().delete();
            previousSum().delete();
            current().renameTo(previous());
            currentSum().renameTo(previousSum());
        }
        write(currentSum(), sum.trim().getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(current())) throw new Exception("cannot store the download");
    }

    static String sha256(byte[] bytes) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] read(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private void write(File f, byte[] bytes) throws Exception {
        if (!dir.isDirectory() && !dir.mkdirs()) throw new Exception("cannot create " + dir);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(bytes);
            out.getFD().sync();
        }
    }
}
