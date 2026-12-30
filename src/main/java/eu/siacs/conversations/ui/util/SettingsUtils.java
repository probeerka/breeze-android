package eu.siacs.conversations.ui.util;

import android.app.Activity;
import android.view.Window;
import android.view.WindowManager;

import eu.siacs.conversations.AppSettings;
import eu.siacs.conversations.utils.AppLockManager;

public class SettingsUtils {
    public static void applyScreenshotSetting(final Activity activity) {
        final var appSettings = new AppSettings(activity);
        final Window activityWindow = activity.getWindow();
        if (appSettings.isAllowScreenshots() && !AppLockManager.isLockEnabled(activity)) {
            activityWindow.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            activityWindow.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }
}
