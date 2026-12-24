package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CallRecoveryTest {
    @Test public void sameNativeNeedsNonZeroEqualPointers() {
        assertTrue(CallRecovery.sameNative(42L, 42L));
        assertFalse(CallRecovery.sameNative(42L, 43L));
        assertFalse(CallRecovery.sameNative(0L, 0L));
    }

    @Test public void pendingWaitsUntilGiveUp() {
        assertEquals(CallRecovery.Action.WAIT,
                CallRecovery.next(CallRecovery.Seen.PENDING, false, 2_000));
        assertEquals(CallRecovery.Action.STOP,
                CallRecovery.next(CallRecovery.Seen.PENDING, false, CallRecovery.GIVE_UP_MS));
    }

    @Test public void connectedWithoutCallbackIsRecovered() {
        assertEquals(CallRecovery.Action.CONNECTED,
                CallRecovery.next(CallRecovery.Seen.CONNECTED, false, 2_000));
    }

    @Test public void streamsRunningIsRecoveredInOrder() {
        assertEquals(CallRecovery.Action.STREAMS,
                CallRecovery.next(CallRecovery.Seen.STREAMS_RUNNING, false, 2_000));
    }

    @Test public void endedCallIsCleanedUpEvenBeforeGiveUp() {
        assertEquals(CallRecovery.Action.END,
                CallRecovery.next(CallRecovery.Seen.ENDED, false, 2_000));
    }

    @Test public void answeredStopsAnyCheck() {
        assertEquals(CallRecovery.Action.STOP,
                CallRecovery.next(CallRecovery.Seen.CONNECTED, true, 2_000));
        assertEquals(CallRecovery.Action.STOP,
                CallRecovery.next(CallRecovery.Seen.STREAMS_RUNNING, true, 4_000));
        assertEquals(CallRecovery.Action.STOP,
                CallRecovery.next(CallRecovery.Seen.ENDED, true, 4_000));
    }

    @Test public void checksRunEveryTwoSecondsUntilGiveUp() {
        assertEquals(2_000, CallRecovery.nextCheckAt(0));
        assertEquals(4_000, CallRecovery.nextCheckAt(2_000));
        assertEquals(10_000, CallRecovery.nextCheckAt(8_000));
        assertEquals(-1, CallRecovery.nextCheckAt(10_000));
    }
}
