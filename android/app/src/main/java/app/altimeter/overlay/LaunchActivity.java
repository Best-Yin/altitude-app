package app.altimeter.overlay;

import android.app.Activity;

/** Invisible page that starts the floating window and leaves at once, so Google Maps stays in front. */
public class LaunchActivity extends Activity {

    @Override
    protected void onResume() {
        super.onResume();
        if (Perms.ready(this) && !OverlayService.running) {
            try {
                OverlayService.start(this);
            } catch (RuntimeException ignored) {
                // the system refused the start
            }
        }
        finish();
        overridePendingTransition(0, 0);
    }
}
