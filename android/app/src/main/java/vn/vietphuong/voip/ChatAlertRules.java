package vn.vietphuong.voip;

/**
 * Quy tắc quyết định có yêu cầu bật sáng màn hình khi có tin chat tới hay không, tách khỏi Android để kiểm thử.
 *
 * Chỉ gọi khi tin đã được lưu mới (tin trùng và tin điều khiển được ChatInbox.receive lọc trước đó).
 * Chỉ yêu cầu bật sáng khi màn hình đang tắt và không bị chặn bởi: thông báo hoặc kênh tin bị tắt, Không làm phiền,
 * đang có cuộc gọi, appop TURN_SCREEN_ON bị chặn (MODE_IGNORED hoặc MODE_ERRORED), hoặc vừa yêu cầu trong 10 giây
 * (toàn ứng dụng). Quyết định chỉ là yêu cầu: hệ thống vẫn có thể bỏ cờ, nên ChatInbox đọc lại màn hình sau đó.
 */
final class ChatAlertRules {
    /** Giữ khóa bật sáng khoảng này rồi nhả; sau đó màn hình tắt theo thời gian chờ của máy. */
    static final long WAKE_MS = 5_000;
    /** Tin dồn dập chỉ yêu cầu bật sáng tối đa một lần trong khoảng này. */
    static final long WAKE_GAP_MS = 10_000;

    /** Giá trị trùng với AppOpsManager.MODE_*; -1 là không đọc được (coi như chưa rõ, vẫn thử bật). */
    static final int APPOP_ALLOWED = 0;
    static final int APPOP_IGNORED = 1;
    static final int APPOP_ERRORED = 2;
    static final int APPOP_DEFAULT = 3;
    static final int APPOP_UNKNOWN = -1;

    /** Giá trị trùng với NotificationManager.INTERRUPTION_FILTER_*. */
    static final int FILTER_UNKNOWN = 0;
    static final int FILTER_ALL = 1;

    /** Kết quả khi nên yêu cầu bật sáng. */
    static final String WAKE = "bat_sang";
    static final String REASON_SCREEN_ON = "man_hinh_dang_sang";
    static final String REASON_NOTIFICATIONS_OFF = "thong_bao_tat";
    static final String REASON_CHANNEL_OFF = "kenh_tat";
    static final String REASON_DND = "khong_lam_phien";
    static final String REASON_IN_CALL = "dang_goi";
    static final String REASON_APPOP_BLOCKED = "appop_bi_chan";
    static final String REASON_RECENT = "da_bat_gan_day";

    private ChatAlertRules() {
    }

    /** Không làm phiền đang bật: bộ lọc khác "tất cả" và khác "không xác định". Không xác định thì không coi là bật. */
    static boolean doNotDisturb(int filter) {
        return filter != FILTER_UNKNOWN && filter != FILTER_ALL;
    }

    /** Appop bị chặn rõ ràng. Mặc định, đã cho phép, hoặc không đọc được thì vẫn thử, để hệ thống quyết định. */
    static boolean appopBlocked(int mode) {
        return mode == APPOP_IGNORED || mode == APPOP_ERRORED;
    }

    /**
     * Trả về WAKE nếu nên yêu cầu bật sáng, hoặc lý do không yêu cầu (dùng trong log CHAT_ALERT).
     *
     * @param interactive   màn hình đang bật (khi đó không cần bật sáng)
     * @param notifications thông báo của ứng dụng đang bật
     * @param channelOff    kênh tin đã bị người dùng tắt hẳn (IMPORTANCE_NONE)
     * @param doNotDisturb  Không làm phiền đang bật (đã qua doNotDisturb())
     * @param inCall        đang có cuộc gọi
     * @param appopMode     mã appop TURN_SCREEN_ON (APPOP_*)
     * @param now           thời điểm hiện tại (elapsedRealtime)
     * @param lastWakeAt    lần yêu cầu bật sáng gần nhất, hoặc Long.MIN_VALUE nếu chưa có
     */
    static String decide(boolean interactive, boolean notifications, boolean channelOff, boolean doNotDisturb,
                         boolean inCall, int appopMode, long now, long lastWakeAt) {
        if (interactive) return REASON_SCREEN_ON;
        if (!notifications) return REASON_NOTIFICATIONS_OFF;
        if (channelOff) return REASON_CHANNEL_OFF;
        if (doNotDisturb) return REASON_DND;
        if (inCall) return REASON_IN_CALL;
        if (appopBlocked(appopMode)) return REASON_APPOP_BLOCKED;
        if (lastWakeAt != Long.MIN_VALUE && now >= lastWakeAt && now - lastWakeAt < WAKE_GAP_MS) return REASON_RECENT;
        return WAKE;
    }
}
