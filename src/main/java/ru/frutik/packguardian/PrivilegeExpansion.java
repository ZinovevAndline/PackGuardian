package ru.frutik.packguardian;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.cacheddata.CachedMetaData;
import net.luckperms.api.model.user.User;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.*;

/** Internal PlaceholderAPI expansion. Uses LuckPerms' cached, contextual metadata. */
final class PrivilegeExpansion extends PlaceholderExpansion {
    record Settings(Map<String, String> groups, String metaKey, boolean usePrefix, String fallback) {
        Settings { groups = Map.copyOf(groups); }
    }
    private volatile Settings settings;
    private final String version;

    PrivilegeExpansion(Settings settings, String version) {
        this.settings = settings;
        this.version = version;
    }
    void configure(Settings next) { settings = next; }
    @Override public String getIdentifier() { return "packguardian"; }
    @Override public String getAuthor() { return "Frutik"; }
    @Override public String getVersion() { return version; }
    @Override public boolean persist() { return true; }
    @Override public boolean canRegister() { return true; }
    private static final Set<String> PLAYER_KEYS = Set.of("privilege", "rank", "group", "prefix", "suffix");

    @Override public List<String> getPlaceholders() {
        List<String> placeholders = new ArrayList<>(List.of("%packguardian_privilege%", "%packguardian_rank%",
                "%packguardian_group%", "%packguardian_prefix%", "%packguardian_suffix%"));
        settings.groups.keySet().stream().filter(key -> !isPlayerKey(key)).sorted()
                .forEach(key -> placeholders.add("%packguardian_" + key + "%"));
        return List.copyOf(placeholders);
    }

    private static boolean isPlayerKey(String key) {
        return PLAYER_KEYS.contains(key) || key.startsWith("meta_");
    }

    @Override public String onRequest(OfflinePlayer player, String params) {
        String key = params.toLowerCase(Locale.ROOT);
        Settings cfg = settings;
        // Named placeholders return the configured badge for any player, including console requests.
        // Keep existing player and meta placeholders reserved for backwards compatibility.
        if (!isPlayerKey(key)) return cfg.groups.get(key);
        if (player == null) return cfg.fallback;
        try {
            LuckPerms lp = LuckPermsProvider.get();
            User user = lp.getUserManager().getUser(player.getUniqueId());
            if (user == null) return cfg.fallback; // Never block a chat or TAB thread on storage.
            Player online = player.getPlayer();
            CachedMetaData meta = online == null ? user.getCachedData().getMetaData()
                    : lp.getPlayerAdapter(Player.class).getMetaData(online);
            String group = meta.getPrimaryGroup();
            String value = switch (key) {
                case "group" -> group;
                case "prefix" -> meta.getPrefix();
                case "suffix" -> meta.getSuffix();
                case "privilege", "rank" -> privilege(cfg, group,
                        cfg.metaKey.isBlank() ? null : meta.getMetaValue(cfg.metaKey), meta.getPrefix());
                default -> meta.getMetaValue(params.substring(5));
            };
            return value == null || value.isEmpty() ? cfg.fallback : value;
        } catch (IllegalStateException | IllegalArgumentException e) {
            return cfg.fallback;
        }
    }

    static String privilege(Settings cfg, String group, String meta, String prefix) {
        String value = group == null ? null : cfg.groups.get(group.toLowerCase(Locale.ROOT));
        if (value != null) return value;
        if (meta != null && !meta.isEmpty()) return meta;
        if (cfg.usePrefix && prefix != null && !prefix.isEmpty()) return prefix;
        return cfg.fallback;
    }
}
