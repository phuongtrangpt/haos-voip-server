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

    /** Kết quả: tiếp tục chờ, đã xác nhận, hoặc không xác nhận (kết thúc và ghi log UNCONFIRMED). */
    enum Step { WAIT, CONFIRMED, UNCONFIRMED }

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

    /** Released chỉ là xác nhận khi mã là 200 và không có lỗi I/O; mọi trường hợp khác coi là không xác nhận. */
    private static Step onReleased(int protocolCode, boolean ioError) {
        if (ioError || protocolCode == SIP_REQUEST_TIMEOUT || protocolCode == SIP_UNAVAILABLE) return Step.UNCONFIRMED;
        return protocolCode == SIP_OK ? Step.CONFIRMED : Step.UNCONFIRMED;
    }
}
