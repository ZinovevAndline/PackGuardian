package ru.frutik.packguardian;

import net.kyori.adventure.text.Component;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.chat.ChatRenderer;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

public final class PackGuardianPlugin extends JavaPlugin implements PackGuardianApi, Listener, CommandExecutor, TabCompleter {
    private record Pack(Path path, String hash, long bytes, int files) {}
    private final ExecutorService builder = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PackGuardian-PackBuilder"); t.setDaemon(true); return t;
    });
    private final AtomicBoolean building = new AtomicBoolean(false);
    private volatile Pack current;
    private final String bootId = UUID.randomUUID().toString();
    private long revision;
    private volatile Snapshot snapshot;
    // Accessed on the Bukkit thread.
    private CompletableFuture<Snapshot> pendingCheck;

    @Override public Snapshot getActivePackSnapshot() { return snapshot; }

    @Override public CompletableFuture<Snapshot> requestSourceCheck() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("requestSourceCheck must run on the Bukkit thread");
        if (!active) return CompletableFuture.failedFuture(new IllegalStateException("PackGuardian is disabled"));
        if (pendingCheck == null || pendingCheck.isDone()) {
            pendingCheck = new CompletableFuture<>();
            startCheck(pendingCheck);
        }
        return pendingCheck;
    }

    private void startCheck(CompletableFuture<Snapshot> check) {
        if (!active || check.isDone()) { check.cancel(false); return; }
        try {
            if (!rebuild(false, check) && !check.isDone())
                Bukkit.getScheduler().runTaskLater(this, () -> startCheck(check), 5L);
        } catch (RuntimeException e) { check.completeExceptionally(e); }
    }
    private volatile String fingerprint;
    private volatile Path waitingFor;
    private volatile String assetWarning;
    private String configWarning;
    private volatile PackBadgeShadows.Glyphs badgeGlyphs = PackBadgeShadows.EMPTY;
    private volatile boolean hideBadgeShadow = true;
    private volatile Set<String> shadowFonts = Set.of();
    private volatile Optional<Set<Integer>> groupCodePoints = Optional.empty();
    @Override public Optional<Set<Integer>> getGroupCodePoints() { return groupCodePoints; }

    private volatile Set<Integer> shadowPoints = Set.of();
    private PackShadowPackets shadowPackets;
    private PrivilegeIntegration privilegeIntegration;
    private BukkitTask scanTask;
    private boolean active;

    @Override public void onEnable() {
        active = true;
        saveDefaultConfig();
        updateConfigurations();
        reloadConfig();
        configureBadgeShadows();
        privilegeIntegration = new PrivilegeIntegration(this);
        privilegeIntegration.start();
        Bukkit.getPluginManager().registerEvents(this, this);
        try {
            shadowPackets = new PackShadowPackets(getLogger(), this::formatBadgeShadows);
            configureShadowPackets();
            for (Player player : Bukkit.getOnlinePlayers()) shadowPackets.attach(player);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            getLogger().log(Level.WARNING, "TAB and direct chat shadow formatting unavailable on this server version. Paper chat formatting remains active.", e);
        }
        Objects.requireNonNull(getCommand("packguardian")).setExecutor(this);
        Objects.requireNonNull(getCommand("packguardian")).setTabCompleter(this);
        initTimers();
        rebuild(true, null);
    }

    @Override public void onDisable() {
        active = false;
        if (pendingCheck != null) pendingCheck.cancel(false);
        if (privilegeIntegration != null) privilegeIntegration.stop();
        if (shadowPackets != null) { shadowPackets.close(); shadowPackets = null; }
        if (scanTask != null) scanTask.cancel();
        badgeGlyphs = PackBadgeShadows.EMPTY;
        builder.shutdownNow();
    }

    private void updateConfigurations() {
        for (String name : List.of("config.yml")) {
            try {
                ConfigUpdater.Result result = ConfigUpdater.update(getDataFolder().toPath().resolve(name), getResource(name));
                if (!result.added().isEmpty()) getLogger().info("Added missing settings to " + name + ": " + String.join(", ", result.added()));
                if (!result.conflicts().isEmpty()) getLogger().warning("Could not add settings under non-section entries in " + name + ": " + String.join(", ", result.conflicts()));
            } catch (Exception e) {
                getLogger().log(Level.SEVERE, "Could not update " + name + "; existing file was not overwritten by the updater. Check YAML syntax and permissions.", e);
            }
        }
    }
    private void configureBadgeShadows() {
        hideBadgeShadow = getConfig().getBoolean("privileges.hide-chat-shadow", true);
        Set<String> fonts = new HashSet<>();
        for (String font : getConfig().getStringList("privileges.shadow-fonts")) {
            if (font.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) fonts.add(font);
            else getLogger().warning("Invalid privileges.shadow-fonts entry: " + font);
        }
        shadowFonts = Set.copyOf(fonts);
        Set<Integer> points = new HashSet<>();
        var groups = getConfig().getConfigurationSection("placeholders.groups");
        List<String> values = new ArrayList<>();
        if (groups != null) {
            for (String group : groups.getKeys(false)) values.add(groups.getString(group, ""));
        }
        groupCodePoints = PackBadgeShadows.ranks(values);
        points.addAll(PackBadgeShadows.groupPoints(values));
        for (String point : getConfig().getStringList("privileges.shadow-codepoints")) {
            try {
                String value = point.trim();
                int cp;
                if (value.startsWith("U+") || value.startsWith("u+")) cp = Integer.parseInt(value.substring(2), 16);
                else if (value.codePointCount(0, value.length()) == 1) cp = value.codePointAt(0);
                else throw new IllegalArgumentException();
                if (!Character.isValidCodePoint(cp) || (cp >= 0xD800 && cp <= 0xDFFF)) throw new IllegalArgumentException();
                points.add(cp);
            } catch (IllegalArgumentException e) { getLogger().warning("Invalid privileges.shadow-codepoints entry: " + point); }
        }
        shadowPoints = Set.copyOf(points);
    }
    private Component formatBadgeShadows(Component component) {
        return PackBadgeShadows.apply(component, badgeGlyphs, shadowFonts, shadowPoints);
    }
    private void configureShadowPackets() {
        if (shadowPackets != null) {
            shadowPackets.chat = hideBadgeShadow;
            shadowPackets.tab = getConfig().getBoolean("privileges.hide-tab-shadow", true);
        }
    }
    private void initTimers() {
        if (scanTask != null) scanTask.cancel();
        int interval = Math.max(10, getConfig().getInt("pack.check-for-changes-seconds", 60));
        scanTask = Bukkit.getScheduler().runTaskTimer(this, () -> rebuild(false, null), interval * 20L, interval * 20L);
    }

    private Path generated() { return getDataFolder().toPath().resolve("generated"); }
    private List<Path> sources() {
        Path base = getDataFolder().toPath().toAbsolutePath().normalize().getParent();
        List<Path> result = new ArrayList<>();
        for (String relative : getConfig().getStringList("pack.sources")) {
            if (relative == null || relative.isBlank()) continue;
            Path src = Path.of(relative);
            Path resolved = (src.isAbsolute() ? src : base.resolve(src)).normalize();
            // Both ModelEngine folder and .zip layouts are used in the wild.
            if (relative.replace('\\', '/').equalsIgnoreCase("ModelEngine/resource pack"))
                resolved = PackAssembler.modelSource(resolved);
            result.add(resolved);
        }
        return List.copyOf(result);
    }

    private boolean rebuild(boolean forced, CompletableFuture<Snapshot> check) {
        if (!building.compareAndSet(false, true)) return false;
        try {
            List<Path> inputs;
            try {
                PackCleaner.configure(this);
                inputs = sources();
                configWarning = null;
            } catch (IllegalArgumentException | IllegalStateException error) {
                String warning = "Сборка приостановлена • " + error.getMessage() + " • исправьте config.yml и выполните /packguardian reload";
                if (!warning.equals(configWarning)) getLogger().warning(warning);
                configWarning = warning;
                building.set(false);
                if (check != null) check.completeExceptionally(error);
                return false;
            }
            int limitMb = getConfig().getInt("pack.max-uncompressed-mb", 512);
            boolean optimizeAssets = getConfig().getBoolean("pack.optimize-assets", true);
            int keep = getConfig().getInt("pack.keep-generated-versions", 8);
            builder.execute(() -> {
            try {
                Path missingInput = PackAssembler.unavailableSource(inputs);
                if (missingInput != null) {
                    if (!missingInput.equals(waitingFor))
                        getLogger().warning("Waiting for pack source (directory or ZIP): " + missingInput);
                    waitingFor = missingInput;
                    assetWarning = null;
                    if (check != null) check.completeExceptionally(new NoSuchFileException(missingInput.toString()));
                    building.set(false);
                    return;
                }
                waitingFor = null;
                String newFingerprint = optimizeAssets + ":" + PackAssembler.fingerprint(inputs);
                Pack existing = current;
                if (!forced && newFingerprint.equals(fingerprint) && snapshot != null
                        && (existing == null || (Files.isRegularFile(existing.path())
                        && (check == null || PackAssembler.sha1(existing.path()).equals(existing.hash()))))) {
                    assetWarning = null;
                    Bukkit.getScheduler().runTask(this, () -> {
                        try {
                            if (check != null) {
                                if (active) check.complete(snapshot); else check.cancel(false);
                            }
                        } finally { building.set(false); }
                    });
                    return;
                }
                Optional<PackAssembler.Built> assembled = PackAssembler.build(inputs, generated(), limitMb, optimizeAssets);
                if (!newFingerprint.equals(optimizeAssets + ":" + PackAssembler.fingerprint(inputs)))
                    throw new java.io.IOException("Inputs changed during pack assembly; the active pack was retained");
                if (assembled.isEmpty()) {
                    // A disappearing mount must not clear a working local pack on a timer.
                    if (existing != null && !forced) throw new PackAssembler.NoAssets();
                    Bukkit.getScheduler().runTask(this, () -> {
                        try {
                            if (!active) { if (check != null) check.cancel(false); return; }
                            assetWarning = null;
                            fingerprint = newFingerprint;
                            current = null;
                            badgeGlyphs = PackBadgeShadows.EMPTY;
                            if (snapshot == null || !snapshot.sha1().isEmpty()) {
                                // A complete, disabled glyph source with no publishable SHA-1.
                                publish(new Snapshot(1, bootId, ++revision, "", 0, Set.of(), false, true));
                                getLogger().info("Только общий пак. Локальных ресурсов нет.");
                            }
                            if (check != null) check.complete(snapshot);
                        } finally { building.set(false); }
                    });
                    return;
                }
                PackAssembler.Built result = assembled.get();
                if (!result.missing().isEmpty())
                    throw new java.io.IOException("Pack sources unavailable; the active pack was retained: " + result.missing());
                Pack pack = new Pack(result.file(), result.sha1(), result.size(), result.files());

                Bukkit.getScheduler().runTask(this, () -> {
                    try {
                    if (!active) { if (check != null) check.cancel(false); return; }
                    boolean changed = current == null || !current.hash().equals(pack.hash());
                    assetWarning = null;
                    current = pack;
                    badgeGlyphs = result.badgeGlyphs();
                    fingerprint = newFingerprint;
                    if (changed || snapshot == null || !snapshot.fonts().equals(result.fonts())
                            || snapshot.enabled() != result.privilegesEnabled()) {
                        publish(new Snapshot(1, bootId, ++revision, pack.hash(), pack.bytes(),
                                result.fonts(), result.privilegesEnabled(), true));
                    }
                    if (check != null) check.complete(snapshot);
                    // Pruning must not remove the previously active ZIP before publication.
                    builder.execute(() -> PackAssembler.prune(generated(), keep, pack.hash()));
                    if (changed) {
                        getLogger().info("Ready: " + pack.files() + " files, " + pack.bytes() + " bytes, SHA1=" + pack.hash());
                    }
                    } finally { building.set(false); }
                });
            } catch (PackAssembler.NoAssets e) {
                String warning = e.getMessage() + " Источники • " + inputs;
                if (!warning.equals(assetWarning)) getLogger().warning(warning);
                assetWarning = warning;
                if (check != null) check.completeExceptionally(e);
                building.set(false);
            } catch (Exception e) {
                getLogger().log(Level.SEVERE, "Pack build failed; active pack retained: " + e.getMessage(), e);
                if (check != null) check.completeExceptionally(e);
                building.set(false);
            }
            });
        } catch (RuntimeException e) { building.set(false); throw e; }
        return true;
    }

    private void publish(Snapshot ready) {
        snapshot = ready;
        try { Bukkit.getPluginManager().callEvent(new PackGuardianPackReadyEvent(ready)); }
        catch (RuntimeException e) { getLogger().log(Level.WARNING, "Pack listener failed", e); }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        if (!hideBadgeShadow) return;
        PackBadgeShadows.Glyphs glyphs = badgeGlyphs;
        Set<String> fonts = shadowFonts;
        Set<Integer> points = shadowPoints;
        ChatRenderer original = event.renderer();
        event.renderer((source, displayName, message, viewer) ->
                PackBadgeShadows.apply(original.render(source, displayName, message, viewer), glyphs, fonts, points));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onShadowJoin(PlayerJoinEvent event) {
        if (shadowPackets != null) shadowPackets.attach(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onShadowQuit(PlayerQuitEvent event) {
        if (shadowPackets != null) shadowPackets.detach(event.getPlayer());
    }


    @Override public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!sender.hasPermission("packguardian.admin")) return true;
        String action = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "status" -> {
                Snapshot ready = snapshot;
                Path missing = waitingFor;
                if (missing != null) sender.sendMessage("Ожидание папки или ZIP из pack.sources • " + missing);
                if (configWarning != null) sender.sendMessage(configWarning);
                String warning = assetWarning;
                if (warning != null) sender.sendMessage(warning);
                sender.sendMessage("PackGuardian • сборка: " + (building.get() ? "в процессе" : "ожидание"));
                sender.sendMessage(ready == null ? "Нет готового архива" :
                        ready.sha1().isEmpty() ? "Только общий пак • локальный ZIP не создаётся" :
                        "SHA-1: " + ready.sha1() + " • " + ready.size() + " байт • complete=" + ready.complete());
                if (shadowPackets != null) sender.sendMessage("TAB • подключений: " + shadowPackets.attachedCount()
                        + ", обработано: " + shadowPackets.changedTabPackets() + "/" + shadowPackets.tabPackets());
                sender.sendMessage("Публикация: /andline status • выдача: AndlineBridge");
            }
            case "reload", "rebuild" -> {
                if (building.get()) {
                    sender.sendMessage("Сборка уже выполняется.");
                    return true;
                }
                if (action.equals("reload")) {
                    reloadConfig();
                    configureBadgeShadows();
                    configureShadowPackets();
                    privilegeIntegration.reload();
                    initTimers();
                }
                if (rebuild(true, null)) sender.sendMessage("Начата проверка ресурсов.");
                else if (configWarning != null) sender.sendMessage(configWarning);
            }
            default -> { return false; }
        }
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (!sender.hasPermission("packguardian.admin") || args.length != 1) return List.of();
        return List.of("status", "rebuild", "reload").stream()
                .filter(name -> name.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
    }
}
