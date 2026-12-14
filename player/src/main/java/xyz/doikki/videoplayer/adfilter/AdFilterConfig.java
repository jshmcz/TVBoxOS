package xyz.doikki.videoplayer.adfilter;

/**
 * Global switch for the HLS ad filter. Kept dependency-free (no app / SharedPreferences)
 * so the player module stays standalone. The app can toggle it at startup if needed.
 */
public final class AdFilterConfig {

    private static volatile boolean enabled = true;

    private AdFilterConfig() {
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
    }
}
