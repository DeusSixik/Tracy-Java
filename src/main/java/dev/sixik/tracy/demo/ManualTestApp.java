package dev.sixik.tracy.demo;

import dev.sixik.tracy.Tracy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manual test harness for verifying the client against the official Tracy GUI v0.15.0.
 *
 * <p>Runs several concurrent scenarios, each exercising a specific part of the protocol
 * (see the checklist printed at startup). Uses only the public {@link Tracy} API.
 *
 * <p>Run: {@code ./gradlew runManualTest} (port 8086) or {@code ./gradlew runManualTest --args="9000"}.
 * Exit: press Enter in the console (tests graceful {@code Terminate}) or Ctrl+C (tests shutdown hook).
 */
public final class ManualTestApp {

    private ManualTestApp() {
    }

    private static final String FILE = "ManualTestApp.java";

    // ---- Source locations (registered once, as required by the API).
    private static final int LOC_FRAME = Tracy.registerLocation("Frame", "ManualTestApp.gameLoop", FILE, 120, 0x3060FF);
    private static final int LOC_UPDATE = Tracy.registerLocation("Update", "ManualTestApp.update", FILE, 150, 0x30C030);
    private static final int LOC_PHYSICS = Tracy.registerLocation("Physics", "ManualTestApp.physics", FILE, 160, 0xE0A020);
    private static final int LOC_AI = Tracy.registerLocation(null, "ManualTestApp.ai", FILE, 170, 0xA040E0);
    private static final int LOC_RENDER = Tracy.registerLocation("Render", "ManualTestApp.render", FILE, 180, 0xE04040);
    private static final int LOC_RECURSION = Tracy.registerLocation("Recursion", "ManualTestApp.recurse", FILE, 190, 0x20C0C0);
    private static final int LOC_JOB = Tracy.registerLocation("Job", "ManualTestApp.workerLoop", FILE, 210, 0x8080FF);
    private static final int LOC_BURST = Tracy.registerLocation("Tiny", "ManualTestApp.burstLoop", FILE, 240, 0x606060);
    private static final int LOC_BURST_BATCH = Tracy.registerLocation("Burst batch", "ManualTestApp.burstLoop", FILE, 235, 0xFF8000);
    private static final int LOC_SLOW = Tracy.registerLocation("Slow zone 5 s", "ManualTestApp.slowLoop", FILE, 260, 0xFF00FF);
    private static final int LOC_GPU_FRAME = Tracy.registerLocation("GPU frame", "ManualTestApp.render", FILE, 182, 0xC02020);
    private static final int LOC_GPU_SHADOW = Tracy.registerLocation("Shadow pass", "ManualTestApp.render", FILE, 184, 0x804040);
    private static final int LOC_GPU_MAIN = Tracy.registerLocation("Main pass", "ManualTestApp.render", FILE, 186, 0xFF6060);
    private static final int LOC_GPU_DISPATCH = Tracy.registerLocation("Compute dispatch", "ManualTestApp.workerLoop", FILE, 214, 0x40A0FF);
    private static final int LOC_UNICODE = Tracy.registerLocation("Unicode zone ✓", "ManualTestApp.unicode", FILE, 280, 0x00FF80);

    // ---- Plots.
    private static final int PLOT_FRAME_MS = Tracy.registerPlot("Frame time (ms, double)");
    private static final String PLOT_ENTITIES = "Entities (long)";
    private static final String PLOT_SINE = "Sine (float)";
    private static final String PLOT_JOBS = "Jobs done (long)";
    private static final String PLOT_BURST = "Burst zones (long)";

    /**
     * Counter of completed worker tasks.
     */
    private static final AtomicLong JOBS_DONE = new AtomicLong();

    // ---- Messages and frame sets.

    /** Pre-registered message: sent as a 24-byte record without copying the text. */
    private static final int MSG_LAG = Tracy.registerMessage("Lag spike: render took 25 ms");
    /** Continuous named frame set, marked once per physics step. */
    private static final int FRAME_PHYSICS = Tracy.registerFrame("Physics step");
    /** Discontinuous frame set around each burst batch. */
    private static final int FRAME_BURST = Tracy.registerFrame("Burst batch");

    // ---- GPU simulation. GPU clock runs at 500 MHz (1 tick = 2 ns) with its own epoch, just like real GPUs.

