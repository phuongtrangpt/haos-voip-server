package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VideoQualityTest {
    private static final VideoQuality.Level MID = VideoQuality.Level.MID;
    private static final VideoQuality.Level HIGH = VideoQuality.Level.HIGH;
    private static final VideoQuality.Level LOW = VideoQuality.Level.LOW;

    private static VideoQuality.Sample sample(float fps, boolean unmetered, VideoQuality.Level remote) {
        return new VideoQuality.Sample(fps, unmetered, true, remote);
    }

    // ----- Mức bắt đầu và băng thông -----

    @Test
    public void khongCoTinHieuThiBatDauVua() {
        assertEquals(MID, VideoQuality.effectiveCap(true, true, null));
    }

    @Test
    public void wifiKhongTinhPhiVaBenKiaCaoThiBatDauCao() {
        assertEquals(HIGH, VideoQuality.effectiveCap(true, true, HIGH));
    }

    @Test
    public void diDongLuonVuaDuBenKiaCao() {
        assertEquals(MID, VideoQuality.effectiveCap(false, true, HIGH));
    }

    @Test
    public void tranBenKiaThapThiLayTranDo() {
        assertEquals(LOW, VideoQuality.effectiveCap(true, true, LOW));
    }

    @Test
    public void khongDuCameraThiKhongCao() {
        assertEquals(MID, VideoQuality.effectiveCap(true, false, HIGH));
    }

    @Test
    public void diDong400KbpsDiToiUploadCuaCore() {
        assertEquals(400, VideoQuality.kbps(MID, false));
        assertEquals(500, VideoQuality.uploadKbps(MID, false));
    }

    @Test
    public void wifiCaoLenUpload1900() {
        assertEquals(1800, VideoQuality.kbps(HIGH, true));
        assertEquals(1900, VideoQuality.uploadKbps(HIGH, true));
    }

    @Test
    public void khongDoiUploadKhiMucThapHon() {
        assertEquals(300, VideoQuality.uploadKbps(LOW, false));
    }

    // ----- Chiều gửi -----

    @Test
    public void tranBenKiaGiamThiHaNgay() {
        VideoQuality q = new VideoQuality();
        q.reset(HIGH, 0);
        VideoQuality.Decision d = q.update(1_000, sample(15f, true, MID));
        assertTrue(d.changed);
        assertEquals(MID, d.level);
    }

    @Test
    public void mangDiDongThiHaNgay() {
        VideoQuality q = new VideoQuality();
        q.reset(HIGH, 0);
        VideoQuality.Decision d = q.update(1_000, sample(15f, false, HIGH));
        assertEquals(MID, d.level);
        assertTrue(d.changed);
    }

    @Test
    public void tranBenKiaTangPhaiCho20Giay() {
        VideoQuality q = new VideoQuality();
        q.reset(MID, 0);
        for (long t = 1_000; t < 20_000; t += 1_000) {
            assertFalse(q.update(t, sample(15f, true, HIGH)).changed);
        }
        assertTrue(q.update(20_000, sample(15f, true, HIGH)).changed);
        assertEquals(HIGH, q.level());
    }

    @Test
    public void txFpsThapOCaoQuaMuoiLamGiayThiVeVuaVaCamSauNamPhut() {
        VideoQuality q = new VideoQuality();
        q.reset(HIGH, 0);
        VideoQuality.Decision d = null;
        for (long t = 0; t <= 15_000; t += 1_000) d = q.update(t, sample(4f, true, HIGH));
        assertTrue(d.changed);
        assertEquals(MID, q.level());
        // Vẫn VỪA lúc 4 phút, dù bên kia cho CAO (cấm 5 phút từ lúc 15 giây).
        assertFalse(q.update(240_000, sample(15f, true, HIGH)).changed);
        // Hết cấm và đủ 20 giây kể từ lần đổi thì mới lên CAO lại.
        VideoQuality.Decision up = q.update(320_000, sample(15f, true, HIGH));
        assertTrue(up.changed);
        assertEquals(HIGH, q.level());
    }

    @Test
    public void camera10FpsOTrenHinh720LaBiPhatSauMuoiLamGiay() {
        // Máy tính bảng ở 720p chỉ đạt khoảng 10 khung hình/giây: phải về VỪA (ngưỡng cũ 8 bỏ sót).
        VideoQuality q = new VideoQuality();
        q.reset(HIGH, 0);
        VideoQuality.Decision d = null;
        for (long t = 0; t <= 15_000; t += 1_000) d = q.update(t, sample(10f, true, HIGH));
        assertTrue(d.changed);
        assertEquals(MID, q.level());
    }

    @Test
    public void thieuSangThoangQuaVaVuotLaiKhongBiPhat() {
        VideoQuality q = new VideoQuality();
        q.reset(HIGH, 0);
        for (long t = 0; t <= 10_000; t += 1_000) q.update(t, sample(5f, true, HIGH));
        // Khung hình hồi lại trước khi hết 15 giây: bộ đếm về 0.
        for (long t = 11_000; t <= 30_000; t += 1_000) q.update(t, sample(20f, true, HIGH));
        assertEquals(HIGH, q.level());
    }

    @Test
    public void thangGiuaCoBacTrungGianVaDoiMotBuoc() {
        assertEquals(VideoQuality.Level.MID_LOW, VideoQuality.lower(MID));
        assertEquals(LOW, VideoQuality.lower(VideoQuality.Level.MID_LOW));
        assertEquals(MID, VideoQuality.higher(VideoQuality.Level.MID_LOW));
        assertEquals(VideoQuality.Level.MID_LOW, VideoQuality.higher(LOW));
        assertEquals(null, VideoQuality.lower(LOW));
        assertEquals(null, VideoQuality.higher(HIGH));
    }

    @Test
    public void mucTrungGianDungDuoi400KbpsVaKhongTinhNhuVuaDiDong() {
        assertEquals(300, VideoQuality.kbps(VideoQuality.Level.MID_LOW, false));
        assertEquals(300, VideoQuality.kbps(VideoQuality.Level.MID_LOW, true));
        assertEquals(400, VideoQuality.uploadKbps(VideoQuality.Level.MID_LOW, false));
        // Vòng 11: 480x360 không có trong danh sách SDK nên bị bỏ qua; mức này dùng CIF 352x288.
        assertEquals(352, VideoQuality.Level.MID_LOW.width);
        assertEquals(288, VideoQuality.Level.MID_LOW.height);
    }

    /** Mọi mức phải có cỡ nằm trong danh sách SDK, nếu không SDK bỏ qua lệnh đặt cỡ và hình giữ cỡ cũ (vòng 11). */
    @Test
    public void moiMucCoCoTrongDanhSachSdk() {
        for (VideoQuality.Level l : VideoQuality.Level.values()) {
            boolean inList = false;
            for (int[] s : VideoQuality.SDK_SIZES) {
                if (VideoQuality.sameDefinition(l.width, l.height, s[0], s[1])) inList = true;
            }
            assertTrue(l + " không có trong danh sách SDK", inList);
            int[] d = VideoQuality.supportedDefinition(l.width, l.height);
            assertTrue(VideoQuality.sameDefinition(d[0], d[1], l.width, l.height));
        }
    }

    /** Cỡ ngoài danh sách: chọn cỡ lớn nhất không vượt cỡ yêu cầu (480x360 -> CIF), và chiều dọc vẫn khớp. */
    @Test
    public void coNgoaiDanhSachChonCoThapHonGanNhat() {
        int[] a = VideoQuality.supportedDefinition(480, 360);
        assertEquals(352, a[0]);
        assertEquals(288, a[1]);
        int[] b = VideoQuality.supportedDefinition(1920, 1080);
        assertEquals(1280, b[0]);
        assertEquals(720, b[1]);
        assertTrue(VideoQuality.sameDefinition(720, 1280, 1280, 720));
    }

    @Test
    public void txFpsThapOMucVuaKhongGiamMuc() {
        VideoQuality q = new VideoQuality();
        q.reset(MID, 0);
        for (long t = 0; t <= 60_000; t += 1_000) q.update(t, sample(4f, true, MID));
        assertEquals(MID, q.level());
    }

    @Test
    public void resetXoaCamVaDatLaiMucBatDau() {
        VideoQuality q = new VideoQuality();
        q.reset(HIGH, 0);
        for (long t = 0; t <= 8_000; t += 1_000) q.update(t, sample(4f, true, HIGH));
        q.reset(HIGH, 10_000);
        assertEquals(HIGH, q.level());
    }

    // ----- Trần chiều nhận -----

    @Test
    public void tranNhanTheoSuHaoGioiVaJitter() {
        assertEquals(LOW, VideoQuality.receiverCap(true, 6f, 10f));
        assertEquals(LOW, VideoQuality.receiverCap(true, 0f, 90f));
        assertEquals(MID, VideoQuality.receiverCap(true, 2.5f, 10f));
        assertEquals(MID, VideoQuality.receiverCap(false, 0f, 0f));
        assertEquals(HIGH, VideoQuality.receiverCap(true, 0f, 10f));
    }

    @Test
    public void mayNhanBatDauCaoKhiWifiVaVuaKhiDiDong() {
        VideoQuality.ReceiveCap wifi = new VideoQuality.ReceiveCap();
        wifi.reset(true);
        assertEquals(HIGH, wifi.level());
        VideoQuality.ReceiveCap mobile = new VideoQuality.ReceiveCap();
        mobile.reset(false);
        assertEquals(MID, mobile.level());
    }

    @Test
    public void mayNhanChuyenDiDongHaNgay() {
        VideoQuality.ReceiveCap cap = new VideoQuality.ReceiveCap();
        cap.reset(true);
        assertEquals(MID, cap.update(0, HIGH, false));
    }

    @Test
    public void mayNhanXauSauSauGiayThiHaMotMuc() {
        VideoQuality.ReceiveCap cap = new VideoQuality.ReceiveCap();
        cap.reset(true);
        assertEquals(HIGH, cap.update(0, LOW, true));
        assertEquals(HIGH, cap.update(5_000, LOW, true));
        assertEquals(MID, cap.update(6_000, LOW, true));
    }

    @Test
    public void mayNhanTangSauHaiMuoiGiayTot() {
        VideoQuality.ReceiveCap cap = new VideoQuality.ReceiveCap();
        cap.reset(false);
        assertEquals(MID, cap.update(0, HIGH, true));
        assertEquals(MID, cap.update(19_000, HIGH, true));
        assertEquals(HIGH, cap.update(20_000, HIGH, true));
    }

    @Test
    public void mucVuaTangRoiHongThiCamSauBaMuoiGiay() {
        VideoQuality.ReceiveCap cap = new VideoQuality.ReceiveCap();
        cap.reset(true);
        assertEquals(HIGH, cap.update(0, LOW, true));
        assertEquals(MID, cap.update(6_000, LOW, true));
        // Tăng lại được HIGH rồi lại hạ trong 20 giây: cấm HIGH 60 giây.
        for (long t = 7_000; t <= 27_000; t += 1_000) cap.update(t, HIGH, true);
        assertEquals(HIGH, cap.level());
        for (long t = 28_000; t <= 34_000; t += 1_000) cap.update(t, LOW, true);
        assertEquals(MID, cap.level());
        for (long t = 40_000; t <= 90_000; t += 1_000) cap.update(t, HIGH, true);
        assertEquals(MID, cap.level());
        for (long t = 91_000; t <= 110_000; t += 1_000) cap.update(t, HIGH, true);
        assertEquals(HIGH, cap.level());
    }

    // ----- Máy trạng thái đổi mức (hai re-INVITE) -----

    @Test
    public void doiMucThanhCong() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        assertEquals(VideoQuality.LevelChange.Action.SEND_RECV_ONLY, c.begin(MID, HIGH, 0));
        assertTrue(c.active());
        assertEquals(VideoQuality.LevelChange.Action.APPLY_AND_SEND, c.onStreamsRunning(1_000, true));
        assertEquals(HIGH, c.levelToApply());
        assertEquals(VideoQuality.LevelChange.Action.DONE, c.onStreamsRunning(2_000, true));
        assertEquals(HIGH, c.result());
        assertFalse(c.active());
    }

    @Test
    public void loiBuocMotThuLaiRoiBoCuoc() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.begin(MID, HIGH, 0);
        assertEquals(VideoQuality.LevelChange.Action.SEND_RECV_ONLY, c.onFailure(100));
        assertEquals(VideoQuality.LevelChange.Action.SEND_RECV_ONLY, c.onFailure(200));
        assertEquals(VideoQuality.LevelChange.Action.GIVE_UP, c.onFailure(300));
        assertEquals(MID, c.result());
        assertFalse(c.active());
    }

    @Test
    public void loiBuocHaiKhoiPhucMucCu() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.begin(MID, HIGH, 0);
        c.onStreamsRunning(1_000, true);
        assertEquals(VideoQuality.LevelChange.Action.APPLY_AND_SEND, c.onFailure(1_100));
        assertEquals(VideoQuality.LevelChange.Action.APPLY_AND_SEND, c.onFailure(1_200));
        // Thử hết ba lần ở CAO: khôi phục VỪA.
        assertEquals(VideoQuality.LevelChange.Action.APPLY_AND_SEND, c.onFailure(1_300));
        assertEquals(MID, c.levelToApply());
        assertEquals(VideoQuality.LevelChange.Action.DONE, c.onStreamsRunning(1_400, true));
        assertEquals(MID, c.result());
    }

    @Test
    public void khoiPhucCungLoiThiBoCuocVaTraMucCu() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.begin(MID, HIGH, 0);
        c.onStreamsRunning(1_000, true);
        c.onFailure(1_100);
        c.onFailure(1_200);
        c.onFailure(1_300);
        assertEquals(VideoQuality.LevelChange.Action.APPLY_AND_SEND, c.onFailure(1_400));
        assertEquals(VideoQuality.LevelChange.Action.APPLY_AND_SEND, c.onFailure(1_500));
        assertEquals(VideoQuality.LevelChange.Action.GIVE_UP, c.onFailure(1_600));
        assertEquals(MID, c.result());
        assertFalse(c.active());
    }

    @Test
    public void quaHanThiCoiLaLoi() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.begin(MID, HIGH, 0);
        assertFalse(c.timedOut(9_999));
        assertTrue(c.timedOut(10_000));
        assertEquals(VideoQuality.LevelChange.Action.SEND_RECV_ONLY, c.onFailure(10_000));
    }

    @Test
    public void huyGiuaChungVeNghi() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.begin(MID, HIGH, 0);
        c.cancel();
        assertFalse(c.active());
        assertEquals(MID, c.result());
        assertEquals(VideoQuality.LevelChange.Action.NONE, c.onFailure(100));
        assertEquals(VideoQuality.LevelChange.Action.NONE, c.onStreamsRunning(100, true));
    }

    // ----- Re-INVITE bị từ chối: StreamsRunning với hướng cũ không được coi là thành công -----

    @Test
    public void buocMotBiTuChoiThiThuLai() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.begin(MID, HIGH, 0);
        assertEquals(VideoQuality.LevelChange.Action.SEND_RECV_ONLY, c.onStreamsRunning(1_000, false));
        assertTrue(c.active());
        assertEquals(VideoQuality.LevelChange.Stage.RECV_ONLY, c.stage());
    }

    @Test
    public void buocHaiBiTuChoiThiApDungLaiChuKhongXemLaXong() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.begin(MID, HIGH, 0);
        assertEquals(VideoQuality.LevelChange.Action.APPLY_AND_SEND, c.onStreamsRunning(1_000, true));
        assertEquals(VideoQuality.LevelChange.Action.APPLY_AND_SEND, c.onStreamsRunning(2_000, false));
        assertEquals(VideoQuality.LevelChange.Stage.SEND_BACK, c.stage());
        assertTrue(c.active());
    }

    @Test
    public void tuChoiLienTucThiBoCuocVeMucCu() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.begin(MID, HIGH, 0);
        c.onStreamsRunning(1_000, true);
        c.onStreamsRunning(2_000, false);
        c.onStreamsRunning(3_000, false);
        c.onStreamsRunning(4_000, false);
        assertEquals(VideoQuality.LevelChange.Action.APPLY_AND_SEND, c.onStreamsRunning(5_000, false));
        assertEquals(MID, c.levelToApply());
    }

    // ----- Độ trễ thử lại, hạn trần, suy hao, ân hạn hình -----

    @Test
    public void doTreThuLaiTu3000Den4000() {
        assertEquals(3_000, VideoQuality.retryDelayMs(0));
        assertEquals(4_000, VideoQuality.retryDelayMs(1_000));
        assertEquals(4_000, VideoQuality.retryDelayMs(-1));
        for (int r = -5_000; r <= 5_000; r += 37) {
            long d = VideoQuality.retryDelayMs(r);
            assertTrue(d >= 3_000 && d <= 4_000);
        }
    }

    @Test
    public void hanTranBenKiaTheoLoaiCuocGoi() {
        assertEquals(45_000, VideoQuality.remoteCapStaleMs(true));
        assertEquals(150_000, VideoQuality.remoteCapStaleMs(false));
    }

    @Test
    public void suyHaoChieuNhanLayXauHonKhiDangNhanHinh() {
        assertEquals(6f, VideoQuality.signalLoss(1f, 6f, true), 0.0001f);
        assertEquals(1f, VideoQuality.signalLoss(1f, 6f, false), 0.0001f);
    }

    @Test
    public void anHanHinhKhiBenKiaNgungGuiGiuHaiGiay() {
        VideoQuality.RemoteVideoGrace g = new VideoQuality.RemoteVideoGrace();
        for (long t = 0; t <= 60_000; t += 1_000) {
            assertFalse(g.update(t, true));
            assertTrue(g.showing(t, true));
        }
        // Chuyển sang không gửi lúc 61 giây: mốc là thời điểm chuyển, không phải lần gửi cuối cùng được ghi.
        assertTrue(g.update(61_000, false));
        assertTrue(g.showing(61_000, false));
        assertTrue(g.showing(62_000, false));
        assertFalse(g.showing(63_000, false));
    }

    @Test
    public void anHanKhongApDungKhiBenKiaChuaTungGui() {
        VideoQuality.RemoteVideoGrace g = new VideoQuality.RemoteVideoGrace();
        for (long t = 0; t <= 10_000; t += 1_000) {
            assertFalse(g.update(t, false));
            assertFalse(g.showing(t, false));
        }
    }

    @Test
    public void anHanKhiBenKiaGoMVideoVanHienHinh() {
        // Gỡ m=video ngay sau khi đang gửi: không cần đàm phán còn video, hình vẫn hiện trong 2 giây.
        VideoQuality.RemoteVideoGrace g = new VideoQuality.RemoteVideoGrace();
        g.update(0, true);
        assertTrue(g.update(1_000, false));
        assertTrue(g.showing(2_000, false));
        assertFalse(g.showing(3_500, false));
    }
}
