package ru.frutik.packguardian;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.ComponentSerializer;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Vanilla dialogs after acceptance; a boss bar while the native pack prompt may be open. */
final class PackLoadingScreen {
    private record Session(Player player, BossBar bar, boolean dialog, boolean dialogFailed,
                           String rendered, long updated) {}
    private final JavaPlugin plugin;
    private final Map<UUID, Session> sessions = new HashMap<>(); // Bukkit thread only
    private final MiniMessage mini = MiniMessage.miniMessage();
    private YamlConfiguration profile = new YamlConfiguration();
    private boolean enabled, dialogsAvailable;
    private int minProtocol, updateSeconds;

    PackLoadingScreen(JavaPlugin plugin) { this.plugin = plugin; }

    void reload() {
        closeAll();
        var config = plugin.getConfig();
        enabled = config.getBoolean("loading-screen.enabled", true);
        minProtocol = Math.max(771, config.getInt("loading-screen.minimum-protocol", 771));
        updateSeconds = Math.max(1, config.getInt("loading-screen.update-seconds", 2));
        Path folder = plugin.getDataFolder().toPath().resolve("windows");
        try {
            Files.createDirectories(folder);
            if (!Files.exists(folder.resolve("loading.yml"))) plugin.saveResource("windows/loading.yml", false);
            String name = config.getString("loading-screen.profile", "loading");
            if (name == null || !name.matches("[A-Za-z0-9_-]{1,64}")) throw new IOException("Invalid loading-screen.profile");
            Path file = folder.resolve(name + ".yml");
            if (!Files.isRegularFile(file)) throw new IOException("Window profile not found: " + file.getFileName());
            YamlConfiguration loaded = new YamlConfiguration();
            loaded.load(file.toFile());
            profile = loaded;
        } catch (Exception e) {
            plugin.getLogger().warning("Cannot load window profile: " + e.getMessage() + "; using bundled loading.yml");
            var resource = plugin.getResource("windows/loading.yml");
            if (resource == null) { enabled = false; return; }
            try (var reader = new java.io.InputStreamReader(resource, java.nio.charset.StandardCharsets.UTF_8)) {
                profile = YamlConfiguration.loadConfiguration(reader);
            } catch (IOException ignored) { enabled = false; return; }
        }
        dialogsAvailable = config.getBoolean("loading-screen.dialogs", true);
        if (enabled && dialogsAvailable) {
            try { dialog("sent", -1, 0); }
            catch (RuntimeException | LinkageError e) {
                dialogsAvailable = false;
                plugin.getLogger().warning("Loading dialog unavailable; using boss bar: " + e.getClass().getSimpleName());
            }
        }
    }

    private Component parse(String value) {
        return ((ComponentSerializer<Component, Component, String>) mini).deserialize(value == null ? "" : value);
    }

    private String stage(String stage) { return profile.getString("stages." + stage, stage); }
    private String bar(int percent) {
        int length = Math.max(1, Math.min(50, profile.getInt("bar.length", 20)));
        int filled = percent < 0 ? 0 : Math.min(length, (int) Math.round(length * percent / 100.0));
        return profile.getString("bar.filled", "▰").repeat(filled)
                + profile.getString("bar.empty", "▱").repeat(length - filled);
    }

    private String expand(String value, String stage, int percent, long size) {
        return (value == null ? "" : value).replace("{stage}", stage(stage))
                .replace("{bar}", bar(percent)).replace("{percent}", percent < 0 ? "—" : percent + "%")
                .replace("{size_mb}", String.format(Locale.ROOT, "%.2f", size / 1048576.0));
    }

