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
     * Trần mức trên di động theo số đo upload video thật. Mỗi lần hai mẫu liên tiếp vượt {@link #OVERSHOOT_KBPS}
     * thì hạ trần một bậc: đầu tiên xuống MID_LOW (480x360), nếu vẫn vượt ở MID_LOW thì xuống LOW. Đếm lại từ đầu
     * sau mỗi bậc. Wi-Fi bỏ trần và đặt lại chuỗi đo; quay lại di động thì đo lại từ đầu.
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
            if (overshoots(streak)) {
                if (cap == null) {
                    cap = VideoQuality.Level.MID_LOW;
                } else if (cap == VideoQuality.Level.MID_LOW) {
                    cap = VideoQuality.Level.LOW;
                }
                streak = 0;
            }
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

    /**
     * FPS đưa vào bộ kiểm soát CAO. Trong {@link #SETTLE_UP_MS} sau re-INVITE (hoặc đổi mạng) luồng còn khởi động,
     * khung hình thấp là bình thường nên trả về -1 (không đánh giá).
     */
    static float guardFps(float txFps, long sinceRenegotiatedMs) {
        return sinceRenegotiatedMs < SETTLE_UP_MS ? -1f : txFps;
    }

    /**
     * Yêu cầu khung khóa (VFU, qua {@link org.linphone.core.Call#sendVfuRequest()}) từ phía nhận, có điều kiện rõ:
     * chỉ khi bên kia đang gửi hình, luồng đã ổn định, và (a) nhận dưới {@link #RX_MIN_FPS} khung hình/giây liên
     * tục {@link #STALL_MS} thì coi là hình đứng; hoặc (b) suy hao hình nhận từ {@link #LOSS_PCT}% trong
     * {@link #LOSS_TICKS} lần đo liên tiếp, tức là mất gói. Mỗi lần cách nhau {@link #MIN_GAP_MS}, tối đa
     * {@link #MAX_PER_CALL} lần trong một cuộc gọi.
     */
    static final class KeyframeRequest {
        static final float RX_MIN_FPS = 2f;
        static final long STALL_MS = 6_000;
        static final float LOSS_PCT = 5f;
        static final int LOSS_TICKS = 2;
        static final long MIN_GAP_MS = 10_000;
        static final int MAX_PER_CALL = 6;

        private long stallSince = -1;
        private int lossTicks;
        private long lastAt = -1;
        private int sent;

        /**
         * @param rxFps khung hình nhận được, -1 nếu chưa có số liệu
         * @param lossVideoPct suy hao hình nhận (phần trăm), -1 nếu chưa có số liệu
         * @return true nếu nên gửi yêu cầu khung khóa lúc này
         */
        boolean update(long now, boolean peerSendsVideo, boolean settled, float rxFps, float lossVideoPct) {
            if (!peerSendsVideo || !settled) {
                stallSince = -1;
                lossTicks = 0;
                return false;
            }
            if (rxFps >= 0 && rxFps < RX_MIN_FPS) {
                if (stallSince < 0) stallSince = now;
            } else {
                stallSince = -1;
            }
            lossTicks = lossVideoPct >= LOSS_PCT ? lossTicks + 1 : 0;
            boolean stalled = stallSince >= 0 && now - stallSince >= STALL_MS;
            boolean lossy = lossTicks >= LOSS_TICKS;
            if (!stalled && !lossy) return false;
            if (sent >= MAX_PER_CALL) return false;
            if (lastAt >= 0 && now - lastAt < MIN_GAP_MS) return false;
            lastAt = now;
            sent++;
            stallSince = -1;
            lossTicks = 0;
            return true;
        }

        int sent() {
            return sent;
        }
    }

    /**
     * Quyết định có bỏ qua mất gói/jitter hình khi tính trần nhận hay không, để đứng hình do khung khóa chưa về
     * không làm hạ mức oan:
     * - Hình đang đứng (dưới FROZEN_FPS) và còn lượt xin khung khóa: bỏ qua mất gói.
     * - Hình vừa hồi (từ FROZEN_FPS) chưa ổn định đủ STABLE_MS: bỏ qua mất gói, tránh hạ mức ngay lúc vừa chạy lại.
     * - Đã xin đủ lượt mà hình vẫn đứng: không bỏ qua nữa, để trần nhận có thể hạ một mức (đường thoát khi mạng xấu thật).
     * - rxFps -1 (chưa có số liệu): không bỏ qua.
     */
    static final class FrozenGate {
        static final float FROZEN_FPS = 5f;
        /** Hình phải chạy ổn liên tục bấy lâu mới coi là đã hồi và đặt lại đợt. */
        static final long STABLE_MS = 5_000;
        /** Thời gian đứng tối đa tính từ lúc bắt đầu đứng; quá thì tính mất gói bình thường. */
        static final long FREEZE_MAX_MS = 12_000;
        /** Tổng thời gian bỏ qua tối đa của một đợt (đứng + ổn định). Không đặt lại khi luồng mới chưa từng ổn. */
        static final long BUDGET_MS = FREEZE_MAX_MS + STABLE_MS;

        private long frozenSince = -1;
        private long runningSince = -1;
        private long ignoredMs;
        private long lastAt = -1;
        private boolean lastIgnored;

        /**
         * Gọi khi luồng mới về StreamsRunning. Chỉ xóa mốc chạy ổn tạm thời; đồng hồ đứng và ngân sách giữ nguyên,
         * để việc hạ mức tạo luồng mới không mở lại 12 giây bỏ qua.
         */
        void reset() {
            runningSince = -1;
            lastIgnored = false;
        }

        /**
         * @param keyframesSent số lượt xin khung khóa đã gửi cho luồng hiện tại
         * @return true nếu nên bỏ qua mất gói/jitter hình lúc này
         */
        boolean ignoreLoss(long now, float rxFps, int keyframesSent) {
            // Cộng thời gian của khoảng trước đó nếu khoảng đó đã được bỏ qua; kẹp theo ngân sách.
            if (lastIgnored && lastAt >= 0 && now > lastAt) {
                ignoredMs = Math.min(BUDGET_MS, ignoredMs + (now - lastAt));
            }
            lastAt = now;
            boolean ignore;
            if (rxFps < 0) {
                // Chưa có số liệu: không bỏ qua, không đổi trạng thái đợt.
                ignore = false;
            } else if (rxFps < FROZEN_FPS) {
                // Nhấp nháy dưới ngưỡng không đặt lại đồng hồ đứng; chỉ mốc ổn định tạm thời bị xóa.
                runningSince = -1;
                if (frozenSince < 0) frozenSince = now;
                boolean inTime = now - frozenSince <= FREEZE_MAX_MS;
                boolean moreKeyframes = keyframesSent < StartupKeyframe.MAX;
                ignore = inTime && moreKeyframes && ignoredMs < BUDGET_MS;
            } else {
                if (runningSince < 0) runningSince = now;
                if (now - runningSince >= STABLE_MS) {
                    // Đã ổn đủ lâu: đợt kết thúc, đặt lại đồng hồ và ngân sách.
                    frozenSince = -1;
                    ignoredMs = 0;
                    ignore = false;
                } else {
                    ignore = ignoredMs < BUDGET_MS;
                }
            }
            lastIgnored = ignore;
            return ignore;
        }
    }

    /**
     * Xin khung khóa ngay khi luồng mới khởi động, không chờ ổn định. Sau StreamsRunning mà đã nhận dữ liệu nhưng khung
     * hình nhận vẫn 0 quá {@link #DELAY_MS} thì xin; cách nhau tối thiểu {@link #GAP_MS}, và tối đa {@link #MAX} lần
     * trong {@link #WINDOW_MS} trượt (không giới hạn tổng, để cuộc dài không mất khả năng tự phục hồi).
     * Mỗi lần về StreamsRunning do khởi động lại gọi {@link #reset(long)}: chỉ đặt lại mốc chờ, không đặt lại ngân sách.
     */
    static final class StartupKeyframe {
        static final long DELAY_MS = 2_000;
        static final long GAP_MS = 3_000;
        static final int MAX = 5;
        static final long WINDOW_MS = 60_000;
        static final float ZERO_FPS = 0.5f;

        /** Mốc chờ sau khi luồng khởi động lại do chính máy gây ra (đổi mức): ngắn hơn, vì không phải mạng. */
        static final long SELF_RESTART_DELAY_MS = 750;

        private long lastAt = -1;
        private int sent;
        private final long[] recent = new long[MAX];
        private int recentCount;
        private long delayMs = DELAY_MS;

        /** Mở lượt chờ mới sau khi luồng khởi động lại; ngân sách trượt và khoảng cách được giữ nguyên. */
        void reset(long delay) {
            delayMs = delay;
        }

        /** Số yêu cầu trong cửa sổ trượt tính đến now. */
        int recent(long now) {
            int keep = 0;
            for (int i = 0; i < recentCount; i++) {
                if (now - recent[i] < WINDOW_MS) recent[keep++] = recent[i];
            }
            recentCount = keep;
            return recentCount;
        }

        /**
         * @param streamsAt thời điểm (ms) luồng vừa về StreamsRunning, -1 nếu chưa có
         * @param running cuộc gọi đang ở StreamsRunning (nếu không, SDK bỏ qua yêu cầu)
         * @param receivingVideo bên kia đang gửi hình
         * @param rxFps khung hình nhận được, -1 nếu chưa có số liệu
         * @param downKbps tốc độ nhận đo được, -1 nếu chưa có số liệu
         * @return true nếu nên gửi yêu cầu khung khóa lúc này
         */
        boolean update(long now, long streamsAt, boolean running, boolean receivingVideo, float rxFps, float downKbps) {
            if (!running || !receivingVideo || streamsAt < 0) return false;
            if (downKbps <= 0 || rxFps < 0 || rxFps >= ZERO_FPS) return false;
            if (now - streamsAt < delayMs) return false;
            if (recent(now) >= MAX) return false;
            if (lastAt >= 0 && now - lastAt < GAP_MS) return false;
            lastAt = now;
            sent++;
            recent[recentCount++] = now;
            return true;
        }

        /**
         * SDK vừa tự xin khung khóa tại {@code at}: bỏ lượt vừa được {@link #update} chấp nhận (không tính vào ngân sách)
         * và tính khoảng cách từ mốc của SDK, để hai khung khóa không chồng nhau.
         */
        void yieldTo(long at) {
            if (sent > 0) sent--;
            if (recentCount > 0) recentCount--;
            lastAt = at;
        }

        /** Tổng số yêu cầu đã gửi cho luồng này (dùng cho log). */
        int sent() {
            return sent;
        }
    }

    /**
     * Khoảng sau khi luồng khởi động lại do đổi mức mà không coi là đứng hình, không tính mất gói và không kích hoạt
     * đề nghị nhận hình (FrozenGate, ReceiveReoffer).
     */
    static final long RESTART_GRACE_MS = 3_000;

    /** Khoảng chờ giữa re-INVITE đầu (recvonly) và re-INVITE gửi trở lại khi đổi mức, để không chồng lệnh. */
    static final long LEVEL_STEP_GAP_MS = 700;

    /** Mất gói chuỗi tổng đài dưới mức này (%) được coi là mạng sạch: khung hình thấp lúc đó không do mạng. */
    static final float CLEAN_LOSS_PCT = 1f;

    /**
     * FPS đưa vào bộ kiểm soát. Ở mức CAO với mạng sạch (mất gói chuỗi tổng đài dưới CLEAN_LOSS_PCT), khung hình thấp
     * là do camera (ví dụ thiếu sáng, phơi sáng dài), không phải do mạng hay máy yếu: không hạ mức vì fps.
     * chainLossPct -1 nghĩa là chưa có số đo: giữ quy tắc cũ.
     */
    static float guardFpsFor(float txFps, long sinceRenegotiatedMs, boolean atHigh, float chainLossPct) {
        if (atHigh && chainLossPct >= 0 && chainLossPct < CLEAN_LOSS_PCT) return -1f;
        return guardFps(txFps, sinceRenegotiatedMs);
    }

    /**
     * Máy nhận tự phát hiện: chiều nhận đang tắt nhưng vẫn có dữ liệu hình tới (downKbps trên MIN_KBPS) liên tiếp
     * CONSECUTIVE nhịp đo. Khi đó đề nghị lại re-INVITE để nhận hình. Tối đa MAX lần, cách nhau GAP_MS. Dữ liệu dừng hẳn
     * (bên kia thật sự tắt camera) thì đếm lại từ đầu, không đề nghị.
     */
    static final class ReceiveReoffer {
        static final float MIN_KBPS = 50f;
        static final int CONSECUTIVE = 2;
        static final long GAP_MS = 3_000;
        static final int MAX = 3;

        private int streak;
        private int sent;
        private long lastAt = -1;

        /** Đếm số lần đề nghị đã gửi trong cuộc gọi này. */
        int sent() {
            return sent;
        }

        /**
         * @param downKbps tốc độ nhận hình đo được; -1 nếu chưa có số liệu
         * @param localReceives chiều nhận của máy này đang bật
         * @param busy đang đổi mức, đang re-INVITE hoặc đang giữ máy
         * @return true nếu nên gửi re-INVITE đề nghị nhận hình lúc này
         */
        boolean update(long now, float downKbps, boolean localReceives, boolean busy) {
            if (localReceives) {
                streak = 0;
                sent = 0;
                lastAt = -1;
                return false;
            }
            if (busy || downKbps <= MIN_KBPS) {
                streak = 0;
                return false;
            }
            streak++;
            if (streak < CONSECUTIVE || sent >= MAX) return false;
            if (lastAt >= 0 && now - lastAt < GAP_MS) return false;
            lastAt = now;
            sent++;
            streak = 0;
            return true;
        }
    }

    /**
     * Đếm các lần hình đứng phải xin khung khóa (startup lẫn stall). Mỗi khung khóa lớn làm vọt upload và có thể rơi
     * ở bộ đệm UDP của tổng đài, nên nhiều lần xin liên tiếp là dấu hiệu vòng lặp hỏng, không phải mạng yếu: mất gói
     * trung bình vẫn thấp nên các quy tắc mất gói không hạ mức. Ngưỡng: {@link #TRIGGER} lần trong {@link #WINDOW_MS}
     * thì hạ trần nhận xuống một bậc (HIGH -> MID, MID -> MID_LOW), giữ tối thiểu {@link #HOLD_MS}.
     * Sau mỗi lần kích hoạt, danh sách được xóa để cần {@link #TRIGGER} lần mới cho bậc kế tiếp.
     */
    /** Thời gian mạng phải ổn sau khi đổi mạng hoặc đăng ký lại, trước khi cho phép đổi mức. */
    static final long NET_SETTLE_MS = 5_000;
    /** Quá thời gian này kể từ đổi mạng mà vẫn chưa đăng ký lại xong thì cho đổi mức (lối thoát). */
    static final long NET_ESCAPE_MS = 20_000;

    /**
     * Có được đổi mức lúc này không: phải đã đăng ký SIP (không ở trạng thái đăng ký lại) và đã qua
     * {@link #NET_SETTLE_MS} kể từ lần đổi mạng hoặc đăng ký gần nhất.
     *
     * @param disturbedAt thời điểm gần nhất của đổi mạng/đăng ký lại, -1 nếu chưa có
     */
    static boolean networkSettled(long now, long disturbedAt, boolean registered) {
        // Lối thoát: đăng ký mãi không xong thì sau 20 giây vẫn cho đổi mức, để không chặn suốt cuộc gọi.
        if (!registered) return disturbedAt >= 0 && now - disturbedAt >= NET_ESCAPE_MS;
        return disturbedAt < 0 || now - disturbedAt >= NET_SETTLE_MS;
    }

    static final class KeyframeStorm {
        static final long WINDOW_MS = 60_000;
        static final int TRIGGER = 3;
        static final long HOLD_MS = 300_000;

        private final long[] times = new long[TRIGGER];
        private int count;

        /**
         * Ghi nhận một lần xin khung khóa đủ điều kiện (không tính khoảng khởi động lại, lần khởi động đầu, bên kia
         * tắt camera). Trả về trần nhận mới nếu lần này đủ ngưỡng, còn không trả null.
         *
         * @param cap trần nhận hiện tại
         */
        VideoQuality.Level onRequest(long now, VideoQuality.Level cap) {
            // Bỏ các lần đã quá cửa sổ.
            int keep = 0;
            for (int i = 0; i < count; i++) {
                if (now - times[i] < WINDOW_MS) times[keep++] = times[i];
            }
            count = keep;
            if (count < TRIGGER - 1) {
                times[count++] = now;
                return null;
            }
            // Đây là lần thứ TRIGGER trong cửa sổ.
            count = 0;
            if (cap == VideoQuality.Level.HIGH) return VideoQuality.Level.MID;
            if (cap == VideoQuality.Level.MID) return VideoQuality.Level.MID_LOW;
            return null;
        }
    }
}
