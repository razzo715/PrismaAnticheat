package dev.prisma.ac.fabric.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.prisma.ac.fabric.FabricWaypoints;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.waypoints.ServerWaypointManager;
import net.minecraft.world.waypoints.WaypointTransmitter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;

/**
 * the server's locator bar decision, with the check Paper makes through canSee. Every connection is made
 * in {@code createConnection} or checked in {@code updateConnection}: for a pair {@link FabricWaypoints#ignores}
 * leaves out (the source in vanish for the receiver, or hidden from them by the anti-ESP) no connection is made, and
 * the one the server has counts as broken, so vanilla closes it instead of sending its update. The rest is vanilla's.
 */
@Mixin(ServerWaypointManager.class)
public abstract class ServerWaypointManagerMixin implements FabricWaypoints.Access {

    @Shadow
    private void createConnection(ServerPlayer player, WaypointTransmitter waypoint) {
        throw new AssertionError("shadow");
    }

    @Override
    public void prisma$createConnection(ServerPlayer receiver, WaypointTransmitter source) {
        createConnection(receiver, source);
    }

    @WrapOperation(method = {"createConnection", "updateConnection"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/waypoints/WaypointTransmitter;makeWaypointConnectionWith(Lnet/minecraft/server/level/ServerPlayer;)Ljava/util/Optional;"))
    private Optional<WaypointTransmitter.Connection> prisma$connection(WaypointTransmitter source, ServerPlayer receiver,
                                                                       Operation<Optional<WaypointTransmitter.Connection>> original) {
        return FabricWaypoints.ignores(receiver, source) ? Optional.empty() : original.call(source, receiver);
    }

    @WrapOperation(method = "updateConnection", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/waypoints/WaypointTransmitter$Connection;isBroken()Z"))
    private boolean prisma$broken(WaypointTransmitter.Connection connection, Operation<Boolean> original,
                                  @Local(argsOnly = true) ServerPlayer receiver,
                                  @Local(argsOnly = true) WaypointTransmitter source) {
        return FabricWaypoints.ignores(receiver, source) || original.call(connection);
    }
}
