package app.altimeter.overlay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/** 13. Camera data updates: no network, bad downloads, damaged files. The last good copy must always survive. */
public class CameraStoreTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String META = "https://example.invalid/meta", DATA = "https://example.invalid/data";
    private byte[] shipped;
    private File dir;
    private CameraStore store;
    private final Map<String, byte[]> server = new HashMap<>();
    private final CameraStore.Fetcher net = url -> {
        byte[] b = server.get(url);
        if (b == null) throw new java.io.IOException("no network");
        return b;
    };

    @Before
    public void setUp() throws Exception {
        shipped = Files.readAllBytes(Paths.get("../../cameras.json"));
        dir = new File(tmp.getRoot(), "cameras");
        store = new CameraStore(dir, () -> shipped);
    }

    private byte[] dated(String date) {
        String s = new String(shipped, StandardCharsets.UTF_8);
        return s.replaceFirst("\"updated\":\"[^\"]*\"", "\"updated\":\"" + date + "\"").getBytes(StandardCharsets.UTF_8);
    }

    private void publish(byte[] data, String date) {
        publish(data, date, CameraStore.sha256(data));
    }

    private void publish(byte[] data, String date, String sum) {
        server.put(DATA, data);
        server.put(META, ("{\"updated\":\"" + date + "\",\"sha256\":\"" + sum + "\"}").getBytes(StandardCharsets.UTF_8));
    }

    @Test
    public void firstRunUsesTheCopyShippedInTheApp() {
        CameraStore.Loaded l = store.load();
        assertEquals("bundled", l.source);
        assertTrue(l.db.size() > 1500);
        assertNull(l.problem);
    }

    @Test
    public void noNetworkKeepsWhatWeHaveAndRetriesSooner() {
        CameraDb inUse = store.load().db;
        String r = store.update(net, META, DATA, inUse, 1_000_000L);
        assertTrue(r, r.startsWith("failed"));
        assertEquals("bundled", store.load().source);
        assertFalse(store.due(1_000_000L + CameraStore.RETRY_AFTER_MS - 1));
        assertTrue(store.due(1_000_000L + CameraStore.RETRY_AFTER_MS));
    }

    @Test
    public void newerDataIsInstalledAndUsed() {
        CameraDb inUse = store.load().db;
        publish(dated("2027-01-15T00:00:00Z"), "2027-01-15T00:00:00Z");
        assertEquals("updated", store.update(net, META, DATA, inUse, 5L));
        CameraStore.Loaded l = store.load();
        assertEquals("current", l.source);
        assertEquals("2027-01-15T00:00:00Z", l.db.updated);
        assertFalse("next look is a day away", store.due(5L + CameraStore.CHECK_EVERY_MS - 1));
        assertTrue(store.due(5L + CameraStore.CHECK_EVERY_MS));
    }

    @Test
    public void sameOrOlderDataIsLeftAlone() {
        CameraDb inUse = store.load().db;
        publish(shipped, inUse.updated);
        assertEquals("fresh", store.update(net, META, DATA, inUse, 5L));
        publish(dated("2020-01-01T00:00:00Z"), "2020-01-01T00:00:00Z");
        assertEquals("fresh", store.update(net, META, DATA, inUse, 6L));
        assertEquals("bundled", store.load().source);
    }

    @Test
    public void damagedDownloadIsRefused() {
        CameraDb inUse = store.load().db;
        byte[] good = dated("2027-01-15T00:00:00Z");
        byte[] cut = java.util.Arrays.copyOf(good, good.length / 2);
        publish(cut, "2027-01-15T00:00:00Z", CameraStore.sha256(good));
        String r = store.update(net, META, DATA, inUse, 5L);
        assertEquals("failed: checksum mismatch", r);
        assertEquals("bundled", store.load().source);
    }

    @Test
    public void downloadThatLostMostOfItsRecordsIsRefused() {
        CameraDb inUse = store.load().db;
        byte[] tiny = ("{\"updated\":\"2027-01-15T00:00:00Z\",\"cams\":[[25.0,121.5,50,null,\"x\",0]]}").getBytes(StandardCharsets.UTF_8);
        publish(tiny, "2027-01-15T00:00:00Z");
        assertEquals("failed: too few records", store.update(net, META, DATA, inUse, 5L));
        byte[] notJson = "<html>error</html>".getBytes(StandardCharsets.UTF_8);
        publish(notJson, "2027-01-15T00:00:00Z");
        assertEquals("failed: unreadable", store.update(net, META, DATA, inUse, 6L));
        assertEquals("bundled", store.load().source);
    }

    @Test
    public void damagedFileOnThePhoneRollsBackToThePreviousDownload() throws Exception {
        publish(dated("2027-01-15T00:00:00Z"), "2027-01-15T00:00:00Z");
        assertEquals("updated", store.update(net, META, DATA, store.load().db, 5L));
        publish(dated("2027-02-15T00:00:00Z"), "2027-02-15T00:00:00Z");
        assertEquals("updated", store.update(net, META, DATA, store.load().db, 6L));
        assertEquals("2027-02-15T00:00:00Z", store.load().db.updated);

        Files.write(new File(dir, "current.json").toPath(), "garbage".getBytes(StandardCharsets.UTF_8));
        CameraStore.Loaded l = store.load();
        assertTrue(l.rolledBack);
        assertEquals("previous", l.source);
        assertEquals("2027-01-15T00:00:00Z", l.db.updated);
        assertEquals("and it stays usable afterwards", "current", store.load().source);
    }

    @Test
    public void damagedOnlyDownloadFallsBackToTheShippedCopy() throws Exception {
        publish(dated("2027-01-15T00:00:00Z"), "2027-01-15T00:00:00Z");
        assertEquals("updated", store.update(net, META, DATA, store.load().db, 5L));
        Files.write(new File(dir, "current.json").toPath(), new byte[0]);
        CameraStore.Loaded l = store.load();
        assertTrue(l.rolledBack);
        assertEquals("bundled", l.source);
        assertNotNull(l.db);
    }

    @Test
    public void nothingReadableIsReportedNotHidden() {
        CameraStore broken = new CameraStore(dir, () -> {
            throw new java.io.IOException("asset missing");
        });
        CameraStore.Loaded l = broken.load();
        assertNull(l.db);
        assertNotNull(l.problem);
    }
}
