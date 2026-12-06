package dev.prisma.ac.fabric.mixin;

import dev.prisma.ac.fabric.FabricWaypoints;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * the net for the locator bar on the way out ({@link FabricWaypoints#outgoing}). Of a player in vanish
 * for this client only a removal goes out; a player the anti-ESP hides from it gets no server waypoint packet at all
 * (ours, the direction, pass).
 *
 * <p>The overload: {@code send(Packet, ChannelFutureListener, boolean)} of the connection. Both shorter overloads of
 * the connection end in it, and so does every {@code send} of the player's packet listener; the queue it fills is
 * sent later without coming back here, so each packet is judged once. No other public way to put a packet on a
 * player's channel goes around it. Bundles are looked into, in case a mod puts a waypoint in one.
 */
@Mixin(Connection.class)
public abstract class ConnectionMixin {

    @Shadow
    public abstract PacketListener getPacketListener();

    @Shadow
    public abstract void send(Packet<?> packet, ChannelFutureListener listener, boolean flush);

    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;Lio/netty/channel/ChannelFutureListener;Z)V",
            at = @At("HEAD"), cancellable = true)
    private void prisma$waypoints(Packet<?> packet, ChannelFutureListener listener, boolean flush, CallbackInfo ci) {
        if (!(packet instanceof ClientboundTrackedWaypointPacket) && !(packet instanceof ClientboundBundlePacket)
                || FabricWaypoints.own(packet)
                || !(getPacketListener() instanceof ServerGamePacketListenerImpl game) || game.player == null) {
            return;
        }
        Packet<?> out = FabricWaypoints.outgoing(game.player, packet);
        if (out == packet) {
            return;
        }
        ci.cancel();
        if (out != null) {
            FabricWaypoints.asOwn(out, () -> send(out, listener, flush));
        }
    }
}
