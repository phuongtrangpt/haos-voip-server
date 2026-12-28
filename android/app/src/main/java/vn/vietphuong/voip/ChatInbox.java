package vn.vietphuong.voip;

import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteException;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

/** Nơi duy nhất xử lý tin đến, dù qua Push hay kênh trực tiếp. Tin trùng được lọc bằng mã tin. */
final class ChatInbox {
    static final String CHAT_STORED = "vn.vietphuong.voip.CHAT_STORED";
    /** Kênh tin hiện tại: IMPORTANCE_HIGH để hiện thông báo nổi. Đổi id vì Android không cho nâng mức kênh đã có. */
    private static final String CHANNEL = "chat_alerts";
    /** Kênh cũ (IMPORTANCE_DEFAULT), được xóa khi tạo kênh mới. */
    private static final String OLD_CHANNEL = "family_messages";
    /** Đoạn chat đang hiện trên màn hình, hoặc null. */
    private static volatile String visiblePeer;
    /** Lần yêu cầu bật sáng màn hình gần nhất (elapsedRealtime), dùng chung cho cả ứng dụng. */
    private static long lastWakeAt = Long.MIN_VALUE;
    /** Tên appop bật sáng màn hình khi có tin (AppOpsManager.OPSTR_TURN_SCREEN_ON, Android 14 trở lên). */
    private static final String OP_TURN_SCREEN_ON = "android:turn_screen_on";
    /** Thời gian chờ trước khi đọc lại trạng thái màn hình sau khi yêu cầu bật sáng. */
    private static final long CHECK_SCREEN_MS = 500;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private ChatInbox() {
    }

    static void setVisiblePeer(Context context, String peer) {
        visiblePeer = peer;
        if (peer != null) context.getSystemService(NotificationManager.class).cancel("chat-" + peer, 1);
    }

    /**
     * Lưu một tin đến và báo cho người dùng. Chạy trên luồng nền.
     *
     * @param traceId mã dùng trong log để ghép với máy gửi
     * @return true khi tin đã nằm chắc trong máy (kể cả tin trùng) hoặc không cần lưu, nên được phép xác nhận
     */
    static boolean receive(Context context, String sender, String id, String body, String traceId, boolean live) {
        if (sender == null || !sender.matches("[1-9][0-9]{2,5}") || body == null || body.isEmpty()
                || body.length() > FileOffer.MAX_BODY || !FileOffer.validId(id)) return false;
        long started = SystemClock.elapsedRealtime();
        if (FileOffer.isNeed(body)) {
            String file = FileOffer.neededId(body);
            if (file != null) FileTransfers.onNeed(context, sender, file);
            return true;
        }
        FileOffer offer = FileOffer.parse(body);
        String shown = offer == null ? body : FileOffer.label(offer.name, offer.mime);
        PhoneBook book = PhoneBook.shared(context);
        boolean fresh;
        String name;
        try {
            fresh = offer == null ? book.saveMessage(id, sender, true, body)
                    : book.saveFile(offer.id, sender, true, offer.name, offer.mime, offer.size,
                            FileOffer.encodeKey(offer.key), FileTransfers.QUEUED);
            // Cả tin báo trùng: máy gửi nhắc lại nghĩa là họ chưa biết tệp đã tới hay còn dở.
            if (offer != null) FileTransfers.onOffer(context, sender, offer.id);
            name = book.nameOf(sender);
        } catch (SQLiteException error) {
            Log.w("CallGiaDinh", "Không lưu được tin đến: " + error.getClass().getSimpleName());
            return false;
        }
        // Tin trùng không báo và không bật sáng (quy tắc này nằm ở đây, trước khi tới ChatAlertRules).
        if (!fresh) return true;
        long elapsed = SystemClock.elapsedRealtime() - started;
        Log.i("CallGiaDinh", "CHAT id=" + traceId + " phase=received_local_store elapsed_ms=" + elapsed);
        if (live) Log.i("CallGiaDinh", "CHAT id=" + traceId + " phase=received_live elapsed_ms=" + elapsed);
        context.sendBroadcast(new Intent(CHAT_STORED).setPackage(context.getPackageName()));
        // Màn hình tắt thì đoạn chat đang mở không còn được coi là đang xem: tin của người đó vẫn phải báo.
        // onStop của MainActivity cũng xóa visiblePeer khi màn hình tắt.
        boolean interactive = context.getSystemService(PowerManager.class).isInteractive();
        if (!(interactive && sender.equals(visiblePeer))) notify(context, sender, name, shown, interactive);
        return true;
    }

