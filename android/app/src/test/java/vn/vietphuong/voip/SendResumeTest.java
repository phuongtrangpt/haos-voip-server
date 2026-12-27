package vn.vietphuong.voip;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * LỖI 4 (vòng 15): 101 sang 4G 09:28:11, repair đã mã hóa RecvOnly lúc đang tắt hình; resume lúc 09:28:19 chỉ bật camera,
 * hình không gửi tới 09:28:43. Phải xin re-INVITE về SendRecv khi hết tự tắt, và chỉ khi thật sự đang chỉ nhận.
 */
public class SendResumeTest {

    /** Đúng tình huống 09:28:19: muốn có hình, đã đàm phán, hướng chỉ nhận, hết tự tắt: phải gửi lại. */
    @Test
    public void hetTuTatThiXinGuiLaiKhiDangChiNhan() {
        assertTrue(VideoRecovery.sendResumeNeeded(true, true, false, false));
    }

    /** Đang gửi rồi thì không cần re-INVITE. */
    @Test
    public void dangGuiRoiThiKhongXinLai() {
        assertFalse(VideoRecovery.sendResumeNeeded(true, true, true, false));
    }

    /** Vẫn đang tự tắt (4G hoặc relief): chưa được gửi. */
    @Test
    public void conTuTatThiChuaGui() {
        assertFalse(VideoRecovery.sendResumeNeeded(true, true, false, true));
    }

    /** Người dùng đã tắt camera hoặc chưa đàm phán video: không đổi gì. */
    @Test
    public void nguoiDungTatCameraHoacChuaCoVideoThiBoQua() {
        assertFalse(VideoRecovery.sendResumeNeeded(false, true, false, false));
        assertFalse(VideoRecovery.sendResumeNeeded(true, false, false, false));
    }
}
