package ru.frutik.packguardian;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Adds optional sound packs and self-registered OGG effects to the merged resource pack.
 *  Sound event JSON objects are merged by key; other namespaces/models remain intact.
 *  All IO runs inside the PackAssembler build thread, not on the Minecraft main thread.
 */
final class PackSounds {
    record Settings(Path root, boolean enabled, List<String> sources, String folder,
                    String namespace, boolean autoRegister, boolean stream) {
        Settings {
            root = root.toAbsolutePath().normalize();
            sources = List.copyOf(sources);
            if (!namespace.matches("[a-z0-9_.-]+"))
                throw new IllegalArgumentException("sounds.namespace must contain lowercase a-z, 0-9, _, -, .");
        }
        static Settings defaults() {
            return new Settings(Path.of("."), false, List.of(), "sounds/custom", "andline", true, false);
        }
        Path resolve(String input) throws IOException {
            if (input == null || input.isBlank()) throw new IOException("Sound source path is empty");
            Path path = root.resolve(input).normalize();
            if (!path.startsWith(root)) throw new IOException("Sound source must stay inside plugins/PackGuardian: " + input);
            return path;
        }
    }

    private static volatile Settings settings = Settings.defaults();
    private static final int MAX_SOUND_FILES = 10_000;
    private static final long MAX_JSON_BYTES = 4L * 1024 * 1024;

    static void configure(Path root, boolean enabled, List<String> sources, String folder,
                          String namespace, boolean autoRegister, boolean stream) {
        settings = new Settings(root, enabled, sources, folder, namespace, autoRegister, stream);
    }

    /** Resource is embedded in the JAR and copied once; never replaces an edited pack. */
    static void bootstrap(InputStream embedded) {
        Settings cfg = settings;
        try (InputStream in = embedded) {
            if (!cfg.enabled) return;
            Path included = cfg.resolve("sounds/griefbosses.zip");
            if (in != null && !Files.exists(included)) {
                Files.createDirectories(included.getParent());
                Files.copy(in, included);
            }
            Files.createDirectories(cfg.resolve(cfg.folder));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot prepare PackGuardian sounds: " + e.getMessage(), e);
        }
    }

