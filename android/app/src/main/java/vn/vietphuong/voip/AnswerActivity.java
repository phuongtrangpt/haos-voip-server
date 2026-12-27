package vn.vietphuong.voip;

import android.Manifest;
import android.app.PictureInPictureParams;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.Rational;
import android.view.MotionEvent;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.Chronometer;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.Space;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.content.res.AppCompatResources;
import com.bumptech.glide.Glide;
import com.google.android.material.button.MaterialButton;
import java.util.Locale;

/** Màn hình cuộc gọi. Cuộc gọi thật nằm trong ActiveCallService; đóng màn hình không làm mất Core. */
public class AnswerActivity extends AppCompatActivity implements ActiveCallService.Screen {
    static final String ACTION_SHOW = "vn.vietphuong.voip.SHOW_ACTIVE_CALL";

    /** Thời gian tối thiểu trước khi điều khiển đáy tự ẩn khi đang có hình. */
    static final long HIDE_DELAY_MS = 4000L;
    /** Trạng thái thường khi đàm thoại; các trạng thái khác là thông báo tạm thời cần đọc. */
    static final String STATUS_TALKING = "Đang đàm thoại";
    static final String STATUS_HELD = "Đang giữ máy";

    private static final int MENU_HOLD = 1;
    private static final int MENU_KEYPAD = 2;
    private static final int MENU_ROUTE = 3;
    private static final int MENU_MINIMIZE = 4;

    private ActiveCallService service;
    private boolean bound;
    private CallSession.Request pending;
    private View content;
    private View scroll;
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
    /** Tỉ lệ PiP đã đặt cho cửa sổ (kể cả thoại 2:1). */
    private int[] pipRatio;
    /** Tỉ lệ của lần có hình gần nhất (chỉ ghi khi kích thước hình đã biết); thoại không để lại tỉ lệ ở đây. */
    private int[] pipVideoRatio;
    /** Phiên đã đặt previewSrcW/H; đổi phiên thì đặt lại tỉ lệ khung xem trước. */
    private CallSession previewSession;
    /** Chu kỳ kiểm tra tỉ lệ PiP (ms). */
    private static final long PIP_WATCH_MS = 1000;
    private final Runnable pipWatch = this::watchPipRatio;
    /** Lớp phủ video đang ở chế độ chỉ hình PiP. */
    private boolean pipOnlyShown;
    private View extras;
    private MaterialButton route;
    private android.app.AlertDialog dialog;

    // ===== Video =====
    private TextureView videoRemote;
    /** Khung camera tự xem: CaptureTextureView của Linphone, biết kích thước hình đã chụp. */
    private PreviewTextureView videoPreview;
    /** Tỉ lệ hình nguồn đã đặt cho khung xem trước (để không đặt lại khi không đổi). */
    private int previewSrcW;
    private int previewSrcH;
    /** Dòng PREVIEW_FIT gần nhất, tránh ghi log lặp. */
    private String lastPreviewLog = "";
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
    /** Phiên mà màn hình này sở hữu (đã nhận khi kết nối dịch vụ hoặc khi nhận Intent mới). */
    private CallSession ownSession;
    private android.app.AlertDialog cameraDialog;

