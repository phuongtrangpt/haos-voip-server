package vn.vietphuong.voip;

/**
 * Quy tắc phục hồi và ổn định của video: thời gian chờ sau re-INVITE, nhường bên được gọi, lưới an toàn khi
 * không gửi được hình, mời lại video khi bên kia thoáng inactive, và trần mức trên mạng di động khi đo thấy vượt.
 * Hàm thuần, kiểm thử được bằng JVM.
 */
final class VideoRecovery {
    /** Sau re-INVITE (hoặc đổi mạng) phải chờ ngần này mới được NÂNG mức. */
    static final long SETTLE_UP_MS = 10_000;
    /** Sau re-INVITE thì HẠ mức được sớm hơn. */
    static final long SETTLE_DOWN_MS = 2_000;
    /** Bên được gọi (không phải người khởi tạo cuộc gọi) chờ thêm để hai máy không đổi mức cùng lúc. */
    static final long CALLEE_YIELD_MS = 3_000;
    /** Camera đã bật ý muốn và hướng gửi nhưng txFps bằng 0 quá lâu thì gắn lại preview/camera. */
    static final long ZERO_SEND_MS = 5_000;
    /** Số lần gắn lại tối đa trong một cuộc gọi. */
    static final int MAX_REVIVES = 3;
    /** Bên kia thoáng inactive: chờ bao lâu rồi mời lại video. */
    static final long REOFFER_AFTER_MS = 5_000;
    /** Số lần mời lại video tối đa cho một lần mất video. */
    static final int MAX_REOFFERS = 2;
    /** Upload video đo được vượt mức này trên di động (liên tiếp đủ số lần) thì trần mức di động hạ xuống. */
    static final int OVERSHOOT_KBPS = 600;
    static final int OVERSHOOT_SAMPLES = 2;

    private VideoRecovery() {
    }

    /** Thời gian phải chờ sau lần ổn định gần nhất trước khi được đổi mức. */
    static long holdMs(boolean up, boolean callee) {
        return (up ? SETTLE_UP_MS : SETTLE_DOWN_MS) + (callee ? CALLEE_YIELD_MS : 0);
    }

    /** Có được bắt đầu đổi mức lúc này không (sinceStableMs: thời gian từ lần ổn định gần nhất). */
    static boolean mayChangeLevel(long sinceStableMs, boolean up, boolean callee) {
        return sinceStableMs >= holdMs(up, callee);
    }

    /**
     * Upload video đo được gần 0 khi đang muốn gửi thì coi là bị đình. Ngưỡng 3 kbps: cảnh tĩnh (camera úp xuống bàn)
     * đo khoảng 23 kbps, nên không được coi là đình. Không dùng txFps: khi bộ mã hóa chết, txFps giữ giá trị cũ.
     */
    static final float STALL_KBPS = 3f;

    /**
     * Lưới an toàn: theo dõi upload video đo được. Đình liên tục đủ {@link #ZERO_SEND_MS} thì gắn lại preview/camera,
     * tối đa {@link #MAX_REVIVES} lần. Số liệu chưa có (âm) hoặc không đang muốn gửi thì không tính.
     */
    static final class SendWatch {
        private long stalledSince = -1;
        private int revives;

        /** @return true nếu nên gắn lại preview/camera lúc này. */
        boolean update(long now, boolean wantCamera, boolean localSends, boolean busy, float uploadKbps) {
            boolean counted = wantCamera && localSends && !busy && uploadKbps >= 0;
            if (!counted || uploadKbps >= STALL_KBPS) {
                stalledSince = -1;
                return false;
            }
            if (stalledSince < 0) {
                stalledSince = now;
                return false;
            }
            if (now - stalledSince >= ZERO_SEND_MS && revives < MAX_REVIVES) {
                revives++;
                stalledSince = -1;
                return true;
            }
            return false;
        }

        int revives() {
            return revives;
        }
    }

    /**
     * Trần mức trên di động theo số đo upload video thật. Hai mẫu liên tiếp vượt {@link #OVERSHOOT_KBPS} thì đặt trần
     * LOW. Wi-Fi bỏ trần và đặt lại chuỗi đo; quay lại di động thì đo lại từ đầu.
     */
    static final class MobileCap {
        private int streak;
        private VideoQuality.Level cap;

        VideoQuality.Level update(boolean unmetered, float measuredKbps) {
            if (unmetered) {
                streak = 0;
                cap = null;
                return null;
            }
            streak = overshootStreak(streak, false, measuredKbps);
            if (overshoots(streak)) cap = VideoQuality.Level.LOW;
            return cap;
        }

        VideoQuality.Level cap() {
            return cap;
        }
    }

    /**
     * Mức đích cho lần xét này: nếu bộ chất lượng đề xuất đổi thì lấy mức đề xuất, không thì giữ mức hiện tại;
     * sau đó áp trần di động. Trần thấp hơn mức hiện tại thì mức đích là trần (hạ mức chủ động, không chờ quality).
     */
    static VideoQuality.Level targetLevel(boolean decisionChanged, VideoQuality.Level decided,
                                          VideoQuality.Level current, VideoQuality.Level cap, boolean unmetered) {
        VideoQuality.Level base = decisionChanged ? decided : current;
        return clampMetered(base, cap, unmetered);
    }

    /** Có nên mời lại video: người dùng vẫn muốn camera, video chưa đàm phán lại, và chưa hết số lần. */
    static boolean shouldReoffer(boolean wantCamera, boolean negotiated, int reoffers) {
        return wantCamera && !negotiated && reoffers < MAX_REOFFERS;
    }

    /** Cập nhật chuỗi liên tiếp vượt upload trên di động. Trên Wi-Fi hoặc không đo được thì đặt lại về 0. */
    static int overshootStreak(int streak, boolean unmetered, float measuredKbps) {
        if (unmetered || measuredKbps <= OVERSHOOT_KBPS) return 0;
        return streak + 1;
    }

    /** Đã vượt đủ số lần liên tiếp để hạ trần mức di động. */
    static boolean overshoots(int streak) {
        return streak >= OVERSHOOT_SAMPLES;
    }

    /**
     * Mức đích sau khi áp trần di động: không được cao hơn trần (cap null nghĩa là không có trần).
     * Chỉ áp cho mạng di động.
     */
    static VideoQuality.Level clampMetered(VideoQuality.Level target, VideoQuality.Level cap, boolean unmetered) {
        if (unmetered || cap == null || target == null) return target;
        return target.ordinal() > cap.ordinal() ? cap : target;
    }
}
