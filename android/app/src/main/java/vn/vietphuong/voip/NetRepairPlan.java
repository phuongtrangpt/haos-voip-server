package vn.vietphuong.voip;

/**
 * Kế hoạch tự sửa hộp thoại sau đổi mạng, khi ứng dụng tự làm chủ việc này (phương án B, xem CallSession).
 *
 * <p>Nguyên tắc: chỉ gửi re-INVITE sửa sau khi đã đăng ký Ok trên mạng mới (mốc sau đổi mạng), đang ở StreamsRunning,
 * và mạng đã lắng {@link #QUIET_MS}. Lý do đo được (mã SDK 5.4.100): repairIfBroken chỉ kiểm tra trạng thái đăng ký
 * đang là Ok, mà lúc onNetworkReachable(true) trạng thái này còn là Ok cũ, nên SDK gửi re-INVITE trước khi đăng ký lại
 * trên mạng mới và re-INVITE đó treo ở Updating.
 *
 * <p>Vòng 19: lần bị TỪ CHỐI tại chỗ (rc khác 0, chưa ra mạng; thường là DIALOG_PENDING do một giao dịch INFO/VFU của
 * SDK còn treo) KHÔNG được tính vào {@link #MAX_ATTEMPTS}. Thử mỗi {@link #RETRY_GAP_MS} trong {@link #FAST_RETRY_MS}
 * đầu, sau đó thưa ra {@link #SLOW_RETRY_GAP_MS}, và chỉ thôi sau {@link #RETRY_UNTIL_MS} kể từ REGISTERED (dài hơn
 * Timer F 32 giây của giao dịch treo). Lần gửi được (rc=0) mới được tính vào {@link #MAX_ATTEMPTS}.
 *
 * <p>Lớp này thuần Java, không phụ thuộc Android.
 */
final class NetRepairPlan {

    /** Mạng phải lắng ít nhất khoảng này sau Ok mới gửi. */
    static final long QUIET_MS = 500;
    /** Nhịp kiểm tra kế hoạch khi đang chạy. */
    static final long TICK_MS = 500;
    /** Khoảng chờ giữa hai lần thử khi bị từ chối tại chỗ, trong {@link #FAST_RETRY_MS} đầu. */
    static final long RETRY_GAP_MS = 500;
    /** Khoảng chờ giữa hai lần thử sau {@link #FAST_RETRY_MS}. */
    static final long SLOW_RETRY_GAP_MS = 2_000;
    /** Thời gian thử nhanh kể từ REGISTERED mới. */
    static final long FAST_RETRY_MS = 5_000;
    /** Thử lại repair tới mốc này kể từ REGISTERED mới (ít nhất 35 giây, vòng 19). Không liên quan tới cổng. */
    static final long RETRY_UNTIL_MS = 35_000;
    /** Cổng hộp thoại (cửa sửa trước) chỉ giữ tối đa mốc này kể từ REGISTERED mới (vòng 20). */
    static final long SAFETY_MS = 5_000;
    /** Số lần gửi ĐƯỢC (rc=0) tối đa cho mỗi lần đổi mạng. Lần bị từ chối không tính. */
    static final int MAX_ATTEMPTS = 4;
    /** Quá mốc này mà chưa xong thì bỏ kế hoạch (không để chạy mãi). */
    static final long GIVE_UP_MS = 90_000;

    private long switchAt = -1;
    /** Số lần gửi được (rc=0). */
    private int attempts;
    /** Số lần bị từ chối tại chỗ (rc khác 0). */
    private int refusals;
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

    /**
     * Có đang bận, không được gửi re-INVITE sửa lúc này. Việc đổi mức ĐÃ HOÃN trong cổng hộp thoại (đang chờ repair)
     * không tính là bận: nếu tính, repair chờ cổng, cổng chờ repair (vòng 19).
     */
    static boolean busy(boolean held, boolean videoUpdating, boolean levelActive, boolean levelQueued) {
        return held || ((videoUpdating || levelActive) && !levelQueued);
    }

    /** Bắt đầu một kế hoạch cho lần đổi mạng tại {@code now}. */
    void onSwitch(long now) {
        switchAt = now;
        attempts = 0;
        refusals = 0;
        lastAttemptAt = -1;
        sent = false;
    }

    boolean pending() {
        return switchAt >= 0;
    }

    /** Khoảng chờ trước lần thử kế tiếp, tính theo thời gian kể từ REGISTERED mới. */
    static long retryGap(long now, long okAt) {
        return now - okAt < FAST_RETRY_MS ? RETRY_GAP_MS : SLOW_RETRY_GAP_MS;
    }

    /**
     * Có nên gửi re-INVITE sửa lúc này.
     *
     * @param okAt mốc đăng ký Ok gần nhất (-1 nếu chưa có)
     * @param streaming cuộc gọi đang StreamsRunning (update() chỉ được gửi lúc này)
     * @param busy đang đổi mức, đang giữ máy hoặc có re-INVITE khác của ứng dụng (đã loại việc đang hoãn)
     */
    boolean due(long now, long okAt, boolean streaming, boolean busy) {
        if (switchAt < 0 || busy || !streaming) return false;
        if (okAt < switchAt) return false;
        if (now - okAt < QUIET_MS) return false;
        if (now - okAt >= RETRY_UNTIL_MS && attempts == 0) return false;
        if (lastAttemptAt >= 0 && now - lastAttemptAt < retryGap(now, okAt)) return false;
        return attempts < MAX_ATTEMPTS;
    }

    /** Ghi kết quả một lần gửi: rc = 0 là đã gửi được; rc khác 0 là bị từ chối tại chỗ (không tính vào số lần gửi). */
    void recordResult(long now, int rc) {
        lastAttemptAt = now;
        if (rc == 0) {
            attempts++;
            sent = true;
        } else {
            refusals++;
        }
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

    int refusals() {
        return refusals;
    }

    /**
     * Cửa sửa trước của cổng hộp thoại có đang phải giữ các việc trong hộp thoại (vòng 20).
     *
     * <p>Giữ từ lúc đổi mạng tới khi re-INVITE sửa xong và StreamsRunning, hoặc tối đa {@link #SAFETY_MS} kể từ
     * REGISTERED mới. Khi đang Paused hoặc PausedByRemote thì KHÔNG giữ: repair không gửi được ở trạng thái đó, và
     * việc tiếp tục (re-INVITE resume) chính là thứ sửa hộp thoại. Việc thử lại repair vẫn tiếp tục tới
     * {@link #RETRY_UNTIL_MS}; cổng không liên quan tới mốc đó.
     *
     * @param okAt mốc REGISTERED Ok gần nhất (-1 nếu chưa có)
     * @param streaming cuộc gọi đang StreamsRunning
     * @param paused cuộc gọi đang Paused hoặc PausedByRemote
     */
    boolean holdsDialog(long now, long okAt, boolean streaming, boolean paused) {
        if (switchAt < 0) return false;
        if (paused) return false;
        if (sent && streaming) return false;
        if (okAt < switchAt) return true;
        return now - okAt < SAFETY_MS;
    }

    /** Dạng không kể trạng thái tạm dừng (tương đương paused = false). */
    boolean holdsDialog(long now, long okAt, boolean streaming) {
        return holdsDialog(now, okAt, streaming, false);
    }
}
