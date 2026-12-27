package ru.frutik.packguardian;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.ShadowColor;

import java.util.Map;
import java.util.Set;

/** Exercises outbound order with a TAB-like name rewrite, including a fresh connection. */
public final class ShadowPipelineCheck {
    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void check(boolean tabFirst) {
        EmbeddedChannel channel = new EmbeddedChannel();
        var pipeline = channel.pipeline();
        var glyphs = new PackBadgeShadows.Glyphs(Map.of("minecraft:default", Set.of(0xEA14)), Set.of(0xEA14));
        try {
            pipeline.addLast("encoder", new ChannelOutboundHandlerAdapter());
            pipeline.addLast("packet_handler", new ChannelOutboundHandlerAdapter());
            Runnable tab = () -> pipeline.addBefore("packet_handler", "TAB", new ChannelOutboundHandlerAdapter() {
                @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    ctx.write(Component.text("\uEA14 name"), promise);
                }
            });
            var handler = new ChannelOutboundHandlerAdapter() {
                @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                    ctx.write(PackBadgeShadows.apply((Component) msg, glyphs, Set.of()), promise);
                }
            };
            if (tabFirst) { tab.run(); PackShadowPackets.install(pipeline, handler); }
            else { PackShadowPackets.install(pipeline, handler); tab.run(); }
            channel.writeOutbound(Component.text("before TAB"));
            Component result = channel.readOutbound();
            require(result.children().get(0).shadowColor().equals(ShadowColor.none()), "badge shadow disabled");
            require(result.children().get(1).shadowColor() == null, "ordinary text unchanged");
            require(pipeline.names().indexOf("packguardian_badge_shadows") == pipeline.names().indexOf("encoder") + 1,
                    "handler remains next to encoder");
        } finally { channel.finishAndReleaseAll(); }
    }

    public record LegacyChat(java.util.UUID sender, int index, Object signature, Object body,
                             Component unsignedContent, Object filterMask, Object chatType) {}
    public record ModernChat(int globalIndex, java.util.UUID sender, int index, Object signature, Object body,
                             Component unsignedContent, Object filterMask, Object chatType) {}

    private static void chatLayouts() throws Exception {
        var sender = java.util.UUID.randomUUID();
        Object signature = new Object(), body = new Object(), filter = new Object(), bound = new Object();
        var original = Component.text("\uEA29 name");
        var points = PackBadgeShadows.groupPoints(java.util.List.of("&f\uEA29", "&aVIP", "\uEA1C"));
        require(points.equals(Set.of(0xEA29, 0xEA1C)), "only group private-use glyphs");
        var ranks = PackBadgeShadows.ranks(java.util.List.of("&f\uEA30", "\uEA30", "VIP", "\uEA21\uEA29",
                new String(Character.toChars(0xF1234)))).orElseThrow();
        require(ranks.equals(Set.of(0xEA30, 0xF1234)), "local single-glyph ranks only");
        require(PackBadgeShadows.ranks(java.util.List.of()).isEmpty(), "unconfigured legacy mode");
        require(PackBadgeShadows.ranks(java.util.List.of("VIP")).orElseThrow().isEmpty(), "text-only config");
        var changed = PackBadgeShadows.apply(original, PackBadgeShadows.EMPTY, Set.of(), points);
        require(ShadowColor.none().equals(changed.children().get(0).shadowColor()), "lobby-only group shadow");
        require(changed.children().get(1).shadowColor() == null, "preserve name shadow");
        var personal = PackBadgeShadows.apply(Component.text("\uE100").font(net.kyori.adventure.key.Key.key("andline:badge_v1")),
                PackBadgeShadows.EMPTY, Set.of());
        require(ShadowColor.none().equals(personal.children().getFirst().shadowColor()), "lobby-only personal shadow");
        var legacy = new LegacyChat(sender, 9, signature, body, original, filter, null);
        var modern = new ModernChat(42, sender, 9, signature, body, original, filter, null);
        require(new PackShadowPackets.PlayerChatLayout(LegacyChat.class).copy(legacy, changed, bound)
                .equals(new LegacyChat(sender, 9, signature, body, changed, filter, bound)), "chat without global index");
        require(new PackShadowPackets.PlayerChatLayout(ModernChat.class).copy(modern, changed, bound)
                .equals(new ModernChat(42, sender, 9, signature, body, changed, filter, bound)), "preserve global index");
        System.out.println("PASS player chat layouts, signed fields and lobby-only badges");
    }

    public static void main(String[] args) throws Exception {
        chatLayouts();
        check(true);
        check(false);
        check(true);
        System.out.println("PASS TAB outbound order, reconnect and badge-only shadow formatting");
    }
}
