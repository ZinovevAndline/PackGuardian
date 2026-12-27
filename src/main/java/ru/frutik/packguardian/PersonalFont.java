package ru.frutik.packguardian;

import com.google.gson.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import javax.imageio.ImageIO;

/** Immutable andline:badge_v1. Only geometry lives in the ZIP. RGB comes from Adventure. */
final class PersonalFont {
    private record Spec(String letters, int[][] rows, int[] shade) {}

    static void install(Path work) throws IOException {
        Spec spec;
        try (var in = PersonalFont.class.getResourceAsStream("/badge-v1.json")) {
            if (in == null) throw new IOException("Missing badge-v1.json");
            spec = new Gson().fromJson(new InputStreamReader(in, StandardCharsets.UTF_8), Spec.class);
        }
        var providers = new JsonArray();
        var spaces = new JsonObject();
        spaces.addProperty("type", "space");
        var advances = new JsonObject();
        for (int i = 1; i <= 6; i++) advances.addProperty(Character.toString(0xe400 + i), -i);
        spaces.add("advances", advances);
        providers.add(spaces);
        Path assets = work.resolve("assets/andline");
        Files.createDirectories(assets.resolve("textures/font"));
        Files.createDirectories(assets.resolve("font"));
        // Eight-pixel columns for the player's custom icon. Mask zero is unused.
        atlas(assets, providers, "columns", 0xe000, 256, 1,
                (i, x, y) -> (i & (128 >> y)) == 0 ? 0 : 255);
        atlas(assets, providers, "ink", 0xe100, spec.rows.length, 5,
                (i, x, y) -> ink(spec.rows[i], x, y) ? 255 : 0);
        atlas(assets, providers, "plate", 0xe200, spec.rows.length, 6, (i, x, y) -> {
            int[] row = spec.rows[i];
            if (x > width(row)) return 0;
            if (ink(row, x, y)) return 0;
            // The renderer fills the under-stroke with independently tinted columns.
            return ink(row, x, y - 1) ? 0 : spec.shade[y];
        });
        atlas(assets, providers, "rim", 0xe300, 1, 1, (i, x, y) -> spec.shade[y]);
        var font = new JsonObject();
        font.add("providers", providers);
        Files.writeString(assets.resolve("font/badge_v1.json"), font.toString(), StandardCharsets.UTF_8);
    }

    private static int width(int[] row) {
        int mask = 0;
        for (int line : row) mask |= line;
        return 5 - Integer.numberOfTrailingZeros(mask);
    }

    private static boolean ink(int[] row, int x, int y) {
        return y >= 1 && y <= 5 && x < 5 && (row[y-1] & (16 >> x)) != 0;
    }

    private interface Pixel { int gray(int i, int x, int y); }

    private static void atlas(Path assets, JsonArray providers, String name, int first,
                              int count, int width, Pixel pixel) throws IOException {
        int cols = Math.min(16, count), rows = (count + cols - 1) / cols;
        var image = new BufferedImage(width * cols, rows * 8, BufferedImage.TYPE_INT_ARGB);
        var chars = new JsonArray();
        for (int row = 0; row < rows; row++) {
            var line = new StringBuilder();
            for (int col = 0; col < cols; col++) {
                int i = row * cols + col;
                line.appendCodePoint(i >= count || first + i == 0xe000 ? 0 : first + i);
                if (i >= count) continue;
                for (int y = 0; y < 8; y++) for (int x = 0; x < width; x++) {
                    int g = pixel.gray(i, x, y);
                    if (g > 0) image.setRGB(col * width + x, row * 8 + y, 0xff000000 | g * 0x010101);
                }
            }
            chars.add(line.toString());
        }
        String file = "font/badge_v1_" + name + ".png";
        ImageIO.write(image, "png", assets.resolve("textures/" + file).toFile());
        var bitmap = new JsonObject();
        bitmap.addProperty("type", "bitmap");
        bitmap.addProperty("file", "andline:" + file);
        bitmap.addProperty("height", 8);
        bitmap.addProperty("ascent", 7);
        bitmap.add("chars", chars);
        providers.add(bitmap);
    }
}
