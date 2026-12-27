package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Phát lại chuỗi đổi mạng lần ba của 101 (vòng 18, 408 lúc 13:46:42,75) trên cổng bên kia (PeerGate, tin cap) và
 * trên hộp thoại (NetRepairPlan, DialogGate).
 *
 * <p>Mốc tương đối (ms, lưới 500 ms, E = lúc bên kia đứt): tiếng về ở 4600; 101 đăng ký lại rồi sửa hộp thoại; re-INVITE
 * tới bên này ở 7500, cuộc gọi về StreamsRunning ở 8000. Tin cap của cổng chỉ đi sau re-INVITE đó và 500 ms.
 *
 * <p>Lỗi đo được trên máy: tin cap của 102 đi lúc tiếng về (khoảng 6,1 s), trước khi re-INVITE tới; hộp thoại của 101
 * nhận yêu cầu VFU và cap trước repair đầu tiên, repair đầu bị DIALOG_PENDING và thử lại sau 2 s.
 */
public class NetChainReplayTest {

    /** Số đếm gói nhận: 0 cho tới lúc tiếng về, sau đó 50 gói/giây. */
    private static long packetsAt(long t, long audioBackAt) {
        return t < audioBackAt ? 0 : (t - audioBackAt) / 20;
    }

    /**
     * Phía giữ cổng (102): cập nhật mỗi 500 ms; xếp một tin cap lúc 1 giây (đang đứt) và đo thời điểm nó được thả.
     *
     * @param reinviteAt mốc re-INVITE của bên kia tới (-1 nếu không có)
     * @param streamAt   mốc cuộc gọi về StreamsRunning (-1 nếu không có)
     */
    private static long capReleasedAt(long audioBackAt, long reinviteAt, long streamAt, long until) {
        PeerGate g = new PeerGate();
        boolean queued = false;
        long released = -1;
        for (long t = 0; t <= until; t += 500) {
            if (reinviteAt >= 0 && t == reinviteAt) g.onPeerReinvite(t);
            if (streamAt >= 0 && t >= streamAt) g.onStreaming(t, true);
            g.update(t, packetsAt(t, audioBackAt));
            if (!queued && t == 1_000) {
                assertTrue("cap phải bị hoãn lúc đứt", g.defer("cap", () -> { }, t));
                queued = true;
            }
            if (queued && released < 0 && !g.drain(t).isEmpty()) {
                released = t;
            }
        }
        return released;
    }

    /**
     * Chuỗi 101 đúng mốc: tiếng về 4600, re-INVITE 7500, StreamsRunning 8000. Cap phải chờ tới 8500 (8000 + 500 ms).
     * Hiện tại cap đi ngay khi hết đứt (khoảng 6500), trước re-INVITE, nên test này đỏ.
     */
    @Test
    public void capKhongDiKhiTiengVeChuaCoReInvite() {
        long released = capReleasedAt(4_600, 7_500, 8_000, 20_000);
        assertTrue("cap thả lúc " + released, released >= 8_500 && released <= 9_000);
    }

    /** Bên kia đứt 5 giây rồi về cùng mạng, không có re-INVITE: cap chờ 8 giây kể từ lúc tiếng ổn định (END 7000). */
    @Test
    public void khongReInviteThiCapChoTamGiayKeTuTiengOnDinh() {
        long released = capReleasedAt(5_000, -1, -1, 30_000);
        assertTrue("cap thả lúc " + released, released >= 15_000 && released <= 15_500);
    }

    /** Re-INVITE tới khi tiếng còn đứt, về StreamsRunning trước khi ổn định: thả đúng lúc ổn định (END 7000). */
    @Test
    public void reInviteTruocKhiTiengOnDinhThiThaLucOnDinh() {
        long released = capReleasedAt(5_000, 2_000, 2_500, 20_000);
        assertTrue("cap thả lúc " + released, released >= 7_000 && released <= 7_500);
    }

