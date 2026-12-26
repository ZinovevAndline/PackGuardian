package ru.frutik.packguardian;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.minimessage.MiniMessage;
import io.papermc.paper.event.player.AsyncChatEvent;
import io.papermc.paper.chat.ChatRenderer;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.entity.HumanEntity;
import org.bukkit.event.*;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

public final class PackGuardianPlugin extends JavaPlugin implements PackGuardianApi, Listener, CommandExecutor, TabCompleter {
    private record Pack(Path path, String hash, long bytes, int files) {}
    private record Hosting(boolean enabled, String bind, int port, String base, PackSecurity.Settings security, int writeIdle) {}
    private Hosting hosting;
    private PackDelivery.Policy delivery;
    private final Map<UUID, PackDelivery> states = new HashMap<>();
    private final Set<UUID> joining = new HashSet<>();
    // A login may include multiple pack requests. Only the first success gets a chat greeting.
    private final Set<UUID> loadedNotified = new HashSet<>();
    private final ExecutorService builder = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PackGuardian-PackBuilder"); t.setDaemon(true); return t;
    });
    private final AtomicBoolean building = new AtomicBoolean(false);
    private final MiniMessage mini = MiniMessage.miniMessage();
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
            if (!rebuild(false, false, check))
                Bukkit.getScheduler().runTaskLater(this, () -> startCheck(check), 5L);
        } catch (RuntimeException e) { check.completeExceptionally(e); }
    }
    private volatile String fingerprint;
    private volatile PackBadgeShadows.Glyphs badgeGlyphs = PackBadgeShadows.EMPTY;
    private volatile boolean hideBadgeShadow = true;
    private volatile Set<String> shadowFonts = Set.of();
    private volatile Set<Integer> shadowPoints = Set.of();
    private PackShadowPackets shadowPackets;
    private PrivilegeIntegration privilegeIntegration;
    private PackLoadingScreen loadingScreen;
    private FileConfiguration messages;
    private PackHttpServer web;
    private PackSecurity security;
    private BukkitTask scanTask, timeoutTask;
    private boolean active;

    @Override public void onEnable() {
        active = true;
        saveDefaultConfig();
        saveResourceIfMissing("messages.yml");
        updateConfigurations();
        reloadConfig();
        readMessages();
        configureBadgeShadows();
        loadingScreen = new PackLoadingScreen(this);
        loadingScreen.reload();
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
        for (Player player : Bukkit.getOnlinePlayers()) if (!bypass(player)) joining.add(player.getUniqueId());
        initTimers();
        restartWeb();
        rebuild(true, false);
        getLogger().info("PackGuardian " + getPluginMeta().getVersion() + " loaded. Source ZIPs/folders -> single pack -> mandatory join prompt.");
    }

    @Override public void onDisable() {
        active = false;
        if (loadingScreen != null) loadingScreen.closeAll();
        if (pendingCheck != null) pendingCheck.cancel(false);
        if (privilegeIntegration != null) privilegeIntegration.stop();
        if (shadowPackets != null) { shadowPackets.close(); shadowPackets = null; }
        if (scanTask != null) scanTask.cancel();
        if (timeoutTask != null) timeoutTask.cancel();
        if (web != null) web.close();
        web = null;
        if (security != null) security.clear();
        states.clear();
        joining.clear();
        loadedNotified.clear();
        badgeGlyphs = PackBadgeShadows.EMPTY;
        builder.shutdownNow();
    }

    private void saveResourceIfMissing(String filename) {
        if (!Files.exists(getDataFolder().toPath().resolve(filename))) saveResource(filename, false);
    }
    private void updateConfigurations() {
        for (String name : List.of("config.yml", "messages.yml")) {
            try {
                ConfigUpdater.Result result = ConfigUpdater.update(getDataFolder().toPath().resolve(name), getResource(name));
                if (!result.added().isEmpty()) getLogger().info("Added missing settings to " + name + ": " + String.join(", ", result.added()));
                if (!result.conflicts().isEmpty()) getLogger().warning("Could not add settings under non-section entries in " + name + ": " + String.join(", ", result.conflicts()));
            } catch (Exception e) {
                getLogger().log(Level.SEVERE, "Could not update " + name + "; existing file was not overwritten by the updater. Check YAML syntax and permissions.", e);
            }
        }
    }
    private void readMessages() {
        messages = YamlConfiguration.loadConfiguration(getDataFolder().toPath().resolve("messages.yml").toFile());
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
    private Component text(String raw) {
        // Bind to the inherited interface method (erased signature Object -> Component).
        return ((net.kyori.adventure.text.serializer.ComponentSerializer<Component, Component, String>) mini)
                .deserialize(raw == null ? "" : raw);
    }
    private Component message(String key) {
        String source = messages.getString(key, key);
        return text(source.replace("{prefix}", messages.getString("prefix", "")));
    }
    private Component formatted(String key, String placeholder, String value) {
        return text(messages.getString(key, "").replace("{prefix}", messages.getString("prefix", ""))
                .replace(placeholder, value));
    }
    /** Blank or missing optional message entries never generate an empty chat line. */
    private void tell(CommandSender sender, String key) {
        String raw = messages.getString(key, key);
        if (raw == null || raw.isBlank()) return;
        sender.sendMessage(message(key));
    }

    private void initTimers() {
        delivery = new PackDelivery.Policy(getConfig().getInt("delivery.timeout-seconds", 240),
                getConfig().getInt("delivery.apply-timeout-seconds", 300),
                getConfig().getInt("delivery.max-retries", 1),
                getConfig().getBoolean("delivery.kick-on-timeout", true));
        if (scanTask != null) scanTask.cancel();
        if (timeoutTask != null) timeoutTask.cancel();
        int interval = Math.max(10, getConfig().getInt("pack.check-for-changes-seconds", 60));
        scanTask = Bukkit.getScheduler().runTaskTimer(this, () -> rebuild(false), interval * 20L, interval * 20L);
        timeoutTask = Bukkit.getScheduler().runTaskTimer(this, this::checkTimeouts, 20L, 20L);
    }

    private void restartWeb() {
        PackSecurity.Settings limits = new PackSecurity.Settings(
                getConfig().getBoolean("security.enabled", true),
                getConfig().getInt("security.token-ttl-seconds", 600),
                getConfig().getInt("security.max-downloads-per-token", 5),
                getConfig().getInt("security.max-concurrent-downloads-per-token", 2),
                getConfig().getInt("security.max-requests-per-ip-per-minute", 240),
                getConfig().getInt("security.max-active-tokens", 10000));
        Hosting next = new Hosting(getConfig().getBoolean("hosting.enabled", true),
                getConfig().getString("hosting.bind-host", "0.0.0.0"), getConfig().getInt("hosting.port", 8083),
                getConfig().getString("hosting.public-url", "").trim(), limits,
                Math.max(5, getConfig().getInt("hosting.write-idle-seconds", 30)));
        if (limits.enabled() && limits.ttlSeconds() < 2L * delivery.idleSeconds()) {
            getLogger().warning("Token TTL is " + limits.ttlSeconds()
                    + "s. Allow at least twice delivery.timeout-seconds to cover a late acceptance and a download retry.");
        }
        if (web != null && next.equals(hosting)) return; // keep active connections and grants across a normal reload
        if (web != null) { web.close(); web = null; }
        if (security != null) security.clear();
        hosting = next;
        security = new PackSecurity(limits);
        if (!next.enabled()) return;
        try {
            String bind = next.bind();
            int port = next.port();
            if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid hosting.port");
            URI publicUri = null;
            String publicBaseProblem = null;
            try { publicUri = configuredPublicUri(); }
            catch (Exception e) { publicBaseProblem = e.getMessage(); }
            String mountPath = publicUri == null ? "" : PackHttpServer.normalizeBasePath(publicUri.getRawPath());
            web = new PackHttpServer(bind, port, generated(), security, mountPath, getLogger(), next.writeIdle());
            getLogger().info("HTTP pack server listening on " + bind + ":" + port
                    + " write-idle=" + next.writeIdle() + "s"
                    + (publicUri == null ? " (public URL invalid)" : "; advertised base=" + publicBase(publicUri)));
            if (publicUri == null) {
                getLogger().warning("hosting.public-url is invalid: " + publicBaseProblem);
            } else {
                int advertisedPort = effectivePort(publicUri);
                if (advertisedPort != port) {
                    getLogger().warning("hosting.public-url uses port " + advertisedPort + " but the plugin binds local port " + port
                            + "; this requires a working reverse proxy or port-forward from the advertised port to " + port + ".");
                }
                if ("https".equalsIgnoreCase(publicUri.getScheme())) {
                    getLogger().warning("The embedded HTTP server does not provide TLS. An HTTPS hosting.public-url requires an HTTPS reverse proxy forwarding to this HTTP port.");
                }
            }
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "Unable to start HTTP hosting on "
                    + getConfig().getString("hosting.bind-host", "0.0.0.0") + ":"
                    + getConfig().getInt("hosting.port", 8083)
                    + ". Check the bind address, local port conflicts, and port range.", e);
        }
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
            if (!Files.exists(resolved) && relative.replace('\\', '/').equalsIgnoreCase("ModelEngine/resource pack")) {
                Path alternative = base.resolve("ModelEngine/resource pack.zip").normalize();
                if (Files.exists(alternative)) resolved = alternative;
            }
            result.add(resolved);
        }
        return List.copyOf(result);
    }

    /** Async: disk traversal, ZIP assembly, hashing. Sync: Bukkit API and player packet send. */
    private boolean rebuild(boolean forced) { return rebuild(forced, false); }
    private boolean rebuild(boolean forced, boolean sendEvenUnchanged) {
        return rebuild(forced, sendEvenUnchanged, null);
    }

    private boolean rebuild(boolean forced, boolean sendEvenUnchanged, CompletableFuture<Snapshot> check) {
        if (!building.compareAndSet(false, true)) return false;
        try {
            PackCleaner.configure(this);
            List<Path> inputs = sources();
            int limitMb = getConfig().getInt("pack.max-uncompressed-mb", 512);
            boolean reSend = getConfig().getBoolean("pack.resend-on-change", true);
            int keep = getConfig().getInt("pack.keep-generated-versions", 8);
            builder.execute(() -> {
            try {
                String newFingerprint = PackAssembler.fingerprint(inputs);
                Pack existing = current;
                if (!forced && newFingerprint.equals(fingerprint) && snapshot != null && existing != null
                        && Files.isRegularFile(existing.path())
                        && (check == null || PackAssembler.sha1(existing.path()).equals(existing.hash()))) {
                    Bukkit.getScheduler().runTask(this, () -> {
                        try {
                            if (check != null) {
                                if (active) check.complete(snapshot); else check.cancel(false);
                            }
                        } finally { building.set(false); }
                    });
                    return;
                }
                PackAssembler.Built result = PackAssembler.build(inputs, generated(), limitMb);
                if (!newFingerprint.equals(PackAssembler.fingerprint(inputs)))
                    throw new java.io.IOException("Inputs changed during pack assembly; the active pack was retained");
                if (!result.missing().isEmpty() && existing != null)
                    throw new java.io.IOException("Pack sources unavailable; the active pack was retained: " + result.missing());
                Pack pack = new Pack(result.file(), result.sha1(), result.size(), result.files());
                for (String missing : result.missing()) getLogger().warning("Source not found: " + missing);
                Bukkit.getScheduler().runTask(this, () -> {
                    try {
                    if (!active) { if (check != null) check.cancel(false); return; }
                    boolean initial = current == null;
                    boolean changed = initial || !current.hash().equals(pack.hash());
                    current = pack;
                    badgeGlyphs = result.badgeGlyphs();
                    fingerprint = newFingerprint;
                    boolean complete = result.missing().isEmpty();
                    boolean publish = changed || snapshot == null || !snapshot.fonts().equals(result.fonts())
                            || snapshot.enabled() != result.privilegesEnabled() || snapshot.complete() != complete;
                    if (publish) {
                        snapshot = new Snapshot(1, bootId, ++revision, pack.hash(), pack.bytes(),
                                result.fonts(), result.privilegesEnabled(), complete);
                        try { Bukkit.getPluginManager().callEvent(new PackGuardianPackReadyEvent(snapshot)); }
                        catch (RuntimeException e) { getLogger().log(Level.WARNING, "Pack listener failed", e); }
                    }
                    if (check != null) check.complete(snapshot);
                    // Pruning must not remove the previously active ZIP before publication.
                    builder.execute(() -> PackAssembler.prune(generated(), keep, pack.hash()));
                    if (changed) {
                        getLogger().info("Ready: " + pack.files() + " files, " + pack.bytes() + " bytes, SHA1=" + pack.hash());
                    }
                    if (initial || (changed && reSend) || sendEvenUnchanged) sendToAll();
                    } finally { building.set(false); }
                });
            } catch (Exception e) {
                getLogger().log(Level.SEVERE, "Pack build failed; active pack retained: " + e.getMessage(), e);
                if (check != null) check.completeExceptionally(e);
                try {
                    Bukkit.getScheduler().runTask(this, () -> {
                        try {
                            if (current == null) {
                                if (loadingScreen != null) loadingScreen.closeAll();
                                joining.clear();
                            }
                        }
                        finally { building.set(false); }
                    });
                } catch (RuntimeException disabled) { building.set(false); }
            }
            });
        } catch (RuntimeException e) { building.set(false); throw e; }
        return true;
    }

    private URI configuredPublicUri() {
        String base = getConfig().getString("hosting.public-url", "").trim();
        if (base.isEmpty()) throw new IllegalArgumentException("value is empty");
        URI uri = URI.create(base);
        String host = uri.getHost();
        if (host == null || host.isBlank()) throw new IllegalArgumentException("URL must include a valid host name or IP address");
        if (host.equalsIgnoreCase("CHANGE_ME")) throw new IllegalArgumentException("replace CHANGE_ME with an address reachable by players");
        if (host.equals("0.0.0.0") || host.replace("[", "").replace("]", "").equals("::")) {
            throw new IllegalArgumentException("an unspecified address (0.0.0.0 or ::) is for binding, not for clients");
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("only http:// or https:// URLs are supported");
        }
        if (!uri.isAbsolute() || uri.isOpaque()) throw new IllegalArgumentException("URL must be absolute");
        if (uri.getQuery() != null || uri.getFragment() != null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("query, fragment, and user-info are not allowed in hosting.public-url");
        }
        if (uri.getPort() == 0 || uri.getPort() > 65535) throw new IllegalArgumentException("URL port must be between 1 and 65535");
        PackHttpServer.normalizeBasePath(uri.getRawPath());
        return uri;
    }
    private static int effectivePort(URI uri) {
        if (uri.getPort() > 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }
    private static String publicBase(URI uri) {
        String path = PackHttpServer.normalizeBasePath(uri.getRawPath());
        return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority() + path;
    }
    private String url(Pack pack) {
        if (web == null) return null;
        try { return publicBase(configuredPublicUri()) + "/" + pack.hash() + ".zip"; }
        catch (Exception ignored) { return null; }
    }
    private boolean sendPack(Player player) { return sendPack(player, 1, false); }

    private boolean sendPack(Player player, int attempt, boolean force) {
        if (!player.isOnline()) return false;
        UUID owner = player.getUniqueId();
        if (bypass(player)) { forget(owner); return false; }
        Pack pack = current;
        if (pack == null) {
            if (!building.get()) {
                joining.remove(owner);
                if (loadingScreen != null) loadingScreen.close(owner);
            } else if (loadingScreen != null) loadingScreen.waiting(player);
            tell(player, "waiting");
            return false;
        }
        joining.remove(owner);
        PackDelivery previous = states.get(owner);
        if (!force && previous != null && previous.hash.equals(pack.hash())) return false;
        String address = url(pack);
        if (address == null) {
            if (previous == null && loadingScreen != null) loadingScreen.close(owner);
            tell(player, "not-configured");
            getLogger().warning("Pack is built but hosting.public-url is invalid or HTTP hosting is unavailable.");
            return false;
        }
        PackDelivery next = new PackDelivery(pack.hash(), pack.bytes(), attempt, security.enabled(), System.nanoTime(), previous == null && !force);
        try {
            security.revoke(owner);
            String secured = security.issue(address, pack.hash(), owner, next.transfer);
            boolean replace = getConfig().getBoolean("delivery.clear-other-server-packs", true);
            ResourcePackRequest request = ResourcePackRequest.resourcePackRequest()
                    .packs(ResourcePackInfo.resourcePackInfo(next.id, URI.create(secured), pack.hash()))
                    .replace(replace)
                    .required(getConfig().getBoolean("delivery.required", true))
                    .prompt(text(getConfig().getString("delivery.prompt", "Accept the server pack")))
                    .build();
            states.put(owner, next);
            if (!replace && previous != null) player.removeResourcePack(previous.id);
            player.sendResourcePacks(request);
        } catch (Exception e) {
            // Exceptions from the request builder may contain the URL.
            getLogger().warning("Unable to send pack to " + player.getName() + " (" + e.getClass().getSimpleName() + ")");
            forget(owner);
            tell(player, "not-ready");
            return false;
        }
        getLogger().info("Pack delivery " + player.getName() + " " + next.describe(System.nanoTime()));
        if (loadingScreen != null) loadingScreen.update(player, next);
        if (attempt == 1) tell(player, "sending");
        else if (getConfig().getBoolean("delivery.notify-retries", false)) tell(player, "retrying");
        return true;
    }

    private void sendToAll() {
        for (Player p : Bukkit.getOnlinePlayers()) sendPack(p);
    }

    private void forget(UUID owner) {
        if (loadingScreen != null) loadingScreen.close(owner);
        states.remove(owner);
        joining.remove(owner);
        if (security != null) security.revoke(owner);
    }

    private boolean bypass(Player p) {
        return getConfig().getBoolean("delivery.allow-bypass-permission", false) && p.hasPermission("packguardian.bypass");
    }
    private boolean pending(Player p) {
        PackDelivery state = states.get(p.getUniqueId());
        return !bypass(p) && (joining.contains(p.getUniqueId()) || state != null && !state.loaded());
    }
    private boolean gated(Player p) {
        return getConfig().getBoolean("delivery.block-until-loaded", true) && pending(p);
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (bypass(player)) return;
        joining.add(player.getUniqueId());
        if (loadingScreen != null) loadingScreen.waiting(player);
        int delay = Math.max(1, getConfig().getInt("delivery.join-delay-ticks", 20));
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.isOnline() && joining.contains(player.getUniqueId())) sendPack(player);
        }, delay);
    }
    @EventHandler public void onQuit(PlayerQuitEvent event) {
        UUID owner = event.getPlayer().getUniqueId();
        loadedNotified.remove(owner);
        forget(owner);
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

    @EventHandler public void onStatus(PlayerResourcePackStatusEvent event) {
        Player player = event.getPlayer();
        UUID owner = player.getUniqueId();
        PackDelivery state = states.get(owner);
        if (state == null || !state.matches(event.getID())) return;
        if (bypass(player)) { forget(owner); return; }
        long now = System.nanoTime();
        switch (event.getStatus()) {
            case ACCEPTED, DOWNLOADED -> {
                PackDelivery.Stage stage = event.getStatus() == PlayerResourcePackStatusEvent.Status.ACCEPTED
                        ? PackDelivery.Stage.ACCEPTED : PackDelivery.Stage.DOWNLOADED;
                if (state.advance(stage, now)) {
                    getLogger().info("Pack delivery " + player.getName() + " " + state.describe(now));
                    if (loadingScreen != null) loadingScreen.update(player, state);
                }
            }
            case SUCCESSFULLY_LOADED -> {
                state.advance(PackDelivery.Stage.LOADED, now);
                if (loadingScreen != null) loadingScreen.close(owner);
                security.revoke(owner);
                getLogger().info("Pack delivery " + player.getName() + " SUCCESSFULLY_LOADED " + state.describe(now));
                if (loadedNotified.add(owner)) tell(player, "loaded");
            }
            case DECLINED, DISCARDED -> {
                getLogger().info("Pack delivery " + player.getName() + " " + event.getStatus() + " " + state.describe(now));
                forget(owner);
                if (getConfig().getBoolean("delivery.kick-on-decline", true)) player.kick(message("kick-declined"));
            }
            case FAILED_DOWNLOAD, FAILED_RELOAD, INVALID_URL -> {
                if (event.getStatus() == PlayerResourcePackStatusEvent.Status.FAILED_DOWNLOAD) {
                    if (state.retryPending() || retry(player, state, "FAILED_DOWNLOAD")) return;
                }
                String reason = switch (event.getStatus()) {
                    case FAILED_DOWNLOAD -> "Check the HTTP route and client log.";
                    case FAILED_RELOAD -> "Check pack.mcmeta, assets and client log.";
                    default -> "Check hosting.public-url.";
                };
                getLogger().warning("Pack delivery " + player.getName() + " " + event.getStatus() + " "
                        + state.describe(now) + " " + reason);
                forget(owner);
                if (getConfig().getBoolean("delivery.kick-on-download-error", true)) player.kick(message("kick-failed"));
            }
        }
    }

    private boolean retry(Player player, PackDelivery state, String reason) {
        if (!state.scheduleRetry(delivery)) return false;
        UUID owner = player.getUniqueId();
        getLogger().warning("Pack delivery " + player.getName() + " " + reason + " " + state.describe(System.nanoTime()));
        // Allow late client acknowledgements and a recovering HTTP transfer during backoff.
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (states.get(owner) != state || !player.isOnline()) return;
            if (bypass(player)) { forget(owner); return; }
            if (!state.retryPending() || state.loaded() || state.applying()) return;
            state.cancelRetry();
            if (!reason.equals("FAILED_DOWNLOAD") && state.transferring()) return;
            if (!reason.equals("FAILED_DOWNLOAD") && state.check(delivery, System.nanoTime()) != PackDelivery.Action.RETRY) return;
            if (!sendPack(player, state.attempt + 1, true)) {
                forget(owner);
                boolean kick = reason.equals("FAILED_DOWNLOAD")
                        ? getConfig().getBoolean("delivery.kick-on-download-error", true) : delivery.kickOnTimeout();
                if (kick) player.kick(message("kick-failed"));
            }
        }, 40L);
        return true;
    }

    private void checkTimeouts() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID owner = player.getUniqueId();
            PackDelivery st = states.get(owner);
            if (st == null || st.loaded()) continue;
            if (bypass(player)) { forget(owner); continue; }
            if (loadingScreen != null) loadingScreen.update(player, st);
            long now = System.nanoTime();
            switch (st.check(delivery, now)) {
                case WAIT -> { }
                case RETRY -> retry(player, st, st.writeStalled() ? "WRITE_STALL"
                        : st.interrupted(now) ? "HTTP_INTERRUPTED" : "IDLE");
                case TIMEOUT -> {
                    getLogger().warning("Pack delivery " + player.getName() + " TIMEOUT " + st.describe(now)
                            + (st.applying() ? " No client confirmation of application. Check client latest.log."
                            : st.writeStalled() ? " HTTP socket stopped accepting ZIP bytes. Check the client and proxy logs."
                            : " Check client latest.log and the HTTP route. A cached pack may skip GET."));
                    forget(owner);
                    player.kick(message("kick-timeout"));
                }
            }
        }
    }
    @EventHandler(ignoreCancelled = true) public void onMove(PlayerMoveEvent e) {
        if (!gated(e.getPlayer()) || e.getTo() == null) return;
        // Rotate camera freely; only block actual position changes.
        if (e.getFrom().getX() != e.getTo().getX() || e.getFrom().getY() != e.getTo().getY() || e.getFrom().getZ() != e.getTo().getZ()) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void onInteract(PlayerInteractEvent e) { if (gated(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void onBreak(BlockBreakEvent e) { if (gated(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void onPlace(BlockPlaceEvent e) { if (gated(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void onDrop(PlayerDropItemEvent e) { if (gated(e.getPlayer())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void onDamage(EntityDamageByEntityEvent e) {
        if (e.getDamager() instanceof Player p && gated(p)) e.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onProtectedPlayerHit(EntityDamageByEntityEvent event) {
        if (event.getEntity() instanceof Player player
                && getConfig().getBoolean("delivery.protect-from-attacks-until-loaded", true)
                && !bypass(player) && (joining.contains(player.getUniqueId()) || pending(player))) {
            event.setCancelled(true);
        }
    }
    @EventHandler(ignoreCancelled = true) public void onInventory(InventoryClickEvent e) {
        HumanEntity clicker = ((org.bukkit.event.inventory.InventoryInteractEvent) e).getWhoClicked();
        if (clicker instanceof Player p && gated(p)) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void onCommandPreprocess(PlayerCommandPreprocessEvent e) {
        if (!gated(e.getPlayer()) || !getConfig().getBoolean("delivery.block-commands", false)) return;
        String cmd = e.getMessage().substring(1).split(" ", 2)[0].toLowerCase(Locale.ROOT);
        if (!getConfig().getStringList("delivery.allowed-commands").contains(cmd)) e.setCancelled(true);
    }

    @Override public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!sender.hasPermission("packguardian.admin")) { tell(sender, "no-permission"); return true; }
        if (args.length == 0) { tell(sender, "usage"); return true; }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "status" -> {
                if (args.length > 1) {
                    Player target = Bukkit.getPlayerExact(args[1]);
                    if (target == null) { tell(sender, "unknown-player"); return true; }
                    PackDelivery state = states.get(target.getUniqueId());
                    sender.sendMessage("§dPackGuardian §f" + target.getName() + " "
                            + (state != null ? state.describe(System.nanoTime())
                            : joining.contains(target.getUniqueId()) ? "waiting for pack" : "no active request"));
                    return true;
                }
                Pack pack = current;
                sender.sendMessage("§dDelivery: §fidle=" + delivery.idleSeconds() + "s, apply=" + delivery.applySeconds()
                        + "s, retries=" + delivery.retries() + ", kick-on-timeout=" + delivery.kickOnTimeout()
                        + ", HTTP write-idle=" + hosting.writeIdle() + "s");
                sender.sendMessage("§dPackGuardian §f| running=" + active + ", hosting=" + (web != null) + ", building=" + building.get());
                  sender.sendMessage("§dBadge shadows: §fchat=" + hideBadgeShadow
                          + ", tab=" + (shadowPackets != null && shadowPackets.tab)
                          + ", packet handler=" + (shadowPackets != null ? "ready" : "unavailable")
                          + ", channels=" + (shadowPackets != null ? shadowPackets.attachedCount() : 0)
                          + ", tab packets=" + (shadowPackets != null ? shadowPackets.tabPackets() : 0)
                          + ", rewritten=" + (shadowPackets != null ? shadowPackets.changedTabPackets() : 0)
                          + ", fonts=" + badgeGlyphs.fonts().size() + ", explicit codepoints=" + shadowPoints.size());
                  sender.sendMessage("§dPrivilege placeholders: §f" + (privilegeIntegration != null && privilegeIntegration.active()
                          ? "registered" : "unavailable (requires LuckPerms and PlaceholderAPI)"));
                  sender.sendMessage("§dPack formats: §f" + (getConfig().getBoolean("compatibility.enabled", true)
                          ? getConfig().getInt("compatibility.min-format", 75) + ".." + getConfig().getInt("compatibility.max-format", Integer.MAX_VALUE)
                          : "automatic range disabled"));
                sender.sendMessage("§dHTTP bind: §f" + getConfig().getString("hosting.bind-host", "0.0.0.0") + ":" + getConfig().getInt("hosting.port", 8083));
                try {
                    URI publicUri = configuredPublicUri();
                    sender.sendMessage("§dPublic base: §f" + publicBase(publicUri) + " (external reachability is not checked here)");
                } catch (Exception e) {
                    sender.sendMessage("§dPublic base: §cINVALID — " + e.getMessage());
                }
                sender.sendMessage("§dSources: §f" + getConfig().getStringList("pack.sources"));
                if (pack == null) tell(sender, "not-built");
                else {
                    sender.sendMessage("§dSHA1: §f" + pack.hash());
                    sender.sendMessage("§dZIP: §f" + (Files.isRegularFile(pack.path()) ? "present" : "MISSING")
                            + ", " + (pack.bytes() / 1048576.0) + " MB, files=" + pack.files());
                    if (url(pack) == null) sender.sendMessage("§dURL: §cNOT CONFIGURED");
                    else if (security != null && security.enabled()) sender.sendMessage("§dURL: §fPROTECTED (unique token issued only to players)");
                    else sender.sendMessage("§dURL: §f" + url(pack));
                    sender.sendMessage("§dSecurity: §f" + (security == null ? "not configured" : security.enabled() ? "ON; active tokens=" + security.activeTokens() + ", TTL=" + security.ttlSeconds() + "s" : "OFF"));
                }
            }
            case "diagnose" -> {
                Pack pack = current;
                PackHttpServer server = web;
                if (pack == null) { tell(sender, "not-built"); return true; }
                if (server == null) { sender.sendMessage("§cHTTP server is not running. Check the startup error in the console."); return true; }
                sender.sendMessage("§dPackGuardian: §fRunning local HEAD + GET + ZIP integrity check. This does not test external firewall/NAT access.");
                Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                    String result;
                    try {
                        PackHttpServer.ProbeResult probe = server.probe(pack.hash(), pack.path());
                        result = "PASS: local HTTP HEAD/GET=200, Content-Length and SHA1 match, ZIP entries="
                                + probe.entries() + ", bytes=" + probe.bytes() + ". External reachability still needs a client-side check.";
                        getLogger().info("/packguardian diagnose passed: local HEAD/GET returned 200, ZIP SHA1=" + probe.sha1()
                                + ", entries=" + probe.entries() + ", bytes=" + probe.bytes() + ".");
                    } catch (Exception e) {
                        result = "FAIL: " + e.getClass().getSimpleName() + ": " + e.getMessage();
                        getLogger().log(Level.WARNING, "/packguardian diagnose failed. The protected URL is omitted from diagnostics.", e);
                    }
                    String report = result;
                    Bukkit.getScheduler().runTask(this, () -> {
                        if (!(sender instanceof Player player) || player.isOnline()) sender.sendMessage("§dPackGuardian diagnose: §f" + report);
                    });
                });
            }
            case "reload" -> {
                PackSecurity prior = security;
                updateConfigurations(); reloadConfig(); readMessages(); configureBadgeShadows(); configureShadowPackets();
                if (loadingScreen != null) loadingScreen.reload();
                if (privilegeIntegration != null) privilegeIntegration.reload();
                initTimers(); restartWeb();
                for (Player player : Bukkit.getOnlinePlayers()) {
                    PackDelivery state = states.get(player.getUniqueId());
                    if (state == null || state.loaded()) continue;
                    if (bypass(player)) { forget(player.getUniqueId()); continue; }
                    // A changed listener invalidates links, even when the ZIP hash stays the same.
                    if (prior != security && !state.applying()) {
                        if (!sendPack(player, 1, true)) {
                            forget(player.getUniqueId());
                            if (getConfig().getBoolean("delivery.kick-on-download-error", true)) player.kick(message("kick-failed"));
                        }
                    }
                }
                tell(sender, "reloading");
                if (!rebuild(true, getConfig().getBoolean("pack.send-on-reload", true))) tell(sender, "rebuild-busy");
            }
            case "rebuild" -> { if (rebuild(true, getConfig().getBoolean("pack.send-on-reload", true))) tell(sender, "rebuilding"); else tell(sender, "rebuild-busy"); }
            case "send" -> {
                if (current == null) { tell(sender, "not-built"); return true; }
                if (url(current) == null) { tell(sender, "not-configured"); return true; }
                if (args.length < 2 || args[1].equalsIgnoreCase("all")) {
                    int count = 0;
                    for (Player p : Bukkit.getOnlinePlayers()) if (sendPack(p, 1, true)) count++;
                    sender.sendMessage("§aPack requests sent: " + count);
                } else {
                    Player p = Bukkit.getPlayerExact(args[1]);
                    if (p == null) tell(sender, "unknown-player");
                    else if (sendPack(p, 1, true)) sender.sendMessage("§aSent to " + p.getName());
                    else sender.sendMessage("§cPack not sent to " + p.getName());
                }
            }
            default -> tell(sender, "usage");
        }
        return true;
    }
    @Override public List<String> onTabComplete(CommandSender s, Command c, String alias, String[] args) {
        if (!s.hasPermission("packguardian.admin")) return List.of();
        if (args.length == 1) return List.of("status", "diagnose", "reload", "rebuild", "send").stream().filter(v -> v.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
        if (args.length == 2 && (args[0].equalsIgnoreCase("send") || args[0].equalsIgnoreCase("status"))) {
            List<String> choices = new ArrayList<>();
            if (args[0].equalsIgnoreCase("send")) choices.add("all");
            for (Player p : Bukkit.getOnlinePlayers()) choices.add(p.getName());
            return choices.stream().filter(v -> v.toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        }
        return List.of();
    }
}