    /**
     * Simulated GPU tick duration in nanoseconds.
     */
    private static final float GPU_PERIOD = 2.0f;
    /**
     * Arbitrary GPU clock epoch offset relative to nanoTime, in nanoseconds.
     */
    private static final long GPU_CLOCK_OFFSET = 123_456_789_000L;
    /**
     * GL-like context bound to the main thread; initialized in {@link #main}.
     */
    private static int glCtx;
    /**
     * Vulkan-like compute queue shared across worker threads.
     */
    private static int computeCtx;
    /**
     * GL: nanoTime when the simulated GPU becomes idle.
     */
    private static long glBusyUntil;
    /**
     * GL: previous-frame queries awaiting "readback" and their GPU-tick timestamps.
     */
    private static final int[] GL_PENDING_Q = new int[16];
    private static final long[] GL_PENDING_T = new long[16];
    private static int glPending;
    /**
     * Compute: queue of pending query results (queryId, ticks), guarded by {@code COMPUTE_LOCK}.
     */
    private static final Object COMPUTE_LOCK = new Object();
    private static final int[] COMPUTE_Q = new int[8192];
    private static final long[] COMPUTE_T = new long[8192];
    private static int computeCount;
    private static long computeBusyUntil;
    /**
     * Main-loop frame counter.
     */
    private static volatile long frames;
    /**
     * Scenario stop flag.
     */
    private static volatile boolean stop;

    /**
     * Entry point.
     *
     * @param args {@code [port]}, defaults to 8086.
     * @throws Exception if thread waiting fails.
     */
    public static void main(String[] args) throws Exception {
        final int port = args.length > 0 ? Integer.parseInt(args[0]) : 8086;
        Tracy.start(port);
        Tracy.appInfo("ManualTestApp (Pure-Java Tracy client demo)");
        Tracy.appInfo("Java " + System.getProperty("java.version") + ", " + System.getProperty("java.vm.name"));
        Tracy.appInfo("Data port " + port);
        glCtx = Tracy.gpuContext("OpenGL (simulated)", Tracy.GPU_OPENGL, gpuTicks(System.nanoTime()), GPU_PERIOD, true);
        computeCtx = Tracy.gpuContext("Compute queue (simulated)", Tracy.GPU_VULKAN, gpuTicks(System.nanoTime()), GPU_PERIOD, false);
        printChecklist(port);

        startThread("Worker-1", ManualTestApp::workerLoop);
        startThread("Worker-2", ManualTestApp::workerLoop);
        startThread("Worker-3", ManualTestApp::workerLoop);
        startThread("Worker-4", ManualTestApp::workerLoop);
        startThread("Burst", ManualTestApp::burstLoop);
        startThread("Slow", ManualTestApp::slowLoop);
        startThread("Unicode thread ★", ManualTestApp::unicodeLoop);
        startThread("GPU readback", ManualTestApp::gpuReadbackLoop);
        startThread("Status", ManualTestApp::statusLoop);
        startThread("Console", ManualTestApp::consoleLoop);

        Thread.currentThread().setName("Main game loop");
        gameLoop();

        System.out.println("[app] shutting down: flushing events and sending Terminate...");
        final long t0 = System.nanoTime();
        Tracy.shutdown();
        System.out.printf("[app] shutdown finished in %.1f ms%n", (System.nanoTime() - t0) / 1e6);
        System.out.printf("[app] ring stalls: %d (%.1f ms total); raise -Dtracy.ringSlots if this grows%n",
                Tracy.stallCount(), Tracy.stallNanos() / 1e6);
    }

