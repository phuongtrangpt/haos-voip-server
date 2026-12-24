package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VideoPlanTest {
    @Test
    public void khongAiGuiHinhThiHaVeThoai() {
        assertEquals(VideoPlan.Mode.AUDIO_ONLY, VideoPlan.mode(false, false));
        assertFalse(VideoPlan.hasVideo(VideoPlan.mode(false, false)));
    }

    @Test
    public void chiMinhGuiThiSendOnly() {
        assertEquals(VideoPlan.Mode.SEND_ONLY, VideoPlan.mode(true, false));
    }

    @Test
    public void chiBenKiaGuiThiRecvOnly() {
        assertEquals(VideoPlan.Mode.RECV_ONLY, VideoPlan.mode(false, true));
    }

    @Test
    public void caHaiBenGuiThiSendRecv() {
        assertEquals(VideoPlan.Mode.SEND_RECV, VideoPlan.mode(true, true));
        assertTrue(VideoPlan.hasVideo(VideoPlan.mode(true, true)));
    }

    @Test
    public void gioiHanVgaVaBitrate() {
        assertEquals(640, VideoPlan.WIDTH);
        assertEquals(480, VideoPlan.HEIGHT);
        assertTrue(VideoPlan.FPS >= 15 && VideoPlan.FPS <= 20);
        // Chỉ H.264: hai máy cùng một codec, không phụ thuộc thứ tự của tổng đài.
        assertEquals(1, VideoPlan.CODEC_ORDER.length);
        assertEquals("h264", VideoPlan.CODEC_ORDER[0]);
    }

    // ----- Kịch bản người dùng: nút "Bật camera" chỉ phản ánh ý muốn của mình -----

    /** Bên kia bật hình: nút của mình vẫn là "Bật camera" vì mình chưa bấm. */
    @Test
    public void benKiaBatHinhNutCuaMinhVanTatCamera() {
        boolean want = false;
        boolean negotiated = true;
        boolean localSends = false;
        assertFalse(VideoPlan.sending(want, negotiated, localSends));
        VideoPlan.Mode desired = VideoPlan.mode(want, true);
        assertEquals(VideoPlan.Mode.RECV_ONLY, desired);
        // Trả lời re-INVITE của bên kia: chỉ nhận, không gửi hình của mình.
        assertFalse(VideoPlan.mode(want, true) == VideoPlan.Mode.SEND_ONLY
                || VideoPlan.mode(want, true) == VideoPlan.Mode.SEND_RECV);
    }

    /** Tự bật: muốn gửi, luồng đã có và hướng hiện tại có gửi. */
    @Test
    public void tuBatCameraDangGuiHinh() {
        assertTrue(VideoPlan.sending(true, true, true));
        assertEquals(VideoPlan.Mode.SEND_RECV, VideoPlan.mode(true, true));
    }

    /** Tự tắt trong khi vẫn nhận: hạ sang RecvOnly, không còn gửi, không hạ về thoại vì bên kia vẫn gửi. */
    @Test
    public void tuTatCameraVanNhan() {
        VideoPlan.Mode current = VideoPlan.current(true, true, true);
        VideoPlan.Mode desired = VideoPlan.mode(false, true);
        assertEquals(VideoPlan.Mode.SEND_RECV, current);
        assertEquals(VideoPlan.Mode.RECV_ONLY, desired);
        assertTrue(VideoPlan.needsUpdate(desired, current));
        assertFalse(VideoPlan.sending(false, true, false));
    }

    /** Bên kia tắt hình, mình cũng không gửi: hạ hẳn về thoại. */
    @Test
    public void benKiaTatHinhVaMinhKhongGuiThiVeThoai() {
        VideoPlan.Mode desired = VideoPlan.mode(false, false);
        assertEquals(VideoPlan.Mode.AUDIO_ONLY, desired);
        assertEquals(VideoPlan.Mode.AUDIO_ONLY, VideoPlan.current(false, false, false));
        assertFalse(VideoPlan.needsUpdate(desired, VideoPlan.current(false, false, false)));
    }

    /** Đổi mạng khi chỉ nhận: không được tự gửi hình, hướng phải là RecvOnly. */
    @Test
    public void doiMangKhiChiNhanKhongGuiHinh() {
        VideoPlan.Mode desired = VideoPlan.mode(false, true);
        assertEquals(VideoPlan.Mode.RECV_ONLY, desired);
        assertFalse(VideoPlan.sending(false, true, false));
    }

    /** Yêu cầu bật thất bại (bên nhận không đàm phán được video): không còn gửi hình. */
    @Test
    public void yeuCauBatThatBaiKhongConGuiHinh() {
        assertFalse(VideoPlan.sending(true, false, false));
        assertEquals(VideoPlan.Mode.AUDIO_ONLY, VideoPlan.current(false, true, false));
    }

    /** Bấm lặp lại cùng một trạng thái không tạo re-INVITE mới. */
    @Test
    public void bamLapLaiKhongTaoReInvite() {
        VideoPlan.Mode current = VideoPlan.current(true, true, false);
        assertFalse(VideoPlan.needsUpdate(VideoPlan.mode(true, false), current));
    }

    /** Luồng đã đàm phán nhưng hướng hiện tại không chiều nào: coi như thoại. */
    @Test
    public void huongInactiveCoiNhuThoai() {
        assertEquals(VideoPlan.Mode.AUDIO_ONLY, VideoPlan.current(true, false, false));
    }
}
