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

    /** Riêng tư: bên kia thêm video mà mình chưa bấm bật thì không bao giờ gửi hình. */
    @Test
    public void khiChuaBamBatCameraKhongBaoGioGuiHinh() {
        VideoPlan.Mode mode = VideoPlan.mode(false, true);
        assertTrue(mode != VideoPlan.Mode.SEND_ONLY && mode != VideoPlan.Mode.SEND_RECV);
    }

    @Test
    public void gioiHanVgaVaBitrate() {
        assertEquals(640, VideoPlan.WIDTH);
        assertEquals(480, VideoPlan.HEIGHT);
        assertTrue(VideoPlan.FPS >= 15 && VideoPlan.FPS <= 20);
        assertTrue(VideoPlan.BITRATE_KBPS >= 512 && VideoPlan.BITRATE_KBPS <= 800);
    }
}
