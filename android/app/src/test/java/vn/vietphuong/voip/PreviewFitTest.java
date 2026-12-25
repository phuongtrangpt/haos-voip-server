package vn.vietphuong.voip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PreviewFitTest {
    /** Các kích thước hình thực tế: dọc và ngang của 4:3, 16:9, 1:1, và kích thước 640x480, 1280x720, 720x1280. */
    private static final int[][] FRAMES = {
            {640, 480}, {480, 640}, {1280, 720}, {720, 1280}, {320, 240}, {240, 320},
            {480, 360}, {360, 480}, {720, 720}, {1280, 960}, {960, 1280},
    };

    private static void assertSameAspect(int frameW, int frameH, int[] card) {
        double want = (double) frameW / frameH;
        double got = (double) card[0] / card[1];
        // Làm tròn từng cạnh theo dp: sai lệch tỉ lệ dưới 3% với mọi khung đang dùng.
        assertTrue("khung " + card[0] + "x" + card[1] + " không đúng tỉ lệ " + frameW + "x" + frameH,
                Math.abs(got - want) / want < 0.03);
    }

    @Test
    public void tiLeKhungBangTiLeHinhVoiMoiKichThuoc() {
        for (int[] f : FRAMES) {
            assertSameAspect(f[0], f[1], PreviewFit.cardDp(false, f[0], f[1]));
            assertSameAspect(f[0], f[1], PreviewFit.cardDp(true, f[0], f[1]));
        }
    }

    @Test
    public void hinhNgangLamKhungNgangHinhDocLamKhungDoc() {
        assertTrue(PreviewFit.cardDp(false, 1280, 720)[0] > PreviewFit.cardDp(false, 1280, 720)[1]);
        assertTrue(PreviewFit.cardDp(false, 720, 1280)[0] < PreviewFit.cardDp(false, 720, 1280)[1]);
        assertTrue(PreviewFit.landscape(1280, 720));
        assertFalse(PreviewFit.landscape(720, 1280));
        assertFalse(PreviewFit.landscape(0, 0));
    }

    @Test
    public void hinhDocBangKhungDocMacDinhCu() {
        // Hình 3:4 dọc (480x640) cho đúng khung 108x144 như trước; khung gọn 96x128.
        assertArrayEquals(new int[]{108, 144}, PreviewFit.cardDp(false, 480, 640));
        assertArrayEquals(new int[]{96, 128}, PreviewFit.cardDp(true, 480, 640));
    }

    @Test
    public void khungGonNhoHonKhungThuong() {
        for (int[] f : FRAMES) {
            int[] full = PreviewFit.cardDp(false, f[0], f[1]);
            int[] compact = PreviewFit.cardDp(true, f[0], f[1]);
            assertTrue(compact[0] * compact[1] < full[0] * full[1]);
        }
    }

    @Test
    public void chuaBietKichThuocHinhThiDungKhungDocMacDinh() {
        assertArrayEquals(new int[]{108, 144}, PreviewFit.cardDp(false, 0, 0));
        assertArrayEquals(new int[]{96, 128}, PreviewFit.cardDp(true, -1, 480));
        assertEquals(108, PreviewFit.cardDp(false, 0, 720)[0]);
    }

    @Test
    public void xoayHinhDoiChieuKhung() {
        // Cùng một khung chụp nhưng đổi chiều hiển thị (ngang ↔ dọc): khung đổi chỗ hai cạnh.
        int[] landscape = PreviewFit.cardDp(false, 1280, 720);
        int[] portrait = PreviewFit.cardDp(false, 720, 1280);
        assertEquals(landscape[0], portrait[1]);
        assertEquals(landscape[1], portrait[0]);
    }
}
