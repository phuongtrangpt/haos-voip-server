package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.Test;

/**
 * Phát lại gói tới của bên kia (vòng 16), với nhịp lấy mẫu trễ ngẫu nhiên và mất gói.
 *
 * <p>Lập luận cần kiểm: Opus DTX gửi 1 gói mỗi 400 ms (2,5 gói/giây) khi im lặng. Nhịp Handler thực tế là 500–560 ms,
 * đôi khi trễ 1–2 giây, nên khoảng giữa hai mẫu không bao giờ đúng 1000 ms. Cửa sổ 1 giây có 2 hoặc 3 gói, và điều kiện cũ
 * {@code delta*1000 >= 2*dt} đòi 3 gói khi dt hơi quá 1000 ms; hai cửa sổ liền nhau gần như không cùng đạt, nên máy hiện
 * "Đang kết nối lại…" và kết thúc dù bên kia chỉ tắt mic. Test cũ dùng dt đúng 1000 ms nên không bắt được.
 *
 * <p>Mọi kịch bản dùng seed cố định để tái lập được.
 */
public class NetDtxReplayTest {

    private static final long T0 = 100_000;
    private static final long DURATION_MS = 600_000;
    /** Số hạt giống mỗi kịch bản (vòng 17: 200 hạt giống, đủ nhanh để chạy trong test thường). */
    private static final long SEEDS = 200;
    /** Mốc kết thúc khi im lặng, đúng hằng số NetOutage (25 giây). */
    private static final long SILENCE_END_MS = NetOutage.SILENCE_END_MS;
    /** Nhịp lấy mẫu của Handler (ms). */
    private static final long SAMPLE_MS = 500;
    /** Nhịp trễ tối đa của máy bận (ms), kịch bản dùng 2% nhịp trễ 1–2 giây. */
    private static final long MAX_TICK_DELAY_MS = 2_000;
    /** Tổng thời gian Updating trước mốc kết thúc trong kịch bản: [5000,5400) và [20000,20500), tổng 900 ms. */
    private static final long UPDATING_BEFORE_END_MS = (5_400 - 5_000) + (20_500 - 20_000);

    // ----- Mô hình gói tới -----

    /** Danh sách thời điểm gói tới (đã sắp xếp), từ DTX 400 ms có jitter và mất gói. */
    private static long[] dtx(Random rnd, double loss, boolean jitter, long from, long to) {
        List<Long> out = new ArrayList<>();
        for (long t = from; t < to; t += 400) {
            if (rnd.nextDouble() < loss) continue;
            long at = t + (jitter ? (long) (rnd.nextDouble() * 300) - 150 : 0);
            out.add(at);
        }
        return toArray(out);
    }

    /** Keepalive 0,5 gói/giây (một gói mỗi 2 giây) và cụm 5 gói dồn mỗi 10 giây (cùng thời điểm). */
    private static long[] keepaliveWithBurst(long from, long to) {
        List<Long> out = new ArrayList<>();
        for (long t = from; t < to; t += 2_000) out.add(t);
        for (long t = from; t < to; t += 10_000) {
            for (int i = 0; i < 5; i++) out.add(t + 1_000);
        }
        return toArray(out);
    }

    /** Tiếng 50 gói/giây. */
    private static long[] speech(long from, long to) {
        List<Long> out = new ArrayList<>();
        for (long t = from; t < to; t += 20) out.add(t);
        return toArray(out);
    }

    private static long[] merge(long[] a, long[] b) {
        long[] c = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        Arrays.sort(c);
        return c;
    }

    private static long[] toArray(List<Long> list) {
        long[] a = new long[list.size()];
        for (int i = 0; i < a.length; i++) a[i] = list.get(i);
        Arrays.sort(a);
        return a;
    }

    /** Lưới lấy mẫu trễ ngẫu nhiên: 500–560 ms, đôi khi trễ 1–2 giây (máy bận). */
    private static long nextTick(Random rnd, long t) {
        long dt = 500 + (long) (rnd.nextDouble() * 60);
        if (rnd.nextDouble() < 0.02) dt = 1_000 + (long) (rnd.nextDouble() * 1_000);
        return t + dt;
    }

    /** Số gói đã tới đến thời điểm {@code t} (con trỏ tiến dần). */
    private static final class Counter {
        private final long[] arrivals;
        private int idx;
        private long count;

        Counter(long[] arrivals) {
            this.arrivals = arrivals;
        }

        long at(long t) {
            while (idx < arrivals.length && arrivals[idx] <= t) {
                idx++;
                count++;
            }
            return count;
        }
    }

    /** Kết quả một lần phát lại. */
    private static final class Run {
        int shows;
        final List<Long> showAt = new ArrayList<>();
        final List<Long> clearAt = new ArrayList<>();
        long endAt = -1;
        boolean silenceEverShown;
    }

