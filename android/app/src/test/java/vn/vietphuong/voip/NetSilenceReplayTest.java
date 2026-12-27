package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Phát lại đúng số liệu 102 ngày 09:30 (vòng 15): bên kia đã đứt, máy còn mạng, gói tiếng chỉ là keepalive
 * (khoảng 0,5 gói/giây, 6257 -> 6273 trong 41 giây), và luồng bị đổi re-INVITE (Updating) nhiều lần.
 *
 * <p>Lỗi cũ: mỗi lần đổi re-INVITE, nhánh "không nối" đặt lại đồng hồ im lặng và xóa chữ (NET_SILENCE_CLEAR sinceMs=0
 * lúc 09:30:27.011 và 09:30:47.872, đúng lúc RECV_ONLY). Mốc 25 giây không bao giờ tới; máy chỉ thoát nhờ tổng đài.
 */
public class NetSilenceReplayTest {

    private static final long T0 = 100_000;
    private static final long SPEECH_AT = T0 + 10_000;
    private static final long PACKETS0 = 6_257;

    /** Re-INVITE đổi mức: luồng không ở StreamsRunning trong các khoảng này (tương đối từ T0). */
    private static boolean updating(long x) {
        return (x >= 5_000 && x < 5_400) || (x >= 20_000 && x < 20_500) || (x >= 40_000 && x < 41_000);
    }

    /** Kết quả một lần phát lại: mốc đầu tiên của từng bước, -1 nếu không xảy ra. */
    private static final class Run {
        long shownAt = -1;
        long clearedAt = -1;
        long endAt = -1;
    }

    /** Lưới 500 ms, đến {@code until} (tương đối từ T0), dừng khi đã END. */
    private static Run run(NetOutage o, long until, boolean keepalive, boolean talkingFrom10s, boolean forceUpdatesOff,
                           long holdFrom, long holdTo, long remoteHoldFrom, long remoteHoldTo) {
        Run r = new Run();
        o.onTalkStart(T0);
        long pk = PACKETS0;
        for (long x = 500; x <= until; x += 500) {
            long t = T0 + x;
            if (keepalive && x % 2_000 == 0) pk += 1;
            if (talkingFrom10s && t >= SPEECH_AT) pk += 25;
            boolean connected = forceUpdatesOff || !updating(x);
            boolean remoteHold = x >= remoteHoldFrom && x < remoteHoldTo;
            boolean held = x >= holdFrom && x < holdTo;
            o.onSample(t, pk);
            NetOutage.Step s = o.next(t, connected && !remoteHold, held);
            if (s == NetOutage.Step.SHOW_SILENCE && r.shownAt < 0) r.shownAt = x;
            if (s == NetOutage.Step.CLEAR && r.clearedAt < 0) r.clearedAt = x;
            if (s == NetOutage.Step.END) {
                r.endAt = x;
                break;
            }
        }
        return r;
    }

    private static Run keepaliveRun(long until) {
        return run(new NetOutage(), until, true, false, false, -1, -1, -1, -1);
    }

    /** Đúng chuỗi 09:30: keepalive, đổi re-INVITE ba lần. Phải hiện chữ ở 5 giây, KHÔNG xóa, và kết thúc ở 25 giây có luồng. */
    @Test
    public void keepaliveVaDoiReInviteKhongXoaChuVaKetThucSauHaiMuoiLamGiay() {
        Run r = keepaliveRun(40_000);
        // Khoảng Updating 5000–5400 đóng băng đồng hồ im lặng, nên mốc đầu tiên đếm đủ 5 giây là 5500.
        assertTrue("shownAt=" + r.shownAt, r.shownAt >= 5_000 && r.shownAt <= 5_500);
        assertEquals(-1L, r.clearedAt);
        // 25 giây luồng chạy bình thường; các khoảng Updating không được tính. Thoát ở khoảng 26 giây.
        assertTrue("endAt=" + r.endAt, r.endAt >= 25_000 && r.endAt <= 27_000);
    }

    /** Các khoảng đổi re-INVITE không đặt lại đồng hồ: mốc kết thúc không phụ thuộc số lần đổi (lệch nhịp 0-500 ms). */
    @Test
    public void mocKetThucKhongPhuThuocPhaLechNhipLayMau() {
        for (long phase = 0; phase < 500; phase += 100) {
            NetOutage o = new NetOutage();
            o.onTalkStart(T0 + phase);
            long pk = PACKETS0;
            long endAt = -1;
            for (long x = 500 + phase; x <= 40_000; x += 500) {
                long t = T0 + x;
                if (x % 2_000 < 500) pk += 1;
                boolean connected = !updating(x);
                o.onSample(t, pk);
                if (o.next(t, connected, false) == NetOutage.Step.END) {
                    endAt = x;
                    break;
                }
            }
            assertTrue("phase=" + phase + " endAt=" + endAt, endAt >= 25_000 && endAt <= 27_500);
        }
    }

