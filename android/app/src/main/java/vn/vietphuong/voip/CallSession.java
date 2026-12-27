package vn.vietphuong.voip;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.PowerManager;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.TextureView;
import java.util.ArrayList;
import java.util.List;
import org.linphone.core.Account;
import org.linphone.core.AccountParams;
import org.linphone.core.Address;
import org.linphone.core.Call;
import org.linphone.core.CallParams;
import org.linphone.core.CallStats;
import org.linphone.core.ChatMessage;
import org.linphone.core.ChatRoom;
import org.linphone.core.ChatRoomParams;
import org.linphone.core.Content;
import org.linphone.core.Core;
import org.linphone.core.CoreListenerStub;
import org.linphone.core.ErrorInfo;
import org.linphone.core.Factory;
import org.linphone.core.GlobalState;
import org.linphone.core.MediaDirection;
import org.linphone.core.MediaEncryption;
import org.linphone.core.Reason;
import org.linphone.core.RegistrationState;
import org.linphone.core.Transports;
import org.linphone.core.VideoActivationPolicy;

/**
 * Một cuộc gọi SIP, sống trong ActiveCallService. Activity chỉ hiển thị các trường ở đây.
 * Chỉ truy cập từ luồng chính.
 */
final class CallSession {
    /** Yêu cầu từ Activity: gọi đi, nghe, từ chối hoặc xem trước cuộc gọi đến. */
    static final class Request {
        String outgoing;
        String wakeId;
        String caller;
        long deadline;
        long setupStarted;
        boolean decline;
        boolean preview;

        static Request from(Intent intent, long setupStarted) {
            Request request = new Request();
            request.outgoing = intent.getStringExtra("outgoing");
            request.wakeId = intent.getStringExtra("call");
            request.caller = intent.getStringExtra("caller");
            request.deadline = intent.getLongExtra("deadline", 0);
            request.decline = intent.getBooleanExtra("decline", false);
            request.preview = request.outgoing == null && intent.getBooleanExtra("preview", false);
            request.setupStarted = setupStarted;
            return request;
        }
    }

    interface Owner {
        /** Trạng thái đổi: cập nhật giao diện và thông báo. */
        void onSessionChanged();

        /** Phiên đã xong: đóng màn hình và dừng dịch vụ. */
        void onSessionClosed(CallSession session);

        /** Core của phiên đã kết thúc hẳn (BYE/CANCEL/603 được xác nhận hoặc hết hạn): dịch vụ có thể dừng. */
        void onRetired(CallSession session);
    }

    /** Giới hạn chờ tổng đài xác nhận BYE/CANCEL/603 trước khi dừng Core. */
    private static final long RETIRE_MAX_MS = 10_000;
    /** Cuộc gọi do máy này kết thúc, chưa xác nhận: Core giữ chạy để BYE/CANCEL/603 có cơ hội tới tổng đài. */
    private Call localEndCall;
    private Core retiredCore;
    private Call retiredCall;
    private long retireStarted;
    private final Runnable retireTimeout = () -> finishRetire(ByeWait.onTimeout(), 0);
    /** Cuộc gọi đi quá 10 giây chưa có 180: báo máy kia chưa phản hồi. Hủy khi có 180, nối máy hoặc kết thúc. */
    private final Runnable slowHint = this::onSlowHint;

    private void onSlowHint() {
        if (ringing || completed || ending || answered || active == null) return;
        show(OutgoingProgress.progressText(false, OutgoingProgress.SLOW_HINT_MS));
    }
    /** Chốt chặn sau khi bấm Nghe: nếu callback Connected không tới, đọc lại trạng thái cuộc gọi. */
    private final Runnable connectCheck = this::checkConnectRecovery;
    private long acceptedAt;

    /** So hai cuộc gọi theo con trỏ native, không theo đối tượng Java (JNI có thể tạo wrapper mới). */
    static boolean sameCall(Call a, Call b) {
        if (a == null || b == null) return false;
        if (a == b) return true;
        return CallRecovery.sameNative(a.getNativePointer(), b.getNativePointer());
    }

    private static CallRecovery.Seen seenOf(Call.State state) {
        if (state == Call.State.Connected) return CallRecovery.Seen.CONNECTED;
        if (state == Call.State.StreamsRunning) return CallRecovery.Seen.STREAMS_RUNNING;
        if (state == Call.State.End || state == Call.State.Error || state == Call.State.Released) {
            return CallRecovery.Seen.ENDED;
        }
        return CallRecovery.Seen.PENDING;
    }

    /** Đồng bộ lại trạng thái nếu callback thật không tới; chỉ chạy tối đa một lần cho mỗi chuyển trạng thái. */
    private void checkConnectRecovery() {
        Call call = active;
        long elapsed = SystemClock.elapsedRealtime() - acceptedAt;
        CallRecovery.Seen seen = call == null ? CallRecovery.Seen.PENDING : seenOf(call.getState());
        CallRecovery.Action action = CallRecovery.next(seen, answered || completed || ending, elapsed);
        if (action == CallRecovery.Action.WAIT) {
            long at = CallRecovery.nextCheckAt(elapsed);
            if (at > 0) handler.postDelayed(connectCheck, at - elapsed);
            return;
        }
        if (action == CallRecovery.Action.STOP || call == null) return;
        Call.State state = call.getState();
        Log.i("CallGiaDinh", "CALL_STATE_RECOVERED state=" + state + " call=" + (wakeId == null ? "-" : wakeId));
        if (action == CallRecovery.Action.CONNECTED) {
            onActiveCallState(call, Call.State.Connected);
        } else if (action == CallRecovery.Action.STREAMS) {
            onActiveCallState(call, Call.State.Connected);
            onActiveCallState(call, Call.State.StreamsRunning);
        } else if (action == CallRecovery.Action.END) {
            onActiveCallState(call, state);
        }
    }

    private final CoreListenerStub retireListener = new CoreListenerStub() {
        @Override public void onCallStateChanged(Core c, Call call, Call.State state, String message) {
            if (retiredCall == null || !sameCall(retiredCall, call)) return;
            // End đặt ngay khi gửi BYE: chưa phải xác nhận, tiếp tục chờ Released.
            if (state == Call.State.Released) {
                int code = retireCode(call);
                finishRetire(ByeWait.onEvent(ByeWait.Event.RELEASED, code, retireIoError(call)), code);
            } else if (state == Call.State.Error) {
                finishRetire(ByeWait.onEvent(ByeWait.Event.ERROR, 0, false), retireCode(call));
            }
        }
    };

    private final Context context;
    private final Owner owner;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Core core;
    private Call active;
    private final String wakeId;
    private final String outgoing;
    private boolean decline;
    private boolean dialStarted;
    private boolean historySaved;
    private String historyNumber;
    private final long callStarted = System.currentTimeMillis();
    private final long setupStarted;
    private final CallAudioRoute audioRoute;
    private SipRegistrationDiagnostics sipDiagnostics;
    private MediaPlayer ringback;
    private AudioFocusRequest ringbackFocus;
    private boolean earlyMedia;
    private boolean answered;
    /** Máy nhận: người dùng đã bấm nghe (không còn là từ chối). */
    private boolean accepted;
    /** Máy gọi: máy lẻ đích đã đổ chuông. */
    private boolean ringing;
    /** Máy nhận: người gọi hủy (CANCEL) chứ không phải người dùng từ chối. */
    private boolean cancelledByCaller;
    private boolean awaitingMedia;
    private boolean tls;
    private boolean closed;
    private SharedPreferences cancellations;
    private ConnectivityManager.NetworkCallback networkCallback;
    private Network lastNetwork;
    /** Nối lại SIP sau đổi mạng: một bên làm chủ (SDK tự re-INVITE sau Ok), ứng dụng chỉ đăng ký lại có giới hạn. */
    private final NetRecovery netRecover = new NetRecovery();
    /** Thời điểm đổi mạng gần nhất (elapsedRealtime), dùng cho log NET_RECOVER. */
    private long netSwitchedAt = -1;
    /** Bản thử .thu: bật CGDSdk và CALL_STACK (vòng 8: phương án B đã áp dụng cho mọi bản). */
    private boolean trialBuild;
    /** Cổng gửi trong hộp thoại sau đổi/mất mạng: chỉ mở sau REGISTERED mới (vòng 8). */
    private final DialogGate dialogGate = new DialogGate();
    /** SDK vừa báo lỗi IO kênh; trạng thái Updating sau đó được coi là giả. */
    private boolean ioStale;
    /** Nhịp kiểm tra nối lại sau đổi mạng; chỉ chạy khi {@link NetRecovery#active()}. */
    private final Runnable netRecoverTick = this::onNetRecoverTick;
    private static final long NET_RECOVER_TICK_MS = 500;
    private static final long MEDIA_STALL_MS = 6_000;
    private static final long MEDIA_RECOVERY_GAP_MS = 20_000;
    private long mediaPackets;
    private long mediaProgressAt;
    /** Theo dõi mất/có lại luồng thoại để báo "Mất kết nối" trên màn hình (không đổi logic làm mới media). */
    private MediaFlow mediaFlow;
    /** Câu "mất kết nối" đang hiện khi đàm thoại (null nếu luồng bình thường). Đọc bởi AnswerActivity. */
    String mediaLostLine;
    /** Chống chớp câu mạng không Internet khi đang chờ kết nối và khi đang đàm thoại. */
    private final HintDebounce earlyNet = new HintDebounce();
    private final HintDebounce talkNet = new HintDebounce();
    /** Đang hiện câu "mạng không có Internet" sớm lúc chờ kết nối; hintText để biết có còn là câu của mình không. */
    private boolean earlyHint;
    private String hintText;
    private long dialedAt;
    private final Runnable earlyHintTick = this::onEarlyHintTick;
    private long recoveredAt;

    // Trạng thái để Activity hiển thị.
    String status = "";
    String peerName = "Cuộc gọi nội bộ";
    String peerNumber = "";
    String avatar = "";
    String network = "";
    private String networkLabel = "";
    boolean awaitingAnswer;
    boolean talking;
    boolean ending;
    boolean completed;
    boolean held;
    boolean showClose;
    long connectedAt;

    private final SharedPreferences.OnSharedPreferenceChangeListener cancelListener =
            (preferences, key) -> {
                if (key != null && key.equals(wakeKey()) && CallAlerts.wasCancelled(context(), wakeKey())
                        && !completed && !ending) {
                    cancelledByCaller = true;
                    end();
                }
            };

    CallSession(Context context, Owner owner, Request request) {
        this.context = context;
        this.owner = owner;
        audioRoute = new CallAudioRoute(context, owner::onSessionChanged);
        outgoing = request.outgoing;
        wakeId = request.wakeId;
        setupStarted = request.setupStarted;
        decline = request.decline;
        awaitingAnswer = request.preview;
        historyNumber = outgoing;
    }

    private Context context() {
        return context;
    }

    private String wakeKey() {
        return wakeId;
    }

    boolean isOutgoing() {
        return outgoing != null;
    }

    /** Đã bấm từ chối nhưng INVITE chưa tới: phiên không còn chiếm đường của cuộc gọi khác. */
    boolean declining() {
        return decline && !completed;
    }

    /** Còn Core đang chạy và cuộc gọi chưa kết thúc. */
    boolean live() {
        return core != null && !completed && !ending;
    }

    boolean sameCall(Request request) {
        return outgoing != null ? outgoing.equals(request.outgoing)
                : wakeId != null && wakeId.equals(request.wakeId);
    }

    void start(Request request) {
        if (outgoing != null) {
            peerName = "Máy lẻ " + outgoing;
            peerNumber = outgoing;
            if (outgoing.matches("[1-9][0-9]{2,5}")) showPeer(outgoing);
        } else if (request.caller != null && request.caller.matches("[1-9][0-9]{2,5}")) {
            showPeer(request.caller);
        }
        long remaining = request.deadline - System.currentTimeMillis();
        if (outgoing != null && !outgoing.matches("[1-9][0-9]{2,5}")) {
            showClose = true;
            show("Số máy lẻ không hợp lệ.");
            return;
        }
        if (outgoing == null && (wakeId == null || !wakeId.matches("[a-f0-9]{32}") || remaining <= 0)) {
            awaitingAnswer = false;
            showClose = true;
            show("Cuộc gọi đã hết thời gian chờ.");
            return;
        }
        if (wakeId != null) {
            if (!awaitingAnswer) CallAlerts.cancel(context, wakeId);
            cancellations = context.getSharedPreferences("call_cancellations", Context.MODE_PRIVATE);
            cancellations.registerOnSharedPreferenceChangeListener(cancelListener);
            if (CallAlerts.wasCancelled(context, wakeId)) {
                awaitingAnswer = false;
                showClose = true;
                show("Người gọi đã kết thúc.");
                return;
            }
        }
        if (!decline && !awaitingAnswer
                && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showClose = true;
            show("Mở Call Gia đình và cấp quyền micro trước khi gọi hoặc nhận.");
            return;
        }
        SharedPreferences preferences = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        tls = preferences.getBoolean("sip_tls", false);
        String blocked = NetworkStatus.blockReason(context, preferences.getString("host", ""), tls);
        if (blocked != null) {
            awaitingAnswer = false;
            showClose = true;
            show(blocked);
            return;
        }
        show(awaitingAnswer ? "Cuộc gọi đến" : decline ? "Đang gửi từ chối…" : "Đang kết nối tổng đài…");
        try {
            trace("SIP_SETUP_STARTED");
            configureSip();
            watchNetwork();
            handler.postDelayed(() -> {
                if (!completed && awaitingAnswer) {
                    // Hết giờ chờ: báo "không trả lời" cho tổng đài và ghi lịch sử nhỡ, không phải từ chối.
                    declineIncoming(Reason.NotAnswered, CallOutcome.NOT_ANSWERED);
                    close();
                } else if (!completed && active == null) {
                    stopCore();
                    showClose = true;
                    show("Đang kiểm tra nguyên nhân…");
                    String host = preferences.getString("host", "");
                    ConnectionCheck.run(context, tls, host, result -> {
                        if (closed) return;
                        Log.i("CallGiaDinh", "CONN_CHECK result=" + result.name());
                        show(result.message);
                    });
                }
            }, outgoing == null ? remaining + 5_000 : 15_000);
        } catch (IllegalStateException error) {
            stopCore();
            awaitingAnswer = false;
            showClose = true;
            show("Không khởi tạo được SIP. Kiểm tra cấu hình tài khoản.");
        }
        owner.onSessionChanged();
    }

    private void show(String text) {
        status = text;
        owner.onSessionChanged();
    }

    private void showPeer(String number) {
        try (PhoneBook book = new PhoneBook(context)) {
            PhoneBook.Contact contact = book.contact(number);
            peerName = contact == null ? "Máy lẻ " + number : contact.name;
            peerNumber = number;
            avatar = contact == null ? "" : contact.avatar;
        }
    }

