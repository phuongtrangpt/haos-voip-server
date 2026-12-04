package vn.vietphuong.voip;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothHeadset;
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
import android.os.Handler;
import java.util.ArrayList;
import java.util.List;

final class CallAudioRoute {
    private final Activity activity;
    private final AudioManager audio;
    private final Runnable changed;
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { changed.run(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { changed.run(); }
    };
    private final BroadcastReceiver legacyEvents = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (scoRequested && (!headsetConnected()
                    || (AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED.equals(intent.getAction())
                    && intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) == AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                    && intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE, -1)
                    != AudioManager.SCO_AUDIO_STATE_ERROR))) {
                stopSco();
            }
            changed.run();
        }
    };
    private Object communicationListener;
    private AlertDialog picker;
    private boolean running;
    private boolean ownRoute;
    private boolean scoRequested;
    private boolean legacySpeaker;

    CallAudioRoute(Activity activity, Runnable changed) {
        this.activity = activity;
        this.changed = changed;
        audio = activity.getSystemService(AudioManager.class);
    }

    void start(Handler handler) {
        if (running) return;
        running = true;
        audio.registerAudioDeviceCallback(devices, handler);
        if (Build.VERSION.SDK_INT >= 31) {
            listenForCommunicationDevice();
        } else {
            legacySpeaker = audio.isSpeakerphoneOn();
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
            filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            androidx.core.content.ContextCompat.registerReceiver(activity, legacyEvents, filter,
                    androidx.core.content.ContextCompat.RECEIVER_EXPORTED);
        }
    }

    @androidx.annotation.RequiresApi(31)
    private void listenForCommunicationDevice() {
        AudioManager.OnCommunicationDeviceChangedListener listener = device -> changed.run();
        audio.addOnCommunicationDeviceChangedListener(activity.getMainExecutor(), listener);
        communicationListener = listener;
    }

    boolean speakerOn() {
        return type() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
    }

    boolean bluetoothOn() {
        return bluetooth(type());
    }

    private int type() {
        if (Build.VERSION.SDK_INT >= 31) {
            AudioDeviceInfo current = audio.getCommunicationDevice();
            return current == null ? AudioDeviceInfo.TYPE_UNKNOWN : current.getType();
        }
        if (audio.isSpeakerphoneOn()) return AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;
        if (audio.isBluetoothScoOn()) return AudioDeviceInfo.TYPE_BLUETOOTH_SCO;
        return wiredConnected() ? AudioDeviceInfo.TYPE_WIRED_HEADSET : AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
    }

    void toggleSpeaker() {
        if (!running) return;
        if (Build.VERSION.SDK_INT >= 31) {
            if (speakerOn()) select(null);
            else for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
                if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    select(device);
                    break;
                }
            }
        } else {
            stopSco();
            audio.setSpeakerphoneOn(!audio.isSpeakerphoneOn());
            ownRoute = true;
        }
        changed.run();
    }

    void showPicker() {
        if (!running) return;
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        boolean mayUseBluetooth = Build.VERSION.SDK_INT < 31
                || activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        labels.add("Tự động");
        actions.add(() -> {
            if (Build.VERSION.SDK_INT >= 31) select(null);
            else selectLegacy(AudioDeviceInfo.TYPE_UNKNOWN);
        });
        if (Build.VERSION.SDK_INT >= 31) {
            for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
                int type = device.getType();
                if (bluetooth(type) && !mayUseBluetooth) continue;
                String label = name(type);
                if (label == null) continue;
                labels.add(bluetooth(type) ? label + " · " + device.getProductName() : label);
                actions.add(() -> select(device));
            }
        } else {
            addLegacy(labels, actions, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
            if (wiredConnected()) addLegacy(labels, actions, AudioDeviceInfo.TYPE_WIRED_HEADSET);
            else if (hasOutput(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)) {
                addLegacy(labels, actions, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
            }
            if (headsetConnected()) addLegacy(labels, actions, AudioDeviceInfo.TYPE_BLUETOOTH_SCO);
        }
        picker = new AlertDialog.Builder(activity).setTitle("Nguồn âm thanh")
                .setItems(labels.toArray(new String[0]), (dialog, selected) -> {
                    if (!running) return;
                    actions.get(selected).run();
                    changed.run();
                }).setNegativeButton("Đóng", null).create();
        if (!mayUseBluetooth) {
            picker.setOnShowListener(dialog -> android.widget.Toast.makeText(activity,
                    "Bật Thiết bị lân cận trong Quyền ứng dụng để chọn Bluetooth.",
                    android.widget.Toast.LENGTH_LONG).show());
        }
        picker.show();
    }

    private void addLegacy(List<String> labels, List<Runnable> actions, int type) {
        labels.add(name(type));
        actions.add(() -> selectLegacy(type));
    }

    @androidx.annotation.RequiresApi(31)
    private void select(AudioDeviceInfo device) {
        if (device == null) {
            audio.clearCommunicationDevice();
            ownRoute = false;
            return;
        }
        try {
            if (audio.setCommunicationDevice(device)) {
                ownRoute = true;
                return;
            }
        } catch (IllegalArgumentException | SecurityException unavailable) {
            // The device can disappear while the picker is open.
        }
        android.widget.Toast.makeText(activity, "Nguồn âm thanh hiện không khả dụng.",
                android.widget.Toast.LENGTH_SHORT).show();
    }

    private void selectLegacy(int type) {
        stopSco();
        audio.setSpeakerphoneOn(type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
        ownRoute = true;
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && headsetConnected()) {
            scoRequested = true;
            audio.startBluetoothSco();
            audio.setBluetoothScoOn(true);
        }
    }

    private boolean headsetConnected() {
        android.bluetooth.BluetoothManager manager = activity.getSystemService(android.bluetooth.BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) return false;
        try {
            return adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED;
        } catch (SecurityException unavailable) {
            return false;
        }
    }

    private boolean wiredConnected() {
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = device.getType();
            if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    || type == AudioDeviceInfo.TYPE_USB_HEADSET) return true;
        }
        return false;
    }

    private boolean hasOutput(int type) {
        for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (device.getType() == type) return true;
        }
        return false;
    }

    private static boolean bluetooth(int type) {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                || type == AudioDeviceInfo.TYPE_HEARING_AID;
    }

    private static String name(int type) {
        if (bluetooth(type)) return "Bluetooth";
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "Loa ngoài";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "Loa thoại";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "Tai nghe dây";
            default: return null;
        }
    }

    private void stopSco() {
        if (!scoRequested) return;
        scoRequested = false;
        audio.setBluetoothScoOn(false);
        audio.stopBluetoothSco();
    }

    void close() {
        if (!running) return;
        running = false;
        if (picker != null) picker.dismiss();
        audio.unregisterAudioDeviceCallback(devices);
        if (Build.VERSION.SDK_INT >= 31) {
            if (communicationListener != null) audio.removeOnCommunicationDeviceChangedListener(
                    (AudioManager.OnCommunicationDeviceChangedListener) communicationListener);
            communicationListener = null;
            if (ownRoute) audio.clearCommunicationDevice();
        } else {
            activity.unregisterReceiver(legacyEvents);
            stopSco();
            if (ownRoute) audio.setSpeakerphoneOn(legacySpeaker);
        }
        ownRoute = false;
    }
}
