package dev.sixik.tracy;

import dev.sixik.tracy.TracyProtocolIntegrationTest.Ev;
import dev.sixik.tracy.TracyProtocolIntegrationTest.FakeGui;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static dev.sixik.tracy.TracyProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end tests for messages, zone extras, named/discontinuous frames, application info and the UDP discovery
 * broadcast. The fake GUI decodes the stream exactly like {@code server/TracyWorker.cpp}; records the server would
 * reject with a fatal failure (zone extras without an open zone, FrameMarkMsgEnd without a start) must never be sent.
 */
class TracyMessagesIntegrationTest {

    private static final int LOC = Tracy.registerLocation("Static name", "MessagesTest.zone", "MessagesTest.java", 7, 0xABCDEF);

    @AfterAll
    static void stop() {
        Tracy.shutdown();
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    /** Reads frames until {@code n} events of {@code type} arrived; returns all events up to the last of them. */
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

    private static List<Ev> ofType(List<Ev> evs, int... types) {
        final List<Ev> r = new ArrayList<>();
        for (Ev e : evs) for (int t : types) if (e.type() == t) r.add(e);
        return r;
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
    void messagesZoneExtrasFramesAndAppInfo_matchServerSemantics() throws Exception {
        final int port = freePort();
        Tracy.start(port);
        Tracy.appInfo("Build: unit-test");
        Tracy.zoneBegin(LOC); // not recorded: no GUI yet

        final FakeGui gui = new FakeGui(port);
        gui.handshake();
        Tracy.appInfo("Late info line"); // registered mid-connection: must still be sent

        // ---- Orphans: no zone of this thread is open on the wire, the server would report ZoneTextFailure etc.
        Tracy.zoneText("orphan text");
        Tracy.zoneColor(0x010203);
        Tracy.zoneValue(1);
        Tracy.zoneEnd(); // closes the zone opened before the GUI connected: dropped by the worker
        Tracy.zoneName("orphan name");

        // ---- Zone extras on a live zone
        final StringBuilder sb = new StringBuilder();
        Tracy.zoneBegin(LOC);
        Tracy.zoneText("first");
        sb.append("second ").append(42);
        Tracy.zoneText(sb);
        Tracy.zoneName("Dynamic name ✓");
        Tracy.zoneColor(0x123456);
        Tracy.zoneValue(0xFFFF_FFFF_FFFFL);
        Tracy.zoneEnd();

        // ---- Messages
        final String unicode = "цвет ✓ 😀";
        final String long300 = "L".repeat(300);
        final int literal = Tracy.registerMessage("literal text");
        final long t0 = System.nanoTime();
        Tracy.message("hello");
        Tracy.message(unicode, 0xFF8000);
        Tracy.message(Tracy.SEVERITY_ERROR, long300, 0);
        Tracy.message("x".repeat(70_000)); // truncated to MAX_TEXT_BYTES
        Tracy.messageLiteral(literal);
        Tracy.messageLiteral(Tracy.SEVERITY_WARNING, literal, 0x00FF00);
        final long t1 = System.nanoTime();

        // ---- Frames
        final int loading = Tracy.registerFrame("Loading");
        final int physics = Tracy.registerFrame("Physics");
        Tracy.frameMarkEnd(loading);   // no open frame: dropped (fatal FrameEndFailure on the server)
        Tracy.frameMarkStart(loading);
        Tracy.frameMarkStart(loading); // already open: dropped
        final Thread ender = new Thread(() -> Tracy.frameMarkEnd(loading), "Frame ender");
        ender.start();
        ender.join();
        Tracy.frameMark(physics);

        final List<Ev> evs = readUntil(gui, QT_FRAME_MARK_MSG_END, 1);

        // App info: both lines, in registration order
        final List<Ev> info = ofType(evs, QT_MESSAGE_APP_INFO);
        assertEquals(2, info.size());
        assertEquals("Build: unit-test", info.get(0).str());
        assertEquals("Late info line", info.get(1).str());

        // Zone extras: orphans dropped, the rest attached between ZoneBegin and ZoneEnd in call order
        final List<Ev> zoneEvs = ofType(evs, QT_ZONE_BEGIN, QT_ZONE_END, QT_ZONE_TEXT, QT_ZONE_NAME, QT_ZONE_COLOR, QT_ZONE_VALUE);
        assertEquals(List.of((int) QT_ZONE_BEGIN, (int) QT_ZONE_TEXT, (int) QT_ZONE_TEXT, (int) QT_ZONE_NAME,
                        (int) QT_ZONE_COLOR, (int) QT_ZONE_VALUE, (int) QT_ZONE_END),
                zoneEvs.stream().map(Ev::type).toList(), "orphan extras must be dropped, live ones kept in order");
        assertEquals("first", zoneEvs.get(1).str());
        assertEquals("second 42", zoneEvs.get(2).str());
        assertEquals("Dynamic name ✓", zoneEvs.get(3).str());
        assertEquals(0x123456, zoneEvs.get(4).b());
        assertEquals(0xFFFF_FFFF_FFFFL, zoneEvs.get(5).a());

        // Text messages: absolute time, metadata = severity << 4 | User
        final List<Ev> msgs = ofType(evs, QT_MESSAGE, QT_MESSAGE_COLOR);
        assertEquals(4, msgs.size());
        assertEquals("hello", msgs.get(0).str());
        assertEquals(QT_MESSAGE, msgs.get(0).type());
        assertEquals(Tracy.SEVERITY_INFO << 4, msgs.get(0).a());
        assertEquals(-1, msgs.get(0).b());
        assertEquals(QT_MESSAGE_COLOR, msgs.get(1).type());
        assertEquals(unicode, msgs.get(1).str(), "UTF-8 incl. surrogate pairs survives the ring");
        assertEquals(0xFF8000, msgs.get(1).b());
        assertEquals(long300, msgs.get(2).str(), "texts over 255 bytes use SingleStringData (16-bit length)");
        assertEquals(Tracy.SEVERITY_ERROR << 4, msgs.get(2).a());
        assertEquals(Tracy.MAX_TEXT_BYTES, msgs.get(3).str().length(), "over-long text is truncated");
        for (Ev e : msgs) assertTrue(t0 <= e.time() && e.time() <= t1, "message time is absolute nanoTime");

        // Literal messages: pointer + metadata in TaggedUserlandAddress
        final List<Ev> lits = ofType(evs, QT_MESSAGE_LITERAL, QT_MESSAGE_LITERAL_COLOR);
        assertEquals(2, lits.size());
        assertEquals(QT_MESSAGE_LITERAL, lits.get(0).type());
        assertEquals(literal, lits.get(0).a());
        assertEquals(Tracy.SEVERITY_INFO << 4, lits.get(0).b());
        assertEquals(QT_MESSAGE_LITERAL_COLOR, lits.get(1).type());
        assertEquals((Tracy.SEVERITY_WARNING << 4) | (0x00FF00L << 8), lits.get(1).b());
        assertTrue(t0 <= lits.get(1).time() && lits.get(1).time() <= t1);

        // Frames: one start, one end (cross-thread), orphan end and duplicate start dropped
        final List<Ev> starts = ofType(evs, QT_FRAME_MARK_MSG_START);
        final List<Ev> ends = ofType(evs, QT_FRAME_MARK_MSG_END);
        assertEquals(1, starts.size(), "duplicate FrameMarkStart must be dropped");
        assertEquals(1, ends.size(), "FrameMarkEnd without a start must be dropped");
        assertEquals(loading, starts.get(0).a());
        assertEquals(loading, ends.get(0).a());
        assertTrue(evs.indexOf(starts.get(0)) < evs.indexOf(ends.get(0)) && starts.get(0).time() <= ends.get(0).time());
        // FrameMarkMsg is not deferred, so it arrives before the deferred FrameMarkMsgEnd and is already in evs.
        final List<Ev> named = ofType(evs, QT_FRAME_MARK_MSG);
        assertEquals(1, named.size());
        assertEquals(physics, named.get(0).a(), "named continuous frame carries its name pointer");

        // GUI queries for the referenced strings
        gui.query(SQ_STRING, literal);
        assertEquals("literal text", gui.await(QT_STRING_DATA).str());
        gui.query(SQ_FRAME_NAME, loading);
        assertEquals("Loading", gui.await(QT_FRAME_NAME & 0xFF).str());

        shutdownWith(gui);
    }

    @Test
    void udpBroadcast_announcesClientAndMarksBusyOnConnect() throws Exception {
        final int port = freePort();
        try (DatagramSocket udp = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0))) {
            udp.setSoTimeout(5_000);
            System.setProperty("tracy.broadcast", "true");
            System.setProperty("tracy.broadcastAddress", "127.0.0.1");
            System.setProperty("tracy.broadcastPort", Integer.toString(udp.getLocalPort()));
            Tracy.start(port);

            final ByteBuffer idle = receive(udp);
            assertEquals(BROADCAST_VERSION, idle.getShort(BC_VERSION));
            assertEquals((short) port, idle.getShort(BC_LISTEN_PORT));
            assertEquals(PROTOCOL_VERSION, idle.getInt(BC_PROTOCOL));
            assertEquals(ProcessHandle.current().pid(), idle.getLong(BC_PID));
            assertTrue(idle.getInt(BC_ACTIVE_TIME) >= 0, "active time in seconds since start");
            final int nameLen = idle.limit() - BC_PROGRAM_NAME - 1;
            assertTrue(nameLen > 0 && nameLen < PROGRAM_NAME_SIZE);
            assertEquals(0, idle.get(idle.limit() - 1), "programName is sent with its NUL terminator");

            final FakeGui gui = new FakeGui(port);
            gui.handshake();
            ByteBuffer busy;
            do {
                busy = receive(udp); // a periodic packet may still be in flight
            } while (busy.getInt(BC_ACTIVE_TIME) != -1);
            assertEquals((short) port, busy.getShort(BC_LISTEN_PORT));

            shutdownWith(gui);
        } finally {
            System.setProperty("tracy.broadcast", "false");
            System.clearProperty("tracy.broadcastAddress");
            System.clearProperty("tracy.broadcastPort");
        }
    }

    private static ByteBuffer receive(DatagramSocket udp) throws IOException {
        final DatagramPacket p = new DatagramPacket(new byte[256], 256);
        udp.receive(p);
        final ByteBuffer b = ByteBuffer.wrap(p.getData(), 0, p.getLength()).slice().order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(new String(p.getData(), BC_PROGRAM_NAME, p.getLength() - BC_PROGRAM_NAME - 1, StandardCharsets.UTF_8).indexOf('\0'), -1);
        return b;
    }
}
