package dev.sixik.tracy;

import org.openjdk.jmh.annotations.*;

import java.util.concurrent.TimeUnit;

/**
 * Микробенчмарк горячего пути: стоимость записи события без сети и LZ4.
 *
 * <p>Состояние «GUI подключён» имитируется флагом подключения, а фоновый «дренажник» каждые ~20 мкс
 * освобождает кольца — так ведёт себя загруженный {@link TracyWorker} (между проходами он кодирует и
 * сжимает пачку событий). Старая реализация ({@link LegacyHotPath}) и новая измеряются в одном прогоне.
 *
 * <p>Запуск: {@code ./gradlew jmh}; профиль {@code gc} подтверждает {@code gc.alloc.rate.norm ≈ 0 B/op}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
// Large ring: a full 512 KiB ring would make the producer wait whenever the OS deschedules the drainer for a few ms,
// and JMH would measure that wait (see Tracy.stallCount()) instead of the cost of writing an event.
@Fork(value = 2, jvmArgsAppend = "-Dtracy.ringSlots=4194304")
@State(Scope.Benchmark)
public class TracyHotPathBenchmark {

    private static final int LOC = Tracy.registerLocation("bench", "TracyHotPathBenchmark.zone", "TracyHotPathBenchmark.java", 1, 0);
    /** Имя графика — литерал, поэтому identity-кэш всегда попадает. */
    private static final String PLOT_NAME = "bench plot";
    private static final int PLOT_ID = Tracy.registerPlot("bench plot id");
    /** GPU-контекст, привязанный к потоку: query выдаются обычным инкрементом. */
    private static final int GPU_BOUND = Tracy.gpuContext("bench GL", Tracy.GPU_OPENGL, 0L, 1.0f, true);
    /** Общий GPU-контекст: query выдаются атомарным getAndAdd. */
    private static final int GPU_SHARED = Tracy.gpuContext("bench Vk", Tracy.GPU_VULKAN, 0L, 1.0f, false);
    /** Pre-registered message for {@link Tracy#messageLiteral}. */
    private static final int MSG = Tracy.registerMessage("bench literal message");
    /** Discontinuous frame set. */
    private static final int FRAME = Tracy.registerFrame("bench frames");
    /** 22-char ASCII message, a typical short log line. */
    private static final String TEXT = "entity 1234 spawned ok";
    /** Reused builder: the formatted-message pattern from the docs. */
    private final StringBuilder sb = new StringBuilder(64);

    private Thread drainer;
    private volatile boolean stop;

    /** Значение для графиков (не константа, чтобы JIT не свернул вызов). */
    private long value = 12345;

    @Setup(Level.Trial)
    public void setup() {
        Tracy.connection = Integer.MAX_VALUE;
        LegacyHotPath.connection = Integer.MAX_VALUE;
        stop = false;
        drainer = new Thread(() -> {
            while (!stop) {
                final Tracy.ThreadBuf[] ts = Tracy.threads;
                final int n = Tracy.threadCount;
                for (int i = 0; i < n; i++) Tracy.TAIL.setRelease(ts[i], (long) Tracy.HEAD.getAcquire(ts[i]));
                LegacyHotPath.drainAll();
                // Активное ожидание вместо parkNanos: на Windows parkNanos(50 мкс) спит ~1 мс, кольцо
                // переполняется, и бенчмарк меряет backpressure, а не стоимость записи.
                final long until = System.nanoTime() + 20_000L;
                while (System.nanoTime() < until) Thread.onSpinWait();
            }
        }, "bench-drainer");
        drainer.setDaemon(true);
        drainer.start();
    }

    @TearDown(Level.Trial)
    public void tearDown() throws InterruptedException {
        stop = true;
        drainer.join();
        // Non-zero means some iterations measured waiting for the drainer, not the cost of writing an event.
        System.out.printf("%n[tracy] ring stalls: %d (%.3f ms)%n", Tracy.stallCount(), Tracy.stallNanos() / 1e6);
        Tracy.connection = 0;
        LegacyHotPath.connection = 0;
    }

    /** Новая реализация: пара zoneBegin/zoneEnd при подключённом GUI. */
    @Benchmark
    public int zoneBeginEnd_new() {
        Tracy.zoneBegin(LOC);
        Tracy.zoneEnd();
        return LOC;
    }

    /** Первая версия: пара zoneBegin/zoneEnd при подключённом GUI. */
    @Benchmark
    public int zoneBeginEnd_legacy() {
        LegacyHotPath.zoneBegin(LOC);
        LegacyHotPath.zoneEnd();
        return LOC;
    }

    @Benchmark
    public int frameMark() {
        Tracy.frameMark();
        return LOC;
    }

    /** plot(String, long): identity-поиск имени + запись. */
    @Benchmark
    public long plotByName() {
        Tracy.plot(PLOT_NAME, value);
        return value;
    }

    /** plot(int, long): без поиска имени. */
    @Benchmark
    public long plotById() {
        Tracy.plot(PLOT_ID, value);
        return value;
    }

    /** Полный цикл GPU-зоны в привязанном к потоку контексте: begin + end + два gpuTime (4 записи, 2 nanoTime). */
    @Benchmark
    public int gpuZone_threadBound() {
        final int qb = Tracy.gpuZoneBegin(GPU_BOUND, LOC);
        final int qe = Tracy.gpuZoneEnd(GPU_BOUND);
        Tracy.gpuTime(GPU_BOUND, qb, value);
        Tracy.gpuTime(GPU_BOUND, qe, value + 1);
        return qe;
    }

    /** То же в общем контексте (атомарный счётчик query). */
    @Benchmark
    public int gpuZone_shared() {
        final int qb = Tracy.gpuZoneBegin(GPU_SHARED, LOC);
        final int qe = Tracy.gpuZoneEnd(GPU_SHARED);
        Tracy.gpuTime(GPU_SHARED, qb, value);
        Tracy.gpuTime(GPU_SHARED, qe, value + 1);
        return qe;
    }

    /** Text message: UTF-8 copy of a 22-char string into the ring (5 longs). */
    @Benchmark
    public int message_text() {
        Tracy.message(TEXT);
        return MSG;
    }

    /** Formatted message: StringBuilder reuse + append(long) + copy, still allocation-free. */
    @Benchmark
    public int message_formatted() {
        sb.setLength(0);
        sb.append("frame ").append(value).append(" done");
        Tracy.message(sb);
        return sb.length();
    }

    /** Pre-registered message: fixed 3-long record, no text copy. */
    @Benchmark
    public int message_literal() {
        Tracy.messageLiteral(MSG);
        return MSG;
    }

    /** Zone with text and value: begin + zoneText + zoneValue + end. */
    @Benchmark
    public int zone_withTextAndValue() {
        Tracy.zoneBegin(LOC);
        Tracy.zoneText(TEXT);
        Tracy.zoneValue(value);
        Tracy.zoneEnd();
        return LOC;
    }

    /** Discontinuous frame: frameMarkStart + frameMarkEnd. */
    @Benchmark
    public int frame_startEnd() {
        Tracy.frameMarkStart(FRAME);
        Tracy.frameMarkEnd(FRAME);
        return FRAME;
    }

    /** Нижняя граница: пара zone-событий не может стоить меньше двух вызовов System.nanoTime(). */
    @Benchmark
    public long baseline_twoNanoTime() {
        return System.nanoTime() + System.nanoTime();
    }
}
