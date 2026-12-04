package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.app.AlertDialog;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ImageButton;
import com.bumptech.glide.Glide;
import android.app.PictureInPictureParams;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.util.Log;
import android.util.Rational;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Chronometer;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.linphone.core.Account;
import org.linphone.core.AccountParams;
import org.linphone.core.Address;
import org.linphone.core.Call;
import org.linphone.core.CallStats;
import org.linphone.core.GlobalState;
import org.linphone.core.CallParams;
import org.linphone.core.Core;
import org.linphone.core.CoreListenerStub;
import org.linphone.core.Factory;
import org.linphone.core.MediaEncryption;
import org.linphone.core.Reason;
import org.linphone.core.RegistrationState;
import org.linphone.core.Transports;

public class AnswerActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Core core;
    private Call active;
    private TextView status;
    private String wakeId;
    private String outgoing;
    private boolean decline;
    private boolean dialStarted;
    private boolean completed;
    private boolean talking;
    private boolean showingActiveCall;
    private String historyNumber;
    private boolean historySaved;
    private long callStarted;
    private long connectedAt;
    private TextView peer;
    private Chronometer timer;
    private LinearLayout controls;
    private TextView avatar;
    private FrameLayout avatarFrame;
    private ImageView avatarPhoto;
    private ImageButton speakerButton;
    private ImageButton micButton;
    private ImageButton endButton;
    private LinearLayout audioControls;
    private ImageButton routeButton;
    private CallAudioRoute audioRoute;
    private SipRegistrationDiagnostics sipDiagnostics;
    private AlertDialog callDialog;
    private AudioFocusRequest ringbackFocus;
    private boolean earlyMedia;
    private boolean awaitingAnswer;
    private ImageButton answerButton;
    private long setupStarted;
    private MediaPlayer ringback;
    private boolean answered;
    private boolean ending;
    private boolean awaitingMedia;
    private SharedPreferences cancellations;
    private final SharedPreferences.OnSharedPreferenceChangeListener cancelListener =
            (preferences, key) -> {
                if (wakeId != null && wakeId.equals(key) && CallAlerts.wasCancelled(this, wakeId)
                        && !completed && !ending) {
                    endCall();
                }
            };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if ("vn.vietphuong.voip.SHOW_ACTIVE_CALL".equals(getIntent().getAction())) {
            ActiveCallService.hide(this);
            finish();
            return;
        }
        decline = getIntent().getBooleanExtra("decline", false);
        outgoing = getIntent().getStringExtra("outgoing");
        wakeId = getIntent().getStringExtra("call");
        awaitingAnswer = outgoing == null && getIntent().getBooleanExtra("preview", false);
        historyNumber = outgoing;
        callStarted = System.currentTimeMillis();
        setupStarted = SystemClock.elapsedRealtime();
        traceSip("ONCREATE_ENTERED");
        createCallScreen();
        logFirstFrame();
        String caller = getIntent().getStringExtra("caller");
        if (outgoing == null && caller != null && caller.matches("[1-9][0-9]{2,5}")) showPeer(caller);
        long deadline = getIntent().getLongExtra("deadline", 0);
        long remaining = deadline - System.currentTimeMillis();
        if (outgoing != null && !outgoing.matches("[1-9][0-9]{2,5}")) {
            status.setText("Số máy lẻ không hợp lệ.");
            return;
        }
        if (outgoing == null && (wakeId == null || !wakeId.matches("[a-f0-9]{32}") || remaining <= 0)) {
            status.setText("Cuộc gọi đã hết thời gian chờ.");
            return;
        }
        if (wakeId != null) {
            if (!awaitingAnswer) CallAlerts.cancel(this, wakeId);
            cancellations = getSharedPreferences("call_cancellations", MODE_PRIVATE);
            cancellations.registerOnSharedPreferenceChangeListener(cancelListener);
            if (CallAlerts.wasCancelled(this, wakeId)) {
                status.setText("Người gọi đã kết thúc.");
                return;
            }
        }
        if (!decline && !awaitingAnswer && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.setText("Mở VoIP Server và cấp quyền micro trước khi nhận cuộc gọi.");
            return;
        }
        status.setText(awaitingAnswer ? "Cuộc gọi đến" : decline ? "Đang gửi từ chối…" : "Đang kết nối tổng đài…");
        try {
            traceSip("SIP_SETUP_STARTED");
            configureSip();
            handler.postDelayed(() -> {
                if (!completed && awaitingAnswer) {
                    declineIncoming();
                    finish();
                } else if (!completed && active == null) {
                    stopCore();
                    status.setText("Hết thời gian chờ. Kiểm tra Wi-Fi nhà hoặc VPN và gọi lại.");
                }
            }, outgoing == null ? remaining + 5_000 : 15_000);
        } catch (IllegalStateException error) {
            stopCore();
            status.setText("Không khởi tạo được SIP. Kiểm tra cấu hình VoIP Server.");
        }
    }

        /** Ghi mốc "màn hình đã hiện" đúng lúc khung hình đầu tiên sắp được vẽ, tức sau khi onCreate chạy xong. */
    private void logFirstFrame() {
        final boolean preview = awaitingAnswer;
        final View root = getWindow().getDecorView();
        root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                root.getViewTreeObserver().removeOnPreDrawListener(this);
                if (outgoing != null) traceSip("OUTGOING_SCREEN_OPENED");
                if (wakeId != null && wakeId.matches("[a-f0-9]{32}")) {
                    Log.i("CallGiaDinh", "CALL_SCREEN_OPENED call=" + wakeId + " preview=" + preview);
                }
                return true;
            }
        });
    }

    private void createCallScreen() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff193451, 0xff101720, 0xff122a2d}));
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT < 30) {
                view.setPadding(insets.getSystemWindowInsetLeft() + dp(18), insets.getSystemWindowInsetTop() + dp(10),
                        insets.getSystemWindowInsetRight() + dp(18), insets.getSystemWindowInsetBottom() + dp(10));
                return insets;
            }
            android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left + dp(18), safe.top + dp(10), safe.right + dp(18), safe.bottom + dp(10));
            return insets;
        });

        setVolumeControlStream(AudioManager.STREAM_VOICE_CALL);
        audioRoute = new CallAudioRoute(this, this::updateAudioControls);

        avatar = label(outgoing == null ? "☎" : outgoing, 36, 0xffd3edff);
        avatar.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        GradientDrawable circle = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff427a99, 0xff223954});
        circle.setShape(GradientDrawable.OVAL);
        circle.setStroke(dp(2), 0xff80bbcf);
        avatarFrame = new FrameLayout(this);
        avatarFrame.setBackground(circle);
        avatarFrame.setClipToOutline(true);
        avatarFrame.addView(avatar, new FrameLayout.LayoutParams(-1, -1));
        avatarPhoto = new ImageView(this);
        avatarPhoto.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatarPhoto.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        avatarFrame.addView(avatarPhoto, new FrameLayout.LayoutParams(-1, -1));
        layout.addView(avatarFrame, new LinearLayout.LayoutParams(dp(118), dp(118)));

        peer = label(outgoing == null ? "Cuộc gọi nội bộ" : "Máy lẻ " + outgoing, 26, 0xfff4f8fc);
        peer.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        layout.addView(peer, new LinearLayout.LayoutParams(-1, dp(55)));
        if (outgoing != null && outgoing.matches("[1-9][0-9]{2,5}")) showPeer(outgoing);
        status = label("", 15, 0xffb9cfdf);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        layout.addView(status, new LinearLayout.LayoutParams(-1, -2));
        timer = new Chronometer(this);
        timer.setGravity(Gravity.CENTER);
        timer.setTextColor(0xff75e5b1);
        timer.setTextSize(23);
        timer.setVisibility(View.GONE);
        layout.addView(timer, new LinearLayout.LayoutParams(-1, dp(40)));

        audioControls = new LinearLayout(this);
        audioControls.setGravity(Gravity.CENTER);
        audioControls.setVisibility(View.GONE);
        layout.addView(audioControls, new LinearLayout.LayoutParams(-1, -2));
        speakerButton = icon(audioControls, R.drawable.ic_call_speaker, "Bật loa ngoài", 0xff294358);
        speakerButton.setOnClickListener(view -> audioRoute.toggleSpeaker());
        micButton = icon(audioControls, R.drawable.ic_call_mic, "Tắt mic", 0xff294358);
        micButton.setOnClickListener(view -> {
            if (active == null || ending) return;
            active.setMicrophoneMuted(!active.getMicrophoneMuted());
            updateAudioControls();
        });

        routeButton = icon(audioControls, R.drawable.ic_call_route, "Chọn nguồn âm thanh", 0xff294358);
        routeButton.setOnClickListener(view -> callDialog = audioRoute.showPicker());
        ImageButton keypad = icon(audioControls, R.drawable.ic_call_keypad, "Bàn phím DTMF", 0xff294358);
        keypad.setOnClickListener(view -> showDtmf());

        controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams controlRow = new LinearLayout.LayoutParams(-1, -2);
        controlRow.topMargin = dp(28);
        layout.addView(controls, controlRow);
        Button minimize = control(controls, "Thu nhỏ", 0xff294358, 0xfff4f8fc);
        minimize.setVisibility(View.GONE);
        minimize.setOnClickListener(view -> minimizeCall());
        answerButton = icon(controls, R.drawable.ic_call_answer, "Nghe máy", 0xff188455);
        answerButton.setVisibility(awaitingAnswer ? View.VISIBLE : View.GONE);
        answerButton.setOnClickListener(view -> answerIncoming());
        endButton = icon(controls, R.drawable.ic_call_end, awaitingAnswer ? "Từ chối" : "Kết thúc", 0xffcc3249);
        endButton.setOnClickListener(view -> {
            if (awaitingAnswer) declineIncoming();
            else endCall();
        });
        timer.setTag(minimize);
        setContentView(layout);
        layout.requestApplyInsets();
    }

    private void showPeer(String number) {
        try (PhoneBook book = new PhoneBook(this)) {
            PhoneBook.Contact contact = book.contact(number);
            peer.setText(contact == null ? "Máy lẻ " + number : contact.name);
            avatar.setText(number);
            if (contact != null && !contact.avatar.isEmpty()) {
                Glide.with(this).load(Uri.parse(contact.avatar)).centerCrop().dontAnimate().into(avatarPhoto);
            }
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!awaitingAnswer || wakeId == null || !wakeId.equals(intent.getStringExtra("call"))
                || intent.getBooleanExtra("preview", false) || completed || ending) return;
        if (intent.getBooleanExtra("decline", false)) declineIncoming();
        else answerIncoming();
    }

    private void answerIncoming() {
        if (!awaitingAnswer || completed || ending) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.setText("Mở Call Gia đình và cấp quyền micro.");
            return;
        }
        awaitingAnswer = false;
        CallAlerts.cancel(this, wakeId);
        answerButton.setVisibility(View.GONE);
        describe(endButton, "Kết thúc");
        Log.i("CallGiaDinh", "ANSWER_TAPPED call=" + wakeId);
        status.setText("Đang kết nối cuộc gọi…");
        if (active != null) acceptIncoming(active);
    }

    private void acceptIncoming(Call call) {
        traceSip("SIP_ACCEPT_CALLED");
        if (call.accept() != 0) status.setText("Không kết nối được cuộc gọi.");
    }

    private void declineIncoming() {
        awaitingAnswer = false;
        decline = true;
        CallAlerts.cancel(this, wakeId);
        answerButton.setVisibility(View.GONE);
        endButton.setImageResource(R.drawable.ic_call_close);
        describe(endButton, "Đóng");
        status.setText("Đang gửi từ chối…");
        if (active == null) return;
        Call pending = active;
        active = null;
        int result = pending.decline(Reason.Declined);
        completed = true;
        saveHistory(result == 0 ? "Đã từ chối" : "Từ chối thất bại");
        handler.postDelayed(this::finish, 1_200);
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(this);
        view.setGravity(Gravity.CENTER);
        view.setText(text);
        view.setTextColor(color);
        view.setTextSize(size);
        return view;
    }

    private Button control(LinearLayout row, String title, int color, int textColor) {
        Button button = new Button(this);
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(26));
        button.setBackground(background);
        button.setText(title);
        button.setAllCaps(false);
        button.setTextColor(textColor);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(54), 1);
        size.setMargins(dp(5), 0, dp(5), 0);
        row.addView(button, size);
        return button;
    }

    private ImageButton icon(LinearLayout row, int image, String title, int color) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(image);
        describe(button, title);
        tintControl(button, color);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(54), dp(54));
        size.setMargins(dp(5), 0, dp(5), 0);
        row.addView(button, size);
        return button;
    }

    private void tintControl(ImageButton button, int color) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setShape(GradientDrawable.OVAL);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x55ffffff), background, null));
    }

    private void describe(ImageButton button, String title) {
        button.setContentDescription(title);
        button.setTooltipText(title);
    }

    private void showDtmf() {
        if (!talking || ending || active == null) return;
        LinearLayout digits = new LinearLayout(this);
        digits.setOrientation(LinearLayout.VERTICAL);
        String keys = "123456789*0#";
        for (int rowIndex = 0; rowIndex < 4; rowIndex++) {
            LinearLayout row = new LinearLayout(this);
            digits.addView(row);
            for (int column = 0; column < 3; column++) {
                char digit = keys.charAt(rowIndex * 3 + column);
                Button button = new Button(this);
                button.setText(String.valueOf(digit));
                row.addView(button, new LinearLayout.LayoutParams(0, dp(52), 1));
                button.setOnClickListener(view -> {
                    if (talking && !ending && active != null) active.sendDtmf(digit);
                });
            }
        }
        callDialog = new AlertDialog.Builder(this).setTitle("Bàn phím DTMF").setView(digits)
                .setNegativeButton("Đóng", null).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private boolean supportsMinimize() {
        return getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    private PictureInPictureParams pipParams(boolean autoEnter) {
        PictureInPictureParams.Builder params = new PictureInPictureParams.Builder()
                .setAspectRatio(new Rational(2, 1));
        if (Build.VERSION.SDK_INT >= 31) params.setAutoEnterEnabled(autoEnter);
        return params.build();
    }

    private void minimizeCall() {
        if (!talking) return;
        if (!supportsMinimize() || (!isInPictureInPictureMode()
                && !enterPictureInPictureMode(pipParams(true)))) moveTaskToBack(true);
    }

    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (Build.VERSION.SDK_INT < 31 && talking && supportsMinimize() && !isInPictureInPictureMode()) {
            enterPictureInPictureMode(pipParams(false));
        }
    }

    @Override public void onPictureInPictureModeChanged(boolean inPip, Configuration configuration) {
        super.onPictureInPictureModeChanged(inPip, configuration);
        avatarFrame.setVisibility(inPip ? View.GONE : View.VISIBLE);
        controls.setVisibility(inPip ? View.GONE : View.VISIBLE);
        audioControls.setVisibility(!inPip && talking && !ending ? View.VISIBLE : View.GONE);
        status.setVisibility(inPip ? View.GONE : View.VISIBLE);
        peer.getLayoutParams().height = dp(inPip ? 32 : 55);
        peer.requestLayout();
    }

    private void showConnected() {
        if (talking || ending || completed) return;
        talking = true;
        connectedAt = SystemClock.elapsedRealtime();
        status.setText("Đang đàm thoại");
        timer.setBase(connectedAt);
        timer.setVisibility(View.VISIBLE);
        timer.start();
        audioControls.setVisibility(isInPictureInPictureMode() ? View.GONE : View.VISIBLE);
        audioRoute.start(core, active);
        updateAudioControls();
        awaitingMedia = true;
        handler.post(this::sampleFirstRtp);
        handler.postDelayed(this::checkAudio, 5_000);
        showingActiveCall = true;
        ActiveCallService.show(this, peer.getText().toString(), System.currentTimeMillis());
        ((View) timer.getTag()).setVisibility(View.VISIBLE);
        if (supportsMinimize()) {
            setPictureInPictureParams(pipParams(true));
        }
    }

    private void configureSip() {
        SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String host = preferences.getString("host", "");
        boolean tls = preferences.getBoolean("sip_tls", false);
        String route = tls ? ":5061;transport=tls" : ":5060;transport=udp";
        String number = preferences.getString("extension", "");
        String password = preferences.getString("password", "");
        Factory factory = Factory.instance();
        traceSip("SIP_FACTORY_READY");
        if (preferences.getBoolean(SipRegistrationDiagnostics.PREFERENCE, false)) {
            sipDiagnostics = SipRegistrationDiagnostics.start(factory, wakeId == null ? "-" : wakeId);
        }
        core = factory.createCore(null, null, getApplicationContext());
        if (core == null) throw new IllegalStateException();
        boolean overrideDns = preferences.getBoolean(SipRegistrationDiagnostics.DNS_OVERRIDE_PREFERENCE, false);
        if (overrideDns) core.setDnsServersApp(new String[]{"1.1.1.1"});
        if (sipDiagnostics != null) sipDiagnostics.recordDnsPolicy(overrideDns);
        traceSip("SIP_CORE_CREATED");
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
            core.getConfig().setBool("sound", "use_native_ringing", false);
            core.setRing(null);
            core.setRingDuringIncomingEarlyMedia(false);
        }
        core.setVideoCaptureEnabled(false);
        core.setVideoDisplayEnabled(false);
        core.addListener(new CoreListenerStub() {
            @Override public void onAccountRegistrationStateChanged(Core c, Account account,
                    RegistrationState state, String message) {
                if (state == RegistrationState.Ok) SipIndicator.setRegistered(c, true);
                else if (state == RegistrationState.Failed || state == RegistrationState.Cleared) {
                    SipIndicator.setRegistered(c, false);
                }
                if (ending || completed) return;
                if (state == RegistrationState.Progress) traceSip("SIP_REGISTER_PROGRESS");
                if (state == RegistrationState.Ok) {
                    traceSip("SIP_REGISTERED");
                    finishSipDiagnostics("registered");
                    if (outgoing == null) {
                        if (!awaitingAnswer) status.setText(decline ? "Đang gửi từ chối…" : "Đã đăng ký. Đang nhận cuộc gọi…");
                    } else if (!dialStarted) {
                        dialStarted = true;
                        Address destination = factory.createAddress("sip:" + outgoing + "@" + host + route);
                        if (destination != null) traceSip("SIP_INVITE_REQUESTED");
                        active = destination == null ? null : c.inviteAddress(destination);
                        status.setText(active == null ? "Không gọi được máy lẻ." : "Đang gọi " + outgoing + "…");
                    }
                }
                if (state == RegistrationState.Failed) {
                    traceSip("SIP_REGISTER_FAILED");
                    finishSipDiagnostics("registration_failed");
                    status.setText("Đăng ký SIP thất bại. Kiểm tra mạng và mật khẩu.");
                }
            }

            @Override public void onCallStateChanged(Core c, Call call, Call.State state, String message) {
                if (state == Call.State.IncomingReceived) {
                    if (ending || completed) {
                        call.decline(Reason.Declined);
                        return;
                    }
                    CallParams remote = call.getRemoteParams();
                    if (active != null || remote == null || wakeId == null || !wakeId.equals(remote.getCustomHeader("X-VoIP-Call"))) {
                        call.decline(Reason.Declined);
                        return;
                    }
                    Address address = call.getRemoteAddress();
                    historyNumber = address == null ? "" : address.getUsername();
                    active = call;
                    traceSip("SIP_INVITE_RECEIVED");
                    Address remoteAddress = call.getRemoteAddress();
                    String caller = remoteAddress == null ? null : remoteAddress.getUsername();
                    if (caller != null && caller.matches("[1-9][0-9]{2,5}")) {
                        showPeer(caller);
                    }
                    if (decline) declineIncoming();
                    else if (!awaitingAnswer) acceptIncoming(call);
                } else if (call.equals(active) || (active == null && outgoing != null && dialStarted
                        && state == Call.State.OutgoingInit)) {
                    if (active == null) active = call;
                    if (state == Call.State.OutgoingRinging && !ending && !earlyMedia && !answered) {
                        status.setText("Đang đổ chuông…");
                        traceSip("SIP_OUTGOING_RINGING");
                        startRingback();
                    } else if (state == Call.State.OutgoingEarlyMedia && !ending) {
                        earlyMedia = true;
                        stopRingback();
                        status.setText("Đang chờ nghe máy…");
                    } else if (state == Call.State.Connected && !ending) {
                        answered = true;
                        traceSip("SIP_CONNECTED");
                        stopRingback();
                        status.setText("Đang thiết lập âm thanh…");
                    } else if (state == Call.State.StreamsRunning && answered) {
                        showConnected();
                    } else if (state == Call.State.End || state == Call.State.Error
                            || state == Call.State.Released) {
                        onCallEnded(call.getReason());
                    }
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
        traceSip("SIP_CORE_START_REQUESTED");
        if (core.start() != 0) throw new IllegalStateException();
        traceSip("SIP_CORE_STARTED");
    }

    private void startRingback() {
        if (ringback != null) return;
        AudioManager audio = getSystemService(AudioManager.class);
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
        ringback = MediaPlayer.create(this, R.raw.ringback, attributes, 0);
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
            getSystemService(AudioManager.class).abandonAudioFocusRequest(ringbackFocus);
            ringbackFocus = null;
        }
    }

    private void clearAudioRoute() {
        if (callDialog != null) {
            callDialog.dismiss();
            callDialog = null;
        }
        if (audioRoute != null) audioRoute.close();
    }

    private void updateAudioControls() {
        if (!talking || active == null || ending) return;
        boolean muted = active.getMicrophoneMuted();
        boolean speaker = audioRoute.speaker();
        micButton.setImageResource(muted ? R.drawable.ic_call_mute : R.drawable.ic_call_mic);
        describe(micButton, muted ? "Mở mic (đang tắt)" : "Tắt mic (đang mở)");
        describe(speakerButton, speaker ? "Tắt loa ngoài (đang bật)" : "Bật loa ngoài");
        describe(routeButton, "Chọn nguồn âm thanh · " + audioRoute.currentLabel());
        tintControl(micButton, muted ? 0xff176b81 : 0xff294358);
        speakerButton.setColorFilter(speaker ? 0xff59e694 : 0xffffffff);
        tintControl(speakerButton, speaker ? 0xff244c3e : 0xff294358);
    }

    private void traceSip(String phase) {
        Log.i("CallGiaDinh", phase + " call=" + (wakeId == null ? "-" : wakeId)
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - setupStarted));
    }

    private void sampleFirstRtp() {
        if (!awaitingMedia || active == null || ending || completed
                || SystemClock.elapsedRealtime() - connectedAt >= 5_000) return;
        CallStats stats = active.getAudioStats();
        if (stats != null && stats.getRtpPacketRecv() > 0) {
            traceSip("SIP_RTP_FIRST_OBSERVED");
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
            status.setText("Đang đàm thoại");
            awaitingMedia = false;
            return;
        }
        Log.w("CallGiaDinh", "SIP audio has no inbound RTP; sent="
                + (stats == null ? 0 : stats.getRtpPacketSent()));
        status.setText("Đã kết nối · Chưa nhận luồng âm thanh");
        handler.postDelayed(this::checkAudio, 10_000);
    }

    private void endCall() {
        if (ending) return;
        if (completed || core == null) {
            finish();
            return;
        }
        ending = true;
        endButton.setEnabled(false);
        answerButton.setVisibility(View.GONE);
        if (wakeId != null) CallAlerts.cancel(this, wakeId);
        stopCallDisplay();
        status.setText("Đang kết thúc…");
        if (active != null) active.terminate();
        handler.postDelayed(() -> {
            stopCore();
            finish();
        }, 1_200);
    }

    private void onCallEnded(Reason reason) {
        active = null;
        completed = true;
        awaitingAnswer = false;
        answerButton.setVisibility(View.GONE);
        if (wakeId != null) CallAlerts.cancel(this, wakeId);
        boolean busy = connectedAt == 0 && outgoing != null && reason == Reason.Busy;
        saveHistory(busy ? "Máy lẻ đang bận" : connectedAt != 0 ? "Đã kết nối" : "Không kết nối");
        stopCallDisplay();
        status.setText(busy ? "Máy lẻ đang bận." : "Cuộc gọi đã kết thúc.");
        if (ending) return;
        endButton.setImageResource(R.drawable.ic_call_close);
        describe(endButton, "Đóng");
        if (isInPictureInPictureMode()) handler.post(this::finish);
        handler.postDelayed(() -> {
            stopCore();
            finish();
        }, 1_200);
    }

    private void stopCallDisplay() {
        boolean wasTalking = talking;
        talking = false;
        awaitingMedia = false;
        stopRingback();
        clearAudioRoute();
        hideActiveCall();
        timer.stop();
        audioControls.setVisibility(View.GONE);
        ((View) timer.getTag()).setVisibility(View.GONE);
        if (wasTalking && supportsMinimize()) setPictureInPictureParams(pipParams(false));
    }

    private void finishSipDiagnostics(String reason) {
        if (sipDiagnostics == null) return;
        sipDiagnostics.finish(reason);
        sipDiagnostics = null;
    }

    private void stopCore() {
        finishSipDiagnostics("core_stopped");
        Core closing = core;
        if (closing == null) return;
        core = null;
        Call call = active;
        active = null;
        if (call != null && !ending) call.terminate();
        SipIndicator.setRegistered(closing, false);
        closing.stopAsync();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (closing.getGlobalState() != GlobalState.Off) closing.stop();
        }, 4_000);
    }

    private void saveHistory(String outcome) {
        if (historySaved || (outgoing == null && historyNumber == null)) return;
        historySaved = true;
        try (PhoneBook book = new PhoneBook(this)) {
            long seconds = connectedAt == 0 ? 0 : (SystemClock.elapsedRealtime() - connectedAt) / 1000;
            book.log(historyNumber, outgoing == null, callStarted, seconds, outcome);
        }
    }

    private void hideActiveCall() {
        if (!showingActiveCall) return;
        showingActiveCall = false;
        ActiveCallService.hide(this);
    }

    @Override public void onDestroy() {
        if (cancellations != null) cancellations.unregisterOnSharedPreferenceChangeListener(cancelListener);
        stopRingback();
        clearAudioRoute();
        hideActiveCall();
        if (isFinishing() && callStarted != 0) saveHistory(connectedAt != 0 ? "Đã kết nối" : "Không kết nối");
        handler.removeCallbacksAndMessages(null);
        stopCore();
        super.onDestroy();
    }
}
