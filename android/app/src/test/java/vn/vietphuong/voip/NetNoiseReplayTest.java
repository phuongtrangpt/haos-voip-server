package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Phát lại ba chuỗi số đo của máy Samsung, bản vòng 8 (log v8-full-sam.txt, 07:31-07:33, 12-27):
 * <ol>
 *   <li>07:32:47-07:32:50: lossMine=50 nhưng rx=0x0, downKbps=0: máy không nhận hình, chỉ vài gói lẻ. Ứng dụng đã tắt
 *       camera nhầm (VIDEO_RELIEF pause lúc 07:32:50).</li>
 *   <li>07:32:26: lossChain=41 đúng lúc REGISTERED (NET_SWITCH 07:32:20,623; REGISTERED 07:32:26,568): số RTCP bao
 *       trùm khoảng đứt mạng, không phải nghẽn thật.</li>
 *   <li>07:33:02: VIDEO_REVIVE chạy khi camera đang bị LinkRelief tạm tắt (upKbps thấp là đương nhiên).</li>
 * </ol>
 * Mốc tính bằng ms kể từ 07:32:00,000. Nhịp xét của ứng dụng là 3 giây.
 */
public class NetNoiseReplayTest {

    private static final long SWITCH_AT = 20_623;
    private static final long REG_AT = 26_568;

    /** Chuỗi 1: bên kia không gửi hình thật (downKbps≈0), lossMine=50: không được coi là nghẽn. */
    @Test
    public void matGoiHinhKhiKhongNhanHinhThatKhongTatCamera() {
        // Bitrate nhận dưới ngưỡng: số mất gói bị đưa về 0.
        assertEquals(0f, VideoRecovery.receivedLoss(50f, 0f), 0f);
        assertEquals(0f, VideoRecovery.receivedLoss(50f, 0.33f), 0f);
        VideoRecovery.LinkRelief relief = new VideoRecovery.LinkRelief();
        for (long t = 32_000; t <= 92_000; t += 3_000) {
            float mine = VideoRecovery.receivedLoss(50f, 0f);
            assertFalse(relief.update(t, true, true, 0f, 0f, mine) == VideoRecovery.LinkRelief.Action.PAUSE);
        }
        assertFalse(relief.paused());
    }

    /** Chuỗi 1, đối chứng: nhận hình thật (bitrate trên ngưỡng) với 50% mất gói thì vẫn bị coi là nghẽn và tắt hình. */
    @Test
    public void nghenThatKhiNhanHinhThatVanTatCamera() {
        assertEquals(50f, VideoRecovery.receivedLoss(50f, 300f), 0f);
        assertEquals(-1f, VideoRecovery.receivedLoss(-1f, 300f), 0f);
        VideoRecovery.LinkRelief relief = new VideoRecovery.LinkRelief();
        VideoRecovery.LinkRelief.Action first = VideoRecovery.LinkRelief.Action.NONE;
        for (long t = 92_000; t <= 110_000; t += 3_000) {
            float mine = VideoRecovery.receivedLoss(50f, 300f);
            VideoRecovery.LinkRelief.Action a = relief.update(t, true, true, 0f, 0f, mine);
            if (a == VideoRecovery.LinkRelief.Action.PAUSE && first == VideoRecovery.LinkRelief.Action.NONE) {
                first = a;
            }
        }
        assertEquals(VideoRecovery.LinkRelief.Action.PAUSE, first);
    }

