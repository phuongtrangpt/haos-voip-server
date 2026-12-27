package vn.vietphuong.voip;

/**
 * Mất kết nối giữa cuộc gọi. Đây là NƠI DUY NHẤT quyết định hiện "Đang kết nối lại…" vì mất tiếng/mất mạng và kết thúc
 * cuộc gọi vì hai lý do đó. Lớp thuần, không phụ thuộc Android.
 *
 * <p>Hai trường hợp, mỗi máy tự đếm (máy mất mạng không nhận được lệnh nào):
 * <ol>
 *   <li>Mất mạng hẳn (không còn mạng mặc định): hiện {@link #TEXT} ngay lúc mất và đếm từ lúc MẤT. Hết
 *       {@link #LOSS_WAIT_MS} mà vẫn chưa có mạng thì kết thúc. Có mạng lại trước mốc đó thì được tới tổng cộng
 *       {@link #LOSS_CAP_MS} để hoàn tất nối lại; quá mốc cứng thì kết thúc. Đợt mất chỉ đóng khi có gói TIẾNG mới
 *       (có tiếng thật trở lại thì ghi NET_RECOVERED). Nhiều lần mất liên tiếp không cộng dồn: mốc tính từ lần mất đầu.</li>
 *   <li>Máy còn mạng nhưng hết gói tiếng: sau {@link #SILENCE_SHOW_MS} hiện {@link #TEXT}, có gói tiếng thì bỏ. Mốc dự
 *       phòng kết thúc {@link #SILENCE_END_MS} tính từ gói tiếng cuối; bình thường tổng đài đã gửi BYE trước đó.
 *       Chỉ đo khi SDK có số đếm gói; không có số liệu thì không bao giờ coi là im lặng.</li>
 * </ol>
 *
 * <p>Gói tiếng được tính bằng cửa sổ TRƯỢT 4 giây trên các mẫu nhịp ({@link AudioRate}, vòng 16): tổng ít nhất 6 gói và
 * gói tới ở ít nhất 3 mẫu khác nhau (mỗi mẫu chặn theo khoảng thời gian thật). Keepalive không đạt; Opus DTX (2,5 gói/giây) đạt
 * dù nhịp lấy mẫu trễ ngẫu nhiên; một cụm gói dồn vào một mẫu không đủ để xóa chữ.
 *
 * <p>Đồng hồ im lặng ({@link #silenceMs}) chỉ đếm khi luồng đang chạy bình thường ({@code connected}). Lúc đổi
 * re-INVITE (Updating, đổi mức, đổi hướng) đồng hồ ĐỨNG, không reset và không xóa chữ; trước đây mỗi lần đổi mức reset đồng
 * hồ, nên mốc 25 giây không bao giờ tới (đo 09:30, 102: NET_SILENCE_CLEAR sinceMs=0 đúng lúc RECV_ONLY). Chỉ reset khi
 * có tiếng thật, hoặc khi máy này đang giữ máy, hoặc khi chưa có số đếm gói.
 *
 * <p>Gọi {@link #next} định kỳ (khoảng 500 ms). Mỗi bước trả về một {@link Step}; ứng dụng chỉ việc hiển thị/đóng.
 */
final class NetOutage {
    /** Mốc đếm từ lúc mất mạng hẳn: quá mốc này mà chưa có mạng thì kết thúc. */
    static final long LOSS_WAIT_MS = 15_000;
    /** Mốc cứng từ lúc mất mạng hẳn: có mạng lại sát giờ thì được thêm tới mốc này để hoàn tất nối lại. */
    static final long LOSS_CAP_MS = 20_000;
    /** Hết gói tiếng bao lâu thì hiện "Đang kết nối lại…" (máy còn mạng). */
    static final long SILENCE_SHOW_MS = 5_000;
    /** Mốc dự phòng kết thúc, tính theo thời gian CÓ luồng chạy mà không có tiếng (máy còn mạng). */
    static final long SILENCE_END_MS = 25_000;
    /** Câu hiển thị khi đang chờ nối lại (mất mạng hẳn hoặc hết gói tiếng). */
    static final String TEXT = "Đang kết nối lại…";