    static String fingerprint() throws Exception {
        Settings cfg = settings;
        if (!cfg.enabled) return "disabled";
        StringBuilder s = new StringBuilder("v1|").append(cfg.root).append('|')
                .append(cfg.sources).append('|').append(cfg.folder).append('|')
                .append(cfg.namespace).append('|').append(cfg.autoRegister).append('|').append(cfg.stream);
        for (String name : cfg.sources) fingerprintSource(cfg.resolve(name), s);
        if (cfg.autoRegister) fingerprintSource(cfg.resolve(cfg.folder), s);
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1")
                .digest(s.toString().getBytes(StandardCharsets.UTF_8)));
    }

    private static void fingerprintSource(Path path, StringBuilder s) throws IOException {
        s.append("\n").append(path);
        if (!Files.exists(path)) { s.append("!missing"); return; }
        if (Files.isRegularFile(path) && !Files.isSymbolicLink(path)) {
            s.append('|').append(Files.size(path)).append('|').append(Files.getLastModifiedTime(path).toMillis());
        } else if (Files.isDirectory(path)) {
            try (Stream<Path> stream = Files.walk(path)) {
                for (Path file : stream.filter(p -> Files.isRegularFile(p) && !Files.isSymbolicLink(p)).sorted().toList()) {
                    s.append('|').append(path.relativize(file)).append(':').append(Files.size(file))
                            .append(':').append(Files.getLastModifiedTime(file).toMillis());
                }
            }
        }
    }

    static void apply(Path merged, long max, long[] total, int[] entries) throws IOException {
        Settings cfg = settings;
        if (!cfg.enabled) return;
        for (String name : cfg.sources) {
            Path source = cfg.resolve(name);
            if (!Files.exists(source)) {
                throw new IOException("Sound pack missing: " + source + " (set sounds.sources or disable sounds.enabled)");
            }
            if (Files.isRegularFile(source) && !Files.isSymbolicLink(source) && source.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                addZip(source, merged, max, total, entries);
            } else if (Files.isDirectory(source)) {
                addDirectory(source, merged, max, total, entries);
            } else throw new IOException("Sound source must be a folder or .zip: " + source);
        }
        if (cfg.autoRegister) {
            Path loose = cfg.resolve(cfg.folder);
            if (Files.exists(loose)) addLoose(loose, cfg, merged, max, total, entries);
        }
    }

    private static boolean isSoundAsset(String name) {
        String[] parts = name.split("/");
        if (parts.length < 3 || !"assets".equals(parts[0]) || !parts[1].matches("[a-z0-9_.-]+")) return false;
        if (parts.length == 3 && "sounds.json".equals(parts[2])) return true;
        if (parts.length < 4 || !"sounds".equals(parts[2]) || !name.endsWith(".ogg")) return false;
        for (int i = 3; i < parts.length; i++) if (!parts[i].matches("[a-z0-9_.-]+")) return false;
        return true;
    }

    /** Support ZIPs whose contents are wrapped in a single top-level folder, like the user's archive. */
    private static String zipRoot(ZipFile zip) {
        List<String> all = zip.stream().filter(e -> !e.isDirectory()).map(ZipEntry::getName).toList();
        if (all.stream().anyMatch(s -> s.startsWith("assets/"))) return "";
        for (String name : all) {
            int pos = name.indexOf("/assets/");
            if (pos > 0) {
                String prefix = name.substring(0, pos + 1);
                if (all.stream().allMatch(s -> s.startsWith(prefix))) return prefix;
            }
        }
        return "";
    }

    private static void addZip(Path zipPath, Path merged, long max, long[] total, int[] entries) throws IOException {
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            String prefix = zipRoot(zip);
            Enumeration<? extends ZipEntry> all = zip.entries();
            int count = 0;
            while (all.hasMoreElements()) {
                ZipEntry entry = all.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (++count > MAX_SOUND_FILES + 100) throw new IOException("Too many files in sound ZIP");
                // Zip entries MUST be checked, including the wrapper, before trimming the wrapper.
                if (name.startsWith("/") || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0 ||
                        name.contains("../") || name.contains("/..") || name.startsWith(".."))
                    throw new IOException("Unsafe sound ZIP entry: " + name);
                if (!name.startsWith(prefix)) continue;
                name = name.substring(prefix.length());
                if (!isSoundAsset(name)) continue;
                try (InputStream in = zip.getInputStream(entry)) {
                    addAsset(name, in, merged, max, total, entries);
                }
            }
        }
    }

    private static void addDirectory(Path input, Path merged, long max, long[] total, int[] entries) throws IOException {
        Path root = input;
        if (!Files.isDirectory(root.resolve("assets"))) {
            try (Stream<Path> children = Files.list(root)) {
                List<Path> dirs = children.filter(p -> Files.isDirectory(p) && !Files.isSymbolicLink(p)).toList();
                if (dirs.size() == 1 && Files.isDirectory(dirs.get(0).resolve("assets"))) root = dirs.get(0);
            }
        }
        Path normalizedRoot = root;
        Files.walkFileTree(normalizedRoot, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.isRegularFile() && !Files.isSymbolicLink(file)) {
                    String name = normalizedRoot.relativize(file).toString().replace('\\', '/');
                    if (isSoundAsset(name)) try (InputStream in = Files.newInputStream(file)) {
                        addAsset(name, in, merged, max, total, entries);
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void addAsset(String name, InputStream in, Path merged, long max, long[] total, int[] entries) throws IOException {
        if (name.endsWith("/sounds.json")) {
            // Merge per-event definitions into existing JSON so models and other plugins keep their events.
            byte[] incoming = readLimited(in, MAX_JSON_BYTES);
            Path target = merged.resolve(name);
            Map<String, String> newEvents = JsonEvents.read(new String(incoming, StandardCharsets.UTF_8));
            Map<String, String> oldEvents = Files.isRegularFile(target)
                    ? JsonEvents.read(Files.readString(target, StandardCharsets.UTF_8)) : new LinkedHashMap<>();
            oldEvents.putAll(newEvents);
            byte[] combined = JsonEvents.write(oldEvents).getBytes(StandardCharsets.UTF_8);
            if (combined.length > MAX_JSON_BYTES) throw new IOException("Combined sounds.json exceeds 4 MB: " + name);
            // Count the incoming bytes even for overlays to ensure bounded pack construction.
            total[0] += incoming.length;
            if (total[0] > max || ++entries[0] > 50_000) throw new IOException("Sound pack exceeds size/entry limits");
            Files.createDirectories(target.getParent());
            Files.write(target, combined);
        } else {
            PackAssembler.copyEntry(name, in, merged, max, total, entries);
        }
    }

    private static byte[] readLimited(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) != -1) {
            if (output.size() + (long) n > limit) throw new IOException("sounds.json is too large");
            output.write(buf, 0, n);
        }
        return output.toByteArray();
    }

    private static void addLoose(Path root, Settings cfg, Path merged, long max, long[] total, int[] entries) throws IOException {
        if (!Files.isDirectory(root)) throw new IOException("sounds.folder must be a directory: " + root);
        Map<String, String> generated = new LinkedHashMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() || Files.isSymbolicLink(file) || !file.getFileName().toString().endsWith(".ogg")) return FileVisitResult.CONTINUE;
                String relative = root.relativize(file).toString().replace('\\', '/');
                String key = relative.substring(0, relative.length() - 4);
                if (!key.matches("[a-z0-9_./-]+") || key.startsWith("/") || key.contains("//"))
                    throw new IOException("Invalid .ogg name, use lowercase a-z, 0-9, _, -, .: " + relative);
                String name = "assets/" + cfg.namespace + "/sounds/" + relative;
                try (InputStream in = Files.newInputStream(file)) {
                    PackAssembler.copyEntry(name, in, merged, max, total, entries);
                }
                generated.put(key, "{\"sounds\":[{\"name\":\"" + cfg.namespace + ":" + key + "\",\"stream\":" + cfg.stream + "}]}");
                return FileVisitResult.CONTINUE;
            }
        });
        if (generated.isEmpty()) return;
        String json = "assets/" + cfg.namespace + "/sounds.json";
        Path target = merged.resolve(json);
        Map<String, String> old = Files.isRegularFile(target)
                ? JsonEvents.read(Files.readString(target, StandardCharsets.UTF_8)) : new LinkedHashMap<>();
        old.putAll(generated);
        byte[] bytes = JsonEvents.write(old).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_JSON_BYTES) throw new IOException("Custom sounds.json exceeds 4 MB");
        if (++entries[0] > 50_000) throw new IOException("Too many sound entries");
        total[0] += bytes.length;
        if (total[0] > max) throw new IOException("Pack too large after custom sounds.json");
        Files.createDirectories(target.getParent());
        Files.write(target, bytes);
    }

    /** Minimal JSON reader keeps raw value strings intact, including subtitles & sound arrays.
     *  No Gson API dependency / class-loader compatibility risk on old Purpur builds.
     */
    private static final class JsonEvents {
        private final String src;
        private int at;
        private JsonEvents(String src) { this.src = src; }
        static Map<String, String> read(String src) throws IOException {
            JsonEvents r = new JsonEvents(src);
            Map<String, String> result = r.object();
            r.ws();
            if (r.at != src.length()) throw new IOException("Trailing data in sounds.json");
            return result;
        }
        static String write(Map<String, String> fields) {
            StringJoiner join = new StringJoiner(",\n  ", "{\n  ", "\n}\n");
            fields.forEach((key, value) -> join.add(quote(key) + ": " + value));
            return join.toString();
        }
        private Map<String, String> object() throws IOException {
            ws(); expect('{');
            Map<String, String> fields = new LinkedHashMap<>();
            ws(); if (take('}')) return fields;
            for (;;) {
                ws();
                if (at >= src.length() || src.charAt(at) != '"') throw new IOException("Invalid sounds.json event name at " + at);
                String key = string();
                ws(); expect(':');
                ws(); int start = at;
                skipValue();
                fields.put(key, src.substring(start, at));
                ws();
                if (take('}')) return fields;
                expect(',');
            }
        }
        private void skipValue() throws IOException {
            ws();
            if (at >= src.length()) throw new IOException("Unexpected end of JSON");
            char c = src.charAt(at);
            if (c == '"') { string(); return; }
            if (c == '{' || c == '[') {
                char end = c == '{' ? '}' : ']';
                at++; ws();
                if (take(end)) return;
                while (true) {
                    if (c == '{') { string(); ws(); expect(':'); }
                    skipValue(); ws();
                    if (take(end)) return;
                    expect(','); ws();
                }
            }
            if (c == 't' && src.startsWith("true", at)) { at += 4; return; }
            if (c == 'f' && src.startsWith("false", at)) { at += 5; return; }
            if (c == 'n' && src.startsWith("null", at)) { at += 4; return; }
            int start = at;
            if (take('-')) {} // numeric JSON value
            if (take('0')) { /* single zero */ }
            else {
                if (!digits()) throw new IOException("Invalid JSON number at " + start);
            }
            if (take('.')) { if (!digits()) throw new IOException("Invalid JSON fraction"); }
            if (take('e') || take('E')) { if (!take('+')) take('-'); if (!digits()) throw new IOException("Invalid JSON exponent"); }
        }
        private boolean digits() {
            int start = at;
            while (at < src.length() && src.charAt(at) >= '0' && src.charAt(at) <= '9') at++;
            return start != at;
        }
        private String string() throws IOException {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (at < src.length()) {
                char ch = src.charAt(at++);
                if (ch == '"') return b.toString();
                if (ch != '\\') { if (ch < 32) throw new IOException("Invalid control character in JSON"); b.append(ch); continue; }
                if (at >= src.length()) throw new IOException("Truncated JSON escape");
                char esc = src.charAt(at++);
                switch (esc) {
                    case '"', '\\', '/' -> b.append(esc);
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (at + 4 > src.length()) throw new IOException("Truncated unicode escape");
                        try { b.append((char)Integer.parseInt(src.substring(at, at + 4), 16)); }
                        catch (NumberFormatException ex) { throw new IOException("Invalid Unicode escape"); }
                        at += 4;
                    }
                    default -> throw new IOException("Unknown JSON escape: " + esc);
                }
            }
            throw new IOException("Unclosed JSON string");
        }
        private static String quote(String value) {
            StringBuilder b = new StringBuilder("\"");
            for (char c : value.toCharArray()) {
                if (c == '"' || c == '\\') b.append('\\').append(c);
                else if (c < 32) b.append(String.format("\\u%04x", (int)c));
                else b.append(c);
            }
            return b.append('"').toString();
        }
        private void ws() { while (at < src.length() && Character.isWhitespace(src.charAt(at))) at++; }
        private boolean take(char c) { if (at < src.length() && src.charAt(at) == c) { at++; return true; } return false; }
        private void expect(char c) throws IOException { if (!take(c)) throw new IOException("Expected '" + c + "' in sounds.json at " + at); }
    }
}
