package vn.vietphuong.voip;

import android.Manifest;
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
import android.provider.Settings;
import android.util.Log;
import android.util.Rational;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Chronometer;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.content.res.AppCompatResources;
import com.bumptech.glide.Glide;
import com.google.android.material.button.MaterialButton;

/** Màn hình cuộc gọi. Cuộc gọi thật nằm trong ActiveCallService; đóng màn hình không làm mất Core. */
public class AnswerActivity extends AppCompatActivity implements ActiveCallService.Screen {
    static final String ACTION_SHOW = "vn.vietphuong.voip.SHOW_ACTIVE_CALL";

    private ActiveCallService service;
    private boolean bound;
    private CallSession.Request pending;
    private View content;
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
    private boolean pipVideo;
    private View extras;
    private MaterialButton route;
    private android.app.AlertDialog dialog;

    // ===== Video =====
    private TextureView videoRemote;
    private TextureView videoPreview;
    private View previewCard;
    private View videoRow;
    private LinearLayout column;
    private MaterialButton camera;
    private MaterialButton switchCamera;
    private boolean scrimOn;
    /** Màn hình đang hiện (đã onStart, chưa onStop). Hình chỉ gắn khi đang hiện. */
    private boolean shown;
    /** Phiên đang được gắn cửa sổ video; null nghĩa là chưa gắn. */
    private CallSession attachedVideo;
    private android.app.AlertDialog cameraDialog;

