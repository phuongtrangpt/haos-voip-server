package vn.vietphuong.voip;

/**
 * Theo dõi TỐC ĐỘ gói RTP thoại đến để báo "Mất kết nối" khi đang đàm thoại. Hàm thuần, kiểm thử được bằng JVM.
 *
 * Căn cứ theo tốc độ (không theo việc số gói có tăng hay không):
 * - Tổng đài đặt rtp_keepalive=2 (voip_server/run.py): khi bên kia không có RTP để chuyển tiếp, Asterisk vẫn gửi
 *   một gói CN khoảng mỗi 2 giây, nên số gói vẫn tăng dù mạng đã chết. Keepalive chỉ khoảng 3 gói/6 giây.
 * - Opus có usedtx=1 (SipTuning): khi im lặng vẫn có khoảng một gói mỗi 400 ms, khoảng 15 gói/6 giây.
 * - Thoại thường khoảng 300 gói/6 giây.
 * Vì vậy: trong cửa sổ 6 giây mà nhận ít hơn {@link #LOST_BELOW} gói thì là mất; chỉ báo có lại khi đạt
 * {@link #BACK_AT} gói (một gói keepalive không đủ). Khoảng trễ này chống nhấp nháy.
 *
 * Tắt micro: mediastreamer2 5.4.100 chỉ hạ gain khi tắt mic (audio_stream_enable_mic), không gọi
 * MS_RTP_SEND_MUTE nên gói vẫn đi; tốc độ vẫn cao và không báo nhầm.
 *
 * Bộ đếm có thể về 0 sau re-INVITE: khi số gói giảm thì coi là đặt lại, không tính hiệu số âm.
 * Khi đang đổi luồng (streaming=false, ví dụ re-INVITE của chính máy để thử lại mạng) thì giữ trạng thái mất,
 * chỉ giữ máy mới xóa trạng thái này.
 */
final class MediaFlow {
    /** Cửa sổ đo tốc độ. */
    static final long WINDOW_MS = 6_000;
    /** Ít hơn số gói này trong cửa sổ thì coi là mất luồng. */
    static final int LOST_BELOW = 6;
    /** Đạt số gói này trong cửa sổ thì mới coi là có lại. */
    static final int BACK_AT = 12;

    /** Kết quả của một lần cập nhật. */
    enum Event { NONE, LOST, BACK }

    private static final int MAX = 32;
    private final long[] times = new long[MAX];
    private final long[] counts = new long[MAX];
    private int size;
    private boolean lost;

    /** @param now mốc lúc bắt đầu theo dõi (lúc nối máy), để không báo nhầm khi vừa nối. */
    MediaFlow(long now) {
        add(now, 0);
    }

    /**
     * @param now       thời gian hiện tại (ms)
     * @param received  số gói RTP thoại đã nhận, -1 nếu chưa có số liệu
     * @param paused    đang giữ máy
     * @param streaming luồng đang chạy bình thường (StreamsRunning, không đổi video, không đổi mức)
     */
    Event update(long now, long received, boolean paused, boolean streaming) {
        if (paused) {
            lost = false;
            size = 0;
            return Event.NONE;
        }
        if (!streaming) {
            // Đang thương lượng lại: không đo, nhưng giữ nguyên trạng thái mất (xem ghi chú ở đầu lớp).
            size = 0;
            return Event.NONE;
        }
        long count = Math.max(received, 0);
        if (size > 0 && count < counts[size - 1]) size = 0; // bộ đếm được đặt lại
        add(now, count);
        int base = baseline(now);
        if (base < 0) return Event.NONE; // chưa đủ cửa sổ 6 giây
        long delta = count - counts[base];
        if (!lost && delta < LOST_BELOW) {
            lost = true;
            return Event.LOST;
        }
        if (lost && delta >= BACK_AT) {
            lost = false;
            return Event.BACK;
        }
        return Event.NONE;
    }

    /** Đang trong trạng thái mất luồng. */
    boolean lost() {
        return lost;
    }

    /** Mẫu mới nhất có mốc không muộn hơn {@link #WINDOW_MS} trước; -1 nếu chưa đủ cửa sổ. */
    private int baseline(long now) {
        for (int i = size - 1; i >= 0; i--) {
            if (times[i] <= now - WINDOW_MS) return i;
        }
        return -1;
    }

    private void add(long now, long count) {
        if (size == MAX) {
            System.arraycopy(times, 1, times, 0, MAX - 1);
            System.arraycopy(counts, 1, counts, 0, MAX - 1);
            size--;
        }
        times[size] = now;
        counts[size] = count;
        size++;
    }

    /**
     * Câu hiển thị khi mất luồng: nếu chính máy này đang ở mạng không có Internet (đã kéo dài, xem HintDebounce)
     * thì nói rõ mạng, không thì báo chung là đang chờ mạng.
     */
    static String lostText(ConnectionCheck.Result localNetwork) {
        if (localNetwork == null) return "Mất kết nối, đang chờ mạng…";
        return localNetwork.message;
    }
}
