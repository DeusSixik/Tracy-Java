package dev.sixik.tracy;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.channels.DatagramChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.locks.LockSupport;

import static dev.sixik.tracy.TracyProtocol.*;

/**
 * Client background network thread — ports {@code Profiler::Worker} / {@code Dequeue} / {@code HandleServerQuery}.
 *
 * <p>Lifecycle: accept GUI TCP connection &rarr; handshake ({@code "TracyPrf"} + version) &rarr;
 * {@code HandshakeWelcome} + {@code WelcomeMessage} + {@code OnDemandPayloadMessage} (uncompressed) &rarr;
 * stream of LZ4 frames {@code [uint32 size][block]}, each carrying at most {@link TracyProtocol#TARGET_FRAME_SIZE}
 * uncompressed event bytes.
 *
 * <p>The send buffer {@link #buf} also serves as the LZ4 sliding dictionary: each frame is encoded
 * immediately after previously sent data so {@link TracyLz4#compressContinue} can reference up to
 * 64 KiB of prior frames. When buffer space runs low, the last 64 KiB are copied back to index 0
 * ({@link #slideWindow()}).
 */
final class TracyWorker {

    /**
     * LZ4 sliding dictionary size in bytes.
     */
    static final int WINDOW = 64 * 1024;
    /**
     * Send buffer capacity: history window plus two target frames.
     */
    static final int BUFFER_SIZE = WINDOW + 2 * TARGET_FRAME_SIZE;

    /**
     * Handshake read timeout from a newly accepted client, ns.
     */
    private static final long HANDSHAKE_TIMEOUT_NS = 2_000_000_000L;
    /**
     * How long to continue answering GUI queries after sending {@code Terminate}, ns.
     */
    private static final long TERMINATE_TIMEOUT_NS = 10_000_000_000L;
    /**
     * {@code KeepAlive} interval when idle, ns.
     */
    private static final long KEEP_ALIVE_NS = 1_000_000_000L;
    /**
     * Maximum duration a non-blocking socket write may stall, ns.
     */
    private static final long WRITE_STALL_NS = 30_000_000_000L;

    /**
     * Incoming server query outcomes.
     */
    private static final int Q_OK = 0, Q_TERMINATE = 1, Q_DISCONNECT = 2;

    /**
     * Non-blocking server listening socket.
     */
    private final ServerSocketChannel server;

    /**
     * Send buffer and LZ4 history window.
     */
    private final byte[] buf = new byte[BUFFER_SIZE];
    /**
     * Little-endian view of {@link #buf} for absolute puts.
     */
    private final ByteBuffer out = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
    /**
     * Start offset of the unsent frame in {@link #buf}.
     */
    private int start;
    /**
     * Current write cursor in {@link #buf}.
     */
    private int pos;

    /**
     * LZ4 stream hash table.
     */
    private final int[] lz4Table = new int[TracyLz4.HASH_TABLE_SIZE];
    /**
     * Compressed frame buffer: 4-byte length prefix + block payload.
     */
    private final byte[] lz4Out = new byte[4 + LZ4_SIZE + TracyLz4.DST_SLACK];
    /**
     * ByteBuffer wrapper over {@link #lz4Out} for socket writes.
     */
    private final ByteBuffer lz4OutBuf = ByteBuffer.wrap(lz4Out).order(ByteOrder.LITTLE_ENDIAN);

    /**
     * Incoming {@code ServerQueryPacket} buffer.
     */
    private final ByteBuffer queries = ByteBuffer.allocate(SERVER_QUERY_PACKET_SIZE * 1024).order(ByteOrder.LITTLE_ENDIAN);

    /**
     * Active GUI socket.
     */
    private SocketChannel channel;
    /**
     * Active connection ID (local copy of {@link Tracy#connection}; stays valid while flushing after disconnect).
     */
    private int curConn;
    /**
     * Monotonic connection ID generator; static so IDs never repeat across client restarts.
     */
    private static int connCounter;
    /**
     * Thread ID associated with the most recently emitted events ({@code m_threadCtx}).
     */
    private int threadCtx;
    /**
     * Base timestamp for delta-encoding thread events ({@code m_refTimeThread}), ns.
     */
    private long refTime;
    /**
     * Number of plots that have already sent {@code PlotConfig} on the active connection.
     */
    private int plotsConfigured;
    /**
     * Whether ring records should be encoded (after {@code Terminate}, records are drained and discarded).
     */
    private boolean accepting;

    // ---- GPU

    /**
     * Number of GPU contexts announced via {@code GpuNewContext} on the active connection.
     */
    private int gpuContextsSent;
    /**
     * Base GPU timestamp for delta-encoding {@code GpuTime} ({@code m_refTimeGpu}, shared across contexts).
     */
    private long refGpu;
    /**
     * Bitsets tracking queryIds emitted in GpuZoneBegin/End and still awaiting GpuTime, per context (65536 bits = 1024 longs).
     * A GpuTime referencing an unsent queryId (zone opened before GUI connected) would dereference nullptr on the server, so it is dropped.
     */
    private final long[][] gpuPending = new long[256][];
    /**
     * Long count per deferred GPU entry: header, value1, value2.
     */
    private static final int DEFER_STRIDE = 3;
    /**
     * GpuTime/GpuTimeSync records read during the current pass. Emitted at the end of the NEXT pass:
     * if a timestamp was submitted from a different thread than the zone itself, its GpuZoneBegin may
     * have been published after we already drained that thread's ring in this pass, so deferring one
     * pass guarantees GpuZoneBegin is processed first.
     */
    private long[] deferCur = new long[DEFER_STRIDE * 256];
    /**
     * Deferred records from the previous pass.
     */
    private long[] deferPrev = new long[DEFER_STRIDE * 256];
    /**
     * Valid long counts in {@link #deferCur} and {@link #deferPrev}.
     */
    private int deferCurLen, deferPrevLen;

    // ---- Messages and frames

    /**
     * Number of {@link Tracy#appInfo} lines sent on the active connection.
     */
    private int appInfoSent;
    /**
     * Discontinuous frame sets currently open on the wire, as a bitset over frame name string IDs.
     * {@code FrameMarkMsgEnd} without an open frame is a fatal {@code FrameEndFailure} on the server, and a second
     * {@code FrameMarkMsgStart} corrupts the frame list, so both are dropped.
     */
    private long[] frameOpen = new long[64];
    /**
     * FrameMarkMsgStart/End records of the current pass as pairs {@code [type | id << 8, time]}. Like GPU times they
     * are emitted one pass later and sorted by time: start and end may come from different threads, and the server
     * requires them in time order.
     */
    private long[] frameCur = new long[64];
    /**
     * Frame records of the previous pass, emitted at the end of the current pass.
     */
    private long[] framePrev = new long[64];
    /**
     * Valid long counts in {@link #frameCur} and {@link #framePrev}.
     */
    private int frameCurLen, framePrevLen;

