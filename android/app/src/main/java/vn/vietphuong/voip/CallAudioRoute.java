package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.util.Log;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.linphone.core.AudioDevice;
import org.linphone.core.Call;
import org.linphone.core.Core;

/**
 * Định tuyến âm thanh của cuộc gọi: tai nghe dây/Bluetooth trước, rồi loa trong hoặc loa ngoài.
 * Quyết định nằm ở AudioRouteRules; lớp này chỉ gọi API hệ thống và SDK.
 */
final class CallAudioRoute {
    private static final long CHECK_MS = 1200;
    private static final long ATTACH_RETRY_MS = 800;

    private final Context context;
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final AudioManager audio;
    private final Runnable changed;
    private boolean watching;
    private boolean selected;
    private boolean originalSpeaker;
    private boolean scoRequested;
    private boolean scoConnected;
    private int selectedDeviceId = -1;
    private Core core;
    private Call call;
    private AudioDevice previousCallOutput;
    private AudioDeviceInfo previousAndroidOutput;
    private int originalMode;
    private boolean ownsMode;

    /** Nguồn đang yêu cầu gần nhất (không phải nguồn thực tế). */
    private AudioRouteRules.Kind wanted = AudioRouteRules.Kind.NONE;
    /** Đang chờ tai nghe nối xong; chỉ đúng khi yêu cầu là tai nghe. */
    private boolean pendingConnect;
    /** Cuộc gọi có hình: khi tai nghe ngắt thì về loa ngoài thay vì loa trong. */
    private boolean videoOn;
    /** Thế hệ yêu cầu: mỗi lựa chọn mới tăng lên, chuỗi kiểm tra cũ tự hủy. */
    private int generation;
    /** Thiết bị đã biết lúc bắt đầu (và đã được xử lý); lần gọi đầu của Android liệt kê lại chúng. */
    private final Set<Integer> knownIds = new HashSet<>();

    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            if (watching) onDevicesAdded(added);
            changed.run();
        }

        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            if (watching) onDevicesRemoved(removed);
            changed.run();
        }
    };
    private final BroadcastReceiver legacyEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED.equals(intent.getAction())) {
                int state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1);
                scoConnected = state == AudioManager.SCO_AUDIO_STATE_CONNECTED;
                if (scoRequested && state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                        && !isInitialStickyBroadcast()) {
                    stopSco();
                    if (wanted == AudioRouteRules.Kind.BLUETOOTH) {
                        // SCO không nối được: về nguồn thay thế và báo rõ.
                        routeUnavailable("Không nối được tai nghe. Đang dùng nguồn thay thế.");
                        applyFallback(videoOn);
                    }
                }
            } else if (scoRequested && !legacyHeadsetConnected()) {
                stopSco();
                if (wanted == AudioRouteRules.Kind.BLUETOOTH) applyFallback(videoOn);
            }
            changed.run();
        }
    };
    // Keep API 31 types out of fields resolved when Android 10 loads this class.
    private ModernListener modern;

    CallAudioRoute(Context context, Runnable changed) {
        this.context = context;
        this.audio = context.getSystemService(AudioManager.class);
        this.changed = changed;
    }

    void start(Core core, Call call) {
        if (watching) return;
        this.core = core;
        this.call = call;
        watching = true;
        originalSpeaker = audio.isSpeakerphoneOn();
        originalMode = audio.getMode();
        ensureCommunicationMode();
        // Ghi nhận thiết bị đã có để lần gọi đầu của Android không bị coi là thiết bị mới.
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) knownIds.add(device.getId());
        audio.registerAudioDeviceCallback(devices, null);
        if (Build.VERSION.SDK_INT >= 31) {
            modern = new ModernListener();
        } else {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
            filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            context.registerReceiver(legacyEvents, filter);
        }
        autoRoute();
    }

    void close() {
        if (!watching) return;
        watching = false;
        generation++;
        pendingConnect = false;
        wanted = AudioRouteRules.Kind.NONE;
        knownIds.clear();
        handler.removeCallbacksAndMessages(null);
        audio.unregisterAudioDeviceCallback(devices);
        if (Build.VERSION.SDK_INT >= 31) {
            modern.close();
            modern = null;
            if (selectedDeviceId != -1) audio.clearCommunicationDevice();
            selectedDeviceId = -1;
        } else {
            context.unregisterReceiver(legacyEvents);
            stopSco();
            if (selected) audio.setSpeakerphoneOn(originalSpeaker);
        }
        selected = false;
        if (ownsMode && audio.getMode() == AudioManager.MODE_IN_COMMUNICATION) {
            audio.setMode(originalMode);
        }
        ownsMode = false;
        previousCallOutput = null;
        previousAndroidOutput = null;
        call = null;
        core = null;
    }

    /** Khi bắt đầu: có tai nghe thì dùng ngay (dây trước, rồi Bluetooth); không có thì để CallSession chọn loa. */
    private void autoRoute() {
        boolean hasWired;
        boolean hasBluetooth;
        if (Build.VERSION.SDK_INT >= 31) {
            hasWired = findAvailable(AudioRouteRules.Kind.WIRED) != null;
            hasBluetooth = findAvailable(AudioRouteRules.Kind.BLUETOOTH) != null;
        } else {
            hasWired = wired();
            hasBluetooth = legacyHeadsetConnected();
        }
        AudioRouteRules.Kind pick = AudioRouteRules.pickOnStart(hasWired, hasBluetooth, false);
        if (AudioRouteRules.isPrivate(pick)) routeToPrivate(pick, 1);
    }

    /** Thiết bị mới được nối giữa cuộc gọi: dây ưu tiên hơn Bluetooth. Bỏ qua thiết bị đã biết. */
    private void onDevicesAdded(AudioDeviceInfo[] added) {
        AudioRouteRules.Kind best = AudioRouteRules.Kind.NONE;
        for (AudioDeviceInfo device : added) {
            if (!device.isSink()) continue;
            boolean wasKnown = !knownIds.add(device.getId());
            if (!AudioRouteRules.shouldReactTo(wasKnown)) continue;
            AudioRouteRules.Kind kind = AudioRouteRules.onAttach(kindOf(device));
            if (kind == AudioRouteRules.Kind.WIRED || best == AudioRouteRules.Kind.NONE) best = kind;
        }
        if (best != AudioRouteRules.Kind.NONE) routeToPrivate(best, 1);
    }

    private void onDevicesRemoved(AudioDeviceInfo[] removed) {
        for (AudioDeviceInfo device : removed) {
            knownIds.remove(device.getId());
            if (Build.VERSION.SDK_INT >= 31 && device.getId() == selectedDeviceId) {
                audio.clearCommunicationDevice();
                selectedDeviceId = -1;
            }
        }
        for (AudioDeviceInfo device : removed) {
            AudioRouteRules.Kind gone = kindOf(device);
            if (!AudioRouteRules.isPrivate(gone)) continue;
            AudioRouteRules.Kind other = otherPrivate(device.getId());
            AudioRouteRules.Kind next = AudioRouteRules.onDetach(gone, wanted == gone, other, videoOn);
            Log.i("CallGiaDinh", "AUDIO_ROUTE detached=" + gone + " next=" + next);
            if (next == AudioRouteRules.Kind.SPEAKER || next == AudioRouteRules.Kind.EARPIECE) {
                applyFallback(videoOn);
            } else if (next != AudioRouteRules.Kind.NONE) {
                routeToPrivate(next, 1);
            }
            return;
        }
    }

    /** Tai nghe còn lại đang nối (dây được ưu tiên) để chuyển sang khi tai nghe đang dùng ngắt. */
    private AudioRouteRules.Kind otherPrivate(int excludeId) {
        AudioRouteRules.Kind found = AudioRouteRules.Kind.NONE;
        for (AudioDeviceInfo device : outputs()) {
            if (device.getId() == excludeId) continue;
            AudioRouteRules.Kind kind = kindOf(device);
            if (kind == AudioRouteRules.Kind.WIRED) return kind;
            if (kind == AudioRouteRules.Kind.BLUETOOTH) found = kind;
        }
        return found;
    }

    /** Nối tai nghe. Trên Android 12+, Bluetooth đến muộn được kiểm tra lại có giới hạn (SCO). */
    private void routeToPrivate(AudioRouteRules.Kind kind, int tries) {
        if (!watching) return;
        if (Build.VERSION.SDK_INT < 31) {
            selectLegacy(kind == AudioRouteRules.Kind.WIRED ? 0 : 2);
            return;
        }
        AudioDeviceInfo target = findAvailable(kind);
        if (target == null) {
            if (AudioRouteRules.mayRetry(tries)) {
                handler.postDelayed(() -> {
                    if (watching) routeToPrivate(kind, tries + 1);
                }, ATTACH_RETRY_MS);
            } else {
                Log.w("CallGiaDinh", "AUDIO_ROUTE notfound kind=" + kind);
            }
            return;
        }
        if (kind == AudioRouteRules.Kind.BLUETOOTH && !hasBluetoothPermission(null, target)) return;
        applyModern(target);
    }

    /** Nguồn thực tế đang dùng, đọc từ hệ thống. Khi đang chờ tai nghe nối thì trả về nguồn đã yêu cầu. */
    AudioRouteRules.Kind kind() {
        if (connecting()) return wanted;
        if (speaker()) return AudioRouteRules.Kind.SPEAKER;
        if (Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo current = audio.getCommunicationDevice();
            if (current == null) return AudioRouteRules.Kind.NONE;
            return kindOf(current) == AudioRouteRules.Kind.NONE ? AudioRouteRules.Kind.EARPIECE : kindOf(current);
        }
        if (scoConnected) return AudioRouteRules.Kind.BLUETOOTH;
        return wired() ? AudioRouteRules.Kind.WIRED : AudioRouteRules.Kind.EARPIECE;
    }

    /** Cuộc gọi có hình hay không; dùng khi tai nghe ngắt để chọn loa ngoài hay loa trong. */
    void setVideo(boolean on) {
        videoOn = on;
    }

    boolean speaker() {
        AudioDevice output = call == null ? null : call.getOutputAudioDevice();
        if (output != null && !output.getFollowsSystemRoutingPolicy()
                && output.getType() != AudioDevice.Type.Speaker) return false;
        if (Build.VERSION.SDK_INT < 31) return audio.isSpeakerphoneOn();
        AudioDeviceInfo current = audio.getCommunicationDevice();
        return current != null && current.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
    }

    /** Có tai nghe dây hoặc Bluetooth đang kết nối: đầu ra riêng tư, không cần chuyển ra loa ngoài. */
    boolean privateOutputConnected() {
        if (Build.VERSION.SDK_INT >= 31) {
            for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
                int type = device.getType();
                if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                        || type == AudioDeviceInfo.TYPE_USB_HEADSET || bluetooth(device)) return true;
            }
            return false;
        }
        return wired() || legacyHeadsetConnected();
    }

    private void ensureCommunicationMode() {
        if (originalMode == AudioManager.MODE_NORMAL && audio.getMode() == AudioManager.MODE_NORMAL) {
            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
            ownsMode = true;
        }
    }

    /** Đang chờ tai nghe nối xong (chưa thành công). */
    boolean connecting() {
        if (Build.VERSION.SDK_INT >= 31) return pendingConnect;
        return scoRequested && !scoConnected;
    }

    String currentLabel() {
        return AudioRouteRules.label(kind(), connecting(), currentDeviceName());
    }

    /** Tên tai nghe đang dùng (chỉ Android 12 trở lên đọc được từ hệ thống). */
    private String currentDeviceName() {
        if (Build.VERSION.SDK_INT < 31) return "";
        AudioDeviceInfo current = audio.getCommunicationDevice();
        return current == null || current.getProductName() == null ? "" : current.getProductName().toString();
    }

    /** Có tai nghe dây hoặc Bluetooth để dùng: nút nguồn tiếng mở bảng chọn thay vì bật/tắt loa. */
    boolean hasPrivateOutput() {
        return privateOutputConnected();
    }

    void toggleSpeaker() {
        if (!watching) return;
        if (speaker()) restoreOtherOutput(true);
        else selectSpeaker();
    }

    private void selectSpeaker() {
        ensureCommunicationMode();
        if (Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo current = audio.getCommunicationDevice();
            if (current != null && current.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                previousAndroidOutput = current;
                previousCallOutput = call.getOutputAudioDevice();
            }
            AudioDeviceInfo target = findAndroidOutput(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
            if (target == null || !applyModern(target)) routeUnavailable("Không chuyển được sang loa ngoài.");
        } else {
            previousCallOutput = call.getOutputAudioDevice();
            setCallOutput(findCallOutput(AudioDevice.Type.Speaker));
            selectLegacy(1);
        }
    }

    private void restoreOtherOutput(boolean restoreAndroid) {
        if (call == null) return;
        if (Build.VERSION.SDK_INT >= 31 && restoreAndroid) {
            AudioDeviceInfo target = null;
            for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
                if (previousAndroidOutput != null && device.getId() == previousAndroidOutput.getId()) {
                    target = device;
                    break;
                }
            }
            if (target == null) target = findAndroidOutput(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
            if (target == null) {
                // Máy không có loa trong (máy tính bảng): giữ loa ngoài, không báo lỗi.
                previousCallOutput = null;
                previousAndroidOutput = null;
                changed.run();
                return;
            }
            if (!hasBluetoothPermission(null, target)) return;
            if (!applyModern(target)) {
                routeUnavailable("Không chuyển được khỏi loa ngoài.");
                return;
            }
        } else {
            if (previousCallOutput != null && previousCallOutput.getType() != AudioDevice.Type.Speaker) {
                setCallOutput(previousCallOutput);
            } else {
                setCallOutput(findCallOutput(AudioDevice.Type.Earpiece));
            }
            if (restoreAndroid) selectLegacy(0);
        }
        previousCallOutput = null;
        previousAndroidOutput = null;
        changed.run();
    }

    /** Nguồn thay thế (loa trong hoặc loa ngoài) sau khi tai nghe ngắt hoặc không nối được. */
    private void applyFallback(boolean video) {
        pendingConnect = false;
        if (Build.VERSION.SDK_INT < 31) {
            selectLegacy(video ? 1 : 0);
            return;
        }
        applyFallbackModern(video);
    }

    @androidx.annotation.RequiresApi(31)
    private void applyFallbackModern(boolean video) {
        AudioDeviceInfo earpiece = findAndroidOutput(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
        AudioRouteRules.Kind kind = AudioRouteRules.fallbackAfterFailure(video, earpiece != null);
        AudioDeviceInfo target = kind == AudioRouteRules.Kind.SPEAKER
                ? findAndroidOutput(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) : earpiece;
        if (target == null || !applyModern(target)) routeUnavailable("Không chuyển được sang loa ngoài.");
        changed.run();
    }

    private AudioDevice findCallOutput(AudioDevice.Type type) {
        if (type == null) return null;
        AudioDevice current = call.getOutputAudioDevice();
        AudioDevice candidate = null;
        for (AudioDevice device : core.getExtendedAudioDevices()) {
            if (device.getType() != type || !device.hasCapability(AudioDevice.Capabilities.CapabilityPlay)) continue;
            if (current != null && device.getDriverName().equals(current.getDriverName())) return device;
            if (candidate == null) candidate = device;
        }
        return candidate;
    }

    private void setCallOutput(AudioDevice device) {
        if (device != null) call.setOutputAudioDevice(device);
    }

    /** Yêu cầu nguồn mới (tăng thế hệ, hủy chuỗi kiểm tra cũ). */
    @androidx.annotation.RequiresApi(31)
    private boolean applyModern(AudioDeviceInfo device) {
        int gen = ++generation;
        return applyModern(device, 1, gen);
    }

    /**
     * Yêu cầu nguồn rồi kiểm tra lại sau 1,2 giây bằng getCommunicationDevice(). Thành công khi loại thực tế khớp loại
     * đã yêu cầu. Lệch phía SIP thì sửa một lần. Chưa khớp thì thử lại có giới hạn. Hết lượt: tai nghe đi vào nhánh
     * thất bại (nguồn thay thế); loa thì báo lỗi.
     */
    @androidx.annotation.RequiresApi(31)
    private boolean applyModern(AudioDeviceInfo device, int attempt, int gen) {
        if (call == null) return false;
        AudioRouteRules.Kind kind = kindOf(device);
        boolean priv = AudioRouteRules.waitsForConnect(kind);
        ensureCommunicationMode();
        wanted = kind;
        pendingConnect = priv;
        if (!requestAndroidOutput(device)) {
            if (priv) failPrivate();
            return false;
        }
        AudioDevice current = call.getOutputAudioDevice();
        AudioDevice.Type type = sipType(device);
        // Leave policy-routed streams on their driver. Explicitly routed streams need a matching SDK output.
        if (current == null || !current.getFollowsSystemRoutingPolicy()) {
            AudioDevice target = findCallOutput(type);
            if (target != null && (current == null || !target.getId().equals(current.getId()))) {
                setCallOutput(target);
                requestAndroidOutput(device);
            }
        }
        changed.run();
        handler.postDelayed(() -> {
            if (!watching || !AudioRouteRules.isCurrent(gen, generation)) return;
            AudioDeviceInfo actual = audio.getCommunicationDevice();
            AudioRouteRules.Kind actualKind = actual == null ? AudioRouteRules.Kind.NONE : kindOf(actual);
            boolean androidOk = AudioRouteRules.routeMatches(kind, actualKind);
            AudioDevice sip = call == null ? null : call.getOutputAudioDevice();
            boolean sipTypeOk = sip != null && sip.getType() == type;
            boolean sipFollows = sip == null || sip.getFollowsSystemRoutingPolicy();
            Log.i("CallGiaDinh", "AUDIO_ROUTE requested=" + kind + " actual=" + actualKind
                    + " attempt=" + attempt + " sip=" + (sip == null ? "none" : sip.getType())
                    + " driver=" + (sip == null ? "none" : sip.getDriverName())
                    + " mode=" + audio.getMode() + " matching=" + androidOk);
            if (androidOk) {
                if (AudioRouteRules.sipNeedsFix(sipFollows, sipTypeOk) && type != null) {
                    setCallOutput(findCallOutput(type));
                    Log.i("CallGiaDinh", "AUDIO_ROUTE sip_fix requested=" + kind);
                }
                pendingConnect = false;
                changed.run();
                return;
            }
            if (AudioRouteRules.mayRetry(attempt)) {
                Log.w("CallGiaDinh", "AUDIO_ROUTE retry=" + attempt + " requested=" + kind);
                changed.run();
                applyModern(device, attempt + 1, gen);
                return;
            }
            pendingConnect = false;
            if (priv) {
                failPrivate();
            } else {
                routeUnavailable("Không chuyển được nguồn âm thanh.");
                changed.run();
            }
        }, CHECK_MS);
        return true;
    }

    /** Tai nghe không nối được: báo rõ rồi về nguồn thay thế (có hình: loa ngoài; thoại: loa trong). */
    @androidx.annotation.RequiresApi(31)
    private void failPrivate() {
        pendingConnect = false;
        routeUnavailable("Không nối được tai nghe. Đang dùng nguồn thay thế.");
        applyFallback(videoOn);
    }

    private void routeUnavailable(String message) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
    }

    private static AudioDevice.Type sipType(AudioDeviceInfo device) {
        switch (device.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return AudioDevice.Type.Speaker;
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return AudioDevice.Type.Earpiece;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case AudioDeviceInfo.TYPE_BLE_HEADSET: return AudioDevice.Type.Bluetooth;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return AudioDevice.Type.Headset;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return AudioDevice.Type.Headphones;
            case AudioDeviceInfo.TYPE_USB_HEADSET: return AudioDevice.Type.GenericUsb;
            case AudioDeviceInfo.TYPE_HEARING_AID: return AudioDevice.Type.HearingAid;
            default: return null;
        }
    }

    /** Loại nguồn của một thiết bị đầu ra Android (NONE nếu không thuộc các loại được hỗ trợ). */
    private static AudioRouteRules.Kind kindOf(AudioDeviceInfo device) {
        int type = device.getType();
        if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return AudioRouteRules.Kind.SPEAKER;
        if (type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) return AudioRouteRules.Kind.EARPIECE;
        if (wiredType(device)) return AudioRouteRules.Kind.WIRED;
        if (bluetooth(device)) return AudioRouteRules.Kind.BLUETOOTH;
        return AudioRouteRules.Kind.NONE;
    }

    /** Thiết bị đầu ra có thể chọn: trên Android 12+ là danh sách giao tiếp (không gồm thiết bị thu). */
    private List<AudioDeviceInfo> outputs() {
        if (Build.VERSION.SDK_INT >= 31) return audio.getAvailableCommunicationDevices();
        List<AudioDeviceInfo> list = new ArrayList<>();
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (device.isSink()) list.add(device);
        }
        return list;
    }

    @androidx.annotation.RequiresApi(31)
    private AudioDeviceInfo findAvailable(AudioRouteRules.Kind kind) {
        for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
            if (kindOf(device) == kind) return device;
        }
        return null;
    }

    @androidx.annotation.RequiresApi(31)
    private AudioDeviceInfo findAndroidOutput(int type) {
        for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
            if (device.getType() == type) return device;
        }
        return null;
    }

    @androidx.annotation.RequiresApi(31)
    private void clearAndroidOutput() {
        generation++;
        pendingConnect = false;
        wanted = AudioRouteRules.Kind.NONE;
        audio.clearCommunicationDevice();
        selectedDeviceId = -1;
    }

    /** Hộp thoại chọn nguồn; mục đang dùng được đánh dấu. Cần một Activity đang hiển thị. */
    AlertDialog showPicker(Activity activity) {
        List<String> labels = new ArrayList<>();
        List<Runnable> choices = new ArrayList<>();
        int checked = 0;
        if (Build.VERSION.SDK_INT >= 31) {
            labels.add("Tự động");
            choices.add(() -> {
                restoreOtherOutput(false);
                clearAndroidOutput();
                changed.run();
            });
            for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
                if (device.getId() == selectedDeviceId) checked = labels.size();
                labels.add(label(device));
                choices.add(device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        ? this::selectSpeaker : () -> selectModern(activity, device));
            }
        } else {
            labels.add(wired() ? "Tai nghe dây" : "Loa thoại hoặc thiết bị mặc định");
            choices.add(() -> restoreOtherOutput(true));
            labels.add("Loa ngoài");
            choices.add(this::selectSpeaker);
            if (legacyHeadsetConnected()) {
                labels.add("Bluetooth");
                choices.add(() -> {
                    restoreOtherOutput(false);
                    selectLegacy(2);
                });
            }
            if (wanted == AudioRouteRules.Kind.SPEAKER) checked = 1;
            else if (wanted == AudioRouteRules.Kind.BLUETOOTH) checked = 2;
            checked = Math.min(checked, labels.size() - 1);
        }
        return new AlertDialog.Builder(activity).setTitle("Nguồn âm thanh · " + currentLabel())
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (dialog, index) -> {
                    dialog.dismiss();
                    if (watching) choices.get(index).run();
                }).show();
    }

    @androidx.annotation.RequiresApi(31)
    private void selectModern(Activity activity, AudioDeviceInfo device) {
        if (hasBluetoothPermission(activity, device) && !applyModern(device)
                && !AudioRouteRules.waitsForConnect(kindOf(device))) {
            routeUnavailable("Không chuyển được nguồn âm thanh.");
        }
    }

    private boolean hasBluetoothPermission(Activity activity, AudioDeviceInfo device) {
        if (bluetooth(device) && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            if (activity == null) {
                routeUnavailable("Cấp quyền Thiết bị lân cận để dùng Bluetooth.");
                return false;
            }
            new AlertDialog.Builder(activity).setMessage("Cấp quyền Thiết bị lân cận để dùng Bluetooth.")
                    .setPositiveButton("Quyền ứng dụng", (dialog, which) ->
                            activity.startActivity(new Intent(activity, PermissionsActivity.class)))
                    .setNegativeButton("Hủy", null).show();
            return false;
        }
        return true;
    }

    @androidx.annotation.RequiresApi(31)
    private boolean requestAndroidOutput(AudioDeviceInfo device) {
        try {
            if (audio.setCommunicationDevice(device)) {
                selectedDeviceId = device.getId();
                return true;
            }
        } catch (IllegalArgumentException | SecurityException ignored) {
            // The selected device may have disconnected while the picker was open.
        }
        return false;
    }

    private void selectLegacy(int route) {
        wanted = route == 1 ? AudioRouteRules.Kind.SPEAKER
                : route == 2 ? AudioRouteRules.Kind.BLUETOOTH
                : (wired() ? AudioRouteRules.Kind.WIRED : AudioRouteRules.Kind.EARPIECE);
        if (route != 2) stopSco();
        audio.setSpeakerphoneOn(route == 1);
        selected = true;
        if (route == 2 && !scoRequested && legacyHeadsetConnected()) {
            scoRequested = true;
            audio.startBluetoothSco();
            audio.setBluetoothScoOn(true);
        }
        changed.run();
    }

    private void stopSco() {
        if (!scoRequested) return;
        scoRequested = false;
        scoConnected = false;
        audio.setBluetoothScoOn(false);
        audio.stopBluetoothSco();
    }

    private boolean legacyHeadsetConnected() {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        try {
            return adapter != null
                    && adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothAdapter.STATE_CONNECTED;
        } catch (SecurityException ignored) {
            return false;
        }
    }

    private boolean wired() {
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (wiredType(device)) return true;
        }
        return false;
    }

    private static boolean wiredType(AudioDeviceInfo device) {
        int type = device.getType();
        return type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                || type == AudioDeviceInfo.TYPE_USB_HEADSET;
    }

    private static boolean bluetooth(AudioDeviceInfo device) {
        int type = device.getType();
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_HEARING_AID) return true;
        // Loại BLE chỉ có từ Android 12 (API 31); máy cũ không có thiết bị loại này.
        return Build.VERSION.SDK_INT >= 31
                && (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER);
    }

    private static String label(AudioDeviceInfo device) {
        switch (device.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "Loa ngoài";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "Loa thoại";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "Tai nghe dây · " + device.getProductName();
            default: return (bluetooth(device) ? "Bluetooth · " : "") + device.getProductName();
        }
    }

    @androidx.annotation.RequiresApi(31)
    private final class ModernListener {
        private final AudioManager.OnCommunicationDeviceChangedListener listener = device -> changed.run();

        ModernListener() {
            audio.addOnCommunicationDeviceChangedListener(context.getMainExecutor(), listener);
        }

        void close() {
            audio.removeOnCommunicationDeviceChangedListener(listener);
        }
    }
}