    /** Chạy NetOutage với gói tới cho trước, tới {@code until}. {@code updating} đánh dấu luồng không connected. */
    private static Run run(long[] arrivals, long until, long seed, long phase, boolean updatingOn) {
        Random rnd = new Random(seed);
        NetOutage o = new NetOutage();
        Counter c = new Counter(arrivals);
        Run r = new Run();
        o.onTalkStart(T0 + phase);
        long t = T0 + phase;
        while (true) {
            t = nextTick(rnd, t);
            if (t > T0 + until) break;
            long x = t - T0;
            boolean connected = !(updatingOn && updating(x));
            o.onSample(t, c.at(t));
            NetOutage.Step s = o.next(t, connected, false);
            if (s == NetOutage.Step.SHOW_SILENCE) {
                r.shows++;
                r.showAt.add(x);
                r.silenceEverShown = true;
            }
            if (s == NetOutage.Step.CLEAR) r.clearAt.add(x);
            if (s == NetOutage.Step.END) {
                r.endAt = x;
                break;
            }
        }
        return r;
    }

    /** Luồng không connected trong các khoảng Updating (tương đối từ T0). */
    private static boolean updating(long x) {
        return (x >= 5_000 && x < 5_400) || (x >= 20_000 && x < 20_500) || (x >= 40_000 && x < 41_000);
    }

    // ----- a) DTX, mất gói 0/10/30%, jitter, 10 phút -----

    /** DTX sạch hoặc mất 10%, jitter ±150 ms, nhiều pha lệch: không hiện chữ im lặng lần nào, không kết thúc. */
    @Test
    public void dtxMatGoi0Va10ThiKhongHienChuImLang() {
        for (double loss : new double[]{0.0, 0.10}) {
            for (long seed = 1; seed <= SEEDS; seed++) {
                long[] arr = dtx(new Random(seed * 31), loss, true, T0, T0 + DURATION_MS);
                Run r = run(arr, DURATION_MS, seed, seed * 37 % 400, false);
                assertEquals("loss=" + loss + " seed=" + seed + " shows=" + r.showAt, 0, r.shows);
                assertEquals("loss=" + loss + " seed=" + seed, -1L, r.endAt);
            }
        }
    }

    /** DTX mất 30%: không được kết thúc (có thể hiện chữ thoáng qua, nhưng tiếng còn tới nên không tới 25 giây). */
    @Test
    public void dtxMatGoi30ThiKhongKetThuc() {
        for (long seed = 1; seed <= SEEDS; seed++) {
            long[] arr = dtx(new Random(seed * 31), 0.30, true, T0, T0 + DURATION_MS);
            Run r = run(arr, DURATION_MS, seed, seed * 37 % 400, false);
            assertEquals("seed=" + seed, -1L, r.endAt);
        }
    }

    // ----- b) keepalive + cụm gói dồn + Updating như log 09:30 -----

    /**
     * Keepalive 2 giây, cụm 5 gói mỗi 10 giây, có các đoạn Updating: chữ hiện, không xóa, kết thúc đúng 25 giây có luồng.
     *
     * <p>Cận trên suy từ các hằng số: đồng hồ im lặng đứng yên trong các đoạn Updating (tổng {@link #UPDATING_BEFORE_END_MS}
     * trước mốc kết thúc), nên mốc kết thúc lùi thêm đúng bằng thời gian đó; cộng nhịp trễ tối đa {@link #MAX_TICK_DELAY_MS}
     * (máy bận, nhịp lấy mẫu có thể trễ 1–2 giây, và nhịp trễ rơi vào Updating bị tính là đứng yên) và một nhịp lấy mẫu
     * {@link #SAMPLE_MS} vì mốc được kiểm tra theo nhịp.
     */
    @Test
    public void keepaliveVaCumGoiDonKetThucTrongCanTrenTinhTuNhipTre() {
        long upper = SILENCE_END_MS + UPDATING_BEFORE_END_MS + MAX_TICK_DELAY_MS + SAMPLE_MS;
        long[] arr = keepaliveWithBurst(T0, T0 + 40_000);
        for (long seed = 1; seed <= SEEDS; seed++) {
            Run r = run(arr, 40_000, seed, seed * 37 % 400, true);
            assertTrue("seed=" + seed + " shows=" + r.showAt, r.shows >= 1);
            assertEquals("seed=" + seed + " clears=" + r.clearAt, 0, r.clearAt.size());
            assertTrue("seed=" + seed + " endAt=" + r.endAt, r.endAt >= SILENCE_END_MS && r.endAt <= upper);
        }
    }

    // ----- c) tiếng 50 gói/s trở lại sau im lặng -----

    /** Im lặng (keepalive) rồi tiếng 50 gói/giây từ 10 giây: xóa chữ trong 2,5 giây. */
    @Test
    public void tiengTroLaiXoaChuTrong25Giay() {
        long[] arr = merge(keepaliveWithBurst(T0, T0 + 30_000), speech(T0 + 10_000, T0 + 30_000));
        Run r = run(arr, 30_000, 11, 0, false);
        assertTrue("shows=" + r.showAt, r.shows >= 1);
        long clear = firstAtOrAfter(r.clearAt, 10_000);
        assertTrue("clear=" + clear, clear >= 0 && clear - 10_000 <= 2_500);
        assertEquals(-1L, r.endAt);
    }

