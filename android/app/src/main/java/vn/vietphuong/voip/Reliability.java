package vn.vietphuong.voip;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

/** Quyền và cài đặt hệ thống cần để cuộc gọi đến đánh thức được máy. */
final class Reliability {
    private Reliability() {
    }

    static boolean notificationsAllowed(Context context) {
        return context.getSystemService(NotificationManager.class).areNotificationsEnabled();
    }

    static boolean fullScreenAllowed(Context context) {
        return Build.VERSION.SDK_INT < 34
                || context.getSystemService(NotificationManager.class).canUseFullScreenIntent();
    }

    static boolean batteryUnrestricted(Context context) {
        return context.getSystemService(PowerManager.class)
                .isIgnoringBatteryOptimizations(context.getPackageName());
    }

    static boolean xiaomi() {
        return Build.MANUFACTURER.toLowerCase(java.util.Locale.ROOT).matches(".*(xiaomi|redmi|poco).*");
    }

    static void openNotifications(Activity activity) {
        open(activity, new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()));
    }

    static void openFullScreen(Activity activity) {
        if (Build.VERSION.SDK_INT >= 34) {
            open(activity, new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    packageUri(activity)));
        }
    }

    static void openBattery(Activity activity) {
        open(activity, new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
    }

    static void openAutostart(Activity activity) {
        open(activity, new Intent().setComponent(new ComponentName("com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity")));
    }

    static void openXiaomiPermissions(Activity activity) {
        open(activity, new Intent("miui.intent.action.APP_PERM_EDITOR")
                .setClassName("com.miui.securitycenter",
                        "com.miui.permcenter.permissions.PermissionsEditorActivity")
                .putExtra("extra_pkgname", activity.getPackageName()));
    }

    private static Uri packageUri(Context context) {
        return Uri.parse("package:" + context.getPackageName());
    }

    /** Màn hình của hãng khác nhau giữa các bản ROM: không mở được thì về trang thông tin ứng dụng. */
    private static void open(Activity activity, Intent intent) {
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(activity)));
        }
    }
}
