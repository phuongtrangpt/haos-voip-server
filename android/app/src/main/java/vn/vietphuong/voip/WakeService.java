package vn.vietphuong.voip;

import android.content.SharedPreferences;
import android.util.Log;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import java.util.Map;

public class WakeService extends FirebaseMessagingService {
    static final String CHAT_STORED = "vn.vietphuong.voip.CHAT_STORED";

    @Override public void onNewToken(String token) {
        DeviceSync.registerAsync(this);
    }

    @Override public void onMessageReceived(RemoteMessage message) {
        SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        Map<String, String> data = message.getData();
        if ("sealed".equals(data.get("event"))) {
            // Gói niêm phong (docs/cau-noi-push.md mục 3): giải bằng mật khẩu và số máy đang lưu.
            Map<String, String> opened = openSealed(preferences, data);
            if (opened == null) {
                Log.w("CallGiaDinh", "PUSH_SEALED_IGNORED");
                preferences.edit().putString("push_status", "Gói Push niêm phong không giải được, đã bỏ qua.")
                        .putLong("push_time", System.currentTimeMillis()).apply();
                return;
            }
            data = opened;
        }
        handle(data, message.getSentTime(), preferences);
    }

    /** Giải gói niêm phong; trả null khi không giải được. Không ghi khóa, mật khẩu hay nội dung ra log. */
    private Map<String, String> openSealed(SharedPreferences preferences, Map<String, String> data) {
        if (!"1".equals(data.get("v"))) return null;
        return PushSeal.open(preferences.getString("password", ""), preferences.getString("extension", ""),
                data.get("box"));
    }

    /** Xử lý data message đã có nội dung rõ, dù đến trực tiếp hay sau khi giải niêm phong. */
    private void handle(Map<String, String> data, long sentTime, SharedPreferences preferences) {
        String extension = preferences.getString("extension", "");
        String call = data.get("call");
        String event = data.get("event");
        if ("busy_missed".equals(event)) {
            if (extension.equals(data.get("extension"))) receiveMissedCall(data, sentTime);
            return;
        }
        if ("chat_message".equals(event)) {
            if (extension.equals(data.get("extension"))) receiveChat(data, sentTime);
            return;
        }
        if ("cancel_call".equals(event)
                && extension.equals(data.get("extension"))
                && call != null && call.matches("[a-f0-9]{32}")) {
            Log.i("CallGiaDinh", "PUSH_CANCEL_RECEIVED call=" + call);
            CallAlerts.markCancelled(this, call);
            preferences.edit().putString("push_status", "Đã nhận tín hiệu hủy cuộc gọi.")
                    .putLong("push_time", System.currentTimeMillis()).apply();
            return;
        }
        if ("incoming_call".equals(event) && extension.equals(data.get("extension"))
                && call != null && call.matches("[a-f0-9]{32}")) {
            Log.i("CallGiaDinh", "PUSH_RECEIVED call=" + call + " sentMs=" + sentTime
                    + " receivedMs=" + System.currentTimeMillis());
        }
        String result;
        if (!"incoming_call".equals(data.get("event"))
                || !extension.equals(data.get("extension"))
                || call == null || !call.matches("[a-f0-9]{32}")) {
            result = "Gói tin nhận được nhưng máy lẻ hoặc loại cuộc gọi không khớp.";
        } else if (CallAlerts.wasCancelled(this, call)) {
            result = "Tổng đài đã hủy cuộc gọi này.";
        } else if (sentTime + CallAlerts.WINDOW_MS <= System.currentTimeMillis()) {
            result = "Gói tin đã hết hạn. Kiểm tra giờ tự động trên điện thoại.";
        } else if (!getSystemService(android.app.NotificationManager.class).areNotificationsEnabled()) {
            result = "Đã nhận Push nhưng quyền thông báo đang tắt.";
        } else {
            try {
                CallAlerts.show(this, call, sentTime + CallAlerts.WINDOW_MS, data.get("caller"));
                ActiveCallService.prewarm(this, call, sentTime + CallAlerts.WINDOW_MS, data.get("caller"));
                result = "Đã nhận Push và yêu cầu Android hiển thị thông báo.";
            } catch (RuntimeException error) {
                result = "Đã nhận Push. Android từ chối thông báo: " + error.getClass().getSimpleName();
            }
        }
        preferences.edit().putString("push_status", result)
                .putLong("push_time", System.currentTimeMillis()).apply();
    }

