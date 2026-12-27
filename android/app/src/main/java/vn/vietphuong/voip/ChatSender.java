package vn.vietphuong.voip;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteException;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.linphone.core.Account;
import org.linphone.core.AccountParams;
import org.linphone.core.Address;
import org.linphone.core.ChatMessage;
import org.linphone.core.ChatMessageListenerStub;
import org.linphone.core.ChatRoom;
import org.linphone.core.ChatRoomParams;
import org.linphone.core.Core;
import org.linphone.core.Factory;
import org.linphone.core.Transports;

/**
 * Gửi tin chat ở mức ứng dụng, không phụ thuộc Activity: thử kênh trực tiếp trước, không được thì SIP MESSAGE với
 * cùng mã tin. Core Linphone chỉ dùng trên luồng chính; được giữ khi có đoạn chat đang mở và còn tin đang chờ.
 */
final class ChatSender {
    private static final long IDLE_MS = 15_000;
    private static final long SIP_TIMEOUT_MS = 15_000;
    private static final long LIVE_TIMEOUT_MS = 4_000;
    /** Kết nối nghỉ lâu hơn mức này thì làm ấm lại khi người dùng bắt đầu gõ. */
    private static final long WARM_AGE_MS = 30_000;
    /** Không phải số máy nên dialplan trả 404 sau khi đã xác thực; không ai nhận được gì. */
    private static final String WARM_USER = "giu-am";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** Một luồng để các tin gửi liền nhau giữ đúng thứ tự. */
    private static final ExecutorService LIVE = Executors.newSingleThreadExecutor();
    private static ChatSender instance;

    /** Một tin đang gửi. Chỉ đọc và ghi trên luồng chính, trừ cờ onSip. */
    private static final class Outgoing {
        final String id;
        final String peer;
        final String body;
        final long started;
        /** true: tin có dòng trong bảng messages cần cập nhật trạng thái. */
        final boolean stored;
        final Consumer<Boolean> result;
        /** Giữ tham chiếu để SDK không thu hồi tin trước khi báo kết quả. */
        ChatMessage message;
        Runnable timeout;
        volatile boolean onSip;
        boolean sent;

        Outgoing(String id, String peer, String body, long started, boolean stored, Consumer<Boolean> result) {
            this.id = id;
            this.peer = peer;
            this.body = body;
            this.started = started;
            this.stored = stored;
            this.result = result;
        }
    }

    private final Context context;
    private final Map<String, Outgoing> pending = new HashMap<>();
    private final Set<Object> holders = new HashSet<>();
    private final Runnable idle = this::stopIfUnused;
    private Core core;
    private String connectedHost;
    private String connectedNumber;
    private String connectedPassword;
    private boolean connectedTls;
    private long lastUsed;
    private ChatMessage warmMessage;

    private ChatSender(Context context) {
        this.context = context.getApplicationContext();
    }

