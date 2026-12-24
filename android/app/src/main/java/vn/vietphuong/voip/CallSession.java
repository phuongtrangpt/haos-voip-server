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
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.TextureView;
import java.util.ArrayList;
import java.util.List;
import org.linphone.core.Account;
import org.linphone.core.AccountParams;
import org.linphone.core.Address;
import org.linphone.core.Call;
import org.linphone.core.CallParams;
import org.linphone.core.CallStats;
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
    private final CoreListenerStub retireListener = new CoreListenerStub() {
        @Override public void onCallStateChanged(Core c, Call call, Call.State state, String message) {
            if (retiredCall == null || !retiredCall.equals(call)) return;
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
    private final Runnable reconnect = this::refreshAfterNetworkChange;
    /** Gộp các thay đổi mạng liên tiếp trước khi đăng ký lại. */
    private static final long NETWORK_SETTLE_MS = 500;
    private static final long MEDIA_STALL_MS = 6_000;
    private static final long MEDIA_RECOVERY_GAP_MS = 20_000;
    private long mediaPackets;
    private long mediaProgressAt;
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
        if (result != 0) show("Không kết nối được cuộc gọi.");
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
        SipTuning.apply(core);
        // Video: Core chỉ khai báo khả năng. Cờ capture tắt: camera chỉ được tạo khi người dùng bấm bật
        // (syncCamera); cuộc gọi bắt đầu bằng thoại và chính sách không tự khởi tạo hay tự chấp nhận video.
        SipTuning.applyVideo(core);
        core.setVideoCaptureEnabled(false);
        core.setVideoDisplayEnabled(true);
        core.setVideoPreviewEnabled(false);
        VideoActivationPolicy videoPolicy = factory.createVideoActivationPolicy();
        videoPolicy.setAutomaticallyInitiate(false);
        videoPolicy.setAutomaticallyAccept(false);
        core.setVideoActivationPolicy(videoPolicy);
        if (remoteView != null) core.setNativeVideoWindowId(remoteView);
        // Linphone tự từ chối INVITE sau inc_timeout (mặc định khoảng 30 giây, khi đó người gọi thấy "bận").
        // Đặt 75 giây để hạn chờ dài hơn 60 giây của tổng đài: tổng đài tự CANCEL, không phải máy nhận.
        core.setIncTimeout(75);
        core.addListener(new CoreListenerStub() {
            @Override public void onAccountRegistrationStateChanged(Core c, Account account,
                    RegistrationState state, String message) {
                if (state == RegistrationState.Ok) SipIndicator.setRegistered(c, true);
                else if (state == RegistrationState.Failed || state == RegistrationState.Cleared) {
                    SipIndicator.setRegistered(c, false);
                }
                if (ending || completed) return;
                if (state == RegistrationState.Progress) trace("SIP_REGISTER_PROGRESS");
                if (state == RegistrationState.Ok) {
                    trace("SIP_REGISTERED");
                    finishSipDiagnostics("registered");
                    // Đăng ký lại giữa cuộc gọi (đổi mạng) không được đè trạng thái.
                    if (talking) return;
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
                        show(active == null ? "Không gọi được máy lẻ." : "Đang gọi " + outgoing + "…");
                    }
                }
                if (state == RegistrationState.Failed) {
                    trace("SIP_REGISTER_FAILED");
                    finishSipDiagnostics("registration_failed");
                    show("Đăng ký SIP thất bại. Kiểm tra mạng và mật khẩu.");
                }
            }

            @Override public void onCallStateChanged(Core c, Call call, Call.State state, String message) {
                if (state == Call.State.IncomingReceived) {
                    if (ending || completed) {
                        call.decline(Reason.Declined);
                        return;
                    }
                    CallParams remote = call.getRemoteParams();
                    if (active != null || remote == null || wakeId == null
                            || !wakeId.equals(remote.getCustomHeader("X-VoIP-Call"))) {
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
                } else if (call.equals(active) || (active == null && outgoing != null && dialStarted
                        && state == Call.State.OutgoingInit)) {
                    if (active == null) active = call;
                    onActiveCallState(call, state);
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
        if (state == Call.State.OutgoingRinging && !ending && !earlyMedia && !answered) {
            ringing = true;
            trace("SIP_OUTGOING_RINGING");
            startRingback();
            show("Đang đổ chuông…");
        } else if (state == Call.State.OutgoingEarlyMedia && !ending) {
            earlyMedia = true;
            stopRingback();
            show("Đang chờ nghe máy…");
        } else if (state == Call.State.Connected && !ending) {
            answered = true;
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
            onRemoteVideoOffer(call);
        } else if (state == Call.State.Updating) {
            owner.onSessionChanged();
        } else if (state == Call.State.Error && videoUpdating && talking && !ending) {
            // Re-INVITE video lỗi: giữ cuộc thoại, không kết thúc. Nếu Linphone đóng cuộc gọi thì End sẽ đến sau.
            videoUpdating = false;
            videoRequested = false;
            pendingVideo = false;
            wantCamera = false;
            Log.w("CallGiaDinh", "VIDEO_UPDATE_FAILED call=" + (wakeId == null ? "-" : wakeId));
            showTransient("Không bật được video. Cuộc gọi thoại vẫn tiếp tục.");
        } else if (state == Call.State.End || state == Call.State.Error || state == Call.State.Released) {
            onCallEnded(call.getReason());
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
        Call.State state = active.getState();
        // Bỏ qua khi đang thương lượng lại, tránh gửi hai re-INVITE chồng nhau.
        if (state == Call.State.Paused) active.resume();
        else if (state == Call.State.StreamsRunning || state == Call.State.PausedByRemote) active.pause();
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

    android.app.AlertDialog showAudioPicker(android.app.Activity activity) {
        if (active == null || ending) return null;
        userRouted = true;
        return audioRoute.showPicker(activity);
    }

    void sendDtmf(char digit) {
        if (talking && !ending && active != null) active.sendDtmf(digit);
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
    /** Người dùng tự đổi nguồn âm thanh: không tự chuyển loa nữa. */
    private boolean userRouted;
    private TextureView remoteView;
    private TextureView previewView;

    /**
     * Mình đang gửi hình: người dùng muốn gửi (wantCamera), luồng đã đàm phán và hướng cục bộ hiện tại có gửi.
     * Không đọc Call.isCameraEnabled(): cờ đó mặc định bật ngay khi có luồng video.
     */
    boolean cameraOn() {
        return talking && !ending && active != null && VideoPlan.sending(wantCamera, videoNegotiated(), localSends());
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
        if (core != null) core.setVideoCaptureEnabled(wantCamera);
        if (active != null && videoNegotiated()) active.setCameraEnabled(wantCamera);
    }

    /** Đang nhận hình của bên kia. */
    boolean remoteVideo() {
        return talking && !ending && videoNegotiated() && sendsVideo(active.getRemoteParams());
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
        // Tắt thì dừng camera ngay, không chờ re-INVITE xong.
        if (!on) syncCamera();
        applyVideo(on);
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
        if (active != null) active.setNativeVideoWindowId(remote);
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
        if (core != null) core.setNativePreviewWindowId(on ? previewView : null);
    }

    /** Video đã đàm phán: luồng hình đang chạy theo params hiện tại. */
    private boolean videoNegotiated() {
        if (active == null) return false;
        CallParams current = active.getCurrentParams();
        return current != null && current.isVideoEnabled();
    }

    /** Bên kia gửi hình theo offer của họ (SendRecv hoặc SendOnly). */
    private static boolean sendsVideo(CallParams params) {
        if (params == null || !params.isVideoEnabled()) return false;
        MediaDirection direction = params.getVideoDirection();
        return direction == MediaDirection.SendRecv || direction == MediaDirection.SendOnly;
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
        params.setCameraEnabled(video && send);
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
    private void applyVideo(boolean send) {
        if (active == null || !talking || ending || completed) return;
        if (held || videoUpdating || active.getState() != Call.State.StreamsRunning) {
            // Đang giữ máy, đang thương lượng hoặc đã có re-INVITE đang chờ: bấm lặp chỉ ghi nhận, áp dụng sau.
            pendingVideo = true;
            return;
        }
        boolean receiving = sendsVideo(active.getRemoteParams());
        VideoPlan.Mode desired = VideoPlan.mode(send, receiving);
        VideoPlan.Mode current = VideoPlan.current(videoNegotiated(), localSends(), localReceives());
        pendingVideo = false;
        if (!VideoPlan.needsUpdate(desired, current)) {
            syncCamera();
            return;
        }
        CallParams params = core.createCallParams(active);
        if (params == null) return;
        boolean enabling = VideoPlan.hasVideo(desired) && !videoNegotiated();
        fillVideoParams(params, send, receiving);
        // Camera theo ý người dùng được đặt trước re-INVITE, để luồng mới không mở camera ngoài ý muốn.
        syncCamera();
        bindPreview(send);
        trace("VIDEO_UPDATE_SENT");
        logVideo("update_sent");
        if (active.update(params) != 0) {
            // Yêu cầu thất bại: không còn muốn gửi hình; cuộc thoại giữ nguyên.
            wantCamera = false;
            syncCamera();
            bindPreview(false);
            showTransient("Không đổi được video. Cuộc gọi thoại vẫn tiếp tục.");
            return;
        }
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
        Log.i("CallGiaDinh", "VIDEO_STATE call=" + (wakeId == null ? "-" : wakeId) + " why=" + why
                + " local=" + localDirection() + " remote=" + (active.getRemoteParams() == null ? "-"
                : active.getRemoteParams().getVideoDirection())
                + " want=" + wantCamera + " camera=" + cameraOn() + " negotiated=" + videoNegotiated()
                + " codec=" + codec + " rxFps=" + rx + " txFps=" + tx);
    }

    /**
     * Bên kia thêm hoặc đổi video (re-INVITE): hoãn tự trả lời, rồi chấp nhận với hướng không mở camera.
     * Cuộc thoại thuần để Linphone tự trả lời như trước.
     */
    private void onRemoteVideoOffer(Call call) {
        CallParams remote = call.getRemoteParams();
        if (!talking || ending || completed || remote == null || !remote.isVideoEnabled()) return;
        if (call.deferUpdate() != 0) return;
        CallParams reply = core.createCallParams(call);
        if (reply == null) {
            call.acceptUpdate(null);
            return;
        }
        // Camera theo ý người dùng (wantCamera), không theo cờ của Linphone; bên kia thêm video không tự bật camera.
        fillVideoParams(reply, wantCamera, sendsVideo(remote));
        syncCamera();
        boolean accepted = call.acceptUpdate(reply) == 0;
        trace(accepted ? "VIDEO_OFFER_ACCEPTED" : "VIDEO_OFFER_FAILED");
        owner.onSessionChanged();
    }

    /** Sau mỗi lần cuộc gọi về StreamsRunning: đồng bộ trạng thái video và xử lý việc đang chờ. */
    private void afterVideoUpdate() {
        if (!talking || ending || completed || active == null) return;
        videoUpdating = false;
        boolean negotiated = videoNegotiated();
        if (!negotiated) {
            if (videoRequested) {
                // Yêu cầu bật thất bại (không đàm phán được m=video): không còn muốn gửi, chỉ kết luận đã hạ về thoại.
                showTransient(MSG_NO_VIDEO);
                wantCamera = false;
            } else if (videoSeen) {
                // Bên kia đã tắt video giữa chừng: phải bấm lại để bật, không tự bật lại.
                wantCamera = false;
            }
            // Còn lại: ý muốn đang chờ re-INVITE chưa gửi, giữ nguyên để applyVideo xử lý.
        } else if (videoRequested && !sendsVideo(active.getRemoteParams())) {
            // Video vẫn đàm phán được nhưng bên kia không gửi hình về: không khẳng định gì về việc họ có xem hình hay không.
            showTransient(MSG_NO_REMOTE_VIDEO);
        }
        videoSeen = negotiated;
        videoRequested = false;
        // Mỗi lần về StreamsRunning, camera khớp đúng ý người dùng (không mở camera ngoài ý muốn).
        syncCamera();
        logVideo("streams_running");
        if (negotiated) handler.postDelayed(() -> logVideo("after_3s"), 3_000);
        if (pendingVideo) {
            pendingVideo = false;
            applyVideo(wantCamera);
        }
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

    /** Tắt hình: không còn yêu cầu nào đang chờ, gỡ cửa sổ khỏi Core. */
    private void videoStop() {
        wantCamera = false;
        pendingVideo = false;
        videoRequested = false;
        videoUpdating = false;
        videoSeen = false;
        if (core != null) core.setVideoCaptureEnabled(false);
        if (core != null) {
            core.setNativePreviewWindowId(null);
            core.setNativeVideoWindowId(null);
        }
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
        String next = text.isEmpty() ? networkLabel : networkLabel + " · Chất lượng: " + text;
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
                if (!switched) return;
                if (tls) {
                    handler.removeCallbacks(reconnect);
                    handler.postDelayed(reconnect, NETWORK_SETTLE_MS);
                } else if (NetworkStatus.cellularOnly(capabilities) && !completed && !ending) {
                    // Không gửi SIP/RTP thuần qua di động; chờ Wi-Fi nhà trở lại.
                    show("Đã rời Wi-Fi nhà. Kết nối lại Wi-Fi để tiếp tục.");
                }
            }

            @Override public void onLost(Network lost) {
                if (core == null) return;
                networkLabel = "Mất mạng";
                network = networkLabel;
                owner.onSessionChanged();
            }
        };
        context.getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(networkCallback, handler);
    }

    /** Wi-Fi ↔ di động hoặc mất luồng thoại: đăng ký lại và thương lượng lại media. */
    private void refreshAfterNetworkChange() {
        if (!live()) return;
        core.refreshRegisters();
        if (active == null || !talking || held) return;
        if (active.getState() == Call.State.StreamsRunning) {
            CallParams params = core.createCallParams(active);
            if (params != null) {
                // Giữ đúng ý người dùng (wantCamera), không theo cờ của Linphone: không tự bật camera.
                fillVideoParams(params, wantCamera, sendsVideo(active.getRemoteParams()));
                syncCamera();
                active.update(params);
            }
        } else if (active.getState() == Call.State.Updating) {
            // Đang thương lượng dở trên địa chỉ cũ: thử lại khi xong.
            handler.removeCallbacks(reconnect);
            handler.postDelayed(reconnect, 2_000);
        }
    }

    private void unwatchNetwork() {
        if (networkCallback == null) return;
        context.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networkCallback);
        networkCallback = null;
        handler.removeCallbacks(reconnect);
    }

    void end() {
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

    private void onCallEnded(Reason reason) {
        active = null;
        completed = true;
        awaitingAnswer = false;
        if (wakeId != null) CallAlerts.cancel(context, wakeId);
        String outcome = outgoing != null
                ? CallOutcome.outgoing(connectedAt != 0, ending, ringing, reason)
                : CallOutcome.incoming(connectedAt != 0, accepted);
        saveHistory(outcome);
        stopCallDisplay();
        status = CallOutcome.BUSY.equals(outcome) ? "Máy lẻ đang bận."
                : CallOutcome.NOBODY_ANSWERED.equals(outcome) ? "Không ai nghe máy."
                : "Cuộc gọi đã kết thúc.";
        if (!ending) {
            showClose = true;
            handler.postDelayed(this::close, 1_200);
        }
        owner.onSessionChanged();
    }

    private void stopCallDisplay() {
        talking = false;
        held = false;
        awaitingMedia = false;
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
