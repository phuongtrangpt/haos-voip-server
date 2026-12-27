package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Phát lại dòng thời gian của máy Samsung, bản thử 3 (00:36-00:42) và bản thử 4 (01:11-01:12, log f4-sam.log).
 * Mốc theo ms của chính mỗi lần đo (xem chú thích từng test).
 */
public class LinkWatchReplayTest {

    /** Bản thử 4, mốc C: kẹt Updating từ 01:12:31,162 (stuckMs=0) đến 01:12:52,223 (21060 ms), gói tiếng 4139 -> 4741. */
    @Test
    public void kanhUpdatingNhungTiengVanTuiKhongBiKetThuc() {
        CallWatch w = new CallWatch();
        long packets = 4139;
        w.onAudio(0, packets, true);
        for (long t = 0; t <= 21_000; t += 500) {
            w.onState(t, false);
            // Gói tiếng vẫn tăng khoảng 600 gói mỗi 12 giây (đo: 4139 -> 4741), tức khoảng 50 gói mỗi giây.
            packets += 25; // mẫu 500 ms, 50 gói/giây (vòng 16)
            w.onAudio(t + 1, packets, true);
        }
        assertTrue(w.stuckMs(21_000) >= 21_000);
        assertTrue(w.lastAudioGrowAt() >= 0);
    }

    /** Kẹt Updating kéo dài 110 giây nhưng gói tiếng vẫn tới: mốc tiếng luôn mới, cổng mạng không cho kết thúc. */
    @Test
    public void ketDaiKhongGayKetThucNeuGoiTiengVanToi() {
        CallWatch w = new CallWatch();
        long packets = 0;
        for (long t = 0; t <= 110_000; t += 1_000) {
            w.onState(t, false);
            packets += 3; // tiếng liên tục (vòng 15: cụm gói dồn lẻ không còn tính là tiếng)
            w.onAudio(t, packets, true);
        }
        assertFalse(CallWatch.mayEndForNetwork(110_000, w.lastAudioGrowAt()));
    }

    /** Hết kẹt (StreamsRunning trở lại) thì đồng hồ kẹt về không. */
    @Test
    public void dongHoKetVeKhongKhiTroLaiStreamsRunning() {
        CallWatch w = new CallWatch();
        w.onState(0, false);
        assertEquals(10_000L, w.stuckMs(10_000));
        w.onState(10_000, true);
        assertEquals(-1L, w.stuckMs(10_000));
    }

    /** Giữ máy hợp lệ (Paused/PausedByRemote) không làm đếm gói tiếng tính là mất tiếng và không tạo mốc giả. */
    @Test
    public void giuMaySoKhongTinhMatTieng() {
        CallWatch w = new CallWatch();
        // Vòng 16: mẫu 500 ms, DTX khoảng 2 gói/giây (1 gói mỗi mẫu): đạt khi cửa sổ 4 giây đủ 6 gói.
        long p = 50;
        for (long t = 0; t <= 6_000; t += 500) {
            w.onAudio(t, p, true);
            p += 1;
        }
        long before = w.lastAudioGrowAt();
        assertTrue("mốc tiếng=" + before, before >= 3_000 && before <= 6_000);
        for (long t = 6_500; t <= 60_000; t += 500) {
            w.onAudio(t, p, false);
        }
        // Đang giữ máy không đo, mốc tiếng cũ được giữ nguyên.
        assertEquals(before, w.lastAudioGrowAt());
    }

    /**
     * Mất tiếng thật: CallWatch không còn báo ở 8 giây hay kết thúc ở 20 giây (việc đó thuộc NetOutage). Chỉ cổng mạng
     * dựa vào mốc gói tiếng cuối: giữ cuộc gọi trong 6 giây kể từ gói tiếng cuối, sau đó cho phép kết thúc.
     */
    @Test
    public void matTiengThatKhongConNhanhBaoHayKetThucTaiCallWatch() {
        CallWatch w = new CallWatch();
        long packets = 100;
        // Vòng 16: mẫu 500 ms, gói tăng 1 mỗi mẫu đến 30 giây rồi đứng yên.
        for (long t = 0; t <= 30_000; t += 500) {
            w.onAudio(t, packets, true);
            packets += 1;
        }
        long last = w.lastAudioGrowAt();
        assertTrue("mốc tiếng=" + last, last >= 30_000 && last <= 35_000);
        for (long t = 30_500; t <= 60_000; t += 500) {
            w.onAudio(t, packets, true);
        }
        // Sau khi đứng yên, mốc tiếng dừng ở lần đạt cuối (cửa sổ 4 giây còn đủ gói vài giây); cổng cho phép kết thúc sau 6 giây.
        long end = w.lastAudioGrowAt();
        assertTrue("mốc cuối=" + end, end >= 30_000 && end <= 33_000);
        assertFalse(CallWatch.mayEndForNetwork(end + 5_999, end));
        assertTrue(CallWatch.mayEndForNetwork(end + 6_000, end));
    }

