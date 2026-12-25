package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VideoRecoveryTest {
    // ----- Thời gian ổn định, nhường bên được gọi -----

    @Test public void raisingWaitsTenSecondsAfterRenegotiation() {
        assertEquals(10_000, VideoRecovery.holdMs(true, false));
        assertFalse(VideoRecovery.mayChangeLevel(9_999, true, false));
        assertTrue(VideoRecovery.mayChangeLevel(10_000, true, false));
    }

    @Test public void loweringIsAllowedSoonerThanRaising() {
        assertEquals(2_000, VideoRecovery.holdMs(false, false));
        assertTrue(VideoRecovery.mayChangeLevel(2_000, false, false));
        assertFalse(VideoRecovery.mayChangeLevel(1_999, false, false));
    }

    @Test public void calleeYieldsThreeSecondsMore() {
        assertEquals(13_000, VideoRecovery.holdMs(true, true));
        assertEquals(5_000, VideoRecovery.holdMs(false, true));
        assertFalse(VideoRecovery.mayChangeLevel(12_999, true, true));
    }

    @Test public void retryDelayIsLongEnoughForPendingTransaction() {
        assertTrue(VideoQuality.retryDelayMs(0) >= 3_000);
    }

    // ----- Lưới an toàn: chuỗi mẫu từ log máy thật -----

    /** Chạy chuỗi mẫu mỗi 3 giây từ t=0; trả về số lần REVIVE. */
    private static int reviveCount(VideoRecovery.SendWatch watch, float[] upKbps) {
        int revive = 0;
        for (int i = 0; i < upKbps.length; i++) {
            if (watch.update(i * 3_000L, true, true, false, upKbps[i])) revive++;
        }
        return revive;
    }

    @Test public void logSequenceUpZeroWithTxFpsStuckRevives() {
        // Log 101 06:46:49-06:47:07: upKbps=0.0 trong khi txFps=15.76 không đổi. Phải REVIVE.
        // Mỗi 5 giây đình liên tục thì gắn lại một lần: 8 mẫu cách 3 giây (đình ~21 giây) cho hai lần.
        float[] samples = {0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f};
        assertEquals(2, reviveCount(new VideoRecovery.SendWatch(), samples));
    }

    @Test public void stillSceneAt23KbpsDoesNotRevive() {
        // Camera úp xuống bàn đo khoảng 23 kbps: đó là cảnh tĩnh, không phải đình.
        float[] samples = {23f, 23f, 22f, 23f, 23f, 23f, 23f, 23f, 23f, 23f};
        assertEquals(0, reviveCount(new VideoRecovery.SendWatch(), samples));
    }

    @Test public void unknownStatsNeverCountAsStall() {
        float[] samples = {-1f, -1f, -1f, -1f, -1f, -1f, -1f, -1f};
        assertEquals(0, reviveCount(new VideoRecovery.SendWatch(), samples));
    }

    @Test public void reviveNeedsFiveSecondsOfStall() {
        VideoRecovery.SendWatch watch = new VideoRecovery.SendWatch();
        assertFalse(watch.update(0, true, true, false, 0f));
        assertFalse(watch.update(4_999, true, true, false, 0f));
        assertTrue(watch.update(5_000, true, true, false, 0f));
    }

    @Test public void stallIsResetByTrafficAndByBusyState() {
        VideoRecovery.SendWatch watch = new VideoRecovery.SendWatch();
        watch.update(0, true, true, false, 0f);
        watch.update(3_000, true, true, false, 500f);        // có lưu lượng: đặt lại
        assertFalse(watch.update(6_000, true, true, false, 0f));
        assertFalse(watch.update(9_000, true, true, true, 0f)); // đang đổi mức: không tính
        assertFalse(watch.update(12_000, true, true, false, 0f));
    }

    @Test public void reviveRespectsUserIntentAndDirection() {
        float[] samples = {0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f};
        VideoRecovery.SendWatch noIntent = new VideoRecovery.SendWatch();
        int count = 0;
        for (int i = 0; i < samples.length; i++) {
            if (noIntent.update(i * 3_000L, false, true, false, samples[i])) count++;
        }
        assertEquals(0, count);
        VideoRecovery.SendWatch noSending = new VideoRecovery.SendWatch();
        count = 0;
        for (int i = 0; i < samples.length; i++) {
            if (noSending.update(i * 3_000L, true, false, false, samples[i])) count++;
        }
        assertEquals(0, count);
    }

    @Test public void reviveStopsAfterMaxTries() {
        VideoRecovery.SendWatch watch = new VideoRecovery.SendWatch();
        int revive = 0;
        for (long t = 0; t <= 120_000; t += 3_000) {
            if (watch.update(t, true, true, false, 0f)) revive++;
        }
        assertEquals(VideoRecovery.MAX_REVIVES, revive);
        assertEquals(VideoRecovery.MAX_REVIVES, watch.revives());
    }

    // ----- Trần di động theo số đo thật -----

    @Test public void logSequenceOnMobileForcesMidLowEvenWithoutQualityChange() {
        // Log: 1277 rồi 1074 kbps trên di động. Trần đầu tiên là VỪA-THẤP; trần phải có hiệu lực dù bộ chất lượng không đổi.
        VideoRecovery.MobileCap cap = new VideoRecovery.MobileCap();
        assertNull(cap.update(false, 1_277f));
        assertEquals(VideoQuality.Level.MID_LOW, cap.update(false, 1_074f));
        VideoQuality.Level target = VideoRecovery.targetLevel(false, null, VideoQuality.Level.MID,
                cap.cap(), false);
        assertEquals(VideoQuality.Level.MID_LOW, target);
    }

    @Test public void stillOvershootingAtMidLowDropsToLowAfterTwoMoreSamples() {
        VideoRecovery.MobileCap cap = new VideoRecovery.MobileCap();
        cap.update(false, 1_277f);
        cap.update(false, 1_074f);
        assertEquals(VideoQuality.Level.MID_LOW, cap.cap());
        // Đếm lại từ đầu: một mẫu vượt chưa đủ, hai mẫu liên tiếp mới xuống THẤP.
        assertEquals(VideoQuality.Level.MID_LOW, cap.update(false, 900f));
        assertEquals(VideoQuality.Level.LOW, cap.update(false, 850f));
    }

    @Test public void midLowCapHoldsWhenMeasuredWithinBudget() {
        VideoRecovery.MobileCap cap = new VideoRecovery.MobileCap();
        cap.update(false, 1_277f);
        cap.update(false, 1_074f);
        for (int i = 0; i < 10; i++) assertEquals(VideoQuality.Level.MID_LOW, cap.update(false, 420f));
    }

    @Test public void singleHighSampleDoesNotCapMobile() {
        VideoRecovery.MobileCap cap = new VideoRecovery.MobileCap();
        cap.update(false, 1_277f);
        cap.update(false, 300f);
        assertNull(cap.cap());
    }

    @Test public void wifiDropsCapAndMobileMeasuresAgainFromScratch() {
        VideoRecovery.MobileCap cap = new VideoRecovery.MobileCap();
        cap.update(false, 1_277f);
        cap.update(false, 1_074f);
        assertEquals(VideoQuality.Level.MID_LOW, cap.cap());
        assertNull(cap.update(true, 1_500f));                // Wi-Fi bỏ trần
        assertNull(cap.update(false, 1_100f));               // quay lại di động: đo lại từ đầu
        assertEquals(VideoQuality.Level.MID_LOW, cap.update(false, 1_100f));
    }

    // ----- Khung hình sau khi đổi mạng -----

    @Test public void fpsKhongDanhGiaTrong10GiayDauSauRenegotiation() {
        assertEquals(-1f, VideoRecovery.guardFps(4f, 9_999), 0f);
        assertEquals(10f, VideoRecovery.guardFps(10f, 10_000), 0f);
    }

    // ----- Yêu cầu khung khóa từ phía nhận -----

    @Test public void khongXinKhungKhoaKhiBenKiaKhongGuiHinh() {
        VideoRecovery.KeyframeRequest k = new VideoRecovery.KeyframeRequest();
        for (long t = 0; t <= 30_000; t += 1_000) assertFalse(k.update(t, false, true, 0f, 20f));
    }

    @Test public void hinhDungSauSauGiayThiXinKhungKhoa() {
        VideoRecovery.KeyframeRequest k = new VideoRecovery.KeyframeRequest();
        boolean asked = false;
        for (long t = 0; t < 6_000; t += 1_000) asked |= k.update(t, true, true, 0f, 0f);
        assertFalse(asked);
        assertTrue(k.update(6_000, true, true, 0f, 0f));
        assertEquals(1, k.sent());
    }

    @Test public void mentToanBoRoiMoiXinKhungKhoa() {
        VideoRecovery.KeyframeRequest k = new VideoRecovery.KeyframeRequest();
        assertFalse(k.update(0, true, true, 1f, 0f));
        assertFalse(k.update(3_000, true, true, 20f, 0f));   // có hình trở lại: bộ đếm đứng về 0
        assertFalse(k.update(6_000, true, true, 1f, 0f));
    }

    @Test public void matGoiLienTiepMoiXinKhungKhoaVaGioiHanTanSuat() {
        VideoRecovery.KeyframeRequest k = new VideoRecovery.KeyframeRequest();
        assertFalse(k.update(0, true, true, 20f, 8f));
        assertTrue(k.update(3_000, true, true, 20f, 8f));   // hai lần đo liên tiếp từ 5%
        // Trong 10 giây không xin thêm dù vẫn mất gói.
        assertFalse(k.update(6_000, true, true, 20f, 8f));
        assertFalse(k.update(9_000, true, true, 20f, 8f));
    }

    @Test public void chuaOnDinhThiKhongXinKhungKhoa() {
        VideoRecovery.KeyframeRequest k = new VideoRecovery.KeyframeRequest();
        for (long t = 0; t <= 20_000; t += 1_000) assertFalse(k.update(t, true, false, 0f, 20f));
    }

    @Test public void toiDaSauLanMoiCuocGoi() {
        VideoRecovery.KeyframeRequest k = new VideoRecovery.KeyframeRequest();
        int n = 0;
        for (long t = 0; t <= 600_000; t += 10_000) {
            if (k.update(t, true, true, 20f, 8f)) n++;
        }
        assertEquals(VideoRecovery.KeyframeRequest.MAX_PER_CALL, n);
    }

    @Test public void chiSoLieuChuaCoKhongTinhLaMatHinh() {
        VideoRecovery.KeyframeRequest k = new VideoRecovery.KeyframeRequest();
        for (long t = 0; t <= 30_000; t += 1_000) assertFalse(k.update(t, true, true, -1f, -1f));
    }

    @Test public void targetHonorsCapOnlyOnMobile() {
        assertEquals(VideoQuality.Level.MID, VideoRecovery.targetLevel(false, null, VideoQuality.Level.MID,
                VideoQuality.Level.LOW, true));
        assertEquals(VideoQuality.Level.HIGH, VideoRecovery.targetLevel(true, VideoQuality.Level.HIGH,
                VideoQuality.Level.MID, null, true));
        assertEquals(VideoQuality.Level.LOW, VideoRecovery.targetLevel(true, VideoQuality.Level.HIGH,
                VideoQuality.Level.MID, VideoQuality.Level.LOW, false));
    }

    // ----- Bên kia thoáng inactive: không đổi ý muốn của người dùng -----

    @Test public void inactiveBlipReoffersWhileUserWantsCamera() {
        assertTrue(VideoRecovery.shouldReoffer(true, false, 0));
        assertTrue(VideoRecovery.shouldReoffer(true, false, VideoRecovery.MAX_REOFFERS - 1));
    }

    @Test public void reofferStopsAfterMaxAndWhenUserTurnedOff() {
        assertFalse(VideoRecovery.shouldReoffer(true, false, VideoRecovery.MAX_REOFFERS));
        assertFalse(VideoRecovery.shouldReoffer(false, false, 0));
    }

    @Test public void negotiatedVideoNeedsNoReoffer() {
        assertFalse(VideoRecovery.shouldReoffer(true, true, 0));
    }

    @Test public void cameraIsNeverTurnedOnWithoutUserIntent() {
        assertFalse(VideoRecovery.shouldReoffer(false, false, 0));
        float[] samples = {0f, 0f, 0f, 0f, 0f, 0f};
        VideoRecovery.SendWatch watch = new VideoRecovery.SendWatch();
        int count = 0;
        for (int i = 0; i < samples.length; i++) {
            if (watch.update(i * 3_000L, false, true, false, samples[i])) count++;
        }
        assertEquals(0, count);
    }

    @Test public void overshootNeedsTwoConsecutiveSamplesOnMobile() {
        int streak = VideoRecovery.overshootStreak(0, false, 1_100f);
        assertFalse(VideoRecovery.overshoots(streak));
        streak = VideoRecovery.overshootStreak(streak, false, 1_200f);
        assertTrue(VideoRecovery.overshoots(streak));
    }
    @Test
    public void khongHaMucKhiHinhDungVaConLuotXinKhungKhoa() {
        VideoRecovery.FrozenGate g = new VideoRecovery.FrozenGate();
        // Số đo thật lúc kẹt (1,1 và 3,6 khung/giây) và chưa xin đủ lượt: bỏ qua mất gói.
        assertTrue(g.ignoreLoss(10_000, 1.1f, 0));
        assertTrue(g.ignoreLoss(12_000, 3.6f, 4));
    }

    @Test
    public void khongHaMucNgayLucVuaHoiVaChoOnDinhTruoc5Giay() {
        VideoRecovery.FrozenGate g = new VideoRecovery.FrozenGate();
        assertTrue(g.ignoreLoss(20_000, 15f, 2));
        assertTrue(g.ignoreLoss(24_000, 15f, 2));
        assertFalse(g.ignoreLoss(25_000, 15f, 2));
    }

    @Test
    public void choHaMotMucKhiDaXinDuLuotVanDung() {
        VideoRecovery.FrozenGate g = new VideoRecovery.FrozenGate();
        assertFalse(g.ignoreLoss(30_000, 0f, VideoRecovery.StartupKeyframe.MAX));
        assertFalse(g.ignoreLoss(31_000, -1f, 0));
    }

    @Test
    public void hinhDung2KhungGiayHetBoQuaSau12Giay() {
        VideoRecovery.FrozenGate g = new VideoRecovery.FrozenGate();
        for (long t = 0; t <= 12_000; t += 3_000) assertTrue("t=" + t, g.ignoreLoss(t, 2f, 0));
        assertFalse(g.ignoreLoss(15_000, 2f, 0));
    }

    @Test
    public void nhapNhayDuoiNguongKhongDatLaiDongHoDung() {
        VideoRecovery.FrozenGate g = new VideoRecovery.FrozenGate();
        assertTrue(g.ignoreLoss(0, 2f, 0));
        assertTrue(g.ignoreLoss(3_000, 6f, 0));   // vượt ngưỡng nhưng chưa đủ 5 giây ổn định
        assertTrue(g.ignoreLoss(6_000, 2f, 0));   // tụt lại: đồng hồ đứng vẫn tính từ 0
        assertTrue(g.ignoreLoss(9_000, 6f, 0));
        assertTrue(g.ignoreLoss(12_000, 2f, 0));
        assertFalse(g.ignoreLoss(15_000, 2f, 0)); // quá 12 giây kể từ lúc bắt đầu đứng
    }

    @Test
    public void chayOnDinhRoiDungLaiCoDong12Giay() {
        VideoRecovery.FrozenGate g = new VideoRecovery.FrozenGate();
        assertTrue(g.ignoreLoss(0, 2f, 0));
        assertTrue(g.ignoreLoss(3_000, 2f, 0));
        assertTrue(g.ignoreLoss(6_000, 20f, 0));  // bắt đầu ổn
        assertTrue(g.ignoreLoss(9_000, 20f, 0));
        assertFalse(g.ignoreLoss(12_000, 20f, 0)); // ổn đủ 5 giây: đợt kết thúc
        assertTrue(g.ignoreLoss(15_000, 2f, 0));   // đứng lại: đồng hồ 12 giây mới
        assertTrue(g.ignoreLoss(24_000, 2f, 0));
        assertFalse(g.ignoreLoss(30_000, 2f, 0));
    }

    @Test
    public void luongMoiSauHaMucKhongMoLai12Giay() {
        VideoRecovery.FrozenGate g = new VideoRecovery.FrozenGate();
        for (long t = 0; t <= 12_000; t += 3_000) g.ignoreLoss(t, 2f, 0);
        assertFalse(g.ignoreLoss(15_000, 2f, 0));
        // Luồng mới do hạ mức, hình chưa từng chạy ổn: không được mở lại 12 giây.
        g.reset();
        assertFalse(g.ignoreLoss(18_000, 2f, 0));
        assertFalse(g.ignoreLoss(21_000, 2f, 0));
    }

    @Test
    public void mayNhanDeNghiNhanHinhKhiDuLieuVanToi() {
        VideoRecovery.ReceiveReoffer r = new VideoRecovery.ReceiveReoffer();
        assertFalse(r.update(0, 800f, false, false));     // nhịp 1: chưa đủ
        assertTrue(r.update(3_000, 800f, false, false));  // nhịp 2 liên tiếp: đề nghị
        assertEquals(1, r.sent());
    }

    @Test
    public void khongDeNghiKhiDuLieuDungHan() {
        VideoRecovery.ReceiveReoffer r = new VideoRecovery.ReceiveReoffer();
        assertFalse(r.update(0, 800f, false, false));
        assertFalse(r.update(3_000, 10f, false, false));  // bên kia tắt camera: dữ liệu dừng, đếm lại
        assertFalse(r.update(6_000, 800f, false, false));
        assertEquals(0, r.sent());
    }

    @Test
    public void khongDeNghiKhiBan() {
        VideoRecovery.ReceiveReoffer r = new VideoRecovery.ReceiveReoffer();
        assertFalse(r.update(0, 800f, false, true));
        assertFalse(r.update(3_000, 800f, false, true));
        assertFalse(r.update(6_000, 800f, false, false));  // sau khi bận xong mới đếm lại từ đầu
    }

    @Test
    public void toiDaBaLanCachBonGiay() {
        VideoRecovery.ReceiveReoffer r = new VideoRecovery.ReceiveReoffer();
        assertFalse(r.update(0, 800f, false, false));
        assertTrue(r.update(3_000, 800f, false, false));   // lần 1
        assertFalse(r.update(6_000, 800f, false, false));  // nhịp 1 sau lần 1
        assertTrue(r.update(9_000, 800f, false, false));   // lần 2 (cách 6 giây)
        assertFalse(r.update(12_000, 800f, false, false));
        assertTrue(r.update(15_000, 800f, false, false));  // lần 3
        assertFalse(r.update(18_000, 800f, false, false));
        assertFalse(r.update(21_000, 800f, false, false)); // đã đủ 3 lần: không đề nghị nữa
        assertEquals(3, r.sent());
    }

    @Test
    public void nhanDuocHinhThiDatLaiSoLan() {
        VideoRecovery.ReceiveReoffer r = new VideoRecovery.ReceiveReoffer();
        assertFalse(r.update(0, 800f, false, false));
        assertTrue(r.update(3_000, 800f, false, false));
        assertFalse(r.update(6_000, 800f, true, false));    // chiều nhận đã bật: đặt lại
        assertEquals(0, r.sent());
    }

    @Test
    public void khungHinhThapKhiMangSachKhongHaMucTuHigh() {
        // Phòng tối, 10 khung/giây, mất gói chuỗi tổng đài 0: không dùng fps để hạ mức.
        assertEquals(-1f, VideoRecovery.guardFpsFor(10f, 60_000, true, 0f), 0f);
        // Mạng có mất gói: giữ quy tắc cũ.
        assertEquals(10f, VideoRecovery.guardFpsFor(10f, 60_000, true, 3.6f), 0f);
        // Không phải HIGH: giữ quy tắc cũ.
        assertEquals(10f, VideoRecovery.guardFpsFor(10f, 60_000, false, 0f), 0f);
        // Chưa có số đo mất gói: giữ quy tắc cũ.
        assertEquals(10f, VideoRecovery.guardFpsFor(10f, 60_000, true, -1f), 0f);
    }

    @Test
    public void khoangChoGiuaHaiLenhDoiMuc() {
        assertTrue(VideoRecovery.LEVEL_STEP_GAP_MS >= 600 && VideoRecovery.LEVEL_STEP_GAP_MS <= 800);
    }
}
