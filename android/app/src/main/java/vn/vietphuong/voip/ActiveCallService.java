package vn.vietphuong.voip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

/** Giữ Core SIP và cuộc gọi sống khi màn hình bị đóng hoặc ứng dụng chạy nền. */
public final class ActiveCallService extends Service implements CallSession.Owner {
    private static final String CHANNEL = "active_calls";
    private static final int NOTIFICATION_ID = 601;
    private static final String ACTION_PREWARM = "vn.vietphuong.voip.PREWARM";

    interface Screen {
        void render();

        void close();
    }

    final class Local extends Binder {
        ActiveCallService service() {
            return ActiveCallService.this;
        }
    }

    private final Local binder = new Local();
    private static ActiveCallService running;
    private CallSession session;
    private Screen screen;
    private boolean foreground;
    private String postedState = "";
    /** Đang dựng phiên pre-warm: chưa cho gỡ dịch vụ nền vừa được cấp. */
    private boolean prewarming;
    private boolean microphoneRequested;

    /**
     * Gọi từ Push ưu tiên cao: đăng ký SIP và nhận INVITE ngay khi máy đổ chuông, kể cả khi
     * màn hình cuộc gọi chưa mở. Không mở micro; bị Android từ chối thì luồng cũ vẫn chạy.
     */
    static void prewarm(Context context, String call, long deadline, String caller) {
        try {
            context.startForegroundService(new Intent(context, ActiveCallService.class)
                    .setAction(ACTION_PREWARM).putExtra("call", call).putExtra("deadline", deadline)
                    .putExtra("caller", caller).putExtra("preview", true)
                    .putExtra("started", SystemClock.elapsedRealtime()));
        } catch (IllegalStateException | SecurityException error) {
            Log.w("CallGiaDinh", "Không pre-warm được cuộc gọi: " + error.getClass().getSimpleName());
        }
    }

    /** Đang có cuộc gọi đổ chuông hoặc đàm thoại: không chen hộp thoại cập nhật. */
    static boolean busy() {
        return running != null && running.session != null && running.session.live();
    }

    @Override public void onCreate() {
        super.onCreate();
        running = this;
    }

    CallSession session() {
        return session;
    }

    void attach(Screen view) {
        screen = view;
    }

    void detach(Screen view) {
        if (screen == view) screen = null;
    }

    /** Nhận yêu cầu từ Activity đang hiển thị: tiếp tục phiên hiện có hoặc tạo phiên mới. */
    void handle(CallSession.Request request) {
        if (session != null && session.live() && (session.sameCall(request) || !session.declining())) {
            if (!session.sameCall(request)) {
                Toast.makeText(this, "Đang có cuộc gọi khác.", Toast.LENGTH_SHORT).show();
            } else if (session.awaitingAnswer && !request.preview) {
                if (request.decline) session.declineIncoming();
                else session.answer();
            }
            return;
        }
        if (session != null) session.release();
        session = new CallSession(getApplicationContext(), this, request);
        // Activity đang hiển thị nên được phép khởi động dịch vụ.
        keepStarted();
        session.start(request);
    }

    private void keepStarted() {
        try {
            startService(new Intent(this, ActiveCallService.class));
        } catch (IllegalStateException error) {
            Log.w("CallGiaDinh", "Không khởi động được dịch vụ cuộc gọi: " + error.getClass().getSimpleName());
        }
    }

