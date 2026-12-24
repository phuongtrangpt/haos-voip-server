package vn.vietphuong.voip;

/**
 * Chữ trạng thái của cuộc gọi đi trước khi máy kia đổ chuông. Không phụ thuộc Android nên kiểm thử được bằng JVM.
 *
 * Tổng đài sắp bỏ 180 giả: máy gọi chỉ nhận 180 khi máy kia thật sự reo. Trước đó chỉ có 100 Trying,
 * nên giao diện phải nói rõ "đang kết nối", không được phát ringback.
 */
final class OutgoingProgress {
    /** Sau mốc này mà chưa có 180 thì báo đang thử đánh thức máy kia (hủy khi có 180, nối máy hoặc kết thúc). */
    static final long SLOW_HINT_MS = 10_000;

    /** Chữ ghi vào thông báo kết thúc khi máy kia chưa từng đổ chuông. */
    static final String NOT_RINGING_END = "Máy kia không phản hồi, chưa đổ chuông. "
            + "Có thể máy mất mạng hoặc đang bị chặn chạy nền.";

    private OutgoingProgress() {
    }

    /**
     * Chữ hiển thị khi cuộc gọi đi đang chờ.
     *
     * @param ringing   đã nhận 180 (máy kia đang reo)
     * @param elapsedMs thời gian kể từ lúc gửi INVITE
     */
    static String progressText(boolean ringing, long elapsedMs) {
        if (ringing) return "Đang đổ chuông…";
        if (elapsedMs >= SLOW_HINT_MS) return "Máy kia chưa phản hồi, đang thử đánh thức…";
        return "Đang kết nối tới máy kia…";
    }

    /** Ringback chỉ phát khi đã có 180: trước đó không được phát tiếng chờ giả. */
    static boolean playRingback(boolean ringing) {
        return ringing;
    }

    /** Thông báo kết thúc cho cuộc gọi đi theo nhãn lịch sử, hoặc null nếu dùng thông báo mặc định. */
    static String endText(String outcome) {
        if (CallOutcome.NOT_RINGING.equals(outcome)) return NOT_RINGING_END;
        if (CallOutcome.NOBODY_ANSWERED.equals(outcome)) return "Không ai nghe máy.";
        return null;
    }
}
