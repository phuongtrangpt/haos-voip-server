package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class UpdateRetryTest {
    @Test
    public void thuLaiBaLanRoiHetLuot() {
        UpdateRetry r = new UpdateRetry();
        assertTrue(r.onRejected());
        assertTrue(r.onRejected());
        assertTrue(r.onRejected());
        assertFalse(r.onRejected());
        assertEquals(4, r.rejects());
    }

    @Test
    public void khoangChoLaNhipDoiMucNgan() {
        assertEquals(5_000, UpdateRetry.DELAY_MS);
        assertEquals(3, UpdateRetry.MAX_RETRIES);
    }

    @Test
    public void duocNhanThiXoaBoDem() {
        UpdateRetry r = new UpdateRetry();
        r.onRejected();
        r.onRejected();
        r.onAccepted();
        assertEquals(0, r.rejects());
        assertTrue(r.onRejected());
    }

    @Test
    public void lenhMoiKhongKeThuaBoDemCu() {
        UpdateRetry r = new UpdateRetry();
        r.onRejected();
        r.onRejected();
        r.onRejected();
        r.onRejected();
        // Người dùng bấm lại sau khi đã hết lượt: lệnh mới được thử đủ lượt.
        r.reset();
        assertTrue(r.onRejected());
    }
}