    // ===== Chế độ gọn khi đang nhận hình =====
    private View overlay;
    private TextView videoPeer;
    private Chronometer videoTimer;
    private boolean videoTimerOn;
    private View videoBar;
    private View videoTop;
    private View scrimTop;
    private View scrimBottom;
    private TextView videoStatus;
    private MaterialButton vMic;
    private MaterialButton vSpeaker;
    private MaterialButton vCamera;
    private MaterialButton vSwitch;
    private MaterialButton vMore;
    private MaterialButton vEnd;
    /** Đang ở chế độ gọn: có hình bên kia, đang đàm thoại, chưa thu nhỏ. */
    private boolean compactMode;
    /** Thanh điều khiển đáy đang hiện. */
    private boolean controlsVisible = true;
    /** Lần đồng bộ gần nhất cho phép tự ẩn thanh điều khiển. */
    private boolean hideAllowed;
    private PopupMenu moreMenu;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideControls = () -> setControlsVisible(false);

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
            // Màn hình này sở hữu phiên hiện tại; bản khác không được đóng hay tắt camera của phiên này.
            ownSession = service.session();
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
        scroll = findViewById(R.id.call_scroll);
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
        // Kích thước hình chụp đổi (đổi mức, camera, xoay): khung nhỏ tính lại tỉ lệ ngay.
        videoPreview.setSizeListener(() -> sizePreview(compactMode));
        handler.postDelayed(pipWatch, PIP_WATCH_MS);
        previewCard = findViewById(R.id.call_preview_card);
        // Cắt hình camera theo viền bo góc của khung.
        previewCard.setClipToOutline(true);
        videoRow = findViewById(R.id.call_video);
        camera = findViewById(R.id.call_camera);
        switchCamera = findViewById(R.id.call_switch_camera);
        overlay = findViewById(R.id.call_video_overlay);
        // Co ảnh đại diện theo chỗ còn trống khi có thẻ xem trước (vòng 13): đo lại khi vùng cuộn hoặc cột đổi kích thước.
        scroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitAvatar());
        column.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitAvatar());
        videoPeer = findViewById(R.id.call_video_peer);
        videoTimer = findViewById(R.id.call_video_timer);
        videoBar = findViewById(R.id.call_video_bar);
        videoTop = findViewById(R.id.call_video_top);
        scrimTop = findViewById(R.id.call_video_scrim_top);
        scrimBottom = findViewById(R.id.call_video_scrim_bottom);
        videoStatus = findViewById(R.id.call_video_status);
        // Câu mất kết nối được đọc ngay khi thay đổi (TalkBack), không đọc lặp mỗi lần cập nhật trạng thái thường.
        videoStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        // Thanh điều khiển luôn vừa màn hình: giới hạn chiều rộng khi xoay hoặc đổi kích thước.
        content.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> sizeControlBar());
        vMic = findViewById(R.id.call_v_mic);
        vSpeaker = findViewById(R.id.call_v_speaker);
        vCamera = findViewById(R.id.call_v_camera);
        vSwitch = findViewById(R.id.call_v_switch);
        vMore = findViewById(R.id.call_v_more);
        vEnd = findViewById(R.id.call_v_end);
        android.graphics.drawable.GradientDrawable circle = new android.graphics.drawable.GradientDrawable();
        circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        circle.setColor(getColor(R.color.app_primary_container));
        initial.setBackground(circle);
        mic.setOnClickListener(view -> {
            if (session() != null) session().toggleMic();
        });
        speaker.setOnClickListener(view -> onSpeakerClick());
        hold.setOnClickListener(view -> {
            if (session() != null) session().toggleHold();
        });
        camera.setOnClickListener(view -> onCameraClick());
        switchCamera.setOnClickListener(view -> onSwitchCameraClick());
        minimize.setOnClickListener(view -> minimizeCall());
        answer.setOnClickListener(view -> {
            if (session() != null) session().answer();
        });
        end.setOnClickListener(view -> onEndClick());
        // Thanh điều khiển gọn dùng cùng hành động với các nút trong bố cục đầy đủ.
        vMic.setOnClickListener(view -> {
            if (session() != null) session().toggleMic();
        });
        vSpeaker.setOnClickListener(view -> onSpeakerClick());
        vCamera.setOnClickListener(view -> onCameraClick());
        vSwitch.setOnClickListener(view -> onSwitchCameraClick());
        vMore.setOnClickListener(view -> showMoreMenu());
        vEnd.setOnClickListener(view -> onEndClick());
        extras = findViewById(R.id.call_extras);
        route = findViewById(R.id.call_route);
        route.setOnClickListener(view -> {
            if (session() != null) trackDialog(session().showAudioPicker(this));
        });
        findViewById(R.id.call_keypad).setOnClickListener(view -> showDtmf());
        content.requestApplyInsets();
    }

    private void onEndClick() {
        CallSession session = session();
        if (session == null) finish();
        else if (session.awaitingAnswer) session.declineIncoming();
        else session.end();
    }

    private void onSwitchCameraClick() {
        CallSession session = session();
        if (session != null && !session.videoBusy() && session.canSwitchCamera()) session.switchCamera();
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
        // Mất luồng thoại: câu báo mất kết nối thay cho trạng thái thường, để dễ thấy ở màn hình đầy đủ.
        status.setText(session.mediaLostLine != null ? session.mediaLostLine : session.status);
        network.setText(session.network);
        boolean pip = isInPictureInPictureMode();
        boolean talking = session.talking && !session.ending;
        boolean video = session.remoteVideo();
        boolean sending = session.cameraOn();
        boolean locked = session.videoBusy() || !session.canToggleCamera();
        // Chế độ gọn: đang đàm thoại, có hình bên kia, không ở PiP.
        boolean compact = video && talking && !pip;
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
            // Biểu tượng mic phản ánh trạng thái: đang nói thì mic thường, đang tắt thì mic gạch chéo.
            mic.setIcon(AppCompatResources.getDrawable(this,
                    session.micMuted() ? R.drawable.ic_mic_off : R.drawable.ic_call_mic));
            routeButton(speaker, false, true);
            route.setContentDescription("Chọn nguồn âm thanh · " + session.audioRouteLabel());
            toggle(hold, session.held, session.held ? "Tiếp tục" : "Giữ máy");
            String label = sending ? "Tắt camera" : "Bật camera";
            toggle(camera, sending, label);
            camera.setIcon(AppCompatResources.getDrawable(this, sending ? R.drawable.ic_videocam : R.drawable.ic_videocam_off));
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
        // Chế độ gọn: đổi qua lại giữa bố cục đầy đủ và thanh điều khiển đáy.
        compactMode = compact;
        // PiP có hình bên kia: chỉ hiện hình (ẩn tên, đồng hồ, nền mờ, nút); riêng dòng mất luồng thì hiện ở đáy.
        boolean videoOnlyPip = PipRules.videoOnly(pip, video);
        scroll.setVisibility(compact || videoOnlyPip ? View.GONE : View.VISIBLE);
        // Hàng nút đáy (ngoài vùng cuộn) ẩn cùng vùng cuộn khi ở chế độ gọn/PiP, như trước khi đưa ra ngoài.
        actions.setVisibility(scroll.getVisibility() == View.VISIBLE && !pip ? View.VISIBLE : View.GONE);
        overlay.setVisibility(compact || videoOnlyPip ? View.VISIBLE : View.GONE);
        // Ở PiP chỉ hình: lớp phủ luôn ẩn (kể cả khi bộ đếm ẩn thanh nút muốn hiện); rời PiP thì khôi phục.
        boolean wasPipOnly = pipOnlyShown;
        pipOnlyShown = videoOnlyPip;
        if (videoOnlyPip) setOverlayPartsVisible(false);
        else if (wasPipOnly) setOverlayPartsVisible(true);
        sizePreview(compact);
        if (talking) {
            syncOverlay(session, sending, locked);
        } else if (videoTimerOn) {
            videoTimer.stop();
            videoTimerOn = false;
        }
        if (videoOnlyPip) {
            boolean lost = session.mediaLostLine != null;
            videoStatus.setText(lost ? session.mediaLostLine : "");
            videoStatus.setVisibility(PipRules.showMediaLostLine(true, lost) ? View.VISIBLE : View.GONE);
        }
        updateControls(session, compact, talking);
        // Giữ màn hình sáng suốt cuộc gọi có hình.
        if (session.videoActive()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Cập nhật khi đổi trạng thái đàm thoại hoặc đổi trạng thái video (đổi tỉ lệ PiP).
        // Tỉ lệ khung PiP theo hình bên kia: nhịp 1 giây (watchPipRatio) đã theo dõi đổi kích thước.
        if (supportsMinimize() && (pipReady != talking || pipVideo != video)) {
            pipReady = talking;
            pipVideo = video;
            setPictureInPictureParams(pipParams(talking));
        }
        // Tỉ lệ hình đổi (kể cả khi render() chạy trước nhịp 1 giây) thì đặt lại ngay.
        applyPipRatio();
        syncVideo(session);
        if (pip && session.completed) finish();
    }

    /** Ẩn hoặc hiện các phần của lớp phủ video (tên, đồng hồ, nền mờ, thanh nút) khi PiP chỉ hiện hình. */
    private void setOverlayPartsVisible(boolean on) {
        int v = on ? View.VISIBLE : View.GONE;
        videoTop.setVisibility(v);
        videoBar.setVisibility(v);
        scrimTop.setVisibility(v);
        scrimBottom.setVisibility(v);
        videoPeer.setVisibility(v);
        videoTimer.setVisibility(v);
    }

    /** Đồng bộ thanh điều khiển đáy và tên, thời gian ở trên theo trạng thái hiện tại. */
    private void syncOverlay(CallSession session, boolean sending, boolean locked) {
        videoPeer.setText(session.peerName);
        // Mất luồng thoại: hiện câu báo mất kết nối ở chế độ gọn (đọc được bằng trợ năng nhờ vùng live).
        String text = session.mediaLostLine != null ? session.mediaLostLine
                : session.status == null ? "" : session.status;
        videoStatus.setText(text);
        videoStatus.setVisibility(showStatusLine(text) ? View.VISIBLE : View.GONE);
        if (!videoTimerOn) {
            videoTimer.setBase(session.connectedAt);
            videoTimer.start();
            videoTimerOn = true;
        }
        boolean muted = session.micMuted();
        iconButton(vMic, muted, muted ? "Mở mic" : "Tắt mic", muted ? R.drawable.ic_mic_off : R.drawable.ic_call_mic, true);
        routeButton(vSpeaker, true, false);
        // Biểu tượng camera phản ánh đúng trạng thái: đang bật thì hiện camera, đang tắt thì hiện camera gạch chéo.
        String cam = sending ? "Tắt camera" : "Bật camera";
        iconButton(vCamera, sending, locked ? cam + ", tạm khóa lúc này" : cam,
                sending ? R.drawable.ic_videocam : R.drawable.ic_videocam_off, true);
        vCamera.setEnabled(!locked);
        vCamera.setAlpha(locked ? 0.5f : 1f);
        vSwitch.setVisibility(sending && session.canSwitchCamera() ? View.VISIBLE : View.GONE);
        vSwitch.setEnabled(!session.videoBusy());
        vSwitch.setAlpha(session.videoBusy() ? 0.5f : 1f);
        vEnd.setEnabled(!session.ending);
    }

    /**
     * Nút nguồn tiếng theo nguồn thật (đọc từ hệ thống): icon và nhãn đổi theo tai nghe/loa; sáng khi không phải
     * loa trong; đang nối Bluetooth/tai nghe thì nhấp nháy nhãn "Đang kết nối". Có tai nghe thì mở bảng chọn.
     */
    private void routeButton(MaterialButton button, boolean overVideo, boolean withText) {
        CallSession session = session();
        if (session == null) return;
        AudioRouteRules.Kind kind = session.audioRouteKind();
        boolean connecting = session.audioRouteConnecting();
        int icon;
        switch (kind) {
            case WIRED: icon = R.drawable.ic_headset; break;
            case BLUETOOTH: icon = R.drawable.ic_bluetooth_audio; break;
            case SPEAKER: icon = R.drawable.ic_speaker; break;
            default: icon = R.drawable.ic_call; break;
        }
        boolean lit = connecting || kind != AudioRouteRules.Kind.EARPIECE;
        // Mô tả trợ năng nói hành động (như trước), kèm trạng thái nguồn hiện tại.
        String action;
        if (session.hasPrivateAudioOutput()) action = AudioRouteRules.label(kind, connecting, "") + " · Chọn nguồn";
        else action = kind == AudioRouteRules.Kind.SPEAKER ? "Tắt loa" : "Loa ngoài";
        // Chữ trên nút (màn hình thoại) theo đúng nguồn thật, một dòng; biểu tượng cùng nguồn.
        if (withText) button.setText(AudioRouteRules.shortLabel(kind, connecting));
        iconButton(button, lit, action, icon, overVideo);
    }

    /**
     * Một kiểu thống nhất cho mọi nút điều khiển: đang bật = nền chính đậm, chữ trắng; tắt = nền trung tính.
     * Trên hình video dùng nền mờ tối để đọc được trên cả hình sáng lẫn tối.
     */
    private void paint(MaterialButton button, boolean on, boolean overVideo) {
        int bg = on ? R.color.app_primary : overVideo ? R.color.call_btn_neutral : R.color.app_surface_variant;
        int ink = on ? R.color.app_on_primary : overVideo ? R.color.call_on_video : R.color.app_on_surface;
        button.setBackgroundTintList(ColorStateList.valueOf(getColor(bg)));
        button.setTextColor(getColor(ink));
        button.setIconTint(ColorStateList.valueOf(getColor(ink)));
    }

    private void iconButton(MaterialButton button, boolean on, String description, int icon, boolean overVideo) {
        button.setIcon(AppCompatResources.getDrawable(this, icon));
        paint(button, on, overVideo);
        button.setContentDescription(description);
    }

    /**
     * Khung camera nhỏ hơn ở chế độ gọn để không che hình bên kia. Kích thước theo tỉ lệ hình đang chụp (PreviewFit),
     * nên khung đổi dọc/ngang theo hình và không kéo giãn. Chừa khoảng cho tai thỏ khi cửa sổ ngang.
     */
    private void sizePreview(boolean compact) {
        CallSession session = session();
        // Tai thỏ chỉ đáng lo khi máy đứng ngang (cửa sổ ngang theo cấu hình).
        boolean windowLandscape = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        // Kích thước hình nguồn: ưu tiên kích thước đang gửi (đã theo chiều hiển thị); chưa có thì suy từ mức.
        // App tự đặt tỉ lệ cho khung, không chờ SDK gọi setAspectRatio (SDK chỉ làm khi bật cấu hình tự đổi tỉ lệ).
        int[] sent = session == null ? new int[]{0, 0} : session.sentVideoSize();
        int[] level = session == null ? new int[]{0, 0} : session.levelSize();
        int[] src = PreviewFit.sourceSize(sent[0], sent[1], level[0], level[1], windowLandscape);
        // Chỉ đặt tỉ lệ khi Core đã tạo xong và camera đang bật: PreviewTextureView.setAspectRatio gọi Log native của
        // Linphone, gọi sớm sẽ UnsatisfiedLinkError. Chưa đặt được thì không ghi previewSrc, lần render sau sẽ đặt lại.
        if (session != previewSession) {
            // Core hoặc phiên đổi: tỉ lệ đã đặt cho phiên cũ không còn áp dụng.
            previewSession = session;
            previewSrcW = 0;
            previewSrcH = 0;
        }
        boolean aspectReady = session != null && session.previewAspectReady();
        if (PreviewFit.shouldSetAspect(aspectReady, src[0], src[1], previewSrcW, previewSrcH)) {
            previewSrcW = src[0];
            previewSrcH = src[1];
            videoPreview.setAspectRatio(src[0], src[1]);
        }
        int[] size = PreviewFit.cardDp(compact, src[0], src[1]);
        int w = dp(size[0]);
        int h = dp(size[1]);
        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) previewCard.getLayoutParams();
        int endMargin = dp(16);
        int topMargin = dp(12);
        if (windowLandscape) {
            android.view.WindowInsets insets = previewCard.getRootWindowInsets();
            android.view.DisplayCutout cutout = insets == null ? null : insets.getDisplayCutout();
            if (cutout != null) {
                endMargin += Math.max(cutout.getSafeInsetRight(), cutout.getSafeInsetLeft());
                topMargin += cutout.getSafeInsetTop();
            }
        }
        boolean changed = lp.width != w || lp.height != h
                || lp.getMarginEnd() != endMargin || lp.topMargin != topMargin;
        if (changed) {
            lp.width = w;
            lp.height = h;
            lp.setMarginEnd(endMargin);
            lp.topMargin = topMargin;
            previewCard.setLayoutParams(lp);
        }
        // Gọi thoại có camera tự xem: đẩy nội dung xuống dưới khung để khung không đè lên ảnh đại diện.
        if (scroll != null) {
            boolean cardAbove = previewCard.getVisibility() == View.VISIBLE && scroll.getVisibility() == View.VISIBLE;
            int padTop = cardAbove ? topMargin + h + dp(8) : 0;
            if (scroll.getPaddingTop() != padTop) {
                scroll.setPadding(scroll.getPaddingLeft(), padTop, scroll.getPaddingRight(), scroll.getPaddingBottom());
            }
        }
        String log = "PREVIEW_FIT view=" + videoPreview.getWidth() + "x" + videoPreview.getHeight()
                + " src=" + src[0] + "x" + src[1] + " sent=" + sent[0] + "x" + sent[1]
                + " card=" + size[0] + "x" + size[1] + "dp compact=" + compact;
        if (!log.equals(lastPreviewLog)) {
            lastPreviewLog = log;
            android.util.Log.i("CallGiaDinh", log);
        }
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Activity không được tạo lại khi xoay (configChanges), nên cập nhật khung tại chỗ.
        sizePreview(compactMode);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /**
     * Co ảnh đại diện (232dp tối đa, 96dp tối thiểu) theo chỗ còn trống trong vùng cuộn (vòng 13). Phần khác của cột
     * được cộng theo chiều cao các con, trừ ảnh và khoảng trống co giãn, nên kết quả không phụ thuộc cỡ ảnh hiện tại.
     * Chỉ đặt khi cỡ thật sự đổi, để không lặp vô hạn qua các lần layout.
     */
    private void fitAvatar() {
        if (scroll == null || column == null || avatarArea == null) return;
        if (avatarArea.getVisibility() != View.VISIBLE || scroll.getVisibility() != View.VISIBLE) return;
        int viewport = scroll.getHeight() - scroll.getPaddingTop() - scroll.getPaddingBottom();
        int other = column.getPaddingTop() + column.getPaddingBottom();
        for (int i = 0; i < column.getChildCount(); i++) {
            View child = column.getChildAt(i);
            if (child == avatarArea || child.getVisibility() == View.GONE || child instanceof Space) continue;
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) child.getLayoutParams();
            other += child.getHeight() + mlp.topMargin + mlp.bottomMargin;
        }
        int maxPx = dp(232);
        int target = AvatarFit.targetPx(viewport, other, maxPx, dp(96));
        ViewGroup.LayoutParams lp = avatarArea.getLayoutParams();
        if (lp.height == target) return;
        lp.width = target;
        lp.height = target;
        avatarArea.setLayoutParams(lp);
        int inner = AvatarFit.innerPx(target, maxPx, dp(168));
        for (View v : new View[]{photo, initial}) {
            ViewGroup.LayoutParams ilp = v.getLayoutParams();
            ilp.width = inner;
            ilp.height = inner;
            v.setLayoutParams(ilp);
        }
    }

    // ===== Tự ẩn thanh điều khiển =====

    /**
     * Quyết định có được tự ẩn thanh điều khiển đáy. Hàm thuần để kiểm thử.
     * Không tự ẩn khi chưa đàm thoại, đang giữ máy, đang kết thúc, đang có hộp thoại,
     * có thông báo tạm thời cần đọc, hoặc đang bật dịch vụ trợ năng.
     */
    static boolean canAutoHide(boolean compact, boolean talking, boolean held, boolean ending,
                               boolean dialogOpen, boolean noticeShown, boolean assistiveOn) {
        return compact && talking && !held && !ending && !dialogOpen && !noticeShown && !assistiveOn;
    }

    /** Trạng thái thường (đàm thoại, giữ máy) không phải thông báo cần đọc. */
    static boolean isSteadyStatus(String text) {
        if (text == null || text.trim().isEmpty()) return true;
        return STATUS_TALKING.equals(text) || STATUS_HELD.equals(text);
    }

    /** Dòng trạng thái trong chế độ gọn chỉ hiện khi khác "Đang đàm thoại" (kể cả "Đang giữ máy"). */
    static boolean showStatusLine(String text) {
        return text != null && !text.trim().isEmpty() && !STATUS_TALKING.equals(text);
    }

    /** Có dịch vụ trợ năng cần giữ điều khiển hiện: đọc màn hình, chữ nổi, hoặc điều khiển bằng công tắc. */
    static boolean assistiveNeeds(boolean touchExploration, boolean spokenOrBraille, boolean switchAccess) {
        return touchExploration || spokenOrBraille || switchAccess;
    }

    /** Thời gian chờ trước khi ẩn: không ngắn hơn 4 giây, theo khuyến nghị hệ thống nếu dài hơn. */
    static long hideDelayMs(long recommendedMs) {
        return Math.max(HIDE_DELAY_MS, recommendedMs);
    }

    /**
     * Chỉ coi là trợ năng cần giữ hiện khi có TalkBack (đọc màn hình hoặc khám phá bằng chạm),
     * chữ nổi, hoặc Điều khiển bằng công tắc. Ứng dụng trợ năng khác không làm nút không bao giờ ẩn.
     */
    private boolean assistiveOn() {
        AccessibilityManager am = getSystemService(AccessibilityManager.class);
        if (am == null || !am.isEnabled()) return false;
        boolean spoken = false;
        boolean switchAccess = false;
        for (AccessibilityServiceInfo info : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            if ((info.feedbackType & (AccessibilityServiceInfo.FEEDBACK_SPOKEN | AccessibilityServiceInfo.FEEDBACK_BRAILLE)) != 0) {
                spoken = true;
            }
            String id = info.getId();
            if (id != null && id.toLowerCase(Locale.ROOT).contains("switchaccess")) switchAccess = true;
        }
        return assistiveNeeds(am.isTouchExplorationEnabled(), spoken, switchAccess);
    }

    /** Giới hạn thanh điều khiển ở khoảng 420dp và căn giữa; vẫn vừa màn hình 320dp với đủ sáu nút. */
    private void sizeControlBar() {
        int avail = content.getWidth() > 0 ? content.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int w = Math.min(dp(420), avail - dp(8));
        ViewGroup.LayoutParams lp = videoBar.getLayoutParams();
        if (lp.width != w) {
            lp.width = w;
            videoBar.setLayoutParams(lp);
        }
    }

    private long recommendedHideDelay() {
        AccessibilityManager am = getSystemService(AccessibilityManager.class);
        long base = HIDE_DELAY_MS;
        if (am == null) return base;
        return hideDelayMs(am.getRecommendedTimeoutMillis((int) base, AccessibilityManager.FLAG_CONTENT_CONTROLS));
    }

    /** Tính lại trạng thái tự ẩn. Không tự hiện lại khi đã ẩn theo bộ đếm, chỉ hiện khi không được phép ẩn nữa. */
    private void updateControls(CallSession session, boolean compact, boolean talking) {
        boolean dialogOpen = (dialog != null && dialog.isShowing()) || moreMenu != null
                || (cameraDialog != null && cameraDialog.isShowing());
        // Đang mất kết nối: không tự ẩn thanh nút, để người dùng còn thấy nút kết thúc.
        hideAllowed = canAutoHide(compact, talking, session.held, session.ending, dialogOpen,
                !isSteadyStatus(session.status) || session.mediaLostLine != null, assistiveOn());
        if (!compact || !hideAllowed) {
            handler.removeCallbacks(hideControls);
            setControlsVisible(true);
            return;
        }
        if (controlsVisible && !handler.hasCallbacks(hideControls)) {
            handler.postDelayed(hideControls, recommendedHideDelay());
        }
    }

    /** Ẩn thì ẩn cả thanh nút, tên, thời gian và hai lớp mờ: chỉ còn hình và ô xem trước. */
    private void setControlsVisible(boolean on) {
        controlsVisible = on && !pipOnlyShown;
        if (!controlsVisible) handler.removeCallbacks(hideControls);
        // Ở PiP chỉ hình thì không bao giờ hiện lại thanh nút, tên hay lớp mờ.
        int visibility = pipOnlyShown ? View.GONE : on ? View.VISIBLE : View.INVISIBLE;
        videoBar.setVisibility(visibility);
        videoTop.setVisibility(visibility);
        scrimTop.setVisibility(visibility);
        scrimBottom.setVisibility(visibility);
    }

    /** Chạm trong thanh điều khiển làm đặt lại bộ đếm ẩn. */
    private void scheduleHide() {
        handler.removeCallbacks(hideControls);
        if (compactMode && hideAllowed && controlsVisible) {
            handler.postDelayed(hideControls, recommendedHideDelay());
        }
    }

    private boolean insideControls(MotionEvent ev) {
        if (videoBar.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        videoBar.getLocationOnScreen(loc);
        float x = ev.getRawX();
        float y = ev.getRawY();
        return x >= loc[0] && x <= loc[0] + videoBar.getWidth() && y >= loc[1] && y <= loc[1] + videoBar.getHeight();
    }

    /**
     * Chạm ở chế độ gọn: khi đang ẩn, chạm đầu tiên chỉ hiện điều khiển và không chuyển chạm vào nút;
     * khi đang hiện, chạm ngoài thanh điều khiển thì ẩn, chạm trong thanh thì đặt lại bộ đếm.
     */
    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (compactMode && ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            if (!controlsVisible) {
                setControlsVisible(true);
                scheduleHide();
                return true;
            }
            if (insideControls(ev)) scheduleHide();
            else if (hideAllowed) setControlsVisible(false);
        }
        return super.dispatchTouchEvent(ev);
    }

    /** Hộp thoại mở: đọc lại trạng thái để không tự ẩn dưới hộp thoại. */
    private void refreshControls() {
        CallSession session = session();
        if (session == null) return;
        updateControls(session, compactMode, session.talking && !session.ending);
    }

    private void showMoreMenu() {
        CallSession session = session();
        if (session == null || !session.talking || moreMenu != null) return;
        PopupMenu menu = new PopupMenu(this, vMore);
        menu.getMenu().add(0, MENU_HOLD, 0, session.held ? "Tiếp tục" : "Giữ máy");
        menu.getMenu().add(0, MENU_KEYPAD, 1, "Bàn phím");
        menu.getMenu().add(0, MENU_ROUTE, 2, "Âm thanh");
        menu.getMenu().add(0, MENU_MINIMIZE, 3, "Thu nhỏ");
        menu.setOnMenuItemClickListener(item -> {
            onMoreItem(item.getItemId());
            return true;
        });
        menu.setOnDismissListener(closed -> {
            if (moreMenu == closed) {
                moreMenu = null;
                refreshControls();
            }
        });
        moreMenu = menu;
        menu.show();
        refreshControls();
    }

    private void onMoreItem(int id) {
        CallSession session = session();
        if (session == null) return;
        if (id == MENU_HOLD) session.toggleHold();
        else if (id == MENU_KEYPAD) showDtmf();
        else if (id == MENU_ROUTE) trackDialog(session.showAudioPicker(this));
        else if (id == MENU_MINIMIZE) minimizeCall();
    }

    /** Đóng menu "Thêm" mà không kích hoạt lại việc tự ẩn (dùng khi thoát màn hình). */
    private void dismissMoreMenu() {
        PopupMenu menu = moreMenu;
        moreMenu = null;
        if (menu != null) menu.dismiss();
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
    /** Nút loa: có tai nghe thì mở bảng chọn nguồn; không thì bật/tắt loa ngoài như trước. */
    private void onSpeakerClick() {
        CallSession session = session();
        if (session == null) return;
        if (session.hasPrivateAudioOutput()) trackDialog(session.showAudioPicker(this));
        else session.toggleSpeaker();
    }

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
        cameraDialog.setOnDismissListener(closed -> refreshControls());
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
        trackDialog(new android.app.AlertDialog.Builder(this).setTitle("Bàn phím DTMF").setView(digits)
                .setNegativeButton("Đóng", null).show());
    }

    /** Ghi nhớ hộp thoại đang mở; khi người dùng tự đóng thì bỏ tham chiếu và tính lại việc tự ẩn. */
    private void trackDialog(android.app.AlertDialog opened) {
        dialog = opened;
        if (opened == null) return;
        opened.setOnDismissListener(closed -> {
            if (dialog == closed) dialog = null;
            refreshControls();
        });
    }

    private void dismissDialog() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    /** Nút có chữ ở màn hình thoại: cùng kiểu với các nút khác (paint), chữ đổi theo trạng thái. */
    private void toggle(MaterialButton button, boolean on, String text) {
        button.setText(text);
        paint(button, on, false);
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
        else {
            service.handle(request);
            ownSession = service.session();
        }
        render();
    }

    @Override protected void onStart() {
        super.onStart();
        shown = true;
        // Nhịp tỉ lệ PiP được khởi động lại mỗi lần hiện: onStop đã gỡ lịch cũ.
        ensurePipWatch();
        render();
    }

    @Override protected void onStop() {
        shown = false;
        dismissMoreMenu();
        handler.removeCallbacksAndMessages(null);
        // Vẫn theo dõi tỉ lệ khi ra nền (PiP có thể còn hiện): đặt lại nhịp sau khi gỡ mọi lịch cũ.
        ensurePipWatch();
        CallSession session = session();
        // Ra nền hẳn (không PiP, màn hình khóa) thì tắt gửi hình để không quay lén. Chỉ bản sở hữu phiên mới tắt.
        if (ScreenRules.cameraOffOnStop(session != null && session == ownSession,
                session != null && session.cameraOn(), isChangingConfigurations(), isInPictureInPictureMode())) {
            session.setCamera(false);
        }
        syncVideo(session);
        super.onStop();
    }

    private boolean supportsMinimize() {
        return getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    /**
     * Tỉ lệ PiP theo hình bên kia, dùng kích thước mới nhất. Kích thước nhất thời 0x0 giữ tỉ lệ cũ (PipRules.keepRatio).
     * Ghi PIP_RATIO khi tỉ lệ đổi.
     */
    private boolean currentPipRatio() {
        CallSession session = session();
        boolean video = session != null && session.remoteVideo();
        int[] size = video ? session.remoteVideoSize() : null;
        int w = size == null ? 0 : size[0];
        int h = size == null ? 0 : size[1];
        int[] next;
        if (video) {
            // Chỉ nhớ tỉ lệ của lần có hình; kích thước 0x0 thì giữ tỉ lệ hình đã nhớ, chưa từng có hình thì 3:4.
            next = PipRules.keepRatio(pipVideoRatio, w, h, true);
            pipVideoRatio = next;
        } else {
            next = PipRules.keepRatio(null, 0, 0, false);
        }
        if (pipRatio != null && java.util.Arrays.equals(pipRatio, next)) return false;
        android.util.Log.i("CallGiaDinh", "PIP_RATIO from=" + (pipRatio == null ? "-" : pipRatio[0] + ":" + pipRatio[1])
                + " to=" + next[0] + ":" + next[1] + " remote=" + (size == null ? "0x0" : w + "x" + h));
        pipRatio = next;
        return true;
    }

    /** Đặt lại tham số PiP khi tỉ lệ đổi. Gọi được cả khi đang PiP hay đã ra nền. */
    private void applyPipRatio() {
        CallSession session = session();
        if (currentPipRatio() && session != null && supportsMinimize()) {
            setPictureInPictureParams(pipParams(session.talking));
        }
    }

    /** Nhịp 1 giây: tự đặt lại lịch sau mỗi lần chạy. Được khởi động lại trong onStart để không chết sau onStop. */
    private void watchPipRatio() {
        applyPipRatio();
        handler.postDelayed(pipWatch, PIP_WATCH_MS);
    }

    /** Gỡ lịch cũ rồi đặt lại, để không chạy đôi. */
    private void ensurePipWatch() {
        handler.removeCallbacks(pipWatch);
        handler.postDelayed(pipWatch, PIP_WATCH_MS);
    }

    /** Hình bên kia có video: tỉ lệ theo hình; chỉ thoại giữ 2:1. */
    private PictureInPictureParams pipParams(boolean autoEnter) {
        currentPipRatio();
        int[] r = pipRatio;
        Rational ratio = new Rational(r[0], r[1]);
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
        dismissMoreMenu();
        handler.removeCallbacksAndMessages(null);
        if (cameraDialog != null) cameraDialog.dismiss();
        cameraDialog = null;
        if (videoTimerOn) {
            videoTimer.stop();
            videoTimerOn = false;
        }
        CallSession session = session();
        // Người dùng đóng màn hình báo lỗi: dọn phiên không còn hoạt động. Bản sót không đóng phiên mới.
        if (ScreenRules.closeSessionOnDestroy(isFinishing(), session != null && session == ownSession,
                session != null && session.live(), session != null && session.ending,
                session != null && session.completed)) {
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
