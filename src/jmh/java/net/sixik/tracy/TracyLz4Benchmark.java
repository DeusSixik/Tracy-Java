package net.sixik.tracy;

import org.openjdk.jmh.annotations.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Пропускная способность {@link TracyLz4#compressContinue} на реалистичном кадре потока событий:
 * 256 КиБ из чередующихся ZoneBegin16/ZoneEnd16 с «шумными» дельтами времени и несколькими локациями.
 * Именно эта функция ограничивает, сколько событий в секунду может отправить единственный worker.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class TracyLz4Benchmark {

    private final byte[] buf = new byte[TracyWorker.BUFFER_SIZE];
    private final int[] table = new int[TracyLz4.HASH_TABLE_SIZE];
    private final byte[] out = new byte[TracyLz4.compressBound(TracyProtocol.TARGET_FRAME_SIZE) + TracyLz4.DST_SLACK];
    /** Длина подготовленного кадра, байт. */
    private int frameLen;

    @Setup(Level.Trial)
    public void setup() {
        final ByteBuffer b = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        final Random rnd = new Random(1);
        int p = TracyWorker.WINDOW; // перед кадром — 64 КиБ истории такого же содержания
        int p0 = 0;
        while (p0 < TracyWorker.WINDOW + TracyProtocol.TARGET_FRAME_SIZE - 16) {
            b.put(p0, TracyProtocol.QT_ZONE_BEGIN16);
            b.putShort(p0 + 1, (short) (100 + rnd.nextInt(400)));
            b.putLong(p0 + 3, 1 + rnd.nextInt(8));
            b.put(p0 + 11, TracyProtocol.QT_ZONE_END16);
            b.putShort(p0 + 12, (short) (50 + rnd.nextInt(2000)));
            p0 += 14;
        }
        frameLen = p0 - p;
    }

    /** Сжатие одного кадра (~256 КиБ) с 64 КиБ истории; score × 256 КиБ = байт/с. */
    @Benchmark
    public int compressFrame() {
        TracyLz4.reset(table);
        // История должна быть в хэш-таблице, как в настоящем потоке: прогоняем 64 КиБ перед кадром.
        TracyLz4.compressContinue(buf, 0, TracyWorker.WINDOW, table, out, 0);
        return TracyLz4.compressContinue(buf, TracyWorker.WINDOW, frameLen, table, out, 0);
    }
}
