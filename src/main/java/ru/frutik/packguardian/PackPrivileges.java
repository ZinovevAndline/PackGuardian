package ru.frutik.packguardian;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.stream.Stream;

/** Discovers resource packs in the privileges folder and merges their assets. */
final class PackPrivileges {
    private record Settings(Path folder, boolean enabled) {}
    private static volatile Settings settings = new Settings(Path.of("."), false);

    static void configure(Path root, boolean enabled) {
        settings = new Settings(root.toAbsolutePath().normalize().resolve("privileges"), enabled);
    }

    private static Path prepared;

    static void prepareFolder() {
        Settings cfg = settings;
        // Recreating a lost mount during a periodic check would publish a false empty pack.
        if (!cfg.enabled || cfg.folder.equals(prepared)) return;
        try {
            if (Files.isSymbolicLink(cfg.folder)) throw new IOException("Symbolic links are not supported");
            Files.createDirectories(cfg.folder);
            prepared = cfg.folder;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot prepare privileges folder: " + e.getMessage(), e);
        }
    }

    private static List<Path> sources(Settings cfg) throws IOException {
        if (Files.isSymbolicLink(cfg.folder)) throw new IOException("Symbolic privileges folder is not supported");
        if (!Files.exists(cfg.folder)) return List.of();
        List<Path> result = new ArrayList<>();
        Path assets = cfg.folder.resolve("assets");
        if (Files.isSymbolicLink(assets)) throw new IOException("Symbolic link in privileges: " + assets);
        if (Files.isDirectory(assets, LinkOption.NOFOLLOW_LINKS)) result.add(cfg.folder);
        try (Stream<Path> children = Files.list(cfg.folder)) {
            for (Path path : children.sorted(Comparator.comparing(p -> p.getFileName().toString())).toList()) {
                if (Files.isSymbolicLink(path)) throw new IOException("Symbolic link in privileges: " + path);
                if (path.equals(assets)) continue;
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                        || (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".zip"))) {
                    result.add(path);
                }
            }
        }
        return result;
    }

    static boolean enabled() { return settings.enabled; }

    static String fingerprint() throws IOException {
        Settings cfg = settings;
        if (!cfg.enabled) return "disabled";
        if (!Files.isDirectory(cfg.folder, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Privileges directory unavailable");
        StringBuilder result = new StringBuilder(cfg.folder.toString());
        try (Stream<Path> paths = Files.walk(cfg.folder)) {
            // Walking does not follow links. Reject them before reading any resource.
            for (Path path : paths.sorted().toList()) {
                if (Files.isSymbolicLink(path)) throw new IOException("Symbolic link in privileges: " + path);
                BasicFileAttributes attr = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                // Metadata alone misses replacement ZIPs preserving timestamps and lengths.
                if (attr.isRegularFile()) {
                    try {
                        var hash = java.security.MessageDigest.getInstance("SHA-256");
                        try (var in = new java.security.DigestInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), hash)) {
                            in.transferTo(java.io.OutputStream.nullOutputStream());
                        }
                        result.append(java.util.HexFormat.of().formatHex(hash.digest()));
                    } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
                }
                result.append('|').append(cfg.folder.relativize(path)).append(':')
                        .append(attr.size()).append(':').append(attr.lastModifiedTime().toMillis());
            }
        }
        return result.toString();
    }

    static Set<String> apply(Path merged, long max, long[] total, int[] entries) throws IOException {
        Settings cfg = settings;
        Set<String> fonts = new HashSet<>();
        if (!cfg.enabled) return fonts;
        for (Path input : sources(cfg)) {
            // The root can contain other packs. Only assets/ is copied from it.
            PackItems.mergeSource(input, merged, max, total, entries, fonts);
        }
        return fonts;
    }
}
