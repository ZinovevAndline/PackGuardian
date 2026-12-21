package ru.frutik.packguardian;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Applies badge formatting to the final Paper 1.21.11 packets, including messages
 * sent directly by legacy chat plugins and names sent by TAB.
 */
final class PackShadowPackets {
    private static final String HANDLER = "packguardian_badge_shadows";
    private static final String GAME = "net.minecraft.network.protocol.game.";
    private static final String NMS = "net.minecraft.network.chat.Component";
    private final Logger log;
    private final UnaryOperator<Component> transform;
    private final Map<UUID, Channel> channels = new ConcurrentHashMap<>();
    private final AtomicLong lastWarning = new AtomicLong();
    private final Access access;
    volatile boolean chat;
    volatile boolean tab;

    PackShadowPackets(Logger log, UnaryOperator<Component> transform) throws ReflectiveOperationException {
        this.log = log;
        this.transform = transform;
        this.access = new Access();
    }

    void attach(Player player) {
        UUID id = player.getUniqueId();
        try {
            Object handle = access.getHandle.invoke(player);
            Object listener = access.playerConnection.get(handle);
            Object connection = access.listenerConnection.get(listener);
            Channel channel = (Channel) access.connectionChannel.get(connection);
            if (channel == null) throw new IllegalStateException("No player channel");
            channels.put(id, channel);
            channel.eventLoop().execute(() -> {
                try {
                    if (!channel.isActive() || channels.get(id) != channel) return;
                    if (channel.pipeline().get(HANDLER) != null) return;
                    if (channel.pipeline().get("packet_handler") == null) {
                        warn(new IllegalStateException("No packet_handler in player pipeline"));
                        channels.remove(id, channel);
                        return;
                    }
                    channel.pipeline().addBefore("packet_handler", HANDLER, new ChannelDuplexHandler() {
                        @Override public void write(ChannelHandlerContext ctx, Object packet, ChannelPromise promise) throws Exception {
                            Object result = packet;
                            if (chat || tab) {
                                try { result = rewrite(packet); }
                                catch (ReflectiveOperationException | RuntimeException | LinkageError e) { warn(e); }
                            }
                            super.write(ctx, result, promise);
                        }
                    });
                } catch (RuntimeException e) { channels.remove(id, channel); warn(e); }
            });
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) { warn(e); }
    }

    void detach(UUID id) {
        Channel channel = channels.remove(id);
        if (channel == null) return;
        try {
            channel.eventLoop().execute(() -> {
                if (channel.pipeline().get(HANDLER) != null) channel.pipeline().remove(HANDLER);
            });
        } catch (RuntimeException ignored) { /* Channel already closed. */ }
    }

    void close() { for (UUID id : List.copyOf(channels.keySet())) detach(id); }
    int attachedCount() { return channels.size(); }

    private void warn(Throwable error) {
        long now = System.currentTimeMillis(), prior = lastWarning.get();
        if (now - prior > 60_000 && lastWarning.compareAndSet(prior, now)) {
            log.log(Level.WARNING, "Could not format badge shadows in outgoing packets. Check the server version and plugin compatibility.", error);
        }
    }

    private Object component(Object nativeComponent) throws ReflectiveOperationException {
        if (nativeComponent == null) return null;
        Component original = (Component) access.toAdventure.invoke(null, nativeComponent);
        Component updated = transform.apply(original);
        return original.equals(updated) ? nativeComponent : access.toVanilla.invoke(null, updated);
    }

    private Object bound(Object bound) throws ReflectiveOperationException {
        Object name = access.boundName.invoke(bound);
        Object newName = component(name);
        Optional<?> target = (Optional<?>) access.boundTarget.invoke(bound);
        Object oldTarget = target.orElse(null), newTarget = component(oldTarget);
        if (name == newName && oldTarget == newTarget) return bound;
        return access.boundConstructor.newInstance(access.boundType.invoke(bound), newName, Optional.ofNullable(newTarget));
    }

