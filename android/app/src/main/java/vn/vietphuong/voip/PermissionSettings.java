package vn.vietphuong.voip;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

final class PermissionSettings {
    private static final int REQUEST = 710;
    private final MainActivity activity;
    private final List<Item> items = new ArrayList<>();
    private List<Item> setup = new ArrayList<>();
    private boolean waiting;

    PermissionSettings(MainActivity activity) {
        this.activity = activity;
        Uri app = Uri.parse("package:" + activity.getPackageName());
        NotificationManager notifications = activity.getSystemService(NotificationManager.class);
        items.add(new Item("Micro", "Bắt buộc · Thu tiếng khi đàm thoại.",
                Manifest.permission.RECORD_AUDIO, () -> granted(Manifest.permission.RECORD_AUDIO), null, true));
        items.add(new Item("Thông báo", "Bắt buộc để nhận báo cuộc gọi và tin nhắn khi chạy nền.",
                Build.VERSION.SDK_INT >= 33 ? Manifest.permission.POST_NOTIFICATIONS : null,
                notifications::areNotificationsEnabled, () -> new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()), true));
        items.add(new Item("Kênh cuộc gọi đến", "Cần bật để nhận thông báo cuộc gọi, kể cả khi khóa màn hình.",
                null, () -> {
                    NotificationChannel channel = notifications.getNotificationChannel(CallAlerts.CHANNEL);
                    return channel != null && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
                }, () -> new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())
                        .putExtra(Settings.EXTRA_CHANNEL_ID, CallAlerts.CHANNEL), true));
        if (Build.VERSION.SDK_INT >= 31) {
            items.add(new Item("Thiết bị lân cận", "Tùy chọn · Dùng tai nghe hoặc hệ thống ô tô Bluetooth khi gọi.",
                    Manifest.permission.BLUETOOTH_CONNECT, () -> granted(Manifest.permission.BLUETOOTH_CONNECT),
                    null, false));
        }
        if (Build.VERSION.SDK_INT >= 34) {
            items.add(new Item("Cuộc gọi toàn màn hình", "Cần bật để mở màn hình cuộc gọi khi máy đang khóa.",
                    null, notifications::canUseFullScreenIntent,
                    () -> new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app), true));
        }
        items.add(new Item("Chạy nền và pin", "Tùy chọn · Nếu báo cuộc gọi đến trễ, vào Pin và chọn Không hạn chế nếu máy có mục này.",
                null, () -> activity.getSystemService(PowerManager.class)
                        .isIgnoringBatteryOptimizations(activity.getPackageName()),
                () -> new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), false));
        String brand = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase(java.util.Locale.ROOT);
        if (brand.matches(".*(xiaomi|redmi|poco|oppo|realme|vivo|oneplus).*")) {
            items.add(new Item("Tự khởi động",
                    "Tùy chọn · Tìm Tự khởi động trong Cài đặt hoặc ứng dụng Bảo mật/Quản lý điện thoại, rồi bật cho Call Gia đình.",
                    null, null, null, false));
        }
    }

    private boolean granted(String permission) {
        return activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    void render(LinearLayout panel) {
        Button all = new Button(activity);
        all.setText("Thiết lập tất cả quyền cần thiết");
        all.setEnabled(!waiting && items.stream().anyMatch(item -> item.required && !item.enabled()));
        all.setOnClickListener(view -> {
            setup = new ArrayList<>();
            for (Item item : items) if (item.required && !item.enabled()) setup.add(item);
            next();
        });
        panel.addView(all);
        for (Item item : items) {
            TextView detail = new TextView(activity);
            detail.setTextColor(0xfff4f8fc);
            detail.setTextSize(15);
            detail.setText(item.name + "\n" + item.description + "\n" + (item.check == null
                    ? "Kiểm tra thủ công" : item.enabled() ? "Đã bật" : "Chưa bật"));
            panel.addView(detail);
            if (item.enabled()) continue;
            Button open = new Button(activity);
            open.setText(item.permission != null ? "Cấp quyền " + item.name : "Mở cài đặt " + item.name);
            open.setEnabled(!waiting);
            open.setOnClickListener(view -> launch(item));
            panel.addView(open);
        }
    }

    private void next() {
        while (!setup.isEmpty()) {
            Item item = setup.remove(0);
            if (!item.enabled()) {
                launch(item);
                return;
            }
        }
        activity.refreshPermissionSettings();
    }

    private void launch(Item item) {
        waiting = true;
        if (item.permission != null && !item.enabled()) {
            String key = "asked_" + item.permission;
            android.content.SharedPreferences prompts = activity.getSharedPreferences("permission_prompts", 0);
            if (!prompts.getBoolean(key, false) || activity.shouldShowRequestPermissionRationale(item.permission)) {
                prompts.edit().putBoolean(key, true).apply();
                activity.requestPermissions(new String[]{item.permission}, REQUEST);
                return;
            }
        }
        Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + activity.getPackageName()));
        try {
            activity.startActivityForResult(item.intent == null ? fallback : item.intent.get(), REQUEST);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            try {
                activity.startActivityForResult(fallback, REQUEST);
            } catch (android.content.ActivityNotFoundException | SecurityException noSettings) {
                android.widget.Toast.makeText(activity, "Mở Cài đặt Android → Ứng dụng → Call Gia đình.",
                        android.widget.Toast.LENGTH_LONG).show();
                finish(REQUEST);
            }
        }
    }

    void finish(int request) {
        if (request != REQUEST || !waiting) return;
        waiting = false;
        activity.getWindow().getDecorView().post(this::next);
    }

    private static final class Item {
        final String name;
        final String description;
        final String permission;
        final BooleanSupplier check;
        final java.util.function.Supplier<Intent> intent;
        final boolean required;

        Item(String name, String description, String permission, BooleanSupplier check,
                java.util.function.Supplier<Intent> intent, boolean required) {
            this.name = name;
            this.description = description;
            this.permission = permission;
            this.check = check;
            this.intent = intent;
            this.required = required;
        }

        boolean enabled() {
            return check != null && check.getAsBoolean();
        }
    }
}
