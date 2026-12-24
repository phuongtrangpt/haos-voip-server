package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AnswerActivityControlsTest {
    /** Đủ điều kiện tự ẩn: chế độ gọn, đang đàm thoại, không giữ máy, không kết thúc, không hộp thoại, không thông báo, không trợ năng. */
    private static boolean base(boolean compact) {
        return AnswerActivity.canAutoHide(compact, true, false, false, false, false, false);
    }

    @Test
    public void tuDongAnKhiDuDieuKien() {
        assertTrue(base(true));
    }

    @Test
    public void khongTuAnKhiChuaCoHinhHoacChuaDamThoai() {
        assertFalse(base(false));
        assertFalse(AnswerActivity.canAutoHide(true, false, false, false, false, false, false));
    }

    @Test
    public void khongTuAnKhiGiuMayHoacDangKetThuc() {
        assertFalse(AnswerActivity.canAutoHide(true, true, true, false, false, false, false));
        assertFalse(AnswerActivity.canAutoHide(true, true, false, true, false, false, false));
    }

    @Test
    public void khongTuAnKhiCoHopThoaiHoacThongBao() {
        assertFalse(AnswerActivity.canAutoHide(true, true, false, false, true, false, false));
        assertFalse(AnswerActivity.canAutoHide(true, true, false, false, false, true, false));
    }

    @Test
    public void khongTuAnKhiBatTroNang() {
        assertFalse(AnswerActivity.canAutoHide(true, true, false, false, false, false, true));
    }

    @Test
    public void trangThaiThuongKhongLaThongBao() {
        assertTrue(AnswerActivity.isSteadyStatus(null));
        assertTrue(AnswerActivity.isSteadyStatus(""));
        assertTrue(AnswerActivity.isSteadyStatus("   "));
        assertTrue(AnswerActivity.isSteadyStatus(AnswerActivity.STATUS_TALKING));
        assertTrue(AnswerActivity.isSteadyStatus(AnswerActivity.STATUS_HELD));
        assertFalse(AnswerActivity.isSteadyStatus("Đang đổ chuông…"));
        assertFalse(AnswerActivity.isSteadyStatus("Máy lẻ đang bận."));
    }

    @Test
    public void dongHopThoaiChoPhepTuAnKhiKhongConHopThoai() {
        // Hộp thoại đã đóng: không còn lý do giữ điều khiển hiện.
        assertTrue(AnswerActivity.canAutoHide(true, true, false, false, false, false, false));
    }

    @Test
    public void dongTrangThaiKhacDamThoaiThiHien() {
        assertFalse(AnswerActivity.showStatusLine(null));
        assertFalse(AnswerActivity.showStatusLine("  "));
        assertFalse(AnswerActivity.showStatusLine(AnswerActivity.STATUS_TALKING));
        assertTrue(AnswerActivity.showStatusLine(AnswerActivity.STATUS_HELD));
        assertTrue(AnswerActivity.showStatusLine("Chưa nhận được hình từ bên kia"));
    }

    @Test
    public void hoTroChiKhiCoDichVuDocHoacCongTac() {
        assertFalse(AnswerActivity.assistiveNeeds(false, false, false));
        assertTrue(AnswerActivity.assistiveNeeds(true, false, false));
        assertTrue(AnswerActivity.assistiveNeeds(false, true, false));
        assertTrue(AnswerActivity.assistiveNeeds(false, false, true));
    }

    @Test
    public void thoiGianAnKhongDuoiBonGiay() {
        assertEquals(4000L, AnswerActivity.hideDelayMs(0L));
        assertEquals(4000L, AnswerActivity.hideDelayMs(3000L));
        assertEquals(10000L, AnswerActivity.hideDelayMs(10000L));
    }
}
