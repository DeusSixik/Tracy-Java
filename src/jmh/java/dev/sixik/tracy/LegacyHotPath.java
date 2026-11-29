package dev.sixik.tracy;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Копия горячего пути первой версии клиента (до оптимизации) — только для сравнительного бенчмарка
 * в одном прогоне JMH: off-heap {@link ByteBuffer} с 32-байтовыми слотами, стек зон на стороне
 * производителя, поля производителя и потребителя в одном классе (false sharing).
 */
final class LegacyHotPath {

    private LegacyHotPath() {
    }

    static final int SLOT_SHIFT = 5;
    static final int RING_SLOTS = 1 << 15;
    static final int RING_MASK = RING_SLOTS - 1;
    static final int ZONE_STACK_DEPTH = 1024;
    static final byte EV_ZONE_BEGIN = 1, EV_ZONE_END = 2;

    /** Фиктивный id подключения (аналог {@code Tracy.connection}). */
    static volatile int connection;

    static volatile Buf[] threads = new Buf[64];
    static volatile int threadCount;

    static final class Buf {
        final ByteBuffer ring = ByteBuffer.allocateDirect(RING_SLOTS << SLOT_SHIFT).order(ByteOrder.LITTLE_ENDIAN);
        final int[] zoneStack = new int[ZONE_STACK_DEPTH];
        int depth;
        long p0, p1, p2, p3, p4, p5, p6;
        long head;
        long tailCache;
        long q0, q1, q2, q3, q4, q5, q6;
        long tail;
    }

    static final VarHandle HEAD, TAIL;

    static {
        try {
            HEAD = MethodHandles.lookup().findVarHandle(Buf.class, "head", long.class);
            TAIL = MethodHandles.lookup().findVarHandle(Buf.class, "tail", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final ThreadLocal<Buf> LOCAL = ThreadLocal.withInitial(() -> {
        final Buf b = new Buf();
        synchronized (LegacyHotPath.class) {
            threads[threadCount] = b;
            threadCount = threadCount + 1;
        }
        return b;
    });

    private static int claim(Buf tb, int conn) {
        final long h = tb.head;
        if (h - tb.tailCache >= RING_SLOTS) {
            tb.tailCache = (long) TAIL.getAcquire(tb);
            while (h - tb.tailCache >= RING_SLOTS) {
                if (connection != conn) return -1;
                Thread.onSpinWait();
                tb.tailCache = (long) TAIL.getAcquire(tb);
            }
        }
        return ((int) h & RING_MASK) << SLOT_SHIFT;
    }

    static void zoneBegin(int locId) {
        final Buf tb = LOCAL.get();
        final int d = tb.depth++;
        final int[] stack = tb.zoneStack;
        if (d >= stack.length) return;
        final int conn = connection;
        if (conn == 0) {
            stack[d] = 0;
            return;
        }
        final int off = claim(tb, conn);
        if (off < 0) {
            stack[d] = 0;
            return;
        }
        final ByteBuffer r = tb.ring;
        r.put(off, EV_ZONE_BEGIN);
        r.putInt(off + 4, conn);
        r.putInt(off + 16, locId);
        r.putLong(off + 8, System.nanoTime());
        HEAD.setRelease(tb, tb.head + 1);
        stack[d] = conn;
    }

    static void zoneEnd() {
        final long t = System.nanoTime();
        final Buf tb = LOCAL.get();
        if (tb.depth == 0) return;
        final int d = --tb.depth;
        if (d >= ZONE_STACK_DEPTH) return;
        final int conn = tb.zoneStack[d];
        if (conn == 0 || conn != connection) return;
        final int off = claim(tb, conn);
        if (off < 0) return;
        final ByteBuffer r = tb.ring;
        r.put(off, EV_ZONE_END);
        r.putInt(off + 4, conn);
        r.putLong(off + 8, t);
        HEAD.setRelease(tb, tb.head + 1);
    }

    /** Освобождает все кольца (роль worker-а в бенчмарке). */
    static void drainAll() {
        final Buf[] ts = threads;
        final int n = threadCount;
        for (int i = 0; i < n; i++) TAIL.setRelease(ts[i], (long) HEAD.getAcquire(ts[i]));
    }
}
