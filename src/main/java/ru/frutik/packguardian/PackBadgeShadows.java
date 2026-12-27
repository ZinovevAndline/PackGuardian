package ru.frutik.packguardian;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.TranslationArgument;
import net.kyori.adventure.text.format.ShadowColor;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.logging.Logger;
import java.util.stream.Stream;

/** Disables the client-rendered text shadow on privilege glyphs in chat components. */
final class PackBadgeShadows {
    private static final String DEFAULT_FONT = "minecraft:default";
    record Glyphs(Map<String, Set<Integer>> fonts, Set<Integer> defaultPrivateUse) {
        Glyphs {
            Map<String, Set<Integer>> copy = new HashMap<>();
            fonts.forEach((key, value) -> copy.put(key, Set.copyOf(value)));
            fonts = Map.copyOf(copy);
            defaultPrivateUse = Set.copyOf(defaultPrivateUse);
        }
        boolean matches(String font, int codePoint, Set<String> explicitFonts, Set<Integer> explicitPoints) {
            if (font.equals("andline:badge_v1") || explicitFonts.contains(font)) return true;
            if (font.equals(DEFAULT_FONT) && explicitPoints.contains(codePoint)) return true;
            Set<Integer> glyphs = fonts.get(font);
            if (font.equals(DEFAULT_FONT) && !privateUse(codePoint)) return false;
            return (glyphs != null && glyphs.contains(codePoint))
                    || (font.equals(DEFAULT_FONT) && defaultPrivateUse.contains(codePoint));
        }
    }
    static final Glyphs EMPTY = new Glyphs(Map.of(), Set.of());

    private static boolean privateUse(int cp) {
        return (cp >= 0xE000 && cp <= 0xF8FF) || (cp >= 0xF0000 && cp <= 0xFFFFD)
                || (cp >= 0x100000 && cp <= 0x10FFFD);
    }

    // A mode using the lobby ZIP has no local bitmap definitions to scan.
    static Set<Integer> groupPoints(Collection<String> values) {
        Set<Integer> points = new HashSet<>();
        for (String value : values) value.codePoints().filter(PackBadgeShadows::privateUse).forEach(points::add);
        return points;
    }

    // A composite icon is ambiguous. Never treat its individual parts as interchangeable ranks.
    static Optional<Set<Integer>> ranks(Collection<String> values) {
        if (values.isEmpty()) return Optional.empty();
        Set<Integer> ranks = new HashSet<>();
        for (String value : values) {
            int[] glyphs = value.codePoints().filter(PackBadgeShadows::privateUse).limit(2).toArray();
            if (glyphs.length == 1) ranks.add(glyphs[0]);
        }
        return Optional.of(Set.copyOf(ranks));
    }

    static Glyphs read(Path merged, Set<String> fontFiles) throws IOException {
        Map<String, Set<Integer>> fonts = new HashMap<>();
        Set<Integer> privateUse = new HashSet<>();
        Set<String> definitions = new HashSet<>(fontFiles);
        // Fonts can also come from Nexo or another main pack and be referenced by default.json.
        Path assets = merged.resolve("assets");
        if (Files.isDirectory(assets)) {
            try (Stream<Path> files = Files.walk(assets)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    String relative = merged.relativize(file).toString().replace('\\', '/');
                    if (relative.matches("assets/[a-z0-9_.-]+/font/.+\\.json")) definitions.add(relative);
                }
            }
        }
        for (String name : definitions) {
            Path file = merged.resolve(name);
            if (Files.size(file) > 4L * 1024 * 1024) {
                if (fontFiles.contains(name)) throw new IOException("Font definition exceeds 4 MB: " + name);
                Logger.getLogger("PackGuardian").warning("Skipping oversized font definition for badge detection: " + name);
                continue;
            }
            String font = name.substring("assets/".length(), name.length() - ".json".length()).replaceFirst("/font/", ":");
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                JsonObject definition = JsonParser.parseReader(reader).getAsJsonObject();
                JsonElement providers = definition.get("providers");
                if (providers == null || !providers.isJsonArray()) continue;
                Set<Integer> glyphs = fonts.computeIfAbsent(font, key -> new HashSet<>());
                for (JsonElement provider : providers.getAsJsonArray()) {
                    if (!provider.isJsonObject()) continue;
                    JsonObject object = provider.getAsJsonObject();
                    if (!object.has("type") || !object.get("type").isJsonPrimitive()
                            || !Set.of("bitmap", "minecraft:bitmap").contains(object.get("type").getAsString())) continue;
                    JsonElement chars = object.get("chars");
                    if (chars == null || !chars.isJsonArray()) continue;
                    for (JsonElement row : chars.getAsJsonArray()) {
                        if (!row.isJsonPrimitive() || !row.getAsJsonPrimitive().isString()) continue;
                        row.getAsString().codePoints().filter(cp -> cp != 0 && cp != ' ').forEach(cp -> {
                            glyphs.add(cp);
                            if (privateUse(cp)) privateUse.add(cp);
                        });
                    }
                }
            } catch (RuntimeException e) {
                if (fontFiles.contains(name)) throw new IOException("Invalid privilege font definition: " + name, e);
                Logger.getLogger("PackGuardian").warning("Skipping invalid font definition for badge detection: " + name);
            }
        }
        return new Glyphs(fonts, privateUse);
    }

    static Component apply(Component component, Glyphs glyphs, Set<String> explicitFonts) {
        return apply(component, glyphs, explicitFonts, Set.of());
    }

    static Component apply(Component component, Glyphs glyphs, Set<String> explicitFonts, Set<Integer> explicitPoints) {
        return apply(component, DEFAULT_FONT, glyphs, explicitFonts, explicitPoints);
    }

    private static Component apply(Component component, String inheritedFont, Glyphs glyphs, Set<String> explicitFonts,
                                   Set<Integer> explicitPoints) {
        String font = component.font() == null ? inheritedFont : component.font().asString();
        List<Component> children = new ArrayList<>();
        for (Component child : component.children()) children.add(apply(child, font, glyphs, explicitFonts, explicitPoints));
        if (component instanceof TranslatableComponent translated) {
            List<net.kyori.adventure.text.ComponentLike> args = new ArrayList<>();
            for (TranslationArgument arg : translated.arguments()) {
                args.add(arg.value() instanceof Component value
                        ? TranslationArgument.component(apply(value, font, glyphs, explicitFonts, explicitPoints)) : arg);
            }
            component = translated.arguments(args);
        }
        if (component instanceof TextComponent text && !ShadowColor.none().equals(text.shadowColor())) {
            String value = text.content();
            List<Component> parts = new ArrayList<>();
            int start = 0;
            boolean matched = false;
            for (int i = 0; i < value.length();) {
                int cp = value.codePointAt(i), next = i + Character.charCount(cp);
                if (glyphs.matches(font, cp, explicitFonts, explicitPoints)) {
                    if (start < i) parts.add(Component.text(value.substring(start, i)));
                    parts.add(Component.text(value.substring(i, next)).shadowColor(ShadowColor.none()));
                    start = next;
                    matched = true;
                }
                i = next;
            }
            if (matched) {
                if (start < value.length()) parts.add(Component.text(value.substring(start)));
                parts.addAll(children);
                return text.content("").children(parts);
            }
        }
        return component.children(children);
    }
}