    private Object rewrite(Object packet) throws ReflectiveOperationException {
        if (packet == null) return null;
        Class<?> type = packet.getClass();
        if (type == access.bundle) {
            Iterable<?> children = (Iterable<?>) access.bundleChildren.invoke(packet);
            List<Object> result = new ArrayList<>();
            boolean changed = false;
            for (Object child : children) {
                Object next = rewrite(child);
                result.add(next);
                changed |= next != child;
            }
            return changed ? access.bundleConstructor.newInstance(result) : packet;
        }
        if (chat && type == access.system) {
            if ((boolean) access.systemOverlay.invoke(packet)) return packet;
            Object old = access.systemContent.invoke(packet), next = component(old);
            return old == next ? packet : access.systemConstructor.newInstance(next, false);
        }
        if (chat && type == access.disguised) {
            Object old = access.disguisedMessage.invoke(packet), next = component(old);
            Object oldBound = access.disguisedBound.invoke(packet), nextBound = bound(oldBound);
            return old == next && oldBound == nextBound ? packet : access.disguisedConstructor.newInstance(next, nextBound);
        }
        if (chat && type == access.playerChat) {
            Object old = access.chatUnsigned.invoke(packet), next = component(old);
            Object oldBound = access.chatBound.invoke(packet), nextBound = bound(oldBound);
            if (old == next && oldBound == nextBound) return packet;
            return access.chatConstructor.newInstance(access.chatIndex.invoke(packet), access.chatSender.invoke(packet),
                    access.chatMessageIndex.invoke(packet), access.chatSignature.invoke(packet), access.chatBody.invoke(packet),
                    next, access.chatFilter.invoke(packet), nextBound);
        }
        if (tab && type == access.tabList) {
            Object header = access.tabHeader.invoke(packet), footer = access.tabFooter.invoke(packet);
            Object nextHeader = component(header), nextFooter = component(footer);
            return header == nextHeader && footer == nextFooter ? packet
                    : access.tabConstructor.newInstance(nextHeader, nextFooter);
        }
        if (tab && type == access.playerInfo) {
            Object actions = access.infoActions.invoke(packet);
            if (!((Set<?>) actions).contains(access.updateDisplayName)) return packet;
            List<?> entries = (List<?>) access.infoEntries.invoke(packet);
            List<Object> result = new ArrayList<>(entries.size());
            boolean changed = false;
            for (Object entry : entries) {
                Object old = access.entryDisplay.invoke(entry), next = component(old);
                if (old == next) { result.add(entry); continue; }
                changed = true;
                result.add(access.entryConstructor.newInstance(access.entryId.invoke(entry), access.entryProfile.invoke(entry),
                        access.entryListed.invoke(entry), access.entryLatency.invoke(entry), access.entryMode.invoke(entry),
                        next, access.entryHat.invoke(entry), access.entryOrder.invoke(entry), access.entrySession.invoke(entry)));
            }
            return changed ? access.infoConstructor.newInstance(actions, result) : packet;
        }
        return packet;
    }

