package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Kiểm thử logic đổi mức một bước: kiểm chứng, lật kiểu hiển thị, từ chối, bỏ cách, hủy giữa chừng. */
public class OneStepLevelTest {
    private static final VideoQuality.Level HIGH = VideoQuality.Level.HIGH;
    private static final VideoQuality.Level MID = VideoQuality.Level.MID;
    private static final String A = "Hybrid";
    private static final String B = "BlackBars";
    private static final VideoQuality.LevelChange.Action APPLY = VideoQuality.LevelChange.Action.APPLY_AND_SEND;
    private static final VideoQuality.LevelChange.Action SEND_RO = VideoQuality.LevelChange.Action.SEND_RECV_ONLY;

    // Kiểm chứng: có listener log của SDK, bằng chứng là dòng "Display mode changed".

    @Test
    public void coListenerThiBangChungKhoiDongLaiLaThanhCong() {
        assertEquals(VideoQuality.OneStep.OK,
                VideoQuality.oneStepVerdict(800, true, true, true, false));
    }

    @Test
    public void coListenerKhongCoBangChungThiChoRoiDuPhong() {
        assertEquals(VideoQuality.OneStep.WAIT,
                VideoQuality.oneStepVerdict(2_999, true, false, true, true));
        assertEquals(VideoQuality.OneStep.FALLBACK,
                VideoQuality.oneStepVerdict(3_000, true, false, true, true));
    }

    @Test
    public void khoiDongLaiMaKhongDungCoThiKhongOk() {
        // Vòng 11: có khởi động lại nhưng cỡ gửi không khớp cỡ đã chọn (MID_LOW bị SDK bỏ qua trước đây): không ok,
        // chờ hết hạn rồi sang cách hai bước.
        assertEquals(VideoQuality.OneStep.WAIT,
                VideoQuality.oneStepVerdict(1_000, true, true, false, true));
        assertEquals(VideoQuality.OneStep.FALLBACK,
                VideoQuality.oneStepVerdict(3_000, true, true, false, true));
        assertEquals(VideoQuality.OneStep.OK,
                VideoQuality.oneStepVerdict(1_000, true, true, true, true));
    }

    // Không có listener: chỉ dùng kích thước sau StreamsRunning.

    @Test
    public void khongListenerThiDungKichThuocSauStreamsRunning() {
        assertEquals(VideoQuality.OneStep.OK,
                VideoQuality.oneStepVerdict(500, false, false, true, true));
        assertEquals(VideoQuality.OneStep.WAIT,
                VideoQuality.oneStepVerdict(500, false, false, true, false));
        assertEquals(VideoQuality.OneStep.WAIT,
                VideoQuality.oneStepVerdict(500, false, false, false, true));
        assertEquals(VideoQuality.OneStep.FALLBACK,
                VideoQuality.oneStepVerdict(3_000, false, false, false, true));
    }

    @Test
    public void kichThuocKhongPhanBietChieuXoay() {
        assertTrue(VideoQuality.sameSize(720, 1280, HIGH));
        assertTrue(VideoQuality.sameSize(1280, 720, HIGH));
        assertFalse(VideoQuality.sameSize(640, 480, HIGH));
        assertFalse(VideoQuality.sameSize(0, 0, HIGH));
    }

    // Lật kiểu hiển thị: chỉ lật khi lần lật trước đã được luồng dùng.

    @Test
    public void latKieuKhiLanTruocDaDuocDung() {
        assertEquals(B, VideoQuality.nextDisplayMode(A, A, A, B));
        assertEquals(A, VideoQuality.nextDisplayMode(B, B, A, B));
    }

    @Test
    public void giuNguyenKhiLanLatTruocChuaDuocDung() {
        // Đã lật thành B nhưng luồng còn dùng A: không lật tiếp, để re-INVITE kế tiếp khởi động lại.
        assertEquals(B, VideoQuality.nextDisplayMode(B, A, A, B));
        assertEquals(A, VideoQuality.nextDisplayMode(A, B, A, B));
    }

    // Từ chối và thử lại: không đánh dấu cách một bước vô dụng.