    void answer() {
        if (!awaitingAnswer || completed || ending) return;
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            show("Mở Call Gia đình và cấp quyền micro.");
            return;
        }
        awaitingAnswer = false;
        CallAlerts.cancel(context, wakeId);
        Log.i("CallGiaDinh", "ANSWER_TAPPED call=" + wakeId);
        show("Đang kết nối cuộc gọi…");
        if (active != null) acceptIncoming(active);
    }

    private void acceptIncoming(Call call) {
        accepted = true;
        trace("SIP_ACCEPT_CALLED");
        // Trả lời bằng thoại: không mở camera, không nhận hình khi cuộc gọi bắt đầu.
        CallParams params = core == null ? null : core.createCallParams(call);
        int result;
        if (params == null) {
            result = call.accept();
        } else {
            params.setVideoEnabled(false);
            params.setCameraEnabled(false);
            result = call.acceptWithParams(params);
        }
        if (result != 0) {
            show("Không kết nối được cuộc gọi.");
            return;
        }
        // Chốt chặn: đọc lại trạng thái nếu Connected không tới trong 2 giây.
        acceptedAt = SystemClock.elapsedRealtime();
        handler.postDelayed(connectCheck, CallRecovery.FIRST_CHECK_MS);
    }

    void declineIncoming() {
        declineIncoming(Reason.Declined, CallOutcome.REJECTED);
    }

    /** Từ chối INVITE đến với lý do SIP và chữ lịch sử tương ứng (từ chối hoặc không trả lời). */
    private void declineIncoming(Reason reason, String outcome) {
        awaitingAnswer = false;
        decline = true;
        CallAlerts.cancel(context, wakeId);
        showClose = true;
        show("Đang gửi từ chối…");
        if (active == null) return;
        Call pending = active;
        active = null;
        int result = pending.decline(reason);
        // 603/486 đã gửi: giữ Core tới khi tổng đài xác nhận, không dừng ngay.
        if (result == 0) localEndCall = pending;
        completed = true;
        saveHistory(result == 0 ? outcome : "Từ chối thất bại");
        owner.onSessionChanged();
        handler.postDelayed(this::close, 1_200);
    }

    private void configureSip() {
        SharedPreferences preferences = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
        String host = preferences.getString("host", "");
        String route = tls ? ":5061;transport=tls" : ":5060;transport=udp";
        String number = preferences.getString("extension", "");
        String password = preferences.getString("password", "");
        Factory factory = Factory.instance();
        trace("SIP_FACTORY_READY");
        if (preferences.getBoolean(SipRegistrationDiagnostics.PREFERENCE, false)) {
            sipDiagnostics = SipRegistrationDiagnostics.start(factory, wakeId == null ? "-" : wakeId);
        }
        core = factory.createCore(null, null, context.getApplicationContext());
        if (core == null) throw new IllegalStateException();
        // Ghi log khung khóa, FIR/PLI/VFU và xem trước của SDK sang logcat (tag CallGiaDinh) để đối chiếu.
        SdkVideoLog.install(factory);
        boolean overrideDns = preferences.getBoolean(SipRegistrationDiagnostics.DNS_OVERRIDE_PREFERENCE, false);
        if (overrideDns) core.setDnsServersApp(new String[]{"1.1.1.1"});
        if (sipDiagnostics != null) sipDiagnostics.recordDnsPolicy(overrideDns);
        trace("SIP_CORE_CREATED");
        Transports transports = factory.createTransports();
        transports.setUdpPort(tls ? 0 : -1);
        transports.setTcpPort(0);
        transports.setTlsPort(tls ? -1 : 0);
        if (core.setTransports(transports) != 0) throw new IllegalStateException();
        if (tls) {
            core.verifyServerCertificates(true);
            core.verifyServerCn(true);
            if (core.setMediaEncryption(MediaEncryption.SRTP) != 0) throw new IllegalStateException();
            core.setMediaEncryptionMandatory(true);
        }
        if (outgoing != null) core.setRingback(null);
        else {
            // Tắt native ringing KHÔNG làm SDK im: khi INVITE tới, Linphone vẫn tự phát nhạc chuông mặc định
            // của nó (setRing(null) không ngăn được), trên Redmi luồng này ra loa trong, chồng lên chuông thông báo.
            // disable_ringing=1 mới chặn nó, nên giữ native ringing bật và đặt disable_ringing=1.
            core.setNativeRingingEnabled(true);
            core.getConfig().setInt("sound", "disable_ringing", 1);
            core.setRing(null);
            core.setRingDuringIncomingEarlyMedia(false);
        }
        // Sửa hộp thoại sau đổi mạng: phương án B (ứng dụng tự làm, tắt repair của SDK) hoặc A (SDK tự làm).
        // Chỉ bản thử ".thu"; cấu hình phải đặt trước core.start().
        repairByApp = NetRepairPlan.useAppRepair(context.getPackageName(), Log.isLoggable("CGDRepair", Log.DEBUG));
        trialBuild = NetRepairPlan.isTrial(context.getPackageName());
        if (repairByApp) core.getConfig().setInt("sip", "repair_broken_calls", 0);
        Log.i("CallGiaDinh", "NET_REPAIR mode=" + (repairByApp ? "app" : "sdk") + " call=" + (wakeId == null ? "-" : wakeId));
        SipTuning.apply(core);
        // Video: Core chỉ khai báo khả năng. Cờ capture tắt: camera chỉ được tạo khi người dùng bấm bật
        // (syncCamera); cuộc gọi bắt đầu bằng thoại và chính sách không tự khởi tạo hay tự chấp nhận video.
        SipTuning.applyVideo(core);
        // Ghi preset thật của Core để đối chiếu đường TMMBR (chẩn đoán bitrate trên máy).
        Log.i("CallGiaDinh", "VIDEO_PRESET preset=" + core.getVideoPreset());
        core.setVideoCaptureEnabled(false);
        // Tin báo trần video đi trong hội thoại của cuộc gọi; chỉ Core của cuộc gọi bật, chat gia đình dùng Core riêng.
        core.getConfig().setInt("sip", "chat_use_call_dialogs", 1);
        // Đặt lại kiểu hiển thị chính về giá trị gốc: nếu lần trước bị dừng giữa chừng khi đang đổi mức, không để lại
        // kiểu khác (xem flipDisplayMode). Ghi vào bộ nhớ của Core, không ghi file ở đây.
        core.getConfig().setString("video", DISPLAY_KEY, DISPLAY_A);
        // Tin trần đi trong hội thoại với Content-Type tự định nghĩa: Core phải khai báo, nếu không Linphone trả 415.
        core.addContentTypeSupport(VideoCapMessage.CONTENT_TYPE);
        core.setVideoDisplayEnabled(true);
        core.setVideoPreviewEnabled(false);
        VideoActivationPolicy videoPolicy = factory.createVideoActivationPolicy();
        videoPolicy.setAutomaticallyInitiate(false);
        videoPolicy.setAutomaticallyAccept(false);
        core.setVideoActivationPolicy(videoPolicy);
        if (remoteView != null) core.setNativeVideoWindowId(remoteView);
        // Trần video của bên kia (SIP MESSAGE trong hội thoại) được nhận ở đây.
        core.addListener(new CoreListenerStub() {
            @Override public void onMessageReceived(Core c, ChatRoom room, ChatMessage message) {
                onCapMessage(message);
            }
        });
        // Linphone tự từ chối INVITE sau inc_timeout (mặc định khoảng 30 giây, khi đó người gọi thấy "bận").
        // Đặt 75 giây để hạn chờ dài hơn 60 giây của tổng đài: tổng đài tự CANCEL, không phải máy nhận.
        core.setIncTimeout(75);
        core.addListener(new CoreListenerStub() {
            @Override public void onAccountRegistrationStateChanged(Core c, Account account,
                    RegistrationState state, String message) {
                if (state == RegistrationState.Failed) lastRegFailAt = SystemClock.elapsedRealtime();
                if (state == RegistrationState.Ok) SipIndicator.setRegistered(c, true);
                else if (state == RegistrationState.Failed || state == RegistrationState.Cleared) {
                    SipIndicator.setRegistered(c, false);
                }
                // Đăng ký lại làm mốc mạng bất ổn: đổi mức chỉ tiếp tục sau khi đăng ký Ok và ổn đủ 5 giây.
                if (state == RegistrationState.Ok || state == RegistrationState.Progress
                        || state == RegistrationState.Failed || state == RegistrationState.Cleared) {
                    sipRegistered = state == RegistrationState.Ok;
                    netDisturbedAt = SystemClock.elapsedRealtime();
                    regOkAt = state == RegistrationState.Ok ? netDisturbedAt : -1;
                    if (state == RegistrationState.Progress) sdkProgressAt = netDisturbedAt;
                    if (state == RegistrationState.Ok) {
                        sdkOkAt = netDisturbedAt;
                        rtcpRegAt = netDisturbedAt;
                        dialogGate.onRegistered(netDisturbedAt);
                        // Mở cổng: đẩy vòng sửa hộp thoại chạy để gửi việc đã hoãn sau re-INVITE đầu tiên.
                        if (repairByApp) {
                            // Vòng 18: cửa sửa hộp thoại trước đóng ngay từ Ok; vòng sửa chạy lại (một vòng duy nhất).
                            dialogGate.setRepairFirst(repairPlan.holdsDialog(netDisturbedAt, netDisturbedAt, false, pausedNow()));
                            handler.removeCallbacks(repairTick);
                            handler.post(repairTick);
                        }
                        // Vòng 20: việc người dùng (tiếp tục, DTMF, camera) đã xếp hàng trước Ok chạy ngay, không chờ repair.
                        flushUserDeferred();
                    }
                    netRecover.onRegistration(netDisturbedAt, state == RegistrationState.Ok ? NetRecovery.Reg.OK
                            : state == RegistrationState.Progress ? NetRecovery.Reg.PROGRESS
                            : state == RegistrationState.Failed ? NetRecovery.Reg.FAILED : NetRecovery.Reg.CLEARED);
                }
                if (ending || completed) return;
                if (state == RegistrationState.Progress) trace("SIP_REGISTER_PROGRESS");
                if (state == RegistrationState.Ok) {
                    trace("SIP_REGISTERED");
                    finishSipDiagnostics("registered");
                    // Đăng ký lại giữa cuộc gọi (đổi mạng) không được đè trạng thái; nếu chữ đăng ký lỗi đang nằm lại thì
                    // khôi phục trạng thái đàm thoại (vòng 14).
                    if (talking) {
                        if (CallStatusRule.isRegFailedText(status)) {
                            show(CallStatusRule.talkStatus(held, active != null
                                    && active.getState() == Call.State.PausedByRemote));
                        }
                        return;
                    }
                    if (outgoing == null) {
                        if (!awaitingAnswer) show(decline ? "Đang gửi từ chối…" : "Đã đăng ký. Đang nhận cuộc gọi…");
                    } else if (!dialStarted) {
                        dialStarted = true;
                        Address destination = factory.createAddress("sip:" + outgoing + "@" + host + route);
                        if (destination != null) trace("SIP_INVITE_REQUESTED");
                        // Gọi luôn bắt đầu bằng thoại; video chỉ bật sau bằng re-INVITE.
                        CallParams audioOnly = c.createCallParams(null);
                        if (audioOnly != null) {
                            audioOnly.setVideoEnabled(false);
                            audioOnly.setCameraEnabled(false);
                        }
                        active = destination == null ? null
                                : audioOnly == null ? c.inviteAddress(destination)
                                : c.inviteAddressWithParams(destination, audioOnly);
                        if (active == null) {
                            show("Không gọi được máy lẻ.");
                        } else {
                            // Chưa có 180: không phát ringback, chỉ báo đang kết nối; sau 10 giây mới báo chậm.
                            show(OutgoingProgress.progressText(false, 0));
                            handler.postDelayed(slowHint, OutgoingProgress.SLOW_HINT_MS);
                            dialedAt = SystemClock.elapsedRealtime();
                            handler.post(earlyHintTick);
                        }
                    }
                }
                if (state == RegistrationState.Failed) {
                    trace("SIP_REGISTER_FAILED");
                    // Chẩn đoán cuộc gọi đã kết thúc khi đàm thoại; lỗi đăng ký giữa cuộc gọi không đóng nó (vòng 14).
                    if (!talking) finishSipDiagnostics("registration_failed");
                    if (CallStatusRule.regFailedShowsText(talking)) show(CallStatusRule.REG_FAILED);
                }
            }

            @Override public void onCallStateChanged(Core c, Call call, Call.State state, String message) {
                if (state == Call.State.IncomingReceived) {
                    if (ending || completed) {
                        call.decline(Reason.Declined);
                        return;
                    }
                    // Đọc header ngay, không giữ CallParams của bên kia (xem RemoteVideo).
                    String callHeader = remoteHeader(call, "X-VoIP-Call");
                    if (active != null || callHeader == null || wakeId == null || !wakeId.equals(callHeader)) {
                        call.decline(Reason.Declined);
                        return;
                    }
                    Address address = call.getRemoteAddress();
                    String caller = address == null ? null : address.getUsername();
                    historyNumber = address == null ? "" : caller;
                    active = call;
                    trace("SIP_INVITE_RECEIVED");
                    logRingState();
                    if (caller != null && caller.matches("[1-9][0-9]{2,5}")) {
                        showPeer(caller);
                        owner.onSessionChanged();
                    }
                    if (decline) declineIncoming();
                    else if (!awaitingAnswer) acceptIncoming(call);
                } else if (sameCall(call, active) || (active == null && outgoing != null && dialStarted
                        && state == Call.State.OutgoingInit)) {
                    if (active == null) active = call;
                    onActiveCallState(call, state, message);
                } else {
                    Log.i("CallGiaDinh", "CALL_STATE_IGNORED state=" + state
                            + " sameNative=" + sameCall(call, active) + " hasActive=" + (active != null));
                }
            }
        });
        Address identity = factory.createAddress("sip:" + number + "@" + host);
        Address server = factory.createAddress("sip:" + host + route);
        if (identity == null || server == null) throw new IllegalStateException();
        AccountParams params = core.createAccountParams();
        params.setIdentityAddress(identity);
        params.setServerAddress(server);
        params.setExpires(60);
        params.setRegisterEnabled(true);
        core.addAuthInfo(factory.createAuthInfo(number, null, password, null, null, host));
        Account account = core.createAccount(params);
        if (core.addAccount(account) != 0) throw new IllegalStateException();
        core.setDefaultAccount(account);
        // Tổng đài chỉ nghe IPv4: tắt IPv6 để không thử địa chỉ AAAA trước (gây treo REGISTER).
        core.setIpv6Enabled(false);
        trace("SIP_CORE_START_REQUESTED");
        if (core.start() != 0) throw new IllegalStateException();
        trace("SIP_CORE_STARTED");
    }

    private void onActiveCallState(Call call, Call.State state) {
        onActiveCallState(call, state, null);
    }

    private void onActiveCallState(Call call, Call.State state, String sdkMessage) {
        if (DialogGate.isIoErrorMessage(sdkMessage)) ioStale = true;
        else if (state == Call.State.StreamsRunning) ioStale = false;
        if (state == Call.State.Connected || state == Call.State.StreamsRunning) {
            handler.removeCallbacks(connectCheck);
        }
        // Chỉ ghi trong lúc đổi mức hoặc re-INVITE video đang bay: đối chiếu thời điểm từng trạng thái SIP/luồng.
        // Mọi lần đổi trạng thái SIP/luồng (kể cả Updating treo sau đổi mạng), kèm giữ máy và đăng ký.
        {
            long since = levelChange.active() ? SystemClock.elapsedRealtime() - levelChange.stageStartedAt() : -1;
            Log.i("CallGiaDinh", "CALL_STATE call=" + (wakeId == null ? "-" : wakeId) + " state=" + state.name()
                    + " stage=" + (levelChange.active() ? levelChange.stage().name() : "-") + " elapsedMs=" + since
                    + " held=" + held + " reg=" + sipRegistered + " video=" + videoUpdating
                    + " sdk=" + sdkText(sdkMessage));
            // Chỉ trạng thái Updating: ghi ngăn xếp Java để biết đường đi vào SDK (core.iterate hay lệnh của ứng dụng).
            if (state == Call.State.Updating && trialBuild) {
                Log.i("CallGiaDinh", "CALL_STACK call=" + (wakeId == null ? "-" : wakeId) + " state=Updating frames=" + javaStack());
            }
        }
        if (state == Call.State.OutgoingRinging && !ending && !earlyMedia && !answered) {
            ringing = true;
            handler.removeCallbacks(slowHint);
            handler.removeCallbacks(earlyHintTick);
            earlyHint = false;
            trace("SIP_OUTGOING_RINGING");
            if (OutgoingProgress.playRingback(ringing)) startRingback();
            show(OutgoingProgress.progressText(true, 0));
        } else if (state == Call.State.OutgoingEarlyMedia && !ending) {
            earlyMedia = true;
            handler.removeCallbacks(slowHint);
            stopRingback();
            show("Đang chờ nghe máy…");
        } else if (state == Call.State.Connected && !ending) {
            answered = true;
            handler.removeCallbacks(slowHint);
            trace("SIP_CONNECTED");
            stopRingback();
            if (!talking) show("Đang thiết lập âm thanh…");
        } else if (state == Call.State.StreamsRunning && answered) {
            if (!talking) {
                showConnected();
            } else {
                held = false;
                show("Đang đàm thoại");
            }
            afterVideoUpdate();
        } else if (state == Call.State.Paused && talking) {
            held = true;
            show("Đang giữ máy");
        } else if (state == Call.State.PausedByRemote && talking) {
            show("Đầu bên kia đang giữ máy");
        } else if (state == Call.State.UpdatedByRemote) {
            // Re-INVITE của bên kia: mốc cho quy tắc tin cap (vòng 18).
            peerGate.onPeerReinvite(SystemClock.elapsedRealtime());
            onRemoteVideoOffer(call);
        } else if (state == Call.State.Updating) {
            owner.onSessionChanged();
        } else if (state == Call.State.Error && levelChange.active() && talking && !ending) {
            // Lỗi giữa lúc đổi mức: theo máy trạng thái (thử lại có độ trễ), không tắt ý muốn camera của người dùng.
            failLevelStep(networkUnmetered());
        } else if (state == Call.State.Error && videoUpdating && talking && !ending) {
            // Re-INVITE video lỗi: giữ cuộc thoại, không kết thúc. Nếu Linphone đóng cuộc gọi thì End sẽ đến sau.
            videoUpdating = false;
            videoRequested = false;
            pendingVideo = false;
            wantCamera = false;
            Log.w("CallGiaDinh", "VIDEO_UPDATE_FAILED call=" + (wakeId == null ? "-" : wakeId));
            showTransient("Không bật được video. Cuộc gọi thoại vẫn tiếp tục.");
        } else if (state == Call.State.End || state == Call.State.Error || state == Call.State.Released) {
            onCallEnded(call);
        }
    }

    private void showConnected() {
        if (talking || ending || completed) return;
        talking = true;
        connectedAt = SystemClock.elapsedRealtime();
        awaitingMedia = true;
        audioRoute.start(core, active);
        handler.post(this::sampleFirstRtp);
        handler.postDelayed(this::checkAudio, 5_000);
        mediaPackets = -1;
        mediaProgressAt = SystemClock.elapsedRealtime();
        mediaFlow = new MediaFlow(mediaProgressAt);
        outage.onTalkStart(mediaProgressAt);
        handler.removeCallbacks(outageTick);
        handler.post(outageTick);
        handler.post(this::sampleQuality);
        show("Đang đàm thoại");
        traceCodec();
    }

    private void traceCodec() {
        if (active == null) return;
        org.linphone.core.PayloadType codec = active.getCurrentParams().getUsedAudioPayloadType();
        if (codec != null) {
            Log.i("CallGiaDinh", "SIP_CODEC call=" + (wakeId == null ? "-" : wakeId)
                    + " codec=" + codec.getMimeType());
        }
    }

    private void startRingback() {
        if (ringback != null) return;
        AudioManager audio = context.getSystemService(AudioManager.class);
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener(focus -> {
                    if (ringback == null) return;
                    if (focus == AudioManager.AUDIOFOCUS_GAIN) ringback.start();
                    else if (focus == AudioManager.AUDIOFOCUS_LOSS) stopRingback();
                    else ringback.pause();
                }, handler).build();
        if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return;
        ringbackFocus = request;
        ringback = MediaPlayer.create(context, R.raw.ringback, attributes, 0);
        if (ringback == null) {
            stopRingback();
            return;
        }
        ringback.setLooping(true);
        ringback.start();
    }

    private void stopRingback() {
        if (ringback != null) {
            ringback.release();
            ringback = null;
        }
        if (ringbackFocus != null) {
            context.getSystemService(AudioManager.class).abandonAudioFocusRequest(ringbackFocus);
            ringbackFocus = null;
        }
    }

    void toggleMic() {
        if (active == null || ending) return;
        active.setMicrophoneMuted(!active.getMicrophoneMuted());
        owner.onSessionChanged();
    }

    boolean micMuted() {
        return active != null && active.getMicrophoneMuted();
    }

    void toggleHold() {
        if (active == null || !talking || ending) return;
        if (dialogGate.deferUser("hold", this::holdNow)) {
            Log.i("CallGiaDinh", "APP_CALL name=hold phase=deferred reason=gate");
            return;
        }
        if (peerGate.defer("hold", this::holdNow, SystemClock.elapsedRealtime())) {
            Log.i("CallGiaDinh", "APP_CALL name=hold phase=deferred reason=peer");
            return;
        }
        holdNow();
    }

    /** Giữ/tiếp tục theo trạng thái đọc lúc gửi, để không dùng trạng thái cũ sau khi cổng mở. */
    private void holdNow() {
        if (active == null || !talking || ending) return;
        Call.State state = active.getState();
        // Bỏ qua khi đang thương lượng lại, tránh gửi hai re-INVITE chồng nhau.
        if (state == Call.State.Paused) { appBefore("resume"); active.resume(); appAfter("resume", 0); }
        else if (state == Call.State.StreamsRunning || state == Call.State.PausedByRemote) { appBefore("pause"); active.pause(); appAfter("pause", 0); }
    }

    boolean speakerOn() {
        return audioRoute.speaker();
    }

    void toggleSpeaker() {
        if (active == null || core == null || ending) return;
        userRouted = true;
        audioRoute.toggleSpeaker();
        handler.postDelayed(owner::onSessionChanged, 200);
    }

    String audioRouteLabel() {
        return audioRoute.currentLabel();
    }

    /** Nguồn âm thanh thực tế (đọc từ hệ thống) để chọn biểu tượng. */
    AudioRouteRules.Kind audioRouteKind() {
        return audioRoute.kind();
    }

    /** Đang chờ tai nghe nối xong: biểu tượng và nhãn hiện trạng thái đang kết nối. */
    boolean audioRouteConnecting() {
        return audioRoute.connecting();
    }

    /** Có tai nghe dây hoặc Bluetooth để chọn: nút nguồn tiếng mở bảng chọn. */
    boolean hasPrivateAudioOutput() {
        return audioRoute.hasPrivateOutput();
    }

    android.app.AlertDialog showAudioPicker(android.app.Activity activity) {
        if (active == null || ending) return null;
        userRouted = true;
        return audioRoute.showPicker(activity);
    }

    void sendDtmf(char digit) {
        if (talking && !ending && active != null) {
            if (dialogGate.deferUser("dtmf#" + System.nanoTime(), () -> sendDtmf(digit))) return;
            active.sendDtmf(digit);
        }
    }

    // ===== Gọi video =====
    // Cuộc gọi luôn bắt đầu bằng thoại. Bật hình bằng re-INVITE trong cùng cuộc gọi.
    // Camera chỉ mở khi chính người dùng máy này bấm bật; bên kia thêm video thì chỉ nhận.

    private static final String MSG_NO_VIDEO = "Máy bên kia chưa hỗ trợ video";
    /** Asterisk vẫn trả m=video khác 0 (recvonly) khi máy nhận từ chối video: chỉ biết là bên kia không gửi hình về. */
    private static final String MSG_NO_REMOTE_VIDEO = "Chưa nhận được hình từ bên kia";
    private static final long MSG_SHORT_MS = 4_000;
    /** Người dùng muốn gửi hình (camera bật). */
    private boolean wantCamera;
    /** Có thay đổi hình đang chờ cuộc gọi ổn định (đang giữ máy hoặc đang thương lượng). */
    private boolean pendingVideo;
    /** Mình vừa gửi re-INVITE có video và đang chờ kết quả. */
    private boolean videoRequested;
    /** Lần StreamsRunning gần nhất đã có video đàm phán được (để biết bên kia có tắt video giữa chừng không). */
    private boolean videoSeen;
    /** Đã gửi re-INVITE video, chưa về StreamsRunning. */
    private boolean videoUpdating;
    /** Lần đầu có video trong cuộc gọi đã xử lý loa ngoài. */
    private boolean videoRouteDone;
    /** Bộ điều chỉnh chất lượng video theo đường truyền; chỉ chạy khi máy đang gửi hình. */
    private final VideoQuality quality = new VideoQuality();
    private final VideoQuality.LevelChange levelChange = new VideoQuality.LevelChange();
    private final VideoQuality.ReceiveCap recvCap = new VideoQuality.ReceiveCap();
    private VideoQuality.Level qualityLevel = VideoQuality.Level.MID;
    private boolean qualityTicking;
    private boolean changeReceives;
    private long videoStateLogAt = -1;
    /** Lần ghi VIDEO_NET gần nhất (ms, elapsedRealtime). */
    private long videoNetLogAt = -1;
    /** Đang giữ mức Message của SDK cho cuộc gọi có hình (cặp với SdkVideoLog.release). */
    private boolean sdkLogHeld;
    /** Bỏ qua mất gói hình khi hình đứng hoặc vừa hồi, để không hạ mức oan. */
    private final VideoRecovery.FrozenGate frozenGate = new VideoRecovery.FrozenGate();

    /**
     * Ghi VIDEO_NET: khung hình, tốc độ, băng thông và mất gói hai chiều (theo SDK, c-call-stats.h):
     * lossMine/jitterMine là máy này đo được trên luồng nhận (getSenderLossRate/getSenderInterarrivalJitter);
     * lossChain/jitterChain là phản hồi RTCP của tổng đài về luồng máy này gửi (getReceiverLossRate/getReceiverInterarrivalJitter),
     * tức chặng máy này -> tổng đài, không phải đường đến máy kia. Không đọc được số gói/MTU qua API công khai.
     */
    private void logVideoNet(CallStats video) {
        CallParams p = active == null ? null : active.getCurrentParams();
        int[] tx = sentVideoSize();
        int[] rx = remoteVideoSize();
        Log.i("CallGiaDinh", "VIDEO_NET call=" + (wakeId == null ? "-" : wakeId)
                + " tx=" + tx[0] + "x" + tx[1] + " rx=" + (rx == null ? "0x0" : rx[0] + "x" + rx[1])
                + " fpsTx=" + (p == null ? -1f : p.getSentFramerate())
                + " fpsRx=" + (p == null ? -1f : p.getReceivedFramerate())
                + " upKbps=" + video.getUploadBandwidth() + " downKbps=" + video.getDownloadBandwidth()
                + " lossMine=" + video.getSenderLossRate() + " lossChain=" + video.getReceiverLossRate()
                + " jitterMineMs=" + video.getSenderInterarrivalJitter() * 1000f
                + " jitterChainMs=" + video.getReceiverInterarrivalJitter() * 1000f
                // Mức đặt (kbps video, upload của Core gồm âm thanh) để so với upKbps đo được ở trên.
                + " level=" + qualityLevel
                + " setKbps=" + VideoQuality.kbps(qualityLevel, networkUnmetered())
                + " setUpKbps=" + VideoQuality.uploadKbps(qualityLevel, networkUnmetered()));
    }
    private boolean highAllowed;
    private VideoQuality.Level remoteCapLevel;
    private long remoteCapAt;
    private long capSentAt = -1;
    private Boolean lastUnmetered;
    private final VideoQuality.RemoteVideoGrace remoteGrace = new VideoQuality.RemoteVideoGrace();
    /** Lịch thử lại đổi mức có độ trễ ngẫu nhiên; huỷ khi cuộc gọi kết thúc hoặc đổi mức bị huỷ. */
    private boolean levelRetryPending;
    private VideoQuality.LevelChange.Action pendingAction = VideoQuality.LevelChange.Action.NONE;
    private static final java.util.Random RETRY_RANDOM = new java.util.Random();
    /** Lệnh thứ hai (gửi trở lại) của đổi mức, chạy sau khoảng chờ LEVEL_STEP_GAP_MS. */
    private final Runnable levelStepGap = () -> {
        if (levelChange.active()) executeLevelAction(VideoQuality.LevelChange.Action.APPLY_AND_SEND, networkUnmetered());
    };
    /** Khóa cấu hình Core đổi để buộc luồng khởi động lại trong cách một bước (xem flipDisplayMode). */
    private static final String DISPLAY_KEY = "main_display_mode";
    private static final String DISPLAY_A = "Hybrid";
    private static final String DISPLAY_B = "BlackBars";
    /** Kiểu hiển thị mà luồng đang dùng theo bằng chứng (đã khởi động lại với giá trị này). */
    private String displayInStream = DISPLAY_A;
    /** Cách một bước đã bị bỏ trong cuộc gọi này (re-INVITE được nhận nhưng luồng không khởi động lại). */
    private boolean oneStepBroken;
    /** Cuộc gọi kết thúc do mất kết nối không nối lại được (xem endForLostConnection). */
    private boolean lostConnection;
    /** Đóng màn hình theo hạn; dùng chung để không đặt hai lịch đóng. */
    private final Runnable holdClose = this::close;
    /** Bộ đếm và lệnh thử lại khi SDK từ chối update() bật/tắt hình (xem applyVideoAttempt). */
    private final UpdateRetry updateRetry = new UpdateRetry();
    private boolean retrySend;
    private final Runnable applyRetry = () -> applyVideoAttempt(retrySend);
    /** Số lần SDK báo khởi động lại do đổi kiểu hiển thị, chụp khi bắt đầu cách một bước. */
    private int restartsAtBegin;
    /** Thời điểm bắt đầu chờ re-INVITE đang Updating trong lúc đổi mức (-1 nếu không chờ). */
    private long updatingSince = -1;
    /** Đã ghi log kẹt Updating cho lần chờ hiện tại (tránh ghi lặp). */
    private boolean updatingStuckLogged;
    /** Đã ghi log kẹt Updating trong cách một bước (tránh ghi lặp). */
    private boolean oneStepStuckLogged;
    /** Ngưỡng (ms) ghi log khi re-INVITE kẹt ở Updating; chỉ ghi, không đổi hành vi trừ khi đang chờ. */
    private static final long UPDATING_STUCK_MS = 3_000;
    /** Nhịp thử lại khi re-INVITE trước còn đang Updating (không gửi lệnh mới chồng lên). */
    private static final long UPDATING_POLL_MS = 500;
    /** Luồng sắp khởi động lại do chính máy đổi mức: khung khóa đầu dùng mốc ngắn. */
    private boolean selfRestart;
    /** Thời điểm luồng vừa khởi động lại do đổi mức (-1 nếu chưa có); trong khoảng grace không tính đứng hình. */
    private long restartAt = -1;
    /** Đã mở lượt khung khóa và mốc khởi động lại ngay tại StreamsRunning của đổi mức. */
    private boolean levelRestartMarked;
    /** Kiểm chứng cách một bước theo nhịp {@link VideoQuality#ONE_STEP_POLL_MS}. */
    private final Runnable oneStepPoll = this::pollOneStep;

    /** Một nhịp kiểm chứng; lên lịch nhịp kế tiếp khi cách một bước còn đang chờ. */
    private void pollOneStep() {
        if (levelChange.stage() != VideoQuality.LevelChange.Stage.ONESTEP) return;
        if (checkOneStep(SystemClock.elapsedRealtime())) afterVideoUpdate();
        if (levelChange.stage() == VideoQuality.LevelChange.Stage.ONESTEP) {
            handler.postDelayed(oneStepPoll, VideoQuality.ONE_STEP_POLL_MS);
        }
    }
    /** Máy nhận tự đề nghị nhận hình khi chiều nhận tắt mà dữ liệu hình vẫn tới (VideoRecovery.ReceiveReoffer). */
    private final VideoRecovery.ReceiveReoffer receiveReoffer = new VideoRecovery.ReceiveReoffer();
    /** Đã ghi log VIDEO_LEVEL_HOLD cho lần chờ hiện tại (vòng 15). */
    private boolean levelQuietLogged;
    private final Runnable levelRetry = () -> {
        levelRetryPending = false;
        if (!talking || ending || completed || active == null || !levelChange.active()) return;
        executeLevelAction(pendingAction, networkUnmetered());
    };
    /** Người dùng tự đổi nguồn âm thanh: không tự chuyển loa nữa. */
    private boolean userRouted;
    private TextureView remoteView;
    private TextureView previewView;
    /** Mốc ổn định gần nhất (re-INVITE xong, nhận re-INVITE của bên kia, đổi mạng): chờ trước khi đổi mức. */
    private long renegotiatedAt;
    /** Số lần đã mời lại video sau khi bên kia thoáng inactive. */
    private int reoffers;
    /** Lưới an toàn: upload video đo được đình khi đang muốn gửi thì gắn lại preview/camera. */
    private final VideoRecovery.SendWatch sendWatch = new VideoRecovery.SendWatch();
    /** Trần mức trên di động theo số đo upload thật (null khi không có trần). */
    private final VideoRecovery.MobileCap mobileCapWatch = new VideoRecovery.MobileCap();
    /** Yêu cầu khung khóa khi hình nhận đứng hoặc mất gói; mỗi cuộc gọi một bộ đếm riêng. */
    private final VideoRecovery.KeyframeRequest keyframe = new VideoRecovery.KeyframeRequest();
    /** Đếm khung khóa hỏng lặp để hạ trần nhận (xem VideoRecovery.KeyframeStorm). */
    private final VideoRecovery.KeyframeStorm storm = new VideoRecovery.KeyframeStorm();
    /** Hình đứng (fps giải mã thấp): xin khung khóa sớm và hạ trần nhận khi đứng lâu hoặc lặp lại (VideoRecovery.FreezeWatch). */
    private final VideoRecovery.FreezeWatch freeze = new VideoRecovery.FreezeWatch();
    /** Tự tắt camera tạm khi mạng nghẽn nặng (không re-INVITE), giữ tiếng (VideoRecovery.LinkRelief). */
    private final VideoRecovery.LinkRelief linkRelief = new VideoRecovery.LinkRelief();
    /** Camera bị tắt tạm khi đang dùng 4G/5G, đến khi mức đã hạ về trần di động (khác với người dùng tự tắt). */
    private boolean meteredPaused;
    /** Giám sát kẹt/mất tiếng sau đổi mạng (xem CallWatch). */
    private final CallWatch linkWatch = new CallWatch();
    /** Mất kết nối giữa cuộc gọi (mất mạng hẳn hoặc hết gói tiếng): NƠI DUY NHẤT quyết định, xem {@link NetOutage}. */
    private final NetOutage outage = new NetOutage();
    /** Kiểm lại mất mạng hẳn sau onLost (vòng 11), xem NetLossCheck. */
    private final NetLossCheck netLossCheck = new NetLossCheck();
    /** Bên kia có thể đang đứt: hoãn cap, VFU của ứng dụng, re-INVITE và giữ máy; BYE không qua đây (vòng 10). */
    private final PeerGate peerGate = new PeerGate();
    /** Bước đổi mức đang nằm trong hàng hoãn của cổng hộp thoại (vòng 19): không coi là bận, không tính quá hạn. */
    private boolean levelQueued;
    /** Đang áp dụng bật/tắt camera do người dùng bấm (vòng 20). */
    private boolean cameraByUser;
    private boolean peerHoldLogged;
    private final Runnable outageTick = this::onOutageTick;
    private static final long OUTAGE_TICK_MS = 500;
    /** Đang hiện "Đang kết nối lại…" do {@link NetOutage}; khi đúng thì không để chữ mất luồng ghi đè. */
    private boolean outageShowing;
    /** Đứng hình do bên kia tạm tắt hình (xem VideoRecovery.StillPeer). */
    private final VideoRecovery.StillPeer stillPeer = new VideoRecovery.StillPeer();
    private boolean stillLogged;
    /** Mốc đăng ký Ok gần nhất, -1 nếu không đăng ký Ok. */
    private long regOkAt = -1;
    /** Bước đổi mức đang chạy là hạ mức (không phải lên mức). */
    private boolean levelDownStep;
    private long lastWatchLogAt = -1;
    /** Phương án B: ứng dụng tự sửa hộp thoại sau đổi mạng (SDK đã tắt repair_broken_calls). Xem NetRepairPlan. */
    private boolean repairByApp;
    private final NetRepairPlan repairPlan = new NetRepairPlan();
    private final Runnable repairTick = this::runRepairTick;
    /** Đóng cửa sổ CGDSdk (bản .thu) sau 12 giây kể từ đổi mạng. */
    private final Runnable sdkTraceEnd = SdkVideoLog::endSdkTrace;
    /** Mốc REGISTER Progress / Ok gần nhất của SDK (không đặt lại theo trạng thái), -1 nếu chưa có. */
    private long sdkProgressAt = -1;
    private long sdkOkAt = -1;
    /** Dự phòng đăng ký lại: chạy sau SDK_REG_GRACE_MS nếu SDK không tự đăng ký sau đổi mạng. */
    private final Runnable registerFallback = this::runRegisterFallback;
    /** Áp dụng lại hình sau đổi mạng, sau khi SDK đã tự nối lại hộp thoại (xem REAPPLY_SETTLE_MS). */
    private final Runnable reapplyLater = this::runReapplyLater;

    private void runRegisterFallback() {
        if (!live() || core == null || netSwitchedAt < 0) return;
        if (!CallWatch.fallbackRefreshNeeded(netSwitchedAt, sdkProgressAt, sdkOkAt)) {
            Log.i("CallGiaDinh", "NET_RECOVER step=register_fallback action=skip sdk=active call="
                    + (wakeId == null ? "-" : wakeId));
            return;
        }
        Log.i("CallGiaDinh", "NET_RECOVER step=register_fallback action=refresh call=" + (wakeId == null ? "-" : wakeId));
        { appBefore("refresh_registers"); core.refreshRegisters(); appAfter("refresh_registers", 0); }
    }

    private void runReapplyLater() {
        if (!live() || !talking || active == null || videoUpdating) return;
        Log.i("CallGiaDinh", "NET_RECOVER step=reapply call=" + (wakeId == null ? "-" : wakeId));
        applyVideo(wantCamera);
    }

    /** Camera đang bị tắt tạm: do 4G/5G (meteredPaused) hoặc do nghẽn nặng (LinkRelief). */
    private boolean autoCameraPaused() {
        return meteredPaused || linkRelief.paused();
    }

    /**
     * Vừa hết tự tắt hình: nếu hướng hiện tại vẫn chỉ nhận thì xin re-INVITE về SendRecv. Camera bật riêng không đủ
     * (đo 09:28:19 trên 101: sang 4G, repair mã hóa RecvOnly lúc đang tắt, lúc có lại mạng hình vẫn không gửi tới 09:28:43).
     */
    private void resumeSendIfNeeded() {
        // Vòng 18: khôi phục gửi hình chờ re-INVITE sửa hộp thoại xong.
        if (dialogGate.defer("resume", this::resumeSendIfNeeded)) return;
        if (!VideoRecovery.sendResumeNeeded(wantCamera, videoNegotiated(), localSends(), autoCameraPaused())) return;
        Log.i("CallGiaDinh", "VIDEO_RELIEF action=send_resume call=" + (wakeId == null ? "-" : wakeId));
        applyVideo(true);
    }
    /** Mốc nghẽn nặng gần nhất (elapsedRealtime), -1 nếu chưa có. */
    private long lastSevereAt = -1;
    /** Mốc đổi/mất mạng gần nhất cho nhiễu RTCP (onLost, NET_SWITCH), -1 nếu chưa có. Xem VideoRecovery.rtcpNoisy. */
    private long rtcpSwitchAt = -1;
    /** Mốc REGISTERED Ok gần nhất cho nhiễu RTCP, -1 nếu chưa có. */
    private long rtcpRegAt = -1;
    /** Mốc đăng ký SIP thất bại gần nhất, -1 nếu chưa có. */
    private long lastRegFailAt = -1;
    /** Thời điểm luồng video đầu tiên của cuộc gọi về StreamsRunning; -1 nếu chưa có. */
    private long firstStreamsAt = -1;
    /** Khoảng sau luồng đầu tiên mà yêu cầu khung khóa chưa được tính vào bộ đếm (khởi động ban đầu). */
    private static final long STORM_SETTLE_MS = 6_000;
    /** SDK vừa tự xin khung khóa trong khoảng này thì ta nhường lượt của mình (xem noteKeyframeRequest). */
    private static final long SDK_YIELD_MS = 1_500;
    /** Yêu cầu SDK xảy ra trong khoảng này sau yêu cầu của ta được coi là của ta (log có thể trễ). */
    private static final long OWN_VFU_IGNORE_MS = 1_500;
    /** Thời điểm yêu cầu khung khóa của ta gần nhất (elapsedRealtime), -1 nếu chưa có. */
    private long ownVfuAt = -1;
    /** Thời điểm yêu cầu SDK đã xử lý gần nhất, để mỗi yêu cầu chỉ đếm một lần. */
    private long lastSdkVfuSeen = -1;
    /** Số yêu cầu SDK đã đếm tại lần yêu cầu khung khóa trước (đo yêu cầu trùng). */
    private int vfuAtLastRequest;
    /** Thời điểm gần nhất có đổi mạng hoặc đăng ký lại SIP; -1 nếu chưa có. Đổi mức chờ mạng ổn (xem networkSettled). */
    private long netDisturbedAt = -1;
    /** Đã đăng ký SIP thành công (false khi đang đăng ký lại hoặc thất bại). */
    private boolean sipRegistered = true;
    /** Xin khung khóa ngay sau khi luồng khởi động (kể cả sau đổi mức, mỗi lần một lượt). */
    private final VideoRecovery.StartupKeyframe startupKeyframe = new VideoRecovery.StartupKeyframe();
    /** Thời điểm (ms, elapsedRealtime) luồng về StreamsRunning gần nhất; -1 nếu chưa có. */
    private long streamsAt = -1;

    /** Đã có Core và Call còn sống: mới được gọi API native của Linphone (tránh dùng sau khi giải phóng). */
    private boolean nativeLive() {
        return !closed && core != null && active != null;
    }

    /** Đặt tỉ lệ khung xem trước chỉ khi Core đã tạo xong và camera đang bật (tránh gọi Log native quá sớm). */
    boolean previewAspectReady() {
        return nativeLive() && cameraOn();
    }

    /** Gửi yêu cầu khung khóa (INFO picture_fast_update khi không có AVPF) và ghi log để đối chiếu. */
    private boolean requestKeyframe(String kind, int n, float rxFps, float lossVideo) {
        if (!nativeLive()) return false;
        if (dialogGate.defer("vfu", () -> requestKeyframe(kind, n, rxFps, lossVideo))) {
            Log.i("CallGiaDinh", "APP_CALL name=vfu phase=deferred reason=gate kind=" + kind);
            return false;
        }
        // SIP INFO FIR do ứng dụng yêu cầu đi qua đây: hoãn khi bên kia đang đứt. SDK cũng tự gửi INFO FIR (đo v9-xia-full.log,
        // VFU_TX không kèm VIDEO_KEYFRAME nào của ứng dụng); phần do SDK gửi không đi qua cổng này (vòng 11, chưa xử lý).
        if (peerGate.defer("vfu", () -> requestKeyframe(kind, n, rxFps, lossVideo),
                SystemClock.elapsedRealtime())) {
            Log.i("CallGiaDinh", "VIDEO_KEYFRAME action=deferred reason=peer kind=" + kind);
            return false;
        }
        // Tối đa một FIR/INFO mỗi giây cho cả ba đường (startup, stall, freeze) và cả lượt của SDK.
        long now = SystemClock.elapsedRealtime();
        if (!VideoRecovery.vfuAllowed(sinceLastVfuMs(now))) {
            Log.i("CallGiaDinh", "VIDEO_KEYFRAME action=throttled kind=" + kind + " call=" + (wakeId == null ? "-" : wakeId));
            return false;
        }
        // sdkVfuSince: số yêu cầu khung khóa mà SDK tự gửi từ lần yêu cầu trước (đo trùng lặp; log SDK có thể trễ).
        int vfuNow = SdkVideoLog.vfuSent();
        int sdkVfuSince = Math.max(0, vfuNow - vfuAtLastRequest);
        Log.i("CallGiaDinh", "VIDEO_KEYFRAME kind=" + kind + " call=" + (wakeId == null ? "-" : wakeId)
                + " n=" + n + " rxFps=" + rxFps + " lossVideo=" + lossVideo + " sdkVfuSince=" + sdkVfuSince);
        try {
            active.sendVfuRequest();
        } catch (RuntimeException e) {
            Log.w("CallGiaDinh", "VIDEO_KEYFRAME action=failed " + e.getClass().getSimpleName());
        }
        vfuAtLastRequest = SdkVideoLog.vfuSent();
        ownVfuAt = SystemClock.elapsedRealtime();
        return true;
    }

    /**
     * Xin khung khóa và ghi nhận vào bộ đếm khung khóa hỏng. Chỉ đếm lần xin của hình đứng thật: không tính khoảng
     * khởi động lại do đổi mức, và không tính trong 30 giây đầu của luồng video đầu tiên. Đủ ngưỡng thì hạ trần nhận
     * (cưỡng bức, tối đa 5 phút) và báo bên kia ngay.
     */
    private void noteKeyframeRequest(String kind, int n, float rxFps, float lossVideo, long now, boolean restartGrace) {
        // SDK vừa tự xin trong 1,5 giây qua: bỏ lượt của ta để không chồng hai khung khóa; tính khoảng cách từ mốc đó.
        long sdk = sdkVfuAt();
        if ("startup".equals(kind) && sdk >= 0 && now - sdk <= SDK_YIELD_MS) {
            startupKeyframe.yieldTo(sdk);
            Log.i("CallGiaDinh", "VIDEO_KEYFRAME action=yield_to_sdk call=" + (wakeId == null ? "-" : wakeId));
            return;
        }
        if (!requestKeyframe(kind, n, rxFps, lossVideo)) return;
        if (countable(now, restartGrace)) countStorm(now);
    }

    /** Lần xin có được đếm vào bộ đếm khung khóa hỏng không (không trong khởi động lại, và sau luồng đầu). */
    private boolean countable(long now, boolean restartGrace) {
        return !restartGrace && firstStreamsAt >= 0 && now - firstStreamsAt >= STORM_SETTLE_MS;
    }

    /** Thời điểm SDK tự xin khung khóa gần nhất, bỏ qua yêu cầu của chính ta (trong 1,5 giây sau khi ta gửi); -1 nếu không. */
    private long sdkVfuAt() {
        long t = SdkVideoLog.lastVfuAt();
        if (t < 0) return -1;
        if (ownVfuAt >= 0 && Math.abs(t - ownVfuAt) < OWN_VFU_IGNORE_MS) return -1;
        return t;
    }

    /** Ghi một lần hình đứng vào bộ đếm; đủ ngưỡng thì hạ trần nhận và báo bên kia. */
    private void countStorm(long now) {
        VideoQuality.Level before = recvCap.level();
        VideoQuality.Level forced = storm.onRequest(now, before);
        if (forced == null) return;
        VideoQuality.Level after = recvCap.setCeiling(forced, now + VideoRecovery.KeyframeStorm.HOLD_MS);
        boolean unmetered = networkUnmetered();
        Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId) + " side=recv"
                + " old=" + before + " new=" + after + " reason=khung khóa hỏng lặp"
                + " holdMs=" + VideoRecovery.KeyframeStorm.HOLD_MS);
        sendCap(after, unmetered, now);
    }
    /** Ms kể từ lần xin khung khóa gần nhất (của ta hoặc của SDK), -1 nếu chưa có lần nào. */
    private long sinceLastVfuMs(long now) {
        long own = ownVfuAt >= 0 ? now - ownVfuAt : -1L;
        long sdk = SdkVideoLog.lastVfuAt();
        long sdkGap = sdk >= 0 ? now - sdk : -1L;
        if (own < 0) return sdkGap;
        if (sdkGap < 0) return own;
        return Math.min(own, sdkGap);
    }

    /** Hạ trần nhận một bậc vì hình đứng (giữ 60 giây, rồi tăng lại từng bậc theo ReceiveCap). */
    private void lowerForFreeze(long now) {
        VideoQuality.Level before = recvCap.level();
        VideoQuality.Level forced = VideoQuality.lower(before);
        if (forced == null) return;
        VideoQuality.Level after = recvCap.setCeiling(forced, now + VideoRecovery.FreezeWatch.HOLD_MS);
        boolean unmetered = networkUnmetered();
        Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId) + " side=recv"
                + " old=" + before + " new=" + after + " reason=hinh dung holdMs=" + VideoRecovery.FreezeWatch.HOLD_MS);
        sendCap(after, unmetered, now);
    }

    private final Runnable reoffer = this::onReoffer;

    /** Mời lại video sau khi bên kia thoáng inactive, nếu người dùng vẫn muốn camera. */
    private void onReoffer() {
        if (!talking || ending || completed || active == null) return;
        if (!VideoRecovery.shouldReoffer(wantCamera, videoNegotiated(), reoffers)) return;
        reoffers++;
        Log.i("CallGiaDinh", "VIDEO_REOFFER call=" + (wakeId == null ? "-" : wakeId) + " n=" + reoffers);
        applyVideo(true);
    }

    /** Bên kia thoáng inactive: lên lịch mời lại video nếu người dùng vẫn muốn camera. */
    private void scheduleReoffer() {
        if (!VideoRecovery.shouldReoffer(wantCamera, false, reoffers)) return;
        handler.removeCallbacks(reoffer);
        handler.postDelayed(reoffer, VideoRecovery.REOFFER_AFTER_MS);
    }

    /**
     * Mình đang gửi hình: người dùng muốn gửi (wantCamera), luồng đã đàm phán và hướng cục bộ hiện tại có gửi.
     * Không đọc Call.isCameraEnabled(): cờ đó mặc định bật ngay khi có luồng video.
     */
    boolean cameraOn() {
        if (!talking || ending || active == null) return false;
        // Trong lúc đổi mức, nhãn camera theo ý người dùng để không nháy.
        return levelChange.active() ? wantCamera : VideoPlan.sending(wantCamera, videoNegotiated(), localSends());
    }

    private MediaDirection localDirection() {
        CallParams current = active == null ? null : active.getCurrentParams();
        MediaDirection direction = current == null ? null : current.getVideoDirection();
        return direction == null ? MediaDirection.Inactive : direction;
    }

    private boolean localSends() {
        MediaDirection d = localDirection();
        return d == MediaDirection.SendRecv || d == MediaDirection.SendOnly;
    }

    private boolean localReceives() {
        MediaDirection d = localDirection();
        return d == MediaDirection.SendRecv || d == MediaDirection.RecvOnly;
    }

    /**
     * Một nguồn sự thật cho camera: wantCamera quyết định cờ capture của Core (camera chỉ được tạo khi
     * người dùng đã bấm) và cờ camera của cuộc gọi khi luồng đã có. Gọi trước và sau mỗi re-INVITE.
     */
    private void syncCamera() {
        if (talking) audioRoute.setVideo(videoActive());
        if (core != null) core.setVideoCaptureEnabled(wantCamera);
        if (active != null && videoNegotiated()) { appBefore("camera"); active.setCameraEnabled(wantCamera && !autoCameraPaused()); appAfter("camera", 0); }
    }

    /**
     * Kích thước hình bên kia đang gửi tới máy này {rộng, cao} (đã theo chiều hiển thị), hoặc null nếu chưa có.
     * Dùng cho tỉ lệ khung PiP.
     */
    int[] remoteVideoSize() {
        if (!nativeLive() || !videoNegotiated()) return null;
        CallParams current = active.getCurrentParams();
        org.linphone.core.VideoDefinition d = current == null ? null : current.getReceivedVideoDefinition();
        if (d == null || d.getWidth() <= 0 || d.getHeight() <= 0) return null;
        return new int[]{d.getWidth(), d.getHeight()};
    }

    /**
     * Kích thước hình mình đang gửi {rộng, cao} (đã theo chiều hiển thị), {0, 0} nếu chưa gửi. Dùng cho khung xem
     * trước: SDK không luôn gọi setAspectRatio nên app tự đặt tỉ lệ theo số này.
     */
    int[] sentVideoSize() {
        CallParams current = nativeLive() ? active.getCurrentParams() : null;
        org.linphone.core.VideoDefinition d = current == null ? null : current.getSentVideoDefinition();
        if (d == null) return new int[]{0, 0};
        return new int[]{d.getWidth(), d.getHeight()};
    }

    /** Kích thước theo mức chất lượng hiện tại {rộng, cao}; dùng khi chưa có số đo đang gửi. */
    int[] levelSize() {
        return new int[]{qualityLevel.width, qualityLevel.height};
    }

    /** Đang nhận hình của bên kia. */
    boolean remoteVideo() {
        if (!talking || ending || active == null) return false;
        // Ân hạn xét trước điều kiện đàm phán: khi bên kia gỡ m=video thì hình vẫn hiện thêm 2 giây.
        trackRemoteVideo();
        return remoteGrace.showing(SystemClock.elapsedRealtime(), remoteSendsVideo());
    }

    /** Có hình theo bất kỳ chiều nào. */
    boolean videoActive() {
        return cameraOn() || remoteVideo();
    }

    /** Đang thương lượng video: nút camera nên khóa tạm. */
    boolean videoBusy() {
        return pendingVideo || videoUpdating || (active != null && active.getState() == Call.State.Updating);
    }

    /** Chỉ bật camera khi đang đàm thoại, không giữ máy và máy có camera. */
    boolean canToggleCamera() {
        return talking && !ending && !completed && !held && active != null && !cameraDevices().isEmpty();
    }

    /** Bật/tắt gửi hình. Activity xin quyền CAMERA trước; hàm vẫn kiểm tra lại quyền. */
    void setCamera(boolean on) {
        if (!talking || ending || completed || active == null) return;
        if (on) {
            if (!canToggleCamera()) return;
            if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                showTransient("Cần cấp quyền camera để bật hình.");
                return;
            }
        }
        wantCamera = on;
        // Người dùng tự bật/tắt thì bỏ trạng thái tự tắt (do 4G/5G hoặc do nghẽn).
        meteredPaused = false;
        linkRelief.userToggled();
        // Tắt thì dừng camera ngay, không chờ re-INVITE xong; đổi mức đang chạy thì hủy trước.
        // Bật/tắt hình cục bộ ngay (không cần re-INVITE), kể cả khi đang kẹt Updating.
        if (!on) abortLevelChangeForCameraOff();
        syncCamera();
        // Vòng 20: bấm bật/tắt camera khi cổng đóng thì xếp hàng (chờ REGISTERED mới), không làm mất thao tác.
        if (dialogGate.deferUser("camera", () -> applyCameraByUser(on))) {
            Log.i("CallGiaDinh", "APP_CALL name=camera phase=deferred reason=gate call=" + (wakeId == null ? "-" : wakeId));
        } else {
            applyCameraByUser(on);
        }
        owner.onSessionChanged();
    }

    boolean canSwitchCamera() {
        return talking && !ending && !completed && active != null && cameraDevices().size() >= 2;
    }

    /** Đổi camera trước/sau theo thứ tự danh sách của Linphone; máy có hai camera trở lên mới đổi được. */
    void switchCamera() {
        if (!canSwitchCamera()) return;
        List<String> cameras = cameraDevices();
        int index = cameras.indexOf(core.getVideoDevice());
        String next = cameras.get((index + 1) % cameras.size());
        if (core.setVideoDevice(next) != 0) showTransient("Không đổi được camera.");
        owner.onSessionChanged();
    }

    /** Gắn cửa sổ hiển thị. Preview chỉ nối vào Core khi đang gửi hình. */
    void attachVideo(TextureView remote, TextureView preview) {
        remoteView = remote;
        previewView = preview;
        if (core == null) return;
        core.setNativeVideoWindowId(remote);
        if (active != null) { appBefore("video_window"); active.setNativeVideoWindowId(remote); appAfter("video_window", 0); }
        if (cameraOn()) bindPreview(true);
    }

    /** Gỡ cửa sổ hiển thị, chỉ khi đúng view đang gắn; không giữ tham chiếu sau khi gỡ. */
    void detachVideo(TextureView remote, TextureView preview) {
        if (remote != null && remote == remoteView) {
            remoteView = null;
            if (core != null) core.setNativeVideoWindowId(null);
            if (active != null) active.setNativeVideoWindowId(null);
        }
        if (preview != null && preview == previewView) {
            previewView = null;
            bindPreview(false);
        }
    }

    private void bindPreview(boolean on) {
        if (core != null) { appBefore("preview"); core.setNativePreviewWindowId(on ? previewView : null); appAfter("preview", 0); }
    }

    /** Video đã đàm phán: luồng hình đang chạy theo params hiện tại. */
    private boolean videoNegotiated() {
        if (active == null) return false;
        CallParams current = active.getCurrentParams();
        return current != null && current.isVideoEnabled();
    }

    /**
     * Đọc phần video của bên kia thành ảnh chụp, MỘT lần. CallParams của getRemoteParams() bị Linphone giải phóng
     * ở lần gọi kế tiếp, nên không được giữ đối tượng này qua bất kỳ lệnh gọi Linphone nào khác.
     */
    static RemoteVideo remoteVideoOf(Call call) {
        if (call == null) return RemoteVideo.NONE;
        CallParams params = call.getRemoteParams();
        if (params == null) return RemoteVideo.NONE;
        boolean enabled = params.isVideoEnabled();
        MediaDirection direction = params.getVideoDirection();
        return RemoteVideo.of(true, enabled, direction == null ? null : direction.name());
    }

    /** Đọc một header SIP của INVITE bên kia ngay tại chỗ; null nếu không có. */
    private static String remoteHeader(Call call, String name) {
        CallParams params = call == null ? null : call.getRemoteParams();
        return params == null ? null : params.getCustomHeader(name);
    }

    /** Camera thật của máy, bỏ nguồn ảnh tĩnh của Linphone. */
    private List<String> cameraDevices() {
        List<String> cameras = new ArrayList<>();
        if (core == null) return cameras;
        String[] devices = core.getVideoDevicesList();
        if (devices == null) return cameras;
        for (String device : devices) {
            if (device != null && !device.isEmpty() && !device.startsWith("StaticImage")) cameras.add(device);
        }
        return cameras;
    }

    /**
     * Điền CallParams theo hướng: MỘT chỗ quyết định video/camera/hướng cho mọi re-INVITE.
     * Gọi với send=false và receiving=true thì chỉ nhận hình, camera không mở.
     */
    private void fillVideoParams(CallParams params, boolean send, boolean receiving) {
        VideoPlan.Mode mode = VideoPlan.mode(send, receiving);
        boolean video = VideoPlan.hasVideo(mode);
        params.setVideoEnabled(video);
        params.setCameraEnabled(video && send && !autoCameraPaused());
        params.setVideoDirection(direction(mode));
    }

    private static MediaDirection direction(VideoPlan.Mode mode) {
        switch (mode) {
            case SEND_RECV: return MediaDirection.SendRecv;
            case SEND_ONLY: return MediaDirection.SendOnly;
            case RECV_ONLY: return MediaDirection.RecvOnly;
            default: return MediaDirection.Inactive;
        }
    }

    /** Áp dụng trạng thái camera mong muốn bằng một re-INVITE duy nhất; chỉ khi cuộc gọi đã ổn định. */
    /** Lệnh bật/tắt hình mới (người dùng, sau đổi mạng, sau khi cuộc gọi về StreamsRunning): đặt lại bộ đếm thử lại. */
    private void applyVideo(boolean send) {
        handler.removeCallbacks(applyRetry);
        updateRetry.reset();
        applyVideoAttempt(send);
    }

    /** Lần thử áp dụng hình. Bị SDK từ chối ngay thì thử lại sau {@link UpdateRetry#DELAY_MS}, tối đa đủ lượt. */
    private void applyVideoAttempt(boolean send) {
        if (active == null || !talking || ending || completed) return;
        if (held || videoUpdating || active.getState() != Call.State.StreamsRunning) {
            // Đang giữ máy, đang thương lượng hoặc đã có re-INVITE đang chờ: bấm lặp chỉ ghi nhận, áp dụng sau.
            pendingVideo = true;
            return;
        }
        boolean receiving = remoteVideoOf(active).sends();
        VideoPlan.Mode desired = VideoPlan.mode(send, receiving);
        VideoPlan.Mode current = VideoPlan.current(videoNegotiated(), localSends(), localReceives());
        pendingVideo = false;
        if (!VideoPlan.needsUpdate(desired, current)) {
            // Không cần re-INVITE nhưng preview có thể đã bị dừng bởi một bước lỗi trước đó: khôi phục theo hướng hiện tại.
            syncCamera();
            bindPreview(send && wantCamera && localSends());
            return;
        }
        long nowCalm = SystemClock.elapsedRealtime();
        if (!VideoRecovery.linkCalm(nowCalm, lastSevereAt, lastRegFailAt) || peerGate.hold(nowCalm)) {
            // Bên kia có thể đang đứt (PeerGate): re-INVITE cũng chờ, thử lại sau CALM_RETRY_MS (bị chặn bởi hạn hoãn).
            // Mạng đang nghẽn hoặc vừa đăng ký lại hỏng: re-INVITE lúc này dễ treo ở Updating. Giữ lệnh, thử lại sau.
            Log.i("CallGiaDinh", "VIDEO_UPDATE action=hold_link call=" + (wakeId == null ? "-" : wakeId) + " send=" + send);
            pendingVideo = true;
            retrySend = send;
            handler.removeCallbacks(applyRetry);
            handler.postDelayed(applyRetry, VideoRecovery.CALM_RETRY_MS);
            return;
        }
        boolean unmetered = networkUnmetered();
        // Bắt đầu gửi hình: chọn mức = min(khả năng gửi, trần bên kia) và đặt cấu hình Core TRƯỚC re-INVITE.
        if (send && !localSends()) prepareSendLevel(unmetered);
        else if (send) applyCoreLevel(qualityLevel, unmetered);
        CallParams params = core.createCallParams(active);
        if (params == null) return;
        boolean enabling = VideoPlan.hasVideo(desired) && !videoNegotiated();
        fillVideoParams(params, send, receiving);
        // Camera theo ý người dùng được đặt trước re-INVITE, để luồng mới không mở camera ngoài ý muốn.
        syncCamera();
        bindPreview(send);
        trace("VIDEO_UPDATE_SENT");
        logVideo("update_sent");
        int rc = cameraByUser ? appUpdateUser("video", params) : appUpdate("video", params);
        if (rc != 0) {
            // SDK từ chối ngay (thường do re-INVITE 491 còn chờ thử lại). Không im lặng bỏ lệnh: thử lại ngắn, rồi để
            // pendingVideo áp dụng ở lần StreamsRunning kế tiếp. Ý muốn camera (wantCamera) được giữ.
            boolean retry = updateRetry.onRejected();
            Log.w("CallGiaDinh", "VIDEO_UPDATE_REJECTED call=" + (wakeId == null ? "-" : wakeId) + " rc=" + rc
                    + " send=" + send + " n=" + updateRetry.rejects() + " retry=" + retry);
            bindPreview(false);
            pendingVideo = true;
            if (retry) {
                retrySend = send;
                handler.postDelayed(applyRetry, UpdateRetry.DELAY_MS);
            } else {
                showTransient("Chưa đổi được video. Sẽ thử lại khi cuộc gọi ổn định.");
            }
            return;
        }
        updateRetry.onAccepted();
        videoUpdating = true;
        videoRequested = enabling && send;
        owner.onSessionChanged();
    }

    /** Ghi trạng thái video để chẩn đoán trên máy thật: hướng hai bên, ý muốn, camera, codec, khung hình/giây. */
    private void logVideo(String why) {
        if (active == null) return;
        CallParams current = active.getCurrentParams();
        String codec = current == null || current.getUsedVideoPayloadType() == null
                ? "-" : current.getUsedVideoPayloadType().getMimeType();
        float rx = current == null ? 0 : current.getReceivedFramerate();
        float tx = current == null ? 0 : current.getSentFramerate();
        RemoteVideo remote = remoteVideoOf(active);
        Log.i("CallGiaDinh", "VIDEO_STATE call=" + (wakeId == null ? "-" : wakeId) + " why=" + why
                + " local=" + localDirection() + " remote=" + (remote.present ? remote.direction : "-")
                + " want=" + wantCamera + " camera=" + cameraOn() + " negotiated=" + videoNegotiated()
                + " codec=" + codec + " rxFps=" + rx + " txFps=" + tx);
    }

    /**
     * Bên kia thêm hoặc đổi video (re-INVITE): hoãn tự trả lời, rồi chấp nhận với hướng không mở camera.
     * Cuộc thoại thuần để Linphone tự trả lời như trước.
     */
    private void onRemoteVideoOffer(Call call) {
        // Đọc offer một lần thành ảnh chụp; không giữ CallParams của bên kia qua các lệnh gọi Linphone sau đó.
        // Bên kia vừa gửi re-INVITE: không đổi mức của mình trong vài giây, để hai máy không đổi cùng lúc.
        renegotiatedAt = SystemClock.elapsedRealtime();
        RemoteVideo remote = remoteVideoOf(call);
        if (!talking || ending || completed || !remote.offersVideo()) return;
        if (call.deferUpdate() != 0) return;
        CallParams reply = core.createCallParams(call);
        if (reply == null) {
            call.acceptUpdate(null);
            return;
        }
        trackRemoteVideo();
        // Upload của mức phải đặt TRƯỚC khi luồng video khởi động (đến khi acceptUpdate). Đang chuẩn bị gửi thì
        // chọn mức mới, không thì áp mức hiện tại.
        boolean unmeteredNow = networkUnmetered();
        if (wantCamera && !localSends()) prepareSendLevel(unmeteredNow);
        else applyCoreLevel(qualityLevel, unmeteredNow);
        // Camera theo ý người dùng (wantCamera), không theo cờ của Linphone; bên kia thêm video không tự bật camera.
        fillVideoParams(reply, wantCamera, remote.sends());
        syncCamera();
        boolean accepted = call.acceptUpdate(reply) == 0;
        trace(accepted ? "VIDEO_OFFER_ACCEPTED" : "VIDEO_OFFER_FAILED");
        owner.onSessionChanged();
    }

    /**
     * Đề nghị lại re-INVITE để nhận hình khi chiều nhận đang tắt nhưng dữ liệu hình vẫn tới. Camera chỉ bật theo ý người
     * dùng (wantCamera quyết định chiều gửi); không đổi chiều gửi của máy kia do máy này tự quyết.
     */
    private void reofferReceive(int n, float downKbps) {
        if (core == null || active == null || !talking || ending || completed) return;
        Log.i("CallGiaDinh", "VIDEO_RX_REOFFER call=" + (wakeId == null ? "-" : wakeId) + " n=" + n
                + " reason=recv_off_data_flowing down=" + downKbps + " send=" + wantCamera);
        CallParams params = core.createCallParams(active);
        if (params == null) return;
        fillVideoParams(params, wantCamera, true);
        syncCamera();
        if (appUpdate("reoffer", params) != 0) {
            Log.w("CallGiaDinh", "VIDEO_RX_REOFFER action=rejected");
            return;
        }
        videoUpdating = true;
        videoRequested = false;
        owner.onSessionChanged();
    }

    /** Sau mỗi lần cuộc gọi về StreamsRunning: đồng bộ trạng thái video và xử lý việc đang chờ. */
    private void afterVideoUpdate() {
        if (!talking || ending || completed || active == null) return;
        // StreamsRunning trong lúc đổi mức là lúc luồng vừa khởi động lại: mở khung khóa và mốc grace NGAY, không đợi
        // kiểm chứng xong, để mốc 750 ms tính từ lúc luồng chạy lại (và FrozenGate/ReceiveReoffer bỏ qua khoảng này).
        long nowRestart = SystemClock.elapsedRealtime();
        if (levelChange.active()) {
            restartAt = nowRestart;
            streamsAt = nowRestart;
            startupKeyframe.reset(VideoRecovery.StartupKeyframe.SELF_RESTART_DELAY_MS);
            frozenGate.reset();
            selfRestart = false;
            levelRestartMarked = true;
        }
        // Cách một bước: kiểm chứng ngay tại StreamsRunning (nhịp oneStepPoll vẫn chạy).
        if (levelChange.stage() == VideoQuality.LevelChange.Stage.ONESTEP) checkOneStep(nowRestart);
        if (levelChange.active()) {
            // Đang đổi mức: StreamsRunning chỉ là thành công khi hướng gửi đúng bước. Bị từ chối (491, 488) thì Linphone
            // quay về StreamsRunning với hướng cũ, khi đó phải coi là lỗi.
            boolean ok = levelChange.stage() == VideoQuality.LevelChange.Stage.RECV_ONLY
                    ? !localSends() : (localSends() || !wantCamera);
            VideoQuality.LevelChange.Action next = levelChange.onStreamsRunning(SystemClock.elapsedRealtime(), ok);
            if (next == VideoQuality.LevelChange.Action.APPLY_AND_SEND) {
                // Re-INVITE đầu đã xong: chờ một khoảng rồi mới gửi lệnh thứ hai, để hai lệnh không chồng nhau.
                handler.removeCallbacks(levelStepGap);
                handler.postDelayed(levelStepGap, VideoRecovery.LEVEL_STEP_GAP_MS);
            } else {
                driveLevelChange(next, networkUnmetered());
            }
            if (levelChange.active() || levelRetryPending) return;
        }
        trackRemoteVideo();
        startQualityLoop();
        videoUpdating = false;
        // Đã về StreamsRunning: mốc ổn định cho việc đổi mức kế tiếp.
        renegotiatedAt = SystemClock.elapsedRealtime();
        boolean negotiated = videoNegotiated();
        if (firstStreamsAt < 0 && negotiated) firstStreamsAt = SystemClock.elapsedRealtime();
        if (negotiated) reoffers = 0;
        if (!negotiated) {
            if (videoRequested) {
                // Yêu cầu bật thất bại (không đàm phán được m=video): không còn muốn gửi, chỉ kết luận đã hạ về thoại.
                showTransient(MSG_NO_VIDEO);
                wantCamera = false;
            } else if (videoSeen) {
                // Video vừa mất: có thể chỉ là bước trung gian của đổi mức (hai bên cùng recvonly thành inactive).
                // Không đổi ý muốn của người dùng; mời lại video sau vài giây, tối đa MAX_REOFFERS lần.
                scheduleReoffer();
            }
            // Còn lại: ý muốn đang chờ re-INVITE chưa gửi, giữ nguyên để applyVideo xử lý.
        } else if (videoRequested && !remoteVideoOf(active).sends()) {
            // Video vẫn đàm phán được nhưng bên kia không gửi hình về: không khẳng định gì về việc họ có xem hình hay không.
            showTransient(MSG_NO_REMOTE_VIDEO);
        }
        videoSeen = negotiated;
        videoRequested = false;
        // Luồng vừa về StreamsRunning (lần đầu hoặc sau đổi mức): mở lượt xin khung khóa mới.
        // Khi đổi mức, mốc khung khóa đã mở ở StreamsRunning của lần khởi động lại (xem đầu afterVideoUpdate).
        if (!levelRestartMarked) {
            streamsAt = SystemClock.elapsedRealtime();
            startupKeyframe.reset(selfRestart ? VideoRecovery.StartupKeyframe.SELF_RESTART_DELAY_MS
                    : VideoRecovery.StartupKeyframe.DELAY_MS);
        }
        levelRestartMarked = false;
        selfRestart = false;
        frozenGate.reset();
        // Mỗi lần về StreamsRunning, camera khớp đúng ý người dùng (không mở camera ngoài ý muốn).
        syncCamera();
        logVideo("streams_running");
        if (negotiated) handler.postDelayed(() -> logVideo("after_3s"), 3_000);
        if (pendingVideo) {
            pendingVideo = false;
            applyVideo(wantCamera);
        }
        // Cuộc gọi có hình thì tai nghe ngắt sẽ về loa ngoài thay vì loa trong.
        audioRoute.setVideo(videoActive());
        if (videoActive() && !videoRouteDone) {
            // Lần đầu có hình: không có tai nghe thì ra loa ngoài một lần; người dùng đổi sau đó thì tôn trọng.
            videoRouteDone = true;
            if (!userRouted && !audioRoute.privateOutputConnected() && !audioRoute.speaker()) {
                audioRoute.toggleSpeaker();
            }
        }
        owner.onSessionChanged();
    }

    /** Thông báo ngắn trên màn hình, sau đó trở về trạng thái đàm thoại. */
    private void showTransient(String text) {
        show(text);
        handler.postDelayed(() -> {
            if (talking && !completed && !ending && text.equals(status)) {
                show(held ? "Đang giữ máy" : "Đang đàm thoại");
            }
        }, MSG_SHORT_MS);
    }

    /**
     * Tắt hình: không còn yêu cầu nào đang chờ, gỡ cửa sổ khỏi Core. Trạng thái điều chỉnh chất lượng
     * (trần bên kia, bộ đếm nhận, máy đổi mức) cũng được dọn ở đây, để lần bật camera sau bắt đầu sạch.
     */
    private void videoStop() {
        wantCamera = false;
        meteredPaused = false;
        linkRelief.reset();
        lastSevereAt = -1;
        pendingVideo = false;
        videoRequested = false;
        videoUpdating = false;
        videoSeen = false;
        cancelLevelChange();
        if (core != null) core.setVideoCaptureEnabled(false);
        if (core != null) {
            core.setNativePreviewWindowId(null);
            core.setNativeVideoWindowId(null);
        }
    }

    /**
     * Gọi ở mỗi StreamsRunning, kể cả khi chỉ có thoại: bật vòng báo trần cho bên kia. Trần nhận ban đầu
     * CAO nếu Wi-Fi không tính phí, VỪA nếu di động. Vòng chạy đến hết cuộc gọi.
     */
    private void startQualityLoop() {
        if (qualityTicking) return;
        qualityTicking = true;
        highAllowed = supportsHigh();
        recvCap.reset(networkUnmetered());
        handler.post(this::tuneVideo);
    }

    /**
     * Mỗi 3 giây: (1) chiều nhận: tự tính trần của máy này và báo cho bên kia khi đổi, khi mạng đổi, hoặc theo
     * nhịp (15 giây khi có hình, 60 giây khi chỉ có thoại); (2) chiều gửi khi máy đang gửi hình: tính mức theo
     * trần bên kia, mạng của mình và fps guard, rồi đổi mức qua {@link VideoQuality.LevelChange}.
     */
    /**
     * Giám sát Updating/SIP kẹt sau đổi mạng (xem CallWatch). Kẹt Updating CHỈ được ghi log: đo máy thật cho thấy cuộc gọi
     * kẹt vẫn có tiếng và hình, và đặt lại lớp SIP không gỡ được. Mất tiếng do NetOutage xử lý, không ở đây.
     */
    private void watchLink(long now) {
        if (active == null || completed || ending || lostConnection || !talking) return;
        Call.State st = active.getState();
        boolean paused = st == Call.State.Paused || st == Call.State.PausedByRemote || st == Call.State.Pausing;
        boolean settled = st == Call.State.StreamsRunning || paused || held;
        linkWatch.onState(now, settled);
        String id = wakeId == null ? "-" : wakeId;
        if (!settled && (lastWatchLogAt < 0 || now - lastWatchLogAt >= 10_000)) {
            lastWatchLogAt = now;
            Log.w("CallGiaDinh", "CALL_WAIT call=" + id + " state=" + st.name() + " stuckMs=" + linkWatch.stuckMs(now)
                    + " reg=" + sipRegistered + " regOkAgoMs=" + (regOkAt < 0 ? -1 : now - regOkAt)
                    + " audioPkts=" + (audioStatsNow() == null ? -1 : audioStatsNow().getRtpPacketRecv()));
        }
    }

    /** Số liệu thống kê âm thanh hiện tại của cuộc gọi (null nếu chưa có). Dùng cho nhật ký. */
    private CallStats audioStatsNow() {
        return active == null ? null : active.getAudioStats();
    }

    private void tuneVideo() {
        if (!talking || ending || completed || active == null) {
            qualityTicking = false;
            return;
        }
        handler.postDelayed(this::tuneVideo, 3_000);
        watchLink(SystemClock.elapsedRealtime());
        if (active.getState() != Call.State.StreamsRunning) return;
        long now = SystemClock.elapsedRealtime();
        trackRemoteVideo();
        if (held) {
            if (levelChange.active()) {
                cancelLevelChange();
                pendingVideo = true;
            }
            return;
        }
        boolean unmetered = networkUnmetered();
        boolean netChanged = lastUnmetered != null && lastUnmetered != unmetered;
        if (netChanged) netDisturbedAt = now;
        lastUnmetered = unmetered;
        // Đang đổi mức hoặc vừa khởi động lại do đổi mức: khoảng này không phải đứng hình, không phải mất gói do mạng.
        boolean restartGrace = levelChange.active()
                || (restartAt >= 0 && now - restartAt < VideoRecovery.RESTART_GRACE_MS);
        CallStats audio = active.getAudioStats();
        CallStats video = videoNegotiated() ? active.getVideoStats() : null;
        boolean withVideo = videoNegotiated();
        boolean receivingVideo = withVideo && remoteSendsVideo();
        // Nghẽn nặng: ghi mốc (chặn re-INVITE mới) và tự tắt camera tạm nếu kéo dài, không cần re-INVITE.
        float lossChainNow = video == null ? -1f : video.getReceiverLossRate();
        float lossAudioNow = audio == null ? -1f : audio.getSenderLossRate();
        // Mất gói chiều nhận chỉ tính khi thật sự nhận hình (bitrate nhận đủ), xem VideoRecovery.receivedLoss.
        float lossMineNow = video == null ? -1f
                : VideoRecovery.receivedLoss(video.getSenderLossRate(), video.getDownloadBandwidth());
        // Số đo RTCP bao trùm lúc đổi mạng là nhiễu (đo: lossChain=41 đúng lúc REGISTERED): không tính vào nghẽn.
        boolean rtcpNoise = VideoRecovery.rtcpNoisy(now, rtcpSwitchAt, rtcpRegAt);
        if (rtcpNoise) linkRelief.quiet();
        float reliefChain = rtcpNoise ? -1f : lossChainNow;
        float reliefAudio = rtcpNoise ? -1f : lossAudioNow;
        float reliefMine = rtcpNoise ? -1f : lossMineNow;
        if (VideoRecovery.severeLoss(reliefChain, reliefAudio, reliefMine)) lastSevereAt = now;
        VideoRecovery.LinkRelief.Action relief = linkRelief.update(now, active != null && withVideo, wantCamera,
                reliefChain, reliefAudio, reliefMine);
        if (relief == VideoRecovery.LinkRelief.Action.PAUSE) {
            syncCamera();
            Log.w("CallGiaDinh", "VIDEO_RELIEF action=pause call=" + (wakeId == null ? "-" : wakeId)
                    + " lossChain=" + lossChainNow + " lossAudio=" + lossAudioNow + " lossMine=" + lossMineNow);
            showTransient("Mạng yếu: tạm tắt hình để giữ tiếng.");
        } else if (relief == VideoRecovery.LinkRelief.Action.RESUME) {
            syncCamera();
            Log.i("CallGiaDinh", "VIDEO_RELIEF action=resume call=" + (wakeId == null ? "-" : wakeId));
            resumeSendIfNeeded();
        }

        // Đã hạ về trần 4G/5G (LOW) xong: bật lại hình theo ý người dùng, không cần re-INVITE thêm.
        if (meteredPaused && !levelChange.active() && !videoUpdating && sipRegistered
                && active.getState() == Call.State.StreamsRunning
                && VideoRecovery.meteredResumeAllowed(qualityLevel, VideoQuality.effectiveCap(false, highAllowed, null),
                        now, regOkAt)) {
            meteredPaused = false;
            syncCamera();
            Log.i("CallGiaDinh", "VIDEO_RELIEF action=resume reason=metered_cap level=" + qualityLevel
                    + " call=" + (wakeId == null ? "-" : wakeId));
            resumeSendIfNeeded();
        }

        if (audio != null) {
            // Chiều nhận: RTCP do máy này gửi phản ánh chất lượng luồng đến nó. Khi đang nhận hình thì lấy mức xấu
            // hơn giữa âm thanh và hình.
            float lossAudio = audio.getSenderLossRate();
            // Hình đang đứng hoặc vừa hồi: không tính mất gói/jitter hình vào trần (xem VideoRecovery.FrozenGate).
            CallParams capParams = active.getCurrentParams();
            float rxNowFps = capParams == null ? -1f : capParams.getReceivedFramerate();
            // Khoảng khởi động lại do đổi mức: không coi là đứng hình, bỏ qua mất gói (không phải mạng).
            boolean ignoreVideo = restartGrace || frozenGate.ignoreLoss(now, restartGrace ? -1f : rxNowFps,
                    startupKeyframe.recent(now));
            // Trần nhận: mất gói hình chỉ tính khi thật sự nhận hình, không hạ trần vì vài gói lẻ (xem receivedLoss).
            float lossVideo = video == null || ignoreVideo ? 0f
                    : VideoRecovery.receivedLoss(video.getSenderLossRate(), video.getDownloadBandwidth());
            float jitterAudio = audio.getSenderInterarrivalJitter() * 1000f;
            float jitterVideo = video == null || ignoreVideo ? 0f : video.getSenderInterarrivalJitter() * 1000f;
            float loss = VideoQuality.signalLoss(lossAudio, lossVideo, receivingVideo);
            float jitter = VideoQuality.signalLoss(jitterAudio, jitterVideo, receivingVideo);
            VideoQuality.Level before = recvCap.level();
            VideoQuality.Level recv = recvCap.update(now, VideoQuality.receiverCap(unmetered, loss, jitter), unmetered);
            if (recv != before) {
                Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId) + " side=recv"
                        + " old=" + before + " new=" + recv + " net=" + (unmetered ? "wifi" : "mobile")
                        + " lossAudio=" + lossAudio + " lossVideo=" + lossVideo + " jitter=" + jitter);
            }
            // Trần định kỳ 30 giây khi có hình (vòng 10, bớt tin trong hộp thoại); đổi trần/mạng vẫn gửi ngay.
            long interval = withVideo ? VideoQuality.CAP_PERIOD_VIDEO_MS : 60_000;
            if (recv != before || netChanged || capSentAt < 0 || now - capSentAt >= interval) {
                sendCap(recv, unmetered, now);
            }
        }

        if (videoStateLogAt < 0 || now - videoStateLogAt >= 15_000) {
            videoStateLogAt = now;
            logVideoState(audio, video, unmetered);
        }
        // Chỉ số mạng hình mỗi 5 giây khi có hình, hai chiều (không ghi địa chỉ hay tài khoản).
        // Mức Message của SDK chỉ bật trong cuộc gọi có hình; trả lại khi cuộc gọi kết thúc (release).
        if (videoActive() && !sdkLogHeld) {
            sdkLogHeld = true;
            SdkVideoLog.hold();
        }
        if (withVideo && video != null && (videoNetLogAt < 0 || now - videoNetLogAt >= 5_000)) {
            videoNetLogAt = now;
            logVideoNet(video);
        }

        // Phục hồi hình: bên kia đang gửi mà hình nhận đứng hoặc mất gói thì xin khung khóa (có giới hạn tần suất).
        // Bỏ qua lúc đang đổi mức, vì luồng đang khởi động lại.
        // Yêu cầu chỉ có tác dụng khi cuộc gọi ở StreamsRunning (SDK bỏ qua lúc đang đổi trạng thái), nên không tính
        // vào lượt khi chưa ở trạng thái đó.
        boolean running = active.getState() == Call.State.StreamsRunning;
        // Máy nhận tự phát hiện: chiều nhận đang tắt nhưng hình vẫn tới thì đề nghị nhận lại (tối đa 3 lần).
        float downNow = video == null ? -1f : video.getDownloadBandwidth();
        boolean busyNow = held || videoUpdating || levelChange.active() || restartGrace;
        if (receiveReoffer.update(now, downNow, localReceives(), busyNow)) {
            reofferReceive(receiveReoffer.sent(), downNow);
        }
        if (receivingVideo && !videoUpdating && !levelChange.active()) {
            CallParams rxParams = active.getCurrentParams();
            float rxFps = rxParams == null ? -1f : rxParams.getReceivedFramerate();
            float lossVideo = video == null ? -1f : video.getSenderLossRate();
            float downKbps = video == null ? -1f : video.getDownloadBandwidth();
            // Ngay sau khi luồng khởi động: không có khung khóa thì xin sớm, không chờ ổn định.
            if (startupKeyframe.update(now, streamsAt, running, true, rxFps, downKbps)) {
                noteKeyframeRequest("startup", startupKeyframe.sent(), rxFps, lossVideo, now, restartGrace);
            }
            boolean settled = now - renegotiatedAt >= VideoRecovery.SETTLE_UP_MS;
            // Bên kia tạm tắt hình (ảnh tĩnh): không xin khung khóa lặp lại và không hạ trần vì đứng hình.
            boolean stillNow = stillPeer.update(now, receivingVideo, rxFps, downKbps, lossVideo, lossChainNow);
            if (stillNow != stillLogged) {
                stillLogged = stillNow;
                Log.i("CallGiaDinh", "VIDEO_STILL action=" + (stillNow ? "on" : "off") + " call="
                        + (wakeId == null ? "-" : wakeId) + " rxFps=" + rxFps + " downKbps=" + downKbps);
            }
            if (keyframe.update(now, running && !stillNow, settled, rxFps, lossVideo)) {
                noteKeyframeRequest("stall", keyframe.sent(), rxFps, lossVideo, now, restartGrace);
            }
            // Hình đứng: xin khung khóa từ 1,5 giây, cách nhau tối thiểu 1 giây (kể cả lượt của SDK); đứng 3 giây hoặc lặp lại thì hạ trần nhận.
            boolean freezeActive = running && !restartGrace && !held && !stillNow;
            VideoRecovery.FreezeWatch.Result fr = freeze.update(now, freezeActive, rxFps, sinceLastVfuMs(now));
            if (fr.keyframe) requestKeyframe("freeze", freeze.keyframes(), rxFps, lossVideo);
            if (fr.lower) lowerForFreeze(now);
            // SDK tự xin khung khóa (decoder lỗi) lúc hình đứng: vẫn là một lần đứng, đếm vào bộ đếm (mỗi yêu cầu một lần).
            long sdkAt = sdkVfuAt();
            if (sdkAt >= 0 && sdkAt > lastSdkVfuSeen) {
                lastSdkVfuSeen = sdkAt;
                boolean frozen = rxFps >= 0 && rxFps < VideoRecovery.StartupKeyframe.ZERO_FPS;
                if (frozen && countable(now, restartGrace)) {
                    Log.i("CallGiaDinh", "VIDEO_KEYFRAME action=sdk_frozen call=" + (wakeId == null ? "-" : wakeId));
                    countStorm(now);
                }
            }
        } else {
            keyframe.update(now, false, false, -1f, -1f);
            freeze.update(now, false, -1f, -1L);
            stillPeer.update(now, false, -1f, -1f, -1f, -1f);
        }
        if (levelChange.active()) {
            // Đang đổi mức: chỉ xử lý quá hạn khi không có lịch thử lại đang chờ.
            if (!levelRetryPending && !levelQueued && levelChange.timedOut(now)) failLevelStep(unmetered);
            return;
        }
        CallParams current = active.getCurrentParams();
        if (current == null) return;
        float txFps = current.getSentFramerate();
        // Upload video đo được (kbps); -1 nếu chưa có số liệu. Không dùng txFps: khi bộ mã hóa chết nó giữ giá trị cũ.
        float upKbps = video == null ? -1f : video.getUploadBandwidth();
        boolean busy = videoUpdating || levelChange.active();
        // Lưới an toàn: upload gần 0 khi đang muốn gửi đủ lâu thì gắn lại preview/camera (có giới hạn số lần).
        // Camera đang bị tự tắt (nghẽn nặng hoặc 4G/5G) thì upload gần 0 là đương nhiên: không gắn lại (đo: VIDEO_REVIVE
        // chạy đúng lúc LinkRelief đang tắt hình).
        if (sendWatch.update(now, wantCamera, localSends(), busy || autoCameraPaused(), upKbps)) {
            Log.w("CallGiaDinh", "VIDEO_REVIVE call=" + (wakeId == null ? "-" : wakeId)
                    + " n=" + sendWatch.revives() + " upKbps=" + upKbps);
            syncCamera();
            bindPreview(true);
        }
        // Trần di động theo số đo thật, cập nhật trước khi xét đổi mức để trần có hiệu lực kể cả khi bộ chất lượng không đổi.
        VideoQuality.Level cap = mobileCapWatch.update(unmetered, upKbps);
        if (videoUpdating || !wantCamera || !localSends() || !withVideo) return;
        // Fps guard chỉ đánh giá sau khi luồng đã ổn định (guardFps trả -1 trong thời gian khởi động).
        float chainLoss = video == null ? -1f : video.getReceiverLossRate();
        float guardFps = VideoRecovery.guardFpsFor(txFps, now - renegotiatedAt,
                qualityLevel == VideoQuality.Level.HIGH, chainLoss);
        VideoQuality.Decision decision = quality.update(now, new VideoQuality.Sample(
                guardFps, unmetered, highAllowed, remoteCapFresh(now)));
        VideoQuality.Level target = VideoRecovery.targetLevel(decision.changed, decision.level, qualityLevel, cap, unmetered);
        if (target == qualityLevel) {
            if (decision.changed) quality.forceLevel(qualityLevel);
            return;
        }
        boolean up = target.ordinal() > qualityLevel.ordinal();
        // Mạng nghẽn nặng gần đây: không bắt đầu re-INVITE LÊN mức (sẽ treo ở Updating). Hạ mức chỉ cần đăng ký Ok ổn 3 giây.
        boolean downStep = !up;
        // Vòng 19: không BẮT ĐẦU đổi mức khi cổng hộp thoại chưa mở (sau đổi mạng, chờ re-INVITE sửa). Giữ mức cũ;
        // quyết định này được xét lại ở nhịp kế tiếp, nên repair vẫn là yêu cầu đầu tiên.
        if (!dialogGate.open()) {
            quality.forceLevel(qualityLevel);
            if (decision.changed) {
                Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId) + " side=send"
                        + " deferred=" + target + " reason=cong_hop_thoai");
            }
            return;
        }
        if (downStep ? !VideoRecovery.downgradeAllowed(now, sipRegistered, regOkAt)
                : !VideoRecovery.linkCalm(now, lastSevereAt, lastRegFailAt)) {
            quality.forceLevel(qualityLevel);
            if (decision.changed) {
                Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId) + " side=send"
                        + " deferred=" + target + " reason=mang nghen");
            }
            return;
        }
        // Chưa đủ thời gian ổn định sau re-INVITE (hoặc đến lượt bên kia, nếu là bên được gọi): giữ mức hiện tại.
        // Mạng vừa đổi hoặc vừa đăng ký lại: hoãn đổi mức tới khi đăng ký xong và ổn đủ 5 giây (re-INVITE lúc này dễ mất).
        // Bên kia báo trần thấp hơn mức đang gửi (thường vì hình bên kia đứng): không chờ hết cửa sổ mạng 5 giây.
        VideoQuality.Level peerCap = remoteCapFresh(now);
        boolean peerDown = peerCap != null && peerCap.ordinal() < qualityLevel.ordinal() && target.ordinal() < qualityLevel.ordinal();
        boolean urgent = peerDown && VideoRecovery.urgentDownAllowed(now, netDisturbedAt, sipRegistered);
        if (!downStep && !urgent && !VideoRecovery.networkSettled(now, netDisturbedAt, sipRegistered)) {
            quality.forceLevel(qualityLevel);
            if (decision.changed) {
                Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId) + " side=send"
                        + " deferred=" + target + " reason=mang dang on dinh");
            }
            return;
        }
        if (!VideoRecovery.mayChangeLevel(now - renegotiatedAt, up, outgoing == null)) {
            quality.forceLevel(qualityLevel);
            return;
        }
        Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId) + " side=send"
                + " old=" + qualityLevel + " new=" + target + " reason=" + (decision.changed ? decision.reason : "mobile_cap")
                + " cap=" + (cap == null ? "none" : cap.name())
                + " kbps=" + VideoQuality.kbps(target, unmetered)
                + " up=" + VideoQuality.uploadKbps(target, unmetered)
                + " fps=" + target.fps + " net=" + (unmetered ? "wifi" : "mobile")
                + " metered=" + !unmetered + " txFps=" + txFps + " upKbps=" + upKbps);
        beginLevelChange(target, unmetered, now);
    }

    /** Bên kia đang gửi hình cho mình (hướng từ xa là sendrecv hoặc sendonly). */
    private boolean remoteSendsVideo() {
        return active != null && videoNegotiated() && remoteVideoOf(active).sends();
    }

    /** Trần của bên kia còn hạn: 45 giây khi có hình, 150 giây khi chỉ thoại. */
    private VideoQuality.Level remoteCapFresh(long now) {
        boolean withVideo = videoNegotiated();
        return remoteCapLevel != null && now - remoteCapAt < VideoQuality.remoteCapStaleMs(withVideo)
                ? remoteCapLevel : null;
    }

    /**
     * Bắt đầu đổi mức. Thử cách MỘT BƯỚC trước (một re-INVITE giữ nguyên hướng, đổi kiểu hiển thị để luồng khởi động
     * lại); nếu cuộc gọi này đã từng thất bại cách một bước thì dùng cách HAI BƯỚC luôn.
     */
    private void beginLevelChange(VideoQuality.Level next, boolean unmetered, long now) {
        videoUpdating = true;
        changeReceives = localReceives();
        VideoQuality.Level origin = qualityLevel;
        levelDownStep = next.ordinal() < origin.ordinal();
        selfRestart = true;
        VideoQuality.LevelChange.Action first;
        oneStepStuckLogged = false;
        if (oneStepBroken) {
            first = levelChange.begin(origin, next, now);
        } else {
            flipDisplayMode();
            first = levelChange.beginOneStep(origin, next, now);
            handler.removeCallbacks(oneStepPoll);
            handler.postDelayed(oneStepPoll, VideoQuality.ONE_STEP_POLL_MS);
        }
        driveLevelChange(first, unmetered);
    }

    /**
     * Đổi kiểu hiển thị chính (video/main_display_mode) giữa Hybrid và BlackBars. Khi kiểu đổi, Linphone dừng và khởi
     * động lại luồng video trong re-INVITE kế tiếp (video-stream.cpp: displayModeChanged), nên cấu hình kích thước,
     * fps và bitrate của mức mới được đọc lại. Chỉ lật khi kiểu đang cấu hình đã được luồng dùng ({@link
     * VideoQuality#nextDisplayMode}); nếu lần lật trước chưa được dùng thì giữ nguyên giá trị đã lật.
     * Chỉ ảnh hưởng cách hiển thị hình cục bộ, không đổi hình gửi đi.
     */
    private void flipDisplayMode() {
        if (core == null) return;
        String cfg = core.getConfig().getString("video", DISPLAY_KEY, DISPLAY_A);
        String next = VideoQuality.nextDisplayMode(cfg, displayInStream, DISPLAY_A, DISPLAY_B);
        if (!next.equals(cfg)) core.getConfig().setString("video", DISPLAY_KEY, next);
        Log.i("CallGiaDinh", "VIDEO_LEVEL_DISPLAY call=" + (wakeId == null ? "-" : wakeId) + " mode=" + next
                + " pending=" + !next.equals(displayInStream));
    }

    /** Kiểu hiển thị đang cấu hình trong Core (đọc trên luồng chính). */
    private String currentDisplayMode() {
        return core == null ? DISPLAY_A : core.getConfig().getString("video", DISPLAY_KEY, DISPLAY_A);
    }

    /**
     * Trả kiểu hiển thị chính về giá trị gốc khi kết thúc cuộc gọi, để việc đổi mức không để lại cấu hình trong
     * Core (Core ghi cấu hình ra file khi đồng bộ).
     */
    private void restoreDisplayMode() {
        if (core == null) return;
        try {
            core.getConfig().setString("video", DISPLAY_KEY, DISPLAY_A);
        } catch (RuntimeException e) {
            Log.w("CallGiaDinh", "VIDEO_LEVEL_DISPLAY restore_failed " + e.getClass().getSimpleName());
        }
    }

    /**
     * Kiểm chứng cách một bước (gọi từ nhịp {@link #oneStepPoll} và sau mỗi StreamsRunning). Đúng kích thước và fps
     * của mức đích thì thành công; quá hạn mà chưa khớp thì ghi nhớ thất bại và chuyển sang cách hai bước.
     * @return true nếu vừa hoàn tất đổi mức (thành công)
     */
    private boolean checkOneStep(long now) {
        if (levelChange.stage() != VideoQuality.LevelChange.Stage.ONESTEP) return false;
        long elapsed = now - levelChange.stageStartedAt();
        VideoQuality.Level target = levelChange.levelToApply();
        int[] tx = sentVideoSize();
        // So với cỡ SDK áp được (không phải cỡ danh nghĩa của mức): mức không có trong danh sách thì cỡ thật là cỡ thay thế.
        int[] applied = VideoQuality.supportedDefinition(target.width, target.height);
        boolean sizeOk = VideoQuality.sameDefinition(tx[0], tx[1], applied[0], applied[1]);
        boolean restartSeen = SdkVideoLog.displayRestarts() != restartsAtBegin;
        boolean running = active != null && active.getState() == Call.State.StreamsRunning;
        VideoQuality.OneStep verdict = VideoQuality.oneStepVerdict(elapsed, SdkVideoLog.listenerActive(),
                restartSeen, sizeOk, running);
        if (verdict == VideoQuality.OneStep.WAIT) return false;
        // Re-INVITE còn đang Updating: chưa kết luận, chờ SDK xong (nhịp oneStepPoll vẫn chạy), không dự phòng chồng lên.
        if (verdict == VideoQuality.OneStep.FALLBACK && active != null
                && active.getState() == Call.State.Updating) {
            if (!oneStepStuckLogged) {
                oneStepStuckLogged = true;
                Log.w("CallGiaDinh", "VIDEO_LEVEL_WAIT call=" + (wakeId == null ? "-" : wakeId)
                        + " state=Updating stage=ONESTEP elapsedMs=" + elapsed);
            }
            return false;
        }
        String id = wakeId == null ? "-" : wakeId;
        String size = tx[0] + "x" + tx[1];
        CallParams current = active == null ? null : active.getCurrentParams();
        float fps = current == null ? -1f : current.getSentFramerate();
        handler.removeCallbacks(oneStepPoll);
        if (verdict == VideoQuality.OneStep.OK) {
            levelChange.oneStepSucceeded();
            Log.i("CallGiaDinh", "VIDEO_LEVEL_ONESTEP call=" + id + " result=ok elapsedMs=" + elapsed
                    + " size=" + size + " fps=" + fps + " restart=" + restartSeen + " target=" + target.name());
            finishLevelChange(VideoQuality.LevelChange.Action.DONE, networkUnmetered());
            return true;
        }
        // Re-INVITE đã được chấp nhận (không bị từ chối ở onFailure) mà luồng không khởi động lại: bỏ cách một bước.
        oneStepBroken = true;
        Log.i("CallGiaDinh", "VIDEO_LEVEL_ONESTEP call=" + id + " result=fallback elapsedMs=" + elapsed
                + " size=" + size + " fps=" + fps + " restart=" + restartSeen + " target=" + target.name());
        // Dự phòng không phải là thất bại của một lệnh: chỉ cần khoảng cách giữa hai re-INVITE (LEVEL_STEP_GAP_MS),
        // không dùng độ trễ ngẫu nhiên 3–4 giây của thử lại.
        scheduleLevelActionAfter(levelChange.abandonOneStep(now), networkUnmetered(), VideoRecovery.LEVEL_STEP_GAP_MS);
        return false;
    }

    /** Bước tiếp theo của máy trạng thái đổi mức. */
    private void driveLevelChange(VideoQuality.LevelChange.Action first, boolean unmetered) {
        executeLevelAction(first, unmetered);
    }

    /**
     * Thực hiện một bước. Bước (2) đặt cấu hình mức đích vào Core trước khi gửi re-INVITE. Gửi lỗi thì xin bước
     * tiếp theo từ máy trạng thái và thử lại sau độ trễ ngẫu nhiên (không gọi liền trong vòng lặp).
     */
    private void executeLevelAction(VideoQuality.LevelChange.Action action, boolean unmetered) {
        // Vòng 18: đổi mức chờ tới khi re-INVITE sửa hộp thoại xong (cửa sửa trước).
        if (dialogGate.defer("level", () -> {
                levelQueued = false;
                executeLevelAction(action, unmetered);
            })) {
            // Bước đổi mức nằm trong hàng hoãn của cổng hộp thoại: repair không coi là bận, và không tính quá hạn (vòng 19).
            levelQueued = true;
            Log.i("CallGiaDinh", "VIDEO_LEVEL_WAIT action=dialog_gate call=" + (wakeId == null ? "-" : wakeId));
            return;
        }
        // Re-INVITE trước còn đang Updating: không gửi lệnh mới chồng lên, chờ SDK xong rồi mới thử lại.
        if (active != null && active.getState() == Call.State.Updating
                && (action == VideoQuality.LevelChange.Action.SEND_RECV_ONLY
                || action == VideoQuality.LevelChange.Action.APPLY_AND_SEND)) {
            deferForUpdating(action);
            return;
        }
        // Mạng nghẽn nặng gần đây: mọi re-INVITE đổi mức đều chờ (tránh treo ở Updating), cùng cơ chế chờ như trên.
        boolean sendsInvite = action == VideoQuality.LevelChange.Action.SEND_RECV_ONLY
                || action == VideoQuality.LevelChange.Action.APPLY_AND_SEND;
        long nowGate = SystemClock.elapsedRealtime();
        // Vòng 15–16: không BẮT ĐẦU đổi mức (bước ngừng gửi hình) khi đang hiện im lặng thật (NetOutage). Chỉ dùng
        // NetOutage, không dùng PeerGate: PeerGate đo nhanh nên có thể báo đứt thoáng qua với DTX, và đổi mức không được
        // bị chặn vô thời hạn vì DTX. Bước gửi trở lại (APPLY_AND_SEND) không bị chặn ở đây.
        if (action == VideoQuality.LevelChange.Action.SEND_RECV_ONLY && outage.silenceShown()) {
            if (!levelQuietLogged) {
                levelQuietLogged = true;
                Log.i("CallGiaDinh", "VIDEO_LEVEL_HOLD call=" + (wakeId == null ? "-" : wakeId)
                        + " reason=peer_silent");
            }
            deferForUpdating(action);
            return;
        }
        levelQuietLogged = false;
        // Bên kia có thể đang đứt (PeerGate, vòng 10): re-INVITE đổi mức cũng chờ, cùng cơ chế chờ Updating.
        if (sendsInvite && (peerGate.hold(nowGate) || !(levelDownStep ? VideoRecovery.downgradeAllowed(nowGate, sipRegistered, regOkAt)
                : VideoRecovery.linkCalm(nowGate, lastSevereAt, lastRegFailAt)))) {
            deferForUpdating(action);
            return;
        }
        updatingSince = -1;
        updatingStuckLogged = false;
        if (action == VideoQuality.LevelChange.Action.SEND_RECV_ONLY) {
            if (!sendStep(false, unmetered)) rejectLevelStep(unmetered);
        } else if (action == VideoQuality.LevelChange.Action.APPLY_AND_SEND) {
            applyCoreLevel(levelChange.levelToApply(), unmetered);
            if (!sendStep(true, unmetered)) rejectLevelStep(unmetered);
        } else if (action == VideoQuality.LevelChange.Action.DONE
                || action == VideoQuality.LevelChange.Action.GIVE_UP) {
            finishLevelChange(action, unmetered);
        }
    }

    /**
     * Re-INVITE trước đang Updating: ghi log một lần nếu kẹt quá {@link #UPDATING_STUCK_MS}, rồi thử lại sau
     * {@link #UPDATING_POLL_MS}. Không gửi gì mới; Linphone sẽ kết thúc giao dịch (quá hạn SIP) bằng Error, lúc đó máy
     * trạng thái tự xử lý qua failLevelStep.
     */
    private void deferForUpdating(VideoQuality.LevelChange.Action action) {
        long now = SystemClock.elapsedRealtime();
        if (updatingSince < 0) updatingSince = now;
        long waited = now - updatingSince;
        if (waited >= UPDATING_STUCK_MS && !updatingStuckLogged) {
            updatingStuckLogged = true;
            Log.w("CallGiaDinh", "VIDEO_LEVEL_WAIT call=" + (wakeId == null ? "-" : wakeId)
                    + " state=Updating waitedMs=" + waited + " action=" + action.name());
        }
        pendingAction = action;
        levelRetryPending = true;
        handler.removeCallbacks(levelRetry);
        handler.postDelayed(levelRetry, UPDATING_POLL_MS);
    }

    /**
     * Bước bị SDK từ chối ngay (update trả khác 0): thử lại sau {@link VideoRecovery#LEVEL_STEP_GAP_MS}, không chờ
     * độ trễ ngẫu nhiên. Từ chối không phải bằng chứng cách một bước vô dụng (không đặt oneStepBroken). Hết lượt cách
     * một bước thì hoàn kiểu hiển thị về giá trị đang dùng để lần lật sau khác giá trị luồng.
     */
    private void rejectLevelStep(boolean unmetered) {
        if (!levelChange.active()) return;
        boolean oneStep = levelChange.stage() == VideoQuality.LevelChange.Stage.ONESTEP;
        VideoQuality.LevelChange.Action next = levelChange.onFailure(SystemClock.elapsedRealtime());
        if (oneStep && levelChange.stage() != VideoQuality.LevelChange.Stage.ONESTEP) {
            setDisplayMode(displayInStream);
        }
        scheduleLevelActionAfter(next, unmetered, VideoRecovery.LEVEL_REJECT_GAP_MS);
    }

    /** Đặt kiểu hiển thị trong Core (ghi nhật ký khi đổi). */
    private void setDisplayMode(String mode) {
        if (core == null || mode.equals(currentDisplayMode())) return;
        core.getConfig().setString("video", DISPLAY_KEY, mode);
        Log.i("CallGiaDinh", "VIDEO_LEVEL_DISPLAY call=" + (wakeId == null ? "-" : wakeId) + " mode=" + mode
                + " pending=" + !mode.equals(displayInStream) + " reason=hoan_lai");
    }

    /** Một bước lỗi hoặc quá hạn: lấy bước kế tiếp và lên lịch thử lại sau 0,5–1,5 giây. */
    private void failLevelStep(boolean unmetered) {
        if (!levelChange.active()) return;
        scheduleLevelAction(levelChange.onFailure(SystemClock.elapsedRealtime()), unmetered);
    }

    /** Lên lịch bước kế tiếp đã được máy trạng thái chọn (thử lại sau độ trễ ngẫu nhiên), hoặc kết thúc ngay. */
    private void scheduleLevelAction(VideoQuality.LevelChange.Action next, boolean unmetered) {
        scheduleLevelActionAfter(next, unmetered, VideoQuality.retryDelayMs(RETRY_RANDOM.nextInt()));
    }

    /** Như {@link #scheduleLevelAction} nhưng với độ trễ cho trước (ms). */
    private void scheduleLevelActionAfter(VideoQuality.LevelChange.Action next, boolean unmetered, long delayMs) {
        if (next == VideoQuality.LevelChange.Action.DONE || next == VideoQuality.LevelChange.Action.GIVE_UP) {
            finishLevelChange(next, unmetered);
            return;
        }
        if (next == VideoQuality.LevelChange.Action.NONE) return;
        pendingAction = next;
        levelRetryPending = true;
        handler.removeCallbacks(levelRetry);
        handler.postDelayed(levelRetry, delayMs);
    }

    /** Huỷ đổi mức giữa chừng và bỏ lịch thử lại đang chờ. */
    private void cancelLevelChange() {
        levelQueued = false;
        boolean wasChanging = levelChange.active();
        levelChange.cancel();
        handler.removeCallbacks(levelStepGap);
        handler.removeCallbacks(oneStepPoll);
        handler.removeCallbacks(levelRetry);
        levelRetryPending = false;
        videoUpdating = false;
        // Đổi mức giữa chừng đã đặt mức đích vào Core: trả về mức đang dùng (không gửi re-INVITE).
        if (wasChanging) applyCoreLevel(qualityLevel, networkUnmetered());
    }

    /**
     * Người dùng tắt hình giữa lúc đổi mức: dừng máy trạng thái và các nhịp chờ, nhưng KHÔNG xóa videoUpdating, để re-INVITE
     * đang bay hoàn tất trước; yêu cầu tắt hình đã nằm trong pendingVideo và được áp dụng ở {@link #afterVideoUpdate}.
     */
    private void abortLevelChangeForCameraOff() {
        if (!levelChange.active()) return;
        levelChange.cancel();
        handler.removeCallbacks(levelStepGap);
        handler.removeCallbacks(oneStepPoll);
        handler.removeCallbacks(levelRetry);
        levelRetryPending = false;
        applyCoreLevel(qualityLevel, networkUnmetered());
        // Lưới an toàn: nếu re-INVITE đang bay không bao giờ hoàn tất, không để videoUpdating kẹt.
        handler.removeCallbacks(offWatchdog);
        handler.postDelayed(offWatchdog, OFF_WATCHDOG_MS);
        Log.i("CallGiaDinh", "VIDEO_LEVEL_ABORT call=" + (wakeId == null ? "-" : wakeId) + " reason=camera_off");
    }

    /** Sau khi tắt hình giữa đổi mức, nếu vẫn kẹt videoUpdating thì xóa và áp dụng yêu cầu tắt. */
    private final Runnable offWatchdog = () -> {
        if (!videoUpdating || active == null || closed) return;
        if (active.getState() != Call.State.StreamsRunning) return;
        Log.w("CallGiaDinh", "VIDEO_LEVEL_ABORT reason=stale_update");
        videoUpdating = false;
        applyVideo(wantCamera);
    };
    private static final long OFF_WATCHDOG_MS = 10_000;

    /** Một re-INVITE của máy trạng thái: send=false là recvonly (dừng gửi), send=true là trở lại gửi. */
    private boolean sendStep(boolean send, boolean unmetered) {
        if (active == null) return false;
        CallParams params = core.createCallParams(active);
        if (params == null) return false;
        // Hướng nhận lấy theo lúc gửi: bên kia có thể vừa bật camera giữa chừng và không được mất hình.
        boolean receiving = changeReceives || remoteVideoOf(active).sends();
        fillVideoParams(params, send && wantCamera, receiving);
        syncCamera();
        trace(send ? "VIDEO_LEVEL_SEND" : "VIDEO_LEVEL_RECV_ONLY");
        // Chụp bộ đếm DISPLAY_RESTART ngay trước re-INVITE của cách một bước: chỉ những dòng sau thời điểm này mới là
        // bằng chứng cho lần đổi này (xem checkOneStep).
        if (send && levelChange.stage() == VideoQuality.LevelChange.Stage.ONESTEP) {
            restartsAtBegin = SdkVideoLog.displayRestarts();
        }
        // Chỉ đổi preview/camera khi update() đã được chấp nhận. Bị từ chối thì giữ nguyên hình đang gửi.
        int rc = appUpdate("level", params);
        if (rc != 0) {
            // Ghi mã trả về khác 0 của update() để phân biệt: lệnh bị từ chối ngay, hay đã gửi nhưng không có phản hồi.
            Log.w("CallGiaDinh", "VIDEO_LEVEL_UPDATE_REJECTED call=" + (wakeId == null ? "-" : wakeId)
                    + " send=" + send + " rc=" + rc);
            return false;
        }
        bindPreview(send && wantCamera);
        videoUpdating = true;
        return true;
    }

    /** Kết thúc đổi mức: DONE ghi mức mới; GIVE_UP giữ mức cũ và đồng bộ lại hướng video theo wantCamera. */
    private void finishLevelChange(VideoQuality.LevelChange.Action action, boolean unmetered) {
        handler.removeCallbacks(levelRetry);
        handler.removeCallbacks(oneStepPoll);
        levelRetryPending = false;
        VideoQuality.Level result = levelChange.result();
        qualityLevel = result;
        // Mỗi lần đổi mức xong, re-INVITE gửi lại đã đọc kiểu hiển thị hiện có vào luồng: ghi nhận để lần lật sau chính xác.
        if (action == VideoQuality.LevelChange.Action.DONE) displayInStream = currentDisplayMode();
        quality.forceLevel(result);
        applyCoreLevel(result, unmetered);
        videoUpdating = false;
        Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId) + " side=send"
                + " action=" + (action == VideoQuality.LevelChange.Action.DONE ? "done" : "give_up")
                + " level=" + result);
        if (action == VideoQuality.LevelChange.Action.GIVE_UP) applyVideo(wantCamera);
        owner.onSessionChanged();
    }

    /** Đặt cấu hình Core theo mức: kích thước, khung hình và upload (video + âm thanh). Không gửi re-INVITE. */
    private void applyCoreLevel(VideoQuality.Level level, boolean unmetered) {
        if (core == null) return;
        // Chỉ đặt cỡ trong danh sách SDK (xem VideoQuality.SDK_SIZES): cỡ khác bị SDK bỏ qua im lặng.
        int[] def = VideoQuality.supportedDefinition(level.width, level.height);
        if (!VideoQuality.sameDefinition(def[0], def[1], level.width, level.height)) {
            Log.w("CallGiaDinh", "VIDEO_LEVEL_SIZE action=substitute level=" + level + " requested="
                    + level.width + "x" + level.height + " applied=" + def[0] + "x" + def[1]);
        }
        core.setPreferredVideoDefinition(Factory.instance().createVideoDefinition(def[0], def[1]));
        core.setPreferredFramerate(level.fps);
        core.setUploadBandwidth(VideoQuality.uploadKbps(level, unmetered));
    }

    /**
     * Chuẩn bị gửi hình: chọn mức bắt đầu = min(khả năng gửi, trần bên kia) và đặt cấu hình Core trước khi bật
     * camera. Chưa có trần của bên kia thì VỪA.
     */
    private void prepareSendLevel(boolean unmetered) {
        long now = SystemClock.elapsedRealtime();
        // Trần di động (nếu đã đo thấy vượt) cũng áp cho mức bắt đầu, không chỉ cho lần đổi mức sau này.
        VideoQuality.Level start = VideoRecovery.clampMetered(
                VideoQuality.effectiveCap(unmetered, highAllowed, remoteCapFresh(now)), mobileCapWatch.cap(), unmetered);
        quality.reset(start, now);
        qualityLevel = start;
        applyCoreLevel(start, unmetered);
    }

    private boolean networkUnmetered() {
        NetworkCapabilities net = NetworkStatus.current(context);
        return VideoQuality.unmetered(
                net != null && (net.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || net.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)),
                net != null && net.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                net != null && net.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
    }

    /** Gửi trần của máy này cho bên kia qua SIP MESSAGE trong hội thoại; tối đa một tin mỗi 2 giây. */
    private void sendCap(VideoQuality.Level level, boolean unmetered, long now) {
        if (active == null || (capSentAt >= 0 && now - capSentAt < 2_000)) return;
        if (dialogGate.defer("cap", () -> sendCap(level, unmetered, SystemClock.elapsedRealtime()))) {
            Log.i("CallGiaDinh", "APP_CALL name=cap_send phase=deferred reason=gate call=" + (wakeId == null ? "-" : wakeId));
            return;
        }
        if (peerGate.defer("cap", () -> sendCap(level, unmetered, SystemClock.elapsedRealtime()), now)) {
            Log.i("CallGiaDinh", "APP_CALL name=cap_send phase=deferred reason=peer call=" + (wakeId == null ? "-" : wakeId));
            return;
        }
        capSentAt = now;
        try {
            // Chụp URI của bên kia ngay, rồi tạo Address mới: không giữ Address của cuộc gọi qua các lệnh gọi Linphone khác.
            Address remoteNow = active.getRemoteAddress();
            String remoteUri = remoteNow == null ? null : remoteNow.asStringUriOnly();
            Address remote = remoteUri == null ? null : Factory.instance().createAddress(remoteUri);
            Account account = core.getDefaultAccount();
            Address local = account == null ? null : account.getParams().getIdentityAddress();
            if (remote == null || local == null) return;
            ChatRoomParams chat = core.createDefaultChatRoomParams();
            chat.setBackend(ChatRoom.Backend.Basic);
            chat.setEncryptionEnabled(false);
            chat.setGroupEnabled(false);
            ChatRoom room = core.createChatRoom(chat, local, "", new Address[]{remote});
            if (room == null) return;
            Content body = Factory.instance().createContent();
            body.setType("application");
            body.setSubtype(VideoCapMessage.SUBTYPE);
            body.setUtf8Text(VideoCapMessage.encode(VideoQuality.kbps(level, unmetered), level.height));
            ChatMessage message = room.createEmptyMessage();
            message.addContent(body);
            appBefore("cap_send");
            message.send();
            appAfter("cap_send", 0);
            Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId) + " side=recv"
                    + " action=cap_sent level=" + level + " maxKbps=" + VideoQuality.kbps(level, unmetered)
                    + " maxHeight=" + level.height);
        } catch (RuntimeException e) {
            // Gửi lỗi không ảnh hưởng cuộc gọi: bỏ qua, lần sau thử lại.
            Log.w("CallGiaDinh", "VIDEO_QUALITY side=recv action=cap_send_failed " + e.getClass().getSimpleName());
        }
    }

    /** Nhận trần của bên kia từ SIP MESSAGE trong hội thoại; chỉ nhận từ đúng bên của cuộc gọi đang chạy. */
    private void onCapMessage(ChatMessage message) {
        if (!talking || ending || completed || active == null || message == null
                || message.getContents() == null) return;
        Address peer = message.getPeerAddress();
        Address remote = active.getRemoteAddress();
        // Core chỉ phục vụ một cuộc gọi và tổng đài đã từ chối tin ngoài hội thoại (415). Khác tên người dùng thì
        // chỉ ghi log để chẩn đoán, vẫn xử lý; nội dung được VideoCapMessage.decode kiểm tra và giới hạn.
        String peerUser = peer == null ? null : peer.getUsername();
        String remoteUser = remote == null ? null : remote.getUsername();
        if (peerUser == null || !peerUser.equals(remoteUser)) {
            Log.w("CallGiaDinh", "VIDEO_QUALITY side=remote_cap action=peer_differs peerUser=" + peerUser
                    + " remoteUser=" + remoteUser);
        }
        for (Content content : message.getContents()) {
            String type = content.getType() + "/" + content.getSubtype();
            if (!VideoCapMessage.CONTENT_TYPE.equalsIgnoreCase(type)) continue;
            VideoCapMessage.Cap cap = VideoCapMessage.decode(content.getUtf8Text());
            if (cap == null) {
                Log.w("CallGiaDinh", "VIDEO_QUALITY side=remote_cap action=rejected");
                return;
            }
            remoteCapLevel = VideoCapMessage.levelOf(cap);
            remoteCapAt = SystemClock.elapsedRealtime();
            Log.i("CallGiaDinh", "VIDEO_QUALITY call=" + (wakeId == null ? "-" : wakeId)
                    + " side=remote_cap remoteCap=" + remoteCapLevel + " maxKbps=" + cap.maxKbps
                    + " maxHeight=" + cap.maxHeight);
            return;
        }
    }

    /** Ghi trạng thái mỗi 15 giây, cả khi chỉ nhận: kích thước thực tế, bitrate, codec, loss nhận, trần hai phía. */
    private void logVideoState(CallStats audio, CallStats video, boolean unmetered) {
        CallParams current = active.getCurrentParams();
        String codec = current == null || current.getUsedVideoPayloadType() == null
                ? "-" : current.getUsedVideoPayloadType().getMimeType();
        Log.i("CallGiaDinh", "VIDEO_STATE call=" + (wakeId == null ? "-" : wakeId)
                + " level=" + qualityLevel + " changing=" + levelChange.active()
                + " sentDef=" + definition(current == null ? null : current.getSentVideoDefinition())
                + " recvDef=" + definition(current == null ? null : current.getReceivedVideoDefinition())
                + " upKbps=" + (video == null ? -1 : video.getUploadBandwidth())
                + " downKbps=" + (video == null ? -1 : video.getDownloadBandwidth())
                + " codec=" + codec + " txFps=" + (current == null ? 0 : current.getSentFramerate())
                + " rxFps=" + (current == null ? 0 : current.getReceivedFramerate())
                + " lossAudio=" + (audio == null ? -1 : audio.getSenderLossRate())
                + " lossVideo=" + (video == null ? -1 : video.getSenderLossRate())
                + " jitter=" + (audio == null ? -1 : audio.getSenderInterarrivalJitter() * 1000f)
                + " recvCap=" + recvCap.level()
                + " remoteCap=" + (remoteCapLevel == null ? "none" : remoteCapLevel)
                + " highAllowed=" + highAllowed + " metered=" + !unmetered);
    }

    private static String definition(org.linphone.core.VideoDefinition d) {
        return d == null ? "-" : d.getWidth() + "x" + d.getHeight();
    }

    /** Cập nhật ân hạn hình của bên kia; hết ân hạn thì báo giao diện cập nhật lại. */
    private void trackRemoteVideo() {
        if (active == null) return;
        if (remoteGrace.update(SystemClock.elapsedRealtime(), remoteSendsVideo())) {
            handler.postDelayed(owner::onSessionChanged, VideoQuality.REMOTE_VIDEO_GRACE_MS + 50);
        }
    }

    /** Có camera nào của máy này cho phép 1280x720 và máy không tiết kiệm pin, nhiệt độ bình thường. */
    private boolean supportsHigh() {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            boolean powerSave = pm != null && pm.isPowerSaveMode();
            int thermal = pm == null ? 0 : pm.getCurrentThermalStatus();
            return VideoQuality.highAllowed(camera720p(), powerSave, thermal);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Camera có cỡ 1280x720 trong danh sách đầu ra không; không có quyền hay lỗi thì coi như không. */
    private boolean camera720p() {
        CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return false;
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics characteristics = cm.getCameraCharacteristics(id);
                StreamConfigurationMap map = characteristics.get(
                        CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null) continue;
                for (Size size : map.getOutputSizes(SurfaceTexture.class)) {
                    if (size.getWidth() == 1280 && size.getHeight() == 720) return true;
                }
            }
        } catch (CameraAccessException | RuntimeException e) {
            return false;
        }
        return false;
    }


    private void finishSipDiagnostics(String reason) {
        if (sipDiagnostics == null) return;
        sipDiagnostics.finish(reason);
        sipDiagnostics = null;
    }

    /** Ghi chế độ chuông để chẩn đoán trên máy thật (Redmi): chế độ loa, chế độ âm thanh, âm lượng chuông. */
    private void logRingState() {
        AudioManager audio = context.getSystemService(AudioManager.class);
        Log.i("CallGiaDinh", "RING_STATE call=" + (wakeId == null ? "-" : wakeId)
                + " ringerMode=" + audio.getRingerMode()
                + " audioMode=" + audio.getMode()
                + " ringVolume=" + audio.getStreamVolume(AudioManager.STREAM_RING)
                + "/" + audio.getStreamMaxVolume(AudioManager.STREAM_RING)
                + " nativeRinging=" + core.isNativeRingingEnabled()
                + " callRingingDisabled=" + core.callRingingDisabled());
    }

    private void trace(String phase) {
        Log.i("CallGiaDinh", phase + " call=" + (wakeId == null ? "-" : wakeId)
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - setupStarted));
    }

    private void sampleFirstRtp() {
        if (!awaitingMedia || active == null || ending || completed
                || SystemClock.elapsedRealtime() - connectedAt >= 5_000) return;
        CallStats stats = active.getAudioStats();
        if (stats != null && stats.getRtpPacketRecv() > 0) {
            trace("SIP_RTP_FIRST_OBSERVED");
            return;
        }
        handler.postDelayed(this::sampleFirstRtp, 100);
    }

    private void checkAudio() {
        if (!awaitingMedia || active == null || ending || completed) return;
        CallStats stats = active.getAudioStats();
        if (stats != null && stats.getRtpPacketRecv() > 0) {
            Log.i("CallGiaDinh", "SIP audio RTP sent=" + stats.getRtpPacketSent()
                    + " received=" + stats.getRtpPacketRecv());
            if (!held) show("Đang đàm thoại");
            awaitingMedia = false;
            return;
        }
        Log.w("CallGiaDinh", "SIP audio has no inbound RTP; sent="
                + (stats == null ? 0 : stats.getRtpPacketSent()));
        if (!held) show("Đã kết nối · Chưa nhận luồng âm thanh");
        handler.postDelayed(this::checkAudio, 10_000);
    }

    /** Chất lượng do Linphone tính từ thống kê RTP/RTCP; chưa có số liệu thì không hiển thị. */
    private void sampleQuality() {
        if (!talking || active == null) return;
        watchMedia();
        float quality = held ? -1 : active.getCurrentQuality();
        String text = quality < 0 ? "" : quality >= 4 ? "Tốt" : quality >= 3 ? "Khá" : "Yếu";
        refreshMediaLost(SystemClock.elapsedRealtime());
        String next = text.isEmpty() ? networkLabel : networkLabel + " · Chất lượng: " + text;
        // Câu "Đang kết nối lại…" chỉ hiện ở dòng trạng thái (status); nhãn mạng vẫn giữ nguyên để không hiện hai lần (vòng 11).
        if (!next.equals(network)) {
            network = next;
            owner.onSessionChanged();
        }
        handler.postDelayed(this::sampleQuality, 3_000);
    }

    /**
     * Mạng còn "kết nối" nhưng không còn nhận gói thoại (Wi-Fi yếu, đổi địa chỉ NAT): đăng ký lại và
     * thương lượng lại media. Opus DTX vẫn gửi gói định kỳ nên im lặng không bị coi là mất luồng.
     */
    private void watchMedia() {
        long now = SystemClock.elapsedRealtime();
        CallStats stats = active.getAudioStats();
        long packets = stats == null ? -1 : stats.getRtpPacketRecv();
        checkMediaFlow(now, packets);
        if (packets != mediaPackets || held || active.getState() != Call.State.StreamsRunning) {
            mediaPackets = packets;
            mediaProgressAt = now;
            return;
        }
        if (now - mediaProgressAt < MEDIA_STALL_MS || now - recoveredAt < MEDIA_RECOVERY_GAP_MS
                || (!tls && NetworkStatus.cellularOnly(NetworkStatus.current(context)))) return;
        recoveredAt = now;
        trace("SIP_MEDIA_STALLED");
        refreshAfterNetworkChange();
    }

    /** Ghi nhận mất/có lại luồng thoại; chỉ ghi log và làm mới màn hình, không cúp máy, không đổi đồng hồ. */
    private void checkMediaFlow(long now, long packets) {
        if (mediaFlow == null || active == null) return;
        boolean streaming = active.getState() == Call.State.StreamsRunning && !videoUpdating
                && !levelChange.active();
        MediaFlow.Event event = mediaFlow.update(now, packets, held, streaming);
        if (event == MediaFlow.Event.NONE) return;
        ConnectionCheck.Result local = ConnectionCheck.noInternetFor(NetworkStatus.current(context));
        String callId = wakeId == null ? "-" : wakeId;
        if (event == MediaFlow.Event.LOST) {
            Log.w("CallGiaDinh", "MEDIA_LOST call=" + callId + " local=" + (local == null ? "ok" : local.name()));
        } else {
            Log.i("CallGiaDinh", "MEDIA_BACK call=" + callId);
        }
        owner.onSessionChanged();
    }

    /** Đang chờ kết nối của cuộc gọi đi (chưa đổ chuông, chưa nối): chỉ khi đây là chế độ TLS và máy gọi. */
    private boolean preConnect() {
        return tls && outgoing != null && !ringing && !answered && !talking && !completed && !ending;
    }

    /** Chữ trạng thái đúng của lúc chờ kết nối, dùng để trả lại khi mạng có Internet trở lại. */
    private String preConnectStatus() {
        if (active == null) return "Đang kết nối tổng đài…";
        return OutgoingProgress.progressText(false, SystemClock.elapsedRealtime() - dialedAt);
    }

    /**
     * Câu "mạng không có Internet" sớm khi đang chờ kết nối. Kiểm tra mỗi giây; chỉ hiện khi tình trạng kéo dài
     * 3 giây (captive portal hiện ngay). Không chặn cuộc gọi: vẫn thử tiếp như cũ.
     */
    private void onEarlyHintTick() {
        if (!preConnect()) {
            earlyHint = false;
            return;
        }
        NetworkCapabilities caps = NetworkStatus.current(context);
        ConnectionCheck.Result noInternet = ConnectionCheck.noInternetFor(caps);
        boolean captive = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
        boolean bad = earlyNet.update(SystemClock.elapsedRealtime(), noInternet != null, captive);
        if (bad && noInternet != null) {
            if (!earlyHint || !noInternet.message.equals(hintText)) {
                earlyHint = true;
                hintText = noInternet.message;
                show(hintText);
            }
        } else if (earlyHint) {
            earlyHint = false;
            // Chỉ trả chữ cũ nếu trạng thái vẫn là câu của mình; nếu đã đổi do chỗ khác thì để yên.
            if (hintText != null && hintText.equals(status)) show(preConnectStatus());
        }
        handler.postDelayed(earlyHintTick, 1_000);
    }

    /**
     * Câu mất luồng khi đang đàm thoại: nếu mạng máy này thiếu Internet đủ lâu (HintDebounce) thì nói rõ mạng.
     * Gọi mỗi lần làm mới trạng thái (sampleQuality, ~3 giây).
     */
    private void refreshMediaLost(long now) {
        // Đang hiện "Đang kết nối lại…" của NetOutage: không để chữ mất luồng ghi đè.
        if (outageShowing) return;
        if (mediaFlow == null || !mediaFlow.lost()) {
            mediaLostLine = null;
            talkNet.update(now, false, false);
            return;
        }
        NetworkCapabilities caps = NetworkStatus.current(context);
        ConnectionCheck.Result noInternet = ConnectionCheck.noInternetFor(caps);
        boolean captive = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL);
        boolean bad = talkNet.update(now, noInternet != null, captive);
        mediaLostLine = MediaFlow.lostText(bad ? noInternet : null);
    }

    /**
     * Nhịp đếm mất kết nối giữa cuộc gọi (khoảng 500 ms, chỉ khi đang đàm thoại): đếm gói tiếng, quyết định hiện/bỏ
     * "Đang kết nối lại…" và kết thúc khi hết mốc (xem NetOutage). Mỗi sự kiện ghi một dòng CallGiaDinh.
     */
    private void onOutageTick() {
        if (!talking || closed || active == null) return;
        long now = SystemClock.elapsedRealtime();
        // Kiểm lại mất mạng sau onLost (vòng 11): mốc mở đợt là lúc onLost thật, không phải lúc phát hiện.
        long lostAt = netLossCheck.tick(now, NetworkStatus.current(context) != null);
        if (lostAt >= 0) {
            Log.w("CallGiaDinh", "NET_LOSS call=" + (wakeId == null ? "-" : wakeId)
                    + " detectedAfterMs=" + (now - lostAt));
            outage.onNetwork(lostAt, false);
        }
        CallStats stats = active.getAudioStats();
        long packets = stats == null ? -1 : stats.getRtpPacketRecv();
        outage.onSample(now, packets);
        // Mốc tiếng cho cổng mạng (CallWatch) đo cùng nhịp 500 ms với NetOutage (vòng 16; trước đây 3 giây không đủ cửa sổ).
        Call.State curState = active.getState();
        boolean pausedNow = curState == Call.State.Paused || curState == Call.State.PausedByRemote
                || curState == Call.State.Pausing;
        linkWatch.onAudio(now, packets, !held && !pausedNow);
        String id = wakeId == null ? "-" : wakeId;
        // Cổng bên kia (vòng 10): gói tiếng tụt thì hoãn việc gửi trong hộp thoại; tiếng ổn định thì thả ra.
        switch (peerGate.update(now, packets)) {
            case BEGIN:
                Log.w("CallGiaDinh", "PEER_QUIET action=begin call=" + id + " audioPkts=" + packets);
                break;
            case END:
                Log.i("CallGiaDinh", "PEER_QUIET action=end call=" + id + " audioPkts=" + packets
                        + " pending=" + peerGate.pending());
                break;
            default:
                break;
        }
        peerGate.onStreaming(now, active.getState() == Call.State.StreamsRunning);
        flushPeerDeferred(now);
        boolean connected = active.getState() == Call.State.StreamsRunning && !videoUpdating
                && !levelChange.active();
        switch (outage.next(now, connected, held)) {
            case SHOW_LOSS:
                Log.w("CallGiaDinh", "NET_LOSS_SHOW call=" + id + " elapsedMs=" + outage.lossElapsed(now));
                showOutage();
                break;
            case SHOW_SILENCE:
                Log.w("CallGiaDinh", "NET_SILENCE_SHOW call=" + id + " sinceMs=" + outage.silenceMs());
                showOutage();
                break;
            case CLEAR:
                Log.i("CallGiaDinh", "NET_SILENCE_CLEAR call=" + id + " sinceMs=" + outage.silenceMs());
                clearOutage();
                break;
            case RECOVERED:
                Log.i("CallGiaDinh", "NET_RECOVERED call=" + id + " elapsedMs=" + outage.recoveredAfterMs());
                clearOutage();
                break;
            case END:
                Log.w("CallGiaDinh", "NET_LOSS_END call=" + id + " lossElapsedMs=" + outage.lossElapsed(now)
                        + " sinceAudioMs=" + outage.silenceMs());
                // Quyết định của NetOutage là cuối cùng: không qua cổng gói tiếng (cổng không được làm trễ mốc 15 giây).
                endLost();
                break;
            default:
                break;
        }
        handler.postDelayed(outageTick, OUTAGE_TICK_MS);
    }

    /** Thả việc đã hoãn vì bên kia đứt, khi cổng đã mở hoặc quá hạn {@link PeerGate#MAX_HOLD_MS}. */
    private void flushPeerDeferred(long now) {
        if (peerGate.pending() == 0) return;
        if (peerGate.hold(now) && !peerHoldLogged) {
            peerHoldLogged = true;
            Log.i("CallGiaDinh", "PEER_HOLD action=defer n=" + peerGate.pending() + " call=" + (wakeId == null ? "-" : wakeId));
        }
        for (Runnable r : peerGate.drain(now)) {
            peerHoldLogged = false;
            try {
                r.run();
            } catch (RuntimeException ex) {
                Log.w("CallGiaDinh", "PEER_HOLD action=flush_failed " + ex.getClass().getSimpleName());
            }
        }
    }

    private void showOutage() {
        outageShowing = true;
        mediaLostLine = NetOutage.TEXT;
        owner.onSessionChanged();
    }

    private void clearOutage() {
        outageShowing = false;
        mediaLostLine = null;
        owner.onSessionChanged();
    }

    private void watchNetwork() {
        NetworkCapabilities current = NetworkStatus.current(context);
        networkLabel = NetworkStatus.label(current, tls);
        network = networkLabel;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onCapabilitiesChanged(Network changed, NetworkCapabilities capabilities) {
                if (core == null) return;
                boolean switched = lastNetwork != null && !lastNetwork.equals(changed);
                lastNetwork = changed;
                String label = NetworkStatus.label(capabilities, tls);
                if (!label.equals(networkLabel)) {
                    networkLabel = label;
                    network = label;
                    owner.onSessionChanged();
                }
                if (switched) onNetSwitched(capabilities);
                if (capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    netRecover.onValidated();
                }
            }

            @Override public void onAvailable(Network available) {
                if (core == null) return;
                boolean wasLost = outage.inLossEpisode();
                long now = SystemClock.elapsedRealtime();
                netLossCheck.onAvailable();
                linkWatch.onNetChange();
                outage.onNetwork(now, true);
                if (wasLost) {
                    Log.i("CallGiaDinh", "NET_LOSS_BACK call=" + (wakeId == null ? "-" : wakeId)
                            + " elapsedMs=" + outage.lossElapsed(now));
                }
            }

            @Override public void onLost(Network lost) {
                if (core == null) return;
                long lostAt = SystemClock.elapsedRealtime();
                rtcpSwitchAt = lostAt;
                dialogGate.onNetChange(lostAt);
                // Mất mạng hẳn chỉ được xác định sau kiểm lại (NetLossCheck), với mốc là lúc onLost này (vòng 11).
                netLossCheck.onLost(lostAt);
                linkWatch.onNetChange();
                handler.removeCallbacks(outageTick);
                handler.post(outageTick);
                Log.i("CallGiaDinh", "DIALOG_GATE action=closed reason=lost call=" + (wakeId == null ? "-" : wakeId));
                if (repairByApp && !completed && !ending) {
                    repairPlan.onSwitch(lostAt);
                    handler.removeCallbacks(repairTick);
                    handler.post(repairTick);
                }
                networkLabel = "Mất mạng";
                network = networkLabel;
                // Mất mạng giữa lúc đổi mức hoặc re-INVITE video: hủy đổi mức gọn, không để videoUpdating kẹt.
                // Ý muốn bật camera (wantCamera) được giữ; sau khi nối lại, applyVideo áp dụng theo ý đó.
                if (levelChange.active() || videoUpdating) {
                    Log.i("CallGiaDinh", "NET_RECOVER step=cancel_level call=" + (wakeId == null ? "-" : wakeId)
                            + " stage=" + levelChange.stage().name() + " video=" + videoUpdating);
                    cancelLevelChange();
                }
                owner.onSessionChanged();
            }
        };
        context.getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(networkCallback, handler);
    }

    /** Đổi mạng: ghi nhận, báo giao diện, và bắt đầu vòng nối lại (xem {@link NetRecovery}). */
    /** Phương án B: sau đổi mạng chờ đăng ký Ok và mạng lắng, rồi gửi đúng một re-INVITE sửa hộp thoại. */
    private void runRepairTick() {
        if (!live() || !repairByApp || active == null) return;
        long now = SystemClock.elapsedRealtime();
        String id = wakeId == null ? "-" : wakeId;
        Call.State st = active.getState();
        boolean streaming = st == Call.State.StreamsRunning;
        // Updating giả: SDK đã báo lỗi IO rồi khôi phục Updating, không còn giao dịch INVITE nào; sau Ok mới thì coi như rảnh.
        // Dùng mốc đăng ký (không tính cửa sửa trước) để không tự khóa chính mình.
        boolean staleUpdating = ioStale && st == Call.State.Updating && dialogGate.registeredSinceChange();
        if (repairPlan.pending()) {
            if (repairPlan.done(now, streaming)) {
                Log.i("CallGiaDinh", "NET_REPAIR action=done call=" + id + " attempts=" + repairPlan.attempts()
                        + " state=" + st.name());
            } else {
                boolean busy = NetRepairPlan.busy(held, videoUpdating, levelChange.active(), levelQueued);
                if (repairPlan.due(now, sdkOkAt, streaming || staleUpdating, busy)) {
                    int rc = sendRepairUpdate(now);
                    repairPlan.recordResult(now, rc);
                    Log.i("CallGiaDinh", "NET_REPAIR action=update rc=" + rc + " attempt=" + repairPlan.attempts()
                            + " call=" + id + " sinceOkMs=" + (now - sdkOkAt) + " state=" + st.name()
                            + " stale=" + staleUpdating);
                }
            }
        }
        // Cửa sửa hộp thoại trước (vòng 18): các việc trong hộp thoại chờ repair xong, hoặc hết hạn an toàn.
        boolean holds = repairPlan.holdsDialog(now, sdkOkAt, streaming, pausedNow());
        if (holds != dialogGate.repairFirst()) {
            dialogGate.setRepairFirst(holds);
            Log.i("CallGiaDinh", "DIALOG_GATE action=" + (holds ? "hold_repair" : "release") + " call=" + id
                    + " sinceOkMs=" + (sdkOkAt < 0 ? -1 : now - sdkOkAt) + " state=" + st.name());
        }
        if (!holds) flushDeferredIfOpen();
        if (repairPlan.pending()) handler.postDelayed(repairTick, NetRepairPlan.TICK_MS);
    }

    /** Gửi việc người dùng đã xếp hàng ngay khi có REGISTERED mới (vòng 20). */
    private void flushUserDeferred() {
        if (dialogGate.userSize() == 0) return;
        Log.i("CallGiaDinh", "DIALOG_GATE action=flush_user n=" + dialogGate.userSize() + " call=" + (wakeId == null ? "-" : wakeId));
        for (Runnable r : dialogGate.drainUser()) {
            try {
                r.run();
            } catch (RuntimeException ex) {
                Log.w("CallGiaDinh", "DIALOG_GATE action=flush_user_failed " + ex.getClass().getSimpleName());
            }
        }
    }

    /** Trạng thái tạm dừng (người dùng giữ máy hoặc bên kia giữ): repair không gửi được lúc này (vòng 20). */
    private boolean pausedNow() {
        if (active == null) return false;
        Call.State st = active.getState();
        return st == Call.State.Paused || st == Call.State.PausedByRemote;
    }

    /** Áp dụng bật/tắt camera do người dùng bấm (dùng đường gửi của người dùng, vòng 20). */
    private void applyCameraByUser(boolean on) {
        cameraByUser = true;
        try {
            applyVideo(on);
        } finally {
            cameraByUser = false;
        }
    }

    /** Gửi các việc đã hoãn khi cổng hộp thoại đã mở (sau REGISTERED mới). */
    private void flushDeferredIfOpen() {
        int n = dialogGate.size();
        if (n == 0 || !dialogGate.open()) return;
        Log.i("CallGiaDinh", "DIALOG_GATE action=flush n=" + n + " call=" + (wakeId == null ? "-" : wakeId));
        for (Runnable r : dialogGate.drain()) {
            try {
                r.run();
            } catch (RuntimeException ex) {
                Log.w("CallGiaDinh", "DIALOG_GATE action=flush_failed " + ex.getClass().getSimpleName());
            }
        }
    }

    /** Gửi đúng một re-INVITE sửa hộp thoại, kèm mức hiện tại; hạ về trần mạng hiện tại nếu cần (gộp việc hạ mức 4G). */
    private int sendRepairUpdate(long now) {
        CallParams params = core.createCallParams(active);
        if (params == null) return -2;
        boolean unmetered = networkUnmetered();
        VideoQuality.Level cap = VideoQuality.effectiveCap(unmetered, highAllowed, remoteCapFresh(now));
        if (qualityLevel.ordinal() > cap.ordinal()) qualityLevel = cap;
        applyCoreLevel(qualityLevel, unmetered);
        if (videoNegotiated()) fillVideoParams(params, wantCamera && !autoCameraPaused(), remoteVideoOf(active).sends());
        syncCamera();
        renegotiatedAt = now;
        return appUpdateNow("repair", params);
    }

    /** Ghi trước một lệnh gọi SDK do ứng dụng khởi tạo (APP_CALL), để đối chiếu với CALL_STATE và CGDSdk. */
    private void appBefore(String name) {
        Log.i("CallGiaDinh", "APP_CALL name=" + name + " phase=before call=" + (wakeId == null ? "-" : wakeId)
                + " state=" + (active == null ? "-" : active.getState().name()));
    }

    /** Ghi sau lệnh gọi SDK. Lệnh không trả về mã (void) ghi rc=0 theo quy ước. */
    private static int appAfter(String name, int rc) {
        Log.i("CallGiaDinh", "APP_CALL name=" + name + " phase=after rc=" + rc);
        return rc;
    }

    /** Gọi update() của cuộc gọi đang hoạt động, có ghi trước/sau. */
    private int appUpdate(String name, CallParams params) {
        if (!dialogGate.open()) {
            Log.i("CallGiaDinh", "APP_CALL name=" + name + " phase=refused reason=gate rc=-3");
            return -3;
        }
        return appUpdateNow(name, params);
    }

    /** Gọi update() cho việc người dùng bấm: chỉ chờ REGISTERED mới, không chờ cửa sửa trước (vòng 20). */
    private int appUpdateUser(String name, CallParams params) {
        if (!dialogGate.registeredSinceChange()) {
            Log.i("CallGiaDinh", "APP_CALL name=" + name + " phase=refused reason=gate_user rc=-3");
            return -3;
        }
        return appUpdateNow(name, params);
    }

    /** Gọi update() ngay, không qua cổng (chỉ dùng cho re-INVITE sửa hộp thoại sau Ok). */
    private int appUpdateNow(String name, CallParams params) {
        appBefore(name);
        return appAfter(name, active.update(params));
    }

    /** Trạng thái SDK đã qua che chắn để ghi log; null (bị lọc) thì ghi "-". */
    private static String sdkText(String message) {
        String s = SdkVideoLog.safeDetail(message);
        return s == null ? "-" : s;
    }

    /** Tối đa 12 khung Java thuộc vn.vietphuong hoặc org.linphone, cách nhau bằng " < ". */
    private static String javaStack() {
        StringBuilder b = new StringBuilder();
        int n = 0;
        for (StackTraceElement f : new Throwable().getStackTrace()) {
            String c = f.getClassName();
            if (!c.startsWith("vn.vietphuong") && !c.startsWith("org.linphone")) continue;
            if (n > 0) b.append(" < ");
            b.append(c.substring(c.lastIndexOf('.') + 1)).append('.').append(f.getMethodName())
                    .append(':').append(f.getLineNumber());
            if (++n == 12) break;
        }
        return n == 0 ? "-" : b.toString();
    }

    private void onNetSwitched(NetworkCapabilities capabilities) {
        long now = SystemClock.elapsedRealtime();
        // Đổi mạng sẽ có re-INVITE: mốc ổn định mới để không đổi mức ngay sau đó.
        renegotiatedAt = now;
        netSwitchedAt = now;
        rtcpSwitchAt = now;
        dialogGate.onNetChange(now);
        if (trialBuild) {
            // Bản .thu: ghi mọi dòng SDK đã che địa chỉ trong 12 giây sau đổi mạng (logcat CGDSdk).
            handler.removeCallbacks(sdkTraceEnd);
            SdkVideoLog.armSdkTrace(now);
            handler.postDelayed(sdkTraceEnd, SdkVideoLog.TRACE_MS);
        }
        boolean cellular = NetworkStatus.cellularOnly(capabilities);
        Log.i("CallGiaDinh", "NET_SWITCH call=" + (wakeId == null ? "-" : wakeId) + " mode=" + (tls ? "TLS" : "LAN")
                + " cellular=" + cellular);
        // Sang 4G/5G: tắt gửi hình NGAY tại máy (không re-INVITE), hạ về trần di động sau khi đăng ký ổn.
        if (cellular) {
            if (wantCamera && videoNegotiated() && !meteredPaused) {
                meteredPaused = true;
                syncCamera();
                Log.w("CallGiaDinh", "VIDEO_RELIEF action=pause reason=metered call=" + (wakeId == null ? "-" : wakeId));
                showTransient("Đang dùng 4G/5G: tạm tắt hình để tiết kiệm dữ liệu.");
            }
        } else if (meteredPaused) {
            meteredPaused = false;
            syncCamera();
            Log.i("CallGiaDinh", "VIDEO_RELIEF action=resume reason=wifi call=" + (wakeId == null ? "-" : wakeId));
            resumeSendIfNeeded();
        }
        netRecover.onSwitch(now);
        if (repairByApp && !completed && !ending) {
            repairPlan.onSwitch(now);
            handler.removeCallbacks(repairTick);
            handler.post(repairTick);
        }
        if (!tls && cellular && !completed && !ending) {
            // Không gửi SIP/RTP thuần qua di động; chờ Wi-Fi nhà trở lại (vòng nối lại sẽ không đăng ký trong lúc này).
            show("Đã rời Wi-Fi nhà. Kết nối lại Wi-Fi để tiếp tục.");
        }
        handler.removeCallbacks(netRecoverTick);
        handler.post(netRecoverTick);
    }

    /**
     * Nhịp nối lại sau đổi mạng. Đăng ký lại tối đa vài lần; khi SDK nối lại xong thì áp dụng lại hình theo ý người
     * dùng một lần; quá hạn thì kết thúc có thông báo, không treo.
     */
    private void onNetRecoverTick() {
        if (!live() || netSwitchedAt < 0) return;
        long now = SystemClock.elapsedRealtime();
        Call.State state = active == null ? null : active.getState();
        boolean updating = state == Call.State.Updating;
        boolean streaming = state == Call.State.StreamsRunning;
        boolean allowed = tls || !NetworkStatus.cellularOnly(NetworkStatus.current(context));
        NetRecovery.Step step = netRecover.next(now, allowed, updating, streaming, talking && !held && active != null);
        long since = now - netSwitchedAt;
        String id = wakeId == null ? "-" : wakeId;
        String st = state == null ? "none" : state.name();
        switch (step) {
            case REGISTER:
                if (netRecover.registers() <= 1) {
                    // Lần đầu sau đổi mạng: để SDK tự đăng ký lại (đo: SDK đăng ký ngay sau đổi mạng); ứng dụng chỉ dự phòng.
                    handler.removeCallbacks(registerFallback);
                    handler.postDelayed(registerFallback, CallWatch.SDK_REG_GRACE_MS);
                    Log.i("CallGiaDinh", "NET_RECOVER step=register_defer call=" + id + " state=" + st
                            + " registered=" + sipRegistered + " elapsedMs=" + since);
                } else {
                    { appBefore("refresh_registers"); core.refreshRegisters(); appAfter("refresh_registers", 0); }
                    Log.i("CallGiaDinh", "NET_RECOVER step=register call=" + id + " state=" + st
                            + " registered=" + sipRegistered + " elapsedMs=" + since + " n=" + netRecover.registers());
                }
                break;
            case REAPPLY:
                // SDK đã đăng ký xong và luồng về StreamsRunning: áp dụng lại hình theo ý người dùng (wantCamera), một lần.
                // Không phải dấu hiệu có tiếng trở lại (NET_RECOVERED do NetOutage ghi khi có gói tiếng thật).
                Log.i("CallGiaDinh", "NET_REAPPLY call=" + id + " elapsedMs=" + since);
                renegotiatedAt = now;
                if (!videoUpdating && !repairByApp) {
                    handler.removeCallbacks(reapplyLater);
                    handler.postDelayed(reapplyLater, VideoRecovery.REAPPLY_SETTLE_MS);
                }
                break;
            case STUCK:
                Log.w("CallGiaDinh", "NET_RECOVER step=stuck call=" + id + " state=" + st
                        + " registered=" + sipRegistered + " elapsedMs=" + since);
                break;
            case GIVE_UP:
                Log.w("CallGiaDinh", "NET_RECOVER_GIVEUP call=" + id + " state=" + st
                        + " registered=" + sipRegistered + " elapsedMs=" + since);
                if (talking) endForLostConnection();
                break;
            default:
                break;
        }
        if (netRecover.active()) handler.postDelayed(netRecoverTick, NET_RECOVER_TICK_MS);
    }

    /** Media đứng (không có gói): đăng ký lại MỘT lần và thương lượng lại media nếu đang StreamsRunning. */
    private void refreshAfterNetworkChange() {
        if (!live()) return;
        { appBefore("refresh_registers"); core.refreshRegisters(); appAfter("refresh_registers", 0); }
        if (active == null || !talking || held) return;
        renegotiatedAt = SystemClock.elapsedRealtime();
        // Chỉ gửi re-INVITE khi đã đăng ký Ok: không gửi trước khi SIP nối lại được trên mạng hiện tại.
        if (active.getState() == Call.State.StreamsRunning && sipRegistered) {
            CallParams params = core.createCallParams(active);
            if (params != null) {
                // Giữ đúng ý người dùng (wantCamera), không theo cờ của Linphone: không tự bật camera.
                fillVideoParams(params, wantCamera, remoteVideoOf(active).sends());
                syncCamera();
                int rcStall = appUpdate("stall", params);
                if (rcStall != 0) {
                    Log.w("CallGiaDinh", "NET_RECOVER update_rejected call=" + (wakeId == null ? "-" : wakeId)
                            + " rc=" + rcStall);
                }
            }
        }
        // Đang Updating: không đăng ký lại lặp lại; SDK tự xử lý khi re-INVITE xong (không có vòng 2 giây nữa).
    }

    private void unwatchNetwork() {
        if (networkCallback == null) return;
        context.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networkCallback);
        networkCallback = null;
        handler.removeCallbacks(netRecoverTick);
    }

    /**
     * Kết thúc vì mất kết nối không nối lại được: dừng âm thanh/hình ngay, giữ câu {@link LostEnd#TEXT} rồi đóng sau
     * {@link LostEnd#HOLD_MS}. Lịch sử theo việc đã nối hay chưa (không ghi là người dùng bấm kết thúc).
     */
    private void endForLostConnection() {
        if (closed || lostConnection) return;
        // Cổng chung: gói tiếng còn tăng gần đây thì cuộc gọi vẫn sống, không kết thúc vì kẹt mạng.
        if (!CallWatch.mayEndForNetwork(SystemClock.elapsedRealtime(), linkWatch.lastAudioGrowAt())) {
            Log.w("CallGiaDinh", "LINK_END_HELD reason=audio_flowing call=" + (wakeId == null ? "-" : wakeId));
            return;
        }
        endLost();
    }

    /** Kết thúc vì mất kết nối, không qua cổng gói tiếng. Chỉ NetOutage (mốc 15/20 giây, im lặng 25 giây) gọi trực tiếp. */
    private void endLost() {
        if (closed || lostConnection) return;
        lostConnection = true;
        if (wakeId != null) CallAlerts.cancel(context, wakeId);
        if (!completed && core != null) {
            ending = true;
            awaitingAnswer = false;
            stopCallDisplay();
            if (active != null) {
                localEndCall = active;
                // Kết nối đã chết nên terminate() có thể không đưa về End; màn hình vẫn đóng theo hạn bên dưới.
                active.terminate();
            }
        }
        show(LostEnd.TEXT);
        handler.removeCallbacks(holdClose);
        handler.postDelayed(holdClose, LostEnd.closeDelayMs(true, 0));
        Log.w("CallGiaDinh", "NET_RECOVER_HOLD call=" + (wakeId == null ? "-" : wakeId)
                + " holdMs=" + LostEnd.HOLD_MS);
    }

    void end() {
        // Người dùng bấm trong lúc giữ câu mất kết nối: đóng luôn.
        if (LostEnd.closeNowOnEnd(lostConnection)) {
            close();
            return;
        }
        if (ending) return;
        if (completed || core == null) {
            close();
            return;
        }
        // Máy nhận bấm "Từ chối" khi chuông đang reo: ghi đúng là từ chối, không phải không trả lời.
        if (outgoing == null && awaitingAnswer && !cancelledByCaller) saveHistory(CallOutcome.REJECTED);
        ending = true;
        awaitingAnswer = false;
        if (wakeId != null) CallAlerts.cancel(context, wakeId);
        stopCallDisplay();
        show("Đang kết thúc…");
        if (active != null) {
            localEndCall = active;
            active.terminate();
        }
        handler.postDelayed(this::close, 1_200);
    }

    private void onCallEnded(Call call) {
        Reason reason = call == null ? null : call.getReason();
        // Cuộc gọi biến mất trong lúc đang mất mạng (ví dụ 481 khi nối lại): báo cùng câu mất kết nối và đóng sớm.
        boolean lostByCall = !ending && !lostConnection && outage.inLossEpisode();
        if (lostByCall) {
            lostConnection = true;
            Log.w("CallGiaDinh", "NET_LOSS_CALL_ENDED call=" + (wakeId == null ? "-" : wakeId)
                    + " elapsedMs=" + outage.lossElapsed(SystemClock.elapsedRealtime()));
        }
        logCallEnded(call, reason);
        active = null;
        completed = true;
        awaitingAnswer = false;
        if (wakeId != null) CallAlerts.cancel(context, wakeId);
        String outcome = outgoing != null
                ? CallOutcome.outgoing(connectedAt != 0, ending, ringing, reason)
                : CallOutcome.incoming(connectedAt != 0, accepted);
        saveHistory(outcome);
        stopCallDisplay();
        String endText = outgoing != null ? OutgoingProgress.endText(outcome) : null;
        status = CallOutcome.BUSY.equals(outcome) ? "Máy lẻ đang bận."
                : endText != null ? endText
                : "Cuộc gọi đã kết thúc.";
        status = LostEnd.status(lostConnection, status);
        if (lostConnection) {
            // Đã đặt lịch đóng theo HOLD_MS trong endLost; riêng cuộc gọi vừa biến mất trong đợt mất mạng thì đặt lịch ở đây.
            showClose = true;
            if (lostByCall) {
                handler.removeCallbacks(holdClose);
                handler.postDelayed(holdClose, LostEnd.closeDelayMs(true, 0));
            }
        } else if (!ending) {
            showClose = true;
            handler.postDelayed(holdClose, LostEnd.closeDelayMs(false, 1_200));
        }
        owner.onSessionChanged();
    }

    /**
     * Ghi lý do kết thúc cuộc gọi để đối chiếu: lý do, mã SIP, cụm từ SIP (đã lọc địa chỉ/tài khoản), bên nào ngắt
     * (byMe = người dùng bấm kết thúc) và giai đoạn đổi mức lúc đó. Không ghi địa chỉ hay tài khoản.
     */
    private void logCallEnded(Call call, Reason reason) {
        ErrorInfo info = call == null ? null : call.getErrorInfo();
        int code = info == null ? 0 : info.getProtocolCode();
        String phrase = info == null ? null : SdkVideoLog.safeDetail(info.getPhrase());
        Log.i("CallGiaDinh", "CALL_ENDED call=" + (wakeId == null ? "-" : wakeId)
                + " reason=" + (reason == null ? "-" : reason.name())
                + " protocolCode=" + code
                + " phrase=" + (phrase == null ? "-" : phrase)
                + " byMe=" + LostEnd.byMe(ending, lostConnection)
                + " lost=" + lostConnection
                + " stage=" + levelChange.stage().name()
                + " oneStepBroken=" + oneStepBroken);
    }

    private void stopCallDisplay() {
        talking = false;
        handler.removeCallbacks(outageTick);
        outageShowing = false;
        held = false;
        awaitingMedia = false;
        handler.removeCallbacks(slowHint);
        handler.removeCallbacks(connectCheck);
        handler.removeCallbacks(earlyHintTick);
        earlyHint = false;
        mediaLostLine = null;
        videoStop();
        stopRingback();
        audioRoute.close();
    }

    private void stopCore() {
        finishSipDiagnostics("core_stopped");
        unwatchNetwork();
        Core closing = core;
        if (closing == null) return;
        core = null;
        Call call = active;
        Call ended = localEndCall;
        localEndCall = null;
        active = null;
        if (call != null && !ending) call.terminate();
        SipIndicator.setRegistered(closing, false);
        if (ended != null) {
            retire(closing, ended);
            return;
        }
        stopNow(closing);
    }

    /**
     * Giữ Core chạy tới khi tổng đài xác nhận (Released kèm mã 200), tối đa RETIRE_MAX_MS.
     * Giao diện đã đóng; chỉ Core ngầm còn gửi BYE/CANCEL/603. Micro và camera tắt ngay.
     */
    private void retire(Core closing, Call call) {
        retiredCore = closing;
        retiredCall = call;
        retireStarted = SystemClock.elapsedRealtime();
        closing.setMicEnabled(false);
        closing.setVideoCaptureEnabled(false);
        Call.State state = call.getState();
        if (state == Call.State.Released) {
            int code = retireCode(call);
            finishRetire(ByeWait.onAlreadyReleased(code, retireIoError(call)), code);
            return;
        }
        if (state == Call.State.Error) {
            finishRetire(ByeWait.onEvent(ByeWait.Event.ERROR, 0, false), retireCode(call));
            return;
        }
        closing.addListener(retireListener);
        handler.postDelayed(retireTimeout, RETIRE_MAX_MS);
    }

    /** Mã SIP của lỗi cuối cùng của cuộc gọi; 0 nếu không có. */
    private static int retireCode(Call call) {
        ErrorInfo info = call.getErrorInfo();
        return info == null ? 0 : info.getProtocolCode();
    }

    private static boolean retireIoError(Call call) {
        ErrorInfo info = call.getErrorInfo();
        return info != null && info.getReason() == Reason.IOError;
    }

    /** Kết thúc chờ: ghi log xác nhận hoặc không xác nhận, rồi dừng Core ngoài luồng sự kiện của Linphone. */
    private void finishRetire(ByeWait.Step step, int code) {
        Core closing = retiredCore;
        if (closing == null) return;
        handler.removeCallbacks(retireTimeout);
        Log.i("CallGiaDinh", bye(step) + " call="
                + (wakeId == null ? "-" : wakeId) + " sip=" + code
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - retireStarted));
        retiredCore = null;
        retiredCall = null;
        // stopAsync không được gọi từ trong sự kiện của Linphone, nên đẩy sang luồng chính.
        handler.post(() -> {
            stopNow(closing);
            owner.onRetired(this);
        });
    }

    /** Nhãn log của kết quả chờ BYE: CONFIRMED, RELEASED (không phải lỗi) hoặc UNCONFIRMED. */
    private static String bye(ByeWait.Step step) {
        switch (step) {
            case CONFIRMED: return "BYE_CONFIRMED";
            case RELEASED: return "BYE_RELEASED";
            default: return "BYE_UNCONFIRMED";
        }
    }

    /** Dừng Core bất đồng bộ; sau 4 giây ép dừng hẳn nếu chưa xong. */
    private void stopNow(Core closing) {
        closing.stopAsync();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (closing.getGlobalState() != GlobalState.Off) closing.stop();
        }, 4_000);
    }

    /** Còn Core đang chờ tổng đài xác nhận kết thúc: dịch vụ nền phải còn sống. */
    boolean retiring() {
        return retiredCore != null;
    }

    private void saveHistory(String outcome) {
        if (historySaved || (outgoing == null && historyNumber == null)) return;
        historySaved = true;
        try (PhoneBook book = new PhoneBook(context)) {
            long seconds = connectedAt == 0 ? 0 : (SystemClock.elapsedRealtime() - connectedAt) / 1000;
            book.log(historyNumber, outgoing == null, callStarted, seconds, outcome);
        }
    }

    /** Dừng hẳn phiên và báo cho dịch vụ. */
    void close() {
        if (closed) return;
        closed = true;
        // Đóng màn hình (kể cả khi bị chặn và người dùng đã xem lý do): gỡ thông báo để chuông lặp không kéo dài.
        if (wakeId != null) CallAlerts.cancel(context, wakeId);
        release();
        owner.onSessionClosed(this);
    }

    /** Giải phóng tài nguyên; vẫn ghi lịch sử nếu chưa ghi. */
    void release() {
        closed = true;
        cancelLevelChange();
        handler.removeCallbacks(offWatchdog);
        handler.removeCallbacks(applyRetry);
        restoreDisplayMode();
        if (sdkLogHeld) {
            sdkLogHeld = false;
            SdkVideoLog.release();
        }
        if (cancellations != null) cancellations.unregisterOnSharedPreferenceChangeListener(cancelListener);
        videoStop();
        remoteView = null;
        previewView = null;
        stopRingback();
        audioRoute.close();
        saveHistory(isOutgoing() ? (connectedAt != 0 ? CallOutcome.CONNECTED : CallOutcome.NOT_CONNECTED)
                : CallOutcome.incoming(connectedAt != 0, accepted));
        handler.removeCallbacksAndMessages(null);
        stopCore();
        talking = false;
        completed = true;
    }
}
