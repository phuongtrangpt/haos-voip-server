package vn.vietphuong.voip;

/**
 * Đếm lần thử lại khi update() của SDK bị từ chối ngay (trả khác 0), dùng cho bật/tắt camera do người dùng bấm và
 * việc áp dụng lại sau đổi mạng. Lớp thuần, không phụ thuộc Android.
 *
 * <p>Từ chối thường do SDK còn một re-INVITE trả 491 đang chờ thử lại (MediaSession, isUpdateAllowed kiểm tra
 * hasRetryFunction), hoặc trạng thái chưa cho phép. Chờ một nhịp ngắn rồi thử lại là đủ; hết lượt thì không im lặng
 * bỏ lệnh mà để việc đang chờ (pendingVideo) được áp dụng ở lần StreamsRunning kế tiếp.
 */
final class UpdateRetry {
    /** Số lần thử lại tối đa sau lần từ chối đầu tiên. */
    static final int MAX_RETRIES = 3;

    /** Khoảng chờ giữa hai lần thử (cùng nhịp với khoảng cách hai re-INVITE của đổi mức). */
    static final long DELAY_MS = VideoRecovery.LEVEL_REJECT_GAP_MS;

    private int rejects;

    /** Ghi một lần bị từ chối. Trả về true nếu nên thử lại sau {@link #DELAY_MS}, false nếu hết lượt. */
    boolean onRejected() {
        rejects++;
        return rejects <= MAX_RETRIES;
    }

    /** Lệnh đã được SDK nhận: xóa bộ đếm. */
    void onAccepted() {
        rejects = 0;
    }

    /** Bắt đầu một lệnh mới do người dùng hoặc sự kiện khác (không phải thử lại): xóa bộ đếm cũ. */
    void reset() {
        rejects = 0;
    }

    int rejects() {
        return rejects;
    }
}