    /** Chuỗi 2: lossChain=41 lúc đổi mạng và đăng ký lại. Trong nhiễu không tắt hình, không ghi mốc nghẽn. */
    @Test
    public void lossChainLucDoiMangKhongTatCameraVaKhongGhiMocNghen() {
        // Nhiễu từ lúc đổi mạng tới REGISTERED cộng 6 giây.
        assertTrue(VideoRecovery.rtcpNoisy(21_000, SWITCH_AT, REG_AT - 60_000));
        assertTrue(VideoRecovery.rtcpNoisy(REG_AT + 5_999, SWITCH_AT, REG_AT));
        assertFalse(VideoRecovery.rtcpNoisy(REG_AT + 6_000, SWITCH_AT, REG_AT));
        // Chưa có REGISTERED sau đổi mạng: nhiễu tối đa 30 giây, sau đó số đo là nghẽn thật.
        assertTrue(VideoRecovery.rtcpNoisy(SWITCH_AT + 29_999, SWITCH_AT, -1));
        assertFalse(VideoRecovery.rtcpNoisy(SWITCH_AT + 30_000, SWITCH_AT, -1));
        // Chưa từng đổi mạng: không nhiễu.
        assertFalse(VideoRecovery.rtcpNoisy(30_000, -1, -1));

        VideoRecovery.LinkRelief relief = new VideoRecovery.LinkRelief();
        long pausedAt = -1;
        long severeAt = -1;
        for (long t = 20_000; t <= 60_000; t += 3_000) {
            boolean noisy = VideoRecovery.rtcpNoisy(t, SWITCH_AT, t >= REG_AT ? REG_AT : -1);
            float chain = noisy ? -1f : (t < 33_000 ? 0f : 41f);
            if (noisy) relief.quiet();
            VideoRecovery.LinkRelief.Action a = relief.update(t, true, true, chain, 0f, 0f);
            if (a == VideoRecovery.LinkRelief.Action.PAUSE && pausedAt < 0) pausedAt = t;
            if (severeAt < 0 && chain >= VideoRecovery.SEVERE_CHAIN_PCT) severeAt = t;
        }
        // Nhịp 3 giây từ 20 giây: mẫu sạch đầu tiên là 35 giây (nhiễu kết thúc 32,568 s), nghẽn được ghi ở 35 giây,
        // tắt hình sau 3 giây có nghẽn tức 38 giây. Không tắt trong lúc nhiễu.
        assertTrue(pausedAt < 0 || pausedAt >= REG_AT + 6_000);
        assertEquals(35_000L, severeAt);
        assertEquals(38_000L, pausedAt);
    }

    /** Chuỗi 2, đối chứng: nhiễu chấm dứt mà vẫn nghẽn thì bị bắt (không che nghẽn thật). */
    @Test
    public void nghenThatSauKhiNhieuQuaVanBiBat() {
        VideoRecovery.LinkRelief relief = new VideoRecovery.LinkRelief();
        long pausedAt = -1;
        for (long t = 20_000; t <= 80_000; t += 3_000) {
            boolean noisy = VideoRecovery.rtcpNoisy(t, SWITCH_AT, t >= REG_AT ? REG_AT : -1);
            float chain = noisy ? -1f : 41f;
            if (noisy) relief.quiet();
            if (relief.update(t, true, true, chain, 0f, 0f) == VideoRecovery.LinkRelief.Action.PAUSE
                    && pausedAt < 0) {
                pausedAt = t;
            }
        }
        // Nhiễu tới 32,568 s; mẫu sạch đầu tiên 35 giây có nghẽn, tắt hình ở 38 giây (sau 3 giây).
        assertEquals(38_000L, pausedAt);
    }

    /**
     * Chuỗi 3: VIDEO_REVIVE lúc 07:33:02 khi LinkRelief đang tắt hình. Khi busy (bao gồm đang tự tắt), upload gần 0 không
     * được gắn lại; khi không bị tắt thì vẫn gắn lại sau ZERO_SEND_MS (lưới an toàn còn nguyên).
     */
    @Test
    public void khongGanLaiKhiCameraDangBiTuTat() {
        VideoRecovery.SendWatch paused = new VideoRecovery.SendWatch();
        for (long t = 0; t <= 120_000; t += 1_000) {
            assertFalse(paused.update(t, true, true, true, 0f));
        }
        assertEquals(0, paused.revives());

        VideoRecovery.SendWatch sanBangThuong = new VideoRecovery.SendWatch();
        boolean revived = false;
        for (long t = 0; t <= 10_000; t += 1_000) {
            if (sanBangThuong.update(t, true, true, false, 0f)) revived = true;
        }
        assertTrue(revived);
    }
}
