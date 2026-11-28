package net.sixik.tracy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Minimal pure-Java client for the Tracy profiler (protocol v0.15.0, {@code ProtocolVersion = 83}).
 *
 * <p>Usage:
 * <pre>{@code
 * static final int LOC_UPDATE = Tracy.registerLocation("update", "Game.update", "Game.java", 42, 0x3080FF);
 *
 * Tracy.start(8086);
 * while (running) {
 *     Tracy.zoneBegin(LOC_UPDATE);
 *     update();
 *     Tracy.zoneEnd();
 *     Tracy.plot("entities", entityCount);
 *     Tracy.frameMark();
 * }
 * Tracy.shutdown();
 * }</pre>
 *
 * <p>Execution model (similar to {@code TRACY_ON_DEMAND}): events are recorded only while a GUI is
 * connected. Each thread writes records into its own lock-free SPSC {@code long[]} ring buffer; the
 * background daemon {@link TracyWorker} drains the rings, encodes records into {@code QueueItem}
 * wire messages, compresses them with streaming LZ4, and sends them over TCP.
 *
 * <p>The hot path ({@link #zoneBegin}, {@link #zoneEnd}, {@link #frameMark}, {@code plot}) performs
 * no heap allocations, acquires no locks, and avoids string operations (aside from identity lookup
 * for plot names, see {@link #plot(String, long)}). When no GUI is connected, {@code zoneBegin/zoneEnd/plot}
 * cost a single volatile read. If a ring fills up, the producer spins with backpressure instead of
 * dropping events.
 */
public final class Tracy {

    private Tracy() {
    }

    // =============================================================================================
    // Per-thread ring record layout (internal, not wire format)
    // =============================================================================================
    //
    // The ring is a long[] of RING_LONGS elements; each record occupies 2 or 3 consecutive longs
    // (wrapping around via bitmask):
    //   [0] header = type (bits 0..7) | id (bits 8..31) | connectionId (bits 32..63)
    //   [1] time   = System.nanoTime(), ns
    //   [2] value  = plot value (PLOT_* only): long, double raw bits, or float raw bits
    //
    // Packing the header into a single long instead of separate fields halves record footprint
    // (16 bytes per zone event instead of 32) and cuts store instructions on the hot path.

    /**
     * Ring capacity per thread in longs (power of two). Configurable via {@code -Dtracy.ringSlots=N}
     * — number of 16-byte zone slots; defaults to 32768 slots = 512 KiB per thread.
     */
    static final int RING_LONGS = 2 * Integer.highestOneBit(Math.max(1024, Integer.getInteger("tracy.ringSlots", 1 << 15)));

    /**
     * Length of a 2-long record (header + time).
     */
    static final int REC_SHORT = 2;
    /**
     * Length of a 3-long record (header + time + value).
     */
    static final int REC_PLOT = 3;

    /**
     * Maximum string/location ID: 24-bit id field in the record header.
     */
    static final int MAX_ID = 0xFFFFFF;

    /**
     * Internal record types.
     */
    static final int EV_ZONE_BEGIN = 1, EV_ZONE_END = 2, EV_FRAME = 3, EV_PLOT_INT = 4, EV_PLOT_FLOAT = 5, EV_PLOT_DOUBLE = 6;
    /**
     * GPU records. Layout:
     * <ul>
     *   <li>{@code GPU_ZONE_BEGIN}: header.id = locId; [1] = cpuTime; [2] = (context &lt;&lt; 16) | queryId;</li>
     *   <li>{@code GPU_ZONE_END}: header.id = (context &lt;&lt; 16) | queryId; [1] = cpuTime;</li>
     *   <li>{@code GPU_TIME}: header.id = (context &lt;&lt; 16) | queryId; [1] = gpuTime;</li>
     *   <li>{@code GPU_TIME_SYNC}: header.id = context; [1] = gpuTime; [2] = cpuTime.</li>
     * </ul>
     * The 24-bit id field packs an 8-bit context and 16-bit queryId, keeping most GPU records to 16 bytes.
     */
    static final int EV_GPU_ZONE_BEGIN = 7, EV_GPU_ZONE_END = 8, EV_GPU_TIME = 9, EV_GPU_TIME_SYNC = 10;

    /**
     * Record length in longs indexed by internal record type.
     */
    static final int[] REC_LEN = {
            REC_SHORT,              // 0 (unused)
            REC_SHORT, REC_SHORT,   // ZONE_BEGIN, ZONE_END
            REC_SHORT,              // FRAME
            REC_PLOT, REC_PLOT, REC_PLOT,
            REC_PLOT,               // GPU_ZONE_BEGIN
            REC_SHORT, REC_SHORT,   // GPU_ZONE_END, GPU_TIME
            REC_PLOT                // GPU_TIME_SYNC
    };

    /**
     * Packs a record header.
     *
     * <pre>
     *   header = (conn &lt;&lt; 32) | (id &lt;&lt; 8) | type
     * </pre>
     *
     * @param type record type (8 bits).
     * @param id   location or plot ID (24 bits).
     * @param conn connection ID (32 bits).
     * @return packed header.
     */
    static long header(int type, int id, int conn) {
        return ((long) conn << 32) | ((long) (id & MAX_ID) << 8) | type;
    }

    // =============================================================================================
    // Global state
    // =============================================================================================

    /**
     * Active GUI connection ID; {@code 0} when no GUI is connected and recording is disabled.
     * Written only by the worker thread; read on the hot path via a volatile load (plain load on x86).
     */
    static volatile int connection;

    /**
     * {@code true} between {@link #start(int)} and {@link #shutdown()}.
     */
    static volatile boolean running;

    /**
     * Background network thread, or {@code null} when stopped.
     */
    private static Thread workerThread;

    /**
     * {@link System#nanoTime()} when {@link #start(int)} was called — {@code WelcomeMessage.initBegin}.
     */
    static long initBegin;
    /**
     * {@link System#nanoTime()} when {@link #start(int)} finished — {@code WelcomeMessage.initEnd}.
     */
    static long initEnd;
    /**
     * Minimum observable {@link System#nanoTime()} delta in nanoseconds — {@code WelcomeMessage.resolution}.
     */
    static long timerResolution;
    /**
     * Startup Unix timestamp in seconds — {@code WelcomeMessage.epoch}.
     */
    static long epochSeconds;

    // ---- Strings: id (= wire "pointer") -> UTF-8 bytes. ID 0 is reserved for nullptr.

    /**
     * String table: {@code strings[id]} holds UTF-8 bytes for that ID; index 0 is unused.
     */
    static volatile byte[][] strings = new byte[64][];
    /**
     * Number of allocated string IDs, including reserved ID 0.
     */
    static volatile int stringCount = 1;
    /**
     * String deduplication map (cold path only, guarded by monitor).
     */
    private static final HashMap<String, Integer> STRING_IDS = new HashMap<>();

    // ---- Source locations: flat array, stride = 5 (nameId, functionId, fileId, line, color).

    /**
     * Number of {@code int} fields per location in {@link #locations}.
     */
    static final int LOC_STRIDE = 5;
    /**
     * Flat location table; location {@code id} occupies {@code [id*5, id*5+5)}; ID 0 is unused.
     */
    static volatile int[] locations = new int[64 * LOC_STRIDE];
    /**
     * Number of allocated location IDs, including reserved ID 0.
     */
    static volatile int locationCount = 1;

    // ---- Plots.

    /**
     * String IDs of registered plot names in registration order (used to send {@code PlotConfig}).
     */
    static volatile int[] plots = new int[16];
    /**
     * Number of registered plots.
     */
    static volatile int plotCount;
    /**
     * Identity cache mapping {@code String instance -> plot name ID}: open addressing, pairs
     * {@code [2i] = String, [2i+1] = Integer}. Copy-on-write, lock-free reads.
     */
    private static volatile Object[] plotCache = new Object[2 * 64];
    /**
     * Number of entries in {@link #plotCache}.
     */
    private static int plotCacheSize;
    /**
     * Cap on identity cache entries; additional names fall back to the synchronized map to guard against dynamic strings.
     */
    private static final int PLOT_CACHE_LIMIT = 4096;

    // ---- GPU contexts: flat arrays indexed by context ID (uint8 on the wire, max 255 contexts).

    /**
     * {@code GpuContextType} constants passed to {@link #gpuContext}.
     */
    public static final int GPU_OPENGL = 1, GPU_VULKAN = 2, GPU_OPENCL = 3, GPU_DIRECT3D12 = 4, GPU_DIRECT3D11 = 5,
            GPU_METAL = 6, GPU_CUSTOM = 7, GPU_CUDA = 8, GPU_ROCPROF = 9, GPU_WEBGPU = 10;

    /**
     * Maximum number of GPU contexts (IDs 0..254; 255 is reserved for "no context").
     */
    static final int MAX_GPU_CONTEXTS = 255;
    /**
     * Number of registered GPU contexts; context ID is index 0..count-1.
     */
    static volatile int gpuContextCount;
    /**
     * CPU anchor timestamp for CPU <-> GPU sync, ns ({@link System#nanoTime()}); updated by {@link #gpuTimeSync}.
     */
    static final long[] GPU_ANCHOR_CPU = new long[256];
    /**
     * GPU anchor timestamp in GPU ticks.
     */
    static final long[] GPU_ANCHOR_GPU = new long[256];
    /**
     * Duration of one GPU tick in nanoseconds ({@code period}).
     */
    static final float[] GPU_PERIOD = new float[256];
    /**
     * Context {@code GpuContextType}.
     */
    static final byte[] GPU_TYPE = new byte[256];
    /**
     * Owning thread ID for thread-bound contexts (OpenGL, D3D11), or 0 otherwise.
     */
    static final int[] GPU_THREAD = new int[256];
    /**
     * String ID of context name, or 0 if unnamed.
     */
    static final int[] GPU_NAME = new int[256];
    /**
     * Per-context query ID counter (low 16 bits used).
     */
    private static final int[] GPU_QUERY_COUNTER = new int[256];
    /**
     * Atomic access to {@link #GPU_QUERY_COUNTER} for contexts not bound to a single thread.
     */
    private static final VarHandle GPU_QUERY = MethodHandles.arrayElementVarHandle(int[].class);

    // ---- Threads.

    /**
     * Buffers for all threads that have emitted events; drained by the worker.
     */
    static volatile ThreadBuf[] threads = new ThreadBuf[16];
    /**
     * Number of elements in {@link #threads}.
     */
    static volatile int threadCount;
    /**
     * Thread names by ID for answering {@code ServerQueryThreadString} (outlive the thread itself).
     */
    static final ConcurrentHashMap<Integer, String> THREAD_NAMES = new ConcurrentHashMap<>();

    /**
     * Current thread's ring buffer, allocated lazily on its first event.
     */
    private static final ThreadLocal<ThreadBuf> LOCAL = ThreadLocal.withInitial(Tracy::createThreadBuf);

    /**
     * String ID of {@code "???"} returned for queries with unknown IDs.
     */
    static final int UNKNOWN_STRING;

    static {
        UNKNOWN_STRING = internString("???");
    }

    // =============================================================================================
    // Thread buffer. Field layout relies on class hierarchy: HotSpot lays out superclass fields
    // before subclass fields, ensuring padding separates producer and consumer data across cache
    // lines (within a single class the JVM is free to reorder fields, defeating padding).
    // =============================================================================================

    /**
     * Leading padding before producer fields (128 bytes to guard against adjacent-line prefetch).
     */
    abstract static class Pad0 {
        long p00, p01, p02, p03, p04, p05, p06, p07, p08, p09, p10, p11, p12, p13, p14, p15;
    }

    /**
     * Fields owned by the producer thread (plus {@code head}, read by the worker).
     */
    abstract static class ProducerFields extends Pad0 {
        /**
         * Event ring of {@link #RING_LONGS} elements. Masked indexing {@code i & (ring.length - 1)}
         * allows C2 to prove bounds and eliminate range checks.
         */
        final long[] ring;
        /**
         * Index of the next free long; published via {@link #HEAD} (release).
         */
        long head;
        /**
         * Producer-local cached {@link ConsumerFields#tail} to avoid acquire loads of the consumer cache line.
         */
        long tailCache;
        /**
         * Number of {@link Tracy#frameMark()} calls by this thread; read unsynchronized for stats only.
         */
        long frames;

        ProducerFields() {
            this.ring = new long[RING_LONGS];
        }
    }

    /**
     * Padding between producer and consumer data.
     */
    abstract static class Pad1 extends ProducerFields {
        long p16, p17, p18, p19, p20, p21, p22, p23, p24, p25, p26, p27, p28, p29, p30, p31;
    }

    /**
     * Fields written exclusively by the worker thread.
     */
    abstract static class ConsumerFields extends Pad1 {
        /**
         * Index of the first unread long; published via {@link #TAIL} (release).
         */
        long tail;
        /**
         * Connection ID that {@link #sentDepth} and {@link #gpuDepth} belong to.
         */
        int sentConn;
        /**
         * Number of CPU zones currently open on the wire for this thread in {@link #sentConn}.
         */
        int sentDepth;
        /**
         * Per-context count of open GPU zones on the wire for this thread; allocated lazily by the worker.
         */
        int[] gpuDepth;
    }

    /**
     * Trailing padding after consumer data.
     */
    abstract static class Pad2 extends ConsumerFields {
        long p32, p33, p34, p35, p36, p37, p38, p39, p40, p41, p42, p43, p44, p45, p46, p47;
    }

    /**
     * Per-thread event buffer: SPSC {@code long[]} ring.
     *
     * <p>The owning thread is the sole producer and {@link TracyWorker} is the sole consumer.
     * Synchronization uses only release/acquire updates on {@code head} and {@code tail}.
     */
    static final class ThreadBuf extends Pad2 {
        /**
         * Thread ID sent in {@code ThreadContext} (low 32 bits of {@code Thread.getId()}).
         */
        final int threadId;
        /**
         * Owning thread; checked by the worker to reclaim buffers of terminated threads.
         */
        final Thread thread;

        ThreadBuf(Thread thread) {
            this.thread = thread;
            this.threadId = (int) thread.getId();
        }
    }

    /**
     * Release/acquire handle for {@code ProducerFields.head}.
     */
    static final VarHandle HEAD;
    /**
     * Release/acquire handle for {@code ConsumerFields.tail}.
     */
    static final VarHandle TAIL;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            HEAD = l.findVarHandle(ProducerFields.class, "head", long.class);
            TAIL = l.findVarHandle(ConsumerFields.class, "tail", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    // =============================================================================================
    // Lifecycle
    // =============================================================================================

    /**
     * Starts the client: opens the TCP port and spawns a daemon worker waiting for GUI connections.
     * Calling this while already running is a no-op.
     *
     * @param port TCP port (default for Tracy is 8086).
     * @throws UncheckedIOException if the port is already in use or cannot be bound.
     */
    public static synchronized void start(int port) {
        start(new InetSocketAddress(port));
    }

    /**
     * Starts a listener on the local machine for integration with an in-process debug tool.
     *
     * @param port TCP port for the Tracy GUI
     * @throws UncheckedIOException if the port cannot be opened
     */
    public static synchronized void startLocal(int port) {
        start(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
    }

    /**
     * Starts the worker with the given bind address.
     *
     * @param address address and port to bind
     * @throws UncheckedIOException if the address cannot be opened
     */
    private static void start(InetSocketAddress address) {
        if (running) return;
        initBegin = System.nanoTime();
        epochSeconds = System.currentTimeMillis() / 1000L;
        timerResolution = measureTimerResolution();

        ServerSocketChannel server = null;
        try {
            server = ServerSocketChannel.open();
            server.bind(address, 4);
            server.configureBlocking(false);
        } catch (IOException e) {
            if (server != null) {
                try {
                    server.close();
                } catch (IOException suppressed) {
                    e.addSuppressed(suppressed);
                }
            }
            throw new UncheckedIOException("Tracy: cannot listen on " + address, e);
        }

        final TracyWorker worker = new TracyWorker(server);
        running = true;
        workerThread = new Thread(worker::run, "Tracy Profiler");
        workerThread.setDaemon(true);
        workerThread.start();
        if (!shutdownHookInstalled) {
            // Mirror C++ Profiler destructor: flush buffered events and close the session cleanly on JVM exit.
            Runtime.getRuntime().addShutdownHook(new Thread(Tracy::shutdown, "Tracy shutdown"));
            shutdownHookInstalled = true;
        }
        initEnd = System.nanoTime();
    }

    /**
     * Whether the JVM shutdown hook has been installed (registered once per process).
     */
    private static boolean shutdownHookInstalled;

    /**
     * Stops the client: flushes buffered events, sends {@code Terminate}, serves remaining GUI
     * queries until disconnected or timed out, and closes the socket. Blocks up to 15 s.
     */
    public static void shutdown() {
        final Thread t;
        synchronized (Tracy.class) {
            if (!running) return;
            running = false;
            t = workerThread;
            workerThread = null;
        }
        try {
            t.join(15_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Checks whether a Tracy GUI is currently connected.
     *
     * @return {@code true} while events are being recorded and streamed.
     */
    public static boolean isConnected() {
        return connection != 0;
    }

    /**
     * @return active connection generation, or zero while no GUI is connected
     */
    public static int connectionId() {
        return connection;
    }

    /**
     * Estimates timer resolution as the minimum non-zero delta between consecutive {@link System#nanoTime()} calls.
     *
     * <pre>
     *   resolution = min_i (t_{i+1} - t_i),  t_{i+1} &ne; t_i
     * </pre>
     *
     * @return resolution in nanoseconds, &ge; 1.
     */
    private static long measureTimerResolution() {
        long min = Long.MAX_VALUE;
        for (int i = 0; i < 10_000; i++) {
            final long a = System.nanoTime();
            long b;
            do {
                b = System.nanoTime();
            } while (b == a);
            min = Math.min(min, b - a);
        }
        return Math.max(1, min);
    }

    // =============================================================================================
    // Registration (cold path)
    // =============================================================================================

    /**
     * Interns a string in the global table and returns its ID (used as a wire "pointer").
     * Identical string values receive the same ID.
     *
     * @param s non-null string.
     * @return string ID, 1..{@link #MAX_ID}.
     * @throws IllegalStateException if 2^24 string IDs have been exhausted.
     */
    static synchronized int internString(String s) {
        final Integer existing = STRING_IDS.get(s);
        if (existing != null) return existing;
        final int id = stringCount;
        if (id > MAX_ID) throw new IllegalStateException("Tracy: too many distinct strings");
        byte[][] arr = strings;
        if (id == arr.length) arr = Arrays.copyOf(arr, id * 2);
        arr[id] = s.getBytes(StandardCharsets.UTF_8);
        strings = arr;          // volatile array publish after element write
        stringCount = id + 1;
        STRING_IDS.put(s, id);
        return id;
    }

    /**
     * Registers a static zone source location ({@code SourceLocationData}). Call once during setup,
     * e.g. {@code static final int LOC = Tracy.registerLocation(...)}. May be called before {@link #start(int)}.
     *
     * @param name     display zone name, or {@code null} (GUI will display the function name instead).
     * @param function function/method name, non-null.
     * @param file     source file path, non-null.
     * @param line     line number, &ge; 0.
     * @param color    zone color {@code 0xRRGGBB}; 0 for default color.
     * @return location ID for {@link #zoneBegin(int)}, 1..{@link #MAX_ID}.
     * @throws IllegalStateException if 2^24 location IDs have been exhausted.
     */
    public static synchronized int registerLocation(String name, String function, String file, int line, int color) {
        final int nameId = name == null ? 0 : internString(name);
        final int functionId = internString(function);
        final int fileId = internString(file);
        final int id = locationCount;
        if (id > MAX_ID) throw new IllegalStateException("Tracy: too many source locations");
        int[] arr = locations;
        if ((id + 1) * LOC_STRIDE > arr.length) arr = Arrays.copyOf(arr, arr.length * 2);
        final int o = id * LOC_STRIDE;
        arr[o] = nameId;
        arr[o + 1] = functionId;
        arr[o + 2] = fileId;
        arr[o + 3] = line;
        arr[o + 4] = color & 0xFFFFFF;
        locations = arr;
        locationCount = id + 1;
        return id;
    }

    /**
     * Registers a plot and returns its ID for allocation-free {@code plot(int, ...)} overloads.
     * Re-registering the same name returns the existing ID.
     *
     * @param name plot name, non-null.
     * @return plot ID (equal to its name string ID), &ge; 1.
     */
    public static synchronized int registerPlot(String name) {
        final int id = internString(name);
        boolean known = false;
        final int[] p = plots;
        final int n = plotCount;
        for (int i = 0; i < n; i++) {
            if (p[i] == id) {
                known = true;
                break;
            }
        }
        if (!known) {
            int[] arr = p;
            if (n == arr.length) arr = Arrays.copyOf(arr, n * 2);
            arr[n] = id;
            plots = arr;
            plotCount = n + 1;
        }
        cachePlotIdentity(name, id);
        return id;
    }

    /**
     * Adds a {@code String} instance to the plot identity cache (copy-on-write, under class monitor).
     *
     * @param name plot name string instance.
     * @param id   plot ID.
     */
    private static void cachePlotIdentity(String name, int id) {
        final Object[] t = plotCache;
        int cap = t.length >> 1;
        if (lookupPlotCache(t, name) != 0 || plotCacheSize >= PLOT_CACHE_LIMIT) return;
        if ((plotCacheSize + 1) * 2 > cap) cap *= 2;
        final Object[] nt = new Object[cap * 2];
        for (int i = 0; i < t.length; i += 2) {
            if (t[i] != null) insertPlotCache(nt, (String) t[i], (Integer) t[i + 1]);
        }
        insertPlotCache(nt, name, id);
        plotCacheSize++;
        plotCache = nt;
    }

    private static void insertPlotCache(Object[] t, String key, Integer id) {
        final int mask = (t.length >> 1) - 1;
        int i = System.identityHashCode(key) & mask;
        while (t[i << 1] != null) i = (i + 1) & mask;
        t[i << 1] = key;
        t[(i << 1) + 1] = id;
    }

    /**
     * Looks up a plot ID by {@code String} reference ({@code ==} comparison, no {@code equals} and no allocations).
     *
     * @param t    cache table snapshot.
     * @param name string instance.
     * @return plot ID, or 0 if not cached.
     */
    private static int lookupPlotCache(Object[] t, String name) {
        final int mask = (t.length >> 1) - 1;
        int i = System.identityHashCode(name) & mask;
        for (; ; ) {
            final Object k = t[i << 1];
            if (k == name) return (Integer) t[(i << 1) + 1];
            if (k == null) return 0;
            i = (i + 1) & mask;
        }
    }

    /**
     * Allocates and registers a ring buffer for the current thread (on its first event).
     *
     * @return new buffer.
     */
    private static ThreadBuf createThreadBuf() {
        final Thread t = Thread.currentThread();
        final ThreadBuf tb = new ThreadBuf(t);
        THREAD_NAMES.put(tb.threadId, t.getName());
        synchronized (Tracy.class) {
            ThreadBuf[] arr = threads;
            final int n = threadCount;
            if (n == arr.length) arr = Arrays.copyOf(arr, n * 2);
            arr[n] = tb;
            threads = arr;
            threadCount = n + 1;
        }
        return tb;
    }

    /**
     * Removes dead threads whose ring buffers have been completely drained by the worker.
     * Invoked periodically by the worker thread.
     */
    static synchronized void removeDeadThreads() {
        final ThreadBuf[] arr = threads;
        final int n = threadCount;
        int w = 0;
        for (int i = 0; i < n; i++) {
            final ThreadBuf tb = arr[i];
            final boolean drained = (long) HEAD.getAcquire(tb) == tb.tail;
            if (tb.thread.isAlive() || !drained) arr[w++] = tb;
        }
        for (int i = w; i < n; i++) arr[i] = null;
        threads = arr;
        threadCount = w;
    }

    // =============================================================================================
    // Hot path
    // =============================================================================================

    /**
     * Reserves {@code n} longs in the thread ring. When full, spins until the worker frees space
     * or the connection changes.
     *
     * <pre>
     *   used = head + n - tail;  spin while used &gt; RING_LONGS
     * </pre>
     *
     * @param tb   thread buffer.
     * @param h    current {@code head}.
     * @param n    record length in longs.
     * @param conn connection ID the record belongs to.
     * @return {@code true} if room is available; {@code false} if disconnected while waiting.
     */
    private static boolean hasRoom(ThreadBuf tb, long h, int n, int conn) {
        if (h + n - tb.tailCache <= RING_LONGS) return true;
        return waitForRoom(tb, h, n, conn);
    }

    /**
     * Slow path for {@link #hasRoom}, separated so the fast check inlines cleanly.
     */
    private static boolean waitForRoom(ThreadBuf tb, long h, int n, int conn) {
        for (; ; ) {
            final long tail = (long) TAIL.getAcquire(tb);
            tb.tailCache = tail;
            if (h + n - tail <= RING_LONGS) return true;
            if (connection != conn) return false;
            Thread.onSpinWait();
        }
    }

    /**
     * Opens a zone ({@code ZoneBegin} without callstack). Must be paired with {@link #zoneEnd()}
     * on the same thread.
     *
     * @param locId location ID from {@link #registerLocation}.
     */
    public static void zoneBegin(int locId) {
        zoneBegin(locId, connection);
    }

    /**
     * Opens a zone only for the connection that owns the scope.
     *
     * @param locId registered source location
     * @param conn  connection ID captured when opening the scope
     */
    public static void zoneBegin(int locId, int conn) {
        if (conn == 0 || conn != connection) return;
        final ThreadBuf tb = LOCAL.get();
        final long h = tb.head;
        if (!hasRoom(tb, h, REC_SHORT, conn)) return;
        final long[] ring = tb.ring;
        final int m = ring.length - 1;
        ring[(int) h & m] = header(EV_ZONE_BEGIN, locId, conn);
        ring[(int) (h + 1) & m] = System.nanoTime(); // sample timestamp as late as possible — after reservation
        HEAD.setRelease(tb, h + REC_SHORT);
    }

    /**
     * Closes the most recently opened zone on the current thread ({@code ZoneEnd}).
     *
     * <p>The producer does not maintain a zone stack: the worker drops any {@code ZoneEnd} without
     * a matching sent {@code ZoneBegin} in the active connection (for example, a zone opened before
     * the GUI connected or during a prior connection). Ring ordering per thread is preserved, so a
     * depth counter in the worker is sufficient.
     */
    public static void zoneEnd() {
        zoneEnd(connection);
    }

    /**
     * Closes a zone only on the connection where it was opened.
     *
     * @param conn connection ID captured when opening the scope
     */
    public static void zoneEnd(int conn) {
        if (conn == 0 || conn != connection) return;
        final long t = System.nanoTime(); // capture timestamp as early as possible — before LOCAL.get() or waiting
        final ThreadBuf tb = LOCAL.get();
        final long h = tb.head;
        if (!hasRoom(tb, h, REC_SHORT, conn)) return;
        final long[] ring = tb.ring;
        final int m = ring.length - 1;
        ring[(int) h & m] = header(EV_ZONE_END, 0, conn);
        ring[(int) (h + 1) & m] = t;
        HEAD.setRelease(tb, h + REC_SHORT);
    }

    /**
     * Marks the end of the default unnamed frame ({@code FrameMarkMsg} with {@code name = 0}).
     */
    public static void frameMark() {
        final ThreadBuf tb = LOCAL.get();
        tb.frames++;
        final int conn = connection;
        if (conn == 0) return;
        final long h = tb.head;
        if (!hasRoom(tb, h, REC_SHORT, conn)) return;
        final long[] ring = tb.ring;
        final int m = ring.length - 1;
        ring[(int) h & m] = header(EV_FRAME, 0, conn);
        ring[(int) (h + 1) & m] = System.nanoTime();
        HEAD.setRelease(tb, h + REC_SHORT);
    }

    /**
     * Appends a plot sample record to the thread ring.
     *
     * @param conn active connection ID (already checked non-zero).
     * @param type {@link #EV_PLOT_INT}, {@link #EV_PLOT_FLOAT}, or {@link #EV_PLOT_DOUBLE}.
     * @param id   plot ID.
     * @param bits encoded value: {@code long}, {@code Double.doubleToRawLongBits}, or {@code Float.floatToRawIntBits}.
     */
    private static void plotRecord(int conn, int type, int id, long bits) {
        final ThreadBuf tb = LOCAL.get();
        final long h = tb.head;
        if (!hasRoom(tb, h, REC_PLOT, conn)) return;
        final long[] ring = tb.ring;
        final int m = ring.length - 1;
        ring[(int) h & m] = header(type, id, conn);
        ring[(int) (h + 2) & m] = bits;
        ring[(int) (h + 1) & m] = System.nanoTime();
        HEAD.setRelease(tb, h + REC_PLOT);
    }

    /**
     * Resolves a plot ID by name: lock-free identity lookup, falling back to synchronized
     * registration (one-time allocation) the first time a string instance is seen.
     *
     * @param name plot name.
     * @return plot ID, &ge; 1.
     */
    private static int plotId(String name) {
        final int id = lookupPlotCache(plotCache, name);
        return id != 0 ? id : registerPlot(name);
    }

    /**
     * Emits an integer plot sample ({@code PlotDataInt}).
     *
     * <p>Plot names are matched by reference identity, so pass constant/literal strings; allocating
     * a fresh {@code String} instance per call will hit the synchronized slow path every time.
     *
     * @param name  plot name.
     * @param value sample value.
     */
    public static void plot(String name, long value) {
        final int conn = connection;
        if (conn == 0) return;
        plotRecord(conn, EV_PLOT_INT, plotId(name), value);
    }

    /**
     * Emits a double-precision plot sample ({@code PlotDataDouble}).
     *
     * @param name  plot name.
     * @param value sample value; {@code NaN}/{@code Infinity} are ignored by the GUI.
     */
    public static void plot(String name, double value) {
        final int conn = connection;
        if (conn == 0) return;
        plotRecord(conn, EV_PLOT_DOUBLE, plotId(name), Double.doubleToRawLongBits(value));
    }

    /**
     * Emits a single-precision plot sample ({@code PlotDataFloat}).
     *
     * @param name  plot name.
     * @param value sample value; {@code NaN}/{@code Infinity} are ignored by the GUI.
     */
    public static void plot(String name, float value) {
        final int conn = connection;
        if (conn == 0) return;
        plotRecord(conn, EV_PLOT_FLOAT, plotId(name), Float.floatToRawIntBits(value));
    }

    /**
     * Emits an integer plot sample using a pre-registered ID from {@link #registerPlot(String)}.
     *
     * @param plotId plot ID.
     * @param value  sample value.
     */
    public static void plot(int plotId, long value) {
        final int conn = connection;
        if (conn == 0) return;
        plotRecord(conn, EV_PLOT_INT, plotId, value);
    }

    /**
     * Emits a double-precision plot sample using a pre-registered ID from {@link #registerPlot(String)}.
     *
     * @param plotId plot ID.
     * @param value  sample value.
     */
    public static void plot(int plotId, double value) {
        plot(plotId, value, connection);
    }

    /**
     * Publishes a delayed plot sample only to the original connection.
     *
     * @param plotId registered plot ID
     * @param value  sample value
     * @param conn   connection ID that owns the sample
     */
    public static void plot(int plotId, double value, int conn) {
        if (conn == 0 || conn != connection) return;
        plotRecord(conn, EV_PLOT_DOUBLE, plotId, Double.doubleToRawLongBits(value));
    }

    // =============================================================================================
    // GPU zones (API-agnostic: the application collects GPU timestamps via glQueryCounter,
    // vkCmdWriteTimestamp, ID3D12GraphicsCommandList::EndQuery, etc., and forwards them via gpuTime)
    // =============================================================================================

    /**
     * Registers a GPU context ({@code GpuNewContext} + {@code GpuContextName}). Call once during setup
     * (allowed before {@link #start(int)}): the context is re-announced on every GUI connection.
     *
     * <p>Clock sync anchor: the server converts GPU ticks to CPU time as:
     * <pre>
     *   t_cpu(g) = anchorCpu + (g - anchorGpu) * period      (without drift calibration)
     * </pre>
     * where {@code anchorCpu} is captured via {@link System#nanoTime()} during this call. Sample
     * {@code gpuTimestamp} immediately before calling (e.g., {@code glGetInteger64(GL_TIMESTAMP)}
     * or {@code vkGetCalibratedTimestampsEXT}).
     *
     * <p>Parameter mapping:
     * <ul>
     *   <li>{@code anchorGpu} &larr; {@code gpuTimestamp} (GPU ticks);</li>
     *   <li>{@code period} &larr; {@code period} (ns per tick: 1.0 for GL_TIMESTAMP, {@code timestampPeriod} for Vulkan).</li>
     * </ul>
     *
     * @param name         GUI context name, or {@code null}.
     * @param type         {@link #GPU_OPENGL}, {@link #GPU_VULKAN}, ... (1..10).
     * @param gpuTimestamp current GPU clock value in ticks.
     * @param period       GPU tick duration in nanoseconds, &gt; 0.
     * @param threadBound  {@code true} if the context belongs to the calling thread (OpenGL, D3D11): all
     *                     zones come from this thread and share one track; {@code false} for free-threaded
     *                     queues (Vulkan, D3D12) where each caller gets its own track.
     * @return context ID 0..254.
     * @throws IllegalArgumentException if the type or period is invalid.
     * @throws IllegalStateException    if 255 GPU contexts are already registered.
     */
    public static synchronized int gpuContext(String name, int type, long gpuTimestamp, float period, boolean threadBound) {
        if (type < 1 || type > TracyProtocol.GPU_CONTEXT_TYPE_MAX)
            throw new IllegalArgumentException("Tracy: bad GPU context type " + type);
        if (!(period > 0f)) throw new IllegalArgumentException("Tracy: GPU period must be > 0");
        final int ctx = gpuContextCount;
        if (ctx >= MAX_GPU_CONTEXTS) throw new IllegalStateException("Tracy: too many GPU contexts");
        GPU_ANCHOR_CPU[ctx] = System.nanoTime();
        GPU_ANCHOR_GPU[ctx] = gpuTimestamp;
        GPU_PERIOD[ctx] = period;
        GPU_TYPE[ctx] = (byte) type;
        GPU_THREAD[ctx] = threadBound ? (int) Thread.currentThread().getId() : 0;
        GPU_NAME[ctx] = name == null ? 0 : internString(name);
        gpuContextCount = ctx + 1; // volatile publish after initializing context fields
        return ctx;
    }

    /**
     * Issues the next query ID for a context (plain increment if thread-bound, atomic otherwise).
     *
     * @param ctx context ID.
     * @return query ID 0..65535.
     */
    private static int nextQueryId(int ctx) {
        final int q = GPU_THREAD[ctx] != 0 ? GPU_QUERY_COUNTER[ctx]++ : (int) GPU_QUERY.getAndAdd(GPU_QUERY_COUNTER, ctx, 1);
        return q & 0xFFFF;
    }

    /**
     * Opens a GPU zone ({@code GpuZoneBegin}). Returns the {@code queryId} under which the caller
     * should record the GPU start timestamp and later pass to {@link #gpuTime}.
     *
     * <p>The application's query pool must hold 65536 slots indexed by the returned value, and each
     * query result must be submitted to {@link #gpuTime} before its ID wraps around and gets reused.
     *
     * @param ctx   context ID from {@link #gpuContext}.
     * @param locId location ID from {@link #registerLocation}.
     * @return queryId 0..65535, or -1 if no GUI is connected (caller may skip the GPU query).
     */
    public static int gpuZoneBegin(int ctx, int locId) {
        final int conn = connection;
        if (conn == 0 || (ctx & ~0xFF) != 0) return -1;
        final ThreadBuf tb = LOCAL.get();
        final long h = tb.head;
        if (!hasRoom(tb, h, REC_PLOT, conn)) return -1;
        final int q = nextQueryId(ctx);
        final long[] ring = tb.ring;
        final int m = ring.length - 1;
        ring[(int) h & m] = header(EV_GPU_ZONE_BEGIN, locId, conn);
        ring[(int) (h + 2) & m] = ((long) ctx << 16) | q;
        ring[(int) (h + 1) & m] = System.nanoTime();
        HEAD.setRelease(tb, h + REC_PLOT);
        return q;
    }

    /**
     * Closes the most recently opened GPU zone on the current thread in {@code ctx} ({@code GpuZoneEnd}).
     *
     * @param ctx context ID.
     * @return queryId for the zone-end GPU timestamp, or -1 if no GUI is connected.
     */
    public static int gpuZoneEnd(int ctx) {
        final int conn = connection;
        if (conn == 0 || (ctx & ~0xFF) != 0) return -1;
        final long t = System.nanoTime();
        final ThreadBuf tb = LOCAL.get();
        final long h = tb.head;
        if (!hasRoom(tb, h, REC_SHORT, conn)) return -1;
        final int q = nextQueryId(ctx);
        final long[] ring = tb.ring;
        final int m = ring.length - 1;
        ring[(int) h & m] = header(EV_GPU_ZONE_END, (ctx << 16) | q, conn);
        ring[(int) (h + 1) & m] = t;
        HEAD.setRelease(tb, h + REC_SHORT);
        return q;
    }

    /**
     * Submits a completed GPU timestamp query result ({@code GpuTime}). May be called from any thread
     * once the result becomes available (typically 1–3 frames later). Negative {@code queryId} values
     * are ignored, so values from {@link #gpuZoneBegin}/{@link #gpuZoneEnd} can be passed directly.
     *
     * @param ctx          context ID.
     * @param queryId      query ID.
     * @param gpuTimestamp GPU timestamp in ticks.
     */
    public static void gpuTime(int ctx, int queryId, long gpuTimestamp) {
        final int conn = connection;
        if (conn == 0 || ((ctx & ~0xFF) | (queryId & ~0xFFFF)) != 0) return;
        final ThreadBuf tb = LOCAL.get();
        final long h = tb.head;
        if (!hasRoom(tb, h, REC_SHORT, conn)) return;
        final long[] ring = tb.ring;
        final int m = ring.length - 1;
        ring[(int) h & m] = header(EV_GPU_TIME, (ctx << 16) | queryId, conn);
        ring[(int) (h + 1) & m] = gpuTimestamp;
        HEAD.setRelease(tb, h + REC_SHORT);
    }

    /**
     * Resynchronizes CPU and GPU clocks for a context ({@code GpuTimeSync}): updates the anchor to
     * ({@code System.nanoTime()}, {@code gpuTimestamp}) and resets GPU timer wrap handling on the
     * server. Call infrequently (every few seconds) to compensate for clock drift, sampling
     * {@code gpuTimestamp} right before calling.
     *
     * @param ctx          context ID.
     * @param gpuTimestamp current GPU timestamp in ticks.
     */
    public static void gpuTimeSync(int ctx, long gpuTimestamp) {
        if (ctx < 0 || ctx >= gpuContextCount) return;
        final long cpu = System.nanoTime();
        synchronized (Tracy.class) { // anchor is read by the worker upon the next connection; rarely called
            GPU_ANCHOR_CPU[ctx] = cpu;
            GPU_ANCHOR_GPU[ctx] = gpuTimestamp;
        }
        final int conn = connection;
        if (conn == 0) return;
        final ThreadBuf tb = LOCAL.get();
        final long h = tb.head;
        if (!hasRoom(tb, h, REC_PLOT, conn)) return;
        final long[] ring = tb.ring;
        final int m = ring.length - 1;
        ring[(int) h & m] = header(EV_GPU_TIME_SYNC, ctx, conn);
        ring[(int) (h + 1) & m] = gpuTimestamp;
        ring[(int) (h + 2) & m] = cpu;
        HEAD.setRelease(tb, h + REC_PLOT);
    }
}
