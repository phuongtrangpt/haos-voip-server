package vn.vietphuong.voip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

public final class ActiveCallService extends Service {
    private static final String CHANNEL = "active_calls";
    private static final int NOTIFICATION_ID = 601;

    static void show(Context context, String peer, long connectedTime) {
        Intent service = new Intent(context, ActiveCallService.class)
                .putExtra("peer", peer).putExtra("when", connectedTime);
        try {
            context.startForegroundService(service);
        } catch (IllegalStateException | SecurityException error) {
            // Some phones restrict microphone services when the app is on the lock screen.
            showWithoutService(context, peer, connectedTime);
        }
    }

    private static void showWithoutService(Context context, String peer, long when) {
        if (android.os.Build.VERSION.SDK_INT >= 33
                && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager.areNotificationsEnabled()) {
            manager.notify(NOTIFICATION_ID, notification(context, peer, when));
        }
    }

    static void hide(Context context) {
        context.stopService(new Intent(context, ActiveCallService.class));
        context.getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
    }

    private static Notification notification(Context context, String peer, long when) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL, "Cuộc gọi đang diễn ra", NotificationManager.IMPORTANCE_LOW);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        manager.createNotificationChannel(channel);

        Intent open = new Intent(context, AnswerActivity.class).setAction("vn.vietphuong.voip.SHOW_ACTIVE_CALL")
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent click = PendingIntent.getActivity(context, 601, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.sym_action_call)
                .setContentTitle("Đang đàm thoại")
                .setContentText(peer)
                .setWhen(when)
                .setUsesChronometer(true)
                .setContentIntent(click)
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        String peer = intent.getStringExtra("peer");
        long when = intent.getLongExtra("when", 0);
        try {
            startForeground(NOTIFICATION_ID, notification(this, peer, when));
        } catch (SecurityException | IllegalStateException error) {
            showWithoutService(this, peer, when);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