    /** Exact Mojang-mapped members for Purpur 1.21.11, checked before installing a handler. */
    private static final class Access {
        final Class<?> system = load(GAME + "ClientboundSystemChatPacket");
        final Class<?> disguised = load(GAME + "ClientboundDisguisedChatPacket");
        final Class<?> playerChat = load(GAME + "ClientboundPlayerChatPacket");
        final Class<?> tabList = load(GAME + "ClientboundTabListPacket");
        final Class<?> playerInfo = load(GAME + "ClientboundPlayerInfoUpdatePacket");
        final Class<?> bundle = load(GAME + "ClientboundBundlePacket");
        final Class<?> nativeText = load(NMS);
        final Class<?> bound = load("net.minecraft.network.chat.ChatType$Bound");
        final Class<?> entry = load(GAME + "ClientboundPlayerInfoUpdatePacket$Entry");
        final Class<?> action = load(GAME + "ClientboundPlayerInfoUpdatePacket$Action");
        final Class<?> adventure = load("io.papermc.paper.adventure.PaperAdventure");
        final Method toAdventure = adventure.getMethod("asAdventure", nativeText);
        final Method toVanilla = adventure.getMethod("asVanilla", Component.class);
        final Method getHandle = load("org.bukkit.craftbukkit.entity.CraftPlayer").getMethod("getHandle");
        final Field playerConnection = field(getHandle.getReturnType(), "connection");
        final Field listenerConnection = field(playerConnection.getType(), "connection");
        final Field connectionChannel = field(listenerConnection.getType(), "channel");
        final Method systemContent = system.getMethod("content"), systemOverlay = system.getMethod("overlay");
        final Constructor<?> systemConstructor = system.getConstructor(nativeText, boolean.class);
        final Method disguisedMessage = disguised.getMethod("message"), disguisedBound = disguised.getMethod("chatType");
        final Constructor<?> disguisedConstructor = disguised.getConstructor(nativeText, bound);
        final Method boundName = bound.getMethod("name"), boundTarget = bound.getMethod("targetName"),
                boundType = bound.getMethod("chatType");
        final Constructor<?> boundConstructor = bound.getConstructor(load("net.minecraft.core.Holder"), nativeText, Optional.class);
        final Method chatUnsigned = playerChat.getMethod("unsignedContent"), chatBound = playerChat.getMethod("chatType"),
                chatIndex = playerChat.getMethod("globalIndex"), chatSender = playerChat.getMethod("sender"),
                chatMessageIndex = playerChat.getMethod("index"), chatSignature = playerChat.getMethod("signature"),
                chatBody = playerChat.getMethod("body"), chatFilter = playerChat.getMethod("filterMask");
        final Constructor<?> chatConstructor = playerChat.getConstructor(int.class, UUID.class, int.class,
                chatSignature.getReturnType(), chatBody.getReturnType(), nativeText, chatFilter.getReturnType(), bound);
        final Method tabHeader = tabList.getMethod("header"), tabFooter = tabList.getMethod("footer");
        final Constructor<?> tabConstructor = tabList.getConstructor(nativeText, nativeText);
        final Method infoActions = playerInfo.getMethod("actions"), infoEntries = playerInfo.getMethod("entries");
        final Constructor<?> infoConstructor = playerInfo.getConstructor(EnumSet.class, List.class);
        final Object updateDisplayName = action.getField("UPDATE_DISPLAY_NAME").get(null);
        final Method entryId = entry.getMethod("profileId"), entryProfile = entry.getMethod("profile"),
                entryListed = entry.getMethod("listed"), entryLatency = entry.getMethod("latency"),
                entryMode = entry.getMethod("gameMode"), entryDisplay = entry.getMethod("displayName"),
                entryHat = entry.getMethod("showHat"), entryOrder = entry.getMethod("listOrder"),
                entrySession = entry.getMethod("chatSession");
        final Constructor<?> entryConstructor = entry.getConstructor(UUID.class, entryProfile.getReturnType(),
                boolean.class, int.class, entryMode.getReturnType(), nativeText, boolean.class, int.class,
                entrySession.getReturnType());
        final Method bundleChildren = load("net.minecraft.network.protocol.BundlePacket").getMethod("subPackets");
        final Constructor<?> bundleConstructor = bundle.getConstructor(Iterable.class);
        Access() throws ReflectiveOperationException {}
        private static Class<?> load(String name) throws ClassNotFoundException { return Class.forName(name); }
        private static Field field(Class<?> type, String name) throws NoSuchFieldException {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try { return current.getField(name); } catch (NoSuchFieldException ignored) {}
            }
            throw new NoSuchFieldException(type.getName() + "." + name);
        }
    }
}
