package ru.frutik.packguardian;

import com.google.gson.*;
import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.*;

/** Merges external item resource packs without silently replacing conflicting models. */
final class PackItems {
    private record Settings(Path root, boolean enabled, List<String> sources) {}
    private static volatile Settings settings = new Settings(Path.of("."), false, List.of());
    // Older configs listed this bundled example even when the admin never selected it.
    private static final String LEGACY_EXAMPLE = "items/NewYearEvent-1.2.0-items.zip";
    static void configure(Path root, boolean enabled, List<String> sources) {
        settings = new Settings(root.toAbsolutePath().normalize(), enabled, List.copyOf(sources));
    }
    private static Path source(Settings s, String name) throws IOException {
        Path p = s.root.resolve(name).normalize();
        if (name.isBlank() || !p.startsWith(s.root) || Files.isSymbolicLink(p)) throw new IOException("Invalid items source: " + name);
        Path cursor = s.root;
        for (Path segment : s.root.relativize(p)) {
            cursor = cursor.resolve(segment);
            if (Files.isSymbolicLink(cursor)) throw new IOException("Symbolic links in items sources are not supported: " + name);
        }
        return p;
    }
    static void prepareFolder() {
        Settings s = settings;
        if (!s.enabled) return;
        try {
            Files.createDirectories(source(s, "items"));
        } catch (IOException e) { throw new IllegalStateException("Cannot prepare items folder: " + e.getMessage(), e); }
    }
    static String fingerprint() throws IOException {
        Settings s = settings;
        StringBuilder b = new StringBuilder().append(s.enabled).append(s.sources);
        if (!s.enabled) return b.toString();
        for (String name : s.sources) {
            Path p = source(s, name); b.append('|').append(p);
            if (Files.isDirectory(p)) {
                try (Stream<Path> files = Files.walk(p)) {
                    for (Path f : files.filter(v -> Files.isRegularFile(v) && !Files.isSymbolicLink(v)).sorted().toList())
                        b.append('|').append(p.relativize(f)).append(':').append(Files.size(f)).append(':').append(Files.getLastModifiedTime(f).toMillis());
                }
            } else if (Files.isRegularFile(p)) b.append(':').append(Files.size(p)).append(':').append(Files.getLastModifiedTime(p).toMillis());
            else b.append(":missing");
        }
        return b.toString();
    }
    static void apply(Path merged, long max, long[] total, int[] entries) throws IOException {
        Settings s = settings;
        if (!s.enabled) return;
        for (String name : s.sources) {
            Path input = source(s, name);
            if (LEGACY_EXAMPLE.equals(name) && Files.notExists(input)) continue;
            if (!Files.exists(input)) throw new IOException("Item pack missing: " + input);
            mergeSource(input, merged, max, total, entries);
        }
    }
    static void mergeSource(Path input, Path merged, long max, long[] total, int[] entries) throws IOException {
        mergeSource(input, merged, max, total, entries, null);
    }
    static void mergeSource(Path input, Path merged, long max, long[] total, int[] entries,
                            Set<String> fontFiles) throws IOException {
            Path stage = Files.createTempDirectory(merged.getParent(), "assets-");
            try {
                if (Files.isDirectory(input)) readDirectory(input, stage, max, total, entries);
                else if (Files.isRegularFile(input) && input.toString().toLowerCase(Locale.ROOT).endsWith(".zip")) readZip(input, stage, max, total, entries);
                else throw new IOException("Item pack must be a folder or ZIP: " + input);
                Path assets = stage.resolve("assets");
                if (!Files.isDirectory(assets)) throw new IOException("No assets/ found in item pack: " + input);
                try (Stream<Path> stream = Files.walk(assets)) {
                    for (Path file : stream.filter(Files::isRegularFile).sorted().toList()) {
                        String relative = stage.relativize(file).toString().replace('\\', '/');
                        if (fontFiles != null && relative.matches("assets/[a-z0-9_.-]+/font/.+\\.json")) {
                            fontFiles.add(relative);
                        }
                        Path target = merged.resolve(relative).normalize();
                        Files.createDirectories(target.getParent());
                        if (!Files.exists(target)) Files.copy(file, target);
                        else if (Files.mismatch(file, target) == -1) { /* identical resource */ }
                        else if (relative.matches("assets/[a-z0-9_.-]+/items/.+\\.json")) mergeDefinition(target, file, relative);
                        else throw new IOException("Item resource conflict: " + relative + "; resolve conflicting files before rebuilding");
                    }
                }
            } finally {
                try (Stream<Path> stream = Files.walk(stage)) {
                    for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
                }
            }
    }
    static void readZip(Path input, Path stage, long max, long[] total, int[] entries) throws IOException {
        try (ZipFile zip = new ZipFile(input.toFile())) {
            List<? extends ZipEntry> all = zip.stream().filter(e -> !e.isDirectory()).toList();
            if (all.size() > 50_000) throw new IOException("Too many item ZIP entries");
            String prefix = "";
            if (all.stream().noneMatch(e -> e.getName().startsWith("assets/"))) {
                for (ZipEntry e : all) {
                    int pos = e.getName().indexOf("/assets/");
                    if (pos > 0) { prefix = e.getName().substring(0, pos + 1); break; }
                }
            }
            Set<String> seen = new HashSet<>();
            for (ZipEntry e : all) {
                String raw = e.getName();
                if (raw.startsWith("/") || raw.contains("\\") || raw.contains("\0") || Arrays.asList(raw.split("/")).contains("..")) throw new IOException("Unsafe item ZIP path");
                if (!raw.startsWith(prefix)) continue;
                String path = raw.substring(prefix.length());
                if (!path.startsWith("assets/")) continue;
                if (!seen.add(path)) throw new IOException("Duplicate item ZIP entry: " + path);
                try (InputStream in = zip.getInputStream(e)) { PackAssembler.copyEntry(path, in, stage, max, total, entries); }
            }
        }
    }
    static void readDirectory(Path input, Path stage, long max, long[] total, int[] entries) throws IOException {
        Path root = input;
        if (!Files.isDirectory(root.resolve("assets"))) {
            try (Stream<Path> children = Files.list(root)) {
                List<Path> dirs = children.filter(p -> Files.isDirectory(p) && !Files.isSymbolicLink(p)).toList();
                if (dirs.size() == 1 && Files.isDirectory(dirs.get(0).resolve("assets"))) root = dirs.get(0);
            }
        }
        Path base = root;
        Files.walkFileTree(base, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String name = base.relativize(file).toString().replace('\\', '/');
                if (attrs.isRegularFile() && !Files.isSymbolicLink(file) && name.startsWith("assets/"))
                    try (InputStream in = Files.newInputStream(file)) { PackAssembler.copyEntry(name, in, stage, max, total, entries); }
                return FileVisitResult.CONTINUE;
            }
        });
    }
    private static JsonObject json(Path path) throws IOException {
        if (Files.size(path) > 4 * 1024 * 1024) throw new IOException("Item definition exceeds 4 MB: " + path.getFileName());
        try { return JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject(); }
        catch (RuntimeException e) { throw new IOException("Invalid item JSON: " + path.getFileName(), e); }
    }
    static void mergeDefinition(Path target, Path incoming, String name) throws IOException {
        try {
            JsonObject a = json(target), b = json(incoming);
            JsonObject ma = a.getAsJsonObject("model"), mb = b.getAsJsonObject("model");
            JsonObject rootsA = a.deepCopy(), rootsB = b.deepCopy(); rootsA.remove("model"); rootsB.remove("model");
            if (!rootsA.equals(rootsB)) throw new IOException("incompatible definition properties");
            if (ma.equals(mb)) return;
            if (isRange(mb) && ma.equals(mb.get("fallback"))) { a.add("model", mb.deepCopy()); }
            else if (isRange(ma) && mb.equals(ma.get("fallback"))) { return; }
            else if (isRange(ma) && isRange(mb)) a.add("model", mergeRanges(ma, mb));
            else throw new IOException("unsupported model types");
            Files.writeString(target, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(a) + "\n", StandardCharsets.UTF_8);
        } catch (RuntimeException e) { throw new IOException("Invalid or incompatible item definition " + name, e); }
        catch (IOException e) { throw new IOException("Cannot merge " + name + ": " + e.getMessage(), e); }
    }
    private static boolean isRange(JsonObject model) {
        return model != null && model.has("type") && "minecraft:range_dispatch".equals(model.get("type").getAsString())
                && model.has("property") && "minecraft:custom_model_data".equals(model.get("property").getAsString())
                && model.has("fallback") && model.has("entries") && model.get("entries").isJsonArray();
    }
    private static JsonObject mergeRanges(JsonObject a, JsonObject b) throws IOException {
        JsonObject headA = a.deepCopy(), headB = b.deepCopy(); headA.remove("entries"); headB.remove("entries");
        if (!headA.equals(headB)) throw new IOException("range_dispatch settings or fallback differ");
        TreeMap<BigDecimal, JsonElement[]> points = new TreeMap<>();
        collect(points, a.getAsJsonArray("entries"), 0); collect(points, b.getAsJsonArray("entries"), 1);
        JsonElement fallback = a.get("fallback"), left = fallback, right = fallback, last = fallback;
        JsonArray result = new JsonArray();
        for (Map.Entry<BigDecimal, JsonElement[]> point : points.entrySet()) {
            JsonElement[] update = point.getValue();
            if (update[0] != null) left = update[0];
            if (update[1] != null) right = update[1];
            if (!left.equals(fallback) && !right.equals(fallback) && !left.equals(right))
                throw new IOException("overlapping custom_model_data ranges at " + point.getKey());
            JsonElement chosen = !right.equals(fallback) ? right : left;
            if (!chosen.equals(last)) {
                JsonObject entry = new JsonObject(); entry.addProperty("threshold", point.getKey()); entry.add("model", chosen.deepCopy());
                result.add(entry); last = chosen;
            }
        }
        JsonObject merged = headA.deepCopy(); merged.add("entries", result); return merged;
    }
    private static void collect(TreeMap<BigDecimal, JsonElement[]> points, JsonArray entries, int index) throws IOException {
        for (JsonElement value : entries) {
            JsonObject e = value.getAsJsonObject();
            if (e.size() != 2 || !e.has("threshold") || !e.has("model") || !e.get("threshold").isJsonPrimitive() || !e.getAsJsonPrimitive("threshold").isNumber()) throw new IOException("unsupported range entry");
            BigDecimal threshold = e.get("threshold").getAsBigDecimal();
            JsonElement[] slot = points.computeIfAbsent(threshold, k -> new JsonElement[2]);
            if (slot[index] != null) throw new IOException("duplicate threshold " + threshold);
            slot[index] = e.get("model");
        }
    }
}
