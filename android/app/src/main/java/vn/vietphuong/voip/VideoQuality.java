package vn.vietphuong.voip;

/**
 * Quy tắc chất lượng video, tách khỏi Linphone để kiểm thử đơn vị.
 *
 * Sự thật từ mã Linphone 5.4.100 (đã xác minh): cấu hình (kích thước, fps, bitrate) chỉ được đọc khi luồng
 * khởi động lại; re-INVITE không đổi SDP thì luồng không khởi động lại (fmtp không được so sánh); đổi hướng luôn
 * dừng và khởi động lại luồng. Cách một bước (xem {@link LevelChange}): đổi kiểu hiển thị chính
 * (main_display_mode) để buộc khởi động lại luồng ngay trong một re-INVITE giữ nguyên hướng; nếu không kiểm chứng
 * được thì quay về hai re-INVITE. Bitrate video là upload_bw của Core trừ phần âm thanh, nên upload = bitrate mức
 * + 100 kbps.
 *
 * Chiều GỬI ({@link VideoQuality}): mức = min(khả năng gửi, trần máy nhận đã báo). Lên chậm (20 giây), hạ ngay.
 * Chiều NHẬN ({@link ReceiveCap}): máy này tự tính trần theo RTCP do chính nó gửi (getSenderLossRate và
 * getSenderInterarrivalJitter đo chất lượng chiều nhận), rồi báo cho bên kia.
 */
final class VideoQuality {
    /** Mức chất lượng. */
    enum Level {
        LOW(320, 240, 12, 200),
        /**
         * Mức trung gian cho 4G sau khi VỪA bị vượt đo: giảm bước nhảy 640x480 → 352x288 (CIF) → 320x240.
         * Kích thước phải nằm trong danh sách SDK hỗ trợ trên Android ({@link #SDK_SIZES}): 480x360 không có trong danh
         * sách, SDK bỏ qua lệnh đặt cỡ đó nên hình giữ cỡ cũ (đo 08:21 bản 1000007: 720x1280 suốt mức MID_LOW).
         */
        MID_LOW(352, 288, 15, 300),
        MID(640, 480, 15, 600),
        HIGH(1280, 720, 24, 1800);

        final int width;
        final int height;
        final int fps;
        final int kbps;

