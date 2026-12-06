package dev.prisma.ac.fabric.mixin;

import dev.prisma.ac.fabric.FabricEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Pistons pushing or pulling blocks (the plugin's BlockPistonExtend/RetractEvent). */
@Mixin(PistonBaseBlock.class)
public abstract class PistonBaseBlockMixin {

    @Inject(method = "moveBlocks", at = @At("HEAD"))
    private void prisma$moveBlocks(Level level, BlockPos pos, Direction direction, boolean extending,
                                   CallbackInfoReturnable<Boolean> cir) {
        if (level instanceof ServerLevel server) {
            FabricEvents.onPistonMove(server, pos, direction);
        }
    }
}
