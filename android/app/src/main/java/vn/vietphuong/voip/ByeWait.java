package vn.vietphuong.voip;

/**
 * Quyết định khi chờ tổng đài xác nhận BYE/CANCEL/603 của cuộc gọi do máy này kết thúc.
 *
 * Tách khỏi Linphone để kiểm thử đơn vị. Lưu ý từ mã liblinphone 5.4.100: State.End đặt ngay khi gửi BYE
 * ở máy này, nên End KHÔNG phải xác nhận. Chỉ Released (sau khi giao dịch SIP kết thúc) mới có ý nghĩa.
 */
final class ByeWait {
    /** Sự kiện trạng thái cuộc gọi mà CallSession quan sát được trong lúc chờ. */
    enum Event { ENDED, RELEASED, ERROR }

    /**
     * Kết quả: tiếp tục chờ; CONFIRMED (có 200 OK cho BYE); RELEASED (kết thúc bình thường nhưng không có mã
     * phản hồi, không lỗi I/O: không phải lỗi, log BYE_RELEASED); UNCONFIRMED (408/503/IOError/Error/hết giờ).
     */
    enum Step { WAIT, CONFIRMED, RELEASED, UNCONFIRMED }

    /** Mã SIP của phản hồi thành công cho BYE. */
    static final int SIP_OK = 200;
    /** 408: hết giờ giao dịch; 503: lỗi I/O. Cả hai đều không xác nhận được BYE. */
    static final int SIP_REQUEST_TIMEOUT = 408;
    static final int SIP_UNAVAILABLE = 503;

    private ByeWait() {
    }

    /**
     * @param event sự kiện vừa đến
     * @param protocolCode mã SIP trong ErrorInfo của cuộc gọi, 0 nếu không có
     * @param ioError ErrorInfo có lý do IOError
     */
    static Step onEvent(Event event, int protocolCode, boolean ioError) {
        switch (event) {
            case ENDED: return Step.WAIT;
            case ERROR: return Step.UNCONFIRMED;
            default: return onReleased(protocolCode, ioError);
        }
    }

    /** Cuộc gọi đã Released trước khi bắt đầu chờ: kết thúc ngay theo cùng quy tắc. */
    static Step onAlreadyReleased(int protocolCode, boolean ioError) {
        return onReleased(protocolCode, ioError);
    }

    /** Hết thời gian chờ tối đa: không xác nhận được. */
    static Step onTimeout() {
        return Step.UNCONFIRMED;
    }

    /**
     * Released: lỗi I/O hoặc 408/503 là không xác nhận; 200 là xác nhận; không có mã lỗi nào khác là
     * kết thúc bình thường (sip=0 thường gặp khi cuộc gọi kết thúc sạch).
     */
    private static Step onReleased(int protocolCode, boolean ioError) {
        if (ioError || protocolCode == SIP_REQUEST_TIMEOUT || protocolCode == SIP_UNAVAILABLE) return Step.UNCONFIRMED;
        if (protocolCode == SIP_OK) return Step.CONFIRMED;
        return Step.RELEASED;
    }
}