    @Test
    public void tuChoiThuLaiBaLanRoiSangHaiBuoc() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        assertEquals(APPLY, c.beginOneStep(HIGH, MID, 0));
        assertEquals(APPLY, c.onFailure(100));          // từ chối lần 1: thử lại
        assertEquals(VideoQuality.LevelChange.Stage.ONESTEP, c.stage());
        assertEquals(APPLY, c.onFailure(200));          // từ chối lần 2: thử lại
        assertEquals(APPLY, c.onFailure(300));          // từ chối lần 3: thử lại
        assertEquals(VideoQuality.LevelChange.Stage.ONESTEP, c.stage());
        assertEquals(SEND_RO, c.onFailure(400));        // từ chối lần 4: hết lượt, sang hai bước
        assertEquals(VideoQuality.LevelChange.Stage.RECV_ONLY, c.stage());
    }

    @Test
    public void demTuChoiDatLaiKhiBatDauCachMotBuocMoi() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.beginOneStep(HIGH, MID, 0);
        c.onFailure(100);
        c.onFailure(200);
        c.beginOneStep(HIGH, MID, 1_000);
        assertEquals(APPLY, c.onFailure(1_100));
        assertEquals(APPLY, c.onFailure(1_200));
    }

    @Test
    public void boCachMotBuocKhongTinhLaTuChoi() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.beginOneStep(HIGH, MID, 0);
        assertEquals(SEND_RO, c.abandonOneStep(3_000));
        assertEquals(VideoQuality.LevelChange.Stage.RECV_ONLY, c.stage());
        // Bước hai bước vẫn đúng: recvonly, rồi gửi trở lại tới khi xong.
        assertEquals(APPLY, c.onStreamsRunning(3_100, true));
        assertEquals(VideoQuality.LevelChange.Action.DONE, c.onStreamsRunning(3_200, true));
        assertEquals(MID, c.result());
    }

    @Test
    public void thanhCongMotBuocVaDoiCachQuaDoiMuc() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        assertEquals(APPLY, c.beginOneStep(HIGH, MID, 1_000));
        assertEquals(MID, c.levelToApply());
        assertEquals(1_000, c.stageStartedAt());
        // StreamsRunning trong cách một bước không tự quyết định: bên gọi kiểm chứng.
        assertEquals(VideoQuality.LevelChange.Action.NONE, c.onStreamsRunning(1_500, true));
        assertEquals(VideoQuality.LevelChange.Stage.ONESTEP, c.stage());
        assertEquals(VideoQuality.LevelChange.Action.DONE, c.oneStepSucceeded());
        assertFalse(c.active());
        assertEquals(MID, c.result());
    }

    // Hủy giữa chừng: về trạng thái nghỉ, không còn bước nào được tiếp tục.

    @Test
    public void huyGiuaChungCachMotBuocVeTrangThaiNghi() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.beginOneStep(HIGH, MID, 0);
        c.cancel();
        assertFalse(c.active());
        assertEquals(HIGH, c.result());
        assertEquals(VideoQuality.LevelChange.Action.NONE, c.oneStepSucceeded());
        assertEquals(VideoQuality.LevelChange.Action.NONE, c.onOneStepRejected(100));
        assertEquals(VideoQuality.LevelChange.Action.NONE, c.abandonOneStep(3_000));
        assertEquals(VideoQuality.LevelChange.Action.NONE, c.onStreamsRunning(3_100, true));
    }

    @Test
    public void cachMotBuocKhongTinhQuaHanTrongLevelChange() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.beginOneStep(HIGH, MID, 0);
        assertFalse(c.timedOut(60_000));
    }

    @Test
    public void thoiHanSendBackLa3Giay() {
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.begin(MID, HIGH, 0);
        assertEquals(APPLY, c.onStreamsRunning(100, true));
        assertEquals(VideoQuality.LevelChange.Stage.SEND_BACK, c.stage());
        // Bước SEND_BACK bắt đầu lúc 100 ms, nên quá hạn 3 giây tính từ đó.
        assertFalse(c.timedOut(3_099));
        assertTrue(c.timedOut(3_100));
        VideoQuality.LevelChange r = new VideoQuality.LevelChange();
        r.begin(MID, HIGH, 0);
        assertFalse(r.timedOut(9_999));
        assertTrue(r.timedOut(10_000));
    }

    // Mốc khung khóa và grace khi khởi động lại.

    @Test
    public void khungKhoaSauDoiMucDungMocNgan() {
        VideoRecovery.StartupKeyframe k = new VideoRecovery.StartupKeyframe();
        long t0 = 100_000;
        k.reset(VideoRecovery.StartupKeyframe.SELF_RESTART_DELAY_MS);
        assertFalse(k.update(t0 + 500, t0, true, true, 0f, 800f));
        assertTrue(k.update(t0 + 750, t0, true, true, 0f, 800f));
        // Lần xin trước lúc 750 ms, nên lần sau phải đợi đủ khoảng cách 3 giây (ngân sách trượt vẫn giữ nguyên).
        k.reset(VideoRecovery.StartupKeyframe.DELAY_MS);
        assertFalse(k.update(t0 + 1_000, t0, true, true, 0f, 800f));
        assertFalse(k.update(t0 + 2_000, t0, true, true, 0f, 800f));
        assertFalse(k.update(t0 + 3_749, t0, true, true, 0f, 800f));
        assertTrue(k.update(t0 + 3_750, t0, true, true, 0f, 800f));
    }

    @Test
    public void nhipReceiveReofferBa() {
        assertEquals(3_000, VideoRecovery.ReceiveReoffer.GAP_MS);
    }

    @Test
    public void graceKhoiDongLaiBaGiay() {
        assertEquals(3_000, VideoRecovery.RESTART_GRACE_MS);
    }

    @Test
    public void nhanDangBangChungKhoiDongLai() {
        assertEquals(SdkVideoLog.DISPLAY_RESTART,
                SdkVideoLog.classify("Display mode changed.. Stopping current stream (0x1)"));
    }
    @Test
    public void duPhongCachMotBuocChiCachMotKhoangNgan() {
        // Dự phòng sau một bước không phải thất bại của lệnh: khoảng cách phải nhỏ hơn độ trễ thử lại ngẫu nhiên.
        assertTrue(VideoRecovery.LEVEL_STEP_GAP_MS < VideoQuality.retryDelayMs(0));
    }

    @Test
    public void tuChoiBaLanThiThuLaiRoiMoiSangHaiBuoc() {
        // Từ chối ngay (update trả khác 0) không phải bằng chứng cách một bước vô dụng: thử lại tối đa 3 lần.
        VideoQuality.LevelChange c = new VideoQuality.LevelChange();
        c.beginOneStep(HIGH, MID, 0);
        assertEquals(APPLY, c.onOneStepRejected(700));
        assertEquals(APPLY, c.onOneStepRejected(1_400));
        assertEquals(APPLY, c.onOneStepRejected(2_100));
        assertEquals(VideoQuality.LevelChange.Stage.ONESTEP, c.stage());
        assertEquals(VideoQuality.LevelChange.Action.SEND_RECV_ONLY, c.onOneStepRejected(2_800));
        assertEquals(VideoQuality.LevelChange.Stage.RECV_ONLY, c.stage());
    }

}