    /** SDK không báo đếm gói thì không có mốc tiếng: cổng cho phép kết thúc vì mạng (không có gì để giữ). */
    @Test
    public void khongDemDuocGoiThiKhongCoMocTieng() {
        CallWatch w = new CallWatch();
        for (long t = 0; t <= 60_000; t += 3_000) {
            w.onAudio(t, -1, true);
        }
        assertEquals(-1L, w.lastAudioGrowAt());
        assertTrue(CallWatch.mayEndForNetwork(60_000, w.lastAudioGrowAt()));
    }

    /**
     * Mốc A, bản thử 4: NET_SWITCH 25,710; SDK REGISTER Progress 26,212 và Ok 26,196. Ứng dụng không còn gọi refresh ngay
     * (trước đây refresh lúc 25,739 làm chồng thêm một vòng đăng ký).
     */
    @Test
    public void khongDangKyLaiDuSdkDaTuDangKy() {
        assertFalse(CallWatch.fallbackRefreshNeeded(25_710, 26_212, 26_196));
        // SDK không làm gì trong 4 giây sau đổi mạng: ứng dụng mới dự phòng.
        assertTrue(CallWatch.fallbackRefreshNeeded(25_710, -1, -1));
        // Mốc cũ (trước lần đổi mạng này) không tính.
        assertTrue(CallWatch.fallbackRefreshNeeded(25_710, 10_000, 9_000));
    }

    /**
     * Mốc D, bản thử 4: trên 4G mức gửi rơi về MID (cap 4G = MID, không phải LOW). Trước đây điều kiện bật lại đòi LOW nên
     * hình không bao giờ bật lại. Nay: mức trong trần của 4G là đủ; mức cao hơn thì chờ tới hạn 15 giây sau Ok.
     */
    @Test
    public void batLaiHinhTrenMangNeuTrongTran() {
        VideoQuality.Level cap = VideoQuality.effectiveCap(false, true, null);
        long regOk = 0;
        assertTrue(VideoRecovery.meteredResumeAllowed(VideoQuality.Level.MID, cap, 1_000, regOk));
        assertTrue(VideoRecovery.meteredResumeAllowed(VideoQuality.Level.LOW, cap, 1_000, regOk));
        assertFalse(VideoRecovery.meteredResumeAllowed(VideoQuality.Level.HIGH, cap, 1_000, regOk));
        assertTrue(VideoRecovery.meteredResumeAllowed(VideoQuality.Level.HIGH, cap, 15_000, regOk));
        assertFalse(VideoRecovery.meteredResumeAllowed(VideoQuality.Level.HIGH, cap, 14_999, regOk));
    }

    /** Hạ mức sau đăng ký Ok 3 giây (mốc 40:14 bản thử 3); đăng ký thất bại thì không hạ. */
    @Test
    public void haDuocSauDangKyOkBaGiay() {
        long regOk = 11_132;
        assertFalse(VideoRecovery.downgradeAllowed(regOk + 2_900, true, regOk));
        assertTrue(VideoRecovery.downgradeAllowed(regOk + 3_000, true, regOk));
        assertFalse(VideoRecovery.downgradeAllowed(40_000, false, -1));
    }

    /** Lên mức vẫn phải chờ mạng ổn: không đổi bởi bản này. */
    @Test
    public void lenMucVanChoMangOn() {
        assertFalse(VideoRecovery.linkCalm(16_132, -1, 11_132));
    }

    /** Log Xiaomi 40:26-40:32: khoảng 1,2-1,4 fps, 0-4 kbps, mất gói 0: coi là ảnh tĩnh sau 6 giây. */
    @Test
    public void banBenKiaTamTatHinhKhongBiTinhLaDungHinh() {
        VideoRecovery.StillPeer p = new VideoRecovery.StillPeer();
        assertFalse(p.update(0, true, 1.2f, 0f, 0f, 0f));
        assertFalse(p.update(5_000, true, 1.4f, 3.7f, 0f, 0f));
        assertTrue(p.update(6_000, true, 1.4f, 3.7f, 0f, 0f));
        assertFalse(p.update(7_000, true, 25f, 900f, 0f, 0f));
    }

    /** Mất gói 30% thì không phải ảnh tĩnh; 0 fps là đứng thật. */
    @Test
    public void dungHinhThatVanBiBat() {
        VideoRecovery.StillPeer p = new VideoRecovery.StillPeer();
        assertFalse(p.update(0, true, 1.4f, 2f, 30f, 0f));
        assertFalse(p.update(8_000, true, 1.4f, 2f, 30f, 0f));
        VideoRecovery.StillPeer q = new VideoRecovery.StillPeer();
        assertFalse(q.update(0, true, 0.0f, 0f, 0f, 0f));
        assertFalse(q.update(10_000, true, 0.0f, 0f, 0f, 0f));
    }
}
