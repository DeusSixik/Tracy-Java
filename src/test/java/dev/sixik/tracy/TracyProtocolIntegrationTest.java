package dev.sixik.tracy;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static dev.sixik.tracy.TracyProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Сквозной тест протокола: тест играет роль GUI Tracy (как {@code server/TracyWorker.cpp}) —
 * делает handshake, читает {@code WelcomeMessage}, распаковывает поток LZ4-кадров независимым
 * декодером, разбирает {@code QueueItem}-ы, восстанавливает абсолютные времена по правилам сервера
 * и отправляет {@code ServerQuery}.
 */
class TracyProtocolIntegrationTest {

    private static final int LOC = Tracy.registerLocation("TestZone", "TestClass.testMethod", "TestClass.java", 123, 0x112233);
    private static final int LOC_INNER = Tracy.registerLocation(null, "TestClass.inner", "TestClass.java", 130, 0);

    /** Разобранное событие: тип + абсолютное время (по правилам сервера) + поля. */
    record Ev(int type, long time, long a, long b, String str) {
    }

    @AfterAll
    static void stop() {
        Tracy.shutdown();
    }

    /** Мини-GUI: чтение кадров, распаковка и разбор событий. */
    static final class FakeGui {
        final Socket socket;
        final DataInputStream in;
        final OutputStream out;
        final Lz4TestDecoder dec = new Lz4TestDecoder();
        int parsed;               // сколько байт истории уже разобрано
        long refThread;           // m_refTimeThread сервера
        long refGpu;              // m_refTimeGpu сервера
        String singleString;      // последняя SingleStringData(8): привязывается к следующему GpuContextName
        final List<Ev> events = new ArrayList<>();

        FakeGui(int port) throws IOException {
            socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(10_000);
            in = new DataInputStream(socket.getInputStream());
            out = socket.getOutputStream();
        }

        /** Reads wire color bytes {@code b, g, r} as {@code 0xRRGGBB}. */
        static long bgr(byte[] b, int o) {
            return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16);
        }

        static long le(byte[] b, int o, int n) {
            long v = 0;
            for (int i = n - 1; i >= 0; i--) v = (v << 8) | (b[o + i] & 0xFF);
            return v;
        }

        byte[] readRaw(int n) throws IOException {
            final byte[] b = new byte[n];
            in.readFully(b);
            return b;
        }

