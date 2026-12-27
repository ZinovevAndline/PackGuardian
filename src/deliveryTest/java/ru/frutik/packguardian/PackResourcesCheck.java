package ru.frutik.packguardian;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import javax.imageio.ImageIO;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Checks compression and automatic discovery of privilege resource packs. */
public final class PackResourcesCheck {
    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void write(Path path, String data) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, data);
    }
    private static int compressedSize(byte[] data) {
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION, true);
        try {
            deflater.setInput(data);
            deflater.finish();
            byte[] buffer = new byte[8192];
            int count = 0;
            while (!deflater.finished()) count += deflater.deflate(buffer);
            return count;
        } finally { deflater.end(); }
    }
    private static void checkShadows() throws Exception {
        Path root = Files.createTempDirectory("pg-badge-check");
        try {
            write(root.resolve("privileges/vip/assets/andline/font/ranks.json"),
                    "{\"providers\":[{\"type\":\"bitmap\",\"file\":\"andline:font/vip.png\",\"chars\":[\"\\uE001\\uE002\"]}]}");
            write(root.resolve("privileges/vip/assets/andline/textures/font/vip.png"), "test");
            PackPrivileges.configure(root, true);
            Set<String> fonts = PackPrivileges.apply(root.resolve("merged"), 1024 * 1024, new long[]{0}, new int[]{0});
            var glyphs = PackBadgeShadows.read(root.resolve("merged"), fonts);
            require(glyphs.matches("andline:ranks", 0xE001, Set.of(), Set.of()), "custom font glyph");
            require(glyphs.matches("minecraft:default", 0xE001, Set.of(), Set.of()), "default font private glyph");
            require(!glyphs.matches("minecraft:default", 'A', Set.of(), Set.of()), "ordinary text");
            require(!glyphs.matches("other:font", 0xE001, Set.of(), Set.of()), "unrelated font");
            require(glyphs.matches("minecraft:default", 0xE099, Set.of(), Set.of(0xE099)), "configured glyph");
            require(!glyphs.matches("other:font", 0xE099, Set.of(), Set.of(0xE099)), "configured glyph default font only");
            var original = Component.text("before ").append(Component.text("\uE001 rank", NamedTextColor.GOLD)
                    .font(Key.key("andline:ranks"))).append(Component.text(" after"));
            var result = PackBadgeShadows.apply(original, glyphs, Set.of());
            require(PackBadgeShadows.apply(result, glyphs, Set.of()).equals(result), "repeated formatting is stable");
            var rank = result.children().get(0);
            require(rank.children().get(0).shadowColor().value() == 0, "glyph shadow must be transparent");
            require(rank.children().get(1).shadowColor() == null, "text shadow must remain inherited");
            require(rank.color().equals(NamedTextColor.GOLD), "color preserved");
            var explicit = PackBadgeShadows.apply(Component.text("abc").font(Key.key("other:font")),
                    glyphs, Set.of("other:font"));
            require(explicit.children().size() == 3 && explicit.children().get(0).shadowColor().value() == 0,
                    "explicit font");
            var inherited = PackBadgeShadows.apply(Component.text().font(Key.key("andline:ranks"))
                    .append(Component.text("\uE002")).build(), glyphs, Set.of());
            require(inherited.children().get(0).children().get(0).shadowColor().value() == 0, "inherited font");
            var translated = PackBadgeShadows.apply(Component.translatable("chat.type.text",
                    Component.text("\uE001").font(Key.key("andline:ranks"))), glyphs, Set.of());
            var arg = ((net.kyori.adventure.text.TranslatableComponent) translated).arguments().get(0);
            require(((Component) arg.value()).children().get(0).shadowColor().value() == 0, "translation argument");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
    private static void checkCompression(Path root) throws Exception {
        byte[] random = new byte[32768];
        new java.util.Random(48).nextBytes(random);
        var image = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 128; y++) for (int x = 0; x < 128; x++)
            image.setRGB(x, y, (x * 2 << 24) | (x << 16) | (y << 8) | (x + y));
        var png = new ByteArrayOutputStream();
        ImageIO.write(image, "png", png);
        byte[] original = png.toByteArray();
        byte[] bad = original.clone();
        bad[bad.length - 1] ^= 1;
        var optimizer = new CompactPng();
        require(optimizer.optimize(bad) == bad, "invalid CRC must preserve input");
        String raw = " { \"k\" : [ 1.0e-5 , \"a  b \\\" c \\\\ d\" ] } \n";
        String min = "{\"k\":[1.0e-5,\"a  b \\\" c \\\\ d\"]}";
        require(new String(PackZip.compactJson(raw.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8)
                .equals(min), "JSON escapes, literals and whitespace");
        var assets = java.util.Map.of("texture.png", original, "invalid.png", bad, "sound.ogg", random,
                "empty", new byte[0], "model.json", raw.getBytes(StandardCharsets.UTF_8),
                "large.dat", new byte[1024 * 1024 + 1]);
        for (var item : assets.entrySet()) Files.write(root.resolve(item.getKey()), item.getValue());
        for (boolean optimize : List.of(false, true)) {
            var path = root.resolve("result-" + optimize + ".zip");
            try (var out = new PackZip(path, optimize)) {
                for (String name : assets.keySet()) out.add(name, root.resolve(name));
            }
            try (var zip = new ZipFile(path.toFile())) {
                require(zip.getEntry("sound.ogg").getMethod() == ZipEntry.STORED, "avoid expanding compressed files");
                for (var item : assets.entrySet()) {
                    String name = item.getKey();
                    var entry = zip.getEntry(name);
                    byte[] data = zip.getInputStream(entry).readAllBytes();
                    require(entry.getCompressedSize() <= compressedSize(item.getValue()), "ZIP grew for " + name);
                    if (optimize && name.equals("texture.png")) {
                        require(data.length < original.length, "PNG did not shrink");
                        var decoded = ImageIO.read(new ByteArrayInputStream(data));
                        for (int y = 0; y < 128; y++) for (int x = 0; x < 128; x++)
                            require(image.getRGB(x, y) == decoded.getRGB(x, y), "PNG changed a pixel");
                    } else if (optimize && name.equals("model.json")) {
                        require(new String(data, StandardCharsets.UTF_8).equals(min), "compact model");
                    } else require(Arrays.equals(item.getValue(), data), "changed " + name);
                }
            }
        }
        require(Files.size(root.resolve("result-true.zip")) < Files.size(root.resolve("result-false.zip")), "no savings");
        require(Arrays.equals(original, Files.readAllBytes(root.resolve("texture.png"))), "source changed");
    }

    public static void main(String[] args) throws Exception {
        checkShadows();
        Path root = Files.createTempDirectory("pg-resources-check");
        try {
            checkCompression(root);
            Path base = root.resolve("base");
            write(base.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":75,\"description\":\"test\"}}");
            write(base.resolve("assets/minecraft/lang/en_us.json"), "{}");
            Path folder = root.resolve("privileges");
            Path direct = folder.resolve("assets/andline/textures/direct.txt");
            String repeated = "privilege texture compression test\n".repeat(8000);
            write(direct, repeated);
            write(folder.resolve("rank/assets/andline/textures/rank.txt"), "rank");
            Path zipFile = folder.resolve("vip.zip");
            try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zipFile))) {
                out.putNextEntry(new ZipEntry("wrapped/assets/andline/textures/vip.txt"));
                out.write("vip".getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
            PackAssembler.configure(root, false, "pack.png", "test", 75, false);
            PackItems.configure(root, false, List.of());
            PackPrivileges.configure(root, true);
            PackPrivileges.prepareFolder();
            Path models = root.resolve("ModelEngine/resource pack.zip");
            var sources = List.of(base, models);
            require(models.equals(PackAssembler.unavailableSource(sources)), "wait for missing model archive");
            Files.createDirectories(models.getParent());
            Files.copy(zipFile, models);
            require(PackAssembler.unavailableSource(sources) == null, "model archive is now ready");
            Path folderInput = Files.createDirectories(models.resolveSibling("resource pack"));
            require(models.equals(PackAssembler.modelSource(folderInput)), "prefer ZIP to empty model folder");
            Files.createDirectories(folderInput.resolve("assets"));
            require(folderInput.equals(PackAssembler.modelSource(folderInput)), "prefer model folder with assets");
            Files.delete(models);

            require(PackAssembler.unavailableSource(List.of(models.resolveSibling("resource pack"))) == null, "model directory");
            require(PackAssembler.unavailableSource(List.of()) == null, "only extra packs configured");
            String before = PackAssembler.fingerprint(List.of(base));
            var built = PackAssembler.build(List.of(base), root.resolve("generated"), 32).orElseThrow();
            try (ZipFile zip = new ZipFile(built.file().toFile())) {
                require(zip.getEntry("assets/andline/font/badge_v1.json") != null, "missing personal font");
                var atlas = javax.imageio.ImageIO.read(zip.getInputStream(zip.getEntry("assets/andline/textures/font/badge_v1_columns.png")));
                var plate = javax.imageio.ImageIO.read(zip.getInputStream(zip.getEntry("assets/andline/textures/font/badge_v1_plate.png")));
                var ink = javax.imageio.ImageIO.read(zip.getInputStream(zip.getEntry("assets/andline/textures/font/badge_v1_ink.png")));
                for (int i = 0; i < 69; i++) {
                    int x = i % 16, y = i / 16 * 8;
                    for (int j = 0; j < 5; j++) for (int row = 0; row < 8; row++) {
                        boolean reserved = row == 0 || ink.getRGB(x * 5 + j, y + row) != 0
                                || ink.getRGB(x * 5 + j, y + row - 1) != 0;
                        if (reserved) require(plate.getRGB(x * 6 + j, y + row) == 0, "letter or highlight overlap");
                    }
                }
                for (int m = 1; m < 256; m++) for (int y = 0; y < 8; y++)
                    require((atlas.getRGB(m % 16, m / 16 * 8 + y) != 0) == ((m & (128 >> y)) != 0), "column mask");
                for (String name : List.of("assets/andline/textures/direct.txt", "assets/andline/textures/rank.txt",
                        "assets/andline/textures/vip.txt")) require(zip.getEntry(name) != null, "missing " + name);
                ZipEntry entry = zip.getEntry("assets/andline/textures/direct.txt");
                require(entry.getMethod() == ZipEntry.DEFLATED, "expected DEFLATE");
                require(entry.getCompressedSize() == compressedSize(repeated.getBytes(StandardCharsets.UTF_8)), "expected level 9");
            }
            var modified = Files.getLastModifiedTime(direct);
            write(direct, repeated.replace('p', 'q'));
            Files.setLastModifiedTime(direct, modified);
            require(!before.equals(PackAssembler.fingerprint(List.of(base))), "same-size replacement must trigger rebuild");
            write(direct, repeated);
            Files.writeString(built.file(), "corrupted");
            var repaired = PackAssembler.build(List.of(base), root.resolve("generated"), 32).orElseThrow();
            require(PackAssembler.sha1(repaired.file()).equals(repaired.sha1()), "corrupt cached ZIP must be repaired");
            require(repaired.privilegesEnabled(), "privileges enabled in snapshot");
            write(direct, repeated + "changed");
            require(!before.equals(PackAssembler.fingerprint(List.of(base))), "changes must trigger rebuild");
            PackPrivileges.configure(root, false);
            var disabled = PackAssembler.build(List.of(base), root.resolve("disabled"), 32).orElseThrow();
            try (ZipFile zip = new ZipFile(disabled.file().toFile())) {
                require(zip.getEntry("assets/andline/textures/direct.txt") == null, "disabled privileges included");
            }
            require(!disabled.privilegesEnabled(), "privileges disabled in snapshot");
            Path lobbyOnly = root.resolve("lobby-only");
            require(PackAssembler.build(List.of(), lobbyOnly, 32).isEmpty(), "no local sources");
            try (var generated = Files.list(lobbyOnly)) {
                require(generated.findAny().isEmpty(), "no ZIP or temporary files on lobby-only mode");
            }
            PackAssembler.configure(root, true, "pack.png", "test", 75, true);
            require(PackAssembler.build(List.of(), lobbyOnly, 32).isEmpty(), "branding alone is not a pack");
            for (Path invalid : List.of(folderInput, zipFile)) {
                try {
                    PackAssembler.build(List.of(invalid), lobbyOnly, 32);
                    throw new AssertionError("configured empty or wrapped input accepted");
                } catch (PackAssembler.NoAssets expected) { /* wait for input */ }
            }
            write(folderInput.resolve("assets/test/lang/en_us.json"), "{}");
            require(PackAssembler.build(List.of(folderInput), lobbyOnly, 32).isPresent(), "models appeared");
            PackPrivileges.configure(root, true);
            require(PackAssembler.build(List.of(), lobbyOnly, 32).isPresent(), "local privileges without base source");
            System.out.println("PASS lobby-only, missing assets, model ZIP fallback and recovery");
            System.out.println("PASS maximum ZIP compression, privileges folder/ZIP discovery, changes and disable");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
}
