package tw.nekomimi.nekogram.helpers;

import android.app.Application;

import org.telegram.ui.ActionBar.BaseFragment;

import java.util.HashMap;

/**
 * Privacy build: Firebase Analytics and Sentry were removed entirely
 * (dependencies, SDK initialisation and the persistent random user id).
 * This stub keeps the original public API so call sites compile unchanged,
 * but nothing is collected, stored or sent anywhere.
 */
public class AnalyticsHelper {

    public static boolean sendBugReport = false;
    public static boolean analyticsDisabled = true;
    public static String userId = "";

    public static void start(Application application) {
        // Delete the random analytics id stored by earlier versions.
        try {
            application.getSharedPreferences("nekoanalytics", Application.MODE_PRIVATE)
                    .edit().clear().apply();
        } catch (Exception ignored) {
        }
    }

    public static void captureException(Exception e) {
    }

    public static void trackFragmentLifecycle(String lifecycle, BaseFragment fragment) {
    }

    public static void trackEvent(String event, HashMap<String, String> map) {
    }

    public static boolean isSettingsAvailable() {
        return false;
    }

    public static void setAnalyticsDisabled() {
        analyticsDisabled = true;
    }

    public static void toggleSendBugReport() {
        sendBugReport = false;
    }
}
