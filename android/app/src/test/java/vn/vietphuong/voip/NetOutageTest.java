package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class NetOutageTest {
    private static final long T = 10_000;
    /** Tốc độ gói tính theo phần mười gói/giây: 500 = thoại (50 gói/s), 25 = Opus DTX (2,5 gói/s), 5 = keepalive (0,5 gói/s). */
    private static final int SPEECH = 500;
    private static final int DTX = 25;
    private static final int KEEPALIVE = 5;

    private static long pk(long t, int tenthsPerSecond) {
        return t * tenthsPerSecond / 10_000;
    }

    @Test
    public void matMangHanHienNgayVaKetThucSauMuoiLamGiay() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        long loss = T + 1_000;
        o.onNetwork(loss, false);
        assertEquals(NetOutage.Step.SHOW_LOSS, o.next(loss, true, false));
        assertTrue(o.inLossEpisode());
        assertEquals(NetOutage.Step.NONE, o.next(loss + 14_999, true, false));
        assertEquals(NetOutage.Step.END, o.next(loss + NetOutage.LOSS_WAIT_MS, true, false));
        // Đã kết thúc thì không làm gì thêm.
        assertEquals(NetOutage.Step.NONE, o.next(loss + 16_000, true, false));
        assertFalse(o.inLossEpisode());
    }

    @Test
    public void coMangLaiLuc5GiayThiNoiLaiKhiCoGoiTieng() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        long loss = T;
        o.onNetwork(loss, false);
        assertEquals(NetOutage.Step.SHOW_LOSS, o.next(loss, true, false));
        o.onNetwork(loss + 5_000, true);
        assertEquals(NetOutage.Step.NONE, o.next(loss + 5_500, true, false));
        // Vòng 16: mẫu 500 ms; tiếng 50 gói/giây từ giây 6 đạt khi cửa sổ 4 giây có đủ 6 gói (khoảng giây thứ 7).
        NetOutage.Step got = NetOutage.Step.NONE;
        for (long x = 6_000; x <= 9_000 && got != NetOutage.Step.RECOVERED; x += 500) {
            o.onSample(loss + x, pk(loss + x, SPEECH));
            got = o.next(loss + x, true, false);
            if (got == NetOutage.Step.RECOVERED) {
                assertTrue("nối lại ở giây " + x / 1000, x <= 8_000);
            }
        }
        assertEquals(NetOutage.Step.RECOVERED, got);
        assertTrue(o.recoveredAfterMs() <= 8_000);
        // Sau khi nối lại không còn mốc mất mạng: không kết thúc theo 20 giây. Im lặng từ gói tiếng cuối
        // (giây 8) thì hiện "Đang kết nối lại…" sau 5 giây, còn kết thúc chỉ ở mốc 25 giây.
        // Tiếng dừng từ giây 7 (số đếm đứng yên): cửa sổ 4 giây còn đạt vài nhịp, rồi đồng hồ im lặng chạy;
        // chữ hiện khi đã im đủ 5 giây sau khi cửa sổ trống, tức khoảng giây 10 đến 14.
        long pkEnd = pk(loss + 7_000, SPEECH);
        long shownAt = -1;
        for (long x = 7_500; x <= 13_000 && shownAt < 0; x += 500) {
            o.onSample(loss + x, pkEnd);
            if (o.next(loss + x, true, false) == NetOutage.Step.SHOW_SILENCE) shownAt = x;
        }
        assertTrue("hiện chữ lúc " + shownAt, shownAt >= 10_000 && shownAt <= 14_000);
        assertFalse(o.inLossEpisode());
    }

    @Test
    public void coMangLaiLuc14GiayVaCoTiengTruocMocCungThiKhongKetThuc() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        long loss = T;
        o.onNetwork(loss, false);
        o.next(loss, true, false);
        o.onNetwork(loss + 14_000, true);
        // Vòng 16: lấy mẫu 500 ms như máy thật; tiếng 50 gói/giây về từ giây 18 và phải thành RECOVERED trước mốc 20 giây.
        NetOutage.Step last = NetOutage.Step.NONE;
        for (long x = 14_500; x <= 20_000; x += 500) {
            o.onSample(loss + x, pk(loss + x, x >= 18_000 ? SPEECH : 0));
            NetOutage.Step s = o.next(loss + x, true, false);
            if (s != NetOutage.Step.NONE) last = s;
            if (s == NetOutage.Step.RECOVERED || s == NetOutage.Step.END) break;
        }
        assertEquals(NetOutage.Step.RECOVERED, last);
    }

    @Test
    public void coMangLaiLuc14GiayNhungKhongCoTiengThiKetThucTaiHaiMuoiGiay() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        long loss = T;
        o.onNetwork(loss, false);
        o.next(loss, true, false);
        o.onNetwork(loss + 14_000, true);
        assertEquals(NetOutage.Step.NONE, o.next(loss + NetOutage.LOSS_CAP_MS - 1, true, false));
        assertEquals(NetOutage.Step.END, o.next(loss + NetOutage.LOSS_CAP_MS, true, false));
    }

    @Test
    public void matMangNhieuLanKhongCongDonThoiGianCho() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        long loss = T;
        o.onNetwork(loss, false);
        assertEquals(NetOutage.Step.SHOW_LOSS, o.next(loss, true, false));
        o.onNetwork(loss + 3_000, true);
        assertEquals(NetOutage.Step.NONE, o.next(loss + 3_000, true, false));
        // Mất lại: mốc vẫn tính từ lần mất đầu tiên, không từ lần này.
        o.onNetwork(loss + 4_000, false);
        assertEquals(NetOutage.Step.NONE, o.next(loss + 4_000, true, false));
        o.onNetwork(loss + 6_000, true);
        assertEquals(NetOutage.Step.NONE, o.next(loss + NetOutage.LOSS_CAP_MS - 1, true, false));
        assertEquals(NetOutage.Step.END, o.next(loss + NetOutage.LOSS_CAP_MS, true, false));
    }

    @Test
    public void mangVanCoNhungMatMangHanVaKhongCoGoiTiengThiKetThucSauMuoiLamGiay() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        o.onNetwork(T, false);
        assertEquals(NetOutage.Step.SHOW_LOSS, o.next(T, true, false));
        assertEquals(NetOutage.Step.END, o.next(T + NetOutage.LOSS_CAP_MS, false, false));
    }

    @Test
    public void goiKeepaliveKhongTinhLaTiengNenHienImLangSauBaGiay() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        for (long t = T; t <= T + 3_000; t += 500) {
            o.onSample(t, pk(t, KEEPALIVE));
        }
        assertEquals(NetOutage.Step.NONE, o.next(T + 2_999, true, false));
        assertEquals(NetOutage.Step.SHOW_SILENCE, o.next(T + 5_000, true, false));
    }

    @Test
    public void goiDtxTinhLaTiengNenKhongHienImLang() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        for (long t = T; t <= T + 10_000; t += 500) {
            o.onSample(t, pk(t, DTX));
            assertEquals(NetOutage.Step.NONE, o.next(t, true, false));
        }
    }

    @Test
    public void imLangKetThucSauHaiMuoiLamGiayTinhTuGoiTiengCuoi() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        for (long t = T; t <= T + 5_000; t += 500) {
            o.onSample(t, pk(t, KEEPALIVE));
        }
        assertEquals(NetOutage.Step.SHOW_SILENCE, o.next(T + 5_000, true, false));
        assertEquals(NetOutage.Step.NONE, o.next(T + 24_999, true, false));
        assertEquals(NetOutage.Step.END, o.next(T + NetOutage.SILENCE_END_MS, true, false));
    }

    @Test
    public void coGoiTiengTroLaiThiBoChuImLang() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        for (long t = T; t <= T + 5_000; t += 500) {
            o.onSample(t, pk(t, KEEPALIVE));
        }
        assertEquals(NetOutage.Step.SHOW_SILENCE, o.next(T + 5_000, true, false));
        assertEquals(NetOutage.Step.NONE, o.next(T + 5_000, true, false));
        // Vòng 15: tiếng phải đạt hai cửa sổ liền nhau, nên xóa chữ ở khoảng 6 đến 7 giây (không ngay ở mẫu đầu tiên).
        long clearedAt = -1;
        for (long t = T + 5_500; t <= T + 7_000; t += 500) {
            o.onSample(t, pk(t, SPEECH));
            if (o.next(t, true, false) == NetOutage.Step.CLEAR && clearedAt < 0) clearedAt = t - T;
        }
        assertTrue("clearedAt=" + clearedAt, clearedAt >= 6_000 && clearedAt <= 7_000);
        assertEquals(NetOutage.Step.NONE, o.next(T + 7_500, true, false));
    }

    @Test
    public void giuMayKhongDoImLangVaKhongHienChu() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        assertEquals(NetOutage.Step.NONE, o.next(T + 10_000, true, true));
        assertEquals(NetOutage.Step.NONE, o.next(T + 20_000, true, true));
        // Bỏ giữ máy: mốc được làm mới, chưa đủ 3 giây thì chưa hiện.
        assertEquals(NetOutage.Step.NONE, o.next(T + 20_000, true, false));
        assertEquals(NetOutage.Step.NONE, o.next(T + 22_000, true, false));
    }

    @Test
    public void chuaNoiHoacDangDoiLuongThiKhongDoImLang() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        assertEquals(NetOutage.Step.NONE, o.next(T + 10_000, false, false));
        assertEquals(NetOutage.Step.NONE, o.next(T + 20_000, false, false));
    }

    @Test
    public void matMangTrongLucDoiLuongVanCoMocRieng() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        o.onNetwork(T, false);
        assertEquals(NetOutage.Step.SHOW_LOSS, o.next(T, false, false));
        assertEquals(NetOutage.Step.END, o.next(T + NetOutage.LOSS_WAIT_MS, false, false));
    }

    /** Mất mạng hẳn 15 giây mà không có mạng lại thì kết thúc đúng tại 15 giây, không sớm hơn (mốc đã chốt). */
    @Test
    public void matMangHanDungMocMuoiLamGiay() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        o.onNetwork(T, false);
        o.next(T, true, false);
        assertEquals(NetOutage.Step.NONE, o.next(T + 14_999, false, false));
        assertEquals(NetOutage.Step.END, o.next(T + 15_000, false, false));
    }

    /** Không có số đếm gói RTP (SDK không cung cấp): không bao giờ coi là im lặng, dù chờ bao lâu. */
    @Test
    public void khongCoSoDemGoiThiKhongDoImLang() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        for (long t = T; t <= T + 60_000; t += 500) {
            o.onSample(t, -1);
            assertEquals(NetOutage.Step.NONE, o.next(t, true, false));
        }
    }

    /**
     * Đo tốc độ theo cửa sổ 3 giây (nhịp của CallWatch): keepalive 0,5 gói/giây (1,5 gói) không đạt ngưỡng 6 gói,
     * còn 7 gói trong 3 giây (khoảng 2,3 gói/giây) đạt.
     */
    @Test
    public void tocDoTrenCuaSoBaGiayPhanBietKeepaliveVaTieng() {
        // Vòng 16: cửa sổ trượt 4 giây, mỗi mẫu chặn theo khoảng thời gian thật; cần đủ 6 gói và ít nhất 3 mẫu có gói.
        NetOutage.AudioRate keep = new NetOutage.AudioRate();
        long p = 0;
        assertFalse(keep.onSample(0, p));
        for (long t = 2_000; t <= 20_000; t += 2_000) {
            p += 1; // keepalive 0,5 gói/giây
            assertFalse(keep.onSample(t, p));
        }
        NetOutage.AudioRate dtx = new NetOutage.AudioRate();
        long q = 0;
        assertFalse(dtx.onSample(0, q));
        long first = -1;
        for (long t = 500; t <= 6_000 && first < 0; t += 500) {
            q += 1; // DTX: khoảng 2 gói/giây, mỗi mẫu 1 gói
            if (dtx.onSample(t, q)) first = t;
        }
        assertTrue("DTX đạt lúc " + first, first >= 2_500 && first <= 4_000);
        NetOutage.AudioRate burst = new NetOutage.AudioRate();
        assertFalse(burst.onSample(0, 0));
        assertFalse(burst.onSample(500, 0));
        assertFalse(burst.onSample(1_000, 5)); // cụm 5 gói trong một mẫu: chặn còn 2
        assertFalse(burst.onSample(1_500, 5));
        assertFalse(burst.onSample(2_000, 5));
        assertFalse(burst.onSample(2_500, 5));
        // Số đếm giảm (re-INVITE đặt lại bộ đếm): không tính âm, bắt đầu lại.
        assertFalse(burst.onSample(3_000, 0));
        assertFalse(burst.onSample(3_500, 3));
        // Không có số liệu thì đặt lại cửa sổ.
        assertFalse(burst.onSample(4_000, -1));
    }

    /** Gói tiếng về trong lúc đang hiện "Đang kết nối lại…" (không mất mạng): bỏ chữ, không kết thúc. */
    @Test
    public void imLangXongVaCoTiengThiBoChuKhongKetThuc() {
        NetOutage o = new NetOutage();
        o.onTalkStart(T);
        for (long t = T; t <= T + 4_000; t += 500) {
            o.onSample(t, pk(t, KEEPALIVE));
        }
        assertEquals(NetOutage.Step.SHOW_SILENCE, o.next(T + 5_000, true, false));
        // Vòng 15: xóa chữ khi có hai cửa sổ tiếng liền nhau (khoảng 1 đến 2 giây sau khi tiếng về).
        long clearedAt = -1;
        for (long t = T + 4_500; t <= T + 6_500; t += 500) {
            o.onSample(t, pk(t, SPEECH));
            if (o.next(t, true, false) == NetOutage.Step.CLEAR && clearedAt < 0) clearedAt = t - T;
        }
        assertTrue("clearedAt=" + clearedAt, clearedAt >= 5_000 && clearedAt <= 6_500);
        assertFalse(o.inLossEpisode());
        assertEquals(NetOutage.Step.NONE, o.next(T + 7_000, true, false));
    }
}
