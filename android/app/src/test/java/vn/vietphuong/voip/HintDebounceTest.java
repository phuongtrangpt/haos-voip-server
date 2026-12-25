package vn.vietphuong.voip;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HintDebounceTest {
    @Test public void transientBadWindowAfterNetworkSwitchIsNotShown() {
        // Mạng vừa đổi thiếu VALIDATED khoảng một giây: không được hiện.
        HintDebounce hint = new HintDebounce();
        assertFalse(hint.update(0, true, false));
        assertFalse(hint.update(1_000, true, false));
        assertFalse(hint.update(2_999, true, false));
        // Hết tình trạng xấu trước khi đủ 3 giây: đặt lại, không hiện.
        assertFalse(hint.update(3_000, false, false));
    }

    @Test public void persistentBadNetworkShownAfterHold() {
        HintDebounce hint = new HintDebounce();
        assertFalse(hint.update(0, true, false));
        assertFalse(hint.update(2_999, true, false));
        assertTrue(hint.update(3_000, true, false));
        assertTrue(hint.update(4_000, true, false));
    }

    @Test public void recoveryResetsTheTimer() {
        HintDebounce hint = new HintDebounce();
        hint.update(0, true, false);
        hint.update(2_000, false, false);                  // có Internet lại
        assertFalse(hint.update(2_500, true, false));       // bắt đầu tính lại từ 2500
        assertFalse(hint.update(5_499, true, false));
        assertTrue(hint.update(5_500, true, false));
    }

    @Test public void captivePortalIsShownImmediately() {
        HintDebounce hint = new HintDebounce();
        assertTrue(hint.update(0, true, true));
    }

    @Test public void immediateFlagDoesNotShowWhenNetworkIsFine() {
        HintDebounce hint = new HintDebounce();
        assertFalse(hint.update(0, false, true));
    }
}
