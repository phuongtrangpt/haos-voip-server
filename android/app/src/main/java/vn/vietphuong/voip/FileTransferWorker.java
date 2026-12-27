package vn.vietphuong.voip;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentValues;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.work.ForegroundInfo;
import androidx.work.ListenableWorker;
import androidx.work.WorkerParameters;
import com.google.common.util.concurrent.ListenableFuture;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Chuyển một tệp theo docs/chat-truc-tiep.md mục 1.3. Mỗi mã tệp là một công việc riêng. Chạy trên nhóm luồng riêng vì
 * có thể chờ máy kia vài phút, không được chiếm luồng của DeviceWorker. Không ghi khóa, tên hay nội dung ra log.
 */
public final class FileTransferWorker extends ListenableWorker {
    private static final String OLD_SERVER = "Máy chủ danh bạ cần bản 0.5.0 để gửi ảnh và tệp";
    private static final String NO_DIRECTORY = "Cần thiết lập Đồng bộ danh bạ để gửi ảnh và tệp";
    private static final String BAD_CODE = "Mã đồng bộ danh bạ hết hiệu lực";
    private static final String DENIED = "Danh bạ không cho hai máy này trao đổi tệp";
    private static final String FULL = "Điện thoại không đủ dung lượng trống";
    private static final String GONE = "Tệp gốc không còn trong máy, hãy chọn lại";
    private static final String UNWRITABLE = "Không ghi được tệp vào máy";

    private static final ExecutorService POOL = Executors.newCachedThreadPool();
    private static final long[] BACKOFF_MS = {1_000, 2_000, 5_000, 15_000};
    /** Máy chủ giữ tối đa 4 mảnh kể từ mảnh máy nhận đang cần. */
    private static final int WINDOW = 4;
    /** Hết một lượt chờ 25 giây mà máy gửi chưa có mặt thì nhờ bật lại. */
    private static final long NEED_AFTER_MS = 24_000;
    private static final long REPEAT_MS = 10 * 60_000L;
    private static final int MAX_OFFERS = 4;
    private static final int MAX_RETRIES = 5;
    private static final long METERED_LIMIT = 20L * 1024 * 1024;

    /** Kết thúc sớm với kết quả đã chọn. */
    private static final class Finish extends Exception {
        final transient Result result;

        Finish(Result result) {
            super(null, null, false, false);
            this.result = result;
        }
    }

    /** ListenableFuture tối giản, để không thêm thư viện. */
    private static final class Task<T> extends FutureTask<T> implements ListenableFuture<T> {
        private final List<Runnable> listeners = new ArrayList<>();

        Task(Callable<T> body) {
            super(body);
        }

        @Override public void addListener(@NonNull Runnable listener, @NonNull Executor executor) {
            Runnable call = () -> executor.execute(listener);
            synchronized (listeners) {
                if (!isDone()) {
                    listeners.add(call);
                    return;
                }
            }
            call.run();
        }

        @Override protected void done() {
            List<Runnable> ready;
            synchronized (listeners) {
                ready = new ArrayList<>(listeners);
                listeners.clear();
            }
            ready.forEach(Runnable::run);
        }
    }

    private final LiveApi.Handle request = new LiveApi.Handle();
    private final Context context;
    private final PhoneBook book;
    private final long started = SystemClock.elapsedRealtime();
    private String id;
    private long patience;
    private PhoneBook.FileEntry file;
    private DeviceSync.Config config;
    private int failures;

    public FileTransferWorker(@NonNull Context context, @NonNull WorkerParameters parameters) {
        super(context, parameters);
        this.context = context;
        book = PhoneBook.shared(context);
    }

    @NonNull @Override public ListenableFuture<Result> startWork() {
        Task<Result> task = new Task<>(this::work);
        POOL.execute(task);
        return task;
    }

    @Override public void onStopped() {
        // Đóng TLS là thao tác mạng nên không làm trên luồng gọi onStopped.
        POOL.execute(request::cancel);
    }

