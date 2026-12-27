package vn.vietphuong.voip;

/**
 * Quyết định nối lại SIP sau khi đổi mạng (Wi-Fi ↔ 4G/5G, Wi-Fi nội bộ mới). Lớp thuần, không phụ thuộc Android.
 *
 * <p>Quyền làm chủ việc nối lại được chia như sau (phương án A): SDK làm việc re-INVITE. Khi đăng ký Ok trên mạng
 * mới, {@code repair_broken_calls} (mặc định bật) tự gửi re-INVITE nối lại hộp thoại. Ứng dụng chỉ đăng ký lại
 * tối đa {@link #MAX_REGISTER} lần cho mỗi lần đổi mạng, không gửi re-INVITE trước khi đăng ký Ok, và can thiệp
 * (đặt lại hình, hoặc kết thúc có thông báo) khi quá hạn. Lý do: SDK biết trạng thái hộp thoại và đúng thời điểm
 * đăng ký Ok; nếu ứng dụng cũng gửi re-INVITE thì hai bên giẫm lên nhau (SDK đã hủy re-INVITE đang bay để nối lại).
 */
final class NetRecovery {

    /** Trạng thái đăng ký rút gọn từ RegistrationState của SDK. */
    enum Reg { OK, PROGRESS, FAILED, CLEARED }

    /** Việc ứng dụng cần làm lúc này. */
    enum Step { NONE, REGISTER, REAPPLY, STUCK, GIVE_UP }

    /** Đợi mạng báo đã sẵn sàng (VALIDATED) tối đa khoảng này rồi đăng ký dù chưa có cờ (Wi-Fi nội bộ không có Internet). */
    static final long VALIDATED_WAIT_MS = 2_000;
    /** Đăng ký thất bại thì thử lại sau khoảng này (thay cho mốc 5 giây của SDK). */
    static final long RETRY_MS = 1_000;
    /** Số lần đăng ký tối đa cho mỗi lần đổi mạng. */
    static final int MAX_REGISTER = 4;
    /** Sau Ok mà còn Updating quá mốc này thì ghi log (chưa can thiệp). */
    static final long STUCK_WAIT_MS = 10_000;
    /** Sau Ok mà còn Updating quá mốc này thì kết thúc có thông báo. */
    static final long STUCK_GIVEUP_MS = 30_000;
    /**
     * Từ lúc đổi mạng mà chưa đăng ký Ok quá mốc này thì kết thúc có thông báo (qua cổng gói tiếng, xem CallWatch).
     * Bằng mốc cứng của {@link NetOutage} (mất mạng hẳn), để hai bên không kéo dài nhau.
     */
    static final long GIVE_UP_MS = NetOutage.LOSS_CAP_MS;

    private long switchAt = -1;
    private boolean validated;
    private int registers;
    private long failedAt = -1;
    private boolean registered;
    private long okAt = -1;
    private boolean stuckReported;
    private boolean done;

    /** Có đang trong một lần nối lại (đổi mạng gần đây và chưa xong). */
    boolean active() {
        return switchAt >= 0 && !done;
    }

    /** Đổi mạng: mọi trạng thái cũ mất hiệu lực, cần đăng ký Ok mới trên mạng mới. */
    void onSwitch(long now) {
        switchAt = now;
        validated = false;
        registers = 0;
        failedAt = -1;
        registered = false;
        okAt = -1;
        stuckReported = false;
        done = false;
    }

    /** Mạng mới đã có cờ VALIDATED. */
    void onValidated() {
        if (switchAt >= 0) validated = true;
    }

    void onRegistration(long now, Reg state) {
        if (switchAt < 0 || done) return;
        if (state == Reg.OK) {
            registered = true;
            okAt = now;
        } else if (state == Reg.FAILED || state == Reg.CLEARED) {
            registered = false;
            okAt = -1;
            failedAt = now;
        }
    }

    /**
     * Bước kế tiếp.
     *
     * @param allowed SIP được phép đi trên mạng hiện tại (LAN không qua 4G/5G, TLS thì luôn được)
     * @param updating cuộc gọi đang ở Updating (re-INVITE chưa xong)
     * @param streaming cuộc gọi đang ở StreamsRunning
     * @param talking đang đàm thoại (có cuộc gọi cần nối lại)
     */
    Step next(long now, boolean allowed, boolean updating, boolean streaming, boolean talking) {
        if (switchAt < 0 || done) return Step.NONE;
        long elapsed = now - switchAt;
        if (!registered) {
            if (elapsed >= GIVE_UP_MS) return giveUp();
            if (!allowed) return Step.NONE;
            if (registers == 0) {
                if (validated || elapsed >= VALIDATED_WAIT_MS) return register(now);
                return Step.NONE;
            }
            if (registers < MAX_REGISTER && failedAt >= 0 && now - failedAt >= RETRY_MS) return register(now);
            return Step.NONE;
        }
        // Đã đăng ký Ok trên mạng mới.
        if (!talking) {
            done = true;
            return Step.NONE;
        }
        if (updating) {
            long sinceOk = now - okAt;
            if (sinceOk >= STUCK_GIVEUP_MS) return giveUp();
            if (sinceOk >= STUCK_WAIT_MS && !stuckReported) {
                stuckReported = true;
                return Step.STUCK;
            }
            return Step.NONE;
        }
        // Luồng đã về StreamsRunning (SDK đã nối lại xong) thì áp dụng lại hình theo ý người dùng một lần.
        // Đang giữ máy hoặc luồng khác trạng thái thì không có gì để làm.
        done = true;
        return streaming ? Step.REAPPLY : Step.NONE;
    }

    private Step register(long now) {
        registers++;
        failedAt = -1;
        return Step.REGISTER;
    }

    private Step giveUp() {
        done = true;
        return Step.GIVE_UP;
    }

    /** Số lần đã đăng ký lại trong lần đổi mạng này (dùng cho log). */
    int registers() {
        return registers;
    }
}
