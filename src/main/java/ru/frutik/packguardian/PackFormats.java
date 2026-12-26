package ru.frutik.packguardian;

import com.google.gson.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Declares the supported pack formats and copies version-specific overlays. */
final class PackFormats {
    record Settings(Path versions, boolean enabled, int min, int max) {
        Settings {
            versions = versions.toAbsolutePath().normalize();
            if (min < 65 || max < min) throw new IllegalArgumentException("Invalid compatibility format range");
        }
    }
    private static volatile Settings settings = new Settings(Path.of("versions"), true, 75, Integer.MAX_VALUE);
    private static final Pattern RANGE = Pattern.compile("([0-9]+)-([0-9]+)");

    static void configure(Path root, boolean enabled, int min, int max) {
        settings = new Settings(root.resolve("versions"), enabled, min, max);
    }

    static void prepareFolder() {
        Settings cfg = settings;
        if (!cfg.enabled) return;
        try {
            if (Files.isSymbolicLink(cfg.versions)) throw new IOException("versions cannot be a symbolic link");
            Files.createDirectories(cfg.versions);
        } catch (IOException e) { throw new IllegalStateException("Cannot prepare versions folder", e); }
    }

    private record Overlay(Path source, String directory, int min, int max) {}

    private static List<Overlay> overlays(Settings cfg) throws IOException {
        if (!cfg.enabled || !Files.exists(cfg.versions, LinkOption.NOFOLLOW_LINKS)) return List.of();
        if (Files.isSymbolicLink(cfg.versions) || !Files.isDirectory(cfg.versions, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("versions must be a regular directory");
        List<Overlay> result = new ArrayList<>();
        try (Stream<Path> paths = Files.list(cfg.versions)) {
            for (Path source : paths.sorted().toList()) {
                if (Files.isSymbolicLink(source)) throw new IOException("Symbolic link in versions: " + source);
                if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) continue;
                String name = source.getFileName().toString();
                var match = RANGE.matcher(name);
                if (!match.matches()) throw new IOException("Invalid version folder " + name + "; use min-max, for example 84-87");
                int min, max;
                try {
                    min = Integer.parseInt(match.group(1));
                    max = Integer.parseInt(match.group(2));
                } catch (NumberFormatException e) { throw new IOException("Invalid version range: " + name, e); }
                if (min < 65 || max < min) throw new IOException("Invalid version range: " + name);
                result.add(new Overlay(source, "pg_overlay_" + min + "_" + max, min, max));
            }
        }
        result.sort(Comparator.comparingInt(Overlay::min));
        for (int i = 1; i < result.size(); i++)
            if (result.get(i).min <= result.get(i - 1).max) throw new IOException("Overlapping version folders");
        return result;
    }

    static void apply(Path merged, long maxBytes, long[] total, int[] entries) throws IOException {
        Settings cfg = settings;
        if (!cfg.enabled) return;
        Path metadata = merged.resolve("pack.mcmeta");
        if (!Files.isRegularFile(metadata)) return; // The caller reports missing metadata.
        JsonObject root;
        try {
            root = JsonParser.parseString(Files.readString(metadata, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject pack = root.getAsJsonObject("pack");
            if (pack == null) throw new IllegalStateException("missing pack");
            pack.remove("pack_format");
            pack.remove("supported_formats");
            pack.add("min_format", number(cfg.min, 0));
            // A single integer includes every minor version of that major format.
            pack.addProperty("max_format", cfg.max);
            List<Overlay> overlays = overlays(cfg);
            if (!overlays.isEmpty()) {
                JsonObject section;
                if (root.has("overlays")) section = root.getAsJsonObject("overlays");
                else { section = new JsonObject(); root.add("overlays", section); }
                JsonArray list;
                if (section.has("entries")) list = section.getAsJsonArray("entries");
                else { list = new JsonArray(); section.add("entries", list); }
                Set<String> used = new HashSet<>();
                normalizeOverlays(list, used);
                for (Overlay overlay : overlays) {
                    if (!used.add(overlay.directory) || Files.exists(merged.resolve(overlay.directory)))
                        throw new IOException("Overlay directory already exists: " + overlay.directory);
                    if (overlay.max < cfg.min || overlay.min > cfg.max)
                        throw new IOException("Overlay outside compatibility range: " + overlay.source);
                    PackItems.mergeSource(overlay.source, merged.resolve(overlay.directory), maxBytes, total, entries);
                    JsonObject item = new JsonObject();
                    item.addProperty("directory", overlay.directory);
                    item.add("min_format", number(overlay.min, 0));
                    item.addProperty("max_format", overlay.max);
                    list.add(item);
                }
            }
            else if (root.has("overlays")) {
                JsonObject section = root.getAsJsonObject("overlays");
                if (section.has("entries")) normalizeOverlays(section.getAsJsonArray("entries"), new HashSet<>());
            }
            Files.writeString(metadata, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root) + "\n",
                    StandardCharsets.UTF_8);
        } catch (JsonParseException | IllegalStateException | ClassCastException e) {
            throw new IOException("Invalid pack.mcmeta or overlays: " + e.getMessage(), e);
        }
    }

    // The output only targets formats >= 65. Convert legacy overlay ranges as well
    // as the root metadata so Minecraft does not reject the combined pack.
    private static void normalizeOverlays(JsonArray list, Set<String> used) throws IOException {
        Iterator<JsonElement> iterator = list.iterator();
        while (iterator.hasNext()) {
            JsonElement element = iterator.next();
            if (!element.isJsonObject()) throw new IOException("Invalid overlay entry");
            JsonObject item = element.getAsJsonObject();
            if (item.has("directory")) used.add(item.get("directory").getAsString());
            if (!item.has("min_format") || !item.has("max_format")) {
                if (!item.has("formats")) throw new IOException("Overlay missing format range");
                JsonElement old = item.get("formats");
                JsonElement min, max;
                if (old.isJsonPrimitive()) { min = old; max = old; }
                else if (old.isJsonArray() && old.getAsJsonArray().size() == 2) {
                    min = old.getAsJsonArray().get(0); max = old.getAsJsonArray().get(1);
                } else if (old.isJsonObject() && old.getAsJsonObject().has("min_inclusive")
                        && old.getAsJsonObject().has("max_inclusive")) {
                    min = old.getAsJsonObject().get("min_inclusive"); max = old.getAsJsonObject().get("max_inclusive");
                } else throw new IOException("Invalid legacy overlay range");
                item.add("min_format", min.deepCopy()); item.add("max_format", max.deepCopy());
            }
            JsonElement max = item.get("max_format");
            int major = max.isJsonArray() ? max.getAsJsonArray().get(0).getAsInt() : max.getAsInt();
            if (major < 65) { iterator.remove(); continue; }
            JsonElement min = item.get("min_format");
            int minMajor = min.isJsonArray() ? min.getAsJsonArray().get(0).getAsInt() : min.getAsInt();
            if (minMajor < 65) item.add("min_format", number(65, 0));
            item.remove("formats");
        }
    }

    private static JsonArray number(int major, int minor) {
        JsonArray value = new JsonArray(); value.add(major); value.add(minor); return value;
    }

    static String fingerprint() throws IOException {
        Settings cfg = settings;
        StringBuilder result = new StringBuilder(cfg.enabled + ":" + cfg.min + ":" + cfg.max);
        if (!cfg.enabled) return result.toString();
        for (Overlay overlay : overlays(cfg)) {
            try (Stream<Path> files = Files.walk(overlay.source)) {
                for (Path file : files.sorted().toList()) {
                    if (Files.isSymbolicLink(file)) throw new IOException("Symbolic link in versions: " + file);
                    result.append('|').append(cfg.versions.relativize(file)).append(':')
                            .append(Files.size(file)).append(':').append(Files.getLastModifiedTime(file).toMillis());
                }
            }
        }
        return result.toString();
    }
}
