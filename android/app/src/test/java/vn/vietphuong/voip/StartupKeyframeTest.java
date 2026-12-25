package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StartupKeyframeTest {
    private static final long T0 = 100_000;

    @Test
    public void khongXinKhiChuaQuaThoiGianCho() {
        VideoRecovery.StartupKeyframe k = new VideoRecovery.StartupKeyframe();
        assertFalse(k.update(T0 + 1_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 2_000, T0, true, true, 0f, 800f));
    }

    @Test
    public void khongXinKhiKhongPhaiStreamsRunningHoacChuaNhanDuLieu() {
        VideoRecovery.StartupKeyframe k = new VideoRecovery.StartupKeyframe();
        // Đang đổi trạng thái (không StreamsRunning): SDK bỏ qua yêu cầu, không được tính vào lượt.
        assertFalse(k.update(T0 + 5_000, T0, false, true, 0f, 800f));
        assertEquals(0, k.sent());
        // Không có băng thông xuống: chưa nhận gì, không xin.
        assertFalse(k.update(T0 + 5_000, T0, true, true, 0f, 0f));
        // Không có số liệu khung hình: không xin.
        assertFalse(k.update(T0 + 5_000, T0, true, true, -1f, 800f));
    }

    @Test
    public void khongXinKhiKhungHinhDangChay() {
        VideoRecovery.StartupKeyframe k = new VideoRecovery.StartupKeyframe();
        assertFalse(k.update(T0 + 5_000, T0, true, true, 12f, 800f));
    }

    @Test
    public void haiYeuCauCachBaGiayVaToiDaNamTrongCuaSo() {
        VideoRecovery.StartupKeyframe k = new VideoRecovery.StartupKeyframe();
        assertTrue(k.update(T0 + 2_000, T0, true, true, 0f, 800f));
        // Chưa đủ 3 giây từ yêu cầu trước: không xin.
        assertFalse(k.update(T0 + 4_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 5_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 8_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 11_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 14_000, T0, true, true, 0f, 800f));
        // Đã đủ 5 lần trong 60 giây: chưa xin thêm.
        assertFalse(k.update(T0 + 17_000, T0, true, true, 0f, 800f));
        assertEquals(5, k.sent());
    }

    @Test
    public void khoiDongLaiKhongMoLaiNganSachTrongCuaSo() {
        VideoRecovery.StartupKeyframe k = new VideoRecovery.StartupKeyframe();
        assertTrue(k.update(T0 + 2_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 5_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 8_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 11_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 14_000, T0, true, true, 0f, 800f));
        // Khởi động lại 16 giây sau: vẫn đủ 5 yêu cầu trong cửa sổ, không xin thêm.
        long t1 = T0 + 30_000;
        k.reset(VideoRecovery.StartupKeyframe.SELF_RESTART_DELAY_MS);
        assertFalse(k.update(t1 + 2_000, t1, true, true, 0f, 800f));
        // Sau 60 giây trượt, các yêu cầu cũ hết hạn: cửa sổ mở lại.
        assertTrue(k.update(T0 + 66_000, t1, true, true, 0f, 800f));
        assertEquals(6, k.sent());
    }

    @Test
    public void sdkVuaXinThiNhuongVaTinhKhoangCachTuMocDo() {
        VideoRecovery.StartupKeyframe k = new VideoRecovery.StartupKeyframe();
        assertTrue(k.update(T0 + 2_000, T0, true, true, 0f, 800f));
        // SDK vừa tự xin tại 2500: bỏ lượt của ta, không tính vào ngân sách.
        k.yieldTo(T0 + 2_500);
        assertEquals(0, k.sent());
        assertEquals(0, k.recent(T0 + 2_500));
        // Khoảng cách tính từ 2500: 4000 chưa đủ 3 giây, 5500 thì đủ.
        assertFalse(k.update(T0 + 4_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 5_500, T0, true, true, 0f, 800f));
    }
}
