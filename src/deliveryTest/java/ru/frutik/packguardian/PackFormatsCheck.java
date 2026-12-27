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
    private static void mixedFormats(Path root) throws Exception {
        var merged = root.resolve("merged");
        Path metadata = merged.resolve("pack.mcmeta");
        write(metadata, """
                {"pack":{"pack_format":75,"description":"test"},"overlays":{"entries":[
                {"directory":"wrapped","formats":{"min_inclusive":43,"max_inclusive":48}}]}}
                """);
        write(root.resolve("versions/46-64/assets/demo/legacy.json"), "{}");
        write(root.resolve("versions/75-80/assets/demo/modern.json"), "{}");
        PackFormats.configure(root, true, 46, Integer.MAX_VALUE);
        PackFormats.apply(merged, 1024 * 1024, new long[]{0}, new int[]{0});
        var json = JsonParser.parseString(Files.readString(metadata)).getAsJsonObject();
        var pack = json.getAsJsonObject("pack");
        require(pack.get("pack_format").getAsInt() == 46, "old client pack format");
        require(pack.get("supported_formats").toString().equals("[46,2147483647]"), "old client range");
        require(pack.get("min_format").toString().equals("[46,0]") &&
                pack.get("max_format").getAsInt() == Integer.MAX_VALUE, "new client range");
        var entries = json.getAsJsonObject("overlays").getAsJsonArray("entries");
        require(entries.size() == 3, "all overlays retained");
        for (var element : entries) {
            var entry = element.getAsJsonObject();
            require(entry.has("formats") && entry.has("min_format") && entry.has("max_format"), "mixed overlay keys");
        }
        require(entries.get(0).getAsJsonObject().get("formats").toString().equals("[46,48]"), "legacy range preserved");
        require(Files.exists(merged.resolve("pg_overlay_46_64/assets/demo/legacy.json")), "legacy overlay copied");
        Files.delete(metadata);
        PackFormats.configure(root, false, 46, 46);
        PackBranding.apply(merged, new PackBranding.Settings(root, true, "pack.png", "legacy", 46, true));
        require(JsonParser.parseString(Files.readString(metadata)).getAsJsonObject()
                .getAsJsonObject("pack").get("pack_format").getAsInt() == 46, "branding only");
        for (int[] range : new int[][]{{45, 75}, {75, 46}}) {
            try { PackFormats.configure(root, true, range[0], range[1]); throw new AssertionError("invalid format accepted"); }
            catch (IllegalArgumentException expected) { }
        }
        System.out.println("PASS 46+ metadata, legacy and modern overlays, branding-only 46");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("pg-format-check");
        try {
            mixedFormats(root.resolve("mixed"));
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
            require(!json.getAsJsonObject("pack").has("supported_formats") && !json.getAsJsonObject("pack").has("pack_format"),
                    "no legacy fields on modern-only pack");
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
