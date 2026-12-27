package ru.frutik.packguardian;

import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPipeline;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Applies badge formatting to the outbound Paper/Leaf packets, including messages
 * sent directly by legacy chat plugins and names sent by TAB.
 */
final class PackShadowPackets {
    private static final String HANDLER = "packguardian_badge_shadows";
    private static final String GAME = "net.minecraft.network.protocol.game.";
    private static final String NMS = "net.minecraft.network.chat.Component";
    private final Logger log;
    private final UnaryOperator<Component> transform;
    private record Binding(Player player, Channel channel) {}
    private final Map<UUID, Binding> channels = new ConcurrentHashMap<>();
    private final AtomicLong lastWarning = new AtomicLong();
    private final LongAdder tabPackets = new LongAdder(), changedTabPackets = new LongAdder();
    private final Access access;
    volatile boolean chat;
    volatile boolean tab;

    PackShadowPackets(Logger log, UnaryOperator<Component> transform) throws ReflectiveOperationException {
        this.log = log;
        this.transform = transform;
        this.access = new Access(log);
    }

    void attach(Player player) {
        UUID id = player.getUniqueId();
        try {
            Object handle = access.getHandle.invoke(player);
            Object listener = access.playerConnection.get(handle);
            Object connection = access.listenerConnection.get(listener);
            Channel channel = (Channel) access.connectionChannel.get(connection);
            if (channel == null) throw new IllegalStateException("No player channel");
            Binding binding = new Binding(player, channel);
            Binding previous = channels.put(id, binding);
            if (previous != null && previous.channel != channel) removeHandler(previous.channel);
            channel.eventLoop().execute(() -> attachOnLoop(id, binding, 0));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) { warn(e); }
    }

    private void attachOnLoop(UUID id, Binding binding, int attempt) {
        Channel channel = binding.channel;
        if (channels.get(id) != binding) return;
        if (!channel.isActive()) { channels.remove(id, binding); return; }
        if (channel.pipeline().get("encoder") == null || channel.pipeline().get("packet_handler") == null) {
            if (attempt < 10) channel.eventLoop().schedule(() -> attachOnLoop(id, binding, attempt + 1), 100, TimeUnit.MILLISECONDS);
            else {
                channels.remove(id, binding);
                warn(new IllegalStateException("Player pipeline has no encoder or packet_handler"));
            }
            return;
        }
        try {
            install(channel.pipeline(), new ChannelDuplexHandler() {
                        @Override public void write(ChannelHandlerContext ctx, Object packet, ChannelPromise promise) throws Exception {
                            Object result = packet;
                            if (chat || tab) {
                                try {
                                    boolean isTab = tab && (access.tabList.isInstance(packet) || access.playerInfo.isInstance(packet));
                                    if (isTab) tabPackets.increment();
                                    result = rewrite(packet);
                                    if (isTab && result != packet) changedTabPackets.increment();
                                }
                                catch (ReflectiveOperationException | RuntimeException | LinkageError e) { warn(e); }
                            }
                            super.write(ctx, result, promise);
                        }
            });
        } catch (RuntimeException e) { channels.remove(id, binding); warn(e); }
    }

    /** Outbound traversal is reversed. Run after TAB's handler and before packet encoding. */
    static void install(ChannelPipeline pipeline, ChannelHandler handler) {
        if (pipeline.get("encoder") == null) throw new IllegalStateException("No packet encoder");
        List<String> names = pipeline.names();
        int encoder = names.indexOf("encoder"), current = names.indexOf(HANDLER);
        if (current == encoder + 1) return;
        if (current >= 0) pipeline.remove(HANDLER);
        pipeline.addAfter("encoder", HANDLER, handler);
    }

    void detach(Player player) {
        UUID id = player.getUniqueId();
        Binding binding = channels.get(id);
        if (binding == null || binding.player != player || !channels.remove(id, binding)) return;
        removeHandler(binding.channel);
    }

    private void removeHandler(Channel channel) {
        try {
            channel.eventLoop().execute(() -> {
                if (channel.pipeline().get(HANDLER) != null) channel.pipeline().remove(HANDLER);
            });
        } catch (RuntimeException ignored) { /* Channel already closed. */ }
    }

    void close() { for (Binding binding : List.copyOf(channels.values())) detach(binding.player); }
    int attachedCount() { return channels.size(); }
    long tabPackets() { return tabPackets.sum(); }
    long changedTabPackets() { return changedTabPackets.sum(); }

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
        if (chat && type == access.playerChat && access.playerLayout != null) {
            PlayerChatLayout layout = access.playerLayout;
            Object stored = layout.unsigned.invoke(packet);
            Object old = stored instanceof Optional<?> optional ? optional.orElse(null) : stored;
            Object next = component(old);
            Object oldBound = layout.bound.invoke(packet), nextBound = bound(oldBound);
            if (old == next && oldBound == nextBound) return packet;
            return layout.copy(packet, next, nextBound);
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

    /**
     * Leaf 1.21.4 has no globalIndex. Use the actual record constructor so every
     * signed field, index and filter mask is passed through in its original slot.
     */
    static final class PlayerChatLayout {
        final Method unsigned, bound;
        private final Method[] getters;
        private final Constructor<?> constructor;

        PlayerChatLayout(Class<?> packet) throws ReflectiveOperationException {
            RecordComponent[] fields = packet.getRecordComponents();
            if (fields == null) throw new NoSuchMethodException("Player chat is not a record");
            unsigned = packet.getMethod("unsignedContent");
            bound = packet.getMethod("chatType");
            getters = new Method[fields.length];
            Class<?>[] types = new Class<?>[fields.length];
            for (int i = 0; i < fields.length; i++) {
                getters[i] = fields[i].getAccessor();
                types[i] = fields[i].getType();
            }
            constructor = packet.getConstructor(types);
        }

        Object copy(Object packet, Object content, Object chatType) throws ReflectiveOperationException {
            Object[] args = new Object[getters.length];
            for (int i = 0; i < getters.length; i++) {
                Method getter = getters[i];
                if (getter.equals(unsigned))
                    args[i] = getter.getReturnType() == Optional.class ? Optional.ofNullable(content) : content;
                else if (getter.equals(bound)) args[i] = chatType;
                else args[i] = getter.invoke(packet);
            }
            return constructor.newInstance(args);
        }
    }

    /** Resolve once per plugin enable, never per player or per packet. */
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
        final PlayerChatLayout playerLayout;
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
        Access(Logger log) throws ReflectiveOperationException {
            PlayerChatLayout layout = null;
            try { layout = new PlayerChatLayout(playerChat); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                log.log(Level.WARNING, "Unknown player chat layout. TAB and system chat remain active.", error);
            }
            playerLayout = layout;
        }
        private static Class<?> load(String name) throws ClassNotFoundException { return Class.forName(name); }
        private static Field field(Class<?> type, String name) throws NoSuchFieldException {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try { return current.getField(name); } catch (NoSuchFieldException ignored) {}
            }
            throw new NoSuchFieldException(type.getName() + "." + name);
        }
    }
}
