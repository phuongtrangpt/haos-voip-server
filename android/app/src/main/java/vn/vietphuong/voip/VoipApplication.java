package vn.vietphuong.voip;

import android.app.Activity;
import android.app.Application;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import com.google.firebase.FirebaseApp;
import com.google.firebase.FirebaseOptions;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class VoipApplication extends Application implements Application.ActivityLifecycleCallbacks {
    private static final long HEARTBEAT_MS = 30_000;
    private static volatile boolean foreground;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService heartbeats = Executors.newSingleThreadExecutor();
    private int started;
    private boolean serverMissing;
    private final Runnable beat = new Runnable() {
        @Override public void run() {
            send(true);
            handler.postDelayed(this, HEARTBEAT_MS);
        }
    };

    static boolean isForeground() {
        return foreground;
    }

    @Override public void onCreate() {
        super.onCreate();
        SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String appId = preferences.getString("app_id", "");
        String project = preferences.getString("project", "");
        String apiKey = preferences.getString("api_key", "");
        if (appId.matches("1:[0-9]+:android:[A-Za-z0-9]+") && !project.isEmpty()
                && !apiKey.isEmpty() && FirebaseApp.getApps(this).isEmpty()) {
            try {
                FirebaseApp.initializeApp(this, new FirebaseOptions.Builder()
                        .setApplicationId(appId).setProjectId(project).setApiKey(apiKey)
                        .setGcmSenderId(appId.split(":")[1]).build());
            } catch (IllegalArgumentException | IllegalStateException error) {
                android.util.Log.w("VoipApplication", "Firebase startup failed: " + error.getClass().getSimpleName());
            }
        }
        registerActivityLifecycleCallbacks(this);
        // Tiến trình mới: tin và tệp dở của tiến trình trước không còn ai lo.
        long born = System.currentTimeMillis();
        heartbeats.execute(() -> {
            try {
                PhoneBook.shared(this).failInterrupted(born);
            } catch (android.database.sqlite.SQLiteException error) {
                android.util.Log.w("CallGiaDinh", "Không dọn được tin dở: " + error.getClass().getSimpleName());
            }
        });
        // Lên lịch ngoài luồng chính để không làm chậm lúc Push đánh thức ứng dụng.
        heartbeats.execute(() -> {
            if (DeviceSync.config(this) != null) DeviceWorker.schedule(this);
        });
    }

    private void send(boolean isForeground) {
        if (serverMissing) return;
        heartbeats.execute(() -> {
            // Máy chủ cũ trả 404: ngừng gửi cho tới lần mở ứng dụng sau.
            if (DeviceSync.heartbeat(this, isForeground) == DeviceSync.Result.MISSING) {
                handler.post(() -> serverMissing = true);
            }
        });
    }

    @Override public void onActivityStarted(Activity activity) {
        if (++started == 1 && !foreground) {
            foreground = true;
            serverMissing = false;
            handler.post(beat);
            LiveChannel.start(this);
            heartbeats.execute(() -> {
                if (DeviceSync.config(this) != null) FileTransfers.resume(this, false);
            });
        }
    }

    @Override public void onActivityStopped(Activity activity) {
        if (--started > 0 || activity.isChangingConfigurations()) return;
        foreground = false;
        handler.removeCallbacks(beat);
        LiveChannel.stop();
        send(false);
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) {
    }

    @Override public void onActivityResumed(Activity activity) {
    }

    @Override public void onActivityPaused(Activity activity) {
    }

    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {
    }

    @Override public void onActivityDestroyed(Activity activity) {
    }
}