    private static void printChecklist(int port) {
        System.out.println("""
                ================= Tracy manual test =================
                Client listening on port %d. Open Tracy GUI v0.15.0 -> Connect -> 127.0.0.1:%d
                (you can connect and disconnect multiple times — on-demand mode)
                
                GUI verification checklist:
                 [ ] Connection succeeds without protocol errors; Info displays OS/Java/cores
                 [ ] Frames: ~60 FPS, frame-time histogram ~16-17 ms
                 [ ] "Main game loop" thread: Frame > Update > {Physics, ManualTestApp.ai}, Render;
                     the unnamed ai zone falls back to its function name
                 [ ] Every 120 frames: a staircase of 32 nested "Recursion" zones
                 [ ] Worker-1..4 threads: "Job" zones of varying duration (0.2..3 ms)
                 [ ] "Burst" thread: once per second, a "Burst batch" of 50,000 "Tiny" zones
                 [ ] "Slow" thread: 5 s zones (delta > 2^32 ns — 64-bit time encoding)
                 [ ] "Unicode thread ★" and "Unicode zone ✓" — UTF-8 names render cleanly
                 [ ] Zone colors match configuration (Frame blue, Render red, ...)
                 [ ] Plots: Frame time (ms, double), Entities (long), Sine (float),
                     Jobs done (long), Burst zones (long)
                 [ ] GPU: "OpenGL (simulated)" track — "GPU frame" > {"Shadow pass", "Main pass"}
                     every frame, ~0.3 ms after CPU Render (GPU execution delay)
                 [ ] GPU: "Compute queue (simulated)" track — "Compute dispatch" from Worker-1..4,
                     showing originating thread per zone; timestamps arrive from "GPU readback"
                 [ ] Messages: "Frame N: entities=..." every second, an orange warning
                     "Lag spike: render took 25 ms" every 5 s; Trace info shows 3 app info lines
                 [ ] "Render" zones show text "frame N" (ZoneValue); "Job" zones show "job X us"
                     and jobs over 2 ms are recolored red and renamed "Long job"
                 [ ] Frame sets: "Physics step" (continuous) and "Burst batch" (discontinuous,
                     one ~10 ms frame per second) next to the main frame set
                 [ ] Connect dialog: the client appears in the discovery list (UDP broadcast)
                 [ ] Clicking a zone -> Source location: ManualTestApp.java and line number
                 [ ] Enter in console -> GUI shows clean termination without errors
                 [ ] Relaunch + Ctrl+C -> shutdown hook also ends the session cleanly
                =====================================================
                Press Enter to exit.
                """.formatted(port, port));
    }

    private static void startThread(String name, Runnable body) {
        final Thread t = new Thread(body, name);
        t.setDaemon(true);
        t.start();
    }

    // =============================================================================================
    // Scenarios
    // =============================================================================================

    /**
     * Main ~60 FPS loop: nested zones, frameMark, and three plot value types.
     */
    /** Reused builder for formatted messages on the main thread. */
    private static final StringBuilder MESSAGE = new StringBuilder(64);

    private static void gameLoop() throws InterruptedException {
        long frame = 0;
        long nextFrame = System.nanoTime();
        while (!stop) {
            final long t0 = System.nanoTime();
            Tracy.zoneBegin(LOC_FRAME);
            update(frame);
            render(frame);
            if (frame % 120 == 0) recurse(32);
            Tracy.zoneEnd();

            Tracy.plot(PLOT_FRAME_MS, (System.nanoTime() - t0) / 1e6);
            Tracy.plot(PLOT_ENTITIES, 1000 + (frame % 600));
            Tracy.plot(PLOT_SINE, (float) Math.sin(frame * 0.05));
            if (frame % 60 == 0) {
                // Formatted message without allocation: the builder is reused, the text is copied into the ring.
                MESSAGE.setLength(0);
                MESSAGE.append("Frame ").append(frame).append(": entities=").append(1000 + (frame % 600));
                Tracy.message(MESSAGE);
            }
            if (frame % 300 == 0 && frame > 0) Tracy.messageLiteral(Tracy.SEVERITY_WARNING, MSG_LAG, 0xFF8000);
            Tracy.frameMark();
            frames = ++frame;

            nextFrame += 16_666_667L;
            final long sleep = nextFrame - System.nanoTime();
            if (sleep > 0) Thread.sleep(sleep / 1_000_000, (int) (sleep % 1_000_000));
            else nextFrame = System.nanoTime();
        }
    }

    private static void update(long frame) {
        Tracy.zoneBegin(LOC_UPDATE);
        Tracy.zoneBegin(LOC_PHYSICS);
        spin(1_500_000 + (frame % 60) * 20_000);
        Tracy.zoneEnd();
        Tracy.frameMark(FRAME_PHYSICS);
        Tracy.zoneBegin(LOC_AI);
        spin(700_000);
        Tracy.zoneEnd();
        Tracy.zoneEnd();
    }

