package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

/**
 * Xác định mất mạng hẳn sau onLost, cả hai thứ tự callback (vòng 11). Dựa trên đo Xiaomi 08:22:52: Wi-Fi và 4G tắt
 * gần như cùng lúc, onLost tới khi getActiveNetwork còn trả mạng cũ.
 */
public class NetLossCheckTest {

    /** Mất hẳn, không có mạng khi kiểm lại: mở đợt với mốc là lúc onLost thật (1000), không phải lúc kiểm (1500). */
    @Test
    public void matHanMoDotVoiMocLaLucOnLost() {
        NetLossCheck c = new NetLossCheck();
        c.onLost(1_000);
        assertEquals(-1L, c.tick(1_400, false));
        assertEquals(1_000L, c.tick(1_500, false));
        // Đã mở: không mở lại.
        assertEquals(-1L, c.tick(1_600, false));
    }

    /** Thứ tự 1: onLost tới khi mạng cũ còn được báo (stale), rồi mạng biến mất. Vẫn mở đợt với mốc onLost. */
    @Test
    public void thuTuMotStaleRoiMatMang() {
        NetLossCheck c = new NetLossCheck();
        c.onLost(1_000);
        assertEquals(-1L, c.tick(1_500, true));
        assertEquals(-1L, c.tick(2_000, true));
        assertEquals(1_000L, c.tick(2_500, false));
    }

    /** Thứ tự 2: onLost rồi onAvailable (mạng thay thế) tới trước khi kiểm: không mở đợt mất. */
    @Test
    public void thuTuHaiOnAvailableTruocKiemTra() {
        NetLossCheck c = new NetLossCheck();
        c.onLost(1_000);
        c.onAvailable();
        assertFalse(c.pending());
        assertEquals(-1L, c.tick(1_500, false));
        assertEquals(-1L, c.tick(3_000, false));
    }

    /** Thứ tự 3: onAvailable tới trước onLost (mạng mới đã có), onLost của mạng cũ sau đó: không mở đợt. */
    @Test
    public void thuTuBaOnAvailableRoiOnLostCuaMangCu() {
        NetLossCheck c = new NetLossCheck();
        c.onAvailable();
        c.onLost(2_000);
        assertEquals(-1L, c.tick(2_500, true));
        assertEquals(-1L, c.tick(3_000, true));
    }

    /** Mạng thay thế xuất hiện sau khi đã kiểm (trong hạn) cũng hủy đợt chờ: Wi-Fi sang 4G không thành mất hẳn. */
    @Test
    public void mangThayTheTrongHanThiKhongMoDot() {
        NetLossCheck c = new NetLossCheck();
        c.onLost(1_000);
        assertEquals(-1L, c.tick(1_500, true));
        c.onAvailable();
        assertEquals(-1L, c.tick(2_000, false));
    }

    /** Chờ kiểm lại không quá hạn: có mạng suốt hạn thì hủy, sau đó mất mạng mới không dính đợt cũ. */
    @Test
    public void quaHanKiemThiHuyDotCho() {
        NetLossCheck c = new NetLossCheck();
        c.onLost(1_000);
        assertEquals(-1L, c.tick(1_500, true));
        assertEquals(-1L, c.tick(4_000, true));
        assertFalse(c.pending());
        assertEquals(-1L, c.tick(4_500, false));
    }

    /** Hai lần onLost liên tiếp giữ mốc đầu tiên của đợt. */
    @Test
    public void onLostLapGiuMocDau() {
        NetLossCheck c = new NetLossCheck();
        c.onLost(1_000);
        c.onLost(1_300);
        assertEquals(1_000L, c.tick(1_500, false));
    }
}
