package app.altimeter.overlay;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Brings up the floating window when Google Maps comes to the front. It only learns which app is in front;
 * it never reads what is on the screen (the service is declared without access to window content).
 */
public class MapsWatcher extends AccessibilityService {

    private static final String MAPS = "com.google.android.apps.maps";
    private boolean mapsInFront;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = e.getPackageName(), cls = e.getClassName();
        if (pkg == null || cls == null || getPackageName().contentEquals(pkg)) return;
        // Only a change of activity counts; keyboards, dialogs and the notification shade do not.
        try {
            getPackageManager().getActivityInfo(new ComponentName(pkg.toString(), cls.toString()), 0);
        } catch (Exception notAnActivity) {
            return;
        }
        boolean maps = MAPS.contentEquals(pkg);
        if (maps && !mapsInFront && !OverlayService.running && Perms.ready(this)) {
            // A service that reads location may only be started from a visible page, so an invisible one does it.
            try {
                startActivity(new Intent(this, LaunchActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
            } catch (RuntimeException ignored) {
                // the system refused; the window can still be started from the app
            }
        }
        mapsInFront = maps;
    }

    @Override
    public void onInterrupt() {
    }
}
