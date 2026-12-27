package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongUnaryOperator;
import org.junit.Test;

/**
 * Cổng bên kia đứt (vòng 10). Mốc theo ms của máy KHÔNG đổi mạng (tablet), nhịp 500 ms.
 *
 * <p>Tái hiện 08:05 (Xiaomi đổi mạng 08:05:14,1–17,95; tin cap gửi 08:05:15,97 khi hộp thoại đã gãy): tiếng tới đều
 * (Opus DTX khoảng 2,5 gói/giây) tới 14,1 s, rồi đứng; có tiếng trở lại 18 s.
 */
public class PeerGateTest {

    /** Số gói tích lũy: DTX 2,5 gói/giây tới {@code stopAt}, sau đó đứng; tiếng trở lại từ {@code resumeAt}. */
    private static long dtxPackets(long t) {
        long tt = Math.min(t, 14_100);
        long base = tt / 400;
        if (t >= 18_000) base += (t - 18_000) / 400;
        return base;
    }

    /** Tiếng đúng 08:05: đứt lúc 15,0 (mẫu đầu tiên không đủ 2 gói trong 1 giây), giữ hoãn tới khi tiếng ổn định. */
    @Test
    public void tinGuiLucXiaomiDutThiBiHoanVaThaSauKhiTiengOnDinh() {
        PeerGate g = new PeerGate();
        long beginAt = -1;
        long endAt = -1;
        for (long t = 0; t <= 21_000; t += 500) {
            PeerGate.Event e = g.update(t, dtxPackets(t));
            if (e == PeerGate.Event.BEGIN && beginAt < 0) beginAt = t;
            if (e == PeerGate.Event.END && endAt < 0) endAt = t;
            if (t == 16_000) {
                // Tin cap lúc 15,97 s (đã trừ lệch đồng hồ) nằm trong đợt đứt: phải bị hoãn; hết hạn sau 10 giây.
                assertTrue(g.hold(t));
                assertFalse(g.hold(t + PeerGate.MAX_HOLD_MS));
            }
            if (t == 20_000) assertTrue("vẫn hoãn trước khi tiếng ổn định 1,5 giây", g.hold(t));
        }
        // Đứt được phát hiện trước tin 15,97 s (khe hở khoảng 1 giây: cửa sổ đo 1 giây).
        assertTrue(beginAt >= 14_000 && beginAt <= 15_500);
        // Tiếng về 18 s, ổn định (đủ 2 gói/giây) từ 19 s, thả sau 1,5 giây: 20,5 s.
        assertEquals(20_500L, endAt);
        assertFalse(g.hold(20_500));
    }

    /** Việc bị hoãn (VFU của ứng dụng, cap, giữ máy) xếp hàng, không mất; thả đúng một lần, bản mới nhất thay bản cũ. */
    @Test
    public void viecDaHoanXepHangVaThaMotLan() {
        PeerGate g = new PeerGate();
        List<String> ran = new ArrayList<>();
        List<Runnable> drained = new ArrayList<>();
        long endAt = -1;
        for (long t = 0; t <= 15_000; t += 500) {
            // Im lặng đến 4 giây, tiếng trở lại 2,5 gói/giây sau đó.
            long p = t < 4_000 ? 100 : 100 + (t - 4_000) / 400;
            PeerGate.Event e = g.update(t, p);
            if (t == 2_000) {
                assertTrue(g.defer("vfu", () -> ran.add("vfu-1"), t));
                assertTrue(g.defer("vfu", () -> ran.add("vfu-2"), t));
                assertTrue(g.defer("cap", () -> ran.add("cap"), t));
                assertEquals(2, g.pending());
            }
            if (t == 6_000) assertTrue("còn hoãn khi tiếng mới ổn định một phần", g.drain(t).isEmpty());
            if (e == PeerGate.Event.END && endAt < 0) {
                endAt = t;
                drained = g.drain(t);
            }
        }
        assertTrue(endAt > 0);
        for (Runnable r : drained) r.run();
        // Vòng 18: tin cap không thả theo END; chờ 8 giây kể từ lúc tiếng ổn định (không có re-INVITE nào).
        assertEquals(List.of("vfu-2"), ran);
        assertEquals(1, g.pending());
        for (Runnable r : g.drain(endAt + PeerGate.CAP_NO_REINVITE_MS)) r.run();
        assertEquals(List.of("vfu-2", "cap"), ran);
        assertEquals(0, g.pending());
        // Sau khi thả, không hoãn nữa.
        assertFalse(g.defer("vfu", () -> ran.add("x"), endAt + PeerGate.CAP_NO_REINVITE_MS));
    }

