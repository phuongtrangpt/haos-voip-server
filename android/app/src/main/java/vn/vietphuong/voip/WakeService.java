package vn.vietphuong.voip;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

public class WakeService extends FirebaseMessagingService {
    @Override public void onMessageReceived(RemoteMessage message) {
        String extension = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).getString("extension", "");
        String call = message.getData().get("call");
        android.content.SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String event = message.getData().get("event");
        if ("cancel_call".equals(event)
                && extension.equals(message.getData().get("extension"))
                && call != null && call.matches("[a-f0-9]{32}")) {
            CallAlerts.markCancelled(this, call);
            preferences.edit().putString("push_status", "Đã nhận tín hiệu hủy cuộc gọi.")
                    .putLong("push_time", System.currentTimeMillis()).apply();
            return;
        }
        String result;
        if (!"incoming_call".equals(message.getData().get("event"))
                || !extension.equals(message.getData().get("extension"))
                || call == null || !call.matches("[a-f0-9]{32}")) {
            result = "Gói tin nhận được nhưng máy lẻ hoặc loại cuộc gọi không khớp.";
        } else if (CallAlerts.wasCancelled(this, call)) {
            result = "Tổng đài đã hủy cuộc gọi này.";
        } else if (message.getSentTime() + CallAlerts.WINDOW_MS <= System.currentTimeMillis()) {
            result = "Gói tin đã hết hạn. Kiểm tra giờ tự động trên điện thoại.";
        } else if (!getSystemService(android.app.NotificationManager.class).areNotificationsEnabled()) {
            result = "Đã nhận Push nhưng quyền thông báo đang tắt.";
        } else {
            try {
                CallAlerts.show(this, call, message.getSentTime() + CallAlerts.WINDOW_MS);
                result = "Đã nhận Push và yêu cầu Android hiển thị thông báo.";
            } catch (RuntimeException error) {
                result = "Đã nhận Push. Android từ chối thông báo: " + error.getClass().getSimpleName();
            }
        }
        preferences.edit().putString("push_status", result)
                .putLong("push_time", System.currentTimeMillis()).apply();
    }
}
