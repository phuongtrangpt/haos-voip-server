package vn.vietphuong.voip;

import android.os.Handler;
import android.os.Looper;

/**
 * Cho luồng chuyển tệp biết đang có cuộc gọi để nhường băng thông. Trạng thái cuộc gọi chỉ được đọc trên luồng chính,
 * nên một nhịp ngắn chép nó sang cờ volatile trong lúc có tệp đang chuyển.
 */
final class CallPause {
    private static final long TICK_MS = 300;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean active;
    private static int users;
    private static final Runnable TICK = new Runnable() {
        @Override public void run() {
            active = ActiveCallService.busy();
            MAIN.postDelayed(this, TICK_MS);
        }
    };

    private CallPause() {
    }

    static synchronized void enter() {
        if (users++ == 0) MAIN.post(TICK);
    }

    static synchronized void leave() {
        if (--users == 0) MAIN.removeCallbacks(TICK);
    }

    static boolean active() {
        return active;
    }
}
