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
import android.widget.Toast;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import org.linphone.core.AudioDevice;
import org.linphone.core.Call;
import org.linphone.core.Core;

final class CallAudioRoute {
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

    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { changed.run(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            for (AudioDeviceInfo device : removed) {
                if (Build.VERSION.SDK_INT >= 31 && device.getId() == selectedDeviceId) {
                    audio.clearCommunicationDevice();
                    selectedDeviceId = -1;
                    break;
                }
            }
            changed.run();
        }
    };
    private final BroadcastReceiver legacyEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED.equals(intent.getAction())) {
                int state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1);
                scoConnected = state == AudioManager.SCO_AUDIO_STATE_CONNECTED;
                if (scoRequested && state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                        && !isInitialStickyBroadcast()) stopSco();
            } else if (scoRequested && !legacyHeadsetConnected()) {
                stopSco();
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
        audio.registerAudioDeviceCallback(devices, null);
        if (Build.VERSION.SDK_INT >= 31) {
            modern = new ModernListener();
        } else {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
            filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            context.registerReceiver(legacyEvents, filter);
        }
    }

    void close() {
        if (!watching) return;
        watching = false;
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

    String currentLabel() {
        if (speaker()) return "Loa ngoài";
        if (Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo current = audio.getCommunicationDevice();
            return current == null ? "Tự động" : label(current);
        }
        if (scoConnected) return "Bluetooth";
        if (scoRequested) return "Đang kết nối Bluetooth";
        return wired() ? "Tai nghe dây" : "Loa thoại hoặc thiết bị mặc định";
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
                if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                        || (target == null && device.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        && !bluetooth(device))) target = device;
            }
            if (target == null) {
                routeUnavailable("Máy chỉ có loa ngoài. Kết nối tai nghe để đổi đầu ra.");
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

    @androidx.annotation.RequiresApi(31)
    private boolean applyModern(AudioDeviceInfo device) {
        ensureCommunicationMode();
        if (!requestAndroidOutput(device)) return false;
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
            if (!watching || selectedDeviceId != device.getId()) return;
            AudioDeviceInfo actual = audio.getCommunicationDevice();
            AudioDevice sip = call.getOutputAudioDevice();
            boolean matching = actual != null && actual.getId() == device.getId()
                    && (sip == null || type == null || sip.getType() == type || sip.getFollowsSystemRoutingPolicy());
            Log.i("CallGiaDinh", "AUDIO_ROUTE requested=" + device.getType()
                    + " actual=" + (actual == null ? -1 : actual.getType())
                    + " sip=" + (sip == null ? "none" : sip.getType())
                    + " driver=" + (sip == null ? "none" : sip.getDriverName())
                    + " mode=" + audio.getMode() + " matching=" + matching);
            changed.run();
            if (!matching) routeUnavailable("Thiết bị chưa chuyển sang nguồn âm thanh đã chọn.");
        }, 1200);
        return true;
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

    @androidx.annotation.RequiresApi(31)
    private AudioDeviceInfo findAndroidOutput(int type) {
        for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
            if (device.getType() == type) return device;
        }
        return null;
    }

    @androidx.annotation.RequiresApi(31)
    private void clearAndroidOutput() {
        audio.clearCommunicationDevice();
        selectedDeviceId = -1;
    }

    /** Hộp thoại cần một Activity đang hiển thị; định tuyến vẫn thuộc phiên gọi. */
    AlertDialog showPicker(Activity activity) {
        List<String> labels = new ArrayList<>();
        List<Runnable> choices = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            labels.add("Tự động");
            choices.add(() -> {
                restoreOtherOutput(false);
                clearAndroidOutput();
                changed.run();
            });
            for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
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
        }
        return new AlertDialog.Builder(activity).setTitle("Nguồn âm thanh · " + currentLabel())
                .setItems(labels.toArray(new String[0]), (dialog, index) -> {
                    if (watching) choices.get(index).run();
                }).show();
    }

    @androidx.annotation.RequiresApi(31)
    private void selectModern(Activity activity, AudioDeviceInfo device) {
        if (hasBluetoothPermission(activity, device) && !applyModern(device)) {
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
            int type = device.getType();
            if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    || type == AudioDeviceInfo.TYPE_USB_HEADSET) return true;
        }
        return false;
    }

    private static boolean bluetooth(AudioDeviceInfo device) {
        int type = device.getType();
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                || type == AudioDeviceInfo.TYPE_BLE_SPEAKER || type == AudioDeviceInfo.TYPE_HEARING_AID;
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