    private static void render(long frame) {
        Tracy.zoneBegin(LOC_RENDER);
        Tracy.zoneValue(frame);
        // Previous frame's query results are ready — submit them (simulating 1-frame-delayed glGetQueryObjectui64v).
        for (int i = 0; i < glPending; i++) Tracy.gpuTime(glCtx, GL_PENDING_Q[i], GL_PENDING_T[i]);
        glPending = 0;
        if (frame % 300 == 0) Tracy.gpuTimeSync(glCtx, gpuTicks(System.nanoTime())); // drift compensation

        // Command recording: the GPU starts ~0.3 ms after submission and not before finishing prior work.
        long gpu = Math.max(glBusyUntil, System.nanoTime() + 300_000);
        glQuery(Tracy.gpuZoneBegin(glCtx, LOC_GPU_FRAME), gpu);
        glQuery(Tracy.gpuZoneBegin(glCtx, LOC_GPU_SHADOW), gpu);
        gpu += 1_200_000;
        glQuery(Tracy.gpuZoneEnd(glCtx), gpu);
        glQuery(Tracy.gpuZoneBegin(glCtx, LOC_GPU_MAIN), gpu);
        gpu += 2_500_000 + (frame % 90) * 30_000;
        glQuery(Tracy.gpuZoneEnd(glCtx), gpu);
        glQuery(Tracy.gpuZoneEnd(glCtx), gpu);
        glBusyUntil = gpu;

        spin(frame % 300 == 0 ? 25_000_000 : 3_000_000); // every 5 s — a 25 ms spike visible on the frame graph
        Tracy.zoneEnd();
    }

    /**
     * Converts a nanoTime timestamp into simulated GPU ticks.
     *
     * <pre>
     *   ticks = (nanos + GPU_CLOCK_OFFSET) / GPU_PERIOD
     * </pre>
     * The server performs the inverse mapping using the context anchor: {@code cpu = anchorCpu + (ticks - anchorGpu) * period}.
     *
     * @param nanos {@link System#nanoTime()} timestamp.
     * @return GPU time in ticks.
     */
    private static long gpuTicks(long nanos) {
        return (long) ((nanos + GPU_CLOCK_OFFSET) / GPU_PERIOD);
    }

    /**
     * Records a GL-frame query whose timestamp will be submitted on the next frame.
     *
     * @param queryId  ID from gpuZoneBegin/End; -1 (GUI disconnected) is skipped.
     * @param gpuNanos simulated execution timestamp on the GPU in nanoTime scale.
     */
    private static void glQuery(int queryId, long gpuNanos) {
        if (queryId < 0) return;
        GL_PENDING_Q[glPending] = queryId;
        GL_PENDING_T[glPending] = gpuTicks(gpuNanos);
        glPending++;
    }

    /**
     * Submits a compute task from a worker thread; the query result is collected by the "GPU readback" thread.
     *
     * @param durationNs simulated GPU execution duration in nanoseconds.
     */
    private static void submitCompute(long durationNs) {
        final int qb = Tracy.gpuZoneBegin(computeCtx, LOC_GPU_DISPATCH);
        final int qe = Tracy.gpuZoneEnd(computeCtx);
        if (qb < 0 || qe < 0) return;
        synchronized (COMPUTE_LOCK) {
            final long start = Math.max(computeBusyUntil, System.nanoTime() + 200_000);
            computeBusyUntil = start + durationNs;
            if (computeCount + 2 > COMPUTE_Q.length)
                return; // readback fell behind — drop result (server does not wait for it)
            COMPUTE_Q[computeCount] = qb;
            COMPUTE_T[computeCount++] = gpuTicks(start);
            COMPUTE_Q[computeCount] = qe;
            COMPUTE_T[computeCount++] = gpuTicks(start + durationNs);
        }
    }

