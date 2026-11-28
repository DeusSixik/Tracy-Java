package net.sixik.tracy;

import org.openjdk.jmh.annotations.*;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;

/**
 * Сквозной бенчмарк: настоящий {@link TracyWorker} (перекодирование, LZ4, TCP) и фейковый GUI,
 * который делает handshake и вычитывает сокет. Показывает устойчивую пропускную способность
 * системы целиком: если worker не успевает, производители упираются в backpressure, и это видно в цифрах.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
@State(Scope.Benchmark)
public class TracyEndToEndBenchmark {

    private static final int LOC = Tracy.registerLocation("e2e", "TracyEndToEndBenchmark.zone", "TracyEndToEndBenchmark.java", 1, 0);

    private Socket gui;
    private Thread reader;
    /** Сколько байт сжатого потока прочитал фейковый GUI. */
    private volatile long bytesRead;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        final int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Tracy.start(port);
        gui = new Socket("127.0.0.1", port);
        final OutputStream out = gui.getOutputStream();
        final ByteBuffer hs = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        hs.put(TracyProtocol.HANDSHAKE_SHIBBOLETH).putInt(TracyProtocol.PROTOCOL_VERSION);
        out.write(hs.array());
        out.flush();
        final InputStream in = gui.getInputStream();
        reader = new Thread(() -> {
            final byte[] buf = new byte[1 << 20];
            long total = 0;
            try {
                int n;
                while ((n = in.read(buf)) > 0) bytesRead = total += n;
            } catch (Exception ignored) {
            }
        }, "fake-gui");
        reader.setDaemon(true);
        reader.start();
        while (!Tracy.isConnected()) Thread.onSpinWait();
    }

    @TearDown(Level.Trial)
    public void tearDown() throws Exception {
        gui.close();   // разрыв: worker вернётся к ожиданию подключения
        Tracy.shutdown();
    }

    /** Пары zoneBegin/zoneEnd из одного потока, в микросекунду. */
    @Benchmark
    @Threads(1)
    public int zoneBeginEnd_1thread() {
        Tracy.zoneBegin(LOC);
        Tracy.zoneEnd();
        return LOC;
    }

    /** Пары zoneBegin/zoneEnd из четырёх потоков одновременно (суммарно), в микросекунду. */
    @Benchmark
    @Threads(4)
    public int zoneBeginEnd_4threads() {
        Tracy.zoneBegin(LOC);
        Tracy.zoneEnd();
        return LOC;
    }
}