    /** Tiếng thật trở lại (speech 50 gói/giây từ 10 giây): xóa chữ trong khoảng 1 đến 2,5 giây, không kết thúc. */
    @Test
    public void tiengThatTroLaiThiXoaChuTrongHaiGiay() {
        Run r = run(new NetOutage(), 30_000, true, true, false, -1, -1, -1, -1);
        assertTrue("shownAt=" + r.shownAt, r.shownAt >= 5_000 && r.shownAt <= 5_500);
        long gap = r.clearedAt - 10_000;
        assertTrue("clearedAt=" + r.clearedAt, gap >= 1_000 && gap <= 2_500);
        assertEquals(-1L, r.endAt);
    }

    /** Một cụm gói dồn (2 gói một lần, không lặp) không đủ để xóa chữ: cần hai cửa sổ liền nhau. */
    @Test
    public void motCumGoiDonKhongXoaChu() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T0);
        long pk = PACKETS0;
        Run r = new Run();
        for (long x = 500; x <= 20_000; x += 500) {
            long t = T0 + x;
            if (x % 2_000 == 0) pk += 1;
            if (x == 10_000) pk += 2;
            o.onSample(t, pk);
            NetOutage.Step s = o.next(t, true, false);
            if (s == NetOutage.Step.SHOW_SILENCE && r.shownAt < 0) r.shownAt = x;
            if (s == NetOutage.Step.CLEAR && r.clearedAt < 0) r.clearedAt = x;
        }
        assertTrue("shownAt=" + r.shownAt, r.shownAt >= 5_000 && r.shownAt <= 5_500);
        assertEquals(-1L, r.clearedAt);
    }

    /** Máy này đang giữ máy: không đo, đồng hồ về 0, xóa chữ ngay (giữ mốc cũ của hành vi trước). */
    @Test
    public void dangGiuMayThiXoaChuVaKhongKetThuc() {
        // Vòng 17: chữ hiện ở 5 giây (trước khi giữ máy ở 7 giây), giữ máy thì xóa chữ ở 7 giây.
        Run r = run(new NetOutage(), 70_000, true, false, false, 7_000, 65_000, -1, -1);
        assertTrue("shownAt=" + r.shownAt, r.shownAt >= 5_000 && r.shownAt <= 5_500);
        assertEquals(7_000L, r.clearedAt);
        assertEquals(-1L, r.endAt);
    }

    /** Bên kia giữ máy (không đổi re-INVITE của máy này): đồng hồ đứng yên, không hiện chữ, không kết thúc. */
    @Test
    public void benKiaGiuMayKhongCatNham() {
        Run r = run(new NetOutage(), 60_000, false, false, true, -1, -1, 1_000, 61_000);
        assertEquals(-1L, r.shownAt);
        assertEquals(-1L, r.endAt);
    }

    /** Cuộc gọi một chiều, bên kia không gửi gì (không cả keepalive): vẫn kết thúc ở 25 giây như trước. */
    @Test
    public void mocImLangVanKetThucKhiKhongCoGoiNao() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T0);
        long endAt = -1;
        for (long x = 500; x <= 40_000; x += 500) {
            long t = T0 + x;
            o.onSample(t, PACKETS0);
            if (o.next(t, true, false) == NetOutage.Step.END) {
                endAt = x;
                break;
            }
        }
        assertTrue("endAt=" + endAt, endAt >= 25_000 && endAt <= 25_500);
    }

    /** Khi đang im lặng thì cổng đổi mức phải đóng: NetOutage và PeerGate cùng báo đứt (CallSession dựa vào đó). */
    @Test
    public void dangImLangThiCongDoiMucDong() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T0);
        PeerGate pg = new PeerGate();
        long pk = PACKETS0;
        boolean sawShown = false;
        for (long x = 500; x <= 12_000; x += 500) {
            long t = T0 + x;
            if (x % 2_000 == 0) pk += 1;
            o.onSample(t, pk);
            o.next(t, true, false);
            pg.update(t, pk);
            if (o.silenceShown() && pg.quiet()) sawShown = true;
        }
        assertTrue(sawShown);
    }

    /** PeerGate: cụm gói dồn lẻ không được coi là bên kia đã có tiếng liên tục, nên không thả việc hoãn. */
    @Test
    public void peerGateKhongThaVoiCumGoiDonLe() {
        PeerGate pg = new PeerGate();
        long pk = PACKETS0;
        int ends = 0;
        for (long x = 500; x <= 30_000; x += 500) {
            long t = T0 + x;
            if (x % 2_000 == 0) pk += 2;
            if (pg.update(t, pk) == PeerGate.Event.END) ends++;
        }
        assertEquals(0, ends);
        assertTrue(pg.quiet());
    }
}
