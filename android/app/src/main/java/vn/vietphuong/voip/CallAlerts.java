package vn.vietphuong.voip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.media.AudioAttributes;
import android.os.Build;
import android.util.Log;
import android.widget.RemoteViews;
import android.media.RingtoneManager;

final class CallAlerts {
    static final long WINDOW_MS = 60_000;
    static final String CHANNEL = "incoming_calls_ringtone";

    static void createChannel(Context context) {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL, "Nhạc chuông cuộc gọi đến", NotificationManager.IMPORTANCE_HIGH);
        channel.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
        channel.enableVibration(true);
        context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    /** Tên hiển thị của máy gọi (danh bạ, không có thì "Máy lẻ N"); số rỗng thì để trống. */
    static String callerName(Context context, String number) {
        if (number.isEmpty()) return "";
        try (PhoneBook book = new PhoneBook(context)) {
            return book.nameOf(number);
        }
    }

    static void show(Context context, String call, long deadline, String caller) {
        String number = caller != null && caller.matches("[1-9][0-9]{2,5}") ? caller : "";
        String name = callerName(context, number);
        createChannel(context);
        Intent answer = new Intent(context, AnswerActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .setData(Uri.parse("voip:answer/" + call))
                .putExtra("call", call).putExtra("deadline", deadline).putExtra("caller", number);
        Intent dismiss = new Intent(context, AnswerActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .setData(Uri.parse("voip:dismiss/" + call))
                .putExtra("call", call).putExtra("deadline", deadline).putExtra("caller", number).putExtra("decline", true);
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent answerAction = PendingIntent.getActivity(context, 0, answer, flags);
        PendingIntent dismissAction = PendingIntent.getActivity(context, 0, dismiss, flags);
        Intent incoming = new Intent(context, AnswerActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .setData(Uri.parse("voip:ringing/" + call))
                .putExtra("call", call).putExtra("deadline", deadline).putExtra("caller", number).putExtra("preview", true);
        PendingIntent screen = PendingIntent.getActivity(context, 0, incoming, flags);
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.sym_action_call)
                .setContentTitle("Cuộc gọi VoIP đến")
                .setContentText(number.isEmpty() ? "Máy lẻ nội bộ đang gọi" : name)
                .setContentIntent(screen).setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setTimeoutAfter(Math.max(1, deadline - System.currentTimeMillis()));
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setStyle(Notification.CallStyle.forIncomingCall(
                    new android.app.Person.Builder().setName(number.isEmpty() ? "Máy lẻ nội bộ" : name).build(),
                    dismissAction, answerAction));
        } else {
            RemoteViews controls = new RemoteViews(context.getPackageName(), R.layout.notification_call_legacy);
            controls.setTextViewText(R.id.legacy_call_title, context.getString(R.string.legacy_call_title,
                    number.isEmpty() ? "Máy lẻ nội bộ" : name));
            controls.setOnClickPendingIntent(R.id.legacy_call_decline, dismissAction);
            controls.setOnClickPendingIntent(R.id.legacy_call_answer, answerAction);
            builder.setCustomBigContentView(controls)
                    .setCustomHeadsUpContentView(controls);
        }
        boolean fullscreen = Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent();
        // Luôn đặt: CallStyle không có fullScreenIntent bị từ chối; khi thiếu quyền Android chỉ hiện thông báo nổi.
        builder.setFullScreenIntent(screen, true);
        Notification notification = builder.build();
        // Lặp chuông và rung tới khi thông báo bị hủy (nghe, từ chối, hủy, hết giờ). Âm thanh do hệ thống
        // phát qua luồng chuông, nên vẫn tôn trọng chế độ im lặng và Không làm phiền.
        notification.flags |= Notification.FLAG_INSISTENT;
        manager.notify(call, 1, notification);
        Log.i("CallGiaDinh", "NOTIFICATION_POSTED call=" + call + " fullscreenAllowed=" + fullscreen);
    }

    static void markCancelled(Context context, String call) {
        android.content.SharedPreferences cancellations = context.getSharedPreferences("call_cancellations", 0);
        android.content.SharedPreferences.Editor edit = cancellations.edit();
        long now = System.currentTimeMillis();
        for (java.util.Map.Entry<String, ?> entry : cancellations.getAll().entrySet()) {
            if (!(entry.getValue() instanceof Long) || (Long) entry.getValue() <= now) {
                edit.remove(entry.getKey());
            }
        }
        edit.putLong(call, now + WINDOW_MS).apply();
        cancel(context, call);
    }

    static boolean wasCancelled(Context context, String call) {
        return context.getSharedPreferences("call_cancellations", 0).getLong(call, 0)
                > System.currentTimeMillis();
    }

    static void cancel(Context context, String call) {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        notifications.cancel(call, 1);
        notifications.cancel(call, 0);
    }
}
