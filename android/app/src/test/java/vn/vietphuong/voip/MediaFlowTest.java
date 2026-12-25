package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MediaFlowTest {
    /** Chạy đều mỗi giây từ 0 tới endMs; packetsAt(t) cho số gói tích lũy. Trả về số lần LOST và BACK. */
    private static int[] run(MediaFlow flow, long startMs, long endMs, java.util.function.LongUnaryOperator packetsAt) {
        int lost = 0;
        int back = 0;
        for (long t = startMs; t <= endMs; t += 1_000) {
            MediaFlow.Event event = flow.update(t, packetsAt.applyAsLong(t), false, true);
            if (event == MediaFlow.Event.LOST) lost++;
            if (event == MediaFlow.Event.BACK) back++;
        }
        return new int[]{lost, back};
    }

    @Test public void keepaliveOnlyIsLoss() {
        // Asterisk rtp_keepalive=2: một gói CN mỗi 2 giây khi bên kia không có RTP. Số gói vẫn tăng nhưng quá ít.
        MediaFlow flow = new MediaFlow(0);
        int[] result = run(flow, 1_000, 20_000, t -> t / 2_000);
        assertEquals(1, result[0]);
        assertEquals(0, result[1]);
        assertTrue(flow.lost());
    }

    @Test public void opusDtxSilenceIsNotLoss() {
        // DTX: khoảng một gói mỗi 400 ms, khoảng 15 gói mỗi 6 giây.
        MediaFlow flow = new MediaFlow(0);
        int[] result = run(flow, 1_000, 30_000, t -> t / 400);
        assertEquals(0, result[0]);
        assertFalse(flow.lost());
    }

    @Test public void normalSpeechIsNotLoss() {
        MediaFlow flow = new MediaFlow(0);
        int[] result = run(flow, 1_000, 30_000, t -> t / 1_000 * 50);
        assertEquals(0, result[0]);
        assertFalse(flow.lost());
    }

    @Test public void justConnectedIsNotLostBeforeWindow() {
        MediaFlow flow = new MediaFlow(1_000);
        assertEquals(MediaFlow.Event.NONE, flow.update(5_000, 0, false, true));
        assertFalse(flow.lost());
    }

    @Test public void singleKeepaliveDoesNotCountAsBack() {
        MediaFlow flow = new MediaFlow(0);
        run(flow, 1_000, 10_000, t -> 0);
        assertTrue(flow.lost());
        // Chỉ thêm một gói keepalive mỗi 2 giây: không đủ 12 gói trong 6 giây, nên không báo có lại.
        int[] result = run(flow, 11_000, 20_000, t -> t / 2_000);
        assertEquals(0, result[1]);
        assertTrue(flow.lost());
    }

    @Test public void denseTrafficAfterLossReportsBackOnce() {
        MediaFlow flow = new MediaFlow(0);
        run(flow, 1_000, 10_000, t -> 0);
        assertTrue(flow.lost());
        // Trở lại DTX (khoảng 15 gói mỗi 6 giây): báo có lại đúng một lần.
        int[] result = run(flow, 11_000, 30_000, t -> t / 400);
        assertEquals(1, result[1]);
        assertFalse(flow.lost());
    }

    @Test public void counterResetIsNotNegativeLoss() {
        MediaFlow flow = new MediaFlow(0);
        // Đến 10 giây bộ đếm lên 100, rồi về 0 sau re-INVITE, sau đó tăng đều 1 gói mỗi giây.
        long[] packets = new long[1];
        int lost = 0;
        for (long t = 1_000; t <= 25_000; t += 1_000) {
            if (t <= 10_000) packets[0] = t / 100;
            else if (t == 11_000) packets[0] = 0;
            else packets[0] = (t - 11_000) / 1_000;
            if (flow.update(t, packets[0], false, true) == MediaFlow.Event.LOST) lost++;
        }
        assertEquals(0, lost);
        assertFalse(flow.lost());
    }

    @Test public void lossSurvivesRenegotiationButNotHold() {
        MediaFlow flow = new MediaFlow(0);
        run(flow, 1_000, 10_000, t -> 0);
        assertTrue(flow.lost());
        // Đang thương lượng lại (ví dụ re-INVITE của máy này khi mạng chết): giữ trạng thái mất.
        for (long t = 11_000; t <= 14_000; t += 1_000) {
            assertEquals(MediaFlow.Event.NONE, flow.update(t, 0, false, false));
        }
        assertTrue(flow.lost());
        // Giữ máy thì xóa trạng thái mất.
        flow.update(15_000, 0, true, true);
        assertFalse(flow.lost());
    }

    @Test public void lostTextNamesLocalNoInternet() {
        assertEquals("Mất kết nối, đang chờ mạng…", MediaFlow.lostText(null));
        assertEquals(ConnectionCheck.Result.NO_INTERNET_CELLULAR.message,
                MediaFlow.lostText(ConnectionCheck.Result.NO_INTERNET_CELLULAR));
    }
}
