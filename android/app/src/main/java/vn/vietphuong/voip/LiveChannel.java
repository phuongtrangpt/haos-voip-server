package vn.vietphuong.voip;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Nhận tin trực tiếp khi ứng dụng ở phía trước: một luồng nền gọi chờ GET /v1/live/messages liên tục. Tin chỉ được
 * xác nhận sau khi đã nằm trong SQLite. Kênh hỏng hoặc máy chủ cũ thì tin vẫn tới bằng Push như trước.
 */
final class LiveChannel {
    enum Support { YES, OLD_SERVER, DENIED, UNREACHABLE }

    private static final long HEALTHY_MS = 40_000;
    private static final long[] BACKOFF_MS = {1_000, 2_000, 5_000, 15_000};
    private static final long NO_CONFIG_MS = 5_000;
    private static final int MAX_ACKS = 50;
    private static final int FINAL_ROUNDS = 3;
    private static final int REFUSED = -200;
    private static final long DENIED_MS = 60_000;

    private static volatile long lastSuccess;
    private static LiveChannel running;

    private final Context context;
    private final List<String> acks = new ArrayList<>();
    private final ConnectivityManager.NetworkCallback network = new ConnectivityManager.NetworkCallback() {
        private Network current;

        @Override public void onAvailable(Network available) {
            boolean changed = current != null && !current.equals(available);
            current = available;
            wake(changed);
        }
    };
    private LiveApi.Handle request = new LiveApi.Handle();
    private boolean stopped;
    private boolean woken;

    private LiveChannel(Context context) {
        this.context = context;
    }

    /** Kênh vừa có phản hồi thành công trong 40 giây nên đáng để thử gửi trực tiếp. */
    static boolean healthy() {
        long last = lastSuccess;
        return last != 0 && SystemClock.elapsedRealtime() - last < HEALTHY_MS;
    }

    /** Gọi trên luồng chính khi ứng dụng ra phía trước. */
    static void start(Context context) {
        if (running != null) return;
        LiveChannel channel = new LiveChannel(context.getApplicationContext());
        running = channel;
        new Thread(channel::run, "live-chat").start();
    }

    /** Gọi trên luồng chính khi ứng dụng rời phía trước. */
    static void stop() {
        LiveChannel channel = running;
        running = null;
        lastSuccess = 0;
        if (channel == null) return;
        synchronized (channel) {
            channel.stopped = true;
        }
        channel.wake(true);
    }

    /**
     * Hỏi máy chủ có hỗ trợ chat trực tiếp và chuyển tệp không. Chỉ gọi từ luồng nền. Lời gọi này cũng có thể trả
     * kèm tin, nên tin được lưu và xác nhận như bình thường.
     */
    static Support probe(Context context, DeviceSync.Config config, LiveApi.Handle handle) {
        if (healthy()) return Support.YES;
        List<String> acks = new ArrayList<>();
        try {
            int code = exchange(context, config, acks, true, handle);
            if ((code == 200 || code == REFUSED) && !acks.isEmpty()) exchange(context, config, acks, true, handle);
            if (code == 404) return Support.OLD_SERVER;
            if (code == 401 || code == 403) return Support.DENIED;
            // 429 nghĩa là máy chủ có tính năng, chỉ đang quá nhiều lời gọi.
            return code == 200 || code == REFUSED || code == 429 ? Support.YES : Support.UNREACHABLE;
        } catch (IOException | JSONException error) {
            return Support.UNREACHABLE;
        }
    }

