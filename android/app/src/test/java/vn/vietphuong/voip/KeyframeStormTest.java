package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Kiểm thử bộ đếm khung khóa hỏng lặp, trần nhận cưỡng bức và điều kiện mạng ổn định trước khi đổi mức. */
public class KeyframeStormTest {
    private static final VideoQuality.Level HIGH = VideoQuality.Level.HIGH;
    private static final VideoQuality.Level MID = VideoQuality.Level.MID;
    private static final VideoQuality.Level MID_LOW = VideoQuality.Level.MID_LOW;

    @Test
    public void baLanTrongMotPhutThiHaTuHighXuongMid() {
        VideoRecovery.KeyframeStorm s = new VideoRecovery.KeyframeStorm();
        assertNull(s.onRequest(0, HIGH));
        assertNull(s.onRequest(10_000, HIGH));
        assertEquals(MID, s.onRequest(20_000, HIGH));
    }

    @Test
    public void saukhiKichHoatCanBaLanMoiChoBacKeTiep() {
        VideoRecovery.KeyframeStorm s = new VideoRecovery.KeyframeStorm();
        s.onRequest(0, HIGH);
        s.onRequest(10_000, HIGH);
        assertEquals(MID, s.onRequest(20_000, HIGH));
        // Ở MID vẫn bị xin liên tục: cần thêm ba lần mới xuống MID_LOW.
        assertNull(s.onRequest(30_000, MID));
        assertNull(s.onRequest(40_000, MID));
        assertEquals(MID_LOW, s.onRequest(50_000, MID));
    }

    @Test
    public void cacLanNgoaiCuaSoKhongTinh() {
        VideoRecovery.KeyframeStorm s = new VideoRecovery.KeyframeStorm();
        assertNull(s.onRequest(0, HIGH));
        assertNull(s.onRequest(30_000, HIGH));
        // Lần 0 đã quá 60 giây khi tới lần 70 giây: chỉ còn hai lần trong cửa sổ, chưa đủ ngưỡng.
        assertNull(s.onRequest(70_000, HIGH));
    }

    @Test
    public void mucThapHonMidKhongHaThem() {
        VideoRecovery.KeyframeStorm s = new VideoRecovery.KeyframeStorm();
        s.onRequest(0, MID_LOW);
        s.onRequest(1_000, MID_LOW);
        assertNull(s.onRequest(2_000, MID_LOW));
    }

    @Test
    public void tranCuongBucGioiHanLenVaHetHan() {
        VideoQuality.ReceiveCap cap = new VideoQuality.ReceiveCap();
        cap.reset(true);
        assertEquals(HIGH, cap.level());
        // Hạ ngay khi đặt trần, rồi không được lên trên trần trong thời gian giữ.
        assertEquals(MID, cap.setCeiling(MID, 300_000));
        for (long t = 0; t < 300_000; t += 1_000) {
            assertFalse(cap.update(t, HIGH, true).ordinal() > MID.ordinal());
        }
    }

    @Test
    public void mangPhaiOnDinhMoDuocDoiMuc() {
        assertFalse(VideoRecovery.networkSettled(10_000, 5_000, false));
        assertFalse(VideoRecovery.networkSettled(9_999, 5_000, true));
        assertTrue(VideoRecovery.networkSettled(10_000, 5_000, true));
        assertTrue(VideoRecovery.networkSettled(1_000, -1, true));
    }

    @Test
    public void lightThoatSauHaiMuoiGiayChoDuDangKyLai() {
        // Chưa đăng ký lại: chặn đổi mức đến 20 giây kể từ lần đổi mạng, sau đó cho đổi mức.
        assertFalse(VideoRecovery.networkSettled(19_999, 0, false));
        assertTrue(VideoRecovery.networkSettled(20_000, 0, false));
        assertTrue(VideoRecovery.networkSettled(60_000, 0, false));
        // Chưa từng có đổi mạng: không có lý do để chặn, nhưng vẫn cần đăng ký.
        assertFalse(VideoRecovery.networkSettled(60_000, -1, false));
    }
}
