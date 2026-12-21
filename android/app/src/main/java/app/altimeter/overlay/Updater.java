package app.altimeter.overlay;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.os.Build;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Self-update from the project's download page: compares version numbers, downloads the newer APK and hands it
 * to the system installer. Android asks the user to confirm the first time; later updates can install silently.
 */
final class Updater {

    static final String ACTION_INSTALL_RESULT = "app.altimeter.overlay.INSTALL_RESULT";
    private static final String BASE = "https://best-yin.github.io/altitude-app/download/";

    static final String EXTRA_TOKEN = "token";
    /** Proves an install result came from our own session, not from another app. 0 = no session pending. */
    static volatile long token;

    static final class Release {
        int code;
        String name, apk;
    }

    static int installedCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? (int) pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) {
            return Integer.MAX_VALUE; // unknown: never offer an update
        }
    }

    static String installedName(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    /** The published release. Blocking; call off the main thread. */
    static Release latest() throws Exception {
        HttpURLConnection c = open(BASE + "version.json?t=" + System.currentTimeMillis());
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            JSONObject o = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            Release r = new Release();
            r.code = o.getInt("versionCode");
            r.name = o.getString("versionName");
            r.apk = o.optString("apk", "altitude-overlay.apk");
            if (!r.apk.matches("[A-Za-z0-9._-]+")) throw new IllegalArgumentException("apk name");
            return r;
        } finally {
            c.disconnect();
        }
    }

    /** Downloads the release straight into an install session and commits it. Blocking; call off the main thread. */
    static void downloadAndInstall(Context ctx, Release r) throws Exception {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(ctx.getPackageName());
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = pi.createSession(params);
        PackageInstaller.Session session = pi.openSession(id);
        try {
            HttpURLConnection c = open(BASE + r.apk + "?v=" + r.code);
            try (InputStream in = c.getInputStream(); OutputStream out = session.openWrite("base.apk", 0, -1)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                session.fsync(out);
            } finally {
                c.disconnect();
            }
            token = new java.security.SecureRandom().nextLong();
            Intent result = new Intent(ctx, MainActivity.class).setAction(ACTION_INSTALL_RESULT).putExtra(EXTRA_TOKEN, token);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            session.commit(PendingIntent.getActivity(ctx, 3, result, flags).getIntentSender());
        } catch (Exception e) {
            session.abandon();
            throw e;
        } finally {
            session.close();
        }
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setUseCaches(false);
        return c;
    }
}
