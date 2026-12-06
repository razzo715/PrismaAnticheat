package dev.prisma.aimrec.mixin;

import dev.prisma.aimrec.Recorder;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Notes the arm swing of an attack click (a swing with no attack is a miss). Reads only. */
@Mixin(LocalPlayer.class)
abstract class LocalPlayerMixin {
    @Inject(method = "swing", at = @At("HEAD"))
    private void aimrec$swing(InteractionHand hand, CallbackInfo ci) {
        Recorder.swing();
    }
}
