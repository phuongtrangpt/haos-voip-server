package vn.vietphuong.voip;

/**
 * Quy tắc giữ/nhả khóa CPU và Wi-Fi khi có cuộc gọi, tách khỏi Android để kiểm thử đơn vị.
 *
 * CPU: giữ từ lúc có cuộc gọi (kể cả đổ chuông) và cả khi Core cũ còn chờ tổng đài xác nhận BYE/CANCEL; nhả khi không
 * còn gì. Wi-Fi (chế độ độ trễ thấp): chỉ giữ khi đang đàm thoại và chưa kết thúc.
 */
final class CallLockRules {
    /** Thời hạn an toàn của khóa CPU: nếu tiến trình không gia hạn được thì khóa tự nhả sau khoảng này. */
    static final long CPU_TIMEOUT_MS = 30L * 60_000;
    /** Gia hạn khóa CPU định kỳ khi còn cuộc gọi, trước khi hết thời hạn. */
    static final long CPU_RENEW_MS = 10L * 60_000;

    private CallLockRules() {
    }

    /** Giữ CPU khi có phiên gọi hoặc còn Core chờ tổng đài xác nhận. */
    static boolean cpuWanted(boolean hasSession, int retiringCount) {
        return hasSession || retiringCount > 0;
    }

    /** Giữ Wi-Fi độ trễ thấp chỉ khi đang đàm thoại và cuộc gọi chưa kết thúc. */
    static boolean wifiWanted(boolean talking, boolean ending) {
        return talking && !ending;
    }
}
