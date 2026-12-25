package vn.vietphuong.voip;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CallLockRulesTest {
    @Test
    public void giuCpuTuLucCoCuocGoiDenDenKhiNhaChoBye() {
        // Đổ chuông (chưa trả lời) đã giữ CPU.
        assertTrue(CallLockRules.cpuWanted(true, 0));
        // Phiên đã đóng nhưng Core cũ còn chờ tổng đài xác nhận: vẫn giữ.
        assertTrue(CallLockRules.cpuWanted(false, 1));
    }

    @Test
    public void khongGiuCpuKhiKhongCoGiGi() {
        assertFalse(CallLockRules.cpuWanted(false, 0));
    }

    @Test
    public void wifiChiGiuKhiDangDamThoaiChuaKetThuc() {
        assertTrue(CallLockRules.wifiWanted(true, false));
        assertFalse(CallLockRules.wifiWanted(false, false));
        assertFalse(CallLockRules.wifiWanted(true, true));
    }

    @Test
    public void thoiHanAnToanLonHonKhoangGiaHan() {
        assertTrue(CallLockRules.CPU_TIMEOUT_MS > CallLockRules.CPU_RENEW_MS);
    }
}
