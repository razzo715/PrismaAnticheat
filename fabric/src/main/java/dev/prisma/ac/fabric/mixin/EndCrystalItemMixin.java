package dev.prisma.ac.fabric.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.prisma.ac.fabric.FabricEvents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.item.EndCrystalItem;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** End crystal placed by a player (the plugin's EntityPlaceEvent), right before it enters the world. */
@Mixin(EndCrystalItem.class)
public abstract class EndCrystalItemMixin {

    @WrapOperation(method = "useOn", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;addFreshEntity(Lnet/minecraft/world/entity/Entity;)Z"))
    private boolean prisma$crystalPlaced(Level level, Entity entity, Operation<Boolean> original,
                                         UseOnContext context) {
        if (context.getPlayer() instanceof ServerPlayer player && entity instanceof EndCrystal crystal) {
            FabricEvents.onCrystalPlace(player, crystal, context.getClickedPos());
        }
        return original.call(level, entity);
    }
}
