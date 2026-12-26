package ru.frutik.packguardian;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

public final class PackGuardianPackReadyEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final PackGuardianApi.Snapshot snapshot;
    public PackGuardianPackReadyEvent(PackGuardianApi.Snapshot snapshot) { this.snapshot = snapshot; }
    public PackGuardianApi.Snapshot getSnapshot() { return snapshot; }
    public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
