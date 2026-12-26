package ru.frutik.packguardian;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Short-lived bearer URLs. All methods used by the HTTP executor are Bukkit-independent. */
final class PackSecurity {
    record Settings(boolean enabled, int ttlSeconds, int maxDownloads, int concurrentDownloads,
                    int requestsPerMinute, int maxTokens) {
        Settings {
            ttlSeconds = Math.max(60, Math.min(3600, ttlSeconds));
            maxDownloads = Math.max(2, Math.min(50, maxDownloads));
            concurrentDownloads = Math.max(1, Math.min(8, concurrentDownloads));
            requestsPerMinute = Math.max(30, Math.min(10_000, requestsPerMinute));
            maxTokens = Math.max(100, Math.min(100_000, maxTokens));
        }
    }

    private static final class Grant {
        final String token;
        final UUID owner;
        final String sha1;
        final long expiry;
        final PackDelivery.Transfer transfer;
        int starts;
        final Set<Permit> active = new HashSet<>();

        Grant(String token, UUID owner, String sha1, long expiry, PackDelivery.Transfer transfer) {
            this.token = token;
            this.owner = owner;
            this.sha1 = sha1;
            this.expiry = expiry;
            this.transfer = transfer;
        }
    }

    private static final class IpRate {
        long windowNanos;
        int count;
        IpRate(long start) { windowNanos = start; }
        synchronized boolean allow(long now, int limit) {
            if (now - windowNanos > TimeUnit.MINUTES.toNanos(1)) {
                windowNanos = now;
                count = 0;
            }
            return ++count <= limit;
        }
    }

    enum Deny { INVALID, EXPIRED, TOO_MANY_DOWNLOADS, BUSY }
    static final class AccessDenied extends Exception {
        final Deny reason;
        AccessDenied(Deny reason) { super(reason.name()); this.reason = reason; }
    }

    final class Permit implements AutoCloseable {
        private final Grant grant;
        private final Runnable cancel;
        private boolean closed, complete, timedOut;
        Permit(Grant grant, Runnable cancel) {
            this.grant = grant;
            this.cancel = Objects.requireNonNull(cancel);
            if (grant.transfer != null) grant.transfer.start(System.nanoTime());
        }
        String tag() { return grant.transfer == null ? "" : " id=" + grant.transfer.requestId; }
        void progress(long bytes) {
            if (grant.transfer != null) grant.transfer.progress(bytes, System.nanoTime());
        }
        void completed() { complete = true; }
        void stalled() { timedOut = true; }
        @Override public void close() {
            synchronized (grant) {
                if (!closed) {
                    closed = true;
                    grant.active.remove(this);
                    if (grant.transfer != null) grant.transfer.end(complete, timedOut, System.nanoTime());
                    if (grant.active.isEmpty() && System.nanoTime() - grant.expiry >= 0) {
                        tokens.remove(grant.token, grant);
                    }
                }
            }
        }
    }

    private final Settings config;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<String, Grant> tokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, IpRate> ipRates = new ConcurrentHashMap<>();
    private final AtomicLong lastCleanup = new AtomicLong();

    PackSecurity(Settings config) { this.config = Objects.requireNonNull(config); }
    boolean enabled() { return config.enabled; }
    int ttlSeconds() { return config.ttlSeconds; }
    int activeTokens() { return tokens.size(); }

    /** Must be invoked on the server thread after selecting the pack/player. */
    String issue(String publicPackUrl, String hash, UUID owner) {
        return issue(publicPackUrl, hash, owner, null);
    }

    String issue(String publicPackUrl, String hash, UUID owner, PackDelivery.Transfer transfer) {
        if (!config.enabled) return publicPackUrl;
        if (!hash.matches("[0-9a-f]{40}") || !publicPackUrl.endsWith("/" + hash + ".zip")) {
            throw new IllegalArgumentException("Unexpected resource-pack address");
        }
        long now = System.nanoTime();
        cleanup(now);
        if (tokens.size() >= config.maxTokens) {
            throw new IllegalStateException("Too many outstanding pack tokens; increase security.max-active-tokens");
        }
        byte[] bytes = new byte[32];
        String token;
        do {
            random.nextBytes(bytes);
            token = HexFormat.of().formatHex(bytes);
        } while (tokens.putIfAbsent(token, new Grant(token, owner, hash, now + TimeUnit.SECONDS.toNanos(config.ttlSeconds), transfer)) != null);
        String root = publicPackUrl.substring(0, publicPackUrl.length() - (hash.length() + 4));
        return root + "download/" + token + "/" + hash + ".zip";
    }

    /** HEAD requests do not consume a download, but still require a valid token. */
    Permit enter(String token, String hash, boolean get, Runnable cancel) throws AccessDenied {
        Grant grant = tokens.get(token);
        if (grant == null || !grant.sha1.equals(hash)) throw new AccessDenied(Deny.INVALID);
        synchronized (grant) {
            if (tokens.get(token) != grant) throw new AccessDenied(Deny.INVALID);
            if (System.nanoTime() - grant.expiry >= 0) {
                if (grant.active.isEmpty()) tokens.remove(token, grant);
                throw new AccessDenied(Deny.EXPIRED);
            }
            if (get) {
                if (grant.starts >= config.maxDownloads) throw new AccessDenied(Deny.TOO_MANY_DOWNLOADS);
                if (grant.active.size() >= config.concurrentDownloads) throw new AccessDenied(Deny.BUSY);
                grant.starts++;
                Permit permit = new Permit(grant, cancel);
                grant.active.add(permit);
                return permit;
            }
            return null;
        }
    }

    /** Rate limits malformed URLs as well as valid ones; no X-Forwarded-For trust. */
    boolean allowRemote(InetSocketAddress remote) {
        if (remote == null) return false;
        InetAddress address = remote.getAddress();
        String ip = address == null ? remote.getHostString() : address.getHostAddress();
        long now = System.nanoTime();
        IpRate rate = ipRates.computeIfAbsent(ip, ignored -> new IpRate(now));
        boolean allowed = rate.allow(now, config.requestsPerMinute);
        cleanup(now);
        return allowed;
    }

    void revoke(UUID player) {
        tokens.forEach((key, grant) -> {
            if (grant.owner.equals(player)) revoke(key, grant);
        });
    }

    private void revoke(String key, Grant grant) {
        List<Permit> open;
        synchronized (grant) {
            if (!tokens.remove(key, grant)) return;
            open = List.copyOf(grant.active);
        }
        // A channel close is asynchronous. Never wait on the Minecraft thread or hold the grant lock.
        for (Permit permit : open) permit.cancel.run();
    }

    void clear() {
        tokens.forEach(this::revoke);
        ipRates.clear();
    }

    private void cleanup(long now) {
        long old = lastCleanup.get();
        if (now - old < TimeUnit.SECONDS.toNanos(30) || !lastCleanup.compareAndSet(old, now)) return;
        tokens.forEach((key, grant) -> {
            if (now - grant.expiry < 0) return;
            // A valid GET may outlive its URL. Keep it reachable for revocation until the channel closes.
            synchronized (grant) {
                if (grant.active.isEmpty()) tokens.remove(key, grant);
            }
        });
        ipRates.entrySet().removeIf(e -> now - e.getValue().windowNanos > TimeUnit.MINUTES.toNanos(2));
    }
}
