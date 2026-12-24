package vn.vietphuong.voip;

import org.linphone.core.Reason;

/**
 * Chữ ghi vào lịch sử cuộc gọi và quy tắc "cuộc gọi nhỡ". Không phụ thuộc Android nên kiểm thử được bằng JVM.
 */
final class CallOutcome {
    static final String CONNECTED = "Đã kết nối";
    static final String NOT_CONNECTED = "Không kết nối";
    /** Máy nhận: chuông reo nhưng không ai nghe (hết giờ, hoặc người gọi hủy trước khi nghe). */
    static final String NOT_ANSWERED = "Không trả lời";
    /** Máy nhận: người dùng bấm từ chối. */
    static final String REJECTED = "Đã từ chối";
    /** Máy gọi: máy lẻ đang bận. */
    static final String BUSY = "Máy lẻ đang bận";
    /** Máy gọi: đã đổ chuông nhưng không ai nghe máy. */
    static final String NOBODY_ANSWERED = "Không ai nghe máy";
    /** Máy nhận: nhận thông báo bận từ tổng đài. */
    static final String BUSY_MISSED = "Gọi nhỡ khi đang bận";

    private CallOutcome() {
    }

    /**
     * Kết quả của cuộc gọi đi. Người gọi tự hủy không bao giờ là "không ai nghe máy".
     * Sau khi đã đổ chuông, mã 480/408 cũng coi là không ai nghe máy.
     */
    static String outgoing(boolean connected, boolean selfEnded, boolean ringing, Reason reason) {
        if (connected) return CONNECTED;
        if (reason == Reason.Busy) return BUSY;
        boolean timedOut = reason == Reason.NotAnswered
                || ringing && (reason == Reason.TemporarilyUnavailable || reason == Reason.NoResponse);
        if (timedOut && !selfEnded) return NOBODY_ANSWERED;
        return NOT_CONNECTED;
    }

    /** Kết quả của cuộc gọi đến khi không do người dùng từ chối: đã nhận nhưng chưa nối được thì là không kết nối. */
    static String incoming(boolean connected, boolean accepted) {
        if (connected) return CONNECTED;
        return accepted ? NOT_CONNECTED : NOT_ANSWERED;
    }

    /** Cuộc gọi đến chưa nghe, không có thời lượng: tính là gọi nhỡ trong lịch sử. */
    static boolean missed(boolean incoming, long seconds, String status) {
        return incoming && seconds == 0 && status != null
                && (NOT_CONNECTED.equals(status) || NOT_ANSWERED.equals(status) || status.startsWith("Gọi nhỡ"));
    }
}
