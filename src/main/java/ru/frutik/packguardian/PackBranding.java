package ru.frutik.packguardian;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Changes only the root pack.mcmeta and pack.png, never the model assets. No external JSON library. */
final class PackBranding {
    record Settings(Path folder, boolean enabled, String iconFile, String description, int format, boolean createMissing) {
        static Settings defaults() {
            return new Settings(Path.of("."), true, "pack.png", "Ресурспак сервера", 75, true);
        }
        Settings {
            if (enabled && (format < PackFormats.MIN_FORMAT || format > 9999)) throw new IllegalArgumentException("branding.resource-pack-format must be 46..9999");
            folder = folder.toAbsolutePath().normalize();
        }
        Path icon() throws IOException {
            if (iconFile == null || iconFile.isBlank()) return null;
            Path icon = folder.resolve(iconFile).toAbsolutePath().normalize();
            if (!icon.startsWith(folder)) throw new IOException("branding.icon-file must stay inside plugins/PackGuardian");
            return icon;
        }
    }

    static String fingerprint(Settings cfg) throws Exception {
        if (!cfg.enabled) return "branding:disabled";
        var digest = MessageDigest.getInstance("SHA-1");
        String identity = cfg.format + "|" + cfg.description + "|" + cfg.createMissing + "|" + cfg.iconFile;
        digest.update(identity.getBytes(StandardCharsets.UTF_8));
        Path icon = cfg.icon();
        if (icon != null && Files.isRegularFile(icon)) {
            try (var stream = Files.newInputStream(icon)) {
                byte[] bytes = new byte[8192]; int n;
                while ((n = stream.read(bytes)) >= 0) digest.update(bytes, 0, n);
            }
        } else digest.update("missing-icon".getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest.digest());
    }

    static void apply(Path merged, Settings cfg) throws Exception {
        if (!cfg.enabled) return;
        Path icon = cfg.icon();
        if (icon != null && Files.exists(icon)) {
            if (!Files.isRegularFile(icon)) throw new IOException("Icon is not a file: " + icon);
            verifyPng(icon);
            Files.copy(icon, merged.resolve("pack.png"), StandardCopyOption.REPLACE_EXISTING);
        }
        Path mcmeta = merged.resolve("pack.mcmeta");
        String description = renderDescription(cfg.description);
        if (!Files.isRegularFile(mcmeta)) {
            if (!cfg.createMissing) return;
            Files.writeString(mcmeta, updateMetadata("{\"pack\":{}}", cfg.format, description), StandardCharsets.UTF_8);
            return;
        }
        String original = Files.readString(mcmeta, StandardCharsets.UTF_8);
        Files.writeString(mcmeta, updateMetadata(original, cfg.format, description), StandardCharsets.UTF_8);
    }

    private static void verifyPng(Path file) throws IOException {
        if (Files.size(file) > 5L * 1024 * 1024) throw new IOException("Icon too large (max 5MB): " + file);
        byte[] bytes;
        try (var in = Files.newInputStream(file)) { bytes = in.readNBytes(24); }
        byte[] sig = {(byte)137, 80, 78, 71, 13, 10, 26, 10};
        if (bytes.length < 24 || !Arrays.equals(Arrays.copyOf(bytes, 8), sig) ||
                bytes[12] != 'I' || bytes[13] != 'H' || bytes[14] != 'D' || bytes[15] != 'R')
            throw new IOException("branding.icon-file must be a PNG (pack.png)");
        int w = java.nio.ByteBuffer.wrap(bytes, 16, 4).getInt();
        int h = java.nio.ByteBuffer.wrap(bytes, 20, 4).getInt();
        if (w != h || w < 16 || w > 1024) throw new IOException("pack.png must be square (recommended 128x128): " + w + "x" + h);
    }

    /** Generic JSON object reader that retains untouched raw values (nested components, overlays, filters). */
    private static String updateMetadata(String json, int format, String descriptionJson) throws IOException {
        int beginning = skipSpace(json, 0);
        if (beginning >= json.length() || json.charAt(beginning) != '{') throw new IOException("Invalid pack.mcmeta: missing root JSON object");
        LinkedHashMap<String, String> root = readObject(json.substring(beginning, endValue(json, beginning)));
        String packValue = root.get("pack");
        if (packValue == null) throw new IOException("Invalid pack.mcmeta: missing pack object");
        LinkedHashMap<String, String> pack = readObject(packValue);
        if (format < PackFormats.MODERN) {
            pack.put("pack_format", Integer.toString(format));
            pack.put("supported_formats", "[" + format + ", " + format + "]");
        } else {
            pack.remove("supported_formats");
            pack.remove("pack_format");
        }
        pack.put("min_format", "[" + format + ", 0]");
        pack.put("max_format", "[" + format + ", 0]");
        pack.put("description", descriptionJson);
        root.put("pack", writeObject(pack));
        return writeObject(root) + "\n";
    }

