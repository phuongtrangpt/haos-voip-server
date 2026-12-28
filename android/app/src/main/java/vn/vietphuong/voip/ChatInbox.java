package vn.vietphuong.voip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteException;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

/** Nơi duy nhất xử lý tin đến, dù qua Push hay kênh trực tiếp. Tin trùng được lọc bằng mã tin. */
final class ChatInbox {
    static final String CHAT_STORED = "vn.vietphuong.voip.CHAT_STORED";
    private static final String CHANNEL = "family_messages";
    /** Đoạn chat đang hiện trên màn hình, hoặc null. */
    private static volatile String visiblePeer;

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
        if (!fresh) return true;
        long elapsed = SystemClock.elapsedRealtime() - started;
        Log.i("CallGiaDinh", "CHAT id=" + traceId + " phase=received_local_store elapsed_ms=" + elapsed);
        if (live) Log.i("CallGiaDinh", "CHAT id=" + traceId + " phase=received_live elapsed_ms=" + elapsed);
        context.sendBroadcast(new Intent(CHAT_STORED).setPackage(context.getPackageName()));
        if (!sender.equals(visiblePeer)) notify(context, sender, name, shown);
        return true;
    }

    private static void notify(Context context, String sender, String name, String text) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Tin nhắn", NotificationManager.IMPORTANCE_DEFAULT));
        Intent open = new Intent(context, MainActivity.class)
                .setData(Uri.parse("voip:chat/" + sender)).putExtra("chat_peer", sender)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent click = PendingIntent.getActivity(context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        manager.notify("chat-" + sender, 1, new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_email)
                .setContentTitle("Tin nhắn từ " + name)
                .setContentText(text).setContentIntent(click).setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).build());
    }
}