        void query(int type, long ptr) throws IOException {
            final ByteBuffer q = ByteBuffer.allocate(SERVER_QUERY_PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            q.put((byte) type).putLong(ptr).putInt(0);
            out.write(q.array());
            out.flush();
        }

        /** Читает один LZ4-кадр и разбирает все полные события из него. */
        void readFrame() throws IOException {
            final byte[] hdr = readRaw(4);
            final int csize = (int) le(hdr, 0, 4);
            assertTrue(csize > 0 && csize <= LZ4_SIZE, "bad lz4 frame size " + csize);
            final byte[] block = readRaw(csize);
            final int at = dec.decodeBlock(block, 0, csize, TARGET_FRAME_SIZE);
            assertEquals(parsed, at, "frame must start where the previous one ended");
            final byte[] h = dec.history();
            int p = parsed;
            final int end = dec.size();
            while (p < end) {
                final int type = h[p] & 0xFF;
                switch (type) {
                    case QT_THREAD_CONTEXT -> {
                        refThread = 0;
                        events.add(new Ev(type, 0, le(h, p + 1, 4), 0, null));
                        p += SZ_THREAD_CONTEXT;
                    }
                    case QT_ZONE_BEGIN16 -> {
                        refThread += le(h, p + 1, 2);
                        events.add(new Ev(QT_ZONE_BEGIN, refThread, le(h, p + 3, 8), 0, null));
                        p += SZ_ZONE_BEGIN16;
                    }
                    case QT_ZONE_BEGIN32 -> {
                        refThread += le(h, p + 1, 4) + PROTOCOL_OFFSET_16;
                        events.add(new Ev(QT_ZONE_BEGIN, refThread, le(h, p + 5, 8), 0, null));
                        p += SZ_ZONE_BEGIN32;
                    }
                    case QT_ZONE_BEGIN -> {
                        final long t = le(h, p + 1, 8);
                        refThread += t >= 0 ? t + PROTOCOL_OFFSET_32 : t;
                        events.add(new Ev(QT_ZONE_BEGIN, refThread, le(h, p + 9, 8), 0, null));
                        p += SZ_ZONE_BEGIN;
                    }
                    case QT_ZONE_END16 -> {
                        refThread += le(h, p + 1, 2);
                        events.add(new Ev(QT_ZONE_END, refThread, 0, 0, null));
                        p += SZ_ZONE_END16;
                    }
                    case QT_ZONE_END32 -> {
                        refThread += le(h, p + 1, 4) + PROTOCOL_OFFSET_16;
                        events.add(new Ev(QT_ZONE_END, refThread, 0, 0, null));
                        p += SZ_ZONE_END32;
                    }
                    case QT_ZONE_END -> {
                        final long t = le(h, p + 1, 8);
                        refThread += t >= 0 ? t + PROTOCOL_OFFSET_32 : t;
                        events.add(new Ev(QT_ZONE_END, refThread, 0, 0, null));
                        p += SZ_ZONE_END;
                    }
                    case QT_PLOT_DATA_INT, QT_PLOT_DATA_DOUBLE -> {
                        refThread += le(h, p + 9, 8);
                        events.add(new Ev(type, refThread, le(h, p + 1, 8), le(h, p + 17, 8), null));
                        p += SZ_PLOT_DATA_64;
                    }
                    case QT_PLOT_DATA_FLOAT -> {
                        refThread += le(h, p + 9, 8);
                        events.add(new Ev(type, refThread, le(h, p + 1, 8), le(h, p + 17, 4), null));
                        p += SZ_PLOT_DATA_FLOAT;
                    }
                    case QT_FRAME_MARK_MSG -> {
                        events.add(new Ev(type, le(h, p + 1, 8), le(h, p + 9, 8), 0, null));
                        p += SZ_FRAME_MARK;
                    }
                    case QT_PLOT_CONFIG -> {
                        events.add(new Ev(type, 0, le(h, p + 1, 8), h[p + 11], null));
                        p += SZ_PLOT_CONFIG;
                    }
                    case QT_SOURCE_LOCATION -> {
                        // name, function, file, line, color(rgb)
                        final long color = (h[p + 29] & 0xFF) | ((h[p + 30] & 0xFF) << 8) | ((h[p + 31] & 0xFF) << 16);
                        events.add(new Ev(type, le(h, p + 25, 4), le(h, p + 1, 8), color,
                                le(h, p + 9, 8) + "," + le(h, p + 17, 8)));
                        p += SZ_SOURCE_LOCATION;
                    }
                    case QT_KEEP_ALIVE, QT_TERMINATE, QT_ACK_SERVER_QUERY_NOOP, QT_ACK_SYMBOL_CODE_NOT_AVAILABLE -> {
                        events.add(new Ev(type, 0, 0, 0, null));
                        p += 1;
                    }
                    case QT_ACK_SOURCE_CODE_NOT_AVAILABLE -> {
                        events.add(new Ev(type, 0, le(h, p + 1, 4), 0, null));
                        p += SZ_ACK_SOURCE_CODE_NOT_AVAILABLE;
                    }
                    case QT_STRING_DATA, QT_THREAD_NAME, QT_PLOT_NAME & 0xFF, QT_FRAME_NAME & 0xFF -> {
                        final long ptr = le(h, p + 1, 8);
                        final int len = (int) le(h, p + 9, 2);
                        events.add(new Ev(type, 0, ptr, 0, new String(h, p + 11, len, StandardCharsets.UTF_8)));
                        p += SZ_STRING_TRANSFER + 2 + len;
                    }
                    case QT_ZONE_TEXT, QT_ZONE_NAME -> {
                        // str = text from the preceding SingleStringData
                        assertNotNull(singleString, "ZoneText/ZoneName must be preceded by SingleStringData");
                        events.add(new Ev(type, 0, 0, 0, singleString));
                        singleString = null;
                        p += SZ_ZONE_TEXT;
                    }
                    case QT_ZONE_COLOR -> {
                        // b = 0xRRGGBB
                        events.add(new Ev(type, 0, 0, bgr(h, p + 1), null));
                        p += SZ_ZONE_COLOR;
                    }
                    case QT_ZONE_VALUE -> {
                        events.add(new Ev(type, 0, le(h, p + 1, 8), 0, null));
                        p += SZ_ZONE_VALUE;
                    }
                    case QT_MESSAGE, QT_MESSAGE_COLOR -> {
                        // time absolute, a = metadata, b = 0xRRGGBB (or -1 without color), str = text
                        assertNotNull(singleString, "Message must be preceded by SingleStringData");
                        final boolean colored = type == QT_MESSAGE_COLOR;
                        final int size = colored ? SZ_MESSAGE_COLOR : SZ_MESSAGE;
                        events.add(new Ev(type, le(h, p + 1, 8), h[p + size - 1] & 0xFF, colored ? bgr(h, p + 9) : -1, singleString));
                        singleString = null;
                        p += size;
                    }
                    case QT_MESSAGE_APP_INFO -> {
                        assertNotNull(singleString, "MessageAppInfo must be preceded by SingleStringData");
                        events.add(new Ev(type, le(h, p + 1, 8), 0, 0, singleString));
                        singleString = null;
                        p += SZ_MESSAGE_APP_INFO;
                    }
                    case QT_MESSAGE_LITERAL, QT_MESSAGE_LITERAL_COLOR -> {
                        // time absolute, a = text pointer, b = metadata | rgb << 8 (rgb = 0 without color)
                        final boolean colored = type == QT_MESSAGE_LITERAL_COLOR;
                        final long tagged = le(h, p + (colored ? 12 : 9), 8);
                        final long rgb = colored ? bgr(h, p + 9) : 0;
                        events.add(new Ev(type, le(h, p + 1, 8), tagged >>> 8, (tagged & 0xFF) | (rgb << 8), null));
                        p += colored ? SZ_MESSAGE_LITERAL_COLOR : SZ_MESSAGE_LITERAL;
                    }
                    case QT_FRAME_MARK_MSG_START, QT_FRAME_MARK_MSG_END -> {
                        events.add(new Ev(type, le(h, p + 1, 8), le(h, p + 9, 8), 0, null));
                        p += SZ_FRAME_MARK;
                    }
                    case QT_GPU_NEW_CONTEXT -> {
                        // time = cpuTime, a = gpuTime, b = thread<<32 | flags<<16 | context<<8 | type, str = period
                        final long b = (le(h, p + 17, 4) << 32) | ((h[p + 26] & 0xFF) << 16) | ((h[p + 25] & 0xFF) << 8) | (h[p + 27] & 0xFF);
                        events.add(new Ev(type, le(h, p + 1, 8), le(h, p + 9, 8), b,
                                Float.toString(Float.intBitsToFloat((int) le(h, p + 21, 4)))));
                        p += SZ_GPU_NEW_CONTEXT;
                    }
                    case QT_SINGLE_STRING_DATA8 -> {
                        final int len = h[p + 1] & 0xFF;
                        singleString = new String(h, p + 2, len, StandardCharsets.UTF_8);
                        p += 2 + len;
                    }
                    case QT_SINGLE_STRING_DATA -> {
                        final int len = (int) le(h, p + 1, 2) + 256;
                        singleString = new String(h, p + 3, len, StandardCharsets.UTF_8);
                        p += 3 + len;
                    }
                    case QT_GPU_CONTEXT_NAME -> {
                        assertNotNull(singleString, "GpuContextName must be preceded by SingleStringData");
                        events.add(new Ev(type, 0, 0, h[p + 1] & 0xFF, singleString));
                        singleString = null;
                        p += SZ_GPU_CONTEXT_NAME;
                    }
                    case QT_GPU_ZONE_BEGIN, QT_GPU_ZONE_END -> {
                        // time = cpuTime, a = srcloc (begin), b = thread<<32 | context<<16 | queryId
                        refThread += le(h, p + 1, 8);
                        final long b = (le(h, p + 9, 4) << 32) | ((h[p + 15] & 0xFF) << 16) | le(h, p + 13, 2);
                        final boolean begin = type == QT_GPU_ZONE_BEGIN;
                        events.add(new Ev(type, refThread, begin ? le(h, p + 16, 8) : 0, b, null));
                        p += begin ? SZ_GPU_ZONE_BEGIN : SZ_GPU_ZONE_END;
                    }
                    case QT_GPU_TIME -> {
                        // time = gpuTime, b = context<<16 | queryId
                        refGpu += le(h, p + 1, 8);
                        events.add(new Ev(type, refGpu, 0, ((h[p + 11] & 0xFF) << 16) | le(h, p + 9, 2), null));
                        p += SZ_GPU_TIME;
                    }
                    case QT_GPU_TIME_SYNC -> {
                        // time = cpuTime, a = gpuTime, b = context
                        events.add(new Ev(type, le(h, p + 9, 8), le(h, p + 1, 8), h[p + 17] & 0xFF, null));
                        p += SZ_GPU_TIME_SYNC;
                    }
                    default -> fail("unexpected QueueType " + type + " at stream offset " + p);
                }
            }
            assertEquals(end, p, "events must not straddle frames past the stream end");
            parsed = p;
        }

        /** Handshake + WelcomeMessage + OnDemandPayload; ждёт, пока клиент начнёт запись событий. */
        void handshake() throws IOException {
            final ByteBuffer hs = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            hs.put(HANDSHAKE_SHIBBOLETH).putInt(PROTOCOL_VERSION);
            out.write(hs.array());
            out.flush();
            assertEquals(HANDSHAKE_WELCOME, readRaw(1)[0]);
            readRaw(WELCOME_MESSAGE_SIZE);
            readRaw(ON_DEMAND_PAYLOAD_SIZE);
            final long deadline = System.nanoTime() + 5_000_000_000L;
            while (!Tracy.isConnected()) {
                assertTrue(System.nanoTime() < deadline, "client did not enter connected state");
                Thread.onSpinWait();
            }
        }

        /** Читает кадры, пока не появится событие типа {@code type}; возвращает его. */
        Ev await(int type) throws IOException {
            // KeepAlive arrives every second, so the socket timeout alone never fires for a missing event.
            final long deadline = System.nanoTime() + 20_000_000_000L;
            for (int scanned = 0; ; ) {
                assertTrue(System.nanoTime() < deadline, "event type " + type + " did not arrive within 20 s");
                for (; scanned < events.size(); scanned++) {
                    if (events.get(scanned).type == type) return events.remove(scanned);
                }
                readFrame();
            }
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void fullSession_handshakeEventsQueriesAndTerminate_matchProtocolV83() throws Exception {
        final int port = freePort();
        final long beforeStart = System.nanoTime();
        Tracy.start(port);
        Tracy.zoneBegin(LOC_INNER); // открыта ДО подключения GUI: её ZoneEnd не должен уйти на провод

        final FakeGui gui = new FakeGui(port);
        // --- Handshake
        final ByteBuffer hs = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        hs.put(HANDSHAKE_SHIBBOLETH).putInt(PROTOCOL_VERSION);
        gui.out.write(hs.array());
        gui.out.flush();
        assertEquals(HANDSHAKE_WELCOME, gui.readRaw(1)[0]);

        // --- WelcomeMessage: проверка смещений полей
        final byte[] w = gui.readRaw(WELCOME_MESSAGE_SIZE);
        final ByteBuffer wb = ByteBuffer.wrap(w).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(1.0, wb.getDouble(WM_TIMER_MUL), 0.0, "timerMul must be exactly 1: ticks are nanoseconds");
        final long initBegin = wb.getLong(WM_INIT_BEGIN);
        assertTrue(initBegin >= beforeStart);
        assertTrue(wb.getLong(WM_INIT_END) >= initBegin);
        assertTrue(wb.getLong(WM_RESOLUTION) >= 1);
        assertEquals(ProcessHandle.current().pid(), wb.getLong(WM_PID));
        assertEquals(WELCOME_FLAG_ON_DEMAND, w[WM_FLAGS]);
        assertEquals(0, w[WM_PROGRAM_NAME + PROGRAM_NAME_SIZE - 1], "programName must be null-terminated");
        assertEquals(0, w[WM_HOST_INFO + HOST_INFO_SIZE - 1], "hostInfo must be null-terminated");
        assertTrue(new String(w, WM_HOST_INFO, 32, StandardCharsets.UTF_8).startsWith("OS: "));
        final byte[] od = gui.readRaw(ON_DEMAND_PAYLOAD_SIZE);
        final long currentTime = FakeGui.le(od, 8, 8);
        assertTrue(currentTime >= initBegin);

        // --- Producer: ждём включения записи и пишем события
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (!Tracy.isConnected()) {
            assertTrue(System.nanoTime() < deadline, "client did not enter connected state");
            Thread.onSpinWait();
        }
        Tracy.zoneEnd(); // «осиротевший» ZoneEnd — worker обязан его отбросить
        final long t0 = System.nanoTime();
        Tracy.zoneBegin(LOC);
        Tracy.zoneBegin(LOC_INNER);
        Thread.sleep(2); // > 65536 нс: дельта зоны пойдёт 32-битной формой
        Tracy.zoneEnd();
        Tracy.zoneEnd();
        Tracy.plot("ints", 42L);
        Tracy.plot("doubles", 2.5);
        Tracy.plot("floats", 1.25f);
        Tracy.frameMark();
        final long t1 = System.nanoTime();

        // --- Проверка событий
        final Ev ctx = gui.await(QT_THREAD_CONTEXT);
        assertEquals((int) Thread.currentThread().getId(), (int) ctx.a);
        final Ev b1 = gui.await(QT_ZONE_BEGIN);
        final Ev b2 = gui.await(QT_ZONE_BEGIN);
        final Ev e2 = gui.await(QT_ZONE_END);
        final Ev e1 = gui.await(QT_ZONE_END);
        assertEquals(LOC, b1.a);
        assertEquals(LOC_INNER, b2.a);
        assertTrue(t0 <= b1.time && b1.time <= b2.time && b2.time < e2.time && e2.time <= e1.time && e1.time <= t1,
                "zone times must be absolute nanoTime values reconstructed exactly like the server does");
        assertTrue(e2.time - b2.time >= 2_000_000L, "inner zone covers the 2 ms sleep");

        final Ev pi = gui.await(QT_PLOT_DATA_INT);
        assertEquals(42L, pi.b);
        final Ev pd = gui.await(QT_PLOT_DATA_DOUBLE);
        assertEquals(2.5, Double.longBitsToDouble(pd.b), 0.0);
        final Ev pf = gui.await(QT_PLOT_DATA_FLOAT);
        assertEquals(1.25f, Float.intBitsToFloat((int) pf.b), 0.0f);
        assertTrue(pi.time >= e1.time && pf.time <= t1);

        final Ev fm = gui.await(QT_FRAME_MARK_MSG);
        assertEquals(0L, fm.a, "main frame has name pointer 0");
        assertTrue(fm.time >= pf.time && fm.time <= t1);

        // --- Запросы GUI
        gui.query(SQ_SOURCE_LOCATION, LOC);
        final Ev sl = gui.await(QT_SOURCE_LOCATION);
        assertEquals(123, sl.time);           // line
        assertEquals(0x112233, sl.b);         // color rgb
        final String[] funcFile = sl.str.split(",");
        gui.query(SQ_STRING, sl.a);
        assertEquals("TestZone", gui.await(QT_STRING_DATA).str);
        gui.query(SQ_STRING, Long.parseLong(funcFile[0]));
        assertEquals("TestClass.testMethod", gui.await(QT_STRING_DATA).str);
        gui.query(SQ_STRING, Long.parseLong(funcFile[1]));
        assertEquals("TestClass.java", gui.await(QT_STRING_DATA).str);

        gui.query(SQ_SOURCE_LOCATION, LOC_INNER);
        assertEquals(0L, gui.await(QT_SOURCE_LOCATION).a, "null zone name is sent as nullptr");

        gui.query(SQ_THREAD_STRING, ctx.a);
        assertEquals(Thread.currentThread().getName(), gui.await(QT_THREAD_NAME).str);
        gui.query(SQ_PLOT_NAME, pi.a);
        assertEquals("ints", gui.await(QT_PLOT_NAME & 0xFF).str);

        gui.query(SQ_DATA_TRANSFER, 12);
        gui.await(QT_ACK_SERVER_QUERY_NOOP);
        gui.query(SQ_SOURCE_CODE, 77);
        assertEquals(77, gui.await(QT_ACK_SOURCE_CODE_NOT_AVAILABLE).a);
        gui.query(SQ_STRING, 999_999);
        assertEquals("???", gui.await(QT_STRING_DATA).str, "unknown pointers still get a reply");

        // --- PlotConfig для всех графиков
        int configs = 0;
        while (configs < 3) {
            final Ev pc = gui.await(QT_PLOT_CONFIG);
            assertEquals(1, pc.b, "fill flag");
            configs++;
        }

        // --- Много событий: проверка кадров > 256 КиБ и окна LZ4
        for (int i = 0; i < 200_000; i++) {
            Tracy.zoneBegin(LOC);
            Tracy.zoneEnd();
        }
        int seen = 0;
        while (seen < 400_000) {
            for (Ev e : gui.events) {
                if (e.type == QT_ZONE_BEGIN || e.type == QT_ZONE_END) {
                    assertEquals(seen % 2 == 0 ? QT_ZONE_BEGIN : QT_ZONE_END, e.type, "begin/end must alternate");
                    seen++;
                }
            }
            gui.events.clear();
            if (seen < 400_000) gui.readFrame();
        }
        assertTrue(gui.dec.size() > 2 * TARGET_FRAME_SIZE, "stream must span several full 256 KiB frames");

        // --- Shutdown: Terminate, затем ServerQueryTerminate от GUI
        final Thread stopper = new Thread(Tracy::shutdown);
        stopper.start();
        gui.await(QT_TERMINATE);
        gui.query(SQ_TERMINATE, 0);
        stopper.join(15_000);
        assertFalse(stopper.isAlive());
        assertFalse(Tracy.isConnected());
        gui.socket.close();
    }

    @Test
    void handshake_wrongProtocolVersion_repliesMismatch() throws Exception {
        final int port = freePort();
        Tracy.start(port);
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            final ByteBuffer hs = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
            hs.put(HANDSHAKE_SHIBBOLETH).putInt(PROTOCOL_VERSION - 1);
            s.getOutputStream().write(hs.array());
            final InputStream in = s.getInputStream();
            assertEquals(HANDSHAKE_PROTOCOL_MISMATCH, in.read());
        } finally {
            Tracy.shutdown();
        }
    }
}
