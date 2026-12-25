package vn.vietphuong.voip;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PipRulesTest {
    @Test
    public void pipCoHinhChiHienHinh() {
        assertTrue(PipRules.videoOnly(true, true));
        // Không PiP, hoặc PiP nhưng không có hình: không dùng chế độ chỉ hình.
        assertFalse(PipRules.videoOnly(false, true));
        assertFalse(PipRules.videoOnly(true, false));
    }

    @Test
    public void matLuongChiHienDongChuNhoKhiPipCoHinh() {
        assertTrue(PipRules.showMediaLostLine(true, true));
        assertFalse(PipRules.showMediaLostLine(true, false));
        // Ngoài chế độ chỉ hình thì dòng này không do quy tắc này quyết định.
        assertFalse(PipRules.showMediaLostLine(false, true));
    }

    @Test
    public void chiThoaiDungTiLe2Mot() {
        assertArrayEquals(new int[]{2, 1}, PipRules.ratio(640, 480, false));
    }

    @Test
    public void coHinhNhungChuaBietKichThuocDung34() {
        assertArrayEquals(new int[]{3, 4}, PipRules.ratio(0, 0, true));
    }

    @Test
    public void tiLeTheoHinhBenKiaNgangVaDoc() {
        // Hình ngang 16:9 cho khung ngang; hình dọc 9:16 cho khung dọc; hình 4:3 gần đúng 4:3.
        assertTrue(ratioValue(PipRules.ratio(1280, 720, true)) > 1.7 && ratioValue(PipRules.ratio(1280, 720, true)) < 1.8);
        assertTrue(ratioValue(PipRules.ratio(720, 1280, true)) > 0.55 && ratioValue(PipRules.ratio(720, 1280, true)) < 0.57);
        assertTrue(Math.abs(ratioValue(PipRules.ratio(640, 480, true)) - 4.0 / 3) < 0.01);
    }

    @Test
    public void kepTrongGioiHanAndroid() {
        // Hình quá dài hoặc quá cao được kẹp vào giới hạn 2,39 và 1/2,39.
        assertTrue(ratioValue(PipRules.ratio(4000, 100, true)) <= 2.39 + 1e-9);
        assertTrue(ratioValue(PipRules.ratio(100, 4000, true)) >= 1 / 2.39 - 1e-9);
    }

    @Test
    public void mọiTiLeNamTrongGioiHanAndroidChinhXac() {
        // So sánh số nguyên để không sai vì số thực: num/den <= 2,39 tương đương num*100 <= den*239, và ngược lại.
        int[][] sizes = {{4000, 100}, {100, 4000}, {1, 1000000}, {1000000, 1}, {1280, 720}, {720, 1280}, {640, 480}};
        for (int[] s : sizes) {
            int[] r = PipRules.ratio(s[0], s[1], true);
            long num = r[0];
            long den = r[1];
            assertTrue("vượt trần 2,39: " + num + "/" + den, num * 100 <= den * 239);
            assertTrue("dưới sàn 1/2,39: " + num + "/" + den, num * 239 >= den * 100);
        }
    }

    @Test
    public void khoaTiLeDoiKhiHinhDoiKichThuoc() {
        assertEquals(PipRules.ratioKey(true, 1280, 720), PipRules.ratioKey(true, 1280, 720));
        assertFalse(PipRules.ratioKey(true, 1280, 720).equals(PipRules.ratioKey(true, 720, 1280)));
        assertEquals("audio", PipRules.ratioKey(false, 1280, 720));
    }

    @Test
    public void kichThuocTamThoiKhongLamNhayVeBaBon() {
        // Đã biết hình 16:9, rồi kích thước tạm thành 0x0: vẫn giữ 16:9.
        int[] wide = PipRules.keepRatio(null, 1280, 720, true);
        assertArrayEquals(PipRules.ratio(1280, 720, true), wide);
        assertArrayEquals(wide, PipRules.keepRatio(wide, 0, 0, true));
    }

    @Test
    public void chuaBietBaoGioThiDungBaBon() {
        assertArrayEquals(new int[]{3, 4}, PipRules.keepRatio(null, 0, 0, true));
    }

    @Test
    public void benKiaDoiChieuThiTheoKichThuocMoi() {
        int[] wide = PipRules.keepRatio(null, 1280, 720, true);
        int[] tall = PipRules.keepRatio(wide, 720, 1280, true);
        assertTrue(ratioValue(tall) > 0.55 && ratioValue(tall) < 0.57);
    }

    @Test
    public void chiThoaiVanHaiMotHai() {
        assertArrayEquals(new int[]{2, 1}, PipRules.keepRatio(new int[]{9, 16}, 0, 0, false));
    }

    private static double ratioValue(int[] r) {
        return (double) r[0] / r[1];
    }
    @Test
    public void thoaiKhongDeLaiTiLeTrenNenCuaHinh() {
        // Chưa từng có hình (kích thước 0x0) thì 3:4, không lấy 2:1 của thoại.
        assertArrayEquals(new int[]{3, 4}, PipRules.keepRatio(null, 0, 0, true));
    }
}
