package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class PermissionsActivity extends Activity {
    private static final int MICROPHONE = 0, NOTIFICATIONS = 1, FULLSCREEN = 2;
    private static final int BLUETOOTH = 3, BATTERY = 4, AUTOSTART = 5, WAKE_SCREEN = 6;
    private static final int RUNTIME_REQUEST = 20, SETTINGS_REQUEST = 21;
    /** Trang hệ thống bật quyền bật sáng màn hình (Android 14 trở lên); máy không có thì ẩn mục này. */
    private static final String TURN_SCREEN_SETTINGS = "android.settings.TURN_SCREEN_ON_SETTINGS";
    private static final String[] TITLES = {"Microphone", "Thông báo", "Cuộc gọi toàn màn hình",
            "Bluetooth / Thiết bị lân cận", "Giới hạn pin và chạy nền", "Tự khởi động",
            "Bật sáng màn hình khi có tin nhắn"};
    private static final String[] DETAILS = {
            "Bắt buộc để người bên kia nghe được tiếng của bạn.",
            "Cần để nhận chuông và thông báo cuộc gọi đến khi ứng dụng chạy nền.",
            "Cần để mở màn hình nghe máy khi điện thoại khóa.",
            "Tùy chọn, dùng để gọi qua tai nghe hoặc hệ thống ô tô.",
            "Tùy chọn. Nếu cuộc gọi đến chậm hoặc bị bỏ lỡ, kiểm tra giới hạn pin của Call Gia đình.",
            "Tùy máy. Trên Xiaomi/Redmi, OPPO và Vivo, tìm Tự khởi động hoặc Quản lý khởi chạy trong Cài đặt rồi chọn Call Gia đình.",
            "Tùy chọn. Khi điện thoại tắt màn hình, tin chat tới sẽ bật sáng màn hình vài giây. Trên Android 14 trở lên cần bật quyền này."
    };
    private LinearLayout page;
    private final Button[] buttons = new Button[TITLES.length];
    private int next = -1;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) next = state.getInt("next", -1);
        CallAlerts.createChannel(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        page.setPadding(padding, padding, padding, padding);
        scroll.addView(page);
        setContentView(scroll);
        button("‹ Cài đặt", this::finish);
        text("Quyền ứng dụng", 26);
        button("Thiết lập tất cả quyền cần thiết", () -> {
            next = MICROPHONE;
            advance();
        });
        boolean wakeSettings = wakeSettingsAvailable();
        for (int i = 0; i < TITLES.length; i++) {
            final int item = i;
            TextView title = text(TITLES[i], 20);
            TextView detail = text(DETAILS[i], 15);
            buttons[i] = button("", () -> {
                next = -1;
                open(item);
            });
            // Mục bật sáng màn hình là tùy chọn: máy không có trang cài đặt thì ẩn cả nhãn, mô tả và nút.
            if (i == WAKE_SCREEN && !wakeSettings) {
                title.setVisibility(View.GONE);
                detail.setVisibility(View.GONE);
                buttons[i].setVisibility(View.GONE);
            }
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("next", next);
        super.onSaveInstanceState(state);
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    static boolean incomingEnabled(Activity activity) {
        NotificationManager manager = activity.getSystemService(NotificationManager.class);
        return notificationsEnabled(manager)
                && (Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent());
    }

    private static boolean notificationsEnabled(NotificationManager manager) {
        NotificationChannel channel = manager.getNotificationChannel(CallAlerts.CHANNEL);
        return manager.areNotificationsEnabled()
                && channel != null && channel.getImportance() >= NotificationManager.IMPORTANCE_HIGH;
    }

    private boolean granted(int item) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        switch (item) {
            case MICROPHONE: return allowed(Manifest.permission.RECORD_AUDIO);
            case NOTIFICATIONS: return notificationsEnabled(manager);
            case FULLSCREEN: return Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent();
            case BLUETOOTH: return Build.VERSION.SDK_INT < 31 || allowed(Manifest.permission.BLUETOOTH_CONNECT);
            case BATTERY: return getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
            case WAKE_SCREEN: return ChatInbox.turnScreenOnMode(this) == ChatAlertRules.APPOP_ALLOWED;
            default: return false;
        }
    }

    /** Máy có trang cài đặt bật sáng màn hình thì mới hiện mục này. */
    private boolean wakeSettingsAvailable() {
        return getPackageManager().resolveActivity(new Intent(TURN_SCREEN_SETTINGS), 0) != null;
    }

    /** Trạng thái theo appop: đã cho phép là đã bật; bị chặn là đang tắt; còn lại là chưa đặt. */
    private String wakeScreenStatus() {
        int mode = ChatInbox.turnScreenOnMode(this);
        if (mode == ChatAlertRules.APPOP_ALLOWED) return "Đã bật";
        if (ChatAlertRules.appopBlocked(mode)) return "Đang tắt · Mở cài đặt";
        return "Chưa bật · Mở cài đặt";
    }

    private boolean allowed(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void refresh() {
        for (int i = 0; i < buttons.length; i++) {
            boolean legacy = (i == FULLSCREEN && Build.VERSION.SDK_INT < 34)
                    || (i == BLUETOOTH && Build.VERSION.SDK_INT < 31);
            boolean enabled = granted(i);
            buttons[i].setText(legacy ? "Không cần cấp riêng trên Android này" :
                    i == AUTOSTART ? "Kiểm tra thủ công · Mở thông tin ứng dụng" :
                    i == BATTERY ? (enabled ? "Đã miễn tối ưu pin" : "Chưa miễn tối ưu pin · Mở cài đặt") :
                    i == WAKE_SCREEN ? wakeScreenStatus() :
                    enabled ? "Đã cấp" : "Chưa cấp hoặc bị giới hạn · Thiết lập");
            buttons[i].setContentDescription(TITLES[i] + ". " + buttons[i].getText());
            buttons[i].setEnabled(!legacy && (!enabled || i == BATTERY));
        }
    }

    private void advance() {
        refresh();
        while (next >= 0 && next <= FULLSCREEN) {
            int item = next++;
            if (!granted(item) && open(item)) return;
        }
        next = -1;
    }

    private boolean open(int item) {
        Uri app = Uri.fromParts("package", getPackageName(), null);
        Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app);
        switch (item) {
            case MICROPHONE:
                return runtime(Manifest.permission.RECORD_AUDIO, settings);
            case NOTIFICATIONS:
                if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS)) {
                    return runtime(Manifest.permission.POST_NOTIFICATIONS,
                            new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
                }
                settings = new Intent(getSystemService(NotificationManager.class).areNotificationsEnabled()
                        ? Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS : Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                        .putExtra(Settings.EXTRA_CHANNEL_ID, CallAlerts.CHANNEL);
                break;
            case FULLSCREEN:
                settings = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app);
                break;
            case BLUETOOTH:
                return runtime(Manifest.permission.BLUETOOTH_CONNECT, settings);
            case BATTERY:
                settings = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                break;
            case WAKE_SCREEN:
                return openTurnScreen(app);
            default:
                break;
        }
        return launch(settings);
    }

    /** Thử lần lượt: trang bật sáng có kèm package, không kèm, rồi trang chi tiết ứng dụng. */
    private boolean openTurnScreen(Uri app) {
        if (tryStart(new Intent(TURN_SCREEN_SETTINGS).setData(app))) return true;
        if (tryStart(new Intent(TURN_SCREEN_SETTINGS))) return true;
        return launch(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app));
    }

    /** Mở một trang không báo lỗi cho người dùng; trả về false nếu máy không mở được. */
    private boolean tryStart(Intent intent) {
        try {
            startActivityForResult(intent, SETTINGS_REQUEST);
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) {
            return false;
        }
    }

    private boolean runtime(String permission, Intent fallback) {
        android.content.SharedPreferences prompts = getPreferences(MODE_PRIVATE);
        if (prompts.getBoolean(permission, false) && !shouldShowRequestPermissionRationale(permission)) {
            return launch(fallback);
        }
        prompts.edit().putBoolean(permission, true).apply();
        requestPermissions(new String[]{permission}, RUNTIME_REQUEST);
        return true;
    }

    private boolean launch(Intent intent) {
        try {
            startActivityForResult(intent, SETTINGS_REQUEST);
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) {
            Toast.makeText(this, "Mở Cài đặt Android, tìm Call Gia đình và kiểm tra mục này thủ công.",
                    Toast.LENGTH_LONG).show();
            return false;
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == RUNTIME_REQUEST) advance();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == SETTINGS_REQUEST) advance();
    }

    private TextView text(String value, int size) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        page.addView(label);
        return label;
    }

    private Button button(String title, Runnable click) {
        Button button = new Button(this);
        button.setText(title);
        button.setAllCaps(false);
        button.setOnClickListener(view -> click.run());
        page.addView(button);
        return button;
    }
}
