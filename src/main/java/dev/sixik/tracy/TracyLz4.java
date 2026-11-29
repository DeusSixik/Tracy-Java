package dev.sixik.tracy;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Pure-Java port of {@code LZ4_compress_fast_continue} (acceleration = 1, {@code tableType = byU32},
 * {@code dictDirective = withPrefix64k}) from {@code public/common/tracy_lz4.cpp}.
 *
 * <p>Stream state consists solely of an {@code int[]} hash table and the history buffer itself: this
 * class holds no instance fields. Streaming works by placing each input block in the same {@code byte[]}
 * immediately after already-sent data so matches can reference up to 65535 bytes back into previous
 * chunks. This mirrors {@code LZ4_decompress_safe_continue} on the GUI side, where each block is
 * decoded using the previously decompressed prefix.
 *
 * <p>Caller invariants:
 * <ul>
 *   <li>hash table entries store absolute buffer indices; {@code -1} means empty;</li>
 *   <li>buffer bytes {@code [0, src)} hold valid stream history (everything already sent over TCP);</li>
 *   <li>when sliding the window (copying the last 64 KiB to the front of the buffer), the table
 *       must be rebased via {@link #rebase(int[], int)} — equivalent to {@code LZ4_saveDict}.</li>
 * </ul>
 */
final class TracyLz4 {

    private TracyLz4() {
    }

    /**
     * {@code LZ4_HASHLOG = LZ4_MEMORY_USAGE(14) - 2}: log2 of the hash table slot count.
     */
    static final int HASH_LOG = 12;
    /**
     * Hash table slot count (4096 × int = 16 KiB, matching {@code LZ4_stream_t}).
     */
    static final int HASH_TABLE_SIZE = 1 << HASH_LOG;

    /**
     * Minimum match length in bytes.
     */
    private static final int MINMATCH = 4;
    /**
     * The last match must start at least 12 bytes before the end of the block (LZ4 format).
     */
    private static final int MFLIMIT = 12;
    /**
     * The trailing 5 bytes of a block are always emitted as literals (LZ4 format).
     */
    private static final int LASTLITERALS = 5;
    /**
     * Blocks shorter than 13 bytes are encoded as literals only.
     */
    private static final int MIN_LENGTH = MFLIMIT + 1;
    /**
     * Search step growth rate on incompressible data ({@code LZ4_skipTrigger}).
     */
    private static final int SKIP_TRIGGER = 6;
    /**
     * Maximum match distance ({@code LZ4_DISTANCE_MAX}) in bytes.
     */
    static final int DISTANCE_MAX = 65535;
    private static final int ML_BITS = 4;
    private static final int ML_MASK = (1 << ML_BITS) - 1;
    private static final int RUN_MASK = (1 << (8 - ML_BITS)) - 1;

    /**
     * {@code prime5bytes} from {@code LZ4_hash5}.
     */
    private static final long PRIME_5_BYTES = 889523592379L;

    private static final VarHandle I32 = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle I64 = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    /**
     * Extra tail room in the output buffer: {@link #wildCopy8} may write up to 7 bytes past the end
     * of a literal run (like {@code LZ4_wildCopy8} in C). Output buffers must provide at least
     * {@code compressBound(len) + DST_SLACK} bytes.
     */
    static final int DST_SLACK = 16;

    /**
     * Copies {@code len} bytes in 8-byte chunks ({@code LZ4_wildCopy8}): may read and write up to
     * 7 bytes past {@code len}. For short literals this is much faster than {@link System#arraycopy},
     * which pays a noticeable fixed call overhead. Safe because overruns either land in the reserved
     * {@link #DST_SLACK} tail or get overwritten by subsequent output, while reads stay within
     * {@code iend - 4} (mid-block literals end no later than {@code mflimitPlusOne}).
     */
    private static void wildCopy8(byte[] src, int s, byte[] dst, int d, int len) {
        final int end = d + len;
        do {
            I64.set(dst, d, (long) I64.get(src, s));
            d += 8;
            s += 8;
        } while (d < end);
    }

    /**
     * Computes the worst-case compressed block size ({@code Lz4CompressBound} in TracyProtocol.hpp).
     *
     * <pre>
     *   bound = n + n / 255 + 16
     * </pre>
     *
     * @param inputSize input size {@code n} in bytes, &ge; 0.
     * @return maximum possible compressed output size in bytes.
     */
    static int compressBound(int inputSize) {
        return inputSize + inputSize / 255 + 16;
    }

    /**
     * Resets the stream state (equivalent to {@code LZ4_resetStream}), discarding history.
     *
     * @param hashTable hash table of length {@link #HASH_TABLE_SIZE}.
     */
    static void reset(int[] hashTable) {
        Arrays.fill(hashTable, -1);
    }

    /**
     * Rebases hash table indices after sliding the history window back to the start of the buffer.
     *
     * <pre>
     *   idx' = idx - delta,  if idx - delta &ge; 0;  otherwise -1 (position fell out of window)
     * </pre>
     *
     * @param hashTable hash table of length {@link #HASH_TABLE_SIZE}.
     * @param delta     number of bytes the history shifted toward index 0, &gt; 0.
     */
    static void rebase(int[] hashTable, int delta) {
        for (int i = 0; i < hashTable.length; i++) {
            int v = hashTable[i] - delta;
            hashTable[i] = v < 0 ? -1 : v;
        }
    }

    /**
     * 5-byte multiplicative hash ({@code LZ4_hash5}, used by LZ4 on 64-bit platforms).
     *
     * <pre>
     *   h = ((seq &lt;&lt; 24) * prime5bytes) &gt;&gt;&gt; (64 - HASH_LOG)
     * </pre>
     * where {@code seq} is 8 little-endian bytes at offset {@code p}; shifting left by 24 keeps the low 5 bytes.
     *
     * @param buf buffer with at least 8 readable bytes starting at {@code p}.
     * @param p   buffer offset.
     * @return slot index in [0, {@link #HASH_TABLE_SIZE}).
     */
    private static int hash(byte[] buf, int p) {
        long seq = (long) I64.get(buf, p);
        return (int) (((seq << 24) * PRIME_5_BYTES) >>> (64 - HASH_LOG));
    }

    /**
     * Counts the common prefix length of two sequences ({@code LZ4_count}).
     *
     * @param buf   buffer.
     * @param in    current input position.
     * @param match match candidate position ({@code match < in}).
     * @param limit exclusive upper bound for {@code in}.
     * @return number of matching bytes.
     */
    private static int count(byte[] buf, int in, int match, int limit) {
        int start = in;
        while (in <= limit - 8) {
            long diff = (long) I64.get(buf, in) ^ (long) I64.get(buf, match);
            if (diff != 0) {
                // Little-endian: the first differing byte corresponds to the lowest nonzero XOR byte.
                return in - start + (Long.numberOfTrailingZeros(diff) >>> 3);
            }
            in += 8;
            match += 8;
        }
        while (in < limit && buf[in] == buf[match]) {
            in++;
            match++;
        }
        return in - start;
    }

    /**
     * Compresses block {@code buf[src, src+len)} as a continuation of an LZ4 stream.
     *
     * <p>Matches are searched across {@code [max(0, cur - 65535), cur)}, allowing back-references into
     * previous blocks compressed earlier with the same hash table.
     *
     * @param buf       buffer containing stream history followed by the input block.
     * @param src       start offset of the input block in {@code buf}.
     * @param len       block length, 1..{@link TracyProtocol#TARGET_FRAME_SIZE}.
     * @param hashTable stream state (see {@link #reset(int[])}).
     * @param dst       destination buffer with at least {@code compressBound(len) + DST_SLACK} bytes from {@code dstOff}.
     * @param dstOff    write offset in {@code dst}.
     * @return compressed block size in bytes.
     */
    static int compressContinue(byte[] buf, int src, int len, int[] hashTable, byte[] dst, int dstOff) {
        final int iend = src + len;
        // Bitmasking lets C2 prove array bounds and elide the range check (hash() already yields [0, 4096)).
        final int hm = hashTable.length - 1;
        int ip = src;
        int anchor = src;
        int op = dstOff;

        if (len >= MIN_LENGTH) {
            final int mflimitPlusOne = iend - MFLIMIT + 1;
            final int matchlimit = iend - LASTLITERALS;

            hashTable[hash(buf, ip) & hm] = ip;
            ip++;
            int forwardH = hash(buf, ip);

            mainLoop:
            for (; ; ) {
                int match;
                int token;

                // Phase 1: search for a match with an accelerating step (skip trigger).
                {
                    int forwardIp = ip;
                    int step = 1;
                    int searchMatchNb = 1 << SKIP_TRIGGER;
                    for (; ; ) {
                        final int h = forwardH;
                        final int current = forwardIp;
                        match = hashTable[h & hm];
                        ip = forwardIp;
                        forwardIp += step;
                        step = searchMatchNb++ >>> SKIP_TRIGGER;
                        if (forwardIp > mflimitPlusOne) break mainLoop;
                        forwardH = hash(buf, forwardIp);
                        hashTable[h & hm] = current;
                        if (match < 0 || match + DISTANCE_MAX < current) continue;
                        if ((int) I32.get(buf, match) == (int) I32.get(buf, ip)) break;
                    }
                }

                // Phase 2: expand the match backward (catch up).
                while (ip > anchor && match > 0 && buf[ip - 1] == buf[match - 1]) {
                    ip--;
                    match--;
                }

                // Literals.
                {
                    final int litLength = ip - anchor;
                    token = op++;
                    if (litLength >= RUN_MASK) {
                        int l = litLength - RUN_MASK;
                        dst[token] = (byte) (RUN_MASK << ML_BITS);
                        for (; l >= 255; l -= 255) dst[op++] = (byte) 255;
                        dst[op++] = (byte) l;
                    } else {
                        dst[token] = (byte) (litLength << ML_BITS);
                    }
                    if (litLength > 0) wildCopy8(buf, anchor, dst, op, litLength);
                    op += litLength;
                }

                // Phase 3: offset + match length, then probe the next position for chained matches.
                for (; ; ) {
                    final int offset = ip - match;
                    dst[op++] = (byte) offset;
                    dst[op++] = (byte) (offset >>> 8);

                    int matchCode = count(buf, ip + MINMATCH, match + MINMATCH, matchlimit);
                    ip += matchCode + MINMATCH;
                    if (matchCode >= ML_MASK) {
                        dst[token] = (byte) (dst[token] + ML_MASK);
                        matchCode -= ML_MASK;
                        for (; matchCode >= 510; matchCode -= 510) {
                            dst[op++] = (byte) 255;
                            dst[op++] = (byte) 255;
                        }
                        if (matchCode >= 255) {
                            matchCode -= 255;
                            dst[op++] = (byte) 255;
                        }
                        dst[op++] = (byte) matchCode;
                    } else {
                        dst[token] = (byte) (dst[token] + matchCode);
                    }

                    anchor = ip;
                    if (ip >= mflimitPlusOne) break mainLoop;

                    hashTable[hash(buf, ip - 2) & hm] = ip - 2;

                    final int h = hash(buf, ip);
                    match = hashTable[h & hm];
                    hashTable[h & hm] = ip;
                    if (match >= 0 && match + DISTANCE_MAX >= ip
                            && (int) I32.get(buf, match) == (int) I32.get(buf, ip)) {
                        token = op++;
                        dst[token] = 0;
                        continue;
                    }
                    break;
                }
                forwardH = hash(buf, ++ip);
            }
        }

        // Trailing literals.
        final int lastRun = iend - anchor;
        if (lastRun >= RUN_MASK) {
            int acc = lastRun - RUN_MASK;
            dst[op++] = (byte) (RUN_MASK << ML_BITS);
            for (; acc >= 255; acc -= 255) dst[op++] = (byte) 255;
            dst[op++] = (byte) acc;
        } else {
            dst[op++] = (byte) (lastRun << ML_BITS);
        }
        System.arraycopy(buf, anchor, dst, op, lastRun);
        op += lastRun;
        return op - dstOff;
    }
}
