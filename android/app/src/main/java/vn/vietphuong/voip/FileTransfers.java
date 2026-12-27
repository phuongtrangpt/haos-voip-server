package vn.vietphuong.voip;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.OutOfQuotaPolicy;
import androidx.work.WorkManager;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Điều phối các tệp trong chat: thêm tệp để gửi, tự chạy tiếp, xóa. Việc chuyển nằm trong FileTransferWorker. */
final class FileTransfers {
    /** Trạng thái lưu trong bảng files. */
    static final String PREPARING = "preparing";
    static final String QUEUED = "queued";
    static final String ACTIVE = "active";
    static final String WAITING = "waiting";
    static final String PAUSED = "paused";
    static final String METERED = "metered";
    static final String DONE = "done";
    static final String FAILED = "failed";

    static final int MAX_PICK = 10;
    static final long PATIENCE_MS = 180_000;
    private static final long PERIODIC_PATIENCE_MS = 45_000;
    private static final long FOREGROUND_AGE_MS = 7 * 24 * 60 * 60_000L;
    private static final long PERIODIC_AGE_MS = 24 * 60 * 60_000L;

    /** Chép và nén tệp lần lượt để không giữ nhiều ảnh lớn trong RAM. */
    static final ExecutorService IO = Executors.newSingleThreadExecutor();
    /** Việc ngắn (bấm thử lại, xóa, lưu ra máy) không phải xếp sau một lần chép lớn. */
    static final ExecutorService LIGHT = Executors.newSingleThreadExecutor();
    /** Các tệp đang có luồng chuyển thật sự chạy; ngăn hai worker cùng ghi một tệp. */
    static final Set<String> RUNNING = ConcurrentHashMap.newKeySet();
    /** Máy nhận vừa xin gửi lại (mã tệp → thời điểm), worker đang chạy đọc để chờ thêm. */
    static final Map<String, Long> NEEDED = new ConcurrentHashMap<>();
    static final TransferSlots SENDING = new TransferSlots(2);
    static final TransferSlots RECEIVING = new TransferSlots(2);

    private FileTransfers() {
    }

