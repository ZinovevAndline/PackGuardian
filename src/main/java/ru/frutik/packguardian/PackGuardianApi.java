package ru.frutik.packguardian;

import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Optional local API. Call on the Bukkit thread. No download credentials. */
public interface PackGuardianApi {
    record Snapshot(int apiVersion, String boot, long revision, String sha1, long size,
                    Set<String> fonts, boolean enabled, boolean complete) {
        public Snapshot { fonts = Set.copyOf(fonts); }
    }
    Snapshot getActivePackSnapshot();
    CompletableFuture<Snapshot> requestSourceCheck();
}
