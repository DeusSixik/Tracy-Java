package net.sixik.tracy;

import net.sixik.tracy.TracyProtocolIntegrationTest.Ev;
import net.sixik.tracy.TracyProtocolIntegrationTest.FakeGui;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.SynchronousQueue;

import static net.sixik.tracy.TracyProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Сквозной тест GPU-зон: объявление контекстов на каждом подключении, правило поля {@code thread},
 * дельта-кодирование {@code GpuTime}, порядок «GpuZoneBegin раньше его GpuTime» при сборе таймстемпов
 * в другом потоке, отбрасывание «осиротевших» записей (на них сервер Tracy падает).
 */
class TracyGpuIntegrationTest {

    private static final int LOC_GPU = Tracy.registerLocation("DrawScene", "Renderer.draw", "Renderer.java", 42, 0x00FF00);

    @AfterAll
    static void stop() {
        Tracy.shutdown();
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /** Читает кадры, пока не наберётся {@code n} событий типа {@code type}; возвращает ВСЕ события до последнего из них. */
    private static List<Ev> readUntil(FakeGui gui, int type, int n) throws IOException {
        final List<Ev> got = new ArrayList<>();
        int found = 0, i = 0;
        while (true) {
            for (; i < gui.events.size(); i++) {
                final Ev e = gui.events.get(i);
                got.add(e);
                if (e.type() == type && ++found == n) {
                    gui.events.subList(0, i + 1).clear();
                    return got;
                }
            }
            gui.readFrame();
        }
    }

    private static long count(List<Ev> evs, int type) {
        return evs.stream().filter(e -> e.type() == type).count();
    }

    private static void shutdownWith(FakeGui gui) throws Exception {
        final Thread stopper = new Thread(Tracy::shutdown);
        stopper.start();
        gui.await(QT_TERMINATE);
        gui.query(SQ_TERMINATE, 0);
        stopper.join(15_000);
        assertFalse(stopper.isAlive());
        gui.socket.close();
    }

    @Test
    void gpuZones_contextsTimesOrderingAndOrphans_matchServerSemantics() throws Exception {
        final int port = freePort();
        Tracy.start(port);
        final long gpuAnchor = 1_000_000L;
        final int glCtx = Tracy.gpuContext("GL", Tracy.GPU_OPENGL, gpuAnchor, 1.0f, true);
        final int me = (int) Thread.currentThread().getId();

        // До подключения запись выключена: query не выдаётся.
        assertEquals(-1, Tracy.gpuZoneBegin(glCtx, LOC_GPU));
        assertEquals(-1, Tracy.gpuZoneEnd(glCtx));

        final FakeGui gui = new FakeGui(port);
        gui.handshake();

        // ---- 1. Привязанный к потоку контекст: thread = 0 на проводе, GpuTime в абсолютной шкале
        final long t0 = System.nanoTime();
        final int qb = Tracy.gpuZoneBegin(glCtx, LOC_GPU);
        final int qe = Tracy.gpuZoneEnd(glCtx);
        final long t1 = System.nanoTime();
        assertTrue(qb >= 0 && qe >= 0 && qb != qe);
        Tracy.gpuTime(glCtx, qb, gpuAnchor + 5_000);
        Tracy.gpuTime(glCtx, qe, gpuAnchor + 7_000);

        List<Ev> evs = readUntil(gui, QT_GPU_TIME, 2);
        final Ev nc = evs.stream().filter(e -> e.type() == QT_GPU_NEW_CONTEXT).findFirst().orElseThrow();
        assertEquals(gpuAnchor, nc.a(), "anchor gpu time");
        assertTrue(nc.time() <= t0, "anchor cpu time is taken at registration");
        assertEquals(me, (int) (nc.b() >>> 32), "thread-bound context carries its owner thread");
        assertEquals(glCtx, (int) (nc.b() >>> 8) & 0xFF);
        assertEquals(Tracy.GPU_OPENGL, (int) nc.b() & 0xFF);
        assertEquals(0, (int) (nc.b() >>> 16) & 0xFF, "flags");
        assertEquals("1.0", nc.str());
        final Ev name = evs.stream().filter(e -> e.type() == QT_GPU_CONTEXT_NAME).findFirst().orElseThrow();
        assertEquals("GL", name.str());
        assertEquals(glCtx, name.b());

        final List<Ev> zones = evs.stream().filter(e -> e.type() == QT_GPU_ZONE_BEGIN || e.type() == QT_GPU_ZONE_END).toList();
        assertEquals(2, zones.size());
        final Ev zb = zones.get(0), ze = zones.get(1);
        assertEquals(QT_GPU_ZONE_BEGIN, zb.type());
        assertEquals(LOC_GPU, zb.a());
        assertEquals(0, (int) (zb.b() >>> 32), "zones of a thread-bound context are sent with thread = 0");
        assertEquals((glCtx << 16) | qb, (int) zb.b());
        assertEquals((glCtx << 16) | qe, (int) ze.b());
        assertTrue(t0 <= zb.time() && zb.time() <= ze.time() && ze.time() <= t1, "cpu times are absolute after delta decoding");
        final List<Ev> times = evs.stream().filter(e -> e.type() == QT_GPU_TIME).toList();
        assertEquals(gpuAnchor + 5_000, times.get(0).time());
        assertEquals((glCtx << 16) | qb, times.get(0).b());
        assertEquals(gpuAnchor + 7_000, times.get(1).time());
        assertTrue(evs.indexOf(nc) < evs.indexOf(zb) && evs.indexOf(ze) < evs.indexOf(times.get(0)),
                "context before zones, zones before their GpuTime");

        // ---- 2. Контекст, созданный посреди подключения, длинное имя (SingleStringData16),
        //         зоны в одном потоке, таймстемпы — из другого
        final String longName = "Vk-" + "x".repeat(300);
        final int vkCtx = Tracy.gpuContext(longName, Tracy.GPU_VULKAN, 0L, 2.5f, false);
        final SynchronousQueue<int[]> handoff = new SynchronousQueue<>();
        final Thread render = new Thread(() -> {
            try {
                for (int i = 0; i < 100; i++) {
                    final int b = Tracy.gpuZoneBegin(vkCtx, LOC_GPU);
                    final int e = Tracy.gpuZoneEnd(vkCtx);
                    handoff.put(new int[]{b, e});
                }
            } catch (InterruptedException ignored) {
            }
        }, "Render");
        render.start();
        for (int i = 0; i < 100; i++) {
            final int[] q = handoff.take();
            // GpuTime записан сразу после того, как producer опубликовал зону: в кольце ДРУГОГО потока
            Tracy.gpuTime(vkCtx, q[0], 10_000L * i + 1);
            Tracy.gpuTime(vkCtx, q[1], 10_000L * i + 2);
        }
        render.join();
        final int renderId = (int) render.getId();

        evs = readUntil(gui, QT_GPU_TIME, 200);
        final Ev nc2 = evs.stream().filter(e -> e.type() == QT_GPU_NEW_CONTEXT).findFirst().orElseThrow();
        assertEquals(0, (int) (nc2.b() >>> 32), "non thread-bound context has thread 0");
        assertEquals(Tracy.GPU_VULKAN, (int) nc2.b() & 0xFF);
        assertEquals("2.5", nc2.str());
        assertEquals(longName, evs.stream().filter(e -> e.type() == QT_GPU_CONTEXT_NAME).findFirst().orElseThrow().str());
        final java.util.Set<Integer> sentQueries = new java.util.HashSet<>();
        int timeIdx = 0;
        for (Ev e : evs) {
            if (e.type() == QT_GPU_ZONE_BEGIN || e.type() == QT_GPU_ZONE_END) {
                assertEquals(renderId, (int) (e.b() >>> 32), "zones of a shared context carry the producing thread");
                assertTrue(sentQueries.add((int) e.b()));
            } else if (e.type() == QT_GPU_TIME) {
                assertTrue(sentQueries.contains((int) e.b()), "GpuTime must never precede its GpuZoneBegin/End");
                assertEquals(10_000L * (timeIdx >> 1) + 1 + (timeIdx & 1), e.time(), "GpuTime delta decoding");
                timeIdx++;
            }
        }
        assertEquals(200, sentQueries.size());

        // ---- 3. «Сироты»: GpuZoneEnd без Begin и GpuTime неизвестного query не должны уходить на провод
        final int orphanQ = Tracy.gpuZoneEnd(glCtx);       // стек GL-контекста пуст
        Tracy.gpuTime(glCtx, orphanQ, 123);
        Tracy.gpuTime(vkCtx, 65_000, 456);                 // query, который никогда не выдавался
        Tracy.gpuTime(glCtx, qb, 789);                     // повторный GpuTime уже закрытого query
        final int sb = Tracy.gpuZoneBegin(glCtx, LOC_GPU);  // сигнальная зона
        final int se = Tracy.gpuZoneEnd(glCtx);
        Tracy.gpuTime(glCtx, sb, gpuAnchor + 20_000);
        Tracy.gpuTime(glCtx, se, gpuAnchor + 21_000);
        evs = readUntil(gui, QT_GPU_TIME, 2);
        assertEquals(1, count(evs, QT_GPU_ZONE_BEGIN));
        assertEquals(1, count(evs, QT_GPU_ZONE_END), "orphan GpuZoneEnd must be dropped");
        final List<Ev> sigTimes = evs.stream().filter(e -> e.type() == QT_GPU_TIME).toList();
        assertEquals((glCtx << 16) | sb, sigTimes.get(0).b(), "orphan GpuTime must be dropped");
        assertEquals(gpuAnchor + 20_000, sigTimes.get(0).time());
        assertEquals(gpuAnchor + 21_000, sigTimes.get(1).time());

        // ---- 4. Пересинхронизация часов
        final long beforeSync = System.nanoTime();
        Tracy.gpuTimeSync(glCtx, 5_000_000L);
        final Ev sync = gui.await(QT_GPU_TIME_SYNC);
        assertEquals(5_000_000L, sync.a());
        assertEquals(glCtx, sync.b());
        assertTrue(sync.time() >= beforeSync && sync.time() <= System.nanoTime());

        shutdownWith(gui);

        // ---- 5. Новое подключение: все контексты объявляются заново (с текущим якорем), refGpu с нуля
        final int port2 = freePort();
        Tracy.start(port2);
        final FakeGui gui2 = new FakeGui(port2);
        gui2.handshake();
        final int q2 = Tracy.gpuZoneBegin(glCtx, LOC_GPU);
        Tracy.gpuZoneEnd(glCtx);
        Tracy.gpuTime(glCtx, q2, 5_000_123L);
        evs = readUntil(gui2, QT_GPU_TIME, 1);
        final List<Ev> ctxs = evs.stream().filter(e -> e.type() == QT_GPU_NEW_CONTEXT).toList();
        assertEquals(2, ctxs.size(), "both contexts are re-announced on reconnect");
        assertEquals(5_000_000L, ctxs.get(0).a(), "re-announced with the anchor from the last GpuTimeSync");
        assertEquals(sync.time(), ctxs.get(0).time());
        assertEquals(2, count(evs, QT_GPU_CONTEXT_NAME));
        assertEquals(5_000_123L, evs.get(evs.size() - 1).time(), "refGpu restarts from 0 per connection");
        shutdownWith(gui2);
    }
}
