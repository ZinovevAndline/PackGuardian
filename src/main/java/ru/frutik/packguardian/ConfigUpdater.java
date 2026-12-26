package ru.frutik.packguardian;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** Adds missing default keys without replacing user values. */
final class ConfigUpdater {
    record Result(List<String> added, List<String> conflicts) {}

    static Result update(Path file, InputStream defaultsStream) throws IOException, InvalidConfigurationException {
        if (defaultsStream == null) throw new IOException("Bundled default configuration is missing");
        YamlConfiguration defaults = new YamlConfiguration();
        YamlConfiguration existing = new YamlConfiguration();
        defaults.options().parseComments(true);
        existing.options().parseComments(true);
        try (InputStreamReader reader = new InputStreamReader(defaultsStream, StandardCharsets.UTF_8)) {
            defaults.load(reader);
        }
        existing.load(file.toFile());
        List<String> added = new ArrayList<>();
        List<String> conflicts = new ArrayList<>();
        merge(defaults, existing, "", added, conflicts);
        if (!added.isEmpty()) {
            Path temp = Files.createTempFile(file.getParent(), ".packguardian-config-", ".tmp");
            try {
                existing.save(temp.toFile());
                try { Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException e) { Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING); }
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        return new Result(List.copyOf(added), List.copyOf(conflicts));
    }

    private static void merge(ConfigurationSection defaults, ConfigurationSection existing, String prefix,
                              List<String> added, List<String> conflicts) {
        for (String key : defaults.getKeys(false)) {
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            if (defaults.isConfigurationSection(key)) {
                if (existing.contains(key, true) && !existing.isConfigurationSection(key)) {
                    conflicts.add(path);
                    continue;
                }
                ConfigurationSection child = existing.getConfigurationSection(key);
                if (child == null) {
                    child = existing.createSection(key);
                    existing.setComments(key, defaults.getComments(key));
                }
                merge(defaults.getConfigurationSection(key), child, path, added, conflicts);
            } else if (!existing.contains(key, true)) {
                existing.set(key, defaults.get(key));
                existing.setComments(key, defaults.getComments(key));
                added.add(path);
            }
        }
    }
}
