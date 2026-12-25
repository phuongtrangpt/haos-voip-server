package vn.vietphuong.voip;

/**
 * Chống chớp câu "mạng không có Internet". Hàm thuần, kiểm thử được bằng JVM.
 *
 * Mạng vừa đổi thường thiếu NET_CAPABILITY_VALIDATED trong khoảng một giây đầu, nên phải kéo dài
 * {@link #HOLD_MS} mới được báo. Ngoại lệ: captive portal (có NET_CAPABILITY_CAPTIVE_PORTAL) báo ngay.
 */
final class HintDebounce {
    /** Tình trạng xấu phải kéo dài ngần này mili giây mới được hiện. */
    static final long HOLD_MS = 3_000;

    private long badSince = -1;

    /**
     * @param now       thời gian hiện tại (ms)
     * @param bad       mạng đang thiếu Internet
     * @param immediate hiện ngay (captive portal)
     * @return true nếu đã đủ điều kiện hiện câu
     */
    boolean update(long now, boolean bad, boolean immediate) {
        if (!bad) {
            badSince = -1;
            return false;
        }
        if (badSince < 0) badSince = now;
        return immediate || now - badSince >= HOLD_MS;
    }
}
