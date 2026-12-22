package vn.vietphuong.voip;

import android.app.PictureInPictureParams;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.util.Rational;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Chronometer;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import com.bumptech.glide.Glide;
import com.google.android.material.button.MaterialButton;

/** Màn hình cuộc gọi. Cuộc gọi thật nằm trong ActiveCallService; đóng màn hình không làm mất Core. */
public class AnswerActivity extends AppCompatActivity implements ActiveCallService.Screen {
    static final String ACTION_SHOW = "vn.vietphuong.voip.SHOW_ACTIVE_CALL";

    private ActiveCallService service;
    private boolean bound;
    private CallSession.Request pending;
    private View root;
    private View avatarArea;
    private PulseView pulse;
    private TextView initial;
    private ImageView photo;
    private TextView network;
    private TextView peer;
    private TextView status;
    private Chronometer timer;
    private View audio;
    private View actions;
    private MaterialButton mic;
    private MaterialButton speaker;
    private MaterialButton hold;
    private MaterialButton minimize;
    private MaterialButton answer;
    private MaterialButton end;
    private String loadedAvatar = "";
    private boolean pipReady;
    private View extras;
    private MaterialButton route;
    private android.app.AlertDialog dialog;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((ActiveCallService.Local) binder).service();
            service.attach(AnswerActivity.this);
            CallSession.Request request = pending;
            pending = null;
            if (request != null) service.handle(request);
            // Phiên đã kết thúc trong lúc màn hình bị đóng.
            if (service.session() == null) finish();
            else render();
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        createCallScreen();
        // Chỉ xử lý yêu cầu ở lần mở đầu; dựng lại màn hình thì gắn vào phiên đang có, không gọi lại.
        if (state == null && !ACTION_SHOW.equals(getIntent().getAction())) {
            pending = CallSession.Request.from(getIntent(), SystemClock.elapsedRealtime());
            trace("ONCREATE_ENTERED", pending);
            logFirstFrame(pending);
        }
        bound = bindService(new Intent(this, ActiveCallService.class), connection, Context.BIND_AUTO_CREATE);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                CallSession session = session();
                // Đang đàm thoại: thu nhỏ để tránh bấm nhầm làm rớt máy. Chưa kết nối: hủy như trước.
                if (session != null && session.talking) {
                    minimizeCall();
                    return;
                }
                if (session != null) session.end();
                finish();
            }
        });
    }

    private CallSession session() {
        return service == null ? null : service.session();
    }

    private void createCallScreen() {
        setContentView(R.layout.activity_call);
        setVolumeControlStream(android.media.AudioManager.STREAM_VOICE_CALL);
        root = findViewById(R.id.call_root);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT < 30) {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
                return insets.consumeSystemWindowInsets();
            }
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });
        avatarArea = findViewById(R.id.call_avatar_area);
        pulse = findViewById(R.id.call_pulse);
        initial = findViewById(R.id.call_initial);
        photo = findViewById(R.id.call_photo);
        network = findViewById(R.id.call_network);
        peer = findViewById(R.id.call_peer);
        status = findViewById(R.id.call_status);
        timer = findViewById(R.id.call_timer);
        audio = findViewById(R.id.call_audio);
        actions = findViewById(R.id.call_actions);
        mic = findViewById(R.id.call_mic);
        speaker = findViewById(R.id.call_speaker);
        hold = findViewById(R.id.call_hold);
        minimize = findViewById(R.id.call_minimize);
        answer = findViewById(R.id.call_answer);
        end = findViewById(R.id.call_end);
        android.graphics.drawable.GradientDrawable circle = new android.graphics.drawable.GradientDrawable();
        circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        circle.setColor(getColor(R.color.app_primary_container));
        initial.setBackground(circle);
        mic.setOnClickListener(view -> {
            if (session() != null) session().toggleMic();
        });
        speaker.setOnClickListener(view -> {
            if (session() != null) session().toggleSpeaker();
        });
        hold.setOnClickListener(view -> {
            if (session() != null) session().toggleHold();
        });
        minimize.setOnClickListener(view -> minimizeCall());
        answer.setOnClickListener(view -> {
            if (session() != null) session().answer();
        });
        end.setOnClickListener(view -> {
            CallSession session = session();
            if (session == null) finish();
            else if (session.awaitingAnswer) session.declineIncoming();
            else session.end();
        });
        extras = findViewById(R.id.call_extras);
        route = findViewById(R.id.call_route);
        route.setOnClickListener(view -> {
            if (session() != null) dialog = session().showAudioPicker(this);
        });
        findViewById(R.id.call_keypad).setOnClickListener(view -> showDtmf());
        root.requestApplyInsets();
    }

    @Override public void render() {
        CallSession session = session();
        if (session == null) return;
        peer.setText(session.peerName);
        String name = session.peerName.trim();
        initial.setText(name.startsWith("Máy lẻ") ? session.peerNumber : name.isEmpty() ? "?"
                : new String(Character.toChars(Character.toUpperCase(name.codePointAt(0)))));
        if (!session.avatar.equals(loadedAvatar)) {
            loadedAvatar = session.avatar;
            if (loadedAvatar.isEmpty()) Glide.with(this).clear(photo);
            else Glide.with(this).load(Uri.parse(loadedAvatar)).centerCrop().dontAnimate().into(photo);
        }
        status.setText(session.status);
        network.setText(session.network);
        boolean pip = isInPictureInPictureMode();
        boolean talking = session.talking && !session.ending;
        if (talking) {
            if (timer.getVisibility() != View.VISIBLE) {
                timer.setBase(session.connectedAt);
                timer.setVisibility(View.VISIBLE);
                timer.start();
            }
        } else {
            timer.stop();
            if (session.connectedAt == 0) timer.setVisibility(View.GONE);
        }
        pulse.setPulsing(!pip && !session.talking && session.live());
        audio.setVisibility(!pip && talking ? View.VISIBLE : View.GONE);
        minimize.setVisibility(!pip && talking ? View.VISIBLE : View.GONE);
        extras.setVisibility(!pip && talking ? View.VISIBLE : View.GONE);
        if (!talking) dismissDialog();
        if (talking) {
            toggle(mic, session.micMuted(), session.micMuted() ? "Mở mic" : "Tắt mic");
            toggle(speaker, session.speakerOn(), session.speakerOn() ? "Tắt loa" : "Loa ngoài");
            route.setContentDescription("Chọn nguồn âm thanh · " + session.audioRouteLabel());
            toggle(hold, session.held, session.held ? "Tiếp tục" : "Giữ máy");
        }
        answer.setVisibility(session.awaitingAnswer ? View.VISIBLE : View.GONE);
        end.setText(session.awaitingAnswer ? "Từ chối" : session.showClose ? "Đóng" : "Kết thúc");
        end.setEnabled(!session.ending);
        if (pipReady != talking && supportsMinimize()) {
            pipReady = talking;
            setPictureInPictureParams(pipParams(talking));
        }
        if (pip && session.completed) finish();
    }

    private void showDtmf() {
        CallSession session = session();
        if (session == null || !session.talking) return;
        android.widget.GridLayout digits = new android.widget.GridLayout(this);
        digits.setColumnCount(3);
        for (char digit : "123456789*0#".toCharArray()) {
            android.widget.Button button = new android.widget.Button(this);
            button.setText(String.valueOf(digit));
            button.setTextSize(24);
            android.widget.GridLayout.LayoutParams size = new android.widget.GridLayout.LayoutParams(
                    android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED),
                    android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f));
            size.width = 0;
            size.height = Math.round(56 * getResources().getDisplayMetrics().density);
            digits.addView(button, size);
            button.setOnClickListener(view -> {
                if (session() != null) session().sendDtmf(digit);
            });
        }
        dialog = new android.app.AlertDialog.Builder(this).setTitle("Bàn phím DTMF").setView(digits)
                .setNegativeButton("Đóng", null).show();
    }

    private void dismissDialog() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private void toggle(MaterialButton button, boolean on, String text) {
        button.setText(text);
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                getColor(on ? R.color.app_primary : R.color.app_surface_variant)));
        int ink = getColor(on ? R.color.app_on_primary : R.color.app_on_surface);
        button.setTextColor(ink);
        button.setIconTint(android.content.res.ColorStateList.valueOf(ink));
    }

    @Override public void close() {
        // Từ chối từ thông báo hoặc kết thúc bình thường đều đóng màn hình.
        if (!isFinishing()) finish();
    }

    private void trace(String phase, CallSession.Request request) {
        Log.i("CallGiaDinh", phase + " call=" + (request.wakeId == null ? "-" : request.wakeId)
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - request.setupStarted));
    }

    /** Ghi mốc "màn hình đã hiện" đúng lúc khung hình đầu tiên sắp được vẽ, tức sau khi onCreate chạy xong. */
    private void logFirstFrame(CallSession.Request request) {
        final View decor = getWindow().getDecorView();
        decor.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                decor.getViewTreeObserver().removeOnPreDrawListener(this);
                if (request.outgoing != null) trace("OUTGOING_SCREEN_OPENED", request);
                if (request.wakeId != null && request.wakeId.matches("[a-f0-9]{32}")) {
                    Log.i("CallGiaDinh", "CALL_SCREEN_OPENED call=" + request.wakeId + " preview=" + request.preview);
                }
                return true;
            }
        });
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (ACTION_SHOW.equals(intent.getAction())) return;
        CallSession.Request request = CallSession.Request.from(intent, SystemClock.elapsedRealtime());
        setIntent(intent);
        if (service == null) pending = request;
        else service.handle(request);
        render();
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
        CallSession session = session();
        if (session == null || !session.talking) return;
        if (!supportsMinimize() || (!isInPictureInPictureMode()
                && !enterPictureInPictureMode(pipParams(true)))) moveTaskToBack(true);
    }

    /** Android 10/11 không tự vào PiP khi về màn hình chính. */
    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        CallSession session = session();
        if (Build.VERSION.SDK_INT < 31 && session != null && session.talking && supportsMinimize()
                && !isInPictureInPictureMode()) {
            enterPictureInPictureMode(pipParams(false));
        }
    }

    @Override public void onPictureInPictureModeChanged(boolean inPip, Configuration configuration) {
        super.onPictureInPictureModeChanged(inPip, configuration);
        avatarArea.setVisibility(inPip ? View.GONE : View.VISIBLE);
        actions.setVisibility(inPip ? View.GONE : View.VISIBLE);
        status.setVisibility(inPip ? View.GONE : View.VISIBLE);
        network.setVisibility(inPip ? View.GONE : View.VISIBLE);
        peer.setTextSize(inPip ? 18 : 30);
        render();
    }

    @Override public void onDestroy() {
        dismissDialog();
        CallSession session = session();
        // Người dùng đóng màn hình báo lỗi: dọn phiên không còn hoạt động.
        if (isFinishing() && session != null && !session.live() && !session.ending && !session.completed) {
            session.close();
        }
        if (service != null) {
            service.detach(this);
        }
        if (bound) unbindService(connection);
        bound = false;
        super.onDestroy();
    }
}