    /** Keepalive 0,5 gói/giây không phải tiếng: bên kia được coi là đứt. */
    @Test
    public void keepaliveKhongPhaiTiengNenHoan() {
        PeerGate g = new PeerGate();
        boolean began = false;
        for (long t = 0; t <= 30_000; t += 500) {
            if (g.update(t, t / 2_000) == PeerGate.Event.BEGIN) began = true;
        }
        assertTrue(began);
    }

    /** Opus DTX 2,5 gói/giây (tiếng im) là tiếng: không bao giờ hoãn. */
    @Test
    public void dtxLaTiengKhongHoan() {
        PeerGate g = new PeerGate();
        for (long t = 0; t <= 60_000; t += 500) {
            assertFalse(g.update(t, t / 400) == PeerGate.Event.BEGIN);
            assertFalse(g.hold(t));
        }
    }

    /** Im mãi thì không hoãn quá {@link PeerGate#MAX_HOLD_MS}: hạn chờ rõ ràng, không treo cap/VFU/giữ máy. */
    @Test
    public void khongHoanMaiDuBenKiaVanIm() {
        PeerGate g = new PeerGate();
        LongUnaryOperator silent = t -> 100;
        long onset = -1;
        for (long t = 0; t <= 60_000; t += 500) {
            if (g.update(t, silent.applyAsLong(t)) == PeerGate.Event.BEGIN && onset < 0) onset = t;
        }
        assertEquals(1_000L, onset);
        assertTrue(g.hold(onset + PeerGate.MAX_HOLD_MS - 1));
        assertFalse(g.hold(onset + PeerGate.MAX_HOLD_MS));
        assertFalse(g.defer("hold", () -> { }, onset + PeerGate.MAX_HOLD_MS));
    }

    /** Không có số đếm gói (SDK không cung cấp): không hoãn gì. */
    @Test
    public void khongCoSoDemGoiThiKhongHoan() {
        PeerGate g = new PeerGate();
        for (long t = 0; t <= 30_000; t += 500) {
            assertEquals(PeerGate.Event.NONE, g.update(t, -1));
            assertFalse(g.hold(t));
        }
        assertFalse(g.defer("cap", () -> { }, 10_000));
    }

    /** Bộ đếm bị đặt lại (re-INVITE làm lại số đếm về 0) không bị coi là đứt. */
    @Test
    public void boDemDatLaiKhongBiCoiLaDut() {
        PeerGate g = new PeerGate();
        for (long t = 0; t <= 20_000; t += 500) {
            long p = t < 10_000 ? t / 400 : (t - 10_000) / 400;
            assertFalse(g.update(t, p) == PeerGate.Event.BEGIN);
        }
    }

    /**
     * Hạn cap: chu kỳ 30 giây cộng hạn hoãn tối đa vẫn nằm trong hạn 45 giây của bản cũ (1193/1196), và chu kỳ mới
     * ngắn hơn hạn đó.
     */
    @Test
    public void chuKyCapVanTuongThichHanBanCu() {
        assertEquals(30_000L, VideoQuality.CAP_PERIOD_VIDEO_MS);
        assertTrue(VideoQuality.CAP_PERIOD_VIDEO_MS + PeerGate.MAX_HOLD_MS < VideoQuality.REMOTE_CAP_STALE_VIDEO_MS);
    }
}