    /**
     * GPU readback thread: timestamps for worker-thread zones are submitted here (cross-thread scenario).
     */
    private static void gpuReadbackLoop() {
        final int[] q = new int[COMPUTE_Q.length];
        final long[] t = new long[COMPUTE_T.length];
        while (!stop) {
            sleepMs(5);
            final int n;
            synchronized (COMPUTE_LOCK) {
                // Drain only timestamps already reached by the simulated GPU (queue is time-ordered).
                final long ready = gpuTicks(System.nanoTime());
                int k = 0;
                while (k < computeCount && COMPUTE_T[k] <= ready) k++;
                k &= ~1; // keep begin/end pairs complete
                System.arraycopy(COMPUTE_Q, 0, q, 0, k);
                System.arraycopy(COMPUTE_T, 0, t, 0, k);
                System.arraycopy(COMPUTE_Q, k, COMPUTE_Q, 0, computeCount - k);
                System.arraycopy(COMPUTE_T, k, COMPUTE_T, 0, computeCount - k);
                computeCount -= k;
                n = k;
            }
            for (int i = 0; i < n; i++) Tracy.gpuTime(computeCtx, q[i], t[i]);
        }
    }

    private static void recurse(int depth) {
        Tracy.zoneBegin(LOC_RECURSION);
        spin(20_000);
        if (depth > 1) recurse(depth - 1);
        spin(20_000);
        Tracy.zoneEnd();
    }

    /**
     * Worker threads: random-duration jobs and shared counter.
     */
    private static void workerLoop() {
        final ThreadLocalRandom rnd = ThreadLocalRandom.current();
        final StringBuilder text = new StringBuilder(32);
        while (!stop) {
            final long work = 200_000 + rnd.nextLong(2_800_000);
            Tracy.zoneBegin(LOC_JOB);
            text.setLength(0);
            text.append("job ").append(work / 1000).append(" us");
            Tracy.zoneText(text);
            if (work > 2_000_000) {
                Tracy.zoneName("Long job");
                Tracy.zoneColor(0xFF2020);
            }
            spin(work);
            Tracy.zoneEnd();
            submitCompute(100_000 + rnd.nextLong(400_000));
            Tracy.plot(PLOT_JOBS, JOBS_DONE.incrementAndGet());
            sleepMs(1 + rnd.nextInt(3));
        }
    }

    /**
     * Stress test: 50,000 tiny zones back-to-back once per second (exercises ring wrapping and >256 KiB frames).
     */
    private static void burstLoop() {
        long total = 0;
        while (!stop) {
            Tracy.frameMarkStart(FRAME_BURST);
            Tracy.zoneBegin(LOC_BURST_BATCH);
            for (int i = 0; i < 50_000; i++) {
                Tracy.zoneBegin(LOC_BURST);
                Tracy.zoneEnd();
            }
            Tracy.zoneEnd();
            Tracy.frameMarkEnd(FRAME_BURST);
            total += 50_000;
            Tracy.plot(PLOT_BURST, total);
            sleepMs(1000);
        }
    }

    /**
     * Long 5 s zones: ZoneEnd delta exceeds 2^16 + 2^32 ns.
     */
    private static void slowLoop() {
        while (!stop) {
            Tracy.zoneBegin(LOC_SLOW);
            sleepMs(5000);
            Tracy.zoneEnd();
            sleepMs(500);
        }
    }

    /**
     * Non-ASCII UTF-8 characters in thread and zone names on the wire.
     */
    private static void unicodeLoop() {
        while (!stop) {
            Tracy.zoneBegin(LOC_UNICODE);
            spin(1_000_000);
            Tracy.zoneEnd();
            sleepMs(100);
        }
    }

    /**
     * Prints connection state changes once per second.
     */
    private static void statusLoop() {
        boolean wasConnected = false;
        while (!stop) {
            final boolean connected = Tracy.isConnected();
            if (connected != wasConnected) {
                System.out.println(connected ? "[status] GUI connected" : "[status] GUI disconnected");
                wasConnected = connected;
            }
            sleepMs(1000);
        }
    }

    /**
     * Pressing Enter in the console triggers a clean shutdown.
     */
    private static void consoleLoop() {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(System.in))) {
            r.readLine();
        } catch (IOException ignored) {
        }
        System.out.printf("[app] stop requested after %d frames, %d jobs%n", frames, JOBS_DONE.get());
        stop = true;
    }

    // =============================================================================================
    // Utilities
    // =============================================================================================

    /**
     * Busy-waits (simulated work) for the given nanoseconds.
     */
    private static void spin(long nanos) {
        final long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) Thread.onSpinWait();
    }

    private static void sleepMs(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
