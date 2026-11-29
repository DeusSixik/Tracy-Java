package dev.sixik.tracy;

import java.util.Arrays;

/**
 * Независимый эталонный декодер LZ4-блоков для тестов: реализует спецификацию формата
 * (lz4_Block_format.md) и хранит всю историю потока в одном растущем массиве, поэтому совпадения
 * могут ссылаться в предыдущие блоки — как {@code LZ4_decompress_safe_continue} на стороне GUI.
 */
final class Lz4TestDecoder {

    /** Вся распакованная история потока. */
    private byte[] history = new byte[1 << 16];
    /** Длина истории в байтах. */
    private int size;

    /**
     * Декодирует один блок и дописывает результат в историю.
     *
     * @param src     сжатые данные.
     * @param off     начало блока.
     * @param len     длина блока.
     * @param maxOut  максимальный допустимый размер распакованного блока (как {@code TargetFrameSize}).
     * @return смещение начала распакованного блока в {@link #history()}.
     * @throws IllegalStateException при нарушении формата или выходе совпадения за пределы окна 64 КиБ.
     */
    int decodeBlock(byte[] src, int off, int len, int maxOut) {
        final int blockStart = size;
        int lastMatchStart = -1, lastMatchEnd = -1;
        int ip = off;
        final int iend = off + len;
        for (; ; ) {
            final int token = src[ip++] & 0xFF;
            int lit = token >>> 4;
            if (lit == 15) {
                int b;
                do {
                    b = src[ip++] & 0xFF;
                    lit += b;
                } while (b == 255);
            }
            ensure(lit);
            System.arraycopy(src, ip, history, size, lit);
            size += lit;
            ip += lit;
            if (ip == iend) break; // последняя последовательность: только литералы
            final int offset = (src[ip] & 0xFF) | ((src[ip + 1] & 0xFF) << 8);
            ip += 2;
            if (offset == 0 || offset > 65535 || offset > size) throw new IllegalStateException("bad offset " + offset);
            int ml = token & 15;
            if (ml == 15) {
                int b;
                do {
                    b = src[ip++] & 0xFF;
                    ml += b;
                } while (b == 255);
            }
            ml += 4;
            ensure(ml);
            int m = size - offset;
            lastMatchStart = size;
            for (int i = 0; i < ml; i++) history[size++] = history[m++]; // побайтно: совпадения могут перекрываться
            lastMatchEnd = size;
            if (ip > iend) throw new IllegalStateException("overrun");
        }
        if (size - blockStart > maxOut) throw new IllegalStateException("block too large");
        // Ограничения формата (lz4_Block_format.md, "End of block conditions").
        if (lastMatchStart >= 0) {
            if (size - lastMatchEnd < 5) throw new IllegalStateException("last 5 bytes must be literals");
            if (size - lastMatchStart < 12) throw new IllegalStateException("last match must start >= 12 bytes before end");
        }
        return blockStart;
    }

    private void ensure(int extra) {
        if (size + extra > history.length) history = Arrays.copyOf(history, Math.max(history.length * 2, size + extra));
    }

    /** @return массив истории (валидны первые {@link #size()} байт). */
    byte[] history() {
        return history;
    }

    /** @return длина истории в байтах. */
    int size() {
        return size;
    }
}
