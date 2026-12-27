package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Phát lại đúng chuỗi mốc của đo 08:36:36 (vòng 12): gói tiếng đứng yên từ lúc mất mạng hẳn, lấy mẫu mỗi 500 ms,
 * và mốc mất lệch nhịp lấy mẫu từ 0 đến 450 ms. Lỗi cũ: cửa sổ đo bắt đầu TRƯỚC lúc mất, nên mẫu đầu tiên sau mất
 * so với số đếm trước mất và bị tính là tiếng, đóng đợt mất sớm. Test cũ không bắt được vì mốc mất luôn trùng lưới
 * lấy mẫu và không có gói tiếng đứng trước mốc.
 */
public class NetLossWindowTest {

    /** Lưới lấy mẫu 500 ms, bắt đầu trước mốc mất. */
    private static final long GRID0 = 30_000;
    private static final long END_OF_RUN = 60_000;
    private static final long BASE = 36_000;

    /** Thoại: 50 gói/giây, tăng liên tục từ GRID0. */
    private static long speech(long t) {
        return (t - GRID0) * 50 / 1000;
    }

    /** Kết quả một lần phát lại. */
    private static final class Run {
        long recoveredAt = -1;
        long endAt = -1;
        long lossShownAt = -1;
    }

    /**
     * @param loss       mốc mất mạng hẳn
     * @param backAt     mốc có mạng lại (-1 nếu không)
     * @param staleSpeech true: gói tiếng vẫn tới sau mốc mất (khi mạng đã mất hẳn), dùng để kiểm tra việc không đóng đợt
     */
    private static Run run(long loss, long backAt, boolean staleSpeech) {
        NetOutage o = new NetOutage();
        o.onTalkStart(GRID0);
        Run r = new Run();
        long detectAt = -1;
        // Lưới: thời điểm phát hiện là mốc lưới đầu tiên ≥ loss + 500 (giống NetLossCheck sau 500 ms).
        for (long t = GRID0; t <= END_OF_RUN; t += 500) {
            if (t >= loss + 500) {
                detectAt = t;
                break;
            }
        }
        boolean lost = false;
        boolean back = false;
        for (long t = GRID0; t <= END_OF_RUN; t += 500) {
            if (!lost && detectAt >= 0 && t >= detectAt) {
                // Mất mạng hẳn: gọi đúng với mốc onLost thật (loss), không phải lúc phát hiện.
                o.onNetwork(loss, false);
                lost = true;
            }
            if (lost && !back && backAt >= 0 && t >= backAt) {
                o.onNetwork(backAt, true);
                back = true;
            }
            o.onSample(t, packetsAt(t, loss, backAt, staleSpeech));
            NetOutage.Step s = o.next(t, true, false);
            if (s == NetOutage.Step.SHOW_LOSS && r.lossShownAt < 0) r.lossShownAt = t;
            if (s == NetOutage.Step.RECOVERED && r.recoveredAt < 0) r.recoveredAt = t;
            if (s == NetOutage.Step.END) {
                r.endAt = t;
                break;
            }
        }
        return r;
    }

    /** Số gói nhận: tiếng tới đến mốc mất; sau đó đứng yên (hoặc tiếng vẫn tới nếu staleSpeech); có mạng lại thì tiếng tiếp tục. */
    private static long packetsAt(long t, long loss, long backAt, boolean staleSpeech) {
        long frozen = speech(loss);
        if (t <= loss) return speech(t);
        if (staleSpeech) return speech(t);
        if (backAt < 0 || t < backAt) return frozen;
        return frozen + speech(t) - speech(backAt);
    }

    /** Mất mạng hẳn không có mạng lại, mọi pha lệch nhịp: END đúng 15 s tính từ lúc mất, không có NET_RECOVERED. */
    @Test
    public void matHanKhongCoGoiTiengThiEndDungMuoiLamGiayMoiPhaLech() {
        for (long phase = 0; phase <= 450; phase += 50) {
            long loss = BASE + phase;
            Run r = run(loss, -1, false);
            assertEquals("phase=" + phase, -1L, r.recoveredAt);
            assertTrue("phase=" + phase + " end=" + r.endAt, r.endAt >= 0);
            long after = r.endAt - loss;
            assertTrue("phase=" + phase + " after=" + after, after >= NetOutage.LOSS_WAIT_MS && after < NetOutage.LOSS_WAIT_MS + 500);
        }
    }

    /** Có mạng lại lúc 5 giây rồi có tiếng: đóng đợt, nối lại trong khoảng 1 đến 2 giây sau mốc có mạng. */
    @Test
    public void coMangLaiRoiCoTiengThiDongDot() {
        for (long phase = 0; phase <= 450; phase += 50) {
            long loss = BASE + phase;
            long back = loss + 5_000;
            Run r = run(loss, back, false);
            assertTrue("phase=" + phase + " recovered=" + r.recoveredAt, r.recoveredAt >= 0);
            long gap = r.recoveredAt - back;
            // Vòng 15: cần hai cửa sổ liền nhau có tiếng, nên nối lại sau 1 đến 2,5 giây.
            assertTrue("phase=" + phase + " gap=" + gap, gap >= 1_000 && gap <= 2_500);
            assertEquals("phase=" + phase, -1L, r.endAt);
        }
    }

    /** Wi-Fi sang 4G chớp nhoáng: mạng quay lại ngay sau khi phát hiện, tiếng tiếp tục thì đóng đợt. */
    @Test
    public void chopNhoangMatRoiCoMangThiDongDotKhiCoTieng() {
        long loss = BASE + 100;
        Run r = run(loss, loss + 1_000, false);
        assertTrue("recovered=" + r.recoveredAt, r.recoveredAt >= 0);
        assertEquals(-1L, r.endAt);
    }

    /** Mạng vẫn mất nhưng gói tiếng còn tới (bộ đệm): không được đóng đợt, vẫn END ở 15 giây. */
    @Test
    public void mangVanMatThiGoiTiengKhongDongDot() {
        for (long phase = 0; phase <= 450; phase += 150) {
            long loss = BASE + phase;
            Run r = run(loss, -1, true);
            assertEquals("phase=" + phase, -1L, r.recoveredAt);
            long after = r.endAt - loss;
            assertTrue("phase=" + phase + " after=" + after, after >= NetOutage.LOSS_WAIT_MS && after < NetOutage.LOSS_WAIT_MS + 500);
        }
    }

    /** CallWatch: đặt lại cửa sổ lúc mất, mẫu sau mất không ghi nhận tiếng mới (không kéo dài cổng 6 giây). */
    @Test
    public void callWatchKhongGhiNhanTiengSauMatMang() {
        for (long phase = 0; phase <= 450; phase += 50) {
            long loss = BASE + phase;
            CallWatch cw = new CallWatch();
            for (long t = GRID0; t <= loss; t += 500) {
                cw.onAudio(t, speech(t), true);
            }
            cw.onNetChange();
            for (long t = loss + 500; t <= loss + 10_000; t += 500) {
                cw.onAudio(t, speech(loss), true);
            }
            assertTrue("phase=" + phase + " grow=" + cw.lastAudioGrowAt(), cw.lastAudioGrowAt() <= loss);
            assertTrue(CallWatch.mayEndForNetwork(loss + 10_000, cw.lastAudioGrowAt()));
        }
    }
}
