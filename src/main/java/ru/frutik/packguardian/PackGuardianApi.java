package ru.frutik.packguardian;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Optional local API. Call on the Bukkit thread. No download credentials. */
public interface PackGuardianApi {
    record Snapshot(int apiVersion, String boot, long revision, String sha1, long size,
                    Set<String> fonts, boolean enabled, boolean complete) {
        public Snapshot { fonts = Set.copyOf(fonts); }
    }
    /** Local rank glyphs, independent of pack publication. Absent for an unconfigured server. */
    default Optional<Set<Integer>> getGroupCodePoints() { return Optional.empty(); }
    Snapshot getActivePackSnapshot();
    CompletableFuture<Snapshot> requestSourceCheck();
}
