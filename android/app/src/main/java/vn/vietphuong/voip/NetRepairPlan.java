package vn.vietphuong.voip;

/**
 * Kế hoạch tự sửa hộp thoại sau đổi mạng, khi ứng dụng tự làm chủ việc này (phương án B, xem CallSession).
 *
 * <p>Nguyên tắc: chỉ gửi đúng một re-INVITE sau khi đã đăng ký Ok trên mạng mới (mốc sau đổi mạng), đang ở
 * StreamsRunning, và mạng đã lắng {@link #QUIET_MS}. Lý do đo được (mã SDK 5.4.100): repairIfBroken chỉ kiểm tra trạng
 * thái đăng ký đang là Ok, mà lúc onNetworkReachable(true) trạng thái này còn là Ok cũ (stop_refreshing_account chỉ đặt
 * needToRegister), nên SDK gửi re-INVITE trước khi đăng ký lại trên mạng mới và re-INVITE đó treo ở Updating.
 *
 * <p>Lớp này thuần Java, không phụ thuộc Android.
 */
final class NetRepairPlan {

    /** Mạng phải lắng ít nhất khoảng này sau Ok mới gửi. */
    static final long QUIET_MS = 500;
    /** Nhịp kiểm tra kế hoạch khi đang chạy. */
    static final long TICK_MS = 500;
    /** Khoảng chờ giữa hai lần thử khi update() bị từ chối (rc khác 0). */
    static final long RETRY_GAP_MS = 2_000;
    /** Số lần gửi tối đa cho mỗi lần đổi mạng. */
    static final int MAX_ATTEMPTS = 4;
    /** Quá mốc này mà chưa xong thì bỏ kế hoạch (không để chạy mãi). */
    static final long GIVE_UP_MS = 90_000;

    private long switchAt = -1;
    private int attempts;
    private long lastAttemptAt = -1;
    private boolean sent;

    /**
     * Dùng phương án B (ứng dụng tự sửa hộp thoại, mặc định cho mọi bản) hay phương án A (SDK tự sửa).
     * Trên bản thử .thu, bật phương án A để so sánh: adb shell setprop log.tag.CGDRepair DEBUG.
     */
    static boolean useAppRepair(String packageName, boolean debugTagSet) {
        return !(isTrial(packageName) && debugTagSet);
    }

    /** Bản thử có applicationId kết thúc bằng ".thu": bật CGDSdk, CALL_STACK và công tắc CGDRepair. */
    static boolean isTrial(String packageName) {
        return packageName != null && packageName.endsWith(".thu");
    }

    /** Bắt đầu một kế hoạch cho lần đổi mạng tại {@code now}. */
    void onSwitch(long now) {
        switchAt = now;
        attempts = 0;
        lastAttemptAt = -1;
        sent = false;
    }

    boolean pending() {
        return switchAt >= 0;
    }

    /**
     * Có nên gửi re-INVITE lúc này.
     *
     * @param okAt mốc đăng ký Ok gần nhất (-1 nếu chưa có)
     * @param streaming cuộc gọi đang StreamsRunning (update() chỉ được gửi lúc này)
     * @param busy đang đổi mức, đang giữ máy hoặc có re-INVITE khác của ứng dụng
     */
    boolean due(long now, long okAt, boolean streaming, boolean busy) {
        if (switchAt < 0 || busy || !streaming) return false;
        if (okAt < switchAt) return false;
        if (now - okAt < QUIET_MS) return false;
        if (lastAttemptAt >= 0 && now - lastAttemptAt < RETRY_GAP_MS) return false;
        return attempts < MAX_ATTEMPTS;
    }

    /** Ghi kết quả một lần gửi: rc = 0 là đã gửi được. */
    void recordResult(long now, int rc) {
        lastAttemptAt = now;
        attempts++;
        if (rc == 0) sent = true;
    }

    /**
     * Kết thúc kế hoạch khi đã gửi xong và luồng về StreamsRunning, hoặc quá {@link #GIVE_UP_MS}.
     *
     * @return true nếu kế hoạch đã kết thúc (hoặc không còn gì để làm)
     */
    boolean done(long now, boolean streaming) {
        if (switchAt < 0) return true;
        if (sent && streaming) {
            switchAt = -1;
            return true;
        }
        if (now - switchAt >= GIVE_UP_MS) {
            switchAt = -1;
            return true;
        }
        return false;
    }

    int attempts() {
        return attempts;
    }
}