    // ---- UDP discovery broadcast

    /**
     * Broadcast socket, or {@code null} when disabled ({@code -Dtracy.broadcast=false}) or unavailable.
     */
    private DatagramChannel broadcast;
    /**
     * Broadcast destination: {@code 255.255.255.255:8086} by default, {@code 127.255.255.255} when listening on
     * loopback only (mirrors {@code TRACY_ONLY_LOCALHOST}); overridable via {@code -Dtracy.broadcastAddress}
     * and {@code -Dtracy.broadcastPort}.
     */
    private InetSocketAddress broadcastTarget;
    /**
     * Prepared {@code BroadcastMessage}; only {@code activeTime} changes between sends.
     */
    private ByteBuffer broadcastMsg;
    /**
     * {@link System#nanoTime()} of the last broadcast; 0 forces an immediate send.
     */
    private long lastBroadcast;

    TracyWorker(ServerSocketChannel server) {
        this.server = server;
    }

    // =============================================================================================
    // Connection loop
    // =============================================================================================

    /**
     * Background thread entry point.
     */
    void run() {
        long lastCleanup = System.nanoTime();
        openBroadcast();
        try {
            while (Tracy.running) {
                final SocketChannel ch = server.accept();
                if (ch != null) {
                    sendBroadcast(-1); // "busy": GUIs grey the entry out while a session is active
                    lastBroadcast = 0;
                    try {
                        serve(ch);
                    } catch (IOException ignored) {
                        // Connection dropped: return to waiting for the next GUI connection.
                    } finally {
                        Tracy.connection = 0;
                        channel = null;
                        try {
                            ch.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
                curConn = 0;
                accepting = false;
                drainThreads(); // discard any trailing events from the previous session
                final long now = System.nanoTime();
                if (now - lastCleanup > 1_000_000_000L) {
                    Tracy.removeDeadThreads();
                    lastCleanup = now;
                }
                if (lastBroadcast == 0 || now - lastBroadcast > BROADCAST_INTERVAL_NS) {
                    sendBroadcast((int) (System.currentTimeMillis() / 1000L - Tracy.epochSeconds));
                    lastBroadcast = now;
                }
                LockSupport.parkNanos(10_000_000L);
            }
        } catch (IOException ignored) {
        } finally {
            sendBroadcast(-1); // client is going away
            if (broadcast != null) {
                try {
                    broadcast.close();
                } catch (IOException ignored) {
                }
            }
            Tracy.connection = 0;
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Serves a single GUI connection from handshake until disconnect.
     *
     * @param ch accepted socket channel.
     * @throws IOException on I/O error or disconnect.
     */
    private void serve(SocketChannel ch) throws IOException {
        ch.configureBlocking(false);
        ch.socket().setTcpNoDelay(true);
        channel = ch;

        // --- Handshake: 8-byte shibboleth + uint32 ProtocolVersion.
        final ByteBuffer hs = ByteBuffer.allocate(HANDSHAKE_SHIBBOLETH.length + 4).order(ByteOrder.LITTLE_ENDIAN);
        final long deadline = System.nanoTime() + HANDSHAKE_TIMEOUT_NS;
        while (hs.hasRemaining()) {
            if (ch.read(hs) < 0 || System.nanoTime() > deadline) return;
            if (hs.hasRemaining()) LockSupport.parkNanos(1_000_000L);
        }
        for (int i = 0; i < HANDSHAKE_SHIBBOLETH.length; i++) {
            if (hs.get(i) != HANDSHAKE_SHIBBOLETH[i]) return;
        }
        if (hs.getInt(HANDSHAKE_SHIBBOLETH.length) != PROTOCOL_VERSION) {
            writeFully(ByteBuffer.wrap(new byte[]{HANDSHAKE_PROTOCOL_MISMATCH}));
            return;
        }

        // --- Welcome. Capture currentTime BEFORE enabling recording so all session events sort after it.
        final long currentTime = System.nanoTime();
        writeFully(buildWelcome(currentTime, totalFrames()));

        start = pos = 0;
        TracyLz4.reset(lz4Table);
        threadCtx = 0;
        refTime = 0;
        plotsConfigured = 0;
        gpuContextsSent = 0;
        refGpu = 0;
        deferCurLen = deferPrevLen = 0;
        for (long[] bits : gpuPending) if (bits != null) java.util.Arrays.fill(bits, 0L);
        appInfoSent = 0;
        frameCurLen = framePrevLen = 0;
        java.util.Arrays.fill(frameOpen, 0L);
        queries.clear();
        curConn = 0;
        accepting = false;
        drainThreads(); // drop anything left over in ring buffers from prior sessions
        if (++connCounter == 0) connCounter = 1;
        curConn = connCounter;
        accepting = true;
        Tracy.connection = curConn;

        // --- Main loop.
        long lastSend = System.nanoTime();
        for (; ; ) {
            if (!Tracy.running) {
                finish(false);
                return;
            }
            sendPlotConfigs();
            if (gpuContextsSent < Tracy.gpuContextCount)
                sendGpuContexts(Tracy.gpuContextCount - 1); // announce all contexts per connection
            if (appInfoSent < Tracy.appInfoCount) sendAppInfo();
            final boolean any = drainThreads();
            final boolean hadData = pos != start;
            if (hadData) commit();

            final int q = processQueries();
            if (q == Q_TERMINATE) return;
            if (q == Q_DISCONNECT) {
                finish(true);
                return;
            }
            if (pos != start) commit();

            final long now = System.nanoTime();
            if (hadData) lastSend = now;
            if (!any) {
                if (now - lastSend > KEEP_ALIVE_NS) {
                    need(1);
                    out.put(pos++, QT_KEEP_ALIVE);
                    commit();
                    lastSend = now;
                }
                LockSupport.parkNanos(1_000_000L);
            }
        }
    }

    /**
     * Ends the session: flushes remaining events, emits {@code Terminate}, and answers GUI queries
     * until the peer closes or times out. Port of {@code HandleDisconnect} / tail of {@code Worker}.
     *
     * @param serverRequested {@code true} if triggered by {@code ServerQueryDisconnect} from GUI.
     * @throws IOException on I/O failure.
     */
    private void finish(boolean serverRequested) throws IOException {
        Tracy.connection = 0;          // stop producers from writing new events
        sendPlotConfigs();
        drainThreads();                // finish sending events already stamped with curConn
        flushGpuDeferred();            // flush trailing deferred GpuTime entries now that all zones are drained
        emitFrames(framePrev, framePrevLen);
        emitFrames(frameCur, frameCurLen);
        framePrevLen = frameCurLen = 0;
        accepting = false;
        need(1);
        out.put(pos++, QT_TERMINATE);
        commit();
        final long deadline = System.nanoTime() + TERMINATE_TIMEOUT_NS;
        while (System.nanoTime() < deadline) {
            drainThreads();
            final int q = processQueries();
            if (pos != start) commit();
            if (q == Q_TERMINATE) return;
            LockSupport.parkNanos(1_000_000L);
        }
    }

    // =============================================================================================
    // UDP discovery broadcast
    // =============================================================================================

    /**
     * Opens the broadcast socket and prepares the {@code BroadcastMessage}. Failures only disable discovery.
     */
    private void openBroadcast() {
        if (!Boolean.parseBoolean(System.getProperty("tracy.broadcast", "true"))) return;
        try {
            final InetSocketAddress local = (InetSocketAddress) server.getLocalAddress();
            final boolean loopbackOnly = local.getAddress().isLoopbackAddress();
            final String addr = System.getProperty("tracy.broadcastAddress", loopbackOnly ? "127.255.255.255" : "255.255.255.255");
            broadcastTarget = new InetSocketAddress(InetAddress.getByName(addr), Integer.getInteger("tracy.broadcastPort", BROADCAST_PORT));
            broadcastMsg = buildBroadcast(local.getPort(), programName());
            broadcast = DatagramChannel.open(StandardProtocolFamily.INET);
            broadcast.setOption(StandardSocketOptions.SO_BROADCAST, true);
            broadcast.configureBlocking(false);
        } catch (IOException | RuntimeException e) {
            broadcast = null;
        }
    }

    /**
     * Builds {@code BroadcastMessage} (version 3) truncated to {@code 20 + strlen(programName) + 1} bytes.
     *
     * @param listenPort  TCP data port the GUI should connect to.
     * @param programName process name shown in the GUI's discovery list.
     * @return buffer positioned at 0 with limit = message length.
     */
    static ByteBuffer buildBroadcast(int listenPort, String programName) {
        final byte[] name = programName.getBytes(StandardCharsets.UTF_8);
        final int n = Math.min(name.length, PROGRAM_NAME_SIZE - 1);
        final ByteBuffer b = ByteBuffer.allocate(BC_PROGRAM_NAME + n + 1).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort(BC_VERSION, BROADCAST_VERSION);
        b.putShort(BC_LISTEN_PORT, (short) listenPort);
        b.putInt(BC_PROTOCOL, PROTOCOL_VERSION);
        b.putLong(BC_PID, ProcessHandle.current().pid());
        b.put(BC_PROGRAM_NAME, name, 0, n); // trailing NUL comes from zero-initialised buffer
        return b;
    }

    /**
     * Sends one broadcast datagram.
     *
     * @param activeTime seconds since client start, or -1 when a session starts / the client exits.
     */
    private void sendBroadcast(int activeTime) {
        if (broadcast == null) return;
        broadcastMsg.putInt(BC_ACTIVE_TIME, activeTime);
        broadcastMsg.clear();
        try {
            broadcast.send(broadcastMsg, broadcastTarget);
        } catch (IOException | RuntimeException e) {
            // No route / broadcast forbidden on this network: discovery is best-effort, keep the TCP server running.
        }
    }

    // =============================================================================================
    // Welcome
    // =============================================================================================

    /**
     * Builds {@code HandshakeWelcome} (1 byte) + {@code WelcomeMessage} (1170 bytes) + {@code OnDemandPayloadMessage} (16 bytes).
     *
     * <p>Because timestamps come directly from {@link System#nanoTime()} in nanoseconds, {@code timerMul = 1.0};
     * the server computes event time as:
     * <pre>
     *   t_ns = (tick - initBegin) * timerMul
     * </pre>
     *
     * @param currentTime connect timestamp in ns ({@code OnDemandPayloadMessage.currentTime}).
     * @param frames      frame count prior to connecting.
     * @return buffer ready to send.
     */
    static ByteBuffer buildWelcome(long currentTime, long frames) {
        final ByteBuffer b = ByteBuffer.allocate(1 + WELCOME_MESSAGE_SIZE + ON_DEMAND_PAYLOAD_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        b.put(0, HANDSHAKE_WELCOME);
        final int w = 1;
        b.putDouble(w + WM_TIMER_MUL, 1.0);
        b.putLong(w + WM_INIT_BEGIN, Tracy.initBegin);
        b.putLong(w + WM_INIT_END, Tracy.initEnd);
        b.putLong(w + WM_RESOLUTION, Tracy.timerResolution);
        b.putLong(w + WM_EPOCH, Tracy.epochSeconds);
        b.putLong(w + WM_EXECTIME, processStartSeconds());
        b.putLong(w + WM_PID, ProcessHandle.current().pid());
        b.putLong(w + WM_SAMPLING_PERIOD, 0L);
        b.put(w + WM_FLAGS, WELCOME_FLAG_ON_DEMAND);
        b.put(w + WM_CPU_ARCH, cpuArch());
        // cpuManufacturer[12] and cpuId remain zero (CPUID is unavailable without native code).
        b.putInt(w + WM_CPU_ID, 0);
        putCString(b, w + WM_PROGRAM_NAME, PROGRAM_NAME_SIZE, programName());
        putCString(b, w + WM_HOST_INFO, HOST_INFO_SIZE, hostInfo());
        final int d = w + WELCOME_MESSAGE_SIZE;
        b.putLong(d, frames);
        b.putLong(d + 8, currentTime);
        b.clear();
        return b;
    }

    /**
     * Writes a null-terminated {@code char[size]} string, truncated to at most {@code size - 1} UTF-8 bytes.
     */
    private static void putCString(ByteBuffer b, int off, int size, String s) {
        final byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        final int n = Math.min(bytes.length, size - 1);
        b.put(off, bytes, 0, n);
    }

    private static long totalFrames() {
        synchronized (Tracy.class) { // consistent with removeDeadThreads moving counts into deadFrames
            long sum = Tracy.deadFrames;
            final Tracy.ThreadBuf[] ts = Tracy.threads;
            final int n = Tracy.threadCount;
            for (int i = 0; i < n; i++) sum += ts[i].frames;
            return sum;
        }
    }

    private static long processStartSeconds() {
        return ProcessHandle.current().info().startInstant().map(i -> i.getEpochSecond()).orElse(Tracy.epochSeconds);
    }

    private static byte cpuArch() {
        final String a = System.getProperty("os.arch", "").toLowerCase();
        if (a.equals("amd64") || a.equals("x86_64")) return CPU_ARCH_X64;
        if (a.equals("aarch64") || a.equals("arm64")) return CPU_ARCH_ARM64;
        if (a.equals("x86") || a.equals("i386") || a.equals("i686")) return CPU_ARCH_X86;
        if (a.startsWith("arm")) return CPU_ARCH_ARM32;
        return CPU_ARCH_UNKNOWN;
    }

    private static String programName() {
        final String cmd = System.getProperty("sun.java.command", "").trim();
        String first = cmd.isEmpty() ? "java" : cmd.split("\\s+")[0];
        final int slash = Math.max(first.lastIndexOf('/'), first.lastIndexOf('\\'));
        if (slash >= 0) first = first.substring(slash + 1);
        return first;
    }

    private static String hostInfo() {
        final Runtime rt = Runtime.getRuntime();
        return "OS: " + System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " (" + System.getProperty("os.arch") + ")\n"
                + "Java: " + System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")\n"
                + "VM: " + System.getProperty("java.vm.name") + "\n"
                + "CPU cores: " + rt.availableProcessors() + "\n"
                + "Max heap: " + (rt.maxMemory() >> 20) + " MB\n"
                + "Client: TracyJava (pure Java, protocol " + PROTOCOL_VERSION + ")\n";
    }

    // =============================================================================================
    // Thread ring draining & QueueItem encoding
    // =============================================================================================

    /**
     * Drains all thread rings. Records belonging to the current connection are encoded into the send
     * buffer; records from older connections (or all records when {@code accepting == false}) are dropped.
     *
     * @return {@code true} if at least one record was consumed.
     * @throws IOException if flushing an intermediate frame fails.
     */
    private boolean drainThreads() throws IOException {
        boolean any = false;
        final Tracy.ThreadBuf[] ts = Tracy.threads;
        final int n = Tracy.threadCount;
        for (int i = 0; i < n; i++) {
            final Tracy.ThreadBuf tb = ts[i];
            final long head = (long) Tracy.HEAD.getAcquire(tb);
            long tail = tb.tail;
            if (head == tail) continue;
            any = true;
            if (tb.sentConn != curConn) {
                tb.sentConn = curConn;
                tb.sentDepth = 0;
                if (tb.gpuDepth != null) java.util.Arrays.fill(tb.gpuDepth, 0);
            }
            final long[] ring = tb.ring;
            final int m = ring.length - 1;
            final int[] recLen = Tracy.REC_LEN;
            while (tail != head) {
                final long hdr = ring[(int) tail & m];
                final int type = (int) hdr & 0xFF;
                final int id = (int) (hdr >>> 8) & Tracy.MAX_ID;
                final int base = recLen[type];
                final int len = base >= 0 ? base : -base + ((id + 7) >>> 3);
                if (accepting && (int) (hdr >>> 32) == curConn) encode(tb, type, id, ring, tail);
                tail += len;
            }
            Tracy.TAIL.setRelease(tb, tail);
        }
        // Deferred GPU records from previous pass: every prior GpuZoneBegin/End has now been drained.
        emitDeferred(deferPrev, deferPrevLen);
        final long[] swap = deferPrev;
        deferPrev = deferCur;
        deferPrevLen = deferCurLen;
        deferCur = swap;
        deferCurLen = 0;
        emitFrames(framePrev, framePrevLen);
        final long[] fswap = framePrev;
        framePrev = frameCur;
        framePrevLen = frameCurLen;
        frameCur = fswap;
        frameCurLen = 0;
        return any;
    }

    // =============================================================================================
    // GPU
    // =============================================================================================

    /**
     * Announces GPU contexts {@code [gpuContextsSent, upTo]} to the GUI ({@code GpuNewContext} + name).
     * Called prior to referencing a context and on each new connection.
     *
     * @param upTo highest context ID to announce.
     * @throws IOException on send failure.
     */
    private void sendGpuContexts(int upTo) throws IOException {
        while (gpuContextsSent <= upTo) {
            final int c = gpuContextsSent++;
            final long anchorCpu, anchorGpu;
            synchronized (Tracy.class) { // anchor pair is updated atomically in Tracy.gpuTimeSync
                anchorCpu = Tracy.GPU_ANCHOR_CPU[c];
                anchorGpu = Tracy.GPU_ANCHOR_GPU[c];
            }
            need(SZ_GPU_NEW_CONTEXT);
            out.put(pos, QT_GPU_NEW_CONTEXT);
            out.putLong(pos + 1, anchorCpu);   // absolute: queue type >= Terminate
            out.putLong(pos + 9, anchorGpu);
            out.putInt(pos + 17, Tracy.GPU_THREAD[c]);
            out.putFloat(pos + 21, Tracy.GPU_PERIOD[c]);
            out.put(pos + 25, (byte) c);
            out.put(pos + 26, (byte) 0);       // GpuContextNone: no drift calibration flags
            out.put(pos + 27, Tracy.GPU_TYPE[c]);
            pos += SZ_GPU_NEW_CONTEXT;
            final int nameId = Tracy.GPU_NAME[c];
            if (nameId != 0) {
                sendSingleString(stringBytes(nameId));
                need(SZ_GPU_CONTEXT_NAME);
                out.put(pos, QT_GPU_CONTEXT_NAME);
                out.put(pos + 1, (byte) c);
                pos += SZ_GPU_CONTEXT_NAME;
            }
        }
    }

    /**
     * Sends a single attached string ({@code SendSingleString}): the server attaches it to the next
     * event expecting a string ({@code GpuContextName} here). Up to 255 bytes uses {@code SingleStringData8}
     * with {@code uint8 len}; longer strings use {@code SingleStringData} with {@code uint16 (len - 256)}.
     */
    private void sendSingleString(byte[] bytes) throws IOException {
        final int len = Math.min(bytes.length, 255 + 0x10000);
        if (len <= 255) {
            need(2 + len);
            out.put(pos, QT_SINGLE_STRING_DATA8);
            out.put(pos + 1, (byte) len);
            System.arraycopy(bytes, 0, buf, pos + 2, len);
            pos += 2 + len;
        } else {
            need(3 + len);
            out.put(pos, QT_SINGLE_STRING_DATA);
            out.putShort(pos + 1, (short) (len - 256));
            System.arraycopy(bytes, 0, buf, pos + 3, len);
            pos += 3 + len;
        }
    }

    // =============================================================================================
    // Messages, zone extras, frames
    // =============================================================================================

    /**
     * Sends a SingleStringData(8) whose bytes are packed little-endian in ring longs, reserving room for the
     * item that follows so both land in the same frame.
     *
     * @param ring     thread ring.
     * @param at       absolute index of the first data long.
     * @param len      text length in bytes (&le; 65535).
     * @param itemSize size of the queue item written right after the string.
     * @throws IOException on send failure.
     */
    private void singleStringFromRing(long[] ring, long at, int len, int itemSize) throws IOException {
        final int hdr = len <= 255 ? 2 : 3;
        need(hdr + len + itemSize);
        if (len <= 255) {
            out.put(pos, QT_SINGLE_STRING_DATA8);
            out.put(pos + 1, (byte) len);
        } else {
            out.put(pos, QT_SINGLE_STRING_DATA);
            out.putShort(pos + 1, (short) (len - 256));
        }
        int p = pos + hdr;
        final int m = ring.length - 1;
        final int full = len >>> 3;
        for (int k = 0; k < full; k++, p += 8) out.putLong(p, ring[(int) (at + k) & m]);
        long v = ring[(int) (at + full) & m];
        for (int k = len & 7; k > 0; k--, v >>>= 8) buf[p++] = (byte) v;
        pos = p;
    }

    /**
     * Writes a color as the wire byte order {@code b, g, r}.
     *
     * @param off absolute offset in {@link #buf}.
     * @param rgb color {@code 0xRRGGBB}.
     */
    private void putBgr(int off, int rgb) {
        buf[off] = (byte) rgb;
        buf[off + 1] = (byte) (rgb >>> 8);
        buf[off + 2] = (byte) (rgb >>> 16);
    }

    /**
     * Sends application info lines not yet sent on this connection ({@code MessageAppInfo} + SingleStringData).
     *
     * @throws IOException on send failure.
     */
    private void sendAppInfo() throws IOException {
        final int[] ids = Tracy.appInfo;
        final int n = Math.min(Tracy.appInfoCount, ids.length);
        while (appInfoSent < n) {
            final byte[] text = stringBytes(ids[appInfoSent++]);
            sendSingleString(text.length > 0xFFFF ? java.util.Arrays.copyOf(text, 0xFFFF) : text);
            need(SZ_MESSAGE_APP_INFO);
            out.put(pos, QT_MESSAGE_APP_INFO);
            out.putLong(pos + 1, System.nanoTime()); // absolute time
            pos += SZ_MESSAGE_APP_INFO;
        }
    }

    /**
     * Queues a FrameMarkMsgStart/End record for emission at the end of the next pass.
     *
     * @param key  {@code type | (frameId << 8)}.
     * @param time event time, ns.
     */
    private void deferFrame(long key, long time) {
        if (frameCurLen + 2 > frameCur.length) frameCur = java.util.Arrays.copyOf(frameCur, frameCur.length * 2);
        frameCur[frameCurLen] = key;
        frameCur[frameCurLen + 1] = time;
        frameCurLen += 2;
    }

    /**
     * Sorts a batch of frame records by time (insertion sort: batches are tiny and almost sorted) and emits them,
     * dropping a Start for an already open frame set and an End without an open one.
     *
     * @param f   pairs {@code [key, time]}.
     * @param len valid long count.
     * @throws IOException on send failure.
     */
    private void emitFrames(long[] f, int len) throws IOException {
        for (int i = 2; i < len; i += 2) {
            final long k = f[i], t = f[i + 1];
            int j = i - 2;
            while (j >= 0 && f[j + 1] > t) {
                f[j + 2] = f[j];
                f[j + 3] = f[j + 1];
                j -= 2;
            }
            f[j + 2] = k;
            f[j + 3] = t;
        }
        for (int i = 0; i < len; i += 2) {
            final int type = (int) f[i] & 0xFF;
            final int id = (int) (f[i] >>> 8);
            final int word = id >>> 6;
            if (word >= frameOpen.length) frameOpen = java.util.Arrays.copyOf(frameOpen, Math.max(word + 1, frameOpen.length * 2));
            final long bit = 1L << id;
            final boolean open = (frameOpen[word] & bit) != 0;
            if (type == Tracy.EV_FRAME_START) {
                if (open) continue;
                frameOpen[word] |= bit;
            } else {
                if (!open) continue;
                frameOpen[word] &= ~bit;
            }
            need(SZ_FRAME_MARK);
            out.put(pos, type == Tracy.EV_FRAME_START ? QT_FRAME_MARK_MSG_START : QT_FRAME_MARK_MSG_END);
            out.putLong(pos + 1, f[i + 1]); // absolute: FrameMarkMsg* >= Terminate
            out.putLong(pos + 9, id);
            pos += SZ_FRAME_MARK;
        }
    }

    /**
     * Ensures the GPU context is registered and announced to the GUI if needed.
     *
     * @param ctx context ID.
     * @return {@code false} if the context is unregistered (record should be dropped).
     * @throws IOException on send failure.
     */
    private boolean gpuContextReady(int ctx) throws IOException {
        if (ctx >= Tracy.gpuContextCount) return false;
        if (ctx >= gpuContextsSent) sendGpuContexts(ctx);
        return true;
    }

    private void setGpuPending(int ctx, int q) {
        long[] bits = gpuPending[ctx];
        if (bits == null) gpuPending[ctx] = bits = new long[1024];
        bits[q >>> 6] |= 1L << q;
    }

    /**
     * Clears and returns whether {@code queryId} was indeed waiting for a {@code GpuTime}.
     */
    private boolean takeGpuPending(int ctx, int q) {
        final long[] bits = gpuPending[ctx];
        if (bits == null) return false;
        final long mask = 1L << q;
        final long word = bits[q >>> 6];
        if ((word & mask) == 0) return false;
        bits[q >>> 6] = word & ~mask;
        return true;
    }

    /**
     * Defers a GpuTime/GpuTimeSync record until the end of the next drain pass.
     */
    private void defer(long hdr, long v1, long v2) {
        if (deferCurLen + DEFER_STRIDE > deferCur.length)
            deferCur = java.util.Arrays.copyOf(deferCur, deferCur.length * 2);
        deferCur[deferCurLen] = hdr;
        deferCur[deferCurLen + 1] = v1;
        deferCur[deferCurLen + 2] = v2;
        deferCurLen += DEFER_STRIDE;
    }

    /**
     * Flushes all deferred GPU records (called on session shutdown).
     */
    private void flushGpuDeferred() throws IOException {
        emitDeferred(deferPrev, deferPrevLen);
        emitDeferred(deferCur, deferCurLen);
        deferPrevLen = deferCurLen = 0;
    }

    /**
     * Emits deferred GPU records.
     *
     * <pre>
     *   GpuTime.gpuTime = g - refGpu;  refGpu = g     (server: RefTime(m_refTimeGpu, delta))
     * </pre>
     */
    private void emitDeferred(long[] d, int len) throws IOException {
        for (int i = 0; i < len; i += DEFER_STRIDE) {
            final long hdr = d[i];
            final int type = (int) hdr & 0xFF;
            final int id = (int) (hdr >>> 8) & Tracy.MAX_ID;
            if (type == Tracy.EV_GPU_TIME) {
                final int ctx = id >>> 16, q = id & 0xFFFF;
                if (!takeGpuPending(ctx, q)) continue; // zone was not sent on this connection
                final long g = d[i + 1];
                final long dt = g - refGpu;
                refGpu = g;
                need(SZ_GPU_TIME);
                out.put(pos, QT_GPU_TIME);
                out.putLong(pos + 1, dt);
                out.putShort(pos + 9, (short) q);
                out.put(pos + 11, (byte) ctx);
                pos += SZ_GPU_TIME;
            } else { // EV_GPU_TIME_SYNC: id = ctx
                if (!gpuContextReady(id)) continue;
                need(SZ_GPU_TIME_SYNC);
                out.put(pos, QT_GPU_TIME_SYNC);
                out.putLong(pos + 1, d[i + 1]); // gpuTime
                out.putLong(pos + 9, d[i + 2]); // cpuTime, absolute
                out.put(pos + 17, (byte) id);
                pos += SZ_GPU_TIME_SYNC;
            }
        }
    }

    /**
     * Encodes GpuZoneBegin/GpuZoneEnd.
     *
     * <pre>
     *   cpuTime = t - refThread;  refThread = t      (always 64-bit, no 16/32-bit compact forms)
     *   thread  = 0 for thread-bound contexts, else threadId
     * </pre>
     */
    private void writeGpuZone(Tracy.ThreadBuf tb, boolean begin, int ctx, int q, int locId, long t) throws IOException {
        if (!gpuContextReady(ctx)) return;
        int[] depth = tb.gpuDepth;
        if (depth == null) tb.gpuDepth = depth = new int[256];
        if (begin) {
            depth[ctx]++;
        } else {
            // No matching sent GpuZoneBegin (opened before connect) — server would crash on empty stack.
            if (depth[ctx] == 0) return;
            depth[ctx]--;
        }
        threadContext(tb.threadId);
        final long dt = t - refTime;
        refTime = t;
        final int thread = Tracy.GPU_THREAD[ctx] != 0 ? 0 : tb.threadId;
        final int size = begin ? SZ_GPU_ZONE_BEGIN : SZ_GPU_ZONE_END;
        need(size);
        out.put(pos, begin ? QT_GPU_ZONE_BEGIN : QT_GPU_ZONE_END);
        out.putLong(pos + 1, dt);
        out.putInt(pos + 9, thread);
        out.putShort(pos + 13, (short) q);
        out.put(pos + 15, (byte) ctx);
        if (begin) out.putLong(pos + 16, locId);
        pos += size;
        setGpuPending(ctx, q);
    }

    /**
     * Translates one internal ring record into a wire {@code QueueItem} (port of {@code Profiler::Dequeue}).
     *
     * @param tb   owning thread's buffer.
     * @param type internal record type.
     * @param id   header id field (location, plot, string ID or text byte length).
     * @param ring ring array.
     * @param at   absolute ring index of the record header.
     * @throws IOException if flushing an intermediate frame fails.
     */
    private void encode(Tracy.ThreadBuf tb, int type, int id, long[] ring, long at) throws IOException {
        final int m = ring.length - 1;
        final long t = ring[(int) (at + 1) & m];
        final int valueIdx = (int) (at + 2) & m;
        switch (type) {
            case Tracy.EV_ZONE_BEGIN -> {
                tb.sentDepth++;
                threadContext(tb.threadId);
                writeZoneBegin(t, id);
            }
            case Tracy.EV_ZONE_END -> {
                // No matching ZoneBegin was sent on this connection (zone opened before GUI connected) — skip,
                // otherwise the server reports Failure::ZoneStack.
                if (tb.sentDepth == 0) return;
                tb.sentDepth--;
                threadContext(tb.threadId);
                writeZoneEnd(t);
            }
            case Tracy.EV_FRAME -> {
                // FrameMarkMsg >= QueueType::Terminate: absolute timestamp, no ThreadContext needed.
                need(SZ_FRAME_MARK);
                out.put(pos, QT_FRAME_MARK_MSG);
                out.putLong(pos + 1, t);
                out.putLong(pos + 9, id); // frame name pointer; 0 = main frame
                pos += SZ_FRAME_MARK;
            }
            case Tracy.EV_FRAME_START, Tracy.EV_FRAME_END -> deferFrame(type | ((long) id << 8), t);
            case Tracy.EV_ZONE_TEXT, Tracy.EV_ZONE_NAME -> {
                // Applies to the top of the server-side zone stack: without a zone open on the wire the server
                // reports ZoneTextFailure / ZoneNameFailure.
                if (tb.sentDepth == 0) return;
                threadContext(tb.threadId);
                singleStringFromRing(ring, at + 1, id, SZ_ZONE_TEXT);
                out.put(pos++, type == Tracy.EV_ZONE_TEXT ? QT_ZONE_TEXT : QT_ZONE_NAME);
            }
            case Tracy.EV_ZONE_COLOR -> {
                if (tb.sentDepth == 0) return;
                threadContext(tb.threadId);
                need(SZ_ZONE_COLOR);
                out.put(pos, QT_ZONE_COLOR);
                out.put(pos + 1, (byte) id);          // b
                out.put(pos + 2, (byte) (id >>> 8));  // g
                out.put(pos + 3, (byte) (id >>> 16)); // r
                pos += SZ_ZONE_COLOR;
            }
            case Tracy.EV_ZONE_VALUE -> {
                if (tb.sentDepth == 0) return;
                threadContext(tb.threadId);
                need(SZ_ZONE_VALUE);
                out.put(pos, QT_ZONE_VALUE);
                out.putLong(pos + 1, t); // [1] holds the value
                pos += SZ_ZONE_VALUE;
            }
            case Tracy.EV_MESSAGE -> {
                // Message time is absolute (no RefTime on the server); ThreadContext selects the message thread.
                threadContext(tb.threadId);
                final long meta = ring[valueIdx];
                final boolean colored = (meta & (1L << 32)) != 0;
                final int size = colored ? SZ_MESSAGE_COLOR : SZ_MESSAGE;
                singleStringFromRing(ring, at + 3, id, size);
                out.put(pos, colored ? QT_MESSAGE_COLOR : QT_MESSAGE);
                out.putLong(pos + 1, t);
                if (colored) putBgr(pos + 9, (int) (meta >>> 8));
                out.put(pos + size - 1, (byte) meta); // metadata
                pos += size;
            }
            case Tracy.EV_MESSAGE_LITERAL -> {
                threadContext(tb.threadId);
                final long meta = ring[valueIdx];
                final long tagged = ((long) id << 8) | (meta & 0xFF); // TaggedUserlandAddress(ptr, metadata)
                if ((meta & (1L << 32)) != 0) {
                    need(SZ_MESSAGE_LITERAL_COLOR);
                    out.put(pos, QT_MESSAGE_LITERAL_COLOR);
                    out.putLong(pos + 1, t);
                    putBgr(pos + 9, (int) (meta >>> 8));
                    out.putLong(pos + 12, tagged);
                    pos += SZ_MESSAGE_LITERAL_COLOR;
                } else {
                    need(SZ_MESSAGE_LITERAL);
                    out.put(pos, QT_MESSAGE_LITERAL);
                    out.putLong(pos + 1, t);
                    out.putLong(pos + 9, tagged);
                    pos += SZ_MESSAGE_LITERAL;
                }
            }
            case Tracy.EV_PLOT_INT, Tracy.EV_PLOT_DOUBLE, Tracy.EV_PLOT_FLOAT -> {
                threadContext(tb.threadId);
                final long dt = t - refTime;
                refTime = t;
                final long bits = ring[valueIdx];
                final int size = type == Tracy.EV_PLOT_FLOAT ? SZ_PLOT_DATA_FLOAT : SZ_PLOT_DATA_64;
                need(size);
                out.put(pos, type == Tracy.EV_PLOT_INT ? QT_PLOT_DATA_INT
                        : type == Tracy.EV_PLOT_DOUBLE ? QT_PLOT_DATA_DOUBLE : QT_PLOT_DATA_FLOAT);
                out.putLong(pos + 1, id);
                out.putLong(pos + 9, dt);
                if (type == Tracy.EV_PLOT_FLOAT) out.putInt(pos + 17, (int) bits);
                else out.putLong(pos + 17, bits);
                pos += size;
            }
            case Tracy.EV_GPU_ZONE_BEGIN -> {
                final long v = ring[valueIdx];
                writeGpuZone(tb, true, (int) (v >>> 16) & 0xFF, (int) v & 0xFFFF, id, t);
            }
            case Tracy.EV_GPU_ZONE_END -> writeGpuZone(tb, false, id >>> 16, id & 0xFFFF, 0, t);
            case Tracy.EV_GPU_TIME -> defer(Tracy.header(type, id, 0), t, 0L);
            case Tracy.EV_GPU_TIME_SYNC -> defer(Tracy.header(type, id, 0), t, ring[valueIdx]);
            default -> {
                // Unknown record type (should never happen) — ignore.
            }
        }
    }

    /**
     * Emits {@code ThreadContext} when events switch threads, resetting the delta timestamp base
     * (the server also resets {@code m_refTimeThread} in {@code ProcessThreadContext}).
     *
     * @param threadId thread ID.
     * @throws IOException on send failure.
     */
    private void threadContext(int threadId) throws IOException {
        if (threadCtx == threadId) return;
        need(SZ_THREAD_CONTEXT);
        out.put(pos, QT_THREAD_CONTEXT);
        out.putInt(pos + 1, threadId);
        pos += SZ_THREAD_CONTEXT;
        threadCtx = threadId;
        refTime = 0;
    }

    /**
     * Encodes {@code ZoneBegin} with variable-length time delta (matching {@code Profiler::Dequeue}).
     *
     * <pre>
     *   dt = t - ref;  ref = t
     *   0 &le; dt &lt; 2^16              -&gt; ZoneBegin16, time = dt
     *   2^16 &le; dt &lt; 2^16 + 2^32    -&gt; ZoneBegin32, time = dt - 2^16
     *   dt &ge; 2^16 + 2^32           -&gt; ZoneBegin,   time = dt - (2^16 + 2^32)
     *   dt &lt; 0                      -&gt; ZoneBegin,   time = dt (unbiased)
     * </pre>
     * The server decodes the inverse in {@code ProcessZoneBegin16/32/64}.
     *
     * @param t      zone start time, ns ({@link System#nanoTime()}).
     * @param srcloc location ID — wire {@code SourceLocationData*} "pointer".
     * @throws IOException on send failure.
     */
    private void writeZoneBegin(long t, int srcloc) throws IOException {
        long dt = t - refTime;
        refTime = t;
        final long loc = srcloc & 0xFFFFFFFFL;
        if (dt >= 0 && dt < PROTOCOL_OFFSET_16) {
            need(SZ_ZONE_BEGIN16);
            out.put(pos, QT_ZONE_BEGIN16);
            out.putShort(pos + 1, (short) dt);
            out.putLong(pos + 3, loc);
            pos += SZ_ZONE_BEGIN16;
        } else if (dt >= 0 && dt < PROTOCOL_OFFSET_32) {
            need(SZ_ZONE_BEGIN32);
            out.put(pos, QT_ZONE_BEGIN32);
            out.putInt(pos + 1, (int) (dt - PROTOCOL_OFFSET_16));
            out.putLong(pos + 5, loc);
            pos += SZ_ZONE_BEGIN32;
        } else {
            if (dt >= 0) dt -= PROTOCOL_OFFSET_32;
            need(SZ_ZONE_BEGIN);
            out.put(pos, QT_ZONE_BEGIN);
            out.putLong(pos + 1, dt);
            out.putLong(pos + 9, loc);
            pos += SZ_ZONE_BEGIN;
        }
    }

    /**
     * Encodes {@code ZoneEnd} with variable-length time delta (same bias rules as {@link #writeZoneBegin}).
     *
     * @param t zone end time, ns.
     * @throws IOException on send failure.
     */
    private void writeZoneEnd(long t) throws IOException {
        long dt = t - refTime;
        refTime = t;
        if (dt >= 0 && dt < PROTOCOL_OFFSET_16) {
            need(SZ_ZONE_END16);
            out.put(pos, QT_ZONE_END16);
            out.putShort(pos + 1, (short) dt);
            pos += SZ_ZONE_END16;
        } else if (dt >= 0 && dt < PROTOCOL_OFFSET_32) {
            need(SZ_ZONE_END32);
            out.put(pos, QT_ZONE_END32);
            out.putInt(pos + 1, (int) (dt - PROTOCOL_OFFSET_16));
            pos += SZ_ZONE_END32;
        } else {
            if (dt >= 0) dt -= PROTOCOL_OFFSET_32;
            need(SZ_ZONE_END);
            out.put(pos, QT_ZONE_END);
            out.putLong(pos + 1, dt);
            pos += SZ_ZONE_END;
        }
    }

    /**
     * Emits {@code PlotConfig} (Number format, smooth, filled, default color) for any plots
     * registered since the previous pass.
     *
     * @throws IOException on send failure.
     */
    private void sendPlotConfigs() throws IOException {
        final int n = Tracy.plotCount;
        if (plotsConfigured == n) return;
        final int[] p = Tracy.plots;
        for (int i = plotsConfigured; i < n; i++) {
            need(SZ_PLOT_CONFIG);
            out.put(pos, QT_PLOT_CONFIG);
            out.putLong(pos + 1, p[i] & 0xFFFFFFFFL);
            out.put(pos + 9, (byte) 0);   // PlotFormatType::Number
            out.put(pos + 10, (byte) 0);  // step
            out.put(pos + 11, (byte) 1);  // fill
            out.putInt(pos + 12, 0);      // color: 0 = default
            pos += SZ_PLOT_CONFIG;
        }
        plotsConfigured = n;
    }

    // =============================================================================================
    // GUI queries (HandleServerQuery)
    // =============================================================================================

    /**
     * Reads available {@code ServerQueryPacket}s and replies to each. Every query must receive
     * exactly one response to replenish {@code m_serverQuerySpaceLeft} on the server, otherwise
     * the GUI stops sending queries.
     *
     * @return {@link #Q_OK}, {@link #Q_TERMINATE}, or {@link #Q_DISCONNECT}.
     * @throws IOException on disconnect.
     */
    private int processQueries() throws IOException {
        if (channel.read(queries) < 0) throw new EOFException();
        queries.flip();
        int status = Q_OK;
        while (status == Q_OK && queries.remaining() >= SERVER_QUERY_PACKET_SIZE) {
            final int type = queries.get() & 0xFF;
            final long ptr = queries.getLong();
            queries.getInt(); // extra: only used by SymbolCode and DataTransferPart
            status = handleQuery(type, ptr);
        }
        queries.compact();
        return status;
    }

    private int handleQuery(int type, long ptr) throws IOException {
        switch (type) {
            case SQ_TERMINATE:
                return Q_TERMINATE;
            case SQ_DISCONNECT:
                return Q_DISCONNECT;
            case SQ_STRING:
                sendString(QT_STRING_DATA, ptr, stringBytes(ptr));
                break;
            case SQ_THREAD_STRING:
                sendString(QT_THREAD_NAME, ptr, threadName(ptr));
                break;
            case SQ_SOURCE_LOCATION:
                sendSourceLocation(ptr);
                break;
            case SQ_PLOT_NAME:
                sendString(QT_PLOT_NAME, ptr, stringBytes(ptr));
                break;
            case SQ_FRAME_NAME:
                sendString(QT_FRAME_NAME, ptr, ptr == 0 ? "Frame".getBytes(StandardCharsets.UTF_8) : stringBytes(ptr));
                break;
            case SQ_FIBER_NAME:
                sendString(QT_FIBER_NAME, ptr, stringBytes(ptr));
                break;
            case SQ_SOURCE_CODE:
                need(SZ_ACK_SOURCE_CODE_NOT_AVAILABLE);
                out.put(pos, QT_ACK_SOURCE_CODE_NOT_AVAILABLE);
                out.putInt(pos + 1, (int) ptr);
                pos += SZ_ACK_SOURCE_CODE_NOT_AVAILABLE;
                break;
            case SQ_SYMBOL_CODE:
                need(1);
                out.put(pos++, QT_ACK_SYMBOL_CODE_NOT_AVAILABLE);
                break;
            case SQ_DATA_TRANSFER:
            case SQ_DATA_TRANSFER_PART:
            case SQ_PARAMETER:
            default:
                // DataTransfer(Part) supplies a filename for a subsequent SourceCode query; unused here, but ack is mandatory.
                need(1);
                out.put(pos++, QT_ACK_SERVER_QUERY_NOOP);
                break;
        }
        return Q_OK;
    }

    private static byte[] stringBytes(long ptr) {
        final byte[][] s = Tracy.strings;
        if (ptr > 0 && ptr < Tracy.stringCount && ptr < s.length && s[(int) ptr] != null) return s[(int) ptr];
        return Tracy.strings[Tracy.UNKNOWN_STRING];
    }

    private static byte[] threadName(long ptr) {
        final String name = Tracy.THREAD_NAMES.get((int) ptr);
        return (name != null ? name : "Thread " + ptr).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Sends a string ({@code SendString}): {@code QueueStringTransfer} + {@code uint16 len} + payload bytes.
     */
    private void sendString(byte type, long ptr, byte[] bytes) throws IOException {
        final int len = Math.min(bytes.length, 0xFFFF);
        need(SZ_STRING_TRANSFER + 2 + len);
        out.put(pos, type);
        out.putLong(pos + 1, ptr);
        out.putShort(pos + 9, (short) len);
        System.arraycopy(bytes, 0, buf, pos + 11, len);
        pos += SZ_STRING_TRANSFER + 2 + len;
    }

    /**
     * Answers {@code ServerQuerySourceLocation} ({@code SendSourceLocation}). Afterwards the GUI
     * will request the name/function/file strings via {@code ServerQueryString}.
     */
    private void sendSourceLocation(long ptr) throws IOException {
        final int[] locs = Tracy.locations;
        int name = 0, function = Tracy.UNKNOWN_STRING, file = Tracy.UNKNOWN_STRING, line = 0, color = 0;
        if (ptr > 0 && ptr < Tracy.locationCount && (ptr + 1) * Tracy.LOC_STRIDE <= locs.length) {
            final int o = (int) ptr * Tracy.LOC_STRIDE;
            name = locs[o];
            function = locs[o + 1];
            file = locs[o + 2];
            line = locs[o + 3];
            color = locs[o + 4];
        }
        need(SZ_SOURCE_LOCATION);
        out.put(pos, QT_SOURCE_LOCATION);
        out.putLong(pos + 1, name & 0xFFFFFFFFL);
        out.putLong(pos + 9, function & 0xFFFFFFFFL);
        out.putLong(pos + 17, file & 0xFFFFFFFFL);
        out.putInt(pos + 25, line);
        out.put(pos + 29, (byte) color);          // b
        out.put(pos + 30, (byte) (color >>> 8));  // g
        out.put(pos + 31, (byte) (color >>> 16)); // r
        pos += SZ_SOURCE_LOCATION;
    }

    // =============================================================================================
    // Send buffer, LZ4, socket
    // =============================================================================================

    /**
     * Ensures space for {@code len} bytes in the current frame ({@code NeedDataSize}): if adding
     * {@code len} would exceed {@link TracyProtocol#TARGET_FRAME_SIZE}, commits the current frame first.
     */
    private void need(int len) throws IOException {
        if (pos - start + len > TARGET_FRAME_SIZE) commit();
    }

    /**
     * Compresses and transmits the accumulated frame ({@code CommitData} + {@code SendData}):
     * {@code [uint32 lz4size LE][lz4 block]}.
     */
    private void commit() throws IOException {
        final int len = pos - start;
        if (len == 0) return;
        final int csize = TracyLz4.compressContinue(buf, start, len, lz4Table, lz4Out, 4);
        lz4OutBuf.putInt(0, csize);
        lz4OutBuf.limit(4 + csize).position(0);
        writeFully(lz4OutBuf);
        start = pos;
        if (pos > BUFFER_SIZE - TARGET_FRAME_SIZE) slideWindow();
    }

    /**
     * Shifts the trailing {@link #WINDOW} bytes of history to the beginning of the buffer and rebases
     * hash table indices (equivalent to {@code LZ4_saveDict}). The decoder's stream remains identical;
     * only the local buffer addresses change.
     */
    private void slideWindow() {
        final int delta = pos - WINDOW;
        System.arraycopy(buf, delta, buf, 0, WINDOW);
        TracyLz4.rebase(lz4Table, delta);
        start = pos = WINDOW;
    }

    /**
     * Writes the entire buffer to the non-blocking socket channel.
     */
    private void writeFully(ByteBuffer b) throws IOException {
        long stallStart = 0;
        while (b.hasRemaining()) {
            if (channel.write(b) == 0) {
                final long now = System.nanoTime();
                if (stallStart == 0) stallStart = now;
                else if (now - stallStart > WRITE_STALL_NS) throw new IOException("Tracy: socket write stalled");
                LockSupport.parkNanos(50_000L);
            } else {
                stallStart = 0;
            }
        }
    }
}
