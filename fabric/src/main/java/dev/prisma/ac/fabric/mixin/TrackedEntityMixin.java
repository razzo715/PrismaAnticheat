package dev.prisma.ac.fabric.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.prisma.ac.fabric.FabricTracker;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/**
 * The server's entity tracker (entity anti-ESP): an entity hidden from a player counts as "not for this player",
 * as an entity that does not broadcast to it, so the tracker removes it from that client and does not send it
 * until it is shown again.
 */
@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity")
public abstract class TrackedEntityMixin implements FabricTracker.Access {

    @Shadow
    @Final
    private Set<ServerPlayerConnection> seenBy;

    @Shadow
    public abstract void updatePlayer(ServerPlayer player);

    @Override
    public void prisma$updatePlayer(ServerPlayer player) {
        updatePlayer(player);
    }

    @Override
    public boolean prisma$sentTo(ServerPlayer player) {
        return seenBy.contains(player.connection);
    }

    @WrapOperation(method = "updatePlayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;broadcastToPlayer(Lnet/minecraft/server/level/ServerPlayer;)Z"))
    private boolean prisma$visibleTo(Entity entity, ServerPlayer viewer, Operation<Boolean> original) {
        return original.call(entity, viewer)
                && FabricTracker.allow(viewer, entity, seenBy.contains(viewer.connection));
    }
}
