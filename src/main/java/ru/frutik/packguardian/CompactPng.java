package ru.frutik.packguardian;

import java.nio.ByteBuffer;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** Refilter a bounded RGB(A) image. No conversion through a color model, including transparent pixels. */
final class CompactPng {
    private static final long SIGNATURE = 0x89504e470d0a1a0aL;
    private static final int IHDR = 0x49484452, IDAT = 0x49444154, IEND = 0x49454e44;
    private static final int MAX_RAW = 2 * 1024 * 1024;
    // A folder full of tiny, highly compressed PNGs must not trigger unbounded pixel work.
    private int remaining = 64 * 1024 * 1024;

    byte[] optimize(byte[] png) {
        if (png.length < 58 || remaining <= 0) return png;
        var in = ByteBuffer.wrap(png);
        if (in.getLong() != SIGNATURE || in.getInt() != 13 || in.getInt() != IHDR) return png;
        int w = in.getInt(), h = in.getInt();
        if (w < 1 || h < 1 || w > 16384 || h > 16384 || in.get() != 8) return png;
        int channels = switch (in.get()) { case 2 -> 3; case 6 -> 4; default -> 0; };
        if (channels == 0 || in.get() != 0 || in.get() != 0 || in.get() != 0) return png;
        int stride = w * channels + 1;
        if ((long) stride * h > Math.min(MAX_RAW, remaining)) return png;

        // Only contiguous IDAT chunks change. Preserve metadata verbatim and skip APNG.
        int start = -1, end = -1;
        var crc = new CRC32();
        for (int pos = 8; ; ) {
            if (png.length - pos < 12) return png;
            int len = in.getInt(pos), type = in.getInt(pos + 4);
            if (len < 0 || len > png.length - pos - 12) return png;
            crc.reset();
            crc.update(png, pos + 4, len + 4);
            if ((int) crc.getValue() != in.getInt(pos + 8 + len)) return png;
            if (type == IDAT) {
                if (start < 0) start = pos;
                else if (pos != end) return png;
                end = pos + 12 + len;
            } else if (type == IEND) {
                if (len != 0 || pos + 12 != png.length || start < 0) return png;
                break;
            } else if (pos != 8 && ((type & 0x20000000) == 0
                    || type == 0x6163544c || type == 0x6663544c || type == 0x66644154)) return png;
            pos += 12 + len;
        }
        remaining -= stride * h;
        byte[] raw = new byte[stride * h];
        Inflater inflater = new Inflater();
        try {
            int n = 0;
            for (int pos = start; pos < end; ) {
                int len = in.getInt(pos);
                if (len > 0) {
                    if (inflater.finished()) return png;
                    inflater.setInput(png, pos + 8, len);
                    n += inflater.inflate(raw, n, raw.length - n);
                    if (inflater.getRemaining() != 0) return png;
                }
                pos += 12 + len;
            }
            if (!inflater.finished() || n != raw.length) return png;
        } catch (DataFormatException badData) {
            return png;
        } finally { inflater.end(); }

        // Undo each original filter once, before trying alternative row predictors.
        for (int row = 0; row < raw.length; row += stride) {
            int filter = raw[row] & 255;
            if (filter > 4) return png;
            if (filter != 0) for (int i = row + 1; i < row + stride; i++)
                raw[i] += predict(raw, row, i, stride, channels, filter);
            raw[row] = 0;
        }
        int best = end - start - 12;
        byte[] candidate = new byte[best], winner = null;
        byte[] trial = new byte[raw.length];
        Deflater encoder = new Deflater(Deflater.BEST_COMPRESSION);
        try {
            // Fixed filters are particularly effective on small textures and pixel fonts.
            for (int mode = raw.length <= 65536 ? 0 : 5; mode <= 5; mode++) {
                if (mode != 0) filter(raw, trial, stride, channels, mode);
                encoder.reset();
                encoder.setInput(mode == 0 ? raw : trial);
                encoder.finish();
                int size = encoder.deflate(candidate, 0, best);
                if (encoder.finished() && size < best) {
                    best = size;
                    byte[] previous = winner;
                    winner = candidate;
                    candidate = previous != null ? previous : new byte[best];
                }
            }
        } finally { encoder.end(); }
        if (winner == null) return png;
        var result = ByteBuffer.allocate(png.length - (end - start) + best + 12);
        result.put(png, 0, start).putInt(best).putInt(IDAT).put(winner, 0, best);
        crc.reset();
        crc.update(result.array(), start + 4, best + 4);
        result.putInt((int) crc.getValue()).put(png, end, png.length - end);
        return result.array();
    }

    private static void filter(byte[] raw, byte[] out, int stride, int channels, int mode) {
        byte[] line = new byte[stride];
        for (int row = 0; row < raw.length; row += stride) {
            int best = Integer.MAX_VALUE;
            for (int f = mode == 5 ? 0 : mode; f <= Math.min(mode, 4); f++) {
                int cost = 0;
                for (int x = 1; x < stride; x++) {
                    int i = row + x;
                    line[x] = (byte) (raw[i] - predict(raw, row, i, stride, channels, f));
                    cost += Math.abs(line[x]);
                    if (cost >= best) break;
                }
                if (cost < best) {
                    best = cost;
                    line[0] = (byte) f;
                    System.arraycopy(line, 0, out, row, stride);
                }
            }
        }
    }

    private static int predict(byte[] raw, int row, int i, int stride, int channels, int filter) {
        int a = i - row > channels ? raw[i - channels] & 255 : 0;
        int b = row != 0 ? raw[i - stride] & 255 : 0;
        if (filter == 0) return 0;
        if (filter == 1) return a;
        if (filter == 2) return b;
        if (filter == 3) return (a + b) / 2;
        int c = row != 0 && i - row > channels ? raw[i - stride - channels] & 255 : 0;
        int pa = Math.abs(b - c), pb = Math.abs(a - c), pc = Math.abs(a + b - 2 * c);
        return pa <= pb && pa <= pc ? a : pb <= pc ? b : c;
    }
}
