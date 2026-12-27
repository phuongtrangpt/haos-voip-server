package vn.vietphuong.voip;

/**
 * Giám sát cuộc gọi sau đổi mạng, thuần Java (không phụ thuộc Android, dễ kiểm thử).
 *
 * <p>Nguyên tắc (bản thử 3-4, đo máy thật): trạng thái SIP bị kẹt ở Updating KHÔNG đồng nghĩa với mất cuộc gọi. Máy
 * Samsung đo được: kẹt 21 giây mà gói tiếng vẫn tới (4139 -> 4741 gói trong 12 giây), Xiaomi vẫn nhận hình. Đặt lại lớp
 * SIP không gỡ được Updating (đo). Vì vậy:
 * <ul>
 *   <li>Kẹt Updating/SIP: chỉ ghi nhận thời gian kẹt để log. Không tự kết thúc, không đặt lại lớp SIP.</li>
 *   <li>Mất tiếng: KHÔNG còn nhánh báo/kết thúc theo 8 giây/20 giây ở đây. Việc đó thuộc {@link NetOutage} (mốc
 *       đã chốt, đo theo tốc độ gói). Lớp này chỉ giữ mốc "tiếng gần nhất" để cổng {@link #mayEndForNetwork} không
 *       cắt cuộc gọi đang có tiếng khi NetRecovery quá hạn.</li>
 * </ul>
 */
final class CallWatch {

    /** Sau đổi mạng, nếu SDK chưa tự đăng ký lại trong khoảng này thì ứng dụng mới tự đăng ký lại (dự phòng). */
    static final long SDK_REG_GRACE_MS = 4_000;

    /** Cửa sổ coi là "tiếng còn tới": gói tiếng đo được trong khoảng này thì không được kết thúc vì mạng. */
    static final long AUDIO_GATE_MS = 6_000;

    private final NetOutage.AudioRate rate = new NetOutage.AudioRate();
    private long stuckSince = -1;
    private long lastGrowAt = -1;

    /**
     * Có được kết thúc cuộc gọi vì mạng không. Không, nếu gói tiếng vẫn đo được trong {@link #AUDIO_GATE_MS} gần đây.
     * Đo máy thật (bản thử 4-5): NET_RECOVER_GIVEUP và LINK_WATCH đã cắt cuộc gọi đang có tiếng và hình. Cổng này KHÔNG
     * áp dụng cho việc NetOutage quyết định kết thúc (mất mạng hẳn), để không làm trễ mốc 15 giây.
     *
     * @param lastAudioGrowAt mốc gói tiếng đo được gần nhất (-1 nếu chưa có)
     */
    static boolean mayEndForNetwork(long now, long lastAudioGrowAt) {
        return !(lastAudioGrowAt >= 0 && now - lastAudioGrowAt < AUDIO_GATE_MS);
    }

    /** Mốc gói tiếng đo được gần nhất theo tốc độ gói (-1 nếu chưa có). */
    long lastAudioGrowAt() {
        return lastGrowAt;
    }

    /**
     * Ghi nhận trạng thái luồng/SIP chỉ để log.
     *
     * @param settled true khi trạng thái hợp lệ (StreamsRunning, Paused, PausedByRemote, hoặc đang giữ máy)
     */
    void onState(long now, boolean settled) {
        if (settled) {
            stuckSince = -1;
        } else if (stuckSince < 0) {
            stuckSince = now;
        }
    }

    /** Thời gian đã kẹt Updating/SIP (ms), -1 nếu không kẹt. Dùng cho log. */
    long stuckMs(long now) {
        return stuckSince < 0 ? -1 : now - stuckSince;
    }

    /**
     * Cập nhật tốc độ gói RTP nhận của luồng tiếng.
     *
     * @param packets bộ đếm hiện tại, -1 nếu SDK chưa cho số liệu
     * @param counted false khi không nên đếm (đang giữ máy, tạm dừng): lúc đó cửa sổ đo được đặt lại
     */
    /** Mạng đổi (mất hoặc có lại): đặt lại cửa sổ đo để gói nhận trước mốc không bị tính là tiếng mới (vòng 12). */
    void onNetChange() {
        rate.reset();
    }

    void onAudio(long now, long packets, boolean counted) {
        if (!counted) {
            rate.reset();
            return;
        }
        if (rate.onSample(now, packets)) lastGrowAt = now;
    }

    /**
     * Có cần ứng dụng tự đăng ký lại sau đổi mạng không. Chỉ khi SDK chưa làm gì trong khoảng từ lúc đổi mạng: không có
     * REGISTER Progress và không có Ok nào sau mốc đổi mạng. Đo máy thật (bản thử 4): đăng ký do ứng dụng gọi lúc đổi
     * mạng xong, SDK đăng ký thêm ngay sau đó, rồi re-INVITE treo; nên ứng dụng chỉ dự phòng.
     *
     * @param switchAt mốc đổi mạng
     * @param sdkProgressAt lần cuối có REGISTER Progress (-1 nếu chưa)
     * @param sdkOkAt lần cuối có đăng ký Ok (-1 nếu chưa)
     */
    static boolean fallbackRefreshNeeded(long switchAt, long sdkProgressAt, long sdkOkAt) {
        return sdkProgressAt < switchAt && sdkOkAt < switchAt;
    }
}