    /**
     * Hai lần đổi mạng cách nhau 3 giây (bên này): cổng hộp thoại đóng từ lần đổi thứ hai, không mở theo Ok của lần một.
     * Mở khi repair của lần hai đã về StreamsRunning.
     */
    @Test
    public void haiLanDoiMangCachBaGiayKhongMoCongGiuaChung() {
        NetRepairPlan plan = new NetRepairPlan();
        DialogGate gate = new DialogGate();
        plan.onSwitch(0);
        gate.onNetChange(0);
        gate.onRegistered(1_000);
        plan.onSwitch(3_000);
        gate.onNetChange(3_000);
        gate.onRegistered(4_000);
        gate.setRepairFirst(plan.holdsDialog(4_000, 4_000, false));
        assertFalse("cổng mở ngay sau Ok lần hai khi chưa sửa", gate.open());
        assertTrue(plan.due(4_500, 4_000, true, false));
        plan.recordResult(4_500, 0);
        gate.setRepairFirst(plan.holdsDialog(4_600, 4_000, false));
        assertFalse("đã gửi nhưng chưa StreamsRunning thì cổng vẫn đóng", gate.open());
        assertTrue(plan.done(4_700, true));
        gate.setRepairFirst(plan.holdsDialog(4_700, 4_000, true));
        assertTrue("cổng phải mở sau khi sửa xong", gate.open());
    }

    /** Re-INVITE sửa bị từ chối 3 lần (DIALOG_PENDING): thử lại sau 500 ms, lần thứ tư được gửi. */
    @Test
    public void tuChoiBaLanThiThuLaiSauNamTramMilliGiay() {
        NetRepairPlan plan = new NetRepairPlan();
        plan.onSwitch(0);
        long okAt = 1_000;
        long t = okAt + NetRepairPlan.QUIET_MS;
        int refused = 0;
        long lastRefused = -1;
        while (refused < 3 && t < 10_000) {
            if (plan.due(t, okAt, true, false)) {
                plan.recordResult(t, -1);
                refused++;
                lastRefused = t;
            }
            t += 100;
        }
        assertEquals(3, refused);
        assertFalse(plan.due(lastRefused + 400, okAt, true, false));
        assertTrue("thử lại đúng 500 ms sau lần từ chối gần nhất",
                plan.due(lastRefused + 500, okAt, true, false));
    }

    /**
     * Hàng hộp thoại (cap, VFU, đổi mức, camera) không được thả khi repair đầu bị từ chối: cổng vẫn đóng cho tới khi
     * repair về StreamsRunning.
     */
    @Test
    public void suaHopThoaiLaYeuCauDauTien() {
        NetRepairPlan plan = new NetRepairPlan();
        DialogGate gate = new DialogGate();
        gate.onNetChange(0);
        plan.onSwitch(0);
        gate.onRegistered(1_000);
        gate.setRepairFirst(plan.holdsDialog(1_000, 1_000, false));
        assertFalse(gate.open());
        assertTrue(plan.due(1_500, 1_000, true, false));
        plan.recordResult(1_500, -1);
        gate.setRepairFirst(plan.holdsDialog(1_600, 1_000, false));
        assertFalse("bị từ chối thì cổng vẫn đóng", gate.open());
    }

    /** Vòng 20: cửa sửa trước chỉ giữ 5 giây sau REGISTERED mới; việc thử lại repair không dựa vào cửa này. */
    @Test
    public void cuaSuaGiuNamGiayRoiMoCong() {
        NetRepairPlan plan = new NetRepairPlan();
        plan.onSwitch(0);
        assertTrue(plan.holdsDialog(1_000, 500, false, false));
        assertTrue(plan.holdsDialog(4_999, 500, false, false));
        assertFalse(plan.holdsDialog(5_500, 500, false, false));
    }

