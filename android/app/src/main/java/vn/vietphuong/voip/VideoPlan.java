package vn.vietphuong.voip;

/**
 * Quy tắc hướng hình của cuộc gọi, tách khỏi Linphone để kiểm thử đơn vị.
 *
 * Mọi thay đổi hướng video đều đi qua {@link #mode(boolean, boolean)} trong CallSession, nên nếu tổng đài
 * cần đổi cách khai báo (ví dụ luôn sendrecv kèm tắt camera cục bộ) chỉ sửa ở đây.
 */
final class VideoPlan {
    /** Giới hạn gửi: VGA, 15 khung hình/giây, khoảng 512–800 kbps. */
    static final int WIDTH = 640;
    static final int HEIGHT = 480;
    static final int FPS = 15;
    /**
     * Thứ tự codec: VP8 trước, H.264 sau. PHẢI khớp thứ tự allow= của tổng đài (voip_server/run.py): tổng đài
     * trả lời từng chân theo thứ tự của nó, không chuyển mã; lệch thứ tự thì hai máy khởi tạo codec khác nhau.
     */
    static final String[] CODEC_ORDER = {"vp8", "h264"};

    /** Hướng hình: thoại thuần, gửi và nhận, chỉ gửi, chỉ nhận. */
    enum Mode { AUDIO_ONLY, SEND_RECV, SEND_ONLY, RECV_ONLY }

    private VideoPlan() {
    }

    /**
     * @param sending mình bật camera và muốn gửi hình
     * @param receiving bên kia đang gửi hình
     * Khi không bên nào gửi hình thì hạ hẳn về thoại; camera tắt thì mình chỉ nhận, không bao giờ tự gửi.
     */
    static Mode mode(boolean sending, boolean receiving) {
        if (sending && receiving) return Mode.SEND_RECV;
        if (sending) return Mode.SEND_ONLY;
        if (receiving) return Mode.RECV_ONLY;
        return Mode.AUDIO_ONLY;
    }

    static boolean hasVideo(Mode mode) {
        return mode != Mode.AUDIO_ONLY;
    }

    /**
     * Hướng hiện tại của luồng video đang chạy. Chỉ tính là video khi đã đàm phán và có ít nhất một chiều.
     * @param localSends hướng cục bộ hiện tại có gửi (SendRecv hoặc SendOnly)
     * @param localReceives hướng cục bộ hiện tại có nhận (SendRecv hoặc RecvOnly)
     */
    static Mode current(boolean negotiated, boolean localSends, boolean localReceives) {
        if (!negotiated || (!localSends && !localReceives)) return Mode.AUDIO_ONLY;
        return mode(localSends, localReceives);
    }

    /**
     * Mình đang gửi hình thật. Nguồn sự thật là ý muốn của người dùng (want); luồng và hướng hiện tại chỉ
     * xác nhận là hình đang đi. Camera hệ thống không được tính thay cho ý muốn này.
     */
    static boolean sending(boolean want, boolean negotiated, boolean localSends) {
        return want && negotiated && localSends;
    }

    /** Chỉ gửi re-INVITE khi hướng mong muốn khác hướng đang chạy; bấm lặp lại không tạo thêm re-INVITE. */
    static boolean needsUpdate(Mode desired, Mode current) {
        return desired != current;
    }
}