        Level(int width, int height, int fps, int kbps) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.kbps = kbps;
        }
    }

    /** Trần tốc độ khi dùng 4G/5G hoặc mạng bị tính phí. */
    static final int CELLULAR_KBPS = 400;
    /** Phần dành cho âm thanh trong upload_bw của Core. */
    static final int AUDIO_MARGIN_KBPS = 100;
    /** Tải xuống cố định đủ lớn; không đổi theo mức. */
    static final int DOWNLOAD_KBPS = 2200;
    static final long CHANGE_GAP_MS = 20_000;
    static final long UP_AFTER_MS = 20_000;
    static final long BAN_MS = 60_000;
    /**
     * Ở CAO mà khung hình gửi dưới nửa mức đích (12 trên 24) liên tục 15 giây thì về VỪA. Ngưỡng cũ 8 fps bỏ sót
     * máy tính bảng chỉ đạt khoảng 10 fps ở 720p. 15 giây để không phạt nhầm lúc thiếu sáng thoáng qua.
     */
    static final float FPS_GUARD_MIN = 12f;
    static final long FPS_GUARD_MS = 15_000;
    /**
     * Cấm CAO sau khi fps guard kích hoạt: 5 phút. Cấm 60 giây cũ khiến máy quay lại CAO mỗi phút và lặp hai
     * re-INVITE mỗi chu kỳ khi camera chỉ đạt 10 fps.
     */
    static final long FPS_GUARD_BAN_MS = 300_000;
    static final long RECV_DOWN_AFTER_MS = 6_000;
    static final long RECV_UP_AFTER_MS = 20_000;
    /**
     * Hạn của trần bên kia: 45 giây khi có hình, 150 giây khi chỉ thoại. Bản cũ (1193/1196) cũng dùng hạn 45 giây.
     * Trần của máy này được báo định kỳ mỗi {@link #CAP_PERIOD_VIDEO_MS} (30 giây, trước đây 15 giây) để bớt tin SIP
     * MESSAGE trong hội thoại: mỗi tin là một rủi ro khi mạng bên kia đứt (xem PeerGate).
     */
    static final long REMOTE_CAP_STALE_VIDEO_MS = 45_000;
    /** Chu kỳ báo trần định kỳ khi có hình. Phải nhỏ hơn hạn bên kia cộng hạn hoãn tối đa (xem test). */
    static final long CAP_PERIOD_VIDEO_MS = 30_000;
    static final long REMOTE_CAP_STALE_AUDIO_MS = 150_000;
    /** Hình bên kia tạm dừng vẫn hiện thêm trong khoảng này. */
    static final long REMOTE_VIDEO_GRACE_MS = 2_000;

    /** Hạn trần bên kia theo loại cuộc gọi. */
    static long remoteCapStaleMs(boolean withVideo) {
        return withVideo ? REMOTE_CAP_STALE_VIDEO_MS : REMOTE_CAP_STALE_AUDIO_MS;
    }

    /**
     * Suy hao để đánh giá chiều nhận: khi đang nhận hình thì lấy mức xấu hơn giữa âm thanh và hình; chỉ thoại
     * thì dùng âm thanh.
     */
    static float signalLoss(float audioLoss, float videoLoss, boolean receivingVideo) {
        return receivingVideo ? Math.max(audioLoss, videoLoss) : audioLoss;
    }

    /**
     * Độ trễ ngẫu nhiên 3000-4000 ms trước khi thử lại đổi mức. Khoảng cũ 0,5-1,5 giây quá ngắn: lúc đó dialog
     * còn giao dịch re-INVITE đang chờ (update() bị từ chối), thử lại liên tiếp chỉ làm lỗi thêm.
     */
    static long retryDelayMs(int randomValue) {
        return 3_000 + Math.floorMod(randomValue, 1_001);
    }

    /**
     * Ân hạn hình của bên kia. Ghi mốc thời điểm chuyển từ đang gửi sang không gửi, và hiện hình trong
     * {@link #REMOTE_VIDEO_GRACE_MS} sau mốc đó. Không phụ thuộc việc m=video còn hay đã gỡ.
     */
    static final class RemoteVideoGrace {
        private boolean sending;
        private long lastSendingAt = -1;

        /** Cập nhật trạng thái; trả về true đúng lúc vừa chuyển từ gửi sang không gửi. */
        boolean update(long nowMs, boolean sendsNow) {
            if (sendsNow) {
                sending = true;
                lastSendingAt = nowMs;
                return false;
            }
            if (sending) {
                sending = false;
                lastSendingAt = nowMs;
                return true;
            }
            return false;
        }

        boolean showing(long nowMs, boolean sendsNow) {
            if (sendsNow) return true;
            return lastSendingAt >= 0 && nowMs - lastSendingAt < REMOTE_VIDEO_GRACE_MS;
        }
    }

    /** Số liệu đầu vào của chiều gửi. remoteCap null nghĩa là chưa có tín hiệu (giữ VỪA). */
    static final class Sample {
        final float txFps;
        final boolean unmetered;
        final boolean highAllowed;
        final Level remoteCap;

        Sample(float txFps, boolean unmetered, boolean highAllowed, Level remoteCap) {
            this.txFps = txFps;
            this.unmetered = unmetered;
            this.highAllowed = highAllowed;
            this.remoteCap = remoteCap;
        }
    }

    /** Kết quả cập nhật: đổi hay không, mức mới và lý do. */
    static final class Decision {
        final Level level;
        final boolean changed;
        final String reason;

        Decision(Level level, boolean changed, String reason) {
            this.level = level;
            this.changed = changed;
            this.reason = reason;
        }
    }

    private Level current = Level.MID;
    private long lastChangeAt = -1;
    private long lowFpsSince = -1;
    private final long[] bannedUntil = new long[Level.values().length];

    static int kbps(Level level, boolean unmetered) {
        if (!unmetered && level == Level.MID) return CELLULAR_KBPS;
        return level.kbps;
    }

    /** Upload của Core cho mức này: bitrate video cộng phần âm thanh. */
    static int uploadKbps(Level level, boolean unmetered) {
        return kbps(level, unmetered) + AUDIO_MARGIN_KBPS;
    }

    /**
     * Mạng không tính phí: Wi-Fi/Ethernet, không VPN và có cờ NOT_METERED. Wi-Fi phát từ điện thoại khác
     * thường bị đánh dấu tính phí nên coi như di động; không xác định được thì cũng coi như di động.
     */
    static boolean unmetered(boolean wifiOrEthernet, boolean vpn, boolean notMetered) {
        return wifiOrEthernet && !vpn && notMetered;
    }

    /** CAO (720p) chỉ khi camera có 1280x720, không tiết kiệm pin và nhiệt độ chưa nghiêm trọng (SEVERE = 3). */
    static boolean highAllowed(boolean camera720p, boolean powerSave, int thermalStatus) {
        return camera720p && !powerSave && thermalStatus < 3;
    }

    /** Trần do mạng và khả năng gửi: CAO chỉ khi mạng không tính phí và camera cho phép. */
    static Level cap(boolean unmetered, boolean highAllowed) {
        return unmetered && highAllowed ? Level.HIGH : Level.MID;
    }

    /** Mức phù hợp: min(khả năng gửi, trần máy nhận). Không có tín hiệu từ máy nhận thì không vượt VỪA. */
    static Level effectiveCap(boolean unmetered, boolean highAllowed, Level remoteCap) {
        Level own = cap(unmetered, highAllowed);
        Level remote = remoteCap == null ? Level.MID : remoteCap;
        return own.ordinal() <= remote.ordinal() ? own : remote;
    }

    /**
     * Trần chiều nhận từ RTCP do máy này gửi: suy hao hoặc jitter lớn thì LOW; mạng tính phí hoặc hơi xấu thì
     * VỪA; chỉ mạng không tính phí và tốt mới CAO.
     */
    static Level receiverCap(boolean unmetered, float lossPct, float jitterMs) {
        if (lossPct >= 5 || jitterMs >= 80) return Level.LOW;
        if (!unmetered || lossPct >= 2 || jitterMs >= 40) return Level.MID;
        return Level.HIGH;
    }

    static Level higher(Level l) {
        if (l == Level.LOW) return Level.MID_LOW;
        if (l == Level.MID_LOW) return Level.MID;
        if (l == Level.MID) return Level.HIGH;
        return null;
    }

    static Level lower(Level l) {
        if (l == Level.HIGH) return Level.MID;
        if (l == Level.MID) return Level.MID_LOW;
        if (l == Level.MID_LOW) return Level.LOW;
        return null;
    }

    Level level() {
        return current;
    }

    /** Bắt đầu một đợt gửi hình ở mức đã chọn; thời điểm này được coi là lần đổi gần nhất. */
    void reset(Level start, long nowMs) {
        current = start;
        lastChangeAt = nowMs;
        lowFpsSince = -1;
        for (int i = 0; i < bannedUntil.length; i++) bannedUntil[i] = 0;
    }

    /** Đặt mức khi đổi mức thất bại: quay về mức cũ, không tính là một lần đổi. */
    void forceLevel(Level level) {
        current = level;
    }

    /**
     * Chiều gửi: hạ ngay khi trần giảm (bên kia báo thấp hơn, hoặc Wi-Fi sang di động); lên một mức khi
     * trần cao hơn và đã 20 giây kể từ lần đổi trước; ở CAO mà khung hình thấp quá 8 giây thì về VỪA và cấm
     * CAO 60 giây.
     */
    Decision update(long nowMs, Sample s) {
        Level target = effectiveCap(s.unmetered, s.highAllowed, s.remoteCap);
        if (current == Level.HIGH && s.txFps > 0 && s.txFps < FPS_GUARD_MIN) {
            if (lowFpsSince < 0) lowFpsSince = nowMs;
            if (nowMs - lowFpsSince >= FPS_GUARD_MS) {
                bannedUntil[Level.HIGH.ordinal()] = nowMs + FPS_GUARD_BAN_MS;
                lowFpsSince = -1;
                target = Level.MID;
                return move(target, nowMs, "khung hình thấp ở mức CAO, về VỪA", true);
            }
        } else {
            lowFpsSince = -1;
        }
        if (target.ordinal() < current.ordinal()) {
            String why = s.unmetered ? "trần máy nhận giảm" : "mạng di động, hạ về trần";
            return move(target, nowMs, why, true);
        }
        if (target.ordinal() > current.ordinal()) {
            Level next = higher(current);
            if (next.ordinal() > target.ordinal()) next = target;
            if (bannedUntil[next.ordinal()] > nowMs) {
                return new Decision(current, false, "mức " + next + " vừa lỗi, chờ thêm");
            }
            return move(next, nowMs, "trần cho phép tăng", false);
        }
        return new Decision(current, false, "giữ mức");
    }

    private Decision move(Level next, long nowMs, String reason, boolean emergency) {
        if (next == current) return new Decision(current, false, reason);
        if (!emergency && lastChangeAt >= 0 && nowMs - lastChangeAt < CHANGE_GAP_MS) {
            return new Decision(current, false, "chờ đủ 20 giây kể từ lần đổi trước");
        }
        current = next;
        lastChangeAt = nowMs;
        return new Decision(next, true, reason);
    }

    /**
     * Trần chiều nhận do máy này tự đặt: mạng không tính phí thì bắt đầu CAO, còn lại VỪA. Hạ sau 6 giây xấu
     * liên tiếp (mỗi bước một mức); tăng một mức sau 20 giây tốt. Mức vừa tăng mà phải hạ trong 20 giây thì
     * cấm mức đó 60 giây.
     */
    static final class ReceiveCap {
        private Level level = Level.MID;
        private long lowSince = -1;
        private long goodSince = -1;
        private long raisedAt = -1;
        private Level raisedTo = null;
        private final long[] bannedUntil = new long[Level.values().length];

        Level level() {
            return level;
        }

        void reset(boolean unmetered) {
            level = unmetered ? Level.HIGH : Level.MID;
            lowSince = -1;
            goodSince = -1;
            raisedAt = -1;
            raisedTo = null;
            for (int i = 0; i < bannedUntil.length; i++) bannedUntil[i] = 0;
            ceiling = null;
            ceilingUntil = 0;
        }

        /** Trần cưỡng bức (khung khóa hỏng lặp): không được lên trên mức này cho đến ceilingUntil. */
        private Level ceiling;
        private long ceilingUntil;

        /**
         * Đặt trần cưỡng bức đến một thời điểm. Hạ ngay nếu mức đang cao hơn. Trả về mức hiện tại.
         */
        Level setCeiling(Level cap, long untilMs) {
            ceiling = cap;
            ceilingUntil = untilMs;
            if (level.ordinal() > cap.ordinal()) {
                level = cap;
                lowSince = -1;
                goodSince = -1;
                raisedTo = null;
            }
            return level;
        }

        /** Trả về trần mới; raw là trần thô của lần đo này. Trần cưỡng bức (nếu còn hạn) được áp sau cùng. */
        Level update(long nowMs, Level raw, boolean unmetered) {
            if (ceiling != null && nowMs >= ceilingUntil) ceiling = null;
            updateRaw(nowMs, raw, unmetered);
            if (ceiling != null && level.ordinal() > ceiling.ordinal()) level = ceiling;
            return level;
        }

        private Level updateRaw(long nowMs, Level raw, boolean unmetered) {
            if (!unmetered && level == Level.HIGH) {
                // Chuyển sang di động: hạ ngay, không chờ bộ đếm.
                level = Level.MID;
                lowSince = -1;
                goodSince = -1;
                raisedTo = null;
                return level;
            }
            if (raw.ordinal() < level.ordinal()) {
                goodSince = -1;
                if (lowSince < 0) {
                    lowSince = nowMs;
                } else if (nowMs - lowSince >= RECV_DOWN_AFTER_MS) {
                    if (raisedTo == level && nowMs - raisedAt < UP_AFTER_MS) {
                        bannedUntil[level.ordinal()] = nowMs + BAN_MS;
                    }
                    level = lower(level);
                    lowSince = -1;
                    raisedTo = null;
                }
            } else if (raw.ordinal() > level.ordinal()) {
                lowSince = -1;
                if (goodSince < 0) {
                    goodSince = nowMs;
                } else if (nowMs - goodSince >= RECV_UP_AFTER_MS) {
                    Level next = higher(level);
                    if (next != null && bannedUntil[next.ordinal()] <= nowMs && next.ordinal() <= raw.ordinal()) {
                        level = next;
                        raisedTo = next;
                        raisedAt = nowMs;
                    }
                    goodSince = -1;
                }
            } else {
                lowSince = -1;
                goodSince = -1;
            }
            return level;
        }
    }

    /** Kết quả kiểm chứng cách đổi mức một bước. */
    enum OneStep { WAIT, OK, FALLBACK }

    /** Thời hạn kiểm chứng cách một bước; quá hạn mà chưa khớp thì dùng cách hai bước. */
    static final long ONE_STEP_CHECK_MS = 3_000;
    /** Nhịp kiểm tra bằng chứng khởi động lại trong thời gian kiểm chứng. */
    static final long ONE_STEP_POLL_MS = 500;
    /** Thời hạn riêng cho bước gửi trở lại (SEND_BACK) của cách hai bước. */
    static final long SEND_BACK_TIMEOUT_MS = 3_000;
    /** Số lần thử lại cách một bước khi re-INVITE bị từ chối (491, 488 hoặc update lỗi), trước khi sang hai bước. */
    static final int MAX_ONE_STEP_REJECTS = 3;

    /**
     * Quyết định sau mỗi nhịp kiểm chứng cách một bước.
     * Có listener log của SDK: thành công khi thấy dòng "Display mode changed" (luồng đã khởi động lại với cấu hình
     * mới) VÀ kích thước gửi khớp cỡ đích đã chọn từ danh sách SDK (vòng 11). Không có listener:
     * thành công khi kích thước khớp (sai số chiều xoay) và luồng đang StreamsRunning. Quá hạn thì FALLBACK.
     * Fps không dùng trong quyết định, vì camera trong phòng tối tự hạ fps.
     */
    static OneStep oneStepVerdict(long elapsedMs, boolean listener, boolean restartSeen,
                                  boolean sizeMatches, boolean streamsRunning) {
        // Vòng 11: có listener thì cần CẢ khởi động lại LẪN đúng cỡ. Trước đây chỉ cần khởi động lại, nên mức MID_LOW
        // (cỡ SDK bỏ qua) vẫn báo ok và giữ cỡ cũ. Cỡ không khớp thì chờ hết hạn rồi sang cách hai bước.
        boolean confirmed = listener ? (restartSeen && sizeMatches) : (sizeMatches && streamsRunning);
        if (confirmed) return OneStep.OK;
        if (elapsedMs >= ONE_STEP_CHECK_MS) return OneStep.FALLBACK;
        return OneStep.WAIT;
    }

    /** Kích thước gửi có khớp mức đích không, không phân biệt chiều ngang và dọc (720x1280 khớp 1280x720). */
    static boolean sameSize(int w, int h, Level target) {
        return sameDefinition(w, h, target.width, target.height);
    }

    static boolean sameDefinition(int w, int h, int tw, int th) {
        return (w == tw && h == th) || (w == th && h == tw);
    }

    /**
     * Danh sách cỡ mà linphone_core_set_preferred_video_definition chấp nhận trên Android (linphonecore.c,
     * supported_resolutions, nhánh __ANDROID__). Cỡ ngoài danh sách bị SDK bỏ qua im lặng.
     */
    static final int[][] SDK_SIZES = {{1280, 720}, {640, 480}, {352, 288}, {320, 240}, {176, 144}};

    /**
     * Cỡ SDK áp được cho một mức: đúng cỡ đó nếu có trong danh sách, không thì cỡ lớn nhất trong danh sách mà không
     * vượt cỡ yêu cầu (theo diện tích). Trả {rộng, cao} theo chiều ngang của danh sách.
     */
    static int[] supportedDefinition(int width, int height) {
        int[] best = SDK_SIZES[SDK_SIZES.length - 1];
        for (int[] s : SDK_SIZES) {
            if (sameDefinition(width, height, s[0], s[1])) return s;
            boolean fits = s[0] * s[1] <= width * height;
            if (fits && s[0] * s[1] > best[0] * best[1]) best = s;
        }
        return best;
    }

    /**
     * Kiểu hiển thị cấu hình cho lần đổi mức kế tiếp. Chỉ lật khi kiểu đang cấu hình đã được luồng dùng
     * (streamMode trùng configured); nếu lần lật trước chưa được dùng thì giữ nguyên, vì luồng sẽ khởi động lại
     * khi re-INVITE kế tiếp.
     */
    static String nextDisplayMode(String configured, String streamMode, String a, String b) {
        if (!configured.equals(streamMode)) return configured;
        return a.equals(configured) ? b : a;
    }

    /**
     * Máy trạng thái đổi mức.
     *
     * Cách MỘT BƯỚC (ONESTEP): một re-INVITE giữ nguyên hướng, đã đổi kiểu hiển thị chính để luồng khởi động lại.
     * Thành công khi kích thước và fps đang gửi khớp mức đích trong {@link #ONE_STEP_CHECK_MS}; nếu không thì
     * chuyển sang cách hai bước và ghi nhớ trong cuộc gọi.
     *
     * Cách HAI BƯỚC: (1) recvonly để luồng dừng; (2) đặt cấu hình mức mới rồi sendrecv/sendonly để luồng khởi động
     * lại với mức mới. Lỗi hoặc quá hạn được thử lại tối đa {@link #MAX_TRIES} lần; nếu vẫn lỗi ở bước (2) thì
     * khôi phục mức cũ, và nếu cả việc khôi phục cũng lỗi thì bỏ cuộc (GIVE_UP) để bên gọi đồng bộ lại camera.
     * Bước gửi trở lại có thời hạn riêng {@link #SEND_BACK_TIMEOUT_MS}.
     */
    static final class LevelChange {
        static final int MAX_TRIES = 3;
        static final long TIMEOUT_MS = 10_000;

        enum Stage { IDLE, ONESTEP, RECV_ONLY, SEND_BACK }

        enum Action { NONE, SEND_RECV_ONLY, APPLY_AND_SEND, DONE, GIVE_UP }

        private Stage stage = Stage.IDLE;
        private Level origin = Level.MID;
        private Level target = Level.MID;
        private Level result = Level.MID;
        private boolean restoring;
        private int tries;
        private int oneStepRejects;
        private long stageAt;

        boolean active() {
            return stage != Stage.IDLE;
        }

        Stage stage() {
            return stage;
        }

        Level result() {
            return result;
        }

        /** Mức cần đặt vào Core trước bước (2). */
        Level levelToApply() {
            return restoring ? origin : target;
        }

        /** Bắt đầu cách hai bước. */
        Action begin(Level from, Level to, long nowMs) {
            origin = from;
            target = to;
            result = from;
            restoring = false;
            return beginTwoStep(nowMs);
        }

        /**
         * Bắt đầu cách một bước: trả về APPLY_AND_SEND để bên gọi đặt cấu hình mức đích rồi gửi một re-INVITE
         * giữ nguyên hướng. Kết quả kiểm chứng do bên gọi quyết định qua {@link #oneStepSucceeded} và
         * {@link #onFailure}.
         */
        Action beginOneStep(Level from, Level to, long nowMs) {
            stage = Stage.ONESTEP;
            origin = from;
            target = to;
            result = from;
            restoring = false;
            tries = 0;
            oneStepRejects = 0;
            stageAt = nowMs;
            return Action.APPLY_AND_SEND;
        }

        /**
         * Cách một bước bị từ chối (491, 488 hoặc update lỗi): đây KHÔNG phải bằng chứng cách một bước vô dụng.
         * Thử lại cùng cách một bước tối đa {@link #MAX_ONE_STEP_REJECTS} lần, sau đó mới sang cách hai bước.
         */
        Action onOneStepRejected(long nowMs) {
            if (stage != Stage.ONESTEP) return Action.NONE;
            if (oneStepRejects < MAX_ONE_STEP_REJECTS) {
                oneStepRejects++;
                stageAt = nowMs;
                return Action.APPLY_AND_SEND;
            }
            return beginTwoStep(nowMs);
        }

        /**
         * Bỏ cách một bước vì re-INVITE được chấp nhận nhưng luồng không khởi động lại (không kiểm chứng được).
         * Bên gọi phải ghi nhớ thất bại trong cuộc gọi. Chuyển sang cách hai bước ngay, không thử lại.
         */
        Action abandonOneStep(long nowMs) {
            if (stage != Stage.ONESTEP) return Action.NONE;
            return beginTwoStep(nowMs);
        }

        /** Kiểm chứng cách một bước thành công: về trạng thái nghỉ với mức đích. */
        Action oneStepSucceeded() {
            if (stage != Stage.ONESTEP) return Action.NONE;
            stage = Stage.IDLE;
            result = target;
            return Action.DONE;
        }

        /** Chuyển sang cách hai bước (bước 1: recvonly). */
        private Action beginTwoStep(long nowMs) {
            stage = Stage.RECV_ONLY;
            restoring = false;
            tries = 0;
            stageAt = nowMs;
            return Action.SEND_RECV_ONLY;
        }

        /**
         * Luồng khởi động lại (StreamsRunning). ok=false khi re-INVITE bị từ chối (491, 488): Linphone quay về
         * StreamsRunning với hướng cũ, nên không được coi là thành công.
         */
        Action onStreamsRunning(long nowMs, boolean ok) {
            if (stage == Stage.IDLE || stage == Stage.ONESTEP) return Action.NONE;
            if (!ok) return onFailure(nowMs);
            if (stage == Stage.RECV_ONLY) {
                stage = Stage.SEND_BACK;
                tries = 0;
                stageAt = nowMs;
                return Action.APPLY_AND_SEND;
            }
            stage = Stage.IDLE;
            result = restoring ? origin : target;
            return Action.DONE;
        }

        /** Lỗi re-INVITE, lỗi cuộc gọi hoặc quá hạn. */
        Action onFailure(long nowMs) {
            if (stage == Stage.IDLE) return Action.NONE;
            // Cách một bước bị lỗi/từ chối: thử lại theo giới hạn, không đặt là cách vô dụng.
            if (stage == Stage.ONESTEP) return onOneStepRejected(nowMs);
            tries++;
            stageAt = nowMs;
            if (tries < MAX_TRIES) {
                return stage == Stage.RECV_ONLY ? Action.SEND_RECV_ONLY : Action.APPLY_AND_SEND;
            }
            if (stage == Stage.RECV_ONLY) {
                stage = Stage.IDLE;
                result = origin;
                return Action.GIVE_UP;
            }
            if (!restoring) {
                restoring = true;
                tries = 0;
                return Action.APPLY_AND_SEND;
            }
            stage = Stage.IDLE;
            result = origin;
            return Action.GIVE_UP;
        }

        /** Cách một bước không tính quá hạn ở đây: bên gọi kiểm chứng sau {@link #ONE_STEP_CHECK_MS}. */
        boolean timedOut(long nowMs) {
            if (stage == Stage.IDLE || stage == Stage.ONESTEP) return false;
            long limit = stage == Stage.SEND_BACK ? SEND_BACK_TIMEOUT_MS : TIMEOUT_MS;
            return nowMs - stageAt >= limit;
        }

        /** Thời điểm bắt đầu bước hiện tại (dùng để kiểm chứng cách một bước). */
        long stageStartedAt() {
            return stageAt;
        }

        /** Hủy giữa chừng (giữ máy, kết thúc): trở về trạng thái nghỉ, mức giữ là mức gốc. */
        void cancel() {
            stage = Stage.IDLE;
            result = origin;
        }
    }
}
