package vn.vietphuong.voip;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import java.util.concurrent.TimeUnit;

/** Nhịp tim nền 15 phút và thử lại đăng ký Push token khi có mạng. */
public final class DeviceWorker extends Worker {
    private static final String PERIODIC = "device-heartbeat";
    private static final String RETRY = "push-token";

    public DeviceWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
    }

    static void schedule(Context context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(DeviceWorker.class, 15, TimeUnit.MINUTES)
                        .setConstraints(online()).addTag(PERIODIC).build());
    }

    static void retryRegistration(Context context) {
        WorkManager.getInstance(context).enqueueUniqueWork(RETRY, ExistingWorkPolicy.REPLACE,
                new OneTimeWorkRequest.Builder(DeviceWorker.class).setConstraints(online())
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build());
    }

    private static Constraints online() {
        return new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
    }

    @NonNull @Override public Result doWork() {
        Context context = getApplicationContext();
        boolean periodic = getTags().contains(PERIODIC);
        // Đang mở ứng dụng thì nhịp foreground đã lo, không ghi đè bằng background.
        if (periodic && !VoipApplication.isForeground()) DeviceSync.heartbeat(context, false);
        if (periodic && DeviceSync.config(context) != null) FileTransfers.resume(context, true);
        DeviceSync.Result registration;
        try {
            // Chung hàng đợi để không đảo thứ tự DELETE/PUT.
            registration = DeviceSync.QUEUE.submit(() -> DeviceSync.register(context, false)).get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Result.retry();
        } catch (java.util.concurrent.ExecutionException error) {
            return Result.failure();
        }
        return !periodic && registration == DeviceSync.Result.RETRY ? Result.retry() : Result.success();
    }
}
