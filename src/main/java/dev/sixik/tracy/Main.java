package dev.sixik.tracy;

/**
 * Demo that simulates a ~60 FPS game loop with nested zones and plots.
 * Run it, then connect from Tracy GUI v0.15.0 to {@code 127.0.0.1:8086}.
 */
public final class Main {

    private Main() {
    }

    /**
     * Source location for the frame zone.
     */
    private static final int LOC_FRAME = Tracy.registerLocation("Frame", "Main.main", "Main.java", 30, 0x4060FF);
    /**
     * Source location for the logic update zone.
     */
    private static final int LOC_UPDATE = Tracy.registerLocation("Update", "Main.update", "Main.java", 50, 0x40C040);
    /**
     * Source location for the physics sub-zone inside update.
     */
    private static final int LOC_PHYSICS = Tracy.registerLocation(null, "Main.physics", "Main.java", 60, 0xC08040);
    /**
     * Source location for the render zone.
     */
    private static final int LOC_RENDER = Tracy.registerLocation("Render", "Main.render", "Main.java", 70, 0xC04040);
    /**
     * Frame time plot ID (pre-registered to bypass identity lookup on the hot path).
     */
    private static final int PLOT_FRAME_MS = Tracy.registerPlot("Frame time, ms");

    /**
     * Demo entry point.
     *
     * @param args unused.
     * @throws InterruptedException if the thread is interrupted while sleeping.
     */
    public static void main(String[] args) throws InterruptedException {
        Tracy.start(8086);
        System.out.println("Tracy client listening on port 8086. Connect with Tracy GUI v0.15.0.");
        long frame = 0;
        for (; ; ) {
            final long t0 = System.nanoTime();
            Tracy.zoneBegin(LOC_FRAME);
            update(frame);
            render();
            Tracy.zoneEnd();
            Tracy.plot("Frame index", frame);
            Tracy.plot(PLOT_FRAME_MS, (System.nanoTime() - t0) / 1e6);
            Tracy.frameMark();
            frame++;
            Thread.sleep(16);
        }
    }

    private static void update(long frame) {
        Tracy.zoneBegin(LOC_UPDATE);
        spin(1_000_000 + (frame % 30) * 50_000);
        Tracy.zoneBegin(LOC_PHYSICS);
        spin(500_000);
        Tracy.zoneEnd();
        Tracy.plot("Sine", Math.sin(frame * 0.05));
        Tracy.zoneEnd();
    }

    private static void render() {
        Tracy.zoneBegin(LOC_RENDER);
        spin(2_000_000);
        Tracy.zoneEnd();
    }

    /**
     * Busy-waits for the given number of nanoseconds (simulated workload).
     */
    private static void spin(long nanos) {
        final long end = System.nanoTime() + nanos;
        while (System.nanoTime() < end) Thread.onSpinWait();
    }
}
