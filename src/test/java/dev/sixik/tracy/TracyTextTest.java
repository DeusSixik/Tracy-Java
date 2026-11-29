package dev.sixik.tracy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The allocation-free UTF-8 encoder used for zone texts and messages must produce exactly the bytes of
 * {@code String.getBytes(UTF_8)} (including '?' for lone surrogates), pack them little-endian into ring longs across
 * the wrap-around, and truncate without splitting a code point.
 */
class TracyTextTest {

    /** Encodes through {@link Tracy#writeUtf8} into a small ring starting near its end, then unpacks the bytes. */
    private static byte[] roundTrip(CharSequence s) {
        final long prefix = Tracy.utf8Prefix(s);
        final int chars = (int) (prefix >>> 32);
        final int bytes = (int) prefix;
        final int longs = (bytes + 7) >>> 3;
        final long[] ring = new long[Integer.highestOneBit(Math.max(16, longs * 2)) * 2];
        final int m = ring.length - 1;
        final long at = ring.length - 3; // force wrap-around
        Tracy.writeUtf8(ring, m, at, s, chars);
        final byte[] out = new byte[bytes];
        for (int i = 0; i < bytes; i++) out[i] = (byte) (ring[(int) (at + (i >>> 3)) & m] >>> ((i & 7) << 3));
        return out;
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a", "abcdefgh", "abcdefghi", "привет", "✓€", "😀", "a\uD800b", "\uDC00x",
            "x\uD83D", "mix: ä ✓ 😀 end"})
    void encodesLikeStringGetBytes(String s) {
        assertArrayEquals(s.getBytes(StandardCharsets.UTF_8), roundTrip(s));
    }

    @Test
    void randomStrings_matchStringGetBytes() {
        final Random rnd = new Random(7);
        final char[] pool = {'a', 'Z', '0', ' ', 'é', 'ж', '✓', '€', '\uD83D', '\uDE00', '\uD800', '\uDFFF', '߿', 'ࠀ', '￿'};
        for (int iter = 0; iter < 2000; iter++) {
            final char[] c = new char[rnd.nextInt(40)];
            for (int i = 0; i < c.length; i++) c[i] = pool[rnd.nextInt(pool.length)];
            final String s = new String(c);
            assertArrayEquals(s.getBytes(StandardCharsets.UTF_8), roundTrip(s), () -> "for " + Arrays.toString(c));
        }
    }

    @Test
    void truncation_neverSplitsCodePoints() {
        final String s = "a".repeat(Tracy.MAX_TEXT_BYTES - 1) + "😀tail";
        final long prefix = Tracy.utf8Prefix(s);
        assertEquals(Tracy.MAX_TEXT_BYTES - 1, (int) prefix, "4-byte emoji does not fit and is excluded whole");
        assertEquals(Tracy.MAX_TEXT_BYTES - 1, (int) (prefix >>> 32));
        assertArrayEquals(s.substring(0, Tracy.MAX_TEXT_BYTES - 1).getBytes(StandardCharsets.UTF_8), roundTrip(s));

        final String exact = "ж".repeat(Tracy.MAX_TEXT_BYTES); // 2 bytes each
        assertEquals((Tracy.MAX_TEXT_BYTES / 2) * 2, (int) Tracy.utf8Prefix(exact));
    }

    @Test
    void recordLength_variableTextRecords() {
        assertEquals(1, Tracy.recordLength(Tracy.EV_ZONE_TEXT, 0));
        assertEquals(2, Tracy.recordLength(Tracy.EV_ZONE_TEXT, 1));
        assertEquals(2, Tracy.recordLength(Tracy.EV_ZONE_NAME, 8));
        assertEquals(3, Tracy.recordLength(Tracy.EV_ZONE_NAME, 9));
        assertEquals(3 + 2, Tracy.recordLength(Tracy.EV_MESSAGE, 16));
        assertEquals(Tracy.REC_PLOT, Tracy.recordLength(Tracy.EV_MESSAGE_LITERAL, 12345));
        assertEquals(1, Tracy.recordLength(Tracy.EV_ZONE_COLOR, 0xFFFFFF));
    }
}