    /** Chỉ gọi trên luồng chính. */
    static ChatSender get(Context context) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException();
        if (instance == null) instance = new ChatSender(context);
        return instance;
    }

    /** Gửi một tin không hiện trong đoạn chat (tin báo tệp, tin điều khiển) và chờ kết quả. Chỉ gọi từ luồng nền. */
    static boolean deliver(Context context, String id, String peer, String body) throws InterruptedException {
        CountDownLatch finished = new CountDownLatch(1);
        boolean[] sent = {false};
        MAIN.post(() -> get(context).start(new Outgoing(id, peer, body, SystemClock.elapsedRealtime(), false,
                result -> {
                    sent[0] = result;
                    finished.countDown();
                })));
        return finished.await(LIVE_TIMEOUT_MS + SIP_TIMEOUT_MS + 5_000, TimeUnit.MILLISECONDS) && sent[0];
    }

    /** Gửi một tin chữ đã lưu với trạng thái "pending". */
    void send(String id, String peer, String body, long started) {
        start(new Outgoing(id, peer, body, started, true, null));
    }

    /** Giữ Core trong lúc đoạn chat đang hiện. */
    void hold(Object holder) {
        holders.add(holder);
        MAIN.removeCallbacks(idle);
        warm();
    }

    void release(Object holder) {
        if (holders.remove(holder)) scheduleIdle();
    }

    /** Nối TLS và xác thực digest trước, để tin thật không phải chờ. Bỏ qua khi kết nối vừa được dùng. */
    void warm() {
        if (!pending.isEmpty()
                || (core != null && SystemClock.elapsedRealtime() - lastUsed < WARM_AGE_MS)) return;
        try {
            ChatMessage message = prepare(WARM_USER, "giữ ấm");
            if (message == null) return;
            warmMessage = message;
            message.send();
        } catch (RuntimeException error) {
            // Làm ấm hỏng thì tin thật tự nối lại và báo lỗi như bình thường.
            Log.w("CallGiaDinh", "Không làm ấm được kết nối chat: " + error.getClass().getSimpleName());
        }
    }

    private void start(Outgoing out) {
        MAIN.removeCallbacks(idle);
        pending.put(out.id, out);
        DeviceSync.Config config = LiveChannel.healthy() ? DeviceSync.config(context) : null;
        if (config == null) {
            sip(out);
            return;
        }
        Runnable late = () -> missed(out);
        out.timeout = late;
        MAIN.postDelayed(late, LIVE_TIMEOUT_MS);
        LIVE.execute(() -> {
            boolean delivered = false;
            try {
                // Chờ sau tin trước quá lâu thì tin này đã đi bằng SIP, không gửi lần nữa.
                if (!out.onSip) delivered = post(config, out);
            } catch (java.io.IOException | org.json.JSONException error) {
                delivered = false;
            }
            boolean live = delivered;
            MAIN.post(() -> {
                if (live) {
                    if (!out.sent) trace(out.id, "live_sent", out.started);
                    finish(out, true);
                } else {
                    missed(out);
                }
            });
        });
    }

    private static boolean post(DeviceSync.Config config, Outgoing out)
            throws java.io.IOException, org.json.JSONException {
        String json = new org.json.JSONObject().put("to", out.peer).put("id", out.id).put("body", out.body).toString();
        LiveApi.Reply reply = LiveApi.json(config, "POST", "/v1/live/messages", json,
                (int) LIVE_TIMEOUT_MS, (int) LIVE_TIMEOUT_MS, new LiveApi.Handle());
        return reply.code == 200 && new org.json.JSONObject(reply.text()).optBoolean("delivered", false);
    }

    /** Kênh trực tiếp không giao được: chuyển sang SIP đúng một lần, cùng mã tin. */
    private void missed(Outgoing out) {
        if (out.sent || out.onSip) return;
        trace(out.id, "live_miss", out.started);
        sip(out);
    }

    private void sip(Outgoing out) {
        out.onSip = true;
        if (out.timeout != null) MAIN.removeCallbacks(out.timeout);
        Runnable timeout = () -> finishSip(out, false);
        out.timeout = timeout;
        try {
            ChatMessage message = prepare(out.peer, out.body);
            if (message == null) {
                finishSip(out, false);
                return;
            }
            trace(out.id, "core_ready", out.started);
            out.message = message;
            message.addCustomHeader("X-VoIP-Chat-ID", out.id);
            message.addListener(new ChatMessageListenerStub() {
                @Override public void onMsgStateChanged(ChatMessage message, ChatMessage.State state) {
                    if (state == ChatMessage.State.Delivered || state == ChatMessage.State.NotDelivered) {
                        MAIN.post(() -> finishSip(out, state == ChatMessage.State.Delivered));
                    }
                }
            });
            MAIN.postDelayed(timeout, SIP_TIMEOUT_MS);
            trace(out.id, "sip_send", out.started);
            message.send();
        } catch (RuntimeException error) {
            finishSip(out, false);
        }
    }

    private void finishSip(Outgoing out, boolean sent) {
        if (pending.get(out.id) != out) return;
        trace(out.id, sent ? "sip_sent" : "sip_failed", out.started);
        if (sent) lastUsed = SystemClock.elapsedRealtime();
        finish(out, sent);
    }

    /** Kênh trực tiếp có thể báo đã giao sau khi SIP báo hỏng, nên "đã gửi" luôn thắng "thất bại". */
    private void finish(Outgoing out, boolean sent) {
        boolean waiting = pending.remove(out.id, out);
        if (out.sent || (!waiting && !sent)) return;
        out.sent = sent;
        if (out.timeout != null) MAIN.removeCallbacks(out.timeout);
        if (out.stored) {
            try {
                PhoneBook.shared(context).markMessage(out.id, sent ? "sent" : "failed");
            } catch (SQLiteException error) {
                Log.w("CallGiaDinh", "Không lưu được trạng thái tin: " + error.getClass().getSimpleName());
            }
            ChatEvents.messages();
        }
        if (out.result != null && waiting) out.result.accept(sent);
        scheduleIdle();
    }

    /** Dựng tin SIP; trả null khi chưa có tài khoản hoặc mạng hiện tại không được phép dùng SIP thuần. */
    private ChatMessage prepare(String user, String body) {
        SharedPreferences settings = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        String host = settings.getString("host", "");
        String number = settings.getString("extension", "");
        String password = settings.getString("password", "");
        boolean tls = settings.getBoolean("sip_tls", false);
        if (host.isEmpty() || number.isEmpty() || password.isEmpty()
                || NetworkStatus.blockReason(context, host, tls) != null) return null;
        ensureCore(host, number, password, tls);
        lastUsed = SystemClock.elapsedRealtime();
        Address other = Factory.instance().createAddress("sip:" + user + "@" + host + route(tls));
        if (other == null) throw new IllegalStateException();
        ChatRoomParams chat = core.createDefaultChatRoomParams();
        chat.setBackend(ChatRoom.Backend.Basic);
        chat.setEncryptionEnabled(false);
        chat.setGroupEnabled(false);
        ChatRoom room = core.createChatRoom(chat, core.getDefaultAccount().getParams().getIdentityAddress(),
                "", new Address[]{other});
        if (room == null) throw new IllegalStateException();
        return room.createMessageFromUtf8(body);
    }

    private static String route(boolean tls) {
        return tls ? ":5061;transport=tls" : ":5060;transport=udp";
    }

    private void ensureCore(String host, String number, String password, boolean tls) {
        if (core != null) {
            if (host.equals(connectedHost) && number.equals(connectedNumber)
                    && password.equals(connectedPassword) && tls == connectedTls) return;
            for (Outgoing out : pending.values()) if (out.message != null) throw new IllegalStateException();
            stopCore();
        }
        Factory factory = Factory.instance();
        Core candidate = factory.createCore(null, null, context);
        if (candidate == null) throw new IllegalStateException();
        try {
            Transports transports = factory.createTransports();
            transports.setUdpPort(tls ? 0 : -1);
            transports.setTcpPort(0);
            transports.setTlsPort(tls ? -1 : 0);
            if (candidate.setTransports(transports) != 0) throw new IllegalStateException();
            candidate.verifyServerCertificates(true);
            candidate.verifyServerCn(true);
            Address identity = factory.createAddress("sip:" + number + "@" + host);
            Address proxy = factory.createAddress("sip:" + host + route(tls));
            if (identity == null || proxy == null) throw new IllegalStateException();
            AccountParams params = candidate.createAccountParams();
            params.setIdentityAddress(identity);
            params.setServerAddress(proxy);
            params.setRegisterEnabled(false);
            candidate.addAuthInfo(factory.createAuthInfo(number, null, password, null, null, host));
            Account account = candidate.createAccount(params);
            if (candidate.addAccount(account) != 0) throw new IllegalStateException();
            candidate.setDefaultAccount(account);
            // Tổng đài chỉ nghe IPv4: tắt IPv6 để không thử địa chỉ AAAA trước.
            candidate.setIpv6Enabled(false);
            if (candidate.start() != 0) throw new IllegalStateException();
            core = candidate;
            connectedHost = host;
            connectedNumber = number;
            connectedPassword = password;
            connectedTls = tls;
        } finally {
            if (core != candidate) candidate.stop();
        }
    }

    private void scheduleIdle() {
        MAIN.removeCallbacks(idle);
        if (core != null && holders.isEmpty() && pending.isEmpty()) MAIN.postDelayed(idle, IDLE_MS);
    }

    private void stopIfUnused() {
        if (holders.isEmpty() && pending.isEmpty()) stopCore();
    }

    private void stopCore() {
        MAIN.removeCallbacks(idle);
        Core current = core;
        core = null;
        warmMessage = null;
        connectedPassword = null;
        if (current != null) current.stop();
    }

    static void trace(String id, String phase, long started) {
        Log.i("CallGiaDinh", "CHAT id=" + id + " phase=" + phase
                + " elapsed_ms=" + (SystemClock.elapsedRealtime() - started));
    }
}
