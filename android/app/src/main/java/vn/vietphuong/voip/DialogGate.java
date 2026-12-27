package vn.vietphuong.voip;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cổng gửi trong hộp thoại SIP sau đổi hoặc mất mạng (vòng 8).
 *
 * <p>Đo được (log SDK 01:47:42): sau đổi mạng, một tin SIP MESSAGE gửi qua hộp thoại cũ làm SDK mở TLS mới tới địa
 * chỉ IP trong Contact của hộp thoại, chứng chỉ lệch tên miền, kênh lỗi "IO error", và trạng thái Updating bị giữ
 * giả. Vì vậy cổng đóng từ lúc đổi/mất mạng cho tới khi có REGISTERED MỚI (sau mốc đổi mạng). Trong lúc đóng, việc
 * gửi được xếp hàng theo khóa: cùng khóa thì chỉ giữ bản mới nhất, và gửi lại sau re-INVITE sửa hộp thoại.
 *
 * <p>Lớp này thuần Java, không phụ thuộc Android. BYE do người dùng bấm không đi qua cổng.
 */
final class DialogGate {

    /** Mốc đổi hoặc mất mạng gần nhất, -1 nếu chưa có. */
    private long changedAt = -1;
    /** Mốc REGISTERED Ok gần nhất, -1 nếu chưa có. */
    private long okAt = -1;
    /** Việc bị hoãn, theo khóa; cùng khóa thì bản sau thay bản trước. */
    private final Map<String, Runnable> deferred = new LinkedHashMap<>();

    /** Đổi hoặc mất mạng tại {@code now}: đóng cổng cho tới khi có Ok mới. */
    void onNetChange(long now) {
        changedAt = now;
    }

    /** Đăng ký Ok tại {@code now}. */
    void onRegistered(long now) {
        okAt = now;
    }

    /** Cổng mở khi chưa từng đổi mạng, hoặc đã có Ok sau mốc đổi mạng gần nhất. */
    boolean open() {
        return changedAt < 0 || okAt >= changedAt;
    }

    /**
     * Nếu cổng đang đóng, xếp việc vào hàng và trả true (người gọi không gửi). Nếu mở, trả false (gửi ngay).
     */
    boolean defer(String key, Runnable send) {
        if (open()) return false;
        // Xóa rồi thêm lại để bản mới nhất nằm cuối hàng.
        deferred.remove(key);
        deferred.put(key, send);
        return true;
    }

    /** Lấy việc đang chờ khi cổng mở (theo thứ tự xếp hàng); khi cổng đóng trả danh sách rỗng. */
    List<Runnable> drain() {
        if (!open() || deferred.isEmpty()) return new ArrayList<>();
        List<Runnable> out = new ArrayList<>(deferred.values());
        deferred.clear();
        return out;
    }

    int size() {
        return deferred.size();
    }

    /**
     * Thông điệp SDK báo lỗi kênh IO, hoặc khôi phục trạng thái trước đó sau lỗi. Trạng thái Updating sau dòng này
     * là giả (không có giao dịch INVITE nào đang treo).
     */
    static boolean isIoErrorMessage(String message) {
        return message != null && (message.contains("IO error") || message.contains("restoring previous state"));
    }
}