    /** Không có kế hoạch sửa (không đổi mạng): cổng không giữ gì cả, cuộc gọi bình thường. */
    @Test
    public void khongDoiMangThiKhongGiuGi() {
        NetRepairPlan plan = new NetRepairPlan();
        assertFalse(plan.holdsDialog(1_000, 500, false));
    }
    /** Từ chối tại chỗ 6 giây liền rồi chấp nhận: repair vẫn được gửi (vòng 19). */
    @Test
    public void tuChoiSauGiayVanGuiDuocRepair() {
        NetRepairPlan plan = new NetRepairPlan();
        plan.onSwitch(0);
        long okAt = 1_000;
        long sentAt = -1;
        for (long t = 1_500; t <= 12_000 && sentAt < 0; t += 100) {
            if (!plan.due(t, okAt, true, false)) continue;
            if (t < 8_000) {
                plan.recordResult(t, -1);
            } else {
                plan.recordResult(t, 0);
                sentAt = t;
            }
        }
        assertTrue("chưa gửi được repair", sentAt >= 0);
        assertEquals(1, plan.attempts());
        assertTrue(plan.done(sentAt + 200, true));
    }

    /** Hạ mức yêu cầu giữa onLost và Ok: repair vẫn là yêu cầu đầu tiên, việc hạ mức chạy sau khi repair về StreamsRunning. */
    @Test
    public void hạMucGiuaMatMangVaOkKhongChenTruocRepair() {
        NetRepairPlan plan = new NetRepairPlan();
        DialogGate gate = new DialogGate();
        java.util.List<String> events = new java.util.ArrayList<>();
        gate.onNetChange(0);
        plan.onSwitch(0);
        // Yêu cầu hạ mức lúc 500 ms, khi chưa có Ok: cổng đóng, việc được xếp hàng; việc này không được tính là bận.
        assertFalse(gate.open());
        assertTrue(gate.defer("level", () -> events.add("level")));
        assertFalse(NetRepairPlan.busy(false, true, true, true));
        gate.onRegistered(1_000);
        gate.setRepairFirst(plan.holdsDialog(1_000, 1_000, false));
        assertTrue(plan.due(1_500, 1_000, true, NetRepairPlan.busy(false, true, true, true)));
        plan.recordResult(1_500, 0);
        events.add("repair");
        gate.setRepairFirst(plan.holdsDialog(1_600, 1_000, false));
        assertFalse(gate.open());
        assertTrue(plan.done(1_700, true));
        gate.setRepairFirst(plan.holdsDialog(1_700, 1_000, true));
        for (Runnable r : gate.drain()) r.run();
        assertEquals(java.util.List.of("repair", "level"), events);
    }

    /** Hạ mức yêu cầu 3 giây sau Ok khi repair đang bị từ chối: cổng vẫn đóng, việc hạ mức không chen trước repair. */
    @Test
    public void hạMucBaGiayRoiKhiRepairBiTuChoiKhongChenTruoc() {
        NetRepairPlan plan = new NetRepairPlan();
        DialogGate gate = new DialogGate();
        java.util.List<String> events = new java.util.ArrayList<>();
        gate.onNetChange(0);
        plan.onSwitch(0);
        gate.onRegistered(1_000);
        gate.setRepairFirst(plan.holdsDialog(1_000, 1_000, false));
        for (long t = 1_500; t < 4_500; t += 500) {
            if (plan.due(t, 1_000, true, false)) plan.recordResult(t, -1);
            gate.setRepairFirst(plan.holdsDialog(t, 1_000, false));
        }
        // Lúc 4000 ms (3 giây sau Ok): yêu cầu hạ mức đến, cổng phải đóng nên việc được xếp hàng.
        gate.setRepairFirst(plan.holdsDialog(4_000, 1_000, false));
        assertFalse(gate.open());
        assertTrue(gate.defer("level", () -> events.add("level")));
        if (plan.due(4_500, 1_000, true, false)) {
            plan.recordResult(4_500, 0);
            events.add("repair");
        }
        gate.setRepairFirst(plan.holdsDialog(4_700, 1_000, true));
        for (Runnable r : gate.drain()) r.run();
        assertEquals(java.util.List.of("repair", "level"), events);
    }

    /** Cờ bận của repair: việc đổi mức đang hoãn trong cổng không làm repair bận; việc đang chạy thì có. */
    @Test
    public void mucDangHoanKhongLamRepairBan() {
        assertFalse(NetRepairPlan.busy(false, true, true, true));
        assertTrue(NetRepairPlan.busy(true, false, false, false));
        assertTrue(NetRepairPlan.busy(false, true, false, false));
        assertTrue(NetRepairPlan.busy(false, false, true, false));
    }

