package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CallStatusRuleTest {

    /** Trước khi đàm thoại: vẫn báo lỗi đăng ký như cũ. */
    @Test
    public void truocKhiDamThoaiVanBaoLoi() {
        assertTrue(CallStatusRule.regFailedShowsText(false));
    }

    /** Giữa cuộc gọi (đổi mạng): không ghi chữ đăng ký lỗi, đúng với đo 09:07:44. */
    @Test
    public void giuaCuocGoiKhongGhiChuDangKyLoi() {
        assertFalse(CallStatusRule.regFailedShowsText(true));
    }

    /** Ok sau lỗi: chữ đăng ký lỗi được nhận biết để khôi phục đúng trạng thái đàm thoại. */
    @Test
    public void nhanBietChuDangKyLoi() {
        assertTrue(CallStatusRule.isRegFailedText(CallStatusRule.REG_FAILED));
        assertFalse(CallStatusRule.isRegFailedText("Đang giữ máy"));
        assertFalse(CallStatusRule.isRegFailedText(null));
    }

    /** Khôi phục đúng trạng thái giữ máy/đàm thoại/đầu bên kia giữ. */
    @Test
    public void khoiPhucDungTrangThaiDamThoai() {
        assertEquals("Đang đàm thoại", CallStatusRule.talkStatus(false, false));
        assertEquals("Đang giữ máy", CallStatusRule.talkStatus(true, false));
        assertEquals("Đầu bên kia đang giữ máy", CallStatusRule.talkStatus(false, true));
    }
}
