package vn.vietphuong.voip;

/**
 * Ảnh chụp bất biến phần video của SDP bên kia, đọc MỘT lần từ getRemoteParams().
 *
 * Lý do tồn tại: Linphone (MediaSession::getRemoteParams) giải phóng đối tượng CallParams trả về ở lần gọi trước
 * mỗi khi gọi lại. Giữ CallParams qua lệnh gọi khác rồi đọc lại sẽ đọc vùng nhớ đã giải phóng (SIGSEGV trên Redmi).
 * Mọi nơi trong ứng dụng chỉ dùng ảnh chụp này, không giữ CallParams của bên kia.
 *
 * Không phụ thuộc Android và SDK nên kiểm thử được bằng JVM.
 */
final class RemoteVideo {
    /** Chưa có SDP của bên kia. */
    static final RemoteVideo NONE = new RemoteVideo(false, false, "");

    /** Có SDP của bên kia. */
    final boolean present;
    /** SDP bên kia có m=video đang bật. */
    final boolean videoEnabled;
    /** Hướng video của bên kia, tên MediaDirection (ví dụ "SendRecv"), rỗng nếu không có. */
    final String direction;

    private RemoteVideo(boolean present, boolean videoEnabled, String direction) {
        this.present = present;
        this.videoEnabled = videoEnabled;
        this.direction = direction;
    }

    /** Tạo ảnh chụp từ các giá trị đã đọc. Hướng null được coi là rỗng. */
    static RemoteVideo of(boolean present, boolean videoEnabled, String direction) {
        if (!present) return NONE;
        return new RemoteVideo(true, videoEnabled, direction == null ? "" : direction);
    }

    /** Bên kia có đề nghị video trong offer (m=video đang bật). */
    boolean offersVideo() {
        return present && videoEnabled;
    }

    /** Bên kia đang gửi hình cho mình: hướng sendrecv hoặc sendonly, và có m=video. */
    boolean sends() {
        if (!offersVideo()) return false;
        return "SendRecv".equals(direction) || "SendOnly".equals(direction);
    }
}
