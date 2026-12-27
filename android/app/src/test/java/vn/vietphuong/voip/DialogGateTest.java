package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * Phát lại chuỗi đo được (01:47:42): đổi sang 4G, REGISTER Progress, cap bị hoãn, Ok, rồi gửi lại đúng một lần.
 */
public class DialogGateTest {

    @Test
    public void chuoi0147KhongGuiTrongHopThoaiTruocOk() {
        DialogGate g = new DialogGate();
        List<String> sent = new ArrayList<>();
        g.onNetChange(42_400);
        assertFalse(g.open());
        // 42,896 REGISTER Progress: chưa Ok, cổng vẫn đóng.
        // 43,338 cap_send: phải bị hoãn, không được gửi qua hộp thoại cũ.
        assertTrue(g.defer("cap", () -> sent.add("cap")));
        assertTrue(sent.isEmpty());
        assertTrue(g.drain().isEmpty());
        // Ok sau mốc đổi mạng: cổng mở, việc hoãn được lấy ra đúng một lần.
        g.onRegistered(45_000);
        assertTrue(g.open());
        List<Runnable> out = g.drain();
        assertEquals(1, out.size());
        for (Runnable r : out) r.run();
        assertEquals(1, sent.size());
        assertTrue(g.drain().isEmpty());
    }

    @Test
    public void mocDaCuKhongMoCong() {
        DialogGate g = new DialogGate();
        g.onRegistered(1_000);
        g.onNetChange(2_000);
        // Ok cũ (trước mốc đổi mạng) không mở cổng.
        assertFalse(g.open());
        g.onRegistered(2_000);
        assertTrue(g.open());
    }

    @Test
    public void chuaTungDoiMangThiMo() {
        DialogGate g = new DialogGate();
        assertTrue(g.open());
        assertFalse(g.defer("cap", () -> { }));
    }

    @Test
    public void doiMangHaiLanLienTiep() {
        DialogGate g = new DialogGate();
        g.onNetChange(10_000);
        g.onRegistered(12_000);
        assertTrue(g.open());
        g.onNetChange(20_000);
        assertFalse(g.open());
        g.defer("cap", () -> { });
        g.onRegistered(23_000);
        assertTrue(g.open());
        assertEquals(1, g.drain().size());
    }

    @Test
    public void matHanRoiCoLai() {
        DialogGate g = new DialogGate();
        g.onNetChange(5_000);
        // Mất mạng hẳn: không có Ok nào, cổng đóng; việc xếp hàng không được gửi.
        g.defer("vfu", () -> { });
        g.onNetChange(40_000);
        assertFalse(g.open());
        assertTrue(g.drain().isEmpty());
        g.onRegistered(41_000);
        assertEquals(1, g.drain().size());
    }

    @Test
    public void cungKhoaGiuBanMoiNhat() {
        DialogGate g = new DialogGate();
        g.onNetChange(1_000);
        List<String> sent = new ArrayList<>();
        g.defer("cap", () -> sent.add("cap-cu"));
        g.defer("cap", () -> sent.add("cap-moi"));
        g.defer("dtmf#1", () -> sent.add("1"));
        g.onRegistered(2_000);
        List<Runnable> out = g.drain();
        assertEquals(2, out.size());
        for (Runnable r : out) r.run();
        assertEquals("cap-moi", sent.get(0));
        assertEquals("1", sent.get(1));
    }

    @Test
    public void nhanDienLoiIOVaKhoiPhucTrangThai() {
        assertTrue(DialogGate.isIoErrorMessage("IO error"));
        assertTrue(DialogGate.isIoErrorMessage(
                "Call error on state [StreamsRunning], restoring previous state [Updating]"));
        assertFalse(DialogGate.isIoErrorMessage("Updating call"));
        assertFalse(DialogGate.isIoErrorMessage(null));
    }

    /** Trạng thái Updating giả (lỗi IO): không gửi trước Ok mới, gửi sau Ok và lắng, rồi kết thúc kế hoạch. */
    @Test
    public void updatingGiaChiGoSauOkMoi() {
        DialogGate g = new DialogGate();
        NetRepairPlan p = new NetRepairPlan();
        g.onNetChange(42_400);
        p.onSwitch(42_400);
        // Chưa có Ok: dù máy đã báo streaming (Updating giả coi như rảnh), không gửi.
        assertFalse(p.due(43_000, -1, true, false));
        assertFalse(p.due(45_000, -1, true, false));
        g.onRegistered(45_000);
        // Ok rồi nhưng chưa lắng đủ 500 ms.
        assertFalse(p.due(45_200, 45_000, true, false));
        assertTrue(g.open());
        assertTrue(p.due(45_600, 45_000, true, false));
        p.recordResult(45_600, 0);
        assertTrue(p.done(45_700, true));
    }
}
