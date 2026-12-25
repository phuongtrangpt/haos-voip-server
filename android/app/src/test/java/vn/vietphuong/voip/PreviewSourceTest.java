package vn.vietphuong.voip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PreviewSourceTest {
    @Test
    public void uuTienKichThuocDangGui() {
        // Hình đang gửi đã theo chiều hiển thị: dùng đúng số đó, bất kể mức.
        assertArrayEquals(new int[]{1280, 720}, PreviewFit.sourceSize(1280, 720, 640, 480, false));
        assertArrayEquals(new int[]{720, 1280}, PreviewFit.sourceSize(720, 1280, 1280, 720, true));
    }

    @Test
    public void chuaGuiThiSuyTuMucVaChieuCuaSo() {
        // Mức 640x480 (4:3): cửa sổ ngang thì 640x480, dọc thì 480x640.
        assertArrayEquals(new int[]{640, 480}, PreviewFit.sourceSize(0, 0, 640, 480, true));
        assertArrayEquals(new int[]{480, 640}, PreviewFit.sourceSize(0, 0, 640, 480, false));
        // Mức 1280x720 (16:9): cửa sổ dọc thì 720x1280.
        assertArrayEquals(new int[]{720, 1280}, PreviewFit.sourceSize(0, 0, 1280, 720, false));
    }

    @Test
    public void khongBietGiThiTraKhong() {
        assertArrayEquals(new int[]{0, 0}, PreviewFit.sourceSize(0, 0, 0, 0, false));
    }

    @Test
    public void motChieuBangKhongLaChuaBiet() {
        assertArrayEquals(new int[]{0, 0}, PreviewFit.sourceSize(1280, 0, 0, 0, true));
    }
    @Test
    public void chuaTaoCoreHoacTatCameraThiKhongDatTiLe() {
        // Core chưa tạo (Log native chưa nạp) hoặc camera tắt: không được gọi setAspectRatio.
        assertFalse(PreviewFit.shouldSetAspect(false, 720, 1280, 0, 0));
        assertFalse(PreviewFit.shouldSetAspect(false, 720, 1280, 720, 1280));
    }

    @Test
    public void kichThuocNguonKhongHopLeThiKhongDat() {
        assertFalse(PreviewFit.shouldSetAspect(true, 0, 0, 0, 0));
        assertFalse(PreviewFit.shouldSetAspect(true, 720, 0, 0, 0));
    }

    @Test
    public void chiDatKhiKichThuocDoi() {
        assertTrue(PreviewFit.shouldSetAspect(true, 720, 1280, 0, 0));
        assertFalse(PreviewFit.shouldSetAspect(true, 720, 1280, 720, 1280));
        assertTrue(PreviewFit.shouldSetAspect(true, 1280, 720, 720, 1280));
    }
}
