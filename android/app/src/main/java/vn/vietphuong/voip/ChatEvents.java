package vn.vietphuong.voip;

import android.os.Handler;
import android.os.Looper;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/** Báo cho khung chat đang mở biết tin hoặc tệp vừa đổi. Gọi được từ mọi luồng, người nghe chạy trên luồng chính. */
final class ChatEvents {
    interface Listener {
        /** Danh sách tin hoặc trạng thái gửi của tin chữ đã đổi. */
        void messagesChanged();

        /** Trạng thái hoặc tiến độ của một tệp đã đổi. */
        void fileChanged(String id);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<Listener> LISTENERS = new CopyOnWriteArraySet<>();

    private ChatEvents() {
    }

    static void add(Listener listener) {
        LISTENERS.add(listener);
    }

    static void remove(Listener listener) {
        LISTENERS.remove(listener);
    }

    static void messages() {
        if (LISTENERS.isEmpty()) return;
        MAIN.post(() -> LISTENERS.forEach(Listener::messagesChanged));
    }

    static void file(String id) {
        if (LISTENERS.isEmpty()) return;
        MAIN.post(() -> LISTENERS.forEach(listener -> listener.fileChanged(id)));
    }
}