    /**
     * Đo tiếng theo cửa sổ TRƯỢT {@link #WINDOW_MS} trên các mẫu nhịp (khoảng 500 ms, đôi khi trễ 1–2 giây). Có tiếng khi
     * trong cửa sổ có tổng ít nhất {@link #MIN_PACKETS} gói VÀ gói tới ở ít nhất {@link #MIN_SAMPLES} mẫu khác nhau (vòng 16).
     * Keepalive 0,5 gói/giây cho khoảng 1,5 gói mỗi cửa sổ: không đạt. DTX 2,5 gói/giây cho khoảng 7,5 gói ở nhiều mẫu:
     * đạt. Một cụm gói dồn vào một mẫu: không đạt. Không phụ thuộc việc mẫu có cách đúng 1000 ms hay không.
     * Dùng chung cho {@link NetOutage} và {@link CallWatch}.
     */
    static final class AudioRate {
        /** Độ dài cửa sổ trượt theo thời gian (giây đồng hồ), đủ để DTX 2,5 gói/giây có khoảng 10 gói. */
        static final long WINDOW_MS = 4_000;
        /** Tổng gói tối thiểu trong cửa sổ (sau khi chặn cụm gói dồn). */
        static final int MIN_PACKETS = 6;
        /** Số mẫu khác nhau có gói tới trong cửa sổ. */
        static final int MIN_SAMPLES = 3;
        /** Gói tối đa MỖI MẪU, cố định (không tỉ lệ theo khoảng thời gian): cụm gói dồn không bao giờ thành tiếng (vòng 17). */
        static final int CAP_PER_SAMPLE = 2;
        /** Số mẫu cần có để cửa sổ đầy (trước đó không được hiện im lặng). */
        static final int PRIMED_SAMPLES = 5;
        private static final int CAP = 32;

        private final long[] at = new long[CAP];
        private final long[] delta = new long[CAP];
        private int size;
        private long lastPackets = -1;
        private int samples;

        /**
         * @param packets số đếm gói RTP nhận tích lũy, -1 nếu chưa có số liệu (khi đó đặt lại)
         * @return true nếu cửa sổ trượt hiện tại đủ gói và đủ số mẫu có gói tới
         */
        boolean onSample(long now, long packets) {
            if (packets < 0) {
                reset();
                return false;
            }
            // Số đếm giảm (re-INVITE đặt lại bộ đếm): bắt đầu lại từ mẫu này, không tính âm.
            if (lastPackets < 0 || packets < lastPackets) {
                size = 0;
                samples = 0;
                lastPackets = packets;
                return false;
            }
            long d = packets - lastPackets;
            lastPackets = packets;
            samples++;
            if (size == CAP) {
                System.arraycopy(at, 1, at, 0, CAP - 1);
                System.arraycopy(delta, 1, delta, 0, CAP - 1);
                size--;
            }
            at[size] = now;
            delta[size] = Math.min(d, CAP_PER_SAMPLE);
            size++;
            int first = 0;
            while (first < size && at[first] < now - WINDOW_MS) first++;
            if (first > 0) {
                System.arraycopy(at, first, at, 0, size - first);
                System.arraycopy(delta, first, delta, 0, size - first);
                size -= first;
            }
            long sum = 0;
            int nonZero = 0;
            for (int i = 0; i < size; i++) {
                sum += delta[i];
                if (delta[i] > 0) nonZero++;
            }
            return sum >= MIN_PACKETS && nonZero >= MIN_SAMPLES;
        }

        /** Đã có đủ mẫu để cửa sổ có ý nghĩa; trước đó không được bắt đầu hiện im lặng. */
        boolean primed() {
            return samples >= PRIMED_SAMPLES;
        }

        void reset() {
            size = 0;
            samples = 0;
            lastPackets = -1;
        }
    }

    /** Việc cần làm ở bước này. */
    enum Step {
        /** Không làm gì. */
        NONE,
        /** Mất mạng hẳn: hiện "Đang kết nối lại…". */
        SHOW_LOSS,
        /** Hết gói tiếng: hiện "Đang kết nối lại…". */
        SHOW_SILENCE,
        /** Hết mất/im lặng: bỏ chữ "Đang kết nối lại…". */
        CLEAR,
        /** Có gói tiếng sau khi mất mạng: đợt mất đã nối lại. */
        RECOVERED,
        /** Kết thúc vì mất kết nối (mốc đã hết). */
        END
    }

    private final AudioRate rate = new AudioRate();
    private boolean up = true;
    private long lossAt = -1;
    private boolean lossShown;
    private boolean recoverPending;
    /** Thời gian im lặng tích lũy lúc luồng chạy bình thường (ms). Đứng yên lúc đổi re-INVITE. */
    private long silentMs;
    /** Mốc của lần next() trước, để tính khoảng thời gian đã trôi. -1 nếu chưa bắt đầu đàm thoại. */
    private long lastTickAt = -1;
    private boolean hasPackets;
    private boolean silenceShown;
    private boolean ended;
    private long recoveredAfterMs = -1;

    /** Bắt đầu đàm thoại: đồng hồ im lặng được tính từ đây. */
    void onTalkStart(long now) {
        lastTickAt = now;
        silentMs = 0;
    }

