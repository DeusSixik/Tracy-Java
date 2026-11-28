package net.sixik.tracy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class TracyLz4Test {

    /**
     * Сжимает последовательность чанков так же, как {@link TracyWorker} (общий буфер-окно + слайд),
     * распаковывает независимым декодером и сверяет поток побайтно.
     */
    private static void roundTripStream(byte[][] chunks) {
        final byte[] buf = new byte[TracyWorker.BUFFER_SIZE];
        final int[] table = new int[TracyLz4.HASH_TABLE_SIZE];
        TracyLz4.reset(table);
        final byte[] out = new byte[TracyLz4.compressBound(TracyProtocol.TARGET_FRAME_SIZE) + TracyLz4.DST_SLACK];
        final Lz4TestDecoder dec = new Lz4TestDecoder();
        int pos = 0;
        int expectedTotal = 0;
        for (byte[] chunk : chunks) {
            System.arraycopy(chunk, 0, buf, pos, chunk.length);
            final int c = TracyLz4.compressContinue(buf, pos, chunk.length, table, out, 0);
            assertTrue(c <= TracyLz4.compressBound(chunk.length), "compressed size exceeds bound");
            final int at = dec.decodeBlock(out, 0, c, TracyProtocol.TARGET_FRAME_SIZE);
            assertArrayEquals(chunk, Arrays.copyOfRange(dec.history(), at, at + chunk.length));
            pos += chunk.length;
            expectedTotal += chunk.length;
            if (pos > TracyWorker.BUFFER_SIZE - TracyProtocol.TARGET_FRAME_SIZE) {
                final int delta = pos - TracyWorker.WINDOW;
                System.arraycopy(buf, delta, buf, 0, TracyWorker.WINDOW);
                TracyLz4.rebase(table, delta);
                pos = TracyWorker.WINDOW;
            }
        }
        assertEquals(expectedTotal, dec.size());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 4, 5, 12, 13, 14, 15, 16, 19, 100, 4096, 65536, TracyProtocol.TARGET_FRAME_SIZE})
    void compressContinue_singleBlockOfVariousSizes_roundTrips(int size) {
        final Random rnd = new Random(size);
        final byte[] data = new byte[size];
        for (int i = 0; i < size; i++) data[i] = (byte) (rnd.nextInt(4) + 'a'); // хорошо сжимаемые данные
        roundTripStream(new byte[][]{data});
    }

    @Test
    void compressContinue_incompressibleRandomData_roundTripsWithinBound() {
        final Random rnd = new Random(1);
        final byte[] data = new byte[TracyProtocol.TARGET_FRAME_SIZE];
        rnd.nextBytes(data);
        roundTripStream(new byte[][]{data});
    }

    @Test
    void compressContinue_longRunsOfSameByte_encodesLongMatchAndLiteralLengths() {
        final byte[] data = new byte[200_000];
        Arrays.fill(data, (byte) 7);
        data[0] = 1;
        roundTripStream(new byte[][]{data});
    }

    @Test
    void compressContinue_repeatedChunk_referencesPreviousChunkHistory() {
        final Random rnd = new Random(42);
        final byte[] chunk = new byte[10_000];
        rnd.nextBytes(chunk);
        final byte[] buf = new byte[TracyWorker.BUFFER_SIZE];
        final int[] table = new int[TracyLz4.HASH_TABLE_SIZE];
        TracyLz4.reset(table);
        final byte[] out = new byte[TracyLz4.compressBound(chunk.length) + TracyLz4.DST_SLACK];
        System.arraycopy(chunk, 0, buf, 0, chunk.length);
        final int first = TracyLz4.compressContinue(buf, 0, chunk.length, table, out, 0);
        System.arraycopy(chunk, 0, buf, chunk.length, chunk.length);
        final int second = TracyLz4.compressContinue(buf, chunk.length, chunk.length, table, out, 0);
        // Случайные данные несжимаемы сами по себе; второй чанк сжимается только за счёт словаря истории.
        assertTrue(first > chunk.length, "random chunk must not compress alone");
        assertTrue(second < 100, "second chunk must be encoded as match into history, got " + second);
        roundTripStream(new byte[][]{chunk, chunk, chunk});
    }

    @Test
    void compressContinue_manyChunksAcrossWindowSlides_streamStaysConsistent() {
        final Random rnd = new Random(7);
        final byte[][] chunks = new byte[200][];
        final byte[] dictionary = new byte[50_000];
        rnd.nextBytes(dictionary);
        for (int i = 0; i < chunks.length; i++) {
            final int len = 1 + rnd.nextInt(TracyProtocol.TARGET_FRAME_SIZE);
            final byte[] c = new byte[len];
            // Смесь повторов из «словаря» (дальние совпадения через границы чанков) и шума.
            for (int p = 0; p < len; ) {
                final int run = Math.min(len - p, 1 + rnd.nextInt(300));
                if (rnd.nextBoolean()) System.arraycopy(dictionary, rnd.nextInt(dictionary.length - 300), c, p, run);
                else for (int k = 0; k < run; k++) c[p + k] = (byte) rnd.nextInt(256);
                p += run;
            }
            chunks[i] = c;
        }
        roundTripStream(chunks);
    }

    @Test
    void rebase_entriesBeforeDelta_becomeEmpty() {
        final int[] t = {-1, 0, 99, 100, 150};
        TracyLz4.rebase(t, 100);
        assertArrayEquals(new int[]{-1, -1, -1, 0, 50}, t);
    }

    @Test
    void compressBound_matchesTracyFormula() {
        // Lz4CompressBound(262144) = 262144 + 1028 + 16
        assertEquals(263188, TracyLz4.compressBound(TracyProtocol.TARGET_FRAME_SIZE));
        assertEquals(TracyProtocol.LZ4_SIZE, TracyLz4.compressBound(TracyProtocol.TARGET_FRAME_SIZE));
    }
}
