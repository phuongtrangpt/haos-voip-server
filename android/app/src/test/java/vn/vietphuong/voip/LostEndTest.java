package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LostEndTest {
    @Test
    public void matKetNoiGiuCauRoiDong() {
        assertEquals("Mất kết nối, hãy gọi lại", LostEnd.status(true, "Cuộc gọi đã kết thúc."));
        assertEquals(4_000, LostEnd.closeDelayMs(true, 1_200));
        assertEquals(1_200, LostEnd.closeDelayMs(false, 1_200));
    }

    @Test
    public void ketThucBinhThuongGiuCauCu() {
        assertEquals("Cuộc gọi đã kết thúc.", LostEnd.status(false, "Cuộc gọi đã kết thúc."));
    }

    @Test
    public void matKetNoiKhongTinhLaNguoiDungBamKetThuc() {
        assertFalse(LostEnd.byMe(true, true));
        assertTrue(LostEnd.byMe(true, false));
        assertFalse(LostEnd.byMe(false, false));
    }

    @Test
    public void nguoiDungBamTrongLucGiuCauThiDongLuon() {
        assertTrue(LostEnd.closeNowOnEnd(true));
        assertFalse(LostEnd.closeNowOnEnd(false));
    }
}