    private Dialog dialog(String stage, int percent, long size) {
        int width = Math.max(1, Math.min(1024, profile.getInt("width", 280)));
        List<DialogBody> body = new ArrayList<>();
        String icon = profile.getString("item", "CLOCK");
        if (icon != null && !icon.isBlank()) {
            Material material = Material.matchMaterial(icon);
            if (material != null && material.isItem() && !material.isAir())
                body.add(DialogBody.item(new ItemStack(material)).showTooltip(false).showDecorations(false).build());
        }
        for (String line : profile.getStringList("body"))
            body.add(DialogBody.plainMessage(parse(expand(line, stage, percent, size)), width));
        var base = DialogBase.builder(parse(expand(profile.getString("title", "Loading"), stage, percent, size)))
                .pause(false).canCloseWithEscape(profile.getBoolean("can-close-with-escape", false))
                .afterAction(DialogBase.DialogAfterAction.NONE).body(body).build();
        var button = ActionButton.builder(parse(profile.getString("button", "Ожидание…"))).build();
        return Dialog.create(builder -> builder.empty().base(base).type(DialogType.notice(button)));
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String value, E fallback) {
        try { return Enum.valueOf(type, value.toUpperCase(Locale.ROOT)); }
        catch (RuntimeException e) { return fallback; }
    }

    void waiting(Player player) {
        if (!enabled || !player.isOnline() || sessions.containsKey(player.getUniqueId())) return;
        showBar(player, null, "preparing", -1, 0, System.nanoTime(), "preparing:-1:false", false);
    }

    void update(Player player, PackDelivery state) {
        if (!enabled || state == null || state.loaded() || !player.isOnline()) { close(player.getUniqueId()); return; }
        UUID id = player.getUniqueId();
        Session old = sessions.get(id);
        String stage = state.windowStage();
        int percent = state.sentPercent();
        boolean useDialog = dialogsAvailable && player.getProtocolVersion() >= minProtocol
                && !stage.equals("sent") && (old == null || !old.dialogFailed());
        String rendered = stage + ":" + percent + ":" + useDialog;
        long now = System.nanoTime();
        if (old != null && old.rendered().equals(rendered)) return;
        // A stage change must be displayed immediately.
        if (old != null && old.dialog() == useDialog && old.rendered().startsWith(stage + ":")
                && now - old.updated() < java.util.concurrent.TimeUnit.SECONDS.toNanos(updateSeconds)) return;
        if (useDialog) {
            try {
                Dialog screen = dialog(stage, percent, state.size);
                player.showDialog(screen);
                if (old != null && old.bar() != null) player.hideBossBar(old.bar());
                sessions.put(id, new Session(player, null, true, false, rendered, now));
                return;
            } catch (RuntimeException | LinkageError e) {
                plugin.getLogger().warning("Cannot show loading dialog to " + player.getName() + ": " + e.getClass().getSimpleName());
                useDialog = false;
            }
        }
        showBar(player, old, stage, percent, state.size, now, rendered, !useDialog && (old != null && old.dialogFailed()
                || dialogsAvailable && player.getProtocolVersion() >= minProtocol && !stage.equals("sent")));
    }

    private void showBar(Player player, Session old, String stage, int percent, long size, long now,
                         String rendered, boolean dialogFailed) {
        if (old != null && old.dialog()) player.closeDialog();
        String title = profile.getString("boss-bar.title", "{stage} {percent}");
        Component label = parse(expand(title, stage, percent, size));
        float progress = percent < 0 ? 0 : Math.max(0, Math.min(1, percent / 100f));
        BossBar bar = old == null ? null : old.bar();
        if (bar == null) {
            bar = BossBar.bossBar(label, progress,
                    enumValue(BossBar.Color.class, profile.getString("boss-bar.color", "PINK"), BossBar.Color.PINK),
                    enumValue(BossBar.Overlay.class, profile.getString("boss-bar.overlay", "PROGRESS"), BossBar.Overlay.PROGRESS));
            player.showBossBar(bar);
        } else { bar.name(label); bar.progress(progress); }
        sessions.put(player.getUniqueId(), new Session(player, bar, false, dialogFailed, rendered, now));
    }

    void close(UUID id) {
        Session session = sessions.remove(id);
        if (session == null) return;
        if (session.bar() != null) session.player().hideBossBar(session.bar());
        if (session.dialog()) session.player().closeDialog();
    }

    void closeAll() { for (UUID id : List.copyOf(sessions.keySet())) close(id); }
}
