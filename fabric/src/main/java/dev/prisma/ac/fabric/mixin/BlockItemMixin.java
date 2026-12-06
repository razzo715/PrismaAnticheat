package dev.prisma.ac.fabric.mixin;

import dev.prisma.ac.fabric.FabricEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Locale;

/** Block placements (the plugin's BlockPlaceEvent): mitigation and air place before, scaffold and co. after. */
@Mixin(BlockItem.class)
public abstract class BlockItemMixin {

    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void prisma$beforePlace(BlockPlaceContext context, CallbackInfoReturnable<InteractionResult> cir) {
        if (!(context.getPlayer() instanceof ServerPlayer player) || !context.canPlace()) {
            return;
        }
        String item = BuiltInRegistries.ITEM.getKey((BlockItem) (Object) this).getPath().toUpperCase(Locale.ROOT);
        if (!FabricEvents.beforePlace(player, context.getClickedPos(), context.getClickedFace(),
                context.replacingClickedOnBlock(), item)) {
            // the client already placed it and spent the item (it predicts the placement): both are sent back
            player.containerMenu.sendAllDataToRemote();
            cir.setReturnValue(InteractionResult.FAIL);
        }
    }

    @Inject(method = "place", at = @At("RETURN"))
    private void prisma$afterPlace(BlockPlaceContext context, CallbackInfoReturnable<InteractionResult> cir) {
        if (context.getPlayer() instanceof ServerPlayer player && cir.getReturnValue().consumesAction()) {
            FabricEvents.afterPlace(player, context.getClickedPos(), context.getClickedFace(), context.getHand(),
                    context.replacingClickedOnBlock());
        }
    }
}
