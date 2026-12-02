package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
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

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(32, 48, 32, 32);
        status = new TextView(this);
        status.setTextSize(23);
        layout.addView(status);
        Button end = new Button(this);
        end.setText("Kết thúc");
        end.setOnClickListener(view -> finish());
        layout.addView(end);
        setContentView(layout);

        decline = getIntent().getBooleanExtra("decline", false);
        outgoing = getIntent().getStringExtra("outgoing");
        wakeId = getIntent().getStringExtra("call");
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

    private void configureSip() {
        SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        String host = preferences.getString("host", "");
        String number = preferences.getString("extension", "");
        String password = preferences.getString("password", "");
        Factory factory = Factory.instance();
        core = factory.createCore(null, null, getApplicationContext());
        if (core == null) throw new IllegalStateException();
        Transports transports = factory.createTransports();
        transports.setUdpPort(-1);
        transports.setTcpPort(0);
        transports.setTlsPort(0);
        core.setTransports(transports);
        core.setVideoCaptureEnabled(false);
        core.setVideoDisplayEnabled(false);
        core.addListener(new CoreListenerStub() {
            @Override public void onAccountRegistrationStateChanged(Core c, Account account,
                    RegistrationState state, String message) {
                if (state == RegistrationState.Ok) {
                    if (outgoing == null) {
                        status.setText(decline ? "Đang gửi từ chối…" : "Đã đăng ký. Đang nhận cuộc gọi…");
                    } else if (!dialStarted) {
                        dialStarted = true;
                        Address destination = factory.createAddress("sip:" + outgoing + "@" + host);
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
                    if (decline) {
                        int result = call.decline(Reason.Declined);
                        completed = true;
                        status.setText(result == 0 ? "Đã từ chối cuộc gọi." : "Không gửi được từ chối.");
                        handler.postDelayed(AnswerActivity.this::finish, 1_500);
                        return;
                    }
                    active = call;
                    if (call.accept() != 0) {
                        active = null;
                        status.setText("Không kết nối được cuộc gọi.");
                    }
                } else if (call.equals(active)) {
                    if (state == Call.State.StreamsRunning) status.setText("Đang đàm thoại");
                    if (state == Call.State.End || state == Call.State.Error || state == Call.State.Released) {
                        active = null;
                        completed = true;
                        status.setText("Cuộc gọi đã kết thúc.");
                        handler.post(AnswerActivity.this::stopCore);
                    }
                }
            }
        });
        Address identity = factory.createAddress("sip:" + number + "@" + host);
        Address server = factory.createAddress("sip:" + host + ":5060;transport=udp");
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
        core.stop();
        core = null;
    }

    @Override public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        stopCore();
        super.onDestroy();
    }
}