    /** Xin quyền CAMERA khi người dùng bấm bật camera; không tự bật khi bên kia bật video. */
    private final ActivityResultLauncher<String> cameraPermission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> onCameraPermission(granted));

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
        content = findViewById(R.id.call_content);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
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
        column = findViewById(R.id.call_column);
        videoRemote = findViewById(R.id.call_remote_video);
        videoPreview = findViewById(R.id.call_preview_video);
        previewCard = findViewById(R.id.call_preview_card);
        // Cắt hình camera theo viền bo góc của khung.
        previewCard.setClipToOutline(true);
        videoRow = findViewById(R.id.call_video);
        camera = findViewById(R.id.call_camera);
        switchCamera = findViewById(R.id.call_switch_camera);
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
        camera.setOnClickListener(view -> onCameraClick());
        switchCamera.setOnClickListener(view -> {
            CallSession session = session();
            if (session != null && !session.videoBusy() && session.canSwitchCamera()) session.switchCamera();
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
        content.requestApplyInsets();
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
        boolean video = session.remoteVideo();
        boolean sending = session.cameraOn();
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
        // Có hình bên kia thì ẩn avatar; chỉ mình gửi hình thì avatar bên kia vẫn hiện.
        avatarArea.setVisibility(!pip && !video ? View.VISIBLE : View.GONE);
        audio.setVisibility(!pip && talking ? View.VISIBLE : View.GONE);
        minimize.setVisibility(!pip && talking ? View.VISIBLE : View.GONE);
        extras.setVisibility(!pip && talking ? View.VISIBLE : View.GONE);
        boolean showVideo = !pip && talking;
        videoRow.setVisibility(showVideo ? View.VISIBLE : View.GONE);
        previewCard.setVisibility(!pip && sending ? View.VISIBLE : View.GONE);
        videoRemote.setVisibility(video ? View.VISIBLE : View.INVISIBLE);
        styleVideoText(video);
        if (!talking) dismissDialog();
        if (talking) {
            toggle(mic, session.micMuted(), session.micMuted() ? "Mở mic" : "Tắt mic");
            toggle(speaker, session.speakerOn(), session.speakerOn() ? "Tắt loa" : "Loa ngoài");
            route.setContentDescription("Chọn nguồn âm thanh · " + session.audioRouteLabel());
            toggle(hold, session.held, session.held ? "Tiếp tục" : "Giữ máy");
            boolean locked = session.videoBusy() || !session.canToggleCamera();
            String label = sending ? "Tắt camera" : "Bật camera";
            toggle(camera, sending, label);
            camera.setIcon(AppCompatResources.getDrawable(this, sending ? R.drawable.ic_videocam_off : R.drawable.ic_videocam));
            camera.setEnabled(!locked);
            camera.setAlpha(locked ? 0.5f : 1f);
            camera.setContentDescription(locked ? label + ", tạm khóa lúc này" : label);
        }
        boolean showSwitch = showVideo && sending && session.canSwitchCamera();
        switchCamera.setVisibility(showSwitch ? View.VISIBLE : View.GONE);
        switchCamera.setEnabled(!session.videoBusy());
        switchCamera.setAlpha(session.videoBusy() ? 0.5f : 1f);
        answer.setVisibility(session.awaitingAnswer ? View.VISIBLE : View.GONE);
        end.setText(session.awaitingAnswer ? "Từ chối" : session.showClose ? "Đóng" : "Kết thúc");
        end.setEnabled(!session.ending);
        // Giữ màn hình sáng suốt cuộc gọi có hình.
        if (session.videoActive()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Cập nhật khi đổi trạng thái đàm thoại hoặc đổi trạng thái video (đổi tỉ lệ PiP).
        if (supportsMinimize() && (pipReady != talking || pipVideo != video)) {
            pipReady = talking;
            pipVideo = video;
            setPictureInPictureParams(pipParams(talking));
        }
        syncVideo(session);
        if (pip && session.completed) finish();
    }

    /** Chữ và nền mờ khi có hình bên kia; ngược lại giữ màu bình thường theo Dark/Light. */
    private void styleVideoText(boolean video) {
        if (scrimOn != video) {
            scrimOn = video;
            column.setBackground(video ? AppCompatResources.getDrawable(this, R.drawable.bg_call_scrim) : null);
        }
        int main = getColor(video ? R.color.call_on_video : R.color.app_on_surface);
        int sub = getColor(video ? R.color.call_on_video : R.color.app_on_surface_variant);
        peer.setTextColor(main);
        timer.setTextColor(main);
        status.setTextColor(sub);
        network.setTextColor(sub);
    }

    /**
     * Gắn hình khi màn hình đang hiện và phiên có video; gỡ khi hết video, đổi phiên, kết thúc hoặc ẩn màn hình.
     * Không giữ tham chiếu đến Activity sau khi gỡ.
     */
    private void syncVideo(CallSession session) {
        boolean want = shown && session != null && !session.ending && !session.completed && session.videoActive();
        if (attachedVideo != null && (!want || attachedVideo != session)) {
            CallSession old = attachedVideo;
            attachedVideo = null;
            old.detachVideo(videoRemote, videoPreview);
        }
        if (want && attachedVideo == null) {
            session.attachVideo(videoRemote, videoPreview);
            attachedVideo = session;
        }
    }

    /** Bấm nút camera: tắt thì tắt ngay; bật thì cần quyền CAMERA, xin quyền nếu chưa có. */
    private void onCameraClick() {
        CallSession session = session();
        if (session == null || session.videoBusy() || !session.canToggleCamera()) return;
        if (session.cameraOn()) {
            session.setCamera(false);
            render();
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            session.setCamera(true);
            render();
            return;
        }
        cameraPermission.launch(Manifest.permission.CAMERA);
    }

    private void onCameraPermission(boolean granted) {
        CallSession session = session();
        if (granted) {
            // Chỉ bật khi cuộc gọi vẫn đang đàm thoại.
            if (session != null && session.talking && !session.ending) session.setCamera(true);
            render();
            return;
        }
        // Chưa cấp: cuộc thoại giữ nguyên. Bị chặn vĩnh viễn thì hướng dẫn mở cài đặt.
        Toast.makeText(this, "Chưa cấp quyền camera. Cuộc gọi vẫn tiếp tục bằng thoại.", Toast.LENGTH_LONG).show();
        if (!shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) showCameraSettingsDialog();
        render();
    }

    private void showCameraSettingsDialog() {
        if (isFinishing()) return;
        cameraDialog = new android.app.AlertDialog.Builder(this)
                .setTitle("Cần quyền camera")
                .setMessage("Quyền camera đang bị chặn. Mở Cài đặt ứng dụng để cho phép, rồi quay lại bấm Bật camera.")
                .setPositiveButton("Mở cài đặt", (d, which) -> startActivity(new Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null))))
                .setNegativeButton("Để sau", null)
                .show();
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

    @Override protected void onStart() {
        super.onStart();
        shown = true;
        render();
    }

    @Override protected void onStop() {
        shown = false;
        CallSession session = session();
        // Ra nền hẳn (không PiP, màn hình khóa) thì tắt gửi hình để không quay lén. Xoay màn hình không tính.
        if (session != null && session.cameraOn() && !isChangingConfigurations() && !isInPictureInPictureMode()) {
            session.setCamera(false);
        }
        syncVideo(session);
        super.onStop();
    }

    private boolean supportsMinimize() {
        return getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    /** Hình bên kia có video: khung 3:4 cho hợp với hình; chỉ thoại giữ 2:1. */
    private PictureInPictureParams pipParams(boolean autoEnter) {
        CallSession session = session();
        boolean video = session != null && session.remoteVideo();
        Rational ratio = video ? new Rational(3, 4) : new Rational(2, 1);
        PictureInPictureParams.Builder params = new PictureInPictureParams.Builder().setAspectRatio(ratio);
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
        // Trong PiP chỉ còn hình bên kia và tên; avatar, nút và khung camera ẩn qua render().
        actions.setVisibility(inPip ? View.GONE : View.VISIBLE);
        status.setVisibility(inPip ? View.GONE : View.VISIBLE);
        network.setVisibility(inPip ? View.GONE : View.VISIBLE);
        peer.setTextSize(inPip ? 18 : 30);
        render();
    }

    @Override public void onDestroy() {
        dismissDialog();
        if (cameraDialog != null) cameraDialog.dismiss();
        cameraDialog = null;
        CallSession session = session();
        // Người dùng đóng màn hình báo lỗi: dọn phiên không còn hoạt động.
        if (isFinishing() && session != null && !session.live() && !session.ending && !session.completed) {
            session.close();
        }
        // Gỡ cửa sổ video trước khi Activity bị hủy để không rò Activity.
        syncVideo(null);
        if (service != null) {
            service.detach(this);
        }
        if (bound) unbindService(connection);
        bound = false;
        super.onDestroy();
    }
}