    /** Vòng 20: đang Paused lúc đổi mạng, rồi Ok: cổng không đóng, bấm Tiếp tục chạy ngay. */
    @Test
    public void pausedLucOkBamTiepTucChayNgay() {
        NetRepairPlan plan = new NetRepairPlan();
        DialogGate gate = new DialogGate();
        gate.onNetChange(0);
        plan.onSwitch(0);
        gate.onRegistered(1_000);
        gate.setRepairFirst(plan.holdsDialog(1_000, 1_000, false, true));
        assertTrue(gate.open());
        assertFalse("bấm Tiếp tục phải chạy ngay, không xếp hàng", gate.deferUser("hold", () -> { }));
    }

    /** Vòng 20: bấm Tiếp tục trước Ok thì chạy ngay khi có Ok, kể cả khi repair còn giữ cổng sửa trước. */
    @Test
    public void bamTiepTucTruocOkChayNgayKhiCoOk() {
        NetRepairPlan plan = new NetRepairPlan();
        DialogGate gate = new DialogGate();
        java.util.List<String> ev = new java.util.ArrayList<>();
        gate.onNetChange(0);
        plan.onSwitch(0);
        assertTrue(gate.deferUser("hold", () -> ev.add("hold")));
        gate.onRegistered(1_000);
        gate.setRepairFirst(plan.holdsDialog(1_000, 1_000, false, false));
        for (Runnable r : gate.drainUser()) r.run();
        assertEquals(java.util.List.of("hold"), ev);
    }

    /** Vòng 20: PausedByRemote lúc đổi mạng: sau Ok cổng không bị giữ. */
    @Test
    public void pausedByRemoteKhongGiuCuaSauOk() {
        NetRepairPlan plan = new NetRepairPlan();
        DialogGate gate = new DialogGate();
        gate.onNetChange(0);
        plan.onSwitch(0);
        gate.onRegistered(1_000);
        gate.setRepairFirst(plan.holdsDialog(1_000, 1_000, false, true));
        assertTrue(gate.open());
    }

    /** Vòng 20: repair bị từ chối mãi: cổng mở ở 5 giây, nhưng repair vẫn được thử tới gần 35 giây. */
    @Test
    public void repairBiTuChoiMaiCongMoNamGiayVanThuTiepTo35() {
        NetRepairPlan plan = new NetRepairPlan();
        DialogGate gate = new DialogGate();
        gate.onNetChange(0);
        plan.onSwitch(0);
        gate.onRegistered(1_000);
        int refusals = 0;
        long lastAt = -1;
        for (long t = 1_500; t <= 36_000; t += 100) {
            gate.setRepairFirst(plan.holdsDialog(t, 1_000, false, false));
            if (t == 6_000) assertTrue("cổng phải mở sau 5 giây kể từ Ok", gate.open());
            if (plan.due(t, 1_000, true, false)) {
                plan.recordResult(t, -1);
                refusals++;
                lastAt = t;
            }
        }
        assertTrue("repair phải được thử nhiều lần", refusals >= 10);
        assertTrue("lần thử cuối phải tới gần 35 giây", lastAt >= 30_000);
    }

    /** Vòng 20: bấm bật camera khi cổng đóng (chờ Ok) thì được áp dụng sau khi mở, không mất thao tác. */
    @Test
    public void bamCameraKhiCongDongDuocApDungSauKhiMo() {
        NetRepairPlan plan = new NetRepairPlan();
        DialogGate gate = new DialogGate();
        java.util.List<String> ev = new java.util.ArrayList<>();
        gate.onNetChange(0);
        plan.onSwitch(0);
        assertTrue(gate.deferUser("camera", () -> ev.add("camera")));
        gate.onRegistered(1_000);
        gate.setRepairFirst(plan.holdsDialog(1_000, 1_000, false, false));
        for (Runnable r : gate.drainUser()) r.run();
        assertEquals(java.util.List.of("camera"), ev);
    }
}
