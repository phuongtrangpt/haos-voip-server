package vn.vietphuong.voip;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

/**
 * Khóa CPU (PARTIAL_WAKE_LOCK) và Wi-Fi độ trễ thấp cho cuộc gọi. Quyết định nằm ở CallLockRules.
 *
 * CPU có thời hạn an toàn và được gia hạn định kỳ khi còn cuộc gọi; nhả ngay khi không còn gì. Không giữ khóa khi không
 * có cuộc gọi. Mọi lời gọi đều an toàn khi chạy lặp lại (đồng bộ theo trạng thái mong muốn).
 */
final class CallWakeLocks {
    private static final String TAG = "CallGiaDinh";

    private final PowerManager.WakeLock cpu;
    private final WifiManager.WifiLock wifi;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable renew = this::renewCpu;
    private boolean cpuHeld;
    private boolean wifiHeld;

    CallWakeLocks(Context context) {
        Context app = context.getApplicationContext();
        PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
        PowerManager.WakeLock lock = null;
        WifiManager.WifiLock wl = null;
        try {
            if (pm != null) {
                lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CallGiaDinh:cuocgoi");
                lock.setReferenceCounted(false);
            }
        } catch (SecurityException e) {
            Log.w(TAG, "WAKE_LOCK_UNAVAILABLE " + e.getClass().getSimpleName());
        }
        try {
            if (wm != null) {
                wl = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "CallGiaDinh:wifi");
                wl.setReferenceCounted(false);
            }
        } catch (SecurityException | UnsupportedOperationException e) {
            Log.w(TAG, "WIFI_LOCK_UNAVAILABLE " + e.getClass().getSimpleName());
        }
        this.cpu = lock;
        this.wifi = wl;
    }

    /** Đồng bộ khóa với trạng thái mong muốn. Gọi thoải mái; chỉ đổi khi trạng thái thay đổi hoặc cần gia hạn. */
    void sync(boolean cpuWanted, boolean wifiWanted) {
        if (cpu != null) {
            if (cpuWanted && !cpuHeld) {
                acquireCpu();
                handler.removeCallbacks(renew);
                handler.postDelayed(renew, CallLockRules.CPU_RENEW_MS);
            } else if (!cpuWanted && cpuHeld) {
                handler.removeCallbacks(renew);
                try {
                    cpu.release();
                } catch (RuntimeException e) {
                    Log.w(TAG, "WAKE_CPU_RELEASE_FAILED " + e.getClass().getSimpleName());
                }
                cpuHeld = false;
                Log.i(TAG, "WAKE_CPU released");
            }
        }
        if (wifi != null) {
            if (wifiWanted && !wifiHeld) {
                try {
                    wifi.acquire();
                    wifiHeld = true;
                    Log.i(TAG, "WAKE_WIFI acquired");
                } catch (RuntimeException e) {
                    Log.w(TAG, "WAKE_WIFI_FAILED " + e.getClass().getSimpleName());
                }
            } else if (!wifiWanted && wifiHeld) {
                try {
                    wifi.release();
                } catch (RuntimeException e) {
                    Log.w(TAG, "WAKE_WIFI_RELEASE_FAILED " + e.getClass().getSimpleName());
                }
                wifiHeld = false;
                Log.i(TAG, "WAKE_WIFI released");
            }
        }
    }

    /** Nhả mọi khóa (khi dịch vụ dừng). */
    void release() {
        sync(false, false);
    }

    private void acquireCpu() {
        try {
            cpu.acquire(CallLockRules.CPU_TIMEOUT_MS);
            cpuHeld = true;
            Log.i(TAG, "WAKE_CPU acquired");
        } catch (RuntimeException e) {
            Log.w(TAG, "WAKE_CPU_FAILED " + e.getClass().getSimpleName());
        }
    }

    /** Gia hạn khi còn cuộc gọi: nạp lại thời hạn an toàn để khóa không hết hạn giữa chừng. */
    private void renewCpu() {
        if (!cpuHeld || cpu == null) return;
        try {
            cpu.acquire(CallLockRules.CPU_TIMEOUT_MS);
            Log.i(TAG, "WAKE_CPU renewed");
        } catch (RuntimeException e) {
            Log.w(TAG, "WAKE_CPU_RENEW_FAILED " + e.getClass().getSimpleName());
        }
        handler.postDelayed(renew, CallLockRules.CPU_RENEW_MS);
    }
}
