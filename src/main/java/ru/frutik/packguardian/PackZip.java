package ru.frutik.packguardian;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.zip.*;

/** One writer per build. Large entries stay on the original streaming path. */
final class PackZip implements AutoCloseable {
    private static final int MAX_BUFFER = 1024 * 1024;
    private static final LocalDateTime STAMP = LocalDateTime.of(1980, 1, 1, 0, 0, 2);
    private final ZipOutputStream out;
    private final Deflater probe = new Deflater(Deflater.BEST_COMPRESSION, true);
    private final byte[] scratch = new byte[16384];
    private final CompactPng images = new CompactPng();
    private final boolean optimize;

    PackZip(Path destination, boolean optimize) throws IOException {
        this.optimize = optimize;
        out = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(destination)));
        out.setLevel(Deflater.BEST_COMPRESSION);
    }

    void add(String name, Path file) throws IOException {
        var entry = new ZipEntry(name);
        // A fixed DOS timestamp needs no extended timestamp fields in either header.
        entry.setTimeLocal(STAMP);
        if (Files.size(file) > MAX_BUFFER) {
            out.putNextEntry(entry);
            Files.copy(file, out);
        } else {
            byte[] data = Files.readAllBytes(file);
            int size = packedSize(data);
            if (optimize) {
                byte[] candidate = data;
                if (name.endsWith(".png")) candidate = images.optimize(data);
                else if (name.endsWith(".json") || name.endsWith(".mcmeta")) candidate = compactJson(data);
                if (candidate != data) {
                    int smaller = packedSize(candidate);
                    if (smaller < size) {
                        data = candidate;
                        size = smaller;
                    }
                }
            }
            // Known sizes and CRC let ZipOutputStream omit the data descriptor.
            CRC32 crc = new CRC32();
            crc.update(data);
            entry.setMethod(size < data.length ? ZipEntry.DEFLATED : ZipEntry.STORED);
            entry.setCrc(crc.getValue());
            entry.setSize(data.length);
            entry.setCompressedSize(size);
            out.putNextEntry(entry);
            out.write(data);
        }
        out.closeEntry();
    }

    private int packedSize(byte[] data) {
        probe.reset();
        probe.setInput(data);
        probe.finish();
        int size = 0;
        while (!probe.finished() && size < data.length) size += probe.deflate(scratch);
        return Math.min(data.length, size);
    }

    // Only trim JSON whitespace outside strings. Preserve escapes, numbers and key order.
    static byte[] compactJson(byte[] data) {
        byte[] result = new byte[data.length];
        boolean quoted = false;
        int n = 0;
        for (int i = 0; i < data.length; i++) {
            byte b = data[i];
            if (quoted && b == '\\') {
                if (++i == data.length) return data;
                result[n++] = b;
                result[n++] = data[i];
                continue;
            }
            if (b == '"') quoted = !quoted;
            else if (!quoted) {
                if (b == ' ' || b == '\r' || b == '\n' || b == '\t') continue;
                if (b == '/' || b == '#' || b == '\'') return data; // nonstandard JSON
            }
            result[n++] = b;
        }
        return quoted || n == data.length ? data : Arrays.copyOf(result, n);
    }

    @Override public void close() throws IOException {
        try { out.close(); } finally { probe.end(); }
    }
}
