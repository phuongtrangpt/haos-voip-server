package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.linphone.core.Reason;

public class CallOutcomeTest {
    @Test public void busyIsReportedAsBusy() {
        assertEquals(CallOutcome.BUSY, CallOutcome.outgoing(false, false, false, Reason.Busy));
    }

    @Test public void notAnsweredAfterRingingIsNobodyAnswered() {
        assertEquals(CallOutcome.NOBODY_ANSWERED,
                CallOutcome.outgoing(false, false, true, Reason.NotAnswered));
    }

    @Test public void timeoutWithoutRingingIsNotRinging() {
        assertEquals(CallOutcome.NOT_RINGING,
                CallOutcome.outgoing(false, false, false, Reason.NotAnswered));
        assertEquals(CallOutcome.NOT_RINGING,
                CallOutcome.outgoing(false, false, false, Reason.NoResponse));
    }

    @Test public void serverTimeoutsCountAsNobodyAnsweredOnlyAfterRinging() {
        assertEquals(CallOutcome.NOBODY_ANSWERED,
                CallOutcome.outgoing(false, false, true, Reason.TemporarilyUnavailable));
        assertEquals(CallOutcome.NOBODY_ANSWERED,
                CallOutcome.outgoing(false, false, true, Reason.NoResponse));
        assertEquals(CallOutcome.NOT_RINGING,
                CallOutcome.outgoing(false, false, false, Reason.TemporarilyUnavailable));
    }

    @Test public void selfCancelIsNeverNobodyAnswered() {
        assertEquals(CallOutcome.NOT_CONNECTED,
                CallOutcome.outgoing(false, true, true, Reason.NotAnswered));
    }

    @Test public void connectedWinsOverReason() {
        assertEquals(CallOutcome.CONNECTED, CallOutcome.outgoing(true, false, true, Reason.Busy));
    }

    @Test public void declinedByCalleeIsNotConnected() {
        assertEquals(CallOutcome.NOT_CONNECTED,
                CallOutcome.outgoing(false, false, true, Reason.Declined));
    }

    @Test public void declinedBeforeRingingIsNotRinging() {
        assertEquals(CallOutcome.NOT_RINGING,
                CallOutcome.outgoing(false, false, false, Reason.Declined));
    }

    @Test public void incomingWithoutAnswerIsNotAnsweredAndMissed() {
        String status = CallOutcome.incoming(false, false);
        assertEquals(CallOutcome.NOT_ANSWERED, status);
        assertTrue(CallOutcome.missed(true, 0, status));
    }

    @Test public void incomingAcceptedButNotConnectedIsStillMissed() {
        String status = CallOutcome.incoming(false, true);
        assertEquals(CallOutcome.NOT_CONNECTED, status);
        assertTrue(CallOutcome.missed(true, 0, status));
    }

    @Test public void incomingConnectedIsNotMissed() {
        String status = CallOutcome.incoming(true, true);
        assertEquals(CallOutcome.CONNECTED, status);
        assertFalse(CallOutcome.missed(true, 12, status));
    }

    @Test public void rejectedByUserIsNotMissed() {
        assertFalse(CallOutcome.missed(true, 0, CallOutcome.REJECTED));
    }

    @Test public void outgoingNeverMissed() {
        assertFalse(CallOutcome.missed(false, 0, CallOutcome.NOT_CONNECTED));
        assertFalse(CallOutcome.missed(false, 0, CallOutcome.NOBODY_ANSWERED));
    }

    @Test public void busyMissedFromServerIsMissed() {
        assertTrue(CallOutcome.missed(true, 0, CallOutcome.BUSY_MISSED));
    }

    @Test public void nullStatusIsNotMissed() {
        assertFalse(CallOutcome.missed(true, 0, null));
    }
}
