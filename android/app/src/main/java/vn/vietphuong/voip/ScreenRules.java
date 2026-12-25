package vn.vietphuong.voip;

/**
 * Quy tắc cho màn hình cuộc gọi, tách khỏi Android để kiểm thử đơn vị.
 *
 * Bối cảnh: đôi khi có nhiều AnswerActivity cùng tồn tại (một bản đã dừng còn sót từ cuộc gọi trước). Bản sót
 * không được đóng phiên, không được tắt camera của phiên đang chạy, và không được gỡ cửa sổ hình của phiên mới.
 * Chỉ bản "sở hữu" (bản đang gắn với phiên hiện tại) mới được làm các việc đó.
 */
final class ScreenRules {
    private ScreenRules() {
    }

    /**
     * Có đóng phiên khi màn hình bị hủy không. Chỉ khi: màn hình đang kết thúc hẳn, nó là bản sở hữu phiên, và phiên
     * không còn hoạt động (không đổ chuông, không đàm thoại, không đang kết thúc, chưa hoàn tất).
     */
    static boolean closeSessionOnDestroy(boolean finishing, boolean owner, boolean live, boolean ending,
                                         boolean completed) {
        return finishing && owner && !live && !ending && !completed;
    }

    /**
     * Có tắt camera khi màn hình dừng. Chỉ bản sở hữu phiên mới được tắt, và không tắt khi chỉ xoay màn hình hoặc
     * đang ở PiP.
     */
    static boolean cameraOffOnStop(boolean owner, boolean cameraOn, boolean changingConfig, boolean inPip) {
        return owner && cameraOn && !changingConfig && !inPip;
    }
}
