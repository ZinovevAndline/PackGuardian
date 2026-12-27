package ru.frutik.packguardian;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.*;

/** Server-side ZIP folder merger. Never loads whole resource packs into Java heap. */
final class PackAssembler {
    record Built(Path file, String sha1, long size, List<String> missing, int files,
                 PackBadgeShadows.Glyphs badgeGlyphs, Set<String> fonts, boolean privilegesEnabled) {}
    private static final int MAX_ENTRIES = 50_000;
    private static final long MAX_ENTRY_SIZE = 128L * 1024 * 1024;
    private static final String META = "pack.mcmeta";
    private static volatile PackBranding.Settings settings = PackBranding.Settings.defaults();

    static void configure(Path folder, boolean enabled, String icon, String description, int format, boolean createMissing) {
        settings = new PackBranding.Settings(folder, enabled, icon, description, format, createMissing);
    }

    static final class NoAssets extends IOException {
        NoAssets() { super("Нет файлов в assets/ в корне пака. Проверьте pack.sources и структуру ZIP."); }
    }

    static Path modelSource(Path directory) {
        Path zip = directory.resolveSibling(directory.getFileName() + ".zip");
        return !Files.isDirectory(directory.resolve("assets")) && Files.isRegularFile(zip) ? zip : directory;
    }

