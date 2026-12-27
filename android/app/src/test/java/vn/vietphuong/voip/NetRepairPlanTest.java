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
        assertEquals(0, p.attempts());
        // rc khác 0 trong 5 giây đầu sau Ok: chờ 500 ms rồi thử lại (vòng 19), không dồn dập.
        assertFalse(p.due(16_900, 16_058, true, false));
        assertTrue(p.due(17_100, 16_058, true, false));
        p.recordResult(17_100, -1);
        p.recordResult(17_100, 0);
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

    /** Tiến thời gian tới khi due, tối đa 300 bước 100 ms; quá thì dừng để test báo lỗi thay vì treo. */
    private static long dueSau(NetRepairPlan p, long t, long okAt) {
        for (int k = 0; k < 300 && !p.due(t, okAt, true, false); k++) t += 100;
        assertTrue(p.due(t, okAt, true, false));
        return t;
    }

    /** Vòng 19: chỉ lần GỬI ĐƯỢC (rc=0) mới tính vào MAX_ATTEMPTS; lần bị từ chối không làm hết lượt sớm. */
    @Test
    public void toiDaBonLanGuiDuocThiDung() {
        NetRepairPlan p = new NetRepairPlan();
        p.onSwitch(0);
        long t = 1_000;
        // Mười lần bị từ chối liên tiếp không làm hết lượt.
        for (int i = 0; i < 10; i++) {
            t = dueSau(p, t, 500);
            p.recordResult(t, -1);
        }
        assertEquals(0, p.attempts());
        for (int i = 0; i < NetRepairPlan.MAX_ATTEMPTS; i++) {
            t = dueSau(p, t, 500);
            p.recordResult(t, 0);
        }
        assertFalse(p.due(t + 10_000, 500, true, false));
    }

    /** Vòng 19: bị từ chối mãi thì thôi sau 35 giây kể từ REGISTERED, không chờ tới Giveup. */
    @Test
    public void tuChoiMaiThiThoiSauBaMuoiLamGiay() {
        NetRepairPlan p = new NetRepairPlan();
        p.onSwitch(0);
        long okAt = 1_000;
        for (long t = 1_500; t <= 36_000; t += 100) {
            if (p.due(t, okAt, true, false)) p.recordResult(t, -1);
        }
        assertFalse(p.due(36_000, okAt, true, false));
        assertFalse(p.holdsDialog(36_000, okAt, false));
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