    private static LinkedHashMap<String, String> readObject(String src) throws IOException {
        int i = skipSpace(src, 0);
        if (i >= src.length() || src.charAt(i++) != '{') throw new IOException("Invalid JSON object");
        var fields = new LinkedHashMap<String, String>();
        while (true) {
            i = skipSpace(src, i);
            if (i >= src.length()) throw new IOException("Unfinished JSON object");
            if (src.charAt(i) == '}') return fields;
            if (src.charAt(i) != '"') throw new IOException("Expected JSON field name at offset " + i);
            int endName = scanString(src, i);
            String name = unescapeBasic(src.substring(i + 1, endName - 1));
            i = skipSpace(src, endName);
            if (i >= src.length() || src.charAt(i++) != ':') throw new IOException("Missing JSON colon after " + name);
            int valueStart = skipSpace(src, i);
            int valueEnd = endValue(src, valueStart);
            fields.put(name, src.substring(valueStart, valueEnd));
            i = skipSpace(src, valueEnd);
            if (i >= src.length()) throw new IOException("Missing JSON object end");
            if (src.charAt(i) == '}') return fields;
            if (src.charAt(i++) != ',') throw new IOException("Missing comma in JSON object");
        }
    }
    private static int endValue(String s, int start) throws IOException {
        int i = skipSpace(s, start);
        if (i >= s.length()) throw new IOException("Empty JSON value");
        char ch = s.charAt(i);
        if (ch == '"') return scanString(s, i);
        if (ch == '{' || ch == '[') {
            var stack = new ArrayDeque<Character>();
            stack.push(ch == '{' ? '}' : ']');
            for (i++; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"') { i = scanString(s, i) - 1; continue; }
                if (c == '[' || c == '{') stack.push(c == '{' ? '}' : ']');
                if (c == ']' || c == '}') {
                    if (stack.isEmpty() || stack.pop() != c) throw new IOException("Mismatched JSON braces");
                    if (stack.isEmpty()) return i + 1;
                }
            }
            throw new IOException("Unterminated JSON collection");
        }
        for (; i < s.length(); i++) if (s.charAt(i) == ',' || s.charAt(i) == '}' || s.charAt(i) == ']' || Character.isWhitespace(s.charAt(i))) return i;
        return i;
    }
    private static int scanString(String s, int begin) throws IOException {
        for (int i = begin + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') { i++; continue; }
            if (c == '"') return i + 1;
        }
        throw new IOException("Unclosed JSON string");
    }
    private static int skipSpace(String s, int i) { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; return i; }
    private static String unescapeBasic(String x) { return x.replace("\\\"", "\"").replace("\\\\", "\\"); }
    private static String writeObject(Map<String, String> fields) {
        StringJoiner j = new StringJoiner(",\n  ", "{\n  ", "\n}");
        for (var e : fields.entrySet()) j.add(escape(e.getKey()) + ": " + e.getValue());
        return j.toString();
    }
    private static String escape(String text) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> { if (c < 32) out.append(String.format("\\u%04x", (int)c)); else out.append(c); }
            }
        }
        return out.append('"').toString();
    }

    private static final Map<Character, String> COLORS = Map.ofEntries(
            Map.entry('0', "#000000"), Map.entry('1', "#0000AA"), Map.entry('2', "#00AA00"),
            Map.entry('3', "#00AAAA"), Map.entry('4', "#AA0000"), Map.entry('5', "#AA00AA"),
            Map.entry('6', "#FFAA00"), Map.entry('7', "#AAAAAA"), Map.entry('8', "#555555"),
            Map.entry('9', "#5555FF"), Map.entry('a', "#55FF55"), Map.entry('b', "#55FFFF"),
            Map.entry('c', "#FF5555"), Map.entry('d', "#FF55FF"), Map.entry('e', "#FFFF55"),
            Map.entry('f', "#FFFFFF"));

    /** Transform &-style color codes into vanilla JSON text components, including &#RRGGBB. */
    static String renderDescription(String raw) {
        if (raw == null) raw = "";
        StringBuilder result = new StringBuilder("{\"text\":\"\",\"extra\":[");
        StringBuilder text = new StringBuilder();
        String color = null;
        boolean bold = false, italic = false, underline = false, strike = false;
        boolean first = true;
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) == '&' && i + 1 < raw.length()) {
                char code = Character.toLowerCase(raw.charAt(i + 1));
                String newColor = null;
                int consumed = 2;
                if (code == '#' && i + 8 <= raw.length() && raw.substring(i + 2, i + 8).matches("(?i)[0-9a-f]{6}")) {
                    newColor = "#" + raw.substring(i + 2, i + 8);
                    consumed = 8;
                } else if (COLORS.containsKey(code)) newColor = COLORS.get(code);
                boolean isStyle = "lnmor".indexOf(code) >= 0;
                if (newColor != null || isStyle) {
                    if (!text.isEmpty()) {
                        if (!first) result.append(',');
                        result.append(fragment(text.toString(), color, bold, italic, underline, strike));
                        text.setLength(0); first = false;
                    }
                    if (newColor != null || code == 'r') {
                        color = newColor; bold = false; italic = false; underline = false; strike = false;
                    } else {
                        switch (code) {
                            case 'l' -> bold = true;
                            case 'o' -> italic = true;
                            case 'n' -> underline = true;
                            case 'm' -> strike = true;
                        }
                    }
                    i += consumed - 1; continue;
                }
                if (code == '&') { text.append('&'); i++; continue; }
            }
            text.append(raw.charAt(i));
        }
        if (!text.isEmpty() || first) {
            if (!first) result.append(',');
            result.append(fragment(text.toString(), color, bold, italic, underline, strike));
        }
        return result.append("]}").toString();
    }
    private static String fragment(String text, String color, boolean bold, boolean italic, boolean underline, boolean strike) {
        StringBuilder out = new StringBuilder("{\"text\":").append(escape(text));
        if (color != null) out.append(",\"color\":").append(escape(color));
        if (bold) out.append(",\"bold\":true");
        if (italic) out.append(",\"italic\":true");
        if (underline) out.append(",\"underlined\":true");
        if (strike) out.append(",\"strikethrough\":true");
        return out.append('}').toString();
    }
}