    static Optional<Built> build(List<Path> sources, Path outputDir, int limitMb) throws Exception {
        Files.createDirectories(outputDir);
        Path work = Files.createTempDirectory(outputDir, "work-");
        Path tempZip = Files.createTempFile(outputDir, "pack-building-", ".zip.tmp");
        final long max = Math.max(16L, limitMb) * 1024 * 1024;
        List<String> missing = new ArrayList<>();
        long[] total = {0};
        int[] entries = {0};
        try {
            for (Path input : sources) {
                if (!Files.exists(input)) { missing.add(input.toString()); continue; }
                if (Files.isDirectory(input)) {
                    // Walk without following symlinks; links are deliberately omitted.
                    Files.walkFileTree(input, new SimpleFileVisitor<>() {
                        @Override public FileVisitResult visitFile(Path source, BasicFileAttributes attrs) throws IOException {
                            if (attrs.isRegularFile() && !Files.isSymbolicLink(source)) {
                                String relative = input.relativize(source).toString().replace('\\', '/');
                                try (InputStream in = Files.newInputStream(source)) {
                                    copyEntry(relative, in, work, max, total, entries);
                                }
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
                } else if (Files.isRegularFile(input) && input.toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    try (ZipInputStream zin = new ZipInputStream(new BufferedInputStream(Files.newInputStream(input)))) {
                        ZipEntry zipEntry;
                        while ((zipEntry = zin.getNextEntry()) != null) {
                            if (!zipEntry.isDirectory()) {
                                copyEntry(zipEntry.getName(), zin, work, max, total, entries);
                            }
                            zin.closeEntry();
                        }
                    }
                } else { missing.add(input + " (expected directory or .zip)"); }
            }
            PackSounds.apply(work, max, total, entries);
            PackItems.apply(work, max, total, entries);
            Set<String> privilegeFonts = PackPrivileges.apply(work, max, total, entries);
            // The common lobby pack is already on the client. Never create an archive
            // just for branding / the generated personal font on a mode without assets.
            if (!Files.isDirectory(work.resolve("assets"))) {
                if (sources.isEmpty()) return Optional.empty();
                throw new NoAssets();
            }
            PackBranding.apply(work, settings);
            PackFormats.apply(work, max, total, entries);
            if (!Files.isRegularFile(work.resolve(META))) {
                throw new IOException("No pack.mcmeta found. Add a valid pack ZIP (e.g. Nexo/pack/pack.zip) or an unpacked pack folder to pack.sources.");
            }
            PersonalFont.install(work);
            PackBadgeShadows.Glyphs badgeGlyphs = PackBadgeShadows.read(work, privilegeFonts);
            List<Path> files;
            try (Stream<Path> stream = Files.walk(work)) {
                files = stream.filter(Files::isRegularFile).sorted(Comparator.comparing(p -> work.relativize(p).toString())).toList();
            }
            try (ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(tempZip)))) {
                // The strongest compression level supported by the JDK ZIP encoder.
                out.setLevel(Deflater.BEST_COMPRESSION);
                for (Path p : files) {
                    String name = work.relativize(p).toString().replace('\\', '/');
                    ZipEntry e = new ZipEntry(name);
                    e.setTime(0L);
                    out.putNextEntry(e);
                    Files.copy(p, out);
                    out.closeEntry();
                }
            }
            String sha1 = sha1(tempZip);
            Path dest = outputDir.resolve(sha1 + ".zip");
            if (!Files.exists(dest) || !sha1.equals(sha1(dest))) {
                try { Files.move(tempZip, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(tempZip, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            return Optional.of(new Built(dest, sha1, Files.size(dest), List.copyOf(missing), files.size(), badgeGlyphs,
                    Set.copyOf(privilegeFonts), PackPrivileges.enabled()));
        } finally {
            Files.deleteIfExists(tempZip);
            deleteTree(work);
        }
    }

    static void copyEntry(String entry, InputStream in, Path base, long max, long[] total, int[] entries) throws IOException {
        if (++entries[0] > MAX_ENTRIES) throw new IOException("Too many pack files, cap " + MAX_ENTRIES);
        if (entry == null || entry.isBlank() || entry.startsWith("/") || entry.indexOf('\\') >= 0 || entry.indexOf('\0') >= 0)
            throw new IOException("Unsafe ZIP entry: " + entry);
        Path relative = Path.of(entry).normalize();
        if (relative.isAbsolute() || relative.startsWith("..") || relative.toString().isBlank())
            throw new IOException("ZIP path traversal blocked: " + entry);
        Path target = base.resolve(relative).normalize();
        if (!target.startsWith(base)) throw new IOException("Bad ZIP path: " + entry);
        // Root metadata stays from the first source. ModelEngine assets overlay Nexo if conflicts exist.
        if (relative.toString().equals(META) && Files.exists(target)) {
            // Still consume zip data properly in ZipInputStream.closeEntry().
            return;
        }
        Files.createDirectories(target.getParent());
        long entryBytes = 0;
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(target))) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                entryBytes += n;
                total[0] += n;
                if (entryBytes > MAX_ENTRY_SIZE || total[0] > max) throw new IOException("Pack exceeds size limits");
                out.write(buffer, 0, n);
            }
        }
    }

    // A configured input can appear after startup (e.g. ModelEngine exports its ZIP asynchronously).
    // Do not publish a partial archive or trigger PNG removal while it is missing.
    static Path unavailableSource(List<Path> sources) {
        for (Path input : sources) {
            if (Files.isDirectory(input)) continue;
            if (Files.isRegularFile(input) && input.toString().toLowerCase(Locale.ROOT).endsWith(".zip")) continue;
            return input;
        }
        return null;
    }

    static String fingerprint(List<Path> sources) throws IOException {
        StringBuilder s = new StringBuilder();
        for (Path p : sources) {
            s.append(p).append(':');
            if (!Files.exists(p)) { s.append("missing;"); continue; }
            if (Files.isDirectory(p)) {
                try (Stream<Path> st = Files.walk(p)) {
                    for (Path f : st.filter(Files::isRegularFile).sorted().toList()) {
                        s.append(p.relativize(f)).append('/').append(Files.size(f)).append('/').append(Files.getLastModifiedTime(f).toMillis()).append(';');
                    }
                }
            } else s.append(Files.size(p)).append('/').append(Files.getLastModifiedTime(p).toMillis());
        }
        try {
            s.append("\nBRANDING:").append(PackBranding.fingerprint(settings));
            s.append("\nSOUNDS:").append(PackSounds.fingerprint());
            s.append("\nITEMS:").append(PackItems.fingerprint());
            s.append("\nPRIVILEGES:").append(PackPrivileges.fingerprint());
            s.append("\nFORMATS:").append(PackFormats.fingerprint());
            return hex(MessageDigest.getInstance("SHA-1").digest(s.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        catch (Exception ex) { throw new IOException("Unable to fingerprint resources: " + ex.getMessage(), ex); }
    }

    static void prune(Path generated, int keep, String current) {
        try (Stream<Path> stream = Files.list(generated)) {
            List<Path> zips = stream.filter(p -> p.getFileName().toString().matches("[0-9a-f]{40}\\.zip"))
                    .sorted((a, b) -> {
                        try { return Files.getLastModifiedTime(b).compareTo(Files.getLastModifiedTime(a)); }
                        catch (IOException e) { return 0; }
                    }).toList();
            for (int i = Math.max(2, keep); i < zips.size(); i++) {
                if (!zips.get(i).getFileName().toString().equals(current + ".zip")) Files.deleteIfExists(zips.get(i));
            }
        } catch (IOException ignored) { }
    }

    static String sha1(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] bytes = new byte[32768]; int n;
            while ((n = in.read(bytes)) != -1) md.update(bytes, 0, n);
        }
        return hex(md.digest());
    }
    static byte[] unhex(String hash) { return HexFormat.of().parseHex(hash); }
    private static String hex(byte[] digest) { return HexFormat.of().formatHex(digest); }
    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (Stream<Path> stream = Files.walk(dir)) {
            for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
