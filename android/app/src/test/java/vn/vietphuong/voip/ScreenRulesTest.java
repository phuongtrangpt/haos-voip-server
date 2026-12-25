package vn.vietphuong.voip;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ScreenRulesTest {
    // ----- Đóng phiên khi màn hình bị hủy -----

    @Test
    public void banSoHuuKetThucThiDongPhienKhiPhienKhongConHoatDong() {
        assertTrue(ScreenRules.closeSessionOnDestroy(true, true, false, false, false));
    }

    @Test
    public void banSotKhongDongPhienDangChay() {
        // Bản đã dừng còn sót (không sở hữu) bị hủy không được đóng phiên mới đang đổ chuông hoặc đàm thoại.
        assertFalse(ScreenRules.closeSessionOnDestroy(true, false, true, false, false));
        assertFalse(ScreenRules.closeSessionOnDestroy(true, false, false, false, false));
    }

    @Test
    public void khongDongKhiPhienConHoatDongHoacDangKetThuc() {
        assertFalse(ScreenRules.closeSessionOnDestroy(true, true, true, false, false));
        assertFalse(ScreenRules.closeSessionOnDestroy(true, true, false, true, false));
        assertFalse(ScreenRules.closeSessionOnDestroy(true, true, false, false, true));
    }

    @Test
    public void khongDongKhiChiLaXoayHoacHuyTamThoi() {
        // Hệ thống hủy để tạo lại (không phải người dùng thoát): không đóng phiên.
        assertFalse(ScreenRules.closeSessionOnDestroy(false, true, false, false, false));
    }

    // ----- Tắt camera khi màn hình dừng -----

    @Test
    public void banSoHuuRaNenThiTatCamera() {
        assertTrue(ScreenRules.cameraOffOnStop(true, true, false, false));
    }

    @Test
    public void banSotKhongTatCameraCuaPhienMoi() {
        assertFalse(ScreenRules.cameraOffOnStop(false, true, false, false));
    }

    @Test
    public void xoayManHinhVaPipKhongTatCamera() {
        assertFalse(ScreenRules.cameraOffOnStop(true, true, true, false));
        assertFalse(ScreenRules.cameraOffOnStop(true, true, false, true));
    }

    @Test
    public void khongCoCameraThiKhongCanTat() {
        assertFalse(ScreenRules.cameraOffOnStop(true, false, false, false));
    }
}