    /** Chỉ Android 10–11 mới chạy việc ưu tiên bằng dịch vụ nền có thông báo. */
    @NonNull @Override public ListenableFuture<ForegroundInfo> getForegroundInfoAsync() {
        Task<ForegroundInfo> task = new Task<>(() -> {
            String channel = "file_transfers";
            context.getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(
                    channel, "Chuyển ảnh và tệp", NotificationManager.IMPORTANCE_LOW));
            return new ForegroundInfo(getId().hashCode(), new Notification.Builder(context, channel)
                    .setSmallIcon(android.R.drawable.stat_sys_upload)
                    .setContentTitle("Đang chuyển ảnh hoặc tệp").setOngoing(true).build());
        });
        task.run();
        return task;
    }

    private Result work() {
        id = getInputData().getString("id");
        patience = getInputData().getLong("patience", FileTransfers.PATIENCE_MS);
        if (!FileOffer.validId(id)) return Result.failure();
        // Worker cũ của tệp này còn đang dừng: để WorkManager gọi lại sau ít giây.
        if (!FileTransfers.RUNNING.add(id)) return Result.retry();
        CallPause.enter();
        try {
            file = book.file(id);
            if (file == null || FileTransfers.PREPARING.equals(file.state)) return Result.success();
            config = DeviceSync.config(context);
            if (config == null) return fail(NO_DIRECTORY);
            return file.incoming ? receive() : send();
        } catch (Finish finish) {
            return finish.result;
        } catch (InterruptedException error) {
            return Result.retry();
        } catch (RuntimeException error) {
            Log.w("CallGiaDinh", "FILE id=" + id + " phase=failed error=" + error.getClass().getSimpleName());
            return again();
        } finally {
            CallPause.leave();
            FileTransfers.SENDING.release(id);
            FileTransfers.RECEIVING.release(id);
            FileTransfers.RUNNING.remove(id);
        }
    }

    // ---- Bên gửi ----

    private Result send() throws InterruptedException, Finish {
        File source = new File(file.path);
        if (!FileCrypto.validSize(file.size) || source.length() != file.size) return fail(GONE);
        int count = FileCrypto.chunks(file.size);
        switch (LiveChannel.probe(context, config, request)) {
            case OLD_SERVER: return fail(OLD_SERVER);
            case DENIED: return fail(BAD_CODE);
            case UNREACHABLE:
                state(FileTransfers.WAITING);
                return again();
            default: break;
        }
        byte[] key = FileOffer.decodeKey(file.key);
        int rotations = 0;
        slot(FileTransfers.SENDING, rotations);
        int offers = file.offers;
        boolean offeredNow = false;
        long quietSince = SystemClock.elapsedRealtime();
        int uploaded = -1;
        int lastNext = -1;
        boolean firstChunk = true;
        while (true) {
            if (waitForCall()) quietSince = SystemClock.elapsedRealtime();
            if (FileTransfers.NEEDED.remove(id) != null) quietSince = SystemClock.elapsedRealtime();
            if (offers == 0) {
                state(FileTransfers.ACTIVE);
                if (!offer()) return again();
                offers = 1;
                offeredNow = true;
                quietSince = SystemClock.elapsedRealtime();
            }
            LiveApi.Reply reply;
            try {
                reply = LiveApi.json(config, "GET", path("/next?to="), null, DeviceSync.CONNECT_TIMEOUT_MS,
                        LiveApi.POLL_TIMEOUT_MS, request);
                failures = 0;
            } catch (IOException error) {
                networkPause(quietSince);
                continue;
            }
            if (reply.code == 204) {
                if (SystemClock.elapsedRealtime() - quietSince > patience) {
                    trace("paused");
                    state(FileTransfers.WAITING);
                    return Result.success();
                }
                // Còn mảnh trên máy chủ mà máy nhận tải chậm hơn một lượt chờ: bình thường, hỏi tiếp.
                if (lastNext >= 0 && uploaded >= lastNext) continue;
                // Máy kia không có mặt: nhắc lại tin báo, nhưng không quá dày.
                if (!offeredNow && offers < MAX_OFFERS
                        && Math.abs(System.currentTimeMillis() - file.offeredAt) > REPEAT_MS) {
                    offeredNow = true;
                    if (offer()) offers++;
                }
                state(FileTransfers.WAITING);
                rotations = rotate(FileTransfers.SENDING, rotations);
                continue;
            }
            if (reply.code != 200) {
                refused(reply.code, quietSince);
                continue;
            }
            quietSince = SystemClock.elapsedRealtime();
            JSONObject answer = object(reply);
            if (answer.optBoolean("done", false)) return sent(count);
            int next = wanted(answer);
            if (next < 0 || next >= count) {
                Thread.sleep(1_000);
                continue;
            }
            // Máy chủ chỉ nhắc lại cùng một số (hoặc lùi) khi mảnh đó không còn trong RAM: gửi lại từ đó.
            if (next <= lastNext) uploaded = next - 1;
            lastNext = next;
            progress(next);
            for (int index = Math.max(next, uploaded + 1); index < count && index < lastNext + WINDOW; index++) {
                checkStopped();
                if (CallPause.active()) break;
                LiveApi.Reply put;
                try {
                    byte[] sealed = FileCrypto.seal(key, id, file.size, index, readChunk(source, index));
                    put = LiveApi.call(config, "PUT", path("/" + index + "?to="), sealed, FileOffer.GENERIC,
                            DeviceSync.CONNECT_TIMEOUT_MS, LiveApi.POLL_TIMEOUT_MS, 64 * 1024, request,
                            CallPause::active);
                    failures = 0;
                } catch (GeneralSecurityException error) {
                    return fail("Không mã hóa được tệp");
                } catch (IOException error) {
                    if (source.length() != file.size) return fail(GONE);
                    if (!CallPause.active()) networkPause(quietSince);
                    break;
                }
                if (put.code != 200 && put.code != 409) {
                    refused(put.code, quietSince);
                    break;
                }
                JSONObject state = object(put);
                if (state.optBoolean("done", false)) return sent(count);
                int wanted = wanted(state);
                if (put.code == 409) {
                    // Máy nhận vắng hoặc đã sang chỗ khác: hỏi lại, máy chủ cho biết mảnh nào còn thiếu.
                    if (wanted >= 0) {
                        uploaded = index < wanted ? wanted - 1 : Math.min(uploaded, wanted - 1);
                        lastNext = wanted;
                    }
                    break;
                }
                quietSince = SystemClock.elapsedRealtime();
                uploaded = index;
                if (firstChunk) {
                    trace("first_chunk");
                    firstChunk = false;
                }
                if (wanted < 0) break;
                boolean back = wanted < lastNext;
                if (wanted != lastNext) progress(Math.min(wanted, count));
                lastNext = wanted;
                if (back) {
                    uploaded = wanted - 1;
                    break;
                }
            }
        }
    }

    private static int wanted(JSONObject answer) {
        return answer.isNull("next") ? -1 : answer.optInt("next", -1);
    }

    /** Gửi tin báo tệp bằng đường chat; mã tin trùng mã tệp. */
    private boolean offer() throws InterruptedException, Finish {
        String body = new FileOffer(id, FileOffer.decodeKey(file.key), file.name, file.size, file.mime).body();
        trace("send_offer");
        if (!ChatSender.deliver(context, id, file.peer, body)) {
            state(FileTransfers.WAITING);
            return false;
        }
        PhoneBook.FileEntry latest = book.file(id);
        ContentValues value = new ContentValues();
        value.put("offers", latest == null ? 1 : latest.offers + 1);
        value.put("offered_at", System.currentTimeMillis());
        keep(FileTransfers.update(context, id, value));
        return true;
    }

    private Result sent(int count) {
        ContentValues value = new ContentValues();
        value.put("state", FileTransfers.DONE);
        value.put("detail", "");
        value.put("done_chunks", count);
        FileTransfers.update(context, id, value);
        trace("sent_done");
        return Result.success();
    }

    private byte[] readChunk(File source, int index) throws IOException {
        byte[] plain = new byte[FileCrypto.chunkLength(file.size, index)];
        try (RandomAccessFile input = new RandomAccessFile(source, "r")) {
            input.seek((long) index * FileCrypto.CHUNK);
            input.readFully(plain);
        }
        return plain;
    }

    // ---- Bên nhận ----

    private Result receive() throws InterruptedException, Finish {
        if (FileTransfers.DONE.equals(file.state)) return report();
        checkMetered();
        int count = FileCrypto.chunks(file.size);
        slot(FileTransfers.RECEIVING, 0);
        File part;
        try {
            part = FileStore.partial(context, id);
            long have = Math.min((long) file.doneChunks * FileCrypto.CHUNK, part.length());
            if (!FileStore.hasRoom(context, file.size - have)) return fail(FULL);
        } catch (IOException error) {
            return fail(UNWRITABLE);
        }
        try (RandomAccessFile output = new RandomAccessFile(part, "rw")) {
            int index;
            if (file.doneChunks >= count && output.length() == file.size) {
                index = count;
            } else {
                // Chỉ tin phần đã fsync và đã đếm; đoạn dở của lần trước bị cắt bỏ.
                index = (int) Math.min(Math.min(file.doneChunks, count - 1), output.length() / FileCrypto.CHUNK);
                output.setLength((long) index * FileCrypto.CHUNK);
            }
            download(output, index, count);
        } catch (IOException error) {
            return fail(FileStore.hasRoom(context, 0) ? UNWRITABLE : FULL);
        }
        try {
            File target = FileStore.target(context, id, file.name);
            if (!part.renameTo(target)) return fail(UNWRITABLE);
            ContentValues value = new ContentValues();
            value.put("state", FileTransfers.DONE);
            value.put("detail", "");
            value.put("done_chunks", count);
            value.put("path", target.getPath());
            value.put("reported", 0);
            keep(FileTransfers.update(context, id, value));
        } catch (IOException error) {
            return fail(UNWRITABLE);
        }
        trace("received_done");
        return report();
    }

    /** IOException ném ra từ đây luôn là lỗi ghi tệp; lỗi mạng được xử lý tại chỗ. */
    private void download(RandomAccessFile output, int index, int count)
            throws IOException, InterruptedException, Finish {
        byte[] key = FileOffer.decodeKey(file.key);
        long quietSince = SystemClock.elapsedRealtime();
        int empty = 0;
        int rotations = 0;
        int damaged = 0;
        boolean firstChunk = true;
        while (index < count) {
            if (waitForCall()) quietSince = SystemClock.elapsedRealtime();
            checkMetered();
            LiveApi.Reply reply;
            try {
                reply = LiveApi.call(config, "GET", path("/" + index + "?from="), null, null,
                        DeviceSync.CONNECT_TIMEOUT_MS, LiveApi.POLL_TIMEOUT_MS, FileCrypto.CHUNK + FileCrypto.TAG,
                        request, CallPause::active);
                failures = 0;
            } catch (IOException error) {
                if (!CallPause.active()) networkPause(quietSince);
                continue;
            }
            if (reply.code == 204) {
                empty++;
                long quiet = SystemClock.elapsedRealtime() - quietSince;
                if (quiet > patience) {
                    trace("paused");
                    state(FileTransfers.WAITING);
                    throw new Finish(Result.success());
                }
                if (quiet >= NEED_AFTER_MS) {
                    state(FileTransfers.WAITING);
                    askAgain();
                }
                // Máy gửi này vắng: sau hai lượt chờ thì nhường cho tệp khác, có thể của máy khác.
                if (empty % 2 == 0) rotations = rotate(FileTransfers.RECEIVING, rotations);
                continue;
            }
            if (reply.code != 200) {
                refused(reply.code, quietSince);
                continue;
            }
            byte[] plain;
            try {
                plain = FileCrypto.open(key, id, file.size, index, reply.body);
            } catch (GeneralSecurityException error) {
                if (++damaged > 1) throw new Finish(fail("Tệp bị hỏng khi truyền"));
                continue;
            }
            damaged = 0;
            empty = 0;
            output.seek((long) index * FileCrypto.CHUNK);
            output.write(plain);
            // Phải nằm chắc trên bộ nhớ trước khi đếm, vì xin mảnh kế tiếp là cho phép máy chủ bỏ mảnh này.
            output.getFD().sync();
            index++;
            quietSince = SystemClock.elapsedRealtime();
            if (firstChunk) {
                trace("first_chunk");
                firstChunk = false;
            }
            progress(index);
        }
    }

    /** Nhờ máy gửi bật lại lượt gửi, tối đa một lần mỗi 10 phút cho một tệp. */
    private void askAgain() throws InterruptedException, Finish {
        PhoneBook.FileEntry latest = book.file(id);
        if (latest == null || Math.abs(System.currentTimeMillis() - latest.neededAt) < REPEAT_MS) return;
        ContentValues value = new ContentValues();
        value.put("needed_at", System.currentTimeMillis());
        keep(FileTransfers.update(context, id, value));
        ChatSender.deliver(context, UUID.randomUUID().toString().replace("-", ""), file.peer, FileOffer.need(id));
    }

    /** Báo máy gửi là đã nhận đủ. Tệp vẫn dùng được khi chưa báo được; lần sau báo tiếp. */
    private Result report() throws InterruptedException {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (isStopped()) return Result.retry();
            try {
                int code = LiveApi.call(config, "POST", path("/done?from="), new byte[0], FileOffer.GENERIC,
                        DeviceSync.CONNECT_TIMEOUT_MS, DeviceSync.READ_TIMEOUT_MS, 64 * 1024, request,
                        () -> false).code;
                if (code < 300 || (code >= 400 && code <= 405)) {
                    ContentValues value = new ContentValues();
                    value.put("reported", 1);
                    FileTransfers.update(context, id, value);
                    return Result.success();
                }
            } catch (IOException error) {
                // Thử lại ngay bên dưới.
            }
            Thread.sleep(BACKOFF_MS[attempt]);
        }
        return again();
    }

    private void checkMetered() throws Finish {
        if (file.size <= METERED_LIMIT || file.allowMetered) return;
        NetworkCapabilities network = NetworkStatus.current(context);
        if (network != null && network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                && context.getSystemService(ConnectivityManager.class).isActiveNetworkMetered()) {
            state(FileTransfers.METERED);
            throw new Finish(Result.success());
        }
    }

    // ---- Dùng chung ----

    private String path(String tail) {
        return "/v1/live/files/" + id + tail + file.peer;
    }

    private static JSONObject object(LiveApi.Reply reply) {
        try {
            return new JSONObject(reply.text());
        } catch (JSONException error) {
            return new JSONObject();
        }
    }

    private void slot(TransferSlots slots, int rotations) throws InterruptedException, Finish {
        if (!slots.acquire(id, rotations, file.created, this::isStopped)) throw new Finish(Result.retry());
    }

    /** Nhường lượt cho tệp đang xếp hàng; không có ai chờ thì giữ nguyên. */
    private int rotate(TransferSlots slots, int rotations) throws InterruptedException, Finish {
        if (!slots.hasWaiting()) return rotations;
        slots.release(id);
        slot(slots, rotations + 1);
        return rotations + 1;
    }

    private void checkStopped() throws Finish, InterruptedException {
        if (isStopped()) throw new Finish(Result.retry());
        if (Thread.interrupted()) throw new InterruptedException();
    }

    /** Đang có cuộc gọi thì chờ; trả true nếu đã phải chờ. */
    private boolean waitForCall() throws InterruptedException, Finish {
        checkStopped();
        if (!CallPause.active()) return false;
        trace("paused");
        state(FileTransfers.PAUSED);
        while (CallPause.active()) {
            Thread.sleep(500);
            checkStopped();
        }
        state(FileTransfers.ACTIVE);
        return true;
    }

    /** Lỗi mạng: nghỉ dài dần; quá lâu thì trả lại cho WorkManager chờ mạng. */
    private void networkPause(long quietSince) throws InterruptedException, Finish {
        checkStopped();
        if (SystemClock.elapsedRealtime() - quietSince > patience) {
            state(FileTransfers.WAITING);
            throw new Finish(again());
        }
        Thread.sleep(BACKOFF_MS[Math.min(failures++, BACKOFF_MS.length - 1)]);
    }

    /** Mã trả lời khác 2xx/409: quá tải thì nghỉ 2 giây, bị từ chối thì kết thúc. */
    private void refused(int code, long quietSince) throws InterruptedException, Finish {
        if (code == 408 || code == 429 || code >= 500) {
            if (SystemClock.elapsedRealtime() - quietSince > patience) {
                state(FileTransfers.WAITING);
                throw new Finish(again());
            }
            Thread.sleep(2_000);
            return;
        }
        throw new Finish(fail(code == 404 || code == 405 ? OLD_SERVER : code == 401 ? BAD_CODE
                : code == 403 ? DENIED : "Danh bạ từ chối tệp (mã " + code + ")"));
    }

    /** Ghi số mảnh đã xong; đồng thời là lúc biết người dùng đã xóa tệp. */
    private void progress(int chunks) throws Finish {
        PhoneBook.FileEntry now = book.file(id);
        if (now != null && now.doneChunks == chunks && FileTransfers.ACTIVE.equals(now.state)) return;
        ContentValues value = new ContentValues();
        value.put("done_chunks", chunks);
        value.put("state", FileTransfers.ACTIVE);
        value.put("detail", "");
        keep(FileTransfers.update(context, id, value));
    }

    private void state(String state) throws Finish {
        keep(FileTransfers.setState(context, id, state, ""));
    }

    private void keep(boolean exists) throws Finish {
        if (exists) return;
        FileStore.delete(context, id);
        throw new Finish(Result.success());
    }

    private Result fail(String reason) {
        trace("failed");
        FileTransfers.setState(context, id, FileTransfers.FAILED, reason);
        return Result.success();
    }

    /** Thử lại có giới hạn; hết lượt thì tệp nằm chờ lần mở ứng dụng hoặc nhịp nền kế tiếp. */
    private Result again() {
        return getRunAttemptCount() < MAX_RETRIES ? Result.retry() : Result.success();
    }

    private void trace(String phase) {
        Log.i("CallGiaDinh", "FILE id=" + id + " phase=" + phase
                + " elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
    }
}