    private void receiveMissedCall(Map<String, String> data, long sentTime) {
        String id = data.get("id");
        String sender = data.get("sender");
        if (id == null || !id.matches("[a-f0-9]{32}")
                || sender == null || !sender.matches("[1-9][0-9]{2,5}")) return;
        try (PhoneBook book = new PhoneBook(this)) {
            if (!book.logMissed(id, sender, sentTime)) return;
        }
        android.app.NotificationManager manager = getSystemService(android.app.NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        String channel = "missed_calls";
        manager.createNotificationChannel(new android.app.NotificationChannel(channel,
                "Cuộc gọi nhỡ", android.app.NotificationManager.IMPORTANCE_LOW));
        android.content.Intent open = new android.content.Intent(this, MainActivity.class)
                .setData(android.net.Uri.parse("voip:missed/" + sender)).putExtra("open_history", true)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
        android.app.PendingIntent click = android.app.PendingIntent.getActivity(this, 0, open,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
        String name;
        try (PhoneBook book = new PhoneBook(this)) {
            name = book.nameOf(sender);
        }
        manager.notify("missed-" + sender, 1, new android.app.Notification.Builder(this, channel)
                .setSmallIcon(android.R.drawable.sym_action_call)
                .setContentTitle("Cuộc gọi nhỡ")
                .setContentText(name + " gọi khi bạn đang bận")
                .setContentIntent(click).setAutoCancel(true).build());
    }

    private void receiveChat(Map<String, String> data, long sentTime) {
        String sender = data.get("sender");
        String body = data.get("body");
        String id = data.get("id");
        if (sender == null || !sender.matches("[1-9][0-9]{2,5}") || body == null
                || body.isEmpty() || body.length() > 1000 || id == null || !id.matches("[a-f0-9]{32}")) return;
        long started = android.os.SystemClock.elapsedRealtime();
        try (PhoneBook book = new PhoneBook(this)) {
            if (!book.saveMessage(id, sender, true, body)) return;
        }
        String traceId = data.get("trace_id");
        if (traceId == null || !traceId.matches("[a-f0-9]{32}")) traceId = id;
        Log.i("CallGiaDinh", "CHAT id=" + traceId + " phase=received_local_store elapsed_ms="
                + (android.os.SystemClock.elapsedRealtime() - started));
        sendBroadcast(new android.content.Intent(CHAT_STORED).setPackage(getPackageName()));
        android.app.NotificationManager manager = getSystemService(android.app.NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        String channel = "family_messages";
        manager.createNotificationChannel(new android.app.NotificationChannel(
                channel, "Tin nhắn", android.app.NotificationManager.IMPORTANCE_DEFAULT));
        android.content.Intent open = new android.content.Intent(this, MainActivity.class)
                .setData(android.net.Uri.parse("voip:chat/" + sender)).putExtra("chat_peer", sender)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
        android.app.PendingIntent click = android.app.PendingIntent.getActivity(this, 0, open,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
        String name;
        try (PhoneBook book = new PhoneBook(this)) {
            name = book.nameOf(sender);
        }
        manager.notify("chat-" + sender, 1, new android.app.Notification.Builder(this, channel)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("Tin nhắn từ " + name)
                .setContentText(body).setContentIntent(click).setAutoCancel(true)
                .setVisibility(android.app.Notification.VISIBILITY_PRIVATE).build());
    }
}