    private void startPrewarm(Intent intent, int startId) {
        prewarming = true;
        // Android buộc startForeground trong vài giây sau startForegroundService.
        if (!foreground) {
            try {
                startForeground(NOTIFICATION_ID, baseNotification("Cuộc gọi đến", "Đang chuẩn bị kết nối").build(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL);
                foreground = true;
                postedState = "";
            } catch (SecurityException | IllegalStateException error) {
                Log.w("CallGiaDinh", "Không chạy được dịch vụ pre-warm: " + error.getClass().getSimpleName());
                prewarming = false;
                if (session == null) stopSelf(startId);
                return;
            }
        }
        if (session == null || !session.live() || session.declining()) {
            if (session != null) session.release();
            CallSession.Request request = CallSession.Request.from(intent,
                    intent.getLongExtra("started", SystemClock.elapsedRealtime()));
            session = new CallSession(getApplicationContext(), this, request);
            Log.i("CallGiaDinh", "PREWARM_STARTED call=" + request.wakeId);
            session.start(request);
            if (!session.live()) {
                // Hết hạn, đã hủy hoặc sai mạng: bỏ phiên, mở màn hình sẽ báo lý do.
                session.release();
                session = null;
            }
        }
        prewarming = false;
        if (session == null) {
            removeNotification();
            stopSelf(startId);
        } else {
            updateNotification();
        }
    }

    @Override public void onSessionChanged() {
        updateNotification();
        if (screen != null) screen.render();
    }

    @Override public void onSessionClosed(CallSession closed) {
        if (closed != session) return;
        Screen view = screen;
        if (view != null) view.close();
        session = null;
        removeNotification();
        stopSelf();
    }

    private void updateNotification() {
        if (prewarming) return;
        CallSession current = session;
        if (current == null || !current.live()) {
            removeNotification();
            return;
        }
        boolean microphone = !current.awaitingAnswer
                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        String state = current.talking + "|" + current.awaitingAnswer + "|" + microphone + "|" + current.peerName;
        if (foreground && state.equals(postedState)) return;
        Notification notification = notification(current);
        if (microphone && !microphoneRequested) {
            // Phiên pre-warm được khởi động từ nền: khởi động lại đúng lúc người dùng bấm Nghe
            // (màn hình đang hiển thị) để Android cho phép dịch vụ dùng micro. Chỉ một lần.
            microphoneRequested = true;
            keepStarted();
        }
        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL;
        boolean degraded = false;
        try {
            try {
                startForeground(NOTIFICATION_ID, notification,
                        microphone && android.os.Build.VERSION.SDK_INT >= 30
                                ? type | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : type);
            } catch (SecurityException error) {
                // Một số máy hạn chế dịch vụ micro khi đang khóa màn hình.
                startForeground(NOTIFICATION_ID, notification, type);
                degraded = true;
            }
            foreground = true;
            // Chưa được cấp micro thì lần đổi trạng thái sau thử lại.
            postedState = degraded ? "" : state;
        } catch (SecurityException | IllegalStateException error) {
            Log.w("CallGiaDinh", "Không chạy được dịch vụ cuộc gọi nền: " + error.getClass().getSimpleName());
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager.areNotificationsEnabled()) manager.notify(NOTIFICATION_ID, notification);
        }
    }

    private void removeNotification() {
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        foreground = false;
        postedState = "";
        microphoneRequested = false;
        getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
    }

    private Notification.Builder baseNotification(String title, String text) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL, "Cuộc gọi đang diễn ra", NotificationManager.IMPORTANCE_LOW);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        manager.createNotificationChannel(channel);

        Intent open = new Intent(this, AnswerActivity.class).setAction(AnswerActivity.ACTION_SHOW)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent click = PendingIntent.getActivity(this, 601, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.sym_action_call)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(click)
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
    }

    private Notification notification(CallSession current) {
        Notification.Builder builder = baseNotification(current.talking ? "Đang đàm thoại"
                : current.awaitingAnswer ? "Cuộc gọi đến" : "Đang kết nối cuộc gọi", current.peerName);
        if (current.talking) {
            builder.setWhen(System.currentTimeMillis()
                    - (SystemClock.elapsedRealtime() - current.connectedAt)).setUsesChronometer(true);
        }
        return builder.build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_PREWARM.equals(intent.getAction())) {
            startPrewarm(intent, startId);
            return START_NOT_STICKY;
        }
        if (session == null) stopSelf(startId);
        else updateNotification();
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override public void onDestroy() {
        running = null;
        if (session != null) session.release();
        session = null;
        removeNotification();
        super.onDestroy();
    }
}
