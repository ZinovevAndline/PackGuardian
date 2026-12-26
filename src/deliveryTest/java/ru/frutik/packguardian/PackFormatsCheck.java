package ru.frutik.packguardian;

import com.google.gson.JsonParser;
import java.nio.file.*;
import java.util.*;

public final class PackFormatsCheck {
    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    static void write(Path path, String value) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, value);
    }
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("pg-format-check");
        try {
            Path merged = root.resolve("merged");
            write(merged.resolve("pack.mcmeta"), """
                    {"pack":{"pack_format":75,"description":"test"},"overlays":{"entries":[
                    {"directory":"old","formats":[50,70]},{"directory":"obsolete","formats":[20,40]}]}}
                    """);
            write(root.resolve("versions/84-87/assets/demo/textures/test.png"), "texture");
            write(root.resolve("versions/88-2147483647/assets/demo/textures/test.png"), "new");
            PackFormats.configure(root, true, 75, Integer.MAX_VALUE);
            PackFormats.apply(merged, 1024 * 1024, new long[]{0}, new int[]{0});
            var json = JsonParser.parseString(Files.readString(merged.resolve("pack.mcmeta"))).getAsJsonObject();
            require(json.getAsJsonObject("pack").get("min_format").getAsJsonArray().get(0).getAsInt() == 75, "minimum");
            require(json.getAsJsonObject("pack").get("max_format").getAsInt() == Integer.MAX_VALUE, "maximum");
            var entries = json.getAsJsonObject("overlays").getAsJsonArray("entries");
            require(entries.size() == 3, "converted overlay count");
            require(!entries.get(0).getAsJsonObject().has("formats"), "legacy formats removed");
            require(entries.get(0).getAsJsonObject().get("min_format").getAsJsonArray().get(0).getAsInt() == 65, "legacy range clamped");
            require(Files.readString(merged.resolve("pg_overlay_84_87/assets/demo/textures/test.png")).equals("texture"), "overlay copied");
            String before = PackFormats.fingerprint();
            write(root.resolve("versions/84-87/assets/demo/textures/test.png"), "changed");
            require(!before.equals(PackFormats.fingerprint()), "change detected");
            write(root.resolve("versions/86-90/assets/demo/textures/test.png"), "overlap");
            try { PackFormats.fingerprint(); throw new AssertionError("overlap accepted"); }
            catch (java.io.IOException expected) {}
            var cfg = new PrivilegeExpansion.Settings(Map.of("vip", "VIP"), "privilege", true, "none");
            require(PrivilegeExpansion.privilege(cfg, "vip", "meta", "prefix").equals("VIP"), "group override");
            require(PrivilegeExpansion.privilege(cfg, "default", "meta", "prefix").equals("meta"), "meta priority");
            require(PrivilegeExpansion.privilege(cfg, "default", null, "prefix").equals("prefix"), "prefix fallback");
            require(PrivilegeExpansion.privilege(cfg, "default", null, null).equals("none"), "fallback");
            System.out.println("PASS format ranges, legacy overlays, version folders and privilege resolution");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