    /** Thêm một tệp người dùng vừa chọn. Bong bóng hiện ngay, việc chép chạy ở luồng nền. */
    static void attach(Context context, String peer, Uri uri, boolean photo) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            PhoneBook book = PhoneBook.shared(app);
            String id = UUID.randomUUID().toString().replace("-", "");
            try {
                String name = FileStore.displayName(app, uri);
                String mime = FileStore.mimeOf(app, uri, name);
                if (photo && !FileOffer.isImage(mime)) mime = "image/jpeg";
                if (!book.saveFile(id, peer, false, name, mime, 0, FileOffer.encodeKey(FileCrypto.newKey()),
                        PREPARING)) return;
                ChatEvents.messages();
                FileStore.Prepared ready = FileStore.importFrom(app, id, uri, name, mime, photo);
                if (!FileCrypto.validSize(ready.file.length())) throw new FileStore.Problem("Tệp lớn hơn 200 MB");
                ContentValues value = new ContentValues();
                value.put("name", ready.name);
                value.put("mime", ready.mime);
                value.put("size", ready.file.length());
                value.put("path", ready.file.getPath());
                value.put("state", QUEUED);
                if (!book.updateFile(id, value)) {
                    // Người dùng đã xóa trong lúc đang chép.
                    FileStore.delete(app, id);
                    return;
                }
                book.updateBody(id, FileOffer.label(ready.name, ready.mime));
                ChatEvents.messages();
                start(app, id, PATIENCE_MS);
            } catch (IOException | RuntimeException error) {
                Log.w("CallGiaDinh", "FILE id=" + id + " phase=failed elapsed_ms=0");
                FileStore.delete(app, id);
                setState(app, id, FAILED, error instanceof FileStore.Problem
                        ? error.getMessage() : "Không chép được tệp");
            }
        });
    }

    /** Đổi trạng thái và báo giao diện; false khi tệp đã bị xóa. */
    static boolean setState(Context context, String id, String state, String detail) {
        ContentValues value = new ContentValues();
        value.put("state", state);
        value.put("detail", detail);
        return update(context, id, value);
    }

    static boolean update(Context context, String id, ContentValues value) {
        boolean kept;
        try {
            kept = PhoneBook.shared(context).updateFile(id, value);
        } catch (android.database.sqlite.SQLiteException error) {
            Log.w("CallGiaDinh", "Không lưu được trạng thái tệp: " + error.getClass().getSimpleName());
            return true;
        }
        ChatEvents.file(id);
        return kept;
    }

    /** Bắt đầu hoặc chạy tiếp một tệp. Mỗi mã tệp chỉ có một công việc; đang chạy thật thì giữ nguyên. */
    static void start(Context context, String id, long patience) {
        OneTimeWorkRequest work = new OneTimeWorkRequest.Builder(FileTransferWorker.class)
                .setInputData(new Data.Builder().putString("id", id).putLong("patience", patience).build())
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork("file-" + id,
                RUNNING.contains(id) ? ExistingWorkPolicy.KEEP : ExistingWorkPolicy.REPLACE, work);
    }

    /** Người dùng bấm vào bong bóng: chạy ngay, báo lại máy kia và cho phép dùng mạng di động. */
    static void retry(Context context, PhoneBook.FileEntry entry) {
        Context app = context.getApplicationContext();
        LIGHT.execute(() -> {
            ContentValues value = new ContentValues();
            if (!RUNNING.contains(entry.id)) value.put("state", QUEUED);
            value.put("detail", "");
            value.put("offers", 0);
            value.put("needed_at", 0);
            value.put("allow_metered", 1);
            if (update(app, entry.id, value)) start(app, entry.id, PATIENCE_MS);
        });
    }

    /** Tự chạy tiếp các tệp còn dở. Chỉ gọi từ luồng nền. */
    static void resume(Context context, boolean periodic) {
        long since = System.currentTimeMillis() - (periodic ? PERIODIC_AGE_MS : FOREGROUND_AGE_MS);
        for (PhoneBook.FileEntry entry : PhoneBook.shared(context).unfinishedFiles(since)) {
            if (!RUNNING.contains(entry.id)) {
                start(context, entry.id, periodic ? PERIODIC_PATIENCE_MS : PATIENCE_MS);
            }
        }
    }

    /** Có tin báo tệp, mới hoặc nhắc lại. Tệp đã nhận xong thì báo lại cho máy gửi. */
    static void onOffer(Context context, String sender, String id) {
        PhoneBook book = PhoneBook.shared(context);
        PhoneBook.FileEntry entry = book.file(id);
        // Mã trùng với tệp của người khác hoặc tệp mình gửi: bỏ qua.
        if (entry == null || !entry.incoming || !entry.peer.equals(sender)) return;
        if (DONE.equals(entry.state)) {
            ContentValues value = new ContentValues();
            value.put("reported", 0);
            book.updateFile(id, value);
        }
        if (!FAILED.equals(entry.state)) start(context, id, PATIENCE_MS);
    }

    /** Máy nhận nhờ bật lại lượt gửi. Chỉ phục vụ đúng tệp đã gửi cho chính máy đang hỏi. */
    static void onNeed(Context context, String sender, String id) {
        PhoneBook.FileEntry entry = PhoneBook.shared(context).file(id);
        if (entry == null || entry.incoming || !entry.peer.equals(sender) || entry.path.isEmpty()
                || PREPARING.equals(entry.state)) return;
        NEEDED.put(id, SystemClock.elapsedRealtime());
        SENDING.promote(id);
        start(context, id, PATIENCE_MS);
    }

    /** Xóa tệp và dòng tin khỏi máy này; worker đang chạy tự dừng khi không còn thấy dòng tệp. */
    static void delete(Context context, String id) {
        Context app = context.getApplicationContext();
        LIGHT.execute(() -> {
            PhoneBook.shared(app).deleteFile(id);
            WorkManager.getInstance(app).cancelUniqueWork("file-" + id);
            FileStore.delete(app, id);
            ChatEvents.messages();
        });
    }
}
