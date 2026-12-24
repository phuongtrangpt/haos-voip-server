package vn.vietphuong.voip;

import android.util.Log;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

public class WakeService extends FirebaseMessagingService {
    static final String CHAT_STORED = "vn.vietphuong.voip.CHAT_STORED";

    @Override public void onNewToken(String token) {
        DeviceSync.registerAsync(this);
    }

    @Override public void onMessageReceived(RemoteMessage message) {
        String extension = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).getString("extension", "");
        String call = message.getData().get("call");
        android.content.SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String event = message.getData().get("event");
        if ("busy_missed".equals(event)) {
            if (extension.equals(message.getData().get("extension"))) receiveMissedCall(message);
            return;
        }
        if ("chat_message".equals(event)) {
            if (extension.equals(message.getData().get("extension"))) receiveChat(message);
            return;
        }
        if ("cancel_call".equals(event)
                && extension.equals(message.getData().get("extension"))
                && call != null && call.matches("[a-f0-9]{32}")) {
            Log.i("CallGiaDinh", "PUSH_CANCEL_RECEIVED call=" + call);
            CallAlerts.markCancelled(this, call);
            preferences.edit().putString("push_status", "Đã nhận tín hiệu hủy cuộc gọi.")
                    .putLong("push_time", System.currentTimeMillis()).apply();
            return;
        }
        if ("incoming_call".equals(event) && extension.equals(message.getData().get("extension"))
                && call != null && call.matches("[a-f0-9]{32}")) {
            long sentAt = message.getSentTime();
            Log.i("CallGiaDinh", "PUSH_RECEIVED call=" + call + " sentMs=" + sentAt
                    + " receivedMs=" + System.currentTimeMillis());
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
                CallAlerts.show(this, call, message.getSentTime() + CallAlerts.WINDOW_MS,
                        message.getData().get("caller"));
                ActiveCallService.prewarm(this, call, message.getSentTime() + CallAlerts.WINDOW_MS,
                        message.getData().get("caller"));
                result = "Đã nhận Push và yêu cầu Android hiển thị thông báo.";
            } catch (RuntimeException error) {
                result = "Đã nhận Push. Android từ chối thông báo: " + error.getClass().getSimpleName();
            }
        }
        preferences.edit().putString("push_status", result)
                .putLong("push_time", System.currentTimeMillis()).apply();
    }
    private void receiveMissedCall(RemoteMessage message) {
        String id = message.getData().get("id");
        String sender = message.getData().get("sender");
        if (id == null || !id.matches("[a-f0-9]{32}")
                || sender == null || !sender.matches("[1-9][0-9]{2,5}")) return;
        try (PhoneBook book = new PhoneBook(this)) {
            if (!book.logMissed(id, sender, message.getSentTime())) return;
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

    private void receiveChat(RemoteMessage message) {
        String sender = message.getData().get("sender");
        String body = message.getData().get("body");
        String id = message.getData().get("id");
        if (sender == null || !sender.matches("[1-9][0-9]{2,5}") || body == null
                || body.isEmpty() || body.length() > 1000 || id == null || !id.matches("[a-f0-9]{32}")) return;
        long started = android.os.SystemClock.elapsedRealtime();
        try (PhoneBook book = new PhoneBook(this)) {
            if (!book.saveMessage(id, sender, true, body)) return;
        }
        String traceId = message.getData().get("trace_id");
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
