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

    public static void main(String[] args) {
        check(true);
        check(false);
        check(true);
        System.out.println("PASS TAB outbound order, reconnect and badge-only shadow formatting");
    }
}
