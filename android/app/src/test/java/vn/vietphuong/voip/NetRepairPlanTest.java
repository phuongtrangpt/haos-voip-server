package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Phát lại chuỗi đổi 4G của bản thử 5 (log v5-sam.txt, 01:26): NET_SWITCH 10,346 s, Ok 16,058 s. */
public class NetRepairPlanTest {

    @Test
    public void guiDungMotLanSauOkVaMangLang() {
        NetRepairPlan p = new NetRepairPlan();
        p.onSwitch(10_346);
        // Trước Ok (SDK đăng ký lại chậm): không gửi, dù đang StreamsRunning.
        assertFalse(p.due(12_550, -1, true, false));
        // Ok lúc 16,058 nhưng mạng chưa lắng 500 ms.
        assertFalse(p.due(16_300, 16_058, true, false));
        // Lắng đủ: gửi đúng một lần.
        assertTrue(p.due(16_600, 16_058, true, false));
        p.recordResult(16_600, -1);
        assertEquals(1, p.attempts());
        // rc khác 0: chờ 2 giây rồi thử lại, không dồn dập.
        assertFalse(p.due(17_000, 16_058, true, false));
        assertTrue(p.due(18_700, 16_058, true, false));
        p.recordResult(18_700, 0);
        // Đã gửi được, chưa về StreamsRunning: chưa xong.
        assertFalse(p.done(19_000, false));
        assertTrue(p.done(19_100, true));
        assertFalse(p.pending());
    }

    @Test
    public void okCuaLanDoiMangTruocKhongDuocTinh() {
        NetRepairPlan p = new NetRepairPlan();
        p.onSwitch(16_000);
        assertFalse(p.due(16_600, 9_000, true, false));
    }

    @Test
    public void khongGuiKhiBanHoacKhongStreaming() {
        NetRepairPlan p = new NetRepairPlan();
        p.onSwitch(0);
        assertFalse(p.due(5_000, 1_000, false, false));
        assertFalse(p.due(5_000, 1_000, true, true));
    }

    @Test
    public void toiDaBonLanRoiDung() {
        NetRepairPlan p = new NetRepairPlan();
        p.onSwitch(0);
        long t = 1_000;
        for (int i = 0; i < NetRepairPlan.MAX_ATTEMPTS; i++) {
            assertTrue(p.due(t, 500, true, false));
            p.recordResult(t, -1);
            t += NetRepairPlan.RETRY_GAP_MS;
        }
        assertFalse(p.due(t + 10_000, 500, true, false));
    }

    @Test
    public void quaHanThiBoKeHoach() {
        NetRepairPlan p = new NetRepairPlan();
        p.onSwitch(10_346);
        assertFalse(p.done(10_346 + NetRepairPlan.GIVE_UP_MS - 1, false));
        assertTrue(p.done(10_346 + NetRepairPlan.GIVE_UP_MS, false));
    }

    @Test
    public void chonPhuongAnTheoTenGoiVaCongTac() {
        assertTrue(NetRepairPlan.useAppRepair("vn.vietphuong.voip.thu", false));
        assertFalse(NetRepairPlan.useAppRepair("vn.vietphuong.voip.thu", true));
        assertTrue(NetRepairPlan.useAppRepair("vn.vietphuong.voip", false));
        assertTrue(NetRepairPlan.useAppRepair("vn.vietphuong.voip", true));
        assertFalse(NetRepairPlan.useAppRepair("vn.vietphuong.voip.thu", true));
    }
}
