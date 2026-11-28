package net.sixik.tracy;

import org.openjdk.jmh.annotations.*;

import java.util.concurrent.TimeUnit;

/**
 * Стоимость инструментирования, когда GUI не подключён (типичный режим в продакшене): должна быть
 * на уровне одного volatile-чтения.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Benchmark)
public class TracyDisconnectedBenchmark {

    private static final int LOC = Tracy.registerLocation("bench", "TracyDisconnectedBenchmark.zone", "TracyDisconnectedBenchmark.java", 1, 0);

    @Setup(Level.Trial)
    public void setup() {
        Tracy.connection = 0;
        LegacyHotPath.connection = 0;
    }

    @Benchmark
    public int zoneBeginEnd_new() {
        Tracy.zoneBegin(LOC);
        Tracy.zoneEnd();
        return LOC;
    }

    @Benchmark
    public int zoneBeginEnd_legacy() {
        LegacyHotPath.zoneBegin(LOC);
        LegacyHotPath.zoneEnd();
        return LOC;
    }

    @Benchmark
    public long plotByName_new() {
        Tracy.plot("bench plot", 1L);
        return LOC;
    }
}
