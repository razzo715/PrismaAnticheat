package dev.prisma.ac.fabric.mixin;

import dev.prisma.ac.fabric.FabricEvents;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * a player's velocity marked to be sent ({@code syncVelocity}, a
 * knockback) is about to leave in this tracker update; the walls next to the player are sampled now, on the
 * server thread.
 */
@Mixin(ServerEntity.class)
public abstract class ServerEntityMixin {

    @Shadow
    @Final
    private Entity entity;

    @Inject(method = "sendChanges", at = @At("HEAD"))
    private void prisma$knockbackWalls(CallbackInfo ci) {
        if (entity.syncVelocity && entity instanceof ServerPlayer player) {
            FabricEvents.onKnockbackSent(player);
        }
    }
}
