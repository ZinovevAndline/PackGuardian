package ru.frutik.packguardian;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.logging.Level;

/** Keeps optional API classes out of the main plugin's startup path. */
final class PrivilegeIntegration {
    private PrivilegeExpansion expansion;
    private final JavaPlugin plugin;
    PrivilegeIntegration(JavaPlugin plugin) { this.plugin = plugin; }

    static PrivilegeExpansion.Settings settings(FileConfiguration cfg) {
        Map<String, String> groups = new HashMap<>();
        var section = cfg.getConfigurationSection("placeholders.groups");
        if (section != null) for (String group : section.getKeys(false)) {
            String value = section.getString(group);
            if (value != null) groups.put(group.toLowerCase(Locale.ROOT), value);
        }
        return new PrivilegeExpansion.Settings(groups, cfg.getString("placeholders.meta-key", "privilege"),
                cfg.getBoolean("placeholders.use-prefix", true), cfg.getString("placeholders.fallback", ""));
    }
    void start() {
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")
                || !Bukkit.getPluginManager().isPluginEnabled("LuckPerms")) {
            plugin.getLogger().info("Privilege placeholders require PlaceholderAPI and LuckPerms.");
            return;
        }
        try {
            expansion = new PrivilegeExpansion(settings(plugin.getConfig()), plugin.getPluginMeta().getVersion());
            if (expansion.register()) plugin.getLogger().info("Registered %packguardian_privilege% with PlaceholderAPI.");
            else { expansion = null; plugin.getLogger().warning("Could not register PackGuardian PlaceholderAPI expansion."); }
        } catch (LinkageError | RuntimeException e) {
            expansion = null;
            plugin.getLogger().log(Level.WARNING, "Could not initialize privilege placeholders.", e);
        }
    }
    void reload() { if (expansion != null) expansion.configure(settings(plugin.getConfig())); }
    void stop() { if (expansion != null) { expansion.unregister(); expansion = null; } }
    boolean active() { return expansion != null; }
}
