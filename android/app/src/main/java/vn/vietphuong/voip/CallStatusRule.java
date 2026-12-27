package vn.vietphuong.voip;

/**
 * Quy tắc chữ trạng thái khi đăng ký SIP đổi giữa cuộc gọi (vòng 14). Lớp thuần, không phụ thuộc Android.
 *
 * <p>Đo máy thật: giữ máy, đổi sang 4G lúc 09:07:44; SDK báo Failed thoáng qua rồi Ok sau 1 giây, nhưng dòng
 * "Đăng ký SIP thất bại" nằm lại hơn 30 giây. Nguyên nhân: nhánh Failed luôn ghi chữ, còn nhánh Ok trả về sớm khi đang
 * đàm thoại nên không khôi phục trạng thái. Đăng ký lỗi giữa cuộc gọi không phải lỗi của cuộc gọi, nên không ghi chữ đó.
 */
final class CallStatusRule {
    private CallStatusRule() {
    }

    /** Chữ báo đăng ký SIP lỗi (trước khi đàm thoại). */
    static final String REG_FAILED = "Đăng ký SIP thất bại. Kiểm tra mạng và mật khẩu.";

    /** Có ghi chữ đăng ký lỗi không: trước khi đàm thoại thì có, giữa cuộc gọi thì không. */
    static boolean regFailedShowsText(boolean talking) {
        return !talking;
    }

    /** Chữ đang hiện có phải là chữ đăng ký lỗi không, để biết cần khôi phục khi đăng ký lại thành công. */
    static boolean isRegFailedText(String status) {
        return REG_FAILED.equals(status);
    }

    /** Trạng thái đàm thoại cần khôi phục: đầu bên kia giữ, mình giữ, hoặc đang đàm thoại. */
    static String talkStatus(boolean held, boolean remoteHeld) {
        if (remoteHeld) return "Đầu bên kia đang giữ máy";
        if (held) return "Đang giữ máy";
        return "Đang đàm thoại";
    }
}
