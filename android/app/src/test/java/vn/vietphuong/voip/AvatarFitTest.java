package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class AvatarFitTest {
    private static final int MAX = 232;
    private static final int MIN = 96;

    /** Đủ chỗ thì giữ cỡ tối đa. */
    @Test
    public void duChoThiGiuCoToiDa() {
        assertEquals(MAX, AvatarFit.targetPx(1000, 600, MAX, MIN));
    }

    /** Thiếu chỗ thì co đúng phần còn trống. */
    @Test
    public void thieuChoThiCoVuaPhanConTrong() {
        assertEquals(200, AvatarFit.targetPx(1000, 800, MAX, MIN));
    }

    /** Quá chật thì dừng ở cỡ tối thiểu (phần còn lại cuộn). */
    @Test
    public void quaChatThiDungOCoToiThieu() {
        assertEquals(MIN, AvatarFit.targetPx(500, 900, MAX, MIN));
    }

    /** Ảnh bên trong tỉ lệ theo khung: 168/232 của cỡ khung. */
    @Test
    public void anhBenTrongTiLeTheoKhung() {
        assertEquals(168, AvatarFit.innerPx(232, 232, 168));
        assertEquals(69, AvatarFit.innerPx(96, 232, 168));
    }
}