    // ----- d) DTX trở lại sau im lặng -----

    /** Im lặng (keepalive) rồi DTX 2,5 gói/giây từ 10 giây: xóa chữ trong 4 giây. */
    @Test
    public void dtxTroLaiXoaChuTrong4Giay() {
        long[] arr = merge(keepaliveWithBurst(T0, T0 + 30_000), dtx(new Random(5), 0.0, true, T0 + 10_000, T0 + 30_000));
        Run r = run(arr, 30_000, 13, 0, false);
        assertTrue("shows=" + r.showAt, r.shows >= 1);
        long clear = firstAtOrAfter(r.clearAt, 10_000);
        assertTrue("clear=" + clear, clear >= 0 && clear - 10_000 <= 4_000);
        assertEquals(-1L, r.endAt);
    }

    private static long firstAtOrAfter(List<Long> xs, long from) {
        for (long x : xs) {
            if (x >= from) return x;
        }
        return -1;
    }

    // ----- e) đợt mất mạng: mạng về giây 14, DTX bắt đầu giây 16 -----

    /** Mất mạng lúc 0, mạng về lúc 14 giây, DTX từ 16 giây: phải thành RECOVERED trước mốc 20 giây, không kết thúc. */
    @Test
    public void matMangMangVeDtxTruocMocHaiMuoiGiay() {
        Random rnd = new Random(17);
        long[] arr = dtx(rnd, 0.0, true, T0 + 16_000, T0 + 40_000);
        NetOutage o = new NetOutage();
        Counter c = new Counter(arr);
        o.onTalkStart(T0);
        o.onNetwork(T0, false);
        long recoveredAt = -1;
        long endAt = -1;
        long t = T0;
        boolean back = false;
        while (true) {
            t = nextTick(rnd, t);
            long x = t - T0;
            if (x > 30_000) break;
            if (!back && x >= 14_000) {
                o.onNetwork(T0 + 14_000, true);
                back = true;
            }
            o.onSample(t, c.at(t));
            NetOutage.Step s = o.next(t, true, false);
            if (s == NetOutage.Step.RECOVERED && recoveredAt < 0) recoveredAt = x;
            if (s == NetOutage.Step.END && endAt < 0) endAt = x;
        }
        assertTrue("recoveredAt=" + recoveredAt, recoveredAt >= 16_000 && recoveredAt < 20_000);
        assertEquals(-1L, endAt);
    }

    // ----- f) CallWatch dùng chung AudioRate -----

    /** CallWatch: DTX đều thì mốc tiếng luôn mới; keepalive thuần thì mốc tiếng đứng yên và cổng cho phép kết thúc. */
    @Test
    public void callWatchDtxTinhLaTiengKeepaliveKhong() {
        CallWatch dtxWatch = new CallWatch();
        Counter c = new Counter(dtx(new Random(3), 0.0, true, T0, T0 + 60_000));
        long lastGrow = -1;
        for (long x = 500; x <= 60_000; ) {
            dtxWatch.onAudio(T0 + x, c.at(T0 + x), true);
            x += 500;
        }
        lastGrow = dtxWatch.lastAudioGrowAt();
        assertTrue("grow=" + lastGrow, lastGrow >= T0 + 55_000);

        CallWatch kaWatch = new CallWatch();
        Counter k = new Counter(keepaliveWithBurst(T0, T0 + 60_000));
        for (long x = 500; x <= 60_000; x += 500) {
            kaWatch.onAudio(T0 + x, k.at(T0 + x), true);
        }
        assertTrue(CallWatch.mayEndForNetwork(T0 + 60_000, kaWatch.lastAudioGrowAt()));
    }

    // ----- PeerGate với DTX, và cổng đổi mức -----

    /** DTX mất 30% với PeerGate: có thể báo đứt thoáng qua, nhưng hoãn tin không bao giờ vượt 10 giây. */
    @Test
    public void peerGateHoanTinKhongQuaMuoiGiayVoiDtx() {
        PeerGate pg = new PeerGate();
        Random rnd = new Random(23);
        long[] arr = dtx(rnd, 0.30, true, T0, T0 + 120_000);
        Counter c = new Counter(arr);
        long t = T0;
        while (t < T0 + 120_000) {
            t = nextTick(rnd, t);
            pg.update(t, c.at(t));
            if (pg.quiet()) {
                assertFalse(pg.hold(t + PeerGate.MAX_HOLD_MS));
            }
        }
    }

    /** Cổng đổi mức chỉ đóng khi im lặng thật (NetOutage hiện chữ). DTX 0–10% không được làm đóng cổng. */
    @Test
    public void dtxKhongChanDoiMuc() {
        for (double loss : new double[]{0.0, 0.10}) {
            Run r = run(dtx(new Random(29), loss, true, T0, T0 + 120_000), 120_000, 29, 0, false);
            assertFalse("loss=" + loss, r.silenceEverShown);
        }
    }
}
