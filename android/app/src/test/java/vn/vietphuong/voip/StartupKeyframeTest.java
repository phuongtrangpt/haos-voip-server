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
    public void lapLaiCachNhauVaGioiHanSoLan() {
        VideoRecovery.StartupKeyframe k = new VideoRecovery.StartupKeyframe();
        assertTrue(k.update(T0 + 2_000, T0, true, true, 0f, 800f));
        assertFalse(k.update(T0 + 3_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 4_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 6_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 8_000, T0, true, true, 0f, 800f));
        assertTrue(k.update(T0 + 10_000, T0, true, true, 0f, 800f));
        // Đã đủ MAX (5) lần cho luồng này: không xin nữa.
        assertFalse(k.update(T0 + 12_000, T0, true, true, 0f, 800f));
        assertEquals(5, k.sent());
    }

    @Test
    public void resetKhiVeStreamsRunningMoiCoLuotMoi() {
        VideoRecovery.StartupKeyframe k = new VideoRecovery.StartupKeyframe();
        for (int i = 0; i < 5; i++) k.update(T0 + 2_000 + i * 2_000L, T0, true, true, 0f, 800f);
        k.reset();
        long t1 = T0 + 30_000;
        assertTrue(k.update(t1 + 2_000, t1, true, true, 0f, 800f));
    }
}