    /** Tạo kênh mới nếu chưa có, rồi xóa kênh cũ. Kênh cũ bị người dùng tắt hẳn thì kênh mới cũng để tắt. */
    private static void ensureChannel(NotificationManager manager) {
        NotificationChannel old = manager.getNotificationChannel(OLD_CHANNEL);
        boolean oldOff = old != null && old.getImportance() == NotificationManager.IMPORTANCE_NONE;
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Tin nhắn",
                oldOff ? NotificationManager.IMPORTANCE_NONE : NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("Tin nhắn chat từ máy trong nhà");
        channel.enableVibration(true);
        channel.setSound(Settings.System.DEFAULT_NOTIFICATION_URI, new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
        // Kênh đã có thì Android giữ nguyên lựa chọn của người dùng, không ghi đè.
        manager.createNotificationChannel(channel);
        if (old != null) manager.deleteNotificationChannel(OLD_CHANNEL);
    }

    /**
     * Báo tin mới: thông báo nổi (nội dung chỉ hiện khi mở khóa) và bật sáng màn hình nếu quy tắc cho phép.
     * Chạy đồng bộ để lần bật sáng gần nhất được ghi đúng khi nhiều tin tới cùng lúc.
     */
    private static synchronized void notify(Context context, String sender, String name, String text,
                                            boolean interactive) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        ensureChannel(manager);
        boolean enabled = manager.areNotificationsEnabled();
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        boolean channelOff = channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE;
        if (enabled) {
            Intent open = new Intent(context, MainActivity.class)
                    .setData(Uri.parse("voip:chat/" + sender)).putExtra("chat_peer", sender)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent click = PendingIntent.getActivity(context, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            // Khi màn hình khóa chỉ hiện "Tin nhắn mới", không có tên hay nội dung tin.
            Notification publicVersion = new Notification.Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setContentTitle("Tin nhắn mới").build();
            manager.notify("chat-" + sender, 1, new Notification.Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_dialog_email)
                    .setContentTitle("Tin nhắn từ " + name)
                    .setContentText(text).setContentIntent(click).setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_MESSAGE)
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(publicVersion).build());
        }
        long now = SystemClock.elapsedRealtime();
        int appop = turnScreenOnMode(context);
        boolean dnd = ChatAlertRules.doNotDisturb(manager.getCurrentInterruptionFilter());
        String reason = ChatAlertRules.decide(interactive, enabled, channelOff, dnd, ActiveCallService.busy(),
                appop, now, lastWakeAt);
        boolean asked = false;
        if (ChatAlertRules.WAKE.equals(reason)) {
            asked = requestWake(context, appop);
            if (asked) lastWakeAt = now;
            else reason = "loi_bat_man_hinh";
        }
        // wake=1 nghĩa là đã yêu cầu hệ thống bật sáng, chưa chắc đã sáng: xem dòng screen_on bên dưới.
        // Log không ghi tên, số máy hay nội dung tin.
        Log.i("CallGiaDinh", "CHAT_ALERT wake=" + (asked ? 1 : 0) + " reason=" + reason + " appop=" + appop);
    }

    /** Mã appop TURN_SCREEN_ON của ứng dụng (APPOP_*), hoặc APPOP_UNKNOWN nếu không đọc được. */
    static int turnScreenOnMode(Context context) {
        try {
            AppOpsManager ops = context.getSystemService(AppOpsManager.class);
            return ops.unsafeCheckOpNoThrow(OP_TURN_SCREEN_ON, Process.myUid(), context.getPackageName());
        } catch (RuntimeException error) {
            // Tên appop có thể không tồn tại trên máy cũ: không chặn, để thử bật.
            return ChatAlertRules.APPOP_UNKNOWN;
        }
    }

    /**
     * Yêu cầu bật sáng màn hình trong WAKE_MS rồi nhả khóa; không mở Activity và không dùng full-screen intent.
     * ACQUIRE_CAUSES_WAKEUP đã lỗi thời từ API 33, nhưng cách thay thế (Activity.setTurnScreenOn) cần Activity,
     * nên vẫn dùng cờ này. Trên Android 15 trở lên, cờ chỉ có tác dụng khi ứng dụng được cấp appop
     * TURN_SCREEN_ON; hệ thống có thể bỏ cờ mà không báo lỗi, nên sau 500 ms đọc lại isInteractive() để ghi log.
     * ON_AFTER_RELEASE không dùng vì nó kéo dài thời gian sáng thêm. Lỗi (kể cả SecurityException) chỉ ghi log.
     * Không chặn luồng nhận tin: việc đọc lại chạy trên luồng chính sau 500 ms.
     */
    @SuppressWarnings("deprecation")
    private static boolean requestWake(Context context, int appop) {
        try {
            Context app = context.getApplicationContext();
            PowerManager power = app.getSystemService(PowerManager.class);
            PowerManager.WakeLock lock = power.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "CallGiaDinh:chat");
            lock.acquire(ChatAlertRules.WAKE_MS);
            MAIN.postDelayed(() -> Log.i("CallGiaDinh", "CHAT_ALERT screen_on="
                    + (power.isInteractive() ? 1 : 0) + " appop=" + appop), CHECK_SCREEN_MS);
            return true;
        } catch (RuntimeException error) {
            Log.w("CallGiaDinh", "CHAT_ALERT wake_failed " + error.getClass().getSimpleName());
            return false;
        }
    }
}
