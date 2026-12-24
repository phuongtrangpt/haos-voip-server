package vn.vietphuong.voip;

/**
 * Quy tắc so sánh cuộc gọi và chốt chặn trạng thái sau khi trả lời. Không phụ thuộc Android nên kiểm thử được bằng JVM.
 *
 * Lý do: JNI có thể tạo đối tượng Java mới cho cùng một cuộc gọi, nên so bằng equals/== có thể bỏ sót callback.
 * So bằng con trỏ native (khác 0 và bằng nhau) mới đúng là cùng một cuộc gọi.
 */
final class CallRecovery {
    /** Lần kiểm tra đầu tiên sau khi bấm Nghe, nếu chưa có Connected. */
    static final long FIRST_CHECK_MS = 2_000;
    /** Khoảng cách giữa các lần kiểm tra tiếp theo. */
    static final long CHECK_STEP_MS = 2_000;
    /** Quá mốc này mà vẫn chưa có Connected thì thôi chốt chặn (cuộc gọi vẫn do Linphone quản lý). */
    static final long GIVE_UP_MS = 10_000;

    /** Trạng thái Linphone đang có, đã rút gọn để hàm quyết định không phụ thuộc SDK. */
    enum Seen { PENDING, CONNECTED, STREAMS_RUNNING, ENDED }

    /** Việc cần làm ở lần kiểm tra này. */
    enum Action {
        /** Chưa có gì, lên lịch kiểm tra tiếp. */
        WAIT,
        /** Đã Connected nhưng callback chưa tới: đồng bộ Connected. */
        CONNECTED,
        /** Đã StreamsRunning: đồng bộ Connected rồi StreamsRunning, theo đúng thứ tự. */
        STREAMS,
        /** Cuộc gọi đã kết thúc: dọn như kết thúc bình thường. */
        END,
        /** Không làm gì: đã trả lời xong hoặc đã hết thời gian chốt chặn. */
        STOP
    }

    private CallRecovery() {
    }

    /** Hai con trỏ native cùng một cuộc gọi khi khác 0 và bằng nhau. */
    static boolean sameNative(long a, long b) {
        return a != 0 && a == b;
    }

    /**
     * Quyết định của một lần kiểm tra.
     *
     * @param answered  đã xử lý Connected (từ callback thật hoặc từ chốt chặn)
     * @param elapsedMs thời gian kể từ khi gửi Nghe
     */
    static Action next(Seen seen, boolean answered, long elapsedMs) {
        if (answered) return Action.STOP;
        if (seen == Seen.ENDED) return Action.END;
        if (seen == Seen.STREAMS_RUNNING) return Action.STREAMS;
        if (seen == Seen.CONNECTED) return Action.CONNECTED;
        if (elapsedMs >= GIVE_UP_MS) return Action.STOP;
        return Action.WAIT;
    }

    /** Thời điểm kiểm tra kế tiếp, tính từ lúc gửi Nghe; trả về -1 nếu không cần lên lịch nữa. */
    static long nextCheckAt(long elapsedMs) {
        if (elapsedMs < FIRST_CHECK_MS) return FIRST_CHECK_MS;
        long next = elapsedMs + CHECK_STEP_MS;
        return next > GIVE_UP_MS ? -1 : next;
    }
}