    /**
     * Mạng mặc định thay đổi. {@code hasNetwork=false} là mất mạng hẳn; chỉ mốc của lần mất đầu tiên được giữ.
     * {@code hasNetwork=true} không đóng đợt mất: đợt đóng khi có gói tiếng mới.
     */
    void onNetwork(long now, boolean hasNetwork) {
        up = hasNetwork;
        // Đặt lại cửa sổ đo khi mạng đổi: cửa sổ cũ bắt đầu TRƯỚC lúc mất nên gói nhận trước mốc bị tính là tiếng mới
        // (vòng 12, đo 08:36:37).
        rate.reset();
        if (!hasNetwork && lossAt < 0 && !ended) lossAt = now;
    }

    /**
     * Đếm gói RTP thoại đã nhận (số tích lũy, -1 nếu chưa có số liệu). Gọi ở mỗi nhịp, khoảng 500 ms.
     */
    void onSample(long now, long packets) {
        if (packets < 0 || ended) return;
        hasPackets = true;
        if (rate.onSample(now, packets)) audio(now);
    }

    private void audio(long now) {
        silentMs = 0;
        // Khi mạng vẫn mất (up=false) thì gói tiếng không đóng đợt; chỉ khi đã có mạng lại (vòng 12).
        if (lossAt >= 0 && up) {
            recoveredAfterMs = now - lossAt;
            lossAt = -1;
            lossShown = false;
            recoverPending = true;
        }
    }

    /**
     * Bước kế tiếp.
     *
     * @param connected luồng thoại đang chạy bình thường (StreamsRunning, không đổi video, không đổi mức); false lúc
     *                  đang đổi re-INVITE hoặc bên kia giữ máy: khi đó đồng hồ đứng yên
     * @param held      đang giữ máy: không đo im lặng và xóa đồng hồ
     */
    Step next(long now, boolean connected, boolean held) {
        if (ended) return Step.NONE;
        long dt = lastTickAt < 0 ? 0 : Math.max(0, now - lastTickAt);
        lastTickAt = now;
        if (recoverPending) {
            recoverPending = false;
            silenceShown = false;
            return Step.RECOVERED;
        }
        if (lossAt >= 0) {
            if (!lossShown) {
                lossShown = true;
                return Step.SHOW_LOSS;
            }
            long elapsed = now - lossAt;
            if (elapsed >= LOSS_CAP_MS || (elapsed >= LOSS_WAIT_MS && !up)) {
                ended = true;
                return Step.END;
            }
            return Step.NONE;
        }
        if (!hasPackets || held) {
            // Giữ máy (do máy này) hoặc chưa có số đếm gói: không đo, đồng hồ về 0.
            silentMs = 0;
            if (silenceShown) {
                silenceShown = false;
                return Step.CLEAR;
            }
            return Step.NONE;
        }
        if (!connected) {
            // Đang đổi re-INVITE hoặc bên kia giữ máy: đồng hồ đứng yên, không tính thời gian này. Chữ vẫn giữ, trừ khi
            // tiếng thật vừa quay lại (đồng hồ về 0): khi đó xóa ngay, không đợi đổi xong (vòng 15).
            if (silenceShown && silentMs < SILENCE_SHOW_MS) {
                silenceShown = false;
                return Step.CLEAR;
            }
            return Step.NONE;
        }
        silentMs += dt;
        if (silenceShown) {
            if (silentMs < SILENCE_SHOW_MS) {
                silenceShown = false;
                return Step.CLEAR;
            }
            if (silentMs >= SILENCE_END_MS) {
                ended = true;
                return Step.END;
            }
            return Step.NONE;
        }
        // Chưa đủ mẫu để cửa sổ đo có ý nghĩa (đầu cuộc gọi, sau đổi mạng): đồng hồ vẫn chạy nhưng chưa hiện chữ.
        if (silentMs >= SILENCE_SHOW_MS && rate.primed()) {
            silenceShown = true;
            return Step.SHOW_SILENCE;
        }
        return Step.NONE;
    }

    /** Đang hiện im lặng (bên kia có thể đã đứt, máy còn mạng). Dùng để hoãn đổi mức hình. */
    boolean silenceShown() {
        return silenceShown;
    }

    /** Đang trong đợt mất mạng hẳn chưa có gói tiếng trở lại. Dùng để đánh dấu cuộc gọi kết thúc do mất kết nối. */
    boolean inLossEpisode() {
        return lossAt >= 0 && !ended;
    }

    /** Thời gian đã trôi qua từ lúc mất mạng hẳn (ms), -1 nếu không trong đợt mất. Dùng cho log. */
    long lossElapsed(long now) {
        return lossAt < 0 ? -1 : now - lossAt;
    }

    /** Thời gian từ lúc mất mạng đến gói tiếng đầu tiên sau đó (ms), -1 nếu chưa nối lại. Dùng cho log. */
    long recoveredAfterMs() {
        return recoveredAfterMs;
    }

    /** Thời gian im lặng tích lũy khi luồng chạy bình thường (ms). Dùng cho log. */
    long silenceMs() {
        return silentMs;
    }
}
