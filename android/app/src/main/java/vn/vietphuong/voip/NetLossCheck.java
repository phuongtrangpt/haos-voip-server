package vn.vietphuong.voip;

/**
 * Xác định mất mạng hẳn sau callback onLost (vòng 11). Lớp thuần, không phụ thuộc Android.
 *
 * <p>Vấn đề đo được (Wi-Fi và 4G tắt gần như cùng lúc, 08:22:52): ngay trong onLost, getActiveNetwork còn trả về mạng
 * cũ (khác null), nên kiểm tra tức thời bỏ sót đợt mất; về sau không kiểm lại, máy chỉ kết thúc bằng mốc im lặng 25 giây.
 *
 * <p>Cách làm: onLost chỉ ghi "có thể mất" tại thời điểm callback thật. Sau {@link #CHECK_AFTER_MS} thì kiểm lại mạng
 * mặc định ở mỗi nhịp; nếu vẫn không có mạng thì mở đợt mất với mốc là lúc onLost (không phải lúc phát hiện). Nếu
 * onAvailable (mạng thay thế) tới trước thì hủy. Kiểm lại có hạn {@link #CHECK_UNTIL_MS}: quá hạn mà vẫn có mạng thì hủy.
 */
final class NetLossCheck {

    /** Kiểm lại mạng sau khoảng này kể từ onLost (để getActiveNetwork kịp cập nhật). */
    static final long CHECK_AFTER_MS = 500;
    /** Hạn kiểm lại kể từ onLost; quá hạn mà vẫn có mạng thì coi như không mất. */
    static final long CHECK_UNTIL_MS = 3_000;

    private long lostAt = -1;

    /** Callback onLost tại {@code now}. Chỉ giữ mốc của lần đầu trong đợt kiểm lại. */
    void onLost(long now) {
        if (lostAt < 0) lostAt = now;
    }

    /** Có mạng mới (onAvailable): đợt kiểm lại đang chờ không còn cần thiết. */
    void onAvailable() {
        lostAt = -1;
    }

    /**
     * Nhịp kiểm tra.
     *
     * @param hasNetwork có mạng mặc định ở thời điểm {@code now} không
     * @return mốc mất mạng cần mở (đúng thời điểm onLost), hoặc -1 nếu không mở đợt mất ở nhịp này
     */
    long tick(long now, boolean hasNetwork) {
        if (lostAt < 0) return -1;
        long since = now - lostAt;
        if (hasNetwork) {
            if (since >= CHECK_UNTIL_MS) lostAt = -1;
            return -1;
        }
        if (since < CHECK_AFTER_MS) return -1;
        long at = lostAt;
        lostAt = -1;
        return at;
    }

    /** Đang chờ kiểm lại (dùng cho log và để nhịp biết cần chạy). */
    boolean pending() {
        return lostAt >= 0;
    }
}
