package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.util.Rational;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Chronometer;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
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
        historyNumber = outgoing;
        callStarted = System.currentTimeMillis();
        createCallScreen();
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
        if (wakeId != null) CallAlerts.cancel(this, wakeId);
        if (!decline && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.setText("Mở VoIP Server và cấp quyền micro trước khi nhận cuộc gọi.");
            return;
        }
        status.setText(decline ? "Đang gửi từ chối…" : "Đang kết nối tổng đài…");
        try {
            configureSip();
            handler.postDelayed(() -> {
                if (!completed && active == null) {
                    stopCore();
                    status.setText("Hết thời gian chờ. Kiểm tra Wi-Fi nhà hoặc VPN và gọi lại.");
                }
            }, outgoing == null ? remaining + 5_000 : 15_000);
        } catch (IllegalStateException error) {
            stopCore();
            status.setText("Không khởi tạo được SIP. Kiểm tra cấu hình VoIP Server.");
        }
    }

    private void createCallScreen() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff193451, 0xff101720, 0xff122a2d}));
        layout.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left + dp(18), safe.top + dp(10), safe.right + dp(18), safe.bottom + dp(10));
            return insets;
        });

        avatar = label(outgoing == null ? "☎" : outgoing, 36, 0xffd3edff);
        avatar.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        GradientDrawable circle = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff427a99, 0xff223954});
        circle.setShape(GradientDrawable.OVAL);
        circle.setStroke(dp(2), 0xff80bbcf);
        avatar.setBackground(circle);
        layout.addView(avatar, new LinearLayout.LayoutParams(dp(118), dp(118)));

        peer = label(outgoing == null ? "Cuộc gọi nội bộ" : "Máy lẻ " + outgoing, 26, 0xfff4f8fc);
        peer.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        layout.addView(peer, new LinearLayout.LayoutParams(-1, dp(55)));
        status = label("", 15, 0xffb9cfdf);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        layout.addView(status, new LinearLayout.LayoutParams(-1, -2));
        timer = new Chronometer(this);
        timer.setGravity(Gravity.CENTER);
        timer.setTextColor(0xff75e5b1);
        timer.setTextSize(23);
        timer.setVisibility(View.GONE);
        layout.addView(timer, new LinearLayout.LayoutParams(-1, dp(40)));

        controls = new LinearLayout(this);
        controls.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams controlRow = new LinearLayout.LayoutParams(-1, -2);
        controlRow.topMargin = dp(28);
        layout.addView(controls, controlRow);
        Button minimize = control("Thu nhỏ", 0xff294358, 0xfff4f8fc);
        minimize.setVisibility(View.GONE);
        minimize.setOnClickListener(view -> minimizeCall());
        Button end = control("Kết thúc", 0xffee5366, 0xff170e16);
        end.setOnClickListener(view -> finish());
        timer.setTag(minimize);
        setContentView(layout);
        layout.requestApplyInsets();
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(this);
        view.setGravity(Gravity.CENTER);
        view.setText(text);
        view.setTextColor(color);
        view.setTextSize(size);
        return view;
    }

    private Button control(String title, int color, int textColor) {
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
        controls.addView(button, size);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private boolean supportsMinimize() {
        return getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    private PictureInPictureParams pipParams(boolean autoEnter) {
        return new PictureInPictureParams.Builder()
                .setAspectRatio(new Rational(2, 1))
                .setAutoEnterEnabled(autoEnter)
                .build();
    }

    private void minimizeCall() {
        if (!talking) return;
        if (!supportsMinimize() || (!isInPictureInPictureMode()
                && !enterPictureInPictureMode(pipParams(true)))) moveTaskToBack(true);
    }

    @Override public void onPictureInPictureModeChanged(boolean inPip, Configuration configuration) {
        super.onPictureInPictureModeChanged(inPip, configuration);
        avatar.setVisibility(inPip ? View.GONE : View.VISIBLE);
        controls.setVisibility(inPip ? View.GONE : View.VISIBLE);
        status.setVisibility(inPip ? View.GONE : View.VISIBLE);
        peer.getLayoutParams().height = dp(inPip ? 32 : 55);
        peer.requestLayout();
    }

    private void showConnected() {
        if (talking) return;
        talking = true;
        connectedAt = SystemClock.elapsedRealtime();
        status.setText("Đang đàm thoại");
        timer.setBase(SystemClock.elapsedRealtime());
        timer.setVisibility(View.VISIBLE);
        timer.start();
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
        core = factory.createCore(null, null, getApplicationContext());
        if (core == null) throw new IllegalStateException();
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
        if (outgoing != null) {
            try (java.io.InputStream sound = getResources().openRawResource(R.raw.ringback)) {
                java.nio.file.Path file = getCacheDir().toPath().resolve("ringback.wav");
                java.nio.file.Files.copy(sound, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                core.setRingback(file.toString());
            } catch (java.io.IOException error) {
                android.util.Log.w("CallGiaDinh", "Could not prepare ringback sound");
            }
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
                if (state == RegistrationState.Ok) {
                    if (outgoing == null) {
                        status.setText(decline ? "Đang gửi từ chối…" : "Đã đăng ký. Đang nhận cuộc gọi…");
                    } else if (!dialStarted) {
                        dialStarted = true;
                        Address destination = factory.createAddress("sip:" + outgoing + "@" + host + route);
                        active = destination == null ? null : c.inviteAddress(destination);
                        status.setText(active == null ? "Không gọi được máy lẻ." : "Đang gọi " + outgoing + "…");
                    }
                }
                if (state == RegistrationState.Failed) status.setText("Đăng ký SIP thất bại. Kiểm tra mạng và mật khẩu.");
            }

            @Override public void onCallStateChanged(Core c, Call call, Call.State state, String message) {
                if (state == Call.State.IncomingReceived) {
                    CallParams remote = call.getRemoteParams();
                    if (active != null || remote == null || wakeId == null || !wakeId.equals(remote.getCustomHeader("X-VoIP-Call"))) {
                        call.decline(Reason.Declined);
                        return;
                    }
                    Address address = call.getRemoteAddress();
                    historyNumber = address == null ? "" : address.getUsername();
                    if (decline) {
                        int result = call.decline(Reason.Declined);
                        completed = true;
                        status.setText(result == 0 ? "Đã từ chối cuộc gọi." : "Không gửi được từ chối.");
                        saveHistory(result == 0 ? "Đã từ chối" : "Từ chối thất bại");
                        handler.postDelayed(AnswerActivity.this::finish, 1_500);
                        return;
                    }
                    active = call;
                    Address remoteAddress = call.getRemoteAddress();
                    String caller = remoteAddress == null ? null : remoteAddress.getUsername();
                    if (caller != null && caller.matches("[1-9][0-9]{2,5}")) {
                        peer.setText("Máy lẻ " + caller);
                        avatar.setText(caller);
                    }
                    if (call.accept() != 0) {
                        active = null;
                        status.setText("Không kết nối được cuộc gọi.");
                    }
                } else if (call.equals(active)) {
                    if (state == Call.State.OutgoingRinging) status.setText("Đang đổ chuông…");
                    if (state == Call.State.StreamsRunning) showConnected();
                    if (state == Call.State.End || state == Call.State.Error || state == Call.State.Released) {
                        active = null;
                        completed = true;
                        boolean busy = connectedAt == 0 && outgoing != null && call.getReason() == Reason.Busy;
                        saveHistory(busy ? "Máy lẻ đang bận" : connectedAt != 0 ? "Đã kết nối" : "Không kết nối");
                        talking = false;
                        hideActiveCall();
                        timer.stop();
                        if (supportsMinimize()) setPictureInPictureParams(pipParams(false));
                        ((View) timer.getTag()).setVisibility(View.GONE);
                        if (isInPictureInPictureMode()) handler.post(AnswerActivity.this::finish);
                        status.setText(busy ? "Máy lẻ đang bận." : "Cuộc gọi đã kết thúc.");
                        handler.post(AnswerActivity.this::stopCore);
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
        if (core.start() != 0) throw new IllegalStateException();
    }

    private void stopCore() {
        if (core == null) return;
        if (active != null) active.terminate();
        active = null;
        SipIndicator.setRegistered(core, false);
        core.stop();
        core = null;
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
        hideActiveCall();
        if (isFinishing() && callStarted != 0) saveHistory(connectedAt != 0 ? "Đã kết nối" : "Không kết nối");
        handler.removeCallbacksAndMessages(null);
        stopCore();
        super.onDestroy();
    }
}
