package vn.vietphuong.voip;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.Test;

public class TransferSlotsTest {
    private final TransferSlots slots = new TransferSlots(1);
    private final List<String> order = new CopyOnWriteArrayList<>();

    private Thread waiter(String id, int rotations, long created) throws Exception {
        Thread thread = new Thread(() -> {
            try {
                if (slots.acquire(id, rotations, created, () -> false)) {
                    order.add(id);
                    slots.release(id);
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        });
        thread.start();
        while (thread.getState() != Thread.State.TIMED_WAITING) Thread.sleep(5);
        return thread;
    }

    @Test(timeout = 10_000) public void oldestFirstThenRotated() throws Exception {
        assertTrue(slots.acquire("a", 0, 1, () -> false));
        assertFalse(slots.hasWaiting());
        Thread rotated = waiter("b", 1, 2);
        Thread later = waiter("c", 0, 4);
        Thread earlier = waiter("d", 0, 3);
        assertTrue(slots.hasWaiting());
        slots.release("a");
        for (Thread thread : new Thread[]{rotated, later, earlier}) thread.join();
        assertEquals(java.util.Arrays.asList("d", "c", "b"), order);
    }

    @Test(timeout = 10_000) public void promotedGoesFirst() throws Exception {
        assertTrue(slots.acquire("a", 0, 1, () -> false));
        Thread first = waiter("b", 0, 2);
        Thread second = waiter("c", 3, 9);
        slots.promote("c");
        slots.release("a");
        first.join();
        second.join();
        assertEquals(java.util.Arrays.asList("c", "b"), order);
    }

    @Test(timeout = 10_000) public void stopGivesUp() throws Exception {
        assertTrue(slots.acquire("a", 0, 1, () -> false));
        assertFalse(slots.acquire("b", 0, 2, () -> true));
        assertFalse(slots.hasWaiting());
    }
}
