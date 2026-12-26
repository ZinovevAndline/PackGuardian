package ru.frutik.packguardian;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** One attempt. Bukkit owns the state machine; HTTP workers only update its Transfer. */
final class PackDelivery {
    enum Stage { SENT, ACCEPTED, DOWNLOADED, LOADED }
    enum Action { WAIT, RETRY, TIMEOUT }

    record Policy(int idleSeconds, int applySeconds, int retries, boolean kickOnTimeout) {
        Policy {
            idleSeconds = Math.max(10, idleSeconds);
            applySeconds = applySeconds <= 0 ? idleSeconds : Math.max(10, applySeconds);
            retries = Math.max(0, Math.min(3, retries));
        }
    }

    static final class Transfer {
        final UUID requestId;
        private boolean started, sent, stalled;
        private long bytes, lastWrite, interruptedAt;
        private boolean interrupted;
        private int open;

        Transfer(UUID requestId) { this.requestId = requestId; }

        synchronized void start(long now) {
            open++;
            stalled = false;
            interrupted = false;
            if (!started) {
                started = true;
                lastWrite = now;
            }
        }

        synchronized void progress(long written, long now) {
            // Replaying an already transferred prefix cannot keep a session alive.
            if (written > bytes) {
                bytes = written;
                lastWrite = now;
            }
        }

        synchronized void end(boolean complete, boolean timedOut, long now) {
            open--;
            stalled |= timedOut;
            if (open == 0 && !complete && !sent && !stalled) {
                interrupted = true;
                interruptedAt = now;
            }
            if (complete && !sent) {
                sent = true;
                lastWrite = now;
            }
        }

        synchronized boolean writeStalled() { return stalled && open == 0 && !sent; }
        synchronized boolean inProgress() { return open > 0 && !sent; }
        synchronized long bytesWritten() { return started ? bytes : -1; }

        synchronized boolean partialFailure(long size, long now) {
            // Allow a client retry or late DOWNLOADED to arrive before resending a pack.
            return interrupted && !sent && open == 0 && bytes > 0 && bytes < size
                    && now - interruptedAt >= TimeUnit.SECONDS.toNanos(3);
        }

        synchronized long lastProgress(long clientProgress) {
            return started && lastWrite - clientProgress > 0 ? lastWrite : clientProgress;
        }

        synchronized String describe(long size) {
            if (!started) return "no-GET";
            return (sent ? "sent" : open > 0 ? "streaming" : stalled ? "stalled" : "interrupted")
                    + "(" + bytes + "/" + size + ")";
        }
    }

    final UUID id;
    final String hash;
    final long size;
    final int attempt;
    final Transfer transfer;
    private final long sentAt;
    private long clientProgress;
    private Stage stage = Stage.SENT;
    private boolean retryScheduled;

    PackDelivery(String hash, long size, int attempt, boolean tracked, long now) {
        this(hash, size, attempt, tracked, now, attempt == 1);
    }

    PackDelivery(String hash, long size, int attempt, boolean tracked, long now, boolean initial) {
        // Minecraft stores downloads under <pack UUID>/<SHA-1>. Only reuse the ID on
        // a fresh connection. A retry or manual replacement must ignore late status packets.
        this.id = initial ? UUID.nameUUIDFromBytes(("PackGuardian:" + hash)
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII)) : UUID.randomUUID();
        this.hash = hash;
        this.size = size;
        this.attempt = attempt;
        this.transfer = tracked ? new Transfer(id) : null;
        this.sentAt = this.clientProgress = now;
    }

    boolean loaded() { return stage == Stage.LOADED; }
    boolean applying() { return stage == Stage.DOWNLOADED; }
    boolean writeStalled() { return !applying() && !loaded() && transfer != null && transfer.writeStalled(); }
    boolean interrupted(long now) {
        return !applying() && !loaded() && transfer != null && transfer.partialFailure(size, now);
    }
    boolean transferring() { return transfer != null && transfer.inProgress(); }
    // This is the server's HTTP write progress, not the client's application percentage.
    int sentPercent() {
        if (applying() || loaded()) return 100;
        if (transfer == null || size <= 0) return -1;
        long bytes = transfer.bytesWritten();
        if (bytes < 0) return -1;
        return (int) Math.min(100, Math.floor(100.0 * bytes / size));
    }
    String windowStage() { return stage.name().toLowerCase(java.util.Locale.ROOT); }
    boolean matches(UUID packId) { return id.equals(packId) && !loaded(); }
    boolean retryPending() { return retryScheduled; }
    void cancelRetry() { retryScheduled = false; }

    boolean advance(Stage next, long now) {
        if (next.ordinal() <= stage.ordinal()) return false;
        stage = next;
        clientProgress = now;
        if (applying() || loaded()) cancelRetry();
        return true;
    }

    private long idle(long now) {
        long last = (transfer == null || applying() || loaded()) ? clientProgress : transfer.lastProgress(clientProgress);
        return Math.max(0L, now - last);
    }

    Action check(Policy policy, long now) {
        if (!policy.kickOnTimeout() || loaded() || retryScheduled) return Action.WAIT;
        if (attempt <= policy.retries() && (writeStalled() || interrupted(now))) return Action.RETRY;
        int seconds = applying() ? policy.applySeconds() : policy.idleSeconds();
        if (idle(now) < TimeUnit.SECONDS.toNanos(seconds)) return Action.WAIT;
        // Never tear down a pack while the client is applying it.
        return !applying() && attempt <= policy.retries() ? Action.RETRY : Action.TIMEOUT;
    }

    boolean scheduleRetry(Policy policy) {
        if (loaded() || applying() || retryScheduled || attempt > policy.retries()) return false;
        retryScheduled = true;
        return true;
    }

    String describe(long now) {
        String http = transfer == null ? "untracked" : transfer.describe(size);
        return "stage=" + stage + " attempt=" + attempt + " http=" + http
                + " elapsed=" + TimeUnit.NANOSECONDS.toSeconds(now - sentAt) + "s"
                + (loaded() ? "" : " idle=" + TimeUnit.NANOSECONDS.toSeconds(idle(now)) + "s")
                + (retryScheduled ? " retry=pending" : "") + " id=" + id;
    }
}
