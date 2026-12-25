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

    @Test public void logSequenceOnMobileForcesLowEvenWithoutQualityChange() {
        // Log: 1277 rồi 1074 kbps trên di động. Trần LOW phải có hiệu lực dù bộ chất lượng không đổi mức.
        VideoRecovery.MobileCap cap = new VideoRecovery.MobileCap();
        assertNull(cap.update(false, 1_277f));
        assertEquals(VideoQuality.Level.LOW, cap.update(false, 1_074f));
        VideoQuality.Level target = VideoRecovery.targetLevel(false, null, VideoQuality.Level.MID,
                cap.cap(), false);
        assertEquals(VideoQuality.Level.LOW, target);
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
        assertEquals(VideoQuality.Level.LOW, cap.cap());
        assertNull(cap.update(true, 1_500f));                // Wi-Fi bỏ trần
        assertNull(cap.update(false, 1_100f));               // quay lại di động: đo lại từ đầu
        assertEquals(VideoQuality.Level.LOW, cap.update(false, 1_100f));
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
}