    /** Dậy khỏi giờ nghỉ; abort thì cắt luôn lời gọi đang chờ trên mạng cũ. */
    private void wake(boolean abort) {
        LiveApi.Handle old = null;
        synchronized (this) {
            woken = true;
            notifyAll();
            if (abort) {
                old = request;
                request = new LiveApi.Handle();
            }
        }
        LiveApi.Handle target = old;
        if (target != null) new Thread(target::cancel, "live-chat-cancel").start();
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    private synchronized LiveApi.Handle handle() {
        return request;
    }

    private synchronized void pause(long millis) throws InterruptedException {
        long end = SystemClock.elapsedRealtime() + millis;
        while (!stopped && !woken) {
            long left = end - SystemClock.elapsedRealtime();
            if (left <= 0) break;
            wait(left);
        }
        woken = false;
    }

    private void run() {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        boolean watching = false;
        try {
            manager.registerDefaultNetworkCallback(network);
            watching = true;
        } catch (RuntimeException error) {
            Log.w("CallGiaDinh", "Không theo dõi được mạng: " + error.getClass().getSimpleName());
        }
        try {
            listen();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            if (watching) manager.unregisterNetworkCallback(network);
        }
    }

    private void listen() throws InterruptedException {
        int failures = 0;
        // Lần đầu và sau mỗi lỗi hỏi không chờ, để biết ngay kênh có dùng được hay không.
        boolean quick = true;
        while (!isStopped()) {
            DeviceSync.Config config = DeviceSync.config(context);
            if (config == null) {
                pause(NO_CONFIG_MS);
                continue;
            }
            int code;
            try {
                code = poll(config, quick);
            } catch (IOException | JSONException error) {
                code = -1;
            }
            if (isStopped()) break;
            if (code == 200) {
                lastSuccess = SystemClock.elapsedRealtime();
                failures = 0;
                quick = false;
                continue;
            }
            lastSuccess = 0;
            quick = true;
            if (code == 404) return;
            if (code == 429) {
                pause(2_000);
                continue;
            }
            // Bị từ chối (mã đồng bộ hết hiệu lực): không thử dồn dập, nhưng người dùng có thể đang sửa lại mã.
            if (code >= 400 && code < 404) {
                pause(DENIED_MS);
                continue;
            }
            pause(BACKOFF_MS[Math.min(failures++, BACKOFF_MS.length - 1)]);
        }
        flushAcks();
    }

    /** Rời phía trước: báo nốt các tin đã lưu để máy gửi không phải gửi lại bằng SIP. */
    private void flushAcks() throws InterruptedException {
        DeviceSync.Config config = DeviceSync.config(context);
        for (int round = 0; config != null && !acks.isEmpty() && round < FINAL_ROUNDS; round++) {
            try {
                if (poll(config, true) != 200) return;
            } catch (IOException | JSONException error) {
                return;
            }
        }
    }

    private int poll(DeviceSync.Config config, boolean quick) throws IOException, JSONException, InterruptedException {
        int code = exchange(context, config, acks, quick, handle());
        // Tin không lưu được sẽ được trả lại ngay; nghỉ một nhịp để không quay vòng, máy gửi sẽ chuyển sang SIP.
        if (code == REFUSED) pause(500);
        return code == REFUSED ? 200 : code;
    }

    /**
     * Một lượt xác nhận và nhận tin. Các mã đã gửi được bỏ khỏi acks khi máy chủ đã tính, tin vừa lưu được thêm vào.
     *
     * @return mã HTTP, hoặc REFUSED khi thành công nhưng có tin không lưu được
     */
    private static int exchange(Context context, DeviceSync.Config config, List<String> acks, boolean quick,
                                LiveApi.Handle handle) throws IOException, JSONException {
        List<String> sending = new ArrayList<>(acks.subList(0, Math.min(MAX_ACKS, acks.size())));
        StringBuilder path = new StringBuilder("/v1/live/messages");
        char joiner = '?';
        if (!sending.isEmpty()) {
            path.append("?ack=").append(String.join(",", sending));
            joiner = '&';
        }
        if (quick || acks.size() > sending.size()) path.append(joiner).append("wait=0");
        LiveApi.Reply reply = LiveApi.json(config, "GET", path.toString(), null, DeviceSync.CONNECT_TIMEOUT_MS,
                LiveApi.POLL_TIMEOUT_MS, handle);
        // Quá tải (429) thì máy chủ vẫn đã tính phần xác nhận.
        if (reply.code == 200 || reply.code == 429) acks.removeAll(sending);
        if (reply.code != 200) return reply.code;
        JSONArray rows = new JSONObject(reply.text()).getJSONArray("messages");
        boolean refused = false;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String id = row.getString("id");
            if (ChatInbox.receive(context, row.getString("from"), id, row.getString("body"), id, true)) acks.add(id);
            else refused = true;
        }
        return refused ? REFUSED : 200;
    }
}
