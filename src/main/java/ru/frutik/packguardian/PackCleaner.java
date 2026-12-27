package ru.frutik.packguardian;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/** Paper resource-pack stack controls and main-thread branding settings snapshot. */
final class PackCleaner {
    static void configure(JavaPlugin plugin) {
        FileConfiguration cfg = plugin.getConfig();
        PackAssembler.configure(plugin.getDataFolder().toPath(),
                cfg.getBoolean("branding.enabled", true),
                cfg.getString("branding.icon-file", "pack.png"),
                cfg.getString("branding.description", "Ресурспак сервера • модели ModelEngine"),
                cfg.getInt("branding.resource-pack-format", 75),
                cfg.getBoolean("branding.create-missing-pack-mcmeta", true));
        PackFormats.configure(plugin.getDataFolder().toPath(), cfg.getBoolean("compatibility.enabled", true),
                cfg.getInt("compatibility.min-format", PackFormats.MIN_FORMAT), cfg.getInt("compatibility.max-format", Integer.MAX_VALUE));
        PackFormats.prepareFolder();
        PackSounds.configure(
                plugin.getDataFolder().toPath(),
                cfg.getBoolean("sounds.enabled", true),
                cfg.contains("sounds.sources") ? cfg.getStringList("sounds.sources") : java.util.List.of("sounds/griefbosses.zip"),
                cfg.getString("sounds.folder", "sounds/custom"),
                cfg.getString("sounds.namespace", "andline"),
                cfg.getBoolean("sounds.auto-register", true),
                cfg.getBoolean("sounds.stream", false));
        PackSounds.bootstrap(plugin.getResource("sounds/griefbosses.zip"));
        PackItems.configure(plugin.getDataFolder().toPath(), cfg.getBoolean("items.enabled", true),
                cfg.getStringList("items.sources"));
        PackItems.prepareFolder();
        PackPrivileges.configure(plugin.getDataFolder().toPath(), cfg.getBoolean("privileges.enabled", true));
        PackPrivileges.prepareFolder();
    }
}
