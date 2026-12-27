package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class FreezeWatchTest {
    private static final VideoQuality.Level HIGH = VideoQuality.Level.HIGH;
    private static final VideoQuality.Level MID = VideoQuality.Level.MID;

    /**
     * Phát lại đoạn 21:38:49-21:39:13 của máy Samsung (nhật ký R5CT50RDN4E). Mốc tương đối theo ms của đoạn
     * (49 000 = 21:38:49,000). Giả định: hình đứng từ 52,0 s (lấy mẫu 500 ms, mẫu đầu có fpsRx 0); đăng ký SIP xong
     * 51,226 s; bên kia báo trần MID lúc 49,249 s. Không mô phỏng KEYFRAME_WAIT, chỉ dùng fps giải mã.
     * Thực tế (log): hạ trần nhận 57,836 s; máy gửi hạ 57,851 s (bị hoãn tới khi ổn định 5 giây).
     */
    @Test
    public void phatLaiDongThoiGianKhungTuNhatKy() {
        VideoRecovery.FreezeWatch fw = new VideoRecovery.FreezeWatch();
        long regAt = 51_226;
        long peerCapAt = 49_249;
        long lastVfu = -1;
        List<Long> keyframes = new ArrayList<>();
        long lowerAt = -1;
        long urgentAt = -1;
        for (long now = 49_000; now <= 60_000; now += 500) {
            float rx = now < 52_000 ? 25f : 0f;
            long since = lastVfu < 0 ? -1 : now - lastVfu;
            VideoRecovery.FreezeWatch.Result r = fw.update(now, true, rx, since);
            if (r.keyframe) {
                keyframes.add(now);
                lastVfu = now;
            }
            if (r.lower && lowerAt < 0) lowerAt = now;
            boolean peerDown = now >= peerCapAt;
            boolean registered = now >= regAt;
            if (urgentAt < 0 && peerDown && VideoRecovery.urgentDownAllowed(now, regAt, registered)) urgentAt = now;
        }
        assertEquals(Arrays.asList(53_500L, 54_500L, 55_500L), keyframes);
        assertEquals(55_000L, lowerAt);
        assertEquals(53_500L, urgentAt);
        // So với thực tế: hạ trần nhận sớm hơn 2,8 giây, máy gửi sớm hơn 4,3 giây.
        assertTrue(lowerAt < 57_836);
        assertTrue(urgentAt < 57_851);
    }

    @Test
    public void chopNhoangDuoi15GiayKhongXinVaKhongHa() {
        VideoRecovery.FreezeWatch fw = new VideoRecovery.FreezeWatch();
        for (long t = 0; t < 1_000; t += 250) assertEquals(false, fw.update(t, true, 0f, -1).keyframe);
        VideoRecovery.FreezeWatch.Result r = fw.update(1_000, true, 25f, -1);
        assertFalse(r.keyframe);
        assertFalse(r.lower);
    }

    @Test
    public void dungLapLaiHaNgayTrongMotPhut() {
        VideoRecovery.FreezeWatch fw = new VideoRecovery.FreezeWatch();
        // Đợt 1: đứng 2 giây rồi hồi, chưa hạ (mới 2 giây, không lặp).
        for (long t = 0; t <= 2_000; t += 500) fw.update(t, true, 0f, -1);
        fw.update(2_500, true, 25f, -1);
        // Đợt 2 cách 8 giây: đủ 1,5 giây thì hạ ngay, không chờ 3 giây.
        VideoRecovery.FreezeWatch.Result hit = null;
        for (long t = 10_000; t <= 11_500; t += 500) {
            VideoRecovery.FreezeWatch.Result r = fw.update(t, true, 0f, -1);
            if (r.lower) hit = r;
        }
        assertTrue(hit != null);
    }

    @Test
    public void moiDotDungChiHaMotLan() {
        VideoRecovery.FreezeWatch fw = new VideoRecovery.FreezeWatch();
        int lowers = 0;
        for (long t = 0; t <= 20_000; t += 500) {
            if (fw.update(t, true, 0f, -1).lower) lowers++;
        }
        assertEquals(1, lowers);
    }

    @Test
    public void khungKhoaToiDaBaLuotMoiDot() {
        VideoRecovery.FreezeWatch fw = new VideoRecovery.FreezeWatch();
        int kf = 0;
        long lastVfu = -1;
        for (long t = 0; t <= 20_000; t += 100) {
            long since = lastVfu < 0 ? -1 : t - lastVfu;
            if (fw.update(t, true, 0f, since).keyframe) {
                kf++;
                lastVfu = t;
            }
        }
        assertEquals(3, kf);
    }

    @Test
    public void khongXinTrongVongMotGiayKeTuLanXinTruoc() {
        VideoRecovery.FreezeWatch fw = new VideoRecovery.FreezeWatch();
        for (long t = 0; t < 1_500; t += 100) fw.update(t, true, 0f, -1);
        assertFalse(fw.update(1_600, true, 0f, 500).keyframe);
        assertTrue(fw.update(1_700, true, 0f, 1_000).keyframe);
    }

    @Test
    public void khongActiveThiDatLai() {
        VideoRecovery.FreezeWatch fw = new VideoRecovery.FreezeWatch();
        for (long t = 0; t <= 4_000; t += 500) fw.update(t, true, 0f, -1);
        fw.update(4_500, false, 0f, -1);
        assertEquals(0, fw.keyframes());
        assertFalse(fw.update(5_000, true, 0f, -1).lower);
    }

    @Test
    public void dataChuaCoThiGiuTrangThai() {
        VideoRecovery.FreezeWatch fw = new VideoRecovery.FreezeWatch();
        // Đứng từ 0; xin đúng một lần lúc 1,5 giây, lượt sau cách ít nhất 1 giây (theo mốc đã xin).
        for (long t = 0; t <= 1_500; t += 500) fw.update(t, true, 0f, -1);
        assertEquals(1, fw.keyframes());
        fw.update(2_000, true, 0f, 500);
        // Chưa có số liệu fps: giữ trạng thái đợt (một lượt đã xin lúc 1,5 giây), không hạ, không xin thêm.
        assertFalse(fw.update(2_500, true, -1f, -1).lower);
        assertEquals(1, fw.keyframes());
    }

    @Test
    public void quyetDinhUrgentChiKhiDaDangKyVaQuaHaiGiay() {
        assertFalse(VideoRecovery.urgentDownAllowed(10_000, 9_000, false));
        assertFalse(VideoRecovery.urgentDownAllowed(10_999, 9_000, true));
        assertTrue(VideoRecovery.urgentDownAllowed(11_000, 9_000, true));
        assertTrue(VideoRecovery.urgentDownAllowed(10_000, -1, true));
    }

    @Test
    public void trenNhanGiuTranSauKhiHaRoiTangLaiTungBac() {
        VideoQuality.ReceiveCap cap = new VideoQuality.ReceiveCap();
        cap.reset(true);
        cap.setCeiling(MID, 55_000 + VideoRecovery.FreezeWatch.HOLD_MS);
        assertEquals(MID, cap.update(55_000, HIGH, true));
        for (long t = 56_000; t < 115_000; t += 500) assertEquals(MID, cap.update(t, HIGH, true));
        // Hết 60 giây trần (115 giây): tăng lại một bậc sau 20 giây tốt liên tục, không nhảy thẳng về CAO.
        assertEquals(MID, cap.update(115_000, HIGH, true));
        assertEquals(MID, cap.update(115_500, HIGH, true));
        assertEquals(HIGH, cap.update(116_000, HIGH, true));
    }
}
