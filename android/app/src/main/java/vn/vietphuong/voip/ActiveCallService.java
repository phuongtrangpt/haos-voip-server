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
    /** Khóa CPU và Wi-Fi theo trạng thái cuộc gọi; không giữ khi không có cuộc gọi. */
    private CallWakeLocks wakeLocks;
    /** Mọi màn hình đang gắn vào dịch vụ. Chỉ một AnswerActivity được tồn tại (launchMode singleTask), nhưng vẫn giữ tập để không mất cập nhật. */
    private final java.util.Set<Screen> screens = new java.util.LinkedHashSet<>();
    private boolean foreground;
    private String postedState = "";
    /** Đang dựng phiên pre-warm: chưa cho gỡ dịch vụ nền vừa được cấp. */
    private boolean prewarming;
    private boolean microphoneRequested;
    /** Các phiên đã kết thúc nhưng Core còn chờ tổng đài xác nhận BYE/CANCEL/603; dịch vụ phải sống tới khi rỗng. */
    private final java.util.Set<CallSession> retiring = new java.util.HashSet<>();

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
        wakeLocks = new CallWakeLocks(getApplicationContext());
        running = this;
    }

    CallSession session() {
        return session;
    }

    void attach(Screen view) {
        screens.add(view);
    }

    void detach(Screen view) {
        screens.remove(view);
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
        if (session != null) releaseSession(session);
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
                stopIfIdle(startId);
                return;
            }
        }
        if (session == null || !session.live() || session.declining()) {
            if (session != null) releaseSession(session);
            CallSession.Request request = CallSession.Request.from(intent,
                    intent.getLongExtra("started", SystemClock.elapsedRealtime()));
            session = new CallSession(getApplicationContext(), this, request);
            Log.i("CallGiaDinh", "PREWARM_STARTED call=" + request.wakeId);
            session.start(request);
            if (!session.live()) {
                // Hết hạn, đã hủy hoặc sai mạng: bỏ phiên, mở màn hình sẽ báo lý do.
                releaseSession(session);
                session = null;
            }
        }
        prewarming = false;
        if (session == null) {
            stopIfIdle(startId);
        } else {
            updateNotification();
        }
    }

    @Override public void onSessionChanged() {
        syncWakeLocks();
        updateNotification();
        for (Screen view : new java.util.ArrayList<>(screens)) view.render();
    }

    @Override public void onSessionClosed(CallSession closed) {
        if (closed != session) return;
        // Đóng MỌI màn hình đang sống, kể cả bản sót, để không còn màn hình nào hiện phiên đã kết thúc.
        for (Screen view : new java.util.ArrayList<>(screens)) view.close();
        session = null;
        // Core còn chờ BYE/CANCEL được xác nhận: giữ dịch vụ nền sống, không để tiến trình bị đóng băng.
        if (closed.retiring()) retiring.add(closed);
        stopIfIdle(-1);
    }

    /** Ghi nhận phiên cũ bị thay thế: nếu Core của nó còn chờ tổng đài thì theo dõi để không dừng dịch vụ sớm. */
    private void releaseSession(CallSession old) {
        old.release();
        if (old.retiring()) retiring.add(old);
    }

    /**
     * Dừng dịch vụ chỉ khi không còn phiên nào và không còn Core nào đang chờ. Có Core đang chờ thì giữ
     * thông báo nhỏ; không bao giờ gỡ phiên mới đang chạy.
     */
    private void stopIfIdle(int startId) {
        syncWakeLocks();
        if (session != null || prewarming) return;
        if (!retiring.isEmpty()) {
            keepAliveForRetire();
            return;
        }
        removeNotification();
        if (startId < 0) stopSelf();
        else stopSelf(startId);
    }

    /** Giữ dịch vụ bằng thông báo nhỏ trong lúc Core kết thúc cuộc gọi; không mở màn hình. */
    private void keepAliveForRetire() {
        try {
            startForeground(NOTIFICATION_ID, baseNotification("Đang kết thúc cuộc gọi", "Chờ tổng đài xác nhận").build(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL);
            foreground = true;
            postedState = "";
        } catch (SecurityException | IllegalStateException error) {
            // Không dừng dịch vụ ở đây: Core cũ vẫn đang chờ tổng đài, dừng sẽ làm tiến trình có thể bị đóng băng.
            Log.w("CallGiaDinh", "Không giữ được dịch vụ khi kết thúc cuộc gọi: " + error.getClass().getSimpleName());
        }
    }

    @Override public void onRetired(CallSession retired) {
        retiring.remove(retired);
        // Sau khi gỡ phiên đã xong: khóa CPU không còn tính phiên vừa kết thúc.
        syncWakeLocks();
        if (session != null) {
            // Đã có cuộc gọi mới: để phiên đó quyết định thông báo, không dừng dịch vụ.
            updateNotification();
            return;
        }
        stopIfIdle(-1);
    }

    private void updateNotification() {
        if (prewarming) return;
        CallSession current = session;
        if (current == null || !current.live()) {
            // Phiên đã kết thúc nhưng Core cũ còn chờ tổng đài: không gỡ thông báo giữ dịch vụ.
            if (!retiring.isEmpty()) keepAliveForRetire();
            else removeNotification();
            return;
        }
        boolean microphone = !current.awaitingAnswer
                && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        // Camera chỉ là kiểu dịch vụ khi đang gửi hình và đã có quyền; kiểu này cũng tính vào khóa trạng thái.
        // Kiểu camera của dịch vụ có từ Android 11 (API 30); máy cũ hơn chỉ giữ micro.
        boolean camera = current.cameraOn() && android.os.Build.VERSION.SDK_INT >= 30
                && checkSelfPermission(android.Manifest.permission.CAMERA)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        String state = current.talking + "|" + current.awaitingAnswer + "|" + microphone + "|" + camera
                + "|" + current.peerName;
        if (foreground && state.equals(postedState)) return;
        Notification notification = notification(current);
        if (microphone && !microphoneRequested) {
            // Phiên pre-warm được khởi động từ nền: khởi động lại đúng lúc người dùng bấm Nghe
            // (màn hình đang hiển thị) để Android cho phép dịch vụ dùng micro. Chỉ một lần.
            microphoneRequested = true;
            keepStarted();
        }
        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL;
        int withMicrophone = microphone && android.os.Build.VERSION.SDK_INT >= 30
                ? type | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : type;
        boolean degraded = false;
        try {
            try {
                startForeground(NOTIFICATION_ID, notification,
                        camera && android.os.Build.VERSION.SDK_INT >= 30
                                ? withMicrophone | ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA : withMicrophone);
            } catch (SecurityException error) {
                // Máy hạn chế kiểu camera (hoặc micro khi khóa màn hình): hạ cấp dần, giữ micro nếu được.
                Log.w("CallGiaDinh", "Không chạy được dịch vụ với kiểu camera, hạ cấp");
                degraded = true;
                try {
                    startForeground(NOTIFICATION_ID, notification, withMicrophone);
                } catch (SecurityException retry) {
                    startForeground(NOTIFICATION_ID, notification, type);
                }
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
        syncWakeLocks();
        if (session == null) stopIfIdle(startId);
        else updateNotification();
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return binder;
    }

    /**
     * Đồng bộ khóa CPU/Wi-Fi với trạng thái cuộc gọi: CPU giữ từ lúc có cuộc gọi đến khi BYE được xác nhận;
     * Wi-Fi độ trễ thấp chỉ khi đang đàm thoại.
     */
    private void syncWakeLocks() {
        if (wakeLocks == null) return;
        CallSession current = session;
        boolean cpu = CallLockRules.cpuWanted(current != null, retiring.size());
        boolean talking = current != null && current.talking;
        boolean ending = current == null || current.ending;
        wakeLocks.sync(cpu, CallLockRules.wifiWanted(talking, ending));
    }

    @Override public void onDestroy() {
        if (wakeLocks != null) wakeLocks.release();
        running = null;
        if (session != null) session.release();
        session = null;
        removeNotification();
        super.onDestroy();
    }
}
