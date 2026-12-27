package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Phát lại hai dòng thời gian của máy Samsung (bản thử 2, full-sam.log, 00:11:53-00:16:08). Mốc tính bằng ms
 * kể từ 00:14:00,000 (00:14:56,176 = 56 176). Số mất gói lấy từ dòng VIDEO_NET (mỗi 5 giây, giữ đến mẫu kế tiếp).
 * Mất gói tiếng không có mốc theo thời gian trong log, nên giả định 0 trong phát lại (chỉ mất gói hình/chuỗi là đủ để
 * kích hoạt). Nhịp xét của ứng dụng là 3 giây.
 */
public class LinkReliefTest {

    /** Mất gói chuỗi tổng đài, mất gói hình nhận tại mốc (ms) theo log VIDEO_NET. */
    private static float chainAt(long t) {
        if (t < 56_176) return 10f;
        if (t < 62_180) return 82.4f;   // 00:14:56,176 - 00:15:02,180
        if (t < 68_220) return 84.8f;
        return 49.6f;                   // từ 00:15:08 đến khi hồi phục
    }

    private static float mineAt(long t) {
        if (t < 56_176) return 0f;
        if (t < 62_180) return 76.6f;
        if (t < 68_220) return 85.2f;
        return 72.7f;
    }

    /** Sau 96 giây (00:15:36) mạng sạch; trước đó vẫn nghẽn như log. */
    private static boolean networkClean(long t) {
        return t >= 96_000;
    }

    private static float chainNow(long t) {
        return networkClean(t) ? 0f : chainAt(t);
    }

    private static float mineNow(long t) {
        return networkClean(t) ? 0f : mineAt(t);
    }

    /**
     * Dòng thời gian A: nghẽn từ 56,2 s (mẫu nghẽn đầu tiên) tới khi mạng sạch. Mong đợi: tắt camera tạm ở nhịp 59,2 s
     * (không cần re-INVITE), không bật lại khi còn nghẽn, bật lại sau khi sạch đủ 20 giây và đã tắt ít nhất 20 giây.
     * Trước đây: máy gửi cố re-INVITE HIGH->MID từ 56,186 s, mọi lần bị từ chối, và chỉ hạ được lúc 15:21 (đo).
     */
    @Test
    public void tatCameraTamKhiNghenNangKhongCanReInvite() {
        VideoRecovery.LinkRelief relief = new VideoRecovery.LinkRelief();
        long pauseAt = -1;
        long resumeAt = -1;
        boolean sawResumeWhileNghen = false;
        for (long t = 56_200; t <= 120_000; t += 3_000) {
            float c = chainNow(t);
            float m = mineNow(t);
            VideoRecovery.LinkRelief.Action a = relief.update(t, true, true, c, 0f, m);
            if (a == VideoRecovery.LinkRelief.Action.PAUSE && pauseAt < 0) pauseAt = t;
            if (a == VideoRecovery.LinkRelief.Action.RESUME) {
                if (resumeAt < 0) resumeAt = t;
                if (!networkClean(t)) sawResumeWhileNghen = true;
            }
        }
        assertEquals(59_200L, pauseAt);
        assertFalse(sawResumeWhileNghen);
        // Mạng sạch từ 96 giây; mẫu sạch đầu tiên ở nhịp 98,2 giây; 20 giây sạch liên tục -> bật lại ở nhịp 119,2 giây.
        assertEquals(119_200L, resumeAt);
        assertTrue(resumeAt - pauseAt >= VideoRecovery.MIN_PAUSE_MS);
    }

    /**
     * Dòng thời gian B: đăng ký thất bại lúc 90,030 s (00:15:30,030), đăng ký Ok lại 96,700 s (00:15:36,700). Re-INVITE
     * đổi mức lúc 89,797 s (RECV_ONLY) đã gây treo ở Updating. Mong đợi: không re-INVITE nào được phép trong
     * khoảng 89,797 - 120,030 s (mạng còn nghẽn, hoặc vừa đăng ký thất bại trong 30 giây); sau đó mới được phép.
     */
    @Test
    public void khongReInviteKhiMangNghenHoacVuaDangKyHong() {
        long severeLast = 89_200; // mẫu nghẽn gần nhất trước 89,797 s (nhịp 3 giây)
        long regFailAt = 90_030;
        assertFalse(VideoRecovery.linkCalm(89_797, severeLast, -1));
        assertFalse(VideoRecovery.linkCalm(96_700, 96_000, regFailAt));
        assertFalse(VideoRecovery.linkCalm(119_000, 96_000, regFailAt));
        assertTrue(VideoRecovery.linkCalm(120_030, 96_000, regFailAt));
    }

    @Test
    public void nghenNgantrenBaNhipKhongTatCamera() {
        VideoRecovery.LinkRelief relief = new VideoRecovery.LinkRelief();
        assertEquals(VideoRecovery.LinkRelief.Action.NONE, relief.update(0, true, true, 80f, 0f, 0f));
        assertEquals(VideoRecovery.LinkRelief.Action.NONE, relief.update(3_000, true, true, 5f, 0f, 0f));
        assertFalse(relief.paused());
    }

    @Test
    public void nguoiDungTatCameraThiKhongTuBatLai() {
        VideoRecovery.LinkRelief relief = new VideoRecovery.LinkRelief();
        relief.update(0, true, true, 80f, 0f, 0f);
        assertEquals(VideoRecovery.LinkRelief.Action.PAUSE, relief.update(3_000, true, true, 80f, 0f, 0f));
        // Người dùng tự đổi camera: bỏ trạng thái tự tắt, không có lệnh bật lại sau đó.
        relief.userToggled();
        assertFalse(relief.paused());
        for (long t = 6_000; t <= 60_000; t += 3_000) {
            assertEquals(VideoRecovery.LinkRelief.Action.NONE, relief.update(t, true, true, 0f, 0f, 0f));
        }
    }

    @Test
    public void tatMicHoacKhongCoHinhThiKhongTuTat() {
        VideoRecovery.LinkRelief relief = new VideoRecovery.LinkRelief();
        for (long t = 0; t <= 9_000; t += 3_000) {
            assertEquals(VideoRecovery.LinkRelief.Action.NONE, relief.update(t, true, false, 90f, 0f, 0f));
        }
        assertEquals(VideoRecovery.LinkRelief.Action.NONE, relief.update(12_000, false, true, 90f, 0f, 0f));
    }

    @Test
    public void mucNghenVaVfuMotGiay() {
        assertTrue(VideoRecovery.severeLoss(25f, 0f, 0f));
        assertTrue(VideoRecovery.severeLoss(0f, 15f, 0f));
        assertTrue(VideoRecovery.severeLoss(0f, 0f, 25f));
        assertFalse(VideoRecovery.severeLoss(24.9f, 14.9f, 24.9f));
        // Phát lại: lượt INFO đầu lúc 44,162 s, các lượt tiếp theo trong cùng 6 ms bị chặn.
        assertFalse(VideoRecovery.vfuAllowed(6));
        assertFalse(VideoRecovery.vfuAllowed(999));
        assertTrue(VideoRecovery.vfuAllowed(1_000));
        assertTrue(VideoRecovery.vfuAllowed(-1));
    }
}
