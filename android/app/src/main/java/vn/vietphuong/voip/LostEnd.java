package vn.vietphuong.voip;

/**
 * Quy tắc kết thúc cuộc gọi do mất kết nối (không do người dùng bấm kết thúc). Lớp thuần, không phụ thuộc Android.
 *
 * <p>Câu thông báo được giữ trên màn hình {@link #HOLD_MS} rồi mới đóng, để người dùng đọc được. Âm thanh, camera và
 * cuộc gọi dừng ngay, không chờ. Người dùng bấm kết thúc/đóng trong lúc giữ thì đóng luôn. Lịch sử vẫn ghi theo việc
 * đã nối hay chưa; CALL_ENDED ghi lost=true và byMe=false.
 */
final class LostEnd {
    private LostEnd() {
    }

    /** Câu hiển thị khi đã mất kết nối và không thể nối lại. */
    static final String TEXT = "Mất kết nối, hãy gọi lại";

    /** Thời gian giữ màn hình câu thông báo trước khi đóng. */
    static final long HOLD_MS = 4_000;

    /** Câu trạng thái: câu mất kết nối nếu đang kết thúc vì mất kết nối, còn lại giữ câu cũ. */
    static String status(boolean lost, String fallback) {
        return lost ? TEXT : fallback;
    }

    /** Thời gian chờ trước khi đóng: giữ HOLD_MS nếu mất kết nối, còn lại dùng mốc thường. */
    static long closeDelayMs(boolean lost, long normalDelayMs) {
        return lost ? HOLD_MS : normalDelayMs;
    }

    /** byMe: người dùng là bên kết thúc. Cuộc mất kết nối không tính là người dùng bấm. */
    static boolean byMe(boolean ending, boolean lost) {
        return ending && !lost;
    }

    /** Người dùng bấm kết thúc/đóng trong lúc giữ câu: đóng luôn. */
    static boolean closeNowOnEnd(boolean lost) {
        return lost;
    }
}
