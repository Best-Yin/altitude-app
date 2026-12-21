package app.altimeter.overlay;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;

/** The permission checks shared by the pages and the Google Maps watcher. */
final class Perms {

    static boolean location(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean overlay(Context c) {
        return Settings.canDrawOverlays(c);
    }

    /** Everything the floating window cannot work without. */
    static boolean ready(Context c) {
        return location(c) && overlay(c);
    }

    /** Whether the user switched on the Google Maps link in the system's accessibility settings. */
    static boolean mapsLink(Context c) {
        String on = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (on == null) return false;
        String me = new ComponentName(c, MapsWatcher.class).flattenToString();
        String meShort = new ComponentName(c, MapsWatcher.class).flattenToShortString();
        for (String s : on.split(":")) if (s.equalsIgnoreCase(me) || s.equalsIgnoreCase(meShort)) return true;
        return false;
    }
}
