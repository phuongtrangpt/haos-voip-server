package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ChatAlertRulesTest {
    private static final long NONE = Long.MIN_VALUE;

    /** Màn hình tắt, mọi điều kiện cho phép, appop đã cho phép: nên yêu cầu bật sáng. */
    private static String ok(long now, long last) {
        return ChatAlertRules.decide(false, true, false, false, false, ChatAlertRules.APPOP_ALLOWED, now, last);
    }

    @Test
    public void manHinhTatThiYeuCauBatSang() {
        assertEquals(ChatAlertRules.WAKE, ok(100_000, NONE));
    }

    @Test
    public void manHinhDangSangThiKhongYeuCau() {
        assertEquals(ChatAlertRules.REASON_SCREEN_ON, ChatAlertRules.decide(true, true, false, false, false,
                ChatAlertRules.APPOP_ALLOWED, 100_000, NONE));
    }

    @Test
    public void thongBaoHoacKenhTatThiKhongYeuCau() {
        assertEquals(ChatAlertRules.REASON_NOTIFICATIONS_OFF, ChatAlertRules.decide(false, false, false, false, false,
                ChatAlertRules.APPOP_ALLOWED, 100_000, NONE));
        assertEquals(ChatAlertRules.REASON_CHANNEL_OFF, ChatAlertRules.decide(false, true, true, false, false,
                ChatAlertRules.APPOP_ALLOWED, 100_000, NONE));
    }

    @Test
    public void khongLamPhienHoacDangGoiThiKhongYeuCau() {
        assertEquals(ChatAlertRules.REASON_DND, ChatAlertRules.decide(false, true, false, true, false,
                ChatAlertRules.APPOP_ALLOWED, 100_000, NONE));
        assertEquals(ChatAlertRules.REASON_IN_CALL, ChatAlertRules.decide(false, true, false, false, true,
                ChatAlertRules.APPOP_ALLOWED, 100_000, NONE));
    }

    @Test
    public void appopBiChanThiKhongYeuCau() {
        assertEquals(ChatAlertRules.REASON_APPOP_BLOCKED, ChatAlertRules.decide(false, true, false, false, false,
                ChatAlertRules.APPOP_IGNORED, 100_000, NONE));
        assertEquals(ChatAlertRules.REASON_APPOP_BLOCKED, ChatAlertRules.decide(false, true, false, false, false,
                ChatAlertRules.APPOP_ERRORED, 100_000, NONE));
    }

    @Test
    public void appopAllowedDefaultVaKhongRoThiVanThu() {
        assertEquals(ChatAlertRules.WAKE, ChatAlertRules.decide(false, true, false, false, false,
                ChatAlertRules.APPOP_ALLOWED, 100_000, NONE));
        assertEquals(ChatAlertRules.WAKE, ChatAlertRules.decide(false, true, false, false, false,
                ChatAlertRules.APPOP_DEFAULT, 100_000, NONE));
        assertEquals(ChatAlertRules.WAKE, ChatAlertRules.decide(false, true, false, false, false,
                ChatAlertRules.APPOP_UNKNOWN, 100_000, NONE));
        assertFalse(ChatAlertRules.appopBlocked(ChatAlertRules.APPOP_DEFAULT));
        assertTrue(ChatAlertRules.appopBlocked(ChatAlertRules.APPOP_IGNORED));
        assertTrue(ChatAlertRules.appopBlocked(ChatAlertRules.APPOP_ERRORED));
    }

    @Test
    public void tinDonDapChiYeuCauMotLanMoiMuoiGiay() {
        // Vừa yêu cầu cách 9,9 giây: chưa yêu cầu lại.
        assertEquals(ChatAlertRules.REASON_RECENT, ok(109_900, 100_000));
        // Đúng 10 giây: được yêu cầu lại.
        assertEquals(ChatAlertRules.WAKE, ok(110_000, 100_000));
    }

    @Test
    public void dongHoLuiThiKhongChanSai() {
        // Thời điểm nhỏ hơn lần trước (không nên xảy ra): không coi là "vừa yêu cầu".
        assertEquals(ChatAlertRules.WAKE, ok(50_000, 100_000));
    }

    @Test
    public void khongLamPhienKhiKhongXacDinh() {
        assertFalse(ChatAlertRules.doNotDisturb(ChatAlertRules.FILTER_UNKNOWN));
        assertFalse(ChatAlertRules.doNotDisturb(ChatAlertRules.FILTER_ALL));
        // Ưu tiên, chỉ báo thức, tắt hẳn: đều là Không làm phiền.
        assertTrue(ChatAlertRules.doNotDisturb(2));
        assertTrue(ChatAlertRules.doNotDisturb(3));
        assertTrue(ChatAlertRules.doNotDisturb(4));
    }

    @Test
    public void thoiGianLa5Giay() {
        assertEquals(5_000L, ChatAlertRules.WAKE_MS);
        assertEquals(10_000L, ChatAlertRules.WAKE_GAP_MS);
    }
}
