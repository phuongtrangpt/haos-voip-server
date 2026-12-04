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
import java.util.ArrayList;
import java.util.List;
import org.linphone.core.AudioDevice;
import org.linphone.core.Call;
import org.linphone.core.Core;

final class CallAudioRoute {
    private final Activity activity;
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
    private boolean speakerRequested;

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

    CallAudioRoute(Activity activity, Runnable changed) {
        this.activity = activity;
        this.audio = activity.getSystemService(AudioManager.class);
        this.changed = changed;
    }

    void start(Core core, Call call) {
        if (watching) return;
        this.core = core;
        this.call = call;
        watching = true;
        originalSpeaker = audio.isSpeakerphoneOn();
        audio.registerAudioDeviceCallback(devices, null);
        if (Build.VERSION.SDK_INT >= 31) {
            modern = new ModernListener();
        } else {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
            filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            activity.registerReceiver(legacyEvents, filter);
        }
    }

    void close() {
        if (!watching) return;
        watching = false;
        audio.unregisterAudioDeviceCallback(devices);
        if (Build.VERSION.SDK_INT >= 31) {
            modern.close();
            modern = null;
            if (selectedDeviceId != -1) audio.clearCommunicationDevice();
            selectedDeviceId = -1;
        } else {
            activity.unregisterReceiver(legacyEvents);
            stopSco();
            if (selected) audio.setSpeakerphoneOn(originalSpeaker);
        }
        selected = false;
        speakerRequested = false;
        previousCallOutput = null;
        previousAndroidOutput = null;
        call = null;
        core = null;
    }

    boolean speaker() {
        if (speakerRequested && call != null) {
            AudioDevice output = call.getOutputAudioDevice();
            if (output != null && output.getType() == AudioDevice.Type.Speaker
                    && !output.getFollowsSystemRoutingPolicy()) return true;
        }
        if (Build.VERSION.SDK_INT < 31) return audio.isSpeakerphoneOn();
        AudioDeviceInfo current = audio.getCommunicationDevice();
        return current != null && current.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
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
        if (!speakerRequested) {
            previousCallOutput = call.getOutputAudioDevice();
            if (Build.VERSION.SDK_INT >= 31) previousAndroidOutput = audio.getCommunicationDevice();
        }
        speakerRequested = true;

        // Linphone can pin its playback device independently of Android's communication route.
        setCallOutput(findCallOutput(AudioDevice.Type.Speaker));

        if (Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo device = findAndroidOutput(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
            boolean accepted = device != null && requestAndroidOutput(device);
            if (!accepted && !speaker()) {
                restoreOtherOutput(false);
                Toast.makeText(activity, "Không chuyển được sang loa ngoài.", Toast.LENGTH_SHORT).show();
            }
        } else {
            selectLegacy(1);
        }
        changed.run();
    }

    private void restoreOtherOutput(boolean restoreAndroid) {
        if (call == null) return;
        if (speakerRequested || restoreAndroid) {
            AudioDevice output = previousCallOutput;
            if (output == null || output.getType() == AudioDevice.Type.Speaker) {
                output = findCallOutput(AudioDevice.Type.Earpiece);
            }
            setCallOutput(output);
        }
        speakerRequested = false;
        previousCallOutput = null;

        if (restoreAndroid) {
            if (Build.VERSION.SDK_INT >= 31) {
                AudioDeviceInfo device = previousAndroidOutput;
                if (device == null || device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    device = findAndroidOutput(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
                }
                if (device == null || !requestAndroidOutput(device)) clearAndroidOutput();
            } else {
                selectLegacy(0);
            }
        }
        previousAndroidOutput = null;
        changed.run();
    }

    private AudioDevice findCallOutput(AudioDevice.Type type) {
        for (AudioDevice device : core.getExtendedAudioDevices()) {
            if (device.getType() == type && device.hasCapability(AudioDevice.Capabilities.CapabilityPlay)) {
                return device;
            }
        }
        return null;
    }

    private void setCallOutput(AudioDevice device) {
        if (device != null) call.setOutputAudioDevice(device);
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

    AlertDialog showPicker() {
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
                        ? this::selectSpeaker : () -> selectModern(device));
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
    private void selectModern(AudioDeviceInfo device) {
        if (bluetooth(device) && activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            new AlertDialog.Builder(activity).setMessage("Cấp quyền Thiết bị lân cận để dùng Bluetooth.")
                    .setPositiveButton("Quyền ứng dụng", (dialog, which) ->
                            activity.startActivity(new Intent(activity, PermissionsActivity.class)))
                    .setNegativeButton("Hủy", null).show();
            return;
        }
        restoreOtherOutput(false);
        if (requestAndroidOutput(device)) {
            changed.run();
        } else {
            Toast.makeText(activity, "Không chuyển được nguồn âm thanh.", Toast.LENGTH_SHORT).show();
        }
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
        BluetoothManager manager = activity.getSystemService(BluetoothManager.class);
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
            audio.addOnCommunicationDeviceChangedListener(activity.getMainExecutor(), listener);
        }

        void close() {
            audio.removeOnCommunicationDeviceChangedListener(listener);
        }
    }
}
