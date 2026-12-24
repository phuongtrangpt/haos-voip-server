package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class OutgoingProgressTest {
    @Test public void beforeRingingSaysConnecting() {
        assertEquals("Đang kết nối tới máy kia…", OutgoingProgress.progressText(false, 0));
        assertEquals("Đang kết nối tới máy kia…", OutgoingProgress.progressText(false, 9_999));
    }

    @Test public void afterTenSecondsWithoutRingingSaysRetrying() {
        assertEquals("Máy kia chưa phản hồi, đang thử đánh thức…",
                OutgoingProgress.progressText(false, OutgoingProgress.SLOW_HINT_MS));
    }

    @Test public void ringingWinsOverElapsedTime() {
        assertEquals("Đang đổ chuông…", OutgoingProgress.progressText(true, 0));
        assertEquals("Đang đổ chuông…", OutgoingProgress.progressText(true, 60_000));
    }

    @Test public void ringbackOnlyAfterRinging() {
        assertFalse(OutgoingProgress.playRingback(false));
        assertTrue(OutgoingProgress.playRingback(true));
    }

    @Test public void notRingingEndSaysCalleeDidNotRing() {
        String text = OutgoingProgress.endText(CallOutcome.NOT_RINGING);
        assertTrue(text.contains("không phản hồi"));
        assertTrue(text.contains("chưa đổ chuông"));
    }

    @Test public void nobodyAnsweredEndKeepsOldText() {
        assertEquals("Không ai nghe máy.", OutgoingProgress.endText(CallOutcome.NOBODY_ANSWERED));
    }

    @Test public void otherOutcomesUseDefaultEnd() {
        assertNull(OutgoingProgress.endText(CallOutcome.NOT_CONNECTED));
        assertNull(OutgoingProgress.endText(CallOutcome.CONNECTED));
    }
}
