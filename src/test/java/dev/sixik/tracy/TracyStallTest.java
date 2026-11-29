package dev.sixik.tracy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Ring stall accounting: a stall is counted only when the ring is really full (the producer waits for the worker),
 * not when the producer's cached tail is merely stale. Runs without a worker, using a fake connection ID that the
 * worker would discard on its next start.
 */
class TracyStallTest {

    private static final int LOC = Tracy.registerLocation("Stall", "TracyStallTest.zone", "TracyStallTest.java", 1, 0);
    /** Never produced by the worker's positive connection counter. */
    private static final int FAKE_CONN = -7;

    @BeforeEach
    void noWorker() {
        Tracy.shutdown();
        assumeFalse(Tracy.running, "needs a stopped client");
    }

    @AfterEach
    void reset() {
        Tracy.connection = 0;
    }

    /** Ring buffer of the calling thread (created by its first event). */
    private static Tracy.ThreadBuf currentBuf() {
        final Tracy.ThreadBuf[] ts = Tracy.threads;
        for (int i = 0; i < Tracy.threadCount; i++) if (ts[i].thread == Thread.currentThread()) return ts[i];
        throw new AssertionError("no buffer for current thread");
    }

    @Test
    void fullRing_countsOneStallWithItsDuration() throws Exception {
        final long stalls0 = Tracy.stallCount(), nanos0 = Tracy.stallNanos();
        Tracy.connection = FAKE_CONN;
        // Nothing drains: after RING_LONGS / 2 zone records the next write must wait.
        final Thread filler = new Thread(() -> {
            for (int i = 0; i < Tracy.RING_LONGS; i++) Tracy.zoneBegin(LOC);
        }, "filler");
        filler.start();
        Thread.sleep(200);
        assertTrue(filler.isAlive(), "producer must wait while its ring is full");
        Tracy.connection = 0; // disconnect: the waiting write is abandoned, later ones return immediately
        filler.join(5_000);
        assertFalse(filler.isAlive());
        assertEquals(stalls0 + 1, Tracy.stallCount(), "exactly one wait");
        assertTrue(Tracy.stallNanos() - nanos0 >= 150_000_000L, "stall time covers the ~200 ms wait");
    }

    @Test
    void staleTailCache_isNotAStall() throws Exception {
        final long stalls0 = Tracy.stallCount();
        Tracy.connection = FAKE_CONN;
        final Throwable[] error = new Throwable[1];
        final Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < Tracy.RING_LONGS / Tracy.REC_SHORT; i++) Tracy.zoneBegin(LOC); // exactly full
                final Tracy.ThreadBuf tb = currentBuf();
                assertEquals(Tracy.RING_LONGS, tb.head - tb.tailCache, "ring is full from the producer's view");
                Tracy.TAIL.setRelease(tb, tb.head); // the worker drained everything, the producer has not seen it yet
                Tracy.zoneBegin(LOC);               // refreshes the cached tail without waiting
                assertEquals(Tracy.REC_SHORT, tb.head - (long) Tracy.TAIL.getAcquire(tb), "the record was written");
            } catch (Throwable e) {
                error[0] = e;
            }
        }, "stale-tail");
        t.start();
        t.join(5_000);
        assertFalse(t.isAlive(), "write after a drain must not block");
        if (error[0] != null) throw new AssertionError(error[0]);
        assertEquals(stalls0, Tracy.stallCount());
    }
}
